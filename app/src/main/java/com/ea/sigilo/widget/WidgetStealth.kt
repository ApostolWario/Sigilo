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
import com.ea.sigilo.seguridad.ActividadDesbloqueo

/**
 * Widget «Stealth» 1×1 totalmente traslúcido exclusivo del APK Cliente.
 * Abre el desbloqueo por PIN de Sigilo sin mostrar ningún elemento visible en el escritorio.
 */
class WidgetStealth : AppWidgetProvider() {

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACCION_FORZAR_ACTUALIZACION) {
            actualizarInstancias(context)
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
        actualizarInstancias(context)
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

        fun actualizarInstancias(context: Context) {
            if (BuildConfig.ES_SERVIDOR) return
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, WidgetStealth::class.java))
            for (id in ids) {
                actualizarInstancia(context, manager, id)
            }
        }

        private fun construirPendingIntentDesbloqueo(context: Context, requestCode: Int): PendingIntent {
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
            val vistas = RemoteViews(context.packageName, R.layout.widget_stealth)
            val pi = construirPendingIntentDesbloqueo(context, appWidgetId + 1500)
            vistas.setOnClickPendingIntent(R.id.widgetContenedor, pi)
            vistas.setOnClickPendingIntent(R.id.widgetStealthBoton, pi)
            manager.updateAppWidget(appWidgetId, vistas)
        }
    }
}
