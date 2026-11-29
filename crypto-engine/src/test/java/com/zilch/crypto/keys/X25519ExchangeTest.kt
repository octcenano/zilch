package com.zilch.crypto.keys

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

/**
 * Pruebas del acuerdo ECDH X25519 (RFC 7748): simetría,
 * determinismo desde la semilla y rechazo de claves inválidas.
 */
class X25519ExchangeTest {

    private val rng = SecureRandom()

    @Test
    fun `ambos lados derivan el mismo secreto`() {
        val seedA = ByteArray(32).also { rng.nextBytes(it) }
        val seedB = ByteArray(32).also { rng.nextBytes(it) }

        val privA = X25519Exchange.derivePrivateKeyFromSeed(seedA)
        val pubA = X25519Exchange.publicKeyFromPrivate(privA)
        val privB = X25519Exchange.derivePrivateKeyFromSeed(seedB)
        val pubB = X25519Exchange.publicKeyFromPrivate(privB)

        val secretoAB = X25519Exchange.ecdh(privA, pubB)
        val secretoBA = X25519Exchange.ecdh(privB, pubA)

        assertNotNull(secretoAB)
        assertNotNull(secretoBA)
        assertArrayEquals(secretoAB, secretoBA)
        assertEquals(32, secretoAB!!.size)
    }

    @Test
    fun `la derivación desde la semilla es determinista`() {
        val seed = ByteArray(32) { (it * 7 + 3).toByte() }

        val priv1 = X25519Exchange.derivePrivateKeyFromSeed(seed)
        val priv2 = X25519Exchange.derivePrivateKeyFromSeed(seed)

        assertArrayEquals(priv1, priv2)
        assertArrayEquals(
            X25519Exchange.publicKeyFromPrivate(priv1),
            X25519Exchange.publicKeyFromPrivate(priv2)
        )
    }

    @Test
    fun `el clamping del escalar cumple RFC 7748`() {
        val seed = ByteArray(32) { it.toByte() }
        val priv = X25519Exchange.derivePrivateKeyFromSeed(seed)

        assertEquals(0, priv[0].toInt() and 7)
        assertEquals(64, priv[31].toInt() and 64)
        assertEquals(0, priv[31].toInt() and 128)
    }

    @Test
    fun `claves públicas distintas producen secretos distintos`() {
        val seed = ByteArray(32).also { rng.nextBytes(it) }
        val priv = X25519Exchange.derivePrivateKeyFromSeed(seed)

        val pub1 = ByteArray(32).also { rng.nextBytes(it) }
        val pub2 = ByteArray(32).also { rng.nextBytes(it) }

        val s1 = X25519Exchange.ecdh(priv, pub1)
        val s2 = X25519Exchange.ecdh(priv, pub2)

        assertNotNull(s1)
        assertNotNull(s2)
        assertTrue(!s1!!.contentEquals(s2!!) || pub1.contentEquals(pub2))
    }

    @Test
    fun `claves de tamaño incorrecto se rechazan sin crashear`() {
        val seed = ByteArray(32).also { rng.nextBytes(it) }
        val priv = X25519Exchange.derivePrivateKeyFromSeed(seed)

        assertNull(X25519Exchange.ecdh(priv, ByteArray(16)))
        assertNull(X25519Exchange.ecdh(ByteArray(31), ByteArray(32)))
    }

    @Test
    fun `la clave pública X25519 no es la Ed25519`() {
        val seed = ByteArray(32) { (it * 13).toByte() }
        val priv = X25519Exchange.derivePrivateKeyFromSeed(seed)
        val xPub = X25519Exchange.publicKeyFromPrivate(priv)

        // La clave pública X25519 no puede ser la semilla ni derivarse
        // de datos públicos: es distinta de la Ed25519 generada de la misma semilla
        val ed25519 = Ed25519KeyGenerator.generateFromSeed(seed)
        assertTrue(!xPub.contentEquals(ed25519.publicKeyBytes))
    }
}
