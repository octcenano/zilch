package com.zilch.blemesh.message

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pruebas de la cabecera de mensaje mesh: roundtrip de
 * serialización/deserialización y degradación segura de tipos
 * desconocidos (compatibilidad forward entre versiones).
 */
class MeshMessageTest {

    private fun sample(type: MessageType = MessageType.TEXT, recipient: String? = "peer123") =
        MeshMessage(
            senderNodeId = "senderNode",
            recipientNodeId = recipient,
            ttl = 3,
            type = type,
            chunkIndex = 2,
            totalChunks = 5,
            encryptedPayload = byteArrayOf(1, 2, 3, 4, 5)
        )

    @Test
    fun `roundtrip serializar y deserializar conserva todos los campos`() {
        val original = sample(type = MessageType.AUDIO)

        val wire = original.serializeHeader() + original.encryptedPayload!!
        val parsed = MeshMessage.deserialize(wire)

        assertEquals(original.messageId, parsed.messageId)
        assertEquals(original.senderNodeId, parsed.senderNodeId)
        assertEquals(original.recipientNodeId, parsed.recipientNodeId)
        assertEquals(original.timestamp, parsed.timestamp)
        assertEquals(original.ttl, parsed.ttl)
        assertEquals(original.type, parsed.type)
        assertEquals(original.chunkIndex, parsed.chunkIndex)
        assertEquals(original.totalChunks, parsed.totalChunks)
        assertTrue(original.encryptedPayload!!.contentEquals(parsed.encryptedPayload!!))
    }

    @Test
    fun `un mensaje sin destinatario serializa como broadcast`() {
        val parsed = MeshMessage.deserialize(sample(recipient = null).serializeHeader() + byteArrayOf(9))

        assertNull(parsed.recipientNodeId)
    }

    @Test
    fun `un tipo desconocido de una versión futura degrada a TEXT sin romper`() {
        val original = sample()
        val header = original.serializeHeader()

        // Posición del byte de tipo: marcador v2 (2 bytes) + ids + timestamp + ttl
        val typeOffset = 2 +
                4 + original.messageId.length +
                4 + original.senderNodeId.length +
                4 + (original.recipientNodeId ?: "").length +
                8 + 1
        assertTrue(header[typeOffset].toInt() == MessageType.TEXT.ordinal)

        // Un nodo con una versión futura que use el ordinal 99
        val future = header.copyOf().also { it[typeOffset] = 99 }
        val parsed = MeshMessage.deserialize(future + byteArrayOf(1))

        assertEquals(MessageType.TEXT, parsed.type)
    }

    @Test
    fun `los ordinales de tipos existentes no cambian al añadir AUDIO`() {
        // La compatibilidad del wire format depende de que TEXT siga siendo 0
        assertEquals(0, MessageType.TEXT.ordinal)
        assertEquals(7, MessageType.AUDIO.ordinal)
    }

    @Test
    fun `dos mensajes con el mismo id son iguales (deduplicación)`() {
        val a = sample()
        val b = a.copy(encryptedPayload = byteArrayOf(9, 9))

        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun `decrementar ttl produce copia y el original no muta`() {
        val original = sample()
        val decremented = original.decrementTtl()

        assertEquals(original.ttl - 1, decremented.ttl)
        assertEquals(3, original.ttl)
    }

    @Test
    fun `los flags de fragmentación se calculan bien`() {
        val single = sample().copy(totalChunks = 1, chunkIndex = 0)
        val first = sample().copy(chunkIndex = 0)
        val last = sample().copy(chunkIndex = 4)

        assertTrue(!single.isFragmented && single.isFirstChunk && single.isLastChunk)
        assertTrue(first.isFragmented && first.isFirstChunk && !first.isLastChunk)
        assertTrue(last.isFragmented && last.isLastChunk && !last.isFirstChunk)
    }
}
