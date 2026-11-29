package com.zilch.blemesh.transport

import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.zip.CRC32

/**
 * PacketProtocol — Framing común a TODOS los transportes.
 *
 * ═══════════════════════════════════════════════════════════════════
 *  DECISIÓN DE DISEÑO: PROTOCOLO INDEPENDIENTE DEL MEDIO
 * ═══════════════════════════════════════════════════════════════════
 *
 * El mismo paquete viaja igual por BLE, ultrasonidos, Wi-Fi o LoRa.
 * Cada trama:
 *
 *   ┌────────┬─────┬───────┬─────────┬───────────┬──────────┬─────────┬───────┐
 *   │ magic  │ ver │ flags │ msgId   │ fragIndex │ fragCount│ len     │payload│
 *   │ 2B     │ 1B  │ 1B    │ 8B      │ 2B        │ 2B       │ 2B      │ len B │
 *   └────────┴─────┴───────┴─────────┴───────────┴──────────┴─────────┴───────┘
 *   seguida de CRC32 (4B) de TODO lo anterior.
 *
 * Propiedades:
 *  - Integridad: CRC32 verifica cada trama; una trama corrupta se
 *    descarta y el fragmento faltante puede reenviarse (reanudación).
 *  - Deduplicación: msgId + fragIndex identifican unívocamente cada
 *    fragmento; repetir uno no corrompe el reensamblado.
 *  - Desorden: el reensamblado acepta fragmentos en cualquier orden.
 *  - Reanudación: [Reassembler.progress] expone qué fragmentos faltan
 *    para pedir SOLO esos tras una interrupción.
 *  - Límites: len declarado se valida contra los bytes reales (nada
 *    de asignaciones gigantes por cabeceras mentirosas).
 *
 * NOTA: este framing protege INTEGRIDAD, no confidencialidad: el
 * payload que viaja dentro ya debe venir cifrado E2E por la malla.
 */
object PacketProtocol {

    /** Marca 'ZL' (Zilch) al inicio de cada trama */
    const val MAGIC_0 = 0x5A
    const val MAGIC_1 = 0x4C

    /** Versión del protocolo de paquetes */
    const val VERSION = 1

    /** Bytes fijos de cabecera: 2+1+1+8+2+2+2 */
    const val HEADER_SIZE = 18

    /** Bytes de CRC32 */
    const val CRC_SIZE = 4

    /** Sobrecoste total por trama */
    const val OVERHEAD = HEADER_SIZE + CRC_SIZE

    /** Flags definidos (bit 0 reservado para urgentes) */
    const val FLAG_URGENT = 0x01

    /** Máximo de fragmentos por mensaje (limita memoria de reensamblado) */
    const val MAX_FRAGMENTS = 4096

    private val random = SecureRandom()

    /** Genera un msgId nuevo de 8 bytes */
    fun newMessageId(): ByteArray = ByteArray(8).also { random.nextBytes(it) }

    /** Representación hex corta de un msgId (logs/dedup) */
    fun msgIdHex(msgId: ByteArray): String =
        msgId.joinToString("") { "%02x".format(it) }

