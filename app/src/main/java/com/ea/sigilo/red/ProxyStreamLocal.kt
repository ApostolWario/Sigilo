package com.ea.sigilo.red

import android.content.Context
import com.ea.sigilo.datos.DispositivoConfianza
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Proxy HTTP efímero escuchando únicamente en 127.0.0.1 (loopback local del Servidor)
 * para alimentar VideoView / MediaPlayer con soporte HTTP Range (206 Partial Content),
 * obteniendo los rangos cifrados AES-256-GCM en vivo sobre el canal de datos del Cliente.
 */
class ProxyStreamLocal(
    private val context: Context,
    private val cliente: DispositivoConfianza,
    private val rutaRelativa: String,
    private val info: InfoArchivoRemoto
) {
    private val tokenSesion = UUID.randomUUID().toString().replace("-", "")
    private val activo = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var ejecutorAceptar: ExecutorService? = null
    private var ejecutorPeticiones: ExecutorService? = null

    fun iniciar(): String {
        val ss = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        activo.set(true)
        ejecutorAceptar = Executors.newSingleThreadExecutor()
        ejecutorPeticiones = Executors.newCachedThreadPool()

        ejecutorAceptar?.execute {
            while (activo.get() && !ss.isClosed) {
                try {
                    val s = ss.accept()
                    ejecutorPeticiones?.execute { manejarHttp(s) }
                } catch (_: Exception) {
                    if (!activo.get()) break
                }
            }
        }
        return "http://127.0.0.1:${ss.localPort}/$tokenSesion/media"
    }

    fun detener() {
        activo.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        ejecutorAceptar?.shutdownNow()
        ejecutorPeticiones?.shutdownNow()
    }

    private fun manejarHttp(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 60_000
                val lector = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.US_ASCII))
                val lineaSolicitud = lector.readLine() ?: return
                val partes = lineaSolicitud.split(' ')
                if (partes.size < 2) return
                val metodo = partes[0].uppercase()
                val rutaUrl = partes[1]

                var cabeceraRange: String? = null
                var linea = lector.readLine()
                while (!linea.isNullOrEmpty()) {
                    if (linea.startsWith("Range:", ignoreCase = true)) {
                        cabeceraRange = linea.substringAfter(':').trim()
                    }
                    linea = lector.readLine()
                }

                val salida = BufferedOutputStream(s.getOutputStream())
                if (!rutaUrl.startsWith("/$tokenSesion/")) {
                    salida.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    salida.flush()
                    return
                }

                val total = info.tamano
                var inicio = 0L
                var fin = if (total > 0L) total - 1L else 0L
                var esParcial = false

                if (cabeceraRange != null && cabeceraRange.startsWith("bytes=")) {
                    val rango = cabeceraRange.removePrefix("bytes=").substringBefore(',').trim()
                    val inicioStr = rango.substringBefore('-')
                    val finStr = rango.substringAfter('-', "")
                    inicio = inicioStr.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                    fin = finStr.toLongOrNull()?.coerceAtMost(total - 1L) ?: (total - 1L)
                    if (fin < inicio) fin = total - 1L
                    esParcial = true
                }

                val longitud = if (total > 0L) (fin - inicio + 1L) else 0L
                val headers = buildString {
                    if (esParcial) {
                        append("HTTP/1.1 206 Partial Content\r\n")
                        append("Content-Range: bytes ").append(inicio).append("-").append(fin).append("/").append(total).append("\r\n")
                    } else {
                        append("HTTP/1.1 200 OK\r\n")
                    }
                    append("Content-Type: ").append(info.mimeType).append("\r\n")
                    append("Accept-Ranges: bytes\r\n")
                    append("Content-Length: ").append(longitud).append("\r\n")
                    append("Connection: close\r\n\r\n")
                }
                salida.write(headers.toByteArray(Charsets.US_ASCII))
                salida.flush()

                if (metodo == "HEAD" || longitud <= 0L) return

                val servidoDesdeCache = CacheStreamServidor.leerRangoSiDisponible(
                    context = context,
                    idCliente = cliente.idDispositivo,
                    rutaRelativa = rutaRelativa,
                    tamano = info.tamano,
                    ultimaModificacion = info.ultimaModificacion,
                    inicio = inicio,
                    longitud = longitud,
                    destino = salida
                )
                if (servidoDesdeCache) return

                val escritorCache = CacheStreamServidor.abrirEscritorRangoVideo(
                    context = context,
                    idCliente = cliente.idDispositivo,
                    rutaRelativa = rutaRelativa,
                    tamano = info.tamano,
                    ultimaModificacion = info.ultimaModificacion,
                    inicio = inicio
                )
                try {
                    val destinoCombinado = if (escritorCache != null) {
                        object : OutputStream() {
                            private val single = ByteArray(1)
                            override fun write(b: Int) {
                                single[0] = b.toByte()
                                salida.write(b)
                                escritorCache.escribir(single, 0, 1)
                            }

                            override fun write(b: ByteArray, off: Int, len: Int) {
                                salida.write(b, off, len)
                                escritorCache.escribir(b, off, len)
                            }

                            override fun flush() {
                                salida.flush()
                            }
                        }
                    } else {
                        salida
                    }

                    ClienteSigilo.descargarRangoAFlujo(
                        context = context,
                        cliente = cliente,
                        rutaRelativa = rutaRelativa,
                        offset = inicio,
                        longitud = longitud,
                        destino = destinoCombinado
                    )
                    salida.flush()
                } finally {
                    escritorCache?.close()
                }
            } catch (_: Exception) {
            }
        }
    }
}
