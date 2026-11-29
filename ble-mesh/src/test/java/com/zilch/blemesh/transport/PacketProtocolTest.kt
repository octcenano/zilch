package com.zilch.blemesh.transport

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PacketProtocolTest — Framing común a todos los transportes.
 *
 * Verifican integridad (CRC32), rechazo de basura sin lanzar,
 * fragmentación/reensamblado desordenado, duplicados, límites y
 * reanudación tras interrupción. SIMULACIONES JVM del protocolo:
 * el medio físico se sustituye por paso directo de arrays.
 */
class PacketProtocolTest {

    // ═════════════════════════════════════════════════════════════════
    //  Framing e integridad
    // ═════════════════════════════════════════════════════════════════

    @Test
    fun `trama simple roundtrip con crc valido`() {
        val payload = "hola sin wifi".toByteArray()
        val framed = PacketProtocol.frameSingle(payload)
        val parsed = PacketProtocol.parse(framed)

        assertNotNull(parsed)
        assertArrayEquals(payload, parsed!!.payload)
        assertEquals(1, parsed.fragCount)
        assertEquals(0, parsed.fragIndex)
    }

    @Test
    fun `un bit corrompido invalida el crc y la trama se descarta`() {
        val framed = PacketProtocol.frameSingle("datos".toByteArray())
        framed[PacketProtocol.HEADER_SIZE] = (framed[PacketProtocol.HEADER_SIZE].toInt() xor 0x40).toByte()
        assertNull(PacketProtocol.parse(framed))
    }

    @Test
    fun `crc manipulado invalida la trama`() {
        val framed = PacketProtocol.frameSingle("datos".toByteArray())
        framed[framed.size - 1] = (framed[framed.size - 1].toInt() xor 1).toByte()
        assertNull(PacketProtocol.parse(framed))
    }

    @Test
    fun `basura aleatoria del medio nunca lanza`() {
        val rnd = java.util.Random(42)
        repeat(200) {
            val size = rnd.nextInt(80)
            val blob = ByteArray(size)
            rnd.nextBytes(blob)
            PacketProtocol.parse(blob) // solo debe devolver null, no lanzar
        }
    }

    @Test
    fun `truncada y vacia se rechazan`() {
        val framed = PacketProtocol.frameSingle("x".toByteArray())
        assertNull(PacketProtocol.parse(framed.copyOfRange(0, framed.size - 3)))
        assertNull(PacketProtocol.parse(ByteArray(0)))
    }

    @Test
    fun `version futura se rechaza sin lanzar`() {
        val framed = PacketProtocol.frameSingle("x".toByteArray())
        framed[2] = 99
        assertNull(PacketProtocol.parse(framed))
    }

    // ═════════════════════════════════════════════════════════════════
    //  Fragmentación y reensamblado
    // ═════════════════════════════════════════════════════════════════

    private fun mensaje(size: Int): ByteArray =
        ByteArray(size) { (it % 251).toByte() }

    @Test
    fun `mensaje grande se fragmenta y reensambla integro`() {
        val data = mensaje(50_000)
        val msgId = PacketProtocol.newMessageId()
        val frames = PacketProtocol.fragment(msgId, data, 1_000)
        assertTrue(frames.size > 1)

        val reassembler = Reassembler()
        var resultado: ByteArray? = null
        frames.forEach { f ->
            reassembler.offer(PacketProtocol.parse(f)!!)?.let { resultado = it }
        }
        assertArrayEquals(data, resultado)
    }

    @Test
    fun `fragmentos fuera de orden se reensamblan igual`() {
        val data = mensaje(5_000)
        val frames = PacketProtocol.fragment(PacketProtocol.newMessageId(), data, 512)

        val reassembler = Reassembler()
        var resultado: ByteArray? = null
        frames.reversed().forEach { f ->
            reassembler.offer(PacketProtocol.parse(f)!!)?.let { resultado = it }
        }
        assertArrayEquals(data, resultado)
    }

    @Test
    fun `fragmento duplicado no corrompe el reensamblado`() {
        val data = mensaje(2_000)
        val frames = PacketProtocol.fragment(PacketProtocol.newMessageId(), data, 512)

        val reassembler = Reassembler()
        var resultado: ByteArray? = null
        // Cada fragmento llega dos veces (mesh con rutas múltiples)
        (frames + frames).forEach { f ->
            reassembler.offer(PacketProtocol.parse(f)!!)?.let { resultado = it }
        }
        assertArrayEquals(data, resultado)
    }

    @Test
    fun `transferencia interrumpida se reanuda con los fragmentos que faltan`() {
        val data = mensaje(4_096)
        val msgId = PacketProtocol.newMessageId()
        val frames = PacketProtocol.fragment(msgId, data, 512)
        val idHex = PacketProtocol.msgIdHex(msgId)

        val reassembler = Reassembler()
        // Llegan los 3 primeros y se interrumpe
        frames.take(3).forEach { reassembler.offer(PacketProtocol.parse(it)!!) }
        assertNotNull(reassembler.missingFragments(idHex))

        val missing = reassembler.missingFragments(idHex)!!
        assertEquals(frames.size - 3, missing.size)

        // Solo se reenvían los que faltan (reanudación, no repetición)
        var resultado: ByteArray? = null
        missing.forEach { i ->
            reassembler.offer(PacketProtocol.parse(frames[i])!!)?.let { resultado = it }
        }
        assertArrayEquals(data, resultado)
    }

    @Test
    fun `los limites de memoria bloquean transferencias gigantes`() {
        val reassembler = Reassembler(maxBytesPerTransfer = 1_000)
        val frame = PacketProtocol.parse(
            PacketProtocol.frame(PacketProtocol.newMessageId(), 0, 2, ByteArray(900))
        )!!
        assertNull(reassembler.offer(frame))
        assertEquals(0, reassembler.inProgressCount)
    }

    @Test
    fun `abort libera la transferencia y el progreso`() {
        val frames = PacketProtocol.fragment(PacketProtocol.newMessageId(), mensaje(1_500), 512)
        val idHex = PacketProtocol.msgIdHex(
            PacketProtocol.parse(frames[0])!!.msgId
        )
        val reassembler = Reassembler()
        frames.take(2).forEach { reassembler.offer(PacketProtocol.parse(it)!!) }
        assertEquals(1, reassembler.inProgressCount)

        assertTrue(reassembler.abort(idHex))
        assertEquals(0, reassembler.inProgressCount)
        assertNull(reassembler.missingFragments(idHex))
    }
}
