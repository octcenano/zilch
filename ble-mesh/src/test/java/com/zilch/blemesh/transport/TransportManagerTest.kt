package com.zilch.blemesh.transport

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TransportManagerTest — Selección determinista de transporte.
 *
 * Usan transportes FALSOS con disponibilidad y capacidades controladas:
 * verifican la LÓGICA de decisión (disponibilidad, tamaño, energía,
 * privacidad, urgencia), no la radio. La disponibilidad real de cada
 * medio en un dispositivo físico es responsabilidad de su adaptador.
 */
class TransportManagerTest {

    private class FakeTransport(
        override val id: String,
        override val capabilities: TransportCapabilities,
        private var available: Boolean = true
    ) : Transport {
        val sent = mutableListOf<ByteArray>()
        override fun isAvailable(): Boolean = available
        override suspend fun send(frame: ByteArray, to: String?): Boolean {
            sent.add(frame)
            return true
        }
        fun setAvailable(value: Boolean) { available = value }
    }

    private fun manager(vararg transports: Transport) = TransportManager(transports.toList())

    // ═════════════════════════════════════════════════════════════════
    //  Disponibilidad y capacidad
    // ═════════════════════════════════════════════════════════════════

    @Test
    fun `un transporte no disponible nunca se elige`() {
        val ble = FakeTransport("ble", TransportProfiles.BLE, available = false)
        val ultra = FakeTransport("ultrasonic", TransportProfiles.ULTRASONIC)

        assertEquals("ultrasonic", manager(ble, ultra).selectTransport(100)?.id)
    }

    @Test
    fun `sin ningun transporte disponible devuelve null para encolar`() {
        val ble = FakeTransport("ble", TransportProfiles.BLE, available = false)
        assertNull(manager(ble).selectTransport(100))
    }

    @Test
    fun `un payload que excede el limite practico del medio lo descarta`() {
        val ble = FakeTransport("ble", TransportProfiles.BLE)
        val wifi = FakeTransport("wifi_lan", TransportProfiles.WIFI_LAN)

        // 8 MB: BLE llegaría con 4096 fragmentos de 512 justo al límite;
        // el manager debe preferir Wi-Fi para cargas grandes
        assertEquals("wifi_lan", manager(ble, wifi).selectTransport(8 * 1024 * 1024)?.id)
    }

    @Test
    fun `la eleccion es determinista`() {
        val ble = FakeTransport("ble", TransportProfiles.BLE)
        val ultra = FakeTransport("ultrasonic", TransportProfiles.ULTRASONIC)
        val mgr = manager(ble, ultra)

        val primera = mgr.selectTransport(300)?.id
        repeat(10) {
            assertEquals(primera, mgr.selectTransport(300)?.id)
        }
    }

    // ═════════════════════════════════════════════════════════════════
    //  Preferencias del usuario
    // ═════════════════════════════════════════════════════════════════

    @Test
    fun `preferir bateria elige el medio de menor coste energetico`() {
        val ble = FakeTransport("ble", TransportProfiles.BLE)
        val ultra = FakeTransport("ultrasonic", TransportProfiles.ULTRASONIC)

        val eleccion = manager(ble, ultra).selectTransport(
            1_500, TransportManager.SelectionOptions(preferLowEnergy = true)
        )?.id
        // BLE (coste 2) bate a ultrasonidos (coste 6) con preferencia de batería
        assertEquals("ble", eleccion)
    }

    @Test
    fun `preferir privacidad descarta medios expuestos`() {
        val lan = FakeTransport("wifi_lan", TransportProfiles.WIFI_LAN)
        val ble = FakeTransport("ble", TransportProfiles.BLE)

        val eleccion = manager(lan, ble).selectTransport(
            1_500, TransportManager.SelectionOptions(preferPrivacy = true)
        )?.id
        assertEquals("ble", eleccion)
    }

    @Test
    fun `mensaje urgente premia la velocidad`() {
        val ble = FakeTransport("ble", TransportProfiles.BLE)
        val wifi = FakeTransport("wifi_lan", TransportProfiles.WIFI_LAN)
        val mgr = manager(ble, wifi)

        // Sin urgencia y con payload pequeño, ambos son válidos; con
        // urgencia, el más rápido gana siempre
        assertEquals(
            "wifi_lan",
            mgr.selectTransport(1_500, TransportManager.SelectionOptions(urgent = true))?.id
        )
    }

    // ═════════════════════════════════════════════════════════════════
    //  Ranking y envío
    // ═════════════════════════════════════════════════════════════════

    @Test
    fun `el ranking expone la decision para la ui`() {
        val ble = FakeTransport("ble", TransportProfiles.BLE)
        val wifi = FakeTransport("wifi_lan", TransportProfiles.WIFI_LAN, available = false)
        val ultra = FakeTransport("ultrasonic", TransportProfiles.ULTRASONIC)

        val ranking = manager(ble, wifi, ultra).ranking(200)
        assertEquals(listOf("ble", "ultrasonic"), ranking.map { it.first.id })
        assertTrue(ranking[0].second > ranking[1].second)
    }

    @Test
    fun `el transporte seleccionado entrega la trama`() = kotlinx.coroutines.test.runTest {
        val ble = FakeTransport("ble", TransportProfiles.BLE)
        val mgr = manager(ble)

        val frame = PacketProtocol.frameSingle("hola".toByteArray())
        val elegido = mgr.selectTransport(frame.size)!!
        elegido.send(frame, "peer-1")

        assertEquals(1, ble.sent.size)
        assertArrayEquals(frame, ble.sent[0])
    }
}
