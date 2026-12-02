package com.ea.sigilo.seguridad

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import com.ea.sigilo.R
import java.io.File
import java.util.ArrayDeque
import java.util.Locale
import java.util.TimeZone

/**
 * Consola de camuflaje diagnóstico realista (exclusiva del APK Cliente).
 *
 * Reemplaza completamente la interfaz de Sigilo (sin botones, pestañas ni controles visibles)
 * por una pantalla de telemetría estilo sistema operativo Android que recopila métricas reales
 * del hardware (CPU/SoC, RAM, almacenamiento, batería/voltaje/temperatura/corriente, red,
 * sensores y estado térmico) e imprime un registro continuo tipo kernel/HAL (`sysdiag`).
 */
object CamuflajeDiagnostico {

    private const val MAX_LINEAS_CONSOLA = 110
    private const val INTERVALO_ARRANQUE_MS = 240L
    private const val INTERVALO_STREAM_MS = 1_150L

    private const val COLOR_TIEMPO = 0xFF6E7681.toInt()
    private const val COLOR_TAG_KERN = 0xFF58A6FF.toInt()
    private const val COLOR_TAG_OK = 0xFF3FB950.toInt()
    private const val COLOR_TAG_WARN = 0xFFD29922.toInt()
    private const val COLOR_TAG_HAL = 0xFF79C0FF.toInt()
    private const val COLOR_TEXTO = 0xFFC9D1D9.toInt()

    private val handler = Handler(Looper.getMainLooper())
    private val bufferLineas = ArrayDeque<LineaConsola>(MAX_LINEAS_CONSOLA + 4)

    private var activo: Boolean = false
    private var appContext: Context? = null
    private var vistaRaiz: View? = null
    private var txtTitulo: TextView? = null
    private var txtSubtitulo: TextView? = null
    private var txtPulso: TextView? = null
    private var txtMetricas: TextView? = null
    private var txtConsola: TextView? = null
    private var scrollConsola: ScrollView? = null
    private var txtPie: TextView? = null

    private var inicioSesionMs: Long = 0L
    private var pasoArranque: Int = 0
    private var contadorMuestras: Int = 0
    private var pulsoEncendido: Boolean = true
    private var ultimoRxBytes: Long = -1L
    private var ultimoTxBytes: Long = -1L
    private var ultimoTsRedMs: Long = 0L

    private data class LineaConsola(
        val tsTexto: String,
        val tag: String,
        val colorTag: Int,
        val mensaje: String
    )

    private data class InstantaneaEquipo(
        val fabricanteModelo: String,
        val abi: String,
        val socOHardware: String,
        val androidRelease: String,
        val apiLevel: Int,
        val securityPatch: String,
        val kernel: String,
        val buildDisplay: String,
        val nucleosCpu: Int,
        val freqCpuMhz: Int,
        val ramTotalMb: Long,
        val ramUsadaMb: Long,
        val ramLibreMb: Long,
        val ramPct: Int,
        val lowMemory: Boolean,
        val discoTotalGb: Double,
        val discoLibreGb: Double,
        val discoUsadoPct: Int,
        val bateriaPct: Int,
        val bateriaVoltajeMv: Int,
        val bateriaTempC: Double,
        val bateriaCorrienteMa: Int?,
        val bateriaEstado: String,
        val bateriaSalud: String,
        val bateriaTech: String,
        val estadoTermico: String,
        val ahorroEnergia: Boolean,
        val transporteRed: String,
        val redValidada: Boolean,
        val redMedida: Boolean,
        val downMbps: Int,
        val upMbps: Int,
        val rxKbps: Double,
        val txKbps: Double,
        val totalSensores: Int,
        val hilosProceso: Int,
        val heapUsadoMb: Long,
        val heapMaxMb: Long,
        val resolucionPantalla: String,
        val uptimeMs: Long
    )

