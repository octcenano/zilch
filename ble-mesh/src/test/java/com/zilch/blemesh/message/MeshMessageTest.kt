package com.zilch.blemesh.message

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MeshMessageTest {

    @Test
    fun `el header se serializa y deserializa con el nonce PoW`() {
        val message = MeshMessage(
            senderNodeId = "node-emisor-1234",
            recipientNodeId = "node-receptor-5678",
            type = MessageType.TEXT,
            totalChunks = 3,
            chunkIndex = 1,
            encryptedPayload = byteArrayOf(1, 2, 3, 4, 5),
            powNonce = 987654321L
        )

        val header = message.serializeHeader()
        val wire = header + message.encryptedPayload!!
        val decoded = MeshMessage.deserialize(wire)

        assertEquals(message.messageId, decoded.messageId)
        assertEquals(message.senderNodeId, decoded.senderNodeId)
        assertEquals(message.recipientNodeId, decoded.recipientNodeId)
        assertEquals(message.timestamp, decoded.timestamp)
        assertEquals(message.type, decoded.type)
        assertEquals(message.chunkIndex, decoded.chunkIndex)
        assertEquals(message.totalChunks, decoded.totalChunks)
        assertEquals(message.powNonce, decoded.powNonce)
        assertTrue(decoded.encryptedPayload!!.contentEquals(message.encryptedPayload!!))
    }

    @Test
    fun `el challenge del PoW liga el mensaje a su id y timestamp`() {
        val message = MeshMessage(
            senderNodeId = "a",
            recipientNodeId = "b",
            powNonce = 7L
        )
        val challenge = message.powChallenge()

        assertEquals(message.messageId.toByteArray(Charsets.UTF_8).size + 8, challenge.size)
        val timestamp = java.nio.ByteBuffer.wrap(
            challenge.copyOfRange(challenge.size - 8, challenge.size)
        ).long
        assertEquals(message.timestamp, timestamp)
    }
}
