package com.zilch.crypto.keys

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pruebas (JVM) de SecureMemory: borrado de material sensible en memoria,
 * copia segura y generación criptográficamente aleatoria.
 */
class SecureMemoryTest {

    @Test
    fun `wipe deja el array a cero`() {
        val data = ByteArray(64) { (it + 1).toByte() }
        assertTrue(data.any { it != 0.toByte() })

        SecureMemory.wipe(data)

        assertTrue(data.all { it == 0.toByte() })
    }

    @Test
    fun `wipe de un array ya vacío no lanza`() {
        SecureMemory.wipe(ByteArray(0))
        SecureMemory.wipeFast(ByteArray(0))
    }

    @Test
    fun `wipeFast deja el array a cero`() {
        val data = ByteArray(32) { 0x5A }
        SecureMemory.wipeFast(data)
        assertTrue(data.all { it == 0.toByte() })
    }

    @Test
    fun `secureCopy es independiente del original`() {
        val original = byteArrayOf(1, 2, 3, 4)
        val copy = SecureMemory.secureCopy(original)

        assertArrayEquals(original, copy)
        copy[0] = 99
        assertEquals(1, original[0].toInt())
    }

    @Test
    fun `generateRandomBytes no repite salida ni deja ceros en tamaños grandes`() {
        val a = SecureMemory.generateRandomBytes(1024)
        val b = SecureMemory.generateRandomBytes(1024)

        assertEquals(1024, a.size)
        assertFalse(a.contentEquals(b))
        assertFalse(a.all { it == 0.toByte() })
    }

    @Test
    fun `generateRandomBytes de tamaño cero devuelve array vacío`() {
        assertEquals(0, SecureMemory.generateRandomBytes(0).size)
    }
}
