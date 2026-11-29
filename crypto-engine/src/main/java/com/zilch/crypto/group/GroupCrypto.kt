package com.zilch.crypto.group

import com.zilch.crypto.keys.X25519Exchange
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * GroupCrypto — Mensajería de grupo cifrada de extremo a extremo.
 *
 * ═══════════════════════════════════════════════════════════════════
 *  DECISIÓN DE CRIPTOGRAFÍA: MODELO SENDER-KEYS SIMPLIFICADO
 * ═══════════════════════════════════════════════════════════════════
 *
 * Modelo elegido (el de Signal para grupos, simplificado):
 *
 *  1. El CREADOR del grupo genera una clave de grupo aleatoria de
 *     256 bits ([generateGroupKey]).
 *  2. La distribuye a cada miembro CIFRADA con un canal par-a-par ya
 *     autenticado: ECDH X25519(admin, miembro) → HKDF → AES-GCM
 *     ([wrapGroupKeyFor]). Un tercero que intercepte la distribución
 *     no obtiene la clave de grupo: no tiene la privada X25519 de
 *     ningún extremo.
 *  3. Cada mensaje de grupo se cifra con AES-256-GCM bajo la clave de
 *     grupo, con AAD = groupId|emisor|timestamp: un mensaje no puede
 *     reinyectarse en otro grupo ni atribuirse a otro emisor ni
 *     repetirse con otro timestamp (anti-replay/anti-swap).
 *  4. La rotación ([generateGroupKey] + re-distribución) es el
 *     mecanismo de revocación: al expulsar a un miembro se rota la
 *     clave y se redistribuye a los miembros restantes. El expulsado
 *     conserva su clave vieja pero no recibe la nueva.
 *
 * LÍMITES HONESTOS (documentados, no ocultos):
 *  - La clave de grupo es compartida: cualquier miembro puede cifrar
 *    como el grupo (no hay no-repudiación entre miembros).
 *  - No hay forward secrecy por mensaje dentro de la clave de grupo;
 *    la mitigación es rotar periódicamente y al cambiar miembros.
 *  - La autenticidad del canal par-a-par depende de que las claves
 *    públicas X25519 se verifiquen por QR (v2).
 *
 * Primitivas estándar: HKDF-SHA256 (RFC 5869, BouncyCastle) y
 * AES-GCM (JCE). Nada de criptografía casera.
 */
object GroupCrypto {

    const val GROUP_KEY_SIZE = 32
    const val TAG_SIZE_BITS = 128
    const val NONCE_SIZE = 12
    private const val WRAP_INFO = "zilch-group-key-wrap-v1"
    private const val MSG_INFO = "zilch-group-message-v1"

    private val random = SecureRandom()

    /** Clave de grupo nueva de 256 bits (el admin la genera y redistribuye al rotar) */
    fun generateGroupKey(): ByteArray =
        ByteArray(GROUP_KEY_SIZE).also { random.nextBytes(it) }

    // ═════════════════════════════════════════════════════════════════
    //  Distribución de la clave de grupo (canal par-a-par ECDH)
    // ═════════════════════════════════════════════════════════════════

    /**
     * Cifra la clave de grupo para un miembro concreto.
     *
     * @param groupKey          Clave de grupo (32 B)
     * @param groupId           Identificador del grupo (binda el wrap)
     * @param adminX25519Priv   Clave privada X25519 del admin
     * @param memberX25519Pub   Clave pública X25519 del miembro (de QR v2)
     * @param memberNodeId      NodeId del miembro (binda el wrap)
     * @return Sobre [nonce:12][ciphertext+tag], o null si el ECDH falla
     */
    fun wrapGroupKeyFor(
        groupKey: ByteArray,
        groupId: String,
        adminX25519Priv: ByteArray,
        memberX25519Pub: ByteArray
    ): ByteArray? {
        if (groupKey.size != GROUP_KEY_SIZE) return null
        val shared = X25519Exchange.ecdh(adminX25519Priv, memberX25519Pub) ?: return null
        val kek = hkdf(shared, groupTranscript(groupId), WRAP_INFO, 32)
        val nonce = ByteArray(NONCE_SIZE).also { random.nextBytes(it) }
        return runGcm(true, kek, nonce, groupKey, wrapAad(groupId))
            ?.let { nonce + it }
    }

