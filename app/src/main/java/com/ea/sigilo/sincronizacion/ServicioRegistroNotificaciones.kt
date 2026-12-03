package com.ea.sigilo.sincronizacion

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.ea.sigilo.BuildConfig
import com.ea.sigilo.datos.BaseDatosSync
import com.ea.sigilo.datos.PreferenciasSeguras
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Servicio oficial de Android (NotificationListenerService) exclusivo de Sigilo Cliente
 * que registra localmente las notificaciones recibidas cuando el usuario concedió
 * el acceso a notificaciones del sistema y mantuvo activo el ajuste en Sigilo Cliente.
 */
class ServicioRegistroNotificaciones : NotificationListenerService() {

    private val ejecutor = Executors.newSingleThreadExecutor()

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || BuildConfig.ES_SERVIDOR) return
        val prefs = PreferenciasSeguras(applicationContext)
        if (!prefs.registrarNotificacionesCliente) return

        val paquete = sbn.packageName?.trim().orEmpty()
        if (paquete.isEmpty() || paquete == packageName) return

        val notif = sbn.notification ?: return
        val flags = notif.flags

        // Ignorar encabezados de grupo vacíos o notificaciones en curso meramente operativas (reproductores, descargas, etc.)
        val esResumenGrupo = (flags and Notification.FLAG_GROUP_SUMMARY) != 0
        val esEnCurso = (flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
            (flags and Notification.FLAG_FOREGROUND_SERVICE) != 0
        if (esEnCurso && paquete in PAQUETES_SISTEMA_RUIDOSOS) return

        val extras = notif.extras ?: Bundle.EMPTY
        val titulo = extraerTexto(extras, Notification.EXTRA_TITLE_BIG)
            .ifBlank { extraerTexto(extras, Notification.EXTRA_TITLE) }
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

        if (esResumenGrupo && textoLargo.isBlank() && texto.isBlank()) return
        if (titulo.isBlank() && texto.isBlank() && textoLargo.isBlank()) return
        if (esEnCurso && titulo.isBlank() && textoLargo.isBlank()) return

        val canal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notif.channelId?.trim().orEmpty()
        } else {
            ""
        }
        val timestamp = sbn.postTime.takeIf { it > 0L } ?: System.currentTimeMillis()
        val nombreApp = resolverNombreApp(applicationContext, paquete)

        ejecutor.execute {
            try {
                BaseDatosSync.obtener(applicationContext).insertarNotificacion(
                    paquete = paquete,
                    nombreApp = nombreApp,
                    titulo = titulo,
                    texto = texto,
                    textoLargo = textoLargo,
                    subTexto = subTexto,
                    canal = canal,
                    timestamp = timestamp
                )
            } catch (_: Exception) {
            }
        }
    }

    override fun onDestroy() {
        ejecutor.shutdown()
        super.onDestroy()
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
                val remitente = b.getCharSequence("sender")?.toString()?.trim().orEmpty()
                if (remitente.isNotEmpty()) {
                    lineas.add("$remitente: $textoMsg")
                } else {
                    lineas.add(textoMsg)
                }
            }
            lineas.takeLast(8).joinToString("\n")
        } catch (_: Exception) {
            ""
        }
    }

    companion object {
        private val cacheNombresApp = ConcurrentHashMap<String, String>()

        private val PAQUETES_SISTEMA_RUIDOSOS = setOf(
            "android",
            "com.android.systemui",
            "com.android.providers.downloads",
            "com.google.android.gms"
        )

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
