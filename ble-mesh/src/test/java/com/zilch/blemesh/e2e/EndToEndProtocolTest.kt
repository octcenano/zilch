package com.zilch.blemesh.e2e

import com.zilch.blemesh.encryption.MeshEncryptor
import com.zilch.blemesh.encryption.MeshPayloadCodec
import com.zilch.blemesh.encryption.MessageSigner
import com.zilch.blemesh.encryption.SessionRatchet
import com.zilch.blemesh.message.MeshMessage
import com.zilch.blemesh.message.MessageChunker
import com.zilch.blemesh.message.MessageType
import com.zilch.blemesh.transfer.FileTransferManager
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.math.ec.rfc7748.X25519
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.security.SecureRandom
import javax.crypto.SecretKey

/**
 * EndToEndProtocolTest — Tubería COMPLETA entre dos peers simulados.
 *
 * Usa las MISMAS clases de producción que [com.zilch.blemesh.BleMeshEngine]
 * y en el MISMO orden (pasos 1 → 3.1 del receptor):
 *
 *   Emisor:   MeshEncryptor.encrypt(AAD + ratchet) → firma Ed25519 →
 *             MessageChunker.chunk → serializeHeader + chunk por trama
 *   Receptor: MeshMessage.deserialize → MeshPayloadCodec.reassemble →
 *             MessageSigner.verify → ratchet.receiveKey(counter) →
 *             MeshEncryptor.decrypt(AAD)
 *
 * La radio BLE NO participa: esto demuestra que el PROTOCOLO funciona
 * de extremo a extremo entre dos extremos independientes. No demuestra
 * que el hardware transmita: eso exige pruebas en dispositivos físicos
 * (documentado como PENDIENTE en la auditoría).
 */
class EndToEndProtocolTest {

    private val rng = SecureRandom()

    /** Par (privada, pública) X25519 válido con clamping RFC 7748 */
    private fun parX25519(): Pair<ByteArray, ByteArray> {
        val priv = ByteArray(32).also { rng.nextBytes(it) }
        priv[0] = (priv[0].toInt() and 248).toByte()
        priv[31] = ((priv[31].toInt() and 127) or 64).toByte()
        val pub = ByteArray(32)
        X25519.scalarMultBase(priv, 0, pub, 0)
        return priv to pub
    }

    private fun parEd25519(): Pair<ByteArray, ByteArray> {
        val gen = Ed25519KeyPairGenerator()
        gen.init(Ed25519KeyGenerationParameters(SecureRandom()))
        val priv = gen.generateKeyPair().private as Ed25519PrivateKeyParameters
        return priv.encoded to priv.generatePublicKey().encoded
    }

    /** Resultado de procesar una trama en el receptor */
    private enum class Estado { PENDIENTE, ENTREGADO, RECHAZADO }

