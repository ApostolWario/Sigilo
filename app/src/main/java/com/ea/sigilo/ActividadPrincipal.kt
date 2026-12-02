package com.ea.sigilo

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.BroadcastReceiver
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
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.ea.sigilo.datos.BaseDatosSync
import com.ea.sigilo.datos.CarpetaSincronizacion
import com.ea.sigilo.datos.DispositivoConfianza
import com.ea.sigilo.datos.EstiloWidget
import com.ea.sigilo.datos.ModoConexion
import com.ea.sigilo.datos.PeerTailscale
import com.ea.sigilo.datos.PreferenciasSeguras
import com.ea.sigilo.datos.RolRemoto
import com.ea.sigilo.datos.ServidorDescubiertoLocal
import com.ea.sigilo.datos.SesionBloqueo
import com.ea.sigilo.red.ActividadDetalleCliente
import com.ea.sigilo.red.ActividadEscanerQr
import com.ea.sigilo.red.ActividadExploradorRemoto
import com.ea.sigilo.red.ApiTailscaleServidor
import com.ea.sigilo.red.CacheStreamServidor
import com.ea.sigilo.red.ClienteSigilo
import com.ea.sigilo.red.ComprobadorActualizaciones
import com.ea.sigilo.red.DescubrimientoLocalSigilo
import com.ea.sigilo.red.EstadoTailscale
import com.ea.sigilo.red.GestorVinculacion
import com.ea.sigilo.red.InfoActualizacion
import com.ea.sigilo.red.ProtocoloWan
import com.ea.sigilo.red.PuenteRelaySigilo
import com.ea.sigilo.red.PuenteTailscaleSigilo
import com.ea.sigilo.red.QrVinculacion
import com.ea.sigilo.red.ResultadoApiTailscale
import com.ea.sigilo.red.ServidorSigilo
import com.ea.sigilo.red.TunelClienteSigilo
import com.ea.sigilo.seguridad.ActividadDesbloqueo
import com.ea.sigilo.seguridad.CamuflajeDiagnostico
import com.ea.sigilo.seguridad.GestorPermisosAlmacenamiento
import com.ea.sigilo.seguridad.GestorVisibilidad
import com.ea.sigilo.sincronizacion.ExploradorSaf
import com.ea.sigilo.sincronizacion.GestorInicioAutomatico
import com.ea.sigilo.sincronizacion.MotorSincronizacion
import com.ea.sigilo.sincronizacion.ServicioInicioCliente
import com.ea.sigilo.widget.WidgetAcceso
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
    private lateinit var tarjetaPermisoAlmacenamiento: View
    private lateinit var tarjetaBateriaSinRestricciones: View
    private lateinit var txtContadorCarpetas: TextView
    private lateinit var txtSinCarpetas: TextView
    private lateinit var contenedorCarpetas: LinearLayout

    // Panel 2: Conexión Internet / Clientes
    private lateinit var tarjetaHeroServidor: View
    private lateinit var txtResumenServidorClientes: TextView
    private lateinit var txtResumenServidorSync: TextView
    private lateinit var txtAnilloClientesServidor: TextView
    private lateinit var btnSincronizarServidorGlobal: Button
    private lateinit var tarjetaPermisoAlmacenamientoServidor: View
    private lateinit var chipRedLocal: View
    private lateinit var imgRedLocal: ImageView
    private lateinit var txtTituloDispositivoRed: TextView
    private lateinit var txtInfoDispositivoLocal: TextView
    private lateinit var edtNombreDispositivo: EditText
    private lateinit var btnGuardarNombreDispositivo: Button
    private lateinit var swServicioRedActivo: Switch
    private lateinit var btnModoInternet: Button
    private lateinit var btnModoLocal: Button
    private lateinit var btnModoTailscale: Button
    private lateinit var btnModoRelay: Button
    private lateinit var txtEstadoBateriaRed: TextView
    private lateinit var btnValidarBateriaRed: Button

    // Controles Servidor
    private lateinit var seccionControlesServidor: View
    private lateinit var bloqueHostPublicoServidor: View
    private lateinit var edtHostPublicoServidor: EditText
    private lateinit var btnDetectarIpPublica: Button
    private lateinit var bloqueTailscaleServidor: View
    private lateinit var txtEstadoTailscaleServidor: TextView
    private lateinit var edtIpTailscaleServidor: EditText
    private lateinit var btnDetectarIpTailscaleServidor: Button
    private lateinit var edtTailscaleApiKeyServidor: EditText
    private lateinit var swTailscaleAutoSinExpiracionServidor: Switch
    private lateinit var btnGuardarApiTailscaleServidor: Button
    private lateinit var txtEstadoApiTailscaleServidor: TextView
    private lateinit var bloquePuertoServidor: View
    private lateinit var edtPuertoServidor: EditText
    private lateinit var btnAplicarRedServidor: Button
    private lateinit var txtHintPortForward: TextView
    private lateinit var bloqueRelayServidor: View
    private lateinit var txtEstadoRelayServidor: TextView
    private lateinit var edtRelayHostServidor: EditText
    private lateinit var edtRelayPuertoServidor: EditText
    private lateinit var edtRelayTokenServidor: EditText
    private lateinit var swRelayTlsServidor: Switch
    private lateinit var btnAplicarRelayServidor: Button
    private lateinit var btnProbarRelayServidor: Button
    private lateinit var txtCarpetaRecepcion: TextView
    private lateinit var txtInfoCacheStream: TextView
    private lateinit var btnVaciarCacheStream: Button
    private lateinit var cajaCodigoVinculacion: View
    private lateinit var txtCodigoVinculacion: TextView
    private lateinit var txtExpiraCodigo: TextView
    private lateinit var contenedorQrVinculacion: View
    private lateinit var imgQrVinculacion: ImageView
    private lateinit var txtAvisoQrVinculacion: TextView
    private lateinit var btnGenerarCodigo: Button

    // Controles Cliente conexión directa (Internet / Red local / Relay)
    private lateinit var tarjetaConectarServidorCliente: View
    private lateinit var txtTituloConectarCliente: TextView
    private lateinit var txtEstadoTunelCliente: TextView
    private lateinit var bloqueDescubrimientoLocalCliente: View
    private lateinit var btnBuscarServidoresLocales: Button
    private lateinit var txtEstadoDescubrimientoLocal: TextView
    private lateinit var contenedorServidoresLocales: LinearLayout
    private lateinit var bloqueTailscaleCliente: View
    private lateinit var txtEstadoTailscaleCliente: TextView
    private lateinit var edtTailscaleHostnameCliente: EditText
    private lateinit var edtTailscaleAuthKeyCliente: EditText
    private lateinit var btnConectarTailscaleCliente: Button
    private lateinit var btnCerrarSesionTailscaleCliente: Button
    private lateinit var btnAbrirLoginTailscaleCliente: Button
    private lateinit var txtEstadoPeersTailscale: TextView
    private lateinit var contenedorPeersTailscale: LinearLayout
    private lateinit var bloqueRelayCliente: View
    private lateinit var edtRelayHostCliente: EditText
    private lateinit var edtRelayPuertoCliente: EditText
    private lateinit var edtRelayTokenCliente: EditText
    private lateinit var edtServerIdRelayCliente: EditText
    private lateinit var swRelayTlsCliente: Switch
    private lateinit var btnGuardarRelayCliente: Button
    private lateinit var edtIpPublicaServidor: EditText
    private lateinit var edtPuertoRemotoServidor: EditText
    private lateinit var edtCodigoVinculacionCliente: EditText
    private lateinit var btnConectarServidorDirecto: Button
    private lateinit var btnEscanearQr: Button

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
    private lateinit var tarjetaWidgetServidor: View
    private lateinit var txtEstadoWidgetServidor: TextView
    private lateinit var btnFijarWidgetServidor: Button
    private lateinit var tarjetaPinSeguridad: View
    private lateinit var txtEstadoPin: TextView
    private lateinit var btnConfigurarPin: Button
    private lateinit var btnEliminarPin: Button
    private lateinit var tarjetaOcultacionWidget: View
    private lateinit var txtEstadoWidgets: TextView
    private lateinit var btnFijarWidget: Button
    private lateinit var spEstiloWidget: Spinner
    private lateinit var edtTituloWidget: EditText
    private lateinit var btnGuardarWidget: Button
    private lateinit var swOcultarIcono: Switch
    private lateinit var swCamuflajeDiagnostico: Switch
    private lateinit var tarjetaPreferenciasCliente: View
    private lateinit var swSoloWifi: Switch
    private lateinit var swIniciarSistema: Switch
    private lateinit var txtEstadoInicioAuto: TextView
    private lateinit var btnAjustesInicioAutoFabricante: Button
    private lateinit var swBloquearCapturas: Switch
    private lateinit var btnLimpiarHistorial: TextView
    private lateinit var txtHistorialEventos: TextView

    private var ignorandoSwitches: Boolean = false
    private var ultimoCodigoQrGenerado: String = ""
    @Volatile
    private var consultandoTailscale: Boolean = false
    private var ultimaFirmaPeersTailscale: String = ""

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
            if (prefs.servidorActivo) {
                ServidorSigilo.iniciar(this)
            }
            if (prefs.hostPublicoServidor.isBlank() && prefs.ipPublicaDetectada.isBlank()) {
                detectarIpPublicaAsync(mostrarToast = false)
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
            if (tabSolicitada == TAB_SEGURIDAD) TAB_SEGURIDAD else TAB_RED
        } else {
            when (tabSolicitada) {
                TAB_CARPETAS, TAB_RED, TAB_SEGURIDAD -> tabSolicitada
                else -> TAB_CARPETAS
            }
        }
        seleccionarPestana(tabInicial)
        refrescarTodaLaInterfaz()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        val tabSolicitada = intent?.getIntExtra(EXTRA_TAB_INICIAL, -1) ?: -1
        if (esServidor && (tabSolicitada == TAB_RED || tabSolicitada == TAB_SEGURIDAD)) {
            seleccionarPestana(tabSolicitada)
        } else if (!esServidor && (tabSolicitada == TAB_CARPETAS || tabSolicitada == TAB_RED || tabSolicitada == TAB_SEGURIDAD)) {
            seleccionarPestana(tabSolicitada)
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
        refrescarTodaLaInterfaz()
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
        if (resultCode != RESULT_OK || data == null) return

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
                val host = data.getStringExtra(ActividadEscanerQr.EXTRA_HOST).orEmpty()
                val puerto = data.getIntExtra(ActividadEscanerQr.EXTRA_PUERTO, PreferenciasSeguras.PUERTO_DEFECTO_WAN)
                val codigo = data.getStringExtra(ActividadEscanerQr.EXTRA_CODIGO).orEmpty()
                val relayHost = data.getStringExtra(ActividadEscanerQr.EXTRA_RELAY_HOST).orEmpty()
                val relayPuerto = data.getIntExtra(ActividadEscanerQr.EXTRA_RELAY_PUERTO, 0)
                val serverId = data.getStringExtra(ActividadEscanerQr.EXTRA_SERVER_ID).orEmpty()
                val relayToken = data.getStringExtra(ActividadEscanerQr.EXTRA_RELAY_TOKEN).orEmpty()
                val relayTls = data.getBooleanExtra(ActividadEscanerQr.EXTRA_RELAY_TLS, true)
                val ipTailscale = data.getStringExtra(ActividadEscanerQr.EXTRA_TAILSCALE_IP).orEmpty()

                if (ipTailscale.isNotBlank() && puerto in 1..65535 && codigo.length == 6) {
                    prefs.modoConexion = ModoConexion.TAILSCALE
                    edtIpPublicaServidor.setText(ipTailscale)
                    edtPuertoRemotoServidor.setText(puerto.toString())
                    edtCodigoVinculacionCliente.setText(codigo)
                    aplicarModoConexionUi()
                    ejecutarVinculacionTailscale(ipTailscale, puerto, codigo)
                } else if (relayHost.isNotBlank() && relayPuerto in 1..65535 && serverId.isNotBlank() && codigo.length == 6) {
                    prefs.modoConexion = ModoConexion.RELAY
                    edtRelayHostCliente.setText(relayHost)
                    edtRelayPuertoCliente.setText(relayPuerto.toString())
                    edtRelayTokenCliente.setText(relayToken)
                    edtServerIdRelayCliente.setText(serverId)
                    swRelayTlsCliente.isChecked = relayTls
                    edtCodigoVinculacionCliente.setText(codigo)
                    aplicarModoConexionUi()
                    ejecutarVinculacionRelay(relayHost, relayPuerto, relayToken, relayTls, serverId, codigo)
                } else if (host.isNotBlank() && codigo.length == 6) {
                    edtIpPublicaServidor.setText(host)
                    edtPuertoRemotoServidor.setText(puerto.toString())
                    edtCodigoVinculacionCliente.setText(codigo)
                    ejecutarVinculacionDirecta(host, puerto, codigo)
                }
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
        tarjetaBateriaSinRestricciones = findViewById(R.id.tarjetaBateriaSinRestricciones)
        txtContadorCarpetas = findViewById(R.id.txtContadorCarpetas)
        txtSinCarpetas = findViewById(R.id.txtSinCarpetas)
        contenedorCarpetas = findViewById(R.id.contenedorCarpetas)

        tarjetaHeroServidor = findViewById(R.id.tarjetaHeroServidor)
        txtResumenServidorClientes = findViewById(R.id.txtResumenServidorClientes)
        txtResumenServidorSync = findViewById(R.id.txtResumenServidorSync)
        txtAnilloClientesServidor = findViewById(R.id.txtAnilloClientesServidor)
        btnSincronizarServidorGlobal = findViewById(R.id.btnSincronizarServidorGlobal)
        tarjetaPermisoAlmacenamientoServidor = findViewById(R.id.tarjetaPermisoAlmacenamientoServidor)
        chipRedLocal = findViewById(R.id.chipRedLocal)
        imgRedLocal = findViewById(R.id.imgRedLocal)
        txtTituloDispositivoRed = findViewById(R.id.txtTituloDispositivoRed)
        txtInfoDispositivoLocal = findViewById(R.id.txtInfoDispositivoLocal)
        edtNombreDispositivo = findViewById(R.id.edtNombreDispositivo)
        btnGuardarNombreDispositivo = findViewById(R.id.btnGuardarNombreDispositivo)
        swServicioRedActivo = findViewById(R.id.swServicioRedActivo)
        btnModoInternet = findViewById(R.id.btnModoInternet)
        btnModoLocal = findViewById(R.id.btnModoLocal)
        btnModoTailscale = findViewById(R.id.btnModoTailscale)
        btnModoRelay = findViewById(R.id.btnModoRelay)
        txtEstadoBateriaRed = findViewById(R.id.txtEstadoBateriaRed)
        btnValidarBateriaRed = findViewById(R.id.btnValidarBateriaRed)

        seccionControlesServidor = findViewById(R.id.seccionControlesServidor)
        bloqueHostPublicoServidor = findViewById(R.id.bloqueHostPublicoServidor)
        edtHostPublicoServidor = findViewById(R.id.edtHostPublicoServidor)
        btnDetectarIpPublica = findViewById(R.id.btnDetectarIpPublica)
        bloqueTailscaleServidor = findViewById(R.id.bloqueTailscaleServidor)
        txtEstadoTailscaleServidor = findViewById(R.id.txtEstadoTailscaleServidor)
        edtIpTailscaleServidor = findViewById(R.id.edtIpTailscaleServidor)
        btnDetectarIpTailscaleServidor = findViewById(R.id.btnDetectarIpTailscaleServidor)
        edtTailscaleApiKeyServidor = findViewById(R.id.edtTailscaleApiKeyServidor)
        swTailscaleAutoSinExpiracionServidor = findViewById(R.id.swTailscaleAutoSinExpiracionServidor)
        btnGuardarApiTailscaleServidor = findViewById(R.id.btnGuardarApiTailscaleServidor)
        txtEstadoApiTailscaleServidor = findViewById(R.id.txtEstadoApiTailscaleServidor)
        bloquePuertoServidor = findViewById(R.id.bloquePuertoServidor)
        edtPuertoServidor = findViewById(R.id.edtPuertoServidor)
        btnAplicarRedServidor = findViewById(R.id.btnAplicarRedServidor)
        txtHintPortForward = findViewById(R.id.txtHintPortForward)
        bloqueRelayServidor = findViewById(R.id.bloqueRelayServidor)
        txtEstadoRelayServidor = findViewById(R.id.txtEstadoRelayServidor)
        edtRelayHostServidor = findViewById(R.id.edtRelayHostServidor)
        edtRelayPuertoServidor = findViewById(R.id.edtRelayPuertoServidor)
        edtRelayTokenServidor = findViewById(R.id.edtRelayTokenServidor)
        swRelayTlsServidor = findViewById(R.id.swRelayTlsServidor)
        btnAplicarRelayServidor = findViewById(R.id.btnAplicarRelayServidor)
        btnProbarRelayServidor = findViewById(R.id.btnProbarRelayServidor)
        txtCarpetaRecepcion = findViewById(R.id.txtCarpetaRecepcion)
        txtInfoCacheStream = findViewById(R.id.txtInfoCacheStream)
        btnVaciarCacheStream = findViewById(R.id.btnVaciarCacheStream)
        cajaCodigoVinculacion = findViewById(R.id.cajaCodigoVinculacion)
        txtCodigoVinculacion = findViewById(R.id.txtCodigoVinculacion)
        txtExpiraCodigo = findViewById(R.id.txtExpiraCodigo)
        contenedorQrVinculacion = findViewById(R.id.contenedorQrVinculacion)
        imgQrVinculacion = findViewById(R.id.imgQrVinculacion)
        txtAvisoQrVinculacion = findViewById(R.id.txtAvisoQrVinculacion)
        btnGenerarCodigo = findViewById(R.id.btnGenerarCodigo)

        tarjetaConectarServidorCliente = findViewById(R.id.tarjetaConectarServidorCliente)
        txtTituloConectarCliente = findViewById(R.id.txtTituloConectarCliente)
        txtEstadoTunelCliente = findViewById(R.id.txtEstadoTunelCliente)
        bloqueDescubrimientoLocalCliente = findViewById(R.id.bloqueDescubrimientoLocalCliente)
        btnBuscarServidoresLocales = findViewById(R.id.btnBuscarServidoresLocales)
        txtEstadoDescubrimientoLocal = findViewById(R.id.txtEstadoDescubrimientoLocal)
        contenedorServidoresLocales = findViewById(R.id.contenedorServidoresLocales)
        bloqueTailscaleCliente = findViewById(R.id.bloqueTailscaleCliente)
        txtEstadoTailscaleCliente = findViewById(R.id.txtEstadoTailscaleCliente)
        edtTailscaleHostnameCliente = findViewById(R.id.edtTailscaleHostnameCliente)
        edtTailscaleAuthKeyCliente = findViewById(R.id.edtTailscaleAuthKeyCliente)
        btnConectarTailscaleCliente = findViewById(R.id.btnConectarTailscaleCliente)
        btnCerrarSesionTailscaleCliente = findViewById(R.id.btnCerrarSesionTailscaleCliente)
        btnAbrirLoginTailscaleCliente = findViewById(R.id.btnAbrirLoginTailscaleCliente)
        txtEstadoPeersTailscale = findViewById(R.id.txtEstadoPeersTailscale)
        contenedorPeersTailscale = findViewById(R.id.contenedorPeersTailscale)
        bloqueRelayCliente = findViewById(R.id.bloqueRelayCliente)
        edtRelayHostCliente = findViewById(R.id.edtRelayHostCliente)
        edtRelayPuertoCliente = findViewById(R.id.edtRelayPuertoCliente)
        edtRelayTokenCliente = findViewById(R.id.edtRelayTokenCliente)
        edtServerIdRelayCliente = findViewById(R.id.edtServerIdRelayCliente)
        swRelayTlsCliente = findViewById(R.id.swRelayTlsCliente)
        btnGuardarRelayCliente = findViewById(R.id.btnGuardarRelayCliente)
        edtIpPublicaServidor = findViewById(R.id.edtIpPublicaServidor)
        edtPuertoRemotoServidor = findViewById(R.id.edtPuertoRemotoServidor)
        edtCodigoVinculacionCliente = findViewById(R.id.edtCodigoVinculacionCliente)
        btnConectarServidorDirecto = findViewById(R.id.btnConectarServidorDirecto)
        btnEscanearQr = findViewById(R.id.btnEscanearQr)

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
        tarjetaWidgetServidor = findViewById(R.id.tarjetaWidgetServidor)
        txtEstadoWidgetServidor = findViewById(R.id.txtEstadoWidgetServidor)
        btnFijarWidgetServidor = findViewById(R.id.btnFijarWidgetServidor)
        tarjetaPinSeguridad = findViewById(R.id.tarjetaPinSeguridad)
        txtEstadoPin = findViewById(R.id.txtEstadoPin)
        btnConfigurarPin = findViewById(R.id.btnConfigurarPin)
        btnEliminarPin = findViewById(R.id.btnEliminarPin)
        tarjetaOcultacionWidget = findViewById(R.id.tarjetaOcultacionWidget)
        txtEstadoWidgets = findViewById(R.id.txtEstadoWidgets)
        btnFijarWidget = findViewById(R.id.btnFijarWidget)
        spEstiloWidget = findViewById(R.id.spEstiloWidget)
        edtTituloWidget = findViewById(R.id.edtTituloWidget)
        btnGuardarWidget = findViewById(R.id.btnGuardarWidget)
        swOcultarIcono = findViewById(R.id.swOcultarIcono)
        swCamuflajeDiagnostico = findViewById(R.id.swCamuflajeDiagnostico)
        tarjetaPreferenciasCliente = findViewById(R.id.tarjetaPreferenciasCliente)
        swSoloWifi = findViewById(R.id.swSoloWifi)
        swIniciarSistema = findViewById(R.id.swIniciarSistema)
        txtEstadoInicioAuto = findViewById(R.id.txtEstadoInicioAuto)
        btnAjustesInicioAutoFabricante = findViewById(R.id.btnAjustesInicioAutoFabricante)
        swBloquearCapturas = findViewById(R.id.swBloquearCapturas)
        btnLimpiarHistorial = findViewById(R.id.btnLimpiarHistorial)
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
            tabRed.visibility = View.GONE
            tabClientesServidor.visibility = View.VISIBLE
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
            btnLimpiarHistorial.setTextColor(verde)

            tarjetaWidgetServidor.visibility = View.VISIBLE
            tarjetaPinSeguridad.visibility = View.GONE
            tarjetaOcultacionWidget.visibility = View.GONE
            tarjetaPreferenciasCliente.visibility = View.GONE
        } else {
            txtTituloCabecera.text = "Sigilo"
            txtSubtituloCabecera.text = "Cliente directo cifrado · Internet"
            txtTituloDispositivoRed.text = "Cliente directo en Internet"
            swServicioRedActivo.text = "Mantener túnel cifrado hacia el Servidor"
            tarjetaHeroServidor.visibility = View.GONE
            seccionControlesServidor.visibility = View.GONE
            tarjetaConectarServidorCliente.visibility = View.VISIBLE
            txtTituloConfianza.text = "Servidores vinculados"
            txtAyudaVinculacion.text = getString(R.string.ayuda_rol_cliente)
            txtRolActualDispositivo.text = "Sigilo Cliente"
            tarjetaWidgetServidor.visibility = View.GONE
            tarjetaPinSeguridad.visibility = View.VISIBLE
            tarjetaOcultacionWidget.visibility = View.VISIBLE
            tarjetaPreferenciasCliente.visibility = View.VISIBLE
        }
    }

    private fun aplicarWindowInsets() {
        val cabecera = findViewById<View>(R.id.cabeceraPrincipal)
        val contenedorBarra = findViewById<View>(R.id.contenedorBarraInferior)
        val cabeceraDiag = findViewById<View>(R.id.cabeceraDiagnosticoSistema)
        val pieDiag = findViewById<View>(R.id.pieDiagnosticoSistema)
        val padTopBase = cabecera.paddingTop
        val padBottomBase = contenedorBarra.paddingBottom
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
            contenedorBarra.setPadding(
                contenedorBarra.paddingLeft,
                contenedorBarra.paddingTop,
                contenedorBarra.paddingRight,
                padBottomBase + bottom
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
        tabClientesServidor.setOnClickListener { seleccionarPestana(TAB_RED) }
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

        btnModoInternet.setOnClickListener {
            cambiarModoConexion(ModoConexion.INTERNET)
        }

        btnModoLocal.setOnClickListener {
            cambiarModoConexion(ModoConexion.LOCAL)
        }

        btnModoTailscale.setOnClickListener {
            cambiarModoConexion(ModoConexion.TAILSCALE)
        }

        btnModoRelay.setOnClickListener {
            cambiarModoConexion(ModoConexion.RELAY)
        }

        btnDetectarIpTailscaleServidor.setOnClickListener {
            val ipTs = ProtocoloWan.obtenerIpTailscaleDispositivo()
            if (ipTs.isNotBlank()) {
                prefs.ipTailscaleServidor = ipTs
                edtIpTailscaleServidor.setText(ipTs)
                ultimoCodigoQrGenerado = ""
                actualizarInfoDispositivoLocal()
                actualizarEstadoCodigoVinculacion()
                Toast.makeText(this, "IP Tailscale detectada: $ipTs", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(
                    this,
                    "No se detectó IP 100.x.y.z. Abre y activa la app oficial de Tailscale en este teléfono.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        btnGuardarApiTailscaleServidor.setOnClickListener {
            val token = edtTailscaleApiKeyServidor.text.toString().trim()
            prefs.tailscaleApiKey = token
            if (token.isEmpty()) {
                txtEstadoApiTailscaleServidor.text = "API Token eliminado. Sin automatización de Tailscale Admin."
                txtEstadoApiTailscaleServidor.setTextColor(getColor(R.color.tinta_suave))
                Toast.makeText(this, "API Token de Tailscale borrado.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            btnGuardarApiTailscaleServidor.isEnabled = false
            btnGuardarApiTailscaleServidor.text = "Comprobando…"
            txtEstadoApiTailscaleServidor.text = "Verificando token contra api.tailscale.com…"
            ejecutor.execute {
                val res = try {
                    val total = ApiTailscaleServidor.verificarToken(token)
                    Result.success(total)
                } catch (e: Exception) {
                    Result.failure(e)
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    btnGuardarApiTailscaleServidor.isEnabled = true
                    btnGuardarApiTailscaleServidor.text = "Guardar y comprobar API Token"
                    res.onSuccess { total ->
                        val msg = "API Token válido · $total dispositivo(s) en tu tailnet. Expiry disabled y borrado remoto activos."
                        txtEstadoApiTailscaleServidor.text = msg
                        txtEstadoApiTailscaleServidor.setTextColor(getColor(R.color.verde_ok))
                        Toast.makeText(this, "Token Tailscale guardado y verificado ($total nodos).", Toast.LENGTH_LONG).show()
                    }.onFailure { err ->
                        val msg = err.message ?: "No se pudo validar el API Token."
                        txtEstadoApiTailscaleServidor.text = msg
                        txtEstadoApiTailscaleServidor.setTextColor(getColor(R.color.rojo_alerta))
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        swTailscaleAutoSinExpiracionServidor.setOnCheckedChangeListener { _, isChecked ->
            if (ignorandoSwitches) return@setOnCheckedChangeListener
            prefs.tailscaleAutoDisableExpiry = isChecked
        }

        btnConectarTailscaleCliente.setOnClickListener {
            val hostname = edtTailscaleHostnameCliente.text.toString().trim()
                .ifEmpty { prefs.hostnameTailscalePorDefecto() }
            val authKey = edtTailscaleAuthKeyCliente.text.toString().trim()
            prefs.tailscaleHostname = hostname
            edtTailscaleHostnameCliente.setText(prefs.tailscaleHostname)
            if (authKey.isNotEmpty()) {
                prefs.tailscaleAuthKey = authKey
            }
            btnConectarTailscaleCliente.isEnabled = false
            btnConectarTailscaleCliente.text = "Conectando…"
            ejecutor.execute {
                val res = try {
                    Result.success(
                        PuenteTailscaleSigilo.iniciar(
                            context = applicationContext,
                            authKeyOpcional = authKey,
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
                            st.authUrl.isNotBlank() -> "Pulsa el botón verde para iniciar sesión en tu cuenta Tailscale."
                            else -> "Iniciando Tailscale… espera unos segundos para el enlace de acceso."
                        }
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }.onFailure { err ->
                        Toast.makeText(
                            this,
                            err.message ?: "No se pudo iniciar Tailscale.",
                            Toast.LENGTH_LONG
                        ).show()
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
                .setTitle("Cerrar sesión de Tailscale")
                .setMessage("Se desconectará la cuenta Tailscale guardada en Sigilo Cliente. ¿Continuar?")
                .setPositiveButton("Cerrar sesión") { _, _ ->
                    ejecutor.execute {
                        val st = PuenteTailscaleSigilo.cerrarSesion(applicationContext)
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            edtTailscaleAuthKeyCliente.setText("")
                            ultimaFirmaPeersTailscale = ""
                            pintarEstadoTailscaleCliente(st)
                            Toast.makeText(this, "Sesión Tailscale cerrada.", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .setNegativeButton("Cancelar", null)
                .show()
        }

        btnAplicarRelayServidor.setOnClickListener {
            val host = edtRelayHostServidor.text.toString().trim()
            val puerto = edtRelayPuertoServidor.text.toString().trim().toIntOrNull()
            val token = edtRelayTokenServidor.text.toString().trim()
            val usarTls = swRelayTlsServidor.isChecked
            if (host.isEmpty() || !QrVinculacion.esDireccionValida(host)) {
                Toast.makeText(this, "Introduce un host o IP válida para el servidor Relay.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (puerto == null || puerto !in 1..65535) {
                Toast.makeText(this, "Introduce un puerto válido para el Relay (1-65535).", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.relayHost = host
            prefs.relayPuerto = puerto
            prefs.relayToken = token
            prefs.relayUsarTls = usarTls
            ultimoCodigoQrGenerado = ""
            if (prefs.servidorActivo) {
                if (!ServidorSigilo.estaActivo()) {
                    ServidorSigilo.iniciar(this)
                }
                ServidorSigilo.actualizarPuenteRelay(this, forzarReinicio = true)
                Toast.makeText(this, "Conectando al Relay $host:$puerto…", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Configuración de Relay guardada.", Toast.LENGTH_SHORT).show()
            }
            actualizarInfoDispositivoLocal()
            actualizarEstadoCodigoVinculacion()
        }

        btnProbarRelayServidor.setOnClickListener {
            val host = edtRelayHostServidor.text.toString().trim()
            val puerto = edtRelayPuertoServidor.text.toString().trim().toIntOrNull()
                ?: PreferenciasSeguras.PUERTO_DEFECTO_RELAY
            val token = edtRelayTokenServidor.text.toString().trim()
            val usarTls = swRelayTlsServidor.isChecked
            btnProbarRelayServidor.isEnabled = false
            btnProbarRelayServidor.text = "…"
            ejecutor.execute {
                val (ok, msg) = PuenteRelaySigilo.probarRelay(host, puerto, usarTls, token)
                runOnUiThread {
                    btnProbarRelayServidor.isEnabled = true
                    btnProbarRelayServidor.text = "Probar"
                    Toast.makeText(this, if (ok) "✓ $msg" else "Error: $msg", Toast.LENGTH_LONG).show()
                }
            }
        }

        btnGuardarRelayCliente.setOnClickListener {
            val host = edtRelayHostCliente.text.toString().trim()
            val puerto = edtRelayPuertoCliente.text.toString().trim().toIntOrNull()
            val token = edtRelayTokenCliente.text.toString().trim()
            val usarTls = swRelayTlsCliente.isChecked
            if (host.isEmpty() || !QrVinculacion.esDireccionValida(host)) {
                Toast.makeText(this, "Introduce un host o IP válida para el servidor Relay.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (puerto == null || puerto !in 1..65535) {
                Toast.makeText(this, "Introduce un puerto válido para el Relay (1-65535).", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.relayHost = host
            prefs.relayPuerto = puerto
            prefs.relayToken = token
            prefs.relayUsarTls = usarTls
            for (srv in db.listarServidoresActivos()) {
                db.actualizarRelayDispositivo(srv.idDispositivo, host, puerto, token, usarTls)
            }
            if (prefs.tunelClienteActivo && db.listarServidoresActivos().isNotEmpty()) {
                ejecutor.execute { TunelClienteSigilo.reconectarAhora(applicationContext) }
            }
            Toast.makeText(this, "Relay guardado ($host:$puerto). Reconectando…", Toast.LENGTH_SHORT).show()
            refrescarTodaLaInterfaz()
        }

        btnBuscarServidoresLocales.setOnClickListener {
            buscarServidoresLocalesAsync(mostrarToast = true)
        }

        btnDetectarIpPublica.setOnClickListener {
            detectarIpPublicaAsync(mostrarToast = true)
        }

        btnAplicarRedServidor.setOnClickListener {
            val host = edtHostPublicoServidor.text.toString().trim()
            if (host.isNotEmpty() && !QrVinculacion.esDireccionValida(host)) {
                Toast.makeText(this, "La IP pública o dominio no es válido.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val ipTs = edtIpTailscaleServidor.text.toString().trim()
            if (ipTs.isNotEmpty() && !QrVinculacion.esDireccionValida(ipTs)) {
                Toast.makeText(this, "La IP Tailscale no es válida.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val puerto = edtPuertoServidor.text.toString().trim().toIntOrNull()
            if (puerto == null || puerto !in 1024..65535) {
                Toast.makeText(this, "Introduce un puerto TCP entre 1024 y 65535.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.hostPublicoServidor = host
            if (ipTs.isNotEmpty()) prefs.ipTailscaleServidor = ipTs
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

        btnGenerarCodigo.setOnClickListener {
            generarNuevoCodigoVinculacion()
        }

        btnConectarServidorDirecto.setOnClickListener {
            val codigo = edtCodigoVinculacionCliente.text.toString().filter { it.isDigit() }
            when (prefs.modoConexion) {
                ModoConexion.RELAY -> {
                    val rHost = edtRelayHostCliente.text.toString().trim()
                    val rPuerto = edtRelayPuertoCliente.text.toString().trim().toIntOrNull()
                        ?: PreferenciasSeguras.PUERTO_DEFECTO_RELAY
                    val rToken = edtRelayTokenCliente.text.toString().trim()
                    val rServerId = edtServerIdRelayCliente.text.toString().trim()
                    val rTls = swRelayTlsCliente.isChecked
                    ejecutarVinculacionRelay(rHost, rPuerto, rToken, rTls, rServerId, codigo)
                }
                ModoConexion.TAILSCALE -> {
                    val hostTs = edtIpPublicaServidor.text.toString().trim()
                    val puerto = edtPuertoRemotoServidor.text.toString().trim().toIntOrNull()
                        ?: PreferenciasSeguras.PUERTO_DEFECTO_WAN
                    ejecutarVinculacionTailscale(hostTs, puerto, codigo)
                }
                else -> {
                    val host = edtIpPublicaServidor.text.toString().trim()
                    val puerto = edtPuertoRemotoServidor.text.toString().trim().toIntOrNull()
                        ?: PreferenciasSeguras.PUERTO_DEFECTO_WAN
                    ejecutarVinculacionDirecta(host, puerto, codigo)
                }
            }
        }

        btnEscanearQr.setOnClickListener {
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                abrirEscanerQr()
            } else {
                requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_PERMISO_CAMARA)
            }
        }

        btnComprobarActualizaciones.setOnClickListener {
            comprobarActualizacionesAsync()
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

        btnConfigurarPin.setOnClickListener { mostrarDialogoDefinirPin() }
        btnEliminarPin.setOnClickListener { confirmarEliminarPin() }

        btnFijarWidget.setOnClickListener {
            val ok = GestorVisibilidad.solicitarFijarWidget(this, prefs.estiloWidget)
            if (!ok) {
                Toast.makeText(
                    this,
                    "Añade el widget manualmente desde el selector de widgets de tu pantalla de inicio.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        btnGuardarWidget.setOnClickListener {
            val pos = spEstiloWidget.selectedItemPosition.coerceIn(0, EstiloWidget.entries.lastIndex)
            prefs.estiloWidget = EstiloWidget.entries[pos]
            prefs.tituloDiscretoWidget = edtTituloWidget.text.toString().trim().ifEmpty { "Notas rápidas" }
            WidgetAcceso.actualizarTodos(this)
            Toast.makeText(this, "Widget actualizado.", Toast.LENGTH_SHORT).show()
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

        btnLimpiarHistorial.setOnClickListener {
            db.limpiarEventos()
            refrescarHistorial()
        }
    }

    private fun cargarValoresIniciales() {
        ignorandoSwitches = true
        try {
            edtNombreDispositivo.setText(prefs.nombreDispositivoLocal)
            edtHostPublicoServidor.setText(prefs.hostPublicoServidor.ifBlank { prefs.ipPublicaDetectada })
            edtPuertoServidor.setText(prefs.puertoServidorWan.toString())
            edtPuertoRemotoServidor.setText(PreferenciasSeguras.PUERTO_DEFECTO_WAN.toString())

            edtRelayHostServidor.setText(prefs.relayHost)
            edtRelayPuertoServidor.setText(prefs.relayPuerto.toString())
            edtRelayTokenServidor.setText(prefs.relayToken)
            swRelayTlsServidor.isChecked = prefs.relayUsarTls

            edtRelayHostCliente.setText(prefs.relayHost)
            edtRelayPuertoCliente.setText(prefs.relayPuerto.toString())
            edtRelayTokenCliente.setText(prefs.relayToken)
            swRelayTlsCliente.isChecked = prefs.relayUsarTls

            edtIpTailscaleServidor.setText(
                prefs.ipTailscaleServidor.ifBlank { ProtocoloWan.obtenerIpTailscaleDispositivo() }
            )
            edtTailscaleApiKeyServidor.setText(prefs.tailscaleApiKey)
            swTailscaleAutoSinExpiracionServidor.isChecked = prefs.tailscaleAutoDisableExpiry
            if (prefs.tailscaleApiKey.isNotBlank()) {
                txtEstadoApiTailscaleServidor.text =
                    "API Token guardado (cifrado). Expiry disabled automático y borrado de hosts en Tailscale disponibles."
                txtEstadoApiTailscaleServidor.setTextColor(getColor(R.color.verde_ok))
            }
            edtTailscaleHostnameCliente.setText(prefs.tailscaleHostname)
            edtTailscaleAuthKeyCliente.setText(prefs.tailscaleAuthKey)

            swServicioRedActivo.isChecked = if (esServidor) prefs.servidorActivo else prefs.tunelClienteActivo
            swSoloWifi.isChecked = prefs.soloWifi
            swIniciarSistema.isChecked = prefs.iniciarConSistema

            spEstiloWidget.adapter = ArrayAdapter(
                this,
                android.R.layout.simple_spinner_dropdown_item,
                EstiloWidget.entries.map { it.etiqueta }
            )
            spEstiloWidget.setSelection(EstiloWidget.entries.indexOf(prefs.estiloWidget).coerceAtLeast(0))
            spEstiloWidget.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    val estilo = EstiloWidget.entries.getOrNull(position) ?: EstiloWidget.DISCRETO_NOTAS
                    edtTituloWidget.visibility = if (estilo == EstiloWidget.DISCRETO_NOTAS) View.VISIBLE else View.GONE
                    aplicarCamuflajeSiCorresponde()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
            edtTituloWidget.setText(prefs.tituloDiscretoWidget)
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
        panelRed.visibility = if (tab == TAB_RED) View.VISIBLE else View.GONE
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
            estilizar(tabClientesServidor, tab == TAB_RED)
            estilizar(tabSeguridad, tab == TAB_SEGURIDAD)
        } else {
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
        refrescarListaConfianza()
        refrescarHistorial()
        if (esServidor) {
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
            tarjetaPermisoAlmacenamientoServidor.visibility = if (tieneAlmacenamiento) View.GONE else View.VISIBLE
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
        }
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
            val ipPub = prefs.hostPublicoServidor.ifBlank { prefs.ipPublicaDetectada }.ifBlank { "sin detectar" }
            val puerto = if (ServidorSigilo.estaActivo()) ServidorSigilo.puertoActivo else prefs.puertoServidorWan
            val estadoTcp = if (ServidorSigilo.estaActivo()) "Escuchando TCP :$puerto" else "Detenido"
            val relayConectado = PuenteRelaySigilo.estaConectadoServidor()
            val estadoRelay = when {
                prefs.relayHost.isBlank() -> "Relay sin configurar"
                relayConectado -> "Relay conectado ✓ (${PuenteRelaySigilo.relayActivoDescripcion})"
                PuenteRelaySigilo.ultimoErrorServidor.isNotBlank() ->
                    "Relay desconectado (${PuenteRelaySigilo.ultimoErrorServidor})"
                else -> "Conectando al Relay…"
            }
            txtEstadoRelayServidor.text = "ID Servidor: ${prefs.idDispositivoLocal}\n$estadoRelay"
            txtEstadoRelayServidor.setTextColor(
                getColor(if (relayConectado) R.color.verde_ok else R.color.tinta_suave)
            )
            val ipTsDetectada = ProtocoloWan.obtenerIpTailscaleDispositivo()
            val ipTsActiva = prefs.ipTailscaleServidor.ifBlank { ipTsDetectada }
            if (ipTsDetectada.isNotBlank() && edtIpTailscaleServidor.text.toString().isBlank()) {
                edtIpTailscaleServidor.setText(ipTsDetectada)
            }
            txtEstadoTailscaleServidor.text = if (ipTsDetectada.isNotBlank()) {
                "Tailscale oficial activo ✓ · IP: $ipTsDetectada:$puerto"
            } else if (ipTsActiva.isNotBlank()) {
                "IP Tailscale guardada: $ipTsActiva (abre la app oficial de Tailscale)"
            } else {
                "App oficial de Tailscale no detectada (sin IP 100.x.y.z activa)"
            }
            txtEstadoTailscaleServidor.setTextColor(
                getColor(if (ipTsDetectada.isNotBlank()) R.color.verde_ok else R.color.tinta_suave)
            )
            txtInfoDispositivoLocal.text = when (modo) {
                ModoConexion.LOCAL -> "Local: $ipLocal:$puerto · Descubrimiento LAN activo · $estadoTcp"
                ModoConexion.TAILSCALE -> "Tailscale: ${ipTsActiva.ifBlank { "sin detectar" }}:$puerto · $estadoTcp"
                ModoConexion.RELAY -> "ID: ${prefs.idDispositivoLocal} · $estadoRelay"
                ModoConexion.INTERNET -> "Pública: $ipPub · Local: $ipLocal · $estadoTcp"
            }
            txtHintPortForward.text = when (modo) {
                ModoConexion.LOCAL -> "Modo Red local: los Clientes en tu misma Wi-Fi descubrirán este Servidor automáticamente ($ipLocal:$puerto). No necesitas abrir puertos en el router."
                ModoConexion.TAILSCALE -> "Modo Tailscale: mantén activa la app oficial de Tailscale en este teléfono. No necesitas abrir puertos en el router."
                else -> "Configura en tu router: reenvío TCP puerto $puerto → $ipLocal:$puerto."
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
                ModoConexion.LOCAL -> if (conectados > 0) {
                    "Túnel cifrado activo en red local Wi-Fi (baja latencia, sin salir a Internet)."
                } else {
                    "Descubre automáticamente el Servidor en tu Wi-Fi o escribe su IP local, puerto y código de 6 dígitos."
                }
                ModoConexion.TAILSCALE -> if (conectados > 0) {
                    "Túnel cifrado extremo a extremo activo por Tailscale integrado (sin permiso VPN ni puertos abiertos)."
                } else {
                    "Conecta tu cuenta Tailscale arriba, toca el Servidor de tu tailnet (o escanea su QR) e introduce el código de 6 dígitos."
                }
                ModoConexion.RELAY -> if (conectados > 0) {
                    "Túnel cifrado extremo a extremo activo vía Relay (sin puertos abiertos, apto para CGNAT)."
                } else {
                    "Escanea el QR del Servidor o introduce la dirección del Relay, el ID del Servidor y el código de 6 dígitos."
                }
                ModoConexion.INTERNET -> if (conectados > 0) {
                    "Túnel cifrado activo por Internet (no requiere puertos abiertos en este teléfono)."
                } else {
                    "Introduce la IP pública (o dominio), el puerto definido por el Servidor y el código de 6 dígitos."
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
            ServidorSigilo.actualizarPuenteRelay(this)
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
            ModoConexion.LOCAL -> "Modo de conexión: Red local (Wi-Fi)"
            ModoConexion.TAILSCALE -> "Modo de conexión: Tailscale integrado"
            ModoConexion.RELAY -> "Modo de conexión: Relay (sin abrir puertos)"
            ModoConexion.INTERNET -> "Modo de conexión: Internet"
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
        estilizarModo(btnModoInternet, modo == ModoConexion.INTERNET)
        estilizarModo(btnModoLocal, modo == ModoConexion.LOCAL)
        estilizarModo(btnModoTailscale, modo == ModoConexion.TAILSCALE)
        estilizarModo(btnModoRelay, modo == ModoConexion.RELAY)

        if (esServidor) {
            txtSubtituloCabecera.text = when (modo) {
                ModoConexion.LOCAL -> "Servidor TCP · Red local (Wi-Fi)"
                ModoConexion.TAILSCALE -> "Servidor TCP · Tailscale (app oficial)"
                ModoConexion.RELAY -> "Servidor cifrado · Puente Relay"
                ModoConexion.INTERNET -> "Servidor directo TCP · Internet y red local"
            }
            txtTituloDispositivoRed.text = when (modo) {
                ModoConexion.LOCAL -> "Servidor en red local (Wi-Fi)"
                ModoConexion.TAILSCALE -> "Servidor en red Tailscale"
                ModoConexion.RELAY -> "Servidor conectado por Relay"
                ModoConexion.INTERNET -> "Servidor directo en Internet"
            }
            bloqueHostPublicoServidor.visibility = if (modo == ModoConexion.INTERNET) View.VISIBLE else View.GONE
            bloqueTailscaleServidor.visibility = if (modo == ModoConexion.TAILSCALE) View.VISIBLE else View.GONE
            bloquePuertoServidor.visibility = if (modo == ModoConexion.RELAY) View.GONE else View.VISIBLE
            bloqueRelayServidor.visibility = if (modo == ModoConexion.RELAY) View.VISIBLE else View.GONE
        } else {
            txtSubtituloCabecera.text = when (modo) {
                ModoConexion.LOCAL -> "Cliente directo · Red local (Wi-Fi)"
                ModoConexion.TAILSCALE -> "Cliente cifrado · Tailscale integrado"
                ModoConexion.RELAY -> "Cliente cifrado · Puente Relay"
                ModoConexion.INTERNET -> "Cliente directo · Internet cifrado"
            }
            txtTituloDispositivoRed.text = when (modo) {
                ModoConexion.LOCAL -> "Cliente en red local (Wi-Fi)"
                ModoConexion.TAILSCALE -> "Cliente en red Tailscale"
                ModoConexion.RELAY -> "Cliente conectado por Relay"
                ModoConexion.INTERNET -> "Cliente directo en Internet"
            }
            txtTituloConectarCliente.text = when (modo) {
                ModoConexion.LOCAL -> "Conectar con Servidor en red local"
                ModoConexion.TAILSCALE -> "Conectar con Servidor por Tailscale"
                ModoConexion.RELAY -> "Conectar con Servidor por Relay"
                ModoConexion.INTERNET -> "Conectar con Servidor por Internet"
            }
            edtIpPublicaServidor.hint = when (modo) {
                ModoConexion.LOCAL -> "IP local del Servidor (o selecciónalo arriba)"
                ModoConexion.TAILSCALE -> "IP Tailscale del Servidor (100.x.y.z)"
                else -> "IP pública o dominio del Servidor"
            }
            bloqueDescubrimientoLocalCliente.visibility = if (modo == ModoConexion.LOCAL) View.VISIBLE else View.GONE
            bloqueTailscaleCliente.visibility = if (modo == ModoConexion.TAILSCALE) View.VISIBLE else View.GONE
            bloqueRelayCliente.visibility = if (modo == ModoConexion.RELAY) View.VISIBLE else View.GONE
            edtIpPublicaServidor.visibility = if (modo == ModoConexion.RELAY) View.GONE else View.VISIBLE
            edtPuertoRemotoServidor.visibility = if (modo == ModoConexion.RELAY) View.GONE else View.VISIBLE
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

    private fun detectarIpPublicaAsync(mostrarToast: Boolean) {
        if (mostrarToast) {
            btnDetectarIpPublica.isEnabled = false
            btnDetectarIpPublica.text = "…"
        }
        ejecutor.execute {
            val ip = ProtocoloWan.detectarIpPublica()
            runOnUiThread {
                btnDetectarIpPublica.isEnabled = true
                btnDetectarIpPublica.text = "Detectar IP"
                if (ip != null) {
                    prefs.ipPublicaDetectada = ip
                    if (prefs.hostPublicoServidor.isBlank() || mostrarToast) {
                        prefs.hostPublicoServidor = ip
                        edtHostPublicoServidor.setText(ip)
                    }
                    ultimoCodigoQrGenerado = ""
                    actualizarInfoDispositivoLocal()
                    actualizarEstadoCodigoVinculacion()
                    if (mostrarToast) {
                        Toast.makeText(this, "IP pública detectada: $ip", Toast.LENGTH_SHORT).show()
                    }
                } else if (mostrarToast) {
                    Toast.makeText(this, "No se pudo detectar la IP pública automáticamente.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun generarNuevoCodigoVinculacion() {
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
        GestorVinculacion.generarCodigoTemporal()
        ultimoCodigoQrGenerado = ""
        actualizarEstadoCodigoVinculacion()
        if (prefs.hostPublicoServidor.isBlank() && prefs.ipPublicaDetectada.isBlank()) {
            detectarIpPublicaAsync(mostrarToast = false)
        }
    }

    private fun actualizarEstadoCodigoVinculacion() {
        if (!esServidor) return
        val vigente = GestorVinculacion.obtenerCodigoVigente()
        if (vigente == null) {
            cajaCodigoVinculacion.visibility = View.GONE
            ultimoCodigoQrGenerado = ""
            return
        }
        val (codigo, segs) = vigente
        cajaCodigoVinculacion.visibility = View.VISIBLE
        txtCodigoVinculacion.text = "${codigo.substring(0, 3)} ${codigo.substring(3)}"
        txtExpiraCodigo.text = "Expira en ${segs} s"

        val modo = prefs.modoConexion
        val ipLocal = ProtocoloWan.obtenerIpLocalDispositivo()
        val puerto = if (ServidorSigilo.estaActivo()) ServidorSigilo.puertoActivo else prefs.puertoServidorWan

        if (modo == ModoConexion.TAILSCALE) {
            val ipTs = prefs.ipTailscaleServidor.ifBlank { ProtocoloWan.obtenerIpTailscaleDispositivo() }
            if (ipTs.isNotBlank() && QrVinculacion.esDireccionValida(ipTs)) {
                val hostDirecto = prefs.hostPublicoServidor.ifBlank { prefs.ipPublicaDetectada }
                val uriQr = QrVinculacion.construirUriTailscale(
                    ipTailscale = ipTs,
                    puerto = puerto,
                    codigo = codigo,
                    nombre = prefs.nombreDispositivoLocal,
                    hostDirecto = hostDirecto
                )
                if (uriQr != ultimoCodigoQrGenerado) {
                    ultimoCodigoQrGenerado = uriQr
                    val bmp = QrVinculacion.generarBitmapQr(uriQr)
                    if (bmp != null) {
                        imgQrVinculacion.setImageBitmap(bmp)
                        contenedorQrVinculacion.visibility = View.VISIBLE
                        txtAvisoQrVinculacion.text =
                            "QR Tailscale listo: $ipTs:$puerto · Escanéalo desde Sigilo Cliente"
                    }
                }
            } else {
                contenedorQrVinculacion.visibility = View.GONE
                txtAvisoQrVinculacion.text =
                    "Activa la app oficial de Tailscale en este teléfono y pulsa «Detectar» para generar el QR."
            }
            return
        }

        if (modo == ModoConexion.RELAY) {
            val rHost = prefs.relayHost.trim()
            val rPuerto = prefs.relayPuerto
            if (rHost.isNotBlank() && QrVinculacion.esDireccionValida(rHost) && rPuerto in 1..65535) {
                val hostDirecto = prefs.hostPublicoServidor.ifBlank { prefs.ipPublicaDetectada }
                val uriQr = QrVinculacion.construirUriRelay(
                    relayHost = rHost,
                    relayPuerto = rPuerto,
                    serverId = prefs.idDispositivoLocal,
                    codigo = codigo,
                    nombre = prefs.nombreDispositivoLocal,
                    relayToken = prefs.relayToken,
                    relayUsarTls = prefs.relayUsarTls,
                    hostDirecto = hostDirecto,
                    puertoDirecto = puerto
                )
                if (uriQr != ultimoCodigoQrGenerado) {
                    ultimoCodigoQrGenerado = uriQr
                    val bmp = QrVinculacion.generarBitmapQr(uriQr)
                    if (bmp != null) {
                        imgQrVinculacion.setImageBitmap(bmp)
                        contenedorQrVinculacion.visibility = View.VISIBLE
                        txtAvisoQrVinculacion.text =
                            "QR Relay listo: $rHost:$rPuerto · Escanéalo desde Sigilo Cliente"
                    }
                }
            } else {
                contenedorQrVinculacion.visibility = View.GONE
                txtAvisoQrVinculacion.text =
                    "Configura y conecta el servidor Relay arriba para generar el QR de vinculación."
            }
            return
        }

        val esLocal = modo == ModoConexion.LOCAL
        val hostAnunciado = if (esLocal) {
            if (ProtocoloWan.esIpPublicaValida(ipLocal)) ipLocal else ""
        } else {
            prefs.hostPublicoServidor.ifBlank { prefs.ipPublicaDetectada }
        }
        if (hostAnunciado.isNotBlank() && QrVinculacion.esDireccionValida(hostAnunciado)) {
            val uriQr = QrVinculacion.construirUri(hostAnunciado, puerto, codigo, prefs.nombreDispositivoLocal)
            if (uriQr != ultimoCodigoQrGenerado) {
                ultimoCodigoQrGenerado = uriQr
                val bmp = QrVinculacion.generarBitmapQr(uriQr)
                if (bmp != null) {
                    imgQrVinculacion.setImageBitmap(bmp)
                    contenedorQrVinculacion.visibility = View.VISIBLE
                    txtAvisoQrVinculacion.text = if (esLocal) {
                        "QR local listo: $hostAnunciado:$puerto · Misma red Wi-Fi"
                    } else {
                        "QR Internet listo: $hostAnunciado:$puerto · Escanéalo desde Sigilo Cliente"
                    }
                }
            }
        } else {
            contenedorQrVinculacion.visibility = View.GONE
            txtAvisoQrVinculacion.text = if (esLocal) {
                "Conecta este teléfono a una red Wi-Fi para generar el QR de red local."
            } else {
                "Pulsa «Detectar IP» o escribe tu IP pública / dominio para generar también el QR."
            }
        }
    }

    private fun sondearEstadoTailscaleAsync(iniciarSiHabilitado: Boolean) {
        if (esServidor || consultandoTailscale) return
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
                    pintarEstadoTailscaleCliente(st)
                }
            }
        }
    }

    private fun pintarEstadoTailscaleCliente(st: EstadoTailscale) {
        if (esServidor) return
        val textoEstado = when {
            st.estaConectado -> buildString {
                append("Conectado ✓ · IP: ${st.ipTailscale}")
                if (st.tailnet.isNotBlank()) append("\nRed: ${st.tailnet}")
            }
            st.necesitaLogin && st.authUrl.isNotBlank() ->
                "Pendiente de inicio de sesión · Pulsa el botón verde para abrir Tailscale en el navegador."
            st.necesitaLogin ->
                "Solicitando enlace de inicio de sesión a Tailscale…"
            st.estado == "Starting" ->
                "Conectando con Tailscale…"
            st.ultimoError.isNotBlank() ->
                "Desconectado (${st.ultimoError})"
            else ->
                "Desconectado · Pulsa «Conectar Tailscale» para iniciar sesión."
        }
        txtEstadoTailscaleCliente.text = textoEstado
        txtEstadoTailscaleCliente.setTextColor(
            getColor(
                when {
                    st.estaConectado -> R.color.verde_ok
                    st.ultimoError.isNotBlank() -> R.color.rojo_alerta
                    else -> R.color.tinta_suave
                }
            )
        )

        btnAbrirLoginTailscaleCliente.visibility =
            if (!st.estaConectado && st.authUrl.isNotBlank()) View.VISIBLE else View.GONE
        btnCerrarSesionTailscaleCliente.visibility =
            if (st.estaConectado || prefs.tailscaleHabilitado) View.VISIBLE else View.GONE
        btnConectarTailscaleCliente.text = if (st.estaConectado) "Reconectar" else "Conectar Tailscale"

        val firmaPeers = "${st.estado}|${st.peers.joinToString(";") { "${it.ip}:${it.nombre}:${it.enLinea}" }}"
        if (firmaPeers == ultimaFirmaPeersTailscale) return
        ultimaFirmaPeersTailscale = firmaPeers
        pintarPeersTailscale(st)
    }

    private fun pintarPeersTailscale(st: EstadoTailscale) {
        contenedorPeersTailscale.removeAllViews()
        if (!st.estaConectado) {
            txtEstadoPeersTailscale.text =
                "Cuando inicies sesión en tu cuenta Tailscale aparecerán aquí tus dispositivos."
            return
        }
        if (st.peers.isEmpty()) {
            txtEstadoPeersTailscale.text =
                "Sin otros dispositivos visibles en tu tailnet. Abre la app oficial de Tailscale en el Servidor."
            return
        }
        txtEstadoPeersTailscale.text =
            "${st.peers.size} dispositivo(s) en tu red Tailscale · Toca tu Servidor:"

        val density = resources.displayMetrics.density
        val padH = (12 * density).toInt()
        val padV = (9 * density).toInt()
        val marginTop = (6 * density).toInt()
        val servidoresVinculados = db.listarServidoresActivos()

        for (peer in st.peers) {
            val srvCoincide = servidoresVinculados.firstOrNull {
                it.ipTailscale == peer.ip || it.ultimaIp == peer.ip
            }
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
                text = if (srvCoincide != null) "Conectar" else "Usar"
                setTextColor(getColor(R.color.violeta))
                textSize = 12f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setBackgroundResource(R.drawable.fondo_pill_estado)
                setPadding((10 * density).toInt(), (5 * density).toInt(), (10 * density).toInt(), (5 * density).toInt())
            }

            fila.addView(col)
            fila.addView(btnUsar)

            fila.setOnClickListener {
                if (srvCoincide != null) {
                    db.actualizarIpTailscaleDispositivo(srvCoincide.idDispositivo, peer.ip)
                    ejecutor.execute { TunelClienteSigilo.reconectarAhora(applicationContext) }
                    Toast.makeText(this, "Conectando por Tailscale con ${srvCoincide.nombre} (${peer.ip})…", Toast.LENGTH_SHORT).show()
                    refrescarListaConfianza()
                } else if (servidoresVinculados.isNotEmpty()) {
                    val srvExistente = servidoresVinculados.first()
                    AlertDialog.Builder(this)
                        .setTitle("${peer.nombre} (${peer.ip})")
                        .setMessage("¿Quieres asignar esta IP Tailscale al Servidor ya vinculado «${srvExistente.nombre}» o usarla para una nueva vinculación?")
                        .setPositiveButton("Asignar a ${srvExistente.nombre}") { _, _ ->
                            db.actualizarIpTailscaleDispositivo(srvExistente.idDispositivo, peer.ip)
                            ejecutor.execute { TunelClienteSigilo.reconectarAhora(applicationContext) }
                            Toast.makeText(this, "IP Tailscale guardada para ${srvExistente.nombre}. Reconectando…", Toast.LENGTH_SHORT).show()
                            refrescarTodaLaInterfaz()
                        }
                        .setNeutralButton("Vincular nuevo") { _, _ ->
                            edtIpPublicaServidor.setText(peer.ip)
                            if (edtPuertoRemotoServidor.text.toString().isBlank()) {
                                edtPuertoRemotoServidor.setText(PreferenciasSeguras.PUERTO_DEFECTO_WAN.toString())
                            }
                            edtCodigoVinculacionCliente.requestFocus()
                        }
                        .setNegativeButton("Cancelar", null)
                        .show()
                } else {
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

    private fun ejecutarVinculacionTailscale(hostTailscale: String, puerto: Int, codigo: String) {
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
        btnConectarServidorDirecto.text = "Vinculando por Tailscale…"
        ejecutor.execute {
            val resultado = try {
                val srv = ClienteSigilo.vincularConServidorViaTailscale(
                    context = applicationContext,
                    hostTailscale = hostTailscale,
                    puerto = puerto,
                    codigo6Digitos = codigo
                )
                Result.success(srv)
            } catch (e: Exception) {
                Result.failure(e)
            }
            runOnUiThread {
                btnConectarServidorDirecto.isEnabled = true
                btnConectarServidorDirecto.text = "Vincular con Servidor"
                resultado.onSuccess { srv ->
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

    private fun ejecutarVinculacionRelay(
        relayHost: String,
        relayPuerto: Int,
        relayToken: String,
        relayUsarTls: Boolean,
        serverId: String,
        codigo: String
    ) {
        if (relayHost.isBlank() || !QrVinculacion.esDireccionValida(relayHost)) {
            Toast.makeText(this, "Introduce el host o IP del servidor Relay.", Toast.LENGTH_SHORT).show()
            return
        }
        if (relayPuerto !in 1..65535) {
            Toast.makeText(this, "Puerto del servidor Relay inválido.", Toast.LENGTH_SHORT).show()
            return
        }
        if (serverId.isBlank()) {
            Toast.makeText(this, "Introduce el ID del Servidor (o escanea su QR).", Toast.LENGTH_SHORT).show()
            return
        }
        if (codigo.length != 6) {
            Toast.makeText(this, "Introduce el código temporal de 6 dígitos.", Toast.LENGTH_SHORT).show()
            return
        }

        btnConectarServidorDirecto.isEnabled = false
        btnConectarServidorDirecto.text = "Vinculando por Relay…"
        ejecutor.execute {
            val resultado = try {
                val srv = ClienteSigilo.vincularConServidorViaRelay(
                    context = applicationContext,
                    relayHost = relayHost,
                    relayPuerto = relayPuerto,
                    relayToken = relayToken,
                    relayUsarTls = relayUsarTls,
                    serverId = serverId,
                    codigo6Digitos = codigo
                )
                Result.success(srv)
            } catch (e: Exception) {
                Result.failure(e)
            }
            runOnUiThread {
                btnConectarServidorDirecto.isEnabled = true
                btnConectarServidorDirecto.text = "Vincular con Servidor"
                resultado.onSuccess { srv ->
                    edtCodigoVinculacionCliente.setText("")
                    Toast.makeText(
                        this,
                        "Vinculado por Relay con ${srv.nombre} ($relayHost:$relayPuerto).",
                        Toast.LENGTH_LONG
                    ).show()
                    refrescarTodaLaInterfaz()
                }.onFailure { err ->
                    Toast.makeText(
                        this,
                        err.message ?: "No se pudo vincular con el Servidor a través del Relay.",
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
                        db.eliminarCarpeta(c.id)
                        refrescarTodaLaInterfaz()
                    }
                    .setNegativeButton("Cancelar", null)
                    .show()
            }

            contenedorCarpetas.addView(item)
        }
        aplicarCamuflajeSiCorresponde()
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
            val btnExplorarCli = item.findViewById<Button>(R.id.btnExplorarCliente)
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
                btnExplorarCli.visibility = View.VISIBLE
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

                btnExplorarCli.setOnClickListener {
                    val i = Intent(this, ActividadExploradorRemoto::class.java).apply {
                        putExtra(ActividadExploradorRemoto.EXTRA_ID_CLIENTE, peer.idDispositivo)
                    }
                    startActivity(i)
                }

                swActivo.visibility = View.VISIBLE
                btnRevocar.visibility = View.VISIBLE
            } else {
                val modoActual = prefs.modoConexion
                txtRol.text = when (modoActual) {
                    ModoConexion.LOCAL -> "Servidor · Vinculación permanente (Red local)"
                    ModoConexion.TAILSCALE -> "Servidor · Vinculación permanente (Tailscale)"
                    ModoConexion.RELAY -> "Servidor · Vinculación permanente (Relay)"
                    ModoConexion.INTERNET -> "Servidor · Vinculación permanente (Internet)"
                }
                val ipMostrar = if (modoActual == ModoConexion.LOCAL) {
                    peer.ipLocal.ifBlank { peer.ultimaIp }
                } else {
                    peer.ultimaIp.ifBlank { peer.ipLocal }
                }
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
                    ModoConexion.RELAY -> {
                        val rHost = peer.relayHost.ifBlank { prefs.relayHost }
                        val rPuerto = if (peer.relayPuerto in 1..65535) peer.relayPuerto else prefs.relayPuerto
                        val rTls = if (peer.relayHost.isNotBlank()) peer.relayUsarTls else prefs.relayUsarTls
                        if (rHost.isNotBlank()) {
                            "Relay: $rHost:$rPuerto${if (rTls) " (TLS)" else ""} · ID: ${peer.idDispositivo.take(8)}"
                        } else {
                            "Relay sin configurar · ID: ${peer.idDispositivo.take(8)}"
                        }
                    }
                    ModoConexion.LOCAL -> if (peer.ipLocal.isNotBlank() && peer.ultimaIp.isNotBlank() && peer.ipLocal != peer.ultimaIp) {
                        "Local: ${peer.ipLocal}:${peer.puerto} · Internet: ${peer.ultimaIp}"
                    } else {
                        "$ipMostrar:${peer.puerto}"
                    }
                    ModoConexion.INTERNET -> if (peer.ipLocal.isNotBlank() && peer.ipLocal != peer.ultimaIp) {
                        "Internet: ${peer.ultimaIp}:${peer.puerto} · Local: ${peer.ipLocal}"
                    } else {
                        "$ipMostrar:${peer.puerto}"
                    }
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
        val tokenTs = prefs.tailscaleApiKey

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

            if (tokenTs.isNotBlank()) {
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
                    if (borrarTailnet && ipTs.isNotBlank() && tokenTs.isNotBlank()) {
                        val resApi = try {
                            ApiTailscaleServidor.eliminarDispositivoDeTailnet(tokenTs, ipTs, peer.nombre)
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

    private fun refrescarHistorial() {
        val eventos = db.listarEventos(35)
        if (eventos.isEmpty()) {
            txtHistorialEventos.text = "Sin eventos todavía."
            return
        }
        val fmt = SimpleDateFormat("dd/MM HH:mm:ss", Locale.getDefault())
        txtHistorialEventos.text = eventos.joinToString("\n") { ev ->
            "[${fmt.format(Date(ev.timestamp))}] ${ev.tipo}: ${ev.mensaje}"
        }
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

    companion object {
        const val EXTRA_TAB_INICIAL = "extra_tab_inicial"
        const val TAB_CARPETAS = 0
        const val TAB_RED = 2
        const val TAB_SEGURIDAD = 3

        private const val REQ_ELEGIR_CARPETA_LOCAL = 2001
        private const val REQ_ELEGIR_CARPETA_RECEPCION = 2002
        private const val REQ_ESCANEAR_QR = 2003
        private const val REQ_PERMISO_CAMARA = 2004
    }
}
