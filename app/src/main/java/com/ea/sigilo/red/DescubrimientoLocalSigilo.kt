package com.ea.sigilo.red

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import com.ea.sigilo.BuildConfig
import com.ea.sigilo.datos.BaseDatosSync
import com.ea.sigilo.datos.PreferenciasSeguras
import com.ea.sigilo.datos.ServidorDescubiertoLocal
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Motor de descubrimiento en red local (LAN / Wi-Fi) para Sigilo:
 * - En el APK Servidor: responde automáticamente a sondas UDP (puerto 45921),
 *   emite balizas locales y registra un servicio NSD/mDNS (`_sigilo._tcp.`).
 * - En el APK Cliente: descubre automáticamente todos los Servidores Sigilo
 *   disponibles en la misma red Wi-Fi/LAN sin introducir IPs manualmente.
 */
object DescubrimientoLocalSigilo {

    const val PUERTO_DESCUBRIMIENTO_UDP = 45921
    private const val TIPO_SERVICIO_NSD = "_sigilo._tcp."
    private const val VIGENCIA_DESCUBIERTO_MS = 90_000L

    // Estado del anunciador (Servidor)
    private val anunciandoServidor = AtomicBoolean(false)
    private var socketAnuncio: DatagramSocket? = null
    private var ejecutorAnuncio: ExecutorService? = null
    private var schedulerBaliza: ScheduledExecutorService? = null
    private var multicastLockServidor: WifiManager.MulticastLock? = null
    private var nsdManagerServidor: NsdManager? = null
    private var nsdRegListener: NsdManager.RegistrationListener? = null

    // Estado del descubridor (Cliente)
    private val servidoresDescubiertos = ConcurrentHashMap<String, ServidorDescubiertoLocal>()
    private val busquedaEnCurso = AtomicBoolean(false)

    // --- Lado Servidor: anunciar presencia en red local ---

