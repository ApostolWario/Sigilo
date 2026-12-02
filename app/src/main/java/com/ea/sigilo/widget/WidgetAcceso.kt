package com.ea.sigilo.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.RemoteViews
import com.ea.sigilo.BuildConfig
import com.ea.sigilo.R
import com.ea.sigilo.datos.BaseDatosSync
import com.ea.sigilo.datos.EstiloWidget
import com.ea.sigilo.datos.PreferenciasSeguras
import com.ea.sigilo.seguridad.ActividadDesbloqueo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Widget discreto (exclusivo APK Cliente) para abrir Sigilo con PIN cuando el icono está oculto.
 * Admite estilos camuflados (Notas rápidas, Minimalista, Estado de respaldo o Stealth traslúcido).
 */
class WidgetAcceso : AppWidgetProvider() {

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACCION_FORZAR_ACTUALIZACION) {
            actualizarTodos(context)
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (appWidgetId in appWidgetIds) {
            actualizarInstancia(context, appWidgetManager, appWidgetId)
        }
    }

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        actualizarTodos(context)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        actualizarInstancia(context, appWidgetManager, appWidgetId)
    }

    companion object {
        const val ACCION_FORZAR_ACTUALIZACION = "com.ea.sigilo.widget.ACCION_FORZAR_ACTUALIZACION"

        fun actualizarTodos(context: Context) {
            if (BuildConfig.ES_SERVIDOR) return
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, WidgetAcceso::class.java))
            for (id in ids) {
                actualizarInstancia(context, manager, id)
            }
            WidgetStealth.actualizarInstancias(context)
        }

        internal fun construirPendingIntentDesbloqueo(context: Context, requestCode: Int): PendingIntent {
            val intentDesbloqueo = Intent(context, ActividadDesbloqueo::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(ActividadDesbloqueo.EXTRA_FORZAR_PIN, true)
            }
            return PendingIntent.getActivity(
                context,
                requestCode,
                intentDesbloqueo,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun actualizarInstancia(
            context: Context,
            manager: AppWidgetManager,
            appWidgetId: Int
        ) {
            val prefs = PreferenciasSeguras(context)
            val estilo = prefs.estiloWidget

            val layoutId = when (estilo) {
                EstiloWidget.DISCRETO_NOTAS -> R.layout.widget_discreto_notas
                EstiloWidget.MINIMALISTA -> R.layout.widget_minimalista
                EstiloWidget.ESTADO_SYNC -> R.layout.widget_estado_sync
                EstiloWidget.STEALTH -> R.layout.widget_stealth
            }
            val vistas = RemoteViews(context.packageName, layoutId)

            val formatoFecha = SimpleDateFormat("EEE, dd MMM", Locale.getDefault())
            val formatoHora = SimpleDateFormat("HH:mm", Locale.getDefault())
            val ahora = Date()

            when (estilo) {
                EstiloWidget.DISCRETO_NOTAS -> {
                    vistas.setTextViewText(R.id.widgetTitulo, prefs.tituloDiscretoWidget.ifBlank { "Notas rápidas" })
                    vistas.setTextViewText(
                        R.id.widgetSubtitulo,
                        "${formatoFecha.format(ahora)} · Toca para abrir"
                    )
                }
                EstiloWidget.MINIMALISTA -> {
                    vistas.setTextViewText(R.id.widgetTitulo, formatoHora.format(ahora))
                    vistas.setTextViewText(R.id.widgetSubtitulo, formatoFecha.format(ahora))
                }
                EstiloWidget.ESTADO_SYNC -> {
                    val activas = BaseDatosSync.obtener(context).listarCarpetasActivas().size
                    val subtitulo = if (prefs.ultimaSyncGlobal > 0L) {
                        val horaSync = formatoHora.format(Date(prefs.ultimaSyncGlobal))
                        "$activas carpeta(s) · $horaSync"
                    } else {
                        "$activas carpeta(s) configuradas"
                    }
                    vistas.setTextViewText(R.id.widgetTitulo, "Respaldo")
                    vistas.setTextViewText(R.id.widgetSubtitulo, subtitulo)
                }
                EstiloWidget.STEALTH -> Unit
            }

            val pi = construirPendingIntentDesbloqueo(context, appWidgetId + 500)
            vistas.setOnClickPendingIntent(R.id.widgetContenedor, pi)
            if (estilo == EstiloWidget.STEALTH) {
                vistas.setOnClickPendingIntent(R.id.widgetStealthBoton, pi)
            }
            manager.updateAppWidget(appWidgetId, vistas)
        }
    }
}
