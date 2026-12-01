package com.zilch.blemesh.encryption

import com.zilch.blemesh.exception.BleMeshException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

/**
 * Pruebas de seguridad del cifrado del canal BLE.
 *
 * Verifican: confidencialidad (roundtrip), integridad (manipulación
 * detectada por GCM), autenticidad (AAD y clave errónea rechazadas),
 * derivación simétrica de claves entre extremos y unicidad de IV.
 */
class MeshEncryptorTest {

    private fun randomKey(): javax.crypto.SecretKey {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return javax.crypto.spec.SecretKeySpec(bytes, "AES")
    }

    @Test
    fun `roundtrip cifrar y descifrar recupera el texto original`() {
        val key = randomKey()
        val plaintext = "Mensaje secreto sin conexión".toByteArray()

        val encrypted = MeshEncryptor.encrypt(plaintext, key, "text".toByteArray())
        val serialized = encrypted.toBytes()
        val decrypted = MeshEncryptor.decrypt(
            MeshEncryptor.EncryptedPayload.fromBytes(serialized),
            key,
            "text".toByteArray()
        )

        assertArrayEquals(plaintext, decrypted)
    }

    @Test
    fun `manipular el ciphertext rompe la autenticación GCM`() {
        val key = randomKey()
        val plaintext = "datos sensibles".toByteArray()
        val encrypted = MeshEncryptor.encrypt(plaintext, key)
        val serialized = encrypted.toBytes()

        // Voltear un byte del ciphertext (tras iv+tag+keyIdLen+keyId)
        val tampered = serialized.copyOf()
        val ciphertextStart = 12 + 16 + 1 + encrypted.keyId.length
        tampered[ciphertextStart] = (tampered[ciphertextStart].toInt() xor 0x01).toByte()

        val payload = MeshEncryptor.EncryptedPayload.fromBytes(tampered)
        assertThrows(BleMeshException.DecryptionError::class.java) {
            MeshEncryptor.decrypt(payload, key)
        }
    }

    @Test
    fun `descifrar con clave errónea falla`() {
        val plaintext = "solo para el destinatario".toByteArray()
        val encrypted = MeshEncryptor.encrypt(plaintext, randomKey())

        assertThrows(BleMeshException.DecryptionError::class.java) {
            MeshEncryptor.decrypt(encrypted, randomKey())
        }
    }

    @Test
    fun `descifrar con AAD distinto falla`() {
        val key = randomKey()
        val encrypted = MeshEncryptor.encrypt("contenido".toByteArray(), key, "text".toByteArray())

        // Un atacante que reetiquete el mensaje como HANDSHAKE debe ser detectado
        assertThrows(BleMeshException.DecryptionError::class.java) {
            MeshEncryptor.decrypt(encrypted, key, "HANDSHAKE".toByteArray())
        }
    }

    @Test
    fun `la derivación de clave es simétrica entre los dos extremos`() {
        val pubA = ByteArray(32) { it.toByte() }
        val pubB = ByteArray(32) { (it + 100).toByte() }

        // A deriva con (suPub, peerPub) y B con el orden inverso:
        // ambos deben obtener exactamente la misma clave.
        val keyOnA = MeshEncryptor.deriveSharedKey(pubA, pubB, "nodeA", "nodeB")
        val keyOnB = MeshEncryptor.deriveSharedKey(pubB, pubA, "nodeB", "nodeA")

        assertArrayEquals(keyOnA.encoded, keyOnB.encoded)
    }

    @Test
    fun `un mensaje cifrado por A se descifra en B con su clave derivada`() {
        val pubA = ByteArray(32) { (it * 7).toByte() }
        val pubB = ByteArray(32) { (it * 3 + 1).toByte() }

        val keyOnA = MeshEncryptor.deriveSharedKey(pubA, pubB, "nodeA", "nodeB")
        val keyOnB = MeshEncryptor.deriveSharedKey(pubB, pubA, "nodeB", "nodeA")

        val encrypted = MeshEncryptor.encrypt("hola desde A".toByteArray(), keyOnA, "text".toByteArray())
        val decrypted = MeshEncryptor.decrypt(encrypted, keyOnB, "text".toByteArray())

        assertArrayEquals("hola desde A".toByteArray(), decrypted)
    }

    @Test
    fun `cada cifrado usa un IV distinto`() {
        val key = randomKey()
        val plaintext = "mismo mensaje".toByteArray()

        val e1 = MeshEncryptor.encrypt(plaintext, key)
        val e2 = MeshEncryptor.encrypt(plaintext, key)

        assertFalse(e1.iv.contentEquals(e2.iv))
        // Y por tanto los ciphertexts también difieren
        assertFalse(e1.ciphertext.contentEquals(e2.ciphertext))
    }

    @Test
    fun `la serialización del payload es estable y sin pérdidas`() {
        val encrypted = MeshEncryptor.encrypt("payload".toByteArray(), randomKey(), "text".toByteArray())
        val parsed = MeshEncryptor.EncryptedPayload.fromBytes(encrypted.toBytes())

        assertArrayEquals(encrypted.ciphertext, parsed.ciphertext)
        assertArrayEquals(encrypted.iv, parsed.iv)
        assertArrayEquals(encrypted.tag, parsed.tag)
        assertEquals(encrypted.keyId, parsed.keyId)
    }

    @Test
    fun `un payload truncado se rechaza`() {
        assertThrows(BleMeshException.MessageCorrupted::class.java) {
            MeshEncryptor.EncryptedPayload.fromBytes(ByteArray(10))
        }
    }

    @Test
    fun `mensajes vacíos y grandes se cifran correctamente`() {
        val key = randomKey()
        val empty = MeshEncryptor.encrypt(ByteArray(0), key)
        assertArrayEquals(ByteArray(0), MeshEncryptor.decrypt(empty, key))

        val big = ByteArray(64 * 1024) { (it % 251).toByte() }
        val encrypted = MeshEncryptor.encrypt(big, key)
        assertArrayEquals(big, MeshEncryptor.decrypt(encrypted, key))
    }

    @Test
    fun `el keyId no revela la clave completa`() {
        val key = randomKey()
        val encrypted = MeshEncryptor.encrypt("x".toByteArray(), key)

        assertEquals(16, encrypted.keyId.length)
        assertTrue(encrypted.toBytes().size < key.encoded.size * 2)
    }
}
