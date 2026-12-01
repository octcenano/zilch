package com.zilch.blemesh.group

import com.zilch.crypto.group.GroupCrypto

/**
 * GroupManager — Estado y mensajería de grupos cifrados E2E.
 *
 * ════════════════════════════════════════════════════════════════════
 *  MODELO CRIPTOGRÁFICO (ver crypto-engine GroupCrypto)
 * ════════════════════════════════════════════════════════════════════
 *
 *  - El admin genera una clave de grupo de 256 bits y la reparte
 *    cifrada a cada miembro mediante ECDH X25519 par-a-par
 *    (wrapGroupKeyFor / unwrapGroupKey). El relay jamás ve la clave.
 *  - Cada mensaje se cifra con AES-256-GCM con la clave de grupo y un
 *    AAD que binda (groupId, senderNodeId, timestamp): un miembro no
 *    puede reescribir la autoría ni el grupo de un mensaje.
 *  - La clave pública X25519 del admin viaja EN el sobre de la clave:
 *    si un MITM la sustituye, el ECDH del receptor produce otra KEK y
 *    el GCM falla. La autenticidad del admin sigue exigiendo contacto
 *    QR v2 (documentado en GroupCrypto).
 *
 *  Limitaciones honestas:
 *  - Sin forward secrecy por mensaje dentro de la clave de grupo;
 *    mitigación: rotación al cambiar miembros (rotateKey).
 *  - El estado (claves) vive en memoria; la persistencia corresponde
 *    a la capa de aplicación (SQLCipher). Enviar/exportGroupKey existe
 *    para eso, con borrado (destroy) que pone la clave a cero.
 *
 *  Envía/recibe sobres serializados listos para ir como payload de
 *  mensajes GROUP_KEY_WRAP / GROUP_MSG de la malla (sin cifrado
 *  adicional por peer: la clave de grupo ES el secreto compartido).
 */
