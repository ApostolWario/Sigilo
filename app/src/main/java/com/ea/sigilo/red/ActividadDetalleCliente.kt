package com.ea.sigilo.red

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.ea.sigilo.R
import com.ea.sigilo.datos.BaseDatosSync
import com.ea.sigilo.datos.CarpetaRemotaCliente
import com.ea.sigilo.datos.DireccionSync
import com.ea.sigilo.datos.DispositivoConfianza
import com.ea.sigilo.datos.PreferenciasSeguras
import com.ea.sigilo.datos.SesionBloqueo
import com.ea.sigilo.sincronizacion.MotorSincronizacion
import com.ea.sigilo.widget.WidgetServidorHosts
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Ventana de detalle de un Cliente vinculado (exclusiva del APK Servidor).
 * Muestra su estado en línea, última vez visto, carpetas autorizadas por el Cliente,
 * acceso al explorador de archivos y subida directa de archivos hacia una carpeta autorizada.
 */
class ActividadDetalleCliente : Activity() {

    private lateinit var db: BaseDatosSync
    private lateinit var cliente: DispositivoConfianza

    private lateinit var txtNombre: TextView
    private lateinit var txtSubtitulo: TextView
    private lateinit var progreso: ProgressBar
    private lateinit var indicadorEstado: View
    private lateinit var txtEstado: TextView
    private lateinit var txtUltimaConexion: TextView
    private lateinit var txtIp: TextView
    private lateinit var btnProbar: Button
    private lateinit var btnExplorar: Button
    private lateinit var btnSubirArchivo: Button
    private lateinit var btnSincronizar: Button
    private lateinit var btnUbicarMapa: Button
    private lateinit var btnNotificaciones: Button
    private lateinit var txtEstadoSubida: TextView
    private lateinit var txtTituloCarpetas: TextView
    private lateinit var txtResumenGobernanza: TextView
    private lateinit var txtEstadoCarpetas: TextView
    private lateinit var contenedorCarpetas: LinearLayout
    private lateinit var txtInfoTailscaleHost: TextView
    private lateinit var btnEliminarHost: Button
    private lateinit var txtEstadoMostrarDirectorios: TextView
    private lateinit var swMostrarDirectoriosCliente: Switch
    private lateinit var progresoVistaCliente: ProgressBar

    private var actualizandoSwitchVistaCliente = false
    private var vistaClienteEnCurso = false
    private var clienteEstabaDesconectado = true

    private val ejecutor = Executors.newCachedThreadPool()
    private val handler = Handler(Looper.getMainLooper())
    private var carpetasAutorizadas: List<CarpetaRemotaCliente> = emptyList()
    private var carpetaDestinoSubida: String = ""

