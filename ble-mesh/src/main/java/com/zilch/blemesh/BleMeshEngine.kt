package com.zilch.blemesh

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanResult
import android.content.Context
import android.util.Log
import com.zilch.blemesh.advertising.BleAdvertiser
import com.zilch.blemesh.config.BleConfig
import com.zilch.blemesh.encryption.MeshEncryptor
import com.zilch.blemesh.encryption.MessageSigner
import com.zilch.blemesh.encryption.SessionRatchet
import com.zilch.blemesh.exception.BleMeshException
import com.zilch.blemesh.gatt.GattClientManager
import com.zilch.blemesh.gatt.GattServerManager
import com.zilch.blemesh.message.MeshMessage
import com.zilch.blemesh.message.MessageChunker
import com.zilch.blemesh.message.MessageType
import com.zilch.blemesh.mesh.MeshRouter
import com.zilch.blemesh.mesh.PeerNode
import com.zilch.blemesh.transfer.FileTransferManager
import com.zilch.blemesh.scanning.BleScanner
import com.zilch.blemesh.session.NearbyChatSession
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.SecretKey

/**
 * BleMeshEngine — Fachada principal del módulo BLE Mesh.
 *
 * ═══════════════════════════════════════════════════════════════════════════
 *  ARQUITECTURA DEL MÓDULO BLE MESH
 * ═══════════════════════════════════════════════════════════════════════════
 *
 * Este orquestador integra todos los componentes BLE:
 *
 * ┌─────────────────────────────────────────────────────────────────┐
 * │                       BleMeshEngine                            │
 * │  (Fachada que orquesta scanner, advertiser, GATT y mesh)       │
 * ├──────────┬──────────┬──────────┬──────────┬────────────────────┤
 * │Advertiser│ Scanner  │GATT Srv  │GATT Cln  │ MeshRouter         │
 * │(Anuncia  │(Busca    │(Recibe   │(Envía    │(Enruta mensajes   │
 * │presencia)│ peers)   │conexión) │datos)    │entre nodos)       │
 * ├──────────┴──────────┴──────────┴──────────┴────────────────────┤
 * │  MeshEncryptor (cifra/descifra mensajes)                       │
 * │  MessageChunker (fragmenta para MTU BLE)                       │
 * │  NearbyChatSession (gestiona sesiones de chat cercano)         │
 * └────────────────────────────────────────────────────────────────┘
 *
 * USO:
 * ```kotlin
 * val mesh = BleMeshEngine.getInstance(context)
 *
 * // Iniciar (necesita permisos BLE)
 * mesh.start(lifecycleScope, myNodeId, publicKeyBytes)
 *
 * // Descubrir peers cercanos
 * mesh.startDiscovery()
 *
 * // Enviar mensaje a un peer
 * mesh.sendMessage(peerNodeId, "Hola, estoy cerca!")
 *
 * // Recibir mensajes
 * mesh.setOnMessageReceived { message ->
 *     // message.content = texto descifrado
 * }
 *
 * // Parada de emergencia
 * mesh.emergencyDestroy()
 * ```
 */
class BleMeshEngine private constructor(private val context: Context) {

    companion object {
        private const val TAG = "BleMeshEngine"
        private const val MAX_PENDING_PACKETS_PER_PEER = 256
        private const val PENDING_FLUSH_INTERVAL_MS = 10_000L
        private const val VOICE_CALL_KEY_LABEL = "zilch-voice-call-v1"

        /** Máximo de mensajes a medio reensamblar simultáneamente */
        private const val MAX_REASSEMBLY_BUFFERS = 64

        /** Vida útil de un buffer de reensamblado incompleto */
        private const val REASSEMBLY_TTL_MS = 60_000L

        @Volatile
        private var instance: BleMeshEngine? = null

        fun getInstance(context: Context): BleMeshEngine {
            return instance ?: synchronized(this) {
                instance ?: BleMeshEngine(context.applicationContext).also {
                    instance = it
                }
            }
        }

        @Synchronized
        fun destroyInstance() {
            instance?.emergencyDestroy()
            instance = null
        }
    }

    // ── Componentes internos ────────────────────────────────────────

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bleAdvertiser = BleAdvertiser(context)
    private val bleScanner = BleScanner(context)
    private val gattServer = GattServerManager(context)
    private val gattClient = GattClientManager(context)

    /** Transferencia de archivos reanudable (manifest + SHA-256) sobre la malla */
    private val fileTransfer = FileTransferManager()

    /** Grupos cifrados E2E (claves de grupo + sobres) */
    private val groupManager = com.zilch.blemesh.group.GroupManager()

    // ── Estado ──────────────────────────────────────────────────────

    private var meshRouter: MeshRouter? = null
    private val knownPeers = ConcurrentHashMap<String, PeerNode>()
    private val _sessionMap = ConcurrentHashMap<String, NearbyChatSession>()
    private val sharedKeys = ConcurrentHashMap<String, SecretKey>()

    /** Buffers de reensamblado de chunks: clave = (emisor, timestamp del mensaje) */
    private val reassemblyBuffers = java.util.concurrent.ConcurrentHashMap<ChunkKey, java.util.TreeMap<Int, ByteArray>>()

    /** Agrupa los chunks de un mismo mensaje original */
    private data class ChunkKey(val senderNodeId: String, val timestamp: Long)

    /** AAD compartido: autentica los campos del header junto al ciphertext */
    private fun payloadAad(type: MessageType, senderNodeId: String, recipientNodeId: String?): ByteArray {
        return (type.name + "|" + senderNodeId + "|" + (recipientNodeId ?: "")).toByteArray()
    }

    @Volatile
    private var myNodeId: String = ""

    @Volatile
    private var myPublicKeyBytes: ByteArray = ByteArray(0)

    /** Clave privada X25519 local (derivada de la semilla de identidad) */
    @Volatile
    private var myX25519PrivateKeyBytes: ByteArray? = null

    /** Clave privada Ed25519 local para firmar mensajes salientes */
    @Volatile
    private var mySigningPrivateKeyBytes: ByteArray? = null

    /** Ratchets simétricos por peer (forward secrecy por mensaje) */
    private val ratchets = ConcurrentHashMap<String, SessionRatchet>()

    private var engineScope: CoroutineScope? = null

    /** Estado de discovery */
    private val _isDiscovering = MutableStateFlow(false)
    val isDiscovering: StateFlow<Boolean> = _isDiscovering.asStateFlow()

    /** Peers descubiertos y conectados */
    private val _peers = MutableStateFlow<Map<String, PeerNode>>(emptyMap())
    val peers: StateFlow<Map<String, PeerNode>> = _peers.asStateFlow()

