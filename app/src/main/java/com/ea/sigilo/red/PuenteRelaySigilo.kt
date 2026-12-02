package com.ea.sigilo.red

import android.content.Context
import com.ea.sigilo.BuildConfig
import com.ea.sigilo.datos.ModoConexion
import com.ea.sigilo.datos.PreferenciasSeguras
import com.ea.sigilo.sincronizacion.MotorSincronizacion
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Capa cliente y servidor del puente Relay de Sigilo.
 *
 * Permite que Sigilo Servidor y Sigilo Cliente se conecten mediante sockets TCP/TLS salientes
 * a través de un servidor SigiloRelay (sin abrir puertos en el router y compatible con CGNAT).
 *
 * El protocolo de handshake usa tramas JSON UTF-8 precedidas por longitud big-endian de 4 bytes
 * leídas directamente sobre DataInputStream (sin BufferedInputStream) para entregar el socket
 * intacto a ProtocoloWan inmediatamente después de recibir BRIDGE_OK.
 */
object PuenteRelaySigilo {

    private const val MAX_TRAMA_RELAY_BYTES = 8 * 1024
    private const val TIMEOUT_HANDSHAKE_MS = 15_000
    private const val TIMEOUT_CONTROL_MS = 70_000
    private const val TIMEOUT_ESPERA_BRIDGE_MS = 25_000
    private const val INTERVALO_PING_CONTROL_SEG = 25L
    private const val REINTENTO_INICIAL_MS = 2_000L
    private const val REINTENTO_MAX_MS = 30_000L

    private data class ConfigRelayActiva(
        val host: String,
        val puerto: Int,
        val token: String,
        val usarTls: Boolean,
        val serverId: String
    )

    private val lockEstado = Any()
    private val controlActivo = AtomicBoolean(false)
    private val generacion = AtomicLong(0L)

    @Volatile
    private var configActual: ConfigRelayActiva? = null

    @Volatile
    private var socketControlActual: Socket? = null

    @Volatile
    private var ejecutorControl: ExecutorService? = null

    @Volatile
    private var ejecutorUniones: ExecutorService? = null

    @Volatile
    private var programadorPing: ScheduledExecutorService? = null

    @Volatile
    var conectadoServidor: Boolean = false
        private set

    @Volatile
    var ultimoErrorServidor: String = ""
        private set

    @Volatile
    var relayActivoDescripcion: String = ""
        private set

    fun estaConectadoServidor(): Boolean = controlActivo.get() && conectadoServidor

    /**
     * Inicia o actualiza el canal de control saliente del Servidor hacia el Relay configurado.
     * Si el modo actual no es RELAY o no hay host configurado, detiene el puente limpiamente.
     */
    fun iniciarControlServidor(context: Context, forzarReinicio: Boolean = false) {
        if (!BuildConfig.ES_SERVIDOR) return
        val appCtx = context.applicationContext
        val prefs = PreferenciasSeguras(appCtx)
        val host = prefs.relayHost.trim()
        val puerto = prefs.relayPuerto
        val token = prefs.relayToken.trim()
        val usarTls = prefs.relayUsarTls

        if (prefs.modoConexion != ModoConexion.RELAY || host.isEmpty() || puerto !in 1..65535) {
            detenerControlServidor(appCtx)
            return
        }

        val nuevaConfig = ConfigRelayActiva(
            host = host,
            puerto = puerto,
            token = token,
            usarTls = usarTls,
            serverId = prefs.idDispositivoLocal
        )

        synchronized(lockEstado) {
            if (!forzarReinicio && controlActivo.get() && configActual == nuevaConfig) {
                return
            }
            detenerInterno()
            configActual = nuevaConfig
            relayActivoDescripcion = "$host:$puerto"
            ultimoErrorServidor = ""
            conectadoServidor = false
            controlActivo.set(true)
            val gen = generacion.incrementAndGet()

            ejecutorControl = Executors.newSingleThreadExecutor()
            ejecutorUniones = Executors.newCachedThreadPool()
            programadorPing = Executors.newSingleThreadScheduledExecutor()

            ejecutorControl?.execute {
                bucleControlServidor(appCtx, nuevaConfig, gen)
            }
        }
        MotorSincronizacion.notificarCambiosUi(appCtx)
    }

    fun detenerControlServidor(context: Context? = null) {
        synchronized(lockEstado) {
            detenerInterno()
        }
        if (context != null) {
            MotorSincronizacion.notificarCambiosUi(context.applicationContext)
        }
    }

    private fun detenerInterno() {
        controlActivo.set(false)
        generacion.incrementAndGet()
        conectadoServidor = false
        configActual = null
        relayActivoDescripcion = ""
        try {
            socketControlActual?.close()
        } catch (_: Exception) {
        }
        socketControlActual = null
        ejecutorControl?.shutdownNow()
        ejecutorUniones?.shutdownNow()
        programadorPing?.shutdownNow()
        ejecutorControl = null
        ejecutorUniones = null
        programadorPing = null
    }

