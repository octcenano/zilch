package com.zilch.ui

import android.app.Application
import android.util.Log
import com.zilch.anonsurf.AnonsurfEngine
import com.zilch.blemesh.BleMeshEngine
import com.zilch.crypto.CryptoEngine
import com.zilch.crypto.storage.EncryptedStorage

/**
 * ZilchApp — Application class de Zilch.
 *
 * ═══════════════════════════════════════════════════════════════════════════
 *  DECISIÓN DE SEGURIDAD: INICIALIZACIÓN
 * ═══════════════════════════════════════════════════════════════════════════
 *
 * Los motores se inicializan en onCreate() de la Application para
 * garantizar que existan antes de que cualquier Activity o Fragment
 * intente usarlos.
 *
 * La inicialización es perezosa dentro de cada motor: solo se
 * genera la identidad cuando se llama a start().
 */
class ZilchApp : Application() {

    companion object {
        private const val TAG = "ZilchApp"
    }

    override fun onCreate() {
        super.onCreate()

        Log.i(TAG, "=== ZILCH INICIANDO ===")
        Log.i(TAG, "Build: FOSS (F-Droid)")

        // Inicializar singletons de motores
        // Nota: La identidad real se genera cuando se llama a start()
        // desde el ViewModel, no aquí. Esto es intencional para
        // minimizar el tiempo que las claves están en memoria
        // si la app no se usa.

        AnonsurfEngine.getInstance(this)
        CryptoEngine.getInstance(this)
        BleMeshEngine.getInstance(this)

        // Inicializar almacenamiento cifrado con la clave raíz de
        // almacenamiento (SRK): aleatoria, cifrada con AndroidKeyStore y
        // ESTABLE entre reinicios. Desacoplar la passphrase de la identidad
        // efímera es lo que hace que las conversaciones persistan de verdad;
        // el botón de pánico destruye DB + SRK.
        try {
            EncryptedStorage.initialize(this)
            Log.i(TAG, "EncryptedStorage inicializado")
        } catch (e: Exception) {
            // Stacktrace completo: e.message solo no permite diagnosticar
            // fallos de SQLCipher observando logcat.
            Log.e(TAG, "Error al inicializar EncryptedStorage", e)
        }

        Log.i(TAG, "Motores inicializados (Anonsurf + Crypto + BLE + Storage)")
    }

    override fun onTerminate() {
        super.onTerminate()

        // Limpieza al terminar el proceso
        AnonsurfEngine.destroyInstance()
        CryptoEngine.destroyInstance()
        BleMeshEngine.destroyInstance()

        // Cierre limpio de la DB: los datos PERSISTEN para el próximo
        // arranque (la SRK queda intacta). La destrucción de datos solo
        // la hace el botón de pánico (emergencyDestroy), no el fin normal
        // del proceso.
        try {
            EncryptedStorage.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error cerrando storage: ${e.message}")
        }

        Log.w(TAG, "=== ZILCH TERMINADO ===")
    }
}
