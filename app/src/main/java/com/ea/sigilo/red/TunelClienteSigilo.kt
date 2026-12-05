package com.ea.sigilo.red

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.location.Location
import android.location.LocationManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import com.ea.sigilo.BuildConfig
import com.ea.sigilo.datos.BaseDatosSync
import com.ea.sigilo.datos.CarpetaSincronizacion
import com.ea.sigilo.datos.DireccionSync
import com.ea.sigilo.datos.DispositivoConfianza
import com.ea.sigilo.datos.ModoConexion
import com.ea.sigilo.datos.PreferenciasSeguras
import com.ea.sigilo.datos.RegistroArchivo
import com.ea.sigilo.seguridad.GestorPermisosAlmacenamiento
import com.ea.sigilo.sincronizacion.ExploradorSaf
import com.ea.sigilo.sincronizacion.MotorSincronizacion
import com.ea.sigilo.sincronizacion.ServicioRegistroNotificaciones
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Túnel inverso saliente y persistente (exclusivo del APK Cliente).
 * El Cliente nunca abre puertos de escucha: inicia y mantiene conexiones salientes
 * autenticadas hacia la IP pública y puerto TCP de cada Servidor vinculado, atendiendo
 * desde ahí las órdenes remotas, streaming HTTP 206 y recepción Servidor→Cliente.
 */
object TunelClienteSigilo {

    private const val TIMEOUT_CONEXION_MS = 12_000
    private const val TIMEOUT_SO_TUNEL_MS = 55_000
    private const val TIMEOUT_CANAL_DATOS_MS = 90_000
    private const val INTERVALO_HEARTBEAT_SEG = 20L

    private val enMarcha = AtomicBoolean(false)
    private var appContext: Context? = null
    private var poolTuneles: ExecutorService? = null
    private var poolOrdenes: ExecutorService? = null
    private var schedulerHeartbeat: ScheduledExecutorService? = null

    private val socketsActivos = ConcurrentHashMap<String, Socket>()
    private val servidoresConectados = ConcurrentHashMap<String, Boolean>()
    private val hilosPorServidor = ConcurrentHashMap<String, AtomicBoolean>()

    fun estaActivo(): Boolean = enMarcha.get()

    fun estaConectadoAServidor(idServidor: String): Boolean = servidoresConectados[idServidor] == true

    fun cantidadServidoresConectados(): Int = servidoresConectados.values.count { it }

    @Synchronized
    fun iniciar(context: Context) {
        if (BuildConfig.ES_SERVIDOR) return
        val ctx = context.applicationContext
        appContext = ctx
        if (!PreferenciasSeguras(ctx).tunelClienteActivo) return

        if (!enMarcha.compareAndSet(false, true)) {
            sincronizarServidores(ctx)
            return
        }

        poolTuneles = Executors.newCachedThreadPool()
        poolOrdenes = Executors.newCachedThreadPool()
        schedulerHeartbeat = Executors.newScheduledThreadPool(2)
        sincronizarServidores(ctx)
        MotorSincronizacion.notificarCambiosUi(ctx)
    }

    @Synchronized
    fun reconectarAhora(context: Context) {
        if (BuildConfig.ES_SERVIDOR) return
        detener()
        iniciar(context)
    }

    @Synchronized
    fun sincronizarServidores(context: Context) {
        if (BuildConfig.ES_SERVIDOR || !enMarcha.get()) return
        val ctx = context.applicationContext
        val activos = BaseDatosSync.obtener(ctx).listarServidoresActivos()
        val idsActivos = activos.map { it.idDispositivo }.toSet()

        // Detener túneles de servidores eliminados o pausados
        for ((id, bandera) in hilosPorServidor) {
            if (!idsActivos.contains(id)) {
                bandera.set(false)
                try {
                    socketsActivos.remove(id)?.close()
                } catch (_: Exception) {
                }
                servidoresConectados[id] = false
                GestorVinculacion.registrarEstadoConexion(id, false)
            }
        }

        // Arrancar túnel para servidores nuevos
        for (srv in activos) {
            val existente = hilosPorServidor[srv.idDispositivo]
            if (existente == null || !existente.get()) {
                val bandera = AtomicBoolean(true)
                hilosPorServidor[srv.idDispositivo] = bandera
                poolTuneles?.execute {
                    bucleTunelServidor(ctx, srv.idDispositivo, bandera)
                }
            }
        }
    }

    @Synchronized
    fun detener() {
        enMarcha.set(false)
        for ((_, bandera) in hilosPorServidor) {
            bandera.set(false)
        }
        hilosPorServidor.clear()
        for ((id, socket) in socketsActivos) {
            try {
                socket.close()
            } catch (_: Exception) {
            }
            servidoresConectados[id] = false
            GestorVinculacion.registrarEstadoConexion(id, false)
        }
        socketsActivos.clear()
        servidoresConectados.clear()

        schedulerHeartbeat?.shutdownNow()
        poolTuneles?.shutdownNow()
        poolOrdenes?.shutdownNow()
        schedulerHeartbeat = null
        poolTuneles = null
        poolOrdenes = null
        appContext?.let { MotorSincronizacion.notificarCambiosUi(it) }
    }

    private fun bucleTunelServidor(context: Context, idServidor: String, bandera: AtomicBoolean) {
        var esperaMs = 2_000L
        while (enMarcha.get() && bandera.get()) {
            val servidor = BaseDatosSync.obtener(context).obtenerDispositivoPorIdRemoto(idServidor)
            val prefs = PreferenciasSeguras(context)
            val modo = prefs.modoConexion
            val tieneDestino = if (servidor == null) {
                false
            } else {
                when (modo) {
                    ModoConexion.TAILSCALE -> servidor.puerto > 0 &&
                        (servidor.ipTailscale.isNotBlank() || ProtocoloWan.esIpTailscale(servidor.ultimaIp))
                    ModoConexion.LOCAL -> servidor.puerto > 0
                }
            }
            if (servidor == null || !servidor.activo || !tieneDestino) {
                break
            }

            val conectadoConExito = conectarYSostenerTunel(context, servidor, bandera)
            if (conectadoConExito) {
                esperaMs = 2_000L
            } else if (modo == ModoConexion.LOCAL && enMarcha.get() && bandera.get()) {
                // Si falló la IP local en caché (cambio de DHCP), buscar el Servidor en la red local
                DescubrimientoLocalSigilo.buscarServidorPorIdSincrono(context, idServidor, 1_400L)
            }

            if (!enMarcha.get() || !bandera.get()) break
            try {
                Thread.sleep(esperaMs)
            } catch (_: InterruptedException) {
                break
            }
            esperaMs = (esperaMs * 2).coerceAtMost(30_000L)
        }
        hilosPorServidor.remove(idServidor, bandera)
        servidoresConectados[idServidor] = false
        GestorVinculacion.registrarEstadoConexion(idServidor, false)
        MotorSincronizacion.notificarCambiosUi(context)
    }

