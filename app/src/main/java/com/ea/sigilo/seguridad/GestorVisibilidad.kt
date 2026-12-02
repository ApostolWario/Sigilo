package com.ea.sigilo.seguridad

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.ea.sigilo.ActividadLanzador
import com.ea.sigilo.BuildConfig
import com.ea.sigilo.datos.BaseDatosSync
import com.ea.sigilo.datos.EstiloWidget
import com.ea.sigilo.datos.PreferenciasSeguras
import com.ea.sigilo.widget.WidgetAcceso
import com.ea.sigilo.widget.WidgetServidorHosts
import com.ea.sigilo.widget.WidgetStealth

/**
 * Controla la visibilidad del icono en el launcher (exclusivo del APK Cliente)
 * y la fijación/conteo de widgets específicos de cada APK (Cliente o Servidor).
 */
object GestorVisibilidad {

    private fun componenteLauncher(context: Context): ComponentName {
        return ComponentName(context, ActividadLanzador::class.java)
    }

    fun estaIconoOculto(context: Context): Boolean {
        if (BuildConfig.ES_SERVIDOR) return false
        return try {
            val estado = context.packageManager.getComponentEnabledSetting(componenteLauncher(context))
            estado == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        } catch (_: Exception) {
            false
        }
    }

    fun establecerIconoOculto(context: Context, ocultar: Boolean) {
        if (BuildConfig.ES_SERVIDOR) return
        val nuevoEstado = if (ocultar) {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }
        context.packageManager.setComponentEnabledSetting(
            componenteLauncher(context),
            nuevoEstado,
            PackageManager.DONT_KILL_APP
        )
        BaseDatosSync.obtener(context).registrarEvento(
            "SEGURIDAD",
            if (ocultar) "Icono ocultado en el launcher (Modo Stealth)." else "Icono restaurado en el launcher."
        )
    }

    fun cantidadWidgetsColocados(context: Context): Int {
        if (BuildConfig.ES_SERVIDOR) return 0
        return try {
            val manager = AppWidgetManager.getInstance(context)
            val idsAcceso = manager.getAppWidgetIds(ComponentName(context, WidgetAcceso::class.java))
            val idsStealth = manager.getAppWidgetIds(ComponentName(context, WidgetStealth::class.java))
            idsAcceso.size + idsStealth.size
        } catch (_: Exception) {
            0
        }
    }

    fun cantidadWidgetsServidorColocados(context: Context): Int {
        if (!BuildConfig.ES_SERVIDOR) return 0
        return try {
            val manager = AppWidgetManager.getInstance(context)
            manager.getAppWidgetIds(ComponentName(context, WidgetServidorHosts::class.java)).size
        } catch (_: Exception) {
            0
        }
    }

    fun solicitarFijarWidget(
        context: Context,
        estilo: EstiloWidget = PreferenciasSeguras(context).estiloWidget
    ): Boolean {
        if (BuildConfig.ES_SERVIDOR || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return try {
            val manager = AppWidgetManager.getInstance(context)
            if (!manager.isRequestPinAppWidgetSupported) return false
            val claseProveedor = if (estilo == EstiloWidget.STEALTH) {
                WidgetStealth::class.java
            } else {
                WidgetAcceso::class.java
            }
            val proveedor = ComponentName(context, claseProveedor)
            val intentExito = Intent(context, claseProveedor).apply {
                action = WidgetAcceso.ACCION_FORZAR_ACTUALIZACION
            }
            val callback = PendingIntent.getBroadcast(
                context,
                if (estilo == EstiloWidget.STEALTH) 4102 else 4101,
                intentExito,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            manager.requestPinAppWidget(proveedor, null, callback)
        } catch (_: Exception) {
            false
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