    /** Sesiones de chat activas */
    private val _activeSessions = MutableStateFlow<List<NearbyChatSession>>(emptyList())
    val activeSessions: StateFlow<List<NearbyChatSession>> = _activeSessions.asStateFlow()

    /** Callbacks */
    private var onPeerDiscovered: ((PeerNode) -> Unit)? = null
    private var onMessageReceived: ((NearbyChatSession, String) -> Unit)? = null
    private var onSessionCreated: ((NearbyChatSession) -> Unit)? = null
    private var onSessionClosed: ((NearbyChatSession) -> Unit)? = null
    private var onAudioReceived: ((senderNodeId: String, encryptedChunk: ByteArray) -> Unit)? = null

    /** ACK de entrega final recibido: (messageId original, nodeId que confirmó) */
    private var onDeliveryAck: ((acknowledgedMessageId: String, fromNodeId: String) -> Unit)? = null

    /** Archivo recibido completo y verificado: (emisor, manifest, bytes) */
    private var onFileReceived: ((senderNodeId: String, manifest: FileTransferManager.Manifest, data: ByteArray) -> Unit)? = null

    /** Mensaje de grupo descifrado: (groupId, senderNodeId, fingerprint|"", texto) */
    private var onGroupMessage: ((groupId: String, senderNodeId: String, senderFingerprint: String, text: String) -> Unit)? = null

    /** Cola store-and-forward: nodeId → paquetes serializados pendientes de entrega */
    private val pendingQueue = ConcurrentHashMap<String, MutableList<ByteArray>>()

    /** Número de paquetes pendientes de entrega (store-and-forward) */
    private val _pendingCount = MutableStateFlow(0)
    val pendingCount: StateFlow<Int> = _pendingCount.asStateFlow()

    /** Esperas de descubrimiento de servicios GATT: address → deferred */
    private val serviceDiscoveryDeferreds = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    // ════════════════════════════════════════════════════════════════
    //  API PÚBLICA — CICLO DE VIDA
    // ════════════════════════════════════════════════════════════════

    /**
     * Inicia el motor BLE Mesh.
     *
     * @param scope CoroutineScope del componente propietario
     * @param nodeId NodeId del nodo local (SHA-256 de su clave pública)
     * @param publicKeyBytes Clave pública Ed25519 del nodo local
     */
    fun start(
        scope: CoroutineScope,
        nodeId: String,
        publicKeyBytes: ByteArray,
        x25519PrivateKeyBytes: ByteArray? = null,
        signingPrivateKeyBytes: ByteArray? = null
    ) {
        myNodeId = nodeId
        myPublicKeyBytes = publicKeyBytes
        myX25519PrivateKeyBytes = x25519PrivateKeyBytes
        mySigningPrivateKeyBytes = signingPrivateKeyBytes

        engineScope = CoroutineScope(scope.coroutineContext + SupervisorJob())

        // Iniciar router mesh y conectar el reenvío multihop con la capa BLE
        meshRouter = MeshRouter(nodeId)
        meshRouter?.start(engineScope!!)
        meshRouter?.setOnMessageForwarded { message, candidates ->
            relayMessageToPeers(message, candidates)
        }

        // Configurar callbacks del GATT server
        setupGattServerCallbacks()

        // Iniciar servidor GATT con información del peer local
        val peerInfo = buildPeerInfoData(nodeId, publicKeyBytes)
        gattServer.start(peerInfo)

        // Configurar callbacks del GATT client
        setupGattClientCallbacks()

        // Bucle periódico de entrega de la cola store-and-forward
        startPendingFlushLoop()

        Log.i(TAG, "Motor BLE Mesh iniciado — nodeId: ${nodeId.take(16)}...")
    }

    /**
     * Detiene el motor BLE Mesh.
     */
    fun stop() {
        bleAdvertiser.stopAdvertising()
        bleScanner.stopScanning()
        gattServer.stop()
        gattClient.disconnectAll()
        meshRouter?.stop()

        knownPeers.values.forEach { it.wipe() }
        knownPeers.clear()
        _sessionMap.values.forEach { it.close() }
        _sessionMap.clear()
        ratchets.values.forEach { it.wipe() }
        ratchets.clear()
        sharedKeys.clear()
        groupManager.destroyAll()
        pendingQueue.clear()
        _pendingCount.value = 0

        _isDiscovering.value = false
        _peers.value = emptyMap()
        _activeSessions.value = emptyList()

        Log.i(TAG, "Motor BLE Mesh detenido")
    }

    /**
     * Parada de emergencia: destruye TODO.
     */
    fun emergencyDestroy() {
        Log.e(TAG, "EMERGENCIA: Destruyendo motor BLE Mesh")
        stop()
        instance = null
    }

    // ════════════════════════════════════════════════════════════════
    //  API PÚBLICA — DESCUBRIMIENTO
    // ════════════════════════════════════════════════════════════════

    /**
     * Inicia el descubrimiento de peers cercanos.
     * Activa tanto el advertising como el escaneo simultáneamente.
     */
    fun startDiscovery() {
        bleAdvertiser.startAdvertising()
        bleScanner.startScanning { result ->
            handleDiscoveredDevice(result)
        }
        _isDiscovering.value = true
        Log.i(TAG, "Descubrimiento iniciado")
    }

    /**
     * Detiene el descubrimiento.
     */
    fun stopDiscovery() {
        bleAdvertiser.stopAdvertising()
        bleScanner.stopScanning()
        _isDiscovering.value = false
        Log.i(TAG, "Descubrimiento detenido")
    }

    // ════════════════════════════════════════════════════════════════
    //  API PÚBLICA — MENSAJERÍA
    // ════════════════════════════════════════════════════════════════

    /**
     * Envía un mensaje de texto a un peer.
     *
     * El mensaje se cifra con AES-256-GCM, se fragmenta si es necesario,
     * y se envía a través de la conexión BLE GATT.
     *
     * @param peerNodeId NodeId del destinatario
     * @param text Contenido del mensaje en texto plano
     * @throws BleMeshException si el envío falla
     */
    suspend fun sendMessage(peerNodeId: String, text: String) {
        val peer = knownPeers[peerNodeId]
            ?: throw BleMeshException.UnknownPeer(peerNodeId)

        val sent = sendEncryptedPayload(peer, peerNodeId, MessageType.TEXT, text.toByteArray(Charsets.UTF_8))
        if (sent) {
            _sessionMap[peerNodeId]?.addMessage(text, isFromLocal = true)
            Log.i(TAG, "Mensaje enviado a peer: ${peer.fingerprint}")
        } else {
            Log.w(TAG, "Envío parcial — fragmentos en cola para ${peer.fingerprint}")
        }
    }

