package com.zilch.blemesh.transfer

import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * FileTransferManager — Transferencia de archivos reanudable E2E.
 *
 * ═══════════════════════════════════════════════════════════════════
 *  DECISIÓN DE DISEÑO: CAPAS DE INTEGRIDAD INDEPENDIENTES
 * ═══════════════════════════════════════════════════════════════════
 *
 *   Capa malla (MeshMessage)   → cifrado E2E + firma del emisor
 *   Capa transporte (Packet)   → CRC32 por trama + reensamblado
 *   Capa archivo (esta clase)  → manifest + SHA-256 del archivo COMPLETO
 *
 * Flujo:
 *   1. Emisor: [createManifest] calcula SHA-256 y trocea (chunkSize por
 *      defecto 509 B = payload útil de la MTU BLE de 512).
 *   2. Envía un mensaje FILE_MANIFEST con el manifest serializado.
 *   3. Envía un mensaje FILE_CHUNK por trozo: [fileId:8][index:4][data].
 *      El orden y los duplicados no importan; los fragmentos perdidos
 *      se pueden reenviar SOLOS tras una interrupción ([missingChunks]).
 *   4. Receptor: [onManifest] registra, [onChunk] acumula; al completar
 *      verifica SHA-256. Hash incorrecto → transferencia abortada y
 *      descartada (nada corrupto llega nunca a la UI).
 *
 * Límites duros contra abuso: tamaño máximo por archivo, longitud de
 * nombre, transferencias simultáneas y chunks por archivo. El
 * contenido viaja cifrado E2E: este manager nunca ve texto en claro
 * si se le alimenta con el ciphertext de la malla.
 */
