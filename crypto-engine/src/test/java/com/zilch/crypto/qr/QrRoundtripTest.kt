package com.zilch.crypto.qr

import com.zilch.crypto.identity.EphemeralIdentity
import com.zilch.crypto.keys.Ed25519KeyGenerator
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Test de roundtrip completo del flujo de emparejamiento por QR:
 *
 *   Ed25519KeyGenerator → EphemeralIdentity → QrEncoder.buildSignedPayload
 *   → QrDecoder.decode
 *
 * Verifica que la identidad que sale por el QR es exactamente la que
 * entró: nodeId, fingerprint y clave pública.
 */
class QrRoundtripTest {

    @Test
    fun `roundtrip completo generacion QR y decodificacion`() {
        val keyPair = Ed25519KeyGenerator.generateKeyPair()
        val identity = EphemeralIdentity.fromKeyPairResult(keyPair)

        val payload = QrEncoder.buildSignedPayload(identity, "test1234.onion")
        val decoded = QrDecoder.decode(payload)

        assertEquals(identity.nodeId, decoded.nodeId)
        assertEquals(identity.fingerprint, decoded.fingerprint)
        assertArrayEquals(identity.publicKeyBytes, decoded.publicKeyBytes)
        assertEquals("test1234.onion", decoded.temporaryAddress)
        assertFalse(decoded.isExpired)
    }

    @Test
    fun `identidades distintas producen payloads distintos`() {
        val identity1 = EphemeralIdentity.fromKeyPairResult(Ed25519KeyGenerator.generateKeyPair())
        val identity2 = EphemeralIdentity.fromKeyPairResult(Ed25519KeyGenerator.generateKeyPair())

        val payload1 = QrEncoder.buildSignedPayload(identity1, "test1234.onion")
        val payload2 = QrEncoder.buildSignedPayload(identity2, "test1234.onion")

        assertFalse(payload1 == payload2)
        assertFalse(identity1.nodeId == identity2.nodeId)
    }
}
