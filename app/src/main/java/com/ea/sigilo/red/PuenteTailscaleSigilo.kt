package com.ea.sigilo.red

import android.content.Context
import android.net.ConnectivityManager
import com.ea.sigilo.BuildConfig
import com.ea.sigilo.datos.ModoConexion
import com.ea.sigilo.datos.PeerTailscale
import com.ea.sigilo.datos.PreferenciasSeguras
import com.ea.sigilo.sincronizacion.MotorSincronizacion
import org.json.JSONObject
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

data class EstadoTailscale(
    val estado: String = "Stopped",
    val authUrl: String = "",
    val ipTailscale: String = "",
    val hostname: String = "",
    val tailnet: String = "",
    val ultimoError: String = "",
    val puertoEscucha: Int = 0,
    val errorEscucha: String = "",
    val peers: List<PeerTailscale> = emptyList()
) {
    val estaConectado: Boolean
        get() = estado == "Running" && ipTailscale.isNotBlank()

    val necesitaLogin: Boolean
        get() = estado == "NeedsLogin"
}

/**
 * Puente Tailscale en espacio de usuario compartido por Sigilo Cliente y Sigilo Servidor.
 *
 * Gestiona el binario nativo embebido `libsigilotsnet.so` (compilado con tailscale.com/tsnet),
 * que se conecta a la cuenta Tailscale del usuario sin requerir la app oficial de Tailscale,
 * sin permiso VpnService ni icono VPN de Android:
 * - En Cliente: expone un canal local `DIAL` en 127.0.0.1 para abrir sockets TCP hacia el Servidor.
 * - En Servidor: abre un listener `LISTEN` sobre la red Tailscale y reenvía cada conexión entrante
 *   hacia el puerto TCP local de `ServidorSigilo` (127.0.0.1:<puerto>).
 */
object PuenteTailscaleSigilo {

    private const val NOMBRE_BINARIO = "libsigilotsnet.so"
    private const val MAX_TRAMA_BYTES = 128 * 1024
    private const val TIMEOUT_CONTROL_MS = 12_000
    private const val TIMEOUT_ARRANQUE_PROCESO_SEG = 10L

    private val lockProceso = Any()

    @Volatile
    private var procesoActivo: Process? = null

    @Volatile
    private var puertoControlLocal: Int = 0

    @Volatile
    private var secretoLocal: String = ""

    @Volatile
    var estadoActual: EstadoTailscale = EstadoTailscale()
        private set

    fun tieneBinarioDisponible(context: Context): Boolean {
        val bin = File(context.applicationInfo.nativeLibraryDir, NOMBRE_BINARIO)
        return bin.exists() && bin.canExecute()
    }

    fun estaConectado(): Boolean = estadoActual.estaConectado