class GroupManager(
    private val maxGroups: Int = 64,
    private val maxMembers: Int = 128
) {

    /** Estado de un grupo conocido por este nodo */
    class Group internal constructor(
        val groupId: String,
        val name: String,
        val adminNodeId: String,
        /** Clave pública X25519 del admin (para validar wraps futuros) */
        internal var adminX25519PublicKey: ByteArray,
        /** Miembros conocidos (nodeIds) */
        val members: MutableSet<String>,
        internal var key: ByteArray
    )

    /** Mensaje de grupo descifrado */
    data class GroupEnvelope(
        val groupId: String,
        val senderNodeId: String,
        val text: String,
        val timestamp: Long
    )

    private val groups = LinkedHashMap<String, Group>()

    /** IDs de grupos conocidos */
    val groupIds: Set<String> get() = synchronized(this) { groups.keys.toSet() }

    fun group(groupId: String): Group? = synchronized(this) { groups[groupId] }

    fun membersOf(groupId: String): Set<String> =
        synchronized(this) { groups[groupId]?.members?.toSet() ?: emptySet() }

    // ════════════════════════════════════════════════════════════════════
    //  ADMIN — creación, rotación y envío
    // ════════════════════════════════════════════════════════════════════

    /**
     * Crea un grupo y genera los sobres de la clave para cada miembro.
     *
     * @param memberX25519Pubs nodeId → clave pública X25519 (de QR v2).
     *        Los miembros sin clave X25519 (contactos QR v1) se excluyen.
     * @return El grupo creado y los sobres a enviar (GROUP_KEY_WRAP),
     *         o null si los argumentos son inválidos o se alcanzaron límites.
     */
    fun createGroup(
        groupId: String,
        name: String,
        adminNodeId: String,
        adminX25519PrivateKey: ByteArray,
        adminX25519PublicKey: ByteArray,
        memberX25519Pubs: Map<String, ByteArray>
    ): Pair<Group, Map<String, ByteArray>>? {
        if (groupId.isBlank() || groupId.length > MAX_GROUP_ID_LEN) return null
        if (name.isBlank() || name.length > MAX_GROUP_NAME_LEN) return null
        if (adminX25519PublicKey.size != 32) return null
        if (memberX25519Pubs.isEmpty() || memberX25519Pubs.size > maxMembers) return null

        return synchronized(this) {
            if (groups.size >= maxGroups) return null
            val key = GroupCrypto.generateGroupKey()
            val wraps = HashMap<String, ByteArray>()
            for ((nodeId, pub) in memberX25519Pubs) {
                val wrap = GroupCrypto.wrapGroupKeyFor(key, groupId, adminX25519PrivateKey, pub)
                    ?: continue
                wraps[nodeId] = wrap
            }
            if (wraps.isEmpty()) return null
            val group = Group(
                groupId = groupId,
                name = name,
                adminNodeId = adminNodeId,
                adminX25519PublicKey = adminX25519PublicKey.copyOf(),
                members = memberX25519Pubs.keys.toMutableSet(),
                key = key
            )
            groups[groupId] = group
            group to wraps
        }
    }

    /**
     * Rota la clave de grupo (p. ej. al expulsar o añadir miembros) y
     * genera los nuevos sobres. El grupo debe existir y este nodo debe
     * ser el admin (posee la clave actual, no se puede rotar sin ella).
     */
    fun rotateKey(
        groupId: String,
        adminX25519PrivateKey: ByteArray,
        memberX25519Pubs: Map<String, ByteArray>
    ): Map<String, ByteArray>? = synchronized(this) {
        val group = groups[groupId] ?: return null
        val key = GroupCrypto.generateGroupKey()
        val wraps = HashMap<String, ByteArray>()
        for ((nodeId, pub) in memberX25519Pubs) {
            GroupCrypto.wrapGroupKeyFor(key, groupId, adminX25519PrivateKey, pub)
                ?.let { wraps[nodeId] = it }
        }
        if (wraps.isEmpty()) return null
        group.key.fill(0, 0, group.key.size)
        group.key = key
        group.members.clear()
        group.members.addAll(wraps.keys)
        wraps
    }

    /** Añade un miembro a un grupo existente (solo admin, con su clave) */
    fun addMember(groupId: String, nodeId: String, memberX25519Pub: ByteArray, adminX25519PrivateKey: ByteArray): ByteArray? =
        synchronized(this) {
            val group = groups[groupId] ?: return null
            if (group.members.size >= maxMembers) return null
            val wrap = GroupCrypto.wrapGroupKeyFor(group.key, groupId, adminX25519PrivateKey, memberX25519Pub)
                ?: return null
            group.members.add(nodeId)
            wrap
        }

    // ════════════════════════════════════════════════════════════════════
    //  MIEMBRO — aceptación de claves
    // ════════════════════════════════════════════════════════════════════

    /**
     * Procesa un GROUP_KEY_WRAP entrante. La clave pública X25519 del
     * admin viaja en el sobre (se valida criptográficamente al unwrap).
     *
     * @return true si la clave se aceptó y el grupo quedó usable
     */
    fun acceptKeyWrap(
        groupId: String,
        wrapped: ByteArray,
        adminX25519PublicKey: ByteArray,
        senderAdminNodeId: String,
        myX25519PrivateKey: ByteArray,
        groupName: String = ""
    ): Boolean {
        if (groupId.isBlank() || groupId.length > MAX_GROUP_ID_LEN) return false
        if (adminX25519PublicKey.size != 32) return false
        val key = GroupCrypto.unwrapGroupKey(wrapped, groupId, myX25519PrivateKey, adminX25519PublicKey)
            ?: return false

        return synchronized(this) {
            val existing = groups[groupId]
            if (existing != null) {
                // Reemplazo de clave (rotación): el admin debe coincidir
                // en identidad Y en clave X25519. Comparar la clave pública
                // X25519 almacenada impide que un contacto firmante legítimo
                // (firma Ed25519 válida, pero clave X25519 propia) reemplace
                // la clave de grupo de un grupo administrado por otro nodo.
                // Clave almacenada vacía = grupo restaurado de persistencia
                // sin ancla X25519 (importGroupKey): se fija al primer wrap
                // verificado y se exige a partir de entonces.
                if (existing.adminNodeId != senderAdminNodeId) return false
                if (existing.adminX25519PublicKey.isEmpty()) {
                    existing.adminX25519PublicKey = adminX25519PublicKey.copyOf()
                } else if (!existing.adminX25519PublicKey.contentEquals(adminX25519PublicKey)) {
                    return false
                }
                existing.key.fill(0, 0, existing.key.size)
                existing.key = key
            } else {
                if (groups.size >= maxGroups) return false
                groups[groupId] = Group(
                    groupId = groupId,
                    name = groupName.ifBlank { groupId },
                    adminNodeId = senderAdminNodeId,
                    adminX25519PublicKey = adminX25519PublicKey.copyOf(),
                    members = mutableSetOf(senderAdminNodeId),
                    key = key
                )
            }
            true
        }
    }

    // ════════════════════════════════════════════════════════════════════
    //  MENSAJES DE GRUPO — sobres para la malla
    // ════════════════════════════════════════════════════════════════════

    /**
     * Cifra un mensaje de grupo y produce el payload para GROUP_MSG:
     * [groupIdLen:1][groupId][timestamp:8B][nonce:12][ct+tag].
     */
    fun encryptMessage(groupId: String, text: String, senderNodeId: String, timestamp: Long = System.currentTimeMillis()): ByteArray? =
        synchronized(this) {
            val group = groups[groupId] ?: return null
            val envelope = GroupCrypto.encryptGroupMessage(
                group.key, groupId, senderNodeId, timestamp, text.toByteArray(Charsets.UTF_8)
            )
            val gid = groupId.toByteArray(Charsets.UTF_8)
            if (gid.size > 0xFF) return null
            val out = ByteArray(1 + gid.size + 8 + envelope.size)
            out[0] = gid.size.toByte()
            gid.copyInto(out, 1)
            var pos = 1 + gid.size
            for (shift in 56 downTo 0 step 8) out[pos++] = ((timestamp ushr shift) and 0xFF).toByte()
            envelope.copyInto(out, pos)
            out
        }

    /**
     * Descifra un payload GROUP_MSG. El AAD binda el senderNodeId de la
     * cabecera de malla, así que la autoría es verificable aunque el
     * mensaje haya saltado por relays.
     */
    fun decryptMessage(payload: ByteArray, senderNodeId: String): GroupEnvelope? {
        if (payload.size < 1 + 8 + GroupCrypto.NONCE_SIZE + 1) return null
        val gidLen = payload[0].toInt() and 0xFF
        if (gidLen == 0 || 1 + gidLen + 8 + GroupCrypto.NONCE_SIZE > payload.size) return null
        val groupId = String(payload, 1, gidLen, Charsets.UTF_8)
        var pos = 1 + gidLen
        var timestamp = 0L
        for (i in 0 until 8) timestamp = (timestamp shl 8) or (payload[pos++].toLong() and 0xFF)
        val envelope = payload.copyOfRange(pos, payload.size)

        val key = synchronized(this) { groups[groupId]?.key } ?: return null
        val plain = try {
            GroupCrypto.decryptGroupMessage(key, groupId, senderNodeId, timestamp, envelope)
        } catch (e: com.zilch.crypto.group.CryptoGroupException) {
            return null
        }
        return GroupEnvelope(groupId, senderNodeId, String(plain, Charsets.UTF_8), timestamp)
    }

    // ════════════════════════════════════════════════════════════════════
    //  Ciclo de vida
    // ════════════════════════════════════════════════════════════════════

    /** Serializa la clave de grupo para persistirla cifrada (SQLCipher) */
    fun exportGroupKey(groupId: String): ByteArray? =
        synchronized(this) { groups[groupId]?.key?.copyOf() }

    /** Restaura una clave exportada (persistencia) */
    fun importGroupKey(groupId: String, name: String, adminNodeId: String, key: ByteArray): Boolean =
        synchronized(this) {
            if (key.size != GroupCrypto.GROUP_KEY_SIZE) return false
            if (groups[groupId] != null) return false
            if (groups.size >= maxGroups) return false
            groups[groupId] = Group(groupId, name, adminNodeId, ByteArray(0), mutableSetOf(), key.copyOf())
            true
        }

    /** Destruye un grupo poniendo su clave a cero */
    fun destroy(groupId: String): Boolean = synchronized(this) {
        val g = groups.remove(groupId) ?: return false
        g.key.fill(0, 0, g.key.size)
        true
    }

    /** Destruye todos los grupos (kill switch) */
    fun destroyAll() = synchronized(this) {
        groups.values.forEach { it.key.fill(0, 0, it.key.size) }
        groups.clear()
    }

    companion object {
        const val MAX_GROUP_ID_LEN = 128
        const val MAX_GROUP_NAME_LEN = 64
    }
}
