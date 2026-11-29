package com.zilch.blemesh.transport

/**
 * TransportManager — Selección automática del mejor medio físico.
 *
 * ═══════════════════════════════════════════════════════════════════
 *  DECISIÓN DE DISEÑO: SELECCIÓN DETERMINISTA Y AUDITABLE
 * ═══════════════════════════════════════════════════════════════════
 *
 * Dado un payload y las preferencias del usuario, puntúa cada
 * transporte disponible y elige el mejor. La puntuación es
 * DETERMINISTA (misma entrada → misma salida) para que las decisiones
 * sean explicables y testeables:
 *
 *   score = velocidad(3) + privacidad(1..3) − energía(1..2)
 *           − penalización por fragmentación
 *
 *  - Un transporte no disponible o que no puede llevar el payload
 *    queda descartado (nunca se elige "esperando a que mejore").
 *  - [SelectionOptions.preferLowEnergy] duplica el peso de la batería
 *    (nodos LOW_POWER / batería baja).
 *  - [SelectionOptions.preferPrivacy] EXCLUYE los medios menos
 *    privados disponibles: nada de tráfico por canales expuestos
 *    salvo elección explícita del usuario.
 *  - [SelectionOptions.urgent] premia la velocidad.
 *
 * El manager NO toca el hardware: solo decide. Los adaptadores
 * (Transport) hacen el trabajo real y declaran disponibilidad honesta.
 */
class TransportManager(private val transports: List<Transport>) {

    /** Preferencias que sesgan la selección */
    data class SelectionOptions(
        val preferLowEnergy: Boolean = false,
        val preferPrivacy: Boolean = false,
        val urgent: Boolean = false
    )

    /** Transportes utilizables ahora mismo, ordenados por id */
    fun availableTransports(): List<Transport> =
        transports.filter { it.isAvailable() }.sortedBy { it.id }

    /**
     * Selecciona el mejor transporte para un payload de tamaño dado.
     *
     * @return Transporte elegido, o null si NINGUNO puede llevarlo
     *         (el llamador debe encolar y reintentar: no hay milagros)
     */
    fun selectTransport(payloadSize: Int, options: SelectionOptions = SelectionOptions()): Transport? {
        val candidatos = if (options.preferPrivacy) mostPrivateAvailable() else transports
        return candidatos
            .map { it to score(it, payloadSize, options) }
            .filter { it.second > INELIGIBLE }
            .maxByOrNull { it.second }
            ?.first
    }

    /** Ranking completo (para UI de "estado de conexión") */
    fun ranking(payloadSize: Int, options: SelectionOptions = SelectionOptions()): List<Pair<Transport, Int>> {
        val candidatos = if (options.preferPrivacy) mostPrivateAvailable() else transports
        return candidatos
            .map { it to score(it, payloadSize, options) }
            .filter { it.second > INELIGIBLE }
            .sortedByDescending { it.second }
    }

    /**
     * Puntuación determinista. Devuelve [INELIGIBLE] si el transporte
     * no está disponible o no puede llevar el payload.
     */
    fun score(transport: Transport, payloadSize: Int, options: SelectionOptions): Int {
        if (!transport.isAvailable()) return INELIGIBLE
        val caps = transport.capabilities

        if (payloadSize > maxCarryableBytes(transport)) return INELIGIBLE

        // Velocidad: log2(bps) normalizado (100 bps ≈ 7 → 20 Mbps ≈ 24)
        val speedTerm = (Math.log1p(caps.typicalBitsPerSecond.toDouble()) / Math.log(2.0)).toInt() *
            (if (options.urgent) 4 else 3)

        // Energía: penalización, duplicada si se prefiere ahorrar batería
        val energyTerm = caps.energyCostPerKb * (if (options.preferLowEnergy) 2 else 1)

        // Privacidad: premio, triplicado si se prefiere discreción
        val privacyTerm = caps.privacyLevel * (if (options.preferPrivacy) 3 else 1)

        // Fragmentación: cada trama extra es una oportunidad de pérdida
        val fragments = if (payloadSize <= caps.maxFrameBytes) 1 else
            (payloadSize + caps.maxFrameBytes - 1) / caps.maxFrameBytes
        val fragTerm = fragments

        return speedTerm + privacyTerm - energyTerm - fragTerm
    }

    /**
     * Con `preferPrivacy`, SOLO se consideran los medios del máximo
     * nivel de privacidad disponible: nada de tráfico por canales
     * expuestos salvo elección explícita del usuario.
     */
    private fun mostPrivateAvailable(): List<Transport> {
        val disponibles = transports.filter { it.isAvailable() }
        val maxPrivacidad = disponibles.maxOfOrNull { it.capabilities.privacyLevel } ?: return emptyList()
        return disponibles.filter { it.capabilities.privacyLevel == maxPrivacidad }
    }

    /**
     * Bytes máximos transportables: con fragmentación, el límite práctico
     * viene de PacketProtocol.MAX_FRAGMENTS × trama útil del medio.
     */
    fun maxCarryableBytes(transport: Transport): Int =
        transport.capabilities.maxFrameBytes * PacketProtocol.MAX_FRAGMENTS

    companion object {
        /** Puntuación de un transporte descartado */
        const val INELIGIBLE = Int.MIN_VALUE
    }
}
