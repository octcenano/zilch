package com.zilch.blemesh.encryption

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * Tests para SessionKeyRatchet con claves deterministas por contador.
 *
 * Usa los vectores RFC 8032 §7.1 para las identidades de A y B:
 * - seed1 → pub1
 * - seed2 → pub2
 */
class SessionKeyRatchetTest {

    companion object {
        private val SEED_A = hexToBytes(
            "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"
        )
        private val PUB_A = hexToBytes(
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
        )
        private val SEED_B = hexToBytes(
            "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb"
        )
        private val PUB_B = hexToBytes(
            "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c"
        )

        private fun hexToBytes(hex: String): ByteArray =
            hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    private lateinit var ratchetA: SessionKeyRatchet
    private lateinit var ratchetB: SessionKeyRatchet

    @Before
    fun setUp() {
        ratchetA = SessionKeyRatchet(PUB_A, PUB_B, SEED_A, "nodeA", "nodeB")
        ratchetB = SessionKeyRatchet(PUB_B, PUB_A, SEED_B, "nodeB", "nodeA")
    }

    @Test
    fun `roundtrip A cifra y B descifra`() {
        val plaintext = "Hola desde A".toByteArray()

        val result = ratchetA.encrypt(plaintext)
        val decrypted = ratchetB.decrypt(result)

        assertArrayEquals(plaintext, decrypted)
    }

    @Test
    fun `roundtrip en ambas direcciones`() {
        val msgA = "A→B #1".toByteArray()
        val msgB = "B→A #1".toByteArray()

        val decryptedAtB = ratchetB.decrypt(ratchetA.encrypt(msgA))
        val decryptedAtA = ratchetA.decrypt(ratchetB.encrypt(msgB))

        assertArrayEquals(msgA, decryptedAtB)
        assertArrayEquals(msgB, decryptedAtA)
    }

    @Test
    fun `varios mensajes seguidos en ambas direcciones`() {
        for (i in 1..10) {
            val plaintext = "mensaje-$i".toByteArray()
            assertArrayEquals(plaintext, ratchetB.decrypt(ratchetA.encrypt(plaintext)))
            assertArrayEquals(plaintext, ratchetA.decrypt(ratchetB.encrypt(plaintext)))
        }
    }

    @Test
    fun `nonce no se reutiliza entre mensajes de la misma direccion`() {
        val n1 = ratchetA.encrypt("uno".toByteArray()).nonce
        val n2 = ratchetA.encrypt("dos".toByteArray()).nonce

        assertFalse(n1.contentEquals(n2))
    }

    @Test
    fun `replay del mismo mensaje es rechazado`() {
        val result = ratchetA.encrypt("solo una vez".toByteArray())
        ratchetB.decrypt(result)

        try {
            ratchetB.decrypt(result)
            fail("Se esperaba SecurityException por replay")
        } catch (e: SecurityException) {
            assertTrue(e.message!!.contains("Replay"))
        }
    }

    @Test
    fun `un mensaje perdido NO desincroniza la sesion`() {
        val r1 = ratchetA.encrypt("msg-1".toByteArray())
        val r2 = ratchetA.encrypt("msg-2".toByteArray())
        val r3 = ratchetA.encrypt("msg-3".toByteArray())

        // Se pierde r1 y r2; llega solo r3
        assertArrayEquals("msg-3".toByteArray(), ratchetB.decrypt(r3))

        // Y r1 puede llegar tarde y descifrarse igualmente
        assertArrayEquals("msg-1".toByteArray(), ratchetB.decrypt(r1))
        assertArrayEquals("msg-2".toByteArray(), ratchetB.decrypt(r2))
    }

    @Test
    fun `serializacion roundtrip de EncryptedResult`() {
        val result = ratchetA.encrypt("payload serializado".toByteArray())
        val parsed = SessionKeyRatchet.EncryptedResult.fromBytes(result.toBytes())

        assertEquals(result.counter, parsed.counter)
        assertArrayEquals(result.nonce, parsed.nonce)
        assertEquals(result.keyId, parsed.keyId)
        assertArrayEquals(result.ciphertext, parsed.ciphertext)
    }

    @Test
    fun `la manipulacion del ciphertext falla la verificacion GCM`() {
        val result = ratchetA.encrypt("integridad".toByteArray())
        val tampered = SessionKeyRatchet.EncryptedResult(
            ciphertext = result.ciphertext.clone().also { it[0] = (it[0].toInt() xor 0x01).toByte() },
            nonce = result.nonce,
            counter = result.counter,
            keyId = result.keyId
        )

        try {
            ratchetB.decrypt(tampered)
            fail("Se esperaba excepción por manipulación del ciphertext")
        } catch (_: Exception) {
            // GCM AEADBadTagException u otra: el mensaje NO se descifra
        }
    }

    @Test
    fun `ratchetSession renueva la sesion y mantiene la simetria`() {
        val old = ratchetA.encrypt("antes del ratchet".toByteArray())

        ratchetA.ratchetSession()
        ratchetB.ratchetSession()

        val newMsg = ratchetA.encrypt("después del ratchet".toByteArray())
        assertArrayEquals("después del ratchet".toByteArray(), ratchetB.decrypt(newMsg))

        // La clave nueva no puede descifrar mensajes de la sesión anterior:
        // ratchetB ya no tiene las claves de la sesión vieja
        try {
            ratchetB.decrypt(old)
            fail("Un mensaje de la sesión anterior no debería descifrarse tras el ratchet")
        } catch (_: Exception) {
            // Esperado: rootKey renovada → clave de mensaje distinta
        }
    }

    @Test
    fun `claves derivadas difieren por direccion`() {
        val aToB = ratchetA.encrypt("dirección A→B".toByteArray())
        val bToA = ratchetB.encrypt("dirección B→A".toByteArray())

        // Ambos usan counter 0 pero roles distintos → nonces distintos
        assertNotEquals(aToB.nonce.contentToString(), bToA.nonce.contentToString())
        assertFalse(aToB.nonce.contentEquals(bToA.nonce))
    }
}
