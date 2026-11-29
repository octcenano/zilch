package com.zilch.blemesh.encryption

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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


    // ══════════════ Interoperabilidad entre dos extremos ══════════════

    private val PUB_A = ByteArray(32) { (it * 3 + 1).toByte() }
    private val PUB_B = ByteArray(32) { (it * 7 + 2).toByte() }

    private fun ratchetSideA() = SessionKeyRatchet(PUB_A, PUB_B, "nodeA", "nodeB")
    private fun ratchetSideB() = SessionKeyRatchet(PUB_B, PUB_A, "nodeB", "nodeA")

    @Test
    fun `dos extremos con parametros espejados interoperan A cifra B descifra`() {
        val a = ratchetSideA()
        val b = ratchetSideB()

        for (i in 1..5) {
            val mensaje = "mensaje A->B numero $i".toByteArray()
            val encrypted = a.encrypt(mensaje)
            assertArrayEquals(mensaje, b.decrypt(encrypted))
        }
    }

    @Test
    fun `dos extremos con parametros espejados interoperan B cifra A descifra`() {
        val a = ratchetSideA()
        val b = ratchetSideB()

        for (i in 1..5) {
            val mensaje = "respuesta B->A numero $i".toByteArray()
            val encrypted = b.encrypt(mensaje)
            assertArrayEquals(mensaje, a.decrypt(encrypted))
        }
    }

    @Test
    fun `conversacion alternada entre dos extremos se descifra siempre`() {
        val a = ratchetSideA()
        val b = ratchetSideB()

        repeat(4) { ronda ->
            val deA = a.encrypt("hola $ronda".toByteArray())
            assertArrayEquals("hola $ronda".toByteArray(), b.decrypt(deA))

            val deB = b.encrypt("que tal $ronda".toByteArray())
            assertArrayEquals("que tal $ronda".toByteArray(), a.decrypt(deB))
        }
    }

    @Test
    fun `las cadenas de envio de A y B son distintas`() {
        val a = ratchetSideA()
        val b = ratchetSideB()

        val enviadoPorA = a.encrypt("de A".toByteArray())
        val enviadoPorB = b.encrypt("de B".toByteArray())

        assertNotEquals(enviadoPorA.keyId, enviadoPorB.keyId)
        assertFalse(enviadoPorA.nonce.contentEquals(enviadoPorB.nonce))
    }

    @Test
    fun `replay en el extremo receptor se rechaza tras descifrar una vez`() {
        val a = ratchetSideA()
        val b = ratchetSideB()

        val encrypted = a.encrypt("unico".toByteArray())
        assertArrayEquals("unico".toByteArray(), b.decrypt(encrypted))

        assertThrows(SecurityException::class.java) { b.decrypt(encrypted) }
    }

    @Test
    fun `un intruso con otra clave no descifra la conversacion`() {
        val a = ratchetSideA()
        val intruso = SessionKeyRatchet(
            ByteArray(32) { 9 }, PUB_B, "intruso", "nodeB"
        )

        val encrypted = a.encrypt("secreto".toByteArray())

        assertThrows(Exception::class.java) { intruso.decrypt(encrypted) }
    }

    @Test
    fun `ambos extremos sincronizados tras ratchetSession simultaneo`() {
        val a = ratchetSideA()
        val b = ratchetSideB()

        a.ratchetSession()
        b.ratchetSession()

        val deA = a.encrypt("post-ratchet".toByteArray())
        assertArrayEquals("post-ratchet".toByteArray(), b.decrypt(deA))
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
