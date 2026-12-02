package com.ea.sigilo.red

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.os.PowerManager
import android.provider.DocumentsContract
import com.ea.sigilo.BuildConfig
import com.ea.sigilo.datos.BaseDatosSync
import com.ea.sigilo.datos.DispositivoConfianza
import com.ea.sigilo.datos.ModoConexion
import com.ea.sigilo.datos.PreferenciasSeguras
import com.ea.sigilo.datos.RolRemoto
import com.ea.sigilo.seguridad.GestorPermisosAlmacenamiento
import com.ea.sigilo.sincronizacion.MotorSincronizacion
import com.ea.sigilo.widget.WidgetServidorHosts
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Canal de datos TCP bajo demanda abierto por el Cliente hacia el Servidor
 * para streaming de rangos (GET_FILE_RANGE) o envío Servidor→Cliente (PUSH_FILE_TO_CLIENT).
 */
class CanalDatosAdjunto(
    val socket: Socket,
    val entrada: DataInputStream,
    val salida: DataOutputStream
) : AutoCloseable {
    override fun close() {
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }
}

/**
 * Servidor TCP directo por Internet (exclusivo del APK Servidor).
 * Escucha únicamente en el puerto definido por el usuario y atiende:
 * - PAIR: vinculación por código de 6 dígitos / QR (PBKDF2 + AES-256-GCM)
 * - PING: comprobación directa desde el Cliente
 * - UPLOAD_FILE: recepción cifrada de archivos Cliente → Servidor
 * - CLIENT_TUNNEL: túnel inverso persistente autenticado iniciado por cada Cliente
 * - DATA_CHANNEL_ATTACH: canales de datos bajo demanda para streaming, descargas y PUSH_FILE_TO_CLIENT
 */
object ServidorSigilo {

    const val CARPETA_RAIZ_SERVIDOR = "Sigilo Server"

    private const val TIMEOUT_SO_NORMAL_MS = 90_000
    private const val TIMEOUT_SO_TUNEL_MS = 65_000
    private const val TIMEOUT_CANAL_DATOS_MS = 25_000L

    private class SesionTunelCliente(
        val idCliente: String,
        val ipRemota: String,
        val socket: Socket,
        val salida: DataOutputStream
    ) {
        val lockEscritura = Any()
        val solicitudesPendientes = ConcurrentHashMap<String, CompletableFuture<JSONObject>>()

        @Volatile
        var ultimaActividadMs: Long = System.currentTimeMillis()

        fun enviarTrama(json: JSONObject) {
            synchronized(lockEscritura) {
                ProtocoloWan.escribirJson(salida, json)
            }
        }

        fun cerrar(motivo: String = "Túnel cerrado.") {
            try {
                socket.close()
            } catch (_: Exception) {
            }
            val ex = IOException(motivo)
            for ((_, fut) in solicitudesPendientes) {
                fut.completeExceptionally(ex)
            }
            solicitudesPendientes.clear()
        }
    }

    private val enMarcha = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var ejecutorAceptacion: ExecutorService? = null
    private val ejecutorApiTailscale = Executors.newSingleThreadExecutor()
    private val expiracionVerificadaTailscale = ConcurrentHashMap.newKeySet<String>()
    private var ejecutorClientes: ExecutorService? = null

    private val sesionesTunel = ConcurrentHashMap<String, SesionTunelCliente>()
    private val canalesPendientes = ConcurrentHashMap<String, CompletableFuture<CanalDatosAdjunto>>()

    @Volatile
    var puertoActivo: Int = 0
        private set

    @Volatile
    var ultimoErrorInicio: String = ""
        private set

    fun estaActivo(): Boolean = enMarcha.get() && serverSocket?.isClosed == false

    fun tieneTunelActivo(idCliente: String): Boolean {
        val sesion = sesionesTunel[idCliente] ?: return false
        if (sesion.socket.isClosed || !sesion.socket.isConnected) {
            sesionesTunel.remove(idCliente, sesion)
            return false
        }
        val inactivoMs = System.currentTimeMillis() - sesion.ultimaActividadMs
        return inactivoMs < 75_000L
    }

    fun cantidadClientesConectados(): Int {
        return sesionesTunel.keys.count { tieneTunelActivo(it) }
    }

