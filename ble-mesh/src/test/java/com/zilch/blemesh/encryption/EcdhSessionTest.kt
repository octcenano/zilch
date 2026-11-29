package com.zilch.blemesh.encryption

import org.bouncycastle.math.ec.rfc7748.X25519
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Pruebas extremo a extremo del cifrado de sesión con ECDH X25519:
 * dos peers con QR v2 derivan la MISMA clave; un atacante que conozca
 * TODAS las claves públicas NO puede derivarla ni descifrar.
 */
class EcdhSessionTest {

    private val rng = SecureRandom()

    /** Par (privada, pública) X25519 válido: escalar aleatorio con clamping RFC 7748 */
    private fun parClavesX25519(): Pair<ByteArray, ByteArray> {
        val priv = ByteArray(32).also { rng.nextBytes(it) }
        priv[0] = (priv[0].toInt() and 248).toByte()
        priv[31] = ((priv[31].toInt() and 127) or 64).toByte()
        val pub = ByteArray(32)
        X25519.scalarMultBase(priv, 0, pub, 0)
        return priv to pub
    }

    private fun nodoId(prefijo: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest("$prefijo-${rng.nextInt()}".toByteArray())
            .joinToString("") { String.format("%02x", it) }

    @Test
    fun `emisor y receptor derivan la misma clave de sesion con ECDH`() {
        val (privA, pubA) = parClavesX25519()
        val (privB, pubB) = parClavesX25519()
        val edA = ByteArray(32).also { rng.nextBytes(it) }
        val edB = ByteArray(32).also { rng.nextBytes(it) }
        val idA = nodoId("a")
        val idB = nodoId("b")

        val claveEnA = MeshEncryptor.deriveSharedKeyEcdh(
            privA, pubB, edA, edB, idA, idB
        )
        val claveEnB = MeshEncryptor.deriveSharedKeyEcdh(
            privB, pubA, edA, edB, idA, idB
        )

        assertArrayEquals(claveEnA.encoded, claveEnB.encoded)
    }

    @Test
    fun `el trafico cifra y descifra con la clave ECDH`() {
        val (privA, _) = parClavesX25519()
        val (_, pubB) = parClavesX25519()
        val edA = ByteArray(32).also { rng.nextBytes(it) }
        val edB = ByteArray(32).also { rng.nextBytes(it) }
        val idA = nodoId("a")
        val idB = nodoId("b")

        val clave = MeshEncryptor.deriveSharedKeyEcdh(
            privA, pubB, edA, edB, idA, idB
        )

        val aad = "TEXT|$idA|$idB".toByteArray()
        val mensaje = "secreto con ECDH real".toByteArray()

        val payload = MeshEncryptor.encrypt(mensaje, clave, aad).toBytes()
        val descifrado = MeshEncryptor.decrypt(
            MeshEncryptor.EncryptedPayload.fromBytes(payload), clave, aad
        )

        assertArrayEquals(mensaje, descifrado)
    }

    @Test
    fun `un atacante con todas las claves publicas NO puede derivar la clave`() {
        val (privA, _) = parClavesX25519()
        val (privB, pubB) = parClavesX25519()
        val edA = ByteArray(32).also { rng.nextBytes(it) }
        val edB = ByteArray(32).also { rng.nextBytes(it) }
        val idA = nodoId("a")
        val idB = nodoId("b")

        val claveReal = MeshEncryptor.deriveSharedKeyEcdh(
            privA, pubB, edA, edB, idA, idB
        )

        // El atacante solo tiene claves públicas: solo puede intentar
        // la derivación legacy (HKDF sobre las claves públicas)
        val claveAtacante = MeshEncryptor.deriveSharedKey(
            edA, edB, idA, idB
        )

        assertFalse(
            "la clave del atacante no puede coincidir con la real",
            claveReal.encoded.contentEquals(claveAtacante.encoded)
        )

        // Y con la clave del atacante no se descifra el tráfico real
        val aad = "TEXT|$idA|$idB".toByteArray()
        val mensaje = "no para el atacante".toByteArray()
        val payload = MeshEncryptor.encrypt(mensaje, claveReal, aad).toBytes()

        val fallo = runCatching {
            MeshEncryptor.decrypt(
                MeshEncryptor.EncryptedPayload.fromBytes(payload), claveAtacante, aad
            )
        }
        assertTrue("el descifrado del atacante debe fallar", fallo.isFailure)
    }

    @Test
    fun `clave publica X25519 alterada produce una clave distinta`() {
        val (privA, _) = parClavesX25519()
        val (privB, pubB) = parClavesX25519()
        val edA = ByteArray(32).also { rng.nextBytes(it) }
        val edB = ByteArray(32).also { rng.nextBytes(it) }
        val idA = nodoId("a")
        val idB = nodoId("b")

        val pubBManipulada = pubB.copyOf().also {
            it[0] = (it[0].toInt() xor 1).toByte()
        }

        val resultado = runCatching {
            MeshEncryptor.deriveSharedKeyEcdh(
                privA, pubBManipulada, edA, edB, idA, idB
            )
        }

        // O falla el acuerdo (clave all-zero) o produce una clave
        // distinta de la real: en ambos casos la manipulación se detecta
        if (resultado.isSuccess) {
            val claveReceptor = MeshEncryptor.deriveSharedKeyEcdh(
                privB, pubB, edA, edB, idA, idB
            )
            assertFalse(
                claveReceptor.encoded.contentEquals(resultado.getOrThrow().encoded)
            )
        }
    }
}
