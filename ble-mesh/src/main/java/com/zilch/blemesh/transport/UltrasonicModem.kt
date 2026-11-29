package com.zilch.blemesh.transport

/**
 * UltrasonicModem — Canal de datos por audio ultrasónico (FSK).
 *
 * ════════════════════════════════════════════════════════════════
 *  POR QUÉ
 * ════════════════════════════════════════════════════════════════
 *
 * Funciona sin red, sin WiFi, sin BLE y sin infraestructura:
 * solo necesita dos dispositivos en la misma sala (p. ej. una
 * cabina de avión) con altavoz y micrófono. Las frecuencias de
 * trabajo están por encima del rango audible humano (~18-19 kHz),
 * por lo que la transferencia es silenciosa para las personas.
 *
 *  MODULACIÓN: FSK binaria
 *  - bit 0 → f0 = 18.0 kHz
 *  - bit 1 → f1 = 19.0 kHz
 *  - 44100 Hz de muestreo, 10 ms por bit → 100 bps en crudo
 *
 *  TRAMA:
 *  ┌──────────────┬────────┬──────────────┬─────────┐
 *  │ preámbulo    │ len:2B │ payload:lenB │ crc16:2B│
 *  │ 0xAA ×3      │ littleE   │              │ CCITT   │
 *  └──────────────┴────────┴──────────────┴─────────┘
 *  Los bits se transmiten LSB-first por byte.
 *
 * La detección usa correlación Goertzel por ventana de bit: es
 * resistente a ruido blanco moderado y no requiere coherencia de
 * fase entre emisor y receptor.
 */
object UltrasonicModem {

    const val SAMPLE_RATE = 44100
    const val F0 = 18000.0
    const val F1 = 19000.0
    const val BIT_MS = 10
    const val BITS_PER_SECOND = 1000 / BIT_MS
    const val MAX_FRAME_BYTES = 2048

    private const val BIT_SAMPLES = SAMPLE_RATE * BIT_MS / 1000
    private val PREAMBLE = byteArrayOf(0xAA.toByte(), 0xAA.toByte(), 0xAA.toByte())

    /** Amplitud por defecto (0..1) — moderada para no saturar el micrófono */
    const val DEFAULT_AMPLITUDE = 0.6

    /**
     * Modula bytes a muestras PCM (16 bits, mono).
     */
    fun modulate(data: ByteArray, amplitude: Double = DEFAULT_AMPLITUDE): ShortArray {
        val frame = ByteArray(PREAMBLE.size + 2 + data.size + 2)
        PREAMBLE.copyInto(frame)
        // little-endian: los bits viajan LSB-first y bitsToInt lee en este orden
        frame[PREAMBLE.size] = (data.size and 0xFF).toByte()
        frame[PREAMBLE.size + 1] = ((data.size shr 8) and 0xFF).toByte()
        data.copyInto(frame, PREAMBLE.size + 2)
        val crc = crc16(frame, 0, PREAMBLE.size + 2 + data.size)
        frame[frame.size - 2] = (crc and 0xFF).toByte()
        frame[frame.size - 1] = ((crc shr 8) and 0xFF).toByte()

        val bits = bytesToBits(frame)
        val out = ShortArray(bits.size * BIT_SAMPLES)
        val delta0 = 2.0 * Math.PI * F0 / SAMPLE_RATE
        val delta1 = 2.0 * Math.PI * F1 / SAMPLE_RATE

        var phase = 0.0
        for (i in bits.indices) {
            val delta = if (bits[i]) delta1 else delta0
            val base = i * BIT_SAMPLES
            for (j in 0 until BIT_SAMPLES) {
                out[base + j] = (amplitude * Short.MAX_VALUE * Math.sin(phase)).toInt().toShort()
                phase += delta
                if (phase > 2.0 * Math.PI) phase -= 2.0 * Math.PI
            }
        }
        return out
    }

    /**
     * Intenta demodular una trama de las muestras.
     *
     * @return payload si el CRC verifica, null en cualquier otro caso
     */
    fun demodulate(samples: ShortArray, scanSteps: Int = 16): ByteArray? {
        if (samples.size < BIT_SAMPLES * 8) return null

        val bitSamples = BIT_SAMPLES
        for (step in 0 until scanSteps) {
            val offset = if (scanSteps <= 1) 0 else step * bitSamples / scanSteps
            val result = tryDemodulateAt(samples, offset) ?: continue
            return result
        }
        return null
    }

