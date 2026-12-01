# Alta de Zilch en F-Droid — Proceso y requisitos

Estado: **preparado para solicitar el alta** (receta y metadata listas).

## Requisitos de F-Droid y estado actual

| Requisito | Estado |
|---|---|
| Código fuente público y completo | ✅ MIT, github.com/octcenano/zilch |
| Compilable desde fuente sin binarios propietarios | ✅ `./gradlew :app-ui:assembleRelease` (verificado, 25 MB) |
| Sin dependencias no libres | ✅ AndroidX/Compose (Apache-2.0), ZXing (Apache-2.0), BouncyCastle (MIT), SQLCipher (BSD), coroutines (Apache-2.0) |
| Sin servicios de red no libres | ✅ sin Firebase ni Play Services; Tor y correo son protocolos abiertos |
| Sin tracking / AntiFeatures | ✅ sin analytics; declarado en la metadata |
| Licencia en la raíz | ✅ `LICENSE` (MIT) |
| Metadata de la app (fastlane) | ✅ `fastlane/metadata/android/{en-US,es-ES}/` con descripción, icono PNG 512×512 y changelogs por versionCode |
| Receta de compilación (fdroiddata) | ✅ borrador en `metadata/com.zilch.app.yml` |
| Etiqueta por versión | ✅ `v0.1.0-alpha` existe; crear `v0.5.0-alpha` al integrar en main |
| versionCode/versionName incrementales | ✅ 5 / 0.5.0-alpha |

## Pasos para el alta

1. **Fusionar el PR actual en `main`** y crear la etiqueta:
   ```bash
   git checkout main && git pull
   git tag v0.5.0-alpha && git push origin v0.5.0-alpha
   ```
2. **Hacer fork de [fdroid/fdroiddata](https://gitlab.com/fdroid/fdroiddata)** y copiar
   `metadata/com.zilch.app.yml` de este repo a `metadata/com.zilch.app.yml`
   en el fork (ajustando `commit:` a la etiqueta ya publicada).
3. **Comprobar la receta localmente** (opcional pero recomendado):
   ```bash
   git clone https://gitlab.com/fdroid/fdroidserver.git
   export PATH="$PWD/fdroidserver:$PATH"
   pip install -e fdroidserver
   fdroid checkupdate com.zilch.app
   fdroid build com.zilch.app -v --server   # compila en VM limpia
   ```
4. **Abrir Merge Request** en fdroiddata con el título
   `Add com.zilch.app` y adjuntar el APK firmado por F-Droid del paso
   anterior como referencia (o pedir que lo compile un miembro).
5. **Revisión**: el equipo de F-Droid comprueba licencias, dependencias,
   permisos y que el binario corresponde al fuente. Responder en el MR
   citando `docs/AUDITORIA-2026-11.md` si piden evidencia de seguridad.

## Notas honestas

- F-Droid compila y firma sus propios APK: la firma local no importa,
  pero el APK debe construirse sin intervención manual (la receta usa
  `gradle: yes` sobre `app-ui`).
- `UpdateCheckMode: Tags ^v[0-9.]+-alpha$` + `AutoUpdateMode: Version v%v`
  hace que cada etiqueta nueva genere un build automático tras el alta.
- Las capturas de pantalla (`phoneScreenshots`) no son obligatorias,
  pero se recomiendan antes de que el MR se fusione.
- El changelog de cada versión va en
  `fastlane/metadata/android/<locale>/changelogs/<versionCode>.txt`.
