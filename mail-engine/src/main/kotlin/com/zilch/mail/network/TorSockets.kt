package com.zilch.mail.network

import com.zilch.mail.MailConfig
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket

/**
 * TorSockets — Fábrica de sockets para salir por Tor (SOCKS5) o directo.
 *
 * ═══════════════════════════════════════════════════════════════════
 *  DECISIÓN DE SEGURIDAD: RUTA DE SALIDA
 * ═══════════════════════════════════════════════════════════════════
 *
 * Cuando [routeThroughTor] es true, todo socket sale por el proxy
 * SOCKS5 local de Tor (proceso embebido de AnonsurfEngine u Orbot),
 * de forma que ni el proveedor de correo ni la red ven la IP real.
 *
 * Con false el socket sale directo (solo recomendado para pruebas).
 */
object TorSockets {

    /**
     * Abre una conexión TCP a [host]:[port].
     *
     * @param routeThroughTor Si es true, enruta por SOCKS5 de Tor
     * @return Socket conectado (sin TLS — envolver fuera si procede)
     * @throws java.io.IOException si falla la conexión
     */
    fun connect(
        host: String,
        port: Int,
        routeThroughTor: Boolean,
        proxyHost: String = MailConfig.TOR_PROXY_HOST,
        proxyPort: Int = MailConfig.TOR_PROXY_PORT
    ): Socket {
        val socket = if (routeThroughTor) {
            Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress(proxyHost, proxyPort)))
        } else {
            Socket()
        }
        socket.soTimeout = MailConfig.SOCKET_READ_TIMEOUT_MS
        socket.tcpNoDelay = true
        socket.connect(InetSocketAddress(host, port), MailConfig.CONNECTION_TIMEOUT_MS)
        return socket
    }
}
