package com.zilch.mail.imap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pruebas del parser IMAP puro (sin red).
 */
class ImapParserTest {

    // ════════════════════════ headerValue ════════════════════════

    @Test
    fun `headerValue extrae una cabecera simple`() {
        val block = "From: alice@example.com\r\nSubject: Hola\r\nDate: Mon, 1 Jan 2024 00:00:00 +0000\r\n"

        assertEquals("alice@example.com", ImapParser.headerValue(block, "From"))
        assertEquals("Hola", ImapParser.headerValue(block, "Subject"))
    }

    @Test
    fun `headerValue es case-insensitive en el nombre`() {
        val block = "SUBJECT: minúsculas\r\n"

        assertEquals("minúsculas", ImapParser.headerValue(block, "subject"))
    }

    @Test
    fun `headerValue despliega líneas de continuación RFC 5322`() {
        val block = "Subject: parte uno\r\n  parte dos\r\n\tparte tres\r\nFrom: a@b.c\r\n"

        assertEquals("parte uno parte dos parte tres", ImapParser.headerValue(block, "Subject"))
    }

    @Test
    fun `headerValue devuelve null si la cabecera no existe`() {
        val block = "From: a@b.c\r\n"

        assertNull(ImapParser.headerValue(block, "X-Missing"))
    }

    @Test
    fun `headerValue no confunde prefijos de nombre`() {
        val block = "X-Trace: traza\r\nTrace: otra\r\n"

        assertEquals("otra", ImapParser.headerValue(block, "Trace"))
        assertEquals("traza", ImapParser.headerValue(block, "X-Trace"))
    }

    // ════════════════════════ extractAddress ════════════════════════

    @Test
    fun `extractAddress reduce Nombre menorque correo mayorque a solo correo`() {
        assertEquals(
            "user@host.com",
            ImapParser.extractAddress("Alice Smith <user@host.com>")
        )
    }

    @Test
    fun `extractAddress mantiene una dirección sin nombre`() {
        assertEquals("user@host.com", ImapParser.extractAddress("user@host.com"))
    }

    @Test
    fun `extractAddress usa el último par de ángulos`() {
        assertEquals(
            "real@host.com",
            ImapParser.extractAddress("fake@evil.com <real@host.com>")
        )
    }

    @Test
    fun `extractAddress recorta espacios`() {
        assertEquals("a@b.c", ImapParser.extractAddress("  a@b.c  "))
    }

    // ════════════════════════ literalSize ════════════════════════

    @Test
    fun `literalSize lee el tamaño entre llaves de una línea FETCH`() {
        assertEquals(
            256,
            ImapParser.literalSize(
                "* 1 FETCH (UID 42 BODY[HEADER.FIELDS (FROM SUBJECT DATE)] {256}"
            )
        )
    }

    @Test
    fun `literalSize devuelve null sin literal`() {
        assertNull(ImapParser.literalSize("* 1 FETCH (UID 42 FLAGS (\\Seen))"))
    }

    @Test
    fun `literalSize devuelve null con llaves vacías`() {
        assertNull(ImapParser.literalSize("BAD {}"))
    }

    @Test
    fun `literalSize devuelve null si no es un número`() {
        assertNull(ImapParser.literalSize("BAD {abc}"))
    }

    // ════════════════════════ extractUid ════════════════════════

    @Test
    fun `extractUid lee el UID de una respuesta FETCH`() {
        assertEquals(
            "42",
            ImapParser.extractUid("* 1 FETCH (UID 42 BODY[HEADER.FIELDS (FROM)] {10}")
        )
    }

    @Test
    fun `extractUid devuelve null sin UID`() {
        assertNull(ImapParser.extractUid("* 1 FETCH (FLAGS (\\Seen))"))
    }

    // ════════════════════════ parseSearchUids ════════════════════════

    @Test
    fun `parseSearchUids extrae todos los UIDs en orden`() {
        val lines = listOf(
            "* SEARCH 3 17 24 100",
            "A2 OK SEARCH completed"
        )

        assertEquals(listOf("3", "17", "24", "100"), ImapParser.parseSearchUids(lines))
    }

    @Test
    fun `parseSearchUids combina múltiples líneas SEARCH`() {
        val lines = listOf(
            "* SEARCH 1 2",
            "* SEARCH 3",
            "A2 OK done"
        )

        assertEquals(listOf("1", "2", "3"), ImapParser.parseSearchUids(lines))
    }

    @Test
    fun `parseSearchUids devuelve lista vacía si el buzón está vacío`() {
        val lines = listOf("* SEARCH", "A2 OK SEARCH completed")

        assertTrue(ImapParser.parseSearchUids(lines).isEmpty())
        assertFalse(ImapParser.parseSearchUids(lines).isNotEmpty())
    }

    // ════════════════════════ quote (ImapClient) ════════════════════════

    @Test
    fun `quote escapa comillas y barras invertidas`() {
        val client = ImapClient(
            com.zilch.mail.MailAccount(
                email = "a@b.c",
                password = "x".toCharArray(),
                imapHost = "imap.b.c",
                smtpHost = "smtp.b.c"
            ),
            routeThroughTor = false
        )

        assertEquals("\"simple\"", client.quote("simple"))
        assertEquals("\"con \\\\ barra\"", client.quote("con \\ barra"))
        assertEquals("\"con \\\" comillas\"", client.quote("con \" comillas"))
        val expectedEscaped = buildString {
            append('"'); append('\\'); append('\\'); append('\\'); append('"'); append('"')
        }
        assertEquals(expectedEscaped, client.quote("\\" + "\""))
    }
}