    /**
     * Envía un archivo a un peer: cifrado E2E, un mensaje FILE_MANIFEST
     * con el manifest y un mensaje FILE_CHUNK por trozo. El receptor
     * reensambla, verifica SHA-256 y entrega vía [setOnFileReceived].
     *
     * Los trozos perdidos (peer desconectado a mitad) quedan en la cola
     * store-and-forward y se reintentan solos; la recepción es reanudable
     * porque los chunks llevan fileId+índice y el receptor puede pedir
     * solo los que falten ([missingFileChunks]).
     *
     * @return el manifest creado (fileId = primeros 8 bytes del SHA-256)
     * @throws BleMeshException si el peer es desconocido o no hay clave
     * @throws IllegalArgumentException si el archivo excede los límites
     */
    suspend fun sendFile(peerNodeId: String, name: String, data: ByteArray): FileTransferManager.Manifest {
        val peer = knownPeers[peerNodeId]
            ?: throw BleMeshException.UnknownPeer(peerNodeId)

        val manifest = fileTransfer.createManifest(name, data)

        withContext(Dispatchers.IO) {
            sendEncryptedPayload(peer, peerNodeId, MessageType.FILE_MANIFEST, fileTransfer.manifestBytes(manifest))
            for (index in 0 until manifest.chunkCount) {
                sendEncryptedPayload(
                    peer, peerNodeId, MessageType.FILE_CHUNK,
                    fileTransfer.chunkBytes(manifest, data, index)
                )
            }
            _sessionMap[peerNodeId]?.addMessage(
                "\uD83D\uDCCE ${manifest.name} (${manifest.size} B)", isFromLocal = true
            )
        }
        Log.i(TAG, "Archivo encolado/enviado a ${peer.fingerprint}: ${manifest.name} (${manifest.chunkCount} chunks)")
        return manifest
    }

    /**
     * Cifra y envía un payload E2E (texto, manifest o chunk de archivo)
     * por el canal GATT, con store-and-forward si el peer no está
     * conectado. Devuelve true si todos los fragmentos se enviaron o
     * quedaron en cola.
     */
    private suspend fun sendEncryptedPayload(
        peer: PeerNode,
        peerNodeId: String,
        type: MessageType,
        plaintext: ByteArray
    ): Boolean {
        val staticKey = sharedKeys[peerNodeId]
            ?: throw BleMeshException.EncryptionError("Clave de sesión no disponible")

        return withContext(Dispatchers.IO) {
            // AAD: binda el ciphertext al tipo, emisor y destinatario del
            // header. Debe coincidir EXACTAMENTE con el receptor: impide que
            // un MITM reenvuelva el payload en otra cabecera (suplantación
            // de remitente o redirección a otro destinatario).
            val headerBytes = payloadAad(type, myNodeId, peerNodeId)

            // Con contacto QR v2 se usa ratchet simétrico: clave distinta
            // por mensaje, la anterior se borra (forward secrecy)
            val ratchet = getOrCreateRatchet(peer, staticKey)
            val ratchetKey = ratchet?.nextSendKey()
            val encryptionKey = ratchetKey
                ?.let { javax.crypto.spec.SecretKeySpec(it.second, "AES") }
                ?: staticKey

            val encrypted = MeshEncryptor.encrypt(
                plaintext, encryptionKey, headerBytes,
                ratchetCounter = ratchetKey?.first
            )
            sendFragments(peer, peerNodeId, type, encrypted.toBytes())
        }
    }

