package com.zilch.blemesh.mesh

import android.util.Log
import com.zilch.blemesh.config.BleConfig
import com.zilch.blemesh.message.MeshMessage
import kotlinx.coroutines.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * MeshRouter — Enrutamiento multihop de mensajes en la red mesh.
 *
 * ══════════════════════════════════════════════════════════════════════
 *  DECISIÓN DE SEGURIDAD: ENRUTAMIENTO
 * ══════════════════════════════════════════════════════════════════════
 *
 * Protocolo de flooding controlado con TTL:
 *
 * 1. Cuando un nodo recibe un mensaje, verifica:
 *    a. ¿El emisor está bloqueado? → descartar (no procesar ni reenviar)
 *    b. ¿Ya lo procesé? (deduplicación por messageId) → descartar
 *    c. ¿Es para mí? → entregar
 *    d. ¿Puedo retransmitir? (rol + relayEnabled + TTL + presupuesto)
 *       → reenviar a los peers candidatos
 *    e. Si no puedo retransmitir y soy nodo de almacenamiento,
 *       conservar el mensaje cifrado para el destinatario ausente
 *
 * 2. PROTECCIÓN CONTRA TORMENTAS DE RETRANSMISIÓN:
 *    - TTL (saltos máximos) en cada mensaje
 *    - Deduplicación atómica por messageId
 *    - Presupuesto de retransmisiones por ventana de tiempo
 *      (un nodo malicioso o un loop no pueden amplificar sin límite)
 *
 * 3. SEGURIDAD:
 *    - Los relays NUNCA necesitan claves privadas ajenas: el payload
 *      viaja cifrado de extremo a extremo y solo el header es visible
 *    - Lista de bloqueo por nodeId: un nodo excluido no recibe ni
 *      origina tráfico a través de este nodo
 *    - El TTL impide amplificación infinita
 *
 * TOPOLOGÍA MULTIHOP:
 * ┌───────┐    BLE    ┌───────┐    BLE    ┌───────┐    BLE    ┌───────┐
 * │Nodo A │ ←───────→ │Nodo B │ ←───────→ │Nodo C │ ←───────→ │Nodo D │
 * └───────┘           └───────┘           └───────┘           └───────┘
 *
 * Si A quiere enviar a D, B y C actúan como relays. Si B desaparece,
 * el flooding encuentra rutas alternativas si existen.
 */
class MeshRouter(private val myNodeId: String) {

    companion object {
        private const val TAG = "MeshRouter"

        /**
         * Intervalo mínimo entre purgas del cache. Purgar en cada
         * inserción (cuando el cache supera su tamaño objetivo) es O(n)
         * por mensaje: con tráfico alto convierte el router en O(n²) y
         * agota batería/CPU. Una purga por segundo basta para que el
         * cache no crezca sin límite dentro de su ventana de TTL.
         */
        private const val PURGE_INTERVAL_MS = 1_000L

        /**
         * Máximo de retransmisiones por ventana de tiempo (anti-tormenta).
         * Un relay sano en una malla local rara vez supera este valor;
         * un loop de enrutamiento o un nodo malicioso lo agota al instante.
         */
        private const val RELAY_BUDGET_PER_WINDOW = 256

        /** Duración de la ventana del presupuesto de relay */
        private const val RELAY_WINDOW_MS = 10_000L

        /** Máximo de mensajes almacenados por destinatario (nodo STORAGE) */
        private const val MAX_STORED_PER_RECIPIENT = 64

        /** Máximo total de mensajes almacenados para terceros */
        private const val MAX_STORED_TOTAL = 512
    }

    /** Cache de mensajes procesados (para deduplicación) */
    private val processedMessages = ConcurrentHashMap<String, Long>()

    /** Última vez que se disparó una purga (rate-limit) */
    private val lastPurgeMs = AtomicLong(0L)

    /** Nodos excluidos por el usuario: nodeId → timestamp del bloqueo */
    private val blockedNodes = ConcurrentHashMap<String, Long>()

