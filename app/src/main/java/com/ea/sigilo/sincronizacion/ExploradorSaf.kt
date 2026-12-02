package com.ea.sigilo.sincronizacion

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

/**
 * Archivo local descubierto dentro de un árbol SAF o ruta directa del almacenamiento.
 */
data class ArchivoLocalSaf(
    val uriDocumento: Uri,
    val rutaRelativa: String,
    val subcarpetaRelativa: String,
    val nombre: String,
    val mimeType: String,
    val tamano: Long,
    val ultimaModificacion: Long,
    val archivoLocalDirecto: File? = null
)

/**
 * Filtros de exclusión por comodines de archivo (ej. *.pdf, *.tmp, temp_*)
 * y nombres o rutas relativas de directorios a omitir (ej. .thumbnails, cache, WhatsApp/Backups).
 */
data class FiltroExclusion(
    val patronesArchivo: List<Regex> = emptyList(),
    val directorios: List<String> = emptyList()
) {
    fun debeOmitirDirectorio(nombreDir: String, rutaRelativaDir: String): Boolean {
        if (directorios.isEmpty()) return false
        val nombreLower = nombreDir.lowercase()
        val rutaLower = rutaRelativaDir.replace('\\', '/').trim('/').lowercase()
        for (ex in directorios) {
            if (ex.contains('/')) {
                if (rutaLower == ex ||
                    rutaLower.startsWith("$ex/") ||
                    rutaLower.endsWith("/$ex") ||
                    rutaLower.contains("/$ex/")
                ) {
                    return true
                }
            } else {
                if (nombreLower == ex ||
                    rutaLower == ex ||
                    rutaLower.startsWith("$ex/") ||
                    rutaLower.endsWith("/$ex") ||
                    rutaLower.contains("/$ex/")
                ) {
                    return true
                }
            }
        }
        return false
    }

    fun debeOmitirArchivo(nombreArchivo: String, rutaRelativa: String): Boolean {
        if (patronesArchivo.isEmpty()) return false
        for (regex in patronesArchivo) {
            if (regex.matches(nombreArchivo) || regex.matches(rutaRelativa)) {
                return true
            }
        }
        return false
    }

    companion object {
        val VACIO = FiltroExclusion()

        fun desdeTexto(patronesRaw: String, directoriosRaw: String): FiltroExclusion {
            val separadores = Regex("[,;\\r\\n]+")
            val patrones = patronesRaw.split(separadores)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { compilarComodin(it) }

            val dirs = directoriosRaw.split(separadores)
                .map { it.replace('\\', '/').trim().trim('/').lowercase() }
                .filter { it.isNotEmpty() }
                .distinct()

            return FiltroExclusion(patrones, dirs)
        }

        private fun compilarComodin(patronEntrada: String): Regex {
            val patron = if (patronEntrada.startsWith(".") &&
                !patronEntrada.contains('*') &&
                !patronEntrada.contains('?')
            ) {
                "*$patronEntrada"
            } else {
                patronEntrada
            }
            val sb = StringBuilder("^")
            for (ch in patron) {
                when (ch) {
                    '*' -> sb.append(".*")
                    '?' -> sb.append(".")
                    '\\', '.', '+', '(', ')', '[', ']', '{', '}', '^', '$', '|' -> {
                        sb.append('\\').append(ch)
                    }
                    else -> sb.append(ch)
                }
            }
            sb.append("$")
            return Regex(sb.toString(), RegexOption.IGNORE_CASE)
        }
    }
}

/**
 * Explora directorios seleccionados por Storage Access Framework (content://)
 * o rutas locales directas (path:DCIM/Camera) dentro del almacenamiento compartido.
 */
object ExploradorSaf {

    const val PREFIJO_RUTA_LOCAL = "path:"