    /** Pila de protocolo de un peer: identidad, ratchet y envío/recepción real */
    private inner class Peer(
        val nodeId: String,
        private val peerNodeId: String,
        x25519Priv: ByteArray,
        val x25519Pub: ByteArray,
        val ed25519Priv: ByteArray,
        val ed25519Pub: ByteArray,
        peerX25519Pub: ByteArray,
        peerEd25519Pub: ByteArray
    ) {
        val sharedKey: SecretKey = MeshEncryptor.deriveSharedKeyEcdh(
            x25519Priv, peerX25519Pub, ed25519Pub, peerEd25519Pub, nodeId, peerNodeId
        )
        val ratchet: SessionRatchet =
            SessionRatchet.create(sharedKey.encoded, nodeId, peerNodeId)

        /**
         * Envía un payload cifrado E2E: MISMO orden que
         * BleMeshEngine.sendEncryptedPayload + sendFragments.
         * @return tramas de cable listas para el transporte
         */
        fun enviar(
            type: MessageType,
            plaintext: ByteArray,
            mtu: Int = 185
        ): List<ByteArray> {
            val aad = MeshPayloadCodec.payloadAad(type, nodeId, peerNodeId)
            val (counter, ratchetKey) = ratchet.nextSendKey()
            val encrypted = MeshEncryptor.encrypt(
                plaintext,
                javax.crypto.spec.SecretKeySpec(ratchetKey, "AES"),
                aad,
                ratchetCounter = counter
            )
            val unsigned = MeshMessage(
                senderNodeId = nodeId,
                recipientNodeId = peerNodeId,
                type = type,
                encryptedPayload = encrypted.toBytes()
            )
            val firmado = unsigned.copy(
                signature = MessageSigner.sign(unsigned.signatureInput(), ed25519Priv)
            )
            val headerLen = MeshMessage(
                senderNodeId = nodeId,
                recipientNodeId = peerNodeId,
                type = type,
                encryptedPayload = null
            ).serializeHeader().size
            val chunkPayload = maxOf(40, mtu - 3 - headerLen)
            val chunks = MessageChunker.chunk(encrypted.toBytes(), chunkPayload + 3)
            return chunks.mapIndexed { index, chunk ->
                val chunkMsg = firmado.copy(chunkIndex = index, totalChunks = chunks.size)
                chunkMsg.serializeHeader() + chunk
            }
        }

        /**
         * Recibe UNA trama de cable: MISMO orden que
         * BleMeshEngine.handleIncomingDataFromPeer (pasos 1, 3, 3.1).
         * @return (estado, plaintext si ENTREGADO)
         */
        fun procesarFrame(frame: ByteArray, emisor: Peer): Pair<Estado, ByteArray?> {
            val msg = try {
                MeshMessage.deserialize(frame)
            } catch (e: Exception) {
                return Estado.RECHAZADO to null
            }
            val serialized = MeshPayloadCodec.reassemble(msg) ?: return Estado.PENDIENTE to null

            val fullMessage = msg.copy(encryptedPayload = serialized)
            if (fullMessage.signature != null &&
                !MessageSigner.verify(fullMessage, emisor.ed25519Pub)
            ) {
                return Estado.RECHAZADO to null
            }

            val encryptedPayload = try {
                MeshEncryptor.EncryptedPayload.fromBytes(serialized)
            } catch (e: Exception) {
                return Estado.RECHAZADO to null
            }
            val messageKey = if (encryptedPayload.counter != null) {
                try {
                    javax.crypto.spec.SecretKeySpec(
                        ratchet.receiveKey(encryptedPayload.counter!!), "AES"
                    )
                } catch (e: IllegalStateException) {
                    return Estado.RECHAZADO to null
                }
            } else {
                sharedKey
            }

            val aad = MeshPayloadCodec.payloadAad(
                msg.type, msg.senderNodeId, msg.recipientNodeId
            )
            return try {
                Estado.ENTREGADO to MeshEncryptor.decrypt(encryptedPayload, messageKey, aad)
            } catch (e: Exception) {
                Estado.RECHAZADO to null
            }
        }

        /**
         * Recibe un mensaje (todas sus tramas, en cualquier orden) y
         * devuelve el texto entregado, o null si se rechaza o queda
         * incompleto.
         */
        fun recibirTexto(tramas: List<ByteArray>, emisor: Peer): String? {
            val porMensaje = tramas.groupBy { MeshMessage.deserialize(it).messageId }
            for ((_, frames) in porMensaje) {
                var texto: String? = null
                var rechazado = false
                for (frame in frames) {
                    val (estado, plain) = procesarFrame(frame, emisor)
                    when {
                        estado == Estado.RECHAZADO -> rechazado = true
                        estado == Estado.ENTREGADO && plain != null -> texto = String(plain)
                    }
                }
                if (rechazado) return null
                if (texto != null) return texto
            }
            return null
        }
    }

    /** Crea un par de peers con identidad completa y claves cruzadas ECDH */
    private fun crearPar(idA: String, idB: String): Pair<Peer, Peer> {
        val (privA, pubA) = parX25519()
        val (edPrivA, edPubA) = parEd25519()
        val (privB, pubB) = parX25519()
        val (edPrivB, edPubB) = parEd25519()
        val a = Peer(idA, idB, privA, pubA, edPrivA, edPubA, pubB, edPubB)
        val b = Peer(idB, idA, privB, pubB, edPrivB, edPubB, pubA, edPubA)
        return a to b
    }

    private lateinit var alice: Peer
    private lateinit var bob: Peer

    @Before
    fun setup() {
        val (a, b) = crearPar("alice", "bob")
        alice = a
        bob = b
    }

    @Test
    fun `mensaje de texto corto llega intacto entre dos peers`() {
        val tramas = alice.enviar(MessageType.TEXT, "Hola sin conexión".toByteArray())
        assertEquals("Hola sin conexión", bob.recibirTexto(tramas, alice))
    }