    /**
     * Firma, fragmenta y envía (o encola) un payload YA cifrado: con
     * clave de sesión (texto/archivos) o clave de grupo (GROUP_MSG).
     * Devuelve true si todo se envió o quedó en cola.
     */
    private suspend fun sendFragments(
        peer: PeerNode,
        peerNodeId: String,
        type: MessageType,
        payload: ByteArray
    ): Boolean {
        return withContext(Dispatchers.IO) {
            // Fragmentar dejando sitio al header mesh dentro del MTU
            val headerLen = MeshMessage(
                senderNodeId = myNodeId,
                recipientNodeId = peerNodeId,
                type = type,
                encryptedPayload = null
            ).serializeHeader().size
            val chunkPayload = maxOf(40, peer.negotiatedMtu - 3 - headerLen)
            val chunks = MessageChunker.chunk(payload, chunkPayload + 3)

            val unsignedMessage = MeshMessage(
                senderNodeId = myNodeId,
                recipientNodeId = peerNodeId,
                type = type,
                totalChunks = chunks.size,
                encryptedPayload = payload
            )
            // Firma Ed25519 del emisor sobre header lógico + payload cifrado
            val meshMessage = mySigningPrivateKeyBytes
                ?.let { unsignedMessage.copy(signature = MessageSigner.sign(unsignedMessage.signatureInput(), it)) }
                ?: unsignedMessage

            val session = _sessionMap[peerNodeId]

            // Si el peer no está conectado → store-and-forward
            if (session == null || !session.isActive) {
                queuePackets(peerNodeId, meshMessage, chunks)
                Log.i(TAG, "Peer no conectado — mensaje en cola (${chunks.size} chunks)")
                return@withContext true
            }

            var allSent = true
            for ((index, chunk) in chunks.withIndex()) {
                val chunkMsg = meshMessage.copy(chunkIndex = index, totalChunks = chunks.size)
                val chunkHeader = chunkMsg.serializeHeader()

                val sent = gattClient.writeCharacteristic(
                    peer.bleAddress,
                    BleConfig.MESSAGE_CHARACTERISTIC_UUID,
                    chunkHeader + chunk
                )
                if (!sent) {
                    allSent = false
                    queuePackets(peerNodeId, meshMessage, chunks.drop(index), index)
                    break
                }
            }
            allSent
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    //  API PÚBLICA — GRUPOS CIFRADOS
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Crea un grupo cifrado: genera la clave de grupo, la distribuye
     * cifrada a cada miembro (GROUP_KEY_WRAP por ECDH X25519) y la
     * guarda en el GroupManager.
     *
     * Solo pueden crear grupos contactos QR v2 (con clave X25519) y el
     * nodo local debe tener identidad X25519 (misma condición).
     *
     * @return nodeId → sobre enviado; miembros sin X25519 o no conocidos
     *         quedan fuera (honestidad: no se notifican como añadidos)
     * @throws BleMeshException.EncryptionError si no hay identidad X25519
     */
    suspend fun createGroup(groupId: String, name: String, memberNodeIds: List<String>): Map<String, ByteArray> {
        val adminPriv = myX25519PrivateKeyBytes
            ?: throw BleMeshException.EncryptionError("Identidad X25519 no disponible (se requiere QR v2)")

        val pubs = memberNodeIds.mapNotNull { id ->
            knownPeers[id]?.x25519PublicKeyBytes?.let { id to it }
        }.toMap()
        if (pubs.isEmpty()) {
            throw BleMeshException.EncryptionError("Ningún miembro tiene clave X25519 (QR v1 no soporta grupos)")
        }

        val created = groupManager.createGroup(groupId, name, myNodeId, adminPriv, pubs)
            ?: throw BleMeshException.EncryptionError("No se pudo crear el grupo (límites o argumentos)")
        val wraps = created.second

        withContext(Dispatchers.IO) {
            for ((memberId, wrap) in wraps) {
                val peer = knownPeers[memberId] ?: continue
                val gid = groupId.toByteArray(Charsets.UTF_8)
                val payload = ByteArray(1 + gid.size + 32 + wrap.size)
                payload[0] = gid.size.toByte()
                gid.copyInto(payload, 1)
                peer.x25519PublicKeyBytes!!.copyInto(payload, 1 + gid.size)
                wrap.copyInto(payload, 1 + gid.size + 32)
                sendFragments(peer, memberId, MessageType.GROUP_KEY_WRAP, payload)
            }
        }
        Log.i(TAG, "Grupo creado: $name (${wraps.size}/${memberNodeIds.size} miembros con clave distribuida)")
        return wraps
    }

    /**
     * Envía un mensaje cifrado de grupo a todos los miembros conocidos.
     * El payload viaja cifrado con la clave de grupo (AES-GCM con AAD de
     * contexto); los miembros lo verifican con la misma clave.
     *
     * @return número de miembros a los que se envió (o quedó en cola)
     */
    suspend fun sendGroupMessage(groupId: String, text: String): Int {
        val payload = groupManager.encryptMessage(groupId, text, myNodeId)
            ?: throw BleMeshException.EncryptionError("Grupo desconocido o no inicializado")

        var sent = 0
        withContext(Dispatchers.IO) {
            for (memberId in groupManager.membersOf(groupId)) {
                if (memberId == myNodeId) continue
                val peer = knownPeers[memberId] ?: continue
                if (sendFragments(peer, memberId, MessageType.GROUP_MSG, payload)) sent++
            }
        }
        return sent
    }

    /** Abandona y destruye criptográficamente un grupo local */
    fun leaveGroup(groupId: String): Boolean = groupManager.destroy(groupId)

    /**
     * Encola paquetes serializados para entrega posterior (store-and-forward).
     */
    private fun queuePackets(
        peerNodeId: String,
        meshMessage: MeshMessage,
        chunks: List<ByteArray>,
        startIndex: Int = 0
    ) {
        val queue = pendingQueue.getOrPut(peerNodeId) {
            java.util.Collections.synchronizedList(mutableListOf<ByteArray>())
        }
        synchronized(queue) {
            for ((index, chunk) in chunks.withIndex()) {
                // totalChunks del mensaje ORIGINAL (chunks puede venir
                // truncado con drop() tras un fallo parcial de envío)
                val chunkMsg = meshMessage.copy(
                    chunkIndex = startIndex + index,
                    totalChunks = meshMessage.totalChunks
                )
                queue.add(chunkMsg.serializeHeader() + chunk)
            }
            while (queue.size > MAX_PENDING_PACKETS_PER_PEER) {
                queue.removeAt(0)
            }
        }
        _pendingCount.value = pendingQueue.values.sumOf { it.size }
    }

    /**
     * Intenta entregar la cola pendiente de un peer ya conectado.
     */
    private fun flushPending(peerNodeId: String) {
        val peer = knownPeers[peerNodeId] ?: return
        val session = _sessionMap[peerNodeId] ?: return
        if (!session.isActive) return

        val queue = pendingQueue[peerNodeId] ?: return
        val toSend = synchronized(queue) { queue.toList() }
        if (toSend.isEmpty()) return

        val failed = mutableListOf<ByteArray>()
        for (packet in toSend) {
            val sent = gattClient.writeCharacteristic(
                peer.bleAddress,
                BleConfig.MESSAGE_CHARACTERISTIC_UUID,
                packet
            )
            if (!sent) failed.add(packet)
        }

        synchronized(queue) {
            queue.clear()
            queue.addAll(failed)
        }
        if (failed.isEmpty()) {
            pendingQueue.remove(peerNodeId, queue)
        }
        _pendingCount.value = pendingQueue.values.sumOf { it.size }

        if (toSend.isNotEmpty() && failed.isEmpty()) {
            Log.i(TAG, "Store-and-forward: ${toSend.size} paquetes entregados a ${peer.fingerprint}")
        }
    }

    /**
     * Bucle periódico que reintenta la entrega de colas pendientes.
     */
    private fun startPendingFlushLoop() {
        engineScope?.launch {
            while (isActive) {
                delay(PENDING_FLUSH_INTERVAL_MS)
                try {
                    pendingQueue.keys.toList().forEach { flushPending(it) }
                } catch (e: Exception) {
                    Log.w(TAG, "Error en flush de cola pendiente: ${e.message}")
                }
            }
        }
    }

    /**
     * Envía un chunk de audio cifrado al peer durante una llamada de voz.
     * Usa el mismo canal GATT marcado como MessageType.AUDIO y va directo
     * al receptor (sin router ni deduplicación, para minimizar latencia).
     *
     * @param peerNodeId NodeId del destinatario
     * @param encryptedChunk Audio ya cifrado con la clave de llamada
     * @throws BleMeshException si el peer es desconocido
     */
    suspend fun sendAudioChunk(peerNodeId: String, encryptedChunk: ByteArray) {
        val peer = knownPeers[peerNodeId]
            ?: throw BleMeshException.UnknownPeer(peerNodeId)

        withContext(Dispatchers.IO) {
            val meshMessage = MeshMessage(
                senderNodeId = myNodeId,
                recipientNodeId = peerNodeId,
                type = MessageType.AUDIO,
                encryptedPayload = encryptedChunk
            )
            gattClient.writeCharacteristic(
                peer.bleAddress,
                BleConfig.MESSAGE_CHARACTERISTIC_UUID,
                meshMessage.serializeHeader() + encryptedChunk
            )
        }
    }

    /**
     * Registra el listener de audio recibido por BLE.
     * Pasar null para desregistrar.
     */
    fun setOnAudioReceived(listener: ((senderNodeId: String, encryptedChunk: ByteArray) -> Unit)?) {
        onAudioReceived = listener
    }

    /**
     * Clave AES-256 para cifrar llamadas de voz con un peer.
     * Se deriva de forma determinista del secreto compartido con ese peer,
     * así ambos extremos obtienen la misma clave sin intercambiar
     * material sensible por el aire.
     *
     * @return Clave de llamada, o null si no hay secreto compartido con el peer
     */
    fun getVoiceCallKey(peerNodeId: String): SecretKey? {
        val shared = sharedKeys[peerNodeId] ?: return null
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(VOICE_CALL_KEY_LABEL.toByteArray(Charsets.UTF_8) + shared.encoded)
        return javax.crypto.spec.SecretKeySpec(digest, "AES")
    }

    /**
     * Añade un peer conocido (tras verificación QR).
     *
     * @param peerNodeId NodeId del peer
     * @param fingerprint Fingerprint del peer
     * @param publicKeyBytes Clave pública del peer
     * @param temporaryAddress Dirección temporal (BLE address o .onion)
     */
    fun addKnownPeer(
        peerNodeId: String,
        fingerprint: String,
        publicKeyBytes: ByteArray,
        temporaryAddress: String,
        x25519PublicKeyBytes: ByteArray? = null
    ) {
        val peer = PeerNode(
            nodeId = peerNodeId,
            fingerprint = fingerprint,
            publicKeyBytes = publicKeyBytes,
            x25519PublicKeyBytes = x25519PublicKeyBytes,
            bleAddress = temporaryAddress,
            temporaryAddress = temporaryAddress
        )

        knownPeers[peerNodeId] = peer
        _peers.value = knownPeers.toMap()

        // Derivar clave de cifrado compartida.
        // Con X25519 del peer (QR v2) se usa ECDH real; sin él, la
        // derivación legacy sobre claves públicas (ambos extremos
        // eligen el mismo camino: depende solo de los QR intercambiados).
        val sharedKey = if (x25519PublicKeyBytes != null && myX25519PrivateKeyBytes != null) {
            MeshEncryptor.deriveSharedKeyEcdh(
                myX25519PrivateKeyBytes!!, x25519PublicKeyBytes,
                myPublicKeyBytes, publicKeyBytes,
                myNodeId, peerNodeId
            )
        } else {
            Log.w(TAG, "Contacto sin clave X25519 (QR v1) — derivación legacy sobre claves públicas")
            MeshEncryptor.deriveSharedKey(
                myPublicKeyBytes, publicKeyBytes,
                myNodeId, peerNodeId
            )
        }
        sharedKeys[peerNodeId] = sharedKey

        Log.i(TAG, "Peer conocido añadido: $fingerprint")
    }

    // ════════════════════════════════════════════════════════════════
    //  CALLBACKS
    // ════════════════════════════════════════════════════════════════

    fun setOnPeerDiscovered(listener: (PeerNode) -> Unit) {
        onPeerDiscovered = listener
    }

    fun setOnMessageReceived(listener: (NearbyChatSession, String) -> Unit) {
        onMessageReceived = listener
    }

    fun setOnSessionCreated(listener: (NearbyChatSession) -> Unit) {
        onSessionCreated = listener
    }

    fun setOnSessionClosed(listener: (NearbyChatSession) -> Unit) {
        onSessionClosed = listener
    }

    /** Registra el listener de confirmaciones de entrega (ACK E2E) */
    fun setOnDeliveryAck(listener: ((acknowledgedMessageId: String, fromNodeId: String) -> Unit)?) {
        onDeliveryAck = listener
    }

    /** Registra el listener de archivos recibidos completos (SHA-256 verificado) */
    fun setOnFileReceived(
        listener: ((senderNodeId: String, manifest: FileTransferManager.Manifest, data: ByteArray) -> Unit)?
    ) {
        onFileReceived = listener
    }

    /** Estado de la transferencia entrante de un archivo, si está en curso */
    fun incomingFileManifest(fileId: String): FileTransferManager.Manifest? =
        fileTransfer.manifestOf(fileId)

    /** Chunks pendientes de una transferencia entrante (reanudación) */
    fun missingFileChunks(fileId: String): List<Int>? = fileTransfer.missingChunks(fileId)

    /** Registra el listener de mensajes de grupo descifrados */
    fun setOnGroupMessage(
        listener: ((groupId: String, senderNodeId: String, senderFingerprint: String, text: String) -> Unit)?
    ) {
        onGroupMessage = listener
    }

    /** Nombres de los grupos conocidos: (groupId → nombre) */
    fun knownGroups(): Map<String, String> =
        groupManager.groupIds.associateWith { groupManager.group(it)?.name ?: it }

    /** Miembros de un grupo */
    fun groupMembers(groupId: String): Set<String> = groupManager.membersOf(groupId)

    /** Clave de grupo exportable para persistencia cifrada (SQLCipher) */
    fun exportGroupKey(groupId: String): ByteArray? = groupManager.exportGroupKey(groupId)

    /** NodeId del admin de un grupo (validación de wraps al restaurar) */
    fun groupAdminNodeId(groupId: String): String? = groupManager.group(groupId)?.adminNodeId

    /** Restaura un grupo desde persistencia cifrada (clave + admin) */
    fun importGroupKey(groupId: String, name: String, adminNodeId: String, key: ByteArray): Boolean =
        groupManager.importGroupKey(groupId, name, adminNodeId, key)

    /** Cambia el rol adaptativo del nodo en la malla */
    fun setNodeRole(role: com.zilch.blemesh.mesh.NodeRole) {
        meshRouter?.setRole(role)
    }

    /** Activa/desactiva la retransmisión de mensajes de terceros */
    fun setRelayEnabled(enabled: Boolean) {
        if (enabled) meshRouter?.enableRelay() else meshRouter?.disableRelay()
    }

    /** Bloquea a un nodo: no recibe su tráfico ni lo retransmite */
    fun blockNode(nodeId: String) {
        meshRouter?.blockNode(nodeId)
    }

    fun unblockNode(nodeId: String) {
        meshRouter?.unblockNode(nodeId)
    }

    // ════════════════════════════════════════════════════════════════
    //  LÓGICA INTERNA
    // ════════════════════════════════════════════════════════════════

    private fun handleDiscoveredDevice(result: ScanResult) {
        val rssi = result.rssi

        // Crear PeerNode mínimo con la info del escaneo
        val peer = knownPeers.values.find { it.bleAddress == result.device.address }
        if (peer != null) {
            peer.rssi = rssi
            peer.markSeen()
            // Conectar si no estamos conectados (o reintentar tras desconexión)
            if (peer.connectionState == PeerNode.ConnectionState.DISCOVERED ||
                peer.connectionState == PeerNode.ConnectionState.DISCONNECTED
            ) {
                peer.connectionState = PeerNode.ConnectionState.CONNECTING
                connectToPeer(peer)
            }
        }
    }

    private fun connectToPeer(peer: PeerNode) {
        engineScope?.launch {
            try {
                if (peer.bleAddress.isBlank()) {
                    Log.w(TAG, "Peer sin dirección BLE conocida")
                    return@launch
                }

                // Conectar a través de GattClientManager
                val adapter = bluetoothManager.adapter ?: run {
                    Log.w(TAG, "Bluetooth adapter no disponible")
                    return@launch
                }
                val device = adapter.getRemoteDevice(peer.bleAddress)

                peer.bluetoothDevice = device
                peer.connectionState = PeerNode.ConnectionState.CONNECTING

                // Establecer peer info local para handshake
                gattClient.setLocalPeerInfo(
                    buildPeerInfoData(myNodeId, myPublicKeyBytes)
                )

                Log.i(TAG, "Iniciando conexion BLE con peer")

                val connected = try {
                    gattClient.connectToDevice(device).await()
                } catch (e: Exception) {
                    Log.w(TAG, "Conexión BLE fallida: ${e.message}")
                    false
                }
                if (!connected) {
                    peer.connectionState = PeerNode.ConnectionState.DISCONNECTED
                    _peers.value = knownPeers.toMap()
                    return@launch
                }
                peer.markSeen()

                // Descubrir servicios y esperar el callback GATT
                val discovered = withTimeoutOrNull(BleConfig.CONNECTION_TIMEOUT_MS) {
                    val deferred = CompletableDeferred<Boolean>()
                    serviceDiscoveryDeferreds[peer.bleAddress] = deferred
                    gattClient.discoverServices(peer.bleAddress)
                    try {
                        deferred.await()
                    } finally {
                        serviceDiscoveryDeferreds.remove(peer.bleAddress)
                    }
                } ?: false
                if (!discovered) {
                    Log.w(TAG, "Descubrimiento de servicios GATT fallido")
                    gattClient.disconnect(peer.bleAddress)
                    peer.connectionState = PeerNode.ConnectionState.DISCONNECTED
                    _peers.value = knownPeers.toMap()
                    return@launch
                }

                // Negociar MTU y habilitar notificaciones de mensajes
                gattClient.requestMtu(peer.bleAddress, BleConfig.DESIRED_MTU)
                peer.negotiatedMtu = BleConfig.DESIRED_MTU
                gattClient.enableNotifications(peer.bleAddress, BleConfig.MESSAGE_CHARACTERISTIC_UUID)

                // Sesión activa → peer alcanzable + flush de cola pendiente
                activateSession(peer)

                Log.i(TAG, "Conexión BLE establecida con ${peer.fingerprint}")
            } catch (e: Exception) {
                peer.connectionState = PeerNode.ConnectionState.DISCONNECTED
                _peers.value = knownPeers.toMap()
                Log.e(TAG, "Error al conectar con peer: ${e.message}")
            }
        }
    }

    private fun setupGattServerCallbacks() {
        gattServer.onDeviceConnected = { device ->
            Log.d(TAG, "Dispositivo conectado como cliente")
            val peer = knownPeers.values.find { it.bleAddress == device.address }
            if (peer != null) {
                activateSession(peer)
            }
        }

        gattServer.onDeviceDisconnected = { device ->
            Log.d(TAG, "Dispositivo cliente desconectado")
            val peer = knownPeers.values.find { it.bleAddress == device.address }
            if (peer != null) {
                peer.connectionState = PeerNode.ConnectionState.DISCONNECTED
                closeSession(peer.nodeId)
                _peers.value = knownPeers.toMap()
            }
        }

        gattServer.onMessageReceived = { device, data ->
            handleIncomingMessage(device, data)
        }

        gattServer.onControlReceived = { device, data ->
            handleControlMessage(device, data)
        }
    }

    private fun setupGattClientCallbacks() {
        gattClient.onMessageReceived = { address, data ->
            handleIncomingDataFromPeer(address, data)
        }

        gattClient.onServicesDiscovered = { address, _ ->
            Log.d(TAG, "Servicios descubiertos del peer")
            serviceDiscoveryDeferreds[address]?.complete(true)
        }

        gattClient.onConnectionStateChanged = { address, newState ->
            val peer = knownPeers.values.find { it.bleAddress == address }
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> peer?.markSeen()
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (peer != null) {
                        peer.connectionState = PeerNode.ConnectionState.DISCONNECTED
                        closeSession(peer.nodeId)
                        _peers.value = knownPeers.toMap()
                    }
                }
            }
        }
    }

