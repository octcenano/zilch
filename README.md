# ZILCH

> Comunicación cifrada offline. Sin servidores, sin vigilancia, sin rastro.

[![Build APK](https://github.com/octcenano/zilch/actions/workflows/build-apk.yml/badge.svg)](https://github.com/octcenano/zilch/actions/workflows/build-apk.yml)
![License](https://img.shields.io/badge/license-MIT-green)
![API](https://img.shields.io/badge/API-26%2B-blue)
![FOSS](https://img.shields.io/badge/FOSS-100%25-brightgreen)

---

## POR QUÉ EXISTE ZILCH

En un mundo donde cada mensaje pasa por servidores de empresas que lo analizan, Zilch demuestra que la comunicación directa entre personas es posible sin intermediarios.

No es otra app de mensajería. Es una herramienta de supervivencia digital.

## CÓMO FUNCIONA

### Arquitectura

```
┌─────────────────────────────────────────────────┐
│                  Zilch                          │
├────────────┬──────────────┬─────────────────────┤
│ crypto-    │ ble-mesh     │ anonsurf-engine     │
│ engine     │              │                     │
│            │ BLE Mesh     │ Tor/SOCKS5          │
│ Ed25519    │ GATT Server  │ Kill Switch         │
│ SQLCipher  │ Voice Call   │ IP Verification     │
│ QR Codes   │ Store&Forward│ DNS Leak Protect    │
└────────────┴──────────────┴─────────────────────┘
```

### Flujo de uso

1. Abres la app → se genera tu identidad efímera (Ed25519)
2. Escaneas el QR de tu contacto cercano
3. Comprobáis el fingerprint verbalmente
4. Enviáis mensajes cifrados end-to-end por BLE
5. Los mensajes saltan entre dispositivos cercanos (red mesh)

### Flujo de seguridad

```
Mensaje → Cifrado AES-256-GCM → Dividido en chunks BLE
    → Enviado por GATT → Ensamblado en receptor
    → Descifrado → Almacenado en SQLCipher (memoria)
```

## CARACTERÍSTICAS

### Implementadas

- **Mensajería cifrada P2P** por Bluetooth LE
- **Red mesh autónoma** — sin internet, sin datos móviles, sin WiFi
- **Canal ultrasónico FSK** — datos a 100 bps por altavoz/micrófono a 18–19 kHz (inaudible), sin radio y sin permisos
- **Suite red team** — pruebas adversariales automatizadas (bit-flipping, fuzzing, MITM, replay, cabeceras maliciosas)
- **Pruebas de estrés poblacionales** — pipeline, sesiones y router validados a escala de 9.999.591.500 nodos (workflow nocturno)
- **Identidad efímera** con auto-regeneración (Ed25519)
- **ECDH X25519 (RFC 7748)** — claves de sesión derivadas de un secreto Diffie-Hellman real, no de claves públicas; clave pública X25519 firmada en el QR v2
- **SessionRatchet + firma Ed25519 por mensaje** — ratchet simétrico con borrado de claves usadas, catch-up ante mensajes desordenados y rechazo de replays; firma de origen Ed25519 que sobrevive al enrutamiento multihop (activado en pares QR v2)
- **Red mesh multihop real** — TTL 16, deduplicación atómica, presupuesto anti-tormenta, roles de nodo (relay/bajo consumo/almacenamiento/puente), entrega directa selectiva y ACK de entrega E2E; lógica validada por simulación (capa física BLE pendiente de pruebas en dispositivos reales)
- **Motor universal de transporte** — TransportManager con selección determinista (velocidad/energía/privacidad/tamaño) y PacketProtocol común independiente del medio (CRC32, fragmentación, reensamblado desordenado, reanudación)
- **Transferencia de archivos reanudable** — manifest + SHA-256 verificado al completar, chunks reenviables individualmente, límites anti-abuso
- **Grupos cifrados (GroupCrypto)** — modelo sender-keys: clave de grupo distribuida por ECDH X25519 par-a-par, AES-256-GCM con AAD de contexto, rotación como revocación
- **Llamadas de voz BLE** — AudioRecord → AES-GCM → BLE GATT → AudioTrack
- **Kill Switch forense** — destruye identidad, contactos y base de datos
- **Verificación de identidad** — QR + fingerprint verbal (anti-MITM)
- **Personas de confianza** — contactos verificados con nombres personalizados
- **Bandeja .onion** — correo P2P asíncromo
- **Correo real por Tor** — IMAP/SMTP con TLS obligatorio, credenciales solo en memoria y tráfico por SOCKS5 de Tor
- **Instalación por contagio** — servidor HTTP local para compartir APK offline
- **Store-and-Forward** — mensajes en cola con TTL para nodos offline
- **Proof-of-Work** — anti-DDoS en cabeceras mesh
- **Base de datos cifrada** — SQLCipher, todo en memoria, nada en disco
- **Modo Anonsurf** — Tor/SOCKS5 con DNS leak protection
- **Onboarding** — pantalla de permisos clara y educativa
- **Modo OLED oscuro** — ahorro de batería y privacidad visual
- **Interfaz estilo WhatsApp** — lista de chats, búsqueda, FAB, bottom nav

### En desarrollo / pendientes

- Wireado de TransportManager a la UI y a los medios físicos (Wi-Fi Direct, NFC, USB OTG, LoRa/Meshtastic, Li-Fi óptico)
- Pruebas de mesh multihop en dispositivos Android FÍSICOS (la malla no se considera terminada sin ellas)
- Integración de FileTransferManager y GroupCrypto en la malla y la UI
- Opus en llamadas + pruebas instrumentadas en dispositivo real
- Reloj offline (GPS + consenso P2P)

## MÓDULOS

### crypto-engine
- Identidad Ed25519 efímera con regeneración automática
- Cifrado AES-256-GCM para mensajes
- Almacenamiento cifrado SQLCipher (zero-knowledge en memoria)
- Generación y decodificación de códigos QR con firma
- Gestión de contactos verificados
- Memory sanitization — buffers limpiados con SecureRandom después de usar claves

### ble-mesh
- Servidor y cliente GATT para comunicación BLE
- Mesh router MULTIHOP con TTL, dedup atómico, presupuesto anti-tormenta, roles de nodo, ACK de entrega y lista de bloqueo
- SessionRatchet — ratchet simétrico con forward secrecy hacia el pasado y catch-up (pares QR v2)
- MessageSigner — firma Ed25519 por mensaje (formato de trama v2)
- ECDH X25519 para claves de sesión (QR v2 con campo firmado "xk")
- PacketProtocol — framing común a todos los transportes (CRC32, fragmentación, reanudación)
- TransportManager — selección automática de transporte por velocidad/energía/privacidad
- FileTransferManager — archivos reanudables con verificación SHA-256
- UltrasonicModem — canal FSK 18–19 kHz (experimental, funcional)
- BleVoiceCall — llamadas de voz encriptadas por BLE
- Store-and-Forward — colas de mensajes con TTL y Bloom Filters
- Proof-of-Work — anti-DDoS en paquetes mesh
- Advertising y scanning BLE optimizado para batería

### anonsurf-engine
- Cliente HTTP enrutado exclusivamente por Tor (SOCKS5)
- Kill Switch con health check proactivo del proxy
- Verificación de IP sin exponer la dirección real
- DNS leak protection (resolución vía proxy SOCKS5)
- Bridge support (obfs4, Snowflake) para evadir DPI
- Interceptor de seguridad en cada petición HTTP

### mail-engine
- Cliente IMAP/SMTP en Kotlin puro (coroutines), testeable sin red
- TLS obligatorio: implícito (993/465) o STARTTLS verificado para 587 — nunca texto claro
- Todo el tráfico enrutable por Tor (SOCKS5 127.0.0.1:9050)
- Credenciales como CharArray en memoria, borradas con wipe() — nunca persistidas
- Saneado anti-inyección de cabeceras (Subject/From) y dot-stuffing RFC 5321

### app-ui
- Single Activity con Navigation Compose
- 12 pantallas: Onboarding, Needs, Chats, Chat, Contacts, Trusted Persons, QR Send, QR Scan, Inbox, Settings, Voice Call, Onboarding
- Bottom navigation bar (Chats, Bandeja, Correo, Ajustes)
- FAB con acciones rápidas (escanear QR, mostrar QR)
- Indicador de estado Tor en tiempo real (arranca automáticamente con la app)
- Sección Correo: conectar cuenta IMAP/SMTP, leer y enviar por Tor
- Botón de emergencia de doble toque
- Tema OLED oscuro optimizado
- Búsqueda de chats
- Fingerprint display para verificación

## SEGURIDAD

Estado completo, vulnerabilidades corregidas y pendientes: **[docs/AUDITORIA-2026-11.md](docs/AUDITORIA-2026-11.md)**

### Principios

1. **Zero Knowledge** — Los datos viajan cifrados en memoria, nunca tocan el disco sin cifrar
2. **Confidencialidad ECDH** — Las claves de sesión nacen de un secreto Diffie-Hellman X25519 que nunca viaja por el aire
3. **Forward Secrecy** — Ratchet simétrico por mensaje (`SessionRatchet`) en sesiones QR v2; DH ratchet post-compromiso pendiente (Fase 2 del roadmap)
3. **Defense in Depth** — Kill Switch + interceptor + health check + verificación de IP
4. **Memory Sanitization** — Claves y buffers sensibles se limpian tras uso
5. **Identity Rotation** — Identidades efímeras con auto-regeneración

### Ataques mitigados

- **Man-in-the-Middle** → Verificación por QR + fingerprint verbal
- **DNS Leak** → Resolución DNS vía proxy SOCKS5
- **IP Leak** → Kill Switch + health check proactivo
- **Replay Attack** → Dedup por ChunkKey en el router + TTL; ratchet anti-replay experimental
- **Inyección de cabeceras SMTP/IMAP** → Saneado de Subject y quoting de argumentos
- **Credenciales en disco** → Contraseñas como CharArray en memoria con wipe()
- **Cleartext email** → TLS obligatorio; se aborta si el servidor no ofrece STARTTLS
- **Key Compromise** → Forward secrecy por mensaje vía ratchet simétrico (QR v2); rotación de identidad manual hoy
- **DDoS P2P** → Proof-of-Work en cabeceras mesh
- **RAM Dump** → Memory sanitization con Arrays.fill
- **Forensic Analysis** → Botón de pánico con wipe + corrupt DB + exitProcess
- **Surveillance** → Sin metadatos, sin logs persistentes, sin telemetría

## TECNOLOGÍAS

| Componente | Tecnología | Licencia |
|-----------|-----------|----------|
| Criptografía | BouncyCastle (Ed25519, AES-256) | MIT |
| QR | ZXing | Apache-2.0 |
| Cámara | CameraX | Apache-2.0 |
| Red | OkHttp (SOCKS5 proxy) | Apache-2.0 |
| UI | Jetpack Compose + Material3 | Apache-2.0 |
| Almacenamiento | SQLCipher | BSD |
| BLE | Android BLE API | Apache-2.0 |
| Audio | Android AudioRecord/AudioTrack | Apache-2.0 |

## COMPILACIÓN

### Requisitos

- JDK 17+
- Android SDK 34
- Gradle 8.5

### Comandos

```bash
cd zilch
export ANDROID_HOME=~/Android/Sdk
export JAVA_HOME=/usr
./gradlew assembleDebug --no-daemon
```

APK generado en: `app-ui/build/outputs/apk/debug/app-ui-debug.apk`

### Pruebas

```bash
./gradlew :ble-mesh:testDebugUnitTest :mail-engine:test --no-daemon
```

El proyecto incluye 105 pruebas unitarias (ble-mesh, crypto-engine y mail-engine), entre ellas pruebas de seguridad:
cifrado AES-GCM (alteración, clave errónea, AAD), ratchet y anti-replay, fragmentación
BLE (chunks perdidos/duplicados/desordenados), derivación de clave compartida simétrica,
parseo SMTP/IMAP y anti-inyección de cabeceras en el correo.

### Compilación automática (GitHub Actions)

El repositorio incluye tres workflows:

- **`.github/workflows/build-apk.yml`** — compila la app en cada push (cualquier
  rama), en cada PR y manualmente (workflow_dispatch):

- Genera `app-ui-debug.apk` y `app-ui-release-unsigned.apk`
- Ejecuta lint, pruebas unitarias y de seguridad (en cualquier rama, no solo main)
- Los publica como artifacts descargables en la pestaña **Actions** de cada ejecución

Sin instalar nada, puedes descargar el último APK desde:
`https://github.com/octcenano/zilch/actions/workflows/build-apk.yml`

- **`.github/workflows/stress-test.yml`** — cada noche valida el protocolo a
  escala poblacional (espacio de identidad, rendimiento, sesiones concurrentes,
  router, fragmentación) en modo extendido (`ZILCH_STRESS_FULL=1`).

- **`.github/workflows/red-team.yml`** — en cada push, PR y semanalmente,
  ejecuta la suite adversarial completa: red team BLE, seguridad
  criptográfica de `crypto-engine` y seguridad del cliente de correo.

Para el catálogo completo de canales sin WiFi (avión, Corea del Norte,
anti Chat Control 2.0) véase **[docs/CANALES-SIN-WIFI.md](docs/CANALES-SIN-WIFI.md)**.

### Compilaciones reproducibles

F-Droid compila automáticamente desde el código fuente. Cada build es verificable.

La receta de compilación (`metadata/com.zilch.app.yml`) y la metadata
fastlane (`fastlane/metadata/android/`) ya están preparadas para el alta;
el proceso paso a paso está documentado en **[docs/FDROID.md](docs/FDROID.md)**.

## INSTALACIÓN POR CONTAGIO

Sin internet ni F-Droid, un usuario puede compartir Zilch directamente:

1. Conecta tu dispositivo al hotspot del otro
2. Abre `http://192.168.4.1:8080` en el navegador
3. Descarga el APK
4. Instala directamente

## ESTRUCTURA DE ARCHIVOS

```
zilch/
├── app-ui/                    UI — 30+ archivos Kotlin, Compose
│   ├── src/main/java/com/zilch/ui/
│   │   ├── MainActivity.kt        Single Activity + Navigation
│   │   ├── components/            BottomNavBar, ChatBubble, EmergencyButton,
│   │   │                          FingerprintDisplay, TorStatusIndicator
│   │   ├── navigation/Routes.kt   Todas las rutas de navegación
│   │   ├── screens/
│   │   │   ├── home/              HomeViewModel
│   │   │   ├── chatlist/          Lista de chats (estilo WhatsApp)
│   │   │   ├── chat/              Chat cercano BLE + ChatMessage
│   │   │   ├── contacts/          Contactos + TrustedPerson
│   │   │   ├── inbox/             Bandeja .onion
│   │   │   ├── qr/                QR Send + QR Scan + CameraX
│   │   │   ├── settings/          Ajustes + fingerprint + Tor status
│   │   │   ├── setup/             NeedsScreen (permisos)
│   │   │   ├── onboarding/        Onboarding con pager
│   │   │   └── voice/             VoiceCallScreen
│   │   └── theme/                 Color, Theme, Typography
│   └── build.gradle.kts
├── ble-mesh/                 BLE mesh networking + cifrado + voz
│   ├── src/main/java/com/zilch/blemesh/
│   │   ├── BleMeshEngine.kt       Orquestador BLE principal
│   │   ├── advertising/           BLE advertising
│   │   ├── scanning/              BLE scanning
│   │   ├── gatt/                  GATT Server + Client
│   │   ├── mesh/                  Mesh Router + PeerNode
│   │   ├── encryption/            MeshEncryptor + SessionRatchet
│   │   ├── message/               MeshMessage + MessageChunker
│   │   ├── session/               NearbyChatSession
│   │   ├── voice/                 BleVoiceCall (AudioRecord/Track + AES-GCM)
│   │   ├── storeforward/          Store-and-Forward + Bloom Filters
│   │   ├── pow/                   Proof-of-Work Hashcash
│   │   ├── time/                  Offline Clock
│   │   ├── lora/                  LoRa/Meshtastic abstraction
│   │   ├── config/                BleConfig (UUIDs, constants)
│   │   └── exception/             BleMeshException
│   └── build.gradle.kts
├── crypto-engine/            Criptografía + almacenamiento
│   ├── src/main/java/com/zilch/crypto/
│   │   ├── CryptoEngine.kt        Orquestador criptográfico
│   │   ├── identity/              EphemeralIdentity (Ed25519)
│   │   ├── storage/               EncryptedStorage (SQLCipher)
│   │   ├── qr/                    QrEncoder + QrDecoder
│   │   ├── contact/               Contact + ContactManager
│   │   └── config/                CryptoConfig
│   └── build.gradle.kts
├── anonsurf-engine/         Tor / Kill Switch
│   ├── src/main/java/com/zilch/anonsurf/
│   │   ├── AnonsurfEngine.kt      Orquestador de red
│   │   ├── network/               TorProxyClient (SOCKS5)
│   │   ├── verification/          TorIpVerifier
│   │   ├── killswitch/            NetworkKillSwitch
│   │   ├── exception/             AnonsurfException
│   │   └── config/                TorConfig
│   └── build.gradle.kts
├── metadata/com.zilch.app.yml    F-Droid metadata
├── PHILOSOPHY.md                 Filosofía del proyecto
├── README.md                     Este archivo
├── IMPROVEMENTS.md               Análisis vs otras apps
└── REPORT.md                     Reporte técnico detallado
```

## ESTADÍSTICAS

| Métrica | Valor |
|---------|-------|
| Archivos Kotlin | 59 |
| Módulos | 4 |
| Dependencias externas | 8 (todas FOSS) |
| Dependencias Google | 0 |
| Dependencias de pago | 0 |
| Servidores externos | 0 |
| Min SDK | 26 (Android 8+) |
| Target SDK | 34 |
| Compilación | 0 errores, 0 warnings |

## ROADMAP

### v0.1.0-alpha
- Identidad Ed25519 efímera
- Mensajería BLE cifrada end-to-end
- QR para intercambio de identidades
- Kill Switch de emergencia
- Base de datos SQLCipher
- Onboarding con permisos
- Llamadas de voz BLE

### v0.3.0-alpha
- Canal ultrasónico FSK sin radio
- keyId autenticado en el AAD de GCM
- Parsers endurecidos contra entrada hostil (sin OOM)
- Suite red team y pruebas de estrés poblacionales en CI

### v0.4.0-alpha
- ECDH X25519 real en claves de sesión (corrige derivación solo-pública explotable vía GATT PeerInfo)
- QR protocolo v2 con clave X25519 firmada (campo "xk")
- Auditoría integral documentada ([docs/AUDITORIA-2026-11.md](docs/AUDITORIA-2026-11.md))

### v0.5.0-alpha (actual)
- Red mesh multihop real: roles adaptativos, anti-tormenta, ACK E2E, nodo de almacenamiento
- SessionRatchet (forward secrecy hacia el pasado) + firma Ed25519 por mensaje
- Motor universal de transporte: TransportManager + PacketProtocol común
- FileTransferManager reanudable (SHA-256 verificado)
- GroupCrypto — grupos cifrados sender-keys con revocación por rotación
- Kover 0.8.3: cobertura medida en CI (ble-mesh 53.7% líneas, crypto-engine 21.6%)
- 266 pruebas unitarias/simuladas en verde; pruebas en dispositivos físicos PENDIENTES

### Próximas fases
- Wireado del TransportManager a la malla y la UI (Wi-Fi Direct, NFC, USB OTG, LoRa)
- Integración de FileTransferManager y GroupCrypto en la malla
- Pruebas instrumentadas de mesh multihop en dispositivos físicos
- Opus en llamadas

### v0.2.0-beta
- Store-and-Forward completo con Bloom Filters
- LoRa/Meshtastic integration
- Grupos cifrados
- Compartir archivos cifrados

### v0.3.0
- Reloj offline (GPS + consenso P2P)
- Bridges Tor nativos (obfs4, Snowflake)
- Modo anónimo avanzado

### v1.0.0
- Compilaciones reproducibles verificadas
- Auditoría de seguridad externa
- Publicación en F-Droid

## LICENCIA

MIT License — usa Zilch para lo que necesites.

## CRÉDitos

Construido con código abierto, para la gente, por la gente.