    @Test
    fun `mensaje largo se fragmenta reensambla y entrega intacto`() {
        val texto = "M".repeat(5000) + "|FIN"
        val tramas = alice.enviar(MessageType.TEXT, texto.toByteArray())
        assertTrue("Debería necesitar varios chunks", tramas.size > 1)
        assertEquals(texto, bob.recibirTexto(tramas, alice))
    }

    @Test
    fun `chunks recibidos desordenados se reensamblan igual`() {
        val texto = "D".repeat(3000)
        val tramas = alice.enviar(MessageType.TEXT, texto.toByteArray())
        assertTrue(tramas.size > 2)
        assertEquals(texto, bob.recibirTexto(tramas.shuffled(), alice))
    }

    @Test
    fun `ratchet por mensaje con claves distintas y ambos sentidos operativos`() {
        assertEquals("msg1", bob.recibirTexto(alice.enviar(MessageType.TEXT, "msg1".toByteArray()), alice))
        assertEquals("msg2", bob.recibirTexto(alice.enviar(MessageType.TEXT, "msg2".toByteArray()), alice))
        assertEquals("respuesta", alice.recibirTexto(bob.enviar(MessageType.TEXT, "respuesta".toByteArray()), bob))
    }

    @Test
    fun `replay de un mensaje ya recibido es rechazado por el ratchet`() {
        val tramas = alice.enviar(MessageType.TEXT, "único".toByteArray())
        assertEquals("único", bob.recibirTexto(tramas, alice))
        assertNull("El replay debe caer en el ratchet", bob.recibirTexto(tramas, alice))
    }

    @Test
    fun `bit corrupto en el payload invalida el mensaje`() {
        val tramas = alice.enviar(MessageType.TEXT, "integridad".toByteArray())
        val ultima = tramas.last().copyOf()
        ultima[ultima.size - 1] = (ultima[ultima.size - 1].toInt() xor 0x01).toByte()
        val mezcla = tramas.toMutableList()
        mezcla[mezcla.size - 1] = ultima
        assertNull(bob.recibirTexto(mezcla, alice))
    }

    @Test
    fun `MITM que reescribe el destinatario no engaña ni a la firma ni al GCM`() {
        val tramas = alice.enviar(MessageType.TEXT, "secreto".toByteArray())
        val msg = MeshMessage.deserialize(tramas[0])
        val serialized = MeshPayloadCodec.reassemble(msg)!!
        val payload = MeshEncryptor.EncryptedPayload.fromBytes(serialized)
        val clave = javax.crypto.spec.SecretKeySpec(bob.ratchet.receiveKey(payload.counter!!), "AES")

        // Capa 1 — firma: reescribir el destinatario invalida la firma de
        // Alice, y firmar con OTRA clave tampoco verifica contra la de Alice
        val manipulado = msg.copy(encryptedPayload = serialized, recipientNodeId = "carol")
        assertFalse(MessageSigner.verify(manipulado, alice.ed25519Pub))
        val refirmadoPorAtacante = manipulado.copy(
            signature = MessageSigner.sign(manipulado.signatureInput(), bob.ed25519Priv)
        )
        assertFalse(MessageSigner.verify(refirmadoPorAtacante, alice.ed25519Pub))

        // Capa 2 — GCM: aunque la firma pasara, el AAD con destinatario
        // distinto rompe la autenticación del ciphertext
        val aadManipulado = MeshPayloadCodec.payloadAad(msg.type, msg.senderNodeId, "carol")
        var fallo = false
        try {
            MeshEncryptor.decrypt(payload, clave, aadManipulado)
        } catch (e: Exception) {
            fallo = true
        }
        assertTrue("El GCM debe rechazar AAD manipulado", fallo)

        // El AAD correcto sí descifra
        val aadCorrecto = MeshPayloadCodec.payloadAad(msg.type, msg.senderNodeId, msg.recipientNodeId)
        assertEquals("secreto", String(MeshEncryptor.decrypt(payload, clave, aadCorrecto)))
    }

