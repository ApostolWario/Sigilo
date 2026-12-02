package com.ea.sigilo.seguridad

import android.graphics.Rect
import android.text.method.TransformationMethod
import android.view.View
import android.view.ViewGroup
import android.widget.Spinner
import android.widget.TextView
import com.ea.sigilo.R
import java.util.WeakHashMap

/**
 * Motor de camuflaje técnico diagnóstico exclusivo del APK Cliente.
 * Disfraza todos los textos de la interfaz como telemetría de hardware/bus
 * sin alterar los datos reales subyacentes.
 */
object CamuflajeDiagnostico {

    private val metodosOriginales = WeakHashMap<TextView, TransformationMethod?>()
    private val pistasOriginales = WeakHashMap<TextView, CharSequence?>()

    private val PREFIJOS_CORTOS = arrayOf(
        "IRQ", "BUS", "REG", "DMA", "CLK", "MEM", "HAL", "NVM", "RTC", "PWM", "I2C", "SPI"
    )

    private val MODULOS_DIAG = arrayOf(
        "HAL_BUS", "IO_CTRL", "MEM_PG", "DMA_CH", "CLK_PLL", "IRQ_VEC",
        "THERM_Z", "PMIC_V", "NET_PHY", "BLK_DEV", "IPC_SHM", "VFS_NOD",
        "SEC_TEE", "DRV_AUX", "SYS_MON", "CRC_CHK"
    )

    private val ESTADOS_DIAG = arrayOf(
        "IDLE", "SYNC", "NOM", "RDY", "PASS", "LOCK", "WAIT", "POLL"
    )

    fun aplicarSobreArbol(raiz: View, activo: Boolean) {
        recorrerVista(raiz, activo)
    }

    private fun recorrerVista(vista: View, activo: Boolean) {
        if (vista is Spinner) {
            vista.selectedView?.let { recorrerVista(it, activo) }
        }
        if (vista is TextView) {
            aplicarSobreTextView(vista, activo)
        }
        if (vista is ViewGroup) {
            for (i in 0 until vista.childCount) {
                recorrerVista(vista.getChildAt(i), activo)
            }
        }
    }

    private fun aplicarSobreTextView(tv: TextView, activo: Boolean) {
        if (activo) {
            if (!metodosOriginales.containsKey(tv)) {
                val actual = tv.transformationMethod
                if (actual !== TransformacionInformeTecnico) {
                    metodosOriginales[tv] = actual
                }
            }
            if (tv.transformationMethod !== TransformacionInformeTecnico) {
                tv.transformationMethod = TransformacionInformeTecnico
            }
            if (!pistasOriginales.containsKey(tv)) {
                val hintActual = tv.hint
                if (!hintActual.isNullOrEmpty()) {
                    pistasOriginales[tv] = hintActual
                    tv.hint = generarTextoDiagnostico(hintActual, tv.id)
                }
            }
        } else {
            if (metodosOriginales.containsKey(tv)) {
                val original = metodosOriginales.remove(tv)
                if (tv.transformationMethod === TransformacionInformeTecnico) {
                    tv.transformationMethod = original
                }
            } else if (tv.transformationMethod === TransformacionInformeTecnico) {
                tv.transformationMethod = null
            }
            if (pistasOriginales.containsKey(tv)) {
                val hintOriginal = pistasOriginales.remove(tv)
                tv.hint = hintOriginal
            }
        }
    }

    fun generarTextoDiagnostico(origen: CharSequence, viewId: Int = View.NO_ID): String {
        val texto = origen.toString()
        if (texto.isBlank()) return texto

        when (viewId) {
            R.id.txtTituloCabecera -> return "SysDiag v4.2"
            R.id.txtSubtituloCabecera -> return "HAL · Bus Telemetry & IRQ Monitor"
        }

        val lineas = texto.split('\n')
        return lineas.joinToString("\n") { linea ->
            generarLineaDiagnostica(linea)
        }
    }

    private fun generarLineaDiagnostica(linea: String): String {
        val limpia = linea.trim()
        if (limpia.isEmpty()) return linea

        val len = limpia.length
        var h = 0x45D9F3B xor (len * 0x9E3779B9.toInt())
        for (c in limpia) {
            h = (h * 31) xor c.code
        }
        val u = h and 0x7FFFFFFF

        val prefijo = PREFIJOS_CORTOS[u % PREFIJOS_CORTOS.size]
        val modulo = MODULOS_DIAG[(u ushr 4) % MODULOS_DIAG.size]
        val estado = ESTADOS_DIAG[(u ushr 9) % ESTADOS_DIAG.size]
        val hex2 = "%02X".format((u ushr 2) and 0xFF)
        val hex4 = "%04X".format((u ushr 6) and 0xFFFF)
        val canal = (u ushr 12) % 16
        val mhz = 12 + ((u ushr 16) % 84)

        return when {
            len <= 2 -> hex2
            len <= 5 -> "0x$hex2"
            len <= 11 -> "${prefijo}_$hex2"
            len <= 18 -> "$modulo[$canal] · $estado"
            len <= 32 -> "$modulo[0x$hex2] · 0x$hex4 · $estado"
            else -> {
                val sb = StringBuilder()
                var seed = u
                while (sb.length < len.coerceAtMost(88)) {
                    if (sb.isNotEmpty()) sb.append(" · ")
                    val mod = MODULOS_DIAG[seed % MODULOS_DIAG.size]
                    val est = ESTADOS_DIAG[(seed ushr 5) % ESTADOS_DIAG.size]
                    val hx = "%04X".format((seed ushr 8) and 0xFFFF)
                    val mv = 1100 + ((seed ushr 14) % 900)
                    sb.append("$mod:0x$hx(${mv}mV/${mhz}MHz/$est)")
                    seed = ((seed * 1664525) + 1013904223) and 0x7FFFFFFF
                }
                sb.toString().take(len.coerceIn(36, 92))
            }
        }
    }

    object TransformacionInformeTecnico : TransformationMethod {
        override fun getTransformation(source: CharSequence?, view: View): CharSequence {
            if (source.isNullOrEmpty()) return source ?: ""
            return generarTextoDiagnostico(source, view.id)
        }

        override fun onFocusChanged(
            view: View?,
            sourceText: CharSequence?,
            focused: Boolean,
            direction: Int,
            previouslyFocusedRect: Rect?
        ) = Unit
    }
}
