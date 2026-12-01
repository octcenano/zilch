package com.zilch.crypto.keys

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * Vectores oficiales RFC 7748 §6.1: verifican que la primitiva X25519 de
 * crypto-engine produce EXACTAMENTE los secretos publicados en el RFC.
 */
class X25519Rfc7748VectorTest {

    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun `vector oficial del acuerdo Alice-Bob`() {
        val alicePriv = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val alicePub = hex("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a")
        val bobPriv = hex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        val bobPub = hex("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f")
        val expected = hex("4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742")

        val sharedAB = X25519Exchange.ecdh(alicePriv, bobPub)
        val sharedBA = X25519Exchange.ecdh(bobPriv, alicePub)

        assertNotNull(sharedAB)
        assertArrayEquals(expected, sharedAB)
        assertArrayEquals(expected, sharedBA)
    }

    @Test
    fun `la clave publica derivada coincide con la del RFC`() {
        val alicePriv = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val expectedPub = hex("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a")

        assertArrayEquals(expectedPub, X25519Exchange.publicKeyFromPrivate(alicePriv))
    }

    @Test
    fun `la salida all-zero con punto de orden bajo se rechaza`() {
        val lowOrderPub = ByteArray(32)
        val priv = X25519Exchange.derivePrivateKeyFromSeed(ByteArray(32) { 9 })

        assertEquals(null, X25519Exchange.ecdh(priv, lowOrderPub))
    }
}
