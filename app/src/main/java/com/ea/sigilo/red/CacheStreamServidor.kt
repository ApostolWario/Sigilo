package com.ea.sigilo.red

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock

data class ResumenCacheStream(
    val bytesTotales: Long,
    val cantidadArchivos: Int
)

/**
 * Caché privada en disco del Servidor (`cacheDir/stream_cache`) para todas las visualizaciones en streaming:
 * - `media/`: fotos completas y vídeos cacheados por rangos HTTP (con intervalos fusionados en `.meta`).
 * - `thumbs/`: miniaturas JPEG del explorador remoto.
 *
 * Mantiene los archivos fuera de la galería del sistema, invalida automáticamente ante cambios de tamaño
 * o fecha de modificación, aplica expulsión LRU sobre 512 MB y permite vaciado manual seguro.
 */
object CacheStreamServidor {

    private const val CARPETA_RAIZ = "stream_cache"
    private const val CARPETA_MEDIA = "media"
    private const val CARPETA_THUMBS = "thumbs"
    private const val CUOTA_MAXIMA_BYTES = 512L * 1024L * 1024L
    private const val CUOTA_OBJETIVO_LRU_BYTES = 430L * 1024L * 1024L

    private val bloqueoGlobal = ReentrantReadWriteLock()
    private val bloqueosPorClave = ConcurrentHashMap<String, Any>()
    private val generacionVaciado = AtomicLong(0L)

    fun obtenerGeneracionVaciado(): Long = generacionVaciado.get()

    private fun lockDe(clave: String): Any = bloqueosPorClave.computeIfAbsent(clave) { Any() }

    private fun dirRaiz(context: Context): File = File(context.applicationContext.cacheDir, CARPETA_RAIZ)

    private fun dirMedia(context: Context): File = File(dirRaiz(context), CARPETA_MEDIA).apply {
        if (!exists()) mkdirs()
    }

    private fun dirThumbs(context: Context): File = File(dirRaiz(context), CARPETA_THUMBS).apply {
        if (!exists()) mkdirs()
    }

