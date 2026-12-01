package com.ea.sigilo.red

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * Datos validados extraídos de un código QR de vinculación de Sigilo.
 */
data class DatosQrVinculacion(
    val host: String,
    val puerto: Int,
    val codigo: String,
    val nombre: String
)

/**
 * Serialización, validación y renderizado de códigos QR de vinculación por Internet
 * entre Sigilo Servidor y Sigilo Cliente.
 *
 * Formato compacto: sigilo://pair?host=<ip_o_dominio>&p=<puerto>&c=<codigo6>&n=<nombre>
 */
object QrVinculacion {

    private const val ESQUEMA = "sigilo"
    private const val HOST_VINCULACION = "pair"
    private const val TAMANO_DEFECTO_PX = 560

    fun construirUri(
        host: String,
        puerto: Int,
        codigo: String,
        nombre: String
    ): String {
        val builder = Uri.Builder()
            .scheme(ESQUEMA)
            .authority(HOST_VINCULACION)
            .appendQueryParameter("host", host.trim())
            .appendQueryParameter("p", puerto.toString())
            .appendQueryParameter("c", codigo.trim())
        val nombreLimpio = nombre.trim().take(48)
        if (nombreLimpio.isNotEmpty()) {
            builder.appendQueryParameter("n", nombreLimpio)
        }
        return builder.build().toString()
    }

    fun parsearQrVinculacion(texto: String?): DatosQrVinculacion? {
        val limpio = texto?.trim().orEmpty()
        if (limpio.isEmpty()) return null

        val uri = try {
            Uri.parse(limpio)
        } catch (_: Exception) {
            return null
        }

        if (!ESQUEMA.equals(uri.scheme, ignoreCase = true)) return null
        if (!HOST_VINCULACION.equals(uri.host, ignoreCase = true)) return null

        val host = (uri.getQueryParameter("host") ?: uri.getQueryParameter("ip"))?.trim().orEmpty()
        if (!esDireccionValida(host)) return null

        val puerto = uri.getQueryParameter("p")?.trim()?.toIntOrNull() ?: return null
        if (puerto !in 1..65535) return null

        val codigo = uri.getQueryParameter("c")?.trim().orEmpty()
        if (codigo.length != 6 || !codigo.all { it in '0'..'9' }) return null

        val nombre = uri.getQueryParameter("n")?.trim()?.take(48).orEmpty()
            .ifEmpty { "Servidor Sigilo" }

        return DatosQrVinculacion(
            host = host,
            puerto = puerto,
            codigo = codigo,
            nombre = nombre
        )
    }

    fun generarBitmapQr(
        contenido: String,
        tamanoPx: Int = TAMANO_DEFECTO_PX
    ): Bitmap? {
        val texto = contenido.trim()
        if (texto.isEmpty()) return null
        val lado = tamanoPx.coerceIn(160, 1024)
        return try {
            val hints = mapOf(
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
                EncodeHintType.CHARACTER_SET to "UTF-8",
                EncodeHintType.MARGIN to 1
            )
            val matriz = QRCodeWriter().encode(
                texto,
                BarcodeFormat.QR_CODE,
                lado,
                lado,
                hints
            )
            val ancho = matriz.width
            val alto = matriz.height
            val pixeles = IntArray(ancho * alto)
            for (y in 0 until alto) {
                val fila = y * ancho
                for (x in 0 until ancho) {
                    pixeles[fila + x] = if (matriz.get(x, y)) Color.BLACK else Color.WHITE
                }
            }
            Bitmap.createBitmap(ancho, alto, Bitmap.Config.ARGB_8888).apply {
                setPixels(pixeles, 0, ancho, 0, 0, ancho, alto)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun esDireccionValida(host: String): Boolean {
        if (host.isEmpty() || host.length > 128) return false
        if (host.any { it.isWhitespace() || it.code < 32 }) return false
        val partesIpv4 = host.split('.')
        if (partesIpv4.size == 4 && partesIpv4.all { parte ->
                val n = parte.toIntOrNull()
                n != null && n in 0..255
            }
        ) {
            return true
        }
        return host.all { c ->
            c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '.' || c == '-' || c == ':'
        }
    }
}
