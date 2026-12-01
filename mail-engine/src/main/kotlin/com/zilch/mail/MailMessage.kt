package com.zilch.mail

/**
 * MailMessage — Mensaje de correo recibido.
 */
data class MailMessage(
    /** UID IMAP del mensaje */
    val uid: String,

    /** Dirección del remitente */
    val from: String,

    /** Asunto */
    val subject: String,

    /** Fecha tal como la envía el servidor */
    val date: String,

    /** Vista previa del cuerpo */
    val preview: String
)
