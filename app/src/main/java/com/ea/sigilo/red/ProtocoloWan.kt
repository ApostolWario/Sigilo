package com.ea.sigilo.red

import org.json.JSONObject
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Utilidades de trama TCP, detección de IP pública/local y sanitización de rutas
 * para las conexiones directas por Internet de Sigilo.
 */
object ProtocoloWan {

    private const val MAX_JSON_BYTES = 16 * 1024 * 1024

    private val ENDPOINTS_IP_PUBLICA = listOf(
        "https://api.ipify.org",
        "https://ifconfig.me/ip",
        "https://icanhazip.com"
    )

    fun escribirJson(salida: DataOutputStream, json: JSONObject) {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        salida.writeInt(bytes.size)
        salida.write(bytes)
        salida.flush()
    }

    fun leerJson(entrada: DataInputStream): JSONObject {
        val len = entrada.readInt()
        require(len in 1..MAX_JSON_BYTES) { "Cabecera de red inválida ($len bytes)." }
        val bytes = ByteArray(len)
        entrada.readFully(bytes)
        return JSONObject(String(bytes, Charsets.UTF_8))
    }

    /**
     * Consulta servicios HTTPS ligeros para detectar la IPv4 pública actual del Servidor.
     */
    fun detectarIpPublica(): String? {
        for (endpoint in ENDPOINTS_IP_PUBLICA) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 5_000
                    readTimeout = 5_000
                    setRequestProperty("User-Agent", "Sigilo-Android/0.1")
                }
                if (conn.responseCode == HttpURLConnection.HTTP_OK) {
                    val texto = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8))
                        .use { it.readText().trim() }
                    if (esIpPublicaValida(texto)) return texto
                }
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
            }
        }
        return null
    }

    fun esIpPublicaValida(ip: String): Boolean {
        val limpia = ip.trim()
        if (limpia.isEmpty() || limpia.length > 64) return false
        val partes = limpia.split('.')
        if (partes.size == 4 && partes.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }) {
            return true
        }
        return limpia.contains(':') && limpia.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' }
    }

    /**
     * Obtiene la dirección IPv4 local del dispositivo (útil como referencia para configurar
     * la redirección de puertos en el router del Servidor).
     */
    fun obtenerIpLocalDispositivo(): String {
        var respaldo: String? = null
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return "Sin red"
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val nombre = iface.name.lowercase()
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (esIpTailscale(ip)) continue
                        if (nombre.startsWith("wlan") || nombre.startsWith("wifi") || nombre.startsWith("eth")) {
                            return ip
                        }
                        if (respaldo == null) {
                            respaldo = ip
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return respaldo ?: "Sin red"
    }

    /**
     * Comprueba si una IPv4 pertenece al rango CGNAT usado por Tailscale (100.64.0.0/10).
     */
    fun esIpTailscale(ip: String): Boolean {
        val partes = ip.trim().split('.')
        if (partes.size != 4) return false
        val a = partes[0].toIntOrNull() ?: return false
        val b = partes[1].toIntOrNull() ?: return false
        val c = partes[2].toIntOrNull() ?: return false
        val d = partes[3].toIntOrNull() ?: return false
        return a == 100 && b in 64..127 && c in 0..255 && d in 0..255
    }

    /**
     * Detecta la IPv4 de Tailscale (100.64.0.0/10) asignada por la app oficial de Tailscale
     * en este dispositivo (especialmente útil en Sigilo Servidor).
     */
    fun obtenerIpTailscaleDispositivo(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return ""
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (esIpTailscale(ip)) return ip
                    }
                }
            }
        } catch (_: Exception) {
        }
        return ""
    }

    fun esIpPrivada(ip: String): Boolean {
        val limpia = ip.trim()
        val partes = limpia.split('.')
        if (partes.size != 4) return false
        val a = partes[0].toIntOrNull() ?: return false
        val b = partes[1].toIntOrNull() ?: return false
        val c = partes[2].toIntOrNull() ?: return false
        val d = partes[3].toIntOrNull() ?: return false
        if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return false
        return a == 10 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 169 && b == 254)
    }

    fun obtenerDireccionesBroadcast(): List<InetAddress> {
        val resultado = LinkedHashSet<InetAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (ia in iface.interfaceAddresses) {
                    val bcast = ia.broadcast
                    if (bcast is Inet4Address && !bcast.isLoopbackAddress) {
                        resultado.add(bcast)
                    }
                }
            }
        } catch (_: Exception) {
        }
        try {
            resultado.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }
        return resultado.toList()
    }

    fun sanitizarSegmento(segmento: String): String {
        return segmento
            .replace("\\", "_")
            .replace("/", "_")
            .replace("\u0000", "")
            .replace("..", "_")
            .trim()
            .ifEmpty { "archivo" }
    }
}

/**
 * Administra el código temporal de 6 dígitos para vinculaciones entrantes,
 * la presencia en línea de dispositivos vinculados y el bloqueo temporal por IP
 * ante intentos fallidos desde Internet.
 */
