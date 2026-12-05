package com.ea.sigilo

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.AnimationUtils
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.widget.ViewFlipper
import kotlin.math.abs
import com.ea.sigilo.datos.BaseDatosSync
import com.ea.sigilo.datos.CarpetaSincronizacion
import com.ea.sigilo.datos.DispositivoConfianza
import com.ea.sigilo.datos.ModoConexion
import com.ea.sigilo.datos.PeerTailscale
import com.ea.sigilo.datos.PreferenciasSeguras
import com.ea.sigilo.datos.RolRemoto
import com.ea.sigilo.datos.ServidorDescubiertoLocal
import com.ea.sigilo.datos.SesionBloqueo
import com.ea.sigilo.red.ActividadDetalleCliente
import com.ea.sigilo.red.ActividadEscanerQr
import com.ea.sigilo.red.ActividadMapaCliente
import com.ea.sigilo.red.ApiTailscaleServidor
import com.ea.sigilo.red.CacheStreamServidor
import com.ea.sigilo.red.ClienteSigilo
import com.ea.sigilo.red.ComprobadorActualizaciones
import com.ea.sigilo.red.DescubrimientoLocalSigilo
import com.ea.sigilo.red.EstadoTailscale
import com.ea.sigilo.red.GestorVinculacion
import com.ea.sigilo.red.InfoActualizacion
import com.ea.sigilo.red.ProtocoloWan
import com.ea.sigilo.red.ProveedorQrServidor
import com.ea.sigilo.red.PuenteTailscaleSigilo
import com.ea.sigilo.red.QrVinculacion
import com.ea.sigilo.red.ResultadoApiTailscale
import com.ea.sigilo.red.ServidorSigilo
import com.ea.sigilo.red.TunelClienteSigilo
import com.ea.sigilo.seguridad.ActividadDesbloqueo
import com.ea.sigilo.seguridad.CamuflajeDiagnostico
import com.ea.sigilo.seguridad.GestorPermisosAlmacenamiento
import com.ea.sigilo.seguridad.GestorRespaldoServidor
import com.ea.sigilo.seguridad.GestorVisibilidad
import com.ea.sigilo.sincronizacion.CarpetasPredeterminadas
import com.ea.sigilo.sincronizacion.ExploradorSaf
import com.ea.sigilo.sincronizacion.GestorInicioAutomatico
import com.ea.sigilo.sincronizacion.MotorSincronizacion
import com.ea.sigilo.sincronizacion.ServicioInicioCliente
import com.ea.sigilo.sincronizacion.ServicioRegistroNotificaciones
import com.ea.sigilo.widget.WidgetServidorHosts
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Pantalla principal de Sigilo. Se adapta automáticamente al APK instalado:
 * - Sigilo Cliente (violeta): estado en vivo del Servidor (esfera verde/roja y última conexión),
 *   carpetas locales autorizadas, validación de permisos y batería, vinculación por IP/puerto/QR,
 *   actualizaciones y ajustes.
 * - Sigilo Servidor (verde esmeralda): puerto TCP configurable, detección/edición de IP pública o DDNS,
 *   generación de código y QR, lista de Clientes en línea con acceso al panel de detalle de cada Cliente,
 *   explorador de carpetas autorizadas, subida directa de archivos y widget «Hosts en línea».
 */
class ActividadPrincipal : Activity() {

    private lateinit var prefs: PreferenciasSeguras
    private lateinit var db: BaseDatosSync
    private val esServidor: Boolean get() = BuildConfig.ES_SERVIDOR

    private val ejecutor = Executors.newCachedThreadPool()
    private val handler = Handler(Looper.getMainLooper())
    private var pestanaActual: Int = TAB_CARPETAS

    // Camuflaje diagnóstico (Cliente)
    private var camuflajeReveladoTemporal: Boolean = false
    private var revelandoPorPulsacionLarga: Boolean = false
    private val runnableRevelarCamuflaje = Runnable {
        if (revelandoPorPulsacionLarga) {
            revelandoPorPulsacionLarga = false
            camuflajeReveladoTemporal = true
            zonaDesbloqueoCamuflaje.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            aplicarCamuflajeSiCorresponde()
            Toast.makeText(this, "Interfaz revelada temporalmente.", Toast.LENGTH_SHORT).show()
        }
    }

    // Cabecera y progreso persistente
    private lateinit var contenedorRaizApp: View
    private lateinit var raizPrincipal: View
    private lateinit var capaCamuflajeDiagnostico: View
    private lateinit var zonaDesbloqueoCamuflaje: View
    private lateinit var chipLogoCabecera: View
    private lateinit var imgLogoCabecera: ImageView
    private lateinit var txtTituloCabecera: TextView
    private lateinit var txtSubtituloCabecera: TextView
    private lateinit var btnBloquearAhora: Button
    private lateinit var tarjetaProgresoSync: View
    private lateinit var txtProgresoDetalle: TextView
    private lateinit var txtProgresoArchivo: TextView
    private lateinit var txtProgresoPorcentaje: TextView
    private lateinit var barraProgresoSync: ProgressBar
    private lateinit var btnCancelarSync: Button

    // Paneles
    private lateinit var panelCarpetas: View
    private lateinit var panelRed: View
    private lateinit var panelSeguridad: View

    // Navegación inferior
    private lateinit var barraInferiorNav: View
    private lateinit var tabCarpetas: TextView
    private lateinit var tabClientesServidor: TextView
    private lateinit var tabRed: TextView
    private lateinit var tabSeguridad: TextView

    // Panel 1: Carpetas autorizadas y estado (Cliente)
    private lateinit var indicadorHeroCliente: View
    private lateinit var txtResumenRed: TextView
    private lateinit var txtUltimaVezHeroCliente: TextView
    private lateinit var txtResumenSync: TextView
    private lateinit var txtAnilloCarpetas: TextView
    private lateinit var btnSincronizarTodo: Button
    private lateinit var btnAnadirCarpeta: Button
    private lateinit var tarjetaPermisosAgrupados: View
    private lateinit var tarjetaPermisoAlmacenamiento: View
    private lateinit var tarjetaBateriaSinRestricciones: View
    private lateinit var tarjetaPermisoUbicacion: View
    private lateinit var tarjetaPermisoNotificaciones: View
    private lateinit var txtContadorCarpetas: TextView
    private lateinit var txtSinCarpetas: TextView
    private lateinit var contenedorCarpetas: LinearLayout
    private lateinit var seccionDirectoriosLocales: View

    // Panel 2: Conexión Internet / Clientes
    private lateinit var tarjetaHeroServidor: View
    private lateinit var txtResumenServidorClientes: TextView
    private lateinit var txtResumenServidorSync: TextView
    private lateinit var txtAnilloClientesServidor: TextView
    private lateinit var btnSincronizarServidorGlobal: Button
    private lateinit var btnMapaGlobalServidor: Button
    private lateinit var tarjetaPermisoAlmacenamientoServidor: View
    private lateinit var tarjetaConfigRed: View
    private lateinit var tarjetaDispositivosVinculados: View
    private lateinit var tarjetaAyudaVinculacion: View
    private lateinit var chipRedLocal: View
    private lateinit var imgRedLocal: ImageView
    private lateinit var txtTituloDispositivoRed: TextView
    private lateinit var txtInfoDispositivoLocal: TextView
    private lateinit var edtNombreDispositivo: EditText
    private lateinit var btnGuardarNombreDispositivo: Button
    private lateinit var swServicioRedActivo: Switch
    private lateinit var btnModoTailscale: Button
    private lateinit var btnModoLocal: Button
    private lateinit var txtEstadoBateriaRed: TextView
    private lateinit var btnValidarBateriaRed: Button

    // Controles Servidor
    private lateinit var seccionControlesServidor: View
    private lateinit var bloqueTailscaleServidor: View
    private lateinit var contenedorTailscaleConectadoServidor: View
    private lateinit var txtEstadoTailscaleServidor: TextView
    private lateinit var txtDetalleOAuthConectadoServidor: TextView
    private lateinit var contenedorLoginTailscaleServidor: View
    private lateinit var tabLoginTailscaleCuenta: TextView
    private lateinit var tabLoginTailscaleOAuth: TextView
    private lateinit var txtIndicadorSwipeTailscale: TextView
    private lateinit var flipperLoginTailscaleServidor: ViewFlipper
    private lateinit var txtEstadoTailscaleLoginServidor: TextView
    private lateinit var edtTailscaleHostnameServidor: EditText
    private lateinit var edtTailscaleAuthKeyServidor: EditText
    private lateinit var btnConectarTailscaleServidor: Button
    private lateinit var btnCerrarSesionTailscaleServidor: Button
    private lateinit var btnAbrirLoginTailscaleServidor: Button
    private lateinit var btnAbrirAdminTailscale: Button
    private lateinit var btnAbrirConsolaOAuthTailscale: Button
    private lateinit var btnCopiarTagAclTailscale: Button
    private lateinit var edtTailscaleOAuthClientIdServidor: EditText
    private lateinit var btnPegarOAuthClientId: Button
    private lateinit var edtTailscaleOAuthClientSecretServidor: EditText
    private lateinit var btnPegarOAuthClientSecret: Button
    private lateinit var edtTailscaleOAuthTagServidor: EditText
    private lateinit var btnGuardarOAuthTailscaleServidor: Button
    private lateinit var btnBorrarOAuthTailscaleServidor: Button
    private lateinit var txtEstadoOAuthTailscaleServidor: TextView
    private lateinit var bloquePuertoServidor: View
    private lateinit var edtPuertoServidor: EditText
    private lateinit var btnAplicarRedServidor: Button
    private lateinit var txtHintPortForward: TextView
    private lateinit var txtCarpetaRecepcion: TextView
    private lateinit var txtInfoCacheStream: TextView
    private lateinit var btnVaciarCacheStream: Button
    private lateinit var cajaCodigoVinculacion: View
    private lateinit var txtCodigoVinculacion: TextView
    private lateinit var txtExpiraCodigo: TextView
    private lateinit var contenedorQrVinculacion: View
    private lateinit var imgQrVinculacion: ImageView
    private lateinit var txtAvisoQrVinculacion: TextView
    private lateinit var filaAccionesEnlaceDespliegue: View
    private lateinit var btnCopiarEnlaceDespliegue: Button
    private lateinit var btnCompartirEnlaceDespliegue: Button
    private lateinit var btnGenerarEnlaceRemoto: Button

    // Controles Cliente (Tailscale y Wi-Fi local)
    private lateinit var tarjetaConectarServidorCliente: View
    private lateinit var txtTituloConectarCliente: TextView
    private lateinit var txtEstadoTunelCliente: TextView
    private lateinit var bloqueDescubrimientoLocalCliente: View
    private lateinit var btnBuscarServidoresLocales: Button
    private lateinit var txtEstadoDescubrimientoLocal: TextView
    private lateinit var contenedorServidoresLocales: LinearLayout
    private lateinit var bloqueTailscaleCliente: View
    private lateinit var contenedorTailscaleConectadoCliente: View
    private lateinit var txtEstadoTailscaleCliente: TextView
    private lateinit var contenedorLoginTailscaleCliente: View
    private lateinit var tabLoginTailscaleClienteWeb: TextView
    private lateinit var tabLoginTailscaleClienteToken: TextView
    private lateinit var txtIndicadorSwipeTailscaleCliente: TextView
    private lateinit var flipperLoginTailscaleCliente: ViewFlipper
    private lateinit var txtEstadoTailscaleLoginCliente: TextView
    private lateinit var txtEstadoTailscaleTokenCliente: TextView
    private lateinit var edtTailscaleHostnameCliente: EditText
    private lateinit var edtTailscaleAuthKeyCliente: EditText
    private lateinit var btnPegarAuthKeyCliente: Button
    private lateinit var btnConectarTailscaleCliente: Button
    private lateinit var btnConectarTokenTailscaleCliente: Button
    private lateinit var btnCerrarSesionTailscaleCliente: Button
    private lateinit var btnAbrirLoginTailscaleCliente: Button
    private lateinit var txtEstadoPeersTailscale: TextView
    private lateinit var contenedorPeersTailscale: LinearLayout
    private lateinit var bloqueFormularioVinculacionCliente: View
    private lateinit var edtIpPublicaServidor: EditText
    private lateinit var edtPuertoRemotoServidor: EditText
    private lateinit var edtCodigoVinculacionCliente: EditText
    private lateinit var btnConectarServidorDirecto: Button
    private lateinit var btnEscanearQr: Button
    private lateinit var btnPegarEnlaceDespliegueCliente: Button

    // Lista dispositivos vinculados y ayuda
    private lateinit var txtTituloConfianza: TextView
    private lateinit var txtContadorConfianza: TextView
    private lateinit var txtSinConfianza: TextView
    private lateinit var contenedorConfianza: LinearLayout
    private lateinit var txtAyudaVinculacion: TextView

    // Panel 3: Ajustes
    private lateinit var chipRolDispositivo: View
    private lateinit var imgRolDispositivo: ImageView
    private lateinit var txtRolActualDispositivo: TextView
    private lateinit var txtVersionAppActual: TextView
    private lateinit var txtEstadoActualizacion: TextView
    private lateinit var btnComprobarActualizaciones: Button
    private lateinit var btnAbrirPlayProtect: Button
    private lateinit var tarjetaCarpetasRecomendadas: View
    private lateinit var txtEstadoCarpetasRecomendadas: TextView
    private lateinit var btnRestaurarCarpetasRecomendadas: Button
    private lateinit var tarjetaWidgetServidor: View
    private lateinit var txtEstadoWidgetServidor: TextView
    private lateinit var btnFijarWidgetServidor: Button
    private lateinit var tarjetaRespaldoServidor: View
    private lateinit var btnExportarRespaldoServidor: Button
    private lateinit var btnRestaurarRespaldoServidor: Button
    private lateinit var tarjetaPinSeguridad: View
    private lateinit var txtEstadoPin: TextView
    private lateinit var btnConfigurarPin: Button
    private lateinit var btnEliminarPin: Button
    private lateinit var tarjetaOcultacionWidget: View
    private lateinit var txtEstadoWidgets: TextView
    private lateinit var btnFijarWidget: Button
    private lateinit var swOcultarIcono: Switch
    private lateinit var swCamuflajeDiagnostico: Switch
    private lateinit var tarjetaPreferenciasCliente: View
    private lateinit var swSoloWifi: Switch
    private lateinit var swIniciarSistema: Switch
    private lateinit var txtEstadoInicioAuto: TextView
    private lateinit var btnAjustesInicioAutoFabricante: Button
    private lateinit var btnAlternarUbicacionCliente: Button
    private lateinit var txtEstadoUbicacionCliente: TextView
    private lateinit var btnPermisoUbicacionFondo: Button
    private lateinit var txtEstadoNotificacionesCliente: TextView
    private lateinit var btnConcederAccesoNotificaciones: Button
    private lateinit var btnAjustesRestringidosNotificaciones: Button
    private lateinit var btnAlternarNotificacionesCliente: Button
    private lateinit var btnLimpiarNotificacionesCliente: Button
    private lateinit var swBloquearCapturas: Switch
    private lateinit var tarjetaActividadReciente: View
    private lateinit var btnExportarHistorial: TextView
    private lateinit var btnLimpiarHistorial: TextView
    private lateinit var scrollHistorialEventos: android.widget.ScrollView
    private lateinit var txtHistorialEventos: TextView

    private var ignorandoSwitches: Boolean = false
    private var ultimoCodigoQrGenerado: String = ""
    private var authKeyEfimeraQrActual: String = ""
    private var codigoParaAuthKeyQr: String = ""
    @Volatile
    private var consultandoTailscale: Boolean = false
    private var ultimaFirmaPeersTailscale: String = ""

    // Gesto horizontal (swipe) en la caja de login Tailscale del Servidor
    private lateinit var detectorSwipeLoginTailscale: GestureDetector
    private var rastreandoSwipeLogin: Boolean = false
    private var swipeHorizontalLoginDetectado: Boolean = false
    private var cambioLoginPorFling: Boolean = false
    private var inicioSwipeLoginX: Float = 0f
    private var inicioSwipeLoginY: Float = 0f

    private data class VinculacionTailscalePendiente(
        val hostTailscale: String,
        val puerto: Int,
        val codigo: String,
        val creadaEnMs: Long = System.currentTimeMillis()
    )

    private var vinculacionTailscalePendiente: VinculacionTailscalePendiente? = null
    private var completandoVinculacionPendiente: Boolean = false
    private var contrasenaExportarRespaldoPendiente: String = ""

