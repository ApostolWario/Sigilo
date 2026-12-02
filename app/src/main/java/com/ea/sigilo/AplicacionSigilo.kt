package com.ea.sigilo

import android.app.Application
import com.ea.sigilo.datos.PreferenciasSeguras
import com.ea.sigilo.sincronizacion.GestorInicioAutomatico

/**
 * Punto de entrada del proceso de Sigilo.
 * En el APK Cliente garantiza que el servicio de inicio automático, la vigilancia
 * periódica y el túnel cifrado se restauren cada vez que el sistema arranque o recree el proceso.
 */
class AplicacionSigilo : Application() {

    override fun onCreate() {
        super.onCreate()
        if (!BuildConfig.ES_SERVIDOR) {
            val prefs = PreferenciasSeguras(this)
            if (prefs.iniciarConSistema && prefs.tunelClienteActivo) {
                GestorInicioAutomatico.asegurarClienteActivo(
                    context = this,
                    origen = "Inicio del proceso",
                    forzarServicioPrimerPlano = false
                )
            }
        }
    }
}
