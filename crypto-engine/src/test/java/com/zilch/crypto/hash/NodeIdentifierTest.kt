package com.zilch.crypto.hash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pruebas de derivación de identificadores de nodo y fingerprints.
 */
class NodeIdentifierTest {

    private val pubKey = ByteArray(32) { (it * 5 + 3).toByte() }

    @Test
    fun `el nodeId derivado tiene 64 caracteres hex`() {
        val nodeId = NodeIdentifier.derive(pubKey)

        assertEquals(64, nodeId.length)
        assertTrue(nodeId.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' })
    }

    @Test
    fun `la derivación es determinista`() {
        assertEquals(
            NodeIdentifier.derive(pubKey),
            NodeIdentifier.derive(pubKey.copyOf())
        )
    }

    @Test
    fun `claves distintas producen nodeIds distintos`() {
        val otro = ByteArray(32) { (it * 11 + 1).toByte() }

        assertFalse(NodeIdentifier.derive(pubKey) == NodeIdentifier.derive(otro))
    }

    @Test
    fun `un cambio de un bit cambia el nodeId`() {
        val modificado = pubKey.copyOf()
        modificado[0] = (modificado[0].toInt() xor 0x01).toByte()

        assertFalse(NodeIdentifier.derive(pubKey) == NodeIdentifier.derive(modificado))
    }

    @Test
    fun `el fingerprint tiene el formato xxxx-xxxx-xxxx`() {
        val fp = NodeIdentifier.fingerprint(pubKey)

        assertTrue(Regex("""^[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}$""").matches(fp))
    }

    @Test
    fun `dos claves distintas dan fingerprints distintos`() {
        val otro = ByteArray(32) { (it * 13 + 2).toByte() }

        assertFalse(NodeIdentifier.fingerprint(pubKey) == NodeIdentifier.fingerprint(otro))
    }

    @Test
    fun `deriveFromBase64 coincide con derive sobre bytes`() {
        val base64 = java.util.Base64.getEncoder().encodeToString(pubKey)

        assertEquals(NodeIdentifier.derive(pubKey), NodeIdentifier.deriveFromBase64(base64))
    }

    @Test
    fun `formatForDisplay separa en grupos de 8`() {
        val nodeId = NodeIdentifier.derive(pubKey)
        val display = NodeIdentifier.formatForDisplay(nodeId)

        assertEquals(8, display.split(" ").size)
    }
}
