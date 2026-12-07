package com.zilch.blemesh.encryption

import android.util.Log
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * SessionKeyRatchet — Cifrado de sesión con claves deterministas por contador.
 *
 * ═══════════════════════════════════════════════════════════════════════
 *  DISEÑO
 * ═══════════════════════════════════════════════════════════════════════
 *
 * La clave raíz (rootKey) se establece una vez por sesión mediante ECDH
 * X25519 real (solo computable por quienes poseen las claves privadas).
 *
 * Cada mensaje usa una clave derivada de forma DETERMINISTA:
 *
 *   clave(msg)  = HMAC-SHA256(rootKey, "<dirección>|key|<contador>")
 *   nonce(msg)  = HMAC-SHA256(rootKey, "<dirección>|nonce|<contador>")[0..11]
 *
 * donde <dirección> es un rol canónico ("low" / "high") según el orden de
 * los nodeIds. Ambas partes derivan las mismas claves de forma simétrica
 * y los nonces nunca se reutilizan entre direcciones.
 *
 * VENTAJAS frente a un ratchet en cadena:
 * - Un mensaje perdido NO desincroniza la sesión: cada clave depende solo
 *   de (rootKey, dirección, contador).
 * - Forward secrecy entre sesiones: ratchetSession() renueva rootKey.
 *
 * Protección anti-replay: conjunto de nonces vistos + contador.
 */
