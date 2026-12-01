# AUDITORÍA INTEGRAL — ZILCH (noviembre 2026)

**Equipo simulado:** arquitectura Android, redes P2P, criptografía aplicada, BLE, Kotlin, seguridad.
**Rama auditada:** `main` y `vibe/offline-ble-apk-82525c` (PR #6).
**Método:** inspección de código, ejecución real de tests y builds en sandbox, análisis de workflows. Nada de lo indicado como «verificado» se basa en simulaciones no etiquetadas.

---

## 1. ESTADO ACTUAL

### 1.1 Repositorio

| Rama | Estado |
|---|---|
| `main` | Base; sin builds de CI propios históricos al inicio de la auditoría. |
| `vibe/offline-ble-apk-82525c` | PR #6 (draft) — concentra todo el trabajo reciente: BLE funcional, criptografía, ultrasonidos, workflows, hardening. CI verde (Build APK ✅, Red team ✅). |
| `autoimprove/2026-08-20-tests` (PR #5) | Abierta, sin fusionar. No tocada. |
| `docs/improvements` (PR #2) | Documentación. Abierta, sin fusionar. |
| `release/v0.1.1` (PR #1) | Abierta, obsoleta. No fusionar sin revisión. |

**Ningún PR se ha fusionado automáticamente.** La fusión de #6 queda a criterio del propietario tras esta auditoría.

### 1.2 Módulos (92 archivos Kotlin)

| Módulo | Rol | Dependencias |
|---|---|---|
| `crypto-engine` | Identidad Ed25519, AES-256-GCM, QR firmado, contactos, SQLCipher | BouncyCastle |
| `ble-mesh` | GATT server/client, router mesh, cifrado de sesión, chunking, ultrasonidos, llamadas | BouncyCastle (copia local, independiente por diseño) |
| `anonsurf-engine` | Tor/SOCKS5, DNS por SOCKS5 | — |
| `mail-engine` | IMAP/SMTP sobre Tor con TLS | JavaMail |
| `app-ui` | Compose UI, ViewModels, onboarding | Todos los anteriores |

**Nota de arquitectura:** `ble-mesh` se compila sin depender de `crypto-engine` (duplicando `X25519Ecdh`). Es deliberado: permite testing independiente y futuro uso fuera de Android, pero implica **duplicación de código criptográfico** que debe vigilarse (ver P-07).

### 1.3 Workflows

| Workflow | Disparador | Qué hace | Estado |
|---|---|---|---|
| `build-apk.yml` | push (todas las ramas) + PR + manual | Tests de los 3 módulos con tests, lint, APK debug + release unsigned, artefactos descargables | ✅ Verde |
| `red-team.yml` | push + PR + semanal | Suite adversarial (ble-mesh, crypto-engine, mail-engine) + resumen en Step Summary | ✅ Verde |
| `stress-test.yml` | Nocturno 03:00 UTC + manual | Modo completo `ZILCH_STRESS_FULL=1` (200k–1M identidades, 500k mensajes) o rápido | ✅ Verde |
| `instrumented-tests.yml` | push a main + PR + manual | Tests instrumentados (`connectedDebugAndroidTest`) en emulador Android API 34: arranque real de la app + SQLCipher real + persistencia entre reinicios + verificación de cifrado en reposo + pánico | ✅ Verde (run 46509026959) |

---

## 2. MATRIZ HONESTA DE FUNCIONALIDADES

| Funcionalidad | Estado real | Evidencia / límite |
|---|---|---|
| Mensajería cifrada BLE P2P | **Implementada** (lógica verificada por tests) | Requiere 2 dispositivos físicos para validación E2E definitiva |
| Red mesh con retransmisión | **Implementada** | Tests unitarios del router; no probada con >2 nodos físicos |
| ECDH X25519 en sesiones | **Implementada (esta auditoría)** | RFC 7748, QR v2, tests en crypto-engine y ble-mesh |
| Cifrado AES-256-GCM autenticado | **Implementada** | AAD vinculante, keyId en AAD, bounds-checks anti-DoS |
| Identidad efímera Ed25519 | **Implementada** | QR firmado, fingerprint verbal |
| Canal ultrasónico FSK | **Implementada (experimental)** | 11 tests de roundtrip; 100 bps; requiere hardware real para validar SNR |
| Llamadas de voz BLE | **Parcial** | Pipeline AudioRecord→GCM→GATT→AudioTrack existe; **no validado E2E con hardware real** (ver §6) |
| Double Ratchet (forward secrecy) | **Experimental, NO conectada** | `SessionKeyRatchet` existe pero no se instancia en el flujo de mensajes. README corregido en esta auditoría |
| Kill switch forense | **Parcial** | Borra identidad/contactos/BD/SRK (AndroidKeyStore); no garantiza borrado físico de flash (ver §8) |
| Persistencia de conversaciones entre reinicios | **Implementada (esta revisión)** | Antes la passphrase se derivaba de la identidad EFÍMERA: la DB quedaba ilegible tras el primer reinicio y `onTerminate` destruía la DB. Ahora SRK estable cifrada con AndroidKeyStore + `close()` limpio. Demostrado con tests instrumentados (reapertura con la misma SRK) |
| Correo por Tor (IMAP/SMTP) | **Implementada (requiere credenciales reales)** | TLS obligatorio, SOCKS5; pruebas con servidores reales pendientes en CI |
| Bandeja .onion | **Experimental** | Requiere servidor onion propio del usuario |
| Instalación por contagio (APK share) | **Implementada** | Servidor HTTP local; requiere WiFi/interfaz local entre dispositivos |
| Store-and-Forward | **Implementada** | Colas con TTL + Bloom filters; entrega diferida verificada por tests |
| Proof-of-Work anti-DDoS | **Implementada** | Tests de dificultad y validación |
| SQLCipher en memoria | **Implementada** | Passphrase derivada de la seed (ver P-09) |
| Anonsurf (Tor) | **Implementada (depende de binario Tor en dispositivo)** | Ver §7 |
| Wi-Fi Direct / NFC / Li-Fi / USB OTG / LoRa | **Pendiente** | Documentado en `docs/CANALES-SIN-WIFI.md`; sin código aún |
| Grupos cifrados | **Pendiente** | — |
| Compartir archivos cifrados | **Pendiente** | El chunking actual está diseñado para mensajes, no para ficheros |
| Mensajes temporales / edición / reacciones | **Pendiente** | — |
| Modo global (Internet/Tor P2P) | **Pendiente** | Sin infraestructura de relays; honesto: no existe hoy |

---

## 3. PROBLEMAS PRIORIZADOS

Formato: **P-XX · gravedad · archivo · causa · consecuencia · solución · prueba**.

### P-01 · CRÍTICO · `ble-mesh/encryption/MeshEncryptor.kt` + `BleMeshEngine.kt`
- **Causa:** las claves de sesión se derivaban solo de claves **públicas** (`HKDF(pubA ‖ pubB)`). Además, la característica GATT `PeerInfo` difunde `nodeId + clave pública Ed25519` en claro a cualquier dispositivo que conecte (`BleMeshEngine.kt:588`, `GattServerManager.start(peerInfoData)`).
- **Consecuencia:** cualquier atacante cercano que lea el GATT puede derivar la misma clave de sesión que los dos legítimos extremos y **descifrar todo el tráfico BLE** sin romper AES. El cifrado era decorativo frente a un adversary-in-the-middle pasivo.
- **Solución aplicada:** ECDH X25519 real (RFC 7748). Cada identidad deriva su clave X25519 de su seed Ed25519 (RFC 8032 §5.1.5 clamp de `SHA-512(seed)[0..31]`). La clave pública X25519 viaja en el **QR v2** (campo `"xk"`, incluido en la cadena firmada). La clave de sesión es `HKDF(X25519(privA, pubB), salt=SHA-256("zilch-ble-mesh-v2" ‖ edPubs ‖ nodeIds))`. Fallback legado solo si el contacto procede de un QR v1, con log de advertencia. La elección de ruta es simétrica (depende solo de los QR intercambiados), por lo que ambos extremos siempre coinciden.
- **Prueba:** `X25519ExchangeTest` (6 tests: acuerdo simétrico, derivación determinista, clamp RFC, rechazo de tamaños) y `EcdhSessionTest` (4 tests: extremos con QR v2 derivan la misma clave; atacante con TODAS las claves públicas deriva la clave legada ≠ real y no descifra; manipulación de la `xk` pública cambia el acuerdo o lo anula).

### P-02 · CRÍTICO · `MeshEncryptor.kt` (corregido en iteración anterior)
- **Causa:** el `keyId` no estaba autenticado por GCM.
- **Consecuencia:** un atacante podía alterar el keyId de 32/108 manipulaciones aceptadas por el receptor (test de bit-flipping).
- **Solución aplicada:** keyId calculado antes de `doFinal` y vinculado vía `updateAAD`. **Prueba:** red team — 108/108 manipulaciones rechazadas.

### P-03 · CRÍTICO · `MeshMessage.deserialize` y `MeshEncryptor.fromBytes` (corregido)
- **Causa:** campos de longitud de atacante sin validar contra `buffer.remaining()`.
- **Consecuencia:** OOM remoto (DoS) y desbordamiento de buffer.
- **Solución aplicada:** `longitudValida()` y bounds-check en keyIdLength → `MessageCorrupted`. **Prueba:** red team (fuzz de cabeceras).

### P-04 · ALTO · `UltrasonicModem.kt` (corregido)
- **Causa:** avance de posición en muestras en lugar de ventanas de bits; CRC con endianness inconsistente.
- **Consecuencia:** demodulación imposible de mensajes >1 chunk.
- **Solución aplicada + prueba:** 11 tests de roundtrip, incluido multi-chunk y CRC.

### P-05 · ALTO · `MeshRouter.kt` (corregido)
- **Causa:** `purgeExpiredMessages()` en cada inserción con caché >256 → O(n²).
- **Consecuencia:** con 150k mensajes, ~11·10⁹ operaciones; el TTL expiraba en CI antes de acabar el bucle (fallo de dedup: `expected:<0> but was:<1000>`).
- **Solución aplicada:** purga rate-limitada (1 s, `AtomicLong.compareAndSet`). **Prueba:** dedup con 150k mensajes en 0,168 s.

### P-06 · ALTO · Documentación (README)
- **Causa:** README afirmaba «Double Ratchet — forward secrecy por mensaje» cuando `SessionKeyRatchet` nunca se instancia.
- **Consecuencia:** promesa de seguridad falsa.
- **Solución aplicada:** README corregido: marcado como experimental/no conectado; la forward secrecy real queda como objetivo de roadmap (handshake tipo Signal es el camino, no se puede «conectar» el ratchet a mitad de sesión sin riesgo de desincronización).

### P-07 · MEDIO · Duplicación criptográfica entre módulos
- **Causa:** `X25519Ecdh` (ble-mesh) y `X25519Exchange` (crypto-engine) implementan la misma primitiva porque ble-mesh es compilable de forma independiente.
- **Consecuencia:** riesgo de divergencia futura.
- **Solución propuesta:** test cruzado de vectores fijos (pendiente) o módulo común `crypto-common` (roadmap).

### P-08 · MEDIO · Autenticidad de mensajes (firma Ed25519 en el tramo BLE)
- **Causa:** `MeshMessage` documenta «Firma Ed25519 64 bytes» en cabecera pero el path BLE no firma mensajes individuales.
- **Consecuencia:** la autenticidad recae solo en la posesión de la clave de sesión (mitigado por P-01 + QR firmado, pero un contacto comprometido podría suplantar a otro dentro de la sesión si la clave se filtra).
- **Solución propuesta:** firmar el hash del payload con Ed25519 del emisor (cabecera ya tiene sitio) + verificación contra el contacto verificado. **Pendiente** (roadmap F2).

### P-09 · MEDIO · `EncryptedStorage`
- **Causa:** passphrase derivada de la seed y pasada como `String` (no borrable de RAM con garantías).
- **Consecuencia:** menor; la passphrase puede quedar en el heap hasta GC.
- **Solución propuesta:** `char[]` + borrado explícito, o derivar en sitio desde `ByteArray`. Documentado; sin prometer borrado físico de RAM (imposible en Android).

### P-10 · MEDIO · Llamadas de voz sin validación E2E física
- **Causa:** el pipeline de voz no puede validarse en JVM ni en emulador CI con garantías de audio real.
- **Consecuencia:** riesgo de que la UI de llamada funcione pero el audio no.
- **Solución propuesta:** tests instrumentados (`androidTest`) con AudioRecord/AudioTrack silenciosos + validación con 2 teléfonos físicos. Documentado como **parcial**, no como terminado.

### P-11 · MEDIO · QR v2 sin test JVM posible
- **Causa:** `org.json` es stub en unit tests Android (`isReturnDefaultValues = true`).
- **Consecuencia:** el roundtrip JSON del QR v2 no se cubre en CI.
- **Solución propuesta:** `androidTest` instrumentado (roadmap F1) o abstraer el parser JSON.

### P-12 · BAJO · `anonsurf-engine` / verificación de fugas
- **Causa:** la protección de fugas DNS está implementada (resolución por SOCKS5) pero no existe test automatizado de fuga (requiere red real).
- **Solución propuesta:** test manual documentado + verificación futura en entorno controlado.

### P-13 · BAJO · Cobertura de pruebas no medida
- **Solución propuesta:** Kover o JaCoCo en CI (roadmap F11).

---

## 4. CRIPTOGRAFÍA — DECISIONES Y ESTADO

### Decisiones documentadas (esta auditoría)

1. **X25519 (RFC 7748)** vía BouncyCastle 1.78 (`org.bouncycastle.math.ec.rfc7748.X25519`). No se inventa criptografía propia.
2. **Derivación de la clave X25519 desde la seed Ed25519** según la conversión estándar RFC 8032 (clamp de los primeros 32 bytes de SHA-512 de la seed). Permite que cada identidad tenga ambas claves sin cambiar el formato de identidad; la clave X25519 pública del par **viaja firmada en el QR v2** porque no puede derivarse de la Ed25519 pública.
3. **Clave de sesión:** `HKDF-SHA256(ikm = X25519, salt = SHA-256("zilch-ble-mesh-v2" ‖ edPubA ‖ edPubB ‖ nodeIdA ‖ nodeIdB), info = "zilch-ble-message-encryption-v2")`. Vincula la sesión a ambas identidades (transcript básico) y a la versión del protocolo.
4. **Fallback v1:** HKDF sobre claves públicas, solo con contactos QR v1, con advertencia explícita en log.
5. **AAD:** `TYPE|senderNodeId|recipientNodeId` + keyId (P-02). Un mensaje reencaminado a otro destinatario no autentica.

### Vulnerabilidades corregidas (resumen)

| # | Vulnerabilidad | Estado | Test que la demuestra |
|---|---|---|---|
| 1 | Claves de sesión derivables por terceros (PeerInfo en claro) | ✅ Corregida (ECDH X25519) | `EcdhSessionTest` |
| 2 | keyId sin autenticar GCM | ✅ Corregida | Red team bit-flipping |
| 3 | OOM/buffer por longitudes maliciosas | ✅ Corregida | Red team fuzz |
| 4 | AAD "text" vs "TEXT" (descifrado imposible) | ✅ Corregida (iteración previa) | Suite ble-mesh |
| 5 | Metadatos de chunking no retirados en recepción | ✅ Corregida (iteración previa) | Suite ble-mesh |

### Vulnerabilidades / debilidades pendientes

| # | Debilidad | Riesgo | Plan |
|---|---|---|---|
| 1 | Sin forward secrecy por mensaje (ratchet no conectado) | Alto a medio plazo | Handshake + ratchet real (roadmap F2) |
| 2 | Sin firma por mensaje en BLE | Medio | Ed25519 sobre hash del payload (F2) |
| 3 | Rotación/revocación de identidades no especificada | Medio | Diseño de revocación por QR de revocación firmado (F8) |
| 4 | Passphrase como String en EncryptedStorage | Bajo | char[]/ByteArray (F4) |

---

## 5. ARQUITECTURA OBJETIVO — TRANSPORT MANAGER

Diseño propuesto (no implementado aún; se documenta para la Fase 5):

```
app-ui ──> MessageBus ──> TransportManager
                              │  selección por puntuación:
                              │  disponibilidad · distancia/calidad · velocidad ·
                              │  energía · tamaño · compatibilidad · coste · privacidad
              ┌───────────────┼────────────────┐
        Transport(ble)   Transport(wifi-direct)  Transport(ultrasonic)  …
              └── common PacketProtocol (framing + ACK + dedup + fragmentación
                  + reanudación, independiente del medio)
```

- **`PacketProtocol` común:** cabecera única (version, msgId, fragId/fragCount, flags ACK, checksum). Ya existe en esencia (`MeshMessage` + `MessageChunker`); se generalizará.
- **Detección de capacidades:** el TransportManager consulta lo que el dispositivo soporta realmente (BLE advertising, Wi-Fi Aware si existe, NFC, OTG) y degrada con gracia.
- **ACK/dedup/reanudación:** ya presentes para BLE (Bloom filters, TTL, dedup por `ChunkKey`); se extienden al resto de transportes.
- Regla honesta: **ninguna tecnología se anunciará como universal**; cada transporte declara sus requisitos.

---

## 6. LLAMADAS — VERIFICACIÓN HONESTA

Lo que existe: `BleVoiceCall` con AudioRecord → AES-GCM → GATT → AudioTrack; señalización por mensajes mesh (llamada/aceptar/colgar).
Lo que **no** se puede afirmar sin hardware: latencia real, pérdida de paquetes, reconexión de llamada, calidad de audio, comportamiento en pantalla apagada.
Codec: PCM actual; **Opus pendiente** (mejor relación calidad/bitrate, ideal para BLE con MTU bajo).
Estado declarado: **parcial/experimental**. Próximo paso: instrumented tests + prueba con 2 dispositivos físicos.

## 7. CORREO Y TOR — AUDIT

- **TLS:** obligatorio en IMAP/SMTP (`mail-engine`); sin fallback a texto claro.
- **DNS:** resuelto por SOCKS5 de Tor cuando el modo Tor está activo (no por el DNS del sistema).
- **Credenciales:** solo en memoria, nunca persistidas en claro.
- **Límites honestos:** no se ha ejecutado una verificación de fuga contra red real en CI (requiere salida a Internet con Tor); el anonimato de Tor **no es absoluto** (análisis de tráfico, correlación temporal, comportamiento del usuario). El correo convencional usa servidores centralizados — no es P2P ni descentralizado, y así está documentado.

## 8. PRIVACIDAD Y RESILIENCIA — NOTAS

- **Kill switch:** borra identidad, contactos y BD en memoria. **No** promete borrado físico de flash (Wear leveling, copias del SO) — documentado así.
- **Metadatos:** nodeId rotativo, sin contenido en claro en advertising; el GATT `PeerInfo` sigue difundiendo nodeId+clave pública (necesario para el emparejamiento v1; con QR v2 la sesión ya no depende de ello).
- **Spam/abuso:** PoW activo en cabeceras mesh; límites de reensamblado (MAX_REASSEMBLY_BUFFERS) y TTL en colas.
- **Batería:** advertising BLE con duty-cycle; pendiente perfilado real en dispositivo.
- **Segundo plano:** sujeto a Doze/App Standby de Android; documentar guía de excepción de batería en onboarding (pendiente).

## 9. CI/CD Y CALIDAD

Actual: 3 workflows (build+APK en cada push/PR, red team, estrés nocturno). Lint de app-ui en el pipeline de build.
Pendiente: cobertura (Kover), análisis estático adicional (detekt), auditoría de dependencias (dependency-check / dependabot ya activo vía PR #5), comprobación de documentación.

## 10. ROADMAP REALISTA

| Fase | Contenido | Estado |
|---|---|---|
| F0 | Auditoría y diagnóstico | ✅ Este documento |
| F1 | Criptografía: ECDH X25519 + QR v2 | ✅ Esta iteración |
| F2 | Handshake + ratchet real (forward secrecy), firma por mensaje | Pendiente |
| F3 | Fiabilidad BLE: ACK E2E, reconexión, tests multi-nodo físicos | Parcial |
| F4 | Persistencia (EncryptedStorage hardening, export cifrado) | Parcial |
| F5 | Transport Manager + PacketProtocol común | Pendiente |
| F6 | Transferencia de archivos reanudable | Pendiente |
| F7 | Llamadas: Opus, instrumented tests, validación física | Parcial |
| F8 | Grupos cifrados, rotación/revocación de identidad | Pendiente |
| F9 | Modo global (relays/Tor P2P) — requiere decisiones de infraestructura | Pendiente |
| F10 | UX: onboarding avanzado, accesibilidad, traducciones | Parcial |
| F11 | CI: cobertura, detekt, auditoría de dependencias | Pendiente |

---

## 11. RESULTADOS DE PRUEBAS REALES (esta iteración)

Ejecutadas en sandbox (JDK 17, Android SDK, Gradle `--no-daemon`):

- `:crypto-engine:test` — incl. **X25519ExchangeTest** (6 tests) ✅
- `:ble-mesh:testDebugUnitTest` — incl. **EcdhSessionTest** (4 tests) + red team + estrés + ultrasonidos ✅
- `:mail-engine:test` ✅
- `:app-ui:lintDebug` ✅
- `:app-ui:assembleDebug` + `assembleRelease` → APKs generados ✅

**Clasificación de pruebas:** todo lo anterior son **tests unitarios JVM y de build**. Las pruebas de integración multi-dispositivo, instrumentadas y de hardware real **no se han ejecutado** y se listan como pendientes en §10 — no se presentan simulaciones como pruebas físicas. Las pruebas de estrés validan lógica (router, pipeline, dedup) a gran escala en un solo proceso; **no demuestran** que la red soporte miles de millones de nodos físicos.

---

## 12. ITERACIÓN F14–F11 (v0.5.0-alpha) — red mesh multihop, criptografía y transporte

### Vulnerabilidades/bugs corregidos en esta iteración

| # | Archivo | Gravedad | Causa | Consecuencia | Corrección | Prueba que lo demuestra |
|---|---------|----------|-------|--------------|------------|-------------------------|
| 1 | `MeshMessage.kt` (deserialize v2) | **CRÍTICA** | La firma Ed25519 se leía justo tras los flags, pero `serializeHeader()` la escribe al FINAL de la cabecera | Todo mensaje firmado fallaba al deserializarse (`MessageCorrupted`) | Parseo reordenado: campos fijos → firma (64 B) → payload | `SessionRatchetTest`: firma roundtrip + decremento de TTL |
| 2 | `MeshRouter.kt` (drain→dedup) | ALTA | El nodo STORAGE marcaba como procesado el mensaje que almacenaba; al drenarlo localmente se autodescartaba como duplicado | Mensajes diferidos nunca entregados al reconectar el destinatario | `storeForOfflineRecipient` elimina la entrada de dedup (el mensaje no se procesó) | `MultiHopMeshTest`: nodo de almacenamiento guarda y entrega al volver |
| 3 | `SessionRatchetTest` (anti-replay) | MEDIA | El caso "300 mensajes y luego el 0" es un ARRIBO TARDÍO legítimo (la clave sigue en el cache), no un replay | Test contradictorio con la semántica real | Test reescrito: recepción en orden 0..299 y luego replay del 0 → `IllegalStateException` (clave consumida y borrada) | `un mensaje demasiado antiguo se rechaza` |
| 4 | `BleMeshEngine.relayMessageToPeers` | MEDIA | Firma `message` única impedía reenviar lotes drenados | Mensajes diferidos no retransmitidos | Sobrecarga `List<MeshMessage>` añadida | `activateSession` drena y retransmite lotes |
| 5 | `TransportManager` (privacidad) | BAJA | El peso de privacidad no vencía a la ventaja de velocidad | `preferPrivacy` elegía medios expuestos | `preferPrivacy` ahora EXCLUYE los medios menos privados disponibles | `TransportManagerTest`: privacidad descarta wifi_lan |
| 6 | `Reassembler` (tamaño) | BAJA | Total estimado con el primer fragmento visto | Reensamblado roto con último fragmento menor (desorden) | Total = suma real de fragmentos; límite por peor caso | `PacketProtocolTest`: desorden, duplicados, reanudación |

### Añadido en esta iteración

- **F14** Mesh multihop real: callback `onMessageForwarded` CONECTADO al motor, roles (NORMAL/RELAY/LOW_POWER/STORAGE/BRIDGE), presupuesto anti-tormenta (256/10 s), TTL 16, ACK E2E, bloqueo de nodos, entrega directa selectiva. `MultiHopMeshTest` (14 tests): cadenas 2/3/5/10, diamante, desaparición de nodo, reconexión, duplicados, tormenta acotada.
- **F2** `SessionRatchet` (FS hacia el pasado, catch-up, replay) + `MessageSigner` (Ed25519 por mensaje, formato v2 con marcador 0x5A). Activado SOLO en pares QR v2; QR v1 sigue en clave estática (documentado).
- **F5** Motor universal de transporte: `Transport`, `TransportProfiles` (estado real por medio), `PacketProtocol` (framing CRC32 + fragmentación + reanudación), `TransportManager` (selección determinista).
- **F6** `FileTransferManager`: manifest + SHA-256 verificado, reanudación exacta, límites anti-abuso.
- **F8** `GroupCrypto`: sender-keys, wrap ECDH, AAD de contexto, revocación por rotación.
- **F11** Kover 0.8.3 en ble-mesh y crypto-engine (0.7.6 no instrumentaba tests Android).

### Cobertura medida (Kover, línea base v0.5.0-alpha)

- ble-mesh: LINE 53,7 % · BRANCH 38,3 %
- crypto-engine: LINE 21,6 % · BRANCH 13,7 % (clases Android-contexto sin cubrir en JVM)

### Resultados de pruebas (esta iteración, sandbox)

- `:ble-mesh:testDebugUnitTest` — **165 tests, 0 fallos** ✅ (incl. `EndToEndProtocolTest`: 10 pruebas E2E de la tubería completa entre dos peers simulados con las clases de producción — cifrado+ratchet+firma+fragmentación+reensamblado; y 5 de ADPCM)
- `:crypto-engine:test` — **88 tests, 0 fallos** ✅ (incl. GroupCryptoTest 12)
- `:mail-engine:test` — **38 tests, 0 fallos** ✅
- Tests instrumentados (emulador API 34 en CI): **VERDES (run 46509026959)** ✅ — 6 pruebas: arranque real de la app en Android, persistencia SQLCipher real (chat y grupos), persistencia entre reinicios (SRK estable + cierre/reapertura), irreversibilidad del botón de pánico y verificación de que el archivo de la DB en disco NO contiene texto en claro
- **BUG REAL corregido gracias al test E2E**: el reensamblado de chunks usaba `(emisor, timestamp)` como clave de buffer — dos mensajes del mismo emisor creados en el mismo milisegundo (manifest + chunks de archivo en bucle) colisionaban y corrompían la entrega. Ahora usa `messageId` (único). El test de transferencia interrumpida lo demuestra.
- **BUG REAL corregido gracias a los tests instrumentados**: `EncryptedStorage.initialize()` ejecutaba los PRAGMA con `execSQL()`; en SQLCipher/Android `PRAGMA journal_mode=WAL` devuelve filas y `execSQL()` lanza "Queries cannot be performed using execSQL()" — la DB quedaba abierta sin tablas ("no such table") o sin inicializar ("DB no inicializada"). Los tests JVM no podian detectarlo porque EncryptedStorage no se ejecuta en JVM. Ademas: `storeChatMessage` era silencioso con DB ausente (perdida de datos sin aviso) — ahora lanza como `storeGroup`.
- **BUG de reapertura corregido en esta revisión**: `SQLiteDatabase.openDatabase()` crudo dejaba un handle inválido al REABRIR un archivo existente ("out of memory" en todo operación posterior); las aperturas que creaban la DB funcionaban. Ahora `initialize()` usa `SQLiteOpenHelper` (camino canónico de SQLCipher) con sonda de clave en la propia apertura; se eliminaron los PRAGMA manuales (compat=4/page=4096/DELETE ya son defaults de 4.5.4). La DB vive en la ubicación canónica (`getDatabasePath` → databases/) y `forensicDestroy` cubre esa ruta y la legacy filesDir/.
- **BUG GRAVE de persistencia corregido en esta revisión**: la passphrase de SQLCipher se derivaba de la semilla de la identidad EFÍMERA (se regenera en cada arranque y cada hora) y `ZilchApp.onTerminate` destruía la BD: tras el primer reinicio la BD quedaba ilegible y las "conversaciones persistentes" no sobrevivían a ninguna sesión. Ahora existe `StorageRootKeyManager`: clave raíz aleatoria de 32 bytes, cifrada en reposo con AES-256-GCM en AndroidKeyStore (criptografía estándar de la plataforma) y estable entre reinicios/rotaciones de identidad; `onTerminate` hace cierre limpio (`close()`) y solo el botón de pánico destruye BD + SRK. La passphrase se codifica en hex (antes: `String(bytes, UTF-8)` con pérdida — colapsaba bytes aleatorios a U+FFFD y degradaba la entropía). La ruta con semilla de identidad queda solo para tests.

### ESTADO HONESTO — lo que sigue PENDIENTE

- Las pruebas multihop son **SIMULACIONES JVM de la lógica de enrutamiento**; sin pruebas en dispositivos Android físicos la mesh NO se considera terminada.
- Los tests instrumentados (CI, emulador API 34) cubren arranque de app + SQLCipher real + cifrado en reposo; NO ejercitan radio BLE ni mesh multihop en dispositivos físicos.
- `PacketProtocol`/`FileTransferManager`/`GroupCrypto`/`TransportManager` están **wireados a la malla BLE y a la UI** (sendFile real, grupos persistentes, selector con disponibilidad real); falta integrar los transportes físicos nuevos (Wi-Fi Direct, NFC, LoRa) al manager.
- Sin pruebas de consumo de batería; la validación BLE física sigue pendiente.
- Sin compilación instrumentada en hardware; sin pruebas de consumo de batería.

---

## 4. ITERACIÓN DICIEMBRE 2026 — GRUPOS, RATCHET Y REVISIÓN DE SUPERFICIE

### P-10 · ALTO · `GroupManager.acceptKeyWrap` — inyección de clave de grupo

- **Causa:** al recibir un GROUP_KEY_WRAP para un grupo YA conocido solo se comparaba el nodeId del admin en la cabecera mesh (suplantable). La clave pública X25519 del admin que llega en el sobre NUNCA se comparaba contra la almacenada; de hecho `createGroup` almacenaba `ByteArray(0)` como ancla.
- **Consecuencia:** un contacto verificado (firma Ed25519 válida) podía sustituir la clave de grupo de un grupo ajeno: firmaba su GROUP_KEY_WRAP, aportaba su PROPIA clave X25519 en el sobre (el unwrap tiene éxito porque el ECDH se hace con la clave del sobre) y a partir de ahí conocía la clave de grupo de un grupo que no administra.
- **Solución:** `createGroup` exige y almacena la clave pública X25519 del admin (el engine la deriva de su privada con `X25519Ecdh.publicKey`). `acceptKeyWrap` compara el sobre contra el ancla almacenada en cada rotación; los grupos restaurados de persistencia (`importGroupKey`, sin ancla) la fijan con el primer wrap verificado y la exigen después. Adicionalmente `handleGroupPayload` RECHAZA (ya no omite) mensajes de grupo de nodos sin clave pública verificada por QR.
- **Prueba:** `GroupManagerTest` — `un firmante legitimo no puede inyectar la clave de grupo de un grupo ajeno`, `grupo restaurado sin ancla X25519 fija el ancla con el primer wrap verificado`, `createGroup rechaza una clave publica de admin malformada`.

### P-11 · BAJO · `SessionKeyRatchet` — código muerto eliminado

- **Causa:** la clase (~370 líneas) no se instancia en ningún flujo (el engine usa `SessionRatchet`, conectado al envío y a la recepción); su documentación se presentaba como "Double Ratchet" y confundía la superficie criptográfica auditada.
- **Solución:** clase y test eliminados. El ratchet real de la malla es `SessionRatchet` (cadena hash simétrica, forward secrecy hacia el pasado, conectado a TEXT/FILE y a grupos vía ECDH). El DH ratchet post-compromiso sigue PENDIENTE y se documenta como tal.
- **Prueba:** suite completa en verde tras la eliminación; sin referencias restantes en código.

### Estado tras esta iteración (sandbox, JDK 17 + SDK 34)

- `:ble-mesh:testDebugUnitTest` — **159 tests, 0 fallos** (4 nuevos de grupos + 4 vectores RFC/cruzados) ✅
- `:crypto-engine:testDebugUnitTest` — **53 tests, 0 fallos** (6 de SecureMemory + 3 vectores RFC 7748 nuevos) ✅
- `:mail-engine:test` — **38 tests, 0 fallos** ✅
- `:app-ui:compileDebugKotlin` + `assembleDebug` de ble-mesh y crypto-engine — OK ✅

### P-12 · COBERTURA · crypto-engine y vigilancia P-07

- `SecureMemoryTest` (6 tests): borrado de material sensible, copia independiente, aleatoriedad criptográfica. `SecureMemory` no tenía ninguna prueba.
- `X25519Rfc7748VectorTest` (crypto-engine) y `X25519CrossModuleTest` (ble-mesh): los DOS módulos se verifican ahora contra los vectores oficiales RFC 7748 §6.1 y entre sí para el mismo par de escalares. Si las dos implementaciones X25519 divergen, la suite falla — mecanismo de vigilancia de la duplicación (P-07) que estaba pendiente.
- Hallazgo del proceso: una primera versión del test usó vectores de un draft antiguo (no los del RFC §6.1); verificación cruzada con OpenSSL/Python confirmó que BouncyCastle 1.78 es correcto y que el error estaba en el vector de referencia, no en la primitiva.

PENDIENTE (no verificado aquí): tests instrumentados en emulador (CI) y validación en dispositivos físicos; la corrección de grupos necesita CI verde para considerarse VERIFICADA de extremo a extremo.

---

*Documento vivo: se actualizará con cada fase completada.*
