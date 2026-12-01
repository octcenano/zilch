package com.zilch.mail.smtp

import com.zilch.mail.MailAccount
import com.zilch.mail.MailConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pruebas del constructor de mensajes (saneado anti-inyección).
 * buildMessage es internal: el source set de tests es friend del
 * principal y puede llamarlo directamente.
 */
class SmtpMessageBuildingTest {

    private fun client() = SmtpClient(
        MailAccount(
            email = "sender@example.com",
            password = "unused".toCharArray(),
            imapHost = "imap.example.com",
            smtpHost = "smtp.example.com"
        ),
        routeThroughTor = true
    )

    @Test
    fun `el mensaje construido tiene cabeceras obligatorias`() {
        val message = client().buildMessage("dest@example.com", "Hola", "Cuerpo")

        assertTrue(message.startsWith("From: sender@example.com\r\n"))
        assertTrue(message.contains("To: dest@example.com\r\n"))
        assertTrue(message.contains("Subject: Hola\r\n"))
        assertTrue(message.contains("MIME-Version: 1.0\r\n"))
        assertTrue(message.contains("charset=utf-8"))
        assertTrue(message.contains("\r\n\r\n"))
    }

    @Test
    fun `un asunto con saltos de línea no permite inyectar cabeceras`() {
        val message = client().buildMessage(
            to = "dest@example.com",
            subject = "Asunto\r\nBcc: victima@example.com",
            body = "cuerpo"
        )

        assertFalse(message.contains("\r\nBcc:"))
        assertTrue(Regex("""Subject: Asunto Bcc: victima@example\.com""").containsMatchIn(message))
    }

    @Test
    fun `la cabecera From no se puede suplantar desde el asunto`() {
        val message = client().buildMessage(
            to = "dest@example.com",
            subject = "X\nFrom: atacante@example.com",
            body = "cuerpo"
        )

        assertEquals(1, Regex("^From:", RegexOption.MULTILINE).findAll(message).count())
    }

    @Test
    fun `el cuerpo se trunca al límite configurado`() {
        val big = "a".repeat(MailConfig.MAX_OUTGOING_MESSAGE_BYTES + 5000)
        val message = client().buildMessage("dest@example.com", "s", big)

        assertTrue(message.length < MailConfig.MAX_OUTGOING_MESSAGE_BYTES + 1_000)
    }

    @Test
    fun `la contraseña no aparece nunca en el mensaje construido`() {
        val message = client().buildMessage("dest@example.com", "s", "body")

        assertFalse(message.contains("unused"))
    }

}
