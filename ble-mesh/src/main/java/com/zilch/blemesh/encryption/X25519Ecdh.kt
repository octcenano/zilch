package com.zilch.blemesh.encryption

import org.bouncycastle.math.ec.rfc7748.X25519

/**
 * Matemática X25519 (RFC 7748) para el acuerdo ECDH de sesiones.
 *
 * ble-mesh se compila de forma independiente de crypto-engine, que
 * tiene su propia copia probada (com.zilch.crypto.keys.X25519Exchange):
 * mantener ambas en sincronía es responsabilidad de la suite de tests
 * EcdhSessionTest, que verifica la simetría del acuerdo.
 */
internal object X25519Ecdh {

    const val KEY_SIZE = 32

    /** Clave pública X25519 derivada de la privada (punto base RFC 7748 §6.1) */
    fun publicKey(privateKey: ByteArray): ByteArray? {
        if (privateKey.size != KEY_SIZE) return null
        val publicKey = ByteArray(KEY_SIZE)
        X25519.generatePublicKey(privateKey, 0, publicKey, 0)
        return publicKey
    }

    /** Secreto compartido de 32 bytes, o null si la salida es all-zero */
    fun agreement(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray? {
        if (privateKey.size != KEY_SIZE || peerPublicKey.size != KEY_SIZE) return null
        val shared = ByteArray(KEY_SIZE)
        return if (X25519.calculateAgreement(privateKey, 0, peerPublicKey, 0, shared, 0)) {
            shared
        } else {
            null
        }
    }
}