    private val refrescoEstado = object : Runnable {
        override fun run() {
            recargarClienteYEstado()
            handler.postDelayed(this, 2_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Tema_Servidor)
        super.onCreate(savedInstanceState)

        db = BaseDatosSync.obtener(this)
        val idCliente = intent?.getStringExtra(EXTRA_ID_CLIENTE).orEmpty()
        val encontrado = db.obtenerDispositivoPorIdRemoto(idCliente)
        if (encontrado == null) {
            Toast.makeText(this, "Cliente no encontrado.", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        cliente = encontrado

        setContentView(R.layout.actividad_detalle_cliente)
        enlazarVistas()
        configurarEventos()
        recargarClienteYEstado()
        cargarCarpetasAutorizadas()
    }

    override fun onResume() {
        super.onResume()
        recargarClienteYEstado()
        cargarCarpetasAutorizadas()
        handler.removeCallbacks(refrescoEstado)
        handler.post(refrescoEstado)
    }

    override fun onPause() {
        handler.removeCallbacks(refrescoEstado)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        ejecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        SesionBloqueo.registrarActividad()
    }

    @Deprecated("Resultado de Activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_ELEGIR_ARCHIVO_SUBIDA && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            if (carpetaDestinoSubida.isNotBlank()) {
                subirArchivoSeleccionado(carpetaDestinoSubida, uri)
            }
        }
    }

    private fun enlazarVistas() {
        txtNombre = findViewById(R.id.txtNombreDetalleCliente)
        txtSubtitulo = findViewById(R.id.txtSubtituloDetalleCliente)
        progreso = findViewById(R.id.progresoDetalleCliente)
        indicadorEstado = findViewById(R.id.indicadorDetalleEstado)
        txtEstado = findViewById(R.id.txtEstadoDetalleCliente)
        txtUltimaConexion = findViewById(R.id.txtUltimaConexionDetalle)
        txtIp = findViewById(R.id.txtIpDetalleCliente)
        btnProbar = findViewById(R.id.btnProbarDetalleCliente)
        btnExplorar = findViewById(R.id.btnExplorarDetalleCliente)
        btnSubirArchivo = findViewById(R.id.btnSubirArchivoDetalleCliente)
        btnSincronizar = findViewById(R.id.btnSincronizarDetalleCliente)
        btnUbicarMapa = findViewById(R.id.btnUbicarDetalleCliente)
        btnNotificaciones = findViewById(R.id.btnNotificacionesDetalleCliente)
        txtEstadoSubida = findViewById(R.id.txtEstadoSubidaDetalle)
        txtTituloCarpetas = findViewById(R.id.txtTituloCarpetasDetalle)
        txtResumenGobernanza = findViewById(R.id.txtResumenGobernanzaDetalle)
        txtEstadoCarpetas = findViewById(R.id.txtEstadoCarpetasDetalle)
        contenedorCarpetas = findViewById(R.id.contenedorCarpetasDetalle)
        txtInfoTailscaleHost = findViewById(R.id.txtInfoTailscaleHostDetalle)
        btnEliminarHost = findViewById(R.id.btnEliminarHostDetalle)
        txtEstadoMostrarDirectorios = findViewById(R.id.txtEstadoMostrarDirectorios)
        swMostrarDirectoriosCliente = findViewById(R.id.swMostrarDirectoriosCliente)
        progresoVistaCliente = findViewById(R.id.progresoVistaCliente)

        val raiz = findViewById<View>(R.id.raizDetalleCliente)
        val cabecera = findViewById<View>(R.id.cabeceraDetalleCliente)
        val scroll = findViewById<View>(R.id.scrollDetalleCliente)
        val padTopBase = cabecera.paddingTop
        val padBottomBase = scroll.paddingBottom
        raiz.setOnApplyWindowInsetsListener { _, insets ->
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
            scroll.setPadding(scroll.paddingLeft, scroll.paddingTop, scroll.paddingRight, padBottomBase + bottom)
            insets
        }
        raiz.requestApplyInsets()
    }

    private fun configurarEventos() {
        findViewById<Button>(R.id.btnVolverDetalleCliente).setOnClickListener { finish() }

        btnProbar.setOnClickListener {
            btnProbar.isEnabled = false
            progreso.visibility = View.VISIBLE
            ejecutor.execute {
                val msg = try {
                    ClienteSigilo.probarConexion(applicationContext, cliente)
                } catch (e: Exception) {
                    e.message ?: "Cliente sin conexión activa."
                }
                runOnUiThread {
                    btnProbar.isEnabled = true
                    progreso.visibility = View.GONE
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    recargarClienteYEstado()
                    cargarCarpetasAutorizadas()
                }
            }
        }

        btnExplorar.setOnClickListener {
            abrirExplorador("")
        }

        btnSubirArchivo.setOnClickListener {
            iniciarFlujoSubidaArchivo()
        }

        btnSincronizar.setOnClickListener {
            progreso.visibility = View.VISIBLE
            btnSincronizar.isEnabled = false
            ejecutor.execute {
                val res = MotorSincronizacion.sincronizarClienteDesdeServidor(applicationContext, cliente, "Servidor")
                runOnUiThread {
                    progreso.visibility = View.GONE
                    btnSincronizar.isEnabled = true
                    Toast.makeText(this, res.mensaje, Toast.LENGTH_LONG).show()
                    recargarClienteYEstado()
                    cargarCarpetasAutorizadas()
                }
            }
        }

        btnUbicarMapa.setOnClickListener {
            val i = Intent(this, ActividadMapaCliente::class.java).apply {
                putExtra(ActividadMapaCliente.EXTRA_ID_CLIENTE, cliente.idDispositivo)
            }
            startActivity(i)
        }

        btnNotificaciones.setOnClickListener {
            val i = Intent(this, ActividadNotificacionesCliente::class.java).apply {
                putExtra(ActividadNotificacionesCliente.EXTRA_ID_CLIENTE, cliente.idDispositivo)
            }
            startActivity(i)
        }

        swMostrarDirectoriosCliente.setOnCheckedChangeListener { _, marcado ->
            if (actualizandoSwitchVistaCliente) return@setOnCheckedChangeListener
            guardarVistaCliente(marcado)
        }

        findViewById<TextView>(R.id.btnAgregarCarpetaDetalle).setOnClickListener {
            abrirExplorador("")
        }

        findViewById<TextView>(R.id.btnRefrescarCarpetasDetalle).setOnClickListener {
            cargarCarpetasAutorizadas()
        }

        btnEliminarHost.setOnClickListener {
            confirmarEliminarConexionHost()
        }
    }

    // --- Vista del Cliente (directorios locales) decidida desde el Servidor ---

    private fun cargarVistaCliente() {
        val conectado = ServidorSigilo.tieneTunelActivo(cliente.idDispositivo)
        if (!conectado) {
            actualizandoSwitchVistaCliente = true
            swMostrarDirectoriosCliente.isChecked = false
            actualizandoSwitchVistaCliente = false
            swMostrarDirectoriosCliente.isEnabled = false
            txtEstadoMostrarDirectorios.text = "Cliente desconectado: no se puede ajustar la vista"
            return
        }
        if (vistaClienteEnCurso) return
        vistaClienteEnCurso = true
        swMostrarDirectoriosCliente.isEnabled = false
        progresoVistaCliente.visibility = View.VISIBLE
        ejecutor.execute {
            val conf = try {
                ClienteSigilo.obtenerConfiguracionUiCliente(applicationContext, cliente)
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                vistaClienteEnCurso = false
                progresoVistaCliente.visibility = View.GONE
                if (conf == null) {
                    swMostrarDirectoriosCliente.isEnabled = false
                    txtEstadoMostrarDirectorios.text = "No se pudo leer la vista del Cliente"
                } else {
                    aplicarVistaCliente(conf.mostrarDirectorios, habilitado = true)
                }
            }
        }
    }

    private fun aplicarVistaCliente(mostrar: Boolean, habilitado: Boolean) {
        actualizandoSwitchVistaCliente = true
        swMostrarDirectoriosCliente.isChecked = mostrar
        actualizandoSwitchVistaCliente = false
        swMostrarDirectoriosCliente.isEnabled = habilitado
        txtEstadoMostrarDirectorios.text = if (mostrar) {
            "Directorios visibles en el Cliente"
        } else {
            "Directorios ocultos en el Cliente"
        }
    }

    private fun guardarVistaCliente(mostrar: Boolean) {
        vistaClienteEnCurso = true
        swMostrarDirectoriosCliente.isEnabled = false
        progresoVistaCliente.visibility = View.VISIBLE
        txtEstadoMostrarDirectorios.text = "Guardando en el Cliente…"
        ejecutor.execute {
            val conf = try {
                ClienteSigilo.guardarConfiguracionUiCliente(applicationContext, cliente, mostrar)
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                vistaClienteEnCurso = false
                progresoVistaCliente.visibility = View.GONE
                val conectado = ServidorSigilo.tieneTunelActivo(cliente.idDispositivo)
                if (conf == null) {
                    aplicarVistaCliente(!mostrar, habilitado = conectado)
                    txtEstadoMostrarDirectorios.text =
                        "Sin cambios: no se pudo contactar con el Cliente"
                    Toast.makeText(
                        this,
                        "No se pudo cambiar la vista del Cliente. Comprueba que esté en línea.",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    aplicarVistaCliente(conf.mostrarDirectorios, habilitado = conectado)
                    Toast.makeText(
                        this,
                        if (conf.mostrarDirectorios) {
                            "El Cliente verá sus directorios locales"
                        } else {
                            "Directorios locales ocultos en el Cliente"
                        },
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun recargarClienteYEstado() {
        db.obtenerDispositivoPorIdRemoto(cliente.idDispositivo)?.let {
            cliente = it
        }
        val conectado = ServidorSigilo.tieneTunelActivo(cliente.idDispositivo)
        txtNombre.text = cliente.nombre
        txtSubtitulo.text = "ID: ${cliente.idDispositivo.take(8)} · Túnel cifrado"

        indicadorEstado.setBackgroundResource(
            if (conectado) R.drawable.esfera_conectado else R.drawable.esfera_desconectado
        )
        txtEstado.text = if (conectado) "En línea · Túnel activo" else "Desconectado"
        txtEstado.setTextColor(getColor(if (conectado) R.color.verde_ok else R.color.rojo_alerta))

        val fechaTexto = formatearFecha(cliente.ultimaConexion)
        txtUltimaConexion.text = "Última vez visto: $fechaTexto"
        val ipTs = obtenerIpTailscaleCliente()
        txtIp.text = when {
            ipTs.isNotBlank() && cliente.ultimaIp.isNotBlank() && cliente.ultimaIp != ipTs ->
                "Tailscale: $ipTs · Última IP: ${cliente.ultimaIp}"
            ipTs.isNotBlank() ->
                "Tailscale: $ipTs"
            cliente.ultimaIp.isNotBlank() ->
                "Última IP: ${cliente.ultimaIp}"
            else ->
                "Última IP: esperando primera conexión"
        }

        val prefs = PreferenciasSeguras(this)
        val tieneAdminTs = ApiTailscaleServidor.tieneCredencialesAdmin(prefs)
        txtInfoTailscaleHost.text = when {
            ipTs.isNotBlank() && tieneAdminTs ->
                "Nodo Tailscale $ipTs vinculado. Al eliminar este host se revocará el túnel y podrás borrar también el dispositivo de Tailscale."
            ipTs.isNotBlank() ->
                "Nodo Tailscale $ipTs vinculado. Al eliminar este host se revocará el túnel y se cerrará su sesión Tailscale (configura un OAuth Client en el Servidor para borrarlo también de Tailscale Admin)."
            else ->
                "Elimina la confianza y cierra el túnel con este Cliente. No se borran los archivos ya sincronizados."
        }

        // Vista del Cliente: se refresca al recuperar el túnel, no en cada refresco de estado.
        if (!conectado) {
            clienteEstabaDesconectado = true
            if (!vistaClienteEnCurso) {
                actualizandoSwitchVistaCliente = true
                swMostrarDirectoriosCliente.isChecked = false
                actualizandoSwitchVistaCliente = false
                swMostrarDirectoriosCliente.isEnabled = false
                txtEstadoMostrarDirectorios.text =
                    "Cliente desconectado: no se puede ajustar la vista"
            }
        } else if (clienteEstabaDesconectado) {
            clienteEstabaDesconectado = false
            if (!vistaClienteEnCurso) cargarVistaCliente()
        }
    }

    private fun obtenerIpTailscaleCliente(): String {
        if (cliente.ipTailscale.isNotBlank() && ProtocoloWan.esIpTailscale(cliente.ipTailscale)) {
            return cliente.ipTailscale.trim()
        }
        if (cliente.ultimaIp.isNotBlank() && ProtocoloWan.esIpTailscale(cliente.ultimaIp)) {
            return cliente.ultimaIp.trim()
        }
        return ""
    }

    private fun confirmarEliminarConexionHost() {
        val d = resources.displayMetrics.density
        val pad = (18 * d).toInt()
        val ipTs = obtenerIpTailscaleCliente()
        val prefs = PreferenciasSeguras(this)
        val tieneAdminTs = ApiTailscaleServidor.tieneCredencialesAdmin(prefs)

        val cont = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * d).toInt(), pad, (4 * d).toInt())
        }
        val msg = TextView(this).apply {
            text = "Se revocará la confianza con «${cliente.nombre}» y se cerrará el túnel cifrado. Los archivos ya sincronizados no se eliminarán."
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
            .setPositiveButton("Eliminar conexión") { _, _ ->
                val cerrarTs = chkCerrarTsCliente?.isChecked == true
                val borrarTailnet = chkEliminarDeTailnet?.isChecked == true
                progreso.visibility = View.VISIBLE
                btnEliminarHost.isEnabled = false
                ejecutor.execute {
                    ServidorSigilo.revocarCliente(cliente.idDispositivo, cerrarTailscale = cerrarTs)
                    db.revocarDispositivo(cliente.id)
                    db.registrarEvento(
                        "RED",
                        "Host «${cliente.nombre}» eliminado desde el panel de host."
                    )

                    var detalleTs = ""
                    if (borrarTailnet && ipTs.isNotBlank() && tieneAdminTs) {
                        val resApi = try {
                            ApiTailscaleServidor.eliminarDispositivoDeTailnet(prefs, ipTs, cliente.nombre)
                        } catch (e: Exception) {
                            ResultadoApiTailscale(false, e.message ?: "Error eliminando nodo de Tailscale.")
                        }
                        detalleTs = "\n${resApi.mensaje}"
                        db.registrarEvento(
                            if (resApi.exito) "TAILSCALE" else "AVISO",
                            resApi.mensaje
                        )
                    }

                    WidgetServidorHosts.actualizarTodos(applicationContext)
                    MotorSincronizacion.notificarCambiosUi(applicationContext)

                    runOnUiThread {
                        progreso.visibility = View.GONE
                        Toast.makeText(
                            this,
                            "Conexión con «${cliente.nombre}» eliminada.$detalleTs",
                            Toast.LENGTH_LONG
                        ).show()
                        finish()
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun cargarCarpetasAutorizadas() {
        if (!ServidorSigilo.tieneTunelActivo(cliente.idDispositivo)) {
            carpetasAutorizadas = emptyList()
            contenedorCarpetas.removeAllViews()
            txtTituloCarpetas.text = "Carpetas en sincronización"
            txtResumenGobernanza.visibility = View.GONE
            txtEstadoCarpetas.visibility = View.VISIBLE
            txtEstadoCarpetas.text = "El Cliente está desconectado. Cuando se conecte podrás consultar y gobernar sus carpetas sincronizadas."
            return
        }
        progreso.visibility = View.VISIBLE
        txtEstadoCarpetas.visibility = View.VISIBLE
        txtEstadoCarpetas.text = "Consultando carpetas del Cliente…"
        ejecutor.execute {
            val resultado = try {
                Result.success(ClienteSigilo.listarCarpetasSyncDeCliente(applicationContext, cliente))
            } catch (e: Exception) {
                Result.failure(e)
            }
            runOnUiThread {
                progreso.visibility = View.GONE
                resultado.onSuccess { lista ->
                    carpetasAutorizadas = lista
                    renderizarCarpetasAutorizadas(lista)
                }.onFailure { err ->
                    carpetasAutorizadas = emptyList()
                    contenedorCarpetas.removeAllViews()
                    txtTituloCarpetas.text = "Carpetas en sincronización"
                    txtResumenGobernanza.visibility = View.GONE
                    txtEstadoCarpetas.visibility = View.VISIBLE
                    txtEstadoCarpetas.text = err.message ?: "No se pudieron consultar las carpetas del Cliente."
                }
            }
        }
    }

    private fun renderizarCarpetasAutorizadas(lista: List<CarpetaRemotaCliente>) {
        contenedorCarpetas.removeAllViews()
        if (lista.isEmpty()) {
            txtTituloCarpetas.text = "Carpetas en sincronización (0)"
            txtResumenGobernanza.visibility = View.GONE
            txtEstadoCarpetas.visibility = View.VISIBLE
            txtEstadoCarpetas.text =
                "Todavía no hay directorios seleccionados para sincronizar.\nPulsa «+ Añadir» o «Explorar» para ver todo el almacenamiento del Cliente y elegir qué carpetas sincronizar."
            return
        }

        val ordenadas = lista.sortedByDescending { it.activa }
        val activas = ordenadas.count { it.activa }
        val pausadas = ordenadas.size - activas
        val padresSolapados = calcularSolapamientos(ordenadas)

        txtTituloCarpetas.text = "Carpetas en sincronización (${ordenadas.size})"
        txtResumenGobernanza.visibility = View.VISIBLE
        txtResumenGobernanza.text = buildString {
            append("$activas activa(s)")
            if (pausadas > 0) append(" · $pausadas pausada(s)")
            if (padresSolapados.isNotEmpty()) append(" · ${padresSolapados.size} solapada(s)")
        }
        txtEstadoCarpetas.visibility = View.GONE

        val d = resources.displayMetrics.density
        val pad = (12 * d).toInt()
        val margen = (10 * d).toInt()

        for (carpeta in ordenadas) {
            val rutaReal = carpeta.rutaLocal.ifBlank { carpeta.carpetaRemota }
            val tarjeta = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.fondo_input)
                setPadding(pad, pad, pad, pad)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = margen }
            }

            // Cabecera de carpeta: ruta + switch Activa/Pausada
            val filaCabecera = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titulo = TextView(this).apply {
                text = "/$rutaReal"
                setTextColor(getColor(R.color.tinta))
                alpha = if (carpeta.activa) 1f else 0.65f
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (8 * d).toInt()
                }
            }
            val swActiva = Switch(this).apply {
                isChecked = carpeta.activa
                contentDescription = if (carpeta.activa) "Sincronización activa" else "Sincronización pausada"
                setOnCheckedChangeListener { boton, checked ->
                    boton.isEnabled = false
                    alternarEstadoActivoCarpeta(carpeta, checked) { ok ->
                        boton.isEnabled = true
                        if (!ok) {
                            boton.setOnCheckedChangeListener(null)
                            boton.isChecked = !checked
                            cargarCarpetasAutorizadas()
                        }
                    }
                }
            }
            filaCabecera.addView(titulo)
            filaCabecera.addView(swActiva)

            // Insignia de estado + resumen de reglas de gobernanza
            val filaEstado = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (4 * d).toInt(), 0, 0)
            }
            val pillEstado = TextView(this).apply {
                text = if (carpeta.activa) "Activa" else "Pausada"
                textSize = 11f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setPadding((8 * d).toInt(), (2 * d).toInt(), (8 * d).toInt(), (2 * d).toInt())
                if (carpeta.activa) {
                    setBackgroundResource(R.drawable.fondo_pill_estado_verde)
                    setTextColor(getColor(R.color.verde_servidor))
                } else {
                    setBackgroundResource(R.drawable.fondo_chip_melocoton)
                    setTextColor(getColor(R.color.melocoton_acento))
                }
            }
            val subTexto = if (carpeta.incluirSubcarpetas) "Con subcarpetas" else "Solo raíz"
            val txtReglas = TextView(this).apply {
                text = "${carpeta.direccionSync.etiqueta} · $subTexto"
                setTextColor(getColor(R.color.tinta_suave))
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = (8 * d).toInt()
                }
            }
            filaEstado.addView(pillEstado)
            filaEstado.addView(txtReglas)

            val meta = TextView(this).apply {
                val destinoTexto = if (carpeta.carpetaRemota.isNotBlank()) {
                    " · Destino: ${carpeta.carpetaRemota}"
                } else {
                    ""
                }
                text = "${carpeta.estadoUltimo}$destinoTexto"
                setTextColor(getColor(R.color.tinta_suave))
                textSize = 11.5f
                setPadding(0, (4 * d).toInt(), 0, 0)
            }

            tarjeta.addView(filaCabecera)
            tarjeta.addView(filaEstado)
            tarjeta.addView(meta)

            // Aviso inteligente si ya está cubierta por una carpeta padre activa con subcarpetas
            val rutaPadreSolapada = padresSolapados[carpeta.id]
            if (rutaPadreSolapada != null) {
                val avisoSolape = TextView(this).apply {
                    text = "⚠ Ya cubierta por /$rutaPadreSolapada (con subcarpetas). Puedes quitar esta sync para evitar duplicados."
                    setTextColor(getColor(R.color.melocoton_acento))
                    setBackgroundResource(R.drawable.fondo_chip_melocoton)
                    textSize = 11f
                    setPadding((8 * d).toInt(), (5 * d).toInt(), (8 * d).toInt(), (5 * d).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = (6 * d).toInt() }
                }
                tarjeta.addView(avisoSolape)
            }

            // Fila 1: Explorar y Subir archivo
            val filaArchivos = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, (10 * d).toInt(), 0, 0)
            }
            val btnAbrir = Button(this).apply {
                text = "Explorar"
                isAllCaps = false
                textSize = 12f
                setTextColor(getColor(R.color.verde_servidor))
                setBackgroundResource(R.drawable.fondo_boton_secundario_verde)
                layoutParams = LinearLayout.LayoutParams(0, (34 * d).toInt(), 1f)
                setOnClickListener { abrirExplorador(rutaReal) }
            }
            val btnSubirAqui = Button(this).apply {
                text = "Subir archivo"
                isAllCaps = false
                textSize = 12f
                setTextColor(getColor(R.color.blanco))
                setBackgroundResource(R.drawable.fondo_boton_verde)
                layoutParams = LinearLayout.LayoutParams(0, (34 * d).toInt(), 1f).apply {
                    marginStart = (8 * d).toInt()
                }
                setOnClickListener {
                    carpetaDestinoSubida = rutaReal
                    lanzarSelectorArchivoLocal()
                }
            }
            filaArchivos.addView(btnAbrir)
            filaArchivos.addView(btnSubirAqui)

            // Fila 2: Configurar gobernanza y Quitar sincronización
            val filaGobernanza = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, (7 * d).toInt(), 0, 0)
            }
            val btnConfigurar = Button(this).apply {
                text = "Configurar"
                isAllCaps = false
                textSize = 12f
                setTextColor(getColor(R.color.verde_servidor))
                setBackgroundResource(R.drawable.fondo_boton_secundario_verde)
                layoutParams = LinearLayout.LayoutParams(0, (34 * d).toInt(), 1f)
                setOnClickListener { mostrarDialogoGobernanzaCarpeta(carpeta) }
            }
            val btnQuitarSync = Button(this).apply {
                text = "Quitar sync"
                isAllCaps = false
                textSize = 12f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(getColor(R.color.rojo_alerta))
                setBackgroundResource(R.drawable.fondo_boton_peligro)
                layoutParams = LinearLayout.LayoutParams(0, (34 * d).toInt(), 1f).apply {
                    marginStart = (8 * d).toInt()
                }
                setOnClickListener { confirmarQuitarSincronizacion(carpeta) }
            }
            filaGobernanza.addView(btnConfigurar)
            filaGobernanza.addView(btnQuitarSync)

