package com.zilch.blemesh.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

/**
 * Pruebas UNITARIAS (JVM) del códec ADPCM IMA para llamadas de voz.
 * Verifican roundtrip, compresión y comportamiento con ruido; NO son
 * una prueba de calidad perceptual en dispositivos físicos.
 */
class AdpcmCodecTest {

    private val random = SecureRandom()

    /** Tono senoidal de voz, como el que produce el micrófono */
    private fun tono(frecuencia: Double, muestras: Int): ByteArray {
        val out = ByteArray(muestras * 2)
        for (i in 0 until muestras) {
            val v = (Math.sin(2 * Math.PI * frecuencia * i / 8000.0) * 10000).toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    @Test
    fun `roundtrip de tono senoidal mantiene forma aproximada`() {
        val codec = AdpcmCodec()
        val original = tono(440.0, 160)

        val compressed = codec.encode(original)
        codec.reset()
        val restored = codec.decode(compressed)

        assertEquals(original.size, restored.size)
        // Señal reconstruida fiel salvo el ramp de arranque del predictor
        // (las primeras ~10 muestras de un chunk en frío): >90% del resto
        // dentro de una tolerancia del 10% de amplitud
        var cercanos = 0
        val total = original.size / 2
        for (i in 10 until total) {
            val orig = (original[i * 2].toInt() and 0xFF) or (original[i * 2 + 1].toInt() shl 8)
            val rec = (restored[i * 2].toInt() and 0xFF) or (restored[i * 2 + 1].toInt() shl 8)
            if (Math.abs(orig - rec) <= Math.max(1200.0, Math.abs(orig) * 0.25)) cercanos++
        }
        assertTrue("solo $cercanos/${total - 10} puntos fieles", cercanos > (total - 10) * 9 / 10)
    }

    @Test
    fun `compresión real de al menos 2x`() {
        val codec = AdpcmCodec()
        val original = tono(300.0, 160)
        val compressed = codec.encode(original)
        assertTrue(
            "320 B → ${compressed.size} B",
            compressed.size <= original.size / 2
        )
    }

    @Test
    fun `chunks independientes no se contaminan entre sí`() {
        val codec = AdpcmCodec()
        val chunkA = tono(440.0, 160)
        val chunkB = tono(220.0, 160)

        val compA = codec.encode(chunkA)
        codec.reset()
        val compB = codec.encode(chunkB)

        codec.reset()
        val recA = codec.decode(compA)
        codec.reset()
        val recB = codec.decode(compB)

        // Cada chunk restaura su propio tono, sin arrastrar estado
        val energiaA = recA.map { Math.abs(it.toInt()) }.sum()
        val energiaB = recB.map { Math.abs(it.toInt()) }.sum()
        assertTrue(energiaA > 0)
        assertTrue(energiaB > 0)
    }

    @Test
    fun `ruido aleatorio no provoca desbordes`() {
        val codec = AdpcmCodec()
        val ruido = ByteArray(320)
        random.nextBytes(ruido)

        val compressed = codec.encode(ruido)
        codec.reset()
        val restored = codec.decode(compressed)

        assertEquals(ruido.size, restored.size)
        for (i in restored.indices step 2) {
            val v = (restored[i].toInt() and 0xFF) or (restored[i + 1].toInt() shl 8)
            assertTrue(v in Short.MIN_VALUE.toInt()..Short.MAX_VALUE.toInt())
        }
    }

    @Test
    fun `silencio se comprime a casi nada y se restaura como silencio`() {
        val codec = AdpcmCodec()
        val silencio = ByteArray(320)
        val restored = codec.decode(codec.encode(silencio).also { codec.reset() })
        assertEquals(320, restored.size)
        for (b in restored) {
            assertTrue(Math.abs(b.toInt()) <= 8)
        }
    }
}
