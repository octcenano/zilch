package com.zilch.blemesh.group

import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pruebas UNITARIAS (JVM) del GroupManager: distribución de claves de
 * grupo por ECDH, cifrado de mensajes, límites y casos adversariales.
 *
 * Cubre criptografía de grupo en JVM; NO cubre el transporte BLE real
 * (eso requiere dispositivos físicos — ver docs/AUDITORIA-2026-11.md).
 */
class GroupManagerTest {

    private fun x25519Pair(seed: Long): Pair<ByteArray, ByteArray> {
        val bytes = ByteArray(32)
        var s = seed
        for (i in bytes.indices) {
            s = s * 6364136223846793005L + 1442695040888963407L
            bytes[i] = (s ushr 32).toByte()
        }
        val priv = X25519PrivateKeyParameters(java.security.MessageDigest.getInstance("SHA-256").digest(bytes), 0)
        return priv.encoded to priv.generatePublicKey().encoded
    }

    // ══════════════════════════════════════════════════════════════════
    //  Creación y distribución de claves
    // ══════════════════════════════════════════════════════════════════

    @Test
    fun `el miembro recupera la misma clave que generó el admin`() {
        val admin = GroupManager()
        val (adminPriv, adminPub) = x25519Pair(1)
        val (bobPriv, bobPub) = x25519Pair(2)
        val (carolPriv, carolPub) = x25519Pair(3)

        val (group, wraps) = admin.createGroup(
            "g1", "equipo", "admin", adminPriv, adminPub,
            mapOf("bob" to bobPub, "carol" to carolPub)
        )!!
        assertEquals(2, wraps.size)

        val bob = GroupManager()
        assertTrue(bob.acceptKeyWrap("g1", wraps["bob"]!!, adminPub, "admin", bobPriv))
        val carol = GroupManager()
        assertTrue(carol.acceptKeyWrap("g1", wraps["carol"]!!, adminPub, "admin", carolPriv))

        assertEquals(
            admin.exportGroupKey("g1")!!.toList(),
            bob.exportGroupKey("g1")!!.toList()
        )
        assertEquals(
            admin.exportGroupKey("g1")!!.toList(),
            carol.exportGroupKey("g1")!!.toList()
        )
    }

    @Test
    fun `un sobre de clave no vale para otro miembro ni otro grupo`() {
        val admin = GroupManager()
        val (adminPriv, adminPub) = x25519Pair(1)
        val (bobPriv, bobPub) = x25519Pair(2)
        val (malloryPriv, malloryPub) = x25519Pair(99)

        val (group, wraps) = admin.createGroup("g1", "equipo", "admin", adminPriv, adminPub, mapOf("bob" to bobPub))!!

        val mallory = GroupManager()
        assertFalse(mallory.acceptKeyWrap("g1", wraps["bob"]!!, bobPub, "admin", malloryPriv))
        assertNull(mallory.exportGroupKey("g1"))

        // Grupo distinto con mismo material: el AAD binda el groupId
        assertFalse(mallory.acceptKeyWrap("g2", wraps["bob"]!!, adminPub, "admin", bobPriv))
    }

    @Test
    fun `el sobre con clave de admin falsificada no descifra`() {
        val admin = GroupManager()
        val (adminPriv, adminPub) = x25519Pair(1)
        val (bobPriv, bobPub) = x25519Pair(2)
        val (evilPriv, evilPub) = x25519Pair(66)

        val (group, wraps) = admin.createGroup("g1", "equipo", "admin", adminPriv, adminPub, mapOf("bob" to bobPub))!!

        // Un MITM sustituye la clave pública del admin por la suya:
        // el ECDH del receptor da otra KEK y el GCM falla
        val bob = GroupManager()
        assertFalse(bob.acceptKeyWrap("g1", wraps["bob"]!!, evilPub, "admin", bobPriv))
        assertNull(bob.exportGroupKey("g1"))
    }

    // ══════════════════════════════════════════════════════════════════
    //  Mensajes de grupo
    // ══════════════════════════════════════════════════════════════════

    @Test
    fun `mensaje cifrado por un miembro se descifra en otro`() {
        val admin = GroupManager()
        val (adminPriv, adminPub) = x25519Pair(1)
        val (bobPriv, bobPub) = x25519Pair(2)
        val (carolPriv, carolPub) = x25519Pair(3)

        val (group, wraps) = admin.createGroup("g1", "equipo", "admin", adminPriv, adminPub, mapOf("bob" to bobPub, "carol" to carolPub))!!
        val bob = GroupManager()
        bob.acceptKeyWrap("g1", wraps["bob"]!!, adminPub, "admin", bobPriv)
        val carol = GroupManager()
        carol.acceptKeyWrap("g1", wraps["carol"]!!, adminPub, "admin", carolPriv)

        val ts = 1_700_000_000_000L
        val payload = bob.encryptMessage("g1", "hola grupo", "bob", ts)!!
        val out = carol.decryptMessage(payload, "bob")!!
        assertEquals("g1", out.groupId)
        assertEquals("bob", out.senderNodeId)
        assertEquals("hola grupo", out.text)
        assertEquals(ts, out.timestamp)
    }

