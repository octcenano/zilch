package com.zilch.blemesh.transfer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FileTransferManagerTest — Transferencia de archivos reanudable.
 *
 * SIMULACIONES JVM de la capa de archivo: el medio se sustituye por
 * paso directo de arrays y la pérdida de red por chunks que no se
 * entregan hasta después. Verifican integridad (SHA-256), reanudación,
 * duplicados, límites y saneado de nombres. La validación con BLE real
 * queda pendiente de pruebas en dispositivos físicos.
 */
class FileTransferManagerTest {

    private fun manager() = FileTransferManager()

    /** Simula una transferencia completa con reenvío de chunks perdidos */
    private fun enviar(
        mgrEmisor: FileTransferManager,
        mgrReceptor: FileTransferManager,
        nombre: String,
        data: ByteArray,
        saltar: (Int) -> Boolean = { false }
    ): ByteArray? {
        val manifest = mgrEmisor.createManifest(nombre, data)
        mgrReceptor.onManifest(mgrEmisor.manifestBytes(manifest)) ?: return null

        val chunks = (0 until manifest.chunkCount).map { mgrEmisor.chunkBytes(manifest, data, it) }
        var resultado: ByteArray? = null
        val diferidos = mutableListOf<ByteArray>()
        chunks.forEachIndexed { i, chunk ->
            if (saltar(i)) diferidos.add(chunk) else resultado = mgrReceptor.onChunk(chunk) ?: resultado
        }
        diferidos.forEach { resultado = mgrReceptor.onChunk(it) ?: resultado }
        return resultado
    }

    // ═════════════════════════════════════════════════════════════════
    //  Casos básicos
    // ═════════════════════════════════════════════════════════════════

    @Test
    fun `archivo pequeno llega integro y verificado`() {
        val data = "documento secreto sin conexión".toByteArray()
        val recibido = enviar(manager(), manager(), "notas.txt", data)
        assertNotNull(recibido)
        assertArrayEquals(data, recibido)
    }

    @Test
    fun `archivo grande multichunk llega integro`() {
        val data = ByteArray(100_000) { (it * 31 % 256).toByte() }
        val recibido = enviar(manager(), manager(), "foto.jpg", data)
        assertArrayEquals(data, recibido)
    }

    @Test
    fun `los chunks desordenados no rompen el reensamblado`() {
        val data = ByteArray(5_000) { (it % 256).toByte() }
        val emisor = manager()
        val receptor = manager()
        val manifest = emisor.createManifest("a.bin", data)
        receptor.onManifest(emisor.manifestBytes(manifest))

        val chunks = (0 until manifest.chunkCount).map { emisor.chunkBytes(manifest, data, it) }
        var resultado: ByteArray? = null
        chunks.reversed().forEach { resultado = receptor.onChunk(it) ?: resultado }
        assertArrayEquals(data, resultado)
    }

    @Test
    fun `chunks duplicados no corrompen el archivo`() {
        val data = ByteArray(1_500) { (it % 97).toByte() }
        val emisor = manager()
        val receptor = manager()
        val manifest = emisor.createManifest("dup.bin", data)
        receptor.onManifest(emisor.manifestBytes(manifest))

        val chunks = (0 until manifest.chunkCount).map { emisor.chunkBytes(manifest, data, it) }
        // El chunk 0 llega dos veces en plena transferencia (rutas múltiples)
        var resultado: ByteArray? = null
        resultado = receptor.onChunk(chunks[0]) ?: resultado
        resultado = receptor.onChunk(chunks[0]) ?: resultado
        resultado = receptor.onChunk(chunks[1]) ?: resultado
        resultado = receptor.onChunk(chunks[2]) ?: resultado
        assertArrayEquals(data, resultado)
    }

    // ═════════════════════════════════════════════════════════════════
    //  Interrupciones y reanudación
    // ═════════════════════════════════════════════════════════════════

