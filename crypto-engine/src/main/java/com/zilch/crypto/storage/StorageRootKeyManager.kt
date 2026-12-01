package com.zilch.crypto.storage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * StorageRootKeyManager — Clave raíz de almacenamiento (SRK) estable.
 *
 * ============================================================
 *  DECISIÓN DE SEGURIDAD: SEPARAR ALMACENAMIENTO DE IDENTIDAD
 * ============================================================
 *
 * La identidad de red de Zilch es efímera por diseño (anti-tracking):
 * se regenera en cada arranque y periódicamente durante la sesión.
 * Si la passphrase de SQLCipher se derivara de la semilla de la
 * identidad efímera (diseño anterior), la base de datos quedaba
 * ILEGIBLE tras el primer reinicio: "conversaciones persistentes"
 * no sobrevivían a ninguna sesión.
 *
 * Solución: una clave raíz de almacenamiento (SRK) aleatoria de 32
 * bytes, generada una vez, cifrada en reposo con una clave AES-256-GCM
 * del AndroidKeyStore (hardware-backed cuando el dispositivo lo
 * soporta) y guardada en filesDir. Es criptografía estándar de la
 * plataforma (AndroidKeyStore + AES-GCM), no primitivas propias.
 *
 * - La SRK nunca se escribe en claro en disco.
 * - El botón de pánico destruye SRK + DB: los datos cifrados pasan a
 *   ser irrecuperables (sin SRK no hay passphrase; la DB se borra).
 * - Reinicios normales y rotaciones de identidad NO pierden datos.
 */
object StorageRootKeyManager {

    private const val TAG = "StorageRootKey"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "zilch-storage-root-key"
    private const val FILE_NAME = "zilch-srk.bin"
    private const val SRK_SIZE_BYTES = 32
    private const val GCM_TAG_BITS = 128

    /**
     * Devuelve la SRK existente (descifrada desde filesDir con la clave
     * del KeyStore) o genera una nueva y la persiste cifrada.
     */
    fun loadOrCreate(context: Context): ByteArray {
        val file = File(context.filesDir, FILE_NAME)
        if (file.exists()) {
            return decrypt(file.readBytes())
        }

        val srk = ByteArray(SRK_SIZE_BYTES).also { SecureRandom().nextBytes(it) }
        file.writeBytes(encrypt(srk))
        Log.i(TAG, "Nueva clave raíz de almacenamiento generada")
        return srk
    }

    /**
     * Destruye la SRK: borra el archivo cifrado y la entrada del
     * AndroidKeyStore. Llamar SOLO desde el botón de pánico: sin SRK,
     * una DB SQLCipher cifrada con ella se vuelve irrecuperable.
     */
    fun destroy(context: Context) {
        try {
            File(context.filesDir, FILE_NAME).delete()
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            if (ks.containsAlias(KEY_ALIAS)) ks.deleteEntry(KEY_ALIAS)
            Log.w(TAG, "SRK destruida (archivo + entrada KeyStore)")
        } catch (e: Exception) {
            Log.e(TAG, "Error destruyendo SRK: ${e.message}")
        }
    }

    private fun keyStoreKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    /** AES-256-GCM; salida = [IV 12 bytes][ciphertext+tag] */
    private fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keyStoreKey())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plain)
        return iv + encrypted
    }

    private fun decrypt(blob: ByteArray): ByteArray {
        if (blob.size <= 12) throw IllegalStateException("SRK almacenada corrupta")
        val iv = blob.copyOfRange(0, 12)
        val encrypted = blob.copyOfRange(12, blob.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keyStoreKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(encrypted)
    }
}