    private val PROYECCION_DOC = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED
    )

    fun crearIdentificadorRutaLocal(rutaRelativa: String): String {
        val limpia = normalizarRutaRelativa(rutaRelativa)
        return PREFIJO_RUTA_LOCAL + limpia
    }

    fun esRutaLocalDirecta(uriOPath: String): Boolean = uriOPath.startsWith(PREFIJO_RUTA_LOCAL)

    fun normalizarRutaRelativa(ruta: String): String {
        return ruta.replace('\\', '/')
            .split('/')
            .filter { it.isNotBlank() && it != "." && it != ".." }
            .joinToString("/")
    }

    fun obtenerRaizAlmacenamiento(): File = Environment.getExternalStorageDirectory().canonicalFile

    fun esRutaProtegidaAndroid(rutaRelativa: String): Boolean {
        val norm = normalizarRutaRelativa(rutaRelativa).lowercase()
        return norm == "android/data" ||
            norm.startsWith("android/data/") ||
            norm == "android/obb" ||
            norm.startsWith("android/obb/")
    }

    fun resolverArchivoEnAlmacenamiento(rutaRelativa: String): File {
        val raiz = obtenerRaizAlmacenamiento()
        val limpia = normalizarRutaRelativa(rutaRelativa)
        val destino = if (limpia.isEmpty()) raiz else File(raiz, limpia).canonicalFile
        val rutaRaiz = raiz.path
        require(destino.path == rutaRaiz || destino.path.startsWith("$rutaRaiz/")) {
            "Ruta fuera del almacenamiento permitido."
        }
        return destino
    }

    fun resolverArchivoEnAlmacenamientoONull(rutaRelativa: String): File? {
        return try {
            resolverArchivoEnAlmacenamiento(rutaRelativa)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Lista las entradas directas de [directorio] ordenadas (directorios primero).
     * Devuelve `null` si el sistema deniega la lectura (falta permiso o carpeta protegida).
     */
    fun listarHijosDirectos(directorio: File): List<File>? {
        val crudos = directorio.listFiles() ?: return null
        return crudos
            .filter {
                val n = it.name
                n.isNotBlank() && n != "." && n != ".." && !esArchivoTemporalSigilo(n)
            }
            .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
    }

    fun esArchivoTemporalSigilo(nombre: String): Boolean {
        return nombre.endsWith(".sigilo.tmp") ||
            nombre.endsWith(".sigilo.part") ||
            nombre.endsWith(".synchide.tmp") ||
            nombre.endsWith(".synchide.part")
    }

    fun deducirMimeType(nombreArchivo: String): String {
        val ext = nombreArchivo.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty()) return "application/octet-stream"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: when (ext) {
                "jpg", "jpeg" -> "image/jpeg"
                "png" -> "image/png"
                "webp" -> "image/webp"
                "gif" -> "image/gif"
                "bmp" -> "image/bmp"
                "tif", "tiff" -> "image/tiff"
                "svg" -> "image/svg+xml"
                "heic", "heif" -> "image/heif"
                "dng" -> "image/x-adobe-dng"
                "mp4", "m4v" -> "video/mp4"
                "mkv" -> "video/x-matroska"
                "webm" -> "video/webm"
                "mov" -> "video/quicktime"
                "3gp" -> "video/3gpp"
                "avi" -> "video/x-msvideo"
                "flv" -> "video/x-flv"
                "wmv" -> "video/x-ms-wmv"
                "ts", "mts", "m2ts" -> "video/mp2t"
                "mpg", "mpeg" -> "video/mpeg"
                else -> "application/octet-stream"
            }
    }

    fun obtenerNombreCarpeta(context: Context, treeUri: Uri): String {
        val raw = treeUri.toString()
        if (esRutaLocalDirecta(raw)) {
            val rel = raw.removePrefix(PREFIJO_RUTA_LOCAL).trim('/')
            return rel.ifEmpty { "Almacenamiento interno" }
        }
        try {
            val treeId = DocumentsContract.getTreeDocumentId(treeUri)
            if (treeId.startsWith("primary:")) {
                val rel = treeId.removePrefix("primary:").trim('/')
                if (rel.isNotEmpty()) return rel
                return "Almacenamiento interno"
            }
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeId)
            context.contentResolver.query(
                docUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nombre = cursor.getString(0)
                    if (!nombre.isNullOrBlank()) return nombre
                }
            }
        } catch (_: Exception) {
        }
        return treeUri.lastPathSegment?.substringAfter(':') ?: "Carpeta local"
    }

    fun extraerRutaRelativaSiExiste(uriOPath: String): String? {
        if (esRutaLocalDirecta(uriOPath)) {
            return normalizarRutaRelativa(uriOPath.removePrefix(PREFIJO_RUTA_LOCAL))
        }
        return try {
            val treeId = DocumentsContract.getTreeDocumentId(Uri.parse(uriOPath))
            when {
                treeId.startsWith("primary:") ->
                    normalizarRutaRelativa(treeId.removePrefix("primary:"))
                treeId.startsWith("home:") -> {
                    val sub = normalizarRutaRelativa(treeId.removePrefix("home:"))
                    if (sub.isEmpty()) "Documents" else "Documents/$sub"
                }
                treeId.startsWith("raw:") -> {
                    val rutaAbs = treeId.removePrefix("raw:")
                    val base = obtenerRaizAlmacenamiento().path
                    when {
                        rutaAbs == base -> ""
                        rutaAbs.startsWith("$base/") -> normalizarRutaRelativa(rutaAbs.removePrefix("$base/"))
                        else -> null
                    }
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun sugerirNombreRemoto(nombreMostrar: String): String {
        val limpio = nombreMostrar.trim('/').substringAfterLast('/').trim()
        return limpio.ifEmpty { "Respaldo" }
    }

    fun resolverDirectorioLocalSiExiste(uriOPath: String): File? {
        if (esRutaLocalDirecta(uriOPath)) {
            return try {
                val dir = resolverArchivoEnAlmacenamiento(uriOPath.removePrefix(PREFIJO_RUTA_LOCAL))
                if (dir.exists() && dir.isDirectory) dir else null
            } catch (_: Exception) {
                null
            }
        }
        return resolverDirectorioLocalSiExiste(Uri.parse(uriOPath))
    }

    fun resolverDirectorioLocalSiExiste(treeUri: Uri): File? {
        return try {
            val treeId = DocumentsContract.getTreeDocumentId(treeUri)
            val dir = when {
                treeId.startsWith("primary:") -> {
                    val rel = treeId.removePrefix("primary:").trim('/')
                    val base = obtenerRaizAlmacenamiento()
                    if (rel.isEmpty()) base else File(base, rel)
                }
                treeId.startsWith("home:") -> {
                    val rel = treeId.removePrefix("home:").trim('/')
                    val docs = File(obtenerRaizAlmacenamiento(), "Documents")
                    if (rel.isEmpty()) docs else File(docs, rel)
                }
                treeId.startsWith("raw:") -> File(treeId.removePrefix("raw:"))
                treeId.contains(':') -> {
                    val volumen = treeId.substringBefore(':').trim()
                    val rel = treeId.substringAfter(':').trim('/')
                    val baseVol = File("/storage", volumen)
                    if (rel.isEmpty()) baseVol else File(baseVol, rel)
                }
                else -> return null
            }
            if (dir.exists() && dir.isDirectory) dir.canonicalFile else null
        } catch (_: Exception) {
            null
        }
    }

    fun abrirEntradaArchivo(context: Context, archivo: ArchivoLocalSaf): InputStream? {
        if (archivo.archivoLocalDirecto != null) {
            return FileInputStream(archivo.archivoLocalDirecto)
        }
        return context.contentResolver.openInputStream(archivo.uriDocumento)
    }

    fun listarArchivos(
        context: Context,
        uriOPath: String,
        incluirSubcarpetas: Boolean,
        filtro: FiltroExclusion = FiltroExclusion.VACIO,
        estaCancelado: () -> Boolean = { false }
    ): List<ArchivoLocalSaf> {
        if (esRutaLocalDirecta(uriOPath)) {
            val dir = resolverArchivoEnAlmacenamiento(uriOPath.removePrefix(PREFIJO_RUTA_LOCAL))
            return listarArchivosEnDirectorio(dir, incluirSubcarpetas, filtro, estaCancelado)
        }
        return listarArchivos(context, Uri.parse(uriOPath), incluirSubcarpetas, filtro, estaCancelado)
    }

    fun listarArchivosEnDirectorio(
        directorio: File,
        incluirSubcarpetas: Boolean,
        filtro: FiltroExclusion = FiltroExclusion.VACIO,
        estaCancelado: () -> Boolean = { false }
    ): List<ArchivoLocalSaf> {
        val resultado = mutableListOf<ArchivoLocalSaf>()
        if (!directorio.exists() || !directorio.isDirectory) return resultado
        recorrerDirectorioFile(directorio, "", incluirSubcarpetas, filtro, estaCancelado, resultado)
        return resultado
    }

    private fun recorrerDirectorioFile(
        dir: File,
        prefijoRelativo: String,
        incluirSubcarpetas: Boolean,
        filtro: FiltroExclusion,
        estaCancelado: () -> Boolean,
        acumulado: MutableList<ArchivoLocalSaf>
    ) {
        if (estaCancelado()) return
        val hijos = dir.listFiles() ?: return
        for (hijo in hijos) {
            if (estaCancelado()) return
            val nombre = hijo.name
            if (nombre.isBlank() || nombre == "." || nombre == ".." || esArchivoTemporalSigilo(nombre)) continue
            val rutaRel = if (prefijoRelativo.isEmpty()) nombre else "$prefijoRelativo/$nombre"
            if (hijo.isDirectory) {
                if (incluirSubcarpetas && !filtro.debeOmitirDirectorio(nombre, rutaRel)) {
                    recorrerDirectorioFile(hijo, rutaRel, true, filtro, estaCancelado, acumulado)
                }
            } else if (hijo.isFile) {
                if (filtro.debeOmitirArchivo(nombre, rutaRel)) continue
                acumulado.add(
                    ArchivoLocalSaf(
                        uriDocumento = Uri.fromFile(hijo),
                        rutaRelativa = rutaRel,
                        subcarpetaRelativa = prefijoRelativo,
                        nombre = nombre,
                        mimeType = deducirMimeType(nombre),
                        tamano = hijo.length(),
                        ultimaModificacion = hijo.lastModified(),
                        archivoLocalDirecto = hijo
                    )
                )
            }
        }
    }

    fun listarArchivos(
        context: Context,
        treeUri: Uri,
        incluirSubcarpetas: Boolean,
        filtro: FiltroExclusion = FiltroExclusion.VACIO,
        estaCancelado: () -> Boolean = { false }
    ): List<ArchivoLocalSaf> {
        val resultado = mutableListOf<ArchivoLocalSaf>()
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        recorrerNivel(context, treeUri, rootDocId, "", incluirSubcarpetas, filtro, estaCancelado, resultado)
        return resultado
    }

    private fun recorrerNivel(
        context: Context,
        treeUri: Uri,
        parentDocId: String,
        prefijoRelativo: String,
        incluirSubcarpetas: Boolean,
        filtro: FiltroExclusion,
        estaCancelado: () -> Boolean,
        acumulado: MutableList<ArchivoLocalSaf>
    ) {
        if (estaCancelado()) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        context.contentResolver.query(childrenUri, PROYECCION_DOC, null, null, null)?.use { cursor ->
            val idxId = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val idxNombre = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val idxMime = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val idxTam = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val idxMod = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

            while (cursor.moveToNext()) {
                if (estaCancelado()) return
                val docId = if (idxId >= 0) cursor.getString(idxId) else continue
                val nombre = if (idxNombre >= 0) cursor.getString(idxNombre) else continue
                if (nombre.isNullOrBlank() || nombre == "." || nombre == ".." || esArchivoTemporalSigilo(nombre)) continue

                val mime = if (idxMime >= 0) cursor.getString(idxMime).orEmpty() else ""
                val rutaRel = if (prefijoRelativo.isEmpty()) nombre else "$prefijoRelativo/$nombre"

                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    if (incluirSubcarpetas && !filtro.debeOmitirDirectorio(nombre, rutaRel)) {
                        recorrerNivel(context, treeUri, docId, rutaRel, true, filtro, estaCancelado, acumulado)
                    }
                } else {
                    if (filtro.debeOmitirArchivo(nombre, rutaRel)) continue
                    val tamano = if (idxTam >= 0 && !cursor.isNull(idxTam)) cursor.getLong(idxTam) else -1L
                    val mod = if (idxMod >= 0 && !cursor.isNull(idxMod)) cursor.getLong(idxMod) else 0L
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    acumulado.add(
                        ArchivoLocalSaf(
                            uriDocumento = docUri,
                            rutaRelativa = rutaRel,
                            subcarpetaRelativa = prefijoRelativo,
                            nombre = nombre,
                            mimeType = mime.ifBlank { deducirMimeType(nombre) },
                            tamano = tamano,
                            ultimaModificacion = mod
                        )
                    )
                }
            }
        }
    }
}
