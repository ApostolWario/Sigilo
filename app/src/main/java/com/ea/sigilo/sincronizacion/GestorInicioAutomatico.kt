package com.ea.sigilo.sincronizacion

import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import com.ea.sigilo.BuildConfig
import com.ea.sigilo.datos.BaseDatosSync
import com.ea.sigilo.datos.ModoConexion
import com.ea.sigilo.datos.PreferenciasSeguras
import com.ea.sigilo.datos.SesionBloqueo
import com.ea.sigilo.red.PuenteTailscaleSigilo
import com.ea.sigilo.red.TunelClienteSigilo
import com.ea.sigilo.seguridad.GestorPermisosAlmacenamiento
import java.util.concurrent.Executors

/**
 * Coordina el inicio automático y la recuperación resiliente de Sigilo Cliente:
 * 1) Servicio persistente en segundo plano (`ServicioInicioCliente`, START_STICKY, stopWithTask=false).
 * 2) Vigilancia periódica persistida tras reinicios mediante `JobScheduler` (`ServicioVigilanciaCliente`).
 * 3) Recuperación rápida ante cierres desde el gestor de apps/recientes (`JobScheduler` + `AlarmManager`).
 * 4) Acceso directo a los ajustes de «Inicio automático» del fabricante (Xiaomi/HyperOS, Samsung, Oppo, Vivo, Huawei, etc.).
 */
object GestorInicioAutomatico {

    const val JOB_ID_VIGILANCIA_PERIODICA = 7401
    const val JOB_ID_RECUPERACION_RAPIDA = 7402
    const val ACCION_RECUPERAR_CLIENTE = "com.ea.sigilo.ACCION_RECUPERAR_CLIENTE"

    private const val REQ_ALARMA_RECUPERACION = 7409
    private const val INTERVALO_VIGILANCIA_MS = 15L * 60L * 1000L
    private const val RETARDO_RECUPERACION_JOB_MS = 2_000L
    private const val LIMITE_RECUPERACION_JOB_MS = 8_000L
    private const val RETARDO_ALARMA_RECUPERACION_MS = 4_000L

    private val ejecutorFondo = Executors.newSingleThreadExecutor()

    /**
     * Activa o asegura que el Cliente quede protegido con servicio + vigilancia + túnel.
     * Nunca lanza excepciones si Android 12–16 restringe el inicio de servicio en segundo plano:
     * en ese caso cae limpiamente a `JobScheduler` + reconexión directa del túnel.
     */
    fun asegurarClienteActivo(
        context: Context,
        origen: String,
        forzarServicioPrimerPlano: Boolean = true
    ) {
        if (BuildConfig.ES_SERVIDOR) return
        val appCtx = context.applicationContext
        val prefs = PreferenciasSeguras(appCtx)
        if (!prefs.iniciarConSistema || !prefs.tunelClienteActivo) return

        programarVigilanciaPeriodica(appCtx)

        val puedeIniciarFgs = forzarServicioPrimerPlano ||
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            GestorPermisosAlmacenamiento.estaBateriaSinRestricciones(appCtx)

        var servicioArrancado = false
        if (puedeIniciarFgs) {
            servicioArrancado = intentarIniciarServicio(appCtx, origen)
        }

        if (!servicioArrancado) {
            // Respaldo inmediato en proceso + trabajo rápido para asegurar continuidad sin fallos
            arrancarComponentesRedEnFondo(appCtx)
            if (origen != "Vigilancia programada") {
                programarRecuperacionRapida(appCtx, incluirAlarma = false)
            }
        }
    }

    /**
     * Se invoca desde `ReceptorArranque` o `ReceptorRecuperacionCliente` al encender el teléfono,
     * actualizar la app o recuperarse tras ser cerrada por el gestor de aplicaciones.
     */
    fun alRecibirEventoSistema(context: Context, origen: String) {
        if (BuildConfig.ES_SERVIDOR) return
        val appCtx = context.applicationContext
        val prefs = PreferenciasSeguras(appCtx)
        if (!prefs.iniciarConSistema || !prefs.tunelClienteActivo) return

        programarVigilanciaPeriodica(appCtx)
        val servicioOk = intentarIniciarServicio(appCtx, origen)
        if (!servicioOk) {
            arrancarComponentesRedEnFondo(appCtx)
            programarRecuperacionRapida(appCtx, incluirAlarma = false)
            BaseDatosSync.obtener(appCtx).registrarEvento(
                "INICIO",
                "$origen: vigilancia automática armada (activa «Batería sin restricciones» para arranque inmediato)."
            )
        } else {
            BaseDatosSync.obtener(appCtx).registrarEvento(
                "INICIO",
                "$origen: Cliente iniciado automáticamente."
            )
        }
    }

