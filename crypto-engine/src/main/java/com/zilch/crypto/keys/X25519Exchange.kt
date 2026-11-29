package com.zilch.crypto.keys

import org.bouncycastle.math.ec.rfc7748.X25519
import java.security.MessageDigest

/**
 * X25519Exchange — Acuerdo de claves Diffie-Hellman sobre Curve25519.
 *
 * ═══════════════════════════════════════════════════════════════════
 *  DECISIÓN DE SEGURIDAD: ECDH REAL (RFC 7748)
 * ═══════════════════════════════════════════════════════════════════
 *
 * La derivación anterior de claves de sesión usaba HKDF sobre las
 * claves públicas Ed25519 de ambos peers: un atacante que conozca
 * ambas claves públicas (se sirven en claro por la characteristic
 * GATT PeerInfo) podía derivar la misma clave y descifrar el tráfico.
 *
 * Ahora el secreto de sesión parte de un acuerdo ECDH X25519:
 *
 *   sharedSecret = X25519(myX25519Private, peerX25519Public)
 *
 * La clave privada X25519 se deriva de la semilla Ed25519 de la
 * identidad con la conversión estándar (RFC 8032 §5.1 + RFC 7748):
 * el escalar Ed25519 es clamp(SHA-512(seed)[0..31]) y ese mismo
 * escalar es una clave privada X25519 válida. Ventajas:
 *
 * - No duplicamos claves ni cambiamos el modelo de identidad.
 * - La clave pública X25519 viaja FIRMADA en el QR v2 (campo "xk"),
 *   por lo que la verificación QR la binda a la identidad.
 *
 * NOTA: la clave pública X25519 NO puede derivarse de la clave
 * pública Ed25519 del peer; debe intercambiarse (QR v2).
 *
 * La clave final de sesión se deriva con HKDF-SHA256 en
 * MeshEncryptor.deriveSharedKeyEcdh: nunca se usa el secreto ECDH
 * en crudo como clave AES.
 */
object X25519Exchange {

    const val SECRET_SIZE = 32
    const val PUBLIC_KEY_SIZE = 32
    const val PRIVATE_KEY_SIZE = 32

    /**
     * Deriva la clave privada X25519 de la semilla Ed25519.
     *
     * Escalar Ed25519 = primeros 32 bytes de SHA-512(seed), con el
     * clamping de RFC 7748 (bits 0..2 a cero, bit 254 a uno, bit 255 a cero).
     */
    fun derivePrivateKeyFromSeed(seed: ByteArray): ByteArray {
        require(seed.size >= 32) { "La semilla debe tener al menos 32 bytes" }
        val hash = MessageDigest.getInstance("SHA-512").digest(seed)
        val scalar = hash.copyOf(32)
        scalar[0] = (scalar[0].toInt() and 248).toByte()
        scalar[31] = ((scalar[31].toInt() and 127) or 64).toByte()
        return scalar
    }

    /** Clave pública X25519 = escalar × base point */
    fun publicKeyFromPrivate(privateKey: ByteArray): ByteArray {
        require(privateKey.size == PRIVATE_KEY_SIZE) { "Clave privada X25519 debe tener 32 bytes" }
        val publicKey = ByteArray(PUBLIC_KEY_SIZE)
        X25519.scalarMultBase(privateKey, 0, publicKey, 0)
        return publicKey
    }

    /**
     * Acuerdo Diffie-Hellman X25519.
     *
     * @return Secreto compartido de 32 bytes, o null si la salida es
     *         el valor prohibido all-zero (clave pública del peer
     *         maliciosa o malformada — RFC 7748 §6.1). Nunca usar un
     *         secreto all-zero para derivar claves.
     */
    fun ecdh(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray? {
        if (privateKey.size != PRIVATE_KEY_SIZE || peerPublicKey.size != PUBLIC_KEY_SIZE) {
            return null
        }
        val shared = ByteArray(SECRET_SIZE)
        return if (X25519.calculateAgreement(privateKey, 0, peerPublicKey, 0, shared, 0)) {
            shared
        } else {
            null
        }
    }
}
