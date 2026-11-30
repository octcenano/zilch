package com.zilch.ui.screens.home

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import android.util.Log
import com.zilch.anonsurf.AnonsurfEngine
import com.zilch.anonsurf.tor.TorManager
import com.zilch.anonsurf.verification.TorIpVerifier
import com.zilch.blemesh.BleMeshEngine
import com.zilch.blemesh.mesh.PeerNode
import com.zilch.crypto.CryptoEngine
import com.zilch.ui.components.TorStatus
import com.zilch.ui.screens.chat.ChatMessage
import com.zilch.ui.screens.chat.SharedFile
import com.zilch.ui.screens.chatlist.ChatPreview
import com.zilch.ui.screens.groups.GroupInfo
import com.zilch.ui.screens.groups.GroupMessage
import com.zilch.ui.screens.contacts.TrustedPerson
import com.zilch.crypto.storage.EncryptedStorage
import com.zilch.crypto.storage.StorageRootKeyManager
import kotlinx.coroutines.delay
import com.zilch.ui.notifications.MessageNotificationManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * HomeViewModel — Estado y lógica de la pantalla de inicio.
 */
class HomeViewModel(application: Application) : AndroidViewModel(application) {

    private val cryptoEngine = CryptoEngine.getInstance(application)
    private val bleEngine = BleMeshEngine.getInstance(application)
    private val anonsurfEngine = AnonsurfEngine.getInstance(application)
    private val notificationManager = MessageNotificationManager(application.applicationContext)

    // ═══ Estado observable ═══

    private val _torStatus = MutableStateFlow(TorStatus.CHECKING)
    val torStatus: StateFlow<TorStatus> = _torStatus.asStateFlow()

    private val _fingerprint = MutableStateFlow("")
    val fingerprint: StateFlow<String> = _fingerprint.asStateFlow()

    private val _nodeId = MutableStateFlow("")
    val nodeId: StateFlow<String> = _nodeId.asStateFlow()

    private val _peerCount = MutableStateFlow(0)
    val peerCount: StateFlow<Int> = _peerCount.asStateFlow()

    /** Peers descubiertos vía BLE */
    private val _peers = MutableStateFlow<List<PeerNode>>(emptyList())
    val peers: StateFlow<List<PeerNode>> = _peers.asStateFlow()

    /** Mensajes por peer (nodeId -> lista de mensajes) */
    private val _messages = MutableStateFlow<Map<String, List<ChatMessage>>>(emptyMap())
    val messages: StateFlow<Map<String, List<ChatMessage>>> = _messages.asStateFlow()

    /** Lista de conversaciones para la pantalla principal */
    private val _chatPreviews = MutableStateFlow<List<ChatPreview>>(emptyList())
    val chatPreviews: StateFlow<List<ChatPreview>> = _chatPreviews.asStateFlow()

    private val _sessionCount = MutableStateFlow(0)
    val sessionCount: StateFlow<Int> = _sessionCount.asStateFlow()

    private val _isKillSwitchActive = MutableStateFlow(false)
    val isKillSwitchActive: StateFlow<Boolean> = _isKillSwitchActive.asStateFlow()

    private val _statusMessage = MutableStateFlow("Inicializando...")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    /** Personas de confianza */
    private val _trustedContacts = MutableStateFlow<List<com.zilch.ui.screens.contacts.TrustedPerson>>(emptyList())
    val trustedContacts: StateFlow<List<com.zilch.ui.screens.contacts.TrustedPerson>> = _trustedContacts.asStateFlow()

    /** Notificaciones locales habilitadas */
    private val _notificationsEnabled = MutableStateFlow(true)
    val notificationsEnabled: StateFlow<Boolean> = _notificationsEnabled.asStateFlow()

    /** Grupos de chat */
    private val _groups = MutableStateFlow<List<GroupInfo>>(emptyList())
    val groups: StateFlow<List<GroupInfo>> = _groups.asStateFlow()

    /** Mensajes por grupo (groupId -> lista de mensajes) */
    private val _groupMessages = MutableStateFlow<Map<String, List<GroupMessage>>>(emptyMap())
    val groupMessages: StateFlow<Map<String, List<GroupMessage>>> = _groupMessages.asStateFlow()

