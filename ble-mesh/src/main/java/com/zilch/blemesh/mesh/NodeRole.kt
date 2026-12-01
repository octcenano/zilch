package com.zilch.blemesh.mesh

/**
 * NodeRole — Rol adaptativo de un nodo en la red mesh.
 *
 * ══════════════════════════════════════════════════════════════════════
 *  DECISIÓN DE DISEÑO: ROLES DINÁMICOS
 * ══════════════════════════════════════════════════════════════════════
 *
 * Cada dispositivo Zilch puede cambiar de rol según sus capacidades,
 * batería y preferencias del usuario. El rol condiciona:
 *
 *  - ¿Retransmite mensajes de terceros? ([relaysOthers])
 *  - ¿Conserva mensajes cifrados para destinatarios ausentes? ([storesForOffline])
 *  - ¿Con qué frecuencia descubre peers? ([discoveryIntervalMultiplier])
 *
 * Ningún rol requiere claves privadas ajenas: un nodo de almacenamiento
 * solo guarda payloads cifrados que no puede leer (E2E).
 */
enum class NodeRole(
    /** Este nodo retransmite mensajes de otros dispositivos */
    val relaysOthers: Boolean,

    /** Este nodo almacena mensajes cifrados para destinatarios temporalmente offline */
    val storesForOffline: Boolean,

    /** Multiplicador del intervalo de descubrimiento (ahorro de batería) */
    val discoveryIntervalMultiplier: Int
) {
    /** Envía y recibe; retransmite por defecto para sostener la malla */
    NORMAL(relaysOthers = true, storesForOffline = false, discoveryIntervalMultiplier = 1),

    /** Optimizado para retransmitir y almacenar (enchufado, buena batería) */
    RELAY(relaysOthers = true, storesForOffline = true, discoveryIntervalMultiplier = 1),

    /** Bajo consumo: no retransmite, descubre con poca frecuencia */
    LOW_POWER(relaysOthers = false, storesForOffline = false, discoveryIntervalMultiplier = 4),

    /** Conserva mensajes cifrados de terceros además de retransmitir */
    STORAGE(relaysOthers = true, storesForOffline = true, discoveryIntervalMultiplier = 2),

    /** Conecta distintos transportes físicos (p. ej. BLE ↔ ultrasónico) */
    BRIDGE(relaysOthers = true, storesForOffline = true, discoveryIntervalMultiplier = 1)
}
