package com.ea.sigilo.seguridad

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import com.ea.sigilo.BuildConfig
import com.ea.sigilo.widget.WidgetServidorHosts

/**
 * Gestiona la fijación y conteo del widget «Hosts en línea» en el APK Servidor.
 */
object GestorVisibilidad {

    fun cantidadWidgetsServidorColocados(context: Context): Int {
        if (!BuildConfig.ES_SERVIDOR) return 0
        return try {
            val manager = AppWidgetManager.getInstance(context)
            manager.getAppWidgetIds(ComponentName(context, WidgetServidorHosts::class.java)).size
        } catch (_: Exception) {
            0
        }
    }

    fun solicitarFijarWidgetServidor(context: Context): Boolean {
        if (!BuildConfig.ES_SERVIDOR || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return try {
            val manager = AppWidgetManager.getInstance(context)
            if (!manager.isRequestPinAppWidgetSupported) return false
            val proveedor = ComponentName(context, WidgetServidorHosts::class.java)
            val intentExito = Intent(context, WidgetServidorHosts::class.java).apply {
                action = WidgetServidorHosts.ACCION_REFRESCAR_HOSTS
            }
            val callback = PendingIntent.getBroadcast(
                context,
                4103,
                intentExito,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            manager.requestPinAppWidget(proveedor, null, callback)
        } catch (_: Exception) {
            false
        }
    }
}