    /** Archivos compartidos por peer (nodeId -> lista de archivos) */
    private val _sharedFiles = MutableStateFlow<Map<String, List<SharedFile>>>(emptyMap())
    val sharedFiles: StateFlow<Map<String, List<SharedFile>>> = _sharedFiles.asStateFlow()

    /** Paquetes pendientes de entrega (store-and-forward) */
    val pendingMessageCount: StateFlow<Int> get() = bleEngine.pendingCount

    init {
        // Iniciar el motor criptográfico con el scope del ViewModel
        // para que los temporizadores de regeneración de identidad
        // se activen correctamente
        // Crear canal de notificaciones
        notificationManager.createChannel()

        try {
            cryptoEngine.start(viewModelScope)
        } catch (_: Exception) {
            // Motor ya iniciado o en proceso de inicialización
        }
        loadIdentity()
        startBleEngine()
        startTorEngine()

        // Inicializar almacenamiento cifrado con la SRK (misma clave que
        // ZilchApp): estable entre reinicios, sin acoplar la passphrase
        // de la DB a la identidad efímera.
        try {
            EncryptedStorage.initialize(application)
            loadPersistedMessages()
        } catch (e: Exception) {
            Log.e("HomeViewModel", "Error init storage: ${e.message}")
        }
    }

    private fun loadIdentity() {
        viewModelScope.launch {
            // Esperar un frame para que CryptoEngine se inicialice completamente
            delay(500L)
            refreshIdentity()
        }
    }

    /**
     * Actualiza el estado de Tor.
     */
    fun updateTorStatus(status: TorStatus) {
        _torStatus.value = status
        refreshTransportSelection()
    }

    /**
     * Actualiza el fingerprint desde CryptoEngine.
     * Si falla, reintenta después de un breve delay.
     */
    fun refreshIdentity() {
        viewModelScope.launch {
            try {
                _fingerprint.value = cryptoEngine.getCurrentFingerprint()
                _nodeId.value = cryptoEngine.getCurrentNodeId()
            } catch (e: Exception) {
                delay(1_000L)
                try {
                    _fingerprint.value = cryptoEngine.getCurrentFingerprint()
                    _nodeId.value = cryptoEngine.getCurrentNodeId()
                } catch (_: Exception) {
                    _fingerprint.value = "Generando..."
                    _nodeId.value = "Generando..."
                }
            }
        }
    }

    /**
     * Parada de emergencia — destruye TODO.
     *
     * ⚠ IRREVERSIBLE dentro de la sesión actual.
     */
    fun emergencyDestroy() {
        cryptoEngine.emergencyDestroy()
        bleEngine.emergencyDestroy()
        _isKillSwitchActive.value = true
        _torStatus.value = TorStatus.KILL_SWITCH
        _statusMessage.value = "TODOS LOS DATOS DESTRUIDOS"

        try {
            EncryptedStorage.forensicDestroy(getApplication<Application>())
        } catch (_: Exception) {
        }

        // Sin SRK, una futura DB cifrada con la clave anterior es
        // irrecuperable incluso si el archivo sobreviviera al borrado.
        try {
            StorageRootKeyManager.destroy(getApplication<Application>())
        } catch (_: Exception) {
        }
    }

    // ═══ BLE MESH ═══

