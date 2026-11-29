package com.zilch.blemesh.mesh

import com.zilch.blemesh.message.MeshMessage
import com.zilch.blemesh.message.MessageType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MultiHopMeshTest — Red mesh multihop sobre routers encadenados.
 *
 * ══════════════════════════════════════════════════════════════════════
 *  CLASIFICACIÓN HONESTA DE ESTAS PRUEBAS
 * ══════════════════════════════════════════════════════════════════════
 *
 * Son SIMULACIONES de la capa de enrutamiento: la capa física BLE se
 * sustituye por entrega directa de mensajes entre routers conectados
 * en un grafo. Validan la LÓGICA multihop (TTL, dedup, relay, roles,
 * almacenamiento, bloqueo, tormentas) — NO la radio. La validación con
 * dispositivos Android físicos sigue pendiente y la malla no se
 * considera terminada sin ella (ver docs/AUDITORIA-2026-11.md).
 */
class MultiHopMeshTest {

    // ═══════════════════════════════════════════════════════════════════
    //  Arnés: red de routers conectados por enlaces lógicos
    // ═══════════════════════════════════════════════════════════════════

    /** Red simulada de nodos mesh con enlaces bidireccionales */
    private class MeshNet {
        val routers = mutableMapOf<String, MeshRouter>()
        val links = mutableSetOf<Pair<String, String>>()
        val delivered = mutableListOf<Pair<String, String>>()

        fun addNode(id: String, role: NodeRole = NodeRole.RELAY): MeshRouter {
            val router = MeshRouter(id)
            router.setRole(role)
            router.setOnMessageReceived { msg ->
                delivered.add(id to msg.messageId)
            }
            router.setOnMessageForwarded { msg, candidates ->
                forward(id, msg, candidates)
            }
            routers[id] = router
            return router
        }

        /** Entrega física simulada: solo llegan mensajes por enlaces vivos */
        fun forward(id: String, msg: MeshMessage, candidates: Collection<PeerNode>) {
            for (candidate in candidates) {
                if (hasLink(id, candidate.nodeId)) {
                    routers[candidate.nodeId]?.processReceivedMessage(
                        msg, peersOf(candidate.nodeId)
                    )
                }
            }
        }

        fun link(a: String, b: String) {
            links.add(norm(a, b))
        }

        fun unlink(a: String, b: String) {
            links.remove(norm(a, b))
        }

        fun hasLink(a: String, b: String): Boolean = links.contains(norm(a, b))

        /** Peers conectados de un nodo según los enlaces actuales */
        fun peersOf(id: String): Map<String, PeerNode> {
            return routers.keys.filter { it != id && hasLink(id, it) }
                .associateWith { peerId ->
                    PeerNode(
                        nodeId = peerId,
                        fingerprint = "fp-$peerId",
                        publicKeyBytes = ByteArray(32) { 1 },
                        bleAddress = "AA:BB:CC:DD:00:${peerId.hashCode().and(0xFF)}"
                    )
                }
        }

        /**
         * Inyecta un mensaje en la red desde `from` y devuelve si llegó
         * a su destinatario. El emisor siempre actúa como origen del mesh:
         * `processReceivedMessage` devolverá false al retransmitir, por lo
         * que el resultado real se mide sobre las entregas observadas.
         */
        fun send(from: String, to: String, text: String, ttl: Int = 16): Boolean {
            val msg = MeshMessage(
                senderNodeId = from,
                recipientNodeId = to,
                type = MessageType.TEXT,
                ttl = ttl,
                encryptedPayload = text.toByteArray(Charsets.UTF_8)
            )
            routers.getValue(from).processReceivedMessage(msg, peersOf(from))
            return delivered.any { it.first == to && it.second == msg.messageId }
        }

        private fun norm(a: String, b: String) = if (a < b) a to b else b to a
    }

    // ═══════════════════════════════════════════════════════════════════

    @Test
    fun `dos dispositivos con conexion directa se entregan en un salto`() {
        val net = MeshNet()
        net.addNode("A")
        net.addNode("B")
        net.link("A", "B")

        assertTrue(net.send("A", "B", "hola"))
        assertEquals(1, net.delivered.size)
        assertEquals("B", net.delivered[0].first)
    }

    @Test
    fun `tres dispositivos en cadena entregan por un relay intermedio`() {
        val net = MeshNet()
        net.addNode("A")
        net.addNode("B")
        net.addNode("C")
        net.link("A", "B")
        net.link("B", "C")

        assertTrue(net.send("A", "C", "mensaje multihop"))
        assertEquals(listOf("C"), net.delivered.map { it.first })
    }

