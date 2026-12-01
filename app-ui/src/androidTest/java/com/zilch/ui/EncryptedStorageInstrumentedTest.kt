package com.zilch.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.zilch.crypto.storage.EncryptedStorage
import com.zilch.crypto.storage.StorageRootKeyManager
import org.junit.Before
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Pruebas instrumentadas de persistencia: SQLCipher REAL sobre Android
 * (no JVM), usando la base de datos que ZilchApp inicializa al arrancar.
 *
 * La última prueba es la importante: comprueba que el ARCHIVO de la
 * base de datos en disco NO contiene el texto en claro de lo guardado.
 * Eso demuestra el cifrado en reposo, no solo que la API funciona.
 */
@RunWith(AndroidJUnit4::class)
class EncryptedStorageInstrumentedTest {

    private fun uid(prefix: String) = "$prefix-${System.nanoTime()}"

    private fun dbFile(): File {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        // Misma ubicación que usa SQLiteOpenHelper dentro de EncryptedStorage
        return context.getDatabasePath("zilch_encrypted.db")
    }

    @Before
    fun asegurarBaseDeDatosOperativa() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        // isInitialized() es la única comprobación fiable: los métodos de
        // lectura devuelven vacío (no lanzan) cuando database == null, así
        // que llamarlos no detecta el fallo de inicialización de la app.
        if (!EncryptedStorage.isInitialized()) {
            // La app dejó la DB sin inicializar o rota: wipe y reinit limpios
            // con semilla de prueba. Si SQLCipher falla de verdad en Android,
            // la excepción real salta aquí y el reporte del test la muestra.
            EncryptedStorage.forensicDestroy(context)
            EncryptedStorage.initialize(context, "semilla-instrumentada-zilch".toByteArray())
        }
        assertTrue(
            "EncryptedStorage debe quedar inicializado antes de cada test",
            EncryptedStorage.isInitialized()
        )
    }

    @Test
    fun lasConversacionesSobrevivenAlReinicioDelProceso() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        // La SRK debe ser IDENTICA en cada carga: de ella depende que la
        // passphrase (y por tanto la DB) sea la misma tras un reinicio real.
        val srk1 = StorageRootKeyManager.loadOrCreate(context)
        val srk2 = StorageRootKeyManager.loadOrCreate(context)
        assertArrayEquals("La SRK debe ser estable entre cargas", srk1, srk2)

        // DB nueva con la SRK (la misma clave estable que usa la app en
        // produccion, no una semilla de identidad efimera)
        EncryptedStorage.close()
        EncryptedStorage.forensicDestroy(context)
        EncryptedStorage.initialize(context)

        val id = uid("persist")
        val peerId = uid("peer-persist")
        EncryptedStorage.storeChatMessage(
            messageId = id,
            peerNodeId = peerId,
            content = "sobrevive-reinicio-${uid("y")}",
            isFromLocal = true,
            timestampMs = System.currentTimeMillis()
        )

        // Simular reinicio del proceso: cierre limpio y reapertura con la
        // misma SRK. Con el diseno anterior (passphrase derivada de la
        // identidad efimera) este paso era imposible: la DB quedaba
        // ilegible tras el reinicio.
        EncryptedStorage.close()
        EncryptedStorage.initialize(context)

        val leido = EncryptedStorage.getAllChatMessages()[peerId]
            ?.firstOrNull { it.messageId == id }
        assertNotNull("El mensaje debe sobrevivir a la reapertura con la misma SRK", leido)
    }

    @Test
    fun elBotonDePanicoDestruyeLosDatosDeFormaIrrecuperable() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        EncryptedStorage.close()
        EncryptedStorage.forensicDestroy(context)
        EncryptedStorage.initialize(context)

        val peerId = uid("peer-panico")
        EncryptedStorage.storeChatMessage(
            messageId = uid("msg-panico"),
            peerNodeId = peerId,
            content = "antes-del-panico-${uid("z")}",
            isFromLocal = true,
            timestampMs = System.currentTimeMillis()
        )
        EncryptedStorage.close()

        // Panico: DB + SRK destruidas
        EncryptedStorage.forensicDestroy(context)
        StorageRootKeyManager.destroy(context)

        // La app genera una SRK nueva y una DB fresca: el mensaje anterior
        // no existe, y la SRK antigua (irrecuperable) garantiza que ni un
        // residuo fisico de la DB anterior podria descifrarse.
        EncryptedStorage.initialize(context)
        assertTrue(
            "El mensaje anterior al panico debe haber desaparecido",
            EncryptedStorage.getAllChatMessages()[peerId].isNullOrEmpty()
        )
    }

    @Test
    fun mensajeDeChatSePersisteYSeLee() {
        val id = uid("msg")
        val peerId = uid("peer")
        EncryptedStorage.storeChatMessage(
            messageId = id,
            peerNodeId = peerId,
            content = "mensaje instrumentado ${uid("x")}",
            isFromLocal = true,
            timestampMs = System.currentTimeMillis()
        )
        val leido = EncryptedStorage.getAllChatMessages()[peerId]
            ?.firstOrNull { it.messageId == id }
        assertNotNull("El mensaje persistido debe poder leerse", leido)
        assertTrue(leido!!.isFromLocal)
    }

    @Test
    fun grupoSePersisteListaYBorra() {
        val groupId = uid("grp")
        val clave = ByteArray(32) { (it % 253).toByte() }
        EncryptedStorage.storeGroup(groupId, "grupo-test", "admin-1", clave)

        val leido = EncryptedStorage.getAllGroups().firstOrNull { it.groupId == groupId }
        assertNotNull("El grupo persistido debe poder leerse", leido)
        assertEquals("grupo-test", leido!!.name)
        assertEquals("admin-1", leido.adminNodeId)
        assertArrayEquals(clave, leido.groupKey)

        EncryptedStorage.deleteGroup(groupId)
        assertTrue(
            "El grupo borrado no debe reaparecer",
            EncryptedStorage.getAllGroups().none { it.groupId == groupId }
        )
    }

    @Test
    fun elArchivoDeLaBaseDeDatosNoContieneTextoEnClaro() {
        val secreto = "SECRETO-EN-CLARO-${uid("s")}"
        val id = uid("msg")
        val peerId = uid("peer-claro")
        EncryptedStorage.storeChatMessage(
            messageId = id,
            peerNodeId = peerId,
            content = secreto,
            isFromLocal = false,
            timestampMs = System.currentTimeMillis()
        )

        val f = dbFile()
        assertTrue("La DB cifrada debe existir", f.exists())
        val bytesEnDisco = f.readBytes()
        val wal = File(f.parentFile, "zilch_encrypted.db-wal")
        val bytesWal = if (wal.exists()) wal.readBytes() else ByteArray(0)
        val secretoBytes = secreto.toByteArray(Charsets.UTF_8)

        fun contiene(haystack: ByteArray, needle: ByteArray): Boolean {
            outer@ for (i in 0..haystack.size - needle.size) {
                for (j in needle.indices) {
                    if (haystack[i + j] != needle[j]) continue@outer
                }
                return true
            }
            return false
        }

        assertFalse(
            "El texto en claro NO debe aparecer en el archivo de la DB",
            contiene(bytesEnDisco, secretoBytes) || contiene(bytesWal, secretoBytes)
        )

        // El mismo secreto SÍ debe poder leerse por la API (persistencia correcta)
        assertNotNull(
            EncryptedStorage.getAllChatMessages()[peerId]?.firstOrNull { it.messageId == id }
        )
    }
}