    /**
     * Retransmite un mensaje del mesh hacia los peers candidatos
     * seleccionados por el router (multihop real).
     *
     * El relay no descifra nada: reenvía el frame intacto
     * (header + payload cifrado) tal y como lo recibió.
     */
    private fun relayMessageToPeers(message: MeshMessage, candidates: Collection<PeerNode>) {
        relayMessageToPeers(listOf(message), candidates)
    }

    private fun relayMessageToPeers(messages: List<MeshMessage>, candidates: Collection<PeerNode>) {
        for (message in messages) {
            val payload = message.encryptedPayload ?: continue
            val frame = message.serializeHeader() + payload
            for (peer in candidates) {
                val session = _sessionMap[peer.nodeId]
                if (session == null || !session.isActive) continue
                try {
                    gattClient.writeCharacteristic(
                        peer.bleAddress,
                        BleConfig.MESSAGE_CHARACTERISTIC_UUID,
                        frame
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "No se pudo retransmitir a ${peer.nodeId.take(8)}: ${e.message}")
                }
            }
        }
    }

    /**
     * Envía un ACK de entrega al emisor de un mensaje.
     * El payload del ACK es el messageId original en claro:
     * no contiene contenido, solo confirmación de llegada.
     */
    private fun sendDeliveryAck(originalMessage: MeshMessage) {
        val ack = MeshMessage(
            senderNodeId = myNodeId,
            recipientNodeId = originalMessage.senderNodeId,
            type = MessageType.ACK,
            ttl = BleConfig.MAX_MESH_TTL,
            encryptedPayload = originalMessage.messageId.toByteArray(Charsets.UTF_8)
        )
        val peers = knownPeers.values.filter { it.nodeId != myNodeId }
        if (peers.isEmpty()) return
        relayMessageToPeers(ack, peers)
    }