    @Test
    fun `cadena de cinco dispositivos entrega al final`() {
        val net = MeshNet()
        for (id in listOf("A", "B", "C", "D", "E")) net.addNode(id)
        net.link("A", "B"); net.link("B", "C"); net.link("C", "D"); net.link("D", "E")

        assertTrue(net.send("A", "E", "profundidad 4"))
        assertEquals(listOf("E"), net.delivered.map { it.first })
    }

    @Test
    fun `cadena de diez dispositivos entrega con ttl suficiente`() {
        val net = MeshNet()
        val ids = (1..10).map { "N$it" }
        ids.forEach { net.addNode(it) }
        ids.zipWithNext().forEach { (a, b) -> net.link(a, b) }

        assertTrue(net.send(ids.first(), ids.last(), "cadena larga"))
        assertEquals(listOf(ids.last()), net.delivered.map { it.first })
    }

    @Test
    fun `cadena mas larga que el ttl no entrega nunca`() {
        val net = MeshNet()
        val ids = (1..10).map { "N$it" }
        ids.forEach { net.addNode(it) }
        ids.zipWithNext().forEach { (a, b) -> net.link(a, b) }

        // TTL 3 para 9 saltos: el mensaje muere a mitad de camino
        assertFalse(net.send(ids.first(), ids.last(), "nunca llega", ttl = 3))
        assertTrue(net.delivered.isEmpty())
    }

    @Test
    fun `topologia con dos rutas entrega una sola vez`() {
        val net = MeshNet()
        net.addNode("A")
        net.addNode("B")
        net.addNode("C")
        net.addNode("D")
        net.link("A", "B"); net.link("B", "D")
        net.link("A", "C"); net.link("C", "D")

        assertTrue(net.send("A", "D", "diamante"))
        assertEquals(1, net.delivered.size)
        assertEquals("D", net.delivered[0].first)
    }

    @Test
    fun `desaparicion de un nodo intermedio se recupera con ruta alternativa`() {
        val net = MeshNet()
        net.addNode("A")
        net.addNode("B")
        net.addNode("C")
        net.addNode("D")
        net.link("A", "B"); net.link("B", "D")
        net.link("A", "C"); net.link("C", "D")

        // B desaparece: la ruta A-C-D sigue viva
        net.unlink("A", "B")
        net.unlink("B", "D")

        assertTrue(net.send("A", "D", "sin B"))
        assertEquals(1, net.delivered.size)
        assertEquals("D", net.delivered[0].first)
    }

    @Test
    fun `sin ruta alternativa la cadena rota no entrega`() {
        val net = MeshNet()
        net.addNode("A")
        net.addNode("B")
        net.addNode("C")
        net.link("A", "B"); net.link("B", "C")

        net.unlink("A", "B")

        assertFalse(net.send("A", "C", "aislado"))
        assertTrue(net.delivered.isEmpty())
    }

    @Test
    fun `reconexion del enlace restaura la entrega`() {
        val net = MeshNet()
        net.addNode("A")
        net.addNode("B")
        net.addNode("C")
        net.link("A", "B"); net.link("B", "C")

        net.unlink("A", "B")
        assertFalse(net.send("A", "C", "primero"))

        net.link("A", "B")
        assertTrue(net.send("A", "C", "segundo"))
        assertEquals(1, net.delivered.size)
        assertEquals("C", net.delivered[0].first)
    }

    @Test
    fun `mensajes duplicados se entregan una sola vez en la malla`() {
        val net = MeshNet()
        net.addNode("A")
        net.addNode("B")
        net.addNode("C")
        net.link("A", "B"); net.link("A", "C"); net.link("B", "C")

        val msg = MeshMessage(
            senderNodeId = "A",
            recipientNodeId = "C",
            type = MessageType.TEXT,
            encryptedPayload = "dup".toByteArray()
        )
        net.routers.getValue("A").processReceivedMessage(msg, net.peersOf("A"))
        val firstCount = net.delivered.size
        assertTrue(firstCount >= 1)

        // El mismo messageId reinyectado en cualquier nodo se descarta
        net.routers.getValue("B").processReceivedMessage(
            msg.copy(ttl = 10), net.peersOf("B")
        )
        assertEquals(firstCount, net.delivered.size)
    }

    @Test
    fun `nodo con relay desactivado no retransmite a terceros`() {
        val net = MeshNet()
        net.addNode("A")
        net.addNode("B")
        net.addNode("C")
        net.link("A", "B"); net.link("B", "C")

        net.routers.getValue("B").disableRelay()

        assertFalse(net.send("A", "C", "sin relay"))
        assertTrue(net.delivered.isEmpty())
    }