    @Test
    fun `un tercero sin la clave ECDH no puede descifrar el trafico`() {
        val (privEva, _) = parX25519()
        val (edPrivEva, edPubEva) = parEd25519()
        val eva = Peer("eva", bob.nodeId, privEva, parX25519().second, edPrivEva, edPubEva, bob.x25519Pub, bob.ed25519Pub)

        val tramas = alice.enviar(MessageType.TEXT, "privado".toByteArray())
        val msg = MeshMessage.deserialize(tramas[0])
        val payload = MeshEncryptor.EncryptedPayload.fromBytes(MeshPayloadCodec.reassemble(msg)!!)
        var fallo = false
        try {
            MeshEncryptor.decrypt(
                payload, eva.sharedKey,
                MeshPayloadCodec.payloadAad(msg.type, msg.senderNodeId, msg.recipientNodeId)
            )
        } catch (e: Exception) {
            fallo = true
        }
        assertTrue("Sin la clave de sesión ECDH no se descifra", fallo)
    }

    @Test
    fun `archivo completo viaja por la tuberia cifrada y se verifica con SHA-256`() {
        val emisor = FileTransferManager()
        val receptor = FileTransferManager()
        val datos = ByteArray(20000) { (it % 251).toByte() }

        val manifest = emisor.createManifest("informe.bin", datos)
        val tramas = mutableListOf<ByteArray>()
        tramas.addAll(alice.enviar(MessageType.FILE_MANIFEST, emisor.manifestBytes(manifest)))
        for (i in 0 until manifest.chunkCount) {
            tramas.addAll(
                alice.enviar(MessageType.FILE_CHUNK, emisor.chunkBytes(manifest, datos, i))
            )
        }

        // Receptor: mismo orden que el engine (manifest primero, luego chunks)
        var entregado: ByteArray? = null
        var manifestRecibido: FileTransferManager.Manifest? = null
        for (frame in tramas) {
            val (estado, plain) = bob.procesarFrame(frame, alice)
            if (estado != Estado.ENTREGADO) continue
            val msg = MeshMessage.deserialize(frame)
            when (msg.type) {
                MessageType.FILE_MANIFEST -> {
                    manifestRecibido = receptor.onManifest(plain!!)
                    assertNotNull(manifestRecibido)
                }
                MessageType.FILE_CHUNK -> {
                    val complete = receptor.onChunk(plain!!)
                    if (complete != null) entregado = complete
                }
                else -> {}
            }
        }
        assertNotNull("El archivo debió completarse", entregado)
        assertArrayEquals(datos, entregado)
        assertEquals("informe.bin", manifestRecibido?.name)
    }

    @Test
    fun `transferencia interrumpida se completa reenviando solo los chunks que faltan`() {
        val emisor = FileTransferManager()
        val receptor = FileTransferManager()
        val datos = ByteArray(12000) { (it * 7 % 256).toByte() }
        val manifest = emisor.createManifest("video.bin", datos)

        val (estadoManifest, manifestPlain) = bob.procesarFrame(
            alice.enviar(MessageType.FILE_MANIFEST, emisor.manifestBytes(manifest)).first(),
            alice
        )
        assertEquals(Estado.ENTREGADO, estadoManifest)
        assertNotNull(receptor.onManifest(manifestPlain!!))

        val chunks = (0 until manifest.chunkCount).map {
            alice.enviar(MessageType.FILE_CHUNK, emisor.chunkBytes(manifest, datos, it))
        }
        // "Desconexión": solo llegan la mitad de los chunks
        chunks.filterIndexed { i, _ -> i % 2 == 0 }.forEach { tramas ->
            tramas.forEach { frame ->
                val (estado, plain) = bob.procesarFrame(frame, alice)
                if (estado == Estado.ENTREGADO && plain != null) receptor.onChunk(plain)
            }
        }
        val faltan = receptor.missingChunks(manifest.fileId)
        assertNotNull(faltan)
        assertEquals(manifest.chunkCount - (manifest.chunkCount + 1) / 2, faltan!!.size)

        // Reconexión: se reenvían SOLO los que faltan (reanudación)
        var completo: ByteArray? = null
        faltan.forEach { idx ->
            alice.enviar(MessageType.FILE_CHUNK, emisor.chunkBytes(manifest, datos, idx))
                .forEach { frame ->
                    val (estado, plain) = bob.procesarFrame(frame, alice)
                    if (estado == Estado.ENTREGADO && plain != null) {
                        receptor.onChunk(plain)?.let { completo = it }
                    }
                }
        }
        assertArrayEquals("La transferencia reanudada debe completar el archivo", datos, completo)
    }
}