    /** Mensajes cifrados guardados para destinatarios ausentes (rol STORAGE) */
    private val storedForOffline = ConcurrentHashMap<String, ArrayDeque<MeshMessage>>()

    /** Total de mensajes almacenados para terceros */
    private val storedTotal = AtomicInteger(0)

    /** Ventana actual del presupuesto de relay */
    private val relayWindowStart = AtomicLong(0L)

    /** Retransmisiones consumidas en la ventana actual */
    private val relaysInWindow = AtomicInteger(0)

    /** Callback para mensajes destinados a este nodo */
    private var onMessageReceived: ((MeshMessage) -> Unit)? = null

    /**
     * Callback para mensajes retransmitidos.
     * Recibe el mensaje con TTL decrementado y los peers candidatos
     * seleccionados por el router (sin bloqueados, sin el emisor).
     */
    private var onMessageForwarded: ((MeshMessage, Collection<PeerNode>) -> Unit)? = null

    /** Scope para tareas de limpieza */
    private var routerScope: CoroutineScope? = null

    /** Rol actual del nodo (adaptativo) */
    @Volatile
    var role: NodeRole = NodeRole.RELAY
        private set

    /** El usuario puede desactivar la retransmisión de terceros */
    @Volatile
    var relayEnabled: Boolean = true
        private set

    // ═══════════════════════════════════════════════════════════════════
    //  ROLES Y POLÍTICA DE RELAY
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Cambia el rol del nodo dinámicamente.
     * El rol determina si se retransmite, si se almacena para ausentes
     * y la frecuencia de descubrimiento.
     */
    fun setRole(newRole: NodeRole) {
        role = newRole
        relayEnabled = newRole.relaysOthers
        Log.i(TAG, "Rol del nodo cambiado a $newRole (relay=$relayEnabled)")
    }

    /** Desactiva la retransmisión de mensajes de terceros (preferencia del usuario) */
    fun disableRelay() {
        relayEnabled = false
        Log.i(TAG, "Retransmisión de terceros desactivada por el usuario")
    }

    /** Reactiva la retransmisión si el rol actual lo permite */
    fun enableRelay() {
        relayEnabled = role.relaysOthers
    }

    // ═══════════════════════════════════════════════════════════════════
    //  LISTA DE BLOQUEO
    // ═══════════════════════════════════════════════════════════════════

    /** Excluye a un nodo: no se le entrega nada ni se retransmite su tráfico */
    fun blockNode(nodeId: String) {
        blockedNodes[nodeId] = System.currentTimeMillis()
        Log.i(TAG, "Nodo bloqueado: ${nodeId.take(16)}...")
    }

    /** Revoca el bloqueo de un nodo */
    fun unblockNode(nodeId: String) {
        blockedNodes.remove(nodeId)
    }

    fun isBlocked(nodeId: String): Boolean = blockedNodes.containsKey(nodeId)

    fun blockedNodeIds(): Set<String> = blockedNodes.keys.toSet()

    // ═══════════════════════════════════════════════════════════════════
    //  ALMACENAMIENTO PARA DESTINATARIOS AUSENTES (ROL STORAGE)
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Entrega los mensajes cifrados que este nodo conservaba para un
     * destinatario que vuelve a estar disponible.
     * Los mensajes salen con TTL fresco para poder llegar en multihop.
     */
    fun drainStoredMessages(recipientNodeId: String): List<MeshMessage> {
        val queue = storedForOffline.remove(recipientNodeId) ?: return emptyList()
        synchronized(queue) {
            storedTotal.addAndGet(-queue.size)
            return queue.map { it.copy(ttl = BleConfig.MAX_MESH_TTL) }
        }
    }

    /** Número total de mensajes almacenados para terceros */
    fun storedMessageCount(): Int = storedTotal.get()

    // ═══════════════════════════════════════════════════════════════════
    //  API PÚBLICA
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Inicia el router con limpieza periódica del cache.
     */
    fun start(scope: CoroutineScope) {
        routerScope = scope

        // Programar limpieza periódica del cache de deduplicación
        scope.launch {
            while (isActive) {
                delay(BleConfig.MESSAGE_CACHE_TTL_MS)
                purgeExpiredMessages()
            }
        }

        Log.d(TAG, "Router iniciado para nodo: ${myNodeId.take(16)}...")
    }

