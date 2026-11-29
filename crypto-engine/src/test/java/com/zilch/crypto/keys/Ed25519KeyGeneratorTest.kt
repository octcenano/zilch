package com.zilch.crypto.keys

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pruebas de seguridad de la identidad Ed25519: generación,
 * determinismo por semilla, firma/verificación y limpieza de memoria.
 */
class Ed25519KeyGeneratorTest {

    @Test
    fun `el par generado tiene los tamaños correctos`() {
        val pair = Ed25519KeyGenerator.generateKeyPair()

        assertEquals(32, pair.publicKeyBytes.size)
        assertEquals(64, pair.privateKeyBytes.size)
        assertEquals(32, pair.seed.size)
    }

    @Test
    fun `firmar y verificar roundtrip correcto`() {
        val pair = Ed25519KeyGenerator.generateKeyPair()
        val data = "mensaje importante".toByteArray()

        val signature = Ed25519KeyGenerator.sign(data, pair.privateKey)

        assertEquals(64, signature.size)
        assertTrue(Ed25519KeyGenerator.verify(data, signature, pair.publicKey))
    }

    @Test
    fun `un mensaje alterado no verifica`() {
        val pair = Ed25519KeyGenerator.generateKeyPair()
        val data = "mensaje original".toByteArray()
        val signature = Ed25519KeyGenerator.sign(data, pair.privateKey)

        val manipulado = "mensaje manipulado".toByteArray()

        assertFalse(Ed25519KeyGenerator.verify(manipulado, signature, pair.publicKey))
    }

    @Test
    fun `una firma alterada no verifica`() {
        val pair = Ed25519KeyGenerator.generateKeyPair()
        val data = "datos".toByteArray()
        val signature = Ed25519KeyGenerator.sign(data, pair.privateKey)

        signature[0] = (signature[0].toInt() xor 0x01).toByte()

        assertFalse(Ed25519KeyGenerator.verify(data, signature, pair.publicKey))
    }

    @Test
    fun `una firma de otro mensaje no verifica`() {
        val pair = Ed25519KeyGenerator.generateKeyPair()
        val firmaAjena = Ed25519KeyGenerator.sign("otro".toByteArray(), pair.privateKey)

        assertFalse(Ed25519KeyGenerator.verify("distinto".toByteArray(), firmaAjena, pair.publicKey))
    }

    @Test
    fun `la misma semilla regenera exactamente el mismo par`() {
        val semilla = SecureMemory.generateRandomBytes(32)

        val par1 = Ed25519KeyGenerator.generateFromSeed(semilla.copyOf())
        val par2 = Ed25519KeyGenerator.generateFromSeed(semilla.copyOf())

        assertArrayEquals(par1.publicKeyBytes, par2.publicKeyBytes)
        assertArrayEquals(par1.privateKeyBytes, par2.privateKeyBytes)
    }

    @Test
    fun `semillas distintas producen pares distintos`() {
        val par1 = Ed25519KeyGenerator.generateFromSeed(ByteArray(32) { 1 })
        val par2 = Ed25519KeyGenerator.generateFromSeed(ByteArray(32) { 2 })

        assertFalse(par1.publicKeyBytes.contentEquals(par2.publicKeyBytes))
    }

    @Test
    fun `cada par generado es distinto al anterior`() {
        val par1 = Ed25519KeyGenerator.generateKeyPair()
        val par2 = Ed25519KeyGenerator.generateKeyPair()

        assertFalse(par1.publicKeyBytes.contentEquals(par2.publicKeyBytes))
    }

    @Test
    fun `wipe deja el buffer a cero`() {
        val buffer = ByteArray(64) { 0x42 }

        SecureMemory.wipe(buffer)

        assertTrue(buffer.all { it == 0.toByte() })
    }

    @Test
    fun `secureCopy es independiente del original`() {
        val original = ByteArray(32) { (it + 7).toByte() }

        val copia = SecureMemory.secureCopy(original)
        copia[0] = 0

        assertNotEquals(copia[0], original[0])
        assertArrayEquals(ByteArray(32) { (it + 7).toByte() }, original)
    }

    @Test
    fun `los bytes aleatorios no se repiten`() {
        val a = SecureMemory.generateRandomBytes(32)
        val b = SecureMemory.generateRandomBytes(32)

        assertFalse(a.contentEquals(b))
    }
}