    /**
     * Inicia o reconecta el nodo Tailscale embebido (tanto en Cliente como en Servidor).
     * Acepta:
     * - Un API Access Token (`tskey-api-...`): genera al vuelo una Auth Key de un solo uso vía API v2.
     * - Una Auth Key (`tskey-auth-...`): se entrega directamente a tsnet.
     * - Vacío en Servidor con OAuth Client configurado y sin sesión previa (o forzarReinicio):
     *   emite automáticamente una Auth Key efímera mediante el OAuth Client del Servidor.
     * - Vacío en cualquier otro caso: tsnet usa la sesión ya guardada o genera una URL interactiva de login.
     */
    fun iniciar(
        context: Context,
        authKeyOpcional: String = "",
        forzarReinicio: Boolean = false
    ): EstadoTailscale {
        val appCtx = context.applicationContext
        val prefs = PreferenciasSeguras(appCtx)
        val puerto = asegurarProcesoActivo(appCtx)
        val tokenBruto = authKeyOpcional.trim().ifEmpty { prefs.tailscaleAuthKey }

        val tieneEstadoGuardado = File(File(appCtx.filesDir, "tsnet"), "tailscaled.state").exists()
        val authKeyEfectiva = when {
            tokenBruto.startsWith("tskey-api-", ignoreCase = true) -> {
                if (forzarReinicio || !tieneEstadoGuardado) {
                    try {
                        ApiTailscaleServidor.generarAuthKeyDesdeApiToken(tokenBruto, prefs.tailscaleHostname)
                    } catch (e: Exception) {
                        val err = e.message ?: "No se pudo autenticar con el API Token de Tailscale."
                        estadoActual = estadoActual.copy(ultimoError = err)
                        MotorSincronizacion.notificarCambiosUi(appCtx)
                        throw IOException(err, e)
                    }
                } else {
                    ""
                }
            }
            tokenBruto.isEmpty() &&
                BuildConfig.ES_SERVIDOR &&
                prefs.tieneOAuthTailscaleConfigurado() &&
                (forzarReinicio || !tieneEstadoGuardado) -> {
                try {
                    ApiTailscaleServidor.generarAuthKeyDesdeOAuth(
                        prefs = prefs,
                        descripcion = "Sigilo Servidor (${prefs.tailscaleHostname})"
                    )
                } catch (e: Exception) {
                    val err = e.message ?: "No se pudo autenticar el Servidor con OAuth Tailscale."
                    estadoActual = estadoActual.copy(ultimoError = err)
                    MotorSincronizacion.notificarCambiosUi(appCtx)
                    throw IOException(err, e)
                }
            }
            else -> tokenBruto
        }

        val puertoEscuchaSrv = if (BuildConfig.ES_SERVIDOR && ServidorSigilo.estaActivo()) {
            ServidorSigilo.puertoActivo
        } else {
            0
        }

        val req = JSONObject()
            .put("op", "START")
            .put("secret", secretoLocal)
            .put("hostname", prefs.tailscaleHostname)
            .put("authKey", authKeyEfectiva)
            .put("dns", obtenerDnsSistema(appCtx))
            .put("force", forzarReinicio)
            .put("listenPort", puertoEscuchaSrv)
            .put("forwardPort", puertoEscuchaSrv)

        val resp = llamarControl(puerto, req, TIMEOUT_CONTROL_MS)
        if (!resp.optBoolean("ok", false)) {
            val err = resp.optString("error", "No se pudo iniciar Tailscale.")
            estadoActual = estadoActual.copy(ultimoError = err)
            MotorSincronizacion.notificarCambiosUi(appCtx)
            throw IOException(err)
        }

        prefs.tailscaleHabilitado = true
        val nuevoEstado = parsearEstado(resp)
        actualizarEstadoYNotificar(appCtx, nuevoEstado)
        return nuevoEstado
    }