    private val cicloConsola = object : Runnable {
        override fun run() {
            if (!activo) return
            val ctx = appContext ?: return
            val snap = recolectarMetricasReales(ctx)
            actualizarPanelMetricas(snap)

            if (pasoArranque < 8) {
                emitirLineaArranque(pasoArranque, snap)
                pasoArranque++
                renderizarConsola()
                handler.postDelayed(this, INTERVALO_ARRANQUE_MS)
            } else {
                contadorMuestras++
                emitirLineaTelemetria(contadorMuestras, snap)
                renderizarConsola()
                handler.postDelayed(this, INTERVALO_STREAM_MS)
            }
        }
    }

    fun iniciarConsola(context: Context, raizConsola: View) {
        val yaActivoEnMismaVista = activo && vistaRaiz === raizConsola
        appContext = context.applicationContext
        vistaRaiz = raizConsola
        txtTitulo = raizConsola.findViewById(R.id.txtDiagCabeceraTitulo)
        txtSubtitulo = raizConsola.findViewById(R.id.txtDiagCabeceraSubtitulo)
        txtPulso = raizConsola.findViewById(R.id.txtDiagEstadoPulso)
        txtMetricas = raizConsola.findViewById(R.id.txtDiagMetricasEquipo)
        txtConsola = raizConsola.findViewById(R.id.txtDiagConsola)
        scrollConsola = raizConsola.findViewById(R.id.scrollDiagConsola)
        txtPie = raizConsola.findViewById(R.id.txtDiagPie)

        if (yaActivoEnMismaVista) return

        activo = true
        inicioSesionMs = SystemClock.elapsedRealtime()
        pasoArranque = 0
        contadorMuestras = 0
        pulsoEncendido = true
        ultimoRxBytes = -1L
        ultimoTxBytes = -1L
        ultimoTsRedMs = 0L
        bufferLineas.clear()

        val modelo = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        txtTitulo?.text = "Android System Diagnostics · API ${Build.VERSION.SDK_INT}"
        txtSubtitulo?.text = "$modelo · ${Build.HARDWARE} · ${Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64"}"