class SessionKeyRatchet(
    /** Clave pública local (32 bytes Ed25519) */
    private val localPublicKey: ByteArray,
    /** Clave pública del peer (32 bytes Ed25519) */
    private val peerPublicKey: ByteArray,
    /** Semilla privada Ed25519 local (32 bytes) — necesaria para ECDH X25519 */
    private val localSeed: ByteArray,
    /** NodeId local */
    private val localNodeId: String,
    /** NodeId del peer */
    private val peerNodeId: String
) {
    companion object {
        private const val TAG = "SessionKeyRatchet"
        private const val KEY_SIZE = 32
        private const val NONCE_SIZE = 12
        private const val GCM_TAG_SIZE = 16
        private const val LABEL_LOW = "low"
        private const val LABEL_HIGH = "high"
    }

    /** Contador de mensajes enviados */
    @Volatile
    private var sendCounter: Long = 0

    /** Contador de mensajes recibidos */
    @Volatile
    private var receiveCounter: Long = 0

    /** Clave raíz de sesión (renovada en cada ratchet de sesión) */
    @Volatile
    private var rootKey: SecretKey

    /** Rol canónico de envío: "low" o "high" */
    private val sendLabel: String

    /** Rol canónico de recepción: el opuesto al de envío */
    private val recvLabel: String

    /** Nonces vistos (para detectar replay attacks) */
    private val seenNonces = mutableSetOf<String>()

    /** Callback para notificar ratchet */
    var onKeyRatchet: (() -> Unit)? = null

    init {
        // IKM = X25519(scalar(seed_local), u(pub_peer)) — ECDH real:
        // solo computable por quien posee una de las claves privadas
        val ikm = X25519Agreement.ikmFromIdentity(localSeed, peerPublicKey)

        // Salt simétrico: claves públicas en orden canónico de nodeIds
        // (ambas partes deben derivar exactamente el mismo salt)
        val idOrderedFirst = X25519Agreement.canonicalOrder(localNodeId, peerNodeId).first
        val (pubFirst, pubSecond) = if (localNodeId == idOrderedFirst) {
            localPublicKey to peerPublicKey
        } else {
            peerPublicKey to localPublicKey
        }
        val salt = MessageDigest.getInstance("SHA-256").digest(
            "zilch-session-v2".toByteArray() +
                    pubFirst + pubSecond
        )

        val prk = hmacSha256(salt, ikm)
        ikm.fill(0)
        rootKey = SecretKeySpec(hkdfExpand(prk, "root".toByteArray(), KEY_SIZE), "AES")

        val (idLow, _) = X25519Agreement.canonicalOrder(localNodeId, peerNodeId)
        sendLabel = if (localNodeId == idLow) LABEL_LOW else LABEL_HIGH
        recvLabel = if (localNodeId == idLow) LABEL_HIGH else LABEL_LOW

        Log.i(TAG, "SessionKeyRatchet inicializado para peer ${peerNodeId.take(16)}… (rol=$sendLabel)")
    }

    /**
     * Resultado de una operación de cifrado.
     */
    data class EncryptedResult(
        val ciphertext: ByteArray,
        val nonce: ByteArray,
        val counter: Long,
        val keyId: String
    ) {
        fun toBytes(): ByteArray {
            val keyIdBytes = keyId.toByteArray(Charsets.UTF_8)
            // [counter:8][nonce:12][keyIdLen:1][keyId][ciphertext]
            return ByteArray(8).also {
                var c = counter
                for (i in 7 downTo 0) {
                    it[i] = (c and 0xFF).toByte(); c = c shr 8
                }
            } + nonce +
                    byteArrayOf(keyIdBytes.size.toByte()) + keyIdBytes +
                    ciphertext
        }

        companion object {
            fun fromBytes(data: ByteArray): EncryptedResult {
                if (data.size < 8 + NONCE_SIZE + 1) {
                    throw IllegalArgumentException("Payload demasiado corto para SessionKeyRatchet")
                }
                var counter = 0L
                for (i in 0 until 8) {
                    counter = (counter shl 8) or (data[i].toLong() and 0xFF)
                }
                val offset = 8
                val nonce = data.copyOfRange(offset, offset + NONCE_SIZE)
                val keyIdLen = data[offset + NONCE_SIZE].toInt() and 0xFF
                if (offset + NONCE_SIZE + 1 + keyIdLen > data.size) {
                    throw IllegalArgumentException("keyId excede el tamaño del payload")
                }
                val keyId = String(data.copyOfRange(offset + NONCE_SIZE + 1, offset + NONCE_SIZE + 1 + keyIdLen))
                val ciphertext = data.copyOfRange(offset + NONCE_SIZE + 1 + keyIdLen, data.size)
                return EncryptedResult(ciphertext, nonce, counter, keyId)
            }
        }
    }

    /**
     * Cifra un mensaje con la clave determinista de su contador de envío.
     *
     * @param plaintext Datos a cifrar
     * @return EncryptedResult con ciphertext, nonce y counter
     */
    fun encrypt(plaintext: ByteArray): EncryptedResult {
        val counter = sendCounter
        val currentKey = messageKey(sendLabel, counter)
        val currentNonce = messageNonce(sendLabel, counter)
        val keyId = deriveKeyId(currentKey)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            currentKey,
            GCMParameterSpec(GCM_TAG_SIZE * 8, currentNonce)
        )
        val encrypted = cipher.doFinal(plaintext)

        sendCounter++

        Log.d(TAG, "Mensaje enviado #$counter (rol=$sendLabel)")
        return EncryptedResult(
            ciphertext = encrypted,
            nonce = currentNonce,
            counter = counter,
            keyId = keyId
        )
    }

    /**
     * Descifra un mensaje con la clave determinista de su contador.
     * Un mensaje perdido no desincroniza la sesión.
     *
     * @param result EncryptedResult recibido
     * @return ByteArray con los datos descifrados
     * @throws SecurityException si el mensaje ya fue visto (replay)
     * @throws Exception si la verificación GCM falla (manipulación)
     */
    fun decrypt(result: EncryptedResult): ByteArray {
        // ═══ REPLAY PROTECTION ═══
        val nonceKey = "${result.counter}:${result.nonce.joinToString("") { String.format("%02x", it) }}"
        synchronized(seenNonces) {
            if (nonceKey in seenNonces) {
                throw SecurityException("Replay attack detectado: nonce ya visto")
            }
            seenNonces.add(nonceKey)
            // Limpiar nonces antiguos (>1000)
            if (seenNonces.size > 1000) {
                val toRemove = seenNonces.take(500)
                seenNonces.removeAll(toRemove.toSet())
            }
        }

        if (result.counter < receiveCounter) {
            Log.w(TAG, "Mensaje con counter antiguo: ${result.counter} < $receiveCounter")
        }

        if (result.ciphertext.size <= GCM_TAG_SIZE) {
            throw IllegalArgumentException("Ciphertext demasiado corto para contener el tag GCM")
        }

        val currentKey = messageKey(recvLabel, result.counter)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            currentKey,
            GCMParameterSpec(GCM_TAG_SIZE * 8, result.nonce)
        )
        val plaintext = cipher.doFinal(result.ciphertext)

        receiveCounter = maxOf(receiveCounter, result.counter + 1)

        Log.d(TAG, "Mensaje recibido #${result.counter} (rol=$recvLabel)")
        return plaintext
    }

    /**
     * Renueva la sesión completamente (nueva rootKey).
     * Llamar cuando el peer genera una nueva identidad.
     */
    fun ratchetSession() {
        rootKey = SecretKeySpec(
            hmacSha256(rootKey.encoded, "session-ratchet".toByteArray()),
            "AES"
        )
        sendCounter = 0
        receiveCounter = 0
        synchronized(seenNonces) { seenNonces.clear() }
        onKeyRatchet?.invoke()
        Log.i(TAG, "Sesión ratcheted completamente")
    }

    // ═══ Derivación de claves por mensaje ═══

    private fun messageKey(label: String, counter: Long): SecretKey {
        val keyBytes = hmacSha256(rootKey.encoded, "$label|key|$counter".toByteArray())
        return SecretKeySpec(keyBytes, "AES")
    }

    private fun messageNonce(label: String, counter: Long): ByteArray {
        return hmacSha256(rootKey.encoded, "$label|nonce|$counter".toByteArray())
            .copyOf(NONCE_SIZE)
    }

    private fun deriveKeyId(key: SecretKey): String {
        return MessageDigest.getInstance("SHA-256").digest(key.encoded)
            .take(4).joinToString("") { String.format("%02x", it) }
    }

    // ═══ Utilidades HKDF ═══

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        val hashLen = 32
        val n = (length + hashLen - 1) / hashLen
        var okm = ByteArray(0)
        var t = ByteArray(0)
        for (i in 1..n) {
            t = hmacSha256(prk, t + info + byteArrayOf(i.toByte()))
            okm += t
        }
        return okm.copyOf(length)
    }
}
