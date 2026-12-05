package com.ea.sigilo.sincronizacion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.job.JobParameters
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import com.ea.sigilo.ActividadPrincipal
import com.ea.sigilo.BuildConfig
import com.ea.sigilo.R
import com.ea.sigilo.datos.BaseDatosSync
import com.ea.sigilo.datos.PreferenciasSeguras
import com.ea.sigilo.red.TunelClienteSigilo
import com.ea.sigilo.seguridad.ActividadDesbloqueo
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Servicio persistente de Sigilo Cliente (`START_STICKY`, `stopWithTask="false"`).
 * Mantiene vivo el túnel cifrado (y Tailscale embebido si está activado), reacciona a cambios
 * de conectividad tras el arranque y programa recuperación automática si el gestor de apps
 * finaliza la tarea o el proceso.
 */
class ServicioInicioCliente : Service() {

    private var callbackRed: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        enEjecucion.set(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            promoverAPrimerPlanoSeguro()
        }
        registrarObservadorRed()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (BuildConfig.ES_SERVIDOR) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            promoverAPrimerPlanoSeguro()
        }

        val prefs = PreferenciasSeguras(this)
        if (!prefs.iniciarConSistema || !prefs.tunelClienteActivo) {
            detencionIntencional.set(true)
            stopSelf()
            return START_NOT_STICKY
        }

        detencionIntencional.set(false)
        enEjecucion.set(true)

        val origen = intent?.getStringExtra(EXTRA_ORIGEN) ?: "Recuperación automática"
        if (intent == null) {
            BaseDatosSync.obtener(this).registrarEvento(
                "INICIO",
                "Servicio del Cliente restaurado automáticamente por el sistema."
            )
        } else if (origen.isNotBlank() && origen != "ActividadPrincipal") {
            // El túnel y Tailscale se aseguran en segundo plano sin bloquear el hilo principal
        }

        GestorInicioAutomatico.programarVigilanciaPeriodica(this)
        CarpetasPredeterminadas.sembrar(this)
        GestorInicioAutomatico.arrancarComponentesRedEnFondo(this)
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (BuildConfig.ES_SERVIDOR) return
        val prefs = PreferenciasSeguras(this)
        if (!detencionIntencional.get() && prefs.iniciarConSistema && prefs.tunelClienteActivo) {
            BaseDatosSync.obtener(this).registrarEvento(
                "INICIO",
                "App cerrada desde recientes; recuperación automática programada."
            )
            GestorInicioAutomatico.programarVigilanciaPeriodica(this)
            GestorInicioAutomatico.programarRecuperacionRapida(this, incluirAlarma = true)
        }
    }

    override fun onDestroy() {
        enEjecucion.set(false)
        desregistrarObservadorRed()
        if (!BuildConfig.ES_SERVIDOR && !detencionIntencional.get()) {
            val prefs = PreferenciasSeguras(this)
            if (prefs.iniciarConSistema && prefs.tunelClienteActivo) {
                GestorInicioAutomatico.programarVigilanciaPeriodica(this)
                GestorInicioAutomatico.programarRecuperacionRapida(this, incluirAlarma = true)
            }
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun promoverAPrimerPlanoSeguro() {
        try {
            val notificacion = construirNotificacionDiscreta()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    ID_NOTIFICACION,
                    notificacion,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(ID_NOTIFICACION, notificacion)
            }
        } catch (_: Exception) {
            // Si Android restringe FGS en este instante, el túnel y JobScheduler siguen operando sin fallos
        }
    }

    private fun construirNotificacionDiscreta(): Notification {
        val prefs = PreferenciasSeguras(this)
        val titulo = if (prefs.camuflajeDiagnostico) "Servicio del sistema" else "Sigilo"
        val texto = if (prefs.camuflajeDiagnostico) {
            "Conexión en segundo plano activa"
        } else {
            "Túnel de respaldo activo en segundo plano"
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            if (nm != null && nm.getNotificationChannel(CANAL_ID) == null) {
                val canal = NotificationChannel(
                    CANAL_ID,
                    "Servicio en segundo plano",
                    NotificationManager.IMPORTANCE_MIN
                ).apply {
                    description = "Mantiene activo el inicio automático y la reconexión del túnel."
                    setShowBadge(false)
                    setSound(null, null)
                    enableLights(false)
                    enableVibration(false)
                }
                nm.createNotificationChannel(canal)
            }
        }

        val destino = if (prefs.tienePinConfigurado()) {
            ActividadDesbloqueo::class.java
        } else {
            ActividadPrincipal::class.java
        }
        val intentAbrir = Intent(this, destino).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val piAbrir = PendingIntent.getActivity(
            this,
            0,
            intentAbrir,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CANAL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).setPriority(Notification.PRIORITY_MIN)
        }

        return builder
            .setSmallIcon(R.drawable.ic_nube_discreta)
            .setContentTitle(titulo)
            .setContentText(texto)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(piAbrir)
            .build()
    }

    private fun registrarObservadorRed() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val prefs = PreferenciasSeguras(applicationContext)
                if (!prefs.tunelClienteActivo) return
                GestorInicioAutomatico.arrancarComponentesRedEnFondo(applicationContext)
                if (TunelClienteSigilo.estaActivo()) {
                    TunelClienteSigilo.sincronizarServidores(applicationContext)
                }
            }
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            callbackRed = cb
        } catch (_: Exception) {
        }
    }

    private fun desregistrarObservadorRed() {
        val cb = callbackRed ?: return
        callbackRed = null
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        try {
            cm.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    companion object {
        const val EXTRA_ORIGEN = "origen_inicio"
        private const val CANAL_ID = "sigilo_cliente_persistencia"
        private const val ID_NOTIFICACION = 7410

        private val enEjecucion = AtomicBoolean(false)
        private val detencionIntencional = AtomicBoolean(false)

        fun estaEnEjecucion(): Boolean = enEjecucion.get()

        fun marcarDetencionIntencional(valor: Boolean) {
            detencionIntencional.set(valor)
        }
    }
}

/**
 * Trabajo de vigilancia (`JobScheduler`) persistido entre reinicios.
 * Garantiza que Sigilo Cliente vuelva a arrancar incluso tras cierres agresivos del gestor
 * de aplicaciones o restricciones de segundo plano en Android 12–16.
 */
class ServicioVigilanciaCliente : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        if (BuildConfig.ES_SERVIDOR) {
            jobFinished(params, false)
            return false
        }
        val prefs = PreferenciasSeguras(this)
        if (!prefs.iniciarConSistema || !prefs.tunelClienteActivo) {
            GestorInicioAutomatico.cancelarTrabajosYAlarmas(this)
            jobFinished(params, false)
            return false
        }

        val origen = if (params?.jobId == GestorInicioAutomatico.JOB_ID_RECUPERACION_RAPIDA) {
            "Recuperación tras cierre"
        } else {
            "Vigilancia programada"
        }

        GestorInicioAutomatico.asegurarClienteActivo(
            context = applicationContext,
            origen = origen,
            forzarServicioPrimerPlano = false
        )
        jobFinished(params, false)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        return !BuildConfig.ES_SERVIDOR && PreferenciasSeguras(this).let {
            it.iniciarConSistema && it.tunelClienteActivo
        }
    }
}

/**
 * Receptor interno no exportado invocado por `AlarmManager` tras un cierre desde recientes
 * o una terminación inesperada del servicio.
 */
class ReceptorRecuperacionCliente : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (BuildConfig.ES_SERVIDOR) return
        if (intent?.action != GestorInicioAutomatico.ACCION_RECUPERAR_CLIENTE) return
        GestorInicioAutomatico.alRecibirEventoSistema(context, "Recuperación automática")
    }
}