    @Test
    fun `la autoría y el grupo no se pueden reescribir`() {
        val admin = GroupManager()
        val (adminPriv, adminPub) = x25519Pair(1)
        val (bobPriv, bobPub) = x25519Pair(2)
        val (carolPriv, carolPub) = x25519Pair(3)
        val (group, wraps) = admin.createGroup("g1", "equipo", "admin", adminPriv, adminPub, mapOf("bob" to bobPub, "carol" to carolPub))!!

        val bob = GroupManager()
        bob.acceptKeyWrap("g1", wraps["bob"]!!, adminPub, "admin", bobPriv)
        val carol = GroupManager()
        carol.acceptKeyWrap("g1", wraps["carol"]!!, adminPub, "admin", carolPriv)

        val payload = bob.encryptMessage("g1", "hola", "bob", 123L)!!

        // Carol intenta atribuirse el mensaje de Bob: AAD distinto → fallo
        assertNull(carol.decryptMessage(payload, "carol"))
        // Otro grupo (mutando el groupId del payload) → fallo
        val otro = payload.copyOf()
        otro[1] = 'x'.code.toByte()
        assertNull(carol.decryptMessage(otro, "bob"))
    }

    @Test
    fun `un nodo sin el grupo no descifra nada`() {
        val admin = GroupManager()
        val (adminPriv, adminPub) = x25519Pair(1)
        val (bobPriv, bobPub) = x25519Pair(2)
        val (group, wraps) = admin.createGroup("g1", "equipo", "admin", adminPriv, adminPub, mapOf("bob" to bobPub))!!
        val bob = GroupManager()
        bob.acceptKeyWrap("g1", wraps["bob"]!!, adminPub, "admin", bobPriv)

        val payload = bob.encryptMessage("g1", "secreto", "bob")!!
        val extraño = GroupManager()
        assertNull(extraño.decryptMessage(payload, "bob"))
    }

    // ══════════════════════════════════════════════════════════════════
    //  Rotación y límites
    // ══════════════════════════════════════════════════════════════════

    @Test
    fun `rotar la clave invalida la anterior`() {
        val admin = GroupManager()
        val (adminPriv, adminPub) = x25519Pair(1)
        val (bobPriv, bobPub) = x25519Pair(2)
        val (carolPriv, carolPub) = x25519Pair(3)
        val (group, wraps) = admin.createGroup("g1", "equipo", "admin", adminPriv, adminPub, mapOf("bob" to bobPub, "carol" to carolPub))!!

        val bob = GroupManager()
        bob.acceptKeyWrap("g1", wraps["bob"]!!, adminPub, "admin", bobPriv)

        val oldKey = admin.exportGroupKey("g1")!!
        val newWraps = admin.rotateKey("g1", adminPriv, mapOf("bob" to bobPub, "carol" to carolPub))!!
        assertFalse(oldKey.toList() == admin.exportGroupKey("g1")!!.toList())

        bob.acceptKeyWrap("g1", newWraps["bob"]!!, adminPub, "admin", bobPriv)
        assertEquals(admin.exportGroupKey("g1")!!.toList(), bob.exportGroupKey("g1")!!.toList())

        // El mensaje cifrado con la clave antigua ya no se descifra
        val payload = bob.encryptMessage("g1", "post", "bob")!!
        assertNotNull(bob.decryptMessage(payload, "bob"))
        val carol = GroupManager()
        carol.acceptKeyWrap("g1", wraps["carol"]!!, adminPub, "admin", carolPriv)
        assertNull(carol.decryptMessage(payload, "bob"))
    }

    @Test
    fun `no se puede suplantar al admin con una rotacion`() {
        val admin = GroupManager()
        val (adminPriv, adminPub) = x25519Pair(1)
        val (bobPriv, bobPub) = x25519Pair(2)
        val (malloryPriv, malloryPub) = x25519Pair(9)
        val (group, wraps) = admin.createGroup("g1", "equipo", "admin", adminPriv, adminPub, mapOf("bob" to bobPub))!!
        val bob = GroupManager()
        bob.acceptKeyWrap("g1", wraps["bob"]!!, adminPub, "admin", bobPriv)

        // Mallory genera su propio sobre con su clave para el mismo grupo
        val forgedKey = ByteArray(32) { 7 }
        val fakeWrap = com.zilch.crypto.group.GroupCrypto.wrapGroupKeyFor(forgedKey, "g1", malloryPriv, bobPub)!!
        assertFalse(bob.acceptKeyWrap("g1", fakeWrap, malloryPub, "mallory", bobPriv))
    }