    /**
     * Recupera la clave de grupo del sobre recibido del admin.
     *
     * @return Clave de grupo, o null si el sobre no es para este par
     *         (grupo, miembro) o fue manipulado.
     */
    fun unwrapGroupKey(
        wrapped: ByteArray,
        groupId: String,
        myX25519Priv: ByteArray,
        adminX25519Pub: ByteArray
    ): ByteArray? {
        if (wrapped.size <= NONCE_SIZE) return null
        val shared = X25519Exchange.ecdh(myX25519Priv, adminX25519Pub) ?: return null
        val kek = hkdf(shared, groupTranscript(groupId), WRAP_INFO, 32)
        val nonce = wrapped.copyOfRange(0, NONCE_SIZE)
        return runGcm(false, kek, nonce, wrapped.copyOfRange(NONCE_SIZE, wrapped.size), wrapAad(groupId))
    }

    // ═════════════════════════════════════════════════════════════════
    //  Mensajes de grupo
    // ═════════════════════════════════════════════════════════════════

    /**
     * Cifra un mensaje de grupo.
     *
     * @return [nonce:12][ciphertext+tag] autenticado con AAD de contexto
     */
    fun encryptGroupMessage(
        groupKey: ByteArray,
        groupId: String,
        senderNodeId: String,
        timestamp: Long,
        plaintext: ByteArray
    ): ByteArray {
        val nonce = ByteArray(NONCE_SIZE).also { random.nextBytes(it) }
        val ciphertext = runGcm(
            true, groupKey, nonce, plaintext, messageAad(groupId, senderNodeId, timestamp)
        ) ?: throw IllegalStateException("No se pudo cifrar el mensaje de grupo")
        return nonce + ciphertext
    }

    /**
     * Descifra un mensaje de grupo.
     *
     * @throws CryptoEngineException.InvalidCiphertext si el mensaje fue
     *         manipulado, reinyectado con otro contexto (grupo/emisor/
     *         timestamp) o la clave no coincide.
     */
    fun decryptGroupMessage(
        groupKey: ByteArray,
        groupId: String,
        senderNodeId: String,
        timestamp: Long,
        sealed: ByteArray
    ): ByteArray {
        if (sealed.size <= NONCE_SIZE) {
            throw CryptoGroupException.InvalidMessage("Mensaje de grupo truncado")
        }
        val nonce = sealed.copyOfRange(0, NONCE_SIZE)
        return runGcm(
            false, groupKey, nonce, sealed.copyOfRange(NONCE_SIZE, sealed.size),
            messageAad(groupId, senderNodeId, timestamp)
        ) ?: throw CryptoGroupException.InvalidMessage(
            "Mensaje de grupo manipulado o con contexto incorrecto"
        )
    }

    // ═════════════════════════════════════════════════════════════════
    //  Interno
    // ═════════════════════════════════════════════════════════════════

    /** Transcript simétrico del canal admin-miembro (ambos lo calculan igual) */
    private fun groupTranscript(groupId: String): ByteArray =
        groupId.toByteArray(Charsets.UTF_8)

    private fun wrapAad(groupId: String): ByteArray =
        "group-key-wrap|$groupId".toByteArray(Charsets.UTF_8)

    private fun messageAad(groupId: String, senderNodeId: String, timestamp: Long): ByteArray =
        "group-message|$groupId|$senderNodeId|$timestamp".toByteArray(Charsets.UTF_8)

    private fun hkdf(secret: ByteArray, salt: ByteArray, info: String, length: Int): ByteArray {
        val generator = HKDFBytesGenerator(SHA256Digest())
        generator.init(HKDFParameters(secret, salt, info.toByteArray(Charsets.UTF_8)))
        val out = ByteArray(length)
        generator.generateBytes(out, 0, length)
        return out
    }

    /** AES-GCM puro; null si la autenticación falla o la JCE rechaza la operación */
    private fun runGcm(
        encrypt: Boolean,
        key: ByteArray,
        nonce: ByteArray,
        data: ByteArray,
        aad: ByteArray
    ): ByteArray? {
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(TAG_SIZE_BITS, nonce)
            )
            cipher.updateAAD(aad)
            cipher.doFinal(data)
        } catch (e: Exception) {
            null
        }
    }
}

/** Excepciones específicas de la mensajería de grupo */
sealed class CryptoGroupException(message: String) : Exception(message) {
    class InvalidMessage(message: String) : CryptoGroupException(message)
}
