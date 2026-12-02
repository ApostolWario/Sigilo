# Sigilo Relay

Puente TCP/TLS de **conocimiento cero** para conectar **Sigilo Cliente** y **Sigilo Servidor** cuando no puedes abrir puertos en el router (CGNAT, Wi-Fi ajeno o 4G/5G en ambos teléfonos).

- **Sin dependencias externas:** un único archivo `SigiloRelay.java` (Java 17 puro).
- **Cifrado extremo a extremo intacto:** el Relay solo empareja sockets salientes por `serverId` y `sessionId` y reenvía bytes sin poder descifrar archivos ni claves de vinculación.
- **Protección de acceso:** admite un token secreto opcional (`RELAY_TOKEN`) para que solo tus dispositivos puedan usar tu Relay.

## Ejecución rápida local o en VPS

```bash
javac SigiloRelay.java
RELAY_PORT=45922 RELAY_TOKEN=mi-clave-secreta java SigiloRelay
```

En la app (Servidor y Cliente), selecciona **Relay**, escribe tu dominio o IP, puerto `45922`, el mismo token y desactiva **TLS** (o activa TLS si lo pones detrás de Fly.io, Caddy o con `RELAY_TLS_KEYSTORE`).

## Despliegue con Docker

```bash
docker build -t sigilo-relay .
docker run -d --restart unless-stopped \
  -p 45922:45922 \
  -e RELAY_TOKEN=mi-clave-secreta \
  sigilo-relay
```

## Despliegue en Fly.io (con TLS automático en puerto 443)

1. Edita el nombre `app` en `fly.toml`.
2. Configura tu token secreto:
   ```bash
   fly secrets set RELAY_TOKEN=mi-clave-secreta
   ```
3. Despliega:
   ```bash
   fly deploy
   ```
4. En **Sigilo Servidor** (pestaña *Conexión* → **Relay**):
   - Host Relay: `<tu-app>.fly.dev`
   - Puerto Relay: `443`
   - Token: `mi-clave-secreta`
   - TLS: **activado**
   - Pulsa **Aplicar** y genera el código + QR. Al escanearlo desde **Sigilo Cliente**, se configuran automáticamente todos los datos del Relay.

## Protocolo interno del puente

Todas las tramas de señalización usan JSON UTF-8 con prefijo de longitud de 4 bytes (big-endian):

1. **Registro del Servidor:** `{"op":"REGISTER","serverId":"...","token":"..."}` → `{"op":"REGISTERED","serverId":"..."}` (con latidos `PING`/`PONG`).
2. **Solicitud del Cliente:** `{"op":"CONNECT","serverId":"...","token":"..."}`.
3. **Aviso al Servidor:** el Relay envía `{"op":"ACCEPT","sessionId":"..."}` por el canal de control del Servidor.
4. **Unión del Servidor:** el Servidor abre una nueva conexión saliente y envía `{"op":"JOIN_SERVER","sessionId":"...","token":"..."}`.
5. **Empalme:** el Relay responde `{"op":"BRIDGE_OK","sessionId":"..."}` a ambos extremos y conecta los flujos TCP en bruto de forma bidireccional.