object GestorVinculacion {

    const val VIGENCIA_MAXIMA_MS = 15L * 60_000L // 15 minutos máximo (QR y enlace de 1 solo uso)
    const val VIGENCIA_CODIGO_MS = VIGENCIA_MAXIMA_MS
    const val VIGENCIA_DESPLIEGUE_REMOTO_MS = VIGENCIA_MAXIMA_MS
    private const val MAX_FALLOS_CODIGO = 5
    private const val MAX_FALLOS_POR_IP = 8
    private const val BLOQUEO_IP_MS = 5L * 60_000L // 5 minutos
    private const val VIGENCIA_PRESENCIA_CONECTADO_MS = 45_000L

    private data class EstadoPresencia(
        val conectado: Boolean,
        val verificadoEnMs: Long
    )

    private data class RegistroAbusoIp(
        val fallos: Int,
        val bloqueadoHastaMs: Long,
        val ultimoFalloMs: Long
    )

    @Volatile
    private var codigoActivo: String? = null

    @Volatile
    private var expiraEnMs: Long = 0L

    @Volatile
    private var fallosActuales: Int = 0

    private val presenciasVerificadas = ConcurrentHashMap<String, EstadoPresencia>()
    private val abusoPorIp = ConcurrentHashMap<String, RegistroAbusoIp>()

    @Synchronized
    fun generarCodigoTemporal(vigenciaMs: Long = VIGENCIA_MAXIMA_MS): String {
        val duracionSegura = vigenciaMs.coerceIn(60_000L, VIGENCIA_MAXIMA_MS)
        val nuevo = CriptoWan.generarCodigo6Digitos()
        codigoActivo = nuevo
        expiraEnMs = System.currentTimeMillis() + duracionSegura
        fallosActuales = 0
        return nuevo
    }

    @Synchronized
    fun cancelarCodigoTemporal() {
        codigoActivo = null
        expiraEnMs = 0L
        fallosActuales = 0
    }

    @Synchronized
    fun obtenerCodigoVigente(): Pair<String, Long>? {
        val codigo = codigoActivo ?: return null
        val restante = expiraEnMs - System.currentTimeMillis()
        if (restante <= 0L) {
            cancelarCodigoTemporal()
            return null
        }
        return codigo to (restante + 999L) / 1000L
    }

    @Synchronized
    fun registrarFalloVinculacion(ipRemota: String = "") {
        fallosActuales++
        if (fallosActuales >= MAX_FALLOS_CODIGO) {
            cancelarCodigoTemporal()
        }
        if (ipRemota.isNotBlank()) {
            registrarFalloAuthIp(ipRemota)
        }
    }

    @Synchronized
    fun consumirCodigoExitoso() {
        cancelarCodigoTemporal()
    }

    fun estaIpBloqueada(ipRemota: String): Boolean {
        if (ipRemota.isBlank()) return false
        val reg = abusoPorIp[ipRemota] ?: return false
        val ahora = System.currentTimeMillis()
        if (reg.bloqueadoHastaMs > ahora) return true
        if (ahora - reg.ultimoFalloMs > BLOQUEO_IP_MS * 2) {
            abusoPorIp.remove(ipRemota)
        }
        return false
    }

    fun registrarFalloAuthIp(ipRemota: String) {
        if (ipRemota.isBlank()) return
        val ahora = System.currentTimeMillis()
        abusoPorIp.compute(ipRemota) { _, previo ->
            val fallosPrev = if (previo != null && (ahora - previo.ultimoFalloMs) < BLOQUEO_IP_MS) {
                previo.fallos
            } else {
                0
            }
            val nuevos = fallosPrev + 1
            val bloqueo = if (nuevos >= MAX_FALLOS_POR_IP) ahora + BLOQUEO_IP_MS else 0L
            RegistroAbusoIp(fallos = nuevos, bloqueadoHastaMs = bloqueo, ultimoFalloMs = ahora)
        }
    }

    fun limpiarFalloIp(ipRemota: String) {
        if (ipRemota.isNotBlank()) {
            abusoPorIp.remove(ipRemota)
        }
    }

    fun registrarEstadoConexion(idDispositivo: String, conectado: Boolean) {
        if (idDispositivo.isBlank()) return
        presenciasVerificadas[idDispositivo] = EstadoPresencia(
            conectado = conectado,
            verificadoEnMs = System.currentTimeMillis()
        )
    }

    fun estaConectado(idDispositivo: String): Boolean {
        if (ServidorSigilo.tieneTunelActivo(idDispositivo)) return true
        val presencia = presenciasVerificadas[idDispositivo] ?: return false
        val ahora = System.currentTimeMillis()
        return presencia.conectado && (ahora - presencia.verificadoEnMs) < VIGENCIA_PRESENCIA_CONECTADO_MS
    }

    fun estaEnLinea(idDispositivo: String): Boolean = estaConectado(idDispositivo)
}