class FileTransferManager(
    private val maxFileBytes: Long = 64L * 1024 * 1024,
    private val defaultChunkSize: Int = 509,
    private val maxConcurrent: Int = 8
) {

    /** Metadata verificable de un archivo en transferencia */
    data class Manifest(
        val fileId: String,
        val name: String,
        val size: Long,
        val sha256: ByteArray,
        val chunkSize: Int,
        val chunkCount: Int
    )

    /** Estado de recepción de un archivo */
    private class Incoming(
        val manifest: Manifest,
        val chunks: MutableMap<Int, ByteArray>,
        val startedAt: Long
    )

    private val incoming = HashMap<String, Incoming>()

    /** Transferencias en curso (receptor) */
    val activeCount: Int get() = synchronized(this) { incoming.size }

    // ═════════════════════════════════════════════════════════════════
    //  EMISOR
    // ═════════════════════════════════════════════════════════════════

    /**
     * Crea el manifest de un archivo. El nombre se sanea: solo el
     * nombre base, sin rutas ni separadores.
     */
    fun createManifest(name: String, data: ByteArray, chunkSize: Int = defaultChunkSize): Manifest {
        val limpio = sanitizeName(name)
        require(data.size.toLong() <= maxFileBytes) {
            "El archivo excede el máximo soportado ($maxFileBytes bytes)"
        }
        require(chunkSize in 1..0xFFFF) { "chunkSize fuera de rango" }

        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        val fileId = digest.copyOf(8)
        val chunkCount = if (data.isEmpty()) 1 else (data.size + chunkSize - 1) / chunkSize
        return Manifest(
            fileId = fileId.toHex(),
            name = limpio,
            size = data.size.toLong(),
            sha256 = digest,
            chunkSize = chunkSize,
            chunkCount = chunkCount
        )
    }

    /** Serializa el manifest para un mensaje FILE_MANIFEST */
    fun manifestBytes(m: Manifest): ByteArray {
        val nameBytes = m.name.toByteArray(Charsets.UTF_8)
        require(nameBytes.size <= 255) { "nombre demasiado largo" }
        val out = ByteArrayOutputStream(2 + nameBytes.size + 8 + 32 + 4 + 8)
        out.write(VERSION)
        out.write(nameBytes.size)
        out.write(nameBytes)
        out.write(
            byteArrayOf(
                ((m.size ushr 56) and 0xFF).toByte(), ((m.size ushr 48) and 0xFF).toByte(),
                ((m.size ushr 40) and 0xFF).toByte(), ((m.size ushr 32) and 0xFF).toByte(),
                ((m.size ushr 24) and 0xFF).toByte(), ((m.size ushr 16) and 0xFF).toByte(),
                ((m.size ushr 8) and 0xFF).toByte(), (m.size and 0xFF).toByte()
            )
        )
        out.write(m.sha256)
        out.write(
            byteArrayOf(
                ((m.chunkSize ushr 24) and 0xFF).toByte(), ((m.chunkSize ushr 16) and 0xFF).toByte(),
                ((m.chunkSize ushr 8) and 0xFF).toByte(), (m.chunkSize and 0xFF).toByte()
            )
        )
        out.write(m.fileId.hexToBytes())
        return out.toByteArray()
    }

    /** Sobre de un chunk para un mensaje FILE_CHUNK: [fileId:8][index:4][data] */
    fun chunkBytes(m: Manifest, data: ByteArray, index: Int): ByteArray {
        require(index in 0 until m.chunkCount) { "índice de chunk fuera de rango" }
        val from = index * m.chunkSize
        val to = minOf(from + m.chunkSize, data.size)
        val out = ByteArray(12 + (to - from))
        m.fileId.hexToBytes().copyInto(out, 0)
        out[8] = ((index ushr 24) and 0xFF).toByte()
        out[9] = ((index ushr 16) and 0xFF).toByte()
        out[10] = ((index ushr 8) and 0xFF).toByte()
        out[11] = (index and 0xFF).toByte()
        data.copyOfRange(from, to).copyInto(out, 12)
        return out
    }

    // ═════════════════════════════════════════════════════════════════
    //  RECEPTOR
    // ═════════════════════════════════════════════════════════════════

    /**
     * Registra una transferencia entrante a partir de su manifest
     * serializado. Devuelve null ante manifests malformados, archivos
     * gigantes o demasiadas transferencias simultáneas.
     */
    fun onManifest(bytes: ByteArray): Manifest? = synchronized(this) {
        val m = parseManifest(bytes) ?: return null
        if (m.size > maxFileBytes) return null
        if (incoming.size >= maxConcurrent) return null
        incoming[m.fileId] = Incoming(m, HashMap(), System.currentTimeMillis())
        m
    }

    /**
     * Acumula un chunk entrante. Cuando el archivo se completa,
     * verifica SHA-256:
     *  - hash correcto → bytes completos (y transferencia liberada)
     *  - hash incorrecto → null y transferencia abortada (contenido
     *    corrupto o manipulado jamás se entrega)
     */
    fun onChunk(envelope: ByteArray): ByteArray? = synchronized(this) {
        if (envelope.size < 13) return null
        val fileId = envelope.copyOfRange(0, 8).toHex()
        val index = ((envelope[8].toInt() and 0xFF) shl 24) or
            ((envelope[9].toInt() and 0xFF) shl 16) or
            ((envelope[10].toInt() and 0xFF) shl 8) or
            (envelope[11].toInt() and 0xFF)
        val incomingT = incoming[fileId] ?: return null
        if (index >= incomingT.manifest.chunkCount) return null

        incomingT.chunks.putIfAbsent(index, envelope.copyOfRange(12, envelope.size))
        if (incomingT.chunks.size < incomingT.manifest.chunkCount) return null

        val total = incomingT.manifest.size.toInt()
        val completo = ByteArray(total)
        var offset = 0
        for (i in 0 until incomingT.manifest.chunkCount) {
            val chunk = incomingT.chunks.getValue(i)
            chunk.copyInto(completo, offset)
            offset += chunk.size
        }

        incoming.remove(fileId)
        val hash = MessageDigest.getInstance("SHA-256").digest(completo)
        return if (hash.contentEquals(incomingT.manifest.sha256)) completo else null
    }

    /** Chunks que faltan de un archivo en curso (reanudación) */
    fun missingChunks(fileId: String): List<Int>? = synchronized(this) {
        val t = incoming[fileId] ?: return null
        (0 until t.manifest.chunkCount).filter { it !in t.chunks }
    }

    /** Manifest registrado de un archivo en curso (para UI) */
    fun manifestOf(fileId: String): Manifest? = synchronized(this) { incoming[fileId]?.manifest }

    /** Abandona una recepción */
    fun abort(fileId: String): Boolean = synchronized(this) { incoming.remove(fileId) != null }

    // ═════════════════════════════════════════════════════════════════
    //  Utilidades
    // ═════════════════════════════════════════════════════════════════

    private fun parseManifest(bytes: ByteArray): Manifest? {
        return try {
            if (bytes.isEmpty() || bytes[0].toInt() != VERSION.toInt()) return null
            var pos = 1
            val nameLen = bytes[pos].toInt() and 0xFF; pos += 1
            if (nameLen == 0 || pos + nameLen + 8 + 32 + 4 + 8 > bytes.size) return null
            val name = String(bytes, pos, nameLen, Charsets.UTF_8); pos += nameLen

            var size = 0L
            repeat(8) { size = (size shl 8) or (bytes[pos++].toLong() and 0xFF) }
            if (size < 0) return null
            val sha = bytes.copyOfRange(pos, pos + 32); pos += 32
            var chunkSize = 0
            repeat(4) { chunkSize = (chunkSize shl 8) or (bytes[pos++].toInt() and 0xFF) }
            if (chunkSize !in 1..0xFFFF) return null
            val fileId = bytes.copyOfRange(pos, pos + 8).toHex()

            val chunkCount = if (size == 0L) 1 else ((size + chunkSize - 1) / chunkSize).toInt()
            Manifest(fileId, name, size, sha, chunkSize, chunkCount)
        } catch (e: Exception) {
            null
        }
    }

    private fun sanitizeName(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
            .replace("\u0000", "").trim()
        require(base.isNotEmpty()) { "nombre de archivo vacío" }
        return base
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun String.hexToBytes(): ByteArray {
        require(length == 16) { "fileId hex debe tener 16 caracteres" }
        return ByteArray(8) { i ->
            ((Character.digit(this[i * 2], 16) shl 4) or Character.digit(this[i * 2 + 1], 16)).toByte()
        }
    }

    companion object {
        private const val VERSION = 1
    }
}
