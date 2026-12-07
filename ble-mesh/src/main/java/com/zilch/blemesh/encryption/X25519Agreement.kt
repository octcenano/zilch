package com.zilch.blemesh.encryption

import org.bouncycastle.math.ec.rfc7748.X25519
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.MessageDigest

/**
 * X25519Agreement — Acuerdo de claves ECDH real sobre Curve25519.
 *
 * ═══════════════════════════════════════════════════════════════════════
 *  DECISIÓN DE SEGURIDAD: X25519 CON CLAVES PRIVADAS
 * ═══════════════════════════════════════════════════════════════════════
 *
 * La derivación anterior usaba SHA-256(pubA || pubB) como material de
 * clave. Las claves públicas se difunden por advertising BLE y QR, por
 * lo que CUALQUIER observador podía reproducir la clave y descifrar
 * todo el tráfico. Eso era ofuscación, no cifrado.
 *
 * Ahora el material se deriva de un X25519 real:
 *
 *   scalar   = clamp(SHA-512(seed_privada)[0..31])     (RFC 7748 §4.1)
 *   u_peer   = (1 + y) / (1 - y) mod p                 (Ed25519 → X25519)
 *   IKM      = X25519(scalar, u_peer)                  (32 bytes, secreto)
 *
 * El IKM solo puede calcularlo quien posea UNA de las claves privadas.
 * La conversión Ed25519→X25519 está validada contra los vectores de
 * test de RFC 8032 §7.1 y RFC 7748 §5.2.
 */
object X25519Agreement {

    private const val SIZE = 32

    /** Primo de Curve25519: 2^255 - 19 */
    private val P: BigInteger =
        BigInteger.TWO.pow(255).subtract(BigInteger.valueOf(19))

    /**
     * Deriva el escalar X25519 desde la semilla Ed25519 (RFC 7748 §4.1).
     *
     * @param seed Semilla privada Ed25519 (32 bytes) — NUNCA compartir
     */
    fun scalarFromEd25519Seed(seed: ByteArray): ByteArray {
        require(seed.size == SIZE) { "La semilla Ed25519 debe tener 32 bytes" }
        val hash = MessageDigest.getInstance("SHA-512").digest(seed)
        val scalar = hash.copyOf(SIZE)
        scalar[0] = (scalar[0].toInt() and 248).toByte()
        scalar[31] = ((scalar[31].toInt() and 127) or 64).toByte()
        return scalar
    }

    /**
     * Convierte una clave pública Ed25519 a la coordenada u de Montgomery
     * (u = (1+y)/(1-y) mod p) para usarla en X25519.
     *
     * @param ed25519PublicKey Clave pública Ed25519 del peer (32 bytes)
     */
    fun montgomeryUFromEd25519Public(ed25519PublicKey: ByteArray): ByteArray {
        require(ed25519PublicKey.size == SIZE) {
            "La clave pública Ed25519 debe tener 32 bytes"
        }

        val littleEndian = ed25519PublicKey.copyOf()
        // Limpiar el bit de signo de la coordenada y
        littleEndian[31] = (littleEndian[31].toInt() and 0x7F).toByte()
        val y = BigInteger(1, littleEndian.reversedArray()).mod(P)

        val one = BigInteger.ONE
        val numerator = one.add(y).mod(P)
        val denominator = one.subtract(y).mod(P)
        val u = numerator.multiply(denominator.modInverse(P)).mod(P)

        return toLittleEndian32(u)
    }

    /**
     * Ejecuta el acuerdo ECDH X25519.
     *
     * @param localScalar Escalar X25519 local ([scalarFromEd25519Seed])
     * @param peerMontgomeryU Coordenada u del peer ([montgomeryUFromEd25519Public])
     * @return Secreto compartido de 32 bytes
     * @throws GeneralSecurityException si el resultado es cero (punto de orden
     *         pequeño) — ataque conocido que debe rechazarse (RFC 7748 §6.1)
     */
    fun sharedSecret(localScalar: ByteArray, peerMontgomeryU: ByteArray): ByteArray {
        require(localScalar.size == SIZE) { "El escalar debe tener 32 bytes" }
        require(peerMontgomeryU.size == SIZE) { "La coordenada u debe tener 32 bytes" }

        val output = ByteArray(SIZE)
        X25519.scalarMult(localScalar, 0, peerMontgomeryU, 0, output, 0)

        val allZero = output.all { it == 0.toByte() }
        if (allZero) {
            throw GeneralSecurityException(
                "Secreto compartido inválido: punto de orden pequeño detectado"
            )
        }
        return output
    }

    /**
     * IKM completo del acuerdo: X25519(seed local, clave pública del peer).
     */
    fun ikmFromIdentity(localSeed: ByteArray, peerPublicKeyBytes: ByteArray): ByteArray {
        val scalar = scalarFromEd25519Seed(localSeed)
        val peerU = montgomeryUFromEd25519Public(peerPublicKeyBytes)
        return sharedSecret(scalar, peerU)
    }

    /** Orden canónico de dos identificadores para derivación simétrica. */
    fun canonicalOrder(first: String, second: String): Pair<String, String> {
        return if (first <= second) first to second else second to first
    }

    private fun toLittleEndian32(value: BigInteger): ByteArray {
        val bigEndian = value.toByteArray()
        val out = ByteArray(SIZE)
        var i = bigEndian.size - 1
        var j = 0
        while (i >= 0 && j < SIZE) {
            out[j] = bigEndian[i]
            i--
            j++
        }
        return out
    }
}
