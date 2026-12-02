package com.ea.sigilo.sincronizacion

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.ea.sigilo.BuildConfig
import com.ea.sigilo.datos.PreferenciasSeguras
import com.ea.sigilo.red.ServidorSigilo
import com.ea.sigilo.red.TunelClienteSigilo
import com.ea.sigilo.widget.WidgetAcceso
import com.ea.sigilo.widget.WidgetServidorHosts

/**
 * Restaura la escucha del Servidor o el túnel cifrado del Cliente tras reiniciar el teléfono,
 * siempre que el usuario mantenga activa la opción correspondiente.
 */
class ReceptorArranque : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val accion = intent?.action ?: return
        if (accion != Intent.ACTION_BOOT_COMPLETED && accion != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        val prefs = PreferenciasSeguras(context)
        if (BuildConfig.ES_SERVIDOR) {
            WidgetServidorHosts.actualizarTodos(context)
            if (prefs.iniciarConSistema && prefs.servidorActivo) {
                ServidorSigilo.iniciar(context)
            }
        } else {
            WidgetAcceso.actualizarTodos(context)
            if (!prefs.iniciarConSistema) return
            if (prefs.tunelClienteActivo) {
                TunelClienteSigilo.iniciar(context)
            }
        }
    }
}