    private fun handleIncomingMessage(device: BluetoothDevice, data: ByteArray) {
        Log.d(TAG, "Mensaje recibido (${data.size} bytes)")
        // El procesamiento completo se hace en handleIncomingDataFromPeer
        handleIncomingDataFromPeer(device.address, data)
    }

    private fun handleIncomingDataFromPeer(address: String, data: ByteArray) {
        engineScope?.launch {
            try {
                // Encontrar el peer por dirección BLE
                val peer = knownPeers.values.find { it.bleAddress == address }
                    ?: return@launch

                // ═══ PASO 1: Parsear el header del mensaje mesh ═══
                if (data.size < 8) {
                    Log.w(TAG, "Mensaje demasiado pequeño para procesar")
                    return@launch
                }
                val meshMessage = MeshMessage.deserialize(data)

                // ═══ PASO 1.4: ACK de entrega ═══
                // El payload es el messageId original; notificar y terminar
                if (meshMessage.type == MessageType.ACK) {
                    val ackedId = meshMessage.encryptedPayload
                        ?.toString(Charsets.UTF_8) ?: return@launch
                    onDeliveryAck?.invoke(ackedId, peer.nodeId)
                    return@launch
                }

                // ═══ PASO 1.5: Audio de llamada de voz — entrega directa ═══
                // Va cifrado con la clave de llamada (derivada del secreto
                // compartido); no pasa por el router para minimizar latencia.
                if (meshMessage.type == MessageType.AUDIO) {
                    val payload = meshMessage.encryptedPayload
                    if (payload != null) {
                        peer.markSeen()
                        onAudioReceived?.invoke(peer.nodeId, payload)
                    }
                    return@launch
                }

                // ═══ PASO 2: Router mesh — deduplicación + TTL + enrutamiento ═══
                val router = meshRouter ?: return@launch
                val processed = router.processReceivedMessage(meshMessage, knownPeers)
                if (!processed) {
                    // El router reenvió el mensaje o lo descartó (duplicado/expirado)
                    return@launch
                }

                // ═══ PASO 3: Reensamblar chunks, descifrar y entregar ═══
                val serialized = reassemblePayload(meshMessage) ?: return@launch

                // ═══ PASO 3.0: Grupos cifrados — clave de grupo, no de sesión ═══
                if (meshMessage.type == MessageType.GROUP_KEY_WRAP ||
                    meshMessage.type == MessageType.GROUP_MSG
                ) {
                    handleGroupPayload(meshMessage, serialized)
                    return@launch
                }

                val encryptionKey = sharedKeys[peer.nodeId] ?: return@launch
                val encryptedPayload = MeshEncryptor.EncryptedPayload.fromBytes(serialized)

                // ═══ PASO 3.1: Verificar firma del emisor si trae ═══
                // Una firma inválida NO se procesa jamás: impide suplantar
                // al emisor aunque la clave de sesión esté comprometida
                val fullMessage = meshMessage.copy(encryptedPayload = serialized)
                if (fullMessage.signature != null &&
                    !MessageSigner.verify(fullMessage, peer.publicKeyBytes)
                ) {
                    Log.w(TAG, "Firma inválida — mensaje descartado")
                    return@launch
                }

                // Con contador de ratchet, derivar la clave de ese mensaje
                val messageKey = if (encryptedPayload.counter != null) {
                    val ratchet = ratchets[peer.nodeId] ?: return@launch
                    try {
                        javax.crypto.spec.SecretKeySpec(
                            ratchet.receiveKey(encryptedPayload.counter), "AES"
                        )
                    } catch (e: IllegalStateException) {
                        Log.w(TAG, "Mensaje demasiado antiguo para el ratchet — descartado")
                        return@launch
                    }
                } else {
                    encryptionKey
                }

                val headerBytes = payloadAad(
                    meshMessage.type,
                    meshMessage.senderNodeId,
                    meshMessage.recipientNodeId
                )

                val plaintext = MeshEncryptor.decrypt(encryptedPayload, messageKey, headerBytes)

                // ═══ PASO 4: Archivos — manifest y chunks van al gestor ═══
                when (meshMessage.type) {
                    MessageType.FILE_MANIFEST -> {
                        val manifest = fileTransfer.onManifest(plaintext)
                        if (manifest == null) {
                            Log.w(TAG, "FILE_MANIFEST rechazado (malformado o límites alcanzados)")
                        } else {
                            Log.i(TAG, "Transferencia entrante: ${manifest.name} (${manifest.size} B, ${manifest.chunkCount} chunks)")
                        }
                        sendDeliveryAck(meshMessage)
                        return@launch
                    }
                    MessageType.FILE_CHUNK -> {
                        sendDeliveryAck(meshMessage)
                        if (plaintext.size >= 8) {
                            val fileId = plaintext.copyOfRange(0, 8)
                                .joinToString("") { "%02x".format(it) }
                            val manifest = fileTransfer.manifestOf(fileId)
                            val complete = fileTransfer.onChunk(plaintext)
                            if (complete != null && manifest != null) {
                                Log.i(TAG, "Archivo completo y verificado: ${manifest.name}")
                                onFileReceived?.invoke(peer.nodeId, manifest, complete)
                            }
                        }
                        return@launch
                    }
                    else -> {}
                }

                val text = String(plaintext, Charsets.UTF_8)

                // Entregar a la sesión (creándola si es el primer mensaje entrante)
                val session = activateSession(peer)
                if (session.isActive) {
                    session.addMessage(text, isFromLocal = false)
                    onMessageReceived?.invoke(session, text)

                    // Confirmación de entrega final al emisor (ACK E2E)
                    sendDeliveryAck(meshMessage)
                }

            } catch (e: Exception) {
                Log.e(TAG, "Error al procesar mensaje entrante: ${e.message}")
            }
        }
    }

