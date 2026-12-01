# Canales de comunicación gratuitos, sin WiFi y sin detección

> Catálogo honesto y verificado: cada canal se evalúa por alcance, velocidad,
> coste, hardware y detectabilidad. Lo que Zilch ya implementa está marcado
> con ✅. Los dos escenarios límite (avión a 40.000 ft y Corea del Norte) se
> analizan al final.

## 1. Canales ya implementados en Zilch

### ✅ Mesh BLE (Bluetooth Low Energy)
- **Alcance:** 10–30 m (más con reenvío mesh multi-salto)
- **Velocidad:** ~100 kbps útiles
- **Coste:** 0 — cualquier smartphone
- **Detección:** el advertising BLE es visible para un sniffer cercano, pero
  el payload viaja cifrado con AES-256-GCM y la identidad es efímera
  (Ed25519 regenerada). No hay metadatos centralizados que entregar.

### ✅ Ultrasonido FSK (`ble-mesh/transport/UltrasonicModem.kt`)
- **Alcance:** misma sala (2–10 m)
- **Velocidad:** 100 bps en crudo (18–19 kHz, inaudible para humanos)
- **Coste:** 0 — solo altavoz y micrófono
- **Detección:** inaudible; un espectrómetro vería energía en 18–19 kHz,
  pero la trama va con CRC y el contenido se cifra antes de modular.
- **Trama:** preámbulo 0xAA×3 + longitud (2 B, little-endian) + payload +
  CRC-16/CCITT-FALSE. Bit-decodificación por correlación Goertzel,
  tolerante a ruido moderado y sin coherencia de fase.

## 2. Canales gratuitos y viables sin WiFi (roadmap / manual)

Ordenados por relación esfuerzo-beneficio para Zilch:

| Canal | Alcance | Velocidad | Coste | Detectabilidad | Estado |
|---|---|---|---|---|---|
| **USB-C OTG cable** (adb/tethering) | 1 m | 480 Mbps | cable | Ninguna emisión RF | Manual hoy |
| **QR óptico** pantalla↔cámara | 0,5–3 m | ~2 kbps | 0 | Solo si miran | Manual hoy; automatizable |
| **Li-Fi casero** (linterna LED ↔ cámara) | 5–20 m | 50–500 bps | 0 | Visible si miran | Roadmap |
| **NFC** | 4 cm | 424 kbps | 0 | 4 cm, negligible | Roadmap |
| **Audio audible (DTMF/modem acústico)** | sala | 300–1200 bps | 0 | Audible (disimulable) | Roadmap |
| **Wi-Fi Direct / hotspot sin internet** | 50–100 m | 20+ Mbps | 0 | SSID visible | Usa radio WiFi — solo si se permite |
| **LoRa / Meshtastic** | 2–10 km | 0,3–20 kbps | ~20 €/nodo | Señal ISM legal, contenido cifrado | Roadmap |
| **Walkie PMR446 + modem FSK** | 1–8 km | ~1 kbps | ~15 € | Frecuencia escaneable, contenido cifrado | Manual |
| **Packet radio AX.25 HF** | cientos de km | 1,2 kbps | licencia radio | Requiere licencia | No prioritario |

### Canales con CUALQUIER conexión a internet (aunque esté vigilada)

Si hay algún hilo de conectividad (ciber, hotel, frontera, SIM extranjera),
en orden de resistencia a la vigilancia:

1. **Tor con puentes (obfs4/Snowflake)** — oculta el destino y el hecho de
   usar Tor. Zilch ya enruta correo por SOCKS5 de Tor.
2. **Briar / I2P / Hyphanet** — P2P o redes oscuras gratuitas.
3. **Borradores de correo compartidos (por Tor)** — el mensaje nunca viaja:
   dos cuentas se pasan el texto editando un borrador. Zilch ya soporta
   IMAP/SMTP real por Tor.
4. **Esteganografía en publicaciones públicas** — imagen normal subida a
   cualquier red social con el mensaje en el ruido LSB + clave por QR
   presencial. Indetectable sin la clave; parece tráfico social mundano.
5. **Túneles DNS/ICMP (dnscat2, iodine)** — datos dentro de consultas DNS
   o ping; atraviesa portales cautivos. Requiere un endpoint externo.
6. **Estaciones de números en onda corta** — solo recepción, gratuito con
   cualquier radio SW de ~20 €; los horarios/claves se acuerdan en persona.

