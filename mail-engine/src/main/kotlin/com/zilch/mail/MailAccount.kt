package com.zilch.mail

/**
 * MailAccount — Credenciales de una cuenta de correo.
 *
 * ═══════════════════════════════════════════════════════════════════
 *  DECISIÓN DE SEGURIDAD: CREDENCIALES
 * ═══════════════════════════════════════════════════════════════════
 *
 * - La contraseña se guarda como CharArray (no String) para poder
 *   sobreescribirla en memoria con [wipe].
 * - La cuenta NO se persiste a disco: vive solo durante la sesión.
 *   Al cerrar la app o llamar a [MailManager.wipe], las credenciales
 *   se destruyen.
 * - El correo nunca se registra en logs.
 */
class MailAccount(
    /** Dirección de correo completa (usuario@dominio) */
    val email: String,

    /** Contraseña o token de aplicación — sobreescribir con [wipe] al destruir */
    val password: CharArray,

    /** Servidor IMAP (recepción) */
    val imapHost: String,

    /** Puerto IMAP — 993 con TLS implícito */
    val imapPort: Int = MailConfig.DEFAULT_IMAP_PORT,

    /** Servidor SMTP (envío) */
    val smtpHost: String,

    /** Puerto SMTP — 465 TLS implícito, 587 STARTTLS */
    val smtpPort: Int = MailConfig.DEFAULT_SMTP_PORT
) {

    /** Usuario para AUTH (por defecto, la dirección completa) */
    val login: String get() = email

    /** Destruye las credenciales en memoria */
    fun wipe() {
        password.fill('\u0000')
    }

    companion object {

        /**
         * Valida los campos de una cuenta antes de conectar.
         *
         * @return Lista de errores (vacía si la cuenta es válida)
         */
        fun validate(
            email: String,
            password: CharArray,
            imapHost: String,
            imapPort: Int,
            smtpHost: String,
            smtpPort: Int
        ): List<String> {
            val errors = mutableListOf<String>()

            if (email.isBlank() || !EMAIL_REGEX.matches(email.trim())) {
                errors.add("Dirección de correo no válida")
            }
            if (password.size < MailConfig.MIN_PASSWORD_LENGTH) {
                errors.add("Contraseña demasiado corta")
            }
            if (password.size > MailConfig.MAX_PASSWORD_LENGTH) {
                errors.add("Contraseña demasiado larga")
            }
            if (imapHost.isBlank() || !HOST_REGEX.matches(imapHost.trim())) {
                errors.add("Servidor IMAP no válido")
            }
            if (smtpHost.isBlank() || !HOST_REGEX.matches(smtpHost.trim())) {
                errors.add("Servidor SMTP no válido")
            }
            if (imapPort !in 1..65535) errors.add("Puerto IMAP fuera de rango")
            if (smtpPort !in 1..65535) errors.add("Puerto SMTP fuera de rango")

            return errors
        }

        /** Email básico: local@dominio.tld */
        private val EMAIL_REGEX = Regex("^[^@\\s]+@[^@\\s]+\\.[A-Za-z]{2,}$")

        /** Hostname: dominio con puntos o IP */
        private val HOST_REGEX = Regex(
            "^(?=.{1,253}\$)([A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?\\.)*[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?$"
        )
    }
}
