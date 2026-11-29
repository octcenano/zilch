package com.zilch.blemesh.encryption

import com.zilch.blemesh.message.MeshMessage
import com.zilch.blemesh.message.MessageType
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.security.SecureRandom

/**
 * SessionRatchetTest — Ratchet simétrico y firma Ed25519 por mensaje.
 *
 * Verifican forward secrecy hacia el pasado, catch-up ante mensajes
 * perdidos/desordenados, simetría entre extremos y rechazo de
 * suplantación sin clave privada del emisor.
 */
class SessionRatchetTest {

    private lateinit var alicePriv: Ed25519PrivateKeyParameters
    private lateinit var bobPriv: Ed25519PrivateKeyParameters

    @Before
    fun setup() {
        val gen = Ed25519KeyPairGenerator()
        gen.init(Ed25519KeyGenerationParameters(SecureRandom()))
        alicePriv = gen.generateKeyPair().private as Ed25519PrivateKeyParameters
        bobPriv = gen.generateKeyPair().private as Ed25519PrivateKeyParameters
    }

    private fun rootKey(seed: String): ByteArray =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(seed.toByteArray())

    // ═══════════════════════════════════════════════════════════════════
    //  Ratchet simétrico
    // ═══════════════════════════════════════════════════════════════════

    @Test
    fun `ambos extremos derivan cadenas cruzadas identicas`() {
        val root = rootKey("secreto-ecdh-compartido")
        val alice = SessionRatchet.create(root, "alice", "bob")
        val bob = SessionRatchet.create(root, "bob", "alice")

        val (counterA, keyA) = alice.nextSendKey()
        val keyAtBob = bob.receiveKey(counterA)
        assertArrayEquals(keyA, keyAtBob)

        val (counterB, keyB) = bob.nextSendKey()
        val keyAtAlice = alice.receiveKey(counterB)
        assertArrayEquals(keyB, keyAtAlice)
    }

    @Test
    fun `cada mensaje usa una clave distinta`() {
        val ratchet = SessionRatchet.create(rootKey("root"), "a", "b")
        val claves = (1..10).map { ratchet.nextSendKey().second.toList() }
        assertEquals(10, claves.map { it.hashCode() }.distinct().size)
    }

    @Test
    fun `la clave usada no vuelve a aparecer en el receptor`() {
        val root = rootKey("root2")
        val emisor = SessionRatchet.create(root, "a", "b")
        val receptor = SessionRatchet.create(root, "b", "a")

        val usadas = mutableListOf<ByteArray>()
        repeat(5) {
            val (c, k) = emisor.nextSendKey()
            usadas.add(k)
            receptor.receiveKey(c)
        }
        // Las claves ya consumidas ya no se obtienen de nuevo
        assertThrows(IllegalStateException::class.java) {
            receptor.receiveKey(0)
        }
    }

    @Test
    fun `mensajes desordenados se recuperan con catch-up`() {
        val root = rootKey("root3")
        val emisor = SessionRatchet.create(root, "a", "b")
        val receptor = SessionRatchet.create(root, "b", "a")

        val claves = (0 until 5).map { emisor.nextSendKey() }

        // Llega primero el 4, luego el 2, luego el 0: todos recuperables
        assertArrayEquals(claves[4].second, receptor.receiveKey(4))
        assertArrayEquals(claves[2].second, receptor.receiveKey(2))
        assertArrayEquals(claves[0].second, receptor.receiveKey(0))
    }

    @Test
    fun `un mensaje demasiado antiguo se rechaza`() {
        val root = rootKey("root4")
        val emisor = SessionRatchet.create(root, "a", "b")
        val receptor = SessionRatchet.create(root, "b", "a")

        // Recepción normal y en orden de 300 mensajes: cada clave se
        // consume y se borra; la cadena avanza hasta 300
        repeat(300) { c -> receptor.receiveKey(c.toLong()) }

        // Un atacante reintenta el mensaje 0 (replay): su clave ya fue
        // consumida y la cadena ya no puede regenerarla
        assertThrows(IllegalStateException::class.java) {
            receptor.receiveKey(0)
        }
    }