    private fun handleControlMessage(device: BluetoothDevice, data: ByteArray) {
        Log.d(TAG, "Mensaje de control recibido")
        // TODO: Implementar handshake y control del mesh
    }

    /**
     * Reensambla los chunks de un mensaje recibido hasta obtener el
     * payload completo (el mismo que firmó/cifró el emisor).
     */
    private fun reassemblePayload(meshMessage: MeshMessage): ByteArray? {
        val rawChunk = meshMessage.encryptedPayload ?: return null
        if (rawChunk.size <= MessageChunker.CHUNK_OVERHEAD) {
            Log.w(TAG, "Chunk demasiado pequeño para contener metadatos")
            return null
        }

        // Cada chunk lleva [seqNum:1][totalChunks:1][reserved:1] por
        // delante (MessageChunker). Con un solo chunk se elimina la
        // cabecera de metadatos directamente; con varios se acumulan
        // hasta completar el mensaje y se reensamblan en orden.
        val chunkTotal = rawChunk[1].toInt() and 0xFF
        return if (chunkTotal <= 1) {
            MessageChunker.reassemble(listOf(rawChunk))
        } else {
            val key = ChunkKey(meshMessage.senderNodeId, meshMessage.timestamp)
            val buffer = reassemblyBuffers.getOrPut(key) { java.util.TreeMap() }
            if (reassemblyBuffers.size > MAX_REASSEMBLY_BUFFERS) {
                val now = System.currentTimeMillis()
                reassemblyBuffers.entries.removeIf { now - it.key.timestamp > REASSEMBLY_TTL_MS }
            }
            val seq = rawChunk[0].toInt() and 0xFF
            synchronized(buffer) {
                buffer[seq] = rawChunk
                if (buffer.size < chunkTotal) null
                else {
                    val ordered = ArrayList(buffer.values)
                    reassemblyBuffers.remove(key)
                    MessageChunker.reassemble(ordered)
                }
            }
        }
    }

