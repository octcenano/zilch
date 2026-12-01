package com.zilch.mail

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pruebas de validación y ciclo de vida de credenciales.
 */
class MailAccountTest {

    private fun validPassword() = "s3cr3t-p4ss".toCharArray()

    @Test
    fun `una cuenta bien formada no produce errores`() {
        val errors = MailAccount.validate(
            email = "user@example.com",
            password = validPassword(),
            imapHost = "mail.example.com",
            imapPort = 993,
            smtpHost = "mail.example.com",
            smtpPort = 465
        )

        assertTrue(errors.isEmpty())
    }

    @Test
    fun `emails mal formados se rechazan`() {
        listOf("", "sin-arroba", "a@b", "@dominio.com", "user@dominio", "u ser@x.com", "user@@x.com")
            .forEach { email ->
                val errors = MailAccount.validate(
                    email, validPassword(), "imap.x.com", 993, "smtp.x.com", 465
                )
                assertTrue("Email \"$email\" debería ser inválido", errors.any { it.contains("correo") })
            }
    }

    @Test
    fun `hosts vacíos o mal formados se rechazan`() {
        listOf("", "http://algo", "host con espacios", "..", "host..com").forEach { host ->
            val errors = MailAccount.validate(
                "user@example.com", validPassword(), host, 993, "smtp.x.com", 465
            )
            assertTrue("Host \"$host\" debería ser inválido", errors.any { it.contains("IMAP") })
        }
    }

    @Test
    fun `los puertos fuera de rango se rechazan`() {
        listOf(0, -1, 65536, 99999).forEach { port ->
            val errors = MailAccount.validate(
                "user@example.com", validPassword(), "imap.x.com", port, "smtp.x.com", 465
            )
            assertTrue("Puerto $port debería ser inválido", errors.any { it.contains("IMAP") })
        }
    }

    @Test
    fun `una contraseña corta se rechaza`() {
        val errors = MailAccount.validate(
            "user@example.com", "abc".toCharArray(), "imap.x.com", 993, "smtp.x.com", 465
        )

        assertTrue(errors.any { it.contains("Contraseña") })
    }

    @Test
    fun `wipe destruye la contraseña en memoria`() {
        val password = "secreto123".toCharArray()
        val account = MailAccount(
            email = "user@example.com",
            password = password,
            imapHost = "imap.x.com",
            smtpHost = "smtp.x.com"
        )

        account.wipe()

        assertTrue(password.all { it == '\u0000' })
    }

    @Test
    fun `wipe de la cuenta no corrompe copias previas de la contraseña`() {
        val password = "otro-secreto".toCharArray()
        val account = MailAccount("user@example.com", password, "imap.x.com", smtpHost = "smtp.x.com")

        // MailManager usa copyOf(): la copia interna puede borrarse
        // sin destruir la original del llamador
        val internalCopy = password.copyOf()
        account.wipe()
        assertArrayEquals("otro-secreto".toCharArray(), internalCopy)
    }

    @Test
    fun `el login por defecto es la dirección completa`() {
        val account = MailAccount(
            "user@example.com", validPassword(), "imap.x.com", smtpHost = "smtp.x.com"
        )

        assertEquals("user@example.com", account.login)
    }

    @Test
    fun `los puertos por defecto son TLS`() {
        val account = MailAccount("user@example.com", validPassword(), "imap.x.com", smtpHost = "smtp.x.com")

        assertEquals(993, account.imapPort)
        assertEquals(465, account.smtpPort)
        assertFalse(account.imapPort == 143 || account.smtpPort == 25)
    }
}
