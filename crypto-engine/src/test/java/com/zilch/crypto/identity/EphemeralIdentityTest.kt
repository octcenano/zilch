package com.zilch.crypto.identity

import com.zilch.crypto.keys.Ed25519KeyGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pruebas de la identidad efímera: construcción, firma,
 * igualdad por nodeId y no-filtración en toString.
 */
class EphemeralIdentityTest {

    private fun newIdentity(): EphemeralIdentity =
        EphemeralIdentity.fromKeyPairResult(Ed25519KeyGenerator.generateKeyPair())

    @Test
    fun `la identidad deriva nodeId y fingerprint de la clave pública`() {
        val identity = newIdentity()

        assertEquals(
            com.zilch.crypto.hash.NodeIdentifier.derive(identity.publicKeyBytes),
            identity.nodeId
        )
        assertEquals(
            com.zilch.crypto.hash.NodeIdentifier.fingerprint(identity.publicKeyBytes),
            identity.fingerprint
        )
    }

    @Test
    fun `firmar con la identidad y verificar con la clave pública funciona`() {
        val identity = newIdentity()
        val data = "hola mesh".toByteArray()

        val signature = identity.sign(data)

        assertTrue(Ed25519KeyGenerator.verify(data, signature, identity.publicKey))
    }

    @Test
    fun `la clave pública en Base64 es redondeable`() {
        val identity = newIdentity()

        val base64 = identity.publicKeyBase64()
        val bytes = java.util.Base64.getDecoder().decode(base64)

        assertTrue(identity.publicKeyBytes.contentEquals(bytes))
    }

    @Test
    fun `dos identidades con el mismo nodeId son iguales`() {
        val a = newIdentity()
        val b = a.copy(
            publicKeyBytes = a.publicKeyBytes.copyOf(),
            privateKeyBytes = a.privateKeyBytes.copyOf()
        )

        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun `identidades distintas tienen nodeIds distintos`() {
        val a = newIdentity()
        val b = newIdentity()

        assertFalse(a.nodeId == b.nodeId)
    }

    @Test
    fun `toString no expone material de claves`() {
        val identity = newIdentity()
        val repr = identity.toString()

        assertFalse(repr.contains(java.util.Base64.getEncoder().encodeToString(identity.privateKeyBytes)))
        assertFalse(repr.contains(java.util.Base64.getEncoder().encodeToString(identity.publicKeyBytes)))
        assertTrue(repr.contains(identity.nodeId))
    }

    @Test
    fun `una identidad recién creada no está expirada`() {
        val identity = newIdentity()

        assertFalse(identity.isExpired)
        assertTrue(identity.remainingTimeMs > 0)
    }
}