    private fun bucleControlServidor(context: Context, cfg: ConfigRelayActiva, gen: Long) {
        var esperaMs = REINTENTO_INICIAL_MS
        while (controlActivo.get() && generacion.get() == gen && !Thread.currentThread().isInterrupted) {
            var socket: Socket? = null
            var tareaPing: ScheduledFuture<*>? = null
            try {
                socket = abrirSocketBase(cfg.host, cfg.puerto, cfg.usarTls, TIMEOUT_HANDSHAKE_MS)
                socketControlActual = socket

                // Sin BufferedInputStream para mantener alineación exacta de bytes.
                val entrada = DataInputStream(socket.getInputStream())
                val salida = DataOutputStream(socket.getOutputStream())
                val lockEscritura = Any()

                val registro = JSONObject()
                    .put("op", "REGISTER")
                    .put("serverId", cfg.serverId)
                    .put("token", cfg.token)
                synchronized(lockEscritura) {
                    escribirTramaRelay(salida, registro)
                }

                val resp = leerTramaRelay(entrada)
                val opResp = resp.optString("op")
                if (opResp != "REGISTERED") {
                    throw IOException(resp.optString("msg", "El Relay rechazó el registro ($opResp)."))
                }

                conectadoServidor = true
                ultimoErrorServidor = ""
                esperaMs = REINTENTO_INICIAL_MS
                MotorSincronizacion.notificarCambiosUi(context)

                val pingScheduler = programadorPing
                if (pingScheduler != null && !pingScheduler.isShutdown) {
                    tareaPing = pingScheduler.scheduleWithFixedDelay(
                        {
                            if (!controlActivo.get() || generacion.get() != gen || socket.isClosed) return@scheduleWithFixedDelay
                            try {
                                val ping = JSONObject()
                                    .put("op", "PING")
                                    .put("token", cfg.token)
                                synchronized(lockEscritura) {
                                    escribirTramaRelay(salida, ping)
                                }
                            } catch (_: Exception) {
                                try {
                                    socket.close()
                                } catch (_: Exception) {
                                }
                            }
                        },
                        INTERVALO_PING_CONTROL_SEG,
                        INTERVALO_PING_CONTROL_SEG,
                        TimeUnit.SECONDS
                    )
                }

                socket.soTimeout = TIMEOUT_CONTROL_MS
                while (controlActivo.get() && generacion.get() == gen && !socket.isClosed) {
                    val trama = leerTramaRelay(entrada)
                    when (trama.optString("op")) {
                        "PONG" -> Unit
                        "ACCEPT" -> {
                            val sessionId = trama.optString("sessionId").trim()
                            if (sessionId.isNotEmpty()) {
                                val poolUniones = ejecutorUniones
                                if (poolUniones != null && !poolUniones.isShutdown) {
                                    poolUniones.execute {
                                        unirSesionServidor(context, cfg, sessionId)
                                    }
                                }
                            }
                        }
                        "ERROR" -> {
                            throw IOException(trama.optString("msg", "Error recibido desde el Relay."))
                        }
                    }
                }
            } catch (e: Exception) {
                if (controlActivo.get() && generacion.get() == gen) {
                    ultimoErrorServidor = e.message?.takeIf { it.isNotBlank() } ?: "Desconectado del Relay"
                }
            } finally {
                tareaPing?.cancel(true)
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
                if (socketControlActual === socket) {
                    socketControlActual = null
                }
                if (conectadoServidor && generacion.get() == gen) {
                    conectadoServidor = false
                    MotorSincronizacion.notificarCambiosUi(context)
                }
            }

            if (!controlActivo.get() || generacion.get() != gen) break
            try {
                Thread.sleep(esperaMs)
            } catch (_: InterruptedException) {
                break
            }
            esperaMs = (esperaMs * 2L).coerceAtMost(REINTENTO_MAX_MS)
        }
    }