    /**
     * Detiene explícitamente el servicio y cancela toda vigilancia/recuperación cuando el usuario
     * desactiva el inicio automático o apaga el túnel del Cliente.
     */
    fun detenerPorUsuario(context: Context, cancelarVigilancia: Boolean = true) {
        if (BuildConfig.ES_SERVIDOR) return
        val appCtx = context.applicationContext
        ServicioInicioCliente.marcarDetencionIntencional(true)
        try {
            appCtx.stopService(Intent(appCtx, ServicioInicioCliente::class.java))
        } catch (_: Exception) {
        }
        if (cancelarVigilancia) {
            cancelarTrabajosYAlarmas(appCtx)
        }
    }

    fun estaVigilanciaProgramada(context: Context): Boolean {
        if (BuildConfig.ES_SERVIDOR) return false
        val scheduler = context.applicationContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
            ?: return false
        return scheduler.allPendingJobs.any { it.id == JOB_ID_VIGILANCIA_PERIODICA }
    }

    fun programarVigilanciaPeriodica(context: Context) {
        if (BuildConfig.ES_SERVIDOR) return
        val appCtx = context.applicationContext
        val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return

        if (scheduler.allPendingJobs.any { it.id == JOB_ID_VIGILANCIA_PERIODICA }) {
            return
        }

        val componente = ComponentName(appCtx, ServicioVigilanciaCliente::class.java)
        val info = JobInfo.Builder(JOB_ID_VIGILANCIA_PERIODICA, componente)
            .setPeriodic(INTERVALO_VIGILANCIA_MS)
            .setPersisted(true)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .build()
        try {
            scheduler.schedule(info)
        } catch (_: Exception) {
        }
    }

    fun programarRecuperacionRapida(context: Context, incluirAlarma: Boolean = true) {
        if (BuildConfig.ES_SERVIDOR) return
        val appCtx = context.applicationContext
        val prefs = PreferenciasSeguras(appCtx)
        if (!prefs.iniciarConSistema || !prefs.tunelClienteActivo) return

        val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
        if (scheduler != null) {
            val componente = ComponentName(appCtx, ServicioVigilanciaCliente::class.java)
            val info = JobInfo.Builder(JOB_ID_RECUPERACION_RAPIDA, componente)
                .setMinimumLatency(RETARDO_RECUPERACION_JOB_MS)
                .setOverrideDeadline(LIMITE_RECUPERACION_JOB_MS)
                .setPersisted(true)
                .build()
            try {
                scheduler.schedule(info)
            } catch (_: Exception) {
            }
        }

        if (incluirAlarma) {
            programarAlarmaRecuperacion(appCtx)
        }
    }

    fun cancelarTrabajosYAlarmas(context: Context) {
        val appCtx = context.applicationContext
        val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
        try {
            scheduler?.cancel(JOB_ID_VIGILANCIA_PERIODICA)
            scheduler?.cancel(JOB_ID_RECUPERACION_RAPIDA)
        } catch (_: Exception) {
        }
        try {
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            am?.cancel(crearPendingIntentRecuperacion(appCtx))
        } catch (_: Exception) {
        }
    }