    /**
     * Construye la trama de un fragmento con CRC32 de integridad.
     *
     * @param msgId     Identificador único del mensaje (8 bytes)
     * @param fragIndex Índice del fragmento (0-based)
     * @param fragCount Total de fragmentos del mensaje
     * @param payload   Contenido del fragmento (ya cifrado E2E)
     */
    fun frame(
        msgId: ByteArray,
        fragIndex: Int,
        fragCount: Int,
        payload: ByteArray,
        flags: Int = 0
    ): ByteArray {
        require(msgId.size == 8) { "msgId debe tener 8 bytes" }
        require(fragIndex in 0 until fragCount) { "fragIndex fuera de rango" }
        require(fragCount in 1..MAX_FRAGMENTS) { "fragCount fuera de límites" }
        require(payload.size <= 0xFFFF) { "fragmento demasiado grande" }

        val out = ByteArray(HEADER_SIZE + payload.size + CRC_SIZE)
        out[0] = MAGIC_0.toByte()
        out[1] = MAGIC_1.toByte()
        out[2] = VERSION.toByte()
        out[3] = flags.toByte()
        msgId.copyInto(out, 4)
        out[12] = ((fragIndex shr 8) and 0xFF).toByte()
        out[13] = (fragIndex and 0xFF).toByte()
        out[14] = ((fragCount shr 8) and 0xFF).toByte()
        out[15] = (fragCount and 0xFF).toByte()
        out[16] = ((payload.size shr 8) and 0xFF).toByte()
        out[17] = (payload.size and 0xFF).toByte()
        payload.copyInto(out, HEADER_SIZE)
        val crc = CRC32()
        crc.update(out, 0, HEADER_SIZE + payload.size)
        val v = crc.value.toInt()
        out[HEADER_SIZE + payload.size] = ((v ushr 24) and 0xFF).toByte()
        out[HEADER_SIZE + payload.size + 1] = ((v ushr 16) and 0xFF).toByte()
        out[HEADER_SIZE + payload.size + 2] = ((v ushr 8) and 0xFF).toByte()
        out[HEADER_SIZE + payload.size + 3] = (v and 0xFF).toByte()
        return out
    }

    /** Trama válida y completa para un payload (sin fragmentar) */
    fun frameSingle(payload: ByteArray, flags: Int = 0): ByteArray =
        frame(newMessageId(), 0, 1, payload, flags)

    /**
     * Parsea una trama. Devuelve null ante CUALQUIER anomalía
     * (magic incorrecto, versión desconocida, longitudes incoherentes,
     * CRC inválido): el receptor nunca lanza por basura del medio.
     */
    fun parse(data: ByteArray): PacketFrame? {
        if (data.size < OVERHEAD) return null
        if ((data[0].toInt() and 0xFF) != MAGIC_0 || (data[1].toInt() and 0xFF) != MAGIC_1) {
            return null
        }
        if ((data[2].toInt() and 0xFF) != VERSION) return null

        val len = ((data[16].toInt() and 0xFF) shl 8) or (data[17].toInt() and 0xFF)
        val expectedTotal = HEADER_SIZE + len + CRC_SIZE
        if (expectedTotal != data.size) return null

        val crc = CRC32()
        crc.update(data, 0, HEADER_SIZE + len)
        val v = crc.value.toInt()
        val expectedCrc =
            ((data[data.size - 4].toInt() and 0xFF) shl 24) or
            ((data[data.size - 3].toInt() and 0xFF) shl 16) or
            ((data[data.size - 2].toInt() and 0xFF) shl 8) or
            (data[data.size - 1].toInt() and 0xFF)
        if (v != expectedCrc) return null

        val msgId = data.copyOfRange(4, 12)
        val fragIndex = ((data[12].toInt() and 0xFF) shl 8) or (data[13].toInt() and 0xFF)
        val fragCount = ((data[14].toInt() and 0xFF) shl 8) or (data[15].toInt() and 0xFF)
        if (fragCount < 1 || fragCount > MAX_FRAGMENTS) return null
        if (fragIndex >= fragCount) return null

        return PacketFrame(
            msgId = msgId,
            fragIndex = fragIndex,
            fragCount = fragCount,
            flags = data[3].toInt() and 0xFF,
            payload = data.copyOfRange(HEADER_SIZE, HEADER_SIZE + len)
        )
    }

    /**
     * Fragmenta un mensaje cifrado en tramas listas para el medio.
     *
     * @param chunkSize Payload útil por fragmento (según MTU del medio)
     */
    fun fragment(msgId: ByteArray, data: ByteArray, chunkSize: Int, flags: Int = 0): List<ByteArray> {
        require(chunkSize > 0) { "chunkSize debe ser positivo" }
        val fragCount = if (data.isEmpty()) 1 else (data.size + chunkSize - 1) / chunkSize
        require(fragCount <= MAX_FRAGMENTS) { "demasiados fragmentos" }
        return (0 until fragCount).map { i ->
            val from = i * chunkSize
            val to = minOf(from + chunkSize, data.size)
            frame(msgId, i, fragCount, data.copyOfRange(from, to), flags)
        }
    }
}

