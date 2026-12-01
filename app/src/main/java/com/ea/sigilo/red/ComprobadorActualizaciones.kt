package com.ea.sigilo.red

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.ea.sigilo.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

data class InfoActualizacion(
    val versionInstalada: String,
    val versionDisponible: String,
    val hayActualizacion: Boolean,
    val tituloRelease: String,
    val notas: String,
    val urlApk: String,
    val urlRelease: String
)

/**
 * Comprueba manualmente si existe una versión más reciente de Sigilo publicada en GitHub
 * (`ApostolWario/Sigilo`), seleccionando el APK correspondiente al rol instalado (cliente/servidor).
 */
object ComprobadorActualizaciones {

    private const val URL_RELEASES_GITHUB =
        "https://api.github.com/repos/ApostolWario/Sigilo/releases?per_page=10"
    private const val URL_RELEASES_WEB =
        "https://github.com/ApostolWario/Sigilo/releases"
    private const val TIMEOUT_CONEXION_MS = 10_000
    private const val TIMEOUT_LECTURA_MS = 12_000

    fun obtenerVersionInstalada(context: Context): String {
        return try {
            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, 0)
            }
            info.versionName?.trim().orEmpty().ifBlank { "0.0.0" }
        } catch (_: Exception) {
            "0.0.0"
        }
    }

    fun comprobarActualizacion(context: Context): InfoActualizacion {
        val versionInstalada = obtenerVersionInstalada(context)
        val cuerpo = descargarJsonReleases()
        val lista = JSONArray(cuerpo)

        var mejorRelease: JSONObject? = null
        var mejorTag = ""

        for (i in 0 until lista.length()) {
            val rel = lista.optJSONObject(i) ?: continue
            if (rel.optBoolean("draft", false)) continue
            val tag = rel.optString("tag_name").trim()
            if (tag.isEmpty()) continue

            if (mejorRelease == null || compararVersiones(tag, mejorTag) > 0) {
                mejorRelease = rel
                mejorTag = tag
            }
        }

        if (mejorRelease == null) {
            return InfoActualizacion(
                versionInstalada = normalizarEtiqueta(versionInstalada),
                versionDisponible = normalizarEtiqueta(versionInstalada),
                hayActualizacion = false,
                tituloRelease = "Sigilo",
                notas = "",
                urlApk = "",
                urlRelease = URL_RELEASES_WEB
            )
        }

        val urlRelease = mejorRelease.optString("html_url").trim().ifEmpty { URL_RELEASES_WEB }
        val urlApk = extraerUrlApk(mejorRelease)
        val titulo = mejorRelease.optString("name").trim().ifEmpty { "Sigilo $mejorTag" }
        val notas = mejorRelease.optString("body").trim()
        val hayNueva = compararVersiones(mejorTag, versionInstalada) > 0

        return InfoActualizacion(
            versionInstalada = normalizarEtiqueta(versionInstalada),
            versionDisponible = normalizarEtiqueta(mejorTag),
            hayActualizacion = hayNueva,
            tituloRelease = titulo,
            notas = notas,
            urlApk = urlApk,
            urlRelease = urlRelease
        )
    }

    private fun descargarJsonReleases(): String {
        var conexion: HttpURLConnection? = null
        return try {
            val url = URL(URL_RELEASES_GITHUB)
            conexion = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_CONEXION_MS
                readTimeout = TIMEOUT_LECTURA_MS
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "Sigilo-Android")
            }

            val codigo = conexion.responseCode
            when {
                codigo == HttpURLConnection.HTTP_OK -> {
                    BufferedReader(InputStreamReader(conexion.inputStream, Charsets.UTF_8)).use { it.readText() }
                }
                codigo == HttpURLConnection.HTTP_FORBIDDEN || codigo == 429 -> {
                    throw IllegalStateException(
                        "GitHub ha limitado temporalmente las consultas desde esta red. Inténtalo más tarde."
                    )
                }
                codigo == HttpURLConnection.HTTP_NOT_FOUND -> {
                    throw IllegalStateException("Aún no hay publicaciones de Sigilo en GitHub.")
                }
                else -> {
                    throw IllegalStateException("Error al consultar actualizaciones en GitHub (HTTP $codigo).")
                }
            }
        } catch (e: UnknownHostException) {
            throw IllegalStateException("Sin conexión a Internet para comprobar actualizaciones.", e)
        } catch (e: SocketTimeoutException) {
            throw IllegalStateException("Tiempo de espera agotado al conectar con GitHub.", e)
        } catch (e: IllegalStateException) {
            throw e
        } catch (e: IOException) {
            throw IllegalStateException("No se pudo conectar con GitHub: ${e.message ?: "error de red"}", e)
        } finally {
            conexion?.disconnect()
        }
    }

    private fun extraerUrlApk(release: JSONObject): String {
        val assets = release.optJSONArray("assets") ?: return ""
        val palabraRol = if (BuildConfig.ES_SERVIDOR) "servidor" else "cliente"
        var respaldo = ""
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val nombre = asset.optString("name").lowercase()
            val url = asset.optString("browser_download_url").trim()
            if (url.isNotBlank() && (nombre.endsWith(".apk") || url.lowercase().endsWith(".apk"))) {
                if (nombre.contains(palabraRol)) return url
                if (respaldo.isEmpty()) respaldo = url
            }
        }
        return respaldo
    }

    private fun normalizarEtiqueta(version: String): String {
        val limpia = version.trim().removePrefix("v").removePrefix("V")
        return if (limpia.isEmpty()) "v0.0.0" else "v$limpia"
    }

    internal fun compararVersiones(a: String, b: String): Int {
        val limpiaA = a.trim().removePrefix("v").removePrefix("V")
        val limpiaB = b.trim().removePrefix("v").removePrefix("V")

        val baseA = limpiaA.substringBefore('-').substringBefore('+')
        val baseB = limpiaB.substringBefore('-').substringBefore('+')
        val preA = limpiaA.substringAfter('-', "").substringBefore('+').lowercase()
        val preB = limpiaB.substringAfter('-', "").substringBefore('+').lowercase()

        val numsA = baseA.split('.').map { it.toIntOrNull() ?: 0 }
        val numsB = baseB.split('.').map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(numsA.size, numsB.size)

        for (i in 0 until maxLen) {
            val va = numsA.getOrElse(i) { 0 }
            val vb = numsB.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }

        if (preA.isEmpty() && preB.isEmpty()) return 0
        if (preA.isEmpty()) return 1
        if (preB.isEmpty()) return -1

        val partesA = preA.split('.', '-')
        val partesB = preB.split('.', '-')
        val maxPre = maxOf(partesA.size, partesB.size)
        for (i in 0 until maxPre) {
            val pa = partesA.getOrNull(i) ?: return -1
            val pb = partesB.getOrNull(i) ?: return 1
            val na = pa.toIntOrNull()
            val nb = pb.toIntOrNull()
            val cmp = if (na != null && nb != null) na.compareTo(nb) else pa.compareTo(pb)
            if (cmp != 0) return cmp
        }
        return 0
    }
}