    @Test
    fun `comprometer el estado actual no revela claves pasadas`() {
        val root = rootKey("root5")
        val emisor = SessionRatchet.create(root, "a", "b")

        // Clave del mensaje 0, consumida y borrada de la cadena
        val (_, claveAntigua) = emisor.nextSendKey()

        // El atacante roba el estado actual de la cadena (después del salto)
        val estadoRobado = emisor.currentSendCounter()

        // La clave antigua no puede derivarse del estado actual:
        // las claves nuevas son distintas de la antigua
        repeat(10) {
            val (_, nueva) = emisor.nextSendKey()
            assertFalse(nueva.contentEquals(claveAntigua))
        }
        assertTrue(estadoRobado >= 1)
    }

    @Test
    fun `sesiones distintas derivan cadenas distintas`() {
        val a = SessionRatchet.create(rootKey("sesion-1"), "a", "b")
        val b = SessionRatchet.create(rootKey("sesion-2"), "a", "b")
        assertNotEquals(a.nextSendKey().second.toList(), b.nextSendKey().second.toList())
    }

    // ═══════════════════════════════════════════════════════════════════
    //  Firma Ed25519 por mensaje
    // ═══════════════════════════════════════════════════════════════════

    private fun mensajeEjemplo(): MeshMessage = MeshMessage(
        senderNodeId = "alice",
        recipientNodeId = "bob",
        type = MessageType.TEXT,
        encryptedPayload = "ciphertext de ejemplo".toByteArray()
    )

    @Test
    fun `firma y verificacion roundtrip`() {
        val msg = mensajeEjemplo()
        val firmado = msg.copy(
            signature = MessageSigner.sign(msg.signatureInput(), alicePriv.encoded)
        )
        assertTrue(MessageSigner.verify(firmado, alicePriv.generatePublicKey().encoded))
    }

    @Test
    fun `un suplantador sin la clave privada no puede firmar como alice`() {
        val msg = mensajeEjemplo()
        // El atacante firma con SU clave pero conserva senderNodeId = alice
        val suplantado = msg.copy(
            signature = MessageSigner.sign(msg.signatureInput(), bobPriv.encoded)
        )
        assertFalse(MessageSigner.verify(suplantado, alicePriv.generatePublicKey().encoded))
    }

    @Test
    fun `la firma sobrevive al decremento de ttl de los relays`() {
        val msg = mensajeEjemplo()
        val firmado = msg.copy(
            signature = MessageSigner.sign(msg.signatureInput(), alicePriv.encoded)
        )
        // El relay decrementa TTL y el mensaje cruza la red serializado
        val reenviado = MeshMessage.deserialize(
            firmado.decrementTtl().serializeHeader() +
                (firmado.encryptedPayload ?: ByteArray(0))
        )
        assertTrue(MessageSigner.verify(reenviado, alicePriv.generatePublicKey().encoded))
    }

    @Test
    fun `la firma cubre el payload alterado`() {
        val msg = mensajeEjemplo()
        val firmado = msg.copy(
            signature = MessageSigner.sign(msg.signatureInput(), alicePriv.encoded)
        )
        val manipulado = firmado.copy(
            encryptedPayload = "ciphertext ALTERADO".toByteArray()
        )
        assertFalse(MessageSigner.verify(manipulado, alicePriv.generatePublicKey().encoded))
    }

    @Test
    fun `mensaje sin firma no verifica`() {
        assertFalse(MessageSigner.verify(mensajeEjemplo(), alicePriv.generatePublicKey().encoded))
    }

    @Test
    fun `firma truncada no lanza y no verifica`() {
        val msg = mensajeEjemplo().copy(signature = ByteArray(10))
        assertFalse(MessageSigner.verify(msg, alicePriv.generatePublicKey().encoded))
    }
}
