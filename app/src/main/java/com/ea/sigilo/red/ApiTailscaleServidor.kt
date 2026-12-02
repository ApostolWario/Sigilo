package com.ea.sigilo.red

import com.ea.sigilo.datos.PreferenciasSeguras
import org.json.JSONArray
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
 * Cliente ligero de la API REST v2 de Tailscale con soporte de OAuth Client (sin caducidad de 90 días)
 * y API Token personal:
 * 1) En Sigilo Servidor: usa OAuth Client (`client_id` + `client_secret`) para obtener tokens Bearer
 *    temporales de forma indefinida, generar Auth Keys efímeras de un solo uso al crear un QR
 *    (`POST /api/v2/tailnet/-/keys`) y eliminar hosts de la tailnet (`DELETE /api/v2/device/{id}`).
 * 2) En Sigilo Cliente: permite autenticarse con API Token (`tskey-api-...`) generando al vuelo
 *    una Auth Key efímera de un solo uso.
 */
object ApiTailscaleServidor {

    private const val BASE_URL = "https://api.tailscale.com/api/v2"
    private const val TIMEOUT_CONEXION_MS = 12_000
    private const val TIMEOUT_LECTURA_MS = 15_000
    private const val MARGEN_EXPIRACION_MS = 60_000L

    private val lockOAuth = Any()
    private var cacheFirmaCredenciales: String = ""
    private var cacheAccessToken: String = ""
    private var cacheExpiraEnMs: Long = 0L

    fun tieneCredencialesAdmin(prefs: PreferenciasSeguras): Boolean {
        return prefs.tieneOAuthTailscaleConfigurado() || prefs.tailscaleApiKey.isNotBlank()
    }

    fun limpiarCacheOAuth() {
        synchronized(lockOAuth) {
            cacheFirmaCredenciales = ""
            cacheAccessToken = ""
            cacheExpiraEnMs = 0L
        }
    }

    /**
     * Intercambia `client_id` + `client_secret` de un OAuth Client de Tailscale (que no caduca nunca)
     * por un token Bearer de corta duración (`POST /api/v2/oauth/token`), con caché segura en memoria.
     */
    fun obtenerTokenOAuth(
        clientIdRaw: String,
        clientSecretRaw: String,
        forzarRenovacion: Boolean = false
    ): String {
        val clientId = clientIdRaw.trim()
        val clientSecret = clientSecretRaw.trim()
        require(clientId.isNotEmpty() && clientSecret.isNotEmpty()) {
            "Introduce el Client ID y Client Secret del OAuth Client de Tailscale."
        }
        val firma = "$clientId|${clientSecret.hashCode()}|${clientSecret.length}"
        val ahora = System.currentTimeMillis()
        synchronized(lockOAuth) {
            if (!forzarRenovacion &&
                cacheFirmaCredenciales == firma &&
                cacheAccessToken.isNotBlank() &&
                ahora < cacheExpiraEnMs
            ) {
                return cacheAccessToken
            }
        }

        val form = "client_id=" + URLEncoder.encode(clientId, "UTF-8") +
            "&client_secret=" + URLEncoder.encode(clientSecret, "UTF-8") +
            "&grant_type=client_credentials"

        val (codigo, cuerpo) = ejecutarHttpForm(
            urlStr = "$BASE_URL/oauth/token",
            formBody = form
        )
        if (codigo !in 200..299) {
            throw IllegalStateException(traducirErrorHttp(codigo, cuerpo))
        }
        val json = JSONObject(cuerpo.ifBlank { "{}" })
        val accessToken = json.optString("access_token").trim()
        val expiresInSeg = json.optLong("expires_in", 3600L).coerceAtLeast(120L)
        if (accessToken.isEmpty()) {
            throw IllegalStateException("Tailscale OAuth no devolvió un token de acceso válido.")
        }

        synchronized(lockOAuth) {
            cacheFirmaCredenciales = firma
            cacheAccessToken = accessToken
            cacheExpiraEnMs = System.currentTimeMillis() + (expiresInSeg * 1000L) - MARGEN_EXPIRACION_MS
        }
        return accessToken
    }

