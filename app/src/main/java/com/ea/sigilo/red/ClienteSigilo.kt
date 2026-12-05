package com.ea.sigilo.red

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.ea.sigilo.datos.BaseDatosSync
import com.ea.sigilo.datos.CarpetaRemotaCliente
import com.ea.sigilo.datos.ConfigAppNotificacion
import com.ea.sigilo.datos.DireccionSync
import com.ea.sigilo.datos.DispositivoConfianza
import com.ea.sigilo.datos.EntradaRemota
import com.ea.sigilo.datos.EstadisticaAppNotificacion
import com.ea.sigilo.datos.ModoConexion
import com.ea.sigilo.datos.PreferenciasSeguras
import com.ea.sigilo.datos.RegistroNotificacion
import com.ea.sigilo.datos.ResultadoNotificacionesRemotas
import com.ea.sigilo.datos.RolRemoto
import com.ea.sigilo.sincronizacion.ExploradorSaf
import com.ea.sigilo.sincronizacion.MotorSincronizacion
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

data class InfoArchivoRemoto(
    val nombre: String,
    val tamano: Long,
    val ultimaModificacion: Long,
    val mimeType: String
)

data class RespuestaDirectorioRemoto(
    val rutaActual: String,
    val estaSincronizadaActual: Boolean,
    val entradas: List<EntradaRemota>,
    val rutaAbsoluta: String = ""
)

/** Preferencias de interfaz que el Servidor decide para un Cliente. */
data class ConfiguracionUiCliente(
    val mostrarDirectorios: Boolean
)

data class ResultadoRenombradoRemoto(
    val nuevaRuta: String,
    val nuevoNombre: String,
    val mimeType: String
)

data class ResultadoDescargaRemota(
    val bytes: Long,
    val ubicacion: String
)

data class ResultadoDisparoSyncRemota(
    val iniciada: Boolean,
    val sesionId: Long
)

data class EstadoSyncRemota(
    val enCurso: Boolean,
    val indeterminado: Boolean,
    val porcentaje: Int,
    val procesados: Int,
    val totalArchivos: Int,
    val archivoActual: String,
    val detalle: String,
    val cancelando: Boolean,
    val sesionId: Long,
    val ultimoResumen: String,
    val ultimosSubidos: Int,
    val ultimosActualizados: Int,
    val ultimosErrores: Int,
    val ultimoCancelado: Boolean
)

data class UbicacionRemotaCliente(
    val latitud: Double,
    val longitud: Double,
    val precisionMetros: Float,
    val altitud: Double,
    val proveedor: String,
    val timestampUbicacion: Long
)

/**
 * Fachada de red WAN para Sigilo:
 * - En el APK Cliente: conecta de forma directa y saliente a la IP pública (o dominio) y puerto del Servidor
 *   para PAIR, PING y UPLOAD_FILE.
 * - En el APK Servidor: envía todas las órdenes remotas, streaming y PUSH_FILE_TO_CLIENT a cada Cliente
 *   a través de su túnel inverso persistente y canales de datos bajo demanda en [ServidorSigilo].
 */
object ClienteSigilo {

    private const val TIMEOUT_CONEXION_WAN_MS = 12_000
    private const val TIMEOUT_LECTURA_WAN_MS = 90_000

    @Volatile
    private var socketTransferenciaActivo: Socket? = null

    fun cancelarTransferenciaActiva() {
        val s = socketTransferenciaActivo
        socketTransferenciaActivo = null
        try {
            s?.close()
        } catch (_: Exception) {
        }
    }

    /**
     * Resuelve el destino TCP (host, puerto) según el modo activo del Cliente (Internet o Red local).
     * En modo Red local prioriza la IP descubierta en LAN y sondea automáticamente si hace falta.
     */
    fun resolverDestinoServidor(
        context: Context,
        servidor: DispositivoConfianza,
        permitirSondeoLocal: Boolean = true
    ): Pair<String, Int> {
        val prefs = PreferenciasSeguras(context)
        if (prefs.modoConexion == ModoConexion.LOCAL) {
            DescubrimientoLocalSigilo.obtenerServidorPorId(servidor.idDispositivo)?.let { desc ->
                if (desc.ipLocal.isNotBlank()) {
                    return desc.ipLocal to desc.puerto
                }
            }
            if (servidor.ipLocal.isNotBlank()) {
                return servidor.ipLocal.trim() to servidor.puerto
            }
            if (permitirSondeoLocal) {
                DescubrimientoLocalSigilo.buscarServidorPorIdSincrono(context, servidor.idDispositivo)?.let { desc ->
                    if (desc.ipLocal.isNotBlank()) {
                        return desc.ipLocal to desc.puerto
                    }
                }
            }
            val respaldo = servidor.ultimaIp.trim()
            if (respaldo.isNotBlank()) return respaldo to servidor.puerto
            return "" to servidor.puerto
        }
        val hostWan = servidor.ultimaIp.trim().ifBlank { servidor.ipLocal.trim() }
        return hostWan to servidor.puerto
    }