    /**
     * Inicia el motor BLE Mesh tras generar la identidad.
     */
    private fun startBleEngine() {
        viewModelScope.launch {
            delay(600L) // Esperar a que CryptoEngine genere la identidad
            try {
                val nodeId = cryptoEngine.getCurrentNodeId()
                val identity = cryptoEngine.identityManager.currentIdentity
                bleEngine.start(
                    viewModelScope, nodeId,
                    identity.publicKeyBytes,
                    identity.x25519PrivateKeyBytes,
                    identity.privateKeyBytes
                )

                // Observar peers descubiertos
                launch {
                    bleEngine.peers.collect { peerMap ->
                        _peers.value = peerMap.values.toList()
                        _peerCount.value = peerMap.size
                        refreshTransportSelection()
                        rebuildChatPreviews()
                    }
                }

                // Callback: peer descubierto
                bleEngine.setOnPeerDiscovered { peer ->
                    Log.i("HomeViewModel", "Peer descubierto: ${peer.fingerprint}")
                }

                // Callback: mensaje recibido
                bleEngine.setOnMessageReceived { session, text ->
                    val peerNodeId = session.peer.nodeId
                    val timeNow = java.text.SimpleDateFormat(
                        "HH:mm", java.util.Locale.getDefault()
                    ).format(java.util.Date())
                    val msg = ChatMessage(
                        id = "recv_${System.currentTimeMillis()}",
                        content = text,
                        isFromLocal = false,
                        timestamp = timeNow
                    )
                    val current = _messages.value.toMutableMap()
                    val peerMessages = (current[peerNodeId] ?: emptyList()).toMutableList()
                    peerMessages.add(msg)
                    current[peerNodeId] = peerMessages
                    _messages.value = current
                    rebuildChatPreviews()

                    // Mostrar notificación local si está habilitada
                    if (_notificationsEnabled.value) {
                        notificationManager.showMessageNotification(
                            peerFingerprint = session.peer.fingerprint,
                            messagePreview = text,
                            peerNodeId = peerNodeId
                        )
                    }

                    try {
                        EncryptedStorage.storeChatMessage(
                            messageId = msg.id,
                            peerNodeId = peerNodeId,
                            content = text,
                            isFromLocal = false,
                            timestampMs = System.currentTimeMillis()
                        )
                    } catch (e: Exception) {
                        Log.e("HomeViewModel", "Error persisting received: ${e.message}")
                    }
                }

                // Callback: mensaje de grupo cifrado (descifrado en el engine)
                bleEngine.setOnGroupMessage { groupId, senderNodeId, senderFingerprint, text ->
                    addIncomingGroupMessage(groupId, senderNodeId, senderFingerprint, text)
                }

                // Callback: archivo recibido completo (SHA-256 verificado)
                bleEngine.setOnFileReceived { senderNodeId, manifest, data ->
                    try {
                        val dir = java.io.File(getApplication<Application>().filesDir, "received")
                        dir.mkdirs()
                        val safeName = manifest.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
                        val out = java.io.File(dir, "${System.currentTimeMillis()}_$safeName")
                        java.io.FileOutputStream(out).use { it.write(data) }
                        registerReceivedFile(
                            senderNodeId,
                            SharedFile(
                                id = manifest.fileId,
                                fileName = manifest.name,
                                fileSize = manifest.size,
                                mimeType = "",
                                filePath = out.absolutePath,
                                isSent = false
                            )
                        )
                    } catch (e: Exception) {
                        Log.e("HomeViewModel", "Error guardando archivo recibido: ${e.message}")
                    }
                }

                // Restaurar grupos persistidos (sobreviven reinicios)
                try {
                    EncryptedStorage.getAllGroups().forEach { stored ->
                        if (stored.groupKey.isEmpty()) return@forEach
                        if (!bleEngine.importGroupKey(stored.groupId, stored.name, stored.adminNodeId, stored.groupKey)) {
                            Log.w("HomeViewModel", "Grupo ${stored.groupId} no restaurado")
                            return@forEach
                        }
                        if (_groups.value.none { it.groupId == stored.groupId }) {
                            _groups.value = _groups.value + GroupInfo(
                                groupId = stored.groupId,
                                name = stored.name,
                                members = bleEngine.groupMembers(stored.groupId).toList(),
                                createdAtMs = 0L
                            )
                        }
                        if (!_groupMessages.value.containsKey(stored.groupId)) {
                            _groupMessages.value = _groupMessages.value + (stored.groupId to emptyList())
                        }
                    }
                } catch (e: Exception) {
                    Log.e("HomeViewModel", "Error restaurando grupos: ${e.message}")
                }

                // Iniciar discovery automáticamente
                bleEngine.startDiscovery()
                _statusMessage.value = "BLE activo — escaneando"
            } catch (e: Exception) {
                Log.e("HomeViewModel", "Error iniciando BLE: ${e.message}")
                _statusMessage.value = "BLE no disponible"
            }
        }
    }

    /**
     * Inicia el descubrimiento de peers cercanos.
     */
    fun startDiscovery() {
        try {
            bleEngine.startDiscovery()
        } catch (e: Exception) {
            Log.e("HomeViewModel", "Error starting discovery: ${e.message}")
        }
    }

    /**
     * Envía un chunk de audio cifrado a un peer durante una llamada de voz.
     */
    fun sendAudioChunk(peerNodeId: String, chunk: ByteArray) {
        viewModelScope.launch {
            try {
                bleEngine.sendAudioChunk(peerNodeId, chunk)
            } catch (e: Exception) {
                Log.e("HomeViewModel", "Error enviando audio: ${e.message}")
            }
        }
    }

