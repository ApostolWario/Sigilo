package com.ea.sigilo.seguridad

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import com.ea.sigilo.ActividadPrincipal
import com.ea.sigilo.R
import com.ea.sigilo.datos.PreferenciasSeguras
import com.ea.sigilo.datos.SesionBloqueo

/**
 * Pantalla de desbloqueo por PIN invocada desde los widgets discretos o al abrir Sigilo Cliente.
 */
class ActividadDesbloqueo : Activity() {

    private lateinit var prefs: PreferenciasSeguras
    private lateinit var txtPuntosPin: TextView
    private lateinit var txtMensajePin: TextView
    private val pinActual = StringBuilder()
    private val handler = Handler(Looper.getMainLooper())

    private val refrescoBloqueo = object : Runnable {
        override fun run() {
            val restante = prefs.segundosBloqueoRestantes()
            if (restante > 0L) {
                txtMensajePin.text = getString(R.string.pin_bloqueado_temporal, restante)
                handler.postDelayed(this, 1000L)
            } else {
                txtMensajePin.text = getString(R.string.pin_subtitulo_desbloqueo)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = PreferenciasSeguras(this)
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

        val forzarPin = intent?.getBooleanExtra(EXTRA_FORZAR_PIN, false) == true
        if (prefs.esApkServidor || !prefs.tienePinConfigurado() || (!forzarPin && SesionBloqueo.estaDesbloqueada())) {
            abrirPrincipalYTerminar()
            return
        }

        setContentView(R.layout.actividad_desbloqueo)
        val raiz = findViewById<View>(R.id.raizDesbloqueo)
        val padTopBase = raiz.paddingTop
        val padBottomBase = raiz.paddingBottom
        raiz.setOnApplyWindowInsetsListener { v, insets ->
            val top: Int
            val bottom: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                top = sys.top
                bottom = sys.bottom
            } else {
                @Suppress("DEPRECATION")
                top = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                bottom = insets.systemWindowInsetBottom
            }
            v.setPadding(v.paddingLeft, padTopBase + top, v.paddingRight, padBottomBase + bottom)
            insets
        }
        raiz.requestApplyInsets()

        txtPuntosPin = findViewById(R.id.txtPuntosPin)
        txtMensajePin = findViewById(R.id.txtMensajePin)

        configurarTeclado()
        actualizarIndicadorPin()
        comprobarBloqueoTemporal()
    }

    override fun onDestroy() {
        handler.removeCallbacks(refrescoBloqueo)
        super.onDestroy()
    }

    private fun configurarTeclado() {
        val botonesNumeros = listOf(
            R.id.btnPin0 to "0",
            R.id.btnPin1 to "1",
            R.id.btnPin2 to "2",
            R.id.btnPin3 to "3",
            R.id.btnPin4 to "4",
            R.id.btnPin5 to "5",
            R.id.btnPin6 to "6",
            R.id.btnPin7 to "7",
            R.id.btnPin8 to "8",
            R.id.btnPin9 to "9"
        )
        for ((idBtn, digito) in botonesNumeros) {
            findViewById<Button>(idBtn).setOnClickListener {
                agregarDigito(digito)
            }
        }

        findViewById<Button>(R.id.btnPinBorrar).setOnClickListener {
            if (pinActual.isNotEmpty()) {
                pinActual.deleteCharAt(pinActual.length - 1)
                actualizarIndicadorPin()
            }
        }

        findViewById<Button>(R.id.btnPinConfirmar).setOnClickListener {
            validarPinActual()
        }

        findViewById<TextView>(R.id.btnPinCancelar).setOnClickListener {
            finish()
        }
    }

    private fun agregarDigito(digito: String) {
        if (prefs.segundosBloqueoRestantes() > 0L) {
            comprobarBloqueoTemporal()
            return
        }
        if (pinActual.length >= MAX_DIGITOS_PIN) return
        pinActual.append(digito)
        actualizarIndicadorPin()
    }

    private fun validarPinActual() {
        val restante = prefs.segundosBloqueoRestantes()
        if (restante > 0L) {
            comprobarBloqueoTemporal()
            return
        }
        if (pinActual.length < MIN_DIGITOS_PIN) {
            txtMensajePin.text = getString(R.string.pin_muy_corto)
            return
        }

        val intento = pinActual.toString()
        if (prefs.verificarPin(intento)) {
            pinActual.clear()
            SesionBloqueo.marcarDesbloqueada()
            abrirPrincipalYTerminar()
        } else {
            pinActual.clear()
            actualizarIndicadorPin()
            val nuevoBloqueo = prefs.segundosBloqueoRestantes()
            if (nuevoBloqueo > 0L) {
                comprobarBloqueoTemporal()
            } else {
                val restantes = PreferenciasSeguras.MAX_INTENTOS_FALLIDOS - prefs.intentosFallidosActuales()
                txtMensajePin.text = getString(R.string.pin_incorrecto, restantes)
            }
        }
    }

    private fun actualizarIndicadorPin() {
        if (pinActual.isEmpty()) {
            txtPuntosPin.text = "○ ○ ○ ○"
        } else {
            val puntos = (0 until pinActual.length).joinToString(" ") { "●" }
            txtPuntosPin.text = puntos
        }
    }

    private fun comprobarBloqueoTemporal() {
        handler.removeCallbacks(refrescoBloqueo)
        if (prefs.segundosBloqueoRestantes() > 0L) {
            handler.post(refrescoBloqueo)
        } else {
            txtMensajePin.text = getString(R.string.pin_subtitulo_desbloqueo)
        }
    }

    private fun abrirPrincipalYTerminar() {
        val intent = Intent(this, ActividadPrincipal::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        startActivity(intent)
        finish()
    }

    companion object {
        const val EXTRA_FORZAR_PIN = "forzar_pin"
        const val MIN_DIGITOS_PIN = 4
        const val MAX_DIGITOS_PIN = 8
    }
}
