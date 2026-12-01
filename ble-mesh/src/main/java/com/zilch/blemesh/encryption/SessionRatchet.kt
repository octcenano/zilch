package com.zilch.blemesh.encryption

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * SessionRatchet — Ratchet simétrico real (cadena hash) sobre la sesión.
 *
 * ══════════════════════════════════════════════════════════════════════
 *  DECISIÓN DE SEGURIDAD: FORWARD SECRECY SIMÉTRICA
 * ══════════════════════════════════════════════════════════════════════
 *
 * Cada mensaje usa una clave distinta derivada de una cadena hash que
 * se BORRA al avanzar:
 *
 *   chainKey_0 = HKDF(rootKey, "zilch-ratchet-send|emisor|receptor")
 *   chainKey_i+1 = HMAC-SHA256(chainKey_i, 0x01)   [la anterior se destruye]
 *   messageKey_i = HMAC-SHA256(chainKey_i, 0x02)
 *
 * Propiedades:
 *  - FORWARD SECRECY hacia el pasado: comprometer el estado actual NO
 *    revela claves de mensajes anteriores (HMAC es unidireccional).
 *  - NO es un Double Ratchet completo: sin paso DH no hay recuperación
 *    post-compromiso. Eso queda para el handshake de la fase F2-bis.
 *  - Sin desincronización: el receptor avanza su cadena hasta el contador
 *    del mensaje recibido y cachea (con límite) las claves de mensajes
 *    perdidos u desordenados; cada clave se borra tras usarse.
 *
 * Dos cadenas por par: una por dirección de envío, etiquetadas con los
 * nodeIds en orden emisor→receptor, así ambos extremos derivan lo mismo
 * sin ambigüedad.
 */
class SessionRatchet private constructor(
    private val sendChainRoot: ByteArray,
    private val recvChainRoot: ByteArray
) {

    companion object {
        /** Máximo de claves cacheadas para mensajes perdidos u desordenados */
        private const val MAX_RECV_CACHE = 256

        /** Etiqueta HMAC que avanza la cadena */
        private const val STEP: Byte = 0x01

        /** Etiqueta HMAC que deriva la clave de mensaje de la cadena */
        private const val MESSAGE: Byte = 0x02

        /**
         * Crea el ratchet de un par a partir del secreto de sesión ECDH.
         * Las cadenas van etiquetadas por dirección: mi cadena de envío es
         * la cadena de recepción del otro extremo y viceversa.
         */
        fun create(
            sessionKeyBytes: ByteArray,
            myNodeId: String,
            peerNodeId: String
        ): SessionRatchet {
            return SessionRatchet(
                sendChainRoot = hkdfExpand(
                    sessionKeyBytes,
                    "zilch-ratchet-send|$myNodeId|$peerNodeId".toByteArray(),
                    32
                ),
                recvChainRoot = hkdfExpand(
                    sessionKeyBytes,
                    "zilch-ratchet-send|$peerNodeId|$myNodeId".toByteArray(),
                    32
                )
            )
        }

        private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(data)
        }

        private fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
            var t = ByteArray(0)
            var okm = ByteArray(0)
            var i = 1
            while (okm.size < length) {
                t = hmacSha256(prk, t + info + byteArrayOf(i.toByte()))
                okm += t
                i++
            }
            return okm.copyOf(length)
        }
    }

    /** Contador del siguiente mensaje a enviar */
    private val sendCounter = AtomicLong(0)

    /** Clave de cadena de envío actual (posición sendCounter) — protegida por sendLock */
    private var sendChainKey: ByteArray = sendChainRoot
    private val sendLock = Any()

    /** Contador del siguiente mensaje esperado del peer */
    private val recvBaseCounter = AtomicLong(0)

    /** Clave de cadena de recepción en la posición recvBaseCounter — protegida por recvLock */
    private var recvChainKey: ByteArray = recvChainRoot
    private val recvLock = Any()

    /** Claves de mensajes recibidos fuera de orden, a la espera de su turno */
    private val recvCache = ConcurrentHashMap<Long, ByteArray>()

    /**
     * Deriva la clave del siguiente mensaje saliente y avanza la cadena
     * borrando la clave anterior (forward secrecy).
     *
     * @return Par (contador, clave de mensaje AES-256) para este mensaje
     */
    fun nextSendKey(): Pair<Long, ByteArray> {
        synchronized(sendLock) {
            val counter = sendCounter.getAndIncrement()
            val messageKey = hmacSha256(sendChainKey, byteArrayOf(MESSAGE))
            sendChainKey = hmacSha256(sendChainKey, byteArrayOf(STEP))
            java.util.Arrays.fill(sendChainRoot, 0) // el root ya no hace falta
            return counter to messageKey
        }
    }

    /**
     * Obtiene la clave de mensaje para el contador dado, avanzando la
     * cadena de recepción hasta esa posición si hace falta (catch-up).
     * La clave usada se borra; las intermedias se cachean con límite.
     */
    fun receiveKey(counter: Long): ByteArray {
        recvCache[counter]?.let { key ->
            recvCache.remove(counter)
            return key
        }
        synchronized(recvLock) {
            val base = recvBaseCounter.get()
            if (counter < base) {
                throw IllegalStateException(
                    "Mensaje demasiado antiguo para el ratchet (counter=$counter, base=$base)"
                )
            }
            // Avanzar la cadena hasta el contador solicitado,
            // cacheando las claves intermedias para mensajes tardíos
            var chain = recvChainKey
            var i = base
            var target: ByteArray? = null
            while (i <= counter) {
                val messageKey = hmacSha256(chain, byteArrayOf(MESSAGE))
                if (i == counter) {
                    target = messageKey
                } else if (recvCache.size < MAX_RECV_CACHE) {
                    recvCache[i] = messageKey
                }
                chain = hmacSha256(chain, byteArrayOf(STEP))
                i++
            }
            recvChainKey = chain
            recvBaseCounter.set(counter + 1)
            return target!!
        }
    }

    /** Contador del siguiente mensaje saliente (diagnóstico/tests) */
    fun currentSendCounter(): Long = sendCounter.get()

    /** Libera todas las claves en memoria */
    fun wipe() {
        synchronized(sendLock) { java.util.Arrays.fill(sendChainKey, 0) }
        synchronized(recvLock) { java.util.Arrays.fill(recvChainKey, 0) }
        recvCache.values.forEach { java.util.Arrays.fill(it, 0) }
        recvCache.clear()
    }
}
