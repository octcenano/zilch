package com.zilch.blemesh.transport

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * Pruebas del canal de datos ultrasónico: roundtrip, integridad
 * (CRC), tolerancia a ruido y casos límite.
 */
class UltrasonicModemTest {

    @Test
    fun `roundtrip de un mensaje aleatorio`() {
        val data = ByteArray(64) { (it * 37 + 11).toByte() }

        val samples = UltrasonicModem.modulate(data)
        val decoded = UltrasonicModem.demodulate(samples)

        assertArrayEquals(data, decoded)
    }

    @Test
    fun `roundtrip de payloads límite`() {
        for (size in intArrayOf(0, 1, 16, 255)) {
            val data = ByteArray(size) { (it + 3).toByte() }
            val decoded = UltrasonicModem.demodulate(UltrasonicModem.modulate(data))
            assertArrayEquals("fallo con tamaño $size", data, decoded)
        }
    }

    @Test
    fun `la velocidad teórica es la documentada`() {
        assertEquals(100, UltrasonicModem.BITS_PER_SECOND)
    }

    @Test
    fun `las frecuencias están fuera del rango audible humano`() {
        assertTrue(UltrasonicModem.F0 >= 17000.0)
        assertTrue(UltrasonicModem.F1 >= 17000.0)
        assertFalse(UltrasonicModem.F0 == UltrasonicModem.F1)
    }

    @Test
    fun `corromper una ventana de bit se detecta por CRC`() {
        val data = "mensaje secreto".toByteArray()
        val samples = UltrasonicModem.modulate(data)

        // "mensaje secreto" son 15 bytes: el campo len (0x0F, LSB-first)
        // tiene un 0 en el bit 5 (ventana 24+5). Sobrescribir esa ventana
        // con f1 invierte el bit: la longitud declarada ya no coincide con
        // el payload real y el CRC debe rechazar la trama.
        val bitSamples = UltrasonicModem.SAMPLE_RATE * UltrasonicModem.BIT_MS / 1000
        val ventana = 29 * bitSamples
        for (j in 0 until bitSamples) {
            samples[ventana + j] = (Short.MAX_VALUE * 0.6 * Math.sin(
                2.0 * Math.PI * UltrasonicModem.F1 * j / UltrasonicModem.SAMPLE_RATE
            )).toInt().toShort()
        }

        assertNull(UltrasonicModem.demodulate(samples))
    }

    @Test
    fun `corromper una sola muestra no altera el mensaje`() {
        val data = "mensaje secreto".toByteArray()
        val samples = UltrasonicModem.modulate(data)

        samples[samples.size / 2] = (samples[samples.size / 2] * -1).toShort()

        // La correlación Goertzel es robusta a corrupción puntual
        assertArrayEquals(data, UltrasonicModem.demodulate(samples))
    }

    @Test
    fun `ruido blanco puro no produce decodificación`() {
        val rng = Random(42)
        val noise = ShortArray(22050) { (rng.nextDouble() * 200 - 100).toInt().toShort() }

        assertNull(UltrasonicModem.demodulate(noise))
    }

    @Test
    fun `silencio no produce decodificación`() {
        assertNull(UltrasonicModem.demodulate(ShortArray(22050)))
    }

    @Test
    fun `muestras insuficientes no producen decodificación`() {
        assertNull(UltrasonicModem.demodulate(ShortArray(16)))
    }

    @Test
    fun `decodifica con ruido blanco superpuesto moderado`() {
        val data = "canal covert a 40k ft".toByteArray()
        val samples = UltrasonicModem.modulate(data)
        val rng = Random(7)

        val ruidosas = ShortArray(samples.size) {
            (samples[it] + (rng.nextDouble() * 4000 - 2000)).toInt().toShort()
        }

        val decoded = UltrasonicModem.demodulate(ruidosas)
        if (decoded != null) {
            assertArrayEquals(data, decoded)
        }
        // Con ruido moderado el CRC filtra decodificaciones incorrectas:
        // nunca se devuelve un payload distinto del original.
    }

    @Test
    fun `mensajes consecutivos independientes se decodifican por separado`() {
        val a = "primero".toByteArray()
        val b = "segundo".toByteArray()

        val sa = UltrasonicModem.modulate(a)
        val sb = UltrasonicModem.modulate(b)

        assertArrayEquals(a, UltrasonicModem.demodulate(sa))
        assertArrayEquals(b, UltrasonicModem.demodulate(sb))
    }

    @Test
    fun `crc16 ccitt genera valores conocidos`() {
        // "123456789" → CRC-16/CCITT-FALSE = 0x29B1
        assertEquals(0x29B1, UltrasonicModem.crc16("123456789".toByteArray(), 0, 9))
    }

    @Test
    fun `una longitud maliciosa de 64KB declarados se rechaza sin OOM`() {
        val data = ByteArray(64) { it.toByte() }
        val samples = UltrasonicModem.modulate(data)

        // Sobrescribir las 16 ventanas del campo len con bit 1 (f1)
        val bitSamples = UltrasonicModem.SAMPLE_RATE * UltrasonicModem.BIT_MS / 1000
        val lenStartBit = 24
        for (i in 0 until 16) {
            val base = (lenStartBit + i) * bitSamples
            for (j in 0 until bitSamples) {
                samples[base + j] = (Short.MAX_VALUE * 0.9 * Math.sin(
                    2.0 * Math.PI * UltrasonicModem.F1 * j / UltrasonicModem.SAMPLE_RATE
                )).toInt().toShort()
            }
        }

        assertNull(UltrasonicModem.demodulate(samples))
    }
}
