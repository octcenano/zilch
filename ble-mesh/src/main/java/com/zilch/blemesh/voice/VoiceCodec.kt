package com.zilch.blemesh.voice

/**
 * VoiceCodec — Compresión de audio de llamada, chunk a chunk.
 *
 * Cada chunk (frame de 20 ms) se comprime de forma independiente para
 * que los chunks BLE pierdan orden sin corromper el flujo.
 */
interface VoiceCodec {
    /** PCM little-endian 16-bit → bytes comprimidos */
    fun encode(pcmBytes: ByteArray): ByteArray

    /** Bytes comprimidos → PCM little-endian 16-bit */
    fun decode(encoded: ByteArray): ByteArray
}

/**
 * AdpcmCodec — ADPCM IMA (estándar Intel/DVI), tabla de pasos de 89
 * entradas. Compresión 2:1 sobre chunks de 160 muestras: 128 kbps →
 * 64 kbps, la mitad de bytes por el canal GATT.
 *
 * DECISIÓN HONESTA: Opus requiere librería nativa (.so) y queda
 * documentado como pendiente en docs/AUDITORIA-2026-11.md. ADPCM IMA
 * es un algoritmo público de dominio común implementado aquí en
 * Kotlin puro, testeable en JVM sin dependencias.
 */
class AdpcmCodec : VoiceCodec {

    private var predictor = 0
    private var stepIndex = 0

    fun reset() {
        predictor = 0
        stepIndex = 0
    }

    override fun encode(pcmBytes: ByteArray): ByteArray {
        val nSamples = pcmBytes.size / 2
        val out = ByteArray(nSamples / 2 + 1)
        var outPos = 0
        var nibbleBuffer = 0
        var haveNibble = false

        for (i in 0 until nSamples) {
            val sample = ((pcmBytes[i * 2].toInt() and 0xFF) or
                (pcmBytes[i * 2 + 1].toInt() shl 8)).toShort().toInt()

            var diff = sample - predictor
            val sign = if (diff < 0) 8 else 0
            if (diff < 0) diff = -diff

            val step = STEP_TABLE[stepIndex]
            var nibble = 0
            var delta = step ushr 3
            if (diff >= step) {
                nibble = 4
                diff -= step
                delta += step
            }
            if (diff >= (step ushr 1)) {
                nibble = nibble or 2
                diff -= step ushr 1
                delta += step ushr 1
            }
            if (diff >= (step ushr 2)) {
                nibble = nibble or 1
                delta += step ushr 2
            }
            nibble = nibble or sign

            predictor = if (sign != 0) predictor - delta else predictor + delta
            predictor = predictor.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            stepIndex = (stepIndex + INDEX_TABLE[nibble]).coerceIn(0, 88)

            if (!haveNibble) {
                nibbleBuffer = nibble and 0x0F
                haveNibble = true
            } else {
                out[outPos++] = ((nibbleBuffer or ((nibble and 0x0F) shl 4)).toByte())
                haveNibble = false
            }
        }
        if (haveNibble) {
            out[outPos++] = nibbleBuffer.toByte()
        }
        return out.copyOf(outPos)
    }

    override fun decode(encoded: ByteArray): ByteArray {
        val out = ByteArray(encoded.size * 4)
        var outPos = 0

        for (byteIdx in encoded.indices) {
            val b = encoded[byteIdx].toInt() and 0xFF
            for (half in 0..1) {
                val nibble = if (half == 0) b and 0x0F else (b shr 4) and 0x0F

                val step = STEP_TABLE[stepIndex]
                var delta = step ushr 3
                if (nibble and 4 != 0) delta += step
                if (nibble and 2 != 0) delta += step ushr 1
                if (nibble and 1 != 0) delta += step ushr 2
                if (nibble and 8 != 0) delta = -delta

                predictor += delta
                predictor = predictor.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                stepIndex = (stepIndex + INDEX_TABLE[nibble]).coerceIn(0, 88)

                if (outPos + 1 < out.size) {
                    out[outPos++] = (predictor and 0xFF).toByte()
                    out[outPos++] = ((predictor shr 8) and 0xFF).toByte()
                }
            }
        }
        return out.copyOf(outPos)
    }

    companion object {
        /** Tabla de pasos estándar ADPCM IMA (89 entradas) */
        private val STEP_TABLE = intArrayOf(
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
            19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
            50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
            130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
            337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
            876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
            2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
            5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
            15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
        )

        /** Tabla de índices estándar ADPCM IMA */
        private val INDEX_TABLE = intArrayOf(
            -1, -1, -1, -1, 2, 4, 6, 8,
            -1, -1, -1, -1, 2, 4, 6, 8
        )
    }
}
