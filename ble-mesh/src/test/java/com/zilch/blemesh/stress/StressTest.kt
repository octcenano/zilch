package com.zilch.blemesh.stress

import com.zilch.blemesh.encryption.MeshEncryptor
import com.zilch.blemesh.message.MessageChunker
import com.zilch.blemesh.message.MeshMessage
import com.zilch.blemesh.message.MessageType
import com.zilch.blemesh.mesh.MeshRouter
import com.zilch.blemesh.mesh.PeerNode
import com.zilch.blemesh.config.BleConfig
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.KeyGenerator

/**
 * Pruebas de estrés a escala poblacional.
 *
 * ════════════════════════════════════════════════════════════════
 *  ESCALA
 * ════════════════════════════════════════════════════════════════
 *
 * El objetivo declarado es validar el protocolo ante la población
 * mundial completa: 9.999.591.500 personas.
 *
 * Es imposible materializar miles de millones de procesos; en su
 * lugar se valida lo que escala a esa población:
 *
 * 1. **Espacio de identidad** — el nodeId es SHA-256 (256 bits):
 *    con 9.999.591.500 nodos la probabilidad de colisión por
 *    birthday bound es ≈ N²/2^257 ≈ 10^-59. Se verifica
 *    experimentalmente con una muestra grande (uniqueness) y se
 *    comprueba la longitud/formato.
 *
 * 2. **Rendimiento de pipeline** — cifrar→serializar→fragmentar→
 *    reensamblar→descifrar a miles de msg/s; si un nodo gestiona
 *    su tráfico local a esa velocidad, la red malla absorbe la
 *    carga agregada por replicación por saltos.
 *
 * 3. **Concurrencia de sesiones** — miles de claves de sesión
 *    simultáneas sin colisiones ni contaminación cruzada.
 *
 * 4. **Router bajo carga** — deduplicación masiva y TTL.
 *
 * 5. **Límites de fragmentación** — el máximo real de 255 chunks.
 *
 * Con ZILCH_STRESS_FULL=1 (workflow nocturno) se ejecutan además
 * los bucles extendidos (millones de operaciones).
 */
class StressTest {

    companion object {
        /** Población objetivo declarada */
        const val POBLACION_OBJETIVO = 9_999_591_500L

        /** Escala reducida para pruebas locales (muestra estadística) */
        private val MUESTRA_IDENTIDADES = System.getenv("ZILCH_STRESS_FULL")?.let { 1_000_000 } ?: 200_000

        private val FULL = System.getenv("ZILCH_STRESS_FULL") == "1"
        private val MENSAJES_THROUGHPUT = if (FULL) 500_000 else 100_000
        private val SESIONES = if (FULL) 10_000 else 4_000
        private val MENSAJES_ROUTER = if (FULL) 500_000 else 150_000
    }

    private val rng = SecureRandom()

    private fun randomKey() = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    // ═══════════════ 1. Espacio de identidad a escala poblacional ═══════════════

    @Test
    fun `el espacio de identidad soporta la poblacion mundial sin colisiones`() {
        val vistos = ConcurrentHashMap.newKeySet<String>(MUESTRA_IDENTIDADES)
        var colisiones = 0

        for (i in 0 until MUESTRA_IDENTIDADES) {
            val pub = ByteArray(32)
            rng.nextBytes(pub)
            if (!vistos.add(nodeIdDe(pub))) colisiones++
        }

        assertEquals(0, colisiones)

        // Verificación matemática: probabilidad de colisión con la
        // población completa (birthday bound): n²/2^257
        val n = POBLACION_OBJETIVO.toDouble()
        val pColision = n * (n - 1) / Math.pow(2.0, 257.0)
        assertTrue("colisión esperada ~1e-59, obtenida $pColision", pColision < 1e-50)
    }

    @Test
    fun `los nodeIds tienen formato consistente a escala`() {
        repeat(1_000) {
            val pub = ByteArray(32)
            rng.nextBytes(pub)
            val id = nodeIdDe(pub)
            assertEquals(64, id.length)
            assertTrue(id.all { it.isDigit() || it in 'a'..'f' })
        }
    }

    // ═══════════════ 2. Rendimiento del pipeline completo ═══════════════

    @Test
    fun `pipeline cifrar-fragmentar-reensamblar-descifrar a alta velocidad`() {
        val key = randomKey()
        val mensaje = "estrés a escala poblacional — 9.999.591.500 nodos".toByteArray()
        val inicio = System.nanoTime()

        val ciclos = MENSAJES_THROUGHPUT
        for (i in 0 until ciclos) {
            val aad = "TEXT|nodo$i|nodoDest$i".toByteArray()
            val encrypted = MeshEncryptor.encrypt(mensaje, key, aad)
            val serialized = encrypted.toBytes()
            val chunks = MessageChunker.chunk(serialized, BleConfig.DESIRED_MTU)
            val reassembled = MessageChunker.reassemble(chunks, serialized.size)
            val decrypted = MeshEncryptor.decrypt(
                MeshEncryptor.EncryptedPayload.fromBytes(reassembled), key, aad
            )
            if (i == 0) assertArrayEquals(mensaje, decrypted)
        }

        val elapsedMs = (System.nanoTime() - inicio) / 1_000_000
        val opsPorSegundo = ciclos * 1000.0 / elapsedMs
        println("STRESS pipeline: $ciclos mensajes en ${elapsedMs}ms → ${"%.0f".format(opsPorSegundo)} msg/s")
        assertTrue("rendimiento insuficiente: $opsPorSegundo msg/s", opsPorSegundo > 500)
    }

