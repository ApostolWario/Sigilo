package com.ea.sigilo.red

import com.ea.sigilo.datos.PreferenciasSeguras
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection

data class DispositivoTailscaleApi(
    val id: String,
    val name: String,
    val hostname: String,
    val addresses: List<String>,
    val keyExpiryDisabled: Boolean
)

data class ResultadoApiTailscale(
    val exito: Boolean,
    val mensaje: String,
    val dispositivo: DispositivoTailscaleApi? = null
)

/**
 * Cliente ligero de la API REST v2 de Tailscale (exclusivo de Sigilo Servidor).
 * Permite, cuando el administrador configura un API Access Token (`tskey-api-...`):
 * 1) Aplicar automáticamente «Expiry disabled» (`keyExpiryDisabled = true`) al registrarse un Cliente.
 * 2) Eliminar directamente el nodo Cliente de la tailnet (`DELETE /api/v2/device/{id}`) desde el panel de host.
 */
object ApiTailscaleServidor {

    private const val BASE_URL = "https://api.tailscale.com/api/v2"
    private const val TIMEOUT_CONEXION_MS = 12_000
    private const val TIMEOUT_LECTURA_MS = 15_000

    fun verificarToken(apiKeyRaw: String): Int {
        val dispositivos = listarDispositivos(apiKeyRaw)
        return dispositivos.size
    }

