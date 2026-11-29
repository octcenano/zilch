package com.zilch.mail.smtp

import com.zilch.mail.MailAccount
import com.zilch.mail.MailConfig
import com.zilch.mail.network.TorSockets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.Socket
import java.util.Base64
import javax.net.ssl.SSLSocketFactory

/**
 * SmtpClient — Cliente SMTP mínimo con TLS, enrutable por Tor.
 *
 * ═══════════════════════════════════════════════════════════════════
 *  DECISIÓN DE SEGURIDAD
 * ═══════════════════════════════════════════════════════════════════
 *
 * - Puerto 465: TLS implícito desde el primer byte.
 * - Puerto 587: STARTTLS obligatorio; si el servidor no lo soporta,
 *   se aborta (nunca se envían credenciales en claro).
 * - Todo el tráfico sale por SOCKS5 de Tor cuando [routeThroughTor].
 * - El log no incluye credenciales ni contenido del mensaje.
 *
 * Soporta: EHLO, AUTH PLAIN, AUTH LOGIN, MAIL, RCPT, DATA, QUIT.
 */
class SmtpClient(
    private val account: MailAccount,
    private val routeThroughTor: Boolean
) {

    /**
     * Envía un mensaje de texto.
     *
     * @param to Destinatario (dirección válida)
     * @param subject Asunto (se sanea para evitar inyección de cabecera)
     * @param body Cuerpo del mensaje
     * @throws SmtpProtocolException si el servidor habla un SMTP inválido
     * @throws SmtpRejection si el servidor rechaza la operación
     * @throws java.io.IOException si falla la conexión o TLS
     */
    suspend fun send(to: String, subject: String, body: String): Unit =
        withContext(Dispatchers.IO) {
            require(to.matches(Regex("^[^@\\s]+@[^@\\s]+\\.[A-Za-z]{2,}$"))) {
                "Dirección de destino no válida"
            }
            require(subject.length <= MAX_SUBJECT_LENGTH) { "Asunto demasiado largo" }

            val socket = openConnectedSocket()
            try {
                var reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
                var writer = PrintWriter(socket.getOutputStream(), false)

                readReply(reader).let { greeting ->
                    if (!greeting.isGreeting) throw SmtpRejection(greeting.code, "Saludo SMTP rechazado")
                }

                val useStartTls = account.smtpPort == MailConfig.DEFAULT_SMTP_STARTTLS_PORT

                sayHello(writer, reader)

                if (useStartTls) {
                    command(writer, reader, "STARTTLS").let { reply ->
                        if (reply.code != 220) {
                            throw SmtpRejection(
                                reply.code,
                                "El servidor no soporta STARTTLS — abortando para no enviar credenciales en claro"
                            )
                        }
                    }
                    val tlsFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
                    val tls = tlsFactory.createSocket(socket, account.smtpHost, account.smtpPort, true)
                    reader = newReader(tls)
                    writer = newWriter(tls)
                    sayHello(writer, reader)
                }

                authenticate(writer, reader)
                transmit(writer, reader, to, subject, body)

                command(writer, reader, "QUIT")
            } finally {
                runCatching { socket.close() }
            }
        }

    // ═══════════════════════════════════════════════════════════════════
    //  Fases de la sesión
    // ═══════════════════════════════════════════════════════════════════

    private fun sayHello(writer: PrintWriter, reader: BufferedReader) {
        val reply = command(writer, reader, "EHLO ${MailConfig.EHLO_DOMAIN}")
        if (!reply.isSuccess) {
            // Fallback a HELO para servidores antiguos
            val helo = command(writer, reader, "HELO ${MailConfig.EHLO_DOMAIN}")
            if (!helo.isSuccess) throw SmtpRejection(helo.code, "El servidor no acepta EHLO/HELO")
        }
    }

    private fun authenticate(writer: PrintWriter, reader: BufferedReader) {
        val authPlain = Base64.getEncoder().encodeToString(
            "\u0000${account.login}\u0000${String(account.password)}".toByteArray(Charsets.UTF_8)
        )
        val reply = command(writer, reader, "AUTH PLAIN $authPlain")
        if (!reply.isAuthSuccess) {
            throw SmtpRejection(reply.code, "Autenticación rechazada por el servidor")
        }
    }

    private fun transmit(
        writer: PrintWriter,
        reader: BufferedReader,
        to: String,
        subject: String,
        body: String
    ) {
        command(writer, reader, "MAIL FROM:<${account.email}>").let { reply ->
            if (!reply.isSuccess) throw SmtpRejection(reply.code, "MAIL FROM rechazado")
        }
        command(writer, reader, "RCPT TO:<$to>").let { reply ->
            if (!reply.isSuccess) throw SmtpRejection(reply.code, "Destinatario rechazado")
        }
        command(writer, reader, "DATA").let { reply ->
            if (!reply.isReadyForData) throw SmtpRejection(reply.code, "DATA rechazado")
        }

        // Cuerpo: cabeceras + mensaje, con dot-stuffing (RFC 5321 §4.5.2)
        val message = buildMessage(to, subject, body)
        val stuffed = message.lines().joinToString("\r\n") { line ->
            if (line.startsWith(".")) ".$line" else line
        }
        writer.print(stuffed)
        writer.print("\r\n.\r\n")
        writer.flush()

        val finalReply = readReply(reader)
        if (!finalReply.isSuccess) throw SmtpRejection(finalReply.code, "Mensaje rechazado")
    }

    /** Construye el RFC 822 con saneado de cabeceras (anti-inyección) */
    internal fun buildMessage(to: String, subject: String, body: String): String {
        val safeSubject = subject.replace(Regex("[\\r\\n]+"), " ")
        val safeBody = if (body.length > MailConfig.MAX_OUTGOING_MESSAGE_BYTES) {
            body.take(MailConfig.MAX_OUTGOING_MESSAGE_BYTES)
        } else body
        return buildString {
            append("From: ${account.email}\r\n")
            append("To: $to\r\n")
            append("Subject: $safeSubject\r\n")
            append("Date: ${java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(java.time.ZonedDateTime.now())}\r\n")
            append("MIME-Version: 1.0\r\n")
            append("Content-Type: text/plain; charset=utf-8\r\n")
            append("\r\n")
            append(safeBody)
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    //  Transporte
    // ═══════════════════════════════════════════════════════════════════

    private fun openConnectedSocket(): Socket {
        val plain = TorSockets.connect(account.smtpHost, account.smtpPort, routeThroughTor)
        return if (account.smtpPort == MailConfig.DEFAULT_SMTP_STARTTLS_PORT) {
            plain
        } else {
            val tlsFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val tls = tlsFactory.createSocket(
                plain,
                account.smtpHost,
                account.smtpPort,
                true
            ) as javax.net.ssl.SSLSocket
            tls.startHandshake()
            tls
        }
    }

    private fun newReader(socket: Socket): BufferedReader =
        BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))

    private fun newWriter(socket: Socket): PrintWriter =
        PrintWriter(socket.getOutputStream(), false)

    private fun command(writer: PrintWriter, reader: BufferedReader, cmd: String): SmtpReply {
        writer.print(cmd)
        writer.print("\r\n")
        writer.flush()
        return readReply(reader)
    }

    private fun readReply(reader: BufferedReader): SmtpReply {
        val lines = mutableListOf<String>()
        while (true) {
            val line = reader.readLine()
                ?: throw SmtpProtocolException("Conexión cerrada esperando respuesta SMTP")
            lines.add(line)
            if (line.length >= 4 && line[3] == ' ' && line.substring(0, 3).toIntOrNull() != null) {
                return SmtpReply.parse(lines)
            }
        }
    }

    companion object {
        private const val MAX_SUBJECT_LENGTH = 255
    }
}
