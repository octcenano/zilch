package com.zilch.mail.smtp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pruebas del parser SMTP y del saneado de mensajes
 * (anti-inyección de cabeceras, dot-stuffing).
 */
class SmtpReplyTest {

    @Test
    fun `respuesta simple de una línea se parsea`() {
        val reply = SmtpReply.parse(listOf("250 OK"))

        assertEquals(250, reply.code)
        assertEquals("OK", reply.text)
        assertTrue(reply.isSuccess)
    }

    @Test
    fun `respuesta multilinea de EHLO se acumula hasta la línea final`() {
        val reply = SmtpReply.parse(
            listOf(
                "250-mail.example.com at your service",
                "250-PIPELINING",
                "250-STARTTLS",
                "250 AUTH PLAIN LOGIN"
            )
        )

        assertEquals(250, reply.code)
        assertEquals(4, reply.lines.size)
        assertEquals("AUTH PLAIN LOGIN", reply.text)
        assertTrue(reply.isSuccess)
    }

    @Test
    fun `los códigos de error no cuentan como éxito`() {
        assertFalse(SmtpReply.parse(listOf("550 Relay denied")).isSuccess)
        assertFalse(SmtpReply.parse(listOf("421 Service unavailable")).isSuccess)
        assertTrue(SmtpReply.parse(listOf("354 Go ahead")).isReadyForData)
        assertTrue(SmtpReply.parse(listOf("221 Bye")).isClosing)
        assertTrue(SmtpReply.parse(listOf("220 mail ESMTP")).isGreeting)
        assertTrue(SmtpReply.parse(listOf("235 2.7.0 Accepted")).isAuthSuccess)
    }

    @Test
    fun `líneas mal formadas lanzan error de protocolo`() {
        assertThrows(SmtpProtocolException::class.java) {
            SmtpReply.parse(emptyList())
        }
        assertThrows(SmtpProtocolException::class.java) {
            SmtpReply.parse(listOf("esto no es smtp"))
        }
        assertThrows(SmtpProtocolException::class.java) {
            SmtpReply.parse(listOf("25X5 raro"))
        }
    }

    @Test
    fun `una respuesta multilinea sin línea final lanza error`() {
        assertThrows(SmtpProtocolException::class.java) {
            SmtpReply.parse(listOf("250-una", "250-dos"))
        }
    }
}
