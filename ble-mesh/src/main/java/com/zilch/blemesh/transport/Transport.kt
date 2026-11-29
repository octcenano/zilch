package com.zilch.blemesh.transport

/**
 * Transport — Contrato común para todo medio físico de Zilch.
 *
 * ═══════════════════════════════════════════════════════════════════
 *  DECISIÓN DE ARQUITECTURA: MOTOR UNIVERSAL DE TRANSPORTE
 * ═══════════════════════════════════════════════════════════════════
 *
 * Todos los medios (BLE, Wi-Fi Direct, LAN, ultrasónico, QR, NFC,
 * LoRa, Internet/Tor) comparten:
 *
 *  - Este contrato ([Transport]): capacidad declarada + disponibilidad
 *    real del dispositivo + envío.
 *  - Un protocolo de paquetes común ([PacketProtocol]) independiente
 *    del medio: un mensaje se fragmenta, numera y protege con CRC32
 *    igual por BLE que por ultrasonidos.
 *  - Un selector determinista ([TransportManager]) que elige el medio
 *    según disponibilidad, velocidad, energía, privacidad y tamaño.
 *
 * Las capacidades SON HONESTAS: cada preset de [TransportProfiles]
 * documenta su estado real (implementado, experimental o pendiente de
 * hardware). `isAvailable()` debe consultar las capacidades reales del
 * dispositivo en runtime, nunca devolver true fijo.
 */
interface Transport {

    /** Identificador estable del transporte (p. ej. "ble", "ultrasonic") */
    val id: String

    /** Capacidades declaradas del medio */
    val capabilities: TransportCapabilities

    /**
     * ¿Está este medio utilizable AHORA en este dispositivo?
     * Debe reflejarse el hardware real (Bluetooth activado, permisos,
     * micrófono libre, red disponible...).
     */
    fun isAvailable(): Boolean

    /**
     * Envía una trama ya preparada ([PacketProtocol.frame]).
     *
     * @param to Identificador del destino (null = broadcast del medio)
     * @return true si el medio aceptó la trama (no garantiza entrega
     *         final: esa la confirman los ACK E2E de la malla)
     */
    suspend fun send(frame: ByteArray, to: String? = null): Boolean
}

/**
 * Capacidades declaradas de un medio físico.
 *
 * @param maxFrameBytes      Trama máxima por envío SIN fragmentar
 * @param typicalBitsPerSecond Rendimiento típico realista (no teórico)
 * @param energyCostPerKb    Coste energético relativo 0 (mínimo)..10 (muy alto)
 * @param privacyLevel       Exposición del medio 0 (radio abierta)..3 (local sin emisiones)
 * @param requiresProximity  Requiere que emisor y receptor estén en la misma sala
 */
data class TransportCapabilities(
    val maxFrameBytes: Int,
    val typicalBitsPerSecond: Int,
    val energyCostPerKb: Int,
    val privacyLevel: Int,
    val requiresProximity: Boolean
)

/**
 * Presets de capacidades por medio, con su estado REAL documentado.
 * La disponibilidad la comprueba el adaptador en runtime.
 */
object TransportProfiles {

    /** Bluetooth LE GATT — IMPLEMENTADO (BleMeshEngine) */
    val BLE = TransportCapabilities(
        maxFrameBytes = 512,
        typicalBitsPerSecond = 100_000,
        energyCostPerKb = 2,
        privacyLevel = 3,
        requiresProximity = true
    )

    /** Wi-Fi Direct — PENDIENTE de wiring (sin implementación aún) */
    val WIFI_DIRECT = TransportCapabilities(
        maxFrameBytes = 16_384,
        typicalBitsPerSecond = 10_000_000,
        energyCostPerKb = 5,
        privacyLevel = 2,
        requiresProximity = true
    )

    /** Wi-Fi LAN / hotspot local — PENDIENTE de wiring */
    val WIFI_LAN = TransportCapabilities(
        maxFrameBytes = 16_384,
        typicalBitsPerSecond = 20_000_000,
        energyCostPerKb = 4,
        privacyLevel = 1,
        requiresProximity = false
    )

    /** Ultrasonidos (FSK 18-19 kHz) — EXPERIMENTAL, modem implementado */
    val ULTRASONIC = TransportCapabilities(
        maxFrameBytes = 2_048,
        typicalBitsPerSecond = 100,
        energyCostPerKb = 6,
        privacyLevel = 3,
        requiresProximity = true
    )

    /** QR — EXPERIMENTAL (canal visual unidireccional) */
    val QR = TransportCapabilities(
        maxFrameBytes = 2_000,
        typicalBitsPerSecond = 200,
        energyCostPerKb = 1,
        privacyLevel = 3,
        requiresProximity = true
    )

    /** NFC — PENDIENTE de hardware compatible */
    val NFC = TransportCapabilities(
        maxFrameBytes = 512,
        typicalBitsPerSecond = 424_000,
        energyCostPerKb = 1,
        privacyLevel = 3,
        requiresProximity = true
    )

    /** Internet P2P vía Tor — IMPLEMENTADO como canal de correo (mail-engine) */
    val INTERNET_TOR = TransportCapabilities(
        maxFrameBytes = 16_384,
        typicalBitsPerSecond = 500_000,
        energyCostPerKb = 3,
        privacyLevel = 2,
        requiresProximity = false
    )

    /** LoRa / Meshtastic — PENDIENTE de hardware externo */
    val LORA = TransportCapabilities(
        maxFrameBytes = 222,
        typicalBitsPerSecond = 500,
        energyCostPerKb = 1,
        privacyLevel = 1,
        requiresProximity = false
    )
}