        handler.removeCallbacks(cicloConsola)
        handler.post(cicloConsola)
    }

    fun detenerConsola() {
        activo = false
        handler.removeCallbacks(cicloConsola)
    }

    private fun actualizarPanelMetricas(s: InstantaneaEquipo) {
        pulsoEncendido = !pulsoEncendido
        txtPulso?.text = if (pulsoEncendido) "● LIVE" else "○ LIVE"
        txtPulso?.setTextColor(if (pulsoEncendido) COLOR_TAG_OK else Color.parseColor("#2A7B3F"))

        val cpuFreqTexto = if (s.freqCpuMhz > 0) "${s.freqCpuMhz} MHz" else "governor=schedutil"
        val corrienteTexto = s.bateriaCorrienteMa?.let { "${it} mA · " } ?: ""
        val redBanda = if (s.downMbps > 0) " ↓${s.downMbps}/↑${s.upMbps} Mbps" else ""
        val redFlags = if (s.redValidada) "VALIDATED" else "LINK"

        val resumen = buildString {
            append("DEVICE : ").append(s.fabricanteModelo)
                .append(" (").append(s.abi).append(" · Android ").append(s.androidRelease).append(")\n")
            append("KERNEL : ").append(s.kernel.take(28))
                .append(" · Up ").append(formatearUptime(s.uptimeMs)).append('\n')
            append("CPU/SOC: ").append(s.nucleosCpu).append(" cores · ").append(cpuFreqTexto)
                .append(" · ").append(s.socOHardware).append(" · ").append(s.estadoTermico).append('\n')
            append("MEMORY : ").append(String.format(Locale.US, "%,d / %,d MB (%d%%) %s",
                s.ramUsadaMb, s.ramTotalMb, s.ramPct, barraAscii(s.ramPct))).append('\n')
            append("STORAGE: ").append(String.format(Locale.US, "%.1f / %.1f GB free (%d%% used) %s",
                s.discoLibreGb, s.discoTotalGb, s.discoUsadoPct, barraAscii(s.discoUsadoPct))).append('\n')
            append("BATTERY: ").append(s.bateriaPct).append("% · ").append(s.bateriaVoltajeMv).append(" mV · ")
                .append(String.format(Locale.US, "%.1f°C · %s%s (%s)", s.bateriaTempC, corrienteTexto, s.bateriaEstado, s.bateriaTech)).append('\n')
            append("NET/IO : ").append(s.transporteRed).append(" [").append(redFlags).append("]").append(redBanda)
                .append(String.format(Locale.US, " · rx %.1f tx %.1f KB/s", s.rxKbps, s.txKbps))
        }
        txtMetricas?.text = resumen

        val pid = Process.myPid()
        txtPie?.text = String.format(
            Locale.US,
            "READ-ONLY STREAM · PID %d · SENSORS %d · SAMPLES %d · %s",
            pid,
            s.totalSensores,
            contadorMuestras,
            TimeZone.getDefault().id
        )
    }

    private fun emitirLineaArranque(paso: Int, s: InstantaneaEquipo) {
        when (paso) {
            0 -> agregarLinea("KERN", COLOR_TAG_KERN, "Linux ${s.kernel} #1 SMP PREEMPT (${s.abi})")
            1 -> agregarLinea("INIT", COLOR_TAG_HAL, "sysdiagd: mounted read-only HAL telemetry bus (API ${s.apiLevel}, patch ${s.securityPatch})")
            2 -> agregarLinea("BOARD", COLOR_TAG_HAL, "device=${s.fabricanteModelo} hw=${s.socOHardware} build=${s.buildDisplay.take(36)}")
            3 -> agregarLinea("DISP", COLOR_TAG_HAL, "surfaceflinger: ${s.resolucionPantalla} · tz=${TimeZone.getDefault().id}")
            4 -> agregarLinea("MEM", COLOR_TAG_OK, "meminfo: total=${s.ramTotalMb}MB avail=${s.ramLibreMb}MB used=${s.ramPct}% low_mem=${s.lowMemory}")
            5 -> agregarLinea("VFS", COLOR_TAG_OK, String.format(Locale.US, "/data mounted: %.2fGB free / %.2fGB total (%d%% used)", s.discoLibreGb, s.discoTotalGb, s.discoUsadoPct))
            6 -> agregarLinea("PMIC", COLOR_TAG_OK, String.format(Locale.US, "power_supply: cap=%d%% vbat=%dmV temp=%.1fC health=%s state=%s", s.bateriaPct, s.bateriaVoltajeMv, s.bateriaTempC, s.bateriaSalud, s.bateriaEstado))
            7 -> agregarLinea("SENS", COLOR_TAG_HAL, "sensorservice: ${s.totalSensores} hardware sensors registered · thermal=${s.estadoTermico}")
        }
    }

    private fun emitirLineaTelemetria(muestra: Int, s: InstantaneaEquipo) {
        when (muestra % 7) {
            0 -> {
                val curr = s.bateriaCorrienteMa?.let { " ibat=${it}mA" } ?: ""
                agregarLinea(
                    "PMIC",
                    if (s.bateriaTempC >= 40.0) COLOR_TAG_WARN else COLOR_TAG_OK,
                    String.format(
                        Locale.US,
                        "bat=%d%% vbat=%dmV temp=%.1fC%s status=%s pwr_save=%s",
                        s.bateriaPct, s.bateriaVoltajeMv, s.bateriaTempC, curr, s.bateriaEstado, s.ahorroEnergia
                    )
                )
            }
            1 -> {
                agregarLinea(
                    "MEM",
                    if (s.ramPct >= 85 || s.lowMemory) COLOR_TAG_WARN else COLOR_TAG_OK,
                    "ram_used=${s.ramUsadaMb}MB ram_free=${s.ramLibreMb}MB (${s.ramPct}%) vm_heap=${s.heapUsadoMb}/${s.heapMaxMb}MB"
                )
            }
            2 -> {
                val freq = if (s.freqCpuMhz > 0) "cpu0=${s.freqCpuMhz}MHz" else "cores=${s.nucleosCpu}"
                agregarLinea(
                    "CPU",
                    if (s.estadoTermico != "NOMINAL") COLOR_TAG_WARN else COLOR_TAG_KERN,
                    "$freq sched_threads=${s.hilosProceso} thermal=${s.estadoTermico} uptime=${formatearUptime(s.uptimeMs)}"
                )
            }
            3 -> {
                agregarLinea(
                    "NET",
                    COLOR_TAG_HAL,
                    String.format(
                        Locale.US,
                        "iface=%s valid=%s metered=%s link=%d/%dMbps rx=%.1fKB/s tx=%.1fKB/s",
                        s.transporteRed, s.redValidada, s.redMedida, s.downMbps, s.upMbps, s.rxKbps, s.txKbps
                    )
                )
            }
            4 -> {
                agregarLinea(
                    "VFS",
                    COLOR_TAG_OK,
                    String.format(
                        Locale.US,
                        "statfs(/data): avail=%.2fGB used=%d%% io_health=PASS",
                        s.discoLibreGb, s.discoUsadoPct
                    )
                )
            }
            5 -> {
                val cpuFreqs = leerResumenFrecuenciasCpu()
                agregarLinea(
                    "HAL",
                    COLOR_TAG_KERN,
                    "bus_poll #$muestra · $cpuFreqs · sensors=${s.totalSensores} · rc=0"
                )
            }
            else -> {
                val rxTotalMb = TrafficStats.getTotalRxBytes().let { if (it > 0L) it / (1024L * 1024L) else 0L }
                val txTotalMb = TrafficStats.getTotalTxBytes().let { if (it > 0L) it / (1024L * 1024L) else 0L }
                agregarLinea(
                    "SYS",
                    COLOR_TAG_OK,
                    "watchdog: alive · net_total rx=${rxTotalMb}MB tx=${txTotalMb}MB · health=NOMINAL"
                )
            }
        }
    }

    private fun agregarLinea(tag: String, colorTag: Int, mensaje: String) {
        val segs = (SystemClock.elapsedRealtime() - inicioSesionMs) / 1000.0
        val ts = String.format(Locale.US, "[%8.3f]", segs)
        if (bufferLineas.size >= MAX_LINEAS_CONSOLA) {
            bufferLineas.removeFirst()
        }
        bufferLineas.addLast(LineaConsola(ts, tag, colorTag, mensaje))
    }

    private fun renderizarConsola() {
        val tv = txtConsola ?: return
        val ssb = SpannableStringBuilder()
        var primero = true
        for (l in bufferLineas) {
            if (!primero) ssb.append('\n')
            primero = false

            val startTs = ssb.length
            ssb.append(l.tsTexto)
            ssb.setSpan(ForegroundColorSpan(COLOR_TIEMPO), startTs, ssb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)

            ssb.append(' ')
            val startTag = ssb.length
            ssb.append(String.format(Locale.US, "%-5s", l.tag))
            ssb.setSpan(ForegroundColorSpan(l.colorTag), startTag, ssb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)

            ssb.append(": ")
            val startMsg = ssb.length
            ssb.append(l.mensaje)
            ssb.setSpan(ForegroundColorSpan(COLOR_TEXTO), startMsg, ssb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        tv.text = ssb
        scrollConsola?.post {
            scrollConsola?.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun recolectarMetricasReales(context: Context): InstantaneaEquipo {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val ramTotalMb = (memInfo.totalMem / (1024L * 1024L)).coerceAtLeast(1L)
        val ramLibreMb = (memInfo.availMem / (1024L * 1024L)).coerceAtLeast(0L)
        val ramUsadaMb = (ramTotalMb - ramLibreMb).coerceAtLeast(0L)
        val ramPct = ((ramUsadaMb * 100L) / ramTotalMb).toInt().coerceIn(0, 100)

        var discoTotalGb = 0.0
        var discoLibreGb = 0.0
        var discoUsadoPct = 0
        try {
            val st = StatFs(Environment.getDataDirectory().path)
            val totalB = st.totalBytes.coerceAtLeast(1L)
            val libreB = st.availableBytes.coerceAtLeast(0L)
            discoTotalGb = totalB / (1024.0 * 1024.0 * 1024.0)
            discoLibreGb = libreB / (1024.0 * 1024.0 * 1024.0)
            discoUsadoPct = (((totalB - libreB) * 100L) / totalB).toInt().coerceIn(0, 100)
        } catch (_: Exception) {
        }

        val batIntent = try {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (_: Exception) {
            null
        }
        val level = batIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val bateriaPct = if (level >= 0 && scale > 0) ((level * 100) / scale).coerceIn(0, 100) else 0
        val voltajeMv = batIntent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val tempDec = batIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val tempC = tempDec / 10.0
        val statusBat = when (batIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "CHARGING"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "DISCHARGING"
            BatteryManager.BATTERY_STATUS_FULL -> "FULL"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "IDLE"
            else -> "UNKNOWN"
        }
        val saludBat = when (batIntent?.getIntExtra(BatteryManager.EXTRA_HEALTH, -1) ?: -1) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "GOOD"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "OVERHEAT"
            BatteryManager.BATTERY_HEALTH_COLD -> "COLD"
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "OVERVOLT"
            else -> "NOMINAL"
        }
        val techBat = batIntent?.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY)?.ifBlank { "Li-ion" } ?: "Li-ion"

        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val corrienteMa = try {
            val uA = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: Int.MIN_VALUE
            if (uA != Int.MIN_VALUE && uA != 0) {
                if (kotlin.math.abs(uA) > 10_000) uA / 1000 else uA
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }

        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val ahorroEnergia = pm?.isPowerSaveMode == true
        val estadoTermico = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pm != null) {
            when (pm.currentThermalStatus) {
                PowerManager.THERMAL_STATUS_NONE -> "NOMINAL"
                PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
                PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
                PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
                PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
                PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
                PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
                else -> "NOMINAL"
            }
        } else {
            if (tempC >= 42.0) "WARM" else "NOMINAL"
        }

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = try {
            cm?.getNetworkCapabilities(cm.activeNetwork)
        } catch (_: Exception) {
            null
        }
        val transporte = when {
            caps == null -> "OFFLINE"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            else -> "NET"
        }
        val redValidada = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val redMedida = caps != null && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val downMbps = ((caps?.linkDownstreamBandwidthKbps ?: 0) / 1000).coerceAtLeast(0)
        val upMbps = ((caps?.linkUpstreamBandwidthKbps ?: 0) / 1000).coerceAtLeast(0)

        val ahoraMs = SystemClock.elapsedRealtime()
        val rxActual = TrafficStats.getTotalRxBytes()
        val txActual = TrafficStats.getTotalTxBytes()
        var rxKbps = 0.0
        var txKbps = 0.0
        if (rxActual >= 0L && txActual >= 0L && ultimoRxBytes >= 0L && ultimoTxBytes >= 0L && ahoraMs > ultimoTsRedMs) {
            val segs = (ahoraMs - ultimoTsRedMs) / 1000.0
            rxKbps = ((rxActual - ultimoRxBytes).coerceAtLeast(0L) / 1024.0) / segs
            txKbps = ((txActual - ultimoTxBytes).coerceAtLeast(0L) / 1024.0) / segs
        }
        ultimoRxBytes = rxActual
        ultimoTxBytes = txActual
        ultimoTsRedMs = ahoraMs

        val totalSensores = try {
            val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            sm?.getSensorList(Sensor.TYPE_ALL)?.size ?: 0
        } catch (_: Exception) {
            0
        }

        val rt = Runtime.getRuntime()
        val heapUsadoMb = ((rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)).coerceAtLeast(1L)
        val heapMaxMb = (rt.maxMemory() / (1024L * 1024L)).coerceAtLeast(1L)

        val dm = context.resources.displayMetrics
        val resolucion = "${dm.widthPixels}x${dm.heightPixels} @ ${dm.densityDpi}dpi"

        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !Build.SOC_MODEL.isNullOrBlank()) {
            Build.SOC_MODEL
        } else {
            Build.HARDWARE.ifBlank { Build.BOARD }
        }

        val patch = Build.VERSION.SECURITY_PATCH?.ifBlank { "N/A" } ?: "N/A"

        return InstantaneaEquipo(
            fabricanteModelo = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a",
            socOHardware = soc,
            androidRelease = Build.VERSION.RELEASE ?: "?",
            apiLevel = Build.VERSION.SDK_INT,
            securityPatch = patch,
            kernel = System.getProperty("os.version") ?: "linux",
            buildDisplay = Build.DISPLAY ?: "release",
            nucleosCpu = rt.availableProcessors().coerceAtLeast(1),
            freqCpuMhz = leerFrecuenciaCpuMhz(0),
            ramTotalMb = ramTotalMb,
            ramUsadaMb = ramUsadaMb,
            ramLibreMb = ramLibreMb,
            ramPct = ramPct,
            lowMemory = memInfo.lowMemory,
            discoTotalGb = discoTotalGb,
            discoLibreGb = discoLibreGb,
            discoUsadoPct = discoUsadoPct,
            bateriaPct = bateriaPct,
            bateriaVoltajeMv = voltajeMv,
            bateriaTempC = tempC,
            bateriaCorrienteMa = corrienteMa,
            bateriaEstado = statusBat,
            bateriaSalud = saludBat,
            bateriaTech = techBat,
            estadoTermico = estadoTermico,
            ahorroEnergia = ahorroEnergia,
            transporteRed = transporte,
            redValidada = redValidada,
            redMedida = redMedida,
            downMbps = downMbps,
            upMbps = upMbps,
            rxKbps = rxKbps,
            txKbps = txKbps,
            totalSensores = totalSensores,
            hilosProceso = Thread.activeCount(),
            heapUsadoMb = heapUsadoMb,
            heapMaxMb = heapMaxMb,
            resolucionPantalla = resolucion,
            uptimeMs = ahoraMs
        )
    }

    private fun leerFrecuenciaCpuMhz(cpuIndex: Int): Int {
        return try {
            val f = File("/sys/devices/system/cpu/cpu$cpuIndex/cpufreq/scaling_cur_freq")
            if (!f.canRead()) return 0
            val khz = f.readText().trim().toLongOrNull() ?: return 0
            (khz / 1000L).toInt()
        } catch (_: Exception) {
            0
        }
    }

    private fun leerResumenFrecuenciasCpu(): String {
        val nucleos = Runtime.getRuntime().availableProcessors().coerceAtMost(8)
        val freqs = mutableListOf<String>()
        for (i in 0 until nucleos) {
            val mhz = leerFrecuenciaCpuMhz(i)
            if (mhz > 0) {
                freqs.add("c$i=${mhz}MHz")
            }
        }
        return if (freqs.isNotEmpty()) {
            freqs.take(4).joinToString(" ")
        } else {
            "cores=$nucleos abi=${Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64"}"
        }
    }

    private fun barraAscii(porcentaje: Int): String {
        val llenos = ((porcentaje.coerceIn(0, 100) + 5) / 10).coerceIn(0, 10)
        return "[" + "█".repeat(llenos) + "░".repeat(10 - llenos) + "]"
    }

    private fun formatearUptime(ms: Long): String {
        val totalSeg = (ms / 1000L).coerceAtLeast(0L)
        val horas = totalSeg / 3600L
        val mins = (totalSeg % 3600L) / 60L
        val segs = totalSeg % 60L
        return String.format(Locale.US, "%02dh %02dm %02ds", horas, mins, segs)
    }
}
