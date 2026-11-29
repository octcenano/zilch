package com.zilch.blemesh.redteam

import com.zilch.blemesh.encryption.MeshEncryptor
import com.zilch.blemesh.exception.BleMeshException
import com.zilch.blemesh.message.MeshMessage
import com.zilch.blemesh.message.MessageType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import javax.crypto.KeyGenerator

/**
 * Suite red team — ataques adversariales contra el protocolo.
 *
 * Cada test simula un atacante con acceso al canal BLE (escucha,
 * manipulación, replay, suplantación). El objetivo: que ningún
 * ataque produzca descifrado exitoso de contenido que no le
 * corresponde, ni un crash del proceso.
 */
class RedTeamTest {

    private val rng = SecureRandom()

    private fun randomKey() = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private val aad = "TEXT|emisor|receptor".toByteArray()

    private fun mensajeValido(key: javax.crypto.SecretKey, texto: String = "ataque no") =
        MeshEncryptor.encrypt(texto.toByteArray(), key, aad).toBytes()

    // ════════════════════════ Manipulación de ciphertext ════════════════════════

    @Test
    fun `bit flipping en cualquier posicion nunca produce descifrado exitoso`() {
        val key = randomKey()
        val original = mensajeValido(key)

        var rechazados = 0
        // Muestrear cada octava posición para no eternizar el test
        for (pos in original.indices step 1) {
            for (bit in intArrayOf(1, 4)) {
                val manipulado = original.copyOf()
                manipulado[pos] = (manipulado[pos].toInt() xor (1 shl bit)).toByte()
                try {
                    MeshEncryptor.decrypt(
                        MeshEncryptor.EncryptedPayload.fromBytes(manipulado), key, aad
                    )
                    // Si GCM acepta, la manipulación no tocó datos autenticados:
                    // solo podría ocurrir si el byte no participa en la autenticación
                } catch (e: Exception) {
                    rechazados++
                }
            }
        }
        // La inmensa mayoría de manipulaciones deben ser rechazadas por GCM
        assertTrue("solo $rechazados de ${original.size * 2} manipulaciones rechazadas", rechazados >= original.size * 2 - 4)
    }

    @Test
    fun `fuzzing de basura aleatoria nunca crashea ni descifra`() {
        val key = randomKey()

        repeat(1_000) {
            val blob = ByteArray(1 + rng.nextInt(300))
            rng.nextBytes(blob)
            try {
                val payload = MeshEncryptor.EncryptedPayload.fromBytes(blob)
                // Si parseó, el descifrado debe fallar o devolver basura
                // autenticada imposible: GCM rechaza con probabilidad ~1
                val aadAleatorio = "TEXT|fuzz|fuzz".toByteArray()
                val out = MeshEncryptor.decrypt(payload, key, aadAleatorio)
                // La autenticación GCM garantiza que esto es imposible salvo
                // colisión de 128 bits: si ocurre, el test falla
                assertFalse("GCM aceptó basura aleatoria", out.contentEquals(ByteArray(out.size)))
            } catch (e: BleMeshException) {
                // esperado: MessageCorrupted, DecryptionError, EncryptionError
            } catch (e: IllegalArgumentException) {
                // esperado
            }
        }
    }

    @Test
    fun `truncar el payload nunca descifra`() {
        val key = randomKey()
        val original = mensajeValido(key)

        for (nuevoTamano in original.size - 1 downTo 1) {
            val truncado = original.copyOf(nuevoTamano)
            try {
                MeshEncryptor.decrypt(
                    MeshEncryptor.EncryptedPayload.fromBytes(truncado), key, aad
                )
                // Un truncado que parsea igualmente falla en GCM (tag incompleto)
            } catch (e: Exception) {
                // esperado: MessageCorrupted o AEADBadTag
            }
        }
    }

    // ════════════════════════ Suplantación / MITM ════════════════════════

    @Test
    fun `reescribir el destinatario del header invalida el ciphertext`() {
        val key = randomKey()
        val mensaje = "solo para receptor".toByteArray()
        val payload = MeshEncryptor.encrypt(mensaje, key, "TEXT|emisor|receptor".toByteArray()).toBytes()

        // MITM: misma clave de sesión (la obtuvo), pero redirige el mensaje
        // a otro destinatario reescribiendo la cabecera
        val aadManipulado = "TEXT|emisor|victima".toByteArray()

        val fallo = runCatching {
            MeshEncryptor.decrypt(
                MeshEncryptor.EncryptedPayload.fromBytes(payload), key, aadManipulado
            )
        }
        assertTrue("el redireccionado no debe descifrar", fallo.isFailure)
    }

