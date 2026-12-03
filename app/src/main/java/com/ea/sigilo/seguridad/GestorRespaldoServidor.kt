package com.ea.sigilo.seguridad

import android.content.Context
import com.ea.sigilo.BuildConfig
import com.ea.sigilo.datos.BaseDatosSync
import com.ea.sigilo.datos.DispositivoConfianza
import com.ea.sigilo.datos.ModoConexion
import com.ea.sigilo.datos.PreferenciasSeguras
import com.ea.sigilo.datos.RolRemoto
import com.ea.sigilo.red.ApiTailscaleServidor
import com.ea.sigilo.red.CriptoWan
import com.ea.sigilo.red.PuenteTailscaleSigilo
import com.ea.sigilo.red.ServidorSigilo
import com.ea.sigilo.sincronizacion.MotorSincronizacion
import com.ea.sigilo.widget.WidgetServidorHosts
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import javax.crypto.AEADBadTagException
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

data class ResumenRespaldoServidor(
    val clientesRestaurados: Int,
    val tieneOAuth: Boolean,
    val tieneEstadoTailscale: Boolean,
    val nombreServidor: String
)

/**
 * Exporta y restaura la configuración completa de Sigilo Servidor (identidad, OAuth Client,
 * estado local de tsnet/Tailscale y Clientes vinculados) en un paquete `.sigilobak`
 * cifrado con PBKDF2-SHA256 (120.000 iteraciones) + AES-256-GCM.
 */
object GestorRespaldoServidor {

    private const val FORMATO = "SIGILO_SERVER_BACKUP"
    private const val VERSION_FORMATO = 1
    private const val ITERACIONES_KDF = 120_000
    private const val MAX_BYTES_ARCHIVO_TSNET = 2 * 1024 * 1024 // 2 MB por archivo

    fun exportarBytesCifrados(context: Context, contrasena: String): Pair<ByteArray, ResumenRespaldoServidor> {
        require(BuildConfig.ES_SERVIDOR) { "El respaldo completo solo está disponible en Sigilo Servidor." }
        require(contrasena.length >= 6) { "La contraseña debe tener al menos 6 caracteres." }

        val appCtx = context.applicationContext
        val prefs = PreferenciasSeguras(appCtx)
        val db = BaseDatosSync.obtener(appCtx)
        val clientes = db.listarDispositivosConfianza()

        val objServidor = JSONObject().apply {
            put("idDispositivoLocal", prefs.idDispositivoLocal)
            put("nombreDispositivoLocal", prefs.nombreDispositivoLocal)
            put("puertoServidorWan", prefs.puertoServidorWan)
            put("modoConexion", prefs.modoConexion.codigo)
            put("servidorActivo", prefs.servidorActivo)
            put("tailscaleHabilitado", prefs.tailscaleHabilitado)
            put("tailscaleHostname", prefs.tailscaleHostname)
            put("ipTailscaleServidor", PuenteTailscaleSigilo.estadoActual.ipTailscale.ifBlank { prefs.ipTailscaleServidor })
            put("tailscaleAuthKey", prefs.tailscaleAuthKey)
            put("tailscaleApiKey", prefs.tailscaleApiKey)
            put("tailscaleOAuthClientId", prefs.tailscaleOAuthClientId)
            put("tailscaleOAuthClientSecret", prefs.tailscaleOAuthClientSecret)
            put("tailscaleOAuthTag", prefs.tailscaleOAuthTag)
        }

        val objTsnet = JSONObject()
        val dirTsnet = File(appCtx.filesDir, "tsnet")
        if (dirTsnet.exists() && dirTsnet.isDirectory) {
            dirTsnet.listFiles()?.forEach { f ->
                if (f.isFile && f.length() in 1L..MAX_BYTES_ARCHIVO_TSNET.toLong() && !f.name.endsWith(".lock")) {
                    try {
                        objTsnet.put(f.name, CriptoWan.codificarBase64(f.readBytes()))
                    } catch (_: Exception) {
                    }
                }
            }
        }

        val arrClientes = JSONArray()
        for (c in clientes) {
            arrClientes.put(
                JSONObject().apply {
                    put("idDispositivo", c.idDispositivo)
                    put("nombre", c.nombre)
                    put("ultimaIp", c.ultimaIp)
                    put("ipLocal", c.ipLocal)
                    put("puerto", c.puerto)
                    put("claveCompartidaBase64", c.claveCompartidaBase64)
                    put("rolRemoto", c.rolRemoto.codigo)
                    put("activo", c.activo)
                    put("fechaVinculacion", c.fechaVinculacion)
                    put("ultimaConexion", c.ultimaConexion)
                    put("ipTailscale", c.ipTailscale)
                }
            )
        }

        val cargaInterna = JSONObject().apply {
            put("creadoEn", System.currentTimeMillis())
            put("servidor", objServidor)
            put("tsnetState", objTsnet)
            put("clientes", arrClientes)
        }.toString().toByteArray(Charsets.UTF_8)

        val sal = CriptoWan.generarBytesAleatorios(16)
        val clave = derivarClave(contrasena, sal, ITERACIONES_KDF)
        val cifrado = try {
            CriptoWan.cifrarBloqueGcm(clave, cargaInterna)
        } finally {
            clave.fill(0)
        }

        val sobre = JSONObject().apply {
            put("formato", FORMATO)
            put("version", VERSION_FORMATO)
            put("kdf", "PBKDF2WithHmacSHA256")
            put("iteraciones", ITERACIONES_KDF)
            put("sal", CriptoWan.codificarBase64(sal))
            put("datos", CriptoWan.codificarBase64(cifrado))
        }.toString(2).toByteArray(Charsets.UTF_8)

        val resumen = ResumenRespaldoServidor(
            clientesRestaurados = clientes.size,
            tieneOAuth = prefs.tieneOAuthTailscaleConfigurado(),
            tieneEstadoTailscale = objTsnet.length() > 0,
            nombreServidor = prefs.nombreDispositivoLocal
        )
        return sobre to resumen
    }

