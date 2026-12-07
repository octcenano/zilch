package com.zilch.ui.screens.chat

/**
 * FileSharePolicy — Política de aceptación de archivos compartidos vía BLE.
 *
 * ═══════════════════════════════════════════════════════════════════
 *  DECISIÓN DE SEGURIDAD: LÍMITES DE TRANSFERENCIA
 * ═══════════════════════════════════════════════════════════════════
 *
 * Sin política, un peer malicioso podría agotar memoria/disco con
 * archivos enormes o colar contenido peligroso (HTML, ejecutables).
 * Se valida SIEMPRE en emisor y receptor:
 *
 * - Whitelist estricta de tipos MIME (nada de HTML/SVG/APK/zip)
 * - Tamaño máximo acorde al pipeline BLE (MessageChunker admite
 *   como máximo 255 chunks ≈ 130 KB por mensaje)
 * - Nombre sanitizado: sin rutas ni secuencias de traversal
 */
object FileSharePolicy {

    /** Tipos MIME permitidos para transferencia por BLE */
    val ALLOWED_MIME_TYPES = setOf(
        "image/jpeg",
        "image/png",
        "image/webp",
        "application/pdf",
        "text/plain"
    )

    /**
     * Tamaño máximo por archivo (bytes).
     * Limitado por el protocolo de fragmentación BLE: 255 chunks × 509 B
     * ≈ 130 KB por mensaje; el límite deja margen para el header.
     */
    const val MAX_FILE_SIZE_BYTES = 128L * 1024

    /** Longitud máxima del nombre de archivo */
    const val MAX_FILE_NAME_LENGTH = 255

    /**
     * Valida un archivo antes de enviarlo o aceptarlo.
     *
     * @throws IllegalArgumentException si incumple la política
     */
    fun validate(fileName: String, mimeType: String, fileSize: Long) {
        if (fileName.isBlank() || fileName.length > MAX_FILE_NAME_LENGTH) {
            throw IllegalArgumentException("Nombre de archivo inválido")
        }
        if (fileName.contains("..") || fileName.contains('/') || fileName.contains('\\')) {
            throw IllegalArgumentException("Nombre de archivo con rutas no permitido")
        }
        if (mimeType.lowercase() !in ALLOWED_MIME_TYPES) {
            throw IllegalArgumentException("Tipo de archivo no permitido: $mimeType")
        }
        if (fileSize <= 0 || fileSize > MAX_FILE_SIZE_BYTES) {
            throw IllegalArgumentException(
                "Tamaño de archivo fuera de límites: $fileSize (máx $MAX_FILE_SIZE_BYTES)"
            )
        }
    }

    /** Verificación sin excepciones para uso en UI */
    fun isValid(fileName: String, mimeType: String, fileSize: Long): Boolean {
        return try {
            validate(fileName, mimeType, fileSize)
            true
        } catch (_: IllegalArgumentException) {
            false
        }
    }
}

/**
 * SharedFile — Modelo de archivo compartido vía BLE.
 *
 * Los archivos se envían como chunks usando el MessageChunker del ble-mesh.
 */
data class SharedFile(
    val id: String,
    val fileName: String,
    val fileSize: Long,
    val mimeType: String,
    val filePath: String,
    val isSent: Boolean
) {
    companion object {
        /**
         * Formatea el tamaño del archivo de forma legible.
         */
        fun formatFileSize(bytes: Long): String {
            return when {
                bytes < 1024 -> "$bytes B"
                bytes < 1024 * 1024 -> "${bytes / 1024} KB"
                bytes < 1024 * 1024 * 1024 -> "${"%.1f".format(bytes / (1024.0 * 1024))} MB"
                else -> "${"%.2f".format(bytes / (1024.0 * 1024 * 1024))} GB"
            }
        }
    }
}
