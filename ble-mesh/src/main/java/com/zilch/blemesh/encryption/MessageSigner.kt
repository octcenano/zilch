package com.zilch.blemesh.encryption

import com.zilch.blemesh.message.MeshMessage
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

/**
 * MessageSigner — Firma Ed25519 de mensajes mesh.
 *
 * ══════════════════════════════════════════════════════════════════════
 *  DECISIÓN DE SEGURIDAD: AUTENTICIDAD POR MENSAJE
 * ══════════════════════════════════════════════════════════════════════
 *
 * El cifrado AES-GCM con clave ECDH autentica el mensaje frente a
 * terceros, pero no distingue QUÉ contacto de la sesión lo originó si
 * la clave de sesión se ve comprometida. La firma Ed25519 del emisor
 * sobre [MeshMessage.signatureInput] añade autenticidad de origen:
 *
 *  - El receptor verifica contra la clave pública Ed25519 del contacto
 *    verificado por QR: un nodo que suplante al emisor no puede firmar.
 *  - La firma cubre header lógico + payload cifrado, NO el TTL:
 *    los relays decrementan el TTL en cada salto y la firma debe
 *    sobrevivir al enrutamiento multihop.
 *  - Los relays pueden reenviar sin poder alterar el contenido.
 *
 * Primitiva: Ed25519 (RFC 8032) vía BouncyCastle lightweight.
 */
object MessageSigner {

    /** Firma los bytes canónicos del mensaje con la clave privada Ed25519 (32 bytes) */
    fun sign(content: ByteArray, privateKeyBytes: ByteArray): ByteArray {
        val signer = Ed25519Signer()
        signer.init(true, Ed25519PrivateKeyParameters(privateKeyBytes, 0))
        signer.update(content, 0, content.size)
        return signer.generateSignature()
    }

    /**
     * Verifica la firma de un mensaje contra la clave pública Ed25519
     * del emisor. Devuelve false ante cualquier entrada malformada:
     * nunca lanza (el receptor no debe poder ser derribado por basura).
     */
    fun verify(message: MeshMessage, senderPublicKeyBytes: ByteArray): Boolean {
        val signature = message.signature ?: return false
        return try {
            val verifier = Ed25519Signer()
            verifier.init(false, Ed25519PublicKeyParameters(senderPublicKeyBytes, 0))
            val content = message.signatureInput()
            verifier.update(content, 0, content.size)
            verifier.verifySignature(signature)
        } catch (e: Exception) {
            false
        }
    }
}