    @Test
    fun `nodo de bajo consumo no retransmite`() {
        val net = MeshNet()
        net.addNode("A")
        net.addNode("B", role = NodeRole.LOW_POWER)
        net.addNode("C")
        net.link("A", "B"); net.link("B", "C")

        assertFalse(net.send("A", "C", "ahorro"))
        assertTrue(net.delivered.isEmpty())
    }

    @Test
    fun `nodo de almacenamiento guarda para ausente y entrega al volver`() {
        val net = MeshNet()
        net.addNode("A")
        net.addNode("S", role = NodeRole.STORAGE)
        net.addNode("C")
        net.link("A", "S")
        // C aún no está en la red: S no puede llegar a él

        val msg = MeshMessage(
            senderNodeId = "A",
            recipientNodeId = "C",
            type = MessageType.TEXT,
            encryptedPayload = "para C".toByteArray()
        )
        net.routers.getValue("A").processReceivedMessage(msg, net.peersOf("A"))

        assertEquals(1, net.routers.getValue("S").storedMessageCount())

        // C reaparece: S drena los mensajes diferidos con TTL fresco
        val drained = net.routers.getValue("S").drainStoredMessages("C")
        assertEquals(1, drained.size)
        assertEquals(16, drained[0].ttl)
        assertEquals(0, net.routers.getValue("S").storedMessageCount())

        // Y con C ya conectado, el mensaje drenado llega
        net.addNode("C")
        net.link("S", "C")
        net.routers.getValue("S").processReceivedMessage(
            drained[0], net.peersOf("S")
        )
        assertEquals(listOf("C"), net.delivered.map { it.first })
    }

    @Test
    fun `nodo bloqueado no entrega ni retransmite su trafico`() {
        val net = MeshNet()
        net.addNode("A")
        net.addNode("M")
        net.addNode("C")
        net.link("A", "M"); net.link("M", "C")

        net.routers.getValue("M").blockNode("A")

        assertFalse(net.send("A", "C", "spam"))
        assertTrue(net.delivered.isEmpty())
        assertTrue(net.routers.getValue("M").isBlocked("A"))
    }

    @Test
    fun `la tormenta de retransmisiones queda acotada por el presupuesto`() {
        val net = MeshNet()
        net.addNode("A")
        net.addNode("B")
        net.addNode("C")
        net.addNode("D")
        net.link("A", "B"); net.link("B", "C"); net.link("C", "D")

        // 600 mensajes inyectados en el primer relay (B) hacia D:
        // el presupuesto de B (256 por ventana de 10 s) acota cuántos
        // retransmite; el resto se almacenan en lugar de amplificarse
        var entregados = 0
        repeat(600) { i ->
            val msg = MeshMessage(
                senderNodeId = "A",
                recipientNodeId = "D",
                type = MessageType.TEXT,
                ttl = 16,
                encryptedPayload = "msg $i".toByteArray()
            )
            val reenviado = net.routers.getValue("B")
                .processReceivedMessage(msg, net.peersOf("B"))
            if (net.delivered.size > entregados) entregados = net.delivered.size
            if (!reenviado && i < 256) {
                // los primeros mensajes sí debieron fluir hacia D
            }
        }

        // Sin presupuesto, 600 mensajes generan 600 entregas y amplificación
        // por C; con presupuesto, la tormenta queda acotada por debajo
        assertTrue(
            "la tormenta debe quedar acotada: ${net.delivered.size}",
            net.delivered.size in 200..300
        )
        // Y ninguna entrega se duplicó (dedup intacto bajo tormenta)
        assertEquals(net.delivered.size, net.delivered.distinct().size)
    }

    @Test
    fun `la entrega a un destinatario directo no inunda el resto de la red`() {
        val net = MeshNet()
        net.addNode("A")
        net.addNode("B")
        net.addNode("C")
        net.addNode("D")
        net.link("A", "B"); net.link("B", "C"); net.link("C", "D"); net.link("A", "C")

        val forwardTargets = mutableListOf<String>()
        net.routers.getValue("A").setOnMessageForwarded { msg, candidates ->
            candidates.forEach { forwardTargets.add(it.nodeId) }
            net.forward("A", msg, candidates)
        }

        // B es el destinatario y está directamente conectado a A:
        // solo se retransmite a él, nunca a C ni D
        assertTrue(net.send("A", "B", "directo"))
        assertEquals(1, net.delivered.size)
        assertEquals(listOf("B"), forwardTargets)
    }
}
