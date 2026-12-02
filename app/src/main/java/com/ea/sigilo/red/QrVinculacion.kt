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
    val nombre: String,
    val relayHost: String = "",
    val relayPuerto: Int = 0,
    val serverId: String = "",
    val relayToken: String = "",
    val relayUsarTls: Boolean = true,
    val ipTailscale: String = "",
    val authKeyTailscale: String = ""
) {
    val esViaRelay: Boolean
        get() = relayHost.isNotBlank() && relayPuerto in 1..65535 && serverId.isNotBlank()

    val esViaTailscale: Boolean
        get() = ipTailscale.isNotBlank() && puerto in 1..65535
}

/**
 * Serialización, validación y renderizado de códigos QR de vinculación por Internet,
 * red local o servidor Relay entre Sigilo Servidor y Sigilo Cliente.
 *
 * Formato directo: sigilo://pair?host=<ip_o_dominio>&p=<puerto>&c=<codigo6>&n=<nombre>
 * Formato Relay:   sigilo://pair?relay=<host>&rp=<puerto>&sid=<serverId>&tls=1&c=<codigo6>&n=<nombre>[&rt=<token>]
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

    fun construirUriRelay(
        relayHost: String,
        relayPuerto: Int,
        serverId: String,
        codigo: String,
        nombre: String,
        relayToken: String = "",
        relayUsarTls: Boolean = true,
        hostDirecto: String = "",
        puertoDirecto: Int = 0
    ): String {
        val builder = Uri.Builder()
            .scheme(ESQUEMA)
            .authority(HOST_VINCULACION)
            .appendQueryParameter("relay", relayHost.trim())
            .appendQueryParameter("rp", relayPuerto.toString())
            .appendQueryParameter("sid", serverId.trim())
            .appendQueryParameter("tls", if (relayUsarTls) "1" else "0")
            .appendQueryParameter("c", codigo.trim())
        val tokenLimpio = relayToken.trim()
        if (tokenLimpio.isNotEmpty()) {
            builder.appendQueryParameter("rt", tokenLimpio)
        }
        val hostLimpio = hostDirecto.trim()
        if (esDireccionValida(hostLimpio) && puertoDirecto in 1..65535) {
            builder.appendQueryParameter("host", hostLimpio)
            builder.appendQueryParameter("p", puertoDirecto.toString())
        }
        val nombreLimpio = nombre.trim().take(48)
        if (nombreLimpio.isNotEmpty()) {
            builder.appendQueryParameter("n", nombreLimpio)
        }
        return builder.build().toString()
    }

    fun construirUriTailscale(
        ipTailscale: String,
        puerto: Int,
        codigo: String,
        nombre: String,
        hostDirecto: String = "",
        authKeyEfimera: String = ""
    ): String {
        val builder = Uri.Builder()
            .scheme(ESQUEMA)
            .authority(HOST_VINCULACION)
            .appendQueryParameter("ts", ipTailscale.trim())
            .appendQueryParameter("p", puerto.toString())
            .appendQueryParameter("c", codigo.trim())
        val hostLimpio = hostDirecto.trim()
        if (esDireccionValida(hostLimpio)) {
            builder.appendQueryParameter("host", hostLimpio)
        }
        val akLimpia = authKeyEfimera.trim()
        if (akLimpia.isNotEmpty()) {
            builder.appendQueryParameter("ak", akLimpia)
        }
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

        val codigo = uri.getQueryParameter("c")?.trim().orEmpty()
        if (codigo.length != 6 || !codigo.all { it in '0'..'9' }) return null

        val hostRaw = (uri.getQueryParameter("host") ?: uri.getQueryParameter("ip"))?.trim().orEmpty()
        val puertoRaw = uri.getQueryParameter("p")?.trim()?.toIntOrNull() ?: 0
        val tieneDirecto = esDireccionValida(hostRaw) && puertoRaw in 1..65535

        val tsRaw = uri.getQueryParameter("ts")?.trim().orEmpty()
        val akRaw = uri.getQueryParameter("ak")?.trim().orEmpty()
        val tieneTailscale = esDireccionValida(tsRaw) && puertoRaw in 1..65535

        val relayHostRaw = uri.getQueryParameter("relay")?.trim().orEmpty()
        val relayPuertoRaw = uri.getQueryParameter("rp")?.trim()?.toIntOrNull() ?: 0
        val serverIdRaw = uri.getQueryParameter("sid")?.trim().orEmpty()
        val relayTokenRaw = uri.getQueryParameter("rt")?.trim().orEmpty()
        val relayTlsParam = uri.getQueryParameter("tls")?.trim()
        val relayTls = relayTlsParam != "0" && !"false".equals(relayTlsParam, ignoreCase = true)
        val tieneRelay = esDireccionValida(relayHostRaw) &&
            relayPuertoRaw in 1..65535 &&
            serverIdRaw.isNotEmpty()

        if (!tieneDirecto && !tieneRelay && !tieneTailscale) return null

        val nombre = uri.getQueryParameter("n")?.trim()?.take(48).orEmpty()
            .ifEmpty { "Servidor Sigilo" }

        return DatosQrVinculacion(
            host = if (tieneDirecto) hostRaw else "",
            puerto = if (tieneDirecto || tieneTailscale) puertoRaw else 0,
            codigo = codigo,
            nombre = nombre,
            relayHost = if (tieneRelay) relayHostRaw else "",
            relayPuerto = if (tieneRelay) relayPuertoRaw else 0,
            serverId = if (tieneRelay) serverIdRaw else "",
            relayToken = if (tieneRelay) relayTokenRaw else "",
            relayUsarTls = relayTls,
            ipTailscale = if (tieneTailscale) tsRaw else "",
            authKeyTailscale = if (tieneTailscale) akRaw else ""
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
