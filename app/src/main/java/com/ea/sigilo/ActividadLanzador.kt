package com.ea.sigilo

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Actividad de entrada del launcher en Sigilo Cliente.
 * Se desactiva cuando el usuario activa la ocultación del icono en Modo Stealth,
 * manteniendo ActividadPrincipal siempre accesible desde los widgets discretos o Stealth + PIN.
 */
class ActividadLanzador : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val destino = Intent(this, ActividadPrincipal::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        startActivity(destino)
        finish()
    }
}