    /**
     * Abre un socket TCP saliente hacia el Servidor según el modo de conexión activo:
     * - TAILSCALE (predeterminado): a través de [PuenteTailscaleSigilo] sin abrir puertos.
     * - LOCAL: conexión directa por Wi-Fi local usando [resolverDestinoServidor].
     */
    fun abrirSocketHaciaServidor(
        context: Context,
        servidor: DispositivoConfianza,
        timeoutMs: Int,
        permitirSondeoLocal: Boolean = true
    ): Socket {
        val prefs = PreferenciasSeguras(context)
        if (prefs.modoConexion == ModoConexion.TAILSCALE) {
            val hostTs = servidor.ipTailscale.trim().ifBlank {
                if (ProtocoloWan.esIpTailscale(servidor.ultimaIp)) servidor.ultimaIp.trim() else ""
            }
            require(hostTs.isNotBlank() && servidor.puerto in 1..65535) {
                "Configura la IP Tailscale (100.x.y.z) del Servidor para conectar por Tailscale."
            }
            return PuenteTailscaleSigilo.abrirSocketCliente(
                context = context,
                hostTailscale = hostTs,
                puerto = servidor.puerto,
                timeoutMs = timeoutMs
            )
        }
        val (hostDestino, puertoDestino) = resolverDestinoServidor(context, servidor, permitirSondeoLocal)
        require(hostDestino.isNotBlank() && puertoDestino in 1..65535) {
            "No se encontró la dirección del Servidor en el modo de conexión activo."
        }
        val socket = Socket()
        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.connect(InetSocketAddress(hostDestino, puertoDestino), timeoutMs)
            socket.soTimeout = timeoutMs
            return socket
        } catch (e: Exception) {
            try {
                socket.close()
            } catch (_: Exception) {
            }
            throw e
        }
    }

    /**
     * Vincula este Cliente con un Servidor remoto (por Internet o red local) usando su IP/dominio,
     * su puerto TCP configurado y el código temporal de 6 dígitos.
     */
    fun vincularConServidor(
        context: Context,
        hostPublico: String,
        puerto: Int,
        codigo6Digitos: String
    ): DispositivoConfianza {
        val hostLimpio = hostPublico.trim()
        require(QrVinculacion.esDireccionValida(hostLimpio)) { "Introduce una IP pública o dominio válido." }
        require(puerto in 1..65535) { "El puerto del Servidor debe estar entre 1 y 65535." }
        val codigoLimpio = codigo6Digitos.filter { it.isDigit() }
        require(codigoLimpio.length == 6) { "El código de vinculación debe tener 6 dígitos." }

        val socket = Socket()
        socket.use { s ->
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(hostLimpio, puerto), TIMEOUT_CONEXION_WAN_MS)
            s.soTimeout = TIMEOUT_LECTURA_WAN_MS
            val (respuesta, claveCompartidaB64) = ejecutarHandshakePairSobreSocket(context, s, codigoLimpio)

            val idRemoto = respuesta.getString("idDispositivo")
            val nombreRemoto = respuesta.optString("nombre", "Servidor Sigilo")
            val ipLocalResp = respuesta.optString("ipLocal", "").trim()
            val hostPublicoResp = respuesta.optString("hostPublico", "").trim()
            val relayHostResp = respuesta.optString("relayHost", "").trim()
            val relayPuertoResp = respuesta.optInt("relayPuerto", 0)
            val relayTlsResp = respuesta.optBoolean("relayUsarTls", true)
            val ipTailscaleResp = respuesta.optString("ipTailscale", "").trim()

            val esPrivada = ProtocoloWan.esIpPrivada(hostLimpio)
            val esTs = ProtocoloWan.esIpTailscale(hostLimpio)
            val ipLocalFinal = if (esPrivada) hostLimpio else ipLocalResp
            val ipTailscaleFinal = if (esTs) hostLimpio else ipTailscaleResp
            val hostWanFinal = if (esPrivada || esTs) {
                hostPublicoResp.ifBlank { hostLimpio }
            } else {
                hostLimpio
            }

            val prefs = PreferenciasSeguras(context)
            val tokenGuardado = if (relayHostResp.isNotBlank() && relayHostResp == prefs.relayHost) {
                prefs.relayToken
            } else {
                ""
            }

            val dispositivo = DispositivoConfianza(
                idDispositivo = idRemoto,
                nombre = nombreRemoto,
                ultimaIp = hostWanFinal,
                ipLocal = ipLocalFinal,
                puerto = puerto,
                claveCompartidaBase64 = claveCompartidaB64,
                rolRemoto = RolRemoto.SERVIDOR,
                activo = true,
                fechaVinculacion = System.currentTimeMillis(),
                ultimaConexion = System.currentTimeMillis(),
                relayHost = relayHostResp,
                relayPuerto = if (relayPuertoResp in 1..65535) relayPuertoResp else 0,
                relayToken = tokenGuardado,
                relayUsarTls = relayTlsResp,
                ipTailscale = ipTailscaleFinal
            )
            BaseDatosSync.obtener(context).guardarDispositivoConfianza(dispositivo)
            val etiquetaVia = if (esPrivada) "red local" else "Internet"
            BaseDatosSync.obtener(context).registrarEvento(
                "RED",
                "Vinculado por $etiquetaVia con el Servidor «$nombreRemoto» ($hostLimpio:$puerto)."
            )
            TunelClienteSigilo.iniciar(context)
            TunelClienteSigilo.sincronizarServidores(context)
            return dispositivo
        }
    }

    /**
     * Vincula este Cliente con un Servidor a través de Tailscale (tsnet embebido en Cliente,
     * app oficial de Tailscale en el Servidor), sin abrir puertos y compatible con CGNAT.
     */
    fun vincularConServidorViaTailscale(
        context: Context,
        hostTailscale: String,
        puerto: Int,
        codigo6Digitos: String
    ): DispositivoConfianza {
        val hostLimpio = hostTailscale.trim()
        require(QrVinculacion.esDireccionValida(hostLimpio)) {
            "Introduce la IP Tailscale (100.x.y.z) o nombre MagicDNS del Servidor."
        }
        require(puerto in 1..65535) { "El puerto del Servidor debe estar entre 1 y 65535." }
        val codigoLimpio = codigo6Digitos.filter { it.isDigit() }
        require(codigoLimpio.length == 6) { "El código de vinculación debe tener 6 dígitos." }

        PuenteTailscaleSigilo.abrirSocketCliente(
            context = context,
            hostTailscale = hostLimpio,
            puerto = puerto,
            timeoutMs = TIMEOUT_CONEXION_WAN_MS
        ).use { socket ->
            socket.soTimeout = TIMEOUT_LECTURA_WAN_MS
            val (respuesta, claveCompartidaB64) = ejecutarHandshakePairSobreSocket(context, socket, codigoLimpio)

            val idRemoto = respuesta.getString("idDispositivo")
            val nombreRemoto = respuesta.optString("nombre", "Servidor Sigilo")
            val ipLocalResp = respuesta.optString("ipLocal", "").trim()
            val hostPublicoResp = respuesta.optString("hostPublico", "").trim()
            val ipTailscaleResp = respuesta.optString("ipTailscale", "").trim().ifBlank { hostLimpio }
            val relayHostResp = respuesta.optString("relayHost", "").trim()
            val relayPuertoResp = respuesta.optInt("relayPuerto", 0)
            val relayTlsResp = respuesta.optBoolean("relayUsarTls", true)

            val dispositivo = DispositivoConfianza(
                idDispositivo = idRemoto,
                nombre = nombreRemoto,
                ultimaIp = hostPublicoResp.ifBlank { ipTailscaleResp },
                ipLocal = ipLocalResp,
                puerto = puerto,
                claveCompartidaBase64 = claveCompartidaB64,
                rolRemoto = RolRemoto.SERVIDOR,
                activo = true,
                fechaVinculacion = System.currentTimeMillis(),
                ultimaConexion = System.currentTimeMillis(),
                relayHost = relayHostResp,
                relayPuerto = if (relayPuertoResp in 1..65535) relayPuertoResp else 0,
                relayUsarTls = relayTlsResp,
                ipTailscale = ipTailscaleResp
            )
            BaseDatosSync.obtener(context).guardarDispositivoConfianza(dispositivo)
            BaseDatosSync.obtener(context).registrarEvento(
                "RED",
                "Vinculado por Tailscale ($ipTailscaleResp:$puerto) con el Servidor «$nombreRemoto»."
            )
            TunelClienteSigilo.iniciar(context)
            TunelClienteSigilo.sincronizarServidores(context)
            return dispositivo
        }
    }

    private fun ejecutarHandshakePairSobreSocket(
        context: Context,
        socket: Socket,
        codigoLimpio: String
    ): Pair<JSONObject, String> {
        val prefs = PreferenciasSeguras(context)
        val sal = CriptoWan.generarBytesAleatorios(16)
        val nonce = CriptoWan.codificarBase64(CriptoWan.generarBytesAleatorios(12))
        val claveTemporal = CriptoWan.derivarClaveVinculacion(codigoLimpio, sal)
        val prueba = CriptoWan.calcularHmac(claveTemporal, "PAIR|${prefs.idDispositivoLocal}|$nonce")

        val salida = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
        val entrada = DataInputStream(BufferedInputStream(socket.getInputStream()))

        val ipTsLocal = PuenteTailscaleSigilo.estadoActual.ipTailscale.trim()
        val hostTsLocal = PuenteTailscaleSigilo.estadoActual.hostname.trim().ifBlank { prefs.tailscaleHostname }

        ProtocoloWan.escribirJson(
            salida,
            JSONObject().apply {
                put("accion", "PAIR")
                put("idDispositivo", prefs.idDispositivoLocal)
                put("nombre", prefs.nombreDispositivoLocal)
                if (ipTsLocal.isNotBlank()) put("ipTailscale", ipTsLocal)
                if (hostTsLocal.isNotBlank()) put("hostnameTailscale", hostTsLocal)
                put("sal", CriptoWan.codificarBase64(sal))
                put("nonce", nonce)
                put("prueba", prueba)
            }
        )

        val respuesta = ProtocoloWan.leerJson(entrada)
        if (respuesta.optString("estado") != "PAIR_OK") {
            throw IllegalStateException(respuesta.optString("mensaje", "Vinculación rechazada por el Servidor."))
        }

        val claveCifrada = CriptoWan.decodificarBase64(respuesta.getString("claveCompartidaCifrada"))
        val claveCompartidaBytes = CriptoWan.descifrarBloqueGcm(claveTemporal, claveCifrada)
        val claveCompartidaB64 = CriptoWan.codificarBase64(claveCompartidaBytes)
        return respuesta to claveCompartidaB64
    }

    fun probarConexion(context: Context, peer: DispositivoConfianza): String {
        return try {
            val resp = if (peer.rolRemoto == RolRemoto.SERVIDOR) {
                ejecutarPingDirectoAServidor(context, peer, TIMEOUT_CONEXION_WAN_MS)
            } else {
                ServidorSigilo.enviarSolicitudPorTunel(peer.idDispositivo, "PING", JSONObject(), 10_000L)
            }
            if (resp.optString("estado") == "REVOKED") {
                GestorVinculacion.registrarEstadoConexion(peer.idDispositivo, false)
                if (peer.rolRemoto == RolRemoto.SERVIDOR) {
                    val db = BaseDatosSync.obtener(context)
                    db.revocarDispositivo(peer.id)
                    db.registrarEvento(
                        "RED",
                        "Vinculación revocada manualmente desde el Servidor «${peer.nombre}»."
                    )
                    TunelClienteSigilo.sincronizarServidores(context)
                    MotorSincronizacion.notificarCambiosUi(context)
                }
                throw IllegalStateException(
                    resp.optString("mensaje", "Vinculación revocada manualmente desde el Servidor.")
                )
            }
            if (resp.optString("estado") != "PONG") {
                GestorVinculacion.registrarEstadoConexion(peer.idDispositivo, false)
                throw IllegalStateException(resp.optString("mensaje", "El dispositivo rechazó la conexión."))
            }
            val nombre = resp.optString("nombre", peer.nombre)
            val ipLocalResp = resp.optString("ipLocal", "").trim()
            val hostPublicoResp = resp.optString("hostPublico", "").trim()
            val relayHostResp = resp.optString("relayHost", "").trim()
            val relayPuertoResp = resp.optInt("relayPuerto", 0)
            val relayTlsResp = resp.optBoolean("relayUsarTls", peer.relayUsarTls)
            val ipTailscaleResp = resp.optString("ipTailscale", "").trim()
            val db = BaseDatosSync.obtener(context)
            val nuevoWan = if (peer.rolRemoto == RolRemoto.SERVIDOR &&
                hostPublicoResp.isNotBlank() &&
                (peer.ultimaIp.isBlank() || ProtocoloWan.esIpPrivada(peer.ultimaIp))
            ) {
                hostPublicoResp
            } else {
                peer.ultimaIp
            }
            db.actualizarDireccionDispositivo(
                peer.idDispositivo,
                nuevoWan,
                peer.puerto,
                nombre,
                ipLocal = ipLocalResp.ifBlank { null }
            )
            if (peer.rolRemoto == RolRemoto.SERVIDOR && relayHostResp.isNotBlank() && relayPuertoResp in 1..65535) {
                val prefsLocal = PreferenciasSeguras(context)
                db.actualizarRelayDispositivo(
                    peer.idDispositivo,
                    relayHostResp,
                    relayPuertoResp,
                    peer.relayToken.ifBlank { prefsLocal.relayToken },
                    relayTlsResp
                )
            }
            if (peer.rolRemoto == RolRemoto.SERVIDOR && ipTailscaleResp.isNotBlank()) {
                db.actualizarIpTailscaleDispositivo(peer.idDispositivo, ipTailscaleResp, peer.puerto, nombre)
            }
            db.marcarUltimaConexionDispositivo(peer.idDispositivo)
            GestorVinculacion.registrarEstadoConexion(peer.idDispositivo, true)
            if (peer.rolRemoto == RolRemoto.SERVIDOR) {
                val prefsLocal = PreferenciasSeguras(context)
                when (prefsLocal.modoConexion) {
                    ModoConexion.TAILSCALE -> {
                        val tsHost = peer.ipTailscale.ifBlank { ipTailscaleResp.ifBlank { peer.ultimaIp } }
                        "Conectado (Tailscale) con $nombre ($tsHost:${peer.puerto})"
                    }
                    ModoConexion.LOCAL -> {
                        val (hostUsado, puertoUsado) = resolverDestinoServidor(context, peer, permitirSondeoLocal = false)
                        "Conectado (Wi-Fi local) con $nombre ($hostUsado:$puertoUsado)"
                    }
                }
            } else {
                "Túnel activo con $nombre (${peer.ultimaIp.ifBlank { "Internet" }})"
            }
        } catch (e: Exception) {
            GestorVinculacion.registrarEstadoConexion(peer.idDispositivo, false)
            throw e
        }
    }

    fun comprobarEnLineaRapido(
        context: Context,
        peer: DispositivoConfianza,
        timeoutMs: Int = 3_500
    ): Boolean {
        return try {
            val ok = if (peer.rolRemoto == RolRemoto.SERVIDOR) {
                if (TunelClienteSigilo.estaConectadoAServidor(peer.idDispositivo)) {
                    true
                } else {
                    val resp = ejecutarPingDirectoAServidor(context, peer, timeoutMs)
                    resp.optString("estado") == "PONG"
                }
            } else {
                if (!ServidorSigilo.tieneTunelActivo(peer.idDispositivo)) {
                    false
                } else {
                    val resp = ServidorSigilo.enviarSolicitudPorTunel(
                        peer.idDispositivo,
                        "PING",
                        JSONObject(),
                        timeoutMs.toLong()
                    )
                    resp.optString("estado") == "PONG"
                }
            }
            GestorVinculacion.registrarEstadoConexion(peer.idDispositivo, ok)
            ok
        } catch (_: Exception) {
            GestorVinculacion.registrarEstadoConexion(peer.idDispositivo, false)
            false
        }
    }

    /**
     * Envía un archivo directamente desde el Cliente hacia la IP pública y puerto del Servidor (UPLOAD_FILE).
     */
    fun subirArchivoAServidor(
        context: Context,
        servidor: DispositivoConfianza,
        carpetaRemota: String,
        rutaRelativa: String,
        mimeType: String,
        tamano: Long,
        ultimaModificacion: Long,
        abrirEntrada: () -> InputStream?,
        estaCancelado: () -> Boolean = { false },
        alAvanzarBytes: ((Long) -> Unit)? = null,
        indiceArchivo: Int = 0,
        totalArchivos: Int = 0
    ) {
        if (estaCancelado()) throw TransferenciaCanceladaException()
        val prefs = PreferenciasSeguras(context)
        val claveBytes = CriptoWan.decodificarBase64(servidor.claveCompartidaBase64)
        val ts = System.currentTimeMillis()
        val nonce = CriptoWan.codificarBase64(CriptoWan.generarBytesAleatorios(12))
        val extra = "$carpetaRemota|$rutaRelativa|$tamano"
        val firma = CriptoWan.calcularHmac(claveBytes, "UPLOAD_FILE|${prefs.idDispositivoLocal}|$ts|$nonce|$extra")

        val flujoLocal = abrirEntrada()
            ?: throw IllegalStateException("No se pudo leer el archivo local '$rutaRelativa'.")

        flujoLocal.use { input ->
            if (estaCancelado()) throw TransferenciaCanceladaException()
            val socket = abrirSocketHaciaServidor(
                context = context,
                servidor = servidor,
                timeoutMs = TIMEOUT_CONEXION_WAN_MS,
                permitirSondeoLocal = true
            )
            socketTransferenciaActivo = socket
            try {
                socket.use { s ->
                    if (estaCancelado()) throw TransferenciaCanceladaException()
                    s.tcpNoDelay = true
                    s.soTimeout = TIMEOUT_LECTURA_WAN_MS

                    val salida = DataOutputStream(BufferedOutputStream(s.getOutputStream()))
                    val entrada = DataInputStream(BufferedInputStream(s.getInputStream()))

                    ProtocoloWan.escribirJson(
                        salida,
                        JSONObject().apply {
                            put("accion", "UPLOAD_FILE")
                            put("idDispositivo", prefs.idDispositivoLocal)
                            put("nombre", prefs.nombreDispositivoLocal)
                            put("carpetaRemota", carpetaRemota)
                            put("rutaRelativa", rutaRelativa)
                            put("mimeType", mimeType)
                            put("tamano", tamano)
                            put("ultimaModificacion", ultimaModificacion)
                            if (totalArchivos > 0) {
                                put("indiceArchivo", indiceArchivo)
                                put("totalArchivos", totalArchivos)
                            }
                            put("timestamp", ts)
                            put("nonce", nonce)
                            put("firma", firma)
                        }
                    )

                    val respReady = ProtocoloWan.leerJson(entrada)
                    if (respReady.optString("estado") != "READY") {
                        throw IllegalStateException(respReady.optString("mensaje", "El Servidor rechazó el archivo."))
                    }

                    CriptoWan.enviarFlujoCifrado(
                        salida = salida,
                        entradaArchivo = input,
                        claveBytes = claveBytes,
                        estaCancelado = estaCancelado,
                        alAvanzarBytes = alAvanzarBytes
                    )

                    val respFinal = ProtocoloWan.leerJson(entrada)
                    if (respFinal.optString("estado") != "UPLOAD_OK") {
                        throw IllegalStateException(respFinal.optString("mensaje", "Error confirmando la recepción."))
                    }
                }
            } catch (e: TransferenciaCanceladaException) {
                throw e
            } catch (e: Exception) {
                if (estaCancelado()) throw TransferenciaCanceladaException()
                throw e
            } finally {
                if (socketTransferenciaActivo === socket) {
                    socketTransferenciaActivo = null
                }
            }
        }
    }

    /**
     * Envía un archivo desde el Servidor hacia un Cliente usando un canal de datos bajo demanda
     * iniciado por el propio Cliente (PUSH_FILE_TO_CLIENT).
     */
    fun enviarArchivoACliente(
        context: Context,
        cliente: DispositivoConfianza,
        carpetaRemota: String,
        rutaRelativa: String,
        mimeType: String,
        tamano: Long,
        ultimaModificacion: Long,
        abrirEntrada: () -> InputStream?,
        estaCancelado: () -> Boolean = { false },
        alAvanzarBytes: ((Long) -> Unit)? = null,
        subidaDirecta: Boolean = false,
        rutaDirectorioDestino: String = ""
    ) {
        if (estaCancelado()) throw TransferenciaCanceladaException()
        val claveBytes = CriptoWan.decodificarBase64(cliente.claveCompartidaBase64)
        val flujoLocal = abrirEntrada()
            ?: throw IllegalStateException("No se pudo leer el archivo local '$rutaRelativa'.")

        flujoLocal.use { input ->
            val payload = JSONObject().apply {
                put("carpetaRemota", carpetaRemota)
                put("rutaRelativa", rutaRelativa)
                put("mimeType", mimeType)
                put("tamano", tamano)
                put("ultimaModificacion", ultimaModificacion)
                put("subidaDirecta", subidaDirecta)
                if (rutaDirectorioDestino.isNotBlank()) {
                    put("rutaDirectorioDestino", rutaDirectorioDestino)
                }
            }
            val canal = ServidorSigilo.abrirCanalDatosConCliente(
                idCliente = cliente.idDispositivo,
                accion = "PUSH_FILE_TO_CLIENT",
                payload = payload
            )
            socketTransferenciaActivo = canal.socket
            try {
                canal.use { ch ->
                    val respReady = ProtocoloWan.leerJson(ch.entrada)
                    if (respReady.optString("estado") != "READY") {
                        throw IllegalStateException(respReady.optString("mensaje", "El Cliente rechazó el archivo."))
                    }

                    CriptoWan.enviarFlujoCifrado(
                        salida = ch.salida,
                        entradaArchivo = input,
                        claveBytes = claveBytes,
                        estaCancelado = estaCancelado,
                        alAvanzarBytes = alAvanzarBytes
                    )

                    val respFinal = ProtocoloWan.leerJson(ch.entrada)
                    if (respFinal.optString("estado") != "UPLOAD_OK") {
                        throw IllegalStateException(respFinal.optString("mensaje", "Error confirmando la recepción en Cliente."))
                    }
                }
            } catch (e: TransferenciaCanceladaException) {
                throw e
            } catch (e: Exception) {
                if (estaCancelado()) throw TransferenciaCanceladaException()
                throw e
            } finally {
                if (socketTransferenciaActivo === canal.socket) {
                    socketTransferenciaActivo = null
                }
            }
        }
    }

    /**
     * Sube un archivo elegido localmente en el Servidor (mediante ACTION_OPEN_DOCUMENT)
     * directamente a una carpeta autorizada (y subcarpeta opcional) del Cliente.
     */
    fun subirArchivoDesdeUriACliente(
        context: Context,
        cliente: DispositivoConfianza,
        carpetaRemota: String,
        subrutaRelativa: String,
        uriLocal: Uri,
        alAvanzarBytes: ((Long, Long) -> Unit)? = null
    ): Pair<String, Long> {
        var nombreArchivo = ""
        var tamano = -1L
        try {
            context.contentResolver.query(
                uriLocal,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idxNombre = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val idxTam = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (idxNombre >= 0) nombreArchivo = cursor.getString(idxNombre).orEmpty()
                    if (idxTam >= 0 && !cursor.isNull(idxTam)) tamano = cursor.getLong(idxTam)
                }
            }
        } catch (_: Exception) {
        }
        val nombreLimpio = ProtocoloWan.sanitizarSegmento(
            nombreArchivo.ifBlank { uriLocal.lastPathSegment?.substringAfterLast('/') ?: "archivo" }
        )
        val mime = context.contentResolver.getType(uriLocal)
            ?.takeIf { it.isNotBlank() }
            ?: ExploradorSaf.deducirMimeType(nombreLimpio)
        val subLimpia = ExploradorSaf.normalizarRutaRelativa(subrutaRelativa)
        val rutaRelativa = if (subLimpia.isEmpty()) nombreLimpio else "$subLimpia/$nombreLimpio"

        val rutaDestinoCompleta = ExploradorSaf.normalizarRutaRelativa(
            if (subLimpia.isEmpty()) carpetaRemota else "$carpetaRemota/$subLimpia"
        )
        enviarArchivoACliente(
            context = context,
            cliente = cliente,
            carpetaRemota = carpetaRemota,
            rutaRelativa = nombreLimpio,
            mimeType = mime,
            tamano = tamano.coerceAtLeast(0L),
            ultimaModificacion = System.currentTimeMillis(),
            abrirEntrada = { context.contentResolver.openInputStream(uriLocal) },
            alAvanzarBytes = { enviados -> alAvanzarBytes?.invoke(enviados, tamano) },
            subidaDirecta = true,
            rutaDirectorioDestino = rutaDestinoCompleta
        )

        val db = BaseDatosSync.obtener(context)
        db.marcarUltimaConexionDispositivo(cliente.idDispositivo)
        val etiquetaDest = rutaDestinoCompleta.ifBlank { "/" }
        db.registrarEvento("ENVIADO", "Subido a ${cliente.nombre}: $etiquetaDest/$nombreLimpio")
        MotorSincronizacion.notificarCambiosUi(context)
        return nombreLimpio to tamano.coerceAtLeast(0L)
    }

    // --- Exploración y gestión remota del Cliente desde el Servidor (vía túnel inverso) ---

    fun listarDirectorioRemoto(
        context: Context,
        cliente: DispositivoConfianza,
        rutaRelativa: String
    ): RespuestaDirectorioRemoto {
        val resp = ServidorSigilo.enviarSolicitudPorTunel(
            cliente.idDispositivo,
            "LIST_DIR",
            JSONObject().put("rutaRelativa", rutaRelativa)
        )
        if (resp.optString("estado") != "DIR_OK") {
            throw IllegalStateException(resp.optString("mensaje", "No se pudo listar el directorio remoto."))
        }
        val arr = resp.optJSONArray("entradas")
        val lista = mutableListOf<EntradaRemota>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                lista.add(
                    EntradaRemota(
                        nombre = o.getString("nombre"),
                        rutaRelativa = o.getString("rutaRelativa"),
                        esDirectorio = o.optBoolean("esDirectorio", false),
                        tamano = o.optLong("tamano", 0L),
                        ultimaModificacion = o.optLong("ultimaModificacion", 0L),
                        mimeType = o.optString("mimeType", "application/octet-stream"),
                        estaSincronizada = o.optBoolean("estaSincronizada", false)
                    )
                )
            }
        }
        return RespuestaDirectorioRemoto(
            rutaActual = resp.optString("rutaActual", rutaRelativa),
            estaSincronizadaActual = resp.optBoolean("estaSincronizadaActual", false),
            entradas = lista,
            rutaAbsoluta = resp.optString("rutaAbsoluta", "")
        )
    }

    fun listarCarpetasSyncDeCliente(
        context: Context,
        cliente: DispositivoConfianza
    ): List<CarpetaRemotaCliente> {
        val resp = ServidorSigilo.enviarSolicitudPorTunel(cliente.idDispositivo, "LIST_SYNC_FOLDERS")
        if (resp.optString("estado") != "FOLDERS_OK") {
            throw IllegalStateException(resp.optString("mensaje", "No se pudieron consultar las carpetas del Cliente."))
        }
        val arr = resp.optJSONArray("carpetas")
        val lista = mutableListOf<CarpetaRemotaCliente>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                lista.add(
                    CarpetaRemotaCliente(
                        id = o.getLong("id"),
                        rutaLocal = o.optString("rutaLocal"),
                        nombreMostrar = o.optString("nombreMostrar"),
                        carpetaRemota = o.optString("carpetaRemota"),
                        direccionSync = DireccionSync.desdeCodigo(o.optString("direccionSync")),
                        modoCaliente = o.optBoolean("modoCaliente", true),
                        activa = o.optBoolean("activa", true),
                        archivosSubidos = o.optInt("archivosSubidos", 0),
                        estadoUltimo = o.optString("estadoUltimo", ""),
                        incluirSubcarpetas = o.optBoolean("incluirSubcarpetas", true),
                        ultimaSincronizacion = o.optLong("ultimaSincronizacion", 0L)
                    )
                )
            }
        }
        return lista
    }

    fun cambiarDireccionSyncEnCliente(
        context: Context,
        cliente: DispositivoConfianza,
        carpetaId: Long,
        nuevaDireccion: DireccionSync
    ) {
        val resp = ServidorSigilo.enviarSolicitudPorTunel(
            cliente.idDispositivo,
            "SET_SYNC_DIRECTION",
            JSONObject().apply {
                put("carpetaId", carpetaId)
                put("direccionSync", nuevaDireccion.codigo)
            }
        )
        if (resp.optString("estado") != "OK") {
            throw IllegalStateException(resp.optString("mensaje", "No se pudo cambiar la dirección de sincronización."))
        }
    }

    fun actualizarOpcionesCarpetaSyncEnCliente(
        context: Context,
        cliente: DispositivoConfianza,
        carpetaId: Long,
        rutaRelativa: String = "",
        activa: Boolean? = null,
        incluirSubcarpetas: Boolean? = null,
        modoCaliente: Boolean? = null,
        nuevaDireccion: DireccionSync? = null,
        carpetaRemota: String? = null
    ) {
        val payload = JSONObject().apply {
            if (carpetaId > 0L) put("carpetaId", carpetaId)
            if (rutaRelativa.isNotBlank()) put("rutaRelativa", rutaRelativa)
            if (activa != null) put("activa", activa)
            if (incluirSubcarpetas != null) put("incluirSubcarpetas", incluirSubcarpetas)
            if (modoCaliente != null) put("modoCaliente", modoCaliente)
            if (nuevaDireccion != null) put("direccionSync", nuevaDireccion.codigo)
            if (!carpetaRemota.isNullOrBlank()) put("carpetaRemota", carpetaRemota.trim())
        }
        val resp = ServidorSigilo.enviarSolicitudPorTunel(
            cliente.idDispositivo,
            "UPDATE_SYNC_FOLDER",
            payload
        )
        if (resp.optString("estado") != "OK") {
            val mensaje = resp.optString("mensaje", "No se pudieron actualizar las opciones de la carpeta.")
            if (mensaje.contains("Acción remota no reconocida", ignoreCase = true)) {
                if (nuevaDireccion != null) {
                    cambiarDireccionSyncEnCliente(context, cliente, carpetaId, nuevaDireccion)
                    return
                }
                throw IllegalStateException(
                    "Actualiza Sigilo Cliente para pausar o cambiar subcarpetas desde el Servidor."
                )
            }
            throw IllegalStateException(mensaje)
        }
    }

    fun agregarCarpetaSyncEnCliente(
        context: Context,
        cliente: DispositivoConfianza,
        rutaRelativa: String,
        direccion: DireccionSync = DireccionSync.CLIENTE_A_SERVIDOR,
        carpetaRemota: String = ""
    ): Long {
        val resp = ServidorSigilo.enviarSolicitudPorTunel(
            cliente.idDispositivo,
            "ADD_SYNC_FOLDER",
            JSONObject().apply {
                put("rutaRelativa", rutaRelativa)
                put("direccionSync", direccion.codigo)
                if (carpetaRemota.isNotBlank()) put("carpetaRemota", carpetaRemota)
            }
        )
        if (resp.optString("estado") != "OK") {
            throw IllegalStateException(resp.optString("mensaje", "No se pudo añadir la carpeta en el Cliente."))
        }
        return resp.optLong("carpetaId", 0L)
    }

    fun eliminarCarpetaSyncEnCliente(
        context: Context,
        cliente: DispositivoConfianza,
        carpetaId: Long = -1L,
        rutaRelativa: String = ""
    ) {
        val resp = ServidorSigilo.enviarSolicitudPorTunel(
            cliente.idDispositivo,
            "REMOVE_SYNC_FOLDER",
            JSONObject().apply {
                if (carpetaId > 0L) put("carpetaId", carpetaId)
                if (rutaRelativa.isNotBlank()) put("rutaRelativa", rutaRelativa)
            }
        )
        if (resp.optString("estado") != "OK") {
            throw IllegalStateException(resp.optString("mensaje", "No se pudo quitar la carpeta en el Cliente."))
        }
    }

    fun crearDirectorioEnCliente(
        context: Context,
        cliente: DispositivoConfianza,
        rutaPadre: String,
        nombre: String
    ): String {
        val resp = ServidorSigilo.enviarSolicitudPorTunel(
            cliente.idDispositivo,
            "CREATE_DIR",
            JSONObject().apply {
                put("rutaPadre", rutaPadre)
                put("nombre", nombre.trim())
            }
        )
        if (resp.optString("estado") != "OK") {
            throw IllegalStateException(resp.optString("mensaje", "No se pudo crear la carpeta en el Cliente."))
        }
        return resp.optString("rutaRelativa", "")
    }

    fun solicitarSincronizacionACliente(
        context: Context,
        cliente: DispositivoConfianza
    ): ResultadoDisparoSyncRemota {
        val resp = ServidorSigilo.enviarSolicitudPorTunel(cliente.idDispositivo, "TRIGGER_SYNC")
        val estado = resp.optString("estado")
        if (estado != "SYNC_STARTED" && estado != "ALREADY_RUNNING") {
            throw IllegalStateException(resp.optString("mensaje", "El Cliente rechazó iniciar la sincronización."))
        }
        BaseDatosSync.obtener(context).marcarUltimaConexionDispositivo(cliente.idDispositivo)
        return ResultadoDisparoSyncRemota(
            iniciada = estado == "SYNC_STARTED",
            sesionId = resp.optLong("sesionId", 0L)
        )
    }

    fun consultarEstadoSyncCliente(
        context: Context,
        cliente: DispositivoConfianza
    ): EstadoSyncRemota {
        val resp = ServidorSigilo.enviarSolicitudPorTunel(cliente.idDispositivo, "GET_SYNC_STATUS")
        if (resp.optString("estado") != "SYNC_STATUS_OK") {
            throw IllegalStateException(resp.optString("mensaje", "No se pudo consultar el progreso del Cliente."))
        }
        return EstadoSyncRemota(
            enCurso = resp.optBoolean("enCurso", false),
            indeterminado = resp.optBoolean("indeterminado", true),
            porcentaje = resp.optInt("porcentaje", 0),
            procesados = resp.optInt("procesados", 0),
            totalArchivos = resp.optInt("totalArchivos", 0),
            archivoActual = resp.optString("archivoActual", ""),
            detalle = resp.optString("detalle", ""),
            cancelando = resp.optBoolean("cancelando", false),
            sesionId = resp.optLong("sesionId", 0L),
            ultimoResumen = resp.optString("ultimoResumen", ""),
            ultimosSubidos = resp.optInt("ultimosSubidos", 0),
            ultimosActualizados = resp.optInt("ultimosActualizados", 0),
            ultimosErrores = resp.optInt("ultimosErrores", 0),
            ultimoCancelado = resp.optBoolean("ultimoCancelado", false)
        )
    }

    fun cancelarSyncEnCliente(
        context: Context,
        cliente: DispositivoConfianza
    ) {
        val resp = ServidorSigilo.enviarSolicitudPorTunel(cliente.idDispositivo, "CANCEL_SYNC")
        if (resp.optString("estado") != "CANCEL_OK") {
            throw IllegalStateException(resp.optString("mensaje", "No se pudo cancelar en el Cliente."))
        }
    }

    fun eliminarArchivoRemoto(
        context: Context,
        cliente: DispositivoConfianza,
        rutaRelativa: String
    ) {
        val resp = ServidorSigilo.enviarSolicitudPorTunel(
            cliente.idDispositivo,
            "DELETE_FILE",
            JSONObject().put("rutaRelativa", rutaRelativa)
        )
        if (resp.optString("estado") != "OK") {
            throw IllegalStateException(resp.optString("mensaje", "No se pudo eliminar el archivo remoto."))
        }
    }

    fun renombrarArchivoRemoto(
        context: Context,
        cliente: DispositivoConfianza,
        rutaRelativa: String,
        nuevoNombre: String
    ): ResultadoRenombradoRemoto {
        val limpio = nuevoNombre.trim()
        require(limpio.isNotEmpty()) { "El nuevo nombre no puede estar vacío." }
        val resp = ServidorSigilo.enviarSolicitudPorTunel(
            cliente.idDispositivo,
            "RENAME_FILE",
            JSONObject().apply {
                put("rutaRelativa", rutaRelativa)
                put("nuevoNombre", limpio)
            }
        )
        if (resp.optString("estado") != "RENAME_OK") {
            throw IllegalStateException(resp.optString("mensaje", "No se pudo renombrar el elemento remoto."))
        }
        return ResultadoRenombradoRemoto(
            nuevaRuta = resp.optString("nuevaRuta", rutaRelativa),
            nuevoNombre = resp.optString("nuevoNombre", limpio),
            mimeType = resp.optString("mimeType", "application/octet-stream")
        )
    }

    fun descargarArchivoRemoto(
        context: Context,
        cliente: DispositivoConfianza,
        rutaRelativa: String
    ): ResultadoDescargaRemota {
        val info = obtenerInfoArchivoRemoto(context, cliente, rutaRelativa)
        val (bytes, ubicacion) = ServidorSigilo.guardarArchivoDescargado(
            context = context,
            nombreCliente = cliente.nombre,
            nombreArchivo = info.nombre,
            mimeType = info.mimeType,
            ultimaModificacion = info.ultimaModificacion
        ) { destino ->
            descargarRangoAFlujo(
                context = context,
                cliente = cliente,
                rutaRelativa = rutaRelativa,
                offset = 0L,
                longitud = info.tamano,
                destino = destino
            )
        }
        val db = BaseDatosSync.obtener(context)
        db.marcarUltimaConexionDispositivo(cliente.idDispositivo)
        db.registrarEvento("DESCARGA", "${cliente.nombre} → ${info.nombre} (${bytes / 1024L} KB)")
        MotorSincronizacion.notificarCambiosUi(context)
        return ResultadoDescargaRemota(bytes = bytes, ubicacion = ubicacion)
    }

    fun obtenerMiniaturaRemota(
        context: Context,
        cliente: DispositivoConfianza,
        rutaRelativa: String
    ): ByteArray? {
        val resp = ServidorSigilo.enviarSolicitudPorTunel(
            cliente.idDispositivo,
            "GET_THUMBNAIL",
            JSONObject().put("rutaRelativa", rutaRelativa),
            timeoutMs = 25_000L
        )
        if (resp.optString("estado") != "THUMB_OK") return null
        val cifrado = CriptoWan.decodificarBase64(resp.getString("datosCifrados"))
        val claveBytes = CriptoWan.decodificarBase64(cliente.claveCompartidaBase64)
        return CriptoWan.descifrarBloqueGcm(claveBytes, cifrado)
    }

    fun obtenerInfoArchivoRemoto(
        context: Context,
        cliente: DispositivoConfianza,
        rutaRelativa: String
    ): InfoArchivoRemoto {
        val resp = ServidorSigilo.enviarSolicitudPorTunel(
            cliente.idDispositivo,
            "GET_FILE_INFO",
            JSONObject().put("rutaRelativa", rutaRelativa)
        )
        if (resp.optString("estado") != "INFO_OK") {
            throw IllegalStateException(resp.optString("mensaje", "No se pudo consultar el archivo remoto."))
        }
        return InfoArchivoRemoto(
            nombre = resp.optString("nombre", rutaRelativa.substringAfterLast('/')),
            tamano = resp.optLong("tamano", 0L),
            ultimaModificacion = resp.optLong("ultimaModificacion", 0L),
            mimeType = resp.optString("mimeType", "application/octet-stream")
        )
    }

    /**
     * Descarga en streaming un rango cifrado desde el Cliente abriendo un canal de datos bajo demanda.
     */
    fun descargarRangoAFlujo(
        context: Context,
        cliente: DispositivoConfianza,
        rutaRelativa: String,
        offset: Long,
        longitud: Long,
        destino: OutputStream
    ): Long {
        val claveBytes = CriptoWan.decodificarBase64(cliente.claveCompartidaBase64)
        val payload = JSONObject().apply {
            put("rutaRelativa", rutaRelativa)
            put("offset", offset)
            put("longitud", longitud)
        }
        val canal = ServidorSigilo.abrirCanalDatosConCliente(
            idCliente = cliente.idDispositivo,
            accion = "GET_FILE_RANGE",
            payload = payload
        )
        canal.use { ch ->
            val resp = ProtocoloWan.leerJson(ch.entrada)
            if (resp.optString("estado") != "RANGE_OK") {
                throw IllegalStateException(resp.optString("mensaje", "Error en streaming remoto."))
            }
            return CriptoWan.recibirFlujoCifrado(ch.entrada, destino, claveBytes)
        }
    }

    fun obtenerUbicacionCliente(
        context: Context,
        cliente: DispositivoConfianza
    ): UbicacionRemotaCliente {
        val resp = ServidorSigilo.enviarSolicitudPorTunel(cliente.idDispositivo, "GET_LOCATION")
        if (resp.optString("estado") != "LOCATION_OK") {
            throw IllegalStateException(
                resp.optString("mensaje", "No se pudo obtener la ubicación del Cliente.")
            )
        }
        return UbicacionRemotaCliente(
            latitud = resp.getDouble("latitud"),
            longitud = resp.getDouble("longitud"),
            precisionMetros = resp.optDouble("precisionMetros", 0.0).toFloat(),
            altitud = resp.optDouble("altitud", 0.0),
            proveedor = resp.optString("proveedor", "GPS"),
            timestampUbicacion = resp.optLong("timestampUbicacion", System.currentTimeMillis())
        )
    }

    fun obtenerConfiguracionUiCliente(
        context: Context,
        cliente: DispositivoConfianza
    ): ConfiguracionUiCliente {
        val resp = ServidorSigilo.enviarSolicitudPorTunel(
            cliente.idDispositivo,
            "GET_UI_CONFIG"
        )
        if (resp.optString("estado") != "UI_CONFIG_OK") {
            throw IllegalStateException(
                resp.optString("mensaje", "No se pudo leer la configuración de vista del Cliente.")
            )
        }
        return ConfiguracionUiCliente(
            mostrarDirectorios = resp.optBoolean("mostrarDirectorios", false)
        )
    }

    fun guardarConfiguracionUiCliente(
        context: Context,
        cliente: DispositivoConfianza,
        mostrarDirectorios: Boolean
    ): ConfiguracionUiCliente {
        val payload = JSONObject().apply { put("mostrarDirectorios", mostrarDirectorios) }
        val resp = ServidorSigilo.enviarSolicitudPorTunel(
            cliente.idDispositivo,
            "SET_UI_CONFIG",
            payload
        )
        if (resp.optString("estado") != "UI_CONFIG_OK") {
            throw IllegalStateException(
                resp.optString("mensaje", "No se pudo cambiar la vista del Cliente.")
            )
        }
        return ConfiguracionUiCliente(
            mostrarDirectorios = resp.optBoolean("mostrarDirectorios", mostrarDirectorios)
        )
    }

    fun obtenerNotificacionesCliente(
        context: Context,
        cliente: DispositivoConfianza,
        limite: Int = 500,
        busqueda: String = "",
        vista: String = "TODAS",
        paquete: String = ""
    ): ResultadoNotificacionesRemotas {
        val payload = JSONObject().apply {
            put("limite", limite.coerceIn(1, 600))
            put("vista", vista.trim().ifBlank { "TODAS" })
            if (paquete.isNotBlank()) put("paquete", paquete.trim())
            if (busqueda.isNotBlank()) put("busqueda", busqueda.trim())
        }
        val resp = ServidorSigilo.enviarSolicitudPorTunel(
            cliente.idDispositivo,
            "GET_NOTIFICATIONS",
            payload
        )
        if (resp.optString("estado") != "NOTIFICATIONS_OK") {
            throw IllegalStateException(
                resp.optString("mensaje", "No se pudo consultar el registro de notificaciones del Cliente.")
            )
        }
        val arr = resp.optJSONArray("notificaciones")
        val lista = mutableListOf<RegistroNotificacion>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                lista.add(
                    RegistroNotificacion(
                        id = obj.optLong("id", 0L),
                        timestamp = obj.optLong("timestamp", 0L),
                        paquete = obj.optString("paquete", ""),
                        nombreApp = obj.optString("nombreApp", ""),
                        titulo = obj.optString("titulo", ""),
                        texto = obj.optString("texto", ""),
                        textoLargo = obj.optString("textoLargo", ""),
                        subTexto = obj.optString("subTexto", ""),
                        canal = obj.optString("canal", ""),
                        claveNotif = obj.optString("claveNotif", ""),
                        tituloConversacion = obj.optString("tituloConversacion", ""),
                        personas = obj.optString("personas", ""),
                        esChat = obj.optBoolean("esChat", false),
                        esGrupo = obj.optBoolean("esGrupo", false),
                        eliminada = obj.optBoolean("eliminada", false),
                        motivoEliminacion = obj.optString("motivoEliminacion", ""),
                        fechaWhen = obj.optLong("fechaWhen", 0L)
                    )
                )
            }
        }
        val arrStats = resp.optJSONArray("estadisticas")
        val stats = mutableListOf<EstadisticaAppNotificacion>()
        if (arrStats != null) {
            for (i in 0 until arrStats.length()) {
                val obj = arrStats.optJSONObject(i) ?: continue
                stats.add(
                    EstadisticaAppNotificacion(
                        paquete = obj.optString("paquete", ""),
                        nombreApp = obj.optString("nombreApp", ""),
                        total = obj.optInt("total", 0),
                        eliminadas = obj.optInt("eliminadas", 0),
                        esChat = obj.optBoolean("esChat", false)
                    )
                )
            }
        }
        val arrApps = resp.optJSONArray("apps")
        val apps = mutableListOf<ConfigAppNotificacion>()
        if (arrApps != null) {
            for (i in 0 until arrApps.length()) {
                val obj = arrApps.optJSONObject(i) ?: continue
                apps.add(
                    ConfigAppNotificacion(
                        paquete = obj.optString("paquete", ""),
                        nombreApp = obj.optString("nombreApp", ""),
                        enListaNegra = obj.optBoolean("enListaNegra", false),
                        esChat = obj.optBoolean("esChat", false),
                        totalNotificaciones = obj.optInt("totalNotificaciones", 0),
                        ultimaVez = obj.optLong("ultimaVez", 0L)
                    )
                )
            }
        }
        return ResultadoNotificacionesRemotas(
            permisoConcedido = resp.optBoolean("permisoConcedido", false),
            total = resp.optInt("total", lista.size),
            totalChats = resp.optInt("totalChats", lista.count { it.esChat }),
            totalEliminadas = resp.optInt("totalEliminadas", lista.count { it.eliminada }),
            notificaciones = lista,
            estadisticas = stats,
            apps = apps
        )
    }

    fun limpiarNotificacionesCliente(
        context: Context,
        cliente: DispositivoConfianza
    ): Int {
        val resp = ServidorSigilo.enviarSolicitudPorTunel(
            cliente.idDispositivo,
            "CLEAR_NOTIFICATIONS"
        )
        if (resp.optString("estado") != "NOTIFICATIONS_CLEARED") {
            throw IllegalStateException(
                resp.optString("mensaje", "No se pudo vaciar el registro de notificaciones del Cliente.")
            )
        }
        return resp.optInt("eliminadas", 0)
    }

    fun actualizarConfigAppNotificacionCliente(
        context: Context,
        cliente: DispositivoConfianza,
        paquete: String,
        nombreApp: String,
        enListaNegra: Boolean,
        esChat: Boolean
    ): ConfigAppNotificacion {
        val payload = JSONObject().apply {
            put("paquete", paquete.trim())
            put("nombreApp", nombreApp.trim())
            put("enListaNegra", enListaNegra)
            put("esChat", esChat)
        }
        val resp = ServidorSigilo.enviarSolicitudPorTunel(
            cliente.idDispositivo,
            "UPDATE_NOTIF_APP_CONFIG",
            payload
        )
        if (resp.optString("estado") != "NOTIF_APP_CONFIG_OK") {
            throw IllegalStateException(
                resp.optString("mensaje", "No se pudo actualizar la configuración de la app en el Cliente.")
            )
        }
        return ConfigAppNotificacion(
            paquete = resp.optString("paquete", paquete),
            nombreApp = resp.optString("nombreApp", nombreApp),
            enListaNegra = resp.optBoolean("enListaNegra", enListaNegra),
            esChat = resp.optBoolean("esChat", esChat)
        )
    }

    private fun ejecutarPingDirectoAServidor(
        context: Context,
        servidor: DispositivoConfianza,
        timeoutMs: Int
    ): JSONObject {
        val prefs = PreferenciasSeguras(context)
        val claveBytes = CriptoWan.decodificarBase64(servidor.claveCompartidaBase64)
        val ts = System.currentTimeMillis()
        val nonce = CriptoWan.codificarBase64(CriptoWan.generarBytesAleatorios(12))
        val firma = CriptoWan.calcularHmac(claveBytes, "PING|${prefs.idDispositivoLocal}|$ts|$nonce|")

        abrirSocketHaciaServidor(
            context = context,
            servidor = servidor,
            timeoutMs = timeoutMs,
            permitirSondeoLocal = true
        ).use { socket ->
            socket.tcpNoDelay = true
            socket.soTimeout = timeoutMs

            val salida = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
            val entrada = DataInputStream(BufferedInputStream(socket.getInputStream()))
            ProtocoloWan.escribirJson(
                salida,
                JSONObject().apply {
                    put("accion", "PING")
                    put("idDispositivo", prefs.idDispositivoLocal)
                    put("nombre", prefs.nombreDispositivoLocal)
                    put("timestamp", ts)
                    put("nonce", nonce)
                    put("firma", firma)
                }
            )
            return ProtocoloWan.leerJson(entrada)
        }
    }
}