    private fun tryDemodulateAt(samples: ShortArray, offset: Int): ByteArray? {
        var pos = offset
        var preambleBitsFound = 0
        val preambleBits = bytesToBits(PREAMBLE)

        // Buscar el preámbulo (máx 128 bits de espera)
        while (preambleBitsFound < preambleBits.size && pos < samples.size) {
            if (pos + BIT_SAMPLES > samples.size) return null
            val bit = demodulateBit(samples, pos)
            if (bit == preambleBits[preambleBitsFound]) {
                preambleBitsFound++
            } else {
                preambleBitsFound = if (bit == preambleBits[0]) 1 else 0
            }
            pos += BIT_SAMPLES
        }
        if (preambleBitsFound < preambleBits.size) return null

        // Leer longitud (2 bytes = 16 bits)
        val lenBits = readBits(samples, pos, 16) ?: return null
        val len = bitsToInt(lenBits)
        if (len < 0 || len > MAX_FRAME_BYTES) return null
        pos += 16 * BIT_SAMPLES

        // Leer payload
        val payloadBits = readBits(samples, pos, len * 8) ?: return null
        pos += len * 8 * BIT_SAMPLES

        // Leer CRC
        val crcBits = readBits(samples, pos, 16) ?: return null

        val payload = bitsToBytes(payloadBits)
        val expectedCrc = bitsToInt(crcBits)
        val actualCrc = crc16OfFrame(PREAMBLE, len, payload)
        return if (actualCrc == expectedCrc) payload else null
    }

    /** CRC de preámbulo + len + payload (lo mismo que se modula antes del CRC) */
    private fun crc16OfFrame(preamble: ByteArray, len: Int, payload: ByteArray): Int {
        val frame = ByteArray(preamble.size + 2 + payload.size)
        preamble.copyInto(frame)
        // little-endian: mismo orden que al modular (los bits viajan LSB-first)
        frame[preamble.size] = (len and 0xFF).toByte()
        frame[preamble.size + 1] = ((len shr 8) and 0xFF).toByte()
        payload.copyInto(frame, preamble.size + 2)
        return crc16(frame, 0, frame.size)
    }

    private fun readBits(samples: ShortArray, start: Int, count: Int): BooleanArray? {
        if (count < 0 || start + count * BIT_SAMPLES > samples.size) return null
        val bits = BooleanArray(count)
        for (i in 0 until count) {
            bits[i] = demodulateBit(samples, start + i * BIT_SAMPLES)
        }
        return bits
    }

    /** Decide el bit de una ventana por potencia Goertzel en f1 vs f0 */
    private fun demodulateBit(samples: ShortArray, offset: Int): Boolean {
        val end = offset + BIT_SAMPLES
        val power1 = goertzelPower(samples, offset, end, F1)
        val power0 = goertzelPower(samples, offset, end, F0)
        return power1 > power0
    }

    private fun goertzelPower(samples: ShortArray, from: Int, to: Int, freq: Double): Double {
        val k = (freq * (to - from) / SAMPLE_RATE).toInt()
        val w = 2.0 * Math.PI * k / (to - from)
        var coeff = 2.0 * Math.cos(w)
        var s1 = 0.0
        var s2 = 0.0
        for (i in from until to) {
            val s0 = samples[i].toDouble() + coeff * s1 - s2
            s2 = s1
            s1 = s0
        }
        return s1 * s1 + s2 * s2 - coeff * s1 * s2
    }

    private fun bytesToBits(bytes: ByteArray): BooleanArray {
        val bits = BooleanArray(bytes.size * 8)
        for (b in bytes.indices) {
            val byte = bytes[b].toInt() and 0xFF
            for (i in 0 until 8) {
                bits[b * 8 + i] = (byte shr i) and 1 == 1
            }
        }
        return bits
    }

    private fun bitsToBytes(bits: BooleanArray): ByteArray {
        val out = ByteArray(bits.size / 8)
        for (i in out.indices) {
            var byte = 0
            for (j in 0 until 8) {
                if (bits[i * 8 + j]) byte = byte or (1 shl j)
            }
            out[i] = byte.toByte()
        }
        return out
    }

    private fun bitsToInt(bits: BooleanArray): Int {
        var v = 0
        // LSB-first: el bit 0 es el menos significativo
        for (i in bits.indices) {
            if (bits[i]) v = v or (1 shl i)
        }
        return v
    }

    /** CRC-16/CCITT-FALSE (polinomio 0x1021, init 0xFFFF) */
    fun crc16(data: ByteArray, from: Int, to: Int): Int {
        var crc = 0xFFFF
        for (i in from until to) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if (crc and 0x8000 != 0) (crc shl 1) xor 0x1021 else crc shl 1
            }
            crc = crc and 0xFFFF
        }
        return crc
    }
}