    private fun unirSesionServidor(context: Context, cfg: ConfigRelayActiva, sessionId: String) {
        var socket: Socket? = null
        var entregado = false
        try {
            socket = abrirSocketBase(cfg.host, cfg.puerto, cfg.usarTls, TIMEOUT_HANDSHAKE_MS)
            val entrada = DataInputStream(socket.getInputStream())
            val salida = DataOutputStream(socket.getOutputStream())

            escribirTramaRelay(
                salida,
                JSONObject()
                    .put("op", "JOIN_SERVER")
                    .put("sessionId", sessionId)
                    .put("token", cfg.token)
            )

            val resp = leerTramaRelay(entrada)
            if (resp.optString("op") != "BRIDGE_OK") {
                throw IOException(resp.optString("msg", "No se pudo completar el puente de sesión."))
            }

            entregado = true
            ServidorSigilo.atenderSocketDesdeRelay(context, socket)
        } catch (_: Exception) {
            if (!entregado) {
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    /**
     * Abre un socket desde el Cliente hacia el Servidor remoto a través del Relay.
     * Cuando retorna, el puente TCP ya está establecido (BRIDGE_OK) y el socket queda listo
     * para iniciar directamente el intercambio cifrado de ProtocoloWan.
     */
    fun abrirSocketCliente(
        host: String,
        puerto: Int,
        usarTls: Boolean,
        token: String,
        serverId: String,
        timeoutMs: Int
    ): Socket {
        val hostLimpio = host.trim()
        val idLimpio = serverId.trim()
        if (hostLimpio.isEmpty()) {
            throw IOException("Falta el host del servidor Relay.")
        }
        if (puerto !in 1..65535) {
            throw IOException("Puerto del servidor Relay inválido ($puerto).")
        }
        if (idLimpio.isEmpty()) {
            throw IOException("Falta el ID del Servidor para conectar por Relay.")
        }

        val socket = abrirSocketBase(hostLimpio, puerto, usarTls, timeoutMs.coerceAtLeast(5_000))
        try {
            socket.soTimeout = maxOf(timeoutMs, TIMEOUT_ESPERA_BRIDGE_MS)
            val entrada = DataInputStream(socket.getInputStream())
            val salida = DataOutputStream(socket.getOutputStream())

            escribirTramaRelay(
                salida,
                JSONObject()
                    .put("op", "CONNECT")
                    .put("serverId", idLimpio)
                    .put("token", token.trim())
            )

            val resp = leerTramaRelay(entrada)
            if (resp.optString("op") != "BRIDGE_OK") {
                throw IOException(
                    resp.optString("msg", "No se pudo conectar al Servidor mediante el Relay.")
                )
            }

            socket.soTimeout = timeoutMs
            return socket
        } catch (e: Exception) {
            try {
                socket.close()
            } catch (_: Exception) {
            }
            if (e is IOException) throw e
            throw IOException(e.message ?: "Error al abrir conexión por Relay.", e)
        }
    }

    /**
     * Comprueba conectividad y autenticación contra un servidor SigiloRelay (PING -> PONG).
     */
    fun probarRelay(
        host: String,
        puerto: Int,
        usarTls: Boolean,
        token: String,
        timeoutMs: Int = 10_000
    ): Pair<Boolean, String> {
        val hostLimpio = host.trim()
        if (hostLimpio.isEmpty() || puerto !in 1..65535) {
            return false to "Introduce host y puerto válidos para el Relay."
        }
        return try {
            abrirSocketBase(hostLimpio, puerto, usarTls, timeoutMs).use { socket ->
                val entrada = DataInputStream(socket.getInputStream())
                val salida = DataOutputStream(socket.getOutputStream())
                escribirTramaRelay(
                    salida,
                    JSONObject()
                        .put("op", "PING")
                        .put("token", token.trim())
                )
                val resp = leerTramaRelay(entrada)
                if (resp.optString("op") == "PONG") {
                    true to "Relay accesible ($hostLimpio:$puerto)"
                } else {
                    false to resp.optString("msg", "Respuesta inesperada del Relay.")
                }
            }
        } catch (e: Exception) {
            false to (e.message ?: "No se pudo conectar al Relay.")
        }
    }

    private fun abrirSocketBase(host: String, puerto: Int, usarTls: Boolean, timeoutMs: Int): Socket {
        val socketPlano = Socket()
        socketPlano.connect(InetSocketAddress(host, puerto), timeoutMs)
        socketPlano.tcpNoDelay = true
        socketPlano.keepAlive = true
        socketPlano.soTimeout = timeoutMs
        if (!usarTls) return socketPlano

        return try {
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val ssl = factory.createSocket(socketPlano, host, puerto, true) as SSLSocket
            val params = ssl.sslParameters
            params.endpointIdentificationAlgorithm = "HTTPS"
            ssl.sslParameters = params
            ssl.soTimeout = timeoutMs
            ssl.startHandshake()
            ssl
        } catch (e: Exception) {
            try {
                socketPlano.close()
            } catch (_: Exception) {
            }
            throw IOException(
                "Error TLS al conectar al Relay ($host:$puerto): ${e.message ?: "handshake fallido"}",
                e
            )
        }
    }

    private fun escribirTramaRelay(salida: DataOutputStream, json: JSONObject) {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_TRAMA_RELAY_BYTES) {
            throw IOException("Trama Relay demasiado grande.")
        }
        salida.writeInt(bytes.size)
        salida.write(bytes)
        salida.flush()
    }

    private fun leerTramaRelay(entrada: DataInputStream): JSONObject {
        val len = try {
            entrada.readInt()
        } catch (e: EOFException) {
            throw IOException("Conexión cerrada por el Relay.", e)
        }
        if (len <= 0 || len > MAX_TRAMA_RELAY_BYTES) {
            throw IOException("Trama Relay inválida ($len bytes).")
        }
        val bytes = ByteArray(len)
        entrada.readFully(bytes)
        return try {
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (e: Exception) {
            throw IOException("Respuesta JSON inválida del Relay.", e)
        }
    }
}