    /**
     * Procesa un mensaje recibido.
     *
     * Este es el punto de entrada principal del router.
     * Se llama cuando se recibe un mensaje desde cualquier fuente
     * (conexión BLE directa, relay de otro nodo, etc.)
     *
     * @param message Mensaje recibido
     * @param peers Peers conectados para posibles reenvíos
     * @return true si el mensaje fue procesado/entregado,
     *         false si fue descartado, almacenado o retransmitido
     */
    fun processReceivedMessage(
        message: MeshMessage,
        peers: Map<String, PeerNode>
    ): Boolean {
        // ═════ PASO 0: Nodos bloqueados ═════
        // No procesar, no entregar y no retransmitir tráfico de un nodo excluido
        if (isBlocked(message.senderNodeId)) {
            Log.d(TAG, "Mensaje descartado: emisor bloqueado ${message.senderNodeId.take(8)}")
            return false
        }

        // ═════ PASO 1: Deduplicación atómica (putIfAbsent) ═════
        // Usamos putIfAbsent para evitar la condición TOCTOU entre
        // isAlreadyProcessed() y markAsProcessed().
        val previousTimestamp = processedMessages.putIfAbsent(
            message.messageId, System.currentTimeMillis()
        )
        if (previousTimestamp != null &&
            System.currentTimeMillis() - previousTimestamp < BleConfig.MESSAGE_CACHE_TTL_MS
        ) {
            Log.d(TAG, "Mensaje duplicado descartado: ${message.messageId.take(8)}")
            return false
        }

        // Evitar que el cache crezca indefinidamente — con rate-limit
        // para no convertir cada inserción en un escaneo completo (O(n²))
        if (processedMessages.size > BleConfig.RECENT_MESSAGES_CACHE_SIZE) {
            val now2 = System.currentTimeMillis()
            val last = lastPurgeMs.get()
            if (now2 - last > PURGE_INTERVAL_MS &&
                lastPurgeMs.compareAndSet(last, now2)
            ) {
                purgeExpiredMessages()
            }
        }

        // ═════ PASO 2: Verificar TTL ═════
        if (message.isExpired) {
            Log.d(TAG, "Mensaje expirado (TTL=0): ${message.messageId.take(8)}")
            storeForOfflineRecipient(message)
            return false
        }

        // ═════ PASO 3: ¿Es para mí? ═════
        if (message.recipientNodeId == null || message.recipientNodeId == myNodeId) {
            Log.i(TAG, "Mensaje entregado: ${message.messageId.take(8)}")
            onMessageReceived?.invoke(message)
            return true
        }

        // ═════ PASO 4: ¿Puedo retransmitir? ═════
        if (!canRelay()) {
            storeForOfflineRecipient(message)
            return false
        }

        val candidates = selectRelayCandidates(message, peers)
        if (candidates.isEmpty()) {
            storeForOfflineRecipient(message)
            return false
        }

        if (!consumeRelayBudget()) {
            Log.w(TAG, "Presupuesto de relay agotado — mensaje almacenado, no retransmitido")
            storeForOfflineRecipient(message)
            return false
        }

        // ═════ PASO 5: Reenviar a los candidatos seleccionados ═════
        Log.d(TAG, "Reenviando mensaje a ${candidates.size} peers: ${message.messageId.take(8)}")
        val forwarded = message.decrementTtl()
        onMessageForwarded?.invoke(forwarded, candidates)

        return false
    }

    /**
     * Verifica si un messageId ya fue procesado.
     */
    fun isAlreadyProcessed(messageId: String): Boolean {
        val timestamp = processedMessages[messageId] ?: return false
        return System.currentTimeMillis() - timestamp < BleConfig.MESSAGE_CACHE_TTL_MS
    }

