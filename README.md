<p align="center">
  <img src="docs/img/logo.png" alt="Multimediapp" width="120">
</p>

<h1 align="center">Multimediapp</h1>
<p align="center"><b>Servicio multimedia para Android TV</b><br>
Reproduce en bucle el pendrive o el almacenamiento interno de la tele y gestiona sus vídeos desde cualquier equipo de la red.</p>

<p align="center">
  <img src="docs/img/banner.png" alt="Banner de Multimediapp" width="480">
</p>

---

## Qué hace

**En la televisión**
- Se **abre sola al conectar un pendrive** y muestra su contenido con miniaturas.
- También muestra el **almacenamiento interno** (Download, Movies…), para usar la tele sin pendrive.
- **Reproduce en bucle** todos los vídeos y audios de una carpeta (cartelería digital), en orden alfabético
  (`1 - …`, `2 - …` para elegir el orden). Pantalla siempre encendida.
- Visor de imágenes con pase automático.
- Pensada para el mando: navegación con flechas, OK y ATRÁS.

**Servidor multimedia web**
- Al instalarla, levanta una web en la IP de la tele: **`http://IP_DE_LA_TELE:8080`** (aparece en el pie de
  pantalla y en el botón **Acceso web**).
- Desde cualquier navegador de la red: **subir** vídeos (arrastrar y soltar, con progreso), **descargar** (las carpetas, en zip),
  **renombrar**, **borrar** (también varios a la vez, marcándolos) y crear carpetas.
- Vista en **lista** o en **miniaturas** (fotograma de cada vídeo).
- Lo que se sube entra solo en la reproducción, sin cortar el vídeo actual.
- **Acceso con usuario y contraseña**, que se crea la primera vez que se abre la web (la contraseña se guarda solo
  como hash PBKDF2; bloqueo tras 5 intentos fallidos; sesiones de 12 h).
  - **Reproducción desde la web**: ver qué hay en pantalla, pausar, cambiar de vídeo, parar o reproducir otra carpeta, y elegir
    si los vídeos **empiezan solos** al encender la tele, abrir la app o conectar el USB (y con qué carpeta).
  - El administrador puede crear **más usuarios y elegir sus permisos**: ver el USB, ver el almacenamiento interno, subir,
    renombrar y reemplazar, borrar, controlar la reproducción y cambiar el horario de la tele.
  - Se restablece desde la propia tele: botón **Acceso web → Restablecer acceso**.
- Solo acepta conexiones de la red local y solo da acceso a los pendrives y al almacenamiento interno.
- **Siempre en modo oscuro.**

## Requisitos
- Android TV / Google TV con **Android 8.0 (API 26)** o superior.
- Conexión a la red (Wi-Fi o cable) para la web.

## Instalación

1. Descarga el APK de la última versión en **[Releases](../../releases)**.
2. En la tele, activa la depuración: *Ajustes → Preferencias del dispositivo → Información →* pulsa 7 veces
   *Compilación* → *Opciones de desarrollador → Depuración USB / por red*.
3. Desde el PC:
   ```
   adb connect IP_DE_LA_TELE
   adb install -r Multimediapp-1.0.0.apk
   ```
4. Permisos: la app los pide sola al abrirla. Si el televisor no tiene esas pantallas, dalos por ADB:
   ```
   # Android 11 o superior
   adb shell appops set io.github.albertuxo085.multimediapp MANAGE_EXTERNAL_STORAGE allow
   # Android 10 o inferior
   adb shell pm grant io.github.albertuxo085.multimediapp android.permission.READ_EXTERNAL_STORAGE
   adb shell pm grant io.github.albertuxo085.multimediapp android.permission.WRITE_EXTERNAL_STORAGE
   # Para que se abra sola al conectar el pendrive (Android 10+)
   adb shell appops set io.github.albertuxo085.multimediapp SYSTEM_ALERT_WINDOW allow
   ```
5. **Abre la app una vez a mano** (Android no activa el arranque automático de apps que nunca se han abierto).
6. Abre en el navegador la dirección que muestra la tele y elige cómo se accede.

> **Consejo:** reserva la IP de la tele en el DHCP del router para que la dirección de la web no cambie.

## Horario de encendido y apagado

Desde la web (panel **Horario de la tele**) se eligen la hora de encendido, la de apagado y los días. A la hora de apagado la tele pasa a reposo y a la de encendido se despierta sola y abre Multimediapp, sin otro equipo.
- Necesita el permiso de **administrador del dispositivo** (solo para "bloquear pantalla"). La app lo pide al activar el horario; si la tele no muestra esa pantalla:
  `adb shell dpm set-active-admin io.github.albertuxo085.multimediapp/io.github.albertuxo085.multimediapp.AdminReceiver`
- Solo funciona si en reposo la tele mantiene Android en suspensión. Usa el botón **Probar** (apaga y enciende a los 2 minutos) para comprobarlo en tu modelo.
- Si se desenchufa la tele, no se encenderá a la hora programada.

## Actualizaciones

La app comprueba una vez al día (y cada vez que se abre) si hay una versión nueva en **Releases**. Si la hay, muestra una notificación y, al abrirla, ofrece **Actualizar**: descarga el APK y abre el instalador de Android.
- La primera vez pide permitir *Instalar aplicaciones desconocidas* para Multimediapp.
- Solo se instalan APK firmados con la misma clave que la versión instalada.
- Para publicar una versión: sube `versionName`/`versionCode`, crea una release con la etiqueta `vX.Y.Z` y adjunta el APK firmado.

## Compilar

Requiere JDK 17 o 21 y Android SDK 34.
```
gradlew assembleRelease
```
El APK queda en `app/build/outputs/apk/release/`. Si existe `keystore.properties` en la raíz (no se sube al
repositorio), se firma con esa clave; si no, con la clave de depuración. GitHub Actions compila cada cambio y deja el
APK como *artifact*.

Las imágenes (logo, banner, icono y fondo de la cabecera) se generan con
`powershell -ExecutionPolicy Bypass -File tools\generar_imagenes.ps1`. Para usar un logo propio, sustituye
`branding/logo.png` y `app/src/main/res/drawable-nodpi/logo.png`.

## Privacidad y seguridad
- Sin cuentas, sin nube, sin anuncios ni telemetría (solo consulta las releases de GitHub para avisar de versiones nuevas): los vídeos van directamente del navegador a la tele.
- La web solo responde a direcciones de red local (10.x, 172.16-31.x, 192.168.x).
- La web siempre pide usuario y contraseña: no hay acceso libre.

## Licencia
[MIT](LICENSE) © 2026 Alberto Marín.
Componentes de terceros y sus licencias en [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).
