package com.ea.sigilo.sincronizacion

import android.app.Notification
import android.app.Person
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.LruCache
import com.ea.sigilo.BuildConfig
import com.ea.sigilo.datos.BaseDatosSync
import com.ea.sigilo.datos.ConfigAppNotificacion
import com.ea.sigilo.datos.PreferenciasSeguras
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Servicio oficial de Android (NotificationListenerService) exclusivo de Sigilo Cliente.
 * Registra notificaciones locales cuando el usuario concedió el acceso en Android y mantuvo
 * activo el ajuste en Sigilo Cliente, incorporando detección de mensajes/notificaciones
 * eliminados, metadatos de chats/grupos, deduplicación por conversación y lista negra por app.
 */
class ServicioRegistroNotificaciones : NotificationListenerService() {

    private data class UltimaNotif(
        val titulo: String,
        val texto: String,
        val textoLargo: String,
        val fecha: Long
    )

    private data class DatosNotificacionExtraidos(
        val titulo: String,
        val tituloConversacion: String,
        val texto: String,
        val textoLargo: String,
        val subTexto: String,
        val personas: String,
        val esChat: Boolean,
        val esGrupo: Boolean,
        val canal: String,
        val fechaWhen: Long
    )

    private val ejecutor = Executors.newSingleThreadExecutor()
    private val cacheRecientes = LruCache<String, UltimaNotif>(80)

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || BuildConfig.ES_SERVIDOR) return
        val prefs = PreferenciasSeguras(applicationContext)
        if (!prefs.registrarNotificacionesCliente) return
        if (debeIgnorarseBasico(sbn)) return

        ejecutor.execute {
            try {
                procesarNotificacionRecibida(sbn)
            } catch (_: Exception) {
            }
        }
    }

    override fun onNotificationRemoved(
        sbn: StatusBarNotification?,
        rankingMap: RankingMap?,
        reason: Int
    ) {
        if (sbn == null || BuildConfig.ES_SERVIDOR) return
        val prefs = PreferenciasSeguras(applicationContext)
        if (!prefs.registrarNotificacionesCliente) return
        if (debeIgnorarseBasico(sbn)) return

        // Solo marcamos como eliminada cuando la propia app retira la notificación
        // (no cuando el usuario simplemente la desliza manualmente).
        val retiradaPorApp = reason == REASON_APP_CANCEL || reason == REASON_APP_CANCEL_ALL
        if (!retiradaPorApp) return

        ejecutor.execute {
            try {
                procesarNotificacionRetirada(sbn, "Retirada automáticamente por la app")
            } catch (_: Exception) {
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        // Delegado a la sobrecarga con reason en API 26+; en API 24-25 solo guardamos si no existía.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) return
        if (sbn == null || BuildConfig.ES_SERVIDOR) return
        val prefs = PreferenciasSeguras(applicationContext)
        if (!prefs.registrarNotificacionesCliente) return
        if (debeIgnorarseBasico(sbn)) return

        ejecutor.execute {
            try {
                val datos = extraerDatos(sbn) ?: return@execute
                val db = BaseDatosSync.obtener(applicationContext)
                if (estaEnListaNegra(db, sbn.packageName)) return@execute
                if (!db.existeNotificacionExacta(sbn.packageName, datos.titulo, datos.texto, datos.fechaWhen)) {
                    procesarNotificacionRetirada(sbn, "Eliminada")
                }
            } catch (_: Exception) {
            }
        }
    }

    override fun onDestroy() {
        ejecutor.shutdown()
        super.onDestroy()
    }

    private fun procesarNotificacionRecibida(sbn: StatusBarNotification) {
        val db = BaseDatosSync.obtener(applicationContext)
        val paquete = sbn.packageName.trim()
        val configApp = obtenerConfigAppCacheada(db, paquete)
        if (configApp?.enListaNegra == true) return

        val datos = extraerDatos(sbn, configApp) ?: return
        val claveNotif = sbn.key?.trim().orEmpty()
        val ahora = sbn.postTime.takeIf { it > 0L } ?: System.currentTimeMillis()
        val nombreApp = resolverNombreApp(applicationContext, paquete)

        // Detección de mensaje eliminado en apps de mensajería (reemplazo del texto por aviso de borrado).
        val textoComprobar = datos.texto.ifBlank { datos.textoLargo }
        if (esTextoMensajeEliminado(textoComprobar)) {
            val marcada = db.marcarNotificacionEliminada(
                paquete = paquete,
                claveNotif = claveNotif,
                titulo = datos.titulo,
                textoNuevo = datos.texto,
                fechaWhen = datos.fechaWhen,
                motivo = "Mensaje eliminado por el remitente",
                soloSiTextoDistinto = true
            )
            if (marcada) return
        }

        // Patrón clásico de reemplazo de notificación con exactamente mismo timestamp `when` y título pero distinto texto
        // (frecuente cuando una app reemplaza un mensaje borrado manteniendo el mismo `when`).
        if (datos.esChat && datos.fechaWhen > 0L && datos.titulo.isNotBlank() &&
            esTextoMensajeEliminado(datos.textoLargo.ifBlank { datos.texto })
        ) {
            val marcada = db.marcarNotificacionEliminada(
                paquete = paquete,
                claveNotif = claveNotif,
                titulo = datos.titulo,
                textoNuevo = datos.texto,
                fechaWhen = datos.fechaWhen,
                motivo = "Mensaje eliminado",
                soloSiTextoDistinto = true
            )
            if (marcada) return
        }

        // Caché LRU en memoria por clave de conversación para evitar duplicados en ráfaga (30 s).
        val claveCache = "$paquete|${datos.tituloConversacion}|${datos.titulo}"
        val previa = cacheRecientes.get(claveCache)
        if (previa != null &&
            previa.texto == datos.texto &&
            previa.textoLargo == datos.textoLargo &&
            (ahora - previa.fecha) in 0L..VENTANA_DUPLICADO_MS
        ) {
            return
        }

        val insertada = db.insertarNotificacion(
            paquete = paquete,
            nombreApp = nombreApp,
            titulo = datos.titulo,
            texto = datos.texto,
            textoLargo = datos.textoLargo,
            subTexto = datos.subTexto,
            canal = datos.canal,
            timestamp = ahora,
            claveNotif = claveNotif,
            tituloConversacion = datos.tituloConversacion,
            personas = datos.personas,
            esChat = datos.esChat,
            esGrupo = datos.esGrupo,
            eliminada = false,
            motivoEliminacion = "",
            fechaWhen = datos.fechaWhen
        )
        if (insertada) {
            cacheRecientes.put(claveCache, UltimaNotif(datos.titulo, datos.texto, datos.textoLargo, ahora))
        }
    }

    private fun procesarNotificacionRetirada(sbn: StatusBarNotification, motivo: String) {
        val db = BaseDatosSync.obtener(applicationContext)
        val paquete = sbn.packageName.trim()
        val configApp = obtenerConfigAppCacheada(db, paquete)
        if (configApp?.enListaNegra == true) return

        val datos = extraerDatos(sbn, configApp) ?: return
        val claveNotif = sbn.key?.trim().orEmpty()

        // Primero intentamos marcar como eliminada la entrada ya guardada, conservando su contenido original.
        val marcada = db.marcarNotificacionEliminada(
            paquete = paquete,
            claveNotif = claveNotif,
            titulo = datos.titulo,
            textoNuevo = datos.texto,
            fechaWhen = datos.fechaWhen,
            motivo = motivo,
            soloSiTextoDistinto = false
        )
        if (marcada) return

        // Si era una notificación efímera retirada antes de guardarse, la registramos directamente como eliminada.
        if (!esTextoMensajeEliminado(datos.texto.ifBlank { datos.textoLargo })) {
            val ahora = sbn.postTime.takeIf { it > 0L } ?: System.currentTimeMillis()
            val nombreApp = resolverNombreApp(applicationContext, paquete)
            db.insertarNotificacion(
                paquete = paquete,
                nombreApp = nombreApp,
                titulo = datos.titulo,
                texto = datos.texto,
                textoLargo = datos.textoLargo,
                subTexto = datos.subTexto,
                canal = datos.canal,
                timestamp = ahora,
                claveNotif = claveNotif,
                tituloConversacion = datos.tituloConversacion,
                personas = datos.personas,
                esChat = datos.esChat,
                esGrupo = datos.esGrupo,
                eliminada = true,
                motivoEliminacion = motivo,
                fechaWhen = datos.fechaWhen
            )
        }
    }

    private fun debeIgnorarseBasico(sbn: StatusBarNotification): Boolean {
        val paquete = sbn.packageName?.trim().orEmpty()
        if (paquete.isEmpty() || paquete == packageName) return true
        if (sbn.isOngoing) return true

        val notif = sbn.notification ?: return true
        val flags = notif.flags
        if ((flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
            (flags and Notification.FLAG_FOREGROUND_SERVICE) != 0
        ) {
            return true
        }

        val clave = sbn.key.orEmpty()
        if (paquete.startsWith("com.whatsapp") && clave.contains("|null|")) return true
        if (paquete in PAQUETES_AUTO_IGNORADOS) return true
        if (clave in CLAVES_AUTO_IGNORADAS) return true

        val categoria = notif.category.orEmpty()
        if (categoria == Notification.CATEGORY_SYSTEM ||
            categoria == Notification.CATEGORY_TRANSPORT ||
            categoria == Notification.CATEGORY_PROGRESS
        ) {
            return true
        }
        return false
    }

    private fun extraerDatos(
        sbn: StatusBarNotification,
        configApp: ConfigAppNotificacion? = null
    ): DatosNotificacionExtraidos? {
        val notif = sbn.notification ?: return null
        val extras = notif.extras ?: Bundle.EMPTY
        val esResumenGrupo = (notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0

        val titulo = extraerTexto(extras, Notification.EXTRA_TITLE_BIG)
            .ifBlank { extraerTexto(extras, Notification.EXTRA_TITLE) }
        val tituloConversacion = extraerTexto(extras, Notification.EXTRA_CONVERSATION_TITLE)
        val texto = extraerTexto(extras, Notification.EXTRA_TEXT)
        val textoBig = extraerTexto(extras, Notification.EXTRA_BIG_TEXT)
        val textoMensajes = extraerMensajesEstiloChat(extras)
        val textoLargo = when {
            textoMensajes.isNotBlank() -> textoMensajes
            textoBig.isNotBlank() && textoBig != texto -> textoBig
            else -> ""
        }
        val subTexto = extraerTexto(extras, Notification.EXTRA_SUB_TEXT)
            .ifBlank { extraerTexto(extras, Notification.EXTRA_INFO_TEXT) }

        if (esResumenGrupo && textoLargo.isBlank() && texto.isBlank()) return null
        if (titulo.isBlank() && texto.isBlank() && textoLargo.isBlank()) return null

        val personas = extraerPersonas(extras)
        val esGrupoExtra = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false)
        } else {
            false
        }

        val paquete = sbn.packageName.trim()
        val esChatDetectado = notif.category == Notification.CATEGORY_MESSAGE ||
            paquete in PAQUETES_CHAT_CONOCIDOS ||
            textoMensajes.isNotBlank() ||
            tituloConversacion.isNotBlank() ||
            esGrupoExtra
        val esChat = configApp?.esChat ?: esChatDetectado
        val esGrupo = esGrupoExtra ||
            (tituloConversacion.isNotBlank() && tituloConversacion != titulo)

        val canal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notif.channelId?.trim().orEmpty()
        } else {
            ""
        }
        val fechaWhen = notif.`when`.takeIf { it > 0L }
            ?: sbn.postTime.takeIf { it > 0L }
            ?: System.currentTimeMillis()

        return DatosNotificacionExtraidos(
            titulo = titulo,
            tituloConversacion = tituloConversacion,
            texto = texto,
            textoLargo = textoLargo,
            subTexto = subTexto,
            personas = personas,
            esChat = esChat,
            esGrupo = esGrupo,
            canal = canal,
            fechaWhen = fechaWhen
        )
    }

    private fun extraerTexto(extras: Bundle, clave: String): String {
        val raw = extras.getCharSequence(clave) ?: extras.getString(clave) ?: return ""
        return raw.toString().trim()
    }

    private fun extraerMensajesEstiloChat(extras: Bundle): String {
        return try {
            val arr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                extras.getParcelableArray(Notification.EXTRA_MESSAGES, Bundle::class.java)
            } else {
                @Suppress("DEPRECATION")
                extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            } ?: return ""
            val lineas = mutableListOf<String>()
            for (item in arr) {
                val b = item as? Bundle ?: continue
                val textoMsg = b.getCharSequence("text")?.toString()?.trim().orEmpty()
                if (textoMsg.isEmpty()) continue
                val remitente = extraerRemitenteMensaje(b)
                if (remitente.isNotEmpty()) {
                    lineas.add("$remitente: $textoMsg")
                } else {
                    lineas.add(textoMsg)
                }
            }
            lineas.takeLast(10).joinToString("\n")
        } catch (_: Exception) {
            ""
        }
    }

    private fun extraerRemitenteMensaje(b: Bundle): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val persona = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    b.getParcelable("sender_person", Person::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    b.getParcelable("sender_person") as? Person
                }
                val nombrePersona = persona?.name?.toString()?.trim().orEmpty()
                if (nombrePersona.isNotEmpty()) return nombrePersona
            } catch (_: Exception) {
            }
        }
        return b.getCharSequence("sender")?.toString()?.trim().orEmpty()
    }

    private fun extraerPersonas(extras: Bundle): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return ""
        return try {
            val personas = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                extras.getParcelableArrayList(Notification.EXTRA_PEOPLE_LIST, Person::class.java)
            } else {
                @Suppress("DEPRECATION")
                extras.getParcelableArrayList<Person>(Notification.EXTRA_PEOPLE_LIST)
            } ?: return ""
            personas.mapNotNull { it.name?.toString()?.trim()?.takeIf { n -> n.isNotEmpty() } }
                .distinct()
                .joinToString(", ")
        } catch (_: Exception) {
            ""
        }
    }

    private fun estaEnListaNegra(db: BaseDatosSync, paquete: String): Boolean {
        return obtenerConfigAppCacheada(db, paquete)?.enListaNegra == true
    }

    private fun obtenerConfigAppCacheada(db: BaseDatosSync, paquete: String): ConfigAppNotificacion? {
        val paq = paquete.trim()
        cacheConfigApps[paq]?.let { return it }
        val cargada = db.obtenerConfigAppNotificacion(paq)
        if (cargada != null) {
            cacheConfigApps[paq] = cargada
        }
        return cargada
    }

    companion object {
        private const val VENTANA_DUPLICADO_MS = 30_000L

        private val cacheNombresApp = ConcurrentHashMap<String, String>()
        private val cacheConfigApps = ConcurrentHashMap<String, ConfigAppNotificacion>()

        private val PAQUETES_AUTO_IGNORADOS = setOf(
            "android",
            "com.android.systemui",
            "com.android.providers.downloads",
            "com.sec.android.app.clock.package"
        )

        private val CLAVES_AUTO_IGNORADAS = setOf(
            "-1|android|27|null|1000",
            "charging_state",
            "com.sec.android.app.samsungapps|121314|null|10091"
        )

        private val PAQUETES_CHAT_CONOCIDOS = setOf(
            "com.whatsapp",
            "com.whatsapp.w4b",
            "org.telegram.messenger",
            "org.telegram.messenger.web",
            "org.thunderdog.challegram",
            "org.thoughtcrime.securesms",
            "com.facebook.orca",
            "com.facebook.mlite",
            "com.instagram.android",
            "com.discord",
            "com.Slack",
            "com.microsoft.teams",
            "com.google.android.apps.messaging",
            "com.samsung.android.messaging",
            "com.android.mms",
            "com.viber.voip",
            "jp.naver.line.android",
            "com.snapchat.android",
            "com.tencent.mm",
            "com.kakao.talk"
        )

        private val PATRONES_MENSAJE_ELIMINADO = listOf(
            "este mensaje fue eliminado",
            "se eliminó este mensaje",
            "eliminaste este mensaje",
            "mensaje eliminado",
            "this message was deleted",
            "you deleted this message",
            "message deleted",
            "unsent a message",
            "anuló el envío de un mensaje",
            "retiró un mensaje"
        )

        fun esTextoMensajeEliminado(texto: String): Boolean {
            val norm = texto.trim().lowercase()
            if (norm.isEmpty()) return false
            return PATRONES_MENSAJE_ELIMINADO.any { norm.contains(it) }
        }

        fun invalidarCacheConfigApps() {
            cacheConfigApps.clear()
        }

        fun actualizarCacheConfigApp(config: ConfigAppNotificacion) {
            cacheConfigApps[config.paquete] = config
        }

        fun resolverNombreApp(context: Context, paquete: String): String {
            cacheNombresApp[paquete]?.let { return it }
            val nombre = try {
                val pm = context.packageManager
                val info = pm.getApplicationInfo(paquete, 0)
                pm.getApplicationLabel(info)?.toString()?.trim().orEmpty().ifBlank { paquete }
            } catch (_: Exception) {
                paquete
            }
            cacheNombresApp[paquete] = nombre
            return nombre
        }

        fun tieneAccesoNotificaciones(context: Context): Boolean {
            if (BuildConfig.ES_SERVIDOR) return false
            return try {
                val activos = Settings.Secure.getString(
                    context.contentResolver,
                    "enabled_notification_listeners"
                ).orEmpty()
                if (activos.isBlank()) return false
                val comp = ComponentName(context.applicationContext, ServicioRegistroNotificaciones::class.java)
                val plano = comp.flattenToString()
                val corto = comp.flattenToShortString()
                activos.split(':').any { entrada ->
                    val limpia = entrada.trim()
                    limpia.equals(plano, ignoreCase = true) ||
                        limpia.equals(corto, ignoreCase = true) ||
                        (limpia.startsWith("${context.packageName}/") &&
                            limpia.endsWith(ServicioRegistroNotificaciones::class.java.simpleName))
                }
            } catch (_: Exception) {
                false
            }
        }

        fun crearIntentAjustesAcceso(): Intent {
            return Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        fun crearIntentDetallesApp(context: Context): Intent {
            return Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }
}
