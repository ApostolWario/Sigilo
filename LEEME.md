# Sigilo

Aplicación Android de sincronización directa cifrada por Internet con arquitectura **Cliente / Servidor** en dos APK independientes, sin servidores externos ni cuentas en la nube.

## Ediciones (dos APK independientes)

- **Sigilo Cliente (`com.ea.sigilo`)**: tema violeta. Se conecta siempre de forma **saliente** hacia la IP pública (o dominio DDNS) y el puerto TCP configurado por el Servidor, sin necesidad de abrir puertos en el teléfono Cliente (funciona en datos móviles 4G/5G y cualquier Wi-Fi). Incluye carpetas locales SAF, exclusiones por comodines/directorios, programación horaria, túnel inverso persistente, modo oculto (ocultación del icono en el launcher + PIN PBKDF2-SHA256 + `FLAG_SECURE` + camuflaje diagnóstico) y widgets discretos (`WidgetAcceso` y `WidgetStealth`).
- **Sigilo Servidor (`com.ea.sigilo.servidor`)**: tema verde esmeralda. Escucha en el puerto TCP definido por el usuario (por defecto `45920`), ofrece detección o edición de IP pública / dominio DDNS, genera código temporal de 6 dígitos + QR (`sigilo://pair?...`), recibe archivos cifrados (`AES-256-GCM` en bloques de 64 KB + `HMAC-SHA256` anti-replay), supervisa en vivo los túneles de los Clientes (esfera verde/roja), incluye explorador remoto con miniaturas cifradas, visor multimedia en streaming HTTP 206 con caché privada LRU (512 MB vaciable) y widget **Hosts en línea**.

## Configuración rápida para conexión directa por Internet

1. **En el router del Servidor**: crea una regla de redirección de puerto (**Port Forwarding**) enviando el puerto TCP elegido (ej. `45920`) hacia la IP local que muestra **Sigilo Servidor**.
2. **En Sigilo Servidor**: abre la app, concede «Acceso a todos los archivos» y «Batería sin restricciones», pulsa **Detectar IP** (o escribe tu IP pública / dominio DDNS), ajusta el puerto TCP si lo deseas y pulsa **Generar código y QR de vinculación**.
3. **En Sigilo Cliente**: concede «Acceso a todos los archivos» y «Batería sin restricciones», entra en la pestaña **Internet** e introduce la IP pública + puerto + código de 6 dígitos (o pulsa **Escanear QR del Servidor**).
4. **Sincronización y control remoto**: una vez vinculado, el Cliente mantendrá un túnel cifrado saliente hacia el Servidor. Desde el Servidor podrás ver su estado en línea, pulsar **Sincronizar ahora** con barra de progreso en vivo, explorar sus archivos y reproducir fotos/vídeos en streaming.

## Compilación

- Stack: Android nativo en Kotlin (AGP 8.7.2, Kotlin 2.0.21, `minSdk 24`, `compileSdk 36`, sin AndroidX ni Compose; usa únicamente `com.google.zxing:core:3.5.3` para QR).
- Sabores Gradle (`productFlavors`): `cliente` (`app/build/outputs/apk/cliente/debug/`) y `servidor` (`app/build/outputs/apk/servidor/debug/`).