    fun restaurarDesdeBytes(
        context: Context,
        contenidoArchivo: ByteArray,
        contrasena: String
    ): ResumenRespaldoServidor {
        require(BuildConfig.ES_SERVIDOR) { "La restauración solo está disponible en Sigilo Servidor." }
        require(contrasena.isNotEmpty()) { "Introduce la contraseña del respaldo." }

        val textoSobre = String(contenidoArchivo, Charsets.UTF_8).trim()
        val sobre = try {
            JSONObject(textoSobre)
        } catch (_: Exception) {
            throw IllegalArgumentException("El archivo seleccionado no es un respaldo válido de Sigilo.")
        }
        if (sobre.optString("formato") != FORMATO) {
            throw IllegalArgumentException("El archivo no corresponde a un respaldo de Sigilo Servidor.")
        }
        val iteraciones = sobre.optInt("iteraciones", ITERACIONES_KDF).coerceIn(20_000, 500_000)
        val salB64 = sobre.optString("sal").trim()
        val datosB64 = sobre.optString("datos").trim()
        if (salB64.isEmpty() || datosB64.isEmpty()) {
            throw IllegalArgumentException("El archivo de respaldo está incompleto o dañado.")
        }

        val sal = CriptoWan.decodificarBase64(salB64)
        val paqueteCifrado = CriptoWan.decodificarBase64(datosB64)
        val clave = derivarClave(contrasena, sal, iteraciones)
        val plano = try {
            CriptoWan.descifrarBloqueGcm(clave, paqueteCifrado)
        } catch (_: AEADBadTagException) {
            throw IllegalArgumentException("Contraseña incorrecta o archivo de respaldo dañado.")
        } catch (_: Exception) {
            throw IllegalArgumentException("No se pudo descifrar el respaldo. Revisa la contraseña.")
        } finally {
            clave.fill(0)
        }

        val raiz = JSONObject(String(plano, Charsets.UTF_8))
        val objSrv = raiz.optJSONObject("servidor")
            ?: throw IllegalArgumentException("Respaldo sin sección de configuración del Servidor.")

        val appCtx = context.applicationContext
        val prefs = PreferenciasSeguras(appCtx)
        val db = BaseDatosSync.obtener(appCtx)

        // Detener el motor tsnet antes de reemplazar los archivos de estado en filesDir/tsnet.
        PuenteTailscaleSigilo.detener(appCtx)
        ApiTailscaleServidor.limpiarCacheOAuth()

        prefs.restaurarIdDispositivoLocal(objSrv.optString("idDispositivoLocal"))
        objSrv.optString("nombreDispositivoLocal").takeIf { it.isNotBlank() }?.let {
            prefs.nombreDispositivoLocal = it
        }
        val puerto = objSrv.optInt("puertoServidorWan", PreferenciasSeguras.PUERTO_DEFECTO_WAN)
        if (puerto in 1024..65535) {
            prefs.puertoServidorWan = puerto
        }
        prefs.modoConexion = ModoConexion.desdeCodigo(objSrv.optString("modoConexion"))
        prefs.servidorActivo = objSrv.optBoolean("servidorActivo", true)
        prefs.tailscaleHabilitado = objSrv.optBoolean("tailscaleHabilitado", false)
        objSrv.optString("tailscaleHostname").takeIf { it.isNotBlank() }?.let {
            prefs.tailscaleHostname = it
        }
        prefs.ipTailscaleServidor = objSrv.optString("ipTailscaleServidor", "")
        prefs.tailscaleAuthKey = objSrv.optString("tailscaleAuthKey", "")
        prefs.tailscaleApiKey = objSrv.optString("tailscaleApiKey", "")
        prefs.tailscaleOAuthClientId = objSrv.optString("tailscaleOAuthClientId", "")
        prefs.tailscaleOAuthClientSecret = objSrv.optString("tailscaleOAuthClientSecret", "")
        prefs.tailscaleOAuthTag = PreferenciasSeguras.normalizarTagTailscale(
            objSrv.optString("tailscaleOAuthTag", "tag:sigilo")
        )

        // Restaurar archivos de estado de tsnet (tailscaled.state, etc.) con protección contra path traversal.
        var archivosTsnetRestaurados = 0
        val objTsnet = raiz.optJSONObject("tsnetState")
        if (objTsnet != null && objTsnet.length() > 0) {
            val dirTsnet = File(appCtx.filesDir, "tsnet")
            dirTsnet.deleteRecursively()
            dirTsnet.mkdirs()
            val nombres = objTsnet.keys()
            while (nombres.hasNext()) {
                val nombre = nombres.next()
                if (nombre.isBlank() || nombre.contains('/') || nombre.contains('\\') || nombre.contains("..")) {
                    continue
                }
                val b64 = objTsnet.optString(nombre, "")
                if (b64.isNotEmpty()) {
                    try {
                        val bytes = CriptoWan.decodificarBase64(b64)
                        File(dirTsnet, nombre).writeBytes(bytes)
                        archivosTsnetRestaurados++
                    } catch (_: Exception) {
                    }
                }
            }
        }

        // Restaurar todos los Clientes vinculados (re-cifrando cada clave compartida con el nuevo Keystore).
        var clientesRestaurados = 0
        val arrClientes = raiz.optJSONArray("clientes")
        if (arrClientes != null) {
            for (i in 0 until arrClientes.length()) {
                val c = arrClientes.optJSONObject(i) ?: continue
                val idRemoto = c.optString("idDispositivo").trim()
                val claveB64 = c.optString("claveCompartidaBase64").trim()
                if (idRemoto.isEmpty() || claveB64.isEmpty()) continue
                db.guardarDispositivoConfianza(
                    DispositivoConfianza(
                        idDispositivo = idRemoto,
                        nombre = c.optString("nombre", "Cliente Sigilo").ifBlank { "Cliente Sigilo" },
                        ultimaIp = c.optString("ultimaIp", ""),
                        ipLocal = c.optString("ipLocal", ""),
                        puerto = c.optInt("puerto", 0),
                        claveCompartidaBase64 = claveB64,
                        rolRemoto = RolRemoto.desdeCodigo(c.optString("rolRemoto")),
                        activo = c.optBoolean("activo", true),
                        fechaVinculacion = c.optLong("fechaVinculacion", System.currentTimeMillis()),
                        ultimaConexion = c.optLong("ultimaConexion", 0L),
                        ipTailscale = c.optString("ipTailscale", "")
                    )
                )
                clientesRestaurados++
            }
        }

        db.registrarEvento(
            "SEGURIDAD",
            "Respaldo cifrado del Servidor restaurado ($clientesRestaurados cliente(s), OAuth=${prefs.tieneOAuthTailscaleConfigurado()}, estado Tailscale=${archivosTsnetRestaurados > 0})."
        )

        // Reactivar Servidor TCP y nodo Tailscale integrado automáticamente.
        if (prefs.servidorActivo) {
            ServidorSigilo.iniciar(appCtx)
        }
        if (prefs.tailscaleHabilitado || prefs.tieneOAuthTailscaleConfigurado() || archivosTsnetRestaurados > 0) {
            try {
                PuenteTailscaleSigilo.iniciar(
                    context = appCtx,
                    authKeyOpcional = "",
                    forzarReinicio = false
                )
                if (ServidorSigilo.estaActivo() && ServidorSigilo.puertoActivo > 0) {
                    PuenteTailscaleSigilo.configurarEscuchaServidor(appCtx, ServidorSigilo.puertoActivo)
                }
            } catch (_: Exception) {
            }
        }

        WidgetServidorHosts.actualizarTodos(appCtx)
        MotorSincronizacion.notificarCambiosUi(appCtx)

        return ResumenRespaldoServidor(
            clientesRestaurados = clientesRestaurados,
            tieneOAuth = prefs.tieneOAuthTailscaleConfigurado(),
            tieneEstadoTailscale = archivosTsnetRestaurados > 0,
            nombreServidor = prefs.nombreDispositivoLocal
        )
    }

    private fun derivarClave(contrasena: String, sal: ByteArray, iteraciones: Int): ByteArray {
        val spec = PBEKeySpec(contrasena.toCharArray(), sal, iteraciones, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