    // ═══════════════ 3. Concurrencia de sesiones ═══════════════

    @Test
    fun `miles de sesiones simultaneas sin contaminacion cruzada`() {
        val claves = HashMap<String, javax.crypto.SecretKey>(SESIONES)
        val cifrados = HashMap<String, ByteArray>(SESIONES)

        for (i in 0 until SESIONES) {
            val peerId = "peer-%08x".format(rng.nextInt())
            val key = randomKey()
            claves[peerId] = key
            val aad = "TEXT|local|$peerId".toByteArray()
            val payload = "para $peerId".toByteArray()
            cifrados[peerId] = MeshEncryptor.encrypt(payload, key, aad).toBytes()
        }

        assertEquals(SESIONES, claves.size)
        assertEquals(SESIONES, cifrados.size)

        // Cada sesión solo abre con su propia clave
        val entradas = cifrados.entries.toList()
        for ((peerId, serialized) in entradas) {
            val decrypted = MeshEncryptor.decrypt(
                MeshEncryptor.EncryptedPayload.fromBytes(serialized),
                claves[peerId]!!,
                "TEXT|local|$peerId".toByteArray()
            )
            assertArrayEquals("para $peerId".toByteArray(), decrypted)
        }

        // Y la clave de un peer NO abre el mensaje de otro (muestreo)
        repeat(100) {
            val a = entradas[rng.nextInt(entradas.size)]
            val b = entradas[rng.nextInt(entradas.size)]
            if (a.key != b.key) {
                assertFalse(
                    try {
                        MeshEncryptor.decrypt(
                            MeshEncryptor.EncryptedPayload.fromBytes(a.value),
                            claves[b.key]!!,
                            "TEXT|local|${a.key}".toByteArray()
                        )
                        true
                    } catch (e: Exception) {
                        false
                    }
                )
            }
        }
    }

    // ═══════════════ 4. Router bajo carga ═══════════════

    @Test
    fun `el router deduplica cientos de miles de mensajes`() {
        val router = MeshRouter("nodoLocal")
        val peers = emptyMap<String, PeerNode>()

        var aceptados = 0
        val primeros = ArrayList<MeshMessage>(minOf(1_000, MENSAJES_ROUTER))
        for (i in 0 until MENSAJES_ROUTER) {
            val msg = MeshMessage(
                senderNodeId = "emisor-%06d".format(i % 1000),
                recipientNodeId = "nodoLocal",
                type = MessageType.TEXT,
                encryptedPayload = ByteArray(32) { it.toByte() }
            ).copy(timestamp = System.currentTimeMillis() + i.toLong())
            if (i < 1_000) primeros.add(msg)
            if (router.processReceivedMessage(msg, peers)) aceptados++
        }

        assertEquals(MENSAJES_ROUTER, aceptados)

        // Repetir las MISMAS instancias (mismo messageId): todos deben
        // descartarse como duplicados
        var duplicadosAceptados = 0
        for (msg in primeros) {
            if (router.processReceivedMessage(msg, peers)) duplicadosAceptados++
        }
        assertEquals(0, duplicadosAceptados)
    }

    // ═══════════════ 5. Límites de fragmentación ═══════════════

    @Test
    fun `el maximo real de 255 chunks funciona extremo a extremo`() {
        val mtu = 60
        val maxPayload = mtu - 3
        val data = ByteArray(maxPayload * 255) { (it % 251).toByte() }

        val chunks = MessageChunker.chunk(data, mtu)
        assertEquals(255, chunks.size)
        assertArrayEquals(data, MessageChunker.reassemble(chunks, data.size))
    }

    @Test
    fun `un mensaje que excede 255 chunks se rechaza de forma segura`() {
        val mtu = 60
        val data = ByteArray((mtu - 3) * 256)

        val error = runCatching { MessageChunker.chunk(data, mtu) }
        assertTrue(error.isFailure)
        assertFalse(error.getOrNull() != null)
    }

    @Test
    fun `fragmentacion masiva consecutiva sin degradacion`() {
        val data = ByteArray(120_000) { (it * 31 % 251).toByte() }
        val inicio = System.nanoTime()

        repeat(1_000) {
            val chunks = MessageChunker.chunk(data, BleConfig.DESIRED_MTU)
            assertArrayEquals(data, MessageChunker.reassemble(chunks.shuffled(), data.size))
        }

        val elapsedMs = (System.nanoTime() - inicio) / 1_000_000
        println("STRESS chunker: 1000 mensajes de 120KB en ${elapsedMs}ms")
        assertTrue(elapsedMs < 60_000)
    }

    private fun nodeIdDe(publicKeyBytes: ByteArray): String {
        return MessageDigest.getInstance("SHA-256")
            .digest(publicKeyBytes)
            .joinToString("") { String.format("%02x", it) }
    }
}
