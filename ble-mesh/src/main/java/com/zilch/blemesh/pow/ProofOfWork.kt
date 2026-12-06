package com.zilch.blemesh.pow

import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * ProofOfWork — Anti-abuso tipo Hashcash para la red mesh.
 *
 * ═══════════════════════════════════════════════════════════════════════
 *  DECISIÓN DE SEGURIDAD: PROOF-OF-WORK EN CABECERAS MESH
 * ═══════════════════════════════════════════════════════════════════════
 *
 * En una red mesh abierta, cualquier nodo puede inyectar mensajes y
 * amplificarlos por flooding (TTL hops). El PoW obliga al emisor a
 * gastar CPU en cada mensaje, encareciendo el spam y el DDoS:
 *
 *   SHA-256(challenge || nonce) debe empezar con `difficultyBits` ceros
 *
 * - El emisor resuelve el puzzle UNA vez por mensaje (costoso)
 * - Cada receptor lo verifica en una sola pasada (barato)
 * - `difficultyBits = 0` desactiva la verificación (valor actual);
 *   subir a 20-24 bits hace el puzzle costoso pero instantáneo de verificar
 */
object ProofOfWork {

    /** Bits en cero exigidos al hash (0 = desactivado) */
    const val DEFAULT_DIFFICULTY_BITS = 0

    /**
     * Resuelve el puzzle: busca el nonce que hace que
     * SHA-256(challenge || nonce) tenga `difficultyBits` bits en cero.
     *
     * @param challenge Datos que ligan el PoW al mensaje (messageId + timestamp)
     * @param difficultyBits Bits en cero requeridos (0..32)
     * @return Nonce válido
     */
    fun solve(challenge: ByteArray, difficultyBits: Int = DEFAULT_DIFFICULTY_BITS): Long {
        require(difficultyBits in 0..32) { "Dificultad fuera de rango: $difficultyBits" }
        var nonce = 0L
        while (true) {
            if (verify(challenge, nonce, difficultyBits)) {
                return nonce
            }
            nonce++
        }
    }

    /**
     * Verifica que el nonce cumple la dificultad.
     * O(1) — una sola pasada de SHA-256.
     *
     * @param challenge Mismos datos que se usaron al resolver
     * @param nonce Nonce propuesto por el emisor
     * @param difficultyBits Bits en cero requeridos (0 = siempre válido)
     * @return true si el nonce es válido
     */
    fun verify(
        challenge: ByteArray,
        nonce: Long,
        difficultyBits: Int = DEFAULT_DIFFICULTY_BITS
    ): Boolean {
        if (difficultyBits <= 0) {
            return true
        }
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(challenge + nonce.toBytes())
        return leadingZeroBits(hash) >= difficultyBits
    }

    /** Cuenta los bits en cero iniciales del hash */
    private fun leadingZeroBits(hash: ByteArray): Int {
        var bits = 0
        for (byte in hash) {
            val unsigned = byte.toInt() and 0xFF
            if (unsigned == 0) {
                bits += 8
            } else {
                bits += Integer.numberOfLeadingZeros(unsigned) - 24
                break
            }
        }
        return bits
    }

    private fun Long.toBytes(): ByteArray {
        return ByteBuffer.allocate(8).putLong(this).array()
    }
}