    @Test
    fun `transferencia interrumpida se reanuda sin repetir chunks`() {
        val data = ByteArray(8_192) { (it % 251).toByte() }
        val emisor = manager()
        val receptor = manager()
        val manifest = emisor.createManifest("video.mp4", data)
        receptor.onManifest(emisor.manifestBytes(manifest))

        val chunks = (0 until manifest.chunkCount).map { emisor.chunkBytes(manifest, data, it) }
        chunks.take(3).forEach { receptor.onChunk(it) }
        assertEquals(manifest.chunkCount - 3, receptor.missingChunks(manifest.fileId)!!.size)

        var resultado: ByteArray? = null
        receptor.missingChunks(manifest.fileId)!!.forEach { i ->
            resultado = receptor.onChunk(chunks[i]) ?: resultado
        }
        assertArrayEquals(data, resultado)
    }

    @Test
    fun `operaciones sobre transferencia inexistente no lanzan`() {
        val receptor = manager()
        assertNull(receptor.missingChunks("0123456789abcdef"))
        assertNull(receptor.onChunk(ByteArray(20)))
        assertFalse(receptor.abort("0123456789abcdef"))
        assertFalse(receptor.abort("0123456789abcdef"))
    }

    // ═════════════════════════════════════════════════════════════════
    //  Manipulación e integridad
    // ═════════════════════════════════════════════════════════════════

    @Test
    fun `un chunk manipulado hace fallar la verificacion y aborta`() {
        val data = "contenido original del archivo".toByteArray()
        val emisor = manager()
        val receptor = manager()
        val manifest = emisor.createManifest("importante.txt", data)
        receptor.onManifest(emisor.manifestBytes(manifest))

        val chunks = (0 until manifest.chunkCount).map { emisor.chunkBytes(manifest, data, it) }
        chunks.forEachIndexed { i, chunk ->
            val malicioso = if (i == 0) {
                chunk.copyOf().also { it[12] = (it[12].toInt() xor 0x55).toByte() }
            } else chunk
            receptor.onChunk(malicioso)
        }
        assertNull(receptor.manifestOf(manifest.fileId))
    }

    @Test
    fun `manifest con hash falso no deja restos al abortar`() {
        val receptor = manager()
        val emisor = manager()
        val manifest = emisor.createManifest("mal.txt", "x".toByteArray())
        val bytes = emisor.manifestBytes(manifest).copyOf().also {
            it[it.size - 20] = (it[it.size - 20].toInt() xor 1).toByte()
        }
        val registrado = receptor.onManifest(bytes)
        if (registrado != null) {
            assertTrue(receptor.abort(registrado.fileId))
        }
        assertEquals(0, receptor.activeCount)
    }

    // ═════════════════════════════════════════════════════════════════
    //  Límites y saneado
    // ═════════════════════════════════════════════════════════════════

    @Test
    fun `archivo que excede el maximo se rechaza`() {
        val mgr = FileTransferManager(maxFileBytes = 1_000)
        assertThrows(IllegalArgumentException::class.java) {
            mgr.createManifest("grande.bin", ByteArray(2_000))
        }
    }

    @Test
    fun `demasiadas transferencias simultaneas se rechazan`() {
        val receptor = FileTransferManager(maxConcurrent = 2)
        val emisor = manager()
        repeat(2) { i ->
            val m = emisor.createManifest("f$i.txt", "data$i".toByteArray())
            assertNotNull(receptor.onManifest(emisor.manifestBytes(m)))
        }
        val m3 = emisor.createManifest("f3.txt", "data3".toByteArray())
        assertNull(receptor.onManifest(emisor.manifestBytes(m3)))
    }

    @Test
    fun `el nombre se sanea quitando rutas`() {
        val m = manager().createManifest("../../etc/passwd", "x".toByteArray())
        assertEquals("passwd", m.name)
    }

    @Test
    fun `nombre vacio se rechaza y el nulo se sana`() {
        assertThrows(IllegalArgumentException::class.java) {
            manager().createManifest("  ", "x".toByteArray())
        }
        assertEquals(
            "archivo.txt",
            manager().createManifest("archivo\u0000.txt", "x".toByteArray()).name
        )
    }

    private fun assertFalse(value: Boolean) {
        assertTrue(!value)
    }
}
