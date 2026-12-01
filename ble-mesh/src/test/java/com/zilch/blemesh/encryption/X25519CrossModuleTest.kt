package com.zilch.blemesh.encryption

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.security.SecureRandom

/**
 * Vectores oficiales RFC 7748 §6.1 y comprobación cruzada entre las DOS
 * implementaciones X25519 del proyecto (X25519Ecdh en ble-mesh y
 * X25519Exchange en crypto-engine): si una diverge, la suite falla.
 * Cierra la vigilancia de duplicación criptográfica (P-07).
 */
class X25519CrossModuleTest {

    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun `vector oficial del acuerdo Alice-Bob`() {
        val alicePriv = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val bobPub = hex("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f")
        val expected = hex("4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742")

        assertArrayEquals(expected, X25519Ecdh.agreement(alicePriv, bobPub))
    }

    @Test
    fun `la clave publica derivada coincide con la del RFC`() {
        val alicePriv = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val expectedPub = hex("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a")

        assertArrayEquals(expectedPub, X25519Ecdh.publicKey(alicePriv))
    }

    @Test
    fun `X25519Ecdh y X25519Exchange producen el mismo secreto para el mismo par`() {
        val rng = SecureRandom()
        val privA = ByteArray(32).also { rng.nextBytes(it) }
        val privB = ByteArray(32).also { rng.nextBytes(it) }
        val pubA = X25519Ecdh.publicKey(privA)!!
        val pubB = X25519Ecdh.publicKey(privB)!!

        val local = X25519Ecdh.agreement(privA, pubB)
        val engine = com.zilch.crypto.keys.X25519Exchange.ecdh(privA, pubB)

        assertNotNull(local)
        assertNotNull(engine)
        assertEquals(32, engine!!.size)
        assertArrayEquals(local!!, engine)
    }

    @Test
    fun `el acuerdo all-zero y las claves malformadas se rechazan`() {
        assertNull(X25519Ecdh.agreement(ByteArray(32) { 1 }, ByteArray(32)))
        assertNull(X25519Ecdh.agreement(ByteArray(31) { 1 }, ByteArray(32) { 2 }))
    }
}
