package com.zilch.blemesh.encryption

/**
 * KeyOrdering — Orden canónico de las partes de una sesión E2E.
 *
 * Dos nodos que derivan una clave compartida deben producir el MISMO
 * material en ambos extremos. Como Ed25519 no permite DH directo,
 * el orden de las claves públicas se canoniza lexicográficamente
 * (sin signo) para que "pubA+pubB" y "pubB+pubA" colapsen al mismo orden.
 */
internal object KeyOrdering {

    /** Comparación lexicográfica sin signo de dos arrays de bytes */
    fun compareBytes(a: ByteArray, b: ByteArray): Int {
        val minSize = minOf(a.size, b.size)
        for (i in 0 until minSize) {
            val cmp = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (cmp != 0) return cmp
        }
        return a.size - b.size
    }

    /** Devuelve las partes ordenadas por clave pública */
    fun canonicalOrder(
        pubA: ByteArray, pubB: ByteArray,
        idA: String, idB: String
    ): OrderedParties {
        return if (compareBytes(pubA, pubB) <= 0) OrderedParties(pubA, pubB, idA, idB)
        else OrderedParties(pubB, pubA, idB, idA)
    }

    /** Par ordenado de claves públicas e ids */
    data class OrderedParties(
        val firstPub: ByteArray,
        val secondPub: ByteArray,
        val firstId: String,
        val secondId: String
    )
}
