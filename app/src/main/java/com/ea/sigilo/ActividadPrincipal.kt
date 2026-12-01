package com.ea.sigilo

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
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
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.ea.sigilo.datos.BaseDatosSync
import com.ea.sigilo.datos.CarpetaSincronizacion
import com.ea.sigilo.datos.DispositivoConfianza
import com.ea.sigilo.datos.EstiloWidget
import com.ea.sigilo.datos.ModoProgramacion
import com.ea.sigilo.datos.PreferenciasSeguras
import com.ea.sigilo.datos.RolRemoto
import com.ea.sigilo.datos.SesionBloqueo
import com.ea.sigilo.red.ActividadEscanerQr
import com.ea.sigilo.red.ActividadExploradorRemoto
import com.ea.sigilo.red.CacheStreamServidor
import com.ea.sigilo.red.ClienteSigilo
import com.ea.sigilo.red.ComprobadorActualizaciones
import com.ea.sigilo.red.GestorVinculacion
import com.ea.sigilo.red.InfoActualizacion
import com.ea.sigilo.red.ProtocoloWan
import com.ea.sigilo.red.QrVinculacion
import com.ea.sigilo.red.ServidorSigilo
import com.ea.sigilo.red.TunelClienteSigilo
import com.ea.sigilo.seguridad.ActividadDesbloqueo
import com.ea.sigilo.seguridad.CamuflajeDiagnostico
import com.ea.sigilo.seguridad.GestorPermisosAlmacenamiento
import com.ea.sigilo.seguridad.GestorVisibilidad
import com.ea.sigilo.sincronizacion.ExploradorSaf
import com.ea.sigilo.sincronizacion.MotorSincronizacion
import com.ea.sigilo.sincronizacion.ProgramadorSync
import com.ea.sigilo.widget.WidgetAcceso
import com.ea.sigilo.widget.WidgetServidorHosts
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Pantalla principal de Sigilo. Se adapta automáticamente al APK instalado:
 * - Sigilo Cliente (violeta): carpetas locales, horario/exclusiones, conexión directa a IP pública + puerto + QR,
 *   túnel inverso saliente, modo oculto con PIN, camuflaje diagnóstico y widgets discretos.
 * - Sigilo Servidor (verde esmeralda): puerto TCP configurable, detección/edición de IP pública o DDNS,
 *   generación de código y QR, supervisión de Clientes en línea, sincronización remota, explorador/streaming
 *   con caché LRU vaciable y widget «Hosts en línea».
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
            aplicarCamuflajeSiCorresponde()
            Toast.makeText(this, "Interfaz revelada temporalmente.", Toast.LENGTH_SHORT).show()
        }
    }

    // Cabecera y progreso persistente
    private lateinit var raizPrincipal: View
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
    private lateinit var panelHorario: View
    private lateinit var panelRed: View
    private lateinit var panelSeguridad: View

    // Navegación inferior
    private lateinit var barraInferiorNav: View
    private lateinit var tabCarpetas: TextView
    private lateinit var tabHorario: TextView
    private lateinit var tabClientesServidor: TextView
    private lateinit var tabRed: TextView
    private lateinit var tabSeguridad: TextView
    private lateinit var btnFabAccionRapida: TextView

    // Panel 1: Carpetas (Cliente)
    private lateinit var txtResumenRed: TextView
    private lateinit var txtResumenSync: TextView
    private lateinit var txtAnilloCarpetas: TextView
    private lateinit var btnSincronizarTodo: Button
    private lateinit var btnAnadirCarpeta: Button
    private lateinit var tarjetaPermisoAlmacenamiento: View
    private lateinit var tarjetaBateriaSinRestricciones: View
    private lateinit var txtContadorCarpetas: TextView
    private lateinit var txtSinCarpetas: TextView
    private lateinit var contenedorCarpetas: LinearLayout

    // Panel 2: Horario y exclusiones (Cliente)
    private lateinit var edtPatronesExcluidos: EditText
    private lateinit var edtDirectoriosExcluidos: EditText
    private lateinit var txtResumenHorario: TextView
    private lateinit var swProgramacionActiva: Switch
    private lateinit var rgModoHorario: RadioGroup
    private lateinit var rbModoIntervalo: RadioButton
    private lateinit var rbModoDiaria: RadioButton
    private lateinit var filaIntervalo: View
    private lateinit var spIntervalo: Spinner
    private lateinit var filaHoraDiaria: View
    private lateinit var btnElegirHora: Button
    private lateinit var swSoloWifi: Switch
    private lateinit var swSoloCargando: Switch
    private lateinit var swIniciarSistema: Switch

    // Panel 3: Conexión Internet (Cliente y Servidor)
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
    private lateinit var txtEstadoBateriaRed: TextView
    private lateinit var btnValidarBateriaRed: Button

    // Controles Servidor
    private lateinit var seccionControlesServidor: View
    private lateinit var edtHostPublicoServidor: EditText
    private lateinit var btnDetectarIpPublica: Button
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
    private lateinit var btnGenerarCodigo: Button

    // Controles Cliente conexión directa
    private lateinit var tarjetaConectarServidorCliente: View
    private lateinit var txtEstadoTunelCliente: TextView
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

    // Panel 4: Oculto / Ajustes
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
    private lateinit var swBloquearCapturas: Switch
    private lateinit var swCamuflajeDiagnostico: Switch
    private lateinit var btnLimpiarHistorial: TextView
    private lateinit var txtHistorialEventos: TextView

    private var ignorandoSwitches: Boolean = false
    private var ultimoCodigoQrGenerado: String = ""

    private val intervalosMinutos = listOf(5, 15, 30, 60, 180, 360, 720)
    private val etiquetasIntervalos = listOf(
        "Cada 5 minutos",
        "Cada 15 minutos",
        "Cada 30 minutos",
        "Cada 1 hora",
        "Cada 3 horas",
        "Cada 6 horas",
        "Cada 12 horas"
    )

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
                actualizarInfoCacheStream()
                refrescarListaConfianza()
                actualizarResumenHeroServidor()
            } else {
                actualizarInfoDispositivoLocal()
                refrescarListaConfianza()
                actualizarResumenHeroCliente()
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
            if (prefs.tunelClienteActivo) {
                TunelClienteSigilo.iniciar(this)
            }
        }

        val tabSolicitada = intent?.getIntExtra(EXTRA_TAB_INICIAL, -1) ?: -1
        val tabInicial = if (esServidor) {
            if (tabSolicitada == TAB_SEGURIDAD) TAB_SEGURIDAD else TAB_RED
        } else {
            if (tabSolicitada in TAB_CARPETAS..TAB_SEGURIDAD) tabSolicitada else TAB_CARPETAS
        }
        seleccionarPestana(tabInicial)
        refrescarTodaLaInterfaz()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        val tabSolicitada = intent?.getIntExtra(EXTRA_TAB_INICIAL, -1) ?: -1
        if (esServidor && (tabSolicitada == TAB_RED || tabSolicitada == TAB_SEGURIDAD)) {
            seleccionarPestana(tabSolicitada)
        } else if (!esServidor && tabSolicitada in TAB_CARPETAS..TAB_SEGURIDAD) {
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
        handler.removeCallbacks(refrescoPeriodico)
        handler.removeCallbacks(runnableRevelarCamuflaje)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (SesionBloqueo.estaEnFlujoExterno()) {
            SesionBloqueo.finalizarFlujoExterno()
        }
        if (!esServidor && prefs.tienePinConfigurado() && !SesionBloqueo.estaDesbloqueada()) {
            abrirPantallaDesbloqueo()
            return
        }
        if (esServidor && prefs.servidorActivo && !ServidorSigilo.estaActivo()) {
            ServidorSigilo.iniciar(this)
        } else if (!esServidor && prefs.tunelClienteActivo && !TunelClienteSigilo.estaActivo()) {
            TunelClienteSigilo.iniciar(this)
        }

        camuflajeReveladoTemporal = false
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
            val dentroLogo = estaDentroDeVista(chipLogoCabecera, ev)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (dentroLogo) {
                        revelandoPorPulsacionLarga = true
                        handler.removeCallbacks(runnableRevelarCamuflaje)
                        handler.postDelayed(runnableRevelarCamuflaje, 3_000L)
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (revelandoPorPulsacionLarga && !dentroLogo) {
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
                db.registrarEvento("CARPETA", "Añadida carpeta local «$nombre» (destino: $remoto, id=$id).")
                refrescarTodaLaInterfaz()
                Toast.makeText(this, "Carpeta «$nombre» añadida.", Toast.LENGTH_SHORT).show()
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
                if (host.isNotBlank() && codigo.length == 6) {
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
        raizPrincipal = findViewById(R.id.raizPrincipal)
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
        panelHorario = findViewById(R.id.panelHorario)
        panelRed = findViewById(R.id.panelRed)
        panelSeguridad = findViewById(R.id.panelSeguridad)

        barraInferiorNav = findViewById(R.id.barraInferiorNav)
        tabCarpetas = findViewById(R.id.tabCarpetas)
        tabHorario = findViewById(R.id.tabHorario)
        tabClientesServidor = findViewById(R.id.tabClientesServidor)
        tabRed = findViewById(R.id.tabRed)
        tabSeguridad = findViewById(R.id.tabSeguridad)
        btnFabAccionRapida = findViewById(R.id.btnFabAccionRapida)

        txtResumenRed = findViewById(R.id.txtResumenRed)
        txtResumenSync = findViewById(R.id.txtResumenSync)
        txtAnilloCarpetas = findViewById(R.id.txtAnilloCarpetas)
        btnSincronizarTodo = findViewById(R.id.btnSincronizarTodo)
        btnAnadirCarpeta = findViewById(R.id.btnAnadirCarpeta)
        tarjetaPermisoAlmacenamiento = findViewById(R.id.tarjetaPermisoAlmacenamiento)
        tarjetaBateriaSinRestricciones = findViewById(R.id.tarjetaBateriaSinRestricciones)
        txtContadorCarpetas = findViewById(R.id.txtContadorCarpetas)
        txtSinCarpetas = findViewById(R.id.txtSinCarpetas)
        contenedorCarpetas = findViewById(R.id.contenedorCarpetas)

        edtPatronesExcluidos = findViewById(R.id.edtPatronesExcluidos)
        edtDirectoriosExcluidos = findViewById(R.id.edtDirectoriosExcluidos)
        txtResumenHorario = findViewById(R.id.txtResumenHorario)
        swProgramacionActiva = findViewById(R.id.swProgramacionActiva)
        rgModoHorario = findViewById(R.id.rgModoHorario)
        rbModoIntervalo = findViewById(R.id.rbModoIntervalo)
        rbModoDiaria = findViewById(R.id.rbModoDiaria)
        filaIntervalo = findViewById(R.id.filaIntervalo)
        spIntervalo = findViewById(R.id.spIntervalo)
        filaHoraDiaria = findViewById(R.id.filaHoraDiaria)
        btnElegirHora = findViewById(R.id.btnElegirHora)
        swSoloWifi = findViewById(R.id.swSoloWifi)
        swSoloCargando = findViewById(R.id.swSoloCargando)
        swIniciarSistema = findViewById(R.id.swIniciarSistema)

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
        txtEstadoBateriaRed = findViewById(R.id.txtEstadoBateriaRed)
        btnValidarBateriaRed = findViewById(R.id.btnValidarBateriaRed)

        seccionControlesServidor = findViewById(R.id.seccionControlesServidor)
        edtHostPublicoServidor = findViewById(R.id.edtHostPublicoServidor)
        btnDetectarIpPublica = findViewById(R.id.btnDetectarIpPublica)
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
        btnGenerarCodigo = findViewById(R.id.btnGenerarCodigo)

        tarjetaConectarServidorCliente = findViewById(R.id.tarjetaConectarServidorCliente)
        txtEstadoTunelCliente = findViewById(R.id.txtEstadoTunelCliente)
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
        swBloquearCapturas = findViewById(R.id.swBloquearCapturas)
        swCamuflajeDiagnostico = findViewById(R.id.swCamuflajeDiagnostico)
        btnLimpiarHistorial = findViewById(R.id.btnLimpiarHistorial)
        txtHistorialEventos = findViewById(R.id.txtHistorialEventos)
    }

    private fun aplicarEstilosSegunRol() {
        if (esServidor) {
            val verde = getColor(R.color.verde_servidor)
            val menta = getColor(R.color.menta)
            raizPrincipal.setBackgroundResource(R.drawable.fondo_pantalla_clara_servidor)
            chipLogoCabecera.setBackgroundResource(R.drawable.fondo_chip_verde)
            imgLogoCabecera.setImageResource(R.drawable.ic_rol_servidor)
            imgLogoCabecera.imageTintList = ColorStateList.valueOf(verde)
            txtTituloCabecera.text = "Sigilo Servidor"
            txtSubtituloCabecera.text = "Servidor directo TCP · Internet cifrado"

            barraInferiorNav.setBackgroundResource(R.drawable.fondo_barra_inferior_servidor)
            btnFabAccionRapida.setBackgroundResource(R.drawable.fondo_fab_verde)
            tabCarpetas.visibility = View.GONE
            tabHorario.visibility = View.GONE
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

            chipRolDispositivo.setBackgroundResource(R.drawable.fondo_chip_verde)
            imgRolDispositivo.setImageResource(R.drawable.ic_rol_servidor)
            imgRolDispositivo.imageTintList = ColorStateList.valueOf(verde)
            txtRolActualDispositivo.text = "Sigilo Servidor (${packageName})"
            txtRolActualDispositivo.setTextColor(verde)
            btnComprobarActualizaciones.setBackgroundResource(R.drawable.fondo_boton_secundario_verde)
            btnComprobarActualizaciones.setTextColor(verde)
            btnLimpiarHistorial.setTextColor(verde)

            tarjetaWidgetServidor.visibility = View.VISIBLE
            tarjetaPinSeguridad.visibility = View.GONE
            tarjetaOcultacionWidget.visibility = View.GONE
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
            txtRolActualDispositivo.text = "Sigilo Cliente (${packageName})"
            tarjetaWidgetServidor.visibility = View.GONE
            tarjetaPinSeguridad.visibility = View.VISIBLE
            tarjetaOcultacionWidget.visibility = View.VISIBLE
        }
    }

    private fun aplicarWindowInsets() {
        val cabecera = findViewById<View>(R.id.cabeceraPrincipal)
        val contenedorBarra = findViewById<View>(R.id.contenedorBarraInferior)
        val padTopBase = cabecera.paddingTop
        val padBottomBase = contenedorBarra.paddingBottom
        raizPrincipal.setOnApplyWindowInsetsListener { _, insets ->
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
            insets
        }
        raizPrincipal.requestApplyInsets()
    }

    private fun configurarEventos() {
        tabCarpetas.setOnClickListener { seleccionarPestana(TAB_CARPETAS) }
        tabHorario.setOnClickListener { seleccionarPestana(TAB_HORARIO) }
        tabClientesServidor.setOnClickListener { seleccionarPestana(TAB_RED) }
        tabRed.setOnClickListener { seleccionarPestana(TAB_RED) }
        tabSeguridad.setOnClickListener { seleccionarPestana(TAB_SEGURIDAD) }

        btnFabAccionRapida.setOnClickListener {
            if (esServidor) {
                seleccionarPestana(TAB_RED)
                generarNuevoCodigoVinculacion()
            } else {
                seleccionarPestana(TAB_CARPETAS)
                lanzarSelectorCarpeta(REQ_ELEGIR_CARPETA_LOCAL)
            }
        }

        btnBloquearAhora.setOnClickListener {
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

        findViewById<Button>(R.id.btnGuardarExclusiones).setOnClickListener {
            prefs.patronesExcluidos = edtPatronesExcluidos.text.toString()
            prefs.directoriosExcluidos = edtDirectoriosExcluidos.text.toString()
            db.registrarEvento("AJUSTES", "Filtros de exclusión actualizados.")
            Toast.makeText(this, "Exclusiones guardadas.", Toast.LENGTH_SHORT).show()
        }

        rgModoHorario.setOnCheckedChangeListener { _, checkedId ->
            val esDiaria = checkedId == R.id.rbModoDiaria
            filaIntervalo.visibility = if (esDiaria) View.GONE else View.VISIBLE
            filaHoraDiaria.visibility = if (esDiaria) View.VISIBLE else View.GONE
        }

        btnElegirHora.setOnClickListener {
            TimePickerDialog(
                this,
                { _, hourOfDay, minute ->
                    prefs.horaDiaria = hourOfDay
                    prefs.minutoDiario = minute
                    btnElegirHora.text = String.format("%02d:%02d", hourOfDay, minute)
                },
                prefs.horaDiaria,
                prefs.minutoDiario,
                true
            ).show()
        }

        findViewById<Button>(R.id.btnGuardarHorario).setOnClickListener {
            prefs.programacionActiva = swProgramacionActiva.isChecked
            prefs.modoProgramacion = if (rbModoDiaria.isChecked) ModoProgramacion.HORA_DIARIA else ModoProgramacion.INTERVALO
            val pos = spIntervalo.selectedItemPosition.coerceIn(0, intervalosMinutos.lastIndex)
            prefs.intervaloMinutos = intervalosMinutos[pos]
            prefs.soloWifi = swSoloWifi.isChecked
            prefs.soloCargando = swSoloCargando.isChecked
            prefs.iniciarConSistema = swIniciarSistema.isChecked
            ProgramadorSync.aplicarProgramacion(this)
            txtResumenHorario.text = ProgramadorSync.describirProgramacion(prefs)
            Toast.makeText(this, "Programación aplicada.", Toast.LENGTH_SHORT).show()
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
            prefs.nombreDispositivoLocal = nombre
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
                } else {
                    TunelClienteSigilo.detener()
                }
            }
            actualizarInfoDispositivoLocal()
        }

        btnValidarBateriaRed.setOnClickListener {
            GestorPermisosAlmacenamiento.solicitarBateriaSinRestricciones(this)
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
            val puerto = edtPuertoServidor.text.toString().trim().toIntOrNull()
            if (puerto == null || puerto !in 1024..65535) {
                Toast.makeText(this, "Introduce un puerto TCP entre 1024 y 65535.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.hostPublicoServidor = host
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
            val host = edtIpPublicaServidor.text.toString().trim()
            val puerto = edtPuertoRemotoServidor.text.toString().trim().toIntOrNull()
                ?: PreferenciasSeguras.PUERTO_DEFECTO_WAN
            val codigo = edtCodigoVinculacionCliente.text.toString().filter { it.isDigit() }
            ejecutarVinculacionDirecta(host, puerto, codigo)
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
            Toast.makeText(
                this,
                if (isChecked) "Icono ocultado. Usa el widget + PIN para abrir Sigilo." else "Icono restaurado.",
                Toast.LENGTH_LONG
            ).show()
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

            edtPatronesExcluidos.setText(prefs.patronesExcluidos)
            edtDirectoriosExcluidos.setText(prefs.directoriosExcluidos)

            spIntervalo.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, etiquetasIntervalos)
            val idxInt = intervalosMinutos.indexOf(prefs.intervaloMinutos).let { if (it >= 0) it else 3 }
            spIntervalo.setSelection(idxInt)

            swProgramacionActiva.isChecked = prefs.programacionActiva
            val esDiaria = prefs.modoProgramacion == ModoProgramacion.HORA_DIARIA
            rbModoDiaria.isChecked = esDiaria
            rbModoIntervalo.isChecked = !esDiaria
            filaIntervalo.visibility = if (esDiaria) View.GONE else View.VISIBLE
            filaHoraDiaria.visibility = if (esDiaria) View.VISIBLE else View.GONE
            btnElegirHora.text = String.format("%02d:%02d", prefs.horaDiaria, prefs.minutoDiario)
            swSoloWifi.isChecked = prefs.soloWifi
            swSoloCargando.isChecked = prefs.soloCargando
            swIniciarSistema.isChecked = prefs.iniciarConSistema
            txtResumenHorario.text = ProgramadorSync.describirProgramacion(prefs)

            swServicioRedActivo.isChecked = if (esServidor) prefs.servidorActivo else prefs.tunelClienteActivo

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
        panelHorario.visibility = if (!esServidor && tab == TAB_HORARIO) View.VISIBLE else View.GONE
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
            estilizar(tabHorario, tab == TAB_HORARIO)
            estilizar(tabRed, tab == TAB_RED)
            estilizar(tabSeguridad, tab == TAB_SEGURIDAD)
        }
    }

    private fun refrescarTodaLaInterfaz() {
        actualizarBarraProgreso()
        actualizarPermisosYBateria()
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
    }

    private fun actualizarResumenHeroCliente() {
        val servidores = db.listarServidoresActivos()
        val conectados = servidores.count { TunelClienteSigilo.estaConectadoAServidor(it.idDispositivo) }
        txtResumenRed.text = when {
            servidores.isEmpty() -> "Internet: sin Servidor vinculado"
            conectados > 0 -> "Internet: conectado con $conectados/${servidores.size} Servidor(es)"
            else -> "Internet: ${servidores.size} Servidor(es) · reconectando túnel…"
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
        if (esServidor) {
            val ipLocal = ProtocoloWan.obtenerIpLocalDispositivo()
            val ipPub = prefs.hostPublicoServidor.ifBlank { prefs.ipPublicaDetectada }.ifBlank { "sin detectar" }
            val puerto = if (ServidorSigilo.estaActivo()) ServidorSigilo.puertoActivo else prefs.puertoServidorWan
            val estado = if (ServidorSigilo.estaActivo()) "Escuchando TCP :$puerto" else "Detenido"
            txtInfoDispositivoLocal.text = "Pública: $ipPub · Local: $ipLocal · $estado"
            txtHintPortForward.text =
                "Configura en tu router: reenvío TCP puerto $puerto → $ipLocal:$puerto."
        } else {
            val conectados = TunelClienteSigilo.cantidadServidoresConectados()
            val estado = when {
                !prefs.tunelClienteActivo -> "Túnel pausado"
                conectados > 0 -> "Túnel activo con $conectados Servidor(es)"
                db.listarServidoresActivos().isEmpty() -> "Sin Servidor vinculado"
                else -> "Reconectando túnel saliente…"
            }
            txtInfoDispositivoLocal.text = "ID: ${prefs.idDispositivoLocal.take(8)} · $estado"
            txtEstadoTunelCliente.text = if (conectados > 0) {
                "Túnel cifrado activo por Internet (no requiere puertos abiertos en este teléfono)."
            } else {
                "Introduce la IP pública (o dominio), el puerto definido por el Servidor y el código de 6 dígitos."
            }
        }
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

        val hostAnunciado = prefs.hostPublicoServidor.ifBlank { prefs.ipPublicaDetectada }
        val puerto = if (ServidorSigilo.estaActivo()) ServidorSigilo.puertoActivo else prefs.puertoServidorWan
        if (hostAnunciado.isNotBlank() && QrVinculacion.esDireccionValida(hostAnunciado)) {
            val uriQr = QrVinculacion.construirUri(hostAnunciado, puerto, codigo, prefs.nombreDispositivoLocal)
            if (uriQr != ultimoCodigoQrGenerado) {
                ultimoCodigoQrGenerado = uriQr
                val bmp = QrVinculacion.generarBitmapQr(uriQr)
                if (bmp != null) {
                    imgQrVinculacion.setImageBitmap(bmp)
                    contenedorQrVinculacion.visibility = View.VISIBLE
                    txtAvisoQrVinculacion.text = "QR listo: $hostAnunciado:$puerto · Escanéalo desde Sigilo Cliente"
                }
            }
        } else {
            contenedorQrVinculacion.visibility = View.GONE
            txtAvisoQrVinculacion.text =
                "Pulsa «Detectar IP» o escribe tu IP pública / dominio para generar también el QR."
        }
    }

    private fun ejecutarVinculacionDirecta(host: String, puerto: Int, codigo: String) {
        if (host.isBlank() || !QrVinculacion.esDireccionValida(host)) {
            Toast.makeText(this, "Introduce la IP pública o dominio del Servidor.", Toast.LENGTH_SHORT).show()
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
                    Toast.makeText(this, "Vinculado con ${srv.nombre} (${srv.ultimaIp}:${srv.puerto}).", Toast.LENGTH_LONG).show()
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
                    .setMessage("¿Dejar de sincronizar «${c.nombreMostrar}»?")
                    .setPositiveButton("Quitar") { _, _ ->
                        db.eliminarCarpeta(c.id)
                        refrescarTodaLaInterfaz()
                    }
                    .setNegativeButton("Cancelar", null)
                    .show()
            }

            contenedorCarpetas.addView(item)
        }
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
            val swActivo = item.findViewById<Switch>(R.id.swDispositivoActivo)
            val filaAcciones = item.findViewById<View>(R.id.filaAccionesCliente)
            val btnSyncCli = item.findViewById<Button>(R.id.btnSincronizarCliente)
            val btnExplorarCli = item.findViewById<Button>(R.id.btnExplorarCliente)
            val btnProbar = item.findViewById<Button>(R.id.btnProbarDispositivo)
            val btnRevocar = item.findViewById<Button>(R.id.btnRevocarDispositivo)

            txtNombre.text = peer.nombre
            indicador.visibility = View.VISIBLE
            indicador.setBackgroundResource(if (conectado) R.drawable.esfera_conectado else R.drawable.esfera_desconectado)
            txtEstado.visibility = View.VISIBLE
            txtEstado.text = if (conectado) "En línea" else "Desconectado"
            txtEstado.setTextColor(if (conectado) colorOk else colorRojo)

            if (esServidor) {
                chip.setBackgroundResource(R.drawable.fondo_chip_verde)
                img.imageTintList = ColorStateList.valueOf(verde)
                txtRol.setBackgroundResource(R.drawable.fondo_pill_estado_verde)
                txtRol.setTextColor(verde)
                txtRol.text = "Cliente · Túnel inverso"
                txtDetalle.text = if (peer.ultimaIp.isNotBlank()) "Última IP: ${peer.ultimaIp}" else "Esperando conexión del Cliente"

                filaAcciones.visibility = View.VISIBLE
                btnSyncCli.visibility = View.VISIBLE
                btnSyncCli.setBackgroundResource(R.drawable.fondo_boton_verde)
                btnExplorarCli.visibility = View.VISIBLE
                btnExplorarCli.setBackgroundResource(R.drawable.fondo_boton_secundario_verde)
                btnExplorarCli.setTextColor(verde)
                btnProbar.setBackgroundResource(R.drawable.fondo_boton_secundario_verde)
                btnProbar.setTextColor(verde)

                btnSyncCli.setOnClickListener {
                    ejecutor.execute {
                        val res = MotorSincronizacion.sincronizarClienteDesdeServidor(applicationContext, peer, "Servidor")
                        runOnUiThread {
                            Toast.makeText(this, res.mensaje, Toast.LENGTH_LONG).show()
                            refrescarTodaLaInterfaz()
                        }
                    }
                }
                btnExplorarCli.setOnClickListener {
                    val i = Intent(this, ActividadExploradorRemoto::class.java).apply {
                        putExtra(ActividadExploradorRemoto.EXTRA_ID_CLIENTE, peer.idDispositivo)
                    }
                    startActivity(i)
                }
            } else {
                txtRol.text = "Servidor · Internet directo"
                txtDetalle.text = "${peer.ultimaIp}:${peer.puerto}"
                filaAcciones.visibility = View.GONE
            }

            swActivo.isChecked = peer.activo
            swActivo.setOnCheckedChangeListener { _, checked ->
                db.cambiarEstadoDispositivo(peer.id, checked)
                if (esServidor) {
                    if (!checked) ServidorSigilo.desconectarCliente(peer.idDispositivo)
                } else {
                    TunelClienteSigilo.sincronizarServidores(this)
                }
                refrescarListaConfianza()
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
                        refrescarListaConfianza()
                    }
                }
            }

            btnRevocar.setOnClickListener {
                AlertDialog.Builder(this)
                    .setTitle("Revocar dispositivo")
                    .setMessage("¿Eliminar la confianza con «${peer.nombre}»?")
                    .setPositiveButton("Revocar") { _, _ ->
                        db.revocarDispositivo(peer.id)
                        if (esServidor) {
                            ServidorSigilo.desconectarCliente(peer.idDispositivo)
                            WidgetServidorHosts.actualizarTodos(this)
                        } else {
                            TunelClienteSigilo.sincronizarServidores(this)
                        }
                        refrescarTodaLaInterfaz()
                    }
                    .setNegativeButton("Cancelar", null)
                    .show()
            }

            contenedorConfianza.addView(item)
        }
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
        if (esServidor) return
        val activo = estaCamuflajeBloqueando()
        CamuflajeDiagnostico.aplicarSobreArbol(raizPrincipal, activo)
    }

    private fun estaDentroDeVista(vista: View, ev: MotionEvent): Boolean {
        val loc = IntArray(2)
        vista.getLocationOnScreen(loc)
        return ev.rawX >= loc[0] && ev.rawX <= loc[0] + vista.width &&
            ev.rawY >= loc[1] && ev.rawY <= loc[1] + vista.height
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
        const val TAB_HORARIO = 1
        const val TAB_RED = 2
        const val TAB_SEGURIDAD = 3

        private const val REQ_ELEGIR_CARPETA_LOCAL = 2001
        private const val REQ_ELEGIR_CARPETA_RECEPCION = 2002
        private const val REQ_ESCANEAR_QR = 2003
        private const val REQ_PERMISO_CAMARA = 2004
    }
}
