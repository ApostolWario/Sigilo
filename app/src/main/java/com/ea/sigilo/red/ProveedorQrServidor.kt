package com.ea.sigilo.red

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream

/**
 * ContentProvider nativo de solo lectura (sin AndroidX FileProvider) exclusivo de Sigilo Servidor
 * para compartir el PNG temporal del código QR de vinculación junto con el enlace de 1 solo uso.
 */
class ProveedorQrServidor : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? {
        return if (esUriQrValida(uri)) MIME_PNG else null
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val ctx = context ?: return null
        if (!esUriQrValida(uri)) return null
        val archivo = archivoQr(ctx)
        val columnas = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(columnas, 1)
        val valores = arrayOfNulls<Any>(columnas.size)
        for (i in columnas.indices) {
            valores[i] = when (columnas[i]) {
                OpenableColumns.DISPLAY_NAME -> NOMBRE_ARCHIVO
                OpenableColumns.SIZE -> if (archivo.exists()) archivo.length() else 0L
                else -> null
            }
        }
        cursor.addRow(valores)
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val ctx = context ?: throw FileNotFoundException("Contexto no disponible.")
        if (!esUriQrValida(uri)) {
            throw FileNotFoundException("Recurso no permitido: $uri")
        }
        if (mode != "r") {
            throw SecurityException("Solo se permite acceso de lectura al QR temporal.")
        }
        val archivo = archivoQr(ctx)
        if (!archivo.exists()) {
            throw FileNotFoundException("QR temporal no encontrado o ya caducado.")
        }
        return ParcelFileDescriptor.open(archivo, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    private fun esUriQrValida(uri: Uri): Boolean {
        val ctx = context ?: return false
        return uri.authority == autoridad(ctx) && uri.lastPathSegment == NOMBRE_ARCHIVO
    }

    companion object {
        private const val SUBCARPETA_CACHE = "qr_share"
        private const val NOMBRE_ARCHIVO = "sigilo_qr_vinculacion.png"
        private const val MIME_PNG = "image/png"

        fun autoridad(context: Context): String = "${context.packageName}.qrshare"

        private fun archivoQr(context: Context): File {
            val dir = File(context.cacheDir, SUBCARPETA_CACHE)
            return File(dir, NOMBRE_ARCHIVO)
        }

        fun guardarQrTemporalYCrearUri(context: Context, bitmap: Bitmap): Uri? {
            return try {
                val destino = archivoQr(context)
                destino.parentFile?.mkdirs()
                FileOutputStream(destino).use { out ->
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                        return null
                    }
                    out.flush()
                }
                Uri.Builder()
                    .scheme("content")
                    .authority(autoridad(context))
                    .appendPath(NOMBRE_ARCHIVO)
                    .build()
            } catch (_: Exception) {
                null
            }
        }

        fun limpiarQrTemporal(context: Context) {
            try {
                val archivo = archivoQr(context)
                if (archivo.exists()) {
                    archivo.delete()
                }
            } catch (_: Exception) {
            }
        }
    }
}
