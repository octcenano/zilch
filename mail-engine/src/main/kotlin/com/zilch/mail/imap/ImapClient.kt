package com.zilch.mail.imap

import com.zilch.mail.MailAccount
import com.zilch.mail.MailConfig
import com.zilch.mail.MailMessage
import com.zilch.mail.network.TorSockets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.Socket
import javax.net.ssl.SSLSocketFactory

/**
 * ImapClient — Cliente IMAP4rev1 mínimo, enrutable por Tor.
 *
 * ═══════════════════════════════════════════════════════════════════
 *  DECISIÓN DE SEGURIDAD
 * ═══════════════════════════════════════════════════════════════════
 *
 * - Solo TLS implícito (puerto 993). Si el servidor no ofrece TLS,
 *   no se conecta: nunca se envían credenciales en claro.
 * - Lectura con BODY.PEEK para no marcar mensajes como leídos.
 * - Descarga limitada a MailConfig.MAX_FETCH_MESSAGES mensajes.
 * - Todo el tráfico sale por SOCKS5 de Tor cuando [routeThroughTor].
 */
class ImapClient(
    private val account: MailAccount,
    private val routeThroughTor: Boolean
) {

    private var tagCounter = 0

    private fun nextTag(): String = "A${tagCounter++}"

    /**
     * Descarga los mensajes más recientes de INBOX.
     *
     * @param limit Máximo de mensajes a descargar
     * @return Lista de mensajes (más recientes primero)
     * @throws ImapException si el protocolo o la autenticación fallan
     * @throws java.io.IOException si falla la conexión o TLS
     */
    suspend fun fetchRecent(limit: Int = MailConfig.MAX_FETCH_MESSAGES): List<MailMessage> =
        withContext(Dispatchers.IO) {
            val socket = openSocket()
            try {
                val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
                val writer = PrintWriter(socket.getOutputStream(), false)

                // Saludo: * OK [CAPABILITY ...]
                val greeting = reader.readLine()
                    ?: throw ImapException("Conexión cerrada sin saludo IMAP")
                if (!greeting.startsWith("* ") || " OK" !in greeting) {
                    throw ImapException("Saludo IMAP inesperado")
                }

                login(reader, writer)

                // SELECT INBOX
                val selectLines = taggedCommand(reader, writer, "SELECT INBOX")
                if (selectLines.any { it.contains(" TRYCREATE") || it.endsWith(" NO") || it.endsWith(" BAD") }) {
                    throw ImapException("No se pudo abrir INBOX")
                }

                // UID SEARCH ALL → descargar solo los últimos `limit`
                val searchLines = taggedCommand(reader, writer, "UID SEARCH ALL")
                val allUids = ImapParser.parseSearchUids(searchLines)
                val uids = allUids.takeLast(limit)

                val messages = uids.map { uid ->
                    fetchHeader(reader, writer, uid)
                }
                messages.reversed()
            } finally {
                runCatching {
                    PrintWriter(socket.getOutputStream(), false).print("A9 LOGOUT\r\n")
                    socket.getOutputStream().flush()
                    socket.close()
                }
            }
        }

    // ═══════════════════════════════════════════════════════════════════
    //  Comandos
    // ═══════════════════════════════════════════════════════════════════

    private fun login(reader: BufferedReader, writer: PrintWriter) {
        val user = quote(account.login)
        val pass = quote(String(account.password))
        val tag = nextTag()
        writer.print("$tag LOGIN $user $pass\r\n")
        writer.flush()
        val lines = readUntilTagged(reader, tag)
        val status = lines.lastOrNull()?.takeLast(2)
        if (status != "OK") {
            throw ImapException("Autenticación IMAP rechazada")
        }
    }

    private fun fetchHeader(reader: BufferedReader, writer: PrintWriter, uid: String): MailMessage {
        val tag = nextTag()
        writer.print("$tag UID FETCH $uid (BODY.PEEK[HEADER.FIELDS (FROM SUBJECT DATE)])\r\n")
        writer.flush()

        var headerBlock = ""
        while (true) {
            val line = reader.readLine()
                ?: throw ImapException("Conexión cerrada durante FETCH")
            if (line.startsWith("$tag ")) {
                if (!line.endsWith(" OK")) throw ImapException("FETCH falló para UID $uid")
                break
            }
            val literalSize = ImapParser.literalSize(line)
            if (literalSize != null) {
                val chars = CharArray(literalSize)
                var read = 0
                while (read < literalSize) {
                    val r = reader.read(chars, read, literalSize - read)
                    if (r < 0) throw ImapException("Literal IMAP truncado")
                    read += r
                }
                headerBlock = String(chars)
                continue
            }
            if (headerBlock.isEmpty() && line.contains("BODY")) {
                // Algunos servidores devuelven la cabecera en la misma línea
                val start = line.indexOf('{')
                if (start < 0) headerBlock = line
            }
        }

        return MailMessage(
            uid = uid,
            from = ImapParser.extractAddress(
                ImapParser.headerValue(headerBlock, "From") ?: ""
            ),
            subject = ImapParser.headerValue(headerBlock, "Subject") ?: "(sin asunto)",
            date = ImapParser.headerValue(headerBlock, "Date") ?: "",
            preview = ImapParser.headerValue(headerBlock, "Subject")?.take(80) ?: ""
        )
    }

    private fun taggedCommand(reader: BufferedReader, writer: PrintWriter, command: String): List<String> {
        val tag = nextTag()
        writer.print("$tag $command\r\n")
        writer.flush()
        return readUntilTagged(reader, tag)
    }

    private fun readUntilTagged(reader: BufferedReader, tag: String): List<String> {
        val lines = mutableListOf<String>()
        while (true) {
            val line = reader.readLine()
                ?: throw ImapException("Conexión cerrada esperando respuesta IMAP")
            lines.add(line)
            if (line.startsWith("$tag ")) return lines
        }
    }

    /** Cita un argumento IMAP escapando comillas y backslash (anti-inyección) */
    internal fun quote(value: String): String {
        require('\r' !in value && '\n' !in value) { "Argumento IMAP con salto de línea" }
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }

    private fun openSocket(): Socket {
        val plain = TorSockets.connect(account.imapHost, account.imapPort, routeThroughTor)
        val tlsFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val tls = tlsFactory.createSocket(
            plain,
            account.imapHost,
            account.imapPort,
            true
        ) as javax.net.ssl.SSLSocket
        tls.startHandshake()
        return tls
    }
}

/** Error de protocolo IMAP */
class ImapException(message: String, cause: Throwable? = null) : Exception(message, cause)
