package com.zilch.blemesh.encryption

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pruebas de seguridad del ratchet de sesión.
 *
 * Verifican: rotación de claves por mensaje (forward secrecy del
 * lado de envío), unicidad de nonces/contadores y protección
 * contra replay.
 */
class SessionKeyRatchetTest {

    private fun newRatchet(): SessionKeyRatchet {
        val pubLocal = ByteArray(32) { it.toByte() }
        val pubPeer = ByteArray(32) { (it + 55).toByte() }
        return SessionKeyRatchet(pubLocal, pubPeer, "localNode", "peerNode")
    }

    @Test
    fun `cada mensaje enviado usa una clave nueva`() {
        val ratchet = newRatchet()

        val m1 = ratchet.encrypt("uno".toByteArray())
        val m2 = ratchet.encrypt("dos".toByteArray())

        assertEquals(0L, m1.counter)
        assertEquals(1L, m2.counter)
        assertNotEquals(m1.keyId, m2.keyId)
        assertNotEquals(m1.nonce, m2.nonce)
        assertTrue(m1.ciphertext.contentEquals(m2.ciphertext) == false)
    }

    @Test
    fun `la nonce derivada depende del contador`() {
        val ratchet = newRatchet()

        val nonces = (0 until 10).map { ratchet.encrypt("m".toByteArray()).nonce }

        assertEquals(nonces.size, nonces.toSet().size)
    }

    @Test
    fun `descifrar el mismo mensaje dos veces dispara protección anti-replay`() {
        val ratchet = newRatchet()
        val encrypted = ratchet.encrypt("único".toByteArray())

        // El primer intento falla por GCM (el receptor usa otra cadena de claves),
        // pero el nonce queda registrado como visto.
        assertThrows(Exception::class.java) { ratchet.decrypt(encrypted) }

        // El segundo intento del MISMO mensaje se rechaza como replay
        assertThrows(SecurityException::class.java) { ratchet.decrypt(encrypted) }
    }

    @Test
    fun `tras ratchetSession los mensajes antiguos ya no se pueden descifrar`() {
        val ratchet = newRatchet()
        val antiguo = ratchet.encrypt("mensaje del pasado".toByteArray())

        ratchet.ratchetSession()

        // La clave de recepción cambió: el mensaje antiguo ya no abre
        assertThrows(Exception::class.java) { ratchet.decrypt(antiguo) }
    }

    @Test
    fun `el contador se resetea tras un ratchet completo`() {
        val ratchet = newRatchet()
        ratchet.encrypt("a".toByteArray())
        ratchet.encrypt("b".toByteArray())

        ratchet.ratchetSession()

        val nuevo = ratchet.encrypt("c".toByteArray())
        assertEquals(0L, nuevo.counter)
    }

    @Test
    fun `la serialización de EncryptedResult es estable`() {
        val ratchet = newRatchet()
        val encrypted = ratchet.encrypt("serial".toByteArray())

        val parsed = SessionKeyRatchet.EncryptedResult.fromBytes(encrypted.toBytes())

        assertEquals(encrypted.counter, parsed.counter)
        assertTrue(encrypted.nonce.contentEquals(parsed.nonce))
        assertTrue(encrypted.ciphertext.contentEquals(parsed.ciphertext))
    }
}