    fun listarDispositivos(apiKeyRaw: String): List<DispositivoTailscaleApi> {
        val token = apiKeyRaw.trim()
        require(token.isNotEmpty()) { "Configura un API Token de Tailscale primero." }

        val (codigo, cuerpo) = ejecutarHttp(
            metodo = "GET",
            urlStr = "$BASE_URL/tailnet/-/devices",
            token = token,
            jsonBody = null
        )
        if (codigo !in 200..299) {
            throw IllegalStateException(traducirErrorHttp(codigo, cuerpo))
        }

        val root = JSONObject(cuerpo.ifBlank { "{}" })
        val arr = root.optJSONArray("devices") ?: return emptyList()
        val lista = mutableListOf<DispositivoTailscaleApi>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").trim()
            if (id.isEmpty()) continue
            val addrs = mutableListOf<String>()
            val arrAddrs = o.optJSONArray("addresses")
            if (arrAddrs != null) {
                for (j in 0 until arrAddrs.length()) {
                    val ip = arrAddrs.optString(j).trim()
                    if (ip.isNotEmpty()) addrs.add(ip)
                }
            }
            lista.add(
                DispositivoTailscaleApi(
                    id = id,
                    name = o.optString("name").trim(),
                    hostname = o.optString("hostname").trim(),
                    addresses = addrs,
                    keyExpiryDisabled = o.optBoolean("keyExpiryDisabled", false)
                )
            )
        }
        return lista
    }

    fun buscarDispositivo(
        apiKeyRaw: String,
        ipTailscale: String,
        hostnameCandidato: String
    ): DispositivoTailscaleApi? {
        val ipLimpia = ipTailscale.trim()
        val hostNorm = PreferenciasSeguras.sanitizarHostnameTailscale(hostnameCandidato)
        val dispositivos = listarDispositivos(apiKeyRaw)

        if (ipLimpia.isNotEmpty() && ProtocoloWan.esIpTailscale(ipLimpia)) {
            dispositivos.firstOrNull { d -> d.addresses.any { it.equals(ipLimpia, ignoreCase = true) } }
                ?.let { return it }
        }
        if (hostNorm.isNotEmpty()) {
            dispositivos.firstOrNull { d ->
                d.hostname.equals(hostNorm, ignoreCase = true) ||
                    d.name.substringBefore('.').equals(hostNorm, ignoreCase = true) ||
                    PreferenciasSeguras.sanitizarHostnameTailscale(d.hostname).equals(hostNorm, ignoreCase = true)
            }?.let { return it }
        }
        return null
    }

    fun desactivarExpiracionClave(
        apiKeyRaw: String,
        ipTailscale: String,
        hostnameCandidato: String
    ): ResultadoApiTailscale {
        val token = apiKeyRaw.trim()
        if (token.isEmpty()) {
            return ResultadoApiTailscale(false, "API Token de Tailscale no configurado.")
        }
        val dispositivo = buscarDispositivo(token, ipTailscale, hostnameCandidato)
            ?: return ResultadoApiTailscale(
                false,
                "Dispositivo no encontrado todavía en la tailnet (${ipTailscale.ifBlank { hostnameCandidato }})."
            )

        if (dispositivo.keyExpiryDisabled) {
            return ResultadoApiTailscale(
                true,
                "Expiry disabled ya estaba activo en «${dispositivo.hostname.ifBlank { dispositivo.name }}».",
                dispositivo
            )
        }

        val idCodificado = URLEncoder.encode(dispositivo.id, "UTF-8")
        val body = JSONObject().put("keyExpiryDisabled", true).toString()
        val (codigo, cuerpo) = ejecutarHttp(
            metodo = "POST",
            urlStr = "$BASE_URL/device/$idCodificado/key",
            token = token,
            jsonBody = body
        )
        if (codigo !in 200..299) {
            return ResultadoApiTailscale(false, traducirErrorHttp(codigo, cuerpo), dispositivo)
        }
        return ResultadoApiTailscale(
            true,
            "Expiry disabled activado en Tailscale para «${dispositivo.hostname.ifBlank { dispositivo.name }}».",
            dispositivo.copy(keyExpiryDisabled = true)
        )
    }

    fun eliminarDispositivoDeTailnet(
        apiKeyRaw: String,
        ipTailscale: String,
        hostnameCandidato: String
    ): ResultadoApiTailscale {
        val token = apiKeyRaw.trim()
        if (token.isEmpty()) {
            return ResultadoApiTailscale(false, "API Token de Tailscale no configurado.")
        }
        val dispositivo = buscarDispositivo(token, ipTailscale, hostnameCandidato)
            ?: return ResultadoApiTailscale(
                false,
                "El dispositivo ya no aparece en la tailnet."
            )

        val idCodificado = URLEncoder.encode(dispositivo.id, "UTF-8")
        val (codigo, cuerpo) = ejecutarHttp(
            metodo = "DELETE",
            urlStr = "$BASE_URL/device/$idCodificado",
            token = token,
            jsonBody = null
        )
        if (codigo !in 200..299) {
            return ResultadoApiTailscale(false, traducirErrorHttp(codigo, cuerpo), dispositivo)
        }
        return ResultadoApiTailscale(
            true,
            "Dispositivo «${dispositivo.hostname.ifBlank { dispositivo.name }}» eliminado de Tailscale.",
            dispositivo
        )
    }

    private fun ejecutarHttp(
        metodo: String,
        urlStr: String,
        token: String,
        jsonBody: String?
    ): Pair<Int, String> {
        val conn = (URL(urlStr).openConnection() as HttpsURLConnection).apply {
            requestMethod = metodo
            connectTimeout = TIMEOUT_CONEXION_MS
            readTimeout = TIMEOUT_LECTURA_MS
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "Sigilo-Servidor")
            if (jsonBody != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        return try {
            if (jsonBody != null) {
                conn.outputStream.use { os ->
                    os.write(jsonBody.toByteArray(Charsets.UTF_8))
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val texto = if (stream != null) {
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            } else {
                ""
            }
            code to texto
        } finally {
            conn.disconnect()
        }
    }

    private fun traducirErrorHttp(codigo: Int, cuerpo: String): String {
        val msgApi = try {
            JSONObject(cuerpo).optString("message", "").trim()
        } catch (_: Exception) {
            ""
        }
        return when (codigo) {
            HttpURLConnection.HTTP_UNAUTHORIZED -> "API Token de Tailscale inválido o caducado (HTTP 401)."
            HttpURLConnection.HTTP_FORBIDDEN -> "El API Token no tiene permisos suficientes en Tailscale (HTTP 403)."
            HttpURLConnection.HTTP_NOT_FOUND -> "Dispositivo no encontrado en Tailscale (HTTP 404)."
            else -> if (msgApi.isNotEmpty()) {
                "Tailscale API ($codigo): $msgApi"
            } else {
                "Error de Tailscale API (HTTP $codigo)."
            }
        }
    }
}