            tarjeta.addView(filaArchivos)
            tarjeta.addView(filaGobernanza)
            contenedorCarpetas.addView(tarjeta)
        }
    }

    /**
     * Detecta carpetas activas cuya ruta ya queda incluida dentro de otra carpeta padre
     * activa con «incluir subcarpetas» habilitado.
     */
    private fun calcularSolapamientos(lista: List<CarpetaRemotaCliente>): Map<Long, String> {
        val activasConRuta = lista.filter { it.activa }.mapNotNull { c ->
            val ruta = c.rutaLocal.trim('/').trim()
            if (ruta.isEmpty()) null else c to ruta
        }
        val resultado = HashMap<Long, String>()
        for ((hija, rutaHija) in activasConRuta) {
            val rutaHijaLow = rutaHija.lowercase()
            val padre = activasConRuta.firstOrNull { (cand, rutaPadre) ->
                cand.id != hija.id &&
                    cand.incluirSubcarpetas &&
                    rutaHijaLow.startsWith("${rutaPadre.lowercase()}/")
            }
            if (padre != null) {
                resultado[hija.id] = padre.second
            }
        }
        return resultado
    }

    private fun alternarEstadoActivoCarpeta(
        carpeta: CarpetaRemotaCliente,
        nuevoEstado: Boolean,
        alTerminar: (Boolean) -> Unit
    ) {
        val rutaReal = carpeta.rutaLocal.ifBlank { carpeta.nombreMostrar }
        progreso.visibility = View.VISIBLE
        ejecutor.execute {
            val (ok, msg) = try {
                ClienteSigilo.actualizarOpcionesCarpetaSyncEnCliente(
                    context = applicationContext,
                    cliente = cliente,
                    carpetaId = carpeta.id,
                    rutaRelativa = rutaReal,
                    activa = nuevoEstado
                )
                val etiqueta = if (nuevoEstado) "reanudada" else "pausada"
                true to "Sincronización $etiqueta para /$rutaReal."
            } catch (e: Exception) {
                false to (e.message ?: "No se pudo cambiar el estado de la carpeta.")
            }
            runOnUiThread {
                progreso.visibility = View.GONE
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                alTerminar(ok)
                if (ok) cargarCarpetasAutorizadas()
            }
        }
    }

    private fun mostrarDialogoGobernanzaCarpeta(carpeta: CarpetaRemotaCliente) {
        val d = resources.displayMetrics.density
        val pad = (18 * d).toInt()
        val rutaReal = carpeta.rutaLocal.ifBlank { carpeta.nombreMostrar }

        val contenedor = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * d).toInt(), pad, (4 * d).toInt())
        }

        val lblDir = TextView(this).apply {
            text = "Dirección de sincronización"
            setTextColor(getColor(R.color.tinta))
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        contenedor.addView(lblDir)

        val modos = DireccionSync.entries
        val radioGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            setPadding(0, (4 * d).toInt(), 0, (8 * d).toInt())
        }
        val idsRadio = IntArray(modos.size)
        for ((idx, modo) in modos.withIndex()) {
            val rb = RadioButton(this).apply {
                id = View.generateViewId()
                text = modo.etiqueta
                textSize = 13f
                setTextColor(getColor(R.color.tinta))
            }
            idsRadio[idx] = rb.id
            radioGroup.addView(rb)
            if (modo == carpeta.direccionSync) {
                radioGroup.check(rb.id)
            }
        }
        contenedor.addView(radioGroup)

        val chkActiva = CheckBox(this).apply {
            text = "Sincronización activa (desmarcar para pausar)"
            isChecked = carpeta.activa
            textSize = 13f
            setTextColor(getColor(R.color.tinta))
        }
        val chkSubcarpetas = CheckBox(this).apply {
            text = "Incluir subcarpetas"
            isChecked = carpeta.incluirSubcarpetas
            textSize = 13f
            setTextColor(getColor(R.color.tinta))
        }
        contenedor.addView(chkActiva)
        contenedor.addView(chkSubcarpetas)

        val lblDestino = TextView(this).apply {
            text = "Carpeta destino en el Servidor"
            setTextColor(getColor(R.color.tinta))
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, (10 * d).toInt(), 0, (4 * d).toInt())
        }
        val txtDestino = EditText(this).apply {
            setText(carpeta.carpetaRemota)
            isSingleLine = true
            hint = "Nombre en Sigilo Server/${cliente.nombre}/"
            textSize = 13f
        }
        contenedor.addView(lblDestino)
        contenedor.addView(txtDestino)

        val scroll = ScrollView(this).apply { addView(contenedor) }

        AlertDialog.Builder(this)
            .setTitle("Gobernanza · /$rutaReal")
            .setView(scroll)
            .setPositiveButton("Guardar") { _, _ ->
                val checkedId = radioGroup.checkedRadioButtonId
                val idxModo = idsRadio.indexOf(checkedId).coerceAtLeast(0)
                val nuevaDir = modos[idxModo]
                val nuevaActiva = chkActiva.isChecked
                val nuevaSub = chkSubcarpetas.isChecked
                val nuevoDestino = txtDestino.text.toString().trim()

                progreso.visibility = View.VISIBLE
                ejecutor.execute {
                    val msg = try {
                        ClienteSigilo.actualizarOpcionesCarpetaSyncEnCliente(
                            context = applicationContext,
                            cliente = cliente,
                            carpetaId = carpeta.id,
                            rutaRelativa = rutaReal,
                            activa = nuevaActiva,
                            incluirSubcarpetas = nuevaSub,
                            nuevaDireccion = nuevaDir,
                            carpetaRemota = nuevoDestino.ifBlank { null }
                        )
                        "Gobernanza guardada para /$rutaReal."
                    } catch (e: Exception) {
                        e.message ?: "No se pudieron guardar las opciones."
                    }
                    runOnUiThread {
                        progreso.visibility = View.GONE
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                        cargarCarpetasAutorizadas()
                    }
                }
            }
            .setNeutralButton("Quitar sync") { _, _ ->
                confirmarQuitarSincronizacion(carpeta)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun confirmarQuitarSincronizacion(carpeta: CarpetaRemotaCliente) {
        val rutaReal = carpeta.rutaLocal.ifBlank { carpeta.nombreMostrar }
        AlertDialog.Builder(this)
            .setTitle("Quitar sincronización")
            .setMessage(
                "¿Dejar de sincronizar «/$rutaReal» en ${cliente.nombre}?\n\n" +
                    "No se eliminará ningún archivo del Cliente ni las copias ya recibidas en el Servidor."
            )
            .setPositiveButton("Quitar sincronización") { _, _ ->
                progreso.visibility = View.VISIBLE
                ejecutor.execute {
                    val msg = try {
                        ClienteSigilo.eliminarCarpetaSyncEnCliente(
                            context = applicationContext,
                            cliente = cliente,
                            carpetaId = carpeta.id,
                            rutaRelativa = rutaReal
                        )
                        "Sincronización quitada para /$rutaReal."
                    } catch (e: Exception) {
                        e.message ?: "No se pudo quitar la sincronización."
                    }
                    runOnUiThread {
                        progreso.visibility = View.GONE
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                        cargarCarpetasAutorizadas()
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun iniciarFlujoSubidaArchivo() {
        if (!ServidorSigilo.tieneTunelActivo(cliente.idDispositivo)) {
            Toast.makeText(this, "El Cliente está desconectado. Espera a que esté en línea para subir archivos.", Toast.LENGTH_LONG).show()
            return
        }
        if (carpetasAutorizadas.isNotEmpty()) {
            elegirCarpetaDestinoYSubir(carpetasAutorizadas)
            return
        }
        progreso.visibility = View.VISIBLE
        ejecutor.execute {
            val resultado = try {
                Result.success(ClienteSigilo.listarCarpetasSyncDeCliente(applicationContext, cliente))
            } catch (e: Exception) {
                Result.failure(e)
            }
            runOnUiThread {
                progreso.visibility = View.GONE
                resultado.onSuccess { lista ->
                    carpetasAutorizadas = lista
                    renderizarCarpetasAutorizadas(lista)
                    elegirCarpetaDestinoYSubir(lista)
                }.onFailure { err ->
                    Toast.makeText(this, err.message ?: "No se pudieron obtener las carpetas del Cliente.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun elegirCarpetaDestinoYSubir(lista: List<CarpetaRemotaCliente>) {
        if (lista.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Elegir destino en ${cliente.nombre}")
                .setMessage("No hay carpetas seleccionadas todavía. Puedes subir el archivo directamente a /Download o abrir el explorador para elegir cualquier directorio.")
                .setPositiveButton("Subir a /Download") { _, _ ->
                    carpetaDestinoSubida = "Download"
                    lanzarSelectorArchivoLocal()
                }
                .setNeutralButton("Abrir explorador") { _, _ ->
                    abrirExplorador("")
                }
                .setNegativeButton("Cancelar", null)
                .show()
            return
        }
        if (lista.size == 1) {
            carpetaDestinoSubida = lista[0].rutaLocal.ifBlank { lista[0].carpetaRemota }
            lanzarSelectorArchivoLocal()
            return
        }
        val etiquetas = lista.map { "/${it.rutaLocal.ifBlank { it.nombreMostrar }}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("¿En qué carpeta subir?")
            .setItems(etiquetas) { _, which ->
                carpetaDestinoSubida = lista[which].rutaLocal.ifBlank { lista[which].carpetaRemota }
                lanzarSelectorArchivoLocal()
            }
            .setNeutralButton("Otra (explorador)") { _, _ ->
                abrirExplorador("")
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun lanzarSelectorArchivoLocal() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_ELEGIR_ARCHIVO_SUBIDA)
    }

    private fun subirArchivoSeleccionado(carpetaRemota: String, uriLocal: Uri) {
        progreso.visibility = View.VISIBLE
        progreso.isIndeterminate = true
        txtEstadoSubida.visibility = View.VISIBLE
        txtEstadoSubida.text = "Subiendo archivo hacia /$carpetaRemota…"
        btnSubirArchivo.isEnabled = false

        ejecutor.execute {
            val resultado = try {
                val (nombre, bytes) = ClienteSigilo.subirArchivoDesdeUriACliente(
                    context = applicationContext,
                    cliente = cliente,
                    carpetaRemota = carpetaRemota,
                    subrutaRelativa = "",
                    uriLocal = uriLocal
                ) { enviados, total ->
                    if (total > 0L) {
                        val pct = ((enviados.coerceIn(0L, total) * 100L) / total).toInt()
                        runOnUiThread {
                            progreso.isIndeterminate = false
                            progreso.max = 100
                            progreso.progress = pct
                            txtEstadoSubida.text = "Subiendo hacia /$carpetaRemota… $pct%"
                        }
                    }
                }
                Result.success("Archivo «$nombre» enviado correctamente a /$carpetaRemota (${formatearTamano(bytes)}).")
            } catch (e: Exception) {
                Result.failure(e)
            }

            runOnUiThread {
                progreso.visibility = View.GONE
                progreso.isIndeterminate = true
                btnSubirArchivo.isEnabled = true
                resultado.onSuccess { msg ->
                    txtEstadoSubida.text = msg
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    recargarClienteYEstado()
                }.onFailure { err ->
                    val errMsg = err.message ?: "Error al subir el archivo."
                    txtEstadoSubida.text = errMsg
                    Toast.makeText(this, errMsg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun abrirExplorador(rutaInicial: String) {
        val i = Intent(this, ActividadExploradorRemoto::class.java).apply {
            putExtra(ActividadExploradorRemoto.EXTRA_ID_CLIENTE, cliente.idDispositivo)
            if (rutaInicial.isNotBlank()) {
                putExtra(ActividadExploradorRemoto.EXTRA_RUTA_INICIAL, rutaInicial)
            }
        }
        startActivity(i)
    }

    private fun formatearFecha(ts: Long): String {
        if (ts <= 0L) return "nunca"
        return SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.getDefault()).format(Date(ts))
    }

    private fun formatearTamano(bytes: Long): String {
        val mb = 1024.0 * 1024.0
        return when {
            bytes >= mb -> String.format("%.1f MB", bytes / mb)
            bytes >= 1024L -> "${bytes / 1024L} KB"
            else -> "$bytes B"
        }
    }

    companion object {
        const val EXTRA_ID_CLIENTE = "id_cliente"
        private const val REQ_ELEGIR_ARCHIVO_SUBIDA = 5201
    }
}