    /**
     * Elimina mensajes expirados del cache.
     */
    private fun purgeExpiredMessages() {
        val now = System.currentTimeMillis()
        val expired = processedMessages.entries.filter {
            now - it.value > BleConfig.MESSAGE_CACHE_TTL_MS
        }.map { it.key }

        expired.forEach { processedMessages.remove(it) }

        if (expired.isNotEmpty()) {
            Log.d(TAG, "Cache limpiado: ${expired.size} mensajes expirados")
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    //  LÓGICA DE RETRANSMISIÓN
    // ═══════════════════════════════════════════════════════════════════

    private fun canRelay(): Boolean = relayEnabled && role.relaysOthers

    /**
     * Presupuesto de retransmisión por ventana de tiempo.
     * Protege la batería y evita que un loop o un nodo malicioso
     * conviertan este nodo en un amplificador infinito.
     */
    private fun consumeRelayBudget(): Boolean {
        val now = System.currentTimeMillis()
        val windowStart = relayWindowStart.get()
        if (now - windowStart > RELAY_WINDOW_MS) {
            if (relayWindowStart.compareAndSet(windowStart, now)) {
                relaysInWindow.set(0)
            }
        }
        return relaysInWindow.incrementAndGet() <= RELAY_BUDGET_PER_WINDOW
    }

    /**
     * Selecciona a quién retransmitir.
     *
     * - Nunca de vuelta al emisor (salto innecesario; el dedup lo
     *   absorbería, pero mejor no gastar el presupuesto)
     * - Nunca a nodos bloqueados
     * - Si el destinatario está directamente conectado, SOLO a él:
     *   entrega directa en un salto sin inundar la red
     * - En caso contrario, flooding controlado al resto de peers
     *   (el TTL y el dedup de cada nodo detienen la tormenta)
     */
    private fun selectRelayCandidates(
        message: MeshMessage,
        peers: Map<String, PeerNode>
    ): Collection<PeerNode> {
        val direct = peers[message.recipientNodeId]
        if (direct != null && !isBlocked(direct.nodeId)) {
            return listOf(direct)
        }
        return peers.values.filter {
            it.nodeId != message.senderNodeId && !isBlocked(it.nodeId)
        }
    }

    /**
     * Si este nodo es de almacenamiento y el mensaje va destinado a un
     * tercero al que no podemos llegar ahora, lo conservamos cifrado.
     * Los relays no pueden leer el contenido: solo se guarda el payload.
     */
    private fun storeForOfflineRecipient(message: MeshMessage) {
        val recipient = message.recipientNodeId ?: return
        if (!role.storesForOffline) return
        // El mensaje NO se procesó (ni se entregó ni se reenvió): quitarlo
        // del cache de dedup para que, al drenarlo localmente cuando el
        // destinatario reaparezca, este mismo nodo no lo descarte como
        // duplicado de sí mismo.
        processedMessages.remove(message.messageId)
        if (storedTotal.get() >= MAX_STORED_TOTAL) {
            Log.w(TAG, "Almacenamiento para terceros lleno — mensaje descartado")
            return
        }
        val queue = storedForOffline.getOrPut(recipient) { ArrayDeque() }
        synchronized(queue) {
            if (queue.size >= MAX_STORED_PER_RECIPIENT) {
                queue.removeFirst()
                storedTotal.decrementAndGet()
            }
            queue.addLast(message)
            storedTotal.incrementAndGet()
        }
        Log.d(TAG, "Mensaje almacenado para ${recipient.take(8)}... (entrega diferida)")
    }

    // ═══════════════════════════════════════════════════════════════════
    //  CALLBACKS
    // ═══════════════════════════════════════════════════════════════════

    fun setOnMessageReceived(listener: (MeshMessage) -> Unit) {
        onMessageReceived = listener
    }

    fun setOnMessageForwarded(listener: (MeshMessage, Collection<PeerNode>) -> Unit) {
        onMessageForwarded = listener
    }

    /**
     * Detiene el router y limpia el cache.
     */
    fun stop() {
        routerScope?.cancel()
        routerScope = null
        processedMessages.clear()
        storedForOffline.clear()
        storedTotal.set(0)
    }
}
