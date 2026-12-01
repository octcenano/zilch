package com.zilch.mail

/**
 * MailConfig — Constantes del módulo de correo.
 *
 * DECISIÓN DE SEGURIDAD:
 * - Todos los timeouts son cortos: un peer de correo colgado
 *   no debe bloquear la app.
 * - Límites de tamaño estrictos para evitar abusos de memoria.
 */
object MailConfig {

    /** Timeout de conexión TCP (incluye handshake SOCKS5/Tor) en ms */
    const val CONNECTION_TIMEOUT_MS = 30_000

    /** Timeout de lectura de socket en ms */
    const val SOCKET_READ_TIMEOUT_MS = 30_000

    /** Puerto IMAP con TLS implícito por defecto */
    const val DEFAULT_IMAP_PORT = 993

    /** Puerto SMTP con TLS implícito por defecto */
    const val DEFAULT_SMTP_PORT = 465

    /** Puerto SMTP con STARTTLS por defecto */
    const val DEFAULT_SMTP_STARTTLS_PORT = 587

    /** Puerto SOCKS5 de Tor local (proceso embebido u Orbot) */
    const val TOR_PROXY_HOST = "127.0.0.1"
    const val TOR_PROXY_PORT = 9050

    /** Máximo de mensajes a descargar en cada refresco */
    const val MAX_FETCH_MESSAGES = 20

    /** Máximo de bytes a leer de un cuerpo de mensaje */
    const val MAX_BODY_PREVIEW_BYTES = 4096

    /** Tamaño máximo de un mensaje saliente */
    const val MAX_OUTGOING_MESSAGE_BYTES = 1_000_000

    /** Tamaños mínimo y máximo de contraseña */
    const val MIN_PASSWORD_LENGTH = 4
    const val MAX_PASSWORD_LENGTH = 256

    /** Dominio EHLO/HELO usado en el saludo SMTP */
    const val EHLO_DOMAIN = "zilch.local"
}