    @Synchronized
    fun iniciar(context: Context): Int {
        if (!BuildConfig.ES_SERVIDOR) return 0
        val appCtx = context.applicationContext
        val prefs = PreferenciasSeguras(appCtx)
        val puertoDeseado = prefs.puertoServidorWan

        if (estaActivo() && puertoActivo == puertoDeseado) {
            actualizarPuenteRelay(appCtx)
            return puertoActivo
        }
        if (estaActivo()) {
            detener(appCtx)
        }

        ultimoErrorInicio = ""
        val socket = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(puertoDeseado))
            }
        } catch (e: Exception) {
            ultimoErrorInicio = "No se pudo abrir el puerto TCP $puertoDeseado: ${e.message ?: "puerto ocupado"}"
            BaseDatosSync.obtener(appCtx).registrarEvento("RED", ultimoErrorInicio)
            MotorSincronizacion.notificarCambiosUi(appCtx)
            return 0
        }

        serverSocket = socket
        puertoActivo = socket.localPort
        enMarcha.set(true)

        ejecutorAceptacion = Executors.newSingleThreadExecutor()
        ejecutorClientes = Executors.newCachedThreadPool()

        ejecutorAceptacion?.execute {
            while (enMarcha.get() && !socket.isClosed) {
                try {
                    val cliente = socket.accept()
                    ejecutorClientes?.execute {
                        manejarConexionEntrante(appCtx, cliente)
                    }
                } catch (_: Exception) {
                    if (!enMarcha.get()) break
                }
            }
        }

        if (prefs.uriCarpetaRecepcion.isBlank()) {
            try {
                obtenerRaizRecepcionPorDefecto(appCtx)
            } catch (_: Exception) {
            }
        }
        BaseDatosSync.obtener(appCtx).registrarEvento(
            "RED",
            "Servidor Sigilo escuchando en el puerto TCP $puertoActivo (Internet y red local)."
        )
        DescubrimientoLocalSigilo.iniciarAnuncioServidor(appCtx, puertoActivo)
        actualizarPuenteRelay(appCtx)
        MotorSincronizacion.notificarCambiosUi(appCtx)
        return puertoActivo
    }

    /**
     * Sincroniza el estado del puente Relay saliente con el modo de conexión y credenciales activas.
     */
    fun actualizarPuenteRelay(context: Context, forzarReinicio: Boolean = false) {
        if (!BuildConfig.ES_SERVIDOR) return
        val appCtx = context.applicationContext
        val prefs = PreferenciasSeguras(appCtx)
        if (estaActivo() && prefs.modoConexion == ModoConexion.RELAY && prefs.relayHost.isNotBlank()) {
            PuenteRelaySigilo.iniciarControlServidor(appCtx, forzarReinicio = forzarReinicio)
        } else {
            PuenteRelaySigilo.detenerControlServidor(appCtx)
        }
    }

    /**
     * Recibe un socket ya emparejado (BRIDGE_OK) desde PuenteRelaySigilo y lo procesa con el
     * mismo protocolo cifrado de Sigilo que una conexión directa.
     */
    internal fun atenderSocketDesdeRelay(context: Context, socket: Socket) {
        val pool = ejecutorClientes
        if (!enMarcha.get() || pool == null || pool.isShutdown) {
            try {
                socket.close()
            } catch (_: Exception) {
            }
            return
        }
        val appCtx = context.applicationContext
        pool.execute {
            manejarConexionEntrante(appCtx, socket, esViaRelay = true)
        }
    }

    @Synchronized
    fun detener(context: Context) {
        enMarcha.set(false)
        puertoActivo = 0
        PuenteRelaySigilo.detenerControlServidor()
        DescubrimientoLocalSigilo.detenerAnuncioServidor()
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null

        for ((id, sesion) in sesionesTunel) {
            sesion.cerrar("Servidor detenido.")
            GestorVinculacion.registrarEstadoConexion(id, false)
        }
        sesionesTunel.clear()

        for ((_, fut) in canalesPendientes) {
            fut.completeExceptionally(IOException("Servidor detenido."))
        }
        canalesPendientes.clear()

        ejecutorAceptacion?.shutdownNow()
        ejecutorClientes?.shutdownNow()
        ejecutorAceptacion = null
        ejecutorClientes = null
        MotorSincronizacion.notificarCambiosUi(context.applicationContext)
    }

    /**
     * Envía una orden JSON al Cliente a través de su túnel inverso persistente y espera la respuesta.
     */
    fun enviarSolicitudPorTunel(
        idCliente: String,
        accion: String,
        payload: JSONObject = JSONObject(),
        timeoutMs: Long = 35_000L
    ): JSONObject {
        val sesion = sesionesTunel[idCliente]
            ?: throw IOException("El Cliente no tiene un túnel activo conectado a este Servidor.")
        if (sesion.socket.isClosed) {
            sesionesTunel.remove(idCliente, sesion)
            GestorVinculacion.registrarEstadoConexion(idCliente, false)
            throw IOException("El túnel del Cliente se ha desconectado.")
        }

        val reqId = CriptoWan.generarTokenHex(10)
        val futuro = CompletableFuture<JSONObject>()
        sesion.solicitudesPendientes[reqId] = futuro

        try {
            val trama = JSONObject().apply {
                put("tipo", "REQ")
                put("reqId", reqId)
                put("accion", accion)
                put("payload", payload)
            }
            sesion.enviarTrama(trama)
            return futuro.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            sesion.solicitudesPendientes.remove(reqId)
            val causa = e.cause ?: e
            throw IOException(causa.message ?: "Sin respuesta del Cliente a través del túnel.", causa)
        }
    }

    /**
     * Solicita al Cliente abrir una conexión saliente dedicada (canal de datos) hacia este Servidor
     * para streaming HTTP 206, descarga cifrada o envío Servidor → Cliente sin bloquear el túnel de control.
     */
    fun abrirCanalDatosConCliente(
        idCliente: String,
        accion: String,
        payload: JSONObject,
        timeoutMs: Long = TIMEOUT_CANAL_DATOS_MS
    ): CanalDatosAdjunto {
        val sesion = sesionesTunel[idCliente]
            ?: throw IOException("El Cliente no está conectado al Servidor en este momento.")
        if (sesion.socket.isClosed) {
            sesionesTunel.remove(idCliente, sesion)
            GestorVinculacion.registrarEstadoConexion(idCliente, false)
            throw IOException("El túnel del Cliente se ha desconectado.")
        }

        val channelId = CriptoWan.generarTokenHex(16)
        val futuro = CompletableFuture<CanalDatosAdjunto>()
        canalesPendientes[channelId] = futuro

        try {
            val orden = JSONObject().apply {
                put("tipo", "OPEN_DATA_CHANNEL")
                put("channelId", channelId)
                put("accion", accion)
                put("payload", payload)
            }
            sesion.enviarTrama(orden)
            return futuro.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            canalesPendientes.remove(channelId)
            val causa = e.cause ?: e
            throw IOException(causa.message ?: "El Cliente no abrió el canal de datos a tiempo.", causa)
        }
    }

    fun desconectarCliente(idCliente: String) {
        val sesion = sesionesTunel.remove(idCliente)
        sesion?.cerrar("Dispositivo pausado en el Servidor.")
        GestorVinculacion.registrarEstadoConexion(idCliente, false)
    }

    /**
     * Revoca manualmente un Cliente desde el Servidor: si mantiene el túnel abierto,
     * le notifica REVOKED para que elimine localmente la vinculación y cierra la sesión.
     */
    fun revocarCliente(idCliente: String, cerrarTailscale: Boolean = false) {
        val sesion = sesionesTunel.remove(idCliente)
        expiracionVerificadaTailscale.removeIf { it.startsWith("$idCliente|") }
        if (sesion != null) {
            try {
                sesion.enviarTrama(
                    JSONObject().apply {
                        put("tipo", "REVOKED")
                        put("cerrarTailscale", cerrarTailscale)
                        put("mensaje", "Vinculación revocada manualmente desde el Servidor.")
                    }
                )
            } catch (_: Exception) {
            }
            sesion.cerrar("Vinculación revocada manualmente desde el Servidor.")
        }
        GestorVinculacion.registrarEstadoConexion(idCliente, false)
    }

    private fun aplicarExpiryDisabledAutomaticoAsync(
        context: Context,
        idCliente: String,
        ipTailscale: String,
        hostnameTailscale: String,
        nombreMostrar: String
    ) {
        val ipTs = ipTailscale.trim()
        if (ipTs.isEmpty() || !ProtocoloWan.esIpTailscale(ipTs)) return
        val appCtx = context.applicationContext
        val prefs = PreferenciasSeguras(appCtx)
        val token = prefs.tailscaleApiKey
        if (!prefs.tailscaleAutoDisableExpiry || token.isBlank()) return

        val claveSesion = "$idCliente|$ipTs"
        if (expiracionVerificadaTailscale.contains(claveSesion)) return

        ejecutorApiTailscale.execute {
            if (expiracionVerificadaTailscale.contains(claveSesion)) return@execute
            try {
                var res = ApiTailscaleServidor.desactivarExpiracionClave(token, ipTs, hostnameTailscale)
                if (!res.exito && res.dispositivo == null) {
                    try {
                        Thread.sleep(2_500L)
                    } catch (_: InterruptedException) {
                        return@execute
                    }
                    res = ApiTailscaleServidor.desactivarExpiracionClave(token, ipTs, hostnameTailscale)
                }
                val db = BaseDatosSync.obtener(appCtx)
                if (res.exito) {
                    expiracionVerificadaTailscale.add(claveSesion)
                    db.registrarEvento("TAILSCALE", "${res.mensaje} ($nombreMostrar · $ipTs)")
                } else {
                    db.registrarEvento("AVISO", "Tailscale Expiry disabled ($nombreMostrar): ${res.mensaje}")
                }
                MotorSincronizacion.notificarCambiosUi(appCtx)
            } catch (e: Exception) {
                BaseDatosSync.obtener(appCtx).registrarEvento(
                    "AVISO",
                    "No se pudo desactivar la expiración en Tailscale para «$nombreMostrar»: ${e.message ?: "red"}"
                )
                MotorSincronizacion.notificarCambiosUi(appCtx)
            }
        }
    }

    private fun manejarConexionEntrante(context: Context, socket: Socket, esViaRelay: Boolean = false) {
        val ipRemota = if (esViaRelay) "Relay" else (socket.inetAddress?.hostAddress ?: "")
        if (!esViaRelay && GestorVinculacion.estaIpBloqueada(ipRemota)) {
            try {
                socket.close()
            } catch (_: Exception) {
            }
            return
        }

        var esConexionLarga = false
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        var wakeLock: PowerManager.WakeLock? = null

        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.soTimeout = TIMEOUT_SO_NORMAL_MS
            val entrada = DataInputStream(BufferedInputStream(socket.getInputStream()))
            val salida = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))

            val cabecera = ProtocoloWan.leerJson(entrada)
            val accion = cabecera.optString("accion")

            when (accion) {
                "CLIENT_TUNNEL" -> {
                    esConexionLarga = true
                    atenderTunelPersistente(context, cabecera, ipRemota, socket, entrada, salida)
                    return
                }
                "DATA_CHANNEL_ATTACH" -> {
                    esConexionLarga = atenderAdjuntarCanalDatos(context, cabecera, ipRemota, socket, entrada, salida)
                    return
                }
            }

            wakeLock = try {
                pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Sigilo:WanRequest")?.apply {
                    setReferenceCounted(false)
                    acquire(180_000L)
                }
            } catch (_: Exception) {
                null
            }

            when (accion) {
                "PAIR" -> atenderVinculacion(context, cabecera, ipRemota, salida)
                "PING" -> atenderPing(context, cabecera, ipRemota, salida)
                "UPLOAD_FILE" -> atenderSubidaDeCliente(context, cabecera, ipRemota, entrada, salida)
                else -> responderError(salida, "Acción no soportada en el Servidor.")
            }
        } catch (e: Exception) {
            if (!esConexionLarga) {
                try {
                    val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
                    responderError(out, e.message ?: "Error procesando solicitud.")
                } catch (_: Exception) {
                }
            }
        } finally {
            try {
                if (wakeLock?.isHeld == true) wakeLock.release()
            } catch (_: Exception) {
            }
            if (!esConexionLarga) {
                try {
                    socket.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    // --- Túnel inverso persistente iniciado por el Cliente ---

    private fun atenderTunelPersistente(
        context: Context,
        cabecera: JSONObject,
        ipRemota: String,
        socket: Socket,
        entrada: DataInputStream,
        salida: DataOutputStream
    ) {
        val idRemoto = cabecera.optString("idDispositivo").trim()
        val ts = cabecera.optLong("timestamp", 0L)
        if (idRemoto.isNotEmpty() &&
            cabecera.optString("nonce").isNotEmpty() &&
            cabecera.optString("firma").isNotEmpty() &&
            CriptoWan.esTimestampValido(ts) &&
            BaseDatosSync.obtener(context).obtenerDispositivoPorIdRemoto(idRemoto) == null
        ) {
            try {
                ProtocoloWan.escribirJson(
                    salida,
                    JSONObject().apply {
                        put("estado", "REVOKED")
                        put("mensaje", "Vinculación revocada manualmente desde el Servidor.")
                    }
                )
            } catch (_: Exception) {
            }
            try {
                socket.close()
            } catch (_: Exception) {
            }
            return
        }

        val peer = autenticarPeer(context, cabecera, "CLIENT_TUNNEL", "", ipRemota)
        if (peer == null || !peer.activo || peer.rolRemoto != RolRemoto.CLIENTE) {
            try {
                responderError(salida, "Cliente no autorizado o pausado en el Servidor.")
            } catch (_: Exception) {
            }
            try {
                socket.close()
            } catch (_: Exception) {
            }
            return
        }

        val db = BaseDatosSync.obtener(context)
        val nombreCliente = cabecera.optString("nombre", peer.nombre).ifBlank { peer.nombre }
        val ipTsCliente = cabecera.optString("ipTailscale", "").trim().ifBlank {
            if (ProtocoloWan.esIpTailscale(ipRemota)) ipRemota else peer.ipTailscale
        }
        val hostTsCliente = cabecera.optString("hostnameTailscale", "").trim().ifBlank { nombreCliente }
        db.actualizarDireccionDispositivo(peer.idDispositivo, ipRemota, 0, nombreCliente)
        if (ipTsCliente.isNotBlank() && ProtocoloWan.esIpTailscale(ipTsCliente)) {
            db.actualizarIpTailscaleDispositivo(peer.idDispositivo, ipTsCliente, 0, nombreCliente)
            aplicarExpiryDisabledAutomaticoAsync(context, peer.idDispositivo, ipTsCliente, hostTsCliente, nombreCliente)
        }
        db.marcarUltimaConexionDispositivo(peer.idDispositivo)

        val nuevaSesion = SesionTunelCliente(
            idCliente = peer.idDispositivo,
            ipRemota = ipRemota,
            socket = socket,
            salida = salida
        )
        val previa = sesionesTunel.put(peer.idDispositivo, nuevaSesion)
        previa?.cerrar("Reemplazado por una nueva conexión de túnel.")

        GestorVinculacion.registrarEstadoConexion(peer.idDispositivo, true)
        val prefs = PreferenciasSeguras(context)

        try {
            val ipLocalSrv = ProtocoloWan.obtenerIpLocalDispositivo()
            val hostPublicoSrv = prefs.hostPublicoServidor.ifBlank { prefs.ipPublicaDetectada }
            nuevaSesion.enviarTrama(
                JSONObject().apply {
                    put("estado", "TUNNEL_OK")
                    put("idDispositivo", prefs.idDispositivoLocal)
                    put("nombre", prefs.nombreDispositivoLocal)
                    put("puerto", puertoActivo)
                    if (ProtocoloWan.esIpPublicaValida(ipLocalSrv)) put("ipLocal", ipLocalSrv)
                    if (hostPublicoSrv.isNotBlank()) put("hostPublico", hostPublicoSrv)
                    agregarDatosRelayRespuesta(this, prefs)
                }
            )
            MotorSincronizacion.notificarCambiosUi(context)
            WidgetServidorHosts.actualizarTodos(context)

            socket.soTimeout = TIMEOUT_SO_TUNEL_MS
            while (enMarcha.get() && !socket.isClosed) {
                val trama = try {
                    ProtocoloWan.leerJson(entrada)
                } catch (_: SocketTimeoutException) {
                    val inactivo = System.currentTimeMillis() - nuevaSesion.ultimaActividadMs
                    if (inactivo > 75_000L) break
                    continue
                }
                nuevaSesion.ultimaActividadMs = System.currentTimeMillis()
                GestorVinculacion.registrarEstadoConexion(peer.idDispositivo, true)

                when (trama.optString("tipo")) {
                    "HEARTBEAT" -> {
                        nuevaSesion.enviarTrama(
                            JSONObject().apply {
                                put("tipo", "HEARTBEAT_ACK")
                                put("ts", System.currentTimeMillis())
                            }
                        )
                    }
                    "RESP" -> {
                        val reqId = trama.optString("reqId")
                        val payload = trama.optJSONObject("payload") ?: JSONObject()
                        nuevaSesion.solicitudesPendientes.remove(reqId)?.complete(payload)
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            val removida = sesionesTunel.remove(peer.idDispositivo, nuevaSesion)
            nuevaSesion.cerrar("Túnel desconectado.")
            if (removida) {
                GestorVinculacion.registrarEstadoConexion(peer.idDispositivo, false)
                MotorSincronizacion.notificarCambiosUi(context)
                WidgetServidorHosts.actualizarTodos(context)
            }
        }
    }

    private fun atenderAdjuntarCanalDatos(
        context: Context,
        cabecera: JSONObject,
        ipRemota: String,
        socket: Socket,
        entrada: DataInputStream,
        salida: DataOutputStream
    ): Boolean {
        val channelId = cabecera.optString("channelId").trim()
        val peer = autenticarPeer(context, cabecera, "DATA_CHANNEL_ATTACH", channelId, ipRemota)
        if (peer == null || !peer.activo || channelId.isEmpty()) {
            try {
                responderError(salida, "Canal de datos no autorizado.")
                socket.close()
            } catch (_: Exception) {
            }
            return false
        }

        val futuro = canalesPendientes.remove(channelId)
        if (futuro == null) {
            try {
                responderError(salida, "Canal de datos expirado o inexistente.")
                socket.close()
            } catch (_: Exception) {
            }
            return false
        }

        socket.soTimeout = TIMEOUT_SO_NORMAL_MS
        val adjunto = CanalDatosAdjunto(socket, entrada, salida)
        if (!futuro.complete(adjunto)) {
            adjunto.close()
            return false
        }
        return true
    }

    // --- Vinculación (PAIR) ---

    private fun atenderVinculacion(
        context: Context,
        cabecera: JSONObject,
        ipRemota: String,
        salida: DataOutputStream
    ) {
        val vigente = GestorVinculacion.obtenerCodigoVigente()
        if (vigente == null) {
            GestorVinculacion.registrarFalloAuthIp(ipRemota)
            responderError(salida, "No hay ningún código de vinculación activo en este Servidor.")
            return
        }

        val idRemoto = cabecera.optString("idDispositivo").trim()
        val nombreRemoto = cabecera.optString("nombre").trim().ifEmpty { "Cliente Sigilo" }
        val salB64 = cabecera.optString("sal")
        val nonce = cabecera.optString("nonce")
        val pruebaHmac = cabecera.optString("prueba")

        if (idRemoto.isEmpty() || salB64.isEmpty() || nonce.isEmpty() || pruebaHmac.isEmpty()) {
            GestorVinculacion.registrarFalloAuthIp(ipRemota)
            responderError(salida, "Solicitud de vinculación incompleta.")
            return
        }

        val sal = CriptoWan.decodificarBase64(salB64)
        val claveTemporal = CriptoWan.derivarClaveVinculacion(vigente.first, sal)
        val mensajePrueba = "PAIR|$idRemoto|$nonce"

        if (!CriptoWan.verificarHmac(claveTemporal, mensajePrueba, pruebaHmac)) {
            GestorVinculacion.registrarFalloVinculacion(ipRemota)
            BaseDatosSync.obtener(context).registrarEvento(
                "SEGURIDAD",
                "Intento de vinculación rechazado desde $ipRemota (código incorrecto)."
            )
            MotorSincronizacion.notificarCambiosUi(context)
            responderError(salida, "Código de vinculación incorrecto.")
            return
        }

        GestorVinculacion.limpiarFalloIp(ipRemota)
        val claveCompartidaB64 = CriptoWan.generarClaveCompartidaBase64()
        val claveCompartidaBytes = CriptoWan.decodificarBase64(claveCompartidaB64)
        val claveCifrada = CriptoWan.cifrarBloqueGcm(claveTemporal, claveCompartidaBytes)

        val db = BaseDatosSync.obtener(context)
        val prefs = PreferenciasSeguras(context)
        val ipTsCliente = cabecera.optString("ipTailscale", "").trim().ifBlank {
            if (ProtocoloWan.esIpTailscale(ipRemota)) ipRemota else ""
        }
        val hostTsCliente = cabecera.optString("hostnameTailscale", "").trim().ifBlank { nombreRemoto }
        db.guardarDispositivoConfianza(
            DispositivoConfianza(
                idDispositivo = idRemoto,
                nombre = nombreRemoto,
                ultimaIp = ipRemota,
                puerto = 0,
                claveCompartidaBase64 = claveCompartidaB64,
                rolRemoto = RolRemoto.CLIENTE,
                activo = true,
                fechaVinculacion = System.currentTimeMillis(),
                ultimaConexion = System.currentTimeMillis(),
                ipTailscale = ipTsCliente
            )
        )
        asegurarCarpetaRecepcionCliente(context, nombreRemoto)
        if (ipTsCliente.isNotBlank() && ProtocoloWan.esIpTailscale(ipTsCliente)) {
            aplicarExpiryDisabledAutomaticoAsync(context, idRemoto, ipTsCliente, hostTsCliente, nombreRemoto)
        }

        GestorVinculacion.consumirCodigoExitoso()
        db.registrarEvento(
            "RED",
            "Cliente «$nombreRemoto» ($ipRemota) vinculado por Internet. Carpeta de recepción creada."
        )
        MotorSincronizacion.notificarCambiosUi(context)
        WidgetServidorHosts.actualizarTodos(context)

        val ipLocalSrv = ProtocoloWan.obtenerIpLocalDispositivo()
        val hostPublicoSrv = prefs.hostPublicoServidor.ifBlank { prefs.ipPublicaDetectada }
        ProtocoloWan.escribirJson(
            salida,
            JSONObject().apply {
                put("estado", "PAIR_OK")
                put("idDispositivo", prefs.idDispositivoLocal)
                put("nombre", prefs.nombreDispositivoLocal)
                put("puerto", puertoActivo)
                if (ProtocoloWan.esIpPublicaValida(ipLocalSrv)) put("ipLocal", ipLocalSrv)
                if (hostPublicoSrv.isNotBlank()) put("hostPublico", hostPublicoSrv)
                agregarDatosRelayRespuesta(this, prefs)
                put("rolAsignadoAlEmisor", RolRemoto.CLIENTE.codigo)
                put("claveCompartidaCifrada", CriptoWan.codificarBase64(claveCifrada))
            }
        )
    }

    private fun atenderPing(
        context: Context,
        cabecera: JSONObject,
        ipRemota: String,
        salida: DataOutputStream
    ) {
        val idRemoto = cabecera.optString("idDispositivo").trim()
        val ts = cabecera.optLong("timestamp", 0L)
        if (idRemoto.isNotEmpty() &&
            cabecera.optString("nonce").isNotEmpty() &&
            cabecera.optString("firma").isNotEmpty() &&
            CriptoWan.esTimestampValido(ts) &&
            BaseDatosSync.obtener(context).obtenerDispositivoPorIdRemoto(idRemoto) == null
        ) {
            ProtocoloWan.escribirJson(
                salida,
                JSONObject().apply {
                    put("estado", "REVOKED")
                    put("mensaje", "Vinculación revocada manualmente desde el Servidor.")
                }
            )
            return
        }

        val peer = autenticarPeer(context, cabecera, "PING", "", ipRemota) ?: run {
            responderError(salida, "Dispositivo no autorizado o firma inválida.")
            return
        }
        val db = BaseDatosSync.obtener(context)
        db.actualizarDireccionDispositivo(
            peer.idDispositivo,
            ipRemota,
            0,
            cabecera.optString("nombre", peer.nombre)
        )
        db.marcarUltimaConexionDispositivo(peer.idDispositivo)
        GestorVinculacion.registrarEstadoConexion(peer.idDispositivo, true)

        val prefs = PreferenciasSeguras(context)
        val ipLocalSrv = ProtocoloWan.obtenerIpLocalDispositivo()
        val hostPublicoSrv = prefs.hostPublicoServidor.ifBlank { prefs.ipPublicaDetectada }
        ProtocoloWan.escribirJson(
            salida,
            JSONObject().apply {
                put("estado", "PONG")
                put("idDispositivo", prefs.idDispositivoLocal)
                put("nombre", prefs.nombreDispositivoLocal)
                put("puerto", puertoActivo)
                if (ProtocoloWan.esIpPublicaValida(ipLocalSrv)) put("ipLocal", ipLocalSrv)
                if (hostPublicoSrv.isNotBlank()) put("hostPublico", hostPublicoSrv)
                agregarDatosRelayRespuesta(this, prefs)
            }
        )
    }

    private fun agregarDatosRelayRespuesta(json: JSONObject, prefs: PreferenciasSeguras) {
        if (prefs.relayHost.isNotBlank() && prefs.relayPuerto in 1..65535) {
            json.put("relayHost", prefs.relayHost)
            json.put("relayPuerto", prefs.relayPuerto)
            json.put("relayUsarTls", prefs.relayUsarTls)
        }
        val ipTs = prefs.ipTailscaleServidor.ifBlank { ProtocoloWan.obtenerIpTailscaleDispositivo() }
        if (ipTs.isNotBlank()) {
            json.put("ipTailscale", ipTs)
        }
    }

    // --- Recepción de archivo en SERVIDOR (Cliente → Servidor) ---

    private fun atenderSubidaDeCliente(
        context: Context,
        cabecera: JSONObject,
        ipRemota: String,
        entrada: DataInputStream,
        salida: DataOutputStream
    ) {
        val carpetaRemota = cabecera.optString("carpetaRemota").trim()
        val rutaRelativa = cabecera.optString("rutaRelativa").trim()
        val mimeType = cabecera.optString("mimeType", "application/octet-stream")
        val tamano = cabecera.optLong("tamano", 0L)
        val ultimaMod = cabecera.optLong("ultimaModificacion", 0L)
        val indiceArchivo = cabecera.optInt("indiceArchivo", 0)
        val totalArchivos = cabecera.optInt("totalArchivos", 0)

        val extraFirma = "$carpetaRemota|$rutaRelativa|$tamano"
        val peer = autenticarPeer(context, cabecera, "UPLOAD_FILE", extraFirma, ipRemota) ?: run {
            responderError(salida, "Dispositivo sin relación de confianza o firma inválida.")
            return
        }
        if (!peer.activo) {
            responderError(salida, "La confianza con este Cliente está pausada en el Servidor.")
            return
        }

        val db = BaseDatosSync.obtener(context)
        db.actualizarDireccionDispositivo(
            peer.idDispositivo,
            ipRemota,
            0,
            cabecera.optString("nombre", peer.nombre)
        )
        GestorVinculacion.registrarEstadoConexion(peer.idDispositivo, true)

        ProtocoloWan.escribirJson(salida, JSONObject().put("estado", "READY"))

        val claveBytes = CriptoWan.decodificarBase64(peer.claveCompartidaBase64)
        val nombreClienteSeguro = ProtocoloWan.sanitizarSegmento(peer.nombre)
        val nombreCarpetaSeguro = ProtocoloWan.sanitizarSegmento(carpetaRemota)
        val nombreArchivo = rutaRelativa.substringAfterLast('/').ifBlank { rutaRelativa }

        MotorSincronizacion.notificarRecepcionPasiva(
            context = context,
            nombreCliente = peer.nombre,
            carpetaRemota = carpetaRemota,
            nombreArchivo = nombreArchivo,
            indiceArchivo = indiceArchivo,
            totalArchivos = totalArchivos,
            bytesRecibidosArchivo = 0L,
            tamanoArchivo = tamano
        )

        val bytesEscritos = try {
            guardarArchivoEnRecepcionServidor(
                context = context,
                nombreCliente = nombreClienteSeguro,
                carpetaDestino = nombreCarpetaSeguro,
                rutaRelativa = rutaRelativa,
                mimeType = mimeType,
                ultimaModificacion = ultimaMod,
                lector = { streamSalida ->
                    var acumulados = 0L
                    val contador = object : OutputStream() {
                        override fun write(b: Int) {
                            streamSalida.write(b)
                            acumulados++
                        }

                        override fun write(b: ByteArray, off: Int, len: Int) {
                            streamSalida.write(b, off, len)
                            acumulados += len
                            MotorSincronizacion.notificarRecepcionPasiva(
                                context = context,
                                nombreCliente = peer.nombre,
                                carpetaRemota = carpetaRemota,
                                nombreArchivo = nombreArchivo,
                                indiceArchivo = indiceArchivo,
                                totalArchivos = totalArchivos,
                                bytesRecibidosArchivo = acumulados,
                                tamanoArchivo = tamano
                            )
                        }

                        override fun flush() {
                            streamSalida.flush()
                        }
                    }
                    CriptoWan.recibirFlujoCifrado(entrada, contador, claveBytes)
                }
            )
        } finally {
            MotorSincronizacion.notificarFinArchivoRecepcionPasiva(
                context = context,
                nombreCliente = peer.nombre,
                carpetaRemota = carpetaRemota,
                nombreArchivo = nombreArchivo,
                indiceArchivo = indiceArchivo,
                totalArchivos = totalArchivos
            )
        }

        db.marcarUltimaConexionDispositivo(peer.idDispositivo)
        db.registrarEvento("RECIBIDO", "${peer.nombre} → $carpetaRemota/$rutaRelativa (${bytesEscritos / 1024L} KB)")
        MotorSincronizacion.notificarCambiosUi(context)

        ProtocoloWan.escribirJson(
            salida,
            JSONObject().apply {
                put("estado", "UPLOAD_OK")
                put("bytes", bytesEscritos)
            }
        )
    }

    // --- Autenticación HMAC con protección anti-fuerza bruta por IP ---

    private fun autenticarPeer(
        context: Context,
        cabecera: JSONObject,
        accion: String,
        extra: String,
        ipRemota: String
    ): DispositivoConfianza? {
        val idRemoto = cabecera.optString("idDispositivo").trim()
        val ts = cabecera.optLong("timestamp", 0L)
        val nonce = cabecera.optString("nonce")
        val firma = cabecera.optString("firma")
        if (idRemoto.isEmpty() || nonce.isEmpty() || firma.isEmpty()) {
            GestorVinculacion.registrarFalloAuthIp(ipRemota)
            return null
        }
        if (!CriptoWan.esTimestampValido(ts)) {
            GestorVinculacion.registrarFalloAuthIp(ipRemota)
            return null
        }

        val peer = BaseDatosSync.obtener(context).obtenerDispositivoPorIdRemoto(idRemoto) ?: run {
            GestorVinculacion.registrarFalloAuthIp(ipRemota)
            return null
        }
        if (peer.claveCompartidaBase64.isEmpty()) return null

        val claveBytes = CriptoWan.decodificarBase64(peer.claveCompartidaBase64)
        val mensaje = "$accion|$idRemoto|$ts|$nonce|$extra"
        return if (CriptoWan.verificarHmac(claveBytes, mensaje, firma)) {
            GestorVinculacion.limpiarFalloIp(ipRemota)
            peer
        } else {
            GestorVinculacion.registrarFalloAuthIp(ipRemota)
            null
        }
    }

    // --- Almacenamiento de archivos recibidos / descargados en el Servidor ---

    fun obtenerRaizRecepcionPorDefecto(context: Context): File {
        if (GestorPermisosAlmacenamiento.tienePermisoCompleto(context)) {
            val externo = Environment.getExternalStorageDirectory()
            if (externo != null && (externo.exists() || externo.mkdirs())) {
                val raizSigilo = File(externo, CARPETA_RAIZ_SERVIDOR)
                if (raizSigilo.exists() || raizSigilo.mkdirs()) {
                    return raizSigilo
                }
            }
        }
        val privada = context.getExternalFilesDir(CARPETA_RAIZ_SERVIDOR)
            ?: File(context.filesDir, CARPETA_RAIZ_SERVIDOR)
        if (!privada.exists()) privada.mkdirs()
        return privada
    }

    fun asegurarCarpetaRecepcionCliente(context: Context, nombreCliente: String): File? {
        val nombreSeguro = ProtocoloWan.sanitizarSegmento(nombreCliente)
        val prefs = PreferenciasSeguras(context)
        val uriRecepcion = prefs.uriCarpetaRecepcion
        if (uriRecepcion.isNotBlank()) {
            try {
                asegurarSubcarpetaEnSaf(context, Uri.parse(uriRecepcion), listOf(nombreSeguro))
                return null
            } catch (_: Exception) {
            }
        }
        val raiz = obtenerRaizRecepcionPorDefecto(context)
        val dirCliente = File(raiz, nombreSeguro)
        if (!dirCliente.exists()) dirCliente.mkdirs()
        return dirCliente
    }

    fun obtenerDirectorioRecepcionLocal(context: Context, nombreCliente: String, carpetaRemota: String): File {
        val raiz = obtenerRaizRecepcionPorDefecto(context)
        return File(
            File(raiz, ProtocoloWan.sanitizarSegmento(nombreCliente)),
            ProtocoloWan.sanitizarSegmento(carpetaRemota)
        )
    }

    fun guardarArchivoDescargado(
        context: Context,
        nombreCliente: String,
        nombreArchivo: String,
        mimeType: String,
        ultimaModificacion: Long,
        lector: (OutputStream) -> Long
    ): Pair<Long, String> {
        val nombreClienteSeguro = ProtocoloWan.sanitizarSegmento(nombreCliente)
        val nombreSeguro = ProtocoloWan.sanitizarSegmento(nombreArchivo)
        val prefs = PreferenciasSeguras(context)
        val uriRecepcion = prefs.uriCarpetaRecepcion

        val bytes = guardarArchivoEnRecepcionServidor(
            context = context,
            nombreCliente = nombreClienteSeguro,
            carpetaDestino = "Descargas",
            rutaRelativa = nombreSeguro,
            mimeType = mimeType,
            ultimaModificacion = ultimaModificacion,
            lector = lector
        )

        val ubicacion = if (uriRecepcion.isNotBlank()) {
            val base = prefs.nombreCarpetaRecepcion.ifBlank { "Carpeta de recepción" }
            "$base/$nombreClienteSeguro/Descargas/$nombreSeguro"
        } else {
            val raiz = obtenerRaizRecepcionPorDefecto(context)
            File(File(File(raiz, nombreClienteSeguro), "Descargas"), nombreSeguro).absolutePath
        }
        return bytes to ubicacion
    }

    private fun guardarArchivoEnRecepcionServidor(
        context: Context,
        nombreCliente: String,
        carpetaDestino: String,
        rutaRelativa: String,
        mimeType: String,
        ultimaModificacion: Long,
        lector: (OutputStream) -> Long
    ): Long {
        val segmentos = rutaRelativa.split('/').filter { it.isNotBlank() }.map { ProtocoloWan.sanitizarSegmento(it) }
        val nombreArchivo = segmentos.lastOrNull() ?: "archivo"
        val subcarpetas = if (segmentos.size > 1) segmentos.dropLast(1) else emptyList()
        val rutaCarpetas = listOf(nombreCliente, carpetaDestino) + subcarpetas

        val prefs = PreferenciasSeguras(context)
        val uriRecepcion = prefs.uriCarpetaRecepcion
        if (uriRecepcion.isNotBlank()) {
            try {
                return guardarEnArbolSaf(context, Uri.parse(uriRecepcion), rutaCarpetas, nombreArchivo, mimeType, lector)
            } catch (_: Exception) {
            }
        }

        val raiz = obtenerRaizRecepcionPorDefecto(context)
        var dir = raiz
        for (seg in rutaCarpetas) {
            dir = File(dir, seg)
        }
        if (!dir.exists()) dir.mkdirs()

        val destino = File(dir, nombreArchivo)
        val temporal = File(dir, ".$nombreArchivo.sigilo.part")
        val bytes = FileOutputStream(temporal).use { fos ->
            BufferedOutputStream(fos).use { bos -> lector(bos) }
        }
        if (destino.exists()) destino.delete()
        temporal.renameTo(destino)
        if (ultimaModificacion > 0L) {
            destino.setLastModified(ultimaModificacion)
        }
        try {
            MediaScannerConnection.scanFile(
                context.applicationContext,
                arrayOf(destino.absolutePath),
                arrayOf(mimeType),
                null
            )
        } catch (_: Exception) {
        }
        return bytes
    }

    private fun asegurarSubcarpetaEnSaf(context: Context, treeUri: Uri, carpetas: List<String>): String {
        val cr = context.contentResolver
        var docIdActual = DocumentsContract.getTreeDocumentId(treeUri)
        for (carpeta in carpetas) {
            val existente = buscarHijoSaf(context, treeUri, docIdActual, carpeta, soloDirectorios = true)
            docIdActual = if (existente != null) {
                existente
            } else {
                val padreUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docIdActual)
                val creadaUri = DocumentsContract.createDocument(
                    cr,
                    padreUri,
                    DocumentsContract.Document.MIME_TYPE_DIR,
                    carpeta
                ) ?: throw IllegalStateException("No se pudo crear subcarpeta SAF: $carpeta")
                DocumentsContract.getDocumentId(creadaUri)
            }
        }
        return docIdActual
    }

    private fun guardarEnArbolSaf(
        context: Context,
        treeUri: Uri,
        carpetas: List<String>,
        nombreArchivo: String,
        mimeType: String,
        lector: (OutputStream) -> Long
    ): Long {
        val cr = context.contentResolver
        val docIdCarpeta = asegurarSubcarpetaEnSaf(context, treeUri, carpetas)

        val archivoExistenteId = buscarHijoSaf(context, treeUri, docIdCarpeta, nombreArchivo, soloDirectorios = false)
        val archivoUri = if (archivoExistenteId != null) {
            DocumentsContract.buildDocumentUriUsingTree(treeUri, archivoExistenteId)
        } else {
            val padreUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docIdCarpeta)
            DocumentsContract.createDocument(
                cr,
                padreUri,
                mimeType.ifBlank { "application/octet-stream" },
                nombreArchivo
            ) ?: throw IllegalStateException("No se pudo crear archivo SAF: $nombreArchivo")
        }

        val salida = cr.openOutputStream(archivoUri, "wt")
            ?: throw IllegalStateException("No se pudo abrir flujo de escritura SAF.")
        return salida.use { os ->
            BufferedOutputStream(os).use { bos -> lector(bos) }
        }
    }

    private fun buscarHijoSaf(
        context: Context,
        treeUri: Uri,
        parentDocId: String,
        nombreBuscado: String,
        soloDirectorios: Boolean
    ): String? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val proy = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        context.contentResolver.query(childrenUri, proy, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) ?: continue
                val nombre = c.getString(1) ?: continue
                val mime = c.getString(2).orEmpty()
                val esDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                if (nombre == nombreBuscado && esDir == soloDirectorios) {
                    return id
                }
            }
        }
        return null
    }

    private fun responderError(salida: DataOutputStream, mensaje: String) {
        ProtocoloWan.escribirJson(
            salida,
            JSONObject().apply {
                put("estado", "ERROR")
                put("mensaje", mensaje)
            }
        )
    }
}