/** Trama parseada y verificada por CRC32 */
data class PacketFrame(
    val msgId: ByteArray,
    val fragIndex: Int,
    val fragCount: Int,
    val flags: Int,
    val payload: ByteArray
) {
    val key: String get() = PacketProtocol.msgIdHex(msgId)
}

/**
 * Reassembler — Reensamblado tolerante a desorden, duplicados,
 * interrupciones y abandonos.
 *
 * Límites duros para no ser atacado por la propia red:
 *  - Máximo de transferencias simultáneas ([maxConcurrentTransfers])
 *  - Máximo de bytes por transferencia ([maxBytesPerTransfer])
 *  - Expiración de transferencias estancadas ([timeoutMs])
 */
class Reassembler(
    private val maxConcurrentTransfers: Int = 32,
    private val maxBytesPerTransfer: Long = 16L * 1024 * 1024,
    private val timeoutMs: Long = 5 * 60_000L
) {

    /** Estado de una transferencia en curso */
    data class Partial(
        val fragCount: Int,
        val flags: Int,
        val fragments: MutableMap<Int, ByteArray>,
        var maxChunkSize: Int,
        val startedAt: Long
    )

    private val pending = LinkedHashMap<String, Partial>()

    /** Número de transferencias incompletas en curso */
    val inProgressCount: Int get() = synchronized(this) { pending.size }

    /**
     * Ofrece una trama verificada. Devuelve el mensaje COMPLETO cuando
     * el último fragmento necesario llega; null mientras falten.
     * Acepta duplicados y cualquier orden sin efectos adversos.
     */
    fun offer(frame: PacketFrame): ByteArray? = synchronized(this) {
        evictExpiredLocked()

        val id = frame.key
        val partial = pending[id] ?: run {
            if (pending.size >= maxConcurrentTransfers) return null
            val boundBytes = frame.fragCount.toLong() * frame.payload.size
            if (boundBytes > maxBytesPerTransfer) return null
            Partial(
                fragCount = frame.fragCount,
                flags = frame.flags,
                fragments = mutableMapOf(),
                maxChunkSize = frame.payload.size,
                startedAt = System.currentTimeMillis()
            ).also { pending[id] = it }
        }

        if (partial.fragCount != frame.fragCount) {
            // Incoherencia entre tramas del mismo msgId: descartar la trama
            return null
        }

        // Límite de memoria: el peor caso usa el mayor chunk visto
        if (frame.payload.size.toLong() * frame.fragCount > maxBytesPerTransfer) {
            return null
        }
        if (frame.payload.size > partial.maxChunkSize) {
            partial.maxChunkSize = frame.payload.size
        }

        partial.fragments.putIfAbsent(frame.fragIndex, frame.payload)

        if (partial.fragments.size < partial.fragCount) {
            return null
        }

        pending.remove(id)
        val total = partial.fragments.values.sumOf { it.size }
        val ordered = ByteArray(total)
        var offset = 0
        for (i in 0 until partial.fragCount) {
            val chunk = partial.fragments.getValue(i)
            chunk.copyInto(ordered, offset)
            offset += chunk.size
        }
        return ordered
    }

    /** Fragmentos que faltan de una transferencia (para pedir reenvío) */
    fun missingFragments(msgIdHex: String): List<Int>? = synchronized(this) {
        val partial = pending[msgIdHex] ?: return null
        (0 until partial.fragCount).filter { it !in partial.fragments }
    }

    /** Abandona una transferencia (p. ej. error del usuario o de integridad) */
    fun abort(msgIdHex: String): Boolean = synchronized(this) {
        pending.remove(msgIdHex) != null
    }

    private fun evictExpiredLocked() {
        val now = System.currentTimeMillis()
        val it = pending.entries.iterator()
        while (it.hasNext()) {
            if (now - it.next().value.startedAt > timeoutMs) it.remove()
        }
    }
}
