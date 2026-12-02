package com.ea.sigilo.red

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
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
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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
                    ModoConexion.RELAY -> servidor.relayHost.isNotBlank() || prefs.relayHost.isNotBlank()
                    ModoConexion.LOCAL -> servidor.puerto > 0
                    ModoConexion.INTERNET -> servidor.puerto > 0 &&
                        (servidor.ultimaIp.isNotBlank() || servidor.ipLocal.isNotBlank())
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

            synchronized(lockEscritura) {
                ProtocoloWan.escribirJson(
                    salida,
                    JSONObject().apply {
                        put("accion", "CLIENT_TUNNEL")
                        put("idDispositivo", prefs.idDispositivoLocal)
                        put("nombre", prefs.nombreDispositivoLocal)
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
                manejarRevocacionDesdeServidor(context, servidor)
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
                        manejarRevocacionDesdeServidor(context, servidor)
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

    private fun manejarRevocacionDesdeServidor(context: Context, servidor: DispositivoConfianza) {
        val db = BaseDatosSync.obtener(context)
        db.revocarDispositivo(servidor.id)
        db.registrarEvento(
            "RED",
            "Vinculación revocada manualmente desde el Servidor «${servidor.nombre}»."
        )
        servidoresConectados[servidor.idDispositivo] = false
        GestorVinculacion.registrarEstadoConexion(servidor.idDispositivo, false)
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
            "ADD_SYNC_FOLDER", "REMOVE_SYNC_FOLDER" ->
                errorJson("Solo el usuario en Sigilo Cliente puede añadir o quitar carpetas autorizadas.")
            "SET_SYNC_DIRECTION" -> manejarCambiarDireccionSync(context, payload)
            "GET_THUMBNAIL" -> manejarMiniatura(context, servidor, payload)
            "GET_FILE_INFO" -> manejarInfoArchivo(context, payload)
            "DELETE_FILE" -> manejarEliminarArchivo(context, payload)
            "RENAME_FILE" -> manejarRenombrarArchivo(context, payload)
            "TRIGGER_SYNC" -> manejarDispararSync(context, servidor)
            "GET_SYNC_STATUS" -> manejarEstadoSync()
            "CANCEL_SYNC" -> {
                MotorSincronizacion.solicitarCancelacion(context.applicationContext)
                JSONObject().put("estado", "CANCEL_OK")
            }
            else -> errorJson("Acción remota no reconocida: $accion")
        }
    }

    // --- Resolución estricta de carpetas autorizadas localmente en el Cliente ---

    private data class CarpetaAutorizada(
        val carpeta: CarpetaSincronizacion,
        val segmentoRaiz: String,
        val directorioLocal: File
    )

    private data class RutaAutorizadaResuelta(
        val autorizada: CarpetaAutorizada,
        val archivo: File,
        val subRuta: String,
        val esRaizDeCarpeta: Boolean
    )

    private fun listarCarpetasAutorizadas(context: Context): List<CarpetaAutorizada> {
        val activas = BaseDatosSync.obtener(context).listarCarpetasActivas()
        val usados = HashSet<String>()
        val resultado = mutableListOf<CarpetaAutorizada>()
        for (c in activas) {
            val dir = ExploradorSaf.resolverDirectorioLocalSiExiste(c.uriArbol) ?: continue
            val baseSeg = ProtocoloWan.sanitizarSegmento(c.carpetaRemota)
            val seg = if (usados.add(baseSeg.lowercase())) {
                baseSeg
            } else {
                val alternativo = "${baseSeg}_${c.id}"
                usados.add(alternativo.lowercase())
                alternativo
            }
            resultado.add(CarpetaAutorizada(c, seg, dir.canonicalFile))
        }
        return resultado
    }

    private fun resolverRutaAutorizada(context: Context, rutaRelativaRaw: String): RutaAutorizadaResuelta? {
        val rutaRelativa = ExploradorSaf.normalizarRutaRelativa(rutaRelativaRaw)
        if (rutaRelativa.isEmpty()) return null

        val segRaiz = rutaRelativa.substringBefore('/')
        val subRuta = if (rutaRelativa.contains('/')) rutaRelativa.substringAfter('/') else ""
        val autorizada = listarCarpetasAutorizadas(context)
            .firstOrNull { it.segmentoRaiz.equals(segRaiz, ignoreCase = true) }
            ?: return null

        val raizCanon = autorizada.directorioLocal.canonicalFile
        val objetivo = if (subRuta.isEmpty()) {
            raizCanon
        } else {
            File(raizCanon, subRuta).canonicalFile
        }
        val rutaBase = raizCanon.path
        if (objetivo.path != rutaBase && !objetivo.path.startsWith("$rutaBase/")) {
            return null
        }
        return RutaAutorizadaResuelta(
            autorizada = autorizada,
            archivo = objetivo,
            subRuta = subRuta,
            esRaizDeCarpeta = subRuta.isEmpty()
        )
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

        val resuelta = resolverRutaAutorizada(context, rutaRelativa)
        if (resuelta == null) {
            ProtocoloWan.escribirJson(salida, errorJson("Acceso denegado: ruta fuera de las carpetas autorizadas."))
            return
        }
        val archivo = resuelta.archivo
        if (!archivo.exists() || !archivo.isFile) {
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
        val ultimaMod = payload.optLong("ultimaModificacion", 0L)
        val subidaDirecta = payload.optBoolean("subidaDirecta", false)

        val db = BaseDatosSync.obtener(context)
        val autorizada = listarCarpetasAutorizadas(context).firstOrNull {
            it.segmentoRaiz.equals(carpetaRemota, ignoreCase = true) ||
                it.carpeta.carpetaRemota.equals(carpetaRemota, ignoreCase = true)
        }
        if (autorizada == null) {
            ProtocoloWan.escribirJson(
                salida,
                errorJson("La carpeta '$carpetaRemota' no está autorizada o activa en el Cliente.")
            )
            return
        }
        val carpeta = autorizada.carpeta
        if (!subidaDirecta && carpeta.direccionSync == DireccionSync.CLIENTE_A_SERVIDOR) {
            ProtocoloWan.escribirJson(salida, errorJson("Esta carpeta está configurada solo como Cliente → Servidor."))
            return
        }

        val dirLocal = autorizada.directorioLocal.canonicalFile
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
            ProtocoloWan.escribirJson(salida, errorJson("Ruta de destino fuera de la carpeta autorizada."))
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
        db.guardarRegistroArchivo(
            RegistroArchivo(
                carpetaId = carpeta.id,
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
        db.marcarUltimaConexionDispositivo(servidor.idDispositivo)
        val tipoEv = if (subidaDirecta) "RECIBIDO" else "DESC"
        db.registrarEvento(tipoEv, "Desde servidor ${servidor.nombre} → ${carpeta.nombreMostrar}/$rutaLimpia")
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
                "El Cliente aún no tiene concedido el permiso «Acceso a todos los archivos». Actívalo en Sigilo Cliente."
            )
        }
        val rutaRelativa = ExploradorSaf.normalizarRutaRelativa(payload.optString("rutaRelativa", ""))

        // En la raíz ("") se exponen ÚNICAMENTE las carpetas autorizadas activas por el usuario del Cliente.
        if (rutaRelativa.isEmpty()) {
            val autorizadas = listarCarpetasAutorizadas(context)
            val array = JSONArray()
            for (aut in autorizadas) {
                array.put(
                    JSONObject().apply {
                        put("nombre", aut.carpeta.nombreMostrar)
                        put("rutaRelativa", aut.segmentoRaiz)
                        put("esDirectorio", true)
                        put("tamano", 0L)
                        put("ultimaModificacion", aut.directorioLocal.lastModified())
                        put("mimeType", "inode/directory")
                        put("estaSincronizada", true)
                    }
                )
            }
            return JSONObject().apply {
                put("estado", "DIR_OK")
                put("rutaActual", "")
                put("estaSincronizadaActual", false)
                put("entradas", array)
            }
        }

        val resuelta = resolverRutaAutorizada(context, rutaRelativa)
            ?: return errorJson("Acceso denegado: la ruta no pertenece a una carpeta autorizada en el Cliente.")
        val dir = resuelta.archivo
        if (!dir.exists() || !dir.isDirectory) {
            return errorJson("El directorio '$rutaRelativa' no existe.")
        }

        val hijos = (dir.listFiles() ?: emptyArray())
            .filter { !ExploradorSaf.esArchivoTemporalSigilo(it.name) }
            .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })

        val array = JSONArray()
        for (hijo in hijos) {
            val relHijo = "$rutaRelativa/${hijo.name}"
            val esDir = hijo.isDirectory
            array.put(
                JSONObject().apply {
                    put("nombre", hijo.name)
                    put("rutaRelativa", relHijo)
                    put("esDirectorio", esDir)
                    put("tamano", if (esDir) 0L else hijo.length())
                    put("ultimaModificacion", hijo.lastModified())
                    put("mimeType", if (esDir) "inode/directory" else ExploradorSaf.deducirMimeType(hijo.name))
                    put("estaSincronizada", false)
                }
            )
        }
        return JSONObject().apply {
            put("estado", "DIR_OK")
            put("rutaActual", rutaRelativa)
            put("estaSincronizadaActual", resuelta.esRaizDeCarpeta)
            put("entradas", array)
        }
    }

    private fun manejarListarCarpetasSync(context: Context): JSONObject {
        val autorizadas = listarCarpetasAutorizadas(context)
        val array = JSONArray()
        for (aut in autorizadas) {
            val c = aut.carpeta
            array.put(
                JSONObject().apply {
                    put("id", c.id)
                    put("rutaLocal", aut.segmentoRaiz)
                    put("nombreMostrar", c.nombreMostrar)
                    put("carpetaRemota", aut.segmentoRaiz)
                    put("direccionSync", c.direccionSync.codigo)
                    put("modoCaliente", c.modoCaliente)
                    put("activa", c.activa)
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
        val resuelta = resolverRutaAutorizada(context, rutaRelativa)
            ?: return errorJson("Acceso denegado: ruta fuera de las carpetas autorizadas.")
        if (resuelta.esRaizDeCarpeta) {
            return errorJson("No se puede eliminar la carpeta raíz autorizada desde el Servidor.")
        }

        val objetivo = resuelta.archivo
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
        val resuelta = resolverRutaAutorizada(context, rutaRelativa)
            ?: return errorJson("Acceso denegado: ruta fuera de las carpetas autorizadas.")
        if (resuelta.esRaizDeCarpeta) {
            return errorJson("No se puede renombrar la carpeta raíz autorizada desde el Servidor.")
        }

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
        val origen = resuelta.archivo
        if (!origen.exists()) return errorJson("El archivo o carpeta no existe en el Cliente.")
        val padre = origen.parentFile ?: return errorJson("Directorio padre inválido.")

        val esDir = origen.isDirectory
        val nuevaRuta = "${rutaRelativa.substringBeforeLast('/')}/$nuevoNombre"

        if (origen.name == nuevoNombre) {
            return JSONObject().apply {
                put("estado", "RENAME_OK")
                put("nuevaRuta", nuevaRuta)
                put("nuevoNombre", nuevoNombre)
                put("mimeType", if (esDir) "inode/directory" else ExploradorSaf.deducirMimeType(nuevoNombre))
            }
        }

        val destino = File(padre, nuevoNombre).canonicalFile
        val baseAutorizada = resuelta.autorizada.directorioLocal.canonicalFile.path
        if (destino.path != baseAutorizada && !destino.path.startsWith("$baseAutorizada/")) {
            return errorJson("Destino fuera de la carpeta autorizada.")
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
        val resuelta = resolverRutaAutorizada(context, rutaRelativa)
            ?: return errorJson("Acceso denegado: ruta fuera de las carpetas autorizadas.")
        val archivo = resuelta.archivo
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
        val rutaRelativa = ExploradorSaf.normalizarRutaRelativa(payload.optString("rutaRelativa", ""))
        val resuelta = resolverRutaAutorizada(context, rutaRelativa)
            ?: return errorJson("Acceso denegado: ruta fuera de las carpetas autorizadas.")
        val archivo = resuelta.archivo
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