    private val receptorActualizaciones = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                MotorSincronizacion.ACCION_PROGRESO_SYNC -> actualizarBarraProgreso()
                MotorSincronizacion.ACCION_ACTUALIZAR_UI -> refrescarTodaLaInterfaz()
            }
        }
    }

    private val refrescoPeriodico = object : Runnable {
        override fun run() {
            actualizarEstadoCodigoVinculacion()
            if (esServidor) {
                actualizarInfoDispositivoLocal()
                actualizarInfoCacheStream()
                refrescarListaConfianza()
                actualizarResumenHeroServidor()
                if (prefs.modoConexion == ModoConexion.TAILSCALE || prefs.tailscaleHabilitado) {
                    sondearEstadoTailscaleAsync(iniciarSiHabilitado = false)
                }
            } else {
                actualizarInfoDispositivoLocal()
                refrescarListaConfianza()
                actualizarResumenHeroCliente()
                if (prefs.modoConexion == ModoConexion.TAILSCALE || prefs.tailscaleHabilitado) {
                    sondearEstadoTailscaleAsync(iniciarSiHabilitado = false)
                }
            }
            handler.postDelayed(this, 1_500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = PreferenciasSeguras(this)
        db = BaseDatosSync.obtener(this)

        if (esServidor) {
            setTheme(R.style.Tema_Servidor)
        }
        super.onCreate(savedInstanceState)

        if (!esServidor && prefs.bloquearCapturas) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        actualizarExclusionRecientes()

        if (!esServidor) {
            capturarDeepLinkDespliegue(intent)
        }

        if (!esServidor && prefs.tienePinConfigurado() && !SesionBloqueo.estaDesbloqueada()) {
            abrirPantallaDesbloqueo()
            return
        }

        setContentView(R.layout.actividad_principal)
        enlazarVistas()
        aplicarEstilosSegunRol()
        aplicarWindowInsets()
        configurarEventos()
        cargarValoresIniciales()

        if (esServidor) {
            if (prefs.tailscaleHabilitado) {
                sondearEstadoTailscaleAsync(iniciarSiHabilitado = true)
            }
            if (prefs.servidorActivo) {
                ServidorSigilo.iniciar(this)
            }
        } else {
            if (prefs.tailscaleHabilitado) {
                sondearEstadoTailscaleAsync(iniciarSiHabilitado = true)
            }
            if (prefs.tunelClienteActivo) {
                TunelClienteSigilo.iniciar(this)
                if (prefs.iniciarConSistema) {
                    GestorInicioAutomatico.asegurarClienteActivo(
                        this,
                        "ActividadPrincipal",
                        forzarServicioPrimerPlano = true
                    )
                }
            }
        }

        val tabSolicitada = intent?.getIntExtra(EXTRA_TAB_INICIAL, -1) ?: -1
        val tabInicial = if (esServidor) {
            when (tabSolicitada) {
                TAB_CLIENTES_SERVIDOR, TAB_RED, TAB_SEGURIDAD -> tabSolicitada
                else -> TAB_CLIENTES_SERVIDOR
            }
        } else {
            when (tabSolicitada) {
                TAB_CARPETAS, TAB_RED, TAB_SEGURIDAD -> tabSolicitada
                else -> TAB_CARPETAS
            }
        }
        seleccionarPestana(tabInicial)
        if (!esServidor) {
            // Carpetas de WhatsApp/Business presentes en el teléfono, antes de pintar la lista.
            CarpetasPredeterminadas.sembrar(this)
        }
        refrescarTodaLaInterfaz()
        if (!esServidor) {
            consumirUriDesplieguePendienteSiExiste()
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (!esServidor) {
            capturarDeepLinkDespliegue(intent)
        }
        val tabSolicitada = intent?.getIntExtra(EXTRA_TAB_INICIAL, -1) ?: -1
        if (esServidor && (tabSolicitada == TAB_CLIENTES_SERVIDOR || tabSolicitada == TAB_RED || tabSolicitada == TAB_SEGURIDAD)) {
            seleccionarPestana(tabSolicitada)
        } else if (!esServidor && (tabSolicitada == TAB_CARPETAS || tabSolicitada == TAB_RED || tabSolicitada == TAB_SEGURIDAD)) {
            seleccionarPestana(tabSolicitada)
        }
        if (!esServidor && (!prefs.tienePinConfigurado() || SesionBloqueo.estaDesbloqueada())) {
            consumirUriDesplieguePendienteSiExiste()
        }
    }

    override fun onStart() {
        super.onStart()
        val filtro = IntentFilter().apply {
            addAction(MotorSincronizacion.ACCION_ACTUALIZAR_UI)
            addAction(MotorSincronizacion.ACCION_PROGRESO_SYNC)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receptorActualizaciones, filtro, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(receptorActualizaciones, filtro)
        }
    }

    override fun onStop() {
        try {
            unregisterReceiver(receptorActualizaciones)
        } catch (_: Exception) {
        }
        revelandoPorPulsacionLarga = false
        handler.removeCallbacks(runnableRevelarCamuflaje)
        handler.removeCallbacks(refrescoPeriodico)
        CamuflajeDiagnostico.detenerConsola()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        val veniaDeFlujoExterno = SesionBloqueo.estaEnFlujoExterno()
        if (veniaDeFlujoExterno) {
            SesionBloqueo.finalizarFlujoExterno()
        }
        if (!esServidor) {
            capturarDeepLinkDespliegue(intent)
        }

        if (!esServidor && prefs.tienePinConfigurado() && !SesionBloqueo.estaDesbloqueada()) {
            abrirPantallaDesbloqueo()
            return
        }
        if (esServidor && prefs.servidorActivo && !ServidorSigilo.estaActivo()) {
            ServidorSigilo.iniciar(this)
        } else if (!esServidor && prefs.tunelClienteActivo) {
            if (!TunelClienteSigilo.estaActivo()) {
                TunelClienteSigilo.iniciar(this)
            }
            if (prefs.iniciarConSistema && !ServicioInicioCliente.estaEnEjecucion()) {
                GestorInicioAutomatico.asegurarClienteActivo(
                    this,
                    "ActividadPrincipal",
                    forzarServicioPrimerPlano = true
                )
            }
        }

        if (!veniaDeFlujoExterno) {
            camuflajeReveladoTemporal = false
        }
        actualizarExclusionRecientes()
        if (!esServidor) {
            // Al volver a la app puede haberse concedido el acceso a archivos: se reintenta el alta.
            CarpetasPredeterminadas.sembrar(this)
        }
        refrescarTodaLaInterfaz()
        if (!esServidor) {
            consumirUriDesplieguePendienteSiExiste()
            if (vinculacionTailscalePendiente != null) {
                sondearEstadoTailscaleAsync(iniciarSiHabilitado = false)
            }
        }
        handler.removeCallbacks(refrescoPeriodico)
        handler.post(refrescoPeriodico)
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        SesionBloqueo.registrarActividad()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (estaCamuflajeBloqueando()) {
            val dentroZona = estaDentroDeVista(zonaDesbloqueoCamuflaje, ev)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (dentroZona) {
                        revelandoPorPulsacionLarga = true
                        handler.removeCallbacks(runnableRevelarCamuflaje)
                        handler.postDelayed(runnableRevelarCamuflaje, 3_000L)
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (revelandoPorPulsacionLarga && !dentroZona) {
                        revelandoPorPulsacionLarga = false
                        handler.removeCallbacks(runnableRevelarCamuflaje)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    revelandoPorPulsacionLarga = false
                    handler.removeCallbacks(runnableRevelarCamuflaje)
                }
            }
            return true
        }
        val contenedorLoginActivo: View? = when {
            esServidor &&
                ::contenedorLoginTailscaleServidor.isInitialized &&
                bloqueTailscaleServidor.visibility == View.VISIBLE &&
                contenedorLoginTailscaleServidor.visibility == View.VISIBLE -> contenedorLoginTailscaleServidor
            !esServidor &&
                ::contenedorLoginTailscaleCliente.isInitialized &&
                bloqueTailscaleCliente.visibility == View.VISIBLE &&
                contenedorLoginTailscaleCliente.visibility == View.VISIBLE -> contenedorLoginTailscaleCliente
            else -> null
        }
        if (contenedorLoginActivo != null) {
            val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
            val umbralDistancia = (44f * resources.displayMetrics.density)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    rastreandoSwipeLogin = estaDentroDeVista(contenedorLoginActivo, ev)
                    swipeHorizontalLoginDetectado = false
                    cambioLoginPorFling = false
                    if (rastreandoSwipeLogin) {
                        inicioSwipeLoginX = ev.rawX
                        inicioSwipeLoginY = ev.rawY
                        detectorSwipeLoginTailscale.onTouchEvent(ev)
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (rastreandoSwipeLogin) {
                        detectorSwipeLoginTailscale.onTouchEvent(ev)
                        val dx = ev.rawX - inicioSwipeLoginX
                        val dy = ev.rawY - inicioSwipeLoginY
                        if (!swipeHorizontalLoginDetectado &&
                            abs(dx) > touchSlop &&
                            abs(dx) > abs(dy) * 1.35f
                        ) {
                            swipeHorizontalLoginDetectado = true
                            contenedorLoginActivo.parent?.requestDisallowInterceptTouchEvent(true)
                            val cancelar = MotionEvent.obtain(ev)
                            cancelar.action = MotionEvent.ACTION_CANCEL
                            super.dispatchTouchEvent(cancelar)
                            cancelar.recycle()
                        }
                        if (swipeHorizontalLoginDetectado) {
                            return true
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (rastreandoSwipeLogin) {
                        detectorSwipeLoginTailscale.onTouchEvent(ev)
                        val fueSwipe = swipeHorizontalLoginDetectado
                        val dx = ev.rawX - inicioSwipeLoginX
                        rastreandoSwipeLogin = false
                        swipeHorizontalLoginDetectado = false
                        contenedorLoginActivo.parent?.requestDisallowInterceptTouchEvent(false)
                        if (fueSwipe) {
                            if (ev.actionMasked == MotionEvent.ACTION_UP &&
                                !cambioLoginPorFling &&
                                abs(dx) >= umbralDistancia
                            ) {
                                cambiarPaginaLoginTailscalePorSwipe(dx < 0)
                            }
                            cambioLoginPorFling = false
                            return true
                        }
                        cambioLoginPorFling = false
                    }
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onDestroy() {
        CamuflajeDiagnostico.detenerConsola()
        handler.removeCallbacksAndMessages(null)
        ejecutor.shutdownNow()
        super.onDestroy()
    }

    @Deprecated("Resultado de Activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) {
            if (requestCode == REQ_EXPORTAR_RESPALDO_SERVIDOR) {
                contrasenaExportarRespaldoPendiente = ""
            }
            return
        }

        when (requestCode) {
            REQ_ELEGIR_CARPETA_LOCAL -> {
                val treeUri = data.data ?: return
                tomarPermisoPersistenteSaf(treeUri)
                val nombre = ExploradorSaf.obtenerNombreCarpeta(this, treeUri)
                val remoto = ExploradorSaf.sugerirNombreRemoto(nombre)
                val id = db.insertarOActualizarCarpeta(
                    CarpetaSincronizacion(
                        uriArbol = treeUri.toString(),
                        nombreMostrar = nombre,
                        carpetaRemota = remoto,
                        incluirSubcarpetas = true,
                        modoCaliente = true,
                        activa = true
                    )
                )
                db.registrarEvento("CARPETA", "Autorizada carpeta local «$nombre» (destino: $remoto, id=$id).")
                refrescarTodaLaInterfaz()
                Toast.makeText(this, "Carpeta «$nombre» autorizada.", Toast.LENGTH_SHORT).show()
            }
            REQ_ELEGIR_CARPETA_RECEPCION -> {
                val treeUri = data.data ?: return
                tomarPermisoPersistenteSaf(treeUri)
                val nombre = ExploradorSaf.obtenerNombreCarpeta(this, treeUri)
                prefs.uriCarpetaRecepcion = treeUri.toString()
                prefs.nombreCarpetaRecepcion = nombre
                db.registrarEvento("SERVIDOR", "Carpeta de recepción cambiada a «$nombre».")
                refrescarTodaLaInterfaz()
                Toast.makeText(this, "Carpeta de recepción: $nombre", Toast.LENGTH_SHORT).show()
            }
            REQ_ESCANEAR_QR -> {
                val datos = com.ea.sigilo.red.DatosQrVinculacion(
                    host = data.getStringExtra(ActividadEscanerQr.EXTRA_HOST).orEmpty(),
                    puerto = data.getIntExtra(ActividadEscanerQr.EXTRA_PUERTO, PreferenciasSeguras.PUERTO_DEFECTO_WAN),
                    codigo = data.getStringExtra(ActividadEscanerQr.EXTRA_CODIGO).orEmpty(),
                    nombre = "Servidor Sigilo",
                    ipTailscale = data.getStringExtra(ActividadEscanerQr.EXTRA_TAILSCALE_IP).orEmpty(),
                    authKeyTailscale = data.getStringExtra(ActividadEscanerQr.EXTRA_TAILSCALE_AUTH_KEY).orEmpty()
                )
                procesarDatosVinculacion(datos)
            }
            REQ_EXPORTAR_LOG -> {
                val uri = data.data ?: return
                exportarLogEnUri(uri)
            }
            REQ_EXPORTAR_RESPALDO_SERVIDOR -> {
                val uri = data.data ?: run {
                    contrasenaExportarRespaldoPendiente = ""
                    return
                }
                val pass = contrasenaExportarRespaldoPendiente
                contrasenaExportarRespaldoPendiente = ""
                if (pass.length >= 6) {
                    exportarRespaldoServidorEnUri(uri, pass)
                }
            }
            REQ_IMPORTAR_RESPALDO_SERVIDOR -> {
                val uri = data.data ?: return
                mostrarDialogoContrasenaRestaurarServidor(uri)
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISO_CAMARA) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                abrirEscanerQr()
            } else {
                Toast.makeText(this, "Se necesita permiso de cámara para escanear el QR.", Toast.LENGTH_LONG).show()
            }
        } else if (requestCode == REQ_PERMISO_UBICACION) {
            val concedido = grantResults.any { it == PackageManager.PERMISSION_GRANTED }
            if (concedido) {
                prefs.compartirUbicacionConServidor = true
                Toast.makeText(
                    this,
                    "Permiso de ubicación concedido. Para localizar con la app cerrada, elige «Permitir todo el tiempo» en Ajustes.",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                Toast.makeText(
                    this,
                    "Permiso de ubicación no concedido. Puedes reintentar o pulsar «Desactivar localización».",
                    Toast.LENGTH_LONG
                ).show()
            }
            actualizarEstadoUbicacionCliente()
            actualizarVisibilidadPermisosAgrupados()
        } else if (requestCode == GestorPermisosAlmacenamiento.REQ_PERMISOS_ALMACENAMIENTO) {
            refrescarTodaLaInterfaz()
        }
    }

    private fun enlazarVistas() {
        contenedorRaizApp = findViewById(R.id.contenedorRaizApp)
        raizPrincipal = findViewById(R.id.raizPrincipal)
        capaCamuflajeDiagnostico = findViewById(R.id.capaCamuflajeDiagnostico)
        zonaDesbloqueoCamuflaje = findViewById(R.id.zonaDesbloqueoCamuflaje)
        chipLogoCabecera = findViewById(R.id.chipLogoCabecera)
        imgLogoCabecera = findViewById(R.id.imgLogoCabecera)
        txtTituloCabecera = findViewById(R.id.txtTituloCabecera)
        txtSubtituloCabecera = findViewById(R.id.txtSubtituloCabecera)
        btnBloquearAhora = findViewById(R.id.btnBloquearAhora)

        tarjetaProgresoSync = findViewById(R.id.tarjetaProgresoSync)
        txtProgresoDetalle = findViewById(R.id.txtProgresoDetalle)
        txtProgresoArchivo = findViewById(R.id.txtProgresoArchivo)
        txtProgresoPorcentaje = findViewById(R.id.txtProgresoPorcentaje)
        barraProgresoSync = findViewById(R.id.barraProgresoSync)
        btnCancelarSync = findViewById(R.id.btnCancelarSync)

        panelCarpetas = findViewById(R.id.panelCarpetas)
        panelRed = findViewById(R.id.panelRed)
        panelSeguridad = findViewById(R.id.panelSeguridad)

        barraInferiorNav = findViewById(R.id.barraInferiorNav)
        tabCarpetas = findViewById(R.id.tabCarpetas)
        tabClientesServidor = findViewById(R.id.tabClientesServidor)
        tabRed = findViewById(R.id.tabRed)
        tabSeguridad = findViewById(R.id.tabSeguridad)

        indicadorHeroCliente = findViewById(R.id.indicadorHeroCliente)
        txtResumenRed = findViewById(R.id.txtResumenRed)
        txtUltimaVezHeroCliente = findViewById(R.id.txtUltimaVezHeroCliente)
        txtResumenSync = findViewById(R.id.txtResumenSync)
        txtAnilloCarpetas = findViewById(R.id.txtAnilloCarpetas)
        btnSincronizarTodo = findViewById(R.id.btnSincronizarTodo)
        btnAnadirCarpeta = findViewById(R.id.btnAnadirCarpeta)
        tarjetaPermisoAlmacenamiento = findViewById(R.id.tarjetaPermisoAlmacenamiento)
        tarjetaPermisosAgrupados = findViewById(R.id.tarjetaPermisosAgrupados)
        tarjetaBateriaSinRestricciones = findViewById(R.id.tarjetaBateriaSinRestricciones)
        tarjetaPermisoUbicacion = findViewById(R.id.tarjetaPermisoUbicacion)
        tarjetaPermisoNotificaciones = findViewById(R.id.tarjetaPermisoNotificaciones)
        txtContadorCarpetas = findViewById(R.id.txtContadorCarpetas)
        txtSinCarpetas = findViewById(R.id.txtSinCarpetas)
        contenedorCarpetas = findViewById(R.id.contenedorCarpetas)
        seccionDirectoriosLocales = findViewById(R.id.seccionDirectoriosLocales)

        tarjetaHeroServidor = findViewById(R.id.tarjetaHeroServidor)
        txtResumenServidorClientes = findViewById(R.id.txtResumenServidorClientes)
        txtResumenServidorSync = findViewById(R.id.txtResumenServidorSync)
        txtAnilloClientesServidor = findViewById(R.id.txtAnilloClientesServidor)
        btnSincronizarServidorGlobal = findViewById(R.id.btnSincronizarServidorGlobal)
        btnMapaGlobalServidor = findViewById(R.id.btnMapaGlobalServidor)
        tarjetaPermisoAlmacenamientoServidor = findViewById(R.id.tarjetaPermisoAlmacenamientoServidor)
        tarjetaConfigRed = findViewById(R.id.tarjetaConfigRed)
        tarjetaDispositivosVinculados = findViewById(R.id.tarjetaDispositivosVinculados)
        tarjetaAyudaVinculacion = findViewById(R.id.tarjetaAyudaVinculacion)
        chipRedLocal = findViewById(R.id.chipRedLocal)
        imgRedLocal = findViewById(R.id.imgRedLocal)
        txtTituloDispositivoRed = findViewById(R.id.txtTituloDispositivoRed)
        txtInfoDispositivoLocal = findViewById(R.id.txtInfoDispositivoLocal)
        edtNombreDispositivo = findViewById(R.id.edtNombreDispositivo)
        btnGuardarNombreDispositivo = findViewById(R.id.btnGuardarNombreDispositivo)
        swServicioRedActivo = findViewById(R.id.swServicioRedActivo)
        btnModoTailscale = findViewById(R.id.btnModoTailscale)
        btnModoLocal = findViewById(R.id.btnModoLocal)
        txtEstadoBateriaRed = findViewById(R.id.txtEstadoBateriaRed)
        btnValidarBateriaRed = findViewById(R.id.btnValidarBateriaRed)

        seccionControlesServidor = findViewById(R.id.seccionControlesServidor)
        bloqueTailscaleServidor = findViewById(R.id.bloqueTailscaleServidor)
        contenedorTailscaleConectadoServidor = findViewById(R.id.contenedorTailscaleConectadoServidor)
        txtEstadoTailscaleServidor = findViewById(R.id.txtEstadoTailscaleServidor)
        txtDetalleOAuthConectadoServidor = findViewById(R.id.txtDetalleOAuthConectadoServidor)
        contenedorLoginTailscaleServidor = findViewById(R.id.contenedorLoginTailscaleServidor)
        tabLoginTailscaleCuenta = findViewById(R.id.tabLoginTailscaleCuenta)
        tabLoginTailscaleOAuth = findViewById(R.id.tabLoginTailscaleOAuth)
        txtIndicadorSwipeTailscale = findViewById(R.id.txtIndicadorSwipeTailscale)
        flipperLoginTailscaleServidor = findViewById(R.id.flipperLoginTailscaleServidor)
        txtEstadoTailscaleLoginServidor = findViewById(R.id.txtEstadoTailscaleLoginServidor)
        edtTailscaleHostnameServidor = findViewById(R.id.edtTailscaleHostnameServidor)
        edtTailscaleAuthKeyServidor = findViewById(R.id.edtTailscaleAuthKeyServidor)
        btnConectarTailscaleServidor = findViewById(R.id.btnConectarTailscaleServidor)
        btnCerrarSesionTailscaleServidor = findViewById(R.id.btnCerrarSesionTailscaleServidor)
        btnAbrirLoginTailscaleServidor = findViewById(R.id.btnAbrirLoginTailscaleServidor)
        btnAbrirAdminTailscale = findViewById(R.id.btnAbrirAdminTailscale)
        btnAbrirConsolaOAuthTailscale = findViewById(R.id.btnAbrirConsolaOAuthTailscale)
        btnCopiarTagAclTailscale = findViewById(R.id.btnCopiarTagAclTailscale)
        edtTailscaleOAuthClientIdServidor = findViewById(R.id.edtTailscaleOAuthClientIdServidor)
        btnPegarOAuthClientId = findViewById(R.id.btnPegarOAuthClientId)
        edtTailscaleOAuthClientSecretServidor = findViewById(R.id.edtTailscaleOAuthClientSecretServidor)
        btnPegarOAuthClientSecret = findViewById(R.id.btnPegarOAuthClientSecret)
        edtTailscaleOAuthTagServidor = findViewById(R.id.edtTailscaleOAuthTagServidor)
        btnGuardarOAuthTailscaleServidor = findViewById(R.id.btnGuardarOAuthTailscaleServidor)
        btnBorrarOAuthTailscaleServidor = findViewById(R.id.btnBorrarOAuthTailscaleServidor)
        txtEstadoOAuthTailscaleServidor = findViewById(R.id.txtEstadoOAuthTailscaleServidor)
        bloquePuertoServidor = findViewById(R.id.bloquePuertoServidor)
        edtPuertoServidor = findViewById(R.id.edtPuertoServidor)
        btnAplicarRedServidor = findViewById(R.id.btnAplicarRedServidor)
        txtHintPortForward = findViewById(R.id.txtHintPortForward)
        txtCarpetaRecepcion = findViewById(R.id.txtCarpetaRecepcion)
        txtInfoCacheStream = findViewById(R.id.txtInfoCacheStream)
        btnVaciarCacheStream = findViewById(R.id.btnVaciarCacheStream)
        cajaCodigoVinculacion = findViewById(R.id.cajaCodigoVinculacion)
        txtCodigoVinculacion = findViewById(R.id.txtCodigoVinculacion)
        txtExpiraCodigo = findViewById(R.id.txtExpiraCodigo)
        contenedorQrVinculacion = findViewById(R.id.contenedorQrVinculacion)
        imgQrVinculacion = findViewById(R.id.imgQrVinculacion)
        txtAvisoQrVinculacion = findViewById(R.id.txtAvisoQrVinculacion)
        filaAccionesEnlaceDespliegue = findViewById(R.id.filaAccionesEnlaceDespliegue)
        btnCopiarEnlaceDespliegue = findViewById(R.id.btnCopiarEnlaceDespliegue)
        btnCompartirEnlaceDespliegue = findViewById(R.id.btnCompartirEnlaceDespliegue)
        btnGenerarEnlaceRemoto = findViewById(R.id.btnGenerarEnlaceRemoto)

        tarjetaConectarServidorCliente = findViewById(R.id.tarjetaConectarServidorCliente)
        txtTituloConectarCliente = findViewById(R.id.txtTituloConectarCliente)
        txtEstadoTunelCliente = findViewById(R.id.txtEstadoTunelCliente)
        bloqueDescubrimientoLocalCliente = findViewById(R.id.bloqueDescubrimientoLocalCliente)
        btnBuscarServidoresLocales = findViewById(R.id.btnBuscarServidoresLocales)
        txtEstadoDescubrimientoLocal = findViewById(R.id.txtEstadoDescubrimientoLocal)
        contenedorServidoresLocales = findViewById(R.id.contenedorServidoresLocales)
        bloqueTailscaleCliente = findViewById(R.id.bloqueTailscaleCliente)
        contenedorTailscaleConectadoCliente = findViewById(R.id.contenedorTailscaleConectadoCliente)
        txtEstadoTailscaleCliente = findViewById(R.id.txtEstadoTailscaleCliente)
        contenedorLoginTailscaleCliente = findViewById(R.id.contenedorLoginTailscaleCliente)
        tabLoginTailscaleClienteWeb = findViewById(R.id.tabLoginTailscaleClienteWeb)
        tabLoginTailscaleClienteToken = findViewById(R.id.tabLoginTailscaleClienteToken)
        txtIndicadorSwipeTailscaleCliente = findViewById(R.id.txtIndicadorSwipeTailscaleCliente)
        flipperLoginTailscaleCliente = findViewById(R.id.flipperLoginTailscaleCliente)
        txtEstadoTailscaleLoginCliente = findViewById(R.id.txtEstadoTailscaleLoginCliente)
        txtEstadoTailscaleTokenCliente = findViewById(R.id.txtEstadoTailscaleTokenCliente)
        edtTailscaleHostnameCliente = findViewById(R.id.edtTailscaleHostnameCliente)
        edtTailscaleAuthKeyCliente = findViewById(R.id.edtTailscaleAuthKeyCliente)
        btnPegarAuthKeyCliente = findViewById(R.id.btnPegarAuthKeyCliente)
        btnConectarTailscaleCliente = findViewById(R.id.btnConectarTailscaleCliente)
        btnConectarTokenTailscaleCliente = findViewById(R.id.btnConectarTokenTailscaleCliente)
        btnCerrarSesionTailscaleCliente = findViewById(R.id.btnCerrarSesionTailscaleCliente)
        btnAbrirLoginTailscaleCliente = findViewById(R.id.btnAbrirLoginTailscaleCliente)
        txtEstadoPeersTailscale = findViewById(R.id.txtEstadoPeersTailscale)
        contenedorPeersTailscale = findViewById(R.id.contenedorPeersTailscale)
        bloqueFormularioVinculacionCliente = findViewById(R.id.bloqueFormularioVinculacionCliente)
        edtIpPublicaServidor = findViewById(R.id.edtIpPublicaServidor)
        edtPuertoRemotoServidor = findViewById(R.id.edtPuertoRemotoServidor)
        edtCodigoVinculacionCliente = findViewById(R.id.edtCodigoVinculacionCliente)
        btnConectarServidorDirecto = findViewById(R.id.btnConectarServidorDirecto)
        btnEscanearQr = findViewById(R.id.btnEscanearQr)
        btnPegarEnlaceDespliegueCliente = findViewById(R.id.btnPegarEnlaceDespliegueCliente)

        blindarCampoTokenSecreto(edtTailscaleAuthKeyCliente)
        blindarCampoTokenSecreto(edtTailscaleAuthKeyServidor)
        blindarCampoTokenSecreto(edtTailscaleOAuthClientIdServidor)
        blindarCampoTokenSecreto(edtTailscaleOAuthClientSecretServidor)

        txtTituloConfianza = findViewById(R.id.txtTituloConfianza)
        txtContadorConfianza = findViewById(R.id.txtContadorConfianza)
        txtSinConfianza = findViewById(R.id.txtSinConfianza)
        contenedorConfianza = findViewById(R.id.contenedorConfianza)
        txtAyudaVinculacion = findViewById(R.id.txtAyudaVinculacion)

        chipRolDispositivo = findViewById(R.id.chipRolDispositivo)
        imgRolDispositivo = findViewById(R.id.imgRolDispositivo)
        txtRolActualDispositivo = findViewById(R.id.txtRolActualDispositivo)
        txtVersionAppActual = findViewById(R.id.txtVersionAppActual)
        txtEstadoActualizacion = findViewById(R.id.txtEstadoActualizacion)
        btnComprobarActualizaciones = findViewById(R.id.btnComprobarActualizaciones)
        btnAbrirPlayProtect = findViewById(R.id.btnAbrirPlayProtect)
        tarjetaCarpetasRecomendadas = findViewById(R.id.tarjetaCarpetasRecomendadas)
        txtEstadoCarpetasRecomendadas = findViewById(R.id.txtEstadoCarpetasRecomendadas)
        btnRestaurarCarpetasRecomendadas = findViewById(R.id.btnRestaurarCarpetasRecomendadas)
        tarjetaWidgetServidor = findViewById(R.id.tarjetaWidgetServidor)
        txtEstadoWidgetServidor = findViewById(R.id.txtEstadoWidgetServidor)
        btnFijarWidgetServidor = findViewById(R.id.btnFijarWidgetServidor)
        tarjetaRespaldoServidor = findViewById(R.id.tarjetaRespaldoServidor)
        btnExportarRespaldoServidor = findViewById(R.id.btnExportarRespaldoServidor)
        btnRestaurarRespaldoServidor = findViewById(R.id.btnRestaurarRespaldoServidor)
        tarjetaPinSeguridad = findViewById(R.id.tarjetaPinSeguridad)
        txtEstadoPin = findViewById(R.id.txtEstadoPin)
        btnConfigurarPin = findViewById(R.id.btnConfigurarPin)
        btnEliminarPin = findViewById(R.id.btnEliminarPin)
        tarjetaOcultacionWidget = findViewById(R.id.tarjetaOcultacionWidget)
        txtEstadoWidgets = findViewById(R.id.txtEstadoWidgets)
        btnFijarWidget = findViewById(R.id.btnFijarWidget)
        swOcultarIcono = findViewById(R.id.swOcultarIcono)
        swCamuflajeDiagnostico = findViewById(R.id.swCamuflajeDiagnostico)
        tarjetaPreferenciasCliente = findViewById(R.id.tarjetaPreferenciasCliente)
        swSoloWifi = findViewById(R.id.swSoloWifi)
        swIniciarSistema = findViewById(R.id.swIniciarSistema)
        txtEstadoInicioAuto = findViewById(R.id.txtEstadoInicioAuto)
        btnAjustesInicioAutoFabricante = findViewById(R.id.btnAjustesInicioAutoFabricante)
        btnAlternarUbicacionCliente = findViewById(R.id.btnAlternarUbicacionCliente)
        txtEstadoUbicacionCliente = findViewById(R.id.txtEstadoUbicacionCliente)
        btnPermisoUbicacionFondo = findViewById(R.id.btnPermisoUbicacionFondo)
        txtEstadoNotificacionesCliente = findViewById(R.id.txtEstadoNotificacionesCliente)
        btnConcederAccesoNotificaciones = findViewById(R.id.btnConcederAccesoNotificaciones)
        btnAjustesRestringidosNotificaciones = findViewById(R.id.btnAjustesRestringidosNotificaciones)
        btnAlternarNotificacionesCliente = findViewById(R.id.btnAlternarNotificacionesCliente)
        btnLimpiarNotificacionesCliente = findViewById(R.id.btnLimpiarNotificacionesCliente)
        swBloquearCapturas = findViewById(R.id.swBloquearCapturas)
        tarjetaActividadReciente = findViewById(R.id.tarjetaActividadReciente)
        btnExportarHistorial = findViewById(R.id.btnExportarHistorial)
        btnLimpiarHistorial = findViewById(R.id.btnLimpiarHistorial)
        scrollHistorialEventos = findViewById(R.id.scrollHistorialEventos)
        txtHistorialEventos = findViewById(R.id.txtHistorialEventos)
    }

    private fun aplicarEstilosSegunRol() {
        if (esServidor) {
            val verde = getColor(R.color.verde_servidor)
            val menta = getColor(R.color.menta)
            raizPrincipal.setBackgroundResource(R.drawable.fondo_pantalla_clara_servidor)
            txtTituloCabecera.text = "Sigilo Servidor"
            txtSubtituloCabecera.text = "Servidor directo TCP · Internet cifrado"

            barraInferiorNav.setBackgroundResource(R.drawable.fondo_barra_inferior_servidor)
            tabCarpetas.visibility = View.GONE
            tabClientesServidor.visibility = View.VISIBLE
            tabRed.visibility = View.VISIBLE
            tabSeguridad.text = getString(R.string.tab_ajustes)

            txtProgresoPorcentaje.setTextColor(verde)
            barraProgresoSync.progressTintList = ColorStateList.valueOf(verde)
            barraProgresoSync.indeterminateTintList = ColorStateList.valueOf(verde)
            barraProgresoSync.progressBackgroundTintList = ColorStateList.valueOf(menta)

            tarjetaHeroServidor.visibility = View.VISIBLE
            seccionControlesServidor.visibility = View.VISIBLE
            tarjetaConectarServidorCliente.visibility = View.GONE
            chipRedLocal.setBackgroundResource(R.drawable.fondo_chip_verde)
            imgRedLocal.imageTintList = ColorStateList.valueOf(verde)
            txtTituloDispositivoRed.text = "Servidor directo en Internet"
            swServicioRedActivo.text = "Escuchar conexiones entrantes en el puerto TCP"
            btnGuardarNombreDispositivo.setBackgroundResource(R.drawable.fondo_boton_secundario_verde)
            btnGuardarNombreDispositivo.setTextColor(verde)
            btnValidarBateriaRed.setBackgroundResource(R.drawable.fondo_boton_secundario_verde)
            btnValidarBateriaRed.setTextColor(verde)

            txtTituloConfianza.text = "Clientes vinculados"
            txtContadorConfianza.setBackgroundResource(R.drawable.fondo_contador_verde)
            txtContadorConfianza.setTextColor(verde)
            txtAyudaVinculacion.text = getString(R.string.ayuda_rol_servidor)

            txtRolActualDispositivo.text = "Sigilo Servidor"
            txtRolActualDispositivo.setTextColor(verde)
            btnComprobarActualizaciones.setBackgroundResource(R.drawable.fondo_boton_secundario_verde)
            btnComprobarActualizaciones.setTextColor(verde)
            btnAbrirPlayProtect.setBackgroundResource(R.drawable.fondo_boton_secundario_verde)
            btnAbrirPlayProtect.setTextColor(verde)
            btnExportarHistorial.setTextColor(verde)
            btnLimpiarHistorial.setTextColor(verde)

            tarjetaWidgetServidor.visibility = View.VISIBLE
            tarjetaRespaldoServidor.visibility = View.VISIBLE
            tarjetaActividadReciente.visibility = View.VISIBLE
            tarjetaPinSeguridad.visibility = View.GONE
            tarjetaOcultacionWidget.visibility = View.GONE
            tarjetaPreferenciasCliente.visibility = View.GONE
            tarjetaCarpetasRecomendadas.visibility = View.GONE
        } else {
            txtTituloCabecera.text = "Sigilo"
            txtSubtituloCabecera.text = "Cliente directo cifrado · Internet"
            txtTituloDispositivoRed.text = "Cliente directo en Internet"
            swServicioRedActivo.text = "Mantener túnel cifrado hacia el Servidor"
            tarjetaHeroServidor.visibility = View.GONE
            seccionControlesServidor.visibility = View.GONE
            tarjetaConectarServidorCliente.visibility = View.VISIBLE
            txtTituloConfianza.text = "Servidores vinculados"
            tarjetaAyudaVinculacion.visibility = View.GONE
            txtRolActualDispositivo.text = "Sigilo Cliente"
            tarjetaWidgetServidor.visibility = View.GONE
            tarjetaRespaldoServidor.visibility = View.GONE
            tarjetaActividadReciente.visibility = View.GONE
            tarjetaPinSeguridad.visibility = View.VISIBLE
            tarjetaOcultacionWidget.visibility = View.VISIBLE
            tarjetaPreferenciasCliente.visibility = View.VISIBLE
        }
    }

    private fun aplicarWindowInsets() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(mask, mask)
        }
        val cabecera = findViewById<View>(R.id.cabeceraPrincipal)
        val cabeceraDiag = findViewById<View>(R.id.cabeceraDiagnosticoSistema)
        val pieDiag = findViewById<View>(R.id.pieDiagnosticoSistema)
        val padTopBase = cabecera.paddingTop
        val padBottomBarraBase = barraInferiorNav.paddingBottom
        val padTopDiagBase = cabeceraDiag.paddingTop
        val padBottomDiagBase = pieDiag.paddingBottom
        contenedorRaizApp.setOnApplyWindowInsetsListener { _, insets ->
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
            cabecera.setPadding(cabecera.paddingLeft, padTopBase + top, cabecera.paddingRight, cabecera.paddingBottom)
            barraInferiorNav.setPadding(
                barraInferiorNav.paddingLeft,
                barraInferiorNav.paddingTop,
                barraInferiorNav.paddingRight,
                padBottomBarraBase + bottom
            )
            cabeceraDiag.setPadding(
                cabeceraDiag.paddingLeft,
                padTopDiagBase + top,
                cabeceraDiag.paddingRight,
                cabeceraDiag.paddingBottom
            )
            pieDiag.setPadding(
                pieDiag.paddingLeft,
                pieDiag.paddingTop,
                pieDiag.paddingRight,
                padBottomDiagBase + bottom
            )
            insets
        }
        contenedorRaizApp.requestApplyInsets()
    }

    private fun configurarEventos() {
        tabCarpetas.setOnClickListener { seleccionarPestana(TAB_CARPETAS) }
        tabClientesServidor.setOnClickListener { seleccionarPestana(TAB_CLIENTES_SERVIDOR) }
        tabRed.setOnClickListener { seleccionarPestana(TAB_RED) }
        tabSeguridad.setOnClickListener { seleccionarPestana(TAB_SEGURIDAD) }

        btnBloquearAhora.setOnClickListener {
            camuflajeReveladoTemporal = false
            SesionBloqueo.bloquearAhora()
            abrirPantallaDesbloqueo()
        }

        btnCancelarSync.setOnClickListener {
            MotorSincronizacion.solicitarCancelacion(applicationContext)
        }

        btnSincronizarTodo.setOnClickListener {
            ejecutor.execute {
                val res = MotorSincronizacion.sincronizarTodas(applicationContext, "Manual", ignorarRestricciones = true)
                runOnUiThread {
                    Toast.makeText(this, res.mensaje, Toast.LENGTH_LONG).show()
                    refrescarTodaLaInterfaz()
                }
            }
        }
        btnAnadirCarpeta.setOnClickListener { lanzarSelectorCarpeta(REQ_ELEGIR_CARPETA_LOCAL) }
        findViewById<Button>(R.id.btnConcederPermisoAlmacenamiento).setOnClickListener {
            GestorPermisosAlmacenamiento.solicitarPermisoCompleto(this)
        }
        findViewById<Button>(R.id.btnPermitirBateriaSinRestricciones).setOnClickListener {
            GestorPermisosAlmacenamiento.solicitarBateriaSinRestricciones(this)
        }

        btnSincronizarServidorGlobal.setOnClickListener {
            ejecutor.execute {
                val res = MotorSincronizacion.sincronizarTodosDesdeServidor(applicationContext, "Servidor")
                runOnUiThread {
                    Toast.makeText(this, res.mensaje, Toast.LENGTH_LONG).show()
                    refrescarTodaLaInterfaz()
                }
            }
        }
        btnMapaGlobalServidor.setOnClickListener {
            val clientes = db.listarClientesActivos()
            if (clientes.isEmpty()) {
                Toast.makeText(this, "Vincula al menos un Cliente para abrir el mapa en vivo.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val i = Intent(this, ActividadMapaCliente::class.java).apply {
                putExtra(ActividadMapaCliente.EXTRA_MODO_TODOS, true)
            }
            startActivity(i)
        }
        findViewById<Button>(R.id.btnConcederPermisoAlmacenamientoServidor).setOnClickListener {
            GestorPermisosAlmacenamiento.solicitarPermisoCompleto(this)
        }

        btnGuardarNombreDispositivo.setOnClickListener {
            val nombre = edtNombreDispositivo.text.toString().trim()
            if (nombre.isEmpty()) {
                Toast.makeText(this, "Introduce un nombre válido.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val hostAnterior = prefs.hostnameTailscalePorDefecto()
            val hostActual = prefs.tailscaleHostname
            prefs.nombreDispositivoLocal = nombre
            if (!esServidor && (hostActual == hostAnterior || hostActual.equals("sigilo-cliente", ignoreCase = true))) {
                prefs.tailscaleHostname = ""
                edtTailscaleHostnameCliente.setText(prefs.tailscaleHostname)
            }
            Toast.makeText(this, "Nombre guardado: $nombre", Toast.LENGTH_SHORT).show()
            actualizarInfoDispositivoLocal()
        }

        swServicioRedActivo.setOnCheckedChangeListener { _, isChecked ->
            if (ignorandoSwitches) return@setOnCheckedChangeListener
            if (esServidor) {
                prefs.servidorActivo = isChecked
                if (isChecked) {
                    val puerto = ServidorSigilo.iniciar(this)
                    if (puerto <= 0) {
                        Toast.makeText(
                            this,
                            ServidorSigilo.ultimoErrorInicio.ifBlank { "No se pudo abrir el puerto TCP." },
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } else {
                    ServidorSigilo.detener(this)
                }
            } else {
                prefs.tunelClienteActivo = isChecked
                if (isChecked) {
                    TunelClienteSigilo.iniciar(this)
                    if (prefs.iniciarConSistema) {
                        GestorInicioAutomatico.asegurarClienteActivo(
                            this,
                            "Túnel activado",
                            forzarServicioPrimerPlano = true
                        )
                    }
                } else {
                    GestorInicioAutomatico.detenerPorUsuario(this, cancelarVigilancia = true)
                    TunelClienteSigilo.detener()
                }
                actualizarEstadoInicioAutomatico()
            }
            actualizarInfoDispositivoLocal()
        }

        btnValidarBateriaRed.setOnClickListener {
            GestorPermisosAlmacenamiento.solicitarBateriaSinRestricciones(this)
        }

        btnModoTailscale.setOnClickListener {
            cambiarModoConexion(ModoConexion.TAILSCALE)
        }

        btnModoLocal.setOnClickListener {
            cambiarModoConexion(ModoConexion.LOCAL)
        }

        detectorSwipeLoginTailscale = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onFling(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    velocityX: Float,
                    velocityY: Float
                ): Boolean {
                    if (e1 == null) return false
                    val dx = e2.rawX - e1.rawX
                    val dy = e2.rawY - e1.rawY
                    val umbralFling = 36f * resources.displayMetrics.density
                    if (abs(dx) > umbralFling && abs(dx) > abs(dy) * 1.25f && abs(velocityX) > 220f) {
                        if (cambiarPaginaLoginTailscalePorSwipe(dx < 0)) {
                            cambioLoginPorFling = true
                            return true
                        }
                    }
                    return false
                }
            }
        )

        tabLoginTailscaleCuenta.setOnClickListener {
            mostrarPaginaLoginTailscaleServidor(0, animar = true)
        }

        tabLoginTailscaleOAuth.setOnClickListener {
            mostrarPaginaLoginTailscaleServidor(1, animar = true)
        }

        btnConectarTailscaleServidor.setOnClickListener {
            val hostname = edtTailscaleHostnameServidor.text.toString().trim()
                .ifEmpty { prefs.hostnameTailscalePorDefecto() }
            val tokenIngresado = edtTailscaleAuthKeyServidor.text.toString().trim()
            prefs.tailscaleHostname = hostname
            edtTailscaleHostnameServidor.setText(prefs.tailscaleHostname)
            if (tokenIngresado.isNotEmpty()) {
                prefs.tailscaleAuthKey = tokenIngresado
                edtTailscaleAuthKeyServidor.text?.clear()
                actualizarPistasTokensProtegidos()
            }
            btnConectarTailscaleServidor.isEnabled = false
            btnConectarTailscaleServidor.text = "Conectando…"
            ejecutor.execute {
                val res = try {
                    val st = PuenteTailscaleSigilo.iniciar(
                        context = applicationContext,
                        authKeyOpcional = tokenIngresado,
                        forzarReinicio = true
                    )
                    if (ServidorSigilo.estaActivo() && ServidorSigilo.puertoActivo > 0) {
                        PuenteTailscaleSigilo.configurarEscuchaServidor(applicationContext, ServidorSigilo.puertoActivo)
                    }
                    Result.success(st)
                } catch (e: Exception) {
                    Result.failure(e)
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    btnConectarTailscaleServidor.isEnabled = true
                    btnConectarTailscaleServidor.text = "Conectar Tailscale"
                    res.onSuccess { st ->
                        pintarEstadoTailscaleServidor(st)
                        actualizarInfoDispositivoLocal()
                        actualizarEstadoCodigoVinculacion()
                        val msg = when {
                            st.estaConectado -> "Servidor conectado a Tailscale (${st.ipTailscale})."
                            st.authUrl.isNotBlank() -> "Pulsa el botón para iniciar sesión en tu cuenta Tailscale."
                            else -> "Autenticando Servidor en Tailscale…"
                        }
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }.onFailure { err ->
                        pintarEstadoTailscaleServidor(PuenteTailscaleSigilo.estadoActual)
                        Toast.makeText(
                            this,
                            err.message ?: "No se pudo iniciar Tailscale en el Servidor.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }

        btnAbrirLoginTailscaleServidor.setOnClickListener {
            val url = PuenteTailscaleSigilo.estadoActual.authUrl.trim()
            if (url.isBlank()) {
                Toast.makeText(this, "Todavía no hay enlace de login disponible. Pulsa «Conectar Tailscale».", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            SesionBloqueo.iniciarFlujoExterno()
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: Exception) {
                Toast.makeText(this, "No se pudo abrir el navegador: $url", Toast.LENGTH_LONG).show()
            }
        }

        btnAbrirAdminTailscale.setOnClickListener {
            abrirAdminDispositivosTailscale()
        }

        btnCerrarSesionTailscaleServidor.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Desconectar Tailscale")
                .setMessage("Se desconectará la sesión Tailscale de Sigilo Servidor y volverán a mostrarse las opciones de inicio de sesión. ¿Continuar?")
                .setPositiveButton("Desconectar") { _, _ ->
                    btnCerrarSesionTailscaleServidor.isEnabled = false
                    btnCerrarSesionTailscaleServidor.text = "Desconectando…"
                    ejecutor.execute {
                        val st = PuenteTailscaleSigilo.cerrarSesion(applicationContext)
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            btnCerrarSesionTailscaleServidor.isEnabled = true
                            btnCerrarSesionTailscaleServidor.text = "Desconectar"
                            edtTailscaleAuthKeyServidor.text?.clear()
                            ultimoCodigoQrGenerado = ""
                            authKeyEfimeraQrActual = ""
                            codigoParaAuthKeyQr = ""
                            actualizarPistasTokensProtegidos()
                            pintarEstadoTailscaleServidor(st)
                            actualizarInfoDispositivoLocal()
                            actualizarEstadoCodigoVinculacion()
                            Toast.makeText(this, "Tailscale desconectado en el Servidor.", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .setNegativeButton("Cancelar", null)
                .show()
        }

        btnAbrirConsolaOAuthTailscale.setOnClickListener {
            SesionBloqueo.iniciarFlujoExterno()
            val url = "https://login.tailscale.com/admin/settings/oauth"
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: Exception) {
                Toast.makeText(this, "Abre en tu navegador: $url", Toast.LENGTH_LONG).show()
            }
        }

        btnCopiarTagAclTailscale.setOnClickListener {
            val tag = PreferenciasSeguras.normalizarTagTailscale(
                edtTailscaleOAuthTagServidor.text.toString()
            )
            edtTailscaleOAuthTagServidor.setText(tag)
            val snippet = "\"tagOwners\": {\n  \"$tag\": [\"autogroup:admin\"]\n}"
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("Tailscale ACL tagOwners", snippet))
            AlertDialog.Builder(this)
                .setTitle("Bloque ACL copiado ($tag)")
                .setMessage(
                    "Se ha copiado al portapapeles:\n\n$snippet\n\n" +
                        "Pégalo en Tailscale Admin → Access Controls (JSON) si aún no tienes declarado «$tag», " +
                        "y luego crea el OAuth Client con permisos:\n• devices:core (Write)\n• auth_keys (Write)\n• Tag: $tag"
                )
                .setPositiveButton("Abrir Access Controls") { _, _ ->
                    SesionBloqueo.iniciarFlujoExterno()
                    val urlAcl = "https://login.tailscale.com/admin/acls/file"
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(urlAcl)))
                    } catch (_: Exception) {
                        Toast.makeText(this, "Abre en tu navegador: $urlAcl", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("Cerrar", null)
                .show()
        }

        btnPegarOAuthClientId.setOnClickListener {
            pegarDesdePortapapelesEn(edtTailscaleOAuthClientIdServidor, "OAuth Client ID")
        }

        btnPegarOAuthClientSecret.setOnClickListener {
            pegarDesdePortapapelesEn(edtTailscaleOAuthClientSecretServidor, "OAuth Client Secret")
        }

        btnGuardarOAuthTailscaleServidor.setOnClickListener {
            val idEscrito = edtTailscaleOAuthClientIdServidor.text.toString().trim()
            val secretEscrito = edtTailscaleOAuthClientSecretServidor.text.toString().trim()
            val tagEscrito = edtTailscaleOAuthTagServidor.text.toString().trim()
            val hostEscrito = edtTailscaleHostnameServidor.text.toString().trim()
            if (hostEscrito.isNotEmpty()) {
                prefs.tailscaleHostname = hostEscrito
                edtTailscaleHostnameServidor.setText(prefs.tailscaleHostname)
            }

            prefs.tailscaleOAuthTag = tagEscrito
            edtTailscaleOAuthTagServidor.setText(prefs.tailscaleOAuthTag)

            if (idEscrito.isNotEmpty()) {
                prefs.tailscaleOAuthClientId = idEscrito
                edtTailscaleOAuthClientIdServidor.text?.clear()
            }
            if (secretEscrito.isNotEmpty()) {
                prefs.tailscaleOAuthClientSecret = secretEscrito
                edtTailscaleOAuthClientSecretServidor.text?.clear()
            }
            actualizarPistasTokensProtegidos()

            val clientId = prefs.tailscaleOAuthClientId
            val clientSecret = prefs.tailscaleOAuthClientSecret
            if (clientId.isEmpty() || clientSecret.isEmpty()) {
                txtEstadoOAuthTailscaleServidor.text =
                    "Introduce tanto el OAuth Client ID como el Client Secret (tskey-client-…) de Tailscale."
                txtEstadoOAuthTailscaleServidor.setTextColor(getColor(R.color.rojo_alerta))
                Toast.makeText(this, "Falta Client ID o Client Secret de OAuth Tailscale.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            ApiTailscaleServidor.limpiarCacheOAuth()
            btnGuardarOAuthTailscaleServidor.isEnabled = false
            btnGuardarOAuthTailscaleServidor.text = "Conectando…"
            txtEstadoOAuthTailscaleServidor.text = "Verificando OAuth contra api.tailscale.com…"
            txtEstadoOAuthTailscaleServidor.setTextColor(getColor(R.color.tinta_suave))
            ejecutor.execute {
                val res = try {
                    val total = ApiTailscaleServidor.verificarOAuth(clientId, clientSecret)
                    var estadoTs = PuenteTailscaleSigilo.estadoActual
                    var avisoAutoConectar = ""
                    if (!estadoTs.estaConectado) {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                txtEstadoOAuthTailscaleServidor.text =
                                    "OAuth verificado ($total nodos) · Conectando Servidor a Tailscale…"
                            }
                        }
                        try {
                            estadoTs = PuenteTailscaleSigilo.iniciar(
                                context = applicationContext,
                                authKeyOpcional = "",
                                forzarReinicio = true
                            )
                            if (ServidorSigilo.estaActivo() && ServidorSigilo.puertoActivo > 0) {
                                PuenteTailscaleSigilo.configurarEscuchaServidor(
                                    applicationContext,
                                    ServidorSigilo.puertoActivo
                                )
                            }
                            val limiteMs = System.currentTimeMillis() + 15_000L
                            while (!estadoTs.estaConectado && System.currentTimeMillis() < limiteMs) {
                                Thread.sleep(600L)
                                estadoTs = PuenteTailscaleSigilo.consultarEstado(
                                    applicationContext,
                                    iniciarSiHabilitado = false
                                )
                            }
                        } catch (e: Exception) {
                            avisoAutoConectar = e.message ?: "No se pudo conectar el nodo automáticamente."
                        }
                    }
                    Result.success(Triple(total, estadoTs, avisoAutoConectar))
                } catch (e: Exception) {
                    Result.failure(e)
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    btnGuardarOAuthTailscaleServidor.isEnabled = true
                    btnGuardarOAuthTailscaleServidor.text = "Guardar y conectar OAuth"
                    btnBorrarOAuthTailscaleServidor.visibility =
                        if (ApiTailscaleServidor.tieneCredencialesAdmin(prefs)) View.VISIBLE else View.GONE
                    res.onSuccess { (total, estadoTs, avisoAuto) ->
                        pintarEstadoTailscaleServidor(estadoTs)
                        actualizarInfoDispositivoLocal()
                        actualizarEstadoCodigoVinculacion()
                        when {
                            avisoAuto.isNotBlank() -> {
                                txtEstadoOAuthTailscaleServidor.text =
                                    "OAuth verificado ($total nodos), pero falló la auto-conexión: $avisoAuto"
                                txtEstadoOAuthTailscaleServidor.setTextColor(getColor(R.color.rojo_alerta))
                                Toast.makeText(this, avisoAuto, Toast.LENGTH_LONG).show()
                            }
                            estadoTs.estaConectado -> {
                                txtEstadoOAuthTailscaleServidor.text =
                                    "OAuth activo (sin caducidad) · Servidor en línea (${estadoTs.ipTailscale}) · Tag: ${prefs.tailscaleOAuthTag}."
                                txtEstadoOAuthTailscaleServidor.setTextColor(getColor(R.color.verde_ok))
                                Toast.makeText(
                                    this,
                                    "OAuth y Servidor conectados (${estadoTs.ipTailscale}). QR automático listo.",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                            else -> {
                                txtEstadoOAuthTailscaleServidor.text =
                                    "OAuth activo (sin caducidad) · $total nodo(s) · Conectando Servidor en segundo plano…"
                                txtEstadoOAuthTailscaleServidor.setTextColor(getColor(R.color.verde_ok))
                                Toast.makeText(this, "OAuth verificado ($total nodos). Conectando Servidor…", Toast.LENGTH_LONG).show()
                            }
                        }
                    }.onFailure { err ->
                        val msg = err.message ?: "No se pudo validar el OAuth Client."
                        txtEstadoOAuthTailscaleServidor.text = msg
                        txtEstadoOAuthTailscaleServidor.setTextColor(getColor(R.color.rojo_alerta))
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        btnBorrarOAuthTailscaleServidor.setOnClickListener {
            prefs.tailscaleOAuthClientId = ""
            prefs.tailscaleOAuthClientSecret = ""
            prefs.tailscaleApiKey = ""
            ApiTailscaleServidor.limpiarCacheOAuth()
            edtTailscaleOAuthClientIdServidor.text?.clear()
            edtTailscaleOAuthClientSecretServidor.text?.clear()
            authKeyEfimeraQrActual = ""
            codigoParaAuthKeyQr = ""
            ultimoCodigoQrGenerado = ""
            btnBorrarOAuthTailscaleServidor.visibility = View.GONE
            txtEstadoOAuthTailscaleServidor.text =
                "Crea un OAuth Client en Tailscale Admin → Settings → OAuth clients con permisos devices:core (Write) + auth_keys (Write) y el tag tag:sigilo (no caduca nunca)."
            txtEstadoOAuthTailscaleServidor.setTextColor(getColor(R.color.tinta_suave))
            actualizarPistasTokensProtegidos()
            actualizarEstadoCodigoVinculacion()
            Toast.makeText(this, "Credenciales OAuth de Tailscale eliminadas.", Toast.LENGTH_SHORT).show()
        }

        tabLoginTailscaleClienteWeb.setOnClickListener {
            mostrarPaginaLoginTailscaleCliente(0, animar = true)
        }

        tabLoginTailscaleClienteToken.setOnClickListener {
            mostrarPaginaLoginTailscaleCliente(1, animar = true)
        }

        btnPegarAuthKeyCliente.setOnClickListener {
            pegarDesdePortapapelesEn(edtTailscaleAuthKeyCliente, "Token Tailscale")
        }

        btnConectarTailscaleCliente.setOnClickListener {
            val hostname = edtTailscaleHostnameCliente.text.toString().trim()
                .ifEmpty { prefs.hostnameTailscalePorDefecto() }
            prefs.tailscaleHostname = hostname
            edtTailscaleHostnameCliente.setText(prefs.tailscaleHostname)
            prefs.tailscaleAuthKey = ""
            edtTailscaleAuthKeyCliente.text?.clear()
            actualizarPistasTokensProtegidos()
            btnConectarTailscaleCliente.isEnabled = false
            btnConectarTailscaleCliente.text = "Conectando…"
            ejecutor.execute {
                val res = try {
                    Result.success(
                        PuenteTailscaleSigilo.iniciar(
                            context = applicationContext,
                            authKeyOpcional = "",
                            forzarReinicio = true
                        )
                    )
                } catch (e: Exception) {
                    Result.failure(e)
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    btnConectarTailscaleCliente.isEnabled = true
                    btnConectarTailscaleCliente.text = "Conectar Tailscale"
                    res.onSuccess { st ->
                        pintarEstadoTailscaleCliente(st)
                        val msg = when {
                            st.estaConectado -> "Conectado a Tailscale (${st.ipTailscale})."
                            st.authUrl.isNotBlank() -> "Pulsa el botón para iniciar sesión en tu cuenta Tailscale."
                            else -> "Autenticando con Tailscale…"
                        }
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }.onFailure { err ->
                        pintarEstadoTailscaleCliente(PuenteTailscaleSigilo.estadoActual)
                        Toast.makeText(
                            this,
                            err.message ?: "No se pudo iniciar Tailscale.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }

        btnConectarTokenTailscaleCliente.setOnClickListener {
            val hostname = edtTailscaleHostnameCliente.text.toString().trim()
                .ifEmpty { prefs.hostnameTailscalePorDefecto() }
            val tokenEscrito = edtTailscaleAuthKeyCliente.text.toString().trim()
            prefs.tailscaleHostname = hostname
            edtTailscaleHostnameCliente.setText(prefs.tailscaleHostname)
            if (tokenEscrito.isNotEmpty()) {
                prefs.tailscaleAuthKey = tokenEscrito
                edtTailscaleAuthKeyCliente.text?.clear()
                actualizarPistasTokensProtegidos()
            }
            val tokenEfectivo = prefs.tailscaleAuthKey
            if (tokenEfectivo.isBlank()) {
                txtEstadoTailscaleTokenCliente.text = "Introduce o pega una Auth Key (tskey-auth-…) de Tailscale."
                txtEstadoTailscaleTokenCliente.setTextColor(getColor(R.color.rojo_alerta))
                Toast.makeText(this, "Falta el Token / Auth Key de Tailscale.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            btnConectarTokenTailscaleCliente.isEnabled = false
            btnConectarTokenTailscaleCliente.text = "Conectando…"
            txtEstadoTailscaleTokenCliente.text = "Conectando con Token Tailscale…"
            txtEstadoTailscaleTokenCliente.setTextColor(getColor(R.color.tinta_suave))
            ejecutor.execute {
                val res = try {
                    Result.success(
                        PuenteTailscaleSigilo.iniciar(
                            context = applicationContext,
                            authKeyOpcional = tokenEfectivo,
                            forzarReinicio = true
                        )
                    )
                } catch (e: Exception) {
                    Result.failure(e)
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    btnConectarTokenTailscaleCliente.isEnabled = true
                    btnConectarTokenTailscaleCliente.text = "Conectar con Token"
                    res.onSuccess { st ->
                        pintarEstadoTailscaleCliente(st)
                        val msg = when {
                            st.estaConectado -> "Conectado a Tailscale (${st.ipTailscale})."
                            st.authUrl.isNotBlank() -> {
                                mostrarPaginaLoginTailscaleCliente(0, animar = true)
                                "Token rechazado o caducado; puedes iniciar sesión en el navegador."
                            }
                            else -> "Autenticando con Tailscale…"
                        }
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }.onFailure { err ->
                        val msg = err.message ?: "No se pudo conectar con el Token."
                        txtEstadoTailscaleTokenCliente.text = msg
                        txtEstadoTailscaleTokenCliente.setTextColor(getColor(R.color.rojo_alerta))
                        pintarEstadoTailscaleCliente(PuenteTailscaleSigilo.estadoActual)
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        btnAbrirLoginTailscaleCliente.setOnClickListener {
            val url = PuenteTailscaleSigilo.estadoActual.authUrl.trim()
            if (url.isBlank()) {
                Toast.makeText(this, "Todavía no hay enlace de login disponible. Pulsa «Conectar Tailscale».", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            SesionBloqueo.iniciarFlujoExterno()
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: Exception) {
                Toast.makeText(this, "No se pudo abrir el navegador: $url", Toast.LENGTH_LONG).show()
            }
        }

        btnCerrarSesionTailscaleCliente.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Desconectar Tailscale")
                .setMessage("Se desconectará la sesión Tailscale de Sigilo Cliente y volverán a mostrarse las opciones de inicio de sesión. ¿Continuar?")
                .setPositiveButton("Desconectar") { _, _ ->
                    btnCerrarSesionTailscaleCliente.isEnabled = false
                    btnCerrarSesionTailscaleCliente.text = "Desconectando…"
                    ejecutor.execute {
                        val st = PuenteTailscaleSigilo.cerrarSesion(applicationContext)
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            btnCerrarSesionTailscaleCliente.isEnabled = true
                            btnCerrarSesionTailscaleCliente.text = "Desconectar"
                            edtTailscaleAuthKeyCliente.text?.clear()
                            vinculacionTailscalePendiente = null
                            completandoVinculacionPendiente = false
                            actualizarPistasTokensProtegidos()
                            ultimaFirmaPeersTailscale = ""
                            pintarEstadoTailscaleCliente(st)
                            Toast.makeText(this, "Tailscale desconectado.", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .setNegativeButton("Cancelar", null)
                .show()
        }

        btnBuscarServidoresLocales.setOnClickListener {
            buscarServidoresLocalesAsync(mostrarToast = true)
        }

        btnAplicarRedServidor.setOnClickListener {
            val puerto = edtPuertoServidor.text.toString().trim().toIntOrNull()
            if (puerto == null || puerto !in 1024..65535) {
                Toast.makeText(this, "Introduce un puerto TCP entre 1024 y 65535.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.puertoServidorWan = puerto
            ultimoCodigoQrGenerado = ""
            if (prefs.servidorActivo) {
                val abierto = ServidorSigilo.iniciar(this)
                if (abierto > 0) {
                    Toast.makeText(this, "Servidor escuchando en puerto TCP $abierto.", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(
                        this,
                        ServidorSigilo.ultimoErrorInicio.ifBlank { "No se pudo abrir el puerto $puerto." },
                        Toast.LENGTH_LONG
                    ).show()
                }
            } else {
                Toast.makeText(this, "Configuración de red guardada.", Toast.LENGTH_SHORT).show()
            }
            actualizarInfoDispositivoLocal()
            actualizarEstadoCodigoVinculacion()
        }

        findViewById<Button>(R.id.btnElegirCarpetaRecepcion).setOnClickListener {
            lanzarSelectorCarpeta(REQ_ELEGIR_CARPETA_RECEPCION)
        }

        btnVaciarCacheStream.setOnClickListener {
            ejecutor.execute {
                val antes = CacheStreamServidor.vaciarCache(applicationContext)
                runOnUiThread {
                    actualizarInfoCacheStream()
                    Toast.makeText(
                        this,
                        "Caché vaciada (${CacheStreamServidor.formatearTamano(antes.bytesTotales)} liberados).",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        btnGenerarEnlaceRemoto.setOnClickListener {
            generarNuevoCodigoVinculacion(GestorVinculacion.VIGENCIA_MAXIMA_MS)
        }

        btnCopiarEnlaceDespliegue.setOnClickListener {
            val uri = ultimoCodigoQrGenerado.trim()
            if (uri.isBlank()) {
                Toast.makeText(this, "Genera primero un QR y enlace de vinculación.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("Enlace de vinculación Sigilo (1 uso)", uri))
            Toast.makeText(
                this,
                "Enlace de 1 solo uso copiado (válido máx. 15 min). Pégalo o ábrelo en Sigilo Cliente.",
                Toast.LENGTH_LONG
            ).show()
        }

        btnCompartirEnlaceDespliegue.setOnClickListener {
            val uri = ultimoCodigoQrGenerado.trim()
            if (uri.isBlank()) {
                Toast.makeText(this, "Genera primero un QR y enlace de vinculación.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val tokenCompacto = QrVinculacion.codificarTokenCompacto(uri)
            val textoCompartir = "Vinculación Sigilo (1 solo uso · máx. 15 min):\n$uri\n\nCódigo alternativo:\n$tokenCompacto"
            val bitmapQr = QrVinculacion.generarBitmapQr(uri, 720)
            val uriPng = if (bitmapQr != null) {
                ProveedorQrServidor.guardarQrTemporalYCrearUri(this, bitmapQr)
            } else {
                null
            }
            SesionBloqueo.iniciarFlujoExterno()
            val send = Intent(Intent.ACTION_SEND).apply {
                putExtra(Intent.EXTRA_SUBJECT, "QR y enlace de vinculación Sigilo (1 uso)")
                putExtra(Intent.EXTRA_TEXT, textoCompartir)
                if (uriPng != null) {
                    type = "image/png"
                    putExtra(Intent.EXTRA_STREAM, uriPng)
                    clipData = ClipData.newUri(contentResolver, "QR de vinculación Sigilo", uriPng)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } else {
                    type = "text/plain"
                }
            }
            try {
                startActivity(Intent.createChooser(send, "Compartir QR y enlace (1 uso)"))
            } catch (_: Exception) {
                Toast.makeText(this, "No se encontró ninguna app para compartir.", Toast.LENGTH_SHORT).show()
            }
        }

        btnConectarServidorDirecto.setOnClickListener {
            val codigo = edtCodigoVinculacionCliente.text.toString().filter { it.isDigit() }
            val host = edtIpPublicaServidor.text.toString().trim()
            val puerto = edtPuertoRemotoServidor.text.toString().trim().toIntOrNull()
                ?: PreferenciasSeguras.PUERTO_DEFECTO_WAN
            when (prefs.modoConexion) {
                ModoConexion.TAILSCALE -> ejecutarVinculacionTailscale(host, puerto, codigo)
                ModoConexion.LOCAL -> ejecutarVinculacionDirecta(host, puerto, codigo)
            }
        }

        btnEscanearQr.setOnClickListener {
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                abrirEscanerQr()
            } else {
                requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_PERMISO_CAMARA)
            }
        }

        btnPegarEnlaceDespliegueCliente.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clip = cm?.primaryClip
            val textoClip = if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0).coerceToText(this)?.toString()?.trim().orEmpty()
            } else {
                ""
            }
            if (textoClip.isNotEmpty() && QrVinculacion.parsearQrVinculacion(textoClip) != null) {
                procesarUriVinculacion(textoClip)
            } else {
                mostrarDialogoPegarEnlaceDespliegue(textoClip)
            }
        }

        btnComprobarActualizaciones.setOnClickListener {
            comprobarActualizacionesAsync()
        }

        btnAbrirPlayProtect.setOnClickListener {
            abrirAjustesPlayProtect()
        }

        btnRestaurarCarpetasRecomendadas.setOnClickListener {
            ejecutor.execute {
                val nuevas = CarpetasPredeterminadas.readmitirTodas(applicationContext)
                runOnUiThread {
                    val mensaje = if (nuevas.isEmpty()) {
                        "No hay carpetas de WhatsApp nuevas que añadir."
                    } else {
                        "Añadidas ${nuevas.size} carpetas de WhatsApp."
                    }
                    Toast.makeText(this, mensaje, Toast.LENGTH_LONG).show()
                    refrescarTodaLaInterfaz()
                }
            }
        }

        btnFijarWidgetServidor.setOnClickListener {
            val ok = GestorVisibilidad.solicitarFijarWidgetServidor(this)
            if (!ok) {
                Toast.makeText(
                    this,
                    "Añade el widget «Hosts en línea» manualmente desde el selector de widgets de tu launcher.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        btnExportarRespaldoServidor.setOnClickListener {
            mostrarDialogoExportarRespaldoServidor()
        }

        btnRestaurarRespaldoServidor.setOnClickListener {
            iniciarRestauracionRespaldoServidor()
        }

        btnConfigurarPin.setOnClickListener { mostrarDialogoDefinirPin() }
        btnEliminarPin.setOnClickListener { confirmarEliminarPin() }

        btnFijarWidget.setOnClickListener {
            val ok = GestorVisibilidad.solicitarFijarWidget(this)
            if (!ok) {
                Toast.makeText(
                    this,
                    "Añade el widget «Stealth» manualmente desde el selector de widgets de tu pantalla de inicio.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        swOcultarIcono.setOnCheckedChangeListener { _, isChecked ->
            if (ignorandoSwitches) return@setOnCheckedChangeListener
            if (isChecked && !prefs.tienePinConfigurado()) {
                ignorandoSwitches = true
                swOcultarIcono.isChecked = false
                ignorandoSwitches = false
                Toast.makeText(this, "Define primero un PIN antes de ocultar el icono.", Toast.LENGTH_LONG).show()
                return@setOnCheckedChangeListener
            }
            GestorVisibilidad.establecerIconoOculto(this, isChecked)
            actualizarExclusionRecientes()
            Toast.makeText(
                this,
                if (isChecked) "Icono ocultado (Modo Stealth). Usa el widget + PIN para abrir Sigilo." else "Icono restaurado.",
                Toast.LENGTH_LONG
            ).show()
        }

        swSoloWifi.setOnCheckedChangeListener { _, isChecked ->
            if (ignorandoSwitches) return@setOnCheckedChangeListener
            prefs.soloWifi = isChecked
        }

        swIniciarSistema.setOnCheckedChangeListener { _, isChecked ->
            if (ignorandoSwitches) return@setOnCheckedChangeListener
            prefs.iniciarConSistema = isChecked
            if (!esServidor) {
                if (isChecked && prefs.tunelClienteActivo) {
                    GestorInicioAutomatico.asegurarClienteActivo(
                        this,
                        "Inicio automático activado",
                        forzarServicioPrimerPlano = true
                    )
                    Toast.makeText(
                        this,
                        "Inicio automático y recuperación en segundo plano activados.",
                        Toast.LENGTH_SHORT
                    ).show()
                } else if (!isChecked) {
                    GestorInicioAutomatico.detenerPorUsuario(this, cancelarVigilancia = true)
                    Toast.makeText(
                        this,
                        "Inicio automático desactivado.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                actualizarEstadoInicioAutomatico()
            }
        }

        btnAjustesInicioAutoFabricante.setOnClickListener {
            val abrioOem = GestorInicioAutomatico.abrirAjustesInicioAuto(this)
            val aviso = if (abrioOem) {
                "Activa «Inicio automático» para Sigilo para asegurar el arranque tras reinicios o limpiezas."
            } else {
                "En «Batería» elige «Sin restricciones» y permite actividad en segundo plano."
            }
            Toast.makeText(this, aviso, Toast.LENGTH_LONG).show()
        }

        findViewById<Button>(R.id.btnConcederPermisoUbicacion).setOnClickListener {
            solicitarPermisoUbicacionBasico()
        }

        findViewById<Button>(R.id.btnDesactivarUbicacionInicio).setOnClickListener {
            prefs.compartirUbicacionConServidor = false
            actualizarEstadoUbicacionCliente()
            actualizarVisibilidadPermisosAgrupados()
            Toast.makeText(this, "Localización desactivada.", Toast.LENGTH_SHORT).show()
        }

        btnAlternarUbicacionCliente.setOnClickListener {
            if (prefs.compartirUbicacionConServidor) {
                prefs.compartirUbicacionConServidor = false
                actualizarEstadoUbicacionCliente()
                Toast.makeText(this, "Localización desde el Servidor desactivada.", Toast.LENGTH_SHORT).show()
            } else {
                prefs.compartirUbicacionConServidor = true
                val tieneFine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                val tieneCoarse = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                if (!tieneFine && !tieneCoarse) {
                    solicitarPermisoUbicacionBasico()
                } else {
                    Toast.makeText(this, "Localización desde el Servidor activada.", Toast.LENGTH_SHORT).show()
                }
                actualizarEstadoUbicacionCliente()
            }
            actualizarVisibilidadPermisosAgrupados()
        }

        btnPermisoUbicacionFondo.setOnClickListener {
            val tieneFine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val tieneCoarse = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (!tieneFine && !tieneCoarse) {
                solicitarPermisoUbicacionBasico()
            } else {
                abrirAjustesPermisoUbicacion()
            }
        }

        findViewById<Button>(R.id.btnConcederAccesoNotificacionesInicio).setOnClickListener {
            abrirAjustesAccesoNotificaciones()
        }

        findViewById<Button>(R.id.btnDesactivarNotificacionesInicio).setOnClickListener {
            prefs.registrarNotificacionesCliente = false
            actualizarEstadoNotificacionesCliente()
            actualizarVisibilidadPermisosAgrupados()
            Toast.makeText(this, "Registro de notificaciones desactivado.", Toast.LENGTH_SHORT).show()
        }

        btnConcederAccesoNotificaciones.setOnClickListener {
            abrirAjustesAccesoNotificaciones()
        }

        btnAjustesRestringidosNotificaciones.setOnClickListener {
            SesionBloqueo.iniciarFlujoExterno()
            try {
                startActivity(ServicioRegistroNotificaciones.crearIntentDetallesApp(this))
                Toast.makeText(
                    this,
                    "Pulsa el menú ⋮ (arriba derecha) → «Permitir ajustes restringidos» y luego activa el acceso a notificaciones.",
                    Toast.LENGTH_LONG
                ).show()
            } catch (_: Exception) {
                Toast.makeText(this, "Abre Ajustes → Aplicaciones → Sigilo → ⋮ → Permitir ajustes restringidos.", Toast.LENGTH_LONG).show()
            }
        }

        btnAlternarNotificacionesCliente.setOnClickListener {
            if (prefs.registrarNotificacionesCliente) {
                prefs.registrarNotificacionesCliente = false
                ServicioRegistroNotificaciones.invalidarCacheConfigApps()
                actualizarEstadoNotificacionesCliente()
                Toast.makeText(this, "Registro de notificaciones desactivado.", Toast.LENGTH_SHORT).show()
            } else {
                prefs.registrarNotificacionesCliente = true
                ServicioRegistroNotificaciones.invalidarCacheConfigApps()
                actualizarEstadoNotificacionesCliente()
                if (!ServicioRegistroNotificaciones.tieneAccesoNotificaciones(this)) {
                    abrirAjustesAccesoNotificaciones()
                } else {
                    Toast.makeText(this, "Registro de notificaciones activado.", Toast.LENGTH_SHORT).show()
                }
            }
            actualizarVisibilidadPermisosAgrupados()
        }

        btnLimpiarNotificacionesCliente.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Vaciar registro local")
                .setMessage("¿Eliminar el registro local de notificaciones de este dispositivo?")
                .setPositiveButton("Vaciar") { _, _ ->
                    db.limpiarNotificaciones()
                    ServicioRegistroNotificaciones.invalidarCacheConfigApps()
                    actualizarEstadoNotificacionesCliente()
                    Toast.makeText(this, "Registro local vaciado.", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Cancelar", null)
                .show()
        }

        swBloquearCapturas.setOnCheckedChangeListener { _, isChecked ->
            if (ignorandoSwitches) return@setOnCheckedChangeListener
            prefs.bloquearCapturas = isChecked
            if (isChecked) {
                window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }

        swCamuflajeDiagnostico.setOnCheckedChangeListener { _, isChecked ->
            if (ignorandoSwitches) return@setOnCheckedChangeListener
            prefs.camuflajeDiagnostico = isChecked
            camuflajeReveladoTemporal = false
            aplicarCamuflajeSiCorresponde()
            if (!esServidor && prefs.iniciarConSistema && prefs.tunelClienteActivo) {
                GestorInicioAutomatico.asegurarClienteActivo(
                    this,
                    "ActividadPrincipal",
                    forzarServicioPrimerPlano = true
                )
            }
        }

        scrollHistorialEventos.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE ->
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.parent?.requestDisallowInterceptTouchEvent(false)
            }
            false
        }

        btnExportarHistorial.setOnClickListener {
            iniciarExportacionLogTxt()
        }

        btnLimpiarHistorial.setOnClickListener {
            db.limpiarEventos()
            refrescarHistorial()
        }
    }

    private fun cargarValoresIniciales() {
        ignorandoSwitches = true
        try {
            edtNombreDispositivo.setText(prefs.nombreDispositivoLocal)
            edtPuertoServidor.setText(prefs.puertoServidorWan.toString())
            edtPuertoRemotoServidor.setText(PreferenciasSeguras.PUERTO_DEFECTO_WAN.toString())

            edtTailscaleHostnameServidor.setText(prefs.tailscaleHostname)
            edtTailscaleAuthKeyServidor.text?.clear()
            edtTailscaleOAuthClientIdServidor.text?.clear()
            edtTailscaleOAuthClientSecretServidor.text?.clear()
            edtTailscaleOAuthTagServidor.setText(prefs.tailscaleOAuthTag)
            when {
                prefs.tieneOAuthTailscaleConfigurado() -> {
                    txtEstadoOAuthTailscaleServidor.text =
                        "OAuth Client guardado (cifrado · sin caducidad) · Tag: ${prefs.tailscaleOAuthTag}. QR automático y borrado de hosts activos."
                    txtEstadoOAuthTailscaleServidor.setTextColor(getColor(R.color.verde_ok))
                    btnBorrarOAuthTailscaleServidor.visibility = View.VISIBLE
                }
                prefs.tailscaleApiKey.isNotBlank() -> {
                    txtEstadoOAuthTailscaleServidor.text =
                        "API Token anterior guardado (caduca a los 90 días). Sustitúyelo por un OAuth Client para evitar caducidad y habilitar el QR automático."
                    txtEstadoOAuthTailscaleServidor.setTextColor(getColor(R.color.tinta_suave))
                    btnBorrarOAuthTailscaleServidor.visibility = View.VISIBLE
                }
                else -> {
                    btnBorrarOAuthTailscaleServidor.visibility = View.GONE
                }
            }
            mostrarPaginaLoginTailscaleServidor(
                indice = if (prefs.tieneOAuthTailscaleConfigurado()) 1 else 0,
                animar = false
            )
            if (esServidor) {
                pintarEstadoTailscaleServidor(PuenteTailscaleSigilo.estadoActual)
            }
            edtTailscaleHostnameCliente.setText(prefs.tailscaleHostname)
            edtTailscaleAuthKeyCliente.text?.clear()
            mostrarPaginaLoginTailscaleCliente(
                indice = if (prefs.tailscaleAuthKey.isNotBlank()) 1 else 0,
                animar = false
            )
            if (!esServidor) {
                pintarEstadoTailscaleCliente(PuenteTailscaleSigilo.estadoActual)
            }
            actualizarPistasTokensProtegidos()

            swServicioRedActivo.isChecked = if (esServidor) prefs.servidorActivo else prefs.tunelClienteActivo
            swSoloWifi.isChecked = prefs.soloWifi
            swIniciarSistema.isChecked = prefs.iniciarConSistema

            swOcultarIcono.isChecked = GestorVisibilidad.estaIconoOculto(this)
            swBloquearCapturas.isChecked = prefs.bloquearCapturas
            swCamuflajeDiagnostico.isChecked = prefs.camuflajeDiagnostico

            val vActual = ComprobadorActualizaciones.obtenerVersionInstalada(this)
            txtVersionAppActual.text = "Versión instalada: v$vActual"
        } finally {
            ignorandoSwitches = false
        }
    }

    private fun seleccionarPestana(tab: Int) {
        pestanaActual = tab
        panelCarpetas.visibility = if (!esServidor && tab == TAB_CARPETAS) View.VISIBLE else View.GONE
        panelRed.visibility = if (
            tab == TAB_RED || (esServidor && tab == TAB_CLIENTES_SERVIDOR)
        ) View.VISIBLE else View.GONE
        panelSeguridad.visibility = if (tab == TAB_SEGURIDAD) View.VISIBLE else View.GONE

        val colorActivo = getColor(R.color.blanco)
        val colorInactivo = getColor(R.color.tinta_suave)
        val bgActiva = if (esServidor) R.drawable.fondo_tab_activa_servidor else R.drawable.fondo_tab_activa

        fun estilizar(tv: TextView, activa: Boolean) {
            tv.setBackgroundResource(if (activa) bgActiva else R.drawable.fondo_tab_inactiva)
            tv.setTextColor(if (activa) colorActivo else colorInactivo)
            tv.setTypeface(null, if (activa) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }

        if (esServidor) {
            val enClientes = tab == TAB_CLIENTES_SERVIDOR
            val enConexion = tab == TAB_RED
            tarjetaHeroServidor.visibility = if (enClientes) View.VISIBLE else View.GONE
            tarjetaDispositivosVinculados.visibility = if (enClientes) View.VISIBLE else View.GONE
            tarjetaConfigRed.visibility = if (enConexion) View.VISIBLE else View.GONE
            tarjetaAyudaVinculacion.visibility = if (enConexion) View.VISIBLE else View.GONE
            actualizarPermisosYBateria()

            estilizar(tabClientesServidor, enClientes)
            estilizar(tabRed, enConexion)
            estilizar(tabSeguridad, tab == TAB_SEGURIDAD)
        } else {
            tarjetaConfigRed.visibility = View.VISIBLE
            tarjetaDispositivosVinculados.visibility = View.VISIBLE
            tarjetaAyudaVinculacion.visibility = View.GONE
            estilizar(tabCarpetas, tab == TAB_CARPETAS)
            estilizar(tabRed, tab == TAB_RED)
            estilizar(tabSeguridad, tab == TAB_SEGURIDAD)
            if (tab == TAB_RED && prefs.modoConexion == ModoConexion.LOCAL && !DescubrimientoLocalSigilo.estaBuscando()) {
                buscarServidoresLocalesAsync(mostrarToast = false)
            }
            aplicarCamuflajeSiCorresponde()
        }
    }

    private fun refrescarTodaLaInterfaz() {
        actualizarBarraProgreso()
        actualizarPermisosYBateria()
        aplicarModoConexionUi()
        actualizarInfoDispositivoLocal()
        aplicarVisibilidadDirectoriosLocales()
        refrescarListaConfianza()
        if (esServidor) {
            refrescarHistorial()
            actualizarResumenHeroServidor()
            actualizarEstadoCodigoVinculacion()
            actualizarInfoCacheStream()
            txtCarpetaRecepcion.text = "Carpeta de recepción: ${prefs.nombreCarpetaRecepcion}"
            txtEstadoWidgetServidor.text =
                "Widgets activos en inicio: ${GestorVisibilidad.cantidadWidgetsServidorColocados(this)}"
        } else {
            actualizarResumenHeroCliente()
            refrescarListaCarpetas()
            refrescarListaServidoresDescubiertos()
            btnBloquearAhora.visibility = if (prefs.tienePinConfigurado()) View.VISIBLE else View.GONE
            txtEstadoPin.text = if (prefs.tienePinConfigurado()) "PIN activo y protegido" else "PIN no configurado"
            btnEliminarPin.visibility = if (prefs.tienePinConfigurado()) View.VISIBLE else View.GONE
            txtEstadoWidgets.text = "Widgets activos en inicio: ${GestorVisibilidad.cantidadWidgetsColocados(this)}"
            aplicarCamuflajeSiCorresponde()
        }
    }

    private fun actualizarPermisosYBateria() {
        val tieneAlmacenamiento = GestorPermisosAlmacenamiento.tienePermisoCompleto(this)
        val bateriaOk = GestorPermisosAlmacenamiento.estaBateriaSinRestricciones(this)

        if (esServidor) {
            tarjetaPermisoAlmacenamientoServidor.visibility =
                if (!tieneAlmacenamiento && pestanaActual == TAB_CLIENTES_SERVIDOR) View.VISIBLE else View.GONE
        } else {
            tarjetaPermisoAlmacenamiento.visibility = if (tieneAlmacenamiento) View.GONE else View.VISIBLE
            tarjetaBateriaSinRestricciones.visibility = if (bateriaOk) View.GONE else View.VISIBLE
        }

        txtEstadoBateriaRed.text = if (bateriaOk) {
            "Batería: sin restricciones ✓"
        } else {
            "Batería: optimizada (puede cortar el túnel en segundo plano)"
        }
        btnValidarBateriaRed.visibility = if (bateriaOk) View.GONE else View.VISIBLE
        if (!esServidor) {
            actualizarEstadoInicioAutomatico()
            actualizarEstadoUbicacionCliente()
            actualizarEstadoNotificacionesCliente()
        }
        actualizarVisibilidadPermisosAgrupados()
    }

    private fun actualizarVisibilidadPermisosAgrupados() {
        if (esServidor) {
            tarjetaPermisosAgrupados.visibility = View.GONE
            return
        }
        val algunPermisoPendiente = listOf(
            tarjetaPermisoAlmacenamiento,
            tarjetaBateriaSinRestricciones,
            tarjetaPermisoUbicacion,
            tarjetaPermisoNotificaciones
        ).any { it.visibility == View.VISIBLE }
        tarjetaPermisosAgrupados.visibility = if (algunPermisoPendiente) View.VISIBLE else View.GONE
    }

    private fun actualizarEstadoInicioAutomatico() {
        txtEstadoInicioAuto.text = GestorInicioAutomatico.resumenEstadoCliente(this)
        val mostrarBoton = prefs.iniciarConSistema
        btnAjustesInicioAutoFabricante.visibility = if (mostrarBoton) View.VISIBLE else View.GONE
        if (mostrarBoton) {
            val fabricante = Build.MANUFACTURER?.trim().orEmpty()
            btnAjustesInicioAutoFabricante.text =
                if (GestorInicioAutomatico.tieneAjustesInicioAutoFabricante(this) && fabricante.isNotEmpty()) {
                    "Permitir inicio automático ($fabricante)"
                } else {
                    "Ajustes de segundo plano de la app"
                }
        }
    }

    private fun solicitarPermisoUbicacionBasico() {
        requestPermissions(
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ),
            REQ_PERMISO_UBICACION
        )
    }

    private fun abrirAjustesPermisoUbicacion() {
        SesionBloqueo.iniciarFlujoExterno()
        try {
            val i = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
            }
            startActivity(i)
            Toast.makeText(
                this,
                "En «Permisos → Ubicación» selecciona «Permitir todo el tiempo».",
                Toast.LENGTH_LONG
            ).show()
        } catch (_: Exception) {
            Toast.makeText(this, "Abre Ajustes → Aplicaciones → Sigilo → Permisos → Ubicación.", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Abre en Chrome la administración de dispositivos de la cuenta Tailscale.
     * Si Chrome no está instalado o está deshabilitado se usa el navegador por defecto y,
     * como último recurso, el enlace se copia al portapapeles.
     */
    private fun abrirAdminDispositivosTailscale() {
        val url = "https://login.tailscale.com/admin/machines"
        SesionBloqueo.iniciarFlujoExterno()
        val enChrome = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            setPackage("com.android.chrome")
        }
        try {
            startActivity(enChrome)
            return
        } catch (_: Exception) {
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            Toast.makeText(
                this,
                "Chrome no está disponible: se abrió tu navegador habitual.",
                Toast.LENGTH_LONG
            ).show()
            return
        } catch (_: Exception) {
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("Administración Tailscale", url))
        Toast.makeText(
            this,
            "No hay navegador disponible. Enlace copiado al portapapeles: $url",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun abrirAjustesPlayProtect() {
        SesionBloqueo.iniciarFlujoExterno()
        val pantallasPlayProtect = listOf(
            Intent().setClassName(
                "com.google.android.gms",
                "com.google.android.gms.security.settings.VerifyAppsSettingsActivity"
            ),
            Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS)
        )
        for (intento in pantallasPlayProtect) {
            try {
                startActivity(intento)
                Toast.makeText(
                    this,
                    "Pausa o reanuda «Play Protect» en la pantalla abierta.",
                    Toast.LENGTH_LONG
                ).show()
                return
            } catch (_: Exception) {
            }
        }
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=com.google.android.gms"))
            )
            Toast.makeText(this, "Abre Play Store → tu perfil → Play Protect.", Toast.LENGTH_LONG).show()
            return
        } catch (_: Exception) {
        }
        Toast.makeText(
            this,
            "Abre Google Play → perfil → Play Protect para pausar o reanudar la protección.",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun actualizarEstadoUbicacionCliente() {
        val activo = prefs.compartirUbicacionConServidor
        val tieneFine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val tieneCoarse = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val tieneUbicacion = tieneFine || tieneCoarse
        val tieneFondo = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

        tarjetaPermisoUbicacion.visibility =
            if (!esServidor && activo && !tieneUbicacion) View.VISIBLE else View.GONE

        if (!activo) {
            txtEstadoUbicacionCliente.text =
                "Desactivada · El Servidor no puede consultar la ubicación de este teléfono."
            btnPermisoUbicacionFondo.visibility = View.GONE
            btnAlternarUbicacionCliente.text = "Activar localización"
            btnAlternarUbicacionCliente.setBackgroundResource(R.drawable.fondo_boton)
            btnAlternarUbicacionCliente.setTextColor(getColor(R.color.blanco))
            return
        }

        btnAlternarUbicacionCliente.text = "Desactivar localización"
        btnAlternarUbicacionCliente.setBackgroundResource(R.drawable.fondo_boton_peligro)
        btnAlternarUbicacionCliente.setTextColor(getColor(R.color.rojo_alerta))

        if (!tieneUbicacion) {
            txtEstadoUbicacionCliente.text =
                "Activa · Pendiente de conceder el permiso de ubicación en Android."
            btnPermisoUbicacionFondo.text = "Conceder permiso de ubicación"
            btnPermisoUbicacionFondo.visibility = View.VISIBLE
            return
        }
        if (!tieneFondo) {
            txtEstadoUbicacionCliente.text =
                "Activa con la app abierta · Concede «Permitir todo el tiempo» para localizar en segundo plano."
            btnPermisoUbicacionFondo.text = "Permitir ubicación en segundo plano (Ajustes)"
            btnPermisoUbicacionFondo.visibility = View.VISIBLE
        } else {
            txtEstadoUbicacionCliente.text =
                "Activa ✓ · Tu Servidor vinculado puede consultar la ubicación."
            btnPermisoUbicacionFondo.visibility = View.GONE
        }
    }

    private fun abrirAjustesAccesoNotificaciones() {
        SesionBloqueo.iniciarFlujoExterno()
        try {
            startActivity(ServicioRegistroNotificaciones.crearIntentAjustesAcceso())
            val aviso = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                "Activa «Sigilo». Si aparece atenuado, abre primero la ficha de la app → ⋮ → «Permitir ajustes restringidos»."
            } else {
                "Activa el interruptor de «Sigilo» para permitir el registro de notificaciones."
            }
            Toast.makeText(this, aviso, Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            Toast.makeText(this, "Abre Ajustes → Notificaciones → Acceso a notificaciones → Sigilo.", Toast.LENGTH_LONG).show()
        }
    }

    private fun actualizarEstadoNotificacionesCliente() {
        if (esServidor) {
            tarjetaPermisoNotificaciones.visibility = View.GONE
            return
        }
        val activo = prefs.registrarNotificacionesCliente
        val permiso = ServicioRegistroNotificaciones.tieneAccesoNotificaciones(this)

        tarjetaPermisoNotificaciones.visibility = if (activo && !permiso) View.VISIBLE else View.GONE
        btnLimpiarNotificacionesCliente.text = "Vaciar registro local"

        if (!activo) {
            txtEstadoNotificacionesCliente.text =
                "Desactivado · No se registran nuevas notificaciones ni se comparten con el Servidor."
            btnConcederAccesoNotificaciones.visibility = View.GONE
            btnAjustesRestringidosNotificaciones.visibility = View.GONE
            btnAlternarNotificacionesCliente.text = "Activar registro de notificaciones"
            btnAlternarNotificacionesCliente.setBackgroundResource(R.drawable.fondo_boton)
            btnAlternarNotificacionesCliente.setTextColor(getColor(R.color.blanco))
            return
        }

        btnAlternarNotificacionesCliente.text = "Desactivar registro de notificaciones"
        btnAlternarNotificacionesCliente.setBackgroundResource(R.drawable.fondo_boton_peligro)
        btnAlternarNotificacionesCliente.setTextColor(getColor(R.color.rojo_alerta))

        if (!permiso) {
            txtEstadoNotificacionesCliente.text =
                "Activo · Pendiente de conceder «Acceso a notificaciones» en Android."
            btnConcederAccesoNotificaciones.visibility = View.VISIBLE
            btnAjustesRestringidosNotificaciones.visibility =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) View.VISIBLE else View.GONE
        } else {
            txtEstadoNotificacionesCliente.text =
                "Activo ✓ · Consultable únicamente desde Sigilo Servidor."
            btnConcederAccesoNotificaciones.visibility = View.GONE
            btnAjustesRestringidosNotificaciones.visibility = View.GONE
        }
    }

    private fun actualizarResumenHeroCliente() {
        val servidores = db.listarServidoresActivos()
        val conectados = servidores.count { TunelClienteSigilo.estaConectadoAServidor(it.idDispositivo) }
        val enLinea = conectados > 0
        val ultimaTs = servidores.maxOfOrNull { it.ultimaConexion } ?: 0L

        indicadorHeroCliente.setBackgroundResource(
            if (enLinea) R.drawable.esfera_conectado else R.drawable.esfera_desconectado
        )
        txtResumenRed.text = when {
            servidores.isEmpty() -> "Servidor: sin vincular"
            enLinea -> "Servidor en línea ($conectados/${servidores.size})"
            else -> "Servidor desconectado"
        }
        txtUltimaVezHeroCliente.text = if (enLinea) {
            "Conectado ahora · Última conexión: ${formatearUltimaConexion(ultimaTs)}"
        } else {
            "Última vez visto: ${formatearUltimaConexion(ultimaTs)}"
        }
        txtResumenSync.text = prefs.ultimoResumenGlobal.ifBlank { "Sin sincronizaciones todavía" }
        txtAnilloCarpetas.text = db.listarCarpetasActivas().size.toString()
    }

    private fun actualizarResumenHeroServidor() {
        val clientes = db.listarClientesActivos()
        val enLinea = clientes.count { ServidorSigilo.tieneTunelActivo(it.idDispositivo) }
        txtResumenServidorClientes.text = when {
            clientes.isEmpty() -> "Servidor: sin Clientes vinculados"
            else -> "Servidor: $enLinea / ${clientes.size} Cliente(s) en línea"
        }
        txtResumenServidorSync.text = prefs.ultimoResumenGlobal.ifBlank { "Sin sincronizaciones todavía" }
        txtAnilloClientesServidor.text = enLinea.toString()
    }

    private fun actualizarInfoDispositivoLocal() {
        val modo = prefs.modoConexion
        if (esServidor) {
            val ipLocal = ProtocoloWan.obtenerIpLocalDispositivo()
            val puerto = if (ServidorSigilo.estaActivo()) ServidorSigilo.puertoActivo else prefs.puertoServidorWan
            val estadoTcp = if (ServidorSigilo.estaActivo()) "Escuchando TCP :$puerto" else "Detenido"
            val tsSt = PuenteTailscaleSigilo.estadoActual
            val ipTsActiva = tsSt.ipTailscale.ifBlank { prefs.ipTailscaleServidor }
            pintarEstadoTailscaleServidor(tsSt)
            txtInfoDispositivoLocal.text = when (modo) {
                ModoConexion.TAILSCALE -> "Tailscale: ${ipTsActiva.ifBlank { "sin conectar" }}:$puerto · $estadoTcp"
                ModoConexion.LOCAL -> "Wi-Fi local: $ipLocal:$puerto · Descubrimiento LAN activo · $estadoTcp"
            }
            txtHintPortForward.text = when (modo) {
                ModoConexion.TAILSCALE -> "Modo Tailscale integrado: sin app externa ni apertura de puertos en el router."
                ModoConexion.LOCAL -> "Modo Wi-Fi local: los Clientes en tu misma red descubrirán este Servidor automáticamente ($ipLocal:$puerto)."
            }
        } else {
            val conectados = TunelClienteSigilo.cantidadServidoresConectados()
            val etiquetaVia = modo.etiqueta
            val estado = when {
                !prefs.tunelClienteActivo -> "Túnel pausado"
                conectados > 0 -> "Túnel activo ($etiquetaVia) con $conectados Servidor(es)"
                db.listarServidoresActivos().isEmpty() -> "Sin Servidor vinculado"
                else -> "Reconectando por $etiquetaVia…"
            }
            val tsSt = PuenteTailscaleSigilo.estadoActual
            txtInfoDispositivoLocal.text = if (modo == ModoConexion.TAILSCALE && tsSt.estaConectado) {
                "Tailscale: ${tsSt.ipTailscale} · $estado"
            } else {
                "ID: ${prefs.idDispositivoLocal.take(8)} · $estado"
            }
            txtEstadoTunelCliente.text = when (modo) {
                ModoConexion.TAILSCALE -> if (conectados > 0) {
                    "Túnel cifrado extremo a extremo activo por Tailscale."
                } else {
                    "Conecta tu cuenta Tailscale arriba, toca el Servidor de tu red (o escanea su QR) e introduce el código de 6 dígitos."
                }
                ModoConexion.LOCAL -> if (conectados > 0) {
                    "Túnel cifrado activo en Wi-Fi local (baja latencia, sin salir a Internet)."
                } else {
                    "Descubre automáticamente el Servidor en tu Wi-Fi o escribe su IP local, puerto y código de 6 dígitos."
                }
            }
            if (modo == ModoConexion.TAILSCALE) {
                pintarEstadoTailscaleCliente(tsSt)
            }
        }
    }

    private fun cambiarModoConexion(nuevoModo: ModoConexion) {
        if (prefs.modoConexion == nuevoModo) {
            if (!esServidor && nuevoModo == ModoConexion.LOCAL) {
                buscarServidoresLocalesAsync(mostrarToast = false)
            }
            return
        }
        prefs.modoConexion = nuevoModo
        ultimoCodigoQrGenerado = ""
        aplicarModoConexionUi()
        actualizarInfoDispositivoLocal()
        if (esServidor) {
            ServidorSigilo.actualizarEscuchaTailscaleAsync(this)
            if (nuevoModo == ModoConexion.TAILSCALE) {
                sondearEstadoTailscaleAsync(iniciarSiHabilitado = true)
            }
            actualizarEstadoCodigoVinculacion()
        } else {
            if (nuevoModo == ModoConexion.LOCAL) {
                buscarServidoresLocalesAsync(mostrarToast = false)
            } else if (nuevoModo == ModoConexion.TAILSCALE) {
                sondearEstadoTailscaleAsync(iniciarSiHabilitado = true)
            }
            if (prefs.tunelClienteActivo && db.listarServidoresActivos().isNotEmpty()) {
                ejecutor.execute { TunelClienteSigilo.reconectarAhora(applicationContext) }
            }
            refrescarListaConfianza()
        }
        val msgModo = when (nuevoModo) {
            ModoConexion.TAILSCALE -> "Modo de conexión: Tailscale"
            ModoConexion.LOCAL -> "Modo de conexión: Wi-Fi local"
        }
        Toast.makeText(this, msgModo, Toast.LENGTH_SHORT).show()
    }

    private fun aplicarModoConexionUi() {
        val modo = prefs.modoConexion
        val bgActivo = if (esServidor) R.drawable.fondo_boton_verde else R.drawable.fondo_boton
        val bgInactivo = if (esServidor) R.drawable.fondo_boton_secundario_verde else R.drawable.fondo_boton_secundario
        val colorInactivo = getColor(if (esServidor) R.color.verde_servidor else R.color.violeta)
        val colorActivo = getColor(R.color.blanco)

        fun estilizarModo(btn: Button, activo: Boolean) {
            btn.setBackgroundResource(if (activo) bgActivo else bgInactivo)
            btn.setTextColor(if (activo) colorActivo else colorInactivo)
        }
        estilizarModo(btnModoTailscale, modo == ModoConexion.TAILSCALE)
        estilizarModo(btnModoLocal, modo == ModoConexion.LOCAL)

        if (esServidor) {
            txtSubtituloCabecera.text = when (modo) {
                ModoConexion.TAILSCALE -> "Servidor TCP · Tailscale"
                ModoConexion.LOCAL -> "Servidor TCP · Wi-Fi local"
            }
            txtTituloDispositivoRed.text = when (modo) {
                ModoConexion.TAILSCALE -> "Servidor en red Tailscale"
                ModoConexion.LOCAL -> "Servidor en Wi-Fi local"
            }
            bloqueTailscaleServidor.visibility = if (modo == ModoConexion.TAILSCALE) View.VISIBLE else View.GONE
            bloquePuertoServidor.visibility = View.VISIBLE
        } else {
            txtSubtituloCabecera.text = when (modo) {
                ModoConexion.TAILSCALE -> "Cliente cifrado · Tailscale"
                ModoConexion.LOCAL -> "Cliente directo · Wi-Fi local"
            }
            txtTituloDispositivoRed.text = when (modo) {
                ModoConexion.TAILSCALE -> "Cliente en red Tailscale"
                ModoConexion.LOCAL -> "Cliente en Wi-Fi local"
            }
            txtTituloConectarCliente.text = when (modo) {
                ModoConexion.TAILSCALE -> "Conectar con Servidor por Tailscale"
                ModoConexion.LOCAL -> "Conectar con Servidor en Wi-Fi local"
            }
            edtIpPublicaServidor.hint = when (modo) {
                ModoConexion.TAILSCALE -> "IP Tailscale del Servidor (100.x.y.z)"
                ModoConexion.LOCAL -> "IP local del Servidor (o selecciónalo arriba)"
            }
            bloqueTailscaleCliente.visibility = if (modo == ModoConexion.TAILSCALE) View.VISIBLE else View.GONE
            actualizarVisibilidadVinculacionCliente()
        }
    }

    private fun actualizarVisibilidadVinculacionCliente() {
        if (esServidor) return
        val servidores = db.listarServidoresActivos()
        val vinculado = servidores.isNotEmpty()
        bloqueFormularioVinculacionCliente.visibility = if (vinculado) View.GONE else View.VISIBLE
        bloqueDescubrimientoLocalCliente.visibility =
            if (!vinculado && prefs.modoConexion == ModoConexion.LOCAL) View.VISIBLE else View.GONE

        if (vinculado) {
            val nombres = servidores.joinToString(", ") { it.nombre }
            txtEstadoTunelCliente.text = "Vinculado con: $nombres."
        } else if (vinculacionTailscalePendiente == null) {
            txtEstadoTunelCliente.text = when (prefs.modoConexion) {
                ModoConexion.TAILSCALE ->
                    "Escanea el QR, pega un enlace de despliegue (1 uso) o selecciona tu Servidor Tailscale e introduce el código de 6 dígitos."
                ModoConexion.LOCAL ->
                    "Escanea el QR, pega un enlace de despliegue o selecciona tu Servidor en Wi-Fi local e introduce el código de 6 dígitos."
            }
        }
    }

    private fun buscarServidoresLocalesAsync(mostrarToast: Boolean) {
        if (esServidor) return
        btnBuscarServidoresLocales.isEnabled = false
        btnBuscarServidoresLocales.text = "Buscando…"
        txtEstadoDescubrimientoLocal.text = "Buscando servidores Sigilo en tu red Wi-Fi…"
        ejecutor.execute {
            val encontrados = DescubrimientoLocalSigilo.buscarServidoresEnRedLocal(
                applicationContext,
                duracionMs = 2_400L
            ) { parciales ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        pintarServidoresDescubiertos(parciales)
                    }
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                btnBuscarServidoresLocales.isEnabled = true
                btnBuscarServidoresLocales.text = "Buscar"
                pintarServidoresDescubiertos(encontrados)
                if (mostrarToast) {
                    val msg = if (encontrados.isEmpty()) {
                        "No se encontraron servidores Sigilo en la red Wi-Fi actual."
                    } else {
                        "Se encontró ${encontrados.size} servidor(es) en tu red local."
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
                if (encontrados.isNotEmpty() && prefs.modoConexion == ModoConexion.LOCAL &&
                    prefs.tunelClienteActivo && TunelClienteSigilo.cantidadServidoresConectados() == 0 &&
                    db.listarServidoresActivos().isNotEmpty()
                ) {
                    ejecutor.execute { TunelClienteSigilo.reconectarAhora(applicationContext) }
                }
            }
        }
    }

    private fun refrescarListaServidoresDescubiertos() {
        if (esServidor || prefs.modoConexion != ModoConexion.LOCAL) return
        pintarServidoresDescubiertos(DescubrimientoLocalSigilo.listarServidoresDescubiertos())
    }

    private fun pintarServidoresDescubiertos(lista: List<ServidorDescubiertoLocal>) {
        contenedorServidoresLocales.removeAllViews()
        if (lista.isEmpty()) {
            if (!DescubrimientoLocalSigilo.estaBuscando()) {
                txtEstadoDescubrimientoLocal.text =
                    "No se encontraron servidores en esta Wi-Fi. Activa Sigilo Servidor en la misma red y pulsa «Buscar»."
            }
            return
        }
        txtEstadoDescubrimientoLocal.text =
            "${lista.size} servidor(es) descubierto(s) en tu red local · Toca uno para usarlo:"
        val density = resources.displayMetrics.density
        val padH = (12 * density).toInt()
        val padV = (10 * density).toInt()
        val marginTop = (6 * density).toInt()

        for (srv in lista) {
            val yaVinculado = db.obtenerDispositivoPorIdRemoto(srv.idDispositivo) != null
            val fila = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.fondo_tarjeta)
                setPadding(padH, padV, padH, padV)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = marginTop }
            }

            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvNombre = TextView(this).apply {
                text = srv.nombre
                setTextColor(getColor(R.color.tinta))
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            val tvDir = TextView(this).apply {
                text = "${srv.ipLocal}:${srv.puerto}" + if (yaVinculado) " · Ya vinculado" else ""
                setTextColor(getColor(if (yaVinculado) R.color.verde_ok else R.color.tinta_suave))
                textSize = 11f
            }
            col.addView(tvNombre)
            col.addView(tvDir)

            val btnUsar = TextView(this).apply {
                text = if (yaVinculado) "Conectar" else "Usar"
                setTextColor(getColor(R.color.violeta))
                textSize = 12f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setBackgroundResource(R.drawable.fondo_pill_estado)
                setPadding((10 * density).toInt(), (5 * density).toInt(), (10 * density).toInt(), (5 * density).toInt())
            }

            fila.addView(col)
            fila.addView(btnUsar)

            fila.setOnClickListener {
                if (yaVinculado) {
                    db.actualizarIpLocalDispositivo(srv.idDispositivo, srv.ipLocal, srv.puerto, srv.nombre)
                    ejecutor.execute { TunelClienteSigilo.reconectarAhora(applicationContext) }
                    Toast.makeText(
                        this,
                        "Conectando en red local con ${srv.nombre} (${srv.ipLocal}:${srv.puerto})…",
                        Toast.LENGTH_SHORT
                    ).show()
                    refrescarListaConfianza()
                } else {
                    edtIpPublicaServidor.setText(srv.ipLocal)
                    edtPuertoRemotoServidor.setText(srv.puerto.toString())
                    edtCodigoVinculacionCliente.requestFocus()
                    Toast.makeText(
                        this,
                        "Servidor «${srv.nombre}» seleccionado (${srv.ipLocal}:${srv.puerto}). Introduce el código de 6 dígitos.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            contenedorServidoresLocales.addView(fila)
        }
        aplicarCamuflajeSiCorresponde()
    }

    private fun actualizarInfoCacheStream() {
        val res = CacheStreamServidor.obtenerResumen(this)
        txtInfoCacheStream.text =
            "Caché de streaming: ${CacheStreamServidor.formatearTamano(res.bytesTotales)} (${res.cantidadArchivos} arch.)"
    }

    private fun generarNuevoCodigoVinculacion(vigenciaMs: Long = GestorVinculacion.VIGENCIA_MAXIMA_MS) {
        if (!ServidorSigilo.estaActivo()) {
            val puerto = ServidorSigilo.iniciar(this)
            if (puerto <= 0) {
                Toast.makeText(
                    this,
                    ServidorSigilo.ultimoErrorInicio.ifBlank { "Activa el Servidor antes de generar el código." },
                    Toast.LENGTH_LONG
                ).show()
                return
            }
        }
        val codigo = GestorVinculacion.generarCodigoTemporal(vigenciaMs)
        authKeyEfimeraQrActual = ""
        codigoParaAuthKeyQr = ""
        ultimoCodigoQrGenerado = ""
        actualizarEstadoCodigoVinculacion()

        if (prefs.modoConexion == ModoConexion.TAILSCALE && prefs.tieneOAuthTailscaleConfigurado()) {
            txtAvisoQrVinculacion.text = "Generando Auth Key efímera (OAuth) para el QR…"
            ejecutor.execute {
                val res = try {
                    Result.success(
                        ApiTailscaleServidor.generarAuthKeyDesdeOAuth(
                            prefs = prefs,
                            descripcion = "Sigilo QR $codigo"
                        )
                    )
                } catch (e: Exception) {
                    Result.failure(e)
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val codigoActual = GestorVinculacion.obtenerCodigoVigente()?.first
                    if (codigoActual != codigo) return@runOnUiThread
                    res.onSuccess { authKey ->
                        authKeyEfimeraQrActual = authKey
                        codigoParaAuthKeyQr = codigo
                        ultimoCodigoQrGenerado = ""
                        actualizarEstadoCodigoVinculacion()
                    }.onFailure { err ->
                        ultimoCodigoQrGenerado = ""
                        actualizarEstadoCodigoVinculacion()
                        Toast.makeText(
                            this,
                            "QR listo sin Auth Key automática: ${err.message ?: "error OAuth"}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private fun actualizarEstadoCodigoVinculacion() {
        if (!esServidor) return
        val vigente = GestorVinculacion.obtenerCodigoVigente()
        if (vigente == null) {
            cajaCodigoVinculacion.visibility = View.GONE
            filaAccionesEnlaceDespliegue.visibility = View.GONE
            authKeyEfimeraQrActual = ""
            codigoParaAuthKeyQr = ""
            ultimoCodigoQrGenerado = ""
            ProveedorQrServidor.limpiarQrTemporal(this)
            return
        }
        val (codigo, segs) = vigente
        cajaCodigoVinculacion.visibility = View.VISIBLE
        txtCodigoVinculacion.text = "${codigo.substring(0, 3)} ${codigo.substring(3)}"
        txtExpiraCodigo.text = if (segs >= 60L) {
            "Expira en ${segs / 60L} min ${segs % 60L} s · 1 solo uso"
        } else {
            "Expira en ${segs} s · 1 solo uso"
        }

        val modo = prefs.modoConexion
        val ipLocal = ProtocoloWan.obtenerIpLocalDispositivo()
        val puerto = if (ServidorSigilo.estaActivo()) ServidorSigilo.puertoActivo else prefs.puertoServidorWan

        if (modo == ModoConexion.TAILSCALE) {
            val ipTs = PuenteTailscaleSigilo.estadoActual.ipTailscale.ifBlank { prefs.ipTailscaleServidor }
            if (ipTs.isNotBlank() && QrVinculacion.esDireccionValida(ipTs)) {
                val akEfimera = if (codigoParaAuthKeyQr == codigo) authKeyEfimeraQrActual else ""
                val uriQr = QrVinculacion.construirUriTailscale(
                    ipTailscale = ipTs,
                    puerto = puerto,
                    codigo = codigo,
                    nombre = prefs.nombreDispositivoLocal,
                    authKeyEfimera = akEfimera
                )
                if (uriQr != ultimoCodigoQrGenerado) {
                    ultimoCodigoQrGenerado = uriQr
                    val bmp = QrVinculacion.generarBitmapQr(uriQr)
                    if (bmp != null) {
                        imgQrVinculacion.setImageBitmap(bmp)
                        contenedorQrVinculacion.visibility = View.VISIBLE
                        filaAccionesEnlaceDespliegue.visibility = View.VISIBLE
                        txtAvisoQrVinculacion.text = if (akEfimera.isNotBlank()) {
                            "QR y enlace Tailscale + Auth Key efímera (OAuth) listos: $ipTs:$puerto"
                        } else {
                            "QR y enlace Tailscale listos: $ipTs:$puerto"
                        }
                    }
                }
            } else {
                contenedorQrVinculacion.visibility = View.GONE
                filaAccionesEnlaceDespliegue.visibility = View.GONE
                txtAvisoQrVinculacion.text =
                    "Conecta tu cuenta Tailscale arriba para obtener una IP 100.x.y.z y generar el QR y enlace."
            }
            return
        }

        val hostAnunciado = if (ProtocoloWan.esIpPublicaValida(ipLocal)) ipLocal else ""
        if (hostAnunciado.isNotBlank() && QrVinculacion.esDireccionValida(hostAnunciado)) {
            val uriQr = QrVinculacion.construirUri(hostAnunciado, puerto, codigo, prefs.nombreDispositivoLocal)
            if (uriQr != ultimoCodigoQrGenerado) {
                ultimoCodigoQrGenerado = uriQr
                val bmp = QrVinculacion.generarBitmapQr(uriQr)
                if (bmp != null) {
                    imgQrVinculacion.setImageBitmap(bmp)
                    contenedorQrVinculacion.visibility = View.VISIBLE
                    filaAccionesEnlaceDespliegue.visibility = View.VISIBLE
                    txtAvisoQrVinculacion.text = "QR y enlace local listos: $hostAnunciado:$puerto · Misma red Wi-Fi"
                }
            }
        } else {
            contenedorQrVinculacion.visibility = View.GONE
            filaAccionesEnlaceDespliegue.visibility = View.GONE
            txtAvisoQrVinculacion.text = "Conecta este teléfono a una red Wi-Fi para generar el QR y enlace local."
        }
    }

    private fun sondearEstadoTailscaleAsync(iniciarSiHabilitado: Boolean) {
        if (consultandoTailscale) return
        consultandoTailscale = true
        ejecutor.execute {
            val st = try {
                PuenteTailscaleSigilo.consultarEstado(applicationContext, iniciarSiHabilitado = iniciarSiHabilitado)
            } catch (_: Exception) {
                PuenteTailscaleSigilo.estadoActual
            } finally {
                consultandoTailscale = false
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed && prefs.modoConexion == ModoConexion.TAILSCALE) {
                    if (esServidor) {
                        pintarEstadoTailscaleServidor(st)
                        actualizarEstadoCodigoVinculacion()
                    } else {
                        pintarEstadoTailscaleCliente(st)
                    }
                }
            }
        }
    }

    private fun mostrarPaginaLoginTailscaleServidor(indice: Int, animar: Boolean) {
        val destino = indice.coerceIn(0, 1)
        val actual = flipperLoginTailscaleServidor.displayedChild
        if (actual != destino) {
            if (animar) {
                if (destino > actual) {
                    flipperLoginTailscaleServidor.inAnimation =
                        AnimationUtils.loadAnimation(this, R.anim.deslizar_entrada_der)
                    flipperLoginTailscaleServidor.outAnimation =
                        AnimationUtils.loadAnimation(this, R.anim.deslizar_salida_izq)
                } else {
                    flipperLoginTailscaleServidor.inAnimation =
                        AnimationUtils.loadAnimation(this, R.anim.deslizar_entrada_izq)
                    flipperLoginTailscaleServidor.outAnimation =
                        AnimationUtils.loadAnimation(this, R.anim.deslizar_salida_der)
                }
            } else {
                flipperLoginTailscaleServidor.inAnimation = null
                flipperLoginTailscaleServidor.outAnimation = null
            }
            flipperLoginTailscaleServidor.displayedChild = destino
        }
        val enCuenta = destino == 0
        val colorActivo = getColor(R.color.blanco)
        val colorInactivo = getColor(R.color.tinta_suave)

        tabLoginTailscaleCuenta.setBackgroundResource(
            if (enCuenta) R.drawable.fondo_tab_activa_servidor else R.drawable.fondo_tab_inactiva
        )
        tabLoginTailscaleCuenta.setTextColor(if (enCuenta) colorActivo else colorInactivo)
        tabLoginTailscaleCuenta.setTypeface(
            null,
            if (enCuenta) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL
        )

        tabLoginTailscaleOAuth.setBackgroundResource(
            if (!enCuenta) R.drawable.fondo_tab_activa_servidor else R.drawable.fondo_tab_inactiva
        )
        tabLoginTailscaleOAuth.setTextColor(if (!enCuenta) colorActivo else colorInactivo)
        tabLoginTailscaleOAuth.setTypeface(
            null,
            if (!enCuenta) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL
        )

        txtIndicadorSwipeTailscale.text = if (enCuenta) {
            "● ○  Desliza a la izquierda para OAuth Client"
        } else {
            "○ ●  Desliza a la derecha para Cuenta Tailscale"
        }
    }

    private fun pintarEstadoTailscaleServidor(st: EstadoTailscale) {
        if (!esServidor) return
        val puerto = if (ServidorSigilo.estaActivo()) ServidorSigilo.puertoActivo else prefs.puertoServidorWan
        val conectado = st.estaConectado

        contenedorTailscaleConectadoServidor.visibility = if (conectado) View.VISIBLE else View.GONE
        contenedorLoginTailscaleServidor.visibility = if (conectado) View.GONE else View.VISIBLE

        if (conectado) {
            val textoConectado = when {
                st.errorEscucha.isNotBlank() ->
                    "Conectado · IP: ${st.ipTailscale} (aviso escucha: ${st.errorEscucha})"
                ServidorSigilo.estaActivo() ->
                    "Conectado ✓ · IP: ${st.ipTailscale}:$puerto (escuchando)"
                else ->
                    "Conectado ✓ · IP: ${st.ipTailscale} (activa el Servidor para aceptar Clientes)"
            }
            txtEstadoTailscaleServidor.text = textoConectado
            txtEstadoTailscaleServidor.setTextColor(
                getColor(if (st.errorEscucha.isBlank()) R.color.verde_ok else R.color.rojo_alerta)
            )
            if (prefs.tieneOAuthTailscaleConfigurado()) {
                txtDetalleOAuthConectadoServidor.text =
                    "OAuth Client activo · Tag: ${prefs.tailscaleOAuthTag} · QR automático y borrado de hosts listos."
                txtDetalleOAuthConectadoServidor.visibility = View.VISIBLE
            } else {
                txtDetalleOAuthConectadoServidor.visibility = View.GONE
            }
            btnCerrarSesionTailscaleServidor.visibility = View.VISIBLE
        } else {
            val textoLogin = when {
                st.necesitaLogin && st.authUrl.isNotBlank() ->
                    "Pendiente de inicio de sesión · Pulsa el botón de abajo para abrir Tailscale en el navegador."
                st.necesitaLogin ->
                    "Solicitando enlace de inicio de sesión a Tailscale…"
                st.estado == "Starting" ->
                    "Conectando Servidor con Tailscale…"
                st.ultimoError.isNotBlank() ->
                    "Desconectado (${st.ultimoError})"
                else ->
                    "Desconectado · Pulsa «Conectar Tailscale» para iniciar sesión."
            }
            txtEstadoTailscaleLoginServidor.text = textoLogin
            txtEstadoTailscaleLoginServidor.setTextColor(
                getColor(if (st.ultimoError.isNotBlank()) R.color.rojo_alerta else R.color.tinta_suave)
            )
            btnAbrirLoginTailscaleServidor.visibility =
                if (st.authUrl.isNotBlank()) View.VISIBLE else View.GONE
            btnConectarTailscaleServidor.text = "Conectar Tailscale"
        }
    }

    private fun cambiarPaginaLoginTailscalePorSwipe(haciaDerechaEnIndice: Boolean): Boolean {
        return if (esServidor) {
            val actual = flipperLoginTailscaleServidor.displayedChild
            if (haciaDerechaEnIndice && actual == 0) {
                mostrarPaginaLoginTailscaleServidor(1, animar = true)
                true
            } else if (!haciaDerechaEnIndice && actual == 1) {
                mostrarPaginaLoginTailscaleServidor(0, animar = true)
                true
            } else {
                false
            }
        } else {
            val actual = flipperLoginTailscaleCliente.displayedChild
            if (haciaDerechaEnIndice && actual == 0) {
                mostrarPaginaLoginTailscaleCliente(1, animar = true)
                true
            } else if (!haciaDerechaEnIndice && actual == 1) {
                mostrarPaginaLoginTailscaleCliente(0, animar = true)
                true
            } else {
                false
            }
        }
    }

    private fun mostrarPaginaLoginTailscaleCliente(indice: Int, animar: Boolean) {
        val destino = indice.coerceIn(0, 1)
        val actual = flipperLoginTailscaleCliente.displayedChild
        if (actual != destino) {
            if (animar) {
                if (destino > actual) {
                    flipperLoginTailscaleCliente.inAnimation =
                        AnimationUtils.loadAnimation(this, R.anim.deslizar_entrada_der)
                    flipperLoginTailscaleCliente.outAnimation =
                        AnimationUtils.loadAnimation(this, R.anim.deslizar_salida_izq)
                } else {
                    flipperLoginTailscaleCliente.inAnimation =
                        AnimationUtils.loadAnimation(this, R.anim.deslizar_entrada_izq)
                    flipperLoginTailscaleCliente.outAnimation =
                        AnimationUtils.loadAnimation(this, R.anim.deslizar_salida_der)
                }
            } else {
                flipperLoginTailscaleCliente.inAnimation = null
                flipperLoginTailscaleCliente.outAnimation = null
            }
            flipperLoginTailscaleCliente.displayedChild = destino
        }
        val enCuenta = destino == 0
        val colorActivo = getColor(R.color.blanco)
        val colorInactivo = getColor(R.color.tinta_suave)

        tabLoginTailscaleClienteWeb.setBackgroundResource(
            if (enCuenta) R.drawable.fondo_tab_activa else R.drawable.fondo_tab_inactiva
        )
        tabLoginTailscaleClienteWeb.setTextColor(if (enCuenta) colorActivo else colorInactivo)
        tabLoginTailscaleClienteWeb.setTypeface(
            null,
            if (enCuenta) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL
        )

        tabLoginTailscaleClienteToken.setBackgroundResource(
            if (!enCuenta) R.drawable.fondo_tab_activa else R.drawable.fondo_tab_inactiva
        )
        tabLoginTailscaleClienteToken.setTextColor(if (!enCuenta) colorActivo else colorInactivo)
        tabLoginTailscaleClienteToken.setTypeface(
            null,
            if (!enCuenta) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL
        )

        txtIndicadorSwipeTailscaleCliente.text = if (enCuenta) {
            "● ○  Desliza a la izquierda para Token / Auth Key"
        } else {
            "○ ●  Desliza a la derecha para Cuenta Tailscale"
        }
    }

    private fun pintarEstadoTailscaleCliente(st: EstadoTailscale) {
        if (esServidor) return
        val conectado = st.estaConectado

        contenedorTailscaleConectadoCliente.visibility = if (conectado) View.VISIBLE else View.GONE
        contenedorLoginTailscaleCliente.visibility = if (conectado) View.GONE else View.VISIBLE

        if (conectado) {
            txtEstadoTailscaleCliente.text = "Conectado ✓ · IP: ${st.ipTailscale}"
            txtEstadoTailscaleCliente.setTextColor(getColor(R.color.verde_ok))
            btnCerrarSesionTailscaleCliente.visibility = View.VISIBLE
            intentarCompletarVinculacionTailscalePendiente(st)
        } else {
            val textoLogin = when {
                st.necesitaLogin && st.authUrl.isNotBlank() ->
                    "Pendiente de inicio de sesión · Pulsa el botón de abajo para abrir Tailscale en el navegador."
                st.necesitaLogin ->
                    "Solicitando enlace de inicio de sesión a Tailscale…"
                st.estado == "Starting" ->
                    "Conectando con Tailscale…"
                st.ultimoError.isNotBlank() ->
                    "Desconectado (${st.ultimoError})"
                else ->
                    "Desconectado · Pulsa «Conectar Tailscale» para iniciar sesión."
            }
            txtEstadoTailscaleLoginCliente.text = textoLogin
            txtEstadoTailscaleLoginCliente.setTextColor(
                getColor(if (st.ultimoError.isNotBlank()) R.color.rojo_alerta else R.color.tinta_suave)
            )
            btnAbrirLoginTailscaleCliente.visibility =
                if (st.authUrl.isNotBlank()) View.VISIBLE else View.GONE
            btnConectarTailscaleCliente.text = "Conectar Tailscale"

            if (st.ultimoError.isNotBlank()) {
                txtEstadoTailscaleTokenCliente.text = "Error: ${st.ultimoError}"
                txtEstadoTailscaleTokenCliente.setTextColor(getColor(R.color.rojo_alerta))
            } else if (st.estado == "Starting") {
                txtEstadoTailscaleTokenCliente.text = "Conectando con Tailscale…"
                txtEstadoTailscaleTokenCliente.setTextColor(getColor(R.color.tinta_suave))
            } else if (prefs.tailscaleAuthKey.isNotBlank()) {
                txtEstadoTailscaleTokenCliente.text = "Token guardado (cifrado). Pulsa «Conectar con Token» o pega uno nuevo."
                txtEstadoTailscaleTokenCliente.setTextColor(getColor(R.color.tinta_suave))
            } else {
                txtEstadoTailscaleTokenCliente.text = "Pega una Auth Key (tskey-auth-…) para conectar sin abrir el navegador."
                txtEstadoTailscaleTokenCliente.setTextColor(getColor(R.color.tinta_suave))
            }

            if (vinculacionTailscalePendiente != null) {
                txtEstadoTunelCliente.text =
                    "Esperando inicio de sesión en Tailscale… Al volver se completará la vinculación automáticamente."
            }
        }

        val firmaServidores = db.listarServidoresActivos().joinToString(",") {
            "${it.idDispositivo}:${it.ipTailscale}:${TunelClienteSigilo.estaConectadoAServidor(it.idDispositivo)}"
        }
        val firmaPeers = "${st.estado}|$firmaServidores|${st.peers.joinToString(";") { "${it.ip}:${it.nombre}:${it.enLinea}" }}"
        if (firmaPeers == ultimaFirmaPeersTailscale) return
        ultimaFirmaPeersTailscale = firmaPeers
        pintarPeersTailscale(st)
    }

    private fun intentarCompletarVinculacionTailscalePendiente(st: EstadoTailscale) {
        if (esServidor || !st.estaConectado || completandoVinculacionPendiente) return
        val pendiente = vinculacionTailscalePendiente ?: return
        vinculacionTailscalePendiente = null
        if (System.currentTimeMillis() - pendiente.creadaEnMs > 240_000L) {
            Toast.makeText(
                this,
                "Tailscale conectado. El código QR anterior expiró; escanea un QR nuevo.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        completandoVinculacionPendiente = true
        Toast.makeText(this, "Tailscale conectado. Completando vinculación con el Servidor…", Toast.LENGTH_SHORT).show()
        ejecutarVinculacionTailscale(pendiente.hostTailscale, pendiente.puerto, pendiente.codigo)
    }

    private fun coincidePeerConServidor(peer: PeerTailscale, srv: DispositivoConfianza): Boolean {
        if (peer.ip.isNotBlank() && (srv.ipTailscale == peer.ip || srv.ultimaIp == peer.ip)) {
            return true
        }
        val nombreSrvSanitizado = PreferenciasSeguras.sanitizarHostnameTailscale(srv.nombre)
        val nombrePeerSanitizado = PreferenciasSeguras.sanitizarHostnameTailscale(peer.nombre)
        return nombreSrvSanitizado.isNotBlank() &&
            nombreSrvSanitizado.equals(nombrePeerSanitizado, ignoreCase = true)
    }

    private fun esPeerServidorDisponible(peer: PeerTailscale): Boolean {
        val nombre = peer.nombre.lowercase()
        val dns = peer.dnsName.substringBefore('.').lowercase()
        return nombre.contains("servidor") ||
            nombre.contains("server") ||
            nombre.contains("sigilo-srv") ||
            dns.contains("servidor") ||
            dns.contains("server") ||
            dns.contains("sigilo-srv")
    }

    private fun pintarPeersTailscale(st: EstadoTailscale) {
        contenedorPeersTailscale.removeAllViews()
        if (!st.estaConectado) {
            txtEstadoPeersTailscale.text =
                "Cuando inicies sesión en tu cuenta Tailscale aparecerá aquí tu Servidor."
            return
        }
        val servidoresVinculados = db.listarServidoresActivos()
        val peersFiltrados = if (servidoresVinculados.isNotEmpty()) {
            st.peers.filter { peer ->
                servidoresVinculados.any { srv -> coincidePeerConServidor(peer, srv) }
            }
        } else {
            st.peers.filter { peer -> esPeerServidorDisponible(peer) }
        }

        if (peersFiltrados.isEmpty()) {
            txtEstadoPeersTailscale.text = if (servidoresVinculados.isNotEmpty()) {
                "Servidor de control vinculado no visible todavía en tu red Tailscale."
            } else {
                "No se detectaron Servidores disponibles por nombre en Tailscale. Usa el QR, el enlace de 1 uso o escribe la IP Tailscale."
            }
            return
        }

        txtEstadoPeersTailscale.text = if (servidoresVinculados.isNotEmpty()) {
            "Servidor de control en Tailscale:"
        } else {
            "${peersFiltrados.size} Servidor(es) disponible(s) en Tailscale · Toca para seleccionar:"
        }

        val density = resources.displayMetrics.density
        val padH = (12 * density).toInt()
        val padV = (9 * density).toInt()
        val marginTop = (6 * density).toInt()

        for (peer in peersFiltrados) {
            val srvCoincide = servidoresVinculados.firstOrNull { srv ->
                coincidePeerConServidor(peer, srv)
            }
            val conectadoATunel = srvCoincide != null &&
                TunelClienteSigilo.estaConectadoAServidor(srvCoincide.idDispositivo)
            val fila = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.fondo_tarjeta)
                setPadding(padH, padV, padH, padV)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = marginTop }
            }

            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvNombre = TextView(this).apply {
                val sufijoOs = if (peer.os.isNotBlank()) " (${peer.os})" else ""
                text = "${if (peer.enLinea) "● " else "○ "}${peer.nombre}$sufijoOs"
                setTextColor(getColor(R.color.tinta))
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            val tvIp = TextView(this).apply {
                text = peer.ip +
                    (if (peer.enLinea) " · En línea" else " · Inactivo") +
                    (if (srvCoincide != null) " · Vinculado" else "")
                setTextColor(getColor(if (peer.enLinea) R.color.verde_ok else R.color.tinta_suave))
                textSize = 11f
            }
            col.addView(tvNombre)
            col.addView(tvIp)

            val btnUsar = TextView(this).apply {
                text = when {
                    conectadoATunel -> "Conectado"
                    srvCoincide != null -> "Conectar"
                    else -> "Usar"
                }
                setTextColor(getColor(if (conectadoATunel) R.color.verde_ok else R.color.violeta))
                textSize = 12f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setBackgroundResource(
                    if (conectadoATunel) R.drawable.fondo_pill_estado_verde else R.drawable.fondo_pill_estado
                )
                setPadding((10 * density).toInt(), (5 * density).toInt(), (10 * density).toInt(), (5 * density).toInt())
            }

            fila.addView(col)
            fila.addView(btnUsar)

            fila.setOnClickListener {
                if (conectadoATunel && srvCoincide != null) {
                    Toast.makeText(
                        this,
                        "Ya conectado por Tailscale con ${srvCoincide.nombre} (${peer.ip}).",
                        Toast.LENGTH_SHORT
                    ).show()
                } else if (srvCoincide != null) {
                    db.actualizarIpTailscaleDispositivo(srvCoincide.idDispositivo, peer.ip)
                    ejecutor.execute { TunelClienteSigilo.reconectarAhora(applicationContext) }
                    Toast.makeText(this, "Conectando por Tailscale con ${srvCoincide.nombre} (${peer.ip})…", Toast.LENGTH_SHORT).show()
                    refrescarListaConfianza()
                } else if (servidoresVinculados.isEmpty()) {
                    edtIpPublicaServidor.setText(peer.ip)
                    if (edtPuertoRemotoServidor.text.toString().isBlank()) {
                        edtPuertoRemotoServidor.setText(PreferenciasSeguras.PUERTO_DEFECTO_WAN.toString())
                    }
                    edtCodigoVinculacionCliente.requestFocus()
                    Toast.makeText(
                        this,
                        "IP Tailscale ${peer.ip} seleccionada. Introduce el código de 6 dígitos del Servidor.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            contenedorPeersTailscale.addView(fila)
        }
        aplicarCamuflajeSiCorresponde()
    }

    private fun ejecutarVinculacionTailscale(
        hostTailscale: String,
        puerto: Int,
        codigo: String,
        authKeyEfimeraQr: String = ""
    ) {
        if (hostTailscale.isBlank() || !QrVinculacion.esDireccionValida(hostTailscale)) {
            Toast.makeText(this, "Introduce la IP Tailscale (100.x.y.z) del Servidor o selecciónalo arriba.", Toast.LENGTH_SHORT).show()
            return
        }
        if (puerto !in 1..65535) {
            Toast.makeText(this, "Puerto TCP inválido.", Toast.LENGTH_SHORT).show()
            return
        }
        if (codigo.length != 6) {
            Toast.makeText(this, "Introduce el código temporal de 6 dígitos.", Toast.LENGTH_SHORT).show()
            return
        }

        btnConectarServidorDirecto.isEnabled = false
        btnConectarServidorDirecto.text = if (!PuenteTailscaleSigilo.estaConectado()) {
            "Autenticando Tailscale…"
        } else {
            "Vinculando por Tailscale…"
        }
        ejecutor.execute {
            var esperandoLoginWeb = false
            var urlLoginWeb = ""
            var estadoLoginWeb: EstadoTailscale? = null
            val resultado: Result<DispositivoConfianza?> = try {
                if (!PuenteTailscaleSigilo.estaConectado()) {
                    if (authKeyEfimeraQr.isNotBlank()) {
                        // Flujo OAuth (1 paso): Auth Key efímera de un solo uso (10 min), NO se guarda en prefs.
                        PuenteTailscaleSigilo.iniciar(
                            context = applicationContext,
                            authKeyOpcional = authKeyEfimeraQr,
                            forzarReinicio = true
                        )
                        val limiteMs = System.currentTimeMillis() + 22_000L
                        var st = PuenteTailscaleSigilo.estadoActual
                        while (!st.estaConectado && System.currentTimeMillis() < limiteMs) {
                            Thread.sleep(800L)
                            st = PuenteTailscaleSigilo.consultarEstado(applicationContext, iniciarSiHabilitado = false)
                        }
                        if (!st.estaConectado) {
                            throw IllegalStateException(
                                st.ultimoError.ifBlank {
                                    "No se pudo completar la autenticación automática de Tailscale con el QR."
                                }
                            )
                        }
                    } else {
                        // Flujo sin OAuth: arranca tsnet; si tiene sesión guardada conecta solo,
                        // y si requiere login abre automáticamente el navegador y reanuda al volver.
                        vinculacionTailscalePendiente = VinculacionTailscalePendiente(
                            hostTailscale = hostTailscale,
                            puerto = puerto,
                            codigo = codigo
                        )
                        var st = PuenteTailscaleSigilo.iniciar(
                            context = applicationContext,
                            authKeyOpcional = "",
                            forzarReinicio = false
                        )
                        val limiteMs = System.currentTimeMillis() + 12_000L
                        while (!st.estaConectado && st.authUrl.isBlank() && System.currentTimeMillis() < limiteMs) {
                            Thread.sleep(500L)
                            st = PuenteTailscaleSigilo.consultarEstado(applicationContext, iniciarSiHabilitado = false)
                        }
                        if (st.estaConectado) {
                            vinculacionTailscalePendiente = null
                        } else if (st.authUrl.isNotBlank()) {
                            esperandoLoginWeb = true
                            urlLoginWeb = st.authUrl
                            estadoLoginWeb = st
                        } else {
                            vinculacionTailscalePendiente = null
                            throw IllegalStateException(
                                st.ultimoError.ifBlank {
                                    "Tailscale no pudo iniciar sesión. Intenta conectar tu cuenta Tailscale arriba."
                                }
                            )
                        }
                    }
                    if (!esperandoLoginWeb) {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                btnConectarServidorDirecto.text = "Vinculando por Tailscale…"
                            }
                        }
                    }
                }
                if (esperandoLoginWeb) {
                    Result.success(null)
                } else {
                    val srv = ClienteSigilo.vincularConServidorViaTailscale(
                        context = applicationContext,
                        hostTailscale = hostTailscale,
                        puerto = puerto,
                        codigo6Digitos = codigo
                    )
                    Result.success(srv)
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
            runOnUiThread {
                completandoVinculacionPendiente = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                btnConectarServidorDirecto.isEnabled = true
                btnConectarServidorDirecto.text = "Vincular con Servidor"
                if (esperandoLoginWeb && urlLoginWeb.isNotBlank()) {
                    estadoLoginWeb?.let { pintarEstadoTailscaleCliente(it) }
                    Toast.makeText(
                        this,
                        "Inicia sesión en Tailscale en el navegador; al volver se completará la vinculación automáticamente.",
                        Toast.LENGTH_LONG
                    ).show()
                    SesionBloqueo.iniciarFlujoExterno()
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(urlLoginWeb)))
                    } catch (_: Exception) {
                        Toast.makeText(this, "Pulsa el botón verde para abrir el login de Tailscale.", Toast.LENGTH_LONG).show()
                    }
                    return@runOnUiThread
                }
                resultado.onSuccess { srv ->
                    if (srv == null) return@onSuccess
                    vinculacionTailscalePendiente = null
                    edtCodigoVinculacionCliente.setText("")
                    Toast.makeText(
                        this,
                        "Vinculado por Tailscale con ${srv.nombre} (${srv.ipTailscale}:${srv.puerto}).",
                        Toast.LENGTH_LONG
                    ).show()
                    refrescarTodaLaInterfaz()
                }.onFailure { err ->
                    Toast.makeText(
                        this,
                        err.message ?: "No se pudo vincular por Tailscale.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun ejecutarVinculacionDirecta(host: String, puerto: Int, codigo: String) {
        if (host.isBlank() || !QrVinculacion.esDireccionValida(host)) {
            Toast.makeText(this, "Introduce la IP o dominio del Servidor (o selecciónalo en red local).", Toast.LENGTH_SHORT).show()
            return
        }
        if (puerto !in 1..65535) {
            Toast.makeText(this, "Puerto TCP inválido.", Toast.LENGTH_SHORT).show()
            return
        }
        if (codigo.length != 6) {
            Toast.makeText(this, "Introduce el código temporal de 6 dígitos.", Toast.LENGTH_SHORT).show()
            return
        }

        if (ProtocoloWan.esIpPrivada(host) && prefs.modoConexion != ModoConexion.LOCAL) {
            prefs.modoConexion = ModoConexion.LOCAL
        }

        btnConectarServidorDirecto.isEnabled = false
        btnConectarServidorDirecto.text = "Vinculando…"
        ejecutor.execute {
            val resultado = try {
                val srv = ClienteSigilo.vincularConServidor(applicationContext, host, puerto, codigo)
                Result.success(srv)
            } catch (e: Exception) {
                Result.failure(e)
            }
            runOnUiThread {
                btnConectarServidorDirecto.isEnabled = true
                btnConectarServidorDirecto.text = "Vincular con Servidor"
                resultado.onSuccess { srv ->
                    edtCodigoVinculacionCliente.setText("")
                    Toast.makeText(this, "Vinculado con ${srv.nombre} ($host:${srv.puerto}).", Toast.LENGTH_LONG).show()
                    refrescarTodaLaInterfaz()
                }.onFailure { err ->
                    Toast.makeText(this, err.message ?: "No se pudo vincular con el Servidor.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun abrirEscanerQr() {
        SesionBloqueo.iniciarFlujoExterno()
        val i = Intent(this, ActividadEscanerQr::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_ESCANEAR_QR)
    }

    /**
     * La sección «Directorios locales» solo se muestra si el Servidor vinculado lo autoriza
     * (orden remota SET_UI_CONFIG). Sirve para que la lista de carpetas del dispositivo no
     * quede siempre expuesta en la app del Cliente.
     */
    private fun aplicarVisibilidadDirectoriosLocales() {
        val mostrar = !esServidor && prefs.mostrarDirectoriosCliente
        seccionDirectoriosLocales.visibility = if (mostrar) View.VISIBLE else View.GONE
        // Sin acceso a la lista tampoco se ofrece «Agregar carpeta»; sincronizar sigue disponible.
        btnAnadirCarpeta.visibility = if (mostrar) View.VISIBLE else View.GONE
        if (!mostrar) {
            txtSinCarpetas.visibility = View.GONE
            contenedorCarpetas.removeAllViews()
        }
    }

    private fun refrescarListaCarpetas() {
        val carpetas = db.listarCarpetas()
        txtContadorCarpetas.text = carpetas.size.toString()
        txtSinCarpetas.visibility = if (carpetas.isEmpty()) View.VISIBLE else View.GONE
        contenedorCarpetas.removeAllViews()

        val inflater = LayoutInflater.from(this)
        for (c in carpetas) {
            val item = inflater.inflate(R.layout.item_carpeta, contenedorCarpetas, false)
            item.findViewById<TextView>(R.id.txtNombreCarpeta).text = c.nombreMostrar
            item.findViewById<TextView>(R.id.txtDestinoCarpeta).text =
                "Destino: ${c.carpetaRemota} · ${c.direccionSync.etiqueta}"
            item.findViewById<TextView>(R.id.txtEstadoCarpeta).text = c.estadoUltimo

            val swActiva = item.findViewById<Switch>(R.id.swCarpetaActiva)
            swActiva.isChecked = c.activa
            swActiva.setOnCheckedChangeListener { _, checked ->
                db.actualizarOpcionesCarpeta(c.id, checked, c.modoCaliente, c.incluirSubcarpetas, c.carpetaRemota)
                actualizarResumenHeroCliente()
            }

            val chkSub = item.findViewById<CheckBox>(R.id.chkCarpetaSubcarpetas)
            chkSub.isChecked = c.incluirSubcarpetas
            chkSub.setOnCheckedChangeListener { _, checked ->
                db.actualizarOpcionesCarpeta(c.id, c.activa, c.modoCaliente, checked, c.carpetaRemota)
            }

            item.findViewById<Button>(R.id.btnSyncCarpeta).setOnClickListener {
                ejecutor.execute {
                    val res = MotorSincronizacion.sincronizarCarpeta(applicationContext, c.id, "Manual")
                    runOnUiThread {
                        Toast.makeText(this, res.mensaje, Toast.LENGTH_LONG).show()
                        refrescarTodaLaInterfaz()
                    }
                }
            }

            item.findViewById<Button>(R.id.btnEditarCarpeta).setOnClickListener {
                mostrarDialogoEditarDestinoCarpeta(c)
            }

            item.findViewById<Button>(R.id.btnQuitarCarpeta).setOnClickListener {
                AlertDialog.Builder(this)
                    .setTitle("Quitar carpeta")
                    .setMessage("¿Dejar de compartir y sincronizar «${c.nombreMostrar}»?")
                    .setPositiveButton("Quitar") { _, _ ->
                        CarpetasPredeterminadas.descartarSiEsPredeterminada(this, c.uriArbol)
                        db.eliminarCarpeta(c.id)
                        refrescarTodaLaInterfaz()
                    }
                    .setNegativeButton("Cancelar", null)
                    .show()
            }

            contenedorCarpetas.addView(item)
        }
        actualizarTarjetaCarpetasRecomendadas()
        aplicarCamuflajeSiCorresponde()
    }

    /**
     * Muestra la tarjeta de carpetas de WhatsApp solo si en este teléfono hay alguna de esas
     * carpetas, y resume cuántas de ellas están ya añadidas a la sincronización.
     */
    private fun actualizarTarjetaCarpetasRecomendadas() {
        if (esServidor) {
            tarjetaCarpetasRecomendadas.visibility = View.GONE
            return
        }
        val disponibles = CarpetasPredeterminadas.disponibles()
        if (disponibles.isEmpty()) {
            tarjetaCarpetasRecomendadas.visibility = View.GONE
            return
        }
        val registradas = disponibles.count { plantilla ->
            db.obtenerCarpetaPorUri(CarpetasPredeterminadas.identificador(plantilla)) != null
        }
        val hayNormal = disponibles.any { !it.rutaRelativa.contains("com.whatsapp.w4b") }
        val hayBusiness = disponibles.any { it.rutaRelativa.contains("com.whatsapp.w4b") }
        val apps = when {
            hayNormal && hayBusiness -> "WhatsApp y WhatsApp Business detectados"
            hayBusiness -> "WhatsApp Business detectado"
            else -> "WhatsApp detectado"
        }
        txtEstadoCarpetasRecomendadas.text =
            if (registradas == disponibles.size)
                "$apps · las ${disponibles.size} carpetas ya se sincronizan."
            else
                "$apps · $registradas de ${disponibles.size} carpetas añadidas."
        btnRestaurarCarpetasRecomendadas.isEnabled = registradas < disponibles.size
        btnRestaurarCarpetasRecomendadas.alpha =
            if (registradas < disponibles.size) 1f else 0.5f
        tarjetaCarpetasRecomendadas.visibility = View.VISIBLE
    }

    private fun mostrarDialogoEditarDestinoCarpeta(carpeta: CarpetaSincronizacion) {
        val campo = EditText(this).apply {
            setText(carpeta.carpetaRemota)
            isSingleLine = true
            hint = "Nombre de carpeta en el Servidor"
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val cont = android.widget.FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(campo)
        }
        AlertDialog.Builder(this)
            .setTitle("Carpeta destino en Servidor")
            .setView(cont)
            .setPositiveButton("Guardar") { _, _ ->
                val nuevo = campo.text.toString().trim()
                if (nuevo.isNotEmpty()) {
                    db.actualizarOpcionesCarpeta(
                        carpeta.id,
                        carpeta.activa,
                        carpeta.modoCaliente,
                        carpeta.incluirSubcarpetas,
                        nuevo
                    )
                    refrescarListaCarpetas()
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun refrescarListaConfianza() {
        val todos = db.listarDispositivosConfianza().filter { peer ->
            if (esServidor) peer.rolRemoto == RolRemoto.CLIENTE else peer.rolRemoto == RolRemoto.SERVIDOR
        }
        if (!esServidor) {
            actualizarVisibilidadVinculacionCliente()
        }
        txtContadorConfianza.text = todos.size.toString()
        txtSinConfianza.visibility = if (todos.isEmpty()) View.VISIBLE else View.GONE
        contenedorConfianza.removeAllViews()

        val inflater = LayoutInflater.from(this)
        val verde = getColor(R.color.verde_servidor)
        val colorOk = getColor(R.color.verde_ok)
        val colorRojo = getColor(R.color.rojo_alerta)

        for (peer in todos) {
            val item = inflater.inflate(R.layout.item_dispositivo_confianza, contenedorConfianza, false)
            val conectado = if (esServidor) {
                ServidorSigilo.tieneTunelActivo(peer.idDispositivo)
            } else {
                TunelClienteSigilo.estaConectadoAServidor(peer.idDispositivo)
            }

            val chip = item.findViewById<View>(R.id.chipDispositivoConfianza)
            val img = item.findViewById<ImageView>(R.id.imgDispositivoConfianza)
            val indicador = item.findViewById<View>(R.id.indicadorEstadoCliente)
            val txtEstado = item.findViewById<TextView>(R.id.txtEstadoConexionCliente)
            val txtNombre = item.findViewById<TextView>(R.id.txtNombreConfianza)
            val txtRol = item.findViewById<TextView>(R.id.txtRolConfianza)
            val txtDetalle = item.findViewById<TextView>(R.id.txtDetalleConfianza)
            val txtUltimaVez = item.findViewById<TextView>(R.id.txtUltimaVezConfianza)
            val swActivo = item.findViewById<Switch>(R.id.swDispositivoActivo)
            val filaAcciones = item.findViewById<View>(R.id.filaAccionesCliente)
            val btnAbrirDetalle = item.findViewById<Button>(R.id.btnAbrirDetalleCliente)
            val btnProbar = item.findViewById<Button>(R.id.btnProbarDispositivo)
            val btnRevocar = item.findViewById<Button>(R.id.btnRevocarDispositivo)

            txtNombre.text = peer.nombre
            indicador.setBackgroundResource(if (conectado) R.drawable.esfera_conectado else R.drawable.esfera_desconectado)
            txtEstado.text = if (conectado) "En línea" else "Desconectado"
            txtEstado.setTextColor(if (conectado) colorOk else colorRojo)
            txtUltimaVez.text = "Última vez visto: ${formatearUltimaConexion(peer.ultimaConexion)}"

            if (esServidor) {
                chip.setBackgroundResource(R.drawable.fondo_chip_verde)
                img.imageTintList = ColorStateList.valueOf(verde)
                txtRol.setBackgroundResource(R.drawable.fondo_pill_estado_verde)
                txtRol.setTextColor(verde)
                txtRol.text = "Cliente · Toca para abrir detalle"
                txtDetalle.text = if (peer.ultimaIp.isNotBlank()) "Última IP: ${peer.ultimaIp}" else "Esperando conexión del Cliente"

                filaAcciones.visibility = View.VISIBLE
                btnAbrirDetalle.visibility = View.VISIBLE
                btnProbar.setBackgroundResource(R.drawable.fondo_boton_secundario_verde)
                btnProbar.setTextColor(verde)

                val abrirPanelCliente = View.OnClickListener {
                    val i = Intent(this, ActividadDetalleCliente::class.java).apply {
                        putExtra(ActividadDetalleCliente.EXTRA_ID_CLIENTE, peer.idDispositivo)
                    }
                    startActivity(i)
                }
                item.setOnClickListener(abrirPanelCliente)
                btnAbrirDetalle.setOnClickListener(abrirPanelCliente)

                swActivo.visibility = View.VISIBLE
                btnRevocar.visibility = View.VISIBLE
            } else {
                val modoActual = prefs.modoConexion
                txtRol.text = when (modoActual) {
                    ModoConexion.TAILSCALE -> "Servidor · Vinculación permanente (Tailscale)"
                    ModoConexion.LOCAL -> "Servidor · Vinculación permanente (Wi-Fi local)"
                }
                val ipMostrar = peer.ipLocal.ifBlank { peer.ultimaIp }
                txtDetalle.text = when (modoActual) {
                    ModoConexion.TAILSCALE -> {
                        val ipTs = peer.ipTailscale.ifBlank {
                            if (ProtocoloWan.esIpTailscale(peer.ultimaIp)) peer.ultimaIp else ""
                        }
                        if (ipTs.isNotBlank()) {
                            "Tailscale: $ipTs:${peer.puerto}"
                        } else {
                            "Tailscale sin IP asignada · Toca tu Servidor arriba"
                        }
                    }
                    ModoConexion.LOCAL -> "Wi-Fi local: $ipMostrar:${peer.puerto}"
                }
                filaAcciones.visibility = View.GONE
                swActivo.visibility = View.GONE
                btnRevocar.visibility = View.GONE
            }

            if (esServidor) {
                swActivo.isChecked = peer.activo
                swActivo.setOnCheckedChangeListener { _, checked ->
                    db.cambiarEstadoDispositivo(peer.id, checked)
                    if (!checked) ServidorSigilo.desconectarCliente(peer.idDispositivo)
                    refrescarListaConfianza()
                }
            }

            btnProbar.setOnClickListener {
                btnProbar.isEnabled = false
                ejecutor.execute {
                    val msg = try {
                        ClienteSigilo.probarConexion(applicationContext, peer)
                    } catch (e: Exception) {
                        e.message ?: "Sin conexión."
                    }
                    runOnUiThread {
                        btnProbar.isEnabled = true
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        refrescarTodaLaInterfaz()
                    }
                }
            }

            if (esServidor) {
                btnRevocar.setOnClickListener {
                    mostrarDialogoRevocarClienteServidor(peer)
                }
            }

            contenedorConfianza.addView(item)
        }
        aplicarCamuflajeSiCorresponde()
    }

    private fun mostrarDialogoRevocarClienteServidor(peer: DispositivoConfianza) {
        val d = resources.displayMetrics.density
        val pad = (18 * d).toInt()
        val ipTs = when {
            peer.ipTailscale.isNotBlank() && ProtocoloWan.esIpTailscale(peer.ipTailscale) -> peer.ipTailscale.trim()
            peer.ultimaIp.isNotBlank() && ProtocoloWan.esIpTailscale(peer.ultimaIp) -> peer.ultimaIp.trim()
            else -> ""
        }
        val tieneAdminTs = ApiTailscaleServidor.tieneCredencialesAdmin(prefs)

        val cont = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * d).toInt(), pad, (4 * d).toInt())
        }
        val msg = TextView(this).apply {
            text = "¿Eliminar la conexión y confianza con «${peer.nombre}»? No se borrarán los archivos ya sincronizados."
            setTextColor(getColor(R.color.tinta))
            textSize = 13f
        }
        cont.addView(msg)

        var chkCerrarTsCliente: CheckBox? = null
        var chkEliminarDeTailnet: CheckBox? = null
        if (ipTs.isNotBlank()) {
            chkCerrarTsCliente = CheckBox(this).apply {
                text = "Cerrar sesión Tailscale en el Cliente"
                isChecked = true
                textSize = 13f
                setTextColor(getColor(R.color.tinta))
                setPadding(0, (10 * d).toInt(), 0, 0)
            }
            cont.addView(chkCerrarTsCliente)

            if (tieneAdminTs) {
                chkEliminarDeTailnet = CheckBox(this).apply {
                    text = "Eliminar también el dispositivo de Tailscale ($ipTs)"
                    isChecked = true
                    textSize = 13f
                    setTextColor(getColor(R.color.tinta))
                }
                cont.addView(chkEliminarDeTailnet)
            }
        }

        AlertDialog.Builder(this)
            .setTitle("Eliminar conexión de host")
            .setView(cont)
            .setPositiveButton("Eliminar") { _, _ ->
                val cerrarTs = chkCerrarTsCliente?.isChecked == true
                val borrarTailnet = chkEliminarDeTailnet?.isChecked == true
                db.revocarDispositivo(peer.id)
                ejecutor.execute {
                    ServidorSigilo.revocarCliente(peer.idDispositivo, cerrarTailscale = cerrarTs)
                    var detalleTs = ""
                    if (borrarTailnet && ipTs.isNotBlank() && tieneAdminTs) {
                        val resApi = try {
                            ApiTailscaleServidor.eliminarDispositivoDeTailnet(prefs, ipTs, peer.nombre)
                        } catch (e: Exception) {
                            ResultadoApiTailscale(false, e.message ?: "Error eliminando dispositivo de Tailscale.")
                        }
                        detalleTs = "\n${resApi.mensaje}"
                        db.registrarEvento(
                            if (resApi.exito) "TAILSCALE" else "AVISO",
                            resApi.mensaje
                        )
                    }
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            WidgetServidorHosts.actualizarTodos(this)
                            refrescarTodaLaInterfaz()
                            Toast.makeText(
                                this,
                                "Conexión con «${peer.nombre}» eliminada.$detalleTs",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun pegarDesdePortapapelesEn(campo: EditText, etiqueta: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val texto = cm?.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(this)
            ?.toString()
            ?.trim()
            .orEmpty()
        if (texto.isEmpty()) {
            Toast.makeText(this, "El portapapeles está vacío.", Toast.LENGTH_SHORT).show()
            return
        }
        campo.setText(texto)
        campo.setSelection(texto.length)
        Toast.makeText(this, "$etiqueta pegado.", Toast.LENGTH_SHORT).show()
    }

    private fun blindarCampoTokenSecreto(campo: EditText) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            campo.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        // Permite pegar normalmente (mantener pulsado, cursor o barra del teclado),
        // pero elimina Copiar / Cortar / Compartir del menú de selección para impedir extracción.
        val filtrarCopiado = object : android.view.ActionMode.Callback {
            override fun onCreateActionMode(mode: android.view.ActionMode?, menu: android.view.Menu?): Boolean {
                quitarAccionesDeCopiado(menu)
                return true
            }
            override fun onPrepareActionMode(mode: android.view.ActionMode?, menu: android.view.Menu?): Boolean {
                quitarAccionesDeCopiado(menu)
                return false
            }
            override fun onActionItemClicked(mode: android.view.ActionMode?, item: android.view.MenuItem?): Boolean = false
            override fun onDestroyActionMode(mode: android.view.ActionMode?) = Unit

            private fun quitarAccionesDeCopiado(menu: android.view.Menu?) {
                if (menu == null) return
                menu.removeItem(android.R.id.copy)
                menu.removeItem(android.R.id.cut)
                menu.removeItem(android.R.id.copyUrl)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    menu.removeItem(android.R.id.shareText)
                }
            }
        }
        campo.customSelectionActionModeCallback = filtrarCopiado
    }

    private fun actualizarPistasTokensProtegidos() {
        edtTailscaleAuthKeyCliente.hint = if (prefs.tailscaleAuthKey.isNotBlank()) {
            "Token guardado (protegido) · escribe otro para reemplazar"
        } else {
            "Token Tailscale (tskey-auth-…)"
        }
        edtTailscaleAuthKeyServidor.hint = when {
            prefs.tailscaleAuthKey.isNotBlank() ->
                "Token guardado (protegido) · escribe otro para reemplazar"
            prefs.tieneOAuthTailscaleConfigurado() ->
                "Opcional · vacío usará tu OAuth Client guardado"
            else ->
                "Token opcional (tskey-api-… o tskey-auth-…); vacío = OAuth / login web"
        }
        edtTailscaleOAuthClientIdServidor.hint = if (prefs.tailscaleOAuthClientId.isNotBlank()) {
            "OAuth Client ID guardado (protegido) · escribe otro para reemplazar"
        } else {
            "OAuth Client ID (k…)"
        }
        edtTailscaleOAuthClientSecretServidor.hint = if (prefs.tailscaleOAuthClientSecret.isNotBlank()) {
            "OAuth Client Secret guardado (protegido) · escribe otro para reemplazar"
        } else {
            "OAuth Client Secret (tskey-client-…)"
        }
    }

    private fun formatearUltimaConexion(ts: Long): String {
        if (ts <= 0L) return "nunca"
        return SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()).format(Date(ts))
    }

    private fun actualizarBarraProgreso() {
        val p = MotorSincronizacion.progresoActual
        if (!p.enCurso) {
            tarjetaProgresoSync.visibility = View.GONE
            return
        }
        tarjetaProgresoSync.visibility = View.VISIBLE
        txtProgresoDetalle.text = p.detalle.ifBlank { "Sincronizando…" }
        txtProgresoArchivo.text = if (p.totalArchivos > 0) {
            "${p.procesados}/${p.totalArchivos} · ${p.archivoActual}"
        } else {
            p.archivoActual
        }
        barraProgresoSync.isIndeterminate = p.indeterminado
        if (p.indeterminado) {
            txtProgresoPorcentaje.text = "…"
        } else {
            barraProgresoSync.progress = p.porcentaje
            txtProgresoPorcentaje.text = "${p.porcentaje}%"
        }
        btnCancelarSync.isEnabled = !p.cancelando
        btnCancelarSync.text = if (p.cancelando) "Cancelando…" else "Cancelar"
    }

    private fun mostrarDialogoExportarRespaldoServidor() {
        val d = resources.displayMetrics.density
        val pad = (18 * d).toInt()
        val cont = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * d).toInt(), pad, (4 * d).toInt())
        }
        val info = TextView(this).apply {
            text = "Elige una contraseña (mínimo 6 caracteres) para cifrar tu OAuth Client, sesión Tailscale y Clientes vinculados."
            setTextColor(getColor(R.color.tinta_suave))
            textSize = 12.5f
        }
        val edt1 = EditText(this).apply {
            hint = "Contraseña del respaldo"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val edt2 = EditText(this).apply {
            hint = "Confirmar contraseña"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        cont.addView(info)
        cont.addView(edt1)
        cont.addView(edt2)

        AlertDialog.Builder(this)
            .setTitle("Exportar copia cifrada")
            .setView(cont)
            .setPositiveButton("Elegir ubicación") { _, _ ->
                val p1 = edt1.text.toString()
                val p2 = edt2.text.toString()
                if (p1.length < 6) {
                    Toast.makeText(this, "La contraseña debe tener al menos 6 caracteres.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                if (p1 != p2) {
                    Toast.makeText(this, "Las contraseñas no coinciden.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val sello = SimpleDateFormat("yyyyMMdd-HHmm", Locale.getDefault()).format(Date())
                val nombre = "sigilo-servidor-respaldo-$sello.sigilobak"
                contrasenaExportarRespaldoPendiente = p1
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/octet-stream"
                    putExtra(Intent.EXTRA_TITLE, nombre)
                }
                SesionBloqueo.iniciarFlujoExterno()
                try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(intent, REQ_EXPORTAR_RESPALDO_SERVIDOR)
                } catch (_: Exception) {
                    SesionBloqueo.finalizarFlujoExterno()
                    val pass = contrasenaExportarRespaldoPendiente
                    contrasenaExportarRespaldoPendiente = ""
                    exportarRespaldoServidorEnCarpetaLocal(nombre, pass)
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun exportarRespaldoServidorEnUri(uri: Uri, contrasena: String) {
        btnExportarRespaldoServidor.isEnabled = false
        btnExportarRespaldoServidor.text = "Cifrando…"
        ejecutor.execute {
            val res = try {
                val (bytes, resumen) = GestorRespaldoServidor.exportarBytesCifrados(applicationContext, contrasena)
                contentResolver.openOutputStream(uri, "wt")?.use { out ->
                    out.write(bytes)
                    out.flush()
                } ?: throw IllegalStateException("No se pudo escribir el archivo de respaldo.")
                Result.success(resumen)
            } catch (e: Exception) {
                Result.failure(e)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                btnExportarRespaldoServidor.isEnabled = true
                btnExportarRespaldoServidor.text = "Exportar copia"
                res.onSuccess { r ->
                    val detalle = "Copia cifrada guardada · ${r.clientesRestaurados} cliente(s) · " +
                        "OAuth: ${if (r.tieneOAuth) "Sí" else "No"} · Tailscale: ${if (r.tieneEstadoTailscale) "Sí" else "No"}."
                    Toast.makeText(this, detalle, Toast.LENGTH_LONG).show()
                }.onFailure { err ->
                    Toast.makeText(this, err.message ?: "No se pudo exportar la copia.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun exportarRespaldoServidorEnCarpetaLocal(nombreArchivo: String, contrasena: String) {
        btnExportarRespaldoServidor.isEnabled = false
        btnExportarRespaldoServidor.text = "Cifrando…"
        ejecutor.execute {
            val res = try {
                val (bytes, _) = GestorRespaldoServidor.exportarBytesCifrados(applicationContext, contrasena)
                val dir = try {
                    ServidorSigilo.obtenerRaizRecepcionPorDefecto(applicationContext)
                } catch (_: Exception) {
                    getExternalFilesDir(android.os.Environment.DIRECTORY_DOCUMENTS) ?: filesDir
                }
                dir.mkdirs()
                val destino = java.io.File(dir, nombreArchivo)
                destino.writeBytes(bytes)
                Result.success("Copia cifrada guardada en ${destino.absolutePath}")
            } catch (e: Exception) {
                Result.failure(e)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                btnExportarRespaldoServidor.isEnabled = true
                btnExportarRespaldoServidor.text = "Exportar copia"
                res.onSuccess { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
                    .onFailure { Toast.makeText(this, it.message ?: "Error guardando copia.", Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun iniciarRestauracionRespaldoServidor() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        SesionBloqueo.iniciarFlujoExterno()
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_IMPORTAR_RESPALDO_SERVIDOR)
        } catch (_: Exception) {
            SesionBloqueo.finalizarFlujoExterno()
            Toast.makeText(this, "No se encontró selector de archivos para elegir el respaldo.", Toast.LENGTH_LONG).show()
        }
    }

    private fun mostrarDialogoContrasenaRestaurarServidor(uri: Uri) {
        val d = resources.displayMetrics.density
        val pad = (18 * d).toInt()
        val cont = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * d).toInt(), pad, (4 * d).toInt())
        }
        val info = TextView(this).apply {
            text = "Introduce la contraseña con la que cifraste esta copia. Se restaurarán tu OAuth Client, sesión Tailscale y Clientes vinculados."
            setTextColor(getColor(R.color.tinta_suave))
            textSize = 12.5f
        }
        val edt = EditText(this).apply {
            hint = "Contraseña del respaldo"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        cont.addView(info)
        cont.addView(edt)

        AlertDialog.Builder(this)
            .setTitle("Restaurar copia cifrada")
            .setView(cont)
            .setPositiveButton("Restaurar") { _, _ ->
                val pass = edt.text.toString()
                if (pass.isEmpty()) {
                    Toast.makeText(this, "Introduce la contraseña del respaldo.", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                btnRestaurarRespaldoServidor.isEnabled = false
                btnRestaurarRespaldoServidor.text = "Restaurando…"
                ejecutor.execute {
                    val res = try {
                        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                            ?: throw IllegalStateException("No se pudo leer el archivo seleccionado.")
                        if (bytes.size > 16 * 1024 * 1024) {
                            throw IllegalArgumentException("El archivo es demasiado grande para ser un respaldo de Sigilo.")
                        }
                        Result.success(
                            GestorRespaldoServidor.restaurarDesdeBytes(applicationContext, bytes, pass)
                        )
                    } catch (e: Exception) {
                        Result.failure(e)
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        btnRestaurarRespaldoServidor.isEnabled = true
                        btnRestaurarRespaldoServidor.text = "Restaurar copia"
                        res.onSuccess { r ->
                            cargarValoresIniciales()
                            refrescarTodaLaInterfaz()
                            sondearEstadoTailscaleAsync(iniciarSiHabilitado = false)
                            AlertDialog.Builder(this)
                                .setTitle("Respaldo restaurado")
                                .setMessage(
                                    "Servidor «${r.nombreServidor}» restaurado correctamente:\n\n" +
                                        "• Clientes vinculados: ${r.clientesRestaurados}\n" +
                                        "• OAuth Client: ${if (r.tieneOAuth) "Restaurado" else "No incluido"}\n" +
                                        "• Sesión Tailscale: ${if (r.tieneEstadoTailscale) "Restaurada y reconectando" else "Se autenticará con OAuth"}"
                                )
                                .setPositiveButton("Aceptar", null)
                                .show()
                        }.onFailure { err ->
                            Toast.makeText(
                                this,
                                err.message ?: "No se pudo restaurar la copia cifrada.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun refrescarHistorial() {
        if (!esServidor) return
        val eventos = db.listarEventosUltimas24Horas()
        if (eventos.isEmpty()) {
            txtHistorialEventos.text = "Sin eventos en las últimas 24 h."
            return
        }
        val fmt = SimpleDateFormat("dd/MM HH:mm:ss", Locale.getDefault())
        txtHistorialEventos.text = eventos.joinToString("\n") { ev ->
            "[${fmt.format(Date(ev.timestamp))}] ${ev.tipo}: ${ev.mensaje}"
        }
    }

    private fun iniciarExportacionLogTxt() {
        val eventos = db.listarEventosUltimas24Horas()
        if (eventos.isEmpty()) {
            Toast.makeText(this, "No hay eventos en las últimas 24 h para exportar.", Toast.LENGTH_SHORT).show()
            return
        }
        val rolArchivo = if (esServidor) "servidor" else "cliente"
        val sello = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date())
        val nombreArchivo = "sigilo-log-$rolArchivo-$sello.txt"
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/plain"
            putExtra(Intent.EXTRA_TITLE, nombreArchivo)
        }
        SesionBloqueo.iniciarFlujoExterno()
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_EXPORTAR_LOG)
        } catch (_: Exception) {
            SesionBloqueo.finalizarFlujoExterno()
            ejecutor.execute {
                val res = try {
                    val dir = getExternalFilesDir(android.os.Environment.DIRECTORY_DOCUMENTS) ?: filesDir
                    dir.mkdirs()
                    val destino = java.io.File(dir, nombreArchivo)
                    val (contenido, total) = construirTextoLog24h()
                    destino.writeText(contenido, Charsets.UTF_8)
                    Result.success("Log ($total eventos) guardado en ${destino.absolutePath}")
                } catch (e: Exception) {
                    Result.failure(e)
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    res.onSuccess { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
                        .onFailure { Toast.makeText(this, it.message ?: "Error exportando log.", Toast.LENGTH_LONG).show() }
                }
            }
        }
    }

    private fun exportarLogEnUri(uri: Uri) {
        ejecutor.execute {
            val res = try {
                val (contenido, total) = construirTextoLog24h()
                contentResolver.openOutputStream(uri, "wt")?.use { out ->
                    out.write(contenido.toByteArray(Charsets.UTF_8))
                    out.flush()
                } ?: throw IllegalStateException("No se pudo abrir el archivo de destino.")
                Result.success(total)
            } catch (e: Exception) {
                Result.failure(e)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                res.onSuccess { total ->
                    Toast.makeText(this, "Log de 24 h exportado ($total evento(s)).", Toast.LENGTH_LONG).show()
                }.onFailure { err ->
                    Toast.makeText(this, err.message ?: "No se pudo exportar el log.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun construirTextoLog24h(): Pair<String, Int> {
        val eventos = db.listarEventosUltimas24Horas()
        val fmtCab = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        val rol = if (esServidor) "Sigilo Servidor" else "Sigilo Cliente"
        val version = ComprobadorActualizaciones.obtenerVersionInstalada(this)
        val sb = StringBuilder()
        sb.appendLine("====================================================")
        sb.appendLine("$rol v$version - Actividad reciente (últimas 24 h)")
        sb.appendLine("Dispositivo: ${prefs.nombreDispositivoLocal}")
        sb.appendLine("Exportado: ${fmtCab.format(Date())}")
        sb.appendLine("Total de eventos (24 h): ${eventos.size}")
        sb.appendLine("====================================================")
        sb.appendLine()
        for (ev in eventos) {
            sb.append('[')
                .append(fmtCab.format(Date(ev.timestamp)))
                .append("] ")
                .append(ev.tipo)
                .append(": ")
                .appendLine(ev.mensaje)
        }
        return sb.toString() to eventos.size
    }

    private fun comprobarActualizacionesAsync() {
        btnComprobarActualizaciones.isEnabled = false
        txtEstadoActualizacion.text = "Consultando GitHub Releases…"
        ejecutor.execute {
            val resultado = try {
                Result.success(ComprobadorActualizaciones.comprobarActualizacion(applicationContext))
            } catch (e: Exception) {
                Result.failure(e)
            }
            runOnUiThread {
                btnComprobarActualizaciones.isEnabled = true
                resultado.onSuccess { info ->
                    mostrarResultadoActualizacion(info)
                }.onFailure { err ->
                    txtEstadoActualizacion.text = err.message ?: "Error al comprobar actualizaciones."
                }
            }
        }
    }

    private fun mostrarResultadoActualizacion(info: InfoActualizacion) {
        if (!info.hayActualizacion) {
            txtEstadoActualizacion.text = "Tienes la última versión instalada (${info.versionInstalada})."
            return
        }
        txtEstadoActualizacion.text = "Nueva versión disponible: ${info.versionDisponible}"
        val urlDestino = info.urlApk.ifBlank { info.urlRelease }
        AlertDialog.Builder(this)
            .setTitle("Actualización disponible (${info.versionDisponible})")
            .setMessage(info.notas.ifBlank { "Hay una nueva publicación de Sigilo disponible en GitHub." })
            .setPositiveButton("Descargar") { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(urlDestino)))
                } catch (_: Exception) {
                    Toast.makeText(this, "No se pudo abrir el enlace de descarga.", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Más tarde", null)
            .show()
    }

    private fun mostrarDialogoDefinirPin() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = (20 * resources.displayMetrics.density).toInt()
            setPadding(p, p / 2, p, 0)
        }
        val edt1 = EditText(this).apply {
            hint = "Nuevo PIN (4 a 8 dígitos)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        val edt2 = EditText(this).apply {
            hint = "Repite el PIN"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        layout.addView(edt1)
        layout.addView(edt2)

        AlertDialog.Builder(this)
            .setTitle("Configurar PIN de acceso")
            .setView(layout)
            .setPositiveButton("Guardar") { _, _ ->
                val p1 = edt1.text.toString().filter { it.isDigit() }
                val p2 = edt2.text.toString().filter { it.isDigit() }
                when {
                    p1.length !in 4..8 -> Toast.makeText(this, "El PIN debe tener entre 4 y 8 dígitos.", Toast.LENGTH_SHORT).show()
                    p1 != p2 -> Toast.makeText(this, "Los PIN no coinciden.", Toast.LENGTH_SHORT).show()
                    else -> {
                        prefs.guardarPin(p1)
                        SesionBloqueo.marcarDesbloqueada()
                        db.registrarEvento("SEGURIDAD", "PIN de desbloqueo configurado.")
                        refrescarTodaLaInterfaz()
                        Toast.makeText(this, "PIN guardado.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun confirmarEliminarPin() {
        AlertDialog.Builder(this)
            .setTitle("Quitar PIN")
            .setMessage("Si quitas el PIN, también se restaurará el icono en el launcher si estaba oculto. ¿Continuar?")
            .setPositiveButton("Quitar") { _, _ ->
                prefs.eliminarPin()
                if (GestorVisibilidad.estaIconoOculto(this)) {
                    GestorVisibilidad.establecerIconoOculto(this, false)
                    ignorandoSwitches = true
                    swOcultarIcono.isChecked = false
                    ignorandoSwitches = false
                    actualizarExclusionRecientes()
                }
                db.registrarEvento("SEGURIDAD", "PIN eliminado.")
                refrescarTodaLaInterfaz()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun estaCamuflajeBloqueando(): Boolean {
        return !esServidor && prefs.camuflajeDiagnostico && !camuflajeReveladoTemporal
    }

    private fun aplicarCamuflajeSiCorresponde() {
        if (esServidor) {
            capaCamuflajeDiagnostico.visibility = View.GONE
            raizPrincipal.visibility = View.VISIBLE
            return
        }
        val activo = estaCamuflajeBloqueando()
        if (activo) {
            raizPrincipal.visibility = View.GONE
            capaCamuflajeDiagnostico.visibility = View.VISIBLE
            CamuflajeDiagnostico.iniciarConsola(this, capaCamuflajeDiagnostico)
            actualizarAparienciaBarrasSistema(modoOscuroConsola = true)
        } else {
            CamuflajeDiagnostico.detenerConsola()
            capaCamuflajeDiagnostico.visibility = View.GONE
            raizPrincipal.visibility = View.VISIBLE
            actualizarAparienciaBarrasSistema(modoOscuroConsola = false)
        }
    }

    private fun actualizarAparienciaBarrasSistema(modoOscuroConsola: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val ctrl = window.insetsController ?: return
            val mascara = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            ctrl.setSystemBarsAppearance(if (modoOscuroConsola) 0 else mascara, mascara)
        }
    }

    private fun estaDentroDeVista(vista: View, ev: MotionEvent): Boolean {
        val loc = IntArray(2)
        vista.getLocationOnScreen(loc)
        return ev.rawX >= loc[0] && ev.rawX <= loc[0] + vista.width &&
            ev.rawY >= loc[1] && ev.rawY <= loc[1] + vista.height
    }

    private fun actualizarExclusionRecientes() {
        if (esServidor) return
        try {
            val oculto = GestorVisibilidad.estaIconoOculto(this)
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            am?.appTasks?.forEach { it.setExcludeFromRecents(oculto) }
        } catch (_: Exception) {
        }
    }

    private fun lanzarSelectorCarpeta(requestCode: Int) {
        SesionBloqueo.iniciarFlujoExterno()
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, requestCode)
    }

    private fun tomarPermisoPersistenteSaf(treeUri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: Exception) {
        }
    }

    private fun abrirPantallaDesbloqueo() {
        val intent = Intent(this, ActividadDesbloqueo::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(ActividadDesbloqueo.EXTRA_FORZAR_PIN, true)
        }
        startActivity(intent)
        finish()
    }

    private fun capturarDeepLinkDespliegue(intentRecibido: Intent?) {
        val dataStr = intentRecibido?.dataString?.trim().orEmpty()
        if (dataStr.startsWith("sigilo://pair", ignoreCase = true)) {
            uriDesplieguePendiente = dataStr
            intentRecibido?.data = null
        }
    }

    private fun consumirUriDesplieguePendienteSiExiste() {
        val pendiente = uriDesplieguePendiente ?: return
        uriDesplieguePendiente = null
        seleccionarPestana(TAB_RED)
        procesarUriVinculacion(pendiente)
    }

    private fun mostrarDialogoPegarEnlaceDespliegue(valorInicial: String = "") {
        val campo = EditText(this).apply {
            hint = "sigilo://pair?… o SIGILO1-…"
            if (valorInicial.isNotBlank()) setText(valorInicial)
            maxLines = 4
        }
        val pad = (18 * resources.displayMetrics.density).toInt()
        val cont = android.widget.FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(campo)
        }
        AlertDialog.Builder(this)
            .setTitle("Enlace de despliegue (1 uso)")
            .setMessage("Pega el enlace sigilo://pair?… o el código SIGILO1-… generado en Sigilo Servidor.")
            .setView(cont)
            .setPositiveButton("Vincular") { _, _ ->
                val texto = campo.text.toString().trim()
                if (!procesarUriVinculacion(texto)) {
                    Toast.makeText(
                        this,
                        "Enlace o código de despliegue no válido. Genera uno nuevo en Sigilo Servidor.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun procesarUriVinculacion(textoBruto: String): Boolean {
        val datos = QrVinculacion.parsearQrVinculacion(textoBruto) ?: return false
        procesarDatosVinculacion(datos)
        return true
    }

    private fun procesarDatosVinculacion(datos: com.ea.sigilo.red.DatosQrVinculacion) {
        if (esServidor) return
        if (datos.ipTailscale.isNotBlank() && datos.puerto in 1..65535 && datos.codigo.length == 6) {
            prefs.modoConexion = ModoConexion.TAILSCALE
            edtIpPublicaServidor.setText(datos.ipTailscale)
            edtPuertoRemotoServidor.setText(datos.puerto.toString())
            edtCodigoVinculacionCliente.setText(datos.codigo)
            aplicarModoConexionUi()
            ejecutarVinculacionTailscale(datos.ipTailscale, datos.puerto, datos.codigo, datos.authKeyTailscale)
        } else if (datos.host.isNotBlank() && datos.puerto in 1..65535 && datos.codigo.length == 6) {
            prefs.modoConexion = ModoConexion.LOCAL
            edtIpPublicaServidor.setText(datos.host)
            edtPuertoRemotoServidor.setText(datos.puerto.toString())
            edtCodigoVinculacionCliente.setText(datos.codigo)
            aplicarModoConexionUi()
            ejecutarVinculacionDirecta(datos.host, datos.puerto, datos.codigo)
        } else {
            Toast.makeText(this, "Datos de despliegue incompletos o caducados.", Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        @Volatile
        private var uriDesplieguePendiente: String? = null

        const val EXTRA_TAB_INICIAL = "extra_tab_inicial"
        const val TAB_CARPETAS = 0
        const val TAB_CLIENTES_SERVIDOR = 1
        const val TAB_RED = 2
        const val TAB_SEGURIDAD = 3

        private const val REQ_ELEGIR_CARPETA_LOCAL = 2001
        private const val REQ_ELEGIR_CARPETA_RECEPCION = 2002
        private const val REQ_ESCANEAR_QR = 2003
        private const val REQ_PERMISO_CAMARA = 2004
        private const val REQ_EXPORTAR_LOG = 2005
        private const val REQ_EXPORTAR_RESPALDO_SERVIDOR = 2006
        private const val REQ_IMPORTAR_RESPALDO_SERVIDOR = 2007
        private const val REQ_PERMISO_UBICACION = 2008
    }
}
