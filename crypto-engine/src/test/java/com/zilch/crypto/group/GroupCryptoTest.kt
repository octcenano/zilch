package com.zilch.crypto.group

import com.zilch.crypto.keys.X25519Exchange
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

/**
 * GroupCryptoTest — Mensajería de grupo cifrada.
 *
 * Cubren: distribución de la clave de grupo por ECDH par-a-par,
 * mensajes de grupo con AAD de contexto (anti-swap/anti-replay),
 * rotación como revocación, y rechazo de suplantadores y manipulación.
 *
 * Clasificación: pruebas UNITARIAS de criptografía (JVM). La UI de
 * grupos y su integración en la malla quedan PENDIENTES.
 */
class GroupCryptoTest {

    private fun parX25519(seed: String): Pair<ByteArray, ByteArray> {
        val semilla = java.security.MessageDigest.getInstance("SHA-256")
            .digest(seed.toByteArray())
        val priv = X25519Exchange.derivePrivateKeyFromSeed(semilla)
        return priv to X25519Exchange.publicKeyFromPrivate(priv)
    }

    // ═════════════════════════════════════════════════════════════════
    //  Distribución de la clave de grupo
    // ═════════════════════════════════════════════════════════════════

    @Test
    fun `cada miembro recupera la misma clave de grupo`() {
        val (adminPriv, adminPub) = parX25519("semilla-admin")
        val (carolPriv, carolPub) = parX25519("semilla-carol")
        val (davePriv, davePub) = parX25519("semilla-dave")

        val groupKey = GroupCrypto.generateGroupKey()
        val paraCarol = GroupCrypto.wrapGroupKeyFor(groupKey, "g1", adminPriv, carolPub)
        val paraDave = GroupCrypto.wrapGroupKeyFor(groupKey, "g1", adminPriv, davePub)

        assertNotNull(paraCarol)
        assertNotNull(paraDave)
        assertArrayEquals(
            groupKey,
            GroupCrypto.unwrapGroupKey(paraCarol!!, "g1", carolPriv, adminPub)
        )
        assertArrayEquals(
            groupKey,
            GroupCrypto.unwrapGroupKey(paraDave!!, "g1", davePriv, adminPub)
        )
    }

    @Test
    fun `un observador sin claves privadas no puede desenvolver el sobre`() {
        val (adminPriv, adminPub) = parX25519("semilla-admin")
        val (carolPub, _) = parX25519("semilla-carol")
        val (atacantePriv, _) = parX25519("semilla-atacante")

        val groupKey = GroupCrypto.generateGroupKey()
        val sobre = GroupCrypto.wrapGroupKeyFor(groupKey, "g1", adminPriv, carolPub)!!

        // El atacante solo tiene su propia privada y la pública del admin
        assertNull(
            GroupCrypto.unwrapGroupKey(sobre, "g1", atacantePriv, adminPub)
        )
    }

    @Test
    fun `el sobre no vale para otro grupo ni otra clave privada`() {
        val (adminPriv, adminPub) = parX25519("semilla-admin")
        val (carolPriv, carolPub) = parX25519("semilla-carol")
        val (davePriv, _) = parX25519("semilla-dave")

        val sobre = GroupCrypto.wrapGroupKeyFor(
            GroupCrypto.generateGroupKey(), "g1", adminPriv, carolPub
        )!!

        assertNull(GroupCrypto.unwrapGroupKey(sobre, "g2", carolPriv, adminPub))
        assertNull(GroupCrypto.unwrapGroupKey(sobre, "g1", davePriv, adminPub))
    }

    @Test
    fun `un sobre manipulado no se desenvuelve`() {
        val (adminPriv, adminPub) = parX25519("semilla-admin")
        val (carolPriv, carolPub) = parX25519("semilla-carol")

        val sobre = GroupCrypto.wrapGroupKeyFor(
            GroupCrypto.generateGroupKey(), "g1", adminPriv, carolPub
        )!!
        val manipulado = sobre.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }

        assertNull(GroupCrypto.unwrapGroupKey(manipulado, "g1", carolPriv, adminPub))
    }

    // ═════════════════════════════════════════════════════════════════
    //  Mensajes de grupo
    // ═════════════════════════════════════════════════════════════════

    private fun grupoDeTres(): Triple<ByteArray, ByteArray, ByteArray> {
        val (adminPriv, adminPub) = parX25519("semilla-admin")
        val (carolPriv, carolPub) = parX25519("semilla-carol")
        val (davePriv, davePub) = parX25519("semilla-dave")

        val groupKey = GroupCrypto.generateGroupKey()
        carolPriv.let { /* usa carol */ }
        // Todos derivan la misma clave de grupo
        val kCarol = GroupCrypto.unwrapGroupKey(
            GroupCrypto.wrapGroupKeyFor(groupKey, "g1", adminPriv, carolPub)!!,
            "g1", carolPriv, adminPub
        )!!
        val kDave = GroupCrypto.unwrapGroupKey(
            GroupCrypto.wrapGroupKeyFor(groupKey, "g1", adminPriv, davePub)!!,
            "g1", davePriv, adminPub
        )!!
        assertArrayEquals(groupKey, kCarol)
        assertArrayEquals(groupKey, kDave)
        return Triple(groupKey, kCarol, kDave)
    }

    @Test
    fun `mensaje de grupo legible por todos los miembros`() {
        val (kAdmin, kCarol, kDave) = grupoDeTres()

        val sealed = GroupCrypto.encryptGroupMessage(kAdmin, "g1", "admin", 1_000, "reunión a las 8".toByteArray())

        assertArrayEquals(
            "reunión a las 8".toByteArray(),
            GroupCrypto.decryptGroupMessage(kCarol, "g1", "admin", 1_000, sealed)
        )
        assertArrayEquals(
            "reunión a las 8".toByteArray(),
            GroupCrypto.decryptGroupMessage(kDave, "g1", "admin", 1_000, sealed)
        )
    }

    @Test
    fun `reinyectar el mensaje con otro timestamp falla`() {
        val (kAdmin, kCarol, _) = grupoDeTres()
        val sealed = GroupCrypto.encryptGroupMessage(kAdmin, "g1", "admin", 1_000, "hola".toByteArray())

        org.junit.Assert.assertThrows(Exception::class.java) {
            GroupCrypto.decryptGroupMessage(kCarol, "g1", "admin", 2_000, sealed)
        }
    }

    @Test
    fun `un mensaje de otro grupo no descifra en este`() {
        val (kAdmin, kCarol, _) = grupoDeTres()
        val sealed = GroupCrypto.encryptGroupMessage(kAdmin, "g1", "admin", 1_000, "hola".toByteArray())

        org.junit.Assert.assertThrows(Exception::class.java) {
            GroupCrypto.decryptGroupMessage(kCarol, "g2", "admin", 1_000, sealed)
        }
    }

    @Test
    fun `un mensaje manipulado no descifra`() {
        val (kAdmin, kCarol, _) = grupoDeTres()
        val sealed = GroupCrypto.encryptGroupMessage(kAdmin, "g1", "admin", 1_000, "hola".toByteArray())
        val manipulado = sealed.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }

        org.junit.Assert.assertThrows(Exception::class.java) {
            GroupCrypto.decryptGroupMessage(kCarol, "g1", "admin", 1_000, manipulado)
        }
    }

    @Test
    fun `clave de grupo equivocada no descifra`() {
        val (kAdmin, kCarol, _) = grupoDeTres()
        val sealed = GroupCrypto.encryptGroupMessage(kAdmin, "g1", "admin", 1_000, "hola".toByteArray())

        org.junit.Assert.assertThrows(Exception::class.java) {
            GroupCrypto.decryptGroupMessage(GroupCrypto.generateGroupKey(), "g1", "admin", 1_000, sealed)
        }
    }

    // ═════════════════════════════════════════════════════════════════
    //  Rotación como revocación
    // ═════════════════════════════════════════════════════════════════

    @Test
    fun `rotar la clave expulsa al miembro que no recibe la nueva`() {
        val (adminPriv, adminPub) = parX25519("semilla-admin")
        val (carolPriv, carolPub) = parX25519("semilla-carol")
        val (davePriv, davePub) = parX25519("semilla-dave")

        val claveV1 = GroupCrypto.generateGroupKey()
        val daveV1 = GroupCrypto.unwrapGroupKey(
            GroupCrypto.wrapGroupKeyFor(claveV1, "g1", adminPriv, davePub)!!,
            "g1", davePriv, adminPub
        )!!

        // Dave es expulsado: se rota la clave y SOLO se redistribuye a Carol
        val claveV2 = GroupCrypto.generateGroupKey()
        assertNotEquals(claveV1.toList(), claveV2.toList())
        val carolV2 = GroupCrypto.unwrapGroupKey(
            GroupCrypto.wrapGroupKeyFor(claveV2, "g1", adminPriv, carolPub)!!,
            "g1", carolPriv, adminPub
        )!!

        // Dave sigue teniendo la V1: los mensajes nuevos (cifrados con V2)
        // no los puede leer
        val mensajeNuevo = GroupCrypto.encryptGroupMessage(claveV2, "g1", "admin", 5_000, "secreto".toByteArray())
        org.junit.Assert.assertThrows(Exception::class.java) {
            GroupCrypto.decryptGroupMessage(daveV1, "g1", "admin", 5_000, mensajeNuevo)
        }
        assertArrayEquals(
            "secreto".toByteArray(),
            GroupCrypto.decryptGroupMessage(carolV2, "g1", "admin", 5_000, mensajeNuevo)
        )
    }

    // ═════════════════════════════════════════════════════════════════
    //  Higiene
    // ═════════════════════════════════════════════════════════════════

    @Test
    fun `las claves de grupo son aleatorias y de 256 bits`() {
        val a = GroupCrypto.generateGroupKey()
        val b = GroupCrypto.generateGroupKey()
        assertEquals(32, a.size)
        assertFalse(a.contentEquals(b))
    }

    @Test
    fun `sobres truncados devuelven null sin lanzar`() {
        val (adminPriv, _) = parX25519("semilla-admin")
        val (carolPub, _) = parX25519("semilla-carol")
        val sobre = GroupCrypto.wrapGroupKeyFor(
            GroupCrypto.generateGroupKey(), "g1", adminPriv, carolPub
        )!!
        assertNull(GroupCrypto.unwrapGroupKey(sobre.copyOfRange(0, 5), "g1", ByteArray(32), ByteArray(32)))
    }
}
