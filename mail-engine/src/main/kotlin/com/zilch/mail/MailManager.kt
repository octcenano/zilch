package com.zilch.mail

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicReference
import com.zilch.mail.imap.ImapClient
import com.zilch.mail.imap.ImapException
import com.zilch.mail.smtp.SmtpClient
import com.zilch.mail.smtp.SmtpProtocolException
import com.zilch.mail.smtp.SmtpRejection

/**
 * MailManager — Fachada del módulo de correo.
 *
 * ═══════════════════════════════════════════════════════════════════
 *  DECISIÓN DE SEGURIDAD
 * ═══════════════════════════════════════════════════════════════════
 *
 * - Las credenciales solo existen en memoria de este proceso.
 * - [wipe] destruye credenciales y mensajes descargados.
 * - [routeThroughTor] se fija al configurar la cuenta: si Tor no está
 *   listo, las operaciones fallan en vez de salir sin anonimato.
 * - Todas las operaciones son suspend y serializadas con [Mutex]
 *   para evitar sesiones IMAP/SMTP concurrentes sobre la cuenta.
 */
class MailManager private constructor() {

    companion object {
        @Volatile
        private var instance: MailManager? = null

        fun getInstance(): MailManager {
            return instance ?: synchronized(this) {
                instance ?: MailManager().also { instance = it }
            }
        }

        @Synchronized
        fun destroyInstance() {
            instance?.wipe()
            instance = null
        }
    }

    /** Estado de la conexión de correo */
    enum class ConnectionState {
        /** Sin cuenta configurada */
        NO_ACCOUNT,

        /** Cuenta configurada, sin verificar */
        DISCONNECTED,

        /** Conectando/autenticando */
        CONNECTING,

        /** Autenticado y operativo */
        CONNECTED,

        /** Enviando un mensaje */
        SENDING,

        /** Última operación fallida (ver [error]) */
        ERROR
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private val _state = MutableStateFlow(ConnectionState.NO_ACCOUNT)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val _messages = MutableStateFlow<List<MailMessage>>(emptyList())
    val messages: StateFlow<List<MailMessage>> = _messages.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _routeThroughTor = MutableStateFlow(false)
    val routeThroughTor: StateFlow<Boolean> = _routeThroughTor.asStateFlow()

    private val _accountEmail = MutableStateFlow<String?>(null)
    val accountEmail: StateFlow<String?> = _accountEmail.asStateFlow()

    private val accountRef = AtomicReference<MailAccount?>(null)

    /**
     * Configura la cuenta. Valida antes de aceptarla.
     *
     * @return Errores de validación (lista vacía si fue aceptada)
     */
    fun configure(
        email: String,
        password: CharArray,
        imapHost: String,
        imapPort: Int,
        smtpHost: String,
        smtpPort: Int,
        routeThroughTor: Boolean
    ): List<String> {
        val errors = MailAccount.validate(
            email, password, imapHost, imapPort, smtpHost, smtpPort
        )
        if (errors.isNotEmpty()) {
            _state.value = ConnectionState.ERROR
            _error.value = errors.first()
            return errors
        }

        val account = MailAccount(
            email = email.trim(),
            password = password.copyOf(),
            imapHost = imapHost.trim(),
            imapPort = imapPort,
            smtpHost = smtpHost.trim(),
            smtpPort = smtpPort
        )
        accountRef.getAndSet(account)?.wipe()
        _accountEmail.value = account.email
        _routeThroughTor.value = routeThroughTor
        _error.value = null
        _state.value = ConnectionState.DISCONNECTED
        return emptyList()
    }

    /**
     * Verifica la conexión autenticando contra IMAP y descargando
     * los mensajes recientes.
     */
    fun connect() {
        val account = accountRef.get() ?: return
        scope.launch {
            mutex.withLock {
                _state.value = ConnectionState.CONNECTING
                try {
                    val imap = ImapClient(account, _routeThroughTor.value)
                    _messages.value = imap.fetchRecent()
                    _error.value = null
                    _state.value = ConnectionState.CONNECTED
                } catch (e: Exception) {
                    _state.value = ConnectionState.ERROR
                    _error.value = sanitizeError(e)
                }
            }
        }
    }

    /** Refresca la lista de mensajes descargando los recientes */
    fun refresh() {
        if (_state.value != ConnectionState.CONNECTED) return
        connect()
    }

    /**
     * Envía un mensaje por SMTP.
     *
     * @param onResult Callback con null si fue enviado, o el error
     */
    fun send(to: String, subject: String, body: String, onResult: (String?) -> Unit = {}) {
        val account = accountRef.get() ?: run {
            onResult("Sin cuenta configurada")
            return
        }
        scope.launch {
            mutex.withLock {
                _state.value = ConnectionState.SENDING
                try {
                    val smtp = SmtpClient(account, _routeThroughTor.value)
                    smtp.send(to, subject, body)
                    _state.value = ConnectionState.CONNECTED
                    onResult(null)
                } catch (e: Exception) {
                    _state.value = ConnectionState.ERROR
                    _error.value = sanitizeError(e)
                    onResult(sanitizeError(e))
                }
            }
        }
    }

    /** Cierra la sesión actual (mantiene credenciales para reconectar) */
    fun disconnect() {
        _state.value = ConnectionState.DISCONNECTED
    }

    /**
     * Destruye credenciales y mensajes de memoria.
     * Irreversible: hay que volver a configurar la cuenta.
     */
    fun wipe() {
        accountRef.getAndSet(null)?.wipe()
        _accountEmail.value = null
        _messages.value = emptyList()
        _error.value = null
        _state.value = ConnectionState.NO_ACCOUNT
    }

    /** Mensajes de error sin contenido sensible (nunca credenciales) */
    private fun sanitizeError(e: Exception): String {
        return when (e) {
            is java.net.UnknownHostException -> "No se pudo resolver el servidor de correo"
            is java.net.SocketTimeoutException -> "El servidor de correo tardó demasiado en responder"
            is java.net.ConnectException -> "No se pudo conectar con el servidor de correo"
            is javax.net.ssl.SSLException -> "Fallo de TLS con el servidor de correo"
            is ImapException -> e.message ?: "Error IMAP"
            is SmtpRejection -> "El servidor rechazó la operación (${e.code})"
            is SmtpProtocolException -> "Respuesta de servidor inválida"
            else -> "Error de correo: ${e.javaClass.simpleName}"
        }
    }
}