    @Synchronized
    fun iniciarAnuncioServidor(context: Context, puertoTcpServidor: Int) {
        if (!BuildConfig.ES_SERVIDOR || puertoTcpServidor !in 1..65535) return
        detenerAnuncioServidor()

        val appCtx = context.applicationContext
        anunciandoServidor.set(true)

        try {
            val wifi = appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLockServidor = wifi?.createMulticastLock("sigilo_lan_srv")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }

        val socket = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(PUERTO_DESCUBRIMIENTO_UDP))
                soTimeout = 2_000
            }
        } catch (_: Exception) {
            null
        }
        socketAnuncio = socket

        if (socket != null) {
            ejecutorAnuncio = Executors.newSingleThreadExecutor()
            ejecutorAnuncio?.execute {
                val buf = ByteArray(2048)
                while (anunciandoServidor.get() && !socket.isClosed) {
                    try {
                        val paquete = DatagramPacket(buf, buf.size)
                        socket.receive(paquete)
                        val texto = String(paquete.data, paquete.offset, paquete.length, Charsets.UTF_8).trim()
                        val json = try {
                            JSONObject(texto)
                        } catch (_: Exception) {
                            continue
                        }
                        if (json.optString("sigilo") == "DISCOVER") {
                            val respuesta = construirPaqueteAnuncio(appCtx, puertoTcpServidor)
                            val datos = respuesta.toByteArray(Charsets.UTF_8)
                            val respPaquete = DatagramPacket(datos, datos.size, paquete.address, paquete.port)
                            socket.send(respPaquete)
                        }
                    } catch (_: SocketTimeoutException) {
                    } catch (_: Exception) {
                        if (!anunciandoServidor.get()) break
                    }
                }
            }

            schedulerBaliza = Executors.newSingleThreadScheduledExecutor()
            schedulerBaliza?.scheduleAtFixedRate({
                if (!anunciandoServidor.get() || socket.isClosed) return@scheduleAtFixedRate
                try {
                    val datos = construirPaqueteAnuncio(appCtx, puertoTcpServidor).toByteArray(Charsets.UTF_8)
                    for (bcast in ProtocoloWan.obtenerDireccionesBroadcast()) {
                        try {
                            socket.send(DatagramPacket(datos, datos.size, bcast, PUERTO_DESCUBRIMIENTO_UDP))
                        } catch (_: Exception) {
                        }
                    }
                } catch (_: Exception) {
                }
            }, 0L, 4L, TimeUnit.SECONDS)
        }

        registrarServicioNsd(appCtx, puertoTcpServidor)
    }

    @Synchronized
    fun detenerAnuncioServidor() {
        anunciandoServidor.set(false)
        try {
            socketAnuncio?.close()
        } catch (_: Exception) {
        }
        socketAnuncio = null
        ejecutorAnuncio?.shutdownNow()
        schedulerBaliza?.shutdownNow()
        ejecutorAnuncio = null
        schedulerBaliza = null

        try {
            nsdRegListener?.let { listener ->
                nsdManagerServidor?.unregisterService(listener)
            }
        } catch (_: Exception) {
        }
        nsdRegListener = null
        nsdManagerServidor = null

        try {
            if (multicastLockServidor?.isHeld == true) {
                multicastLockServidor?.release()
            }
        } catch (_: Exception) {
        }
        multicastLockServidor = null
    }

    private fun construirPaqueteAnuncio(context: Context, puertoTcp: Int): String {
        val prefs = PreferenciasSeguras(context)
        val ipLocal = ProtocoloWan.obtenerIpLocalDispositivo()
        return JSONObject().apply {
            put("sigilo", "SERVER_HERE")
            put("idDispositivo", prefs.idDispositivoLocal)
            put("nombre", prefs.nombreDispositivoLocal)
            put("ipLocal", if (ProtocoloWan.esIpPublicaValida(ipLocal)) ipLocal else "")
            put("puerto", puertoTcp)
        }.toString()
    }

    private fun registrarServicioNsd(context: Context, puertoTcp: Int) {
        try {
            val prefs = PreferenciasSeguras(context)
            val manager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            val info = NsdServiceInfo().apply {
                serviceName = "Sigilo-${prefs.idDispositivoLocal.take(8)}"
                serviceType = TIPO_SERVICIO_NSD
                port = puertoTcp
                try {
                    setAttribute("id", prefs.idDispositivoLocal)
                    setAttribute("name", prefs.nombreDispositivoLocal.take(40))
                } catch (_: Exception) {
                }
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo?) = Unit
                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) = Unit
                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo?) = Unit
                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) = Unit
            }
            nsdManagerServidor = manager
            nsdRegListener = listener
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {
        }
    }

    // --- Lado Cliente: descubrir Servidores en red local ---

    fun estaBuscando(): Boolean = busquedaEnCurso.get()

    fun listarServidoresDescubiertos(): List<ServidorDescubiertoLocal> {
        val ahora = System.currentTimeMillis()
        servidoresDescubiertos.entries.removeIf { (ahora - it.value.vistoEnMs) > VIGENCIA_DESCUBIERTO_MS }
        return servidoresDescubiertos.values.sortedBy { it.nombre.lowercase() }
    }

    fun obtenerServidorPorId(idDispositivo: String): ServidorDescubiertoLocal? {
        if (idDispositivo.isBlank()) return null
        val srv = servidoresDescubiertos[idDispositivo] ?: return null
        if (System.currentTimeMillis() - srv.vistoEnMs > VIGENCIA_DESCUBIERTO_MS) {
            servidoresDescubiertos.remove(idDispositivo, srv)
            return null
        }
        return srv
    }

    /**
     * Escanea la red local Wi-Fi mediante sondas UDP broadcast + NSD/mDNS
     * para descubrir todos los Servidores Sigilo activos en la LAN.
     */
    fun buscarServidoresEnRedLocal(
        context: Context,
        duracionMs: Long = 2_400L,
        alEncontrar: ((List<ServidorDescubiertoLocal>) -> Unit)? = null
    ): List<ServidorDescubiertoLocal> {
        if (BuildConfig.ES_SERVIDOR) return emptyList()
        val appCtx = context.applicationContext
        val esPrimeraInstancia = busquedaEnCurso.compareAndSet(false, true)
        var lock: WifiManager.MulticastLock? = null
        var nsdManager: NsdManager? = null
        var nsdListener: NsdManager.DiscoveryListener? = null

        try {
            try {
                val wifi = appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                lock = wifi?.createMulticastLock("sigilo_lan_cli")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (_: Exception) {
            }

            // Capa 1: descubrimiento NSD/mDNS en paralelo
            try {
                val mgr = appCtx.getSystemService(Context.NSD_SERVICE) as? NsdManager
                if (mgr != null) {
                    val listener = object : NsdManager.DiscoveryListener {
                        override fun onDiscoveryStarted(regType: String?) = Unit
                        override fun onServiceFound(service: NsdServiceInfo?) {
                            if (service == null) return
                            try {
                                @Suppress("DEPRECATION")
                                mgr.resolveService(service, object : NsdManager.ResolveListener {
                                    override fun onResolveFailed(si: NsdServiceInfo?, err: Int) = Unit
                                    override fun onServiceResolved(si: NsdServiceInfo?) {
                                        if (si == null) return
                                        val host = si.host
                                        val ip = (host as? Inet4Address)?.hostAddress
                                            ?: host?.hostAddress.orEmpty()
                                        val puerto = si.port
                                        if (ip.isBlank() || puerto !in 1..65535) return
                                        val attrs = try {
                                            si.attributes
                                        } catch (_: Exception) {
                                            emptyMap()
                                        }
                                        val id = attrs["id"]?.let { String(it, Charsets.UTF_8) }
                                            ?.trim().orEmpty()
                                            .ifBlank { si.serviceName.removePrefix("Sigilo-").ifBlank { ip } }
                                        val nombre = attrs["name"]?.let { String(it, Charsets.UTF_8) }
                                            ?.trim().orEmpty()
                                            .ifBlank { si.serviceName.ifBlank { "Servidor Sigilo" } }
                                        registrarServidorDescubierto(appCtx, id, nombre, ip, puerto)
                                        alEncontrar?.invoke(listarServidoresDescubiertos())
                                    }
                                })
                            } catch (_: Exception) {
                            }
                        }

                        override fun onServiceLost(service: NsdServiceInfo?) = Unit
                        override fun onDiscoveryStopped(serviceType: String?) = Unit
                        override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit
                        override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit
                    }
                    nsdManager = mgr
                    nsdListener = listener
                    mgr.discoverServices(TIPO_SERVICIO_NSD, NsdManager.PROTOCOL_DNS_SD, listener)
                }
            } catch (_: Exception) {
            }

            // Capa 2: sondas UDP broadcast dirigidas a todas las interfaces IPv4 + 255.255.255.255
            val sondaBytes = JSONObject().put("sigilo", "DISCOVER").toString().toByteArray(Charsets.UTF_8)
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = 350

                val fin = System.currentTimeMillis() + duracionMs.coerceIn(600L, 6_000L)
                var proximaSonda = 0L
                val buf = ByteArray(2048)

                while (System.currentTimeMillis() < fin) {
                    val ahora = System.currentTimeMillis()
                    if (ahora >= proximaSonda) {
                        for (bcast in ProtocoloWan.obtenerDireccionesBroadcast()) {
                            try {
                                socket.send(
                                    DatagramPacket(sondaBytes, sondaBytes.size, bcast, PUERTO_DESCUBRIMIENTO_UDP)
                                )
                            } catch (_: Exception) {
                            }
                        }
                        proximaSonda = ahora + 700L
                    }

                    try {
                        val resp = DatagramPacket(buf, buf.size)
                        socket.receive(resp)
                        val texto = String(resp.data, resp.offset, resp.length, Charsets.UTF_8).trim()
                        val json = try {
                            JSONObject(texto)
                        } catch (_: Exception) {
                            continue
                        }
                        if (json.optString("sigilo") == "SERVER_HERE") {
                            val id = json.optString("idDispositivo").trim()
                            val nombre = json.optString("nombre").trim().ifEmpty { "Servidor Sigilo" }
                            val ipAnunciada = json.optString("ipLocal").trim()
                            val ipOrigen = resp.address?.hostAddress.orEmpty().trim()
                            val ipFinal = if (ProtocoloWan.esIpPublicaValida(ipOrigen)) {
                                ipOrigen
                            } else {
                                ipAnunciada
                            }
                            val puerto = json.optInt("puerto", PreferenciasSeguras.PUERTO_DEFECTO_WAN)
                            if (id.isNotEmpty() && ipFinal.isNotEmpty() && puerto in 1..65535) {
                                registrarServidorDescubierto(appCtx, id, nombre, ipFinal, puerto)
                                alEncontrar?.invoke(listarServidoresDescubiertos())
                            }
                        }
                    } catch (_: SocketTimeoutException) {
                    } catch (_: Exception) {
                        break
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                nsdListener?.let { nsdManager?.stopServiceDiscovery(it) }
            } catch (_: Exception) {
            }
            try {
                if (lock?.isHeld == true) lock.release()
            } catch (_: Exception) {
            }
            if (esPrimeraInstancia) {
                busquedaEnCurso.set(false)
            }
        }
        return listarServidoresDescubiertos()
    }

    /**
     * Sonda rápida en red local para localizar un Servidor ya vinculado por su ID
     * (por ejemplo, si el router cambió su IP local DHCP).
     */
    fun buscarServidorPorIdSincrono(
        context: Context,
        idDispositivo: String,
        timeoutMs: Long = 1_400L
    ): ServidorDescubiertoLocal? {
        obtenerServidorPorId(idDispositivo)?.let { return it }
        buscarServidoresEnRedLocal(context, duracionMs = timeoutMs)
        return obtenerServidorPorId(idDispositivo)
    }

    private fun registrarServidorDescubierto(
        context: Context,
        idDispositivo: String,
        nombre: String,
        ipLocal: String,
        puerto: Int
    ) {
        val prefs = PreferenciasSeguras(context)
        if (idDispositivo == prefs.idDispositivoLocal) return
        val encontrado = ServidorDescubiertoLocal(
            idDispositivo = idDispositivo,
            nombre = nombre,
            ipLocal = ipLocal,
            puerto = puerto,
            vistoEnMs = System.currentTimeMillis()
        )
        servidoresDescubiertos[idDispositivo] = encontrado

        // Si este Servidor ya estaba vinculado, mantener actualizada su IP local automáticamente
        val db = BaseDatosSync.obtener(context)
        val existente = db.obtenerDispositivoPorIdRemoto(idDispositivo)
        if (existente != null && (existente.ipLocal != ipLocal || existente.puerto != puerto || existente.nombre != nombre)) {
            db.actualizarIpLocalDispositivo(idDispositivo, ipLocal, puerto, nombre)
        }
    }
}