    private fun conectarYSostenerTunel(
        context: Context,
        servidor: DispositivoConfianza,
        bandera: AtomicBoolean
    ): Boolean {
        val prefs = PreferenciasSeguras(context)
        val claveBytes = try {
            CriptoWan.decodificarBase64(servidor.claveCompartidaBase64)
        } catch (_: Exception) {
            return false
        }

        var socket: Socket? = null
        var tareaHeartbeat: java.util.concurrent.ScheduledFuture<*>? = null
        var tuvoSesionValida = false

        try {
            val s = ClienteSigilo.abrirSocketHaciaServidor(
                context = context,
                servidor = servidor,
                timeoutMs = TIMEOUT_CONEXION_MS,
                permitirSondeoLocal = true
            )
            socket = s
            s.tcpNoDelay = true
            s.keepAlive = true
            s.soTimeout = TIMEOUT_SO_TUNEL_MS
            socketsActivos[servidor.idDispositivo] = s

            val salida = DataOutputStream(BufferedOutputStream(s.getOutputStream()))
            val entrada = DataInputStream(BufferedInputStream(s.getInputStream()))
            val lockEscritura = Any()

            val ts = System.currentTimeMillis()
            val nonce = CriptoWan.codificarBase64(CriptoWan.generarBytesAleatorios(12))
            val firma = CriptoWan.calcularHmac(
                claveBytes,
                "CLIENT_TUNNEL|${prefs.idDispositivoLocal}|$ts|$nonce|"
            )

            val ipTsLocal = PuenteTailscaleSigilo.estadoActual.ipTailscale.trim()
            val hostTsLocal = PuenteTailscaleSigilo.estadoActual.hostname.trim().ifBlank { prefs.tailscaleHostname }

            synchronized(lockEscritura) {
                ProtocoloWan.escribirJson(
                    salida,
                    JSONObject().apply {
                        put("accion", "CLIENT_TUNNEL")
                        put("idDispositivo", prefs.idDispositivoLocal)
                        put("nombre", prefs.nombreDispositivoLocal)
                        if (ipTsLocal.isNotBlank()) put("ipTailscale", ipTsLocal)
                        if (hostTsLocal.isNotBlank()) put("hostnameTailscale", hostTsLocal)
                        put("timestamp", ts)
                        put("nonce", nonce)
                        put("firma", firma)
                    }
                )
            }

            val resp = ProtocoloWan.leerJson(entrada)
            val estadoResp = resp.optString("estado")
            if (estadoResp == "REVOKED") {
                bandera.set(false)
                manejarRevocacionDesdeServidor(
                    context,
                    servidor,
                    cerrarTailscale = resp.optBoolean("cerrarTailscale", false)
                )
                return false
            }
            if (estadoResp != "TUNNEL_OK") {
                return false
            }

            tuvoSesionValida = true
            val ipLocalResp = resp.optString("ipLocal", "").trim()
            val hostPublicoResp = resp.optString("hostPublico", "").trim()
            val puertoResp = resp.optInt("puerto", servidor.puerto).takeIf { it in 1..65535 } ?: servidor.puerto
            val relayHostResp = resp.optString("relayHost", "").trim()
            val relayPuertoResp = resp.optInt("relayPuerto", 0)
            val relayTlsResp = resp.optBoolean("relayUsarTls", servidor.relayUsarTls)
            val ipTailscaleResp = resp.optString("ipTailscale", "").trim()
            val nombreResp = resp.optString("nombre", servidor.nombre).trim()
            val dbSync = BaseDatosSync.obtener(context)
            val nuevoWan = if (hostPublicoResp.isNotBlank() &&
                (servidor.ultimaIp.isBlank() || ProtocoloWan.esIpPrivada(servidor.ultimaIp))
            ) {
                hostPublicoResp
            } else {
                servidor.ultimaIp
            }
            if (ipLocalResp.isNotBlank() || nuevoWan != servidor.ultimaIp ||
                nombreResp != servidor.nombre || puertoResp != servidor.puerto
            ) {
                dbSync.actualizarDireccionDispositivo(
                    servidor.idDispositivo,
                    nuevoWan,
                    puertoResp,
                    nombreResp,
                    ipLocal = ipLocalResp.ifBlank { null }
                )
            }
            if (relayHostResp.isNotBlank() && relayPuertoResp in 1..65535) {
                dbSync.actualizarRelayDispositivo(
                    servidor.idDispositivo,
                    relayHostResp,
                    relayPuertoResp,
                    servidor.relayToken.ifBlank { prefs.relayToken },
                    relayTlsResp
                )
            }
            if (ipTailscaleResp.isNotBlank()) {
                dbSync.actualizarIpTailscaleDispositivo(servidor.idDispositivo, ipTailscaleResp, puertoResp, nombreResp)
            }
            servidoresConectados[servidor.idDispositivo] = true
            GestorVinculacion.registrarEstadoConexion(servidor.idDispositivo, true)
            dbSync.marcarUltimaConexionDispositivo(servidor.idDispositivo)
            MotorSincronizacion.notificarCambiosUi(context)

            tareaHeartbeat = schedulerHeartbeat?.scheduleAtFixedRate({
                if (!enMarcha.get() || !bandera.get() || s.isClosed) return@scheduleAtFixedRate
                try {
                    synchronized(lockEscritura) {
                        ProtocoloWan.escribirJson(salida, JSONObject().put("tipo", "HEARTBEAT"))
                    }
                } catch (_: Exception) {
                    try {
                        s.close()
                    } catch (_: Exception) {
                    }
                }
            }, INTERVALO_HEARTBEAT_SEG, INTERVALO_HEARTBEAT_SEG, TimeUnit.SECONDS)

            while (enMarcha.get() && bandera.get() && !s.isClosed) {
                val trama = try {
                    ProtocoloWan.leerJson(entrada)
                } catch (_: SocketTimeoutException) {
                    // Forzar latido para detectar cortes silenciosos de NAT
                    try {
                        synchronized(lockEscritura) {
                            ProtocoloWan.escribirJson(salida, JSONObject().put("tipo", "HEARTBEAT"))
                        }
                        continue
                    } catch (_: Exception) {
                        break
                    }
                }

                GestorVinculacion.registrarEstadoConexion(servidor.idDispositivo, true)
                when (trama.optString("tipo")) {
                    "HEARTBEAT_ACK" -> Unit
                    "REVOKED" -> {
                        bandera.set(false)
                        manejarRevocacionDesdeServidor(
                            context,
                            servidor,
                            cerrarTailscale = trama.optBoolean("cerrarTailscale", false)
                        )
                        break
                    }
                    "REQ" -> {
                        val reqId = trama.optString("reqId")
                        val accion = trama.optString("accion")
                        val payload = trama.optJSONObject("payload") ?: JSONObject()
                        poolOrdenes?.execute {
                            val respuesta = try {
                                despacharOrdenJson(context, servidor, accion, payload)
                            } catch (e: Exception) {
                                JSONObject().apply {
                                    put("estado", "ERROR")
                                    put("mensaje", e.message ?: "Error ejecutando orden en Cliente.")
                                }
                            }
                            try {
                                synchronized(lockEscritura) {
                                    ProtocoloWan.escribirJson(
                                        salida,
                                        JSONObject().apply {
                                            put("tipo", "RESP")
                                            put("reqId", reqId)
                                            put("payload", respuesta)
                                        }
                                    )
                                }
                            } catch (_: Exception) {
                            }
                        }
                    }
                    "OPEN_DATA_CHANNEL" -> {
                        val channelId = trama.optString("channelId")
                        val accion = trama.optString("accion")
                        val payload = trama.optJSONObject("payload") ?: JSONObject()
                        poolOrdenes?.execute {
                            atenderCanalDatosSaliente(context, servidor, channelId, accion, payload)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            tareaHeartbeat?.cancel(true)
            socket?.let { s ->
                socketsActivos.remove(servidor.idDispositivo, s)
                try {
                    s.close()
                } catch (_: Exception) {
                }
            }
            servidoresConectados[servidor.idDispositivo] = false
            GestorVinculacion.registrarEstadoConexion(servidor.idDispositivo, false)
            MotorSincronizacion.notificarCambiosUi(context)
        }
        return tuvoSesionValida
    }

    private fun manejarRevocacionDesdeServidor(
        context: Context,
        servidor: DispositivoConfianza,
        cerrarTailscale: Boolean = false
    ) {
        val db = BaseDatosSync.obtener(context)
        db.revocarDispositivo(servidor.id)
        db.registrarEvento(
            "RED",
            "Vinculación revocada manualmente desde el Servidor «${servidor.nombre}»."
        )
        servidoresConectados[servidor.idDispositivo] = false
        GestorVinculacion.registrarEstadoConexion(servidor.idDispositivo, false)

        if (cerrarTailscale) {
            val quedanOtrosTs = db.listarServidoresActivos().any {
                it.ipTailscale.isNotBlank() || ProtocoloWan.esIpTailscale(it.ultimaIp)
            }
            if (!quedanOtrosTs) {
                try {
                    PuenteTailscaleSigilo.cerrarSesion(context.applicationContext)
                    db.registrarEvento("TAILSCALE", "Sesión Tailscale cerrada tras revocación desde el Servidor.")
                } catch (_: Exception) {
                }
            }
        }

        MotorSincronizacion.notificarCambiosUi(context)
    }

    // --- Despacho de órdenes remotas JSON recibidas desde el Servidor ---

    private fun despacharOrdenJson(
        context: Context,
        servidor: DispositivoConfianza,
        accion: String,
        payload: JSONObject
    ): JSONObject {
        val prefs = PreferenciasSeguras(context)
        return when (accion) {
            "PING" -> JSONObject().apply {
                put("estado", "PONG")
                put("idDispositivo", prefs.idDispositivoLocal)
                put("nombre", prefs.nombreDispositivoLocal)
            }
            "LIST_DIR" -> manejarListarDirectorio(context, payload)
            "LIST_SYNC_FOLDERS" -> manejarListarCarpetasSync(context)
            "ADD_SYNC_FOLDER" -> manejarAgregarCarpetaSync(context, payload)
            "REMOVE_SYNC_FOLDER" -> manejarQuitarCarpetaSync(context, payload)
            "UPDATE_SYNC_FOLDER" -> manejarActualizarCarpetaSync(context, payload)
            "CREATE_DIR" -> manejarCrearDirectorio(context, payload)
            "SET_SYNC_DIRECTION" -> manejarCambiarDireccionSync(context, payload)
            "GET_THUMBNAIL" -> manejarMiniatura(context, servidor, payload)
            "GET_FILE_INFO" -> manejarInfoArchivo(context, payload)
            "DELETE_FILE" -> manejarEliminarArchivo(context, payload)
            "RENAME_FILE" -> manejarRenombrarArchivo(context, payload)
            "TRIGGER_SYNC" -> manejarDispararSync(context, servidor)
            "GET_SYNC_STATUS" -> manejarEstadoSync()
            "GET_LOCATION" -> manejarObtenerUbicacion(context)
            "GET_NOTIFICATIONS" -> manejarObtenerNotificaciones(context, payload)
            "CLEAR_NOTIFICATIONS" -> manejarLimpiarNotificaciones(context)
            "UPDATE_NOTIF_APP_CONFIG" -> manejarActualizarConfigAppNotif(context, payload)
            "GET_UI_CONFIG" -> configuracionUiJson(prefs)
            "SET_UI_CONFIG" -> manejarConfiguracionUi(context, prefs, payload)
            "CANCEL_SYNC" -> {
                MotorSincronizacion.solicitarCancelacion(context.applicationContext)
                JSONObject().put("estado", "CANCEL_OK")
            }
            else -> errorJson("Acción remota no reconocida: $accion")
        }
    }

    // --- Configuración de interfaz que el Servidor decide para este Cliente ---

    private fun configuracionUiJson(prefs: PreferenciasSeguras): JSONObject = JSONObject().apply {
        put("estado", "UI_CONFIG_OK")
        put("mostrarDirectorios", prefs.mostrarDirectoriosCliente)
    }

    private fun manejarConfiguracionUi(
        context: Context,
        prefs: PreferenciasSeguras,
        payload: JSONObject
    ): JSONObject {
        if (payload.has("mostrarDirectorios")) {
            val antes = prefs.mostrarDirectoriosCliente
            prefs.mostrarDirectoriosCliente = payload.optBoolean("mostrarDirectorios", antes)
            if (antes != prefs.mostrarDirectoriosCliente) {
                try {
                    MotorSincronizacion.notificarCambiosUi(context.applicationContext)
                } catch (_: Exception) {
                }
            }
        }
        return configuracionUiJson(prefs)
    }

    // --- Resolución segura sobre todo el almacenamiento compartido del Cliente ---

    private fun obtenerRutasSincronizadas(context: Context): Set<String> {
        val activas = BaseDatosSync.obtener(context).listarCarpetasActivas()
        val rutas = HashSet<String>()
        for (c in activas) {
            val rel = ExploradorSaf.extraerRutaRelativaSiExiste(c.uriArbol)
            if (!rel.isNullOrBlank()) {
                rutas.add(rel.lowercase())
            }
        }
        return rutas
    }

    private fun buscarCarpetaPorRutaRelativa(context: Context, rutaRelativa: String): CarpetaSincronizacion? {
        val norm = ExploradorSaf.normalizarRutaRelativa(rutaRelativa)
        if (norm.isEmpty()) return null
        val todas = BaseDatosSync.obtener(context).listarCarpetas()
        return todas.firstOrNull { c ->
            val rel = ExploradorSaf.extraerRutaRelativaSiExiste(c.uriArbol)
            rel != null && rel.equals(norm, ignoreCase = true)
        }
    }

    /**
     * Resuelve una ruta relativa dentro del almacenamiento compartido del Cliente (/storage/emulated/0).
     * Mantiene compatibilidad con alias antiguos de carpetaRemota si la ruta directa no existe.
     */
    private fun resolverArchivoRemotoSeguro(context: Context, rutaRelativaRaw: String): File? {
        val rutaRelativa = ExploradorSaf.normalizarRutaRelativa(rutaRelativaRaw)
        val directo = ExploradorSaf.resolverArchivoEnAlmacenamientoONull(rutaRelativa)
        if (directo != null && (rutaRelativa.isEmpty() || directo.exists())) {
            return directo
        }

        // Compatibilidad hacia atrás si la ruta empieza por el alias carpetaRemota de una carpeta configurada
        if (rutaRelativa.isNotEmpty()) {
            val segRaiz = rutaRelativa.substringBefore('/')
            val subRuta = if (rutaRelativa.contains('/')) rutaRelativa.substringAfter('/') else ""
            val carpeta = BaseDatosSync.obtener(context).listarCarpetasActivas().firstOrNull {
                ProtocoloWan.sanitizarSegmento(it.carpetaRemota).equals(segRaiz, ignoreCase = true) ||
                    it.carpetaRemota.equals(segRaiz, ignoreCase = true)
            }
            val dirCarpeta = carpeta?.let { ExploradorSaf.resolverDirectorioLocalSiExiste(it.uriArbol) }
            if (dirCarpeta != null) {
                val raizCanon = dirCarpeta.canonicalFile
                val objetivo = if (subRuta.isEmpty()) raizCanon else File(raizCanon, subRuta).canonicalFile
                if (objetivo.path == raizCanon.path || objetivo.path.startsWith("${raizCanon.path}/")) {
                    return objetivo
                }
            }
        }
        return directo
    }

    // --- Canal de datos saliente bajo demanda (GET_FILE_RANGE y PUSH_FILE_TO_CLIENT) ---

    private fun atenderCanalDatosSaliente(
        context: Context,
        servidor: DispositivoConfianza,
        channelId: String,
        accion: String,
        payload: JSONObject
    ) {
        if (channelId.isBlank()) return
        val prefs = PreferenciasSeguras(context)
        val claveBytes = CriptoWan.decodificarBase64(servidor.claveCompartidaBase64)

        try {
            ClienteSigilo.abrirSocketHaciaServidor(
                context = context,
                servidor = servidor,
                timeoutMs = TIMEOUT_CONEXION_MS,
                permitirSondeoLocal = false
            ).use { socket ->
                socket.tcpNoDelay = true
                socket.soTimeout = TIMEOUT_CANAL_DATOS_MS

                val salida = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
                val entrada = DataInputStream(BufferedInputStream(socket.getInputStream()))

                val ts = System.currentTimeMillis()
                val nonce = CriptoWan.codificarBase64(CriptoWan.generarBytesAleatorios(12))
                val firma = CriptoWan.calcularHmac(
                    claveBytes,
                    "DATA_CHANNEL_ATTACH|${prefs.idDispositivoLocal}|$ts|$nonce|$channelId"
                )
                ProtocoloWan.escribirJson(
                    salida,
                    JSONObject().apply {
                        put("accion", "DATA_CHANNEL_ATTACH")
                        put("channelId", channelId)
                        put("idDispositivo", prefs.idDispositivoLocal)
                        put("timestamp", ts)
                        put("nonce", nonce)
                        put("firma", firma)
                    }
                )

                when (accion) {
                    "GET_FILE_RANGE" -> servirRangoPorCanal(context, claveBytes, payload, salida)
                    "PUSH_FILE_TO_CLIENT" -> recibirArchivoDesdeServidorPorCanal(context, servidor, claveBytes, payload, entrada, salida)
                    else -> ProtocoloWan.escribirJson(salida, errorJson("Acción de canal de datos inválida."))
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun servirRangoPorCanal(
        context: Context,
        claveBytes: ByteArray,
        payload: JSONObject,
        salida: DataOutputStream
    ) {
        val rutaRelativa = ExploradorSaf.normalizarRutaRelativa(payload.optString("rutaRelativa", ""))
        val offset = payload.optLong("offset", 0L).coerceAtLeast(0L)
        val longitudSolicitada = payload.optLong("longitud", -1L)

        if (!GestorPermisosAlmacenamiento.tienePermisoCompleto(context)) {
            ProtocoloWan.escribirJson(salida, errorJson("El Cliente no tiene concedido «Acceso a todos los archivos»."))
            return
        }
        val archivo = resolverArchivoRemotoSeguro(context, rutaRelativa)
        if (archivo == null || !archivo.exists() || !archivo.isFile) {
            ProtocoloWan.escribirJson(salida, errorJson("Archivo no encontrado."))
            return
        }

        val tamanoTotal = archivo.length()
        if (offset >= tamanoTotal && tamanoTotal > 0L) {
            ProtocoloWan.escribirJson(salida, errorJson("Rango fuera de los límites del archivo."))
            return
        }
        val restante = (tamanoTotal - offset).coerceAtLeast(0L)
        val bytesAEnviar = if (longitudSolicitada > 0L) minOf(longitudSolicitada, restante) else restante

        ProtocoloWan.escribirJson(
            salida,
            JSONObject().apply {
                put("estado", "RANGE_OK")
                put("tamanoTotal", tamanoTotal)
                put("bytesEnviados", bytesAEnviar)
                put("mimeType", ExploradorSaf.deducirMimeType(archivo.name))
            }
        )

        RandomAccessFile(archivo, "r").use { raf ->
            raf.seek(offset)
            val streamAcotado = object : InputStream() {
                private var quedan = bytesAEnviar
                override fun read(): Int {
                    if (quedan <= 0L) return -1
                    val b = raf.read()
                    if (b != -1) quedan--
                    return b
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (quedan <= 0L) return -1
                    val aLeer = minOf(len.toLong(), quedan).toInt()
                    val leidos = raf.read(b, off, aLeer)
                    if (leidos > 0) quedan -= leidos
                    return leidos
                }
            }
            CriptoWan.enviarFlujoCifrado(salida, streamAcotado, claveBytes)
        }
    }

    private fun recibirArchivoDesdeServidorPorCanal(
        context: Context,
        servidor: DispositivoConfianza,
        claveBytes: ByteArray,
        payload: JSONObject,
        entrada: DataInputStream,
        salida: DataOutputStream
    ) {
        val carpetaRemota = payload.optString("carpetaRemota").trim()
        val rutaRelativa = payload.optString("rutaRelativa").trim()
        val rutaDirectorioDestino = payload.optString("rutaDirectorioDestino").trim()
        val ultimaMod = payload.optLong("ultimaModificacion", 0L)
        val subidaDirecta = payload.optBoolean("subidaDirecta", false)

        if (!GestorPermisosAlmacenamiento.tienePermisoCompleto(context)) {
            ProtocoloWan.escribirJson(
                salida,
                errorJson("El Cliente no tiene concedido el permiso «Acceso a todos los archivos».")
            )
            return
        }

        val db = BaseDatosSync.obtener(context)
        val carpetaSync: CarpetaSincronizacion?
        val dirLocal: File

        if (subidaDirecta) {
            val rutaDirRaw = rutaDirectorioDestino.ifBlank { carpetaRemota }
            val dirResuelto = resolverArchivoRemotoSeguro(context, rutaDirRaw)
            if (dirResuelto == null) {
                ProtocoloWan.escribirJson(salida, errorJson("Directorio destino inválido en el Cliente."))
                return
            }
            dirLocal = dirResuelto.canonicalFile
            carpetaSync = buscarCarpetaPorRutaRelativa(context, ExploradorSaf.normalizarRutaRelativa(rutaDirRaw))
        } else {
            val encontrada = db.listarCarpetasActivas().firstOrNull { c ->
                val rel = ExploradorSaf.extraerRutaRelativaSiExiste(c.uriArbol)
                c.carpetaRemota.equals(carpetaRemota, ignoreCase = true) ||
                    ProtocoloWan.sanitizarSegmento(c.carpetaRemota).equals(carpetaRemota, ignoreCase = true) ||
                    (rel != null && rel.equals(ExploradorSaf.normalizarRutaRelativa(carpetaRemota), ignoreCase = true))
            }
            val dirResuelto = encontrada?.let { ExploradorSaf.resolverDirectorioLocalSiExiste(it.uriArbol) }
            if (encontrada == null || dirResuelto == null) {
                ProtocoloWan.escribirJson(
                    salida,
                    errorJson("La carpeta '$carpetaRemota' no está configurada o accesible en el Cliente.")
                )
                return
            }
            if (encontrada.direccionSync == DireccionSync.CLIENTE_A_SERVIDOR) {
                ProtocoloWan.escribirJson(salida, errorJson("Esta carpeta está configurada solo como Cliente → Servidor."))
                return
            }
            carpetaSync = encontrada
            dirLocal = dirResuelto.canonicalFile
        }

        val segmentos = rutaRelativa.split('/')
            .filter { it.isNotBlank() && it != "." && it != ".." }
            .map { ProtocoloWan.sanitizarSegmento(it) }
        val nombreArchivo = segmentos.lastOrNull() ?: "archivo"
        var dirDestino = dirLocal
        if (segmentos.size > 1) {
            for (sub in segmentos.dropLast(1)) {
                dirDestino = File(dirDestino, sub)
            }
        }
        val dirDestinoCanon = dirDestino.canonicalFile
        if (dirDestinoCanon.path != dirLocal.path && !dirDestinoCanon.path.startsWith("${dirLocal.path}/")) {
            ProtocoloWan.escribirJson(salida, errorJson("Ruta de destino fuera del directorio permitido."))
            return
        }

        ProtocoloWan.escribirJson(salida, JSONObject().put("estado", "READY"))

        if (!dirDestinoCanon.exists()) dirDestinoCanon.mkdirs()

        val archivoFinal = File(dirDestinoCanon, nombreArchivo)
        val temporal = File(dirDestinoCanon, ".$nombreArchivo.sigilo.tmp")
        val bytes = FileOutputStream(temporal).use { fos ->
            BufferedOutputStream(fos).use { bos ->
                CriptoWan.recibirFlujoCifrado(entrada, bos, claveBytes)
            }
        }
        if (archivoFinal.exists()) archivoFinal.delete()
        temporal.renameTo(archivoFinal)
        if (ultimaMod > 0L) {
            archivoFinal.setLastModified(ultimaMod)
        }

        val rutaLimpia = segmentos.joinToString("/")
        if (carpetaSync != null) {
            db.guardarRegistroArchivo(
                RegistroArchivo(
                    carpetaId = carpetaSync.id,
                    idDispositivoDestino = servidor.idDispositivo,
                    uriDocumento = Uri.fromFile(archivoFinal).toString(),
                    rutaRelativa = rutaLimpia,
                    nombre = nombreArchivo,
                    tamano = archivoFinal.length(),
                    ultimaModificacion = archivoFinal.lastModified(),
                    fechaSubida = System.currentTimeMillis(),
                    estado = "OK"
                )
            )
        }
        db.marcarUltimaConexionDispositivo(servidor.idDispositivo)
        val tipoEv = if (subidaDirecta) "RECIBIDO" else "DESC"
        val etiquetaDest = carpetaSync?.nombreMostrar ?: rutaDirectorioDestino.ifBlank { carpetaRemota }.ifBlank { "/" }
        db.registrarEvento(tipoEv, "Desde servidor ${servidor.nombre} → $etiquetaDest/$rutaLimpia")
        MotorSincronizacion.notificarCambiosUi(context)

        ProtocoloWan.escribirJson(
            salida,
            JSONObject().apply {
                put("estado", "UPLOAD_OK")
                put("bytes", bytes)
            }
        )
    }

    // --- Implementación local en el Cliente de las órdenes del Servidor ---

    private fun manejarListarDirectorio(context: Context, payload: JSONObject): JSONObject {
        if (!GestorPermisosAlmacenamiento.tienePermisoCompleto(context)) {
            return errorJson(
                "El Cliente aún no tiene concedido «Acceso a todos los archivos». Actívalo en Sigilo Cliente para explorar todos los directorios."
            )
        }
        val rutaRelativa = ExploradorSaf.normalizarRutaRelativa(payload.optString("rutaRelativa", ""))
        val dir = resolverArchivoRemotoSeguro(context, rutaRelativa)
            ?: return errorJson("Ruta fuera del almacenamiento compartido del Cliente.")
        if (!dir.exists() || !dir.isDirectory) {
            return errorJson("El directorio '/$rutaRelativa' no existe en el Cliente.")
        }

        val hijos = ExploradorSaf.listarHijosDirectos(dir)
            ?: return if (ExploradorSaf.esRutaProtegidaAndroid(rutaRelativa)) {
                errorJson("Android protege /$rutaRelativa y bloquea su lectura directa.")
            } else {
                errorJson("No se pudo leer /$rutaRelativa. Verifica el permiso «Acceso a todos los archivos» en Sigilo Cliente.")
            }

        val rutasSync = obtenerRutasSincronizadas(context)
        val array = JSONArray()
        for (hijo in hijos) {
            val relHijo = if (rutaRelativa.isEmpty()) hijo.name else "$rutaRelativa/${hijo.name}"
            val esDir = hijo.isDirectory
            array.put(
                JSONObject().apply {
                    put("nombre", hijo.name)
                    put("rutaRelativa", relHijo)
                    put("esDirectorio", esDir)
                    put("tamano", if (esDir) 0L else hijo.length())
                    put("ultimaModificacion", hijo.lastModified())
                    put("mimeType", if (esDir) "inode/directory" else ExploradorSaf.deducirMimeType(hijo.name))
                    put("estaSincronizada", esDir && rutasSync.contains(relHijo.lowercase()))
                }
            )
        }
        return JSONObject().apply {
            put("estado", "DIR_OK")
            put("rutaActual", rutaRelativa)
            put("rutaAbsoluta", dir.absolutePath)
            put("estaSincronizadaActual", rutaRelativa.isNotEmpty() && rutasSync.contains(rutaRelativa.lowercase()))
            put("entradas", array)
        }
    }

    @Suppress("MissingPermission")
    private fun manejarObtenerUbicacion(context: Context): JSONObject {
        val prefs = PreferenciasSeguras(context)
        if (!prefs.compartirUbicacionConServidor) {
            return errorJson(
                "Ubicación desactivada en Sigilo Cliente. Activa «Permitir localizar este dispositivo» en Ajustes del Cliente."
            )
        }
        val tieneFine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val tieneCoarse = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!tieneFine && !tieneCoarse) {
            return errorJson("Sigilo Cliente no tiene concedido el permiso de ubicación en Android.")
        }

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return errorJson("Servicio de ubicación no disponible en este dispositivo.")

        val proveedoresPreferidos = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            proveedoresPreferidos.add(LocationManager.FUSED_PROVIDER)
        }
        if (tieneFine) {
            proveedoresPreferidos.add(LocationManager.GPS_PROVIDER)
        }
        proveedoresPreferidos.add(LocationManager.NETWORK_PROVIDER)

        var ubicacion: Location? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            for (prov in proveedoresPreferidos) {
                val habilitado = try {
                    lm.isProviderEnabled(prov)
                } catch (_: Exception) {
                    false
                }
                if (!habilitado) continue
                val ref = AtomicReference<Location?>(null)
                val latch = CountDownLatch(1)
                val cancel = CancellationSignal()
                try {
                    lm.getCurrentLocation(prov, cancel, context.mainExecutor) { loc ->
                        ref.set(loc)
                        latch.countDown()
                    }
                    latch.await(6, TimeUnit.SECONDS)
                } catch (_: Exception) {
                } finally {
                    try {
                        cancel.cancel()
                    } catch (_: Exception) {
                    }
                }
                val obtenida = ref.get()
                if (obtenida != null) {
                    ubicacion = obtenida
                    break
                }
            }
        }

        if (ubicacion == null) {
            val candidatos = mutableListOf<Location>()
            val todosProveedores = try {
                lm.getProviders(true)
            } catch (_: Exception) {
                emptyList()
            }
            for (prov in (proveedoresPreferidos + todosProveedores).distinct()) {
                try {
                    lm.getLastKnownLocation(prov)?.let { candidatos.add(it) }
                } catch (_: Exception) {
                }
            }
            ubicacion = candidatos.maxByOrNull { it.time }
        }

        val loc = ubicacion
            ?: return errorJson(
                "No se obtuvo lectura GPS/red todavía. Comprueba que la Ubicación del teléfono esté encendida y con señal."
            )

        val proveedorLegible = when (loc.provider?.lowercase()) {
            "gps" -> "GPS"
            "network" -> "Red / Wi-Fi"
            "fused" -> "Combinado (GPS + Red)"
            "passive" -> "Última lectura del sistema"
            else -> loc.provider ?: "Desconocido"
        }

        BaseDatosSync.obtener(context).registrarEvento(
            "UBICACION",
            "Ubicación consultada desde el Servidor ($proveedorLegible, ±${loc.accuracy.toInt()} m)."
        )

        return JSONObject().apply {
            put("estado", "LOCATION_OK")
            put("latitud", loc.latitude)
            put("longitud", loc.longitude)
            put("precisionMetros", loc.accuracy.toDouble())
            put("altitud", if (loc.hasAltitude()) loc.altitude else 0.0)
            put("proveedor", proveedorLegible)
            put("timestampUbicacion", if (loc.time > 0L) loc.time else System.currentTimeMillis())
        }
    }

    private fun manejarObtenerNotificaciones(context: Context, payload: JSONObject): JSONObject {
        val prefs = PreferenciasSeguras(context)
        if (!prefs.registrarNotificacionesCliente) {
            return errorJson(
                "Registro de notificaciones desactivado en Sigilo Cliente. Actívalo en Ajustes del Cliente."
            )
        }
        val limite = payload.optInt("limite", 500).coerceIn(1, 600)
        val busqueda = payload.optString("busqueda", "").trim()
        val vista = payload.optString("vista", "TODAS").trim().ifBlank { "TODAS" }
        val paquete = payload.optString("paquete", "").trim()
        val db = BaseDatosSync.obtener(context)
        val lista = db.listarNotificaciones(
            limite = limite,
            busqueda = busqueda,
            vista = vista,
            paquete = paquete
        )
        val (total, totalChats, totalEliminadas) = db.contarResumenNotificaciones()
        val estadisticas = db.estadisticasNotificacionesPorApp(limite = 25)
        val apps = db.listarConfigsAppsNotificaciones()
        val permiso = ServicioRegistroNotificaciones.tieneAccesoNotificaciones(context)

        val arr = JSONArray()
        for (n in lista) {
            arr.put(
                JSONObject().apply {
                    put("id", n.id)
                    put("timestamp", n.timestamp)
                    put("paquete", n.paquete)
                    put("nombreApp", n.nombreApp)
                    put("titulo", n.titulo)
                    put("texto", n.texto)
                    put("textoLargo", n.textoLargo)
                    put("subTexto", n.subTexto)
                    put("canal", n.canal)
                    put("claveNotif", n.claveNotif)
                    put("tituloConversacion", n.tituloConversacion)
                    put("personas", n.personas)
                    put("esChat", n.esChat)
                    put("esGrupo", n.esGrupo)
                    put("eliminada", n.eliminada)
                    put("motivoEliminacion", n.motivoEliminacion)
                    put("fechaWhen", n.fechaWhen)
                }
            )
        }

        val arrStats = JSONArray()
        for (st in estadisticas) {
            arrStats.put(
                JSONObject().apply {
                    put("paquete", st.paquete)
                    put("nombreApp", st.nombreApp)
                    put("total", st.total)
                    put("eliminadas", st.eliminadas)
                    put("esChat", st.esChat)
                }
            )
        }

        val arrApps = JSONArray()
        for (appCfg in apps) {
            arrApps.put(
                JSONObject().apply {
                    put("paquete", appCfg.paquete)
                    put("nombreApp", appCfg.nombreApp)
                    put("enListaNegra", appCfg.enListaNegra)
                    put("esChat", appCfg.esChat)
                    put("totalNotificaciones", appCfg.totalNotificaciones)
                    put("ultimaVez", appCfg.ultimaVez)
                }
            )
        }

        return JSONObject().apply {
            put("estado", "NOTIFICATIONS_OK")
            put("permisoConcedido", permiso)
            put("total", total)
            put("totalChats", totalChats)
            put("totalEliminadas", totalEliminadas)
            put("notificaciones", arr)
            put("estadisticas", arrStats)
            put("apps", arrApps)
        }
    }

    private fun manejarLimpiarNotificaciones(context: Context): JSONObject {
        val prefs = PreferenciasSeguras(context)
        if (!prefs.registrarNotificacionesCliente) {
            return errorJson(
                "Registro de notificaciones desactivado en Sigilo Cliente."
            )
        }
        val eliminadas = BaseDatosSync.obtener(context).limpiarNotificaciones()
        return JSONObject().apply {
            put("estado", "NOTIFICATIONS_CLEARED")
            put("eliminadas", eliminadas)
        }
    }

    private fun manejarActualizarConfigAppNotif(context: Context, payload: JSONObject): JSONObject {
        val prefs = PreferenciasSeguras(context)
        if (!prefs.registrarNotificacionesCliente) {
            return errorJson("Registro de notificaciones desactivado en Sigilo Cliente.")
        }
        val paquete = payload.optString("paquete", "").trim()
        if (paquete.isEmpty()) {
            return errorJson("Falta el nombre de paquete de la aplicación.")
        }
        val nombreApp = payload.optString("nombreApp", "").trim()
        val enListaNegra = payload.optBoolean("enListaNegra", false)
        val esChat = payload.optBoolean("esChat", false)
        val guardada = BaseDatosSync.obtener(context).guardarConfigAppNotificacion(
            paquete = paquete,
            nombreApp = nombreApp,
            enListaNegra = enListaNegra,
            esChat = esChat
        )
        ServicioRegistroNotificaciones.actualizarCacheConfigApp(guardada)
        return JSONObject().apply {
            put("estado", "NOTIF_APP_CONFIG_OK")
            put("paquete", guardada.paquete)
            put("nombreApp", guardada.nombreApp)
            put("enListaNegra", guardada.enListaNegra)
            put("esChat", guardada.esChat)
        }
    }

    private fun manejarListarCarpetasSync(context: Context): JSONObject {
        val todas = BaseDatosSync.obtener(context).listarCarpetas()
        val array = JSONArray()
        for (c in todas) {
            val rutaLocal = ExploradorSaf.extraerRutaRelativaSiExiste(c.uriArbol)
                ?: ProtocoloWan.sanitizarSegmento(c.carpetaRemota)
            array.put(
                JSONObject().apply {
                    put("id", c.id)
                    put("rutaLocal", rutaLocal)
                    put("nombreMostrar", c.nombreMostrar)
                    put("carpetaRemota", c.carpetaRemota)
                    put("direccionSync", c.direccionSync.codigo)
                    put("modoCaliente", c.modoCaliente)
                    put("activa", c.activa)
                    put("incluirSubcarpetas", c.incluirSubcarpetas)
                    put("ultimaSincronizacion", c.ultimaSincronizacion)
                    put("archivosSubidos", c.archivosSubidos)
                    put("estadoUltimo", c.estadoUltimo)
                }
            )
        }
        return JSONObject().apply {
            put("estado", "FOLDERS_OK")
            put("carpetas", array)
        }
    }

    private fun manejarAgregarCarpetaSync(context: Context, payload: JSONObject): JSONObject {
        if (!GestorPermisosAlmacenamiento.tienePermisoCompleto(context)) {
            return errorJson("El Cliente no tiene concedido «Acceso a todos los archivos».")
        }
        val rutaRelativa = ExploradorSaf.normalizarRutaRelativa(payload.optString("rutaRelativa", ""))
        if (rutaRelativa.isEmpty()) {
            return errorJson("Selecciona un directorio específico (no la raíz completa).")
        }
        val dir = ExploradorSaf.resolverArchivoEnAlmacenamientoONull(rutaRelativa)
            ?: return errorJson("Ruta fuera del almacenamiento permitido.")
        if (!dir.exists() || !dir.isDirectory) {
            return errorJson("El directorio '/$rutaRelativa' no existe en el Cliente.")
        }

        val direccion = DireccionSync.desdeCodigo(
            payload.optString("direccionSync", DireccionSync.CLIENTE_A_SERVIDOR.codigo)
        )
        val carpetaRemota = payload.optString("carpetaRemota", "").trim()
            .ifBlank { ExploradorSaf.sugerirNombreRemoto(rutaRelativa) }
        val db = BaseDatosSync.obtener(context)

        val existente = buscarCarpetaPorRutaRelativa(context, rutaRelativa)
        val idFinal = if (existente != null) {
            db.actualizarOpcionesCarpeta(
                id = existente.id,
                activa = true,
                modoCaliente = true,
                incluirSubcarpetas = true,
                carpetaRemota = carpetaRemota
            )
            db.actualizarDireccionSyncCarpeta(existente.id, direccion)
            existente.id
        } else {
            db.insertarOActualizarCarpeta(
                CarpetaSincronizacion(
                    uriArbol = ExploradorSaf.crearIdentificadorRutaLocal(rutaRelativa),
                    nombreMostrar = rutaRelativa,
                    carpetaRemota = carpetaRemota,
                    incluirSubcarpetas = true,
                    modoCaliente = true,
                    activa = true,
                    direccionSync = direccion
                )
            )
        }
        db.registrarEvento("SERVIDOR", "Directorio seleccionado por Servidor: /$rutaRelativa (${direccion.etiqueta}).")
        MotorSincronizacion.notificarCambiosUi(context)
        return JSONObject().apply {
            put("estado", "OK")
            put("carpetaId", idFinal)
            put("rutaLocal", rutaRelativa)
            put("carpetaRemota", carpetaRemota)
        }
    }

    private fun manejarQuitarCarpetaSync(context: Context, payload: JSONObject): JSONObject {
        val db = BaseDatosSync.obtener(context)
        val carpetaId = payload.optLong("carpetaId", -1L)
        val rutaRelativa = ExploradorSaf.normalizarRutaRelativa(payload.optString("rutaRelativa", ""))

        val objetivo = (if (carpetaId > 0L) db.obtenerCarpetaPorId(carpetaId) else null)
            ?: (if (rutaRelativa.isNotEmpty()) buscarCarpetaPorRutaRelativa(context, rutaRelativa) else null)
            ?: return errorJson("La carpeta seleccionada no está en la lista de sincronización.")

        db.eliminarCarpeta(objetivo.id)
        com.ea.sigilo.sincronizacion.CarpetasPredeterminadas
            .descartarSiEsPredeterminada(context, objetivo.uriArbol)
        db.registrarEvento("SERVIDOR", "Carpeta quitada de sincronización por Servidor: ${objetivo.nombreMostrar}.")
        MotorSincronizacion.notificarCambiosUi(context)
        return JSONObject().put("estado", "OK")
    }

    private fun manejarActualizarCarpetaSync(context: Context, payload: JSONObject): JSONObject {
        val db = BaseDatosSync.obtener(context)
        val carpetaId = payload.optLong("carpetaId", -1L)
        val rutaRelativa = ExploradorSaf.normalizarRutaRelativa(payload.optString("rutaRelativa", ""))

        val carpeta = (if (carpetaId > 0L) db.obtenerCarpetaPorId(carpetaId) else null)
            ?: (if (rutaRelativa.isNotEmpty()) buscarCarpetaPorRutaRelativa(context, rutaRelativa) else null)
            ?: return errorJson("Carpeta no encontrada en el Cliente.")

        val nuevaActiva = if (payload.has("activa")) payload.optBoolean("activa", carpeta.activa) else carpeta.activa
        val nuevaSubcarpetas = if (payload.has("incluirSubcarpetas")) {
            payload.optBoolean("incluirSubcarpetas", carpeta.incluirSubcarpetas)
        } else {
            carpeta.incluirSubcarpetas
        }
        val nuevoModoCaliente = if (payload.has("modoCaliente")) {
            payload.optBoolean("modoCaliente", carpeta.modoCaliente)
        } else {
            carpeta.modoCaliente
        }
        val nuevaCarpetaRemota = if (payload.has("carpetaRemota")) {
            val raw = payload.optString("carpetaRemota", "").trim()
            if (raw.isNotEmpty()) ProtocoloWan.sanitizarSegmento(raw) else carpeta.carpetaRemota
        } else {
            carpeta.carpetaRemota
        }
        val nuevaDireccion = if (payload.has("direccionSync")) {
            DireccionSync.desdeCodigo(payload.optString("direccionSync", carpeta.direccionSync.codigo))
        } else {
            carpeta.direccionSync
        }

        db.actualizarOpcionesCarpeta(
            id = carpeta.id,
            activa = nuevaActiva,
            modoCaliente = nuevoModoCaliente,
            incluirSubcarpetas = nuevaSubcarpetas,
            carpetaRemota = nuevaCarpetaRemota
        )
        if (nuevaDireccion != carpeta.direccionSync) {
            db.actualizarDireccionSyncCarpeta(carpeta.id, nuevaDireccion)
        }

        val estadoEtiqueta = if (nuevaActiva) "Activa" else "Pausada"
        val subEtiqueta = if (nuevaSubcarpetas) "con subcarpetas" else "solo raíz"
        db.registrarEvento(
            "SERVIDOR",
            "Gobernanza actualizada para '${carpeta.nombreMostrar}': $estadoEtiqueta · ${nuevaDireccion.etiqueta} · $subEtiqueta."
        )
        MotorSincronizacion.notificarCambiosUi(context)
        return JSONObject().put("estado", "OK")
    }

    private fun manejarCrearDirectorio(context: Context, payload: JSONObject): JSONObject {
        if (!GestorPermisosAlmacenamiento.tienePermisoCompleto(context)) {
            return errorJson("El Cliente no tiene permiso de acceso completo al almacenamiento.")
        }
        val rutaPadre = ExploradorSaf.normalizarRutaRelativa(payload.optString("rutaPadre", ""))
        val nombreRaw = payload.optString("nombre", "").trim()
        if (nombreRaw.isEmpty() ||
            nombreRaw == "." ||
            nombreRaw == ".." ||
            nombreRaw.contains('/') ||
            nombreRaw.contains('\\')
        ) {
            return errorJson("Nombre de carpeta inválido.")
        }
        val nombreLimpio = ProtocoloWan.sanitizarSegmento(nombreRaw)
        val nuevaRuta = if (rutaPadre.isEmpty()) nombreLimpio else "$rutaPadre/$nombreLimpio"
        val destino = ExploradorSaf.resolverArchivoEnAlmacenamientoONull(nuevaRuta)
            ?: return errorJson("Ruta fuera del almacenamiento permitido.")
        if (destino.exists()) {
            return errorJson("Ya existe un archivo o carpeta llamado «$nombreLimpio».")
        }
        if (!destino.mkdirs()) {
            return errorJson("No se pudo crear la carpeta «$nombreLimpio» en el Cliente.")
        }
        BaseDatosSync.obtener(context).registrarEvento("SERVIDOR", "Carpeta creada remotamente: /$nuevaRuta")
        MotorSincronizacion.notificarCambiosUi(context)
        return JSONObject().apply {
            put("estado", "OK")
            put("rutaRelativa", nuevaRuta)
            put("nombre", nombreLimpio)
        }
    }

    private fun manejarCambiarDireccionSync(context: Context, payload: JSONObject): JSONObject {
        val carpetaId = payload.optLong("carpetaId", -1L)
        val direccionCodigo = payload.optString("direccionSync", DireccionSync.CLIENTE_A_SERVIDOR.codigo)
        val db = BaseDatosSync.obtener(context)
        val carpeta = db.obtenerCarpetaPorId(carpetaId) ?: return errorJson("Carpeta no encontrada en el Cliente.")
        val nuevaDir = DireccionSync.desdeCodigo(direccionCodigo)
        db.actualizarDireccionSyncCarpeta(carpeta.id, nuevaDir)
        db.registrarEvento("SERVIDOR", "Dirección de '${carpeta.nombreMostrar}' cambiada a: ${nuevaDir.etiqueta}.")
        MotorSincronizacion.notificarCambiosUi(context)
        return JSONObject().put("estado", "OK")
    }

    private fun manejarEliminarArchivo(context: Context, payload: JSONObject): JSONObject {
        if (!GestorPermisosAlmacenamiento.tienePermisoCompleto(context)) {
            return errorJson("El Cliente no tiene permiso de acceso completo al almacenamiento.")
        }
        val rutaRelativa = ExploradorSaf.normalizarRutaRelativa(payload.optString("rutaRelativa", ""))
        if (rutaRelativa.isEmpty()) {
            return errorJson("No se puede eliminar la raíz del almacenamiento.")
        }
        val objetivo = resolverArchivoRemotoSeguro(context, rutaRelativa)
            ?: return errorJson("Ruta fuera del almacenamiento permitido.")
        if (!objetivo.exists()) return errorJson("El archivo o carpeta no existe en el Cliente.")

        val eraDir = objetivo.isDirectory
        val borrado = if (eraDir) objetivo.deleteRecursively() else objetivo.delete()
        if (!borrado) return errorJson("No se pudo eliminar «${objetivo.name}» en el Cliente.")

        val db = BaseDatosSync.obtener(context)
        db.registrarEvento("SERVIDOR", "Eliminado remotamente: /$rutaRelativa")
        MotorSincronizacion.notificarCambiosUi(context)
        return JSONObject().put("estado", "OK")
    }

    private fun manejarRenombrarArchivo(context: Context, payload: JSONObject): JSONObject {
        if (!GestorPermisosAlmacenamiento.tienePermisoCompleto(context)) {
            return errorJson("El Cliente no tiene permiso de acceso completo al almacenamiento.")
        }
        val rutaRelativa = ExploradorSaf.normalizarRutaRelativa(payload.optString("rutaRelativa", ""))
        if (rutaRelativa.isEmpty()) {
            return errorJson("No se puede renombrar la raíz del almacenamiento.")
        }
        val origen = resolverArchivoRemotoSeguro(context, rutaRelativa)
            ?: return errorJson("Ruta fuera del almacenamiento permitido.")

        val nuevoNombreRaw = payload.optString("nuevoNombre", "").trim()
        if (nuevoNombreRaw.isEmpty() ||
            nuevoNombreRaw == "." ||
            nuevoNombreRaw == ".." ||
            nuevoNombreRaw.contains('/') ||
            nuevoNombreRaw.contains('\\') ||
            nuevoNombreRaw.contains('\u0000')
        ) {
            return errorJson("El nuevo nombre no es válido.")
        }

        val nuevoNombre = ProtocoloWan.sanitizarSegmento(nuevoNombreRaw)
        if (!origen.exists()) return errorJson("El archivo o carpeta no existe en el Cliente.")
        val padre = origen.parentFile ?: return errorJson("Directorio padre inválido.")

        val esDir = origen.isDirectory
        val nuevaRuta = if (rutaRelativa.contains('/')) {
            "${rutaRelativa.substringBeforeLast('/')}/$nuevoNombre"
        } else {
            nuevoNombre
        }

        if (origen.name == nuevoNombre) {
            return JSONObject().apply {
                put("estado", "RENAME_OK")
                put("nuevaRuta", nuevaRuta)
                put("nuevoNombre", nuevoNombre)
                put("mimeType", if (esDir) "inode/directory" else ExploradorSaf.deducirMimeType(nuevoNombre))
            }
        }

        val destino = File(padre, nuevoNombre).canonicalFile
        val baseAlmacenamiento = ExploradorSaf.obtenerRaizAlmacenamiento().path
        if (destino.path != baseAlmacenamiento && !destino.path.startsWith("$baseAlmacenamiento/")) {
            return errorJson("Destino fuera del almacenamiento permitido.")
        }
        if (destino.exists() && !origen.absolutePath.equals(destino.absolutePath, ignoreCase = true)) {
            return errorJson("Ya existe un elemento llamado «$nuevoNombre» en esa carpeta.")
        }
        if (!origen.renameTo(destino)) {
            return errorJson("No se pudo renombrar «${origen.name}» a «$nuevoNombre».")
        }

        val db = BaseDatosSync.obtener(context)
        db.registrarEvento("SERVIDOR", "Renombrado remotamente: /$rutaRelativa → /$nuevaRuta")
        MotorSincronizacion.notificarCambiosUi(context)
        return JSONObject().apply {
            put("estado", "RENAME_OK")
            put("nuevaRuta", nuevaRuta)
            put("nuevoNombre", nuevoNombre)
            put("mimeType", if (esDir) "inode/directory" else ExploradorSaf.deducirMimeType(nuevoNombre))
        }
    }

    private fun manejarMiniatura(
        context: Context,
        servidor: DispositivoConfianza,
        payload: JSONObject
    ): JSONObject {
        if (!GestorPermisosAlmacenamiento.tienePermisoCompleto(context)) {
            return errorJson("Sin permiso de almacenamiento en el Cliente.")
        }
        val rutaRelativa = ExploradorSaf.normalizarRutaRelativa(payload.optString("rutaRelativa", ""))
        val archivo = resolverArchivoRemotoSeguro(context, rutaRelativa)
            ?: return errorJson("Ruta fuera del almacenamiento permitido.")
        if (!archivo.exists() || !archivo.isFile) return errorJson("Archivo no encontrado.")

        val mime = ExploradorSaf.deducirMimeType(archivo.name)
        val jpegBytes = generarMiniaturaJpeg(archivo, mime)
        if (jpegBytes == null || jpegBytes.isEmpty()) return errorJson("No se pudo generar miniatura.")

        val claveBytes = CriptoWan.decodificarBase64(servidor.claveCompartidaBase64)
        val cifrada = CriptoWan.cifrarBloqueGcm(claveBytes, jpegBytes)
        return JSONObject().apply {
            put("estado", "THUMB_OK")
            put("datosCifrados", CriptoWan.codificarBase64(cifrada))
        }
    }

    private fun manejarInfoArchivo(context: Context, payload: JSONObject): JSONObject {
        if (!GestorPermisosAlmacenamiento.tienePermisoCompleto(context)) {
            return errorJson("El Cliente no tiene concedido «Acceso a todos los archivos».")
        }
        val rutaRelativa = ExploradorSaf.normalizarRutaRelativa(payload.optString("rutaRelativa", ""))
        val archivo = resolverArchivoRemotoSeguro(context, rutaRelativa)
            ?: return errorJson("Ruta fuera del almacenamiento permitido.")
        if (!archivo.exists() || !archivo.isFile) return errorJson("Archivo no encontrado.")
        return JSONObject().apply {
            put("estado", "INFO_OK")
            put("nombre", archivo.name)
            put("tamano", archivo.length())
            put("ultimaModificacion", archivo.lastModified())
            put("mimeType", ExploradorSaf.deducirMimeType(archivo.name))
        }
    }

    private fun manejarDispararSync(context: Context, servidor: DispositivoConfianza): JSONObject {
        val (iniciada, sesionId) = MotorSincronizacion.iniciarSyncHaciaServidorEnFondo(
            context = context.applicationContext,
            idServidor = servidor.idDispositivo,
            origen = "Servidor (${servidor.nombre})"
        )
        return JSONObject().apply {
            put("estado", if (iniciada) "SYNC_STARTED" else "ALREADY_RUNNING")
            put("sesionId", sesionId)
        }
    }

    private fun manejarEstadoSync(): JSONObject {
        val estado = MotorSincronizacion.obtenerInstantaneaSyncRemota()
        return JSONObject().apply {
            put("estado", "SYNC_STATUS_OK")
            put("enCurso", estado.enCurso)
            put("indeterminado", estado.indeterminado)
            put("porcentaje", estado.porcentaje)
            put("procesados", estado.procesados)
            put("totalArchivos", estado.totalArchivos)
            put("archivoActual", estado.archivoActual)
            put("detalle", estado.detalle)
            put("cancelando", estado.cancelando)
            put("sesionId", estado.sesionId)
            put("ultimoResumen", estado.ultimoResumen)
            put("ultimosSubidos", estado.ultimosSubidos)
            put("ultimosActualizados", estado.ultimosActualizados)
            put("ultimosErrores", estado.ultimosErrores)
            put("ultimoCancelado", estado.ultimoCancelado)
        }
    }

    private fun generarMiniaturaJpeg(archivo: File, mime: String): ByteArray? {
        val bitmap: Bitmap? = try {
            when {
                mime.startsWith("image/") -> {
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(archivo.absolutePath, opts)
                    val maxDim = maxOf(opts.outWidth, opts.outHeight)
                    var sample = 1
                    while (maxDim / sample > 260) {
                        sample *= 2
                    }
                    val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                    BitmapFactory.decodeFile(archivo.absolutePath, decodeOpts)
                }
                mime.startsWith("video/") -> {
                    val mmr = MediaMetadataRetriever()
                    try {
                        mmr.setDataSource(archivo.absolutePath)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                            mmr.getScaledFrameAtTime(
                                1_000_000L,
                                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                260,
                                260
                            ) ?: mmr.getFrameAtTime(0L)
                        } else {
                            mmr.getFrameAtTime(1_000_000L) ?: mmr.getFrameAtTime(0L)
                        }
                    } finally {
                        try {
                            mmr.release()
                        } catch (_: Exception) {
                        }
                    }
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }

        if (bitmap == null) return null
        return try {
            val escalado = if (bitmap.width > 260 || bitmap.height > 260) {
                val factor = 260f / maxOf(bitmap.width, bitmap.height).toFloat()
                Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * factor).toInt().coerceAtLeast(1),
                    (bitmap.height * factor).toInt().coerceAtLeast(1),
                    true
                )
            } else {
                bitmap
            }
            val baos = ByteArrayOutputStream()
            escalado.compress(Bitmap.CompressFormat.JPEG, 74, baos)
            if (escalado !== bitmap) escalado.recycle()
            bitmap.recycle()
            baos.toByteArray()
        } catch (_: Exception) {
            null
        }
    }

    private fun errorJson(mensaje: String): JSONObject {
        return JSONObject().apply {
            put("estado", "ERROR")
            put("mensaje", mensaje)
        }
    }
}