    /**
     * Resuelve un Bearer token operativo desde las preferencias del Servidor:
     * prioriza OAuth Client (sin caducidad) y usa `tailscaleApiKey` como respaldo si existiera.
     */
    fun resolverBearerTokenDesdePrefs(
        prefs: PreferenciasSeguras,
        forzarRenovacionOAuth: Boolean = false
    ): String {
        if (prefs.tieneOAuthTailscaleConfigurado()) {
            return obtenerTokenOAuth(
                clientIdRaw = prefs.tailscaleOAuthClientId,
                clientSecretRaw = prefs.tailscaleOAuthClientSecret,
                forzarRenovacion = forzarRenovacionOAuth
            )
        }
        val apiKey = prefs.tailscaleApiKey
        if (apiKey.isNotBlank()) return apiKey
        throw IllegalStateException("Configura las credenciales OAuth de Tailscale en el Servidor.")
    }

    fun verificarOAuth(clientIdRaw: String, clientSecretRaw: String): Int {
        val bearer = obtenerTokenOAuth(clientIdRaw, clientSecretRaw, forzarRenovacion = true)
        return listarDispositivos(bearer).size
    }

    fun verificarToken(apiKeyRaw: String): Int {
        return listarDispositivos(apiKeyRaw).size
    }

    fun listarDispositivos(bearerTokenRaw: String): List<DispositivoTailscaleApi> {
        val token = bearerTokenRaw.trim()
        require(token.isNotEmpty()) { "Credenciales de API Tailscale no configuradas." }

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
        bearerTokenRaw: String,
        ipTailscale: String,
        hostnameCandidato: String
    ): DispositivoTailscaleApi? {
        val ipLimpia = ipTailscale.trim()
        val hostNorm = PreferenciasSeguras.sanitizarHostnameTailscale(hostnameCandidato)
        val dispositivos = listarDispositivos(bearerTokenRaw)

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

    /**
     * Genera una Auth Key efímera de un solo uso (`tskey-auth-...`, válida 10 minutos) mediante
     * el OAuth Client del Servidor (sin caducidad de 90 días). Tailscale exige al menos una
     * etiqueta ACL (`tag:...`) asignada al OAuth Client.
     */
    fun generarAuthKeyDesdeOAuth(
        prefs: PreferenciasSeguras,
        descripcion: String = "Sigilo Cliente"
    ): String {
        val bearer = obtenerTokenOAuth(
            clientIdRaw = prefs.tailscaleOAuthClientId,
            clientSecretRaw = prefs.tailscaleOAuthClientSecret
        )
        val tag = prefs.tailscaleOAuthTag
        return solicitarAuthKeyEfimera(
            bearerToken = bearer,
            descripcion = descripcion,
            tags = listOf(tag)
        )
    }

    /**
     * Genera una Auth Key efímera de un solo uso (`tskey-auth-...`) a partir de un API Access Token
     * (`tskey-api-...`) para autenticar Sigilo Cliente sin abrir navegador.
     */
    fun generarAuthKeyDesdeApiToken(
        apiTokenRaw: String,
        hostname: String
    ): String {
        val token = apiTokenRaw.trim()
        require(token.isNotEmpty()) { "Introduce un API Token de Tailscale válido." }
        return solicitarAuthKeyEfimera(
            bearerToken = token,
            descripcion = "Sigilo ${hostname.take(32)}",
            tags = emptyList()
        )
    }

    private fun sanitizarDescripcionClave(raw: String): String {
        val sb = StringBuilder()
        for (c in raw) {
            if ((c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == ' ' || c == '-') {
                sb.append(c)
            } else {
                sb.append(' ')
            }
        }
        return sb.toString()
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(48)
            .ifEmpty { "Sigilo" }
    }

    private fun solicitarAuthKeyEfimera(
        bearerToken: String,
        descripcion: String,
        tags: List<String>
    ): String {
        val createObj = JSONObject()
            .put("reusable", false)
            .put("ephemeral", false)
            .put("preauthorized", true)
        if (tags.isNotEmpty()) {
            val arrTags = JSONArray()
            for (t in tags) {
                arrTags.put(PreferenciasSeguras.normalizarTagTailscale(t))
            }
            createObj.put("tags", arrTags)
        }
        val devicesObj = JSONObject().put("create", createObj)
        val capabilitiesObj = JSONObject().put("devices", devicesObj)
        val body = JSONObject()
            .put("capabilities", capabilitiesObj)
            .put("expirySeconds", 600)
            .put("description", sanitizarDescripcionClave(descripcion))
            .toString()

        val (codigo, cuerpo) = ejecutarHttp(
            metodo = "POST",
            urlStr = "$BASE_URL/tailnet/-/keys",
            token = bearerToken,
            jsonBody = body
        )
        if (codigo !in 200..299) {
            throw IllegalStateException(traducirErrorHttp(codigo, cuerpo))
        }
        val key = JSONObject(cuerpo.ifBlank { "{}" }).optString("key").trim()
        if (key.isEmpty()) {
            throw IllegalStateException("La API de Tailscale no devolvió una Auth Key válida.")
        }
        return key
    }

    fun eliminarDispositivoDeTailnet(
        prefs: PreferenciasSeguras,
        ipTailscale: String,
        hostnameCandidato: String
    ): ResultadoApiTailscale {
        if (!tieneCredencialesAdmin(prefs)) {
            return ResultadoApiTailscale(false, "Credenciales OAuth de Tailscale no configuradas.")
        }
        val token = resolverBearerTokenDesdePrefs(prefs)
        return eliminarDispositivoConBearer(token, ipTailscale, hostnameCandidato)
    }

    fun eliminarDispositivoConBearer(
        bearerTokenRaw: String,
        ipTailscale: String,
        hostnameCandidato: String
    ): ResultadoApiTailscale {
        val token = bearerTokenRaw.trim()
        if (token.isEmpty()) {
            return ResultadoApiTailscale(false, "Credenciales de Tailscale no configuradas.")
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
            leerRespuestaHttp(conn)
        } finally {
            conn.disconnect()
        }
    }

    private fun ejecutarHttpForm(
        urlStr: String,
        formBody: String
    ): Pair<Int, String> {
        val conn = (URL(urlStr).openConnection() as HttpsURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = TIMEOUT_CONEXION_MS
            readTimeout = TIMEOUT_LECTURA_MS
            doOutput = true
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "Sigilo-Servidor")
        }
        return try {
            conn.outputStream.use { os ->
                os.write(formBody.toByteArray(Charsets.UTF_8))
            }
            leerRespuestaHttp(conn)
        } finally {
            conn.disconnect()
        }
    }

    private fun leerRespuestaHttp(conn: HttpsURLConnection): Pair<Int, String> {
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val texto = if (stream != null) {
            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
        } else {
            ""
        }
        return code to texto
    }

    private fun traducirErrorHttp(codigo: Int, cuerpo: String): String {
        val msgApi = try {
            val j = JSONObject(cuerpo)
            j.optString("message", "").trim().ifBlank {
                j.optString("error_description", "").trim().ifBlank { j.optString("error", "").trim() }
            }
        } catch (_: Exception) {
            ""
        }
        return when (codigo) {
            HttpURLConnection.HTTP_UNAUTHORIZED -> "Credenciales de Tailscale inválidas o revocadas (HTTP 401)."
            HttpURLConnection.HTTP_FORBIDDEN -> if (msgApi.isNotEmpty()) {
                "Permisos insuficientes en Tailscale OAuth (HTTP 403): $msgApi"
            } else {
                "Permisos insuficientes en Tailscale OAuth (HTTP 403). Verifica scopes devices:core y auth_keys + tag ACL."
            }
            HttpURLConnection.HTTP_NOT_FOUND -> "Recurso no encontrado en Tailscale (HTTP 404)."
            else -> if (msgApi.isNotEmpty()) {
                "Tailscale API ($codigo): $msgApi"
            } else {
                "Error de Tailscale API (HTTP $codigo)."
            }
        }
    }
}
