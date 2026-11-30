package com.zilch.blemesh.encryption

import android.util.Log
import com.zilch.blemesh.message.MeshMessage
import com.zilch.blemesh.message.MessageChunker
import com.zilch.blemesh.message.MessageType
import java.util.concurrent.ConcurrentHashMap

/**
 * MeshPayloadCodec — Tubería de payload E2E entre pares, independiente
 * del hardware BLE.
 *
 * Extraída de [com.zilch.blemesh.BleMeshEngine] para que emisor y
 * receptor compartan EXACTAMENTE las mismas funciones de cableado
 * (AAD y reensamblado) y poder probar la tubería completa entre dos
 * peers simulados sin hardware.
 *
 *  - [payloadAad]: AAD que binda el ciphertext al tipo, emisor y
 *    destinatario del header. Impide que un MITM reenvuelva el payload
 *    en otra cabecera (suplantación de remitente o redirección).
 *  - [reassemble]: reensambla los chunks de un mensaje recibido hasta
 *    obtener el payload completo que firmó/cifró el emisor.
 */
object MeshPayloadCodec {

    private const val TAG = "MeshPayloadCodec"

    /** Máximo de mensajes a medio reensamblar simultáneamente */
    private const val MAX_REASSEMBLY_BUFFERS = 64

    /** Vida útil de un buffer de reensamblado incompleto */
    private const val REASSEMBLY_TTL_MS = 60_000L

    /**
     * Agrupa los chunks de un mismo mensaje original por (emisor,
     * messageId). NO se usa el timestamp: mensajes distintos del mismo
     * emisor creados en el mismo milisegundo (p. ej. manifest + chunks
     * de un archivo enviados en bucle) colisionarían y corromperían el
     * reensamblado. El messageId es único por mensaje.
     */
    private data class ChunkKey(val senderNodeId: String, val messageId: String)

    /** Buffers de reensamblado de chunks: clave = (emisor, messageId) */
    private val reassemblyBuffers =
        ConcurrentHashMap<ChunkKey, java.util.TreeMap<Int, ByteArray>>()

    /** Última actividad de cada buffer (para la purga por TTL) */
    private val bufferActivity = ConcurrentHashMap<ChunkKey, Long>()

    /** AAD compartido: autentica los campos del header junto al ciphertext */
    fun payloadAad(
        type: MessageType,
        senderNodeId: String,
        recipientNodeId: String?
    ): ByteArray {
        return (type.name + "|" + senderNodeId + "|" + (recipientNodeId ?: "")).toByteArray()
    }

    /**
     * Reensambla los chunks de un mensaje recibido hasta obtener el
     * payload completo (el mismo que firmó/cifró el emisor).
     */
    fun reassemble(meshMessage: MeshMessage): ByteArray? {
        val rawChunk = meshMessage.encryptedPayload ?: return null
        if (rawChunk.size <= MessageChunker.CHUNK_OVERHEAD) {
            Log.w(TAG, "Chunk demasiado pequeño para contener metadatos")
            return null
        }

        // Cada chunk lleva [seqNum:1][totalChunks:1][reserved:1] por
        // delante (MessageChunker). Con un solo chunk se elimina la
        // cabecera de metadatos directamente; con varios se acumulan
        // hasta completar el mensaje y se reensamblan en orden.
        val chunkTotal = rawChunk[1].toInt() and 0xFF
        return if (chunkTotal <= 1) {
            MessageChunker.reassemble(listOf(rawChunk))
        } else {
            val key = ChunkKey(meshMessage.senderNodeId, meshMessage.messageId)
            val buffer = reassemblyBuffers.getOrPut(key) { java.util.TreeMap() }
            bufferActivity[key] = System.currentTimeMillis()
            if (reassemblyBuffers.size > MAX_REASSEMBLY_BUFFERS) {
                val now = System.currentTimeMillis()
                reassemblyBuffers.keys.removeIf { now - (bufferActivity[it] ?: 0L) > REASSEMBLY_TTL_MS }
                bufferActivity.keys.removeIf { now - (bufferActivity[it] ?: 0L) > REASSEMBLY_TTL_MS }
            }
            val seq = rawChunk[0].toInt() and 0xFF
            synchronized(buffer) {
                buffer[seq] = rawChunk
                if (buffer.size < chunkTotal) null
                else {
                    val ordered = ArrayList(buffer.values)
                    reassemblyBuffers.remove(key)
                    bufferActivity.remove(key)
                    MessageChunker.reassemble(ordered)
                }
            }
        }
    }
}