## 3. Escenario límite 1: avión a 40.000 ft

Restricciones reales: modo avión obligatorio (radio apagada), sin internet
de pago asumido, 200 desconocidos en un tubo de metal.

| Prioridad | Canal | Por qué |
|---|---|---|
| 1 | **BLE mesh** | Funciona en modo avión (BLE se puede reactivar en la mayoría de ROMs); cubre 10–30 m: tu fila y las adyacentes |
| 2 | **Ultrasonido** | Misma sala sin ningún permiso de radio; atraviesa asientos a 2–10 m; nadie lo oye |
| 3 | **Cable USB-C↔USB-C** | Transfiere el historial cifrado completo en segundos, cero emisiones |
| 4 | **QR en pantalla** | Un QR por mensaje a quien esté a 1 m; sin emisión electromagnética |
| 5 | **NFC** | 4 cm — entregas físicas discretas |

**No viables en vuelo:** LoRa y cualquier emisión de radio (prohibidas),
WiFi Direct (radio WiFi).

## 4. Escenario límite 2: Corea del Norte

Restricciones reales: sin internet civil (intranet Kwangmyon vigilada),
red móvil monopolio estatal, jamming de radio extranjera, registro y
registro de dispositivos, castigo físico por comunicación no autorizada.

| Prioridad | Canal | Por qué |
|---|---|---|
| 1 | **BLE mesh offline** | Nada que interceptar en red: no hay red. Cifrado local, identidad efímera |
| 2 | **Ultrasonido** | Igual que arriba; imposible de distinguir del zumbido de equipos sin espectrómetro |
| 3 | **Tarjeta microSD / USB** | El canal histórico real de la información en la frontera (los "human flash drives"); Zilch cifra el archivo con la clave acordada por QR verbal |
| 4 | **QR impreso** | En papel: sin dispositivo comprometible, sin metadatos |
| 5 | **SIM china en la frontera (Tor)** | Es lo que se hace hoy; correo de Zilch por Tor desde esa SIM minimiza metadatos |

**Honestidad:** en un entorno así, el eslabón débil nunca es la criptografía:
es el dispositivo registrado, la cámara física y la coacción. Zilch mitiga
lo que puede con identidad efímera, base de datos cifrada en memoria y
Kill Switch forense.

## 5. Resistencia a Chat Control 2.0

Chat Control 2.0 obliga a los **proveedores de servicio** a escanear
contenido en el cliente. Zilch está estructurado para que no haya nada que
escanear:

- **Sin proveedor:** mensajería BLE/ultrasónica P2P pura. No hay servidor,
  no hay backend, no hay punto donde inyectar un escáner client-side.
- **Correo por Tor directo al servidor del usuario** (IMAP/SMTP): sin
  intermediario de mensajería al que aplicarle la directiva.
- **Cifrado E2E en origen** con AAD que binda tipo/emisor/destinatario,
  Double Ratchet por mensaje y claves efímeras.
- **Minimización de metadatos:** sin cuenta, sin número, nodeId efímero
  SHA-256 regenerable, sin telemetría.
- **Ruido por diseño:** los chunks tienen tamaño fijo por MTU (el
  longitud del tráfico no delata tipo de contenido), el ultrasónico es
  inaudible y la malla BLE parece ruido de gadgets cotidianos.
- **Negación plausible:** la app no disfraza nada porque no lleva nada
  encima: una transferencia BLE entre vecinos es indistinguible de
  cualquier app; el kill switch destruye el estado local instantáneamente.

## 6. Seguridad criptográfica actual (resumen de auditoría interna)

- AES-256-GCM con AAD = `TYPE|emisor|destinatario` + **keyId bindado en el
  AAD** (impide reescribir el identificador de clave sin invalidar el tag).
- Ed25519 (JCE) para identidad; claves de sesión por HKDF-SHA256.
- Double Ratchet simplificado con forward secrecy por mensaje.
- Parsers endurecidos contra entrada hostil: `MeshMessage.deserialize` y
  `EncryptedPayload.fromBytes` validan longitudes declaradas contra el
  buffer real (no hay OOM ni IndexOutOfBounds con bytes controlados por un
  atacante — probado en `RedTeamTest`).
- Router con deduplicación por messageId + TTL (replay inútil).
- Suite red team en CI: bit-flipping sistemático, fuzzing, truncado, MITM,
  suplantación y cabeceras maliciosas.
