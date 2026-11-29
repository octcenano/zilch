package com.zilch.mail.smtp

/**
 * SmtpReply — Respuesta de un servidor SMTP.
 *
 * Formato: código de 3 dígitos, con posible continuación '-' en
 * líneas multi-línea (EHLO).
 *
 *   250-PIPELINING
 *   250 AUTH PLAIN LOGIN
 */
data class SmtpReply(
    val code: Int,
    val lines: List<String>
) {
    /** Última línea del texto de la respuesta */
    val text: String get() = lines.lastOrNull()?.drop(4) ?: ""

    val isSuccess: Boolean get() = code in 200..299
    val isReadyForData: Boolean get() = code == 354
    val isAuthSuccess: Boolean get() = code == 235
    val isGreeting: Boolean get() = code == 220
    val isClosing: Boolean get() = code == 221

    companion object {

        /**
         * Parsea una respuesta SMTP completa desde una lista de líneas.
         *
         * La respuesta termina en la primera línea cuyo 4º carácter
         * es espacio (y no '-').
         *
         * @param rawLines Líneas leídas del socket
         * @return Respuesta parseada
         * @throws SmtpProtocolException si el formato no es válido
         */
        fun parse(rawLines: List<String>): SmtpReply {
            if (rawLines.isEmpty()) {
                throw SmtpProtocolException("Respuesta SMTP vacía")
            }

            val lines = mutableListOf<String>()
            for (line in rawLines) {
                if (line.length < 4 || line.substring(0, 3).toIntOrNull() == null) {
                    throw SmtpProtocolException("Línea SMTP mal formada: \"$line\"")
                }
                lines.add(line)
                val separator = line[3]
                if (separator == ' ') {
                    return SmtpReply(code = line.substring(0, 3).toInt(), lines = lines)
                }
                if (separator != '-') {
                    throw SmtpProtocolException("Separador SMTP inválido en: \"$line\"")
                }
            }
            throw SmtpProtocolException("Respuesta SMTP sin línea final")
        }
    }
}

/** Error de protocolo SMTP */
class SmtpProtocolException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

/** El servidor rechazó la operación (código 4xx o 5xx) */
class SmtpRejection(val code: Int, message: String) : Exception(message)
