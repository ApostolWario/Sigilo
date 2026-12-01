# Sigilo

Aplicación Android de sincronización directa cifrada por Internet con arquitectura **Cliente / Servidor** en dos APK independientes, conservando todas las capacidades de SyncHide sin depender de redes Wi-Fi locales ni servidores de terceros.

- **APK Cliente**: `com.ea.sigilo` (tema violeta, modo oculto + PIN + camuflaje diagnóstico + widgets discretos).
- **APK Servidor**: `com.ea.sigilo.servidor` (tema verde esmeralda, puerto TCP configurable, QR con IP pública/DDNS, explorador remoto, streaming HTTP 206 con caché LRU de 512 MB y widget «Hosts en línea»).
- **Compatibilidad**: Android 7.0+ (`minSdk 24`, `compileSdk 36`, Kotlin puro sobre el marco nativo de Android + `com.google.zxing:core:3.5.3`).

## Arquitectura de red directa por Internet

1. **Servidor directo (`ServidorSigilo`)**: escucha en un único puerto TCP definido por el usuario (por defecto `45920`, rango `1024-65535`), con bloqueo temporal por IP ante fallos repetidos de autenticación o vinculación.
2. **Túnel inverso saliente (`TunelClienteSigilo`)**: el Cliente nunca abre puertos locales. Inicia y reconecta automáticamente un túnel TCP saliente autenticado (`CLIENT_TUNNEL` + latidos cada 20 s) hacia `ipPublica:puerto` del Servidor, permitiendo que el Cliente funcione detrás de NAT/CGNAT (4G/5G o Wi-Fi ajena).
3. **Canales de datos bajo demanda (`DATA_CHANNEL_ATTACH`)**: cuando el Servidor solicita streaming de vídeo por rangos HTTP 206 (`GET_FILE_RANGE`), descarga remota o envío `Servidor → Cliente` (`PUSH_FILE_TO_CLIENT`), el Cliente abre un socket saliente temporal autenticado para transferir bloques cifrados `AES-256-GCM` de 64 KB sin bloquear el túnel de control.
4. **Vinculación segura**: código temporal de 6 dígitos (vigencia 3 min, `PBKDF2WithHmacSHA256`) y código QR `sigilo://pair?host=<ip_o_host>&p=<puerto>&c=<codigo6>&n=<nombre>` escaneable con Camera2 en el Cliente.

## Uso rápido entre dos teléfonos en redes distintas

1. En el router donde esté el **Servidor**, redirige el puerto TCP elegido (ej. `45920`) hacia la IP local del teléfono Servidor.
2. Instala `Sigilo-Servidor-v0.1.0-alpha.apk` en el Servidor y `Sigilo-Cliente-v0.1.0-alpha.apk` en el Cliente.
3. Concede «Acceso a todos los archivos» y «Batería sin restricciones» en ambos dispositivos.
4. En el Servidor, pulsa **Detectar IP** (o indica tu dominio DDNS), verifica el puerto TCP y pulsa **Generar código y QR de vinculación**.
5. En el Cliente, escanea el QR o introduce IP pública, puerto y código de 6 dígitos para vincular y activar el túnel cifrado.
