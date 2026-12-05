package com.ea.sigilo.datos

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.ea.sigilo.BuildConfig
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec

/**
 * Almacena la configuración de Sigilo, identidad del dispositivo,
 * dirección pública y puerto TCP del Servidor, cifrado con Android Keystore (AES-GCM)
 * para claves compartidas y hash salado (PBKDF2WithHmacSHA256) para el PIN de acceso.
 */
class PreferenciasSeguras(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(NOMBRE_PREFS, Context.MODE_PRIVATE)

    // --- Identidad y red directa por Internet ---

    val idDispositivoLocal: String
        get() {
            val existente = prefs.getString(CLAVE_ID_DISPOSITIVO, null)
            if (!existente.isNullOrBlank()) return existente
            val nuevo = UUID.randomUUID().toString().replace("-", "").take(16)
            prefs.edit().putString(CLAVE_ID_DISPOSITIVO, nuevo).apply()
            return nuevo
        }

    fun restaurarIdDispositivoLocal(id: String) {
        val limpio = id.trim()
        if (limpio.isNotEmpty()) {
            prefs.edit().putString(CLAVE_ID_DISPOSITIVO, limpio).apply()
        }
    }

    var nombreDispositivoLocal: String
        get() {
            val guardado = prefs.getString(CLAVE_NOMBRE_DISPOSITIVO, null)
            if (!guardado.isNullOrBlank()) return guardado
            val modelo = Build.MODEL?.trim().orEmpty().ifEmpty { "Dispositivo Android" }
            return if (esApkServidor) "$modelo (Servidor)" else modelo
        }
        set(value) = prefs.edit()
            .putString(CLAVE_NOMBRE_DISPOSITIVO, value.trim().ifEmpty { Build.MODEL ?: "Sigilo" })
            .apply()

    /**
     * Puerto TCP de escucha definido por el Servidor para conexiones directas por Internet.
     */
    var puertoServidorWan: Int
        get() = prefs.getInt(CLAVE_PUERTO_WAN, PUERTO_DEFECTO_WAN)
        set(value) = prefs.edit().putInt(CLAVE_PUERTO_WAN, value.coerceIn(1024, 65535)).apply()

    /**
     * IP pública o dominio DDNS anunciado por el Servidor para generar el QR y las instrucciones de conexión.
     */
    var hostPublicoServidor: String
        get() = prefs.getString(CLAVE_HOST_PUBLICO_SERVIDOR, "")?.trim() ?: ""
        set(value) = prefs.edit().putString(CLAVE_HOST_PUBLICO_SERVIDOR, value.trim()).apply()

    /**
     * Última IP pública detectada automáticamente en el Servidor.
     */
    var ipPublicaDetectada: String
        get() = prefs.getString(CLAVE_IP_PUBLICA_DETECTADA, "")?.trim() ?: ""
        set(value) = prefs.edit().putString(CLAVE_IP_PUBLICA_DETECTADA, value.trim()).apply()

    var servidorActivo: Boolean
        get() = prefs.getBoolean(CLAVE_SERVIDOR_ACTIVO, true)
        set(value) = prefs.edit().putBoolean(CLAVE_SERVIDOR_ACTIVO, value).apply()

    var tunelClienteActivo: Boolean
        get() = prefs.getBoolean(CLAVE_TUNEL_CLIENTE_ACTIVO, true)
        set(value) = prefs.edit().putBoolean(CLAVE_TUNEL_CLIENTE_ACTIVO, value).apply()

    /**
     * Visibilidad de la sección «Directorios locales» en la pestaña Carpetas del Cliente.
     * La decide el Servidor vinculado (orden remota SET_UI_CONFIG); por defecto está oculta.
     */
    var mostrarDirectoriosCliente: Boolean
        get() = prefs.getBoolean(CLAVE_MOSTRAR_DIRECTORIOS_CLIENTE, false)
        set(value) = prefs.edit().putBoolean(CLAVE_MOSTRAR_DIRECTORIOS_CLIENTE, value).apply()

    var modoConexion: ModoConexion
        get() = ModoConexion.desdeCodigo(prefs.getString(CLAVE_MODO_CONEXION, null))
        set(value) = prefs.edit().putString(CLAVE_MODO_CONEXION, value.codigo).apply()

    // --- Configuración de servidor Relay puente ---

    var relayHost: String
        get() = prefs.getString(CLAVE_RELAY_HOST, "")?.trim() ?: ""
        set(value) = prefs.edit().putString(CLAVE_RELAY_HOST, value.trim()).apply()

    var relayPuerto: Int
        get() = prefs.getInt(CLAVE_RELAY_PUERTO, PUERTO_DEFECTO_RELAY)
        set(value) = prefs.edit().putInt(CLAVE_RELAY_PUERTO, value.coerceIn(1, 65535)).apply()

    var relayToken: String
        get() = descifrarSecreto(prefs.getString(CLAVE_RELAY_TOKEN, null))?.trim() ?: ""
        set(value) {
            val limpio = value.trim()
            if (limpio.isEmpty()) {
                prefs.edit().remove(CLAVE_RELAY_TOKEN).apply()
            } else {
                prefs.edit().putString(CLAVE_RELAY_TOKEN, cifrarSecreto(limpio)).apply()
            }
        }

    var relayUsarTls: Boolean
        get() = prefs.getBoolean(CLAVE_RELAY_TLS, true)
        set(value) = prefs.edit().putBoolean(CLAVE_RELAY_TLS, value).apply()

    // --- Configuración de Tailscale (tsnet embebido en Cliente, app oficial en Servidor) ---

    var tailscaleHabilitado: Boolean
        get() = prefs.getBoolean(CLAVE_TAILSCALE_HABILITADO, false)
        set(value) = prefs.edit().putBoolean(CLAVE_TAILSCALE_HABILITADO, value).apply()

    var tailscaleHostname: String
        get() {
            val guardado = prefs.getString(CLAVE_TAILSCALE_HOSTNAME, "")?.trim().orEmpty()
            return if (guardado.isEmpty() || guardado.equals("sigilo-cliente", ignoreCase = true)) {
                hostnameTailscalePorDefecto()
            } else {
                sanitizarHostnameTailscale(guardado)
            }
        }
        set(value) {
            val limpio = value.trim()
            if (limpio.isEmpty()) {
                prefs.edit().remove(CLAVE_TAILSCALE_HOSTNAME).apply()
            } else {
                prefs.edit().putString(CLAVE_TAILSCALE_HOSTNAME, sanitizarHostnameTailscale(limpio)).apply()
            }
        }

    fun hostnameTailscalePorDefecto(): String {
        val base = nombreDispositivoLocal.ifBlank { Build.MODEL?.trim().orEmpty() }
        return sanitizarHostnameTailscale(base)
    }

    var tailscaleAuthKey: String
        get() = descifrarSecreto(prefs.getString(CLAVE_TAILSCALE_AUTHKEY, null))?.trim() ?: ""
        set(value) {
            val limpio = value.trim()
            if (limpio.isEmpty()) {
                prefs.edit().remove(CLAVE_TAILSCALE_AUTHKEY).apply()
            } else {
                prefs.edit().putString(CLAVE_TAILSCALE_AUTHKEY, cifrarSecreto(limpio)).apply()
            }
        }

    var ipTailscaleServidor: String
        get() = prefs.getString(CLAVE_IP_TAILSCALE_SERVIDOR, "")?.trim() ?: ""
        set(value) = prefs.edit().putString(CLAVE_IP_TAILSCALE_SERVIDOR, value.trim()).apply()

    /**
     * API Access Token opcional de Tailscale (tskey-api-...) de respaldo en Sigilo Servidor,
     * cifrado con Android Keystore.
     */
    var tailscaleApiKey: String
        get() = descifrarSecreto(prefs.getString(CLAVE_TAILSCALE_API_KEY, null))?.trim() ?: ""
        set(value) {
            val limpio = value.trim()
            if (limpio.isEmpty()) {
                prefs.edit().remove(CLAVE_TAILSCALE_API_KEY).apply()
            } else {
                prefs.edit().putString(CLAVE_TAILSCALE_API_KEY, cifrarSecreto(limpio)).apply()
            }
        }

    /**
     * Credenciales OAuth Client de Tailscale (sin caducidad de 90 días, exclusivas de Sigilo Servidor),
     * cifradas con Android Keystore para generar Auth Keys efímeras al vincular Clientes
     * y eliminar hosts de la tailnet de forma indefinida.
     */
    var tailscaleOAuthClientId: String
        get() = descifrarSecreto(prefs.getString(CLAVE_TAILSCALE_OAUTH_ID, null))?.trim() ?: ""
        set(value) {
            val limpio = value.trim()
            if (limpio.isEmpty()) {
                prefs.edit().remove(CLAVE_TAILSCALE_OAUTH_ID).apply()
            } else {
                prefs.edit().putString(CLAVE_TAILSCALE_OAUTH_ID, cifrarSecreto(limpio)).apply()
            }
        }

    var tailscaleOAuthClientSecret: String
        get() = descifrarSecreto(prefs.getString(CLAVE_TAILSCALE_OAUTH_SECRET, null))?.trim() ?: ""
        set(value) {
            val limpio = value.trim()
            if (limpio.isEmpty()) {
                prefs.edit().remove(CLAVE_TAILSCALE_OAUTH_SECRET).apply()
            } else {
                prefs.edit().putString(CLAVE_TAILSCALE_OAUTH_SECRET, cifrarSecreto(limpio)).apply()
            }
        }

    var tailscaleOAuthTag: String
        get() = normalizarTagTailscale(prefs.getString(CLAVE_TAILSCALE_OAUTH_TAG, null).orEmpty())
        set(value) {
            val limpio = normalizarTagTailscale(value)
            prefs.edit().putString(CLAVE_TAILSCALE_OAUTH_TAG, limpio).apply()
        }

    fun tieneOAuthTailscaleConfigurado(): Boolean =
        tailscaleOAuthClientId.isNotBlank() && tailscaleOAuthClientSecret.isNotBlank()

    /**
     * El rol viene fijado por el APK instalado (Sigilo Cliente o Sigilo Servidor).
     */
    val esApkServidor: Boolean
        get() = BuildConfig.ES_SERVIDOR

    val rolLocal: RolLocal
        get() = if (BuildConfig.ES_SERVIDOR) RolLocal.SERVIDOR else RolLocal.CLIENTE

    var uriCarpetaRecepcion: String
        get() = prefs.getString(CLAVE_URI_RECEPCION, "") ?: ""
        set(value) = prefs.edit().putString(CLAVE_URI_RECEPCION, value).apply()

    var nombreCarpetaRecepcion: String
        get() = prefs.getString(CLAVE_NOMBRE_RECEPCION, "/storage/emulated/0/Sigilo Server/<nombre_cliente>/")
            ?: "/storage/emulated/0/Sigilo Server/<nombre_cliente>/"
        set(value) = prefs.edit().putString(CLAVE_NOMBRE_RECEPCION, value).apply()

    // --- PIN y seguridad (exclusivo APK Cliente) ---

    fun tienePinConfigurado(): Boolean = !esApkServidor && !prefs.getString(CLAVE_PIN_HASH, null).isNullOrEmpty()

    fun guardarPin(pin: String) {
        val sal = ByteArray(16)
        SecureRandom().nextBytes(sal)
        val hash = derivarHashPin(pin, sal)
        prefs.edit()
            .putString(CLAVE_PIN_SAL, Base64.encodeToString(sal, Base64.NO_WRAP))
            .putString(CLAVE_PIN_HASH, Base64.encodeToString(hash, Base64.NO_WRAP))
            .putInt(CLAVE_INTENTOS_FALLIDOS, 0)
            .putLong(CLAVE_BLOQUEO_HASTA, 0L)
            .apply()
    }

    fun eliminarPin() {
        prefs.edit()
            .remove(CLAVE_PIN_SAL)
            .remove(CLAVE_PIN_HASH)
            .putInt(CLAVE_INTENTOS_FALLIDOS, 0)
            .putLong(CLAVE_BLOQUEO_HASTA, 0L)
            .apply()
    }

    fun verificarPin(pin: String): Boolean {
        val salStr = prefs.getString(CLAVE_PIN_SAL, null) ?: return false
        val hashStr = prefs.getString(CLAVE_PIN_HASH, null) ?: return false
        val sal = Base64.decode(salStr, Base64.NO_WRAP)
        val esperado = Base64.decode(hashStr, Base64.NO_WRAP)
        val calculado = derivarHashPin(pin, sal)
        val coincide = MessageDigest.isEqual(esperado, calculado)
        if (coincide) {
            prefs.edit()
                .putInt(CLAVE_INTENTOS_FALLIDOS, 0)
                .putLong(CLAVE_BLOQUEO_HASTA, 0L)
                .apply()
        } else {
            val fallos = prefs.getInt(CLAVE_INTENTOS_FALLIDOS, 0) + 1
            val editor = prefs.edit().putInt(CLAVE_INTENTOS_FALLIDOS, fallos)
            if (fallos >= MAX_INTENTOS_FALLIDOS) {
                editor.putLong(CLAVE_BLOQUEO_HASTA, System.currentTimeMillis() + TIEMPO_BLOQUEO_MS)
                editor.putInt(CLAVE_INTENTOS_FALLIDOS, 0)
            }
            editor.apply()
        }
        return coincide
    }

    fun segundosBloqueoRestantes(): Long {
        val hasta = prefs.getLong(CLAVE_BLOQUEO_HASTA, 0L)
        val restante = hasta - System.currentTimeMillis()
        return if (restante > 0L) (restante + 999L) / 1000L else 0L
    }

    fun intentosFallidosActuales(): Int = prefs.getInt(CLAVE_INTENTOS_FALLIDOS, 0)

    var bloquearCapturas: Boolean
        get() = !esApkServidor && prefs.getBoolean(CLAVE_BLOQUEAR_CAPTURAS, false)
        set(value) = prefs.edit().putBoolean(CLAVE_BLOQUEAR_CAPTURAS, value).apply()

    var camuflajeDiagnostico: Boolean
        get() = !esApkServidor && prefs.getBoolean(CLAVE_CAMUFLAJE_DIAGNOSTICO, false)
        set(value) = prefs.edit().putBoolean(CLAVE_CAMUFLAJE_DIAGNOSTICO, value).apply()

    // --- Red y comportamiento general ---

    /**
     * Por defecto true en Sigilo Cliente (el usuario puede desactivarlo para usar datos móviles).
     */
    var soloWifi: Boolean
        get() = prefs.getBoolean(CLAVE_SOLO_WIFI, true)
        set(value) = prefs.edit().putBoolean(CLAVE_SOLO_WIFI, value).apply()

    var iniciarConSistema: Boolean
        get() = prefs.getBoolean(CLAVE_INICIAR_SISTEMA, true)
        set(value) = prefs.edit().putBoolean(CLAVE_INICIAR_SISTEMA, value).apply()

    var compartirUbicacionConServidor: Boolean
        get() = !esApkServidor && prefs.getBoolean(CLAVE_COMPARTIR_UBICACION, true)
        set(value) = prefs.edit().putBoolean(CLAVE_COMPARTIR_UBICACION, value).apply()

    var registrarNotificacionesCliente: Boolean
        get() = !esApkServidor && prefs.getBoolean(CLAVE_REGISTRAR_NOTIFICACIONES, true)
        set(value) = prefs.edit().putBoolean(CLAVE_REGISTRAR_NOTIFICACIONES, value).apply()

    var ultimaSyncGlobal: Long
        get() = prefs.getLong(CLAVE_ULTIMA_SYNC_GLOBAL, 0L)
        set(value) = prefs.edit().putLong(CLAVE_ULTIMA_SYNC_GLOBAL, value).apply()

    var ultimoResumenGlobal: String
        get() = prefs.getString(CLAVE_ULTIMO_RESUMEN, "Sin sincronizaciones todavía") ?: ""
        set(value) = prefs.edit().putString(CLAVE_ULTIMO_RESUMEN, value).apply()

    // --- Carpetas predeterminadas (WhatsApp / WhatsApp Business) ---

    /**
     * Rutas predeterminadas que el usuario quitó a mano: no se vuelven a sembrar
     * automáticamente aunque la carpeta siga existiendo en el dispositivo.
     */
    fun estaDescartadaRutaPredeterminada(identificador: String): Boolean {
        val descartadas = prefs.getStringSet(CLAVE_RUTAS_PREDETERMINADAS_DESCARTADAS, null) ?: return false
        return descartadas.contains(identificador)
    }

    fun descartarRutaPredeterminada(identificador: String) {
        val descartadas = (prefs.getStringSet(CLAVE_RUTAS_PREDETERMINADAS_DESCARTADAS, null)
            ?: emptySet()).toMutableSet()
        descartadas.add(identificador)
        prefs.edit().putStringSet(CLAVE_RUTAS_PREDETERMINADAS_DESCARTADAS, descartadas).apply()
    }

    fun readmitirRutasPredeterminadas() {
        prefs.edit().remove(CLAVE_RUTAS_PREDETERMINADAS_DESCARTADAS).apply()
    }

    // --- Cifrado con Android Keystore ---

    fun cifrarSecreto(plano: String): String {
        val clave = obtenerClaveSecreta()
            ?: return "b64:" + Base64.encodeToString(plano.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, clave)
            val iv = cipher.iv
            val cifrado = cipher.doFinal(plano.toByteArray(Charsets.UTF_8))
            val combinado = ByteArray(iv.size + cifrado.size)
            System.arraycopy(iv, 0, combinado, 0, iv.size)
            System.arraycopy(cifrado, 0, combinado, iv.size, cifrado.size)
            "gcm:" + Base64.encodeToString(combinado, Base64.NO_WRAP)
        } catch (_: Exception) {
            "b64:" + Base64.encodeToString(plano.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        }
    }

    fun descifrarSecreto(almacenado: String?): String? {
        if (almacenado.isNullOrEmpty()) return null
        return try {
            when {
                almacenado.startsWith("gcm:") -> {
                    val clave = obtenerClaveSecreta() ?: return null
                    val datos = Base64.decode(almacenado.removePrefix("gcm:"), Base64.NO_WRAP)
                    if (datos.size <= 12) return null
                    val iv = datos.copyOfRange(0, 12)
                    val cifrado = datos.copyOfRange(12, datos.size)
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, clave, GCMParameterSpec(128, iv))
                    String(cipher.doFinal(cifrado), Charsets.UTF_8)
                }
                almacenado.startsWith("b64:") -> {
                    String(Base64.decode(almacenado.removePrefix("b64:"), Base64.NO_WRAP), Charsets.UTF_8)
                }
                else -> almacenado
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun derivarHashPin(pin: String, sal: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), sal, 65536, 256)
        return try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            factory.generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun obtenerClaveSecreta(): SecretKey? {
        return try {
            val ks = KeyStore.getInstance(KEYSTORE_ANDROID).apply { load(null) }
            val existente = ks.getKey(ALIAS_CLAVE, null) as? SecretKey
            if (existente != null) return existente

            val generador = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_ANDROID)
            val spec = KeyGenParameterSpec.Builder(
                ALIAS_CLAVE,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            generador.init(spec)
            generador.generateKey()
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val NOMBRE_PREFS = "sigilo_prefs_seguras"
        private const val KEYSTORE_ANDROID = "AndroidKeyStore"
        private const val ALIAS_CLAVE = "sigilo_aes_gcm_key"

        /**
         * Puerto TCP alto apropiado para transmisión directa de archivos por Internet
         * (evita conflictos con puertos bien conocidos y es editable en el Servidor).
         */
        const val PUERTO_DEFECTO_WAN = 45920
        const val PUERTO_DEFECTO_RELAY = 45922
        const val MAX_INTENTOS_FALLIDOS = 5
        private const val TIEMPO_BLOQUEO_MS = 30_000L

        private const val CLAVE_ID_DISPOSITIVO = "wan_id_dispositivo"
        private const val CLAVE_NOMBRE_DISPOSITIVO = "wan_nombre_dispositivo"
        private const val CLAVE_PUERTO_WAN = "wan_puerto_servidor"
        private const val CLAVE_HOST_PUBLICO_SERVIDOR = "wan_host_publico_servidor"
        private const val CLAVE_IP_PUBLICA_DETECTADA = "wan_ip_publica_detectada"
        private const val CLAVE_SERVIDOR_ACTIVO = "wan_servidor_activo"
        private const val CLAVE_TUNEL_CLIENTE_ACTIVO = "wan_tunel_cliente_activo"
        private const val CLAVE_MOSTRAR_DIRECTORIOS_CLIENTE = "cliente_mostrar_directorios"
        private const val CLAVE_MODO_CONEXION = "modo_conexion_red"
        private const val CLAVE_RELAY_HOST = "relay_host"
        private const val CLAVE_RELAY_PUERTO = "relay_puerto"
        private const val CLAVE_RELAY_TOKEN = "relay_token"
        private const val CLAVE_RELAY_TLS = "relay_usar_tls"
        private const val CLAVE_TAILSCALE_HABILITADO = "tailscale_habilitado"
        private const val CLAVE_TAILSCALE_HOSTNAME = "tailscale_hostname"
        private const val CLAVE_TAILSCALE_AUTHKEY = "tailscale_authkey"
        private const val CLAVE_IP_TAILSCALE_SERVIDOR = "tailscale_ip_servidor"
        private const val CLAVE_TAILSCALE_API_KEY = "tailscale_api_key"
        private const val CLAVE_TAILSCALE_OAUTH_ID = "tailscale_oauth_client_id"
        private const val CLAVE_TAILSCALE_OAUTH_SECRET = "tailscale_oauth_client_secret"
        private const val CLAVE_TAILSCALE_OAUTH_TAG = "tailscale_oauth_tag"
        private const val CLAVE_URI_RECEPCION = "wan_uri_recepcion"
        private const val CLAVE_NOMBRE_RECEPCION = "wan_nombre_recepcion"

        private const val CLAVE_PIN_SAL = "pin_sal"
        private const val CLAVE_PIN_HASH = "pin_hash"
        private const val CLAVE_INTENTOS_FALLIDOS = "pin_fallos"
        private const val CLAVE_BLOQUEO_HASTA = "pin_bloqueo_hasta"
        private const val CLAVE_BLOQUEAR_CAPTURAS = "bloquear_capturas"
        private const val CLAVE_CAMUFLAJE_DIAGNOSTICO = "camuflaje_diagnostico"
        private const val CLAVE_ESTILO_WIDGET = "estilo_widget"
        private const val CLAVE_TITULO_WIDGET = "titulo_widget"

        private const val CLAVE_SOLO_WIFI = "solo_wifi"
        private const val CLAVE_INICIAR_SISTEMA = "iniciar_con_sistema"
        private const val CLAVE_COMPARTIR_UBICACION = "compartir_ubicacion_servidor"
        private const val CLAVE_REGISTRAR_NOTIFICACIONES = "registrar_notificaciones_cliente"
        private const val CLAVE_ULTIMA_SYNC_GLOBAL = "ultima_sync_global"
        private const val CLAVE_ULTIMO_RESUMEN = "ultimo_resumen_global"
        private const val CLAVE_RUTAS_PREDETERMINADAS_DESCARTADAS = "rutas_predeterminadas_descartadas"

        fun sanitizarHostnameTailscale(raw: String): String {
            val sb = StringBuilder()
            var ultimoGuion = false
            for (c in raw.trim().lowercase()) {
                when {
                    c in 'a'..'z' || c in '0'..'9' -> {
                        sb.append(c)
                        ultimoGuion = false
                    }
                    c == '-' || c == ' ' || c == '_' || c == '.' -> {
                        if (sb.isNotEmpty() && !ultimoGuion) {
                            sb.append('-')
                            ultimoGuion = true
                        }
                    }
                }
            }
            val limpio = sb.toString().trim('-').take(48).trimEnd('-')
            if (limpio.isNotEmpty()) return limpio
            val modelo = (Build.MODEL ?: "").lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(48)
            return modelo.ifEmpty { "android-device" }
        }

        fun normalizarTagTailscale(raw: String): String {
            val limpio = raw.trim().lowercase().removePrefix("tag:").replace(Regex("[^a-z0-9-]"), "").trim('-')
            return if (limpio.isEmpty()) "tag:sigilo" else "tag:$limpio"
        }
    }
}

/**
 * Estado en memoria del desbloqueo de sesión por PIN.
 */
object SesionBloqueo {
    private const val VENTANA_GRACIA_MS = 120_000L

    @Volatile
    private var desbloqueada: Boolean = false

    @Volatile
    private var ultimoToqueMs: Long = 0L

    @Volatile
    private var flujoExternoActivo: Boolean = false

    fun marcarDesbloqueada() {
        desbloqueada = true
        ultimoToqueMs = System.currentTimeMillis()
        flujoExternoActivo = false
    }

    fun registrarActividad() {
        if (desbloqueada) {
            ultimoToqueMs = System.currentTimeMillis()
        }
    }

    fun iniciarFlujoExterno() {
        flujoExternoActivo = true
        ultimoToqueMs = System.currentTimeMillis()
    }

    fun finalizarFlujoExterno() {
        flujoExternoActivo = false
        ultimoToqueMs = System.currentTimeMillis()
    }

    fun estaEnFlujoExterno(): Boolean = flujoExternoActivo

    fun bloquearAhora() {
        desbloqueada = false
        flujoExternoActivo = false
        ultimoToqueMs = 0L
    }

    fun estaDesbloqueada(): Boolean {
        if (!desbloqueada) return false
        if (flujoExternoActivo) return true
        val transcurrido = System.currentTimeMillis() - ultimoToqueMs
        if (transcurrido > VENTANA_GRACIA_MS) {
            desbloqueada = false
            return false
        }
        return true
    }
}
