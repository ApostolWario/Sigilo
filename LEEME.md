# Sigilo

Aplicación Android de sincronización y transferencia directa cifrada por Internet con arquitectura **Cliente / Servidor** en dos APK independientes, sin servidores externos ni cuentas en la nube.

## Ediciones (dos APK independientes)

- **Sigilo Cliente (`com.ea.sigilo`)**: tema violeta e icono violeta. Interfaz visible y simplificada en 3 pestañas (**Carpetas**, **Conexión**, **Ajustes**). Muestra el estado del Servidor en vivo (esfera verde/roja) junto con la fecha de **última conexión**, validación de permisos de archivos y batería sin restricciones, comprobación de actualizaciones y bloqueo opcional por PIN. Se conecta siempre de forma **saliente** hacia la IP pública (o dominio DDNS) y el puerto TCP del Servidor, y expone **únicamente las carpetas locales que el usuario autoriza y mantiene activas**.
- **Sigilo Servidor (`com.ea.sigilo.servidor`)**: tema e icono verde esmeralda. Escucha en el puerto TCP definido por el usuario (por defecto `45920`), ofrece detección o edición de IP pública / dominio DDNS, genera código temporal de 6 dígitos + QR (`sigilo://pair?...`), recibe archivos cifrados (`AES-256-GCM` en bloques de 64 KB + `HMAC-SHA256` anti-replay), supervisa en vivo los Clientes conectados (esfera verde/roja + última vez visto) e incluye una ventana de detalle por Cliente (`ActividadDetalleCliente`), explorador remoto de carpetas autorizadas con miniaturas cifradas, visor multimedia en streaming HTTP 206 con caché privada LRU (512 MB vaciable), **subida directa de archivos hacia carpetas autorizadas del Cliente** y widget **Hosts en línea**.

## Configuración rápida para conexión directa por Internet

1. **En el router del Servidor**: crea una regla de redirección de puerto (**Port Forwarding**) enviando el puerto TCP elegido (ej. `45920`) hacia la IP local que muestra **Sigilo Servidor**.
2. **En Sigilo Servidor**: abre la app, concede «Acceso a todos los archivos» y «Batería sin restricciones», pulsa **Detectar IP** (o escribe tu IP pública / dominio DDNS), ajusta el puerto TCP si lo deseas y pulsa **Generar código y QR de vinculación**.
3. **En Sigilo Cliente**: concede «Acceso a todos los archivos» y «Batería sin restricciones», autoriza en **Carpetas** los directorios que deseas compartir, entra en **Conexión** e introduce la IP pública + puerto + código de 6 dígitos (o pulsa **Escanear QR del Servidor**).
4. **Gestión y transferencia**: toca cualquier Cliente vinculado en el Servidor para abrir su ventana de detalle, consultar su última conexión, explorar/administrar sus carpetas autorizadas o subirle archivos directamente.

## Compilación

- Stack: Android nativo en Kotlin (AGP 8.7.2, Kotlin 2.0.21, `minSdk 24`, `compileSdk 36`, sin AndroidX ni Compose; usa únicamente `com.google.zxing:core:3.5.3` para QR).
- Sabores Gradle (`productFlavors`): `cliente` (`app/build/outputs/apk/cliente/debug/`) y `servidor` (`app/build/outputs/apk/servidor/debug/`).