    @Test
    fun `un firmante legitimo no puede inyectar la clave de grupo de un grupo ajeno`() {
        val admin = GroupManager()
        val (adminPriv, adminPub) = x25519Pair(1)
        val (bobPriv, bobPub) = x25519Pair(2)
        val (malloryPriv, malloryPub) = x25519Pair(9)
        admin.createGroup("g1", "equipo", "admin", adminPriv, adminPub, mapOf("bob" to bobPub))!!
        val bob = GroupManager()
        bob.acceptKeyWrap("g1", admin.createGroup("g1", "equipo", "admin", adminPriv, adminPub, mapOf("bob" to bobPub))!!.second["bob"]!!, adminPub, "admin", bobPriv)

        // Mallory es un contacto verificado (firma Ed25519 válida) que
        // suplanta el nodeId del admin y aporta su PROPIA clave X25519:
        // sin comparación contra el ancla almacenada, sustituiría la clave
        val forgedKey = ByteArray(32) { 9 }
        val fakeWrap = com.zilch.crypto.group.GroupCrypto.wrapGroupKeyFor(forgedKey, "g1", malloryPriv, bobPub)!!
        assertFalse(bob.acceptKeyWrap("g1", fakeWrap, malloryPub, "admin", bobPriv))
    }

    @Test
    fun `grupo restaurado sin ancla X25519 fija el ancla con el primer wrap verificado`() {
        val admin = GroupManager()
        val (adminPriv, adminPub) = x25519Pair(1)
        val (bobPriv, bobPub) = x25519Pair(2)
        val (malloryPriv, malloryPub) = x25519Pair(9)
        val wraps = admin.createGroup("g1", "equipo", "admin", adminPriv, adminPub, mapOf("bob" to bobPub))!!.second

        val restored = GroupManager()
        restored.importGroupKey("g1", "equipo", "admin", admin.exportGroupKey("g1")!!)

        val rotated = admin.rotateKey("g1", adminPriv, mapOf("bob" to bobPub))!!
        assertTrue(restored.acceptKeyWrap("g1", rotated["bob"]!!, adminPub, "admin", bobPriv))

        // A partir del ancla fijada, un wrap con otra clave X25519 se rechaza
        val forgedKey = ByteArray(32) { 3 }
        val fakeWrap = com.zilch.crypto.group.GroupCrypto.wrapGroupKeyFor(forgedKey, "g1", malloryPriv, bobPub)!!
        assertFalse(restored.acceptKeyWrap("g1", fakeWrap, malloryPub, "admin", bobPriv))
    }

    @Test
    fun `createGroup rechaza una clave publica de admin malformada`() {
        val admin = GroupManager()
        val (adminPriv, _) = x25519Pair(1)
        val (bobPriv, bobPub) = x25519Pair(2)
        assertNull(admin.createGroup("g1", "a", "admin", adminPriv, ByteArray(0), mapOf("bob" to bobPub)))
        assertNull(admin.createGroup("g1", "a", "admin", adminPriv, ByteArray(31), mapOf("bob" to bobPub)))
    }

    @Test
    fun `límites de grupos y miembros`() {
        val admin = GroupManager(maxGroups = 2, maxMembers = 3)
        val (adminPriv, adminPub) = x25519Pair(1)
        val pubs = (1..4).associate { i ->
            val (priv, pub) = x25519Pair(i.toLong() + 100)
            "n$i" to pub
        }

        assertNotNull(admin.createGroup("g1", "a", "admin", adminPriv, adminPub, pubs.keys.take(3).associate { it to pubs[it]!! }))
        assertNotNull(admin.createGroup("g2", "b", "admin", adminPriv, adminPub, mapOf("n1" to pubs["n1"]!!)))
        assertNull(admin.createGroup("g3", "c", "admin", adminPriv, adminPub, mapOf("n1" to pubs["n1"]!!)))

        assertNull(admin.createGroup("g0", "demasiados", "admin", adminPriv, adminPub, pubs))
    }

    @Test
    fun `destroyAll pone las claves a cero`() {
        val admin = GroupManager()
        val (adminPriv, adminPub) = x25519Pair(1)
        val (bobPriv, bobPub) = x25519Pair(2)
        admin.createGroup("g1", "a", "admin", adminPriv, adminPub, mapOf("bob" to bobPub))
        admin.destroyAll()
        assertNull(admin.exportGroupKey("g1"))
        assertTrue(admin.groupIds.isEmpty())
    }
}