    /**
     * Registra el listener de audio recibido por BLE (o null para desregistrar).
     */
    fun setOnAudioReceived(listener: ((String, ByteArray) -> Unit)?) {
        bleEngine.setOnAudioReceived(listener)
    }

    /**
     * Clave AES de la llamada de voz con un peer, derivada del secreto
     * compartido. Ambos extremos obtienen la misma clave.
     */
    fun getVoiceCallKey(peerNodeId: String): javax.crypto.SecretKey? {
        return try {
            bleEngine.getVoiceCallKey(peerNodeId)
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Detiene el descubrimiento de peers.
     */
    fun stopDiscovery() {
        try {
            bleEngine.stopDiscovery()
        } catch (e: Exception) {
            Log.e("HomeViewModel", "Error stopping discovery: ${e.message}")
        }
    }

    /**
     * Envía un mensaje de texto a un peer vía BLE.
     */
    fun sendMessage(peerNodeId: String, text: String) {
        val timeNow = java.text.SimpleDateFormat(
            "HH:mm", java.util.Locale.getDefault()
        ).format(java.util.Date())
        val msg = ChatMessage(
            id = "local_${System.currentTimeMillis()}",
            content = text,
            isFromLocal = true,
            timestamp = timeNow
        )

        // Añadir al mapa de mensajes localmente
        val current = _messages.value.toMutableMap()
        val peerMessages = (current[peerNodeId] ?: emptyList()).toMutableList()
        peerMessages.add(msg)
        current[peerNodeId] = peerMessages
        _messages.value = current
        rebuildChatPreviews()
        try {
            EncryptedStorage.storeChatMessage(
                messageId = msg.id,
                peerNodeId = peerNodeId,
                content = text,
                isFromLocal = true,
                timestampMs = System.currentTimeMillis()
            )
        } catch (e: Exception) {
            Log.e("HomeViewModel", "Error persisting message: ${e.message}")
        }

        // Enviar vía BLE
        viewModelScope.launch {
            try {
                bleEngine.sendMessage(peerNodeId, text)
            } catch (e: Exception) {
                Log.e("HomeViewModel", "Error enviando mensaje: ${e.message}")
            }
        }
    }

    // ═══════════ TOR / ANONSURF ═══════════

    /**
     * Inicia el motor Tor (proceso embebido u Orbot) y refleja su estado
     * real en el indicador de la UI.
     */
    private fun startTorEngine() {
        viewModelScope.launch {
            try {
                anonsurfEngine.start(viewModelScope)
            } catch (e: Exception) {
                Log.e("HomeViewModel", "Error iniciando Tor: ${e.message}")
            }
        }

        viewModelScope.launch {
            kotlinx.coroutines.flow.combine(
                anonsurfEngine.torManagerState,
                anonsurfEngine.torStatus
            ) { managerState, verifierStatus ->
                when {
                    _isKillSwitchActive.value -> TorStatus.KILL_SWITCH
                    managerState == TorManager.TorState.READY &&
                            verifierStatus == TorIpVerifier.TorStatus.ACTIVE -> TorStatus.ACTIVE
                    managerState == TorManager.TorState.STARTING ||
                            managerState == TorManager.TorState.BOOTSTRAPPING -> TorStatus.CHECKING
                    else -> TorStatus.INACTIVE
                }
            }.collect { status -> _torStatus.value = status }
        }

        anonsurfEngine.setOnKillSwitchStateChanged { active, _ ->
            if (active) {
                _isKillSwitchActive.value = true
                _torStatus.value = TorStatus.KILL_SWITCH
            }
        }
    }

    /**
     * Verifica que el tráfico sale realmente por Tor (comprueba IP de salida).
     */
    fun verifyTor() {
        viewModelScope.launch {
            try {
                anonsurfEngine.verifyTorConnection()
            } catch (e: Exception) {
                Log.e("HomeViewModel", "Error verificando Tor: ${e.message}")
            }
        }
    }

    /**
     * Procesa un QR escaneado y añade el contacto al BLE engine.
     */
    fun addContactFromQr(qrPayload: String) {
        viewModelScope.launch {
            try {
                val decoded = cryptoEngine.processScannedQr(qrPayload)
                val contact = cryptoEngine.confirmContact(decoded)
                bleEngine.addKnownPeer(
                    peerNodeId = contact.nodeId,
                    fingerprint = contact.fingerprint,
                    publicKeyBytes = contact.publicKeyBytes,
                    temporaryAddress = contact.addresses.firstOrNull() ?: "",
                    x25519PublicKeyBytes = contact.x25519PublicKeyBytes
                )
                _peers.value = bleEngine.peers.value.values.toList()
                Log.i("HomeViewModel", "Contacto añadido: ${contact.fingerprint}")

                // Añadir a personas de confianza
                val existing = _trustedContacts.value.find { it.fingerprint == contact.fingerprint }
                if (existing == null) {
                    _trustedContacts.value = _trustedContacts.value + TrustedPerson(
                        fingerprint = contact.fingerprint,
                        nickname = "",
                        isTrusted = false
                    )
                }
            } catch (e: Exception) {
                Log.e("HomeViewModel", "Error procesando QR: ${e.message}")
            }
        }
    }

    fun updateTrustedContactNickname(fingerprint: String, nickname: String) {
        _trustedContacts.value = _trustedContacts.value.map {
            if (it.fingerprint == fingerprint) it.copy(nickname = nickname) else it
        }
    }

    fun toggleTrustedContact(fingerprint: String, isTrusted: Boolean) {
        _trustedContacts.value = _trustedContacts.value.map {
            if (it.fingerprint == fingerprint) it.copy(isTrusted = isTrusted) else it
        }
    }

    /** Alterna el estado de notificaciones locales */
    fun toggleNotifications() {
        _notificationsEnabled.value = !_notificationsEnabled.value
        if (!_notificationsEnabled.value) {
            notificationManager.cancelAll()
        }
    }

    // ═══ GRUPOS ═══

    /**
     * Crea un nuevo grupo CIFRADO: el engine genera la clave de grupo y
     * la distribuye por ECDH a cada miembro (GROUP_KEY_WRAP). Si el
     * engine rechaza la creación (sin QR v2, límites), el grupo NO se
     * muestra: no hay grupos decorativos.
     */
    fun createGroup(name: String, memberNodeIds: List<String>) {
        viewModelScope.launch {
            try {
                val groupId = "g${System.currentTimeMillis()}"
                val wraps = bleEngine.createGroup(groupId, name, memberNodeIds)
                val group = GroupInfo(
                    groupId = groupId,
                    name = name,
                    members = wraps.keys.toList(),
                    createdAtMs = System.currentTimeMillis()
                )
                _groups.value = _groups.value + group
                _groupMessages.value = _groupMessages.value + (groupId to emptyList())
                try {
                    EncryptedStorage.storeGroup(
                        groupId = groupId,
                        name = name,
                        adminNodeId = _nodeId.value,
                        groupKey = bleEngine.exportGroupKey(groupId) ?: ByteArray(0)
                    )
                } catch (e: Exception) {
                    Log.e("HomeViewModel", "Error persistiendo grupo: ${e.message}")
                }
                Log.i("HomeViewModel", "Grupo cifrado creado: $name (${wraps.size}/${memberNodeIds.size} claves distribuidas)")
            } catch (e: Exception) {
                Log.e("HomeViewModel", "Error creando grupo: ${e.message}")
                _statusMessage.value = "No se pudo crear el grupo (se requieren contactos QR v2)"
            }
        }
    }

    /** Registra un mensaje de grupo entrante y su grupo si es nuevo */
    private fun addIncomingGroupMessage(groupId: String, senderNodeId: String, senderName: String, text: String) {
        if (_groups.value.none { it.groupId == groupId }) {
            val name = bleEngine.knownGroups()[groupId] ?: groupId
            _groups.value = _groups.value + GroupInfo(
                groupId = groupId,
                name = name,
                members = bleEngine.groupMembers(groupId).toList(),
                createdAtMs = System.currentTimeMillis()
            )
            try {
                EncryptedStorage.storeGroup(
                    groupId = groupId,
                    name = name,
                    adminNodeId = bleEngine.groupAdminNodeId(groupId) ?: "",
                    groupKey = bleEngine.exportGroupKey(groupId) ?: ByteArray(0)
                )
            } catch (e: Exception) {
                Log.e("HomeViewModel", "Error persistiendo grupo entrante: ${e.message}")
            }
        }
        if (!_groupMessages.value.containsKey(groupId)) {
            _groupMessages.value = _groupMessages.value + (groupId to emptyList())
        }

        val sender = senderName.ifBlank { senderNodeId.take(12) }
        val msg = GroupMessage(
            id = "grecv_${System.currentTimeMillis()}",
            groupId = groupId,
            senderNodeId = senderNodeId,
            senderName = sender,
            content = text,
            timestampMs = System.currentTimeMillis(),
            isFromLocal = false
        )
        val current = _groupMessages.value.toMutableMap()
        val groupMsgs = (current[groupId] ?: emptyList()).toMutableList()
        groupMsgs.add(msg)
        current[groupId] = groupMsgs
        _groupMessages.value = current

        _groups.value = _groups.value.map {
            if (it.groupId == groupId) it.copy(
                lastMessage = text,
                lastMessageTimeMs = System.currentTimeMillis()
            ) else it
        }
    }

    /**
     * Envía un mensaje de texto a todos los miembros de un grupo vía BLE.
     */
    fun sendGroupMessage(groupId: String, text: String) {
        val group = _groups.value.find { it.groupId == groupId } ?: return
        val msg = GroupMessage(
            id = "gmsg_${System.currentTimeMillis()}",
            groupId = groupId,
            senderNodeId = _nodeId.value,
            senderName = "Yo",
            content = text,
            timestampMs = System.currentTimeMillis(),
            isFromLocal = true
        )

        // Añadir al mapa de mensajes del grupo
        val current = _groupMessages.value.toMutableMap()
        val groupMsgs = (current[groupId] ?: emptyList()).toMutableList()
        groupMsgs.add(msg)
        current[groupId] = groupMsgs
        _groupMessages.value = current

        // Actualizar último mensaje del grupo
        _groups.value = _groups.value.map {
            if (it.groupId == groupId) it.copy(
                lastMessage = text,
                lastMessageTimeMs = System.currentTimeMillis()
            ) else it
        }

        // Cifrar con la clave de grupo y enviar una sola vez (el engine
        // la reparte a cada miembro; los relés no ven el contenido)
        viewModelScope.launch {
            try {
                val sent = bleEngine.sendGroupMessage(groupId, text)
                Log.i("HomeViewModel", "Mensaje de grupo enviado a $sent/${group.members.size} miembros")
            } catch (e: Exception) {
                Log.e("HomeViewModel", "Error enviando mensaje de grupo: ${e.message}")
            }
        }
    }

    // ═══ ARCHIVOS ═══

    /**
     * Registra un archivo enviado a un peer.
     */
    fun registerSentFile(peerNodeId: String, file: SharedFile) {
        val current = _sharedFiles.value.toMutableMap()
        val files = (current[peerNodeId] ?: emptyList()).toMutableList()
        files.add(file)
        current[peerNodeId] = files
        _sharedFiles.value = current
    }

    /**
     * Registra un archivo recibido de un peer.
     */
    fun registerReceivedFile(peerNodeId: String, file: SharedFile) {
        val current = _sharedFiles.value.toMutableMap()
        val files = (current[peerNodeId] ?: emptyList()).toMutableList()
        files.add(file)
        current[peerNodeId] = files
        _sharedFiles.value = current
    }

    /**
     * Envía un archivo a un peer vía el FileTransferManager del engine:
     * manifest + chunks FILE_* cifrados E2E (ratchet + firma), reanudable
     * y verificado con SHA-256 en el receptor. Sin Base64 decorativo.
     */
    fun sendFileToPeer(peerNodeId: String, fileName: String, mimeType: String, fileBytes: ByteArray) {
        viewModelScope.launch {
            try {
                val manifest = bleEngine.sendFile(peerNodeId, fileName, fileBytes)
                registerSentFile(
                    peerNodeId,
                    SharedFile(
                        id = manifest.fileId,
                        fileName = fileName,
                        fileSize = fileBytes.size.toLong(),
                        mimeType = mimeType,
                        filePath = "",
                        isSent = true
                    )
                )
                _statusMessage.value = "Archivo en transferencia: $fileName"
            } catch (e: Exception) {
                Log.e("HomeViewModel", "Error enviando archivo: ${e.message}")
                _statusMessage.value = "No se pudo enviar el archivo"
            }
        }
    }

    private fun loadPersistedMessages() {
        try {
            val allMessages = EncryptedStorage.getAllChatMessages()
            val mapped = allMessages.mapValues { (_, records) ->
                records.map { record ->
                    ChatMessage(
                        id = record.messageId,
                        content = record.content,
                        isFromLocal = record.isFromLocal,
                        timestamp = java.text.SimpleDateFormat(
                            "HH:mm", java.util.Locale.getDefault()
                        ).format(java.util.Date(record.timestampMs)),
                        timestampMs = record.timestampMs
                    )
                }
            }
            _messages.value = mapped
            rebuildChatPreviews()
        } catch (e: Exception) {
            Log.e("HomeViewModel", "Error loading messages: ${e.message}")
        }
    }

    /** Reconstruye la lista de chats para la pantalla principal */
    private fun rebuildChatPreviews() {
        val peerMap = _peers.value.associateBy { it.nodeId }
        val msgMap = _messages.value

        // Conversaciones con mensajes persistidos
        val fromMessages = msgMap.map { (peerNodeId, msgs) ->
            val lastMsg = msgs.lastOrNull()
            val peer = peerMap[peerNodeId]
            ChatPreview(
                contactNodeId = peerNodeId,
                fingerprint = peer?.fingerprint ?: peerNodeId.take(8),
                lastMessage = lastMsg?.content ?: "", lastMessageTimeMs = lastMsg?.timestampMs ?: 0L,
                unreadCount = 0,
                isOnline = peer?.isReachable == true
            )
        }

        // Peers BLE sin mensajes aún
        val peersWithoutMsgs = _peers.value.filter { it.nodeId !in msgMap }
            .map { peer ->
                ChatPreview(
                    contactNodeId = peer.nodeId,
                    fingerprint = peer.fingerprint,
                    lastMessage = "Contacto descubierto", lastMessageTimeMs = peer.lastSeenMs,
                    unreadCount = 0,
                    isOnline = peer.isReachable
                )
            }

        // Fusionar, evitando duplicados, ordenados por timestamp
        val allChats = (fromMessages + peersWithoutMsgs)
            .distinctBy { it.contactNodeId }
            .sortedByDescending { it.lastMessageTimeMs }

        _chatPreviews.value = allChats
    }

    // ═══ TRANSPORTE ═══

    /** Transporte elegido por el selector (id, vacío si ninguno sirve) */
    private val _selectedTransport = MutableStateFlow("")
    val selectedTransport: StateFlow<String> = _selectedTransport.asStateFlow()

    /**
     * Adaptador de decisión: no envía nada, solo declara capacidades y
     * disponibilidad REAL del dispositivo para el TransportManager.
     */
    private class DecisionTransport(
        override val id: String,
        override val capabilities: com.zilch.blemesh.transport.TransportCapabilities,
        private val disponible: Boolean
    ) : com.zilch.blemesh.transport.Transport {
        override fun isAvailable(): Boolean = disponible
        override suspend fun send(frame: ByteArray, to: String?): Boolean = false
    }

    /**
     * Recalcula el transporte ideal según el estado real: peers BLE
     * alcanzables, estado de Tor y hardware disponible. Los medios sin
     * wiring físico (Wi-Fi Direct, NFC, LoRa, ultrasonidos) se declaran
     * NO disponibles: nunca se eligen sobre promesas.
     */
    fun refreshTransportSelection(
        sizeBytes: Int = 512,
        urgent: Boolean = false,
        preferPrivacy: Boolean = false
    ) {
        try {
            val caps = com.zilch.blemesh.transport.TransportProfiles
            val bleUp = _peers.value.any { it.isReachable }
            val torUp = _torStatus.value == TorStatus.ACTIVE
            val transports = listOf(
                DecisionTransport("ble", caps.BLE, bleUp),
                DecisionTransport("internet_tor", caps.INTERNET_TOR, torUp),
                DecisionTransport("qr", caps.QR, true)
            )
            val opciones = com.zilch.blemesh.transport.TransportManager.SelectionOptions(
                urgent = urgent,
                preferPrivacy = preferPrivacy
            )
            _selectedTransport.value = com.zilch.blemesh.transport.TransportManager(transports)
                .selectTransport(sizeBytes, opciones)?.id ?: ""
        } catch (e: Exception) {
            Log.e("HomeViewModel", "Error seleccionando transporte: ${e.message}")
        }
    }
}