    /**
     * Configura o detiene en caliente el listener TCP entrante de `tsnet` en Sigilo Servidor
     * (reenvía conexiones entrantes de la tailnet hacia `127.0.0.1:[puertoTcp]`).
     * Pasar `0` detiene la escucha sin cerrar la sesión Tailscale.
     */
    fun configurarEscuchaServidor(context: Context, puertoTcp: Int) {
        if (!BuildConfig.ES_SERVIDOR) return
        val appCtx = context.applicationContext
        val puertoLimpio = puertoTcp.coerceIn(0, 65535)
        val activo = procesoActivo?.isAlive == true && puertoControlLocal > 0
        if (!activo) {
            if (puertoLimpio > 0 && PreferenciasSeguras(appCtx).tailscaleHabilitado) {
                try {
                    iniciar(appCtx)
                } catch (_: Exception) {
                }
            }
            return
        }
        try {
            val req = JSONObject()
                .put("op", "LISTEN")
                .put("secret", secretoLocal)
                .put("listenPort", puertoLimpio)
                .put("forwardPort", puertoLimpio)
            val resp = llamarControl(puertoControlLocal, req, TIMEOUT_CONTROL_MS)
            if (resp.optBoolean("ok", false)) {
                val nuevo = parsearEstado(resp)
                estadoActual = nuevo
                MotorSincronizacion.notificarCambiosUi(appCtx)
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Consulta el estado actual del nodo Tailscale (Running / NeedsLogin / Starting / Stopped),
     * la URL de login si está pendiente y la lista de dispositivos (peers) de la tailnet.
     */
    fun consultarEstado(
        context: Context,
        iniciarSiHabilitado: Boolean = false
    ): EstadoTailscale {
        val appCtx = context.applicationContext
        val prefs = PreferenciasSeguras(appCtx)

        val activo = procesoActivo?.isAlive == true && puertoControlLocal > 0
        if (!activo) {
            if (iniciarSiHabilitado && prefs.tailscaleHabilitado) {
                return try {
                    iniciar(appCtx)
                } catch (e: Exception) {
                    estadoActual = estadoActual.copy(
                        estado = "Stopped",
                        ultimoError = e.message ?: "Error iniciando Tailscale."
                    )
                    estadoActual
                }
            }
            return estadoActual
        }

        return try {
            val req = JSONObject()
                .put("op", "STATUS")
                .put("secret", secretoLocal)
            val resp = llamarControl(puertoControlLocal, req, TIMEOUT_CONTROL_MS)
            val nuevo = parsearEstado(resp)
            actualizarEstadoYNotificar(appCtx, nuevo)
            nuevo
        } catch (e: Exception) {
            estadoActual = estadoActual.copy(ultimoError = e.message ?: "Sin respuesta del motor Tailscale.")
            estadoActual
        }
    }

    /**
     * Cierra sesión de la cuenta Tailscale integrada y borra el estado local del nodo.
     */
    fun cerrarSesion(context: Context): EstadoTailscale {
        val appCtx = context.applicationContext
        val prefs = PreferenciasSeguras(appCtx)
        prefs.tailscaleAuthKey = ""
        prefs.tailscaleHabilitado = false
        if (BuildConfig.ES_SERVIDOR) {
            prefs.ipTailscaleServidor = ""
        }

        try {
            if (procesoActivo?.isAlive == true && puertoControlLocal > 0) {
                val req = JSONObject()
                    .put("op", "LOGOUT")
                    .put("secret", secretoLocal)
                llamarControl(puertoControlLocal, req, TIMEOUT_CONTROL_MS)
            } else {
                val dir = File(appCtx.filesDir, "tsnet")
                dir.deleteRecursively()
            }
        } catch (_: Exception) {
            try {
                File(appCtx.filesDir, "tsnet").deleteRecursively()
            } catch (_: Exception) {
            }
        }

        val limpio = EstadoTailscale(estado = "Stopped")
        estadoActual = limpio
        MotorSincronizacion.notificarCambiosUi(appCtx)
        return limpio
    }

    fun detener(context: Context? = null) {
        synchronized(lockProceso) {
            try {
                if (procesoActivo?.isAlive == true && puertoControlLocal > 0) {
                    val req = JSONObject()
                        .put("op", "STOP")
                        .put("secret", secretoLocal)
                    llamarControl(puertoControlLocal, req, 3_000)
                }
            } catch (_: Exception) {
            }
            try {
                procesoActivo?.outputStream?.close()
            } catch (_: Exception) {
            }
            try {
                procesoActivo?.destroy()
            } catch (_: Exception) {
            }
            procesoActivo = null
            puertoControlLocal = 0
            estadoActual = EstadoTailscale(estado = "Stopped")
        }
        if (context != null) {
            MotorSincronizacion.notificarCambiosUi(context.applicationContext)
        }
    }

    /**
     * Abre un socket TCP hacia [hostTailscale]:[puerto] a través de la red Tailscale (tsnet).
     * Tras el handshake local `DIAL -> {"ok":true}`, el socket queda conectado en crudo al
     * Servidor remoto para hablar directamente el protocolo cifrado de Sigilo (`ProtocoloWan`).
     */
    fun abrirSocketCliente(
        context: Context,
        hostTailscale: String,
        puerto: Int,
        timeoutMs: Int
    ): Socket {
        if (BuildConfig.ES_SERVIDOR) {
            throw IOException("El puente Tailscale embebido solo está disponible en Sigilo Cliente.")
        }
        val appCtx = context.applicationContext
        val hostLimpio = hostTailscale.trim()
        if (hostLimpio.isEmpty() || puerto !in 1..65535) {
            throw IOException("Introduce una IP o nombre Tailscale y puerto válidos del Servidor.")
        }

        val prefs = PreferenciasSeguras(appCtx)
        val puertoLocal = asegurarProcesoActivo(appCtx)
        if (!estadoActual.estaConectado) {
            val st = if (estadoActual.estado == "Stopped" && prefs.tailscaleHabilitado) {
                iniciar(appCtx)
            } else {
                consultarEstado(appCtx, iniciarSiHabilitado = prefs.tailscaleHabilitado)
            }
            if (!st.estaConectado) {
                val detalle = when {
                    st.necesitaLogin -> "Inicia sesión en tu cuenta Tailscale dentro de la pestaña Conexión."
                    st.ultimoError.isNotBlank() -> st.ultimoError
                    else -> "Tailscale todavía no está conectado (${st.estado})."
                }
                throw IOException(detalle)
            }
        }

        val socket = Socket()
        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.connect(InetSocketAddress("127.0.0.1", puertoLocal), 5_000)
            socket.soTimeout = maxOf(timeoutMs, 15_000)

            // Sin BufferedInputStream para no pre-leer bytes de ProtocoloWan tras {"ok":true}.
            val entrada = DataInputStream(socket.getInputStream())
            val salida = DataOutputStream(socket.getOutputStream())

            escribirTrama(
                salida,
                JSONObject()
                    .put("op", "DIAL")
                    .put("secret", secretoLocal)
                    .put("host", hostLimpio)
                    .put("port", puerto)
                    .put("timeoutMs", timeoutMs.coerceAtLeast(5_000))
            )

            val resp = leerTrama(entrada)
            if (!resp.optBoolean("ok", false)) {
                throw IOException(resp.optString("error", "No se pudo conectar por Tailscale."))
            }

            socket.soTimeout = timeoutMs
            return socket
        } catch (e: Exception) {
            try {
                socket.close()
            } catch (_: Exception) {
            }
            if (e is IOException) throw e
            throw IOException(e.message ?: "Error abriendo socket Tailscale.", e)
        }
    }

    private fun asegurarProcesoActivo(context: Context): Int {
        synchronized(lockProceso) {
            val actual = procesoActivo
            if (actual != null && actual.isAlive && puertoControlLocal > 0) {
                return puertoControlLocal
            }

            val bin = File(context.applicationInfo.nativeLibraryDir, NOMBRE_BINARIO)
            if (!bin.exists()) {
                throw IOException(
                    "No se encontró el motor Tailscale nativo ($NOMBRE_BINARIO) para esta arquitectura."
                )
            }

            val stateDir = File(context.filesDir, "tsnet").apply { mkdirs() }
            val tmpDir = File(stateDir, "tmp").apply { mkdirs() }
            val nuevoSecreto = CriptoWan.generarTokenHex(16)
            val prefs = PreferenciasSeguras(context)

            val pb = ProcessBuilder(bin.absolutePath)
            val env = pb.environment()
            env["SIGILO_TS_DIR"] = stateDir.absolutePath
            env["SIGILO_TS_SECRET"] = nuevoSecreto
            env["SIGILO_TS_HOSTNAME"] = prefs.tailscaleHostname
            env["SIGILO_TS_DNS"] = obtenerDnsSistema(context)
            env["SIGILO_TS_AUTOSTART"] = "0"
            env["HOME"] = stateDir.absolutePath
            env["XDG_CONFIG_HOME"] = stateDir.absolutePath
            env["XDG_CACHE_HOME"] = stateDir.absolutePath
            env["TMPDIR"] = tmpDir.absolutePath

            val proc = try {
                pb.start()
            } catch (e: Exception) {
                throw IOException("No se pudo iniciar el motor Tailscale: ${e.message}", e)
            }

            val puertoFuturo = CompletableFuture<Int>()
            Thread({
                try {
                    BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { br ->
                        var linea: String?
                        while (br.readLine().also { linea = it } != null) {
                            val texto = linea?.trim().orEmpty()
                            if (!puertoFuturo.isDone && texto.startsWith("{")) {
                                try {
                                    val json = JSONObject(texto)
                                    if (json.optBoolean("ready", false)) {
                                        val p = json.optInt("port", 0)
                                        if (p in 1..65535) {
                                            puertoFuturo.complete(p)
                                        }
                                    }
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (!puertoFuturo.isDone) puertoFuturo.completeExceptionally(e)
                } finally {
                    if (!puertoFuturo.isDone) {
                        puertoFuturo.completeExceptionally(IOException("El motor Tailscale finalizó antes de iniciar."))
                    }
                }
            }, "sigilo-tsnet-stdout").apply {
                isDaemon = true
                start()
            }

            Thread({
                try {
                    BufferedReader(InputStreamReader(proc.errorStream, Charsets.UTF_8)).use { br ->
                        while (br.readLine() != null) {
                            // Drenar stderr para evitar bloqueos de búfer.
                        }
                    }
                } catch (_: Exception) {
                }
            }, "sigilo-tsnet-stderr").apply {
                isDaemon = true
                start()
            }

            val puerto = try {
                puertoFuturo.get(TIMEOUT_ARRANQUE_PROCESO_SEG, TimeUnit.SECONDS)
            } catch (e: Exception) {
                try {
                    proc.destroyForcibly()
                } catch (_: Exception) {
                }
                val causa = e.cause ?: e
                throw IOException(causa.message ?: "Tiempo agotado arrancando Tailscale.", causa)
            }

            procesoActivo = proc
            puertoControlLocal = puerto
            secretoLocal = nuevoSecreto
            return puerto
        }
    }

    private fun llamarControl(puerto: Int, req: JSONObject, timeoutMs: Int): JSONObject {
        Socket().use { s ->
            s.tcpNoDelay = true
            s.connect(InetSocketAddress("127.0.0.1", puerto), 5_000)
            s.soTimeout = timeoutMs
            val entrada = DataInputStream(s.getInputStream())
            val salida = DataOutputStream(s.getOutputStream())
            escribirTrama(salida, req)
            return leerTrama(entrada)
        }
    }

    private fun parsearEstado(json: JSONObject): EstadoTailscale {
        val peers = mutableListOf<PeerTailscale>()
        val arr = json.optJSONArray("peers")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val ip = obj.optString("ip").trim()
                if (ip.isEmpty()) continue
                peers.add(
                    PeerTailscale(
                        nombre = obj.optString("name", ip).trim().ifEmpty { ip },
                        dnsName = obj.optString("dnsName", "").trim(),
                        ip = ip,
                        enLinea = obj.optBoolean("online", false),
                        os = obj.optString("os", "").trim()
                    )
                )
            }
        }
        return EstadoTailscale(
            estado = json.optString("state", "Stopped").ifBlank { "Stopped" },
            authUrl = json.optString("authUrl", "").trim(),
            ipTailscale = json.optString("tailscaleIp", "").trim(),
            hostname = json.optString("hostname", "").trim(),
            tailnet = json.optString("tailnet", "").trim(),
            ultimoError = json.optString("lastError", "").trim(),
            puertoEscucha = json.optInt("listenPort", 0),
            errorEscucha = json.optString("listenError", "").trim(),
            peers = peers
        )
    }

    private fun actualizarEstadoYNotificar(context: Context, nuevo: EstadoTailscale) {
        val previo = estadoActual
        estadoActual = nuevo
        val recienConectado = !previo.estaConectado && nuevo.estaConectado
        val cambioRelevante = previo.estado != nuevo.estado ||
            previo.authUrl != nuevo.authUrl ||
            previo.ipTailscale != nuevo.ipTailscale ||
            previo.puertoEscucha != nuevo.puertoEscucha ||
            previo.peers.size != nuevo.peers.size

        val prefs = PreferenciasSeguras(context)
        if (BuildConfig.ES_SERVIDOR) {
            if (nuevo.ipTailscale.isNotBlank() && prefs.ipTailscaleServidor != nuevo.ipTailscale) {
                prefs.ipTailscaleServidor = nuevo.ipTailscale
            }
            if (ServidorSigilo.estaActivo() &&
                ServidorSigilo.puertoActivo > 0 &&
                (recienConectado || (nuevo.estaConectado && nuevo.puertoEscucha != ServidorSigilo.puertoActivo))
            ) {
                configurarEscuchaServidor(context, ServidorSigilo.puertoActivo)
            }
        } else if (recienConectado) {
            if (prefs.modoConexion == ModoConexion.TAILSCALE && prefs.tunelClienteActivo) {
                TunelClienteSigilo.reconectarAhora(context)
            }
        }
        if (cambioRelevante) {
            MotorSincronizacion.notificarCambiosUi(context)
        }
    }

    private fun obtenerDnsSistema(context: Context): String {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val red = cm?.activeNetwork ?: return ""
            val lp = cm.getLinkProperties(red) ?: return ""
            lp.dnsServers.mapNotNull { it.hostAddress }.filter { it.isNotBlank() }.joinToString(",")
        } catch (_: Exception) {
            ""
        }
    }

    private fun escribirTrama(salida: DataOutputStream, json: JSONObject) {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_TRAMA_BYTES) {
            throw IOException("Trama de control Tailscale demasiado grande.")
        }
        salida.writeInt(bytes.size)
        salida.write(bytes)
        salida.flush()
    }

    private fun leerTrama(entrada: DataInputStream): JSONObject {
        val len = try {
            entrada.readInt()
        } catch (e: EOFException) {
            throw IOException("Conexión cerrada por el motor Tailscale.", e)
        }
        if (len <= 0 || len > MAX_TRAMA_BYTES) {
            throw IOException("Trama inválida del motor Tailscale ($len bytes).")
        }
        val bytes = ByteArray(len)
        entrada.readFully(bytes)
        return JSONObject(String(bytes, Charsets.UTF_8))
    }
}