    private fun hashCorto(texto: String, longitudHex: Int): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(texto.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format(Locale.US, "%02x", b))
        }
        return sb.substring(0, longitudHex.coerceAtMost(sb.length))
    }

    private fun prefijoRuta(idCliente: String, rutaRelativa: String): String {
        return hashCorto("$idCliente|$rutaRelativa", 24)
    }

    private fun claveMedia(
        idCliente: String,
        rutaRelativa: String,
        tamano: Long,
        ultimaModificacion: Long
    ): String {
        return "${prefijoRuta(idCliente, rutaRelativa)}_${tamano}_${ultimaModificacion}"
    }

    private fun claveMiniatura(
        idCliente: String,
        rutaRelativa: String,
        ultimaModificacion: Long
    ): String {
        return "${prefijoRuta(idCliente, rutaRelativa)}_${ultimaModificacion}"
    }

    fun obtenerFotoCacheada(
        context: Context,
        idCliente: String,
        rutaRelativa: String,
        tamano: Long,
        ultimaModificacion: Long
    ): File? {
        val clave = claveMedia(idCliente, rutaRelativa, tamano, ultimaModificacion)
        val rl = bloqueoGlobal.readLock()
        rl.lock()
        try {
            synchronized(lockDe(clave)) {
                val archivo = File(dirMedia(context), "$clave.bin")
                if (archivo.isFile && (tamano <= 0L || archivo.length() == tamano)) {
                    archivo.setLastModified(System.currentTimeMillis())
                    return archivo
                }
                return null
            }
        } finally {
            rl.unlock()
        }
    }

    fun guardarFotoCache(
        context: Context,
        idCliente: String,
        rutaRelativa: String,
        tamano: Long,
        ultimaModificacion: Long,
        escribir: (OutputStream) -> Unit
    ): File {
        val clave = claveMedia(idCliente, rutaRelativa, tamano, ultimaModificacion)
        val rl = bloqueoGlobal.readLock()
        rl.lock()
        try {
            val archivoFinal = synchronized(lockDe(clave)) {
                val carpeta = dirMedia(context)
                val destino = File(carpeta, "$clave.bin")
                val temporal = File(carpeta, "$clave.part")
                try {
                    FileOutputStream(temporal).use { fos ->
                        BufferedOutputStream(fos).use { bos ->
                            escribir(bos)
                            bos.flush()
                        }
                    }
                    if (destino.exists()) destino.delete()
                    if (!temporal.renameTo(destino)) {
                        temporal.copyTo(destino, overwrite = true)
                        temporal.delete()
                    }
                    destino.setLastModified(System.currentTimeMillis())
                    destino
                } catch (e: Exception) {
                    temporal.delete()
                    throw e
                }
            }
            aplicarCuotaLruSiExcede(context, protegerClave = clave)
            return archivoFinal
        } finally {
            rl.unlock()
        }
    }

    fun obtenerMiniaturaCacheada(
        context: Context,
        idCliente: String,
        rutaRelativa: String,
        ultimaModificacion: Long
    ): ByteArray? {
        val clave = claveMiniatura(idCliente, rutaRelativa, ultimaModificacion)
        val rl = bloqueoGlobal.readLock()
        rl.lock()
        try {
            synchronized(lockDe("t_$clave")) {
                val archivo = File(dirThumbs(context), "$clave.jpg")
                if (!archivo.isFile || archivo.length() <= 0L) return null
                archivo.setLastModified(System.currentTimeMillis())
                return try {
                    archivo.readBytes()
                } catch (_: Exception) {
                    null
                }
            }
        } finally {
            rl.unlock()
        }
    }

    fun guardarMiniaturaCache(
        context: Context,
        idCliente: String,
        rutaRelativa: String,
        ultimaModificacion: Long,
        jpegBytes: ByteArray
    ) {
        if (jpegBytes.isEmpty()) return
        val clave = claveMiniatura(idCliente, rutaRelativa, ultimaModificacion)
        val rl = bloqueoGlobal.readLock()
        rl.lock()
        try {
            synchronized(lockDe("t_$clave")) {
                val carpeta = dirThumbs(context)
                val destino = File(carpeta, "$clave.jpg")
                val temporal = File(carpeta, "$clave.part")
                try {
                    FileOutputStream(temporal).use { it.write(jpegBytes) }
                    if (destino.exists()) destino.delete()
                    if (!temporal.renameTo(destino)) {
                        temporal.copyTo(destino, overwrite = true)
                        temporal.delete()
                    }
                    destino.setLastModified(System.currentTimeMillis())
                } catch (_: Exception) {
                    temporal.delete()
                }
            }
        } finally {
            rl.unlock()
        }
    }

    fun leerRangoSiDisponible(
        context: Context,
        idCliente: String,
        rutaRelativa: String,
        tamano: Long,
        ultimaModificacion: Long,
        inicio: Long,
        longitud: Long,
        destino: OutputStream
    ): Boolean {
        if (tamano <= 0L || longitud <= 0L || inicio < 0L) return false
        val fin = inicio + longitud - 1L
        val clave = claveMedia(idCliente, rutaRelativa, tamano, ultimaModificacion)

        val rl = bloqueoGlobal.readLock()
        rl.lock()
        try {
            val archivo = synchronized(lockDe(clave)) {
                val carpeta = dirMedia(context)
                val datos = File(carpeta, "$clave.bin")
                val meta = File(carpeta, "$clave.meta")
                if (!datos.isFile || datos.length() < fin + 1L) return false
                val rangos = leerRangosMeta(meta, tamano)
                val cubierto = rangos.any { (a, b) -> inicio >= a && fin <= b }
                if (!cubierto) return false
                datos.setLastModified(System.currentTimeMillis())
                datos
            }

            RandomAccessFile(archivo, "r").use { raf ->
                raf.seek(inicio)
                val buf = ByteArray(64 * 1024)
                var restante = longitud
                while (restante > 0L) {
                    val aLeer = minOf(buf.size.toLong(), restante).toInt()
                    val leidos = raf.read(buf, 0, aLeer)
                    if (leidos <= 0) break
                    destino.write(buf, 0, leidos)
                    restante -= leidos
                }
                destino.flush()
            }
            return true
        } catch (_: Exception) {
            return false
        } finally {
            rl.unlock()
        }
    }

    class EscritorRangoCache internal constructor(
        private val context: Context,
        private val clave: String,
        private val tamanoTotal: Long,
        private val inicio: Long,
        private val archivoDatos: File,
        private val archivoMeta: File,
        private val raf: RandomAccessFile,
        private val generacionInicial: Long
    ) : Closeable {

        private var bytesEscritos: Long = 0L
        private var cerrado: Boolean = false

        fun escribir(b: ByteArray, off: Int, len: Int) {
            if (cerrado || len <= 0) return
            if (generacionVaciado.get() != generacionInicial) {
                cerrarSinConfirmar()
                return
            }
            try {
                synchronized(lockDe(clave)) {
                    if (!archivoDatos.exists()) {
                        cerrarSinConfirmar()
                        return
                    }
                    raf.seek(inicio + bytesEscritos)
                    raf.write(b, off, len)
                    bytesEscritos += len
                }
            } catch (_: Exception) {
                cerrarSinConfirmar()
            }
        }

        override fun close() {
            if (cerrado) return
            cerrado = true
            try {
                raf.close()
            } catch (_: Exception) {
            }
            if (bytesEscritos > 0L && generacionVaciado.get() == generacionInicial) {
                val rl = bloqueoGlobal.readLock()
                rl.lock()
                try {
                    synchronized(lockDe(clave)) {
                        if (archivoDatos.isFile && generacionVaciado.get() == generacionInicial) {
                            val finEscrito = (inicio + bytesEscritos - 1L).coerceAtMost(tamanoTotal - 1L)
                            if (finEscrito >= inicio) {
                                val existentes = leerRangosMeta(archivoMeta, tamanoTotal)
                                val fusionados = fusionarRangos(existentes + (inicio to finEscrito))
                                guardarRangosMeta(archivoMeta, tamanoTotal, fusionados)
                                archivoDatos.setLastModified(System.currentTimeMillis())
                            }
                        }
                    }
                    aplicarCuotaLruSiExcede(context, protegerClave = clave)
                } catch (_: Exception) {
                } finally {
                    rl.unlock()
                }
            }
        }

        private fun cerrarSinConfirmar() {
            if (cerrado) return
            cerrado = true
            bytesEscritos = 0L
            try {
                raf.close()
            } catch (_: Exception) {
            }
        }
    }

    fun abrirEscritorRangoVideo(
        context: Context,
        idCliente: String,
        rutaRelativa: String,
        tamano: Long,
        ultimaModificacion: Long,
        inicio: Long
    ): EscritorRangoCache? {
        if (tamano <= 0L || inicio < 0L || inicio >= tamano) return null
        val clave = claveMedia(idCliente, rutaRelativa, tamano, ultimaModificacion)
        val gen = generacionVaciado.get()

        val rl = bloqueoGlobal.readLock()
        rl.lock()
        try {
            synchronized(lockDe(clave)) {
                val carpeta = dirMedia(context)
                val datos = File(carpeta, "$clave.bin")
                val meta = File(carpeta, "$clave.meta")
                val raf = RandomAccessFile(datos, "rw")
                if (raf.length() < tamano) {
                    raf.setLength(tamano)
                }
                return EscritorRangoCache(
                    context = context.applicationContext,
                    clave = clave,
                    tamanoTotal = tamano,
                    inicio = inicio,
                    archivoDatos = datos,
                    archivoMeta = meta,
                    raf = raf,
                    generacionInicial = gen
                )
            }
        } catch (_: Exception) {
            return null
        } finally {
            rl.unlock()
        }
    }

    fun invalidarRuta(context: Context, idCliente: String, rutaRelativa: String) {
        val prefijo = "${prefijoRuta(idCliente, rutaRelativa)}_"
        val rl = bloqueoGlobal.readLock()
        rl.lock()
        try {
            val carpetas = listOf(File(dirRaiz(context), CARPETA_MEDIA), File(dirRaiz(context), CARPETA_THUMBS))
            for (dir in carpetas) {
                dir.listFiles()?.forEach { f ->
                    if (f.name.startsWith(prefijo)) {
                        f.delete()
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            rl.unlock()
        }
    }

    fun obtenerResumen(context: Context): ResumenCacheStream {
        val rl = bloqueoGlobal.readLock()
        rl.lock()
        try {
            var bytes = 0L
            var archivos = 0
            val mediaDir = File(dirRaiz(context), CARPETA_MEDIA)
            mediaDir.listFiles()?.forEach { f ->
                if (f.isFile) {
                    bytes += f.length()
                    if (f.name.endsWith(".bin")) archivos++
                }
            }
            val thumbsDir = File(dirRaiz(context), CARPETA_THUMBS)
            thumbsDir.listFiles()?.forEach { f ->
                if (f.isFile) {
                    bytes += f.length()
                    if (f.name.endsWith(".jpg")) archivos++
                }
            }
            return ResumenCacheStream(bytesTotales = bytes, cantidadArchivos = archivos)
        } finally {
            rl.unlock()
        }
    }

    fun vaciarCache(context: Context): ResumenCacheStream {
        val antes = obtenerResumen(context)
        val wl = bloqueoGlobal.writeLock()
        wl.lock()
        try {
            generacionVaciado.incrementAndGet()
            val raiz = dirRaiz(context)
            borrarRecursivo(raiz)
            bloqueosPorClave.clear()
        } finally {
            wl.unlock()
        }
        return antes
    }

    fun formatearTamano(bytes: Long): String {
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytes >= gb -> String.format(Locale.getDefault(), "%.2f GB", bytes / gb)
            bytes >= mb -> String.format(Locale.getDefault(), "%.1f MB", bytes / mb)
            bytes >= kb -> String.format(Locale.getDefault(), "%.0f KB", bytes / kb)
            else -> "$bytes B"
        }
    }

    private fun aplicarCuotaLruSiExcede(context: Context, protegerClave: String) {
        try {
            val raiz = dirRaiz(context)
            if (!raiz.exists()) return
            val candidatos = mutableListOf<File>()
            var total = 0L
            for (sub in listOf(File(raiz, CARPETA_MEDIA), File(raiz, CARPETA_THUMBS))) {
                sub.listFiles()?.forEach { f ->
                    if (f.isFile) {
                        total += f.length()
                        if (!f.name.startsWith("$protegerClave.")) {
                            candidatos.add(f)
                        }
                    }
                }
            }
            if (total <= CUOTA_MAXIMA_BYTES) return

            candidatos.sortBy { it.lastModified() }
            for (f in candidatos) {
                if (total <= CUOTA_OBJETIVO_LRU_BYTES) break
                val tam = f.length()
                if (f.delete()) {
                    total -= tam
                    if (f.name.endsWith(".bin")) {
                        val meta = File(f.parentFile, f.name.removeSuffix(".bin") + ".meta")
                        if (meta.exists()) {
                            val tm = meta.length()
                            if (meta.delete()) total -= tm
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun leerRangosMeta(meta: File, tamanoEsperado: Long): List<Pair<Long, Long>> {
        if (!meta.isFile) return emptyList()
        return try {
            val json = JSONObject(meta.readText(Charsets.UTF_8))
            if (json.optLong("tamano", -1L) != tamanoEsperado) return emptyList()
            val arr = json.optJSONArray("rangos") ?: return emptyList()
            val lista = mutableListOf<Pair<Long, Long>>()
            for (i in 0 until arr.length()) {
                val par = arr.optJSONArray(i) ?: continue
                if (par.length() >= 2) {
                    val a = par.optLong(0, -1L)
                    val b = par.optLong(1, -1L)
                    if (a >= 0L && b >= a) lista.add(a to b)
                }
            }
            lista
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun guardarRangosMeta(meta: File, tamanoTotal: Long, rangos: List<Pair<Long, Long>>) {
        val arr = JSONArray()
        for ((a, b) in rangos) {
            arr.put(JSONArray().put(a).put(b))
        }
        val completo = rangos.size == 1 && rangos[0].first == 0L && rangos[0].second >= tamanoTotal - 1L
        val json = JSONObject().apply {
            put("tamano", tamanoTotal)
            put("completo", completo)
            put("rangos", arr)
        }
        val tmp = File(meta.parentFile, meta.name + ".tmp")
        tmp.writeText(json.toString(), Charsets.UTF_8)
        if (meta.exists()) meta.delete()
        if (!tmp.renameTo(meta)) {
            tmp.copyTo(meta, overwrite = true)
            tmp.delete()
        }
    }

    private fun fusionarRangos(rangos: List<Pair<Long, Long>>): List<Pair<Long, Long>> {
        if (rangos.isEmpty()) return emptyList()
        val ordenados = rangos.sortedBy { it.first }
        val resultado = mutableListOf<Pair<Long, Long>>()
        var actualIni = ordenados[0].first
        var actualFin = ordenados[0].second
        for (i in 1 until ordenados.size) {
            val (ini, fin) = ordenados[i]
            if (ini <= actualFin + 1L) {
                if (fin > actualFin) actualFin = fin
            } else {
                resultado.add(actualIni to actualFin)
                actualIni = ini
                actualFin = fin
            }
        }
        resultado.add(actualIni to actualFin)
        return resultado
    }

    private fun borrarRecursivo(archivo: File) {
        if (!archivo.exists()) return
        if (archivo.isDirectory) {
            archivo.listFiles()?.forEach { borrarRecursivo(it) }
        }
        archivo.delete()
    }
}
