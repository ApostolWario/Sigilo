package com.ea.sigilo.sincronizacion

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.ea.sigilo.BuildConfig
import com.ea.sigilo.datos.PreferenciasSeguras
import com.ea.sigilo.red.ServidorSigilo
import com.ea.sigilo.widget.WidgetStealth
import com.ea.sigilo.widget.WidgetServidorHosts

/**
 * Restaura la escucha del Servidor o el servicio de inicio automático y túnel cifrado del Cliente
 * tras encender/reiniciar el teléfono o actualizar la aplicación, siempre que el usuario mantenga
 * activa la opción correspondiente.
 */
class ReceptorArranque : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val accion = intent?.action ?: return
        val esEventoArranque = accion == Intent.ACTION_BOOT_COMPLETED ||
            accion == Intent.ACTION_MY_PACKAGE_REPLACED ||
            accion == Intent.ACTION_REBOOT ||
            accion == ACCION_QUICKBOOT_ANDROID ||
            accion == ACCION_QUICKBOOT_HTC
        if (!esEventoArranque) return

        val prefs = PreferenciasSeguras(context)
        if (BuildConfig.ES_SERVIDOR) {
            WidgetServidorHosts.actualizarTodos(context)
            if (prefs.iniciarConSistema && prefs.servidorActivo) {
                ServidorSigilo.iniciar(context)
            }
        } else {
            WidgetStealth.actualizarInstancias(context)
            if (!prefs.iniciarConSistema || !prefs.tunelClienteActivo) return
            val etiquetaOrigen = when (accion) {
                Intent.ACTION_MY_PACKAGE_REPLACED -> "Actualización de app"
                else -> "Inicio del dispositivo"
            }
            GestorInicioAutomatico.alRecibirEventoSistema(context, etiquetaOrigen)
        }
    }

    companion object {
        private const val ACCION_QUICKBOOT_ANDROID = "android.intent.action.QUICKBOOT_POWERON"
        private const val ACCION_QUICKBOOT_HTC = "com.htc.intent.action.QUICKBOOT_POWERON"
    }
}