    /**
     * Procesa GROUP_KEY_WRAP y GROUP_MSG: cifrado de grupo (no de
     * sesión). La clave pública X25519 del admin viaja en el wrap y se
     * valida criptográficamente al hacer unwrap.
     */
    private fun handleGroupPayload(meshMessage: MeshMessage, payload: ByteArray) {
        val senderNodeId = meshMessage.senderNodeId

        // Autenticidad: firma Ed25519 del emisor obligatoria en grupos
        if (meshMessage.signature == null) {
            Log.w(TAG, "Mensaje de grupo sin firma — descartado")
            return
        }
        val senderPub = knownPeers[senderNodeId]?.publicKeyBytes
        if (senderPub != null &&
            !MessageSigner.verify(meshMessage.copy(encryptedPayload = payload), senderPub)
        ) {
            Log.w(TAG, "Firma de grupo inválida — mensaje descartado")
            return
        }

        when (meshMessage.type) {
            MessageType.GROUP_KEY_WRAP -> {
                val myPriv = myX25519PrivateKeyBytes
                if (myPriv == null) {
                    Log.w(TAG, "GROUP_KEY_WRAP sin identidad X25519 local")
                    return
                }
                if (payload.size < 2 + 32 + com.zilch.crypto.group.GroupCrypto.NONCE_SIZE) {
                    Log.w(TAG, "GROUP_KEY_WRAP truncado")
                    return
                }
                val gidLen = payload[0].toInt() and 0xFF
                if (gidLen == 0 || payload.size < 1 + gidLen + 32) {
                    Log.w(TAG, "GROUP_KEY_WRAP malformado")
                    return
                }
                val groupId = String(payload, 1, gidLen, Charsets.UTF_8)
                val adminPub = payload.copyOfRange(1 + gidLen, 1 + gidLen + 32)
                val wrapped = payload.copyOfRange(1 + gidLen + 32, payload.size)
                if (groupManager.acceptKeyWrap(groupId, wrapped, adminPub, senderNodeId, myPriv)) {
                    Log.i(TAG, "Clave de grupo aceptada: $groupId (admin ${senderNodeId.take(8)})")
                } else {
                    Log.w(TAG, "GROUP_KEY_WRAP rechazado para $groupId")
                }
            }
            MessageType.GROUP_MSG -> {
                val envelope = groupManager.decryptMessage(payload, senderNodeId)
                if (envelope == null) {
                    Log.w(TAG, "GROUP_MSG no descifrable (grupo desconocido, sin clave o manipulado)")
                    return
                }
                val fingerprint = knownPeers[senderNodeId]?.fingerprint ?: ""
                onGroupMessage?.invoke(envelope.groupId, senderNodeId, fingerprint, envelope.text)
                sendDeliveryAck(meshMessage)
            }
            else -> {}
        }
    }

    private fun buildPeerInfoData(nodeId: String, publicKeyBytes: ByteArray): ByteArray {
        val nodeIdBytes = nodeId.toByteArray(Charsets.UTF_8)
        val buffer = java.nio.ByteBuffer.allocate(4 + nodeIdBytes.size + publicKeyBytes.size)
        buffer.putInt(nodeIdBytes.size)
        buffer.put(nodeIdBytes)
        buffer.put(publicKeyBytes)
        return buffer.array()
    }

    /**
     * Ratchet simétrico del par, creado solo cuando ambos extremos tienen
     * X25519 (QR v2): la raíz de la cadena parte del secreto ECDH real.
     * Con contactos QR v1 se sigue usando la clave estática de sesión.
     */
    private fun getOrCreateRatchet(peer: PeerNode, staticKey: SecretKey): SessionRatchet? {
        if (peer.x25519PublicKeyBytes == null || myX25519PrivateKeyBytes == null) return null
        return ratchets.getOrPut(peer.nodeId) {
            SessionRatchet.create(staticKey.encoded, myNodeId, peer.nodeId)
        }
    }

    private fun createSession(peer: PeerNode): NearbyChatSession {
        val session = NearbyChatSession(peer = peer)
        session.state = NearbyChatSession.SessionState.HANDSHAKING
        _sessionMap[peer.nodeId] = session
        _activeSessions.value = _sessionMap.values.toList()
        onSessionCreated?.invoke(session)
        return session
    }

    /**
     * Activa (o reactiva) la sesión con un peer conectado.
     * Marca el peer como alcanzable y libera su cola store-and-forward.
     */
    private fun activateSession(peer: PeerNode): NearbyChatSession {
        val session = _sessionMap[peer.nodeId] ?: createSession(peer)
        if (!session.isActive) {
            session.state = NearbyChatSession.SessionState.ACTIVE
        }
        peer.connectionState = PeerNode.ConnectionState.CONNECTED
        peer.markSeen()
        _peers.value = knownPeers.toMap()
        flushPending(peer.nodeId)

        // Si veníamos de actuar como nodo de almacenamiento para este peer,
        // entregarle ahora los mensajes cifrados que conservábamos
        val stored = meshRouter?.drainStoredMessages(peer.nodeId).orEmpty()
        if (stored.isNotEmpty()) {
            Log.i(TAG, "Entregando ${stored.size} mensajes diferidos a ${peer.nodeId.take(8)}")
            relayMessageToPeers(stored, listOf(peer))
        }
        return session
    }

    private fun closeSession(peerNodeId: String) {
        _sessionMap.remove(peerNodeId)?.let { session ->
            session.close()
            _activeSessions.value = _sessionMap.values.toList()
            onSessionClosed?.invoke(session)
        }
    }
}
