package com.zilch.blemesh.message

import com.zilch.blemesh.config.BleConfig
import com.zilch.blemesh.exception.BleMeshException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * Pruebas de la fragmentación BLE: roundtrip, límites de MTU,
 * detección de chunks corruptos o incompletos.
 */
class MessageChunkerTest {

    private fun randomData(size: Int): ByteArray {
        val data = ByteArray(size)
        Random().nextBytes(data)
        return data
    }

    @Test
    fun `roundtrip de un mensaje que cabe en un chunk`() {
        val data = randomData(100)
        val chunks = MessageChunker.chunk(data, BleConfig.DESIRED_MTU)

        assertEquals(1, chunks.size)
        assertArrayEquals(data, MessageChunker.reassemble(chunks, data.size))
    }

    @Test
    fun `roundtrip de un mensaje grande multi-chunk`() {
        val data = randomData(10_000)
        val chunks = MessageChunker.chunk(data, BleConfig.DESIRED_MTU)

        assertTrue(chunks.size > 1)
        assertArrayEquals(data, MessageChunker.reassemble(chunks, data.size))
    }

    @Test
    fun `los chunks llegan desordenados y se reensamblan igual`() {
        val data = randomData(2_500)
        val chunks = MessageChunker.chunk(data, BleConfig.DESIRED_MTU)

        assertArrayEquals(data, MessageChunker.reassemble(chunks.shuffled(), data.size))
    }

    @Test
    fun `los chunks respetan el MTU`() {
        val data = randomData(5_000)
        val mtu = 200
        val chunks = MessageChunker.chunk(data, mtu)

        chunks.forEach { chunk ->
            assertTrue("Chunk de ${chunk.size}B excede el MTU $mtu", chunk.size <= mtu)
        }
    }

    @Test
    fun `los chunks que faltan se detectan`() {
        val data = randomData(3_000)
        val chunks = MessageChunker.chunk(data, BleConfig.DESIRED_MTU)

        val incomplete = chunks.dropLast(1)
        assertThrows(BleMeshException.MessageCorrupted::class.java) {
            MessageChunker.reassemble(incomplete, data.size)
        }
    }

    @Test
    fun `un chunk duplicado rompe el ensamblado por conteo`() {
        val data = randomData(1_500)
        val chunks = MessageChunker.chunk(data, BleConfig.DESIRED_MTU)

        assertThrows(BleMeshException.MessageCorrupted::class.java) {
            MessageChunker.reassemble(chunks + chunks.first(), data.size)
        }
    }

    @Test
    fun `un tamaño vacío lanza error`() {
        assertThrows(BleMeshException.MessageCorrupted::class.java) {
            MessageChunker.reassemble(emptyList())
        }
    }

    @Test
    fun `un MTU inválido se rechaza`() {
        assertThrows(IllegalArgumentException::class.java) {
            MessageChunker.chunk(randomData(100), 2)
        }
    }

    @Test
    fun `más de 255 chunks se rechaza en lugar de corromper`() {
        assertThrows(IllegalArgumentException::class.java) {
            MessageChunker.chunk(randomData(256 * 1_000), 1_000)
        }
    }

    @Test
    fun `roundtrip en el límite exacto del payload`() {
        val maxPayload = BleConfig.DESIRED_MTU - 3

        listOf(maxPayload - 1, maxPayload, maxPayload + 1).forEach { size ->
            val data = randomData(size)
            val chunks = MessageChunker.chunk(data, BleConfig.DESIRED_MTU)
            assertArrayEquals("Fallo con tamaño $size", data, MessageChunker.reassemble(chunks, size))
        }
    }
}