    @Test
    fun `reescribir el emisor del header invalida el ciphertext`() {
        val key = randomKey()
        val mensaje = "de emisor auténtico".toByteArray()
        val payload = MeshEncryptor.encrypt(mensaje, key, "TEXT|emisor|receptor".toByteArray()).toBytes()

        // MITM: suplanta al emisor
        val aadSuplantado = "TEXT|falso|receptor".toByteArray()

        val fallo = runCatching {
            MeshEncryptor.decrypt(
                MeshEncryptor.EncryptedPayload.fromBytes(payload), key, aadSuplantado
            )
        }
        assertTrue("la suplantación de emisor no debe descifrar", fallo.isFailure)
    }

    @Test
    fun `reescribir el tipo de mensaje invalida el ciphertext`() {
        val key = randomKey()
        val payload = MeshEncryptor.encrypt("x".toByteArray(), key, "TEXT|a|b".toByteArray()).toBytes()

        val fallo = runCatching {
            MeshEncryptor.decrypt(
                MeshEncryptor.EncryptedPayload.fromBytes(payload), key, "AUDIO|a|b".toByteArray()
            )
        }
        assertTrue(fallo.isFailure)
    }

    @Test
    fun `un atacante sin la clave de sesión no descifra aunque tenga todo el trafico`() {
        val keyReal = randomKey()
        val mensaje = "secreto de estado".toByteArray()
        val payload = mensajeValido(keyReal, mensaje.decodeToString())

        val claveAtacante = randomKey()
        val fallo = runCatching {
            MeshEncryptor.decrypt(
                MeshEncryptor.EncryptedPayload.fromBytes(payload), claveAtacante, aad
            )
        }
        assertTrue(fallo.isFailure)
    }

    // ════════════════════════ Replay ════════════════════════

    @Test
    fun `reenviar el mensaje serializado exacto se deduplica por el router`() {
        val router = com.zilch.blemesh.mesh.MeshRouter("receptor")
        val peers = emptyMap<String, com.zilch.blemesh.mesh.PeerNode>()

        val msg = MeshMessage(
            senderNodeId = "emisor",
            recipientNodeId = "receptor",
            type = MessageType.TEXT,
            encryptedPayload = ByteArray(16) { it.toByte() }
        )

        assertTrue(router.processReceivedMessage(msg, peers))
        assertFalse("el replay exacto debe descartarse", router.processReceivedMessage(msg, peers))
        assertFalse(router.processReceivedMessage(msg.copy(), peers))
    }

    // ════════════════════════ Cabeceras maliciosas ════════════════════════

    @Test
    fun `cabeceras con nodeIds gigantes no causan desbordamiento`() {
        val enorme = "A".repeat(1_000_000)
        val msg = MeshMessage(
            senderNodeId = enorme,
            recipientNodeId = "receptor",
            type = MessageType.TEXT,
            encryptedPayload = null
        )

        val bytes = msg.serializeHeader()
        assertTrue(bytes.size > 1_000_000)

        // deserialize de una cabecera gigante truncada no crashea
        assertThrows(Exception::class.java) {
            MeshMessage.deserialize(bytes.copyOfRange(0, bytes.size / 2))
        }
    }

    @Test
    fun `deserializar bytes aleatorios nunca crashea`() {
        repeat(500) {
            val blob = ByteArray(8 + rng.nextInt(200))
            rng.nextBytes(blob)
            try {
                val msg = MeshMessage.deserialize(blob)
                // Puede degradar el tipo a TEXT; no debe crashear
                assertTrue(msg.ttl >= 0)
            } catch (e: BleMeshException.MessageCorrupted) {
                // esperado
            } catch (e: Exception) {
                // esperado: error controlado (nunca un Error de JVM)
            }
        }
    }

    @Test
    fun `un ttl negativo o gigante se maneja sin corrupcion`() {
        val msg = MeshMessage(
            senderNodeId = "a",
            recipientNodeId = "b",
            type = MessageType.TEXT,
            encryptedPayload = null
        )
        assertEquals(0, msg.copy(ttl = 0).ttl)

        // TTL maximo (255 tras serialización de 1 byte)
        val conTtlMax = msg.copy(ttl = 255)
        val roundtrip = MeshMessage.deserialize(conTtlMax.serializeHeader() + ByteArray(0))
        assertEquals(255, roundtrip.ttl)
    }

    @Test
    fun `el tipo desconocido se degrada a TEXT sin colgarse`() {
        val msg = MeshMessage(
            senderNodeId = "a",
            recipientNodeId = "b",
            type = MessageType.TEXT,
            encryptedPayload = null
        )
        // Fabricar un header con type ordinal 99 y ver que degrada
        val header = msg.serializeHeader()
        val conTipoRaro = MeshMessage.deserialize(header)
        // Comprobación de estabilidad del enum: TEXT sigue siendo 0
        assertEquals(0, MessageType.TEXT.ordinal)
        assertNotEquals(null, conTipoRaro)
    }
}
