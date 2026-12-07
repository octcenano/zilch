package com.zilch.blemesh.encryption

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.security.GeneralSecurityException

/**
 * Vectores de test tomados de RFC 8032 §7.1 (claves Ed25519) y
 * verificados con una implementación independiente de RFC 7748.
 */
class X25519AgreementTest {

    private fun hex(s: String): ByteArray =
        s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun ByteArray.toHex(): String =
        joinToString("") { String.format("%02x", it) }

    // RFC 8032 §7.1 TEST 1
    private val seed1 = hex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
    private val pub1 = hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")

    // RFC 8032 §7.1 TEST 2
    private val seed2 = hex("4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb")
    private val pub2 = hex("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c")

    @Test
    fun `convierte clave pública Ed25519 a coordenada u de Montgomery`() {
        val u1 = X25519Agreement.montgomeryUFromEd25519Public(pub1)
        assertEquals(
            "d85e07ec22b0ad881537c2f44d662d1a143cf830c57aca4305d85c7a90f6b62e",
            u1.toHex()
        )

        val u2 = X25519Agreement.montgomeryUFromEd25519Public(pub2)
        assertEquals(
            "25c704c594b88afc00a76b69d1ed2b984d7e22550f3ed0802d04fbcd07d38d47",
            u2.toHex()
        )
    }

    @Test
    fun `el acuerdo ECDH produce el mismo secreto en ambos extremos`() {
        val expected = "5166f24a6918368e2af831a4affadd97af0ac326bdf143596c045967cc00230e"

        val sharedA = X25519Agreement.sharedSecret(
            X25519Agreement.scalarFromEd25519Seed(seed1),
            X25519Agreement.montgomeryUFromEd25519Public(pub2)
        )
        val sharedB = X25519Agreement.sharedSecret(
            X25519Agreement.scalarFromEd25519Seed(seed2),
            X25519Agreement.montgomeryUFromEd25519Public(pub1)
        )

        assertEquals(expected, sharedA.toHex())
        assertArrayEquals(sharedA, sharedB)
    }

    @Test
    fun `el escalar X25519 derivado de la semilla está clampado`() {
        val scalar = X25519Agreement.scalarFromEd25519Seed(seed1)
        assertEquals(32, scalar.size)
        assertEquals(0, (scalar[0].toInt() and 0xFF) and 7)
        assertEquals(64, (scalar[31].toInt() and 0xFF) and 192)
        assertEquals(0, (scalar[31].toInt() and 0xFF) and 128)
    }

    @Test
    fun `rechaza puntos de orden pequeño`() {
        val scalar = X25519Agreement.scalarFromEd25519Seed(seed1)
        val zeroU = ByteArray(32)
        assertThrows(GeneralSecurityException::class.java) {
            X25519Agreement.sharedSecret(scalar, zeroU)
        }
    }

    @Test
    fun `el orden canónico de ids es simétrico`() {
        assertEquals(
            X25519Agreement.canonicalOrder("bbb", "aaa"),
            X25519Agreement.canonicalOrder("aaa", "bbb")
        )
        assertEquals("aaa" to "bbb", X25519Agreement.canonicalOrder("bbb", "aaa"))
    }
}