    fun arrancarComponentesRedEnFondo(context: Context) {
        if (BuildConfig.ES_SERVIDOR) return
        val appCtx = context.applicationContext
        val prefs = PreferenciasSeguras(appCtx)
        if (!prefs.tunelClienteActivo) return

        ejecutorFondo.execute {
            if (prefs.tailscaleHabilitado || prefs.modoConexion == ModoConexion.TAILSCALE) {
                try {
                    PuenteTailscaleSigilo.consultarEstado(appCtx, iniciarSiHabilitado = true)
                } catch (_: Exception) {
                }
            }
            try {
                TunelClienteSigilo.iniciar(appCtx)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Comprueba si el dispositivo tiene una pantalla específica de «Inicio automático» del fabricante
     * (Xiaomi/HyperOS, Oppo/Realme/OnePlus, Vivo, Huawei/Honor, Samsung, Asus, etc.).
     */
    fun tieneAjustesInicioAutoFabricante(context: Context): Boolean {
        return resolverIntentInicioAutoFabricante(context) != null
    }

    /**
     * Abre la pantalla de «Inicio automático» del fabricante si está disponible, o la ficha de
     * detalles de la aplicación en Android como respaldo universal.
     */
    fun abrirAjustesInicioAuto(activity: Activity): Boolean {
        SesionBloqueo.iniciarFlujoExterno()
        val intentOem = resolverIntentInicioAutoFabricante(activity)
        if (intentOem != null) {
            try {
                activity.startActivity(intentOem)
                return true
            } catch (_: Exception) {
            }
        }
        return try {
            val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${activity.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(fallback)
            false
        } catch (_: Exception) {
            false
        }
    }

    fun resumenEstadoCliente(context: Context): String {
        if (BuildConfig.ES_SERVIDOR) return ""
        val appCtx = context.applicationContext
        val prefs = PreferenciasSeguras(appCtx)
        if (!prefs.iniciarConSistema) {
            return "Desactivado · El túnel solo se mantendrá mientras la app esté abierta."
        }
        if (!prefs.tunelClienteActivo) {
            return "En pausa · Activa «Mantener túnel cifrado» en la pestaña Conexión."
        }
        val servicio = if (ServicioInicioCliente.estaEnEjecucion()) "Servicio activo" else "Vigilancia lista"
        val watchdog = if (estaVigilanciaProgramada(appCtx)) "recuperación armada" else "programando recuperación"
        val bateriaOk = GestorPermisosAlmacenamiento.estaBateriaSinRestricciones(appCtx)
        return if (bateriaOk) {
            "$servicio · $watchdog · Batería sin restricciones ✓"
        } else {
            "$servicio · $watchdog · Recomendado: desactivar optimización de batería y permitir inicio automático del sistema."
        }
    }

    private fun intentarIniciarServicio(context: Context, origen: String): Boolean {
        ServicioInicioCliente.marcarDetencionIntencional(false)
        val intent = Intent(context, ServicioInicioCliente::class.java).apply {
            putExtra(ServicioInicioCliente.EXTRA_ORIGEN, origen)
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun programarAlarmaRecuperacion(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val disparo = SystemClock.elapsedRealtime() + RETARDO_ALARMA_RECUPERACION_MS
        val pi = crearPendingIntentRecuperacion(context)
        try {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, disparo, pi)
        } catch (_: Exception) {
        }
    }

    private fun crearPendingIntentRecuperacion(context: Context): PendingIntent {
        val intent = Intent(context, ReceptorRecuperacionCliente::class.java).apply {
            action = ACCION_RECUPERAR_CLIENTE
        }
        return PendingIntent.getBroadcast(
            context,
            REQ_ALARMA_RECUPERACION,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun resolverIntentInicioAutoFabricante(context: Context): Intent? {
        val pm = context.packageManager
        for ((pkg, cls) in INTENT_OEM_INICIO_AUTO) {
            val intent = Intent().apply {
                component = ComponentName(pkg, cls)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val resuelto = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
                } else {
                    @Suppress("DEPRECATION")
                    pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
                }
            } catch (_: Exception) {
                null
            }
            if (resuelto != null && resuelto.activityInfo?.exported != false) {
                return intent
            }
        }
        return null
    }

    private val INTENT_OEM_INICIO_AUTO = listOf(
        // Xiaomi / Redmi / POCO (MIUI & HyperOS)
        "com.miui.securitycenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity",
        // Huawei / Honor (EMUI & MagicOS)
        "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
        "com.huawei.systemmanager" to "com.huawei.systemmanager.optimize.process.ProtectActivity",
        "com.hihonor.systemmanager" to "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
        // Oppo / Realme / OnePlus (ColorOS & OxygenOS)
        "com.coloros.safecenter" to "com.coloros.safecenter.permission.startup.StartupAppListActivity",
        "com.coloros.safecenter" to "com.coloros.safecenter.startupapp.StartupAppListActivity",
        "com.oplus.safecenter" to "com.oplus.safecenter.startupapp.StartupAppListActivity",
        "com.oppo.safe" to "com.oppo.safe.permission.startup.StartupAppListActivity",
        "com.oneplus.security" to "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity",
        // Vivo / iQOO (FuntouchOS & OriginOS)
        "com.iqoo.secure" to "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity",
        "com.vivo.permissionmanager" to "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
        // Samsung (Device Care / Batería)
        "com.samsung.android.lool" to "com.samsung.android.sm.battery.ui.BatteryActivity",
        "com.samsung.android.sm_cn" to "com.samsung.android.sm.ui.ram.AutoRunActivity",
        // Asus
        "com.asus.mobilemanager" to "com.asus.mobilemanager.autostart.AutoStartActivity"
    )
}
