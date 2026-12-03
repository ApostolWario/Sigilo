package com.ea.sigilo.red

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.ea.sigilo.R
import com.ea.sigilo.datos.BaseDatosSync
import com.ea.sigilo.datos.DispositivoConfianza
import com.ea.sigilo.datos.SesionBloqueo
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pantalla exclusiva del APK Servidor para mostrar en un mapa interactivo (OpenStreetMap)
 * la ubicación en tiempo real de un Cliente concreto o de todos los Clientes conectados
 * simultáneamente, con auto-refresco configurable, encuadre automático y selección por chip o pin.
 */
class ActividadMapaCliente : Activity() {

    private data class EstadoUbicacionMapa(
        val cliente: DispositivoConfianza,
        val colorHex: String,
        val ubicacion: UbicacionRemotaCliente? = null,
        val enLinea: Boolean = false,
        val error: String = "",
        val ultimaConsultaMs: Long = 0L
    )

    private lateinit var db: BaseDatosSync
    private var modoTodos: Boolean = false
    private var clientesObjetivo: List<DispositivoConfianza> = emptyList()
    private val estadosPorId = LinkedHashMap<String, EstadoUbicacionMapa>()
    private var idClienteSeleccionado: String = ""

    private lateinit var txtTitulo: TextView
    private lateinit var txtSubtitulo: TextView
    private lateinit var btnAlternarEnVivo: TextView
    private lateinit var progreso: ProgressBar
    private lateinit var webMapa: WebView
    private lateinit var txtEstadoMapa: TextView
    private lateinit var scrollChipsClientes: HorizontalScrollView
    private lateinit var contenedorChipsClientes: LinearLayout
    private lateinit var txtCoordenadas: TextView
    private lateinit var txtDetalleUbicacion: TextView
    private lateinit var btnActualizar: Button
    private lateinit var btnAbrirMaps: Button

    private val coordinador = Executors.newSingleThreadExecutor()
    private val poolConsultas = Executors.newFixedThreadPool(4)
    private val handler = Handler(Looper.getMainLooper())
    private val consultandoAhora = AtomicBoolean(false)

    private var mapaListo: Boolean = false
    private var encuadreInicialHecho: Boolean = false
    private var enVivoActivo: Boolean = true

    private val tareaEnVivo = Runnable {
        if (!isFinishing && !isDestroyed && enVivoActivo) {
            solicitarUbicacionesAsync(encuadrarAlTerminar = false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Tema_Servidor)
        super.onCreate(savedInstanceState)

        db = BaseDatosSync.obtener(this)
        val idExtra = intent?.getStringExtra(EXTRA_ID_CLIENTE).orEmpty().trim()
        modoTodos = intent?.getBooleanExtra(EXTRA_MODO_TODOS, false) == true || idExtra.isEmpty()

        if (modoTodos) {
            clientesObjetivo = db.listarClientesActivos()
            if (clientesObjetivo.isEmpty()) {
                Toast.makeText(this, "No hay Clientes vinculados todavía.", Toast.LENGTH_SHORT).show()
                finish()
                return
            }
        } else {
            val encontrado = db.obtenerDispositivoPorIdRemoto(idExtra)
            if (encontrado == null) {
                Toast.makeText(this, "Dispositivo Cliente no encontrado.", Toast.LENGTH_SHORT).show()
                finish()
                return
            }
            clientesObjetivo = listOf(encontrado)
            idClienteSeleccionado = encontrado.idDispositivo
        }

        inicializarEstadosClientes()
        setContentView(R.layout.actividad_mapa_cliente)
        enlazarVistas()
        configurarMapa()
        configurarEventos()
        actualizarBotonEnVivo()
        pintarChipsClientes()
        actualizarPanelInferiorSeleccionado()
    }

    override fun onResume() {
        super.onResume()
        if (modoTodos) {
            sincronizarListaClientesActivos()
        }
        solicitarUbicacionesAsync(encuadrarAlTerminar = !encuadreInicialHecho)
    }

    override fun onPause() {
        handler.removeCallbacks(tareaEnVivo)
        super.onPause()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        SesionBloqueo.registrarActividad()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        coordinador.shutdownNow()
        poolConsultas.shutdownNow()
        try {
            webMapa.removeJavascriptInterface("AndroidMapa")
            webMapa.destroy()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun inicializarEstadosClientes() {
        estadosPorId.clear()
        clientesObjetivo.forEachIndexed { idx, cli ->
            val color = PALETA_COLORES[idx % PALETA_COLORES.size]
            estadosPorId[cli.idDispositivo] = EstadoUbicacionMapa(
                cliente = cli,
                colorHex = color,
                enLinea = ServidorSigilo.tieneTunelActivo(cli.idDispositivo)
            )
        }
        if (idClienteSeleccionado.isBlank() && clientesObjetivo.isNotEmpty()) {
            idClienteSeleccionado = clientesObjetivo.first().idDispositivo
        }
    }

    private fun sincronizarListaClientesActivos() {
        val actuales = db.listarClientesActivos()
        if (actuales.isEmpty()) return
        clientesObjetivo = actuales
        val nuevos = LinkedHashMap<String, EstadoUbicacionMapa>()
        actuales.forEachIndexed { idx, cli ->
            val previo = estadosPorId[cli.idDispositivo]
            val color = previo?.colorHex ?: PALETA_COLORES[idx % PALETA_COLORES.size]
            nuevos[cli.idDispositivo] = (previo ?: EstadoUbicacionMapa(cli, color)).copy(
                cliente = cli,
                enLinea = ServidorSigilo.tieneTunelActivo(cli.idDispositivo)
            )
        }
        estadosPorId.clear()
        estadosPorId.putAll(nuevos)
        if (!estadosPorId.containsKey(idClienteSeleccionado)) {
            idClienteSeleccionado = actuales.first().idDispositivo
        }
    }

    private fun enlazarVistas() {
        txtTitulo = findViewById(R.id.txtTituloMapaCliente)
        txtSubtitulo = findViewById(R.id.txtSubtituloMapaCliente)
        btnAlternarEnVivo = findViewById(R.id.btnAlternarEnVivoMapa)
        progreso = findViewById(R.id.progresoMapaCliente)
        webMapa = findViewById(R.id.webMapaCliente)
        txtEstadoMapa = findViewById(R.id.txtEstadoMapaCliente)
        scrollChipsClientes = findViewById(R.id.scrollChipsClientesMapa)
        contenedorChipsClientes = findViewById(R.id.contenedorChipsClientesMapa)
        txtCoordenadas = findViewById(R.id.txtCoordenadasMapa)
        txtDetalleUbicacion = findViewById(R.id.txtDetalleUbicacionMapa)
        btnActualizar = findViewById(R.id.btnActualizarUbicacionMapa)
        btnAbrirMaps = findViewById(R.id.btnAbrirEnMapsExterno)

        if (modoTodos) {
            txtTitulo.text = "Mapa en vivo (${clientesObjetivo.size})"
            txtSubtitulo.text = "Todos los clientes · OpenStreetMap"
            scrollChipsClientes.visibility = View.VISIBLE
        } else {
            val unico = clientesObjetivo.first()
            txtTitulo.text = "Ubicación · ${unico.nombre}"
            txtSubtitulo.text = "Mapa interactivo · OpenStreetMap"
            scrollChipsClientes.visibility = View.GONE
        }

        val raiz = findViewById<View>(R.id.raizMapaCliente)
        val cabecera = findViewById<View>(R.id.cabeceraMapaCliente)
        val panelInf = findViewById<View>(R.id.panelInfoMapaCliente)
        val padTopBase = cabecera.paddingTop
        val padBottomBase = panelInf.paddingBottom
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
            panelInf.setPadding(panelInf.paddingLeft, panelInf.paddingTop, panelInf.paddingRight, padBottomBase + bottom)
            insets
        }
        raiz.requestApplyInsets()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configurarMapa() {
        webMapa.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            cacheMode = WebSettings.LOAD_DEFAULT
            builtInZoomControls = false
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            userAgentString = "Sigilo/0.6.2 (Android; https://github.com/ApostolWario/Sigilo)"
        }
        webMapa.addJavascriptInterface(PuenteJsMapa(), "AndroidMapa")
        webMapa.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                mapaListo = true
                val tieneAlguno = estadosPorId.values.any { it.ubicacion != null }
                if (tieneAlguno) {
                    pintarMarcadoresEnMapa(encuadrarTodos = !encuadreInicialHecho)
                    encuadreInicialHecho = true
                }
            }
        }
        webMapa.loadDataWithBaseURL("https://tile.openstreetmap.org/", HTML_MAPA_OSM, "text/html", "UTF-8", null)
    }

    private fun configurarEventos() {
        findViewById<Button>(R.id.btnVolverMapaCliente).setOnClickListener { finish() }

        btnAlternarEnVivo.setOnClickListener {
            enVivoActivo = !enVivoActivo
            actualizarBotonEnVivo()
            if (enVivoActivo) {
                solicitarUbicacionesAsync(encuadrarAlTerminar = false)
            } else {
                handler.removeCallbacks(tareaEnVivo)
            }
        }

        btnActualizar.setOnClickListener {
            solicitarUbicacionesAsync(encuadrarAlTerminar = false)
        }

        findViewById<Button>(R.id.btnZoomMasMapa).setOnClickListener {
            if (mapaListo) webMapa.evaluateJavascript("window.zoomMapa(1);", null)
        }

        findViewById<Button>(R.id.btnZoomMenosMapa).setOnClickListener {
            if (mapaListo) webMapa.evaluateJavascript("window.zoomMapa(-1);", null)
        }

        findViewById<Button>(R.id.btnCentrarMapa).setOnClickListener {
            if (mapaListo) webMapa.evaluateJavascript("window.centrarMapa();", null)
        }

        btnAbrirMaps.setOnClickListener {
            val estado = estadosPorId[idClienteSeleccionado] ?: return@setOnClickListener
            val u = estado.ubicacion ?: return@setOnClickListener
            val etiqueta = Uri.encode(estado.cliente.nombre)
            val uri = Uri.parse(
                String.format(Locale.US, "geo:%.6f,%.6f?q=%.6f,%.6f(%s)", u.latitud, u.longitud, u.latitud, u.longitud, etiqueta)
            )
            SesionBloqueo.iniciarFlujoExterno()
            try {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
            } catch (_: Exception) {
                val webUri = Uri.parse(
                    String.format(
                        Locale.US,
                        "https://www.openstreetmap.org/?mlat=%.6f&mlon=%.6f#map=16/%.6f/%.6f",
                        u.latitud,
                        u.longitud,
                        u.latitud,
                        u.longitud
                    )
                )
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, webUri))
                } catch (_: Exception) {
                    Toast.makeText(this, "No se encontró ninguna app de mapas instalada.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun actualizarBotonEnVivo() {
        if (enVivoActivo) {
            btnAlternarEnVivo.text = "● En vivo"
            btnAlternarEnVivo.setBackgroundResource(R.drawable.fondo_pill_estado_verde)
            btnAlternarEnVivo.setTextColor(getColor(R.color.verde_ok))
        } else {
            btnAlternarEnVivo.text = "⏸ Pausado"
            btnAlternarEnVivo.setBackgroundResource(R.drawable.fondo_tab_inactiva)
            btnAlternarEnVivo.setTextColor(getColor(R.color.tinta_suave))
        }
    }

    private fun programarSiguienteCicloEnVivo() {
        handler.removeCallbacks(tareaEnVivo)
        if (enVivoActivo && !isFinishing && !isDestroyed) {
            handler.postDelayed(tareaEnVivo, INTERVALO_EN_VIVO_MS)
        }
    }

    private fun solicitarUbicacionesAsync(encuadrarAlTerminar: Boolean) {
        if (!consultandoAhora.compareAndSet(false, true)) return
        handler.removeCallbacks(tareaEnVivo)

        progreso.visibility = View.VISIBLE
        btnActualizar.isEnabled = false
        btnActualizar.text = "Consultando…"
        val yaTieneLectura = estadosPorId.values.any { it.ubicacion != null }
        if (!yaTieneLectura) {
            txtEstadoMapa.visibility = View.VISIBLE
            txtEstadoMapa.text = if (modoTodos) {
                "Consultando ubicaciones de ${clientesObjetivo.size} cliente(s) por túnel cifrado…"
            } else {
                "Consultando ubicación de ${clientesObjetivo.first().nombre} por el túnel cifrado…"
            }
            txtEstadoMapa.setTextColor(getColor(R.color.tinta))
        }

        val instantanea = estadosPorId.values.toList()
        coordinador.execute {
            val resultados = ConcurrentHashMap<String, EstadoUbicacionMapa>()
            val latch = CountDownLatch(instantanea.size)
            val ahora = System.currentTimeMillis()

            for (prev in instantanea) {
                poolConsultas.execute {
                    try {
                        val cli = prev.cliente
                        val conectado = ServidorSigilo.tieneTunelActivo(cli.idDispositivo)
                        if (!conectado) {
                            resultados[cli.idDispositivo] = prev.copy(
                                enLinea = false,
                                error = "Cliente desconectado",
                                ultimaConsultaMs = ahora
                            )
                        } else {
                            try {
                                val loc = ClienteSigilo.obtenerUbicacionCliente(applicationContext, cli)
                                resultados[cli.idDispositivo] = prev.copy(
                                    ubicacion = loc,
                                    enLinea = true,
                                    error = "",
                                    ultimaConsultaMs = ahora
                                )
                            } catch (e: Exception) {
                                resultados[cli.idDispositivo] = prev.copy(
                                    enLinea = ServidorSigilo.tieneTunelActivo(cli.idDispositivo),
                                    error = e.message ?: "Sin lectura GPS",
                                    ultimaConsultaMs = ahora
                                )
                            }
                        }
                    } finally {
                        latch.countDown()
                    }
                }
            }

            try {
                latch.await()
            } catch (_: InterruptedException) {
            }

            runOnUiThread {
                consultandoAhora.set(false)
                if (isFinishing || isDestroyed) return@runOnUiThread

                progreso.visibility = View.GONE
                btnActualizar.isEnabled = true
                btnActualizar.text = "Actualizar ahora"

                for (prev in instantanea) {
                    resultados[prev.cliente.idDispositivo]?.let { actualizado ->
                        estadosPorId[prev.cliente.idDispositivo] = actualizado
                    }
                }

                // Si el cliente seleccionado no tiene ubicación pero otro sí, seleccionamos uno ubicado automáticamente.
                val selActual = estadosPorId[idClienteSeleccionado]
                if (selActual?.ubicacion == null) {
                    estadosPorId.values.firstOrNull { it.ubicacion != null }?.let {
                        idClienteSeleccionado = it.cliente.idDispositivo
                    }
                }

                val ubicados = estadosPorId.values.count { it.ubicacion != null }
                val enLinea = estadosPorId.values.count { it.enLinea }
                val hora = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

                if (modoTodos) {
                    txtTitulo.text = "Mapa en vivo ($ubicados/${estadosPorId.size})"
                    txtSubtitulo.text = "$enLinea en línea · Actualizado $hora"
                } else {
                    val unico = estadosPorId.values.firstOrNull()
                    txtSubtitulo.text = if (unico?.enLinea == true) {
                        "En línea · Actualizado $hora"
                    } else {
                        "Desconectado · $hora"
                    }
                }

                if (ubicados > 0) {
                    txtEstadoMapa.visibility = View.GONE
                    val debeEncuadrar = encuadrarAlTerminar || !encuadreInicialHecho
                    pintarMarcadoresEnMapa(encuadrarTodos = debeEncuadrar)
                    if (mapaListo) {
                        encuadreInicialHecho = true
                    }
                } else {
                    txtEstadoMapa.visibility = View.VISIBLE
                    val primerError = estadosPorId.values.firstOrNull { it.error.isNotBlank() }?.error
                        ?: "Ningún Cliente respondió con ubicación todavía."
                    txtEstadoMapa.text = if (modoTodos) {
                        "Sin ubicaciones activas ($enLinea/${estadosPorId.size} en línea).\n$primerError"
                    } else {
                        primerError
                    }
                    txtEstadoMapa.setTextColor(getColor(R.color.rojo_alerta))
                }

                pintarChipsClientes()
                actualizarPanelInferiorSeleccionado()
                programarSiguienteCicloEnVivo()
            }
        }
    }

    private fun pintarChipsClientes() {
        if (!modoTodos) return
        contenedorChipsClientes.removeAllViews()
        val density = resources.displayMetrics.density

        val ubicadosTotal = estadosPorId.values.count { it.ubicacion != null }
        val chipTodos = TextView(this).apply {
            text = "Todos ($ubicadosTotal)"
            setTextColor(getColor(R.color.verde_servidor))
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setBackgroundResource(R.drawable.fondo_pill_estado_verde)
            setPadding((10 * density).toInt(), (6 * density).toInt(), (10 * density).toInt(), (6 * density).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = (6 * density).toInt()
            }
            setOnClickListener {
                if (mapaListo) webMapa.evaluateJavascript("window.centrarMapa();", null)
            }
        }
        contenedorChipsClientes.addView(chipTodos)

        for (estado in estadosPorId.values) {
            val seleccionado = estado.cliente.idDispositivo == idClienteSeleccionado
            val colorPin = try {
                Color.parseColor(estado.colorHex)
            } catch (_: Exception) {
                getColor(R.color.verde_servidor)
            }

            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    setColor(if (seleccionado) Color.parseColor("#E6F6EF") else Color.parseColor("#F5F7F8"))
                    setStroke(
                        (if (seleccionado) 1.5f * density else 1f * density).toInt(),
                        if (seleccionado) colorPin else Color.parseColor("#DDE4E0")
                    )
                    cornerRadius = 16 * density
                }
                setPadding((10 * density).toInt(), (6 * density).toInt(), (10 * density).toInt(), (6 * density).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = (6 * density).toInt()
                }
                setOnClickListener {
                    seleccionarClienteEnMapa(estado.cliente.idDispositivo, enfocar = true)
                }
            }

            val punto = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (estado.ubicacion != null) colorPin else Color.parseColor("#9BA5A0"))
                }
                layoutParams = LinearLayout.LayoutParams((10 * density).toInt(), (10 * density).toInt()).apply {
                    marginEnd = (6 * density).toInt()
                }
            }

            val sufijo = when {
                estado.ubicacion != null && estado.enLinea -> "✓"
                estado.ubicacion != null -> "últ."
                !estado.enLinea -> "offline"
                estado.error.contains("desactivada", ignoreCase = true) ||
                    estado.error.contains("permiso", ignoreCase = true) -> "sin permiso"
                estado.error.isNotBlank() -> "sin GPS"
                else -> "…"
            }

            val txt = TextView(this).apply {
                text = "${estado.cliente.nombre} · $sufijo"
                setTextColor(
                    if (seleccionado) getColor(R.color.tinta) else getColor(R.color.tinta_suave)
                )
                textSize = 12f
                setTypeface(null, if (seleccionado) Typeface.BOLD else Typeface.NORMAL)
            }

            chip.addView(punto)
            chip.addView(txt)
            contenedorChipsClientes.addView(chip)
        }
    }

    private fun seleccionarClienteEnMapa(idCliente: String, enfocar: Boolean) {
        if (!estadosPorId.containsKey(idCliente)) return
        idClienteSeleccionado = idCliente
        pintarChipsClientes()
        actualizarPanelInferiorSeleccionado()
        pintarMarcadoresEnMapa(encuadrarTodos = false)
        val estado = estadosPorId[idCliente]
        if (enfocar && mapaListo && estado?.ubicacion != null) {
            webMapa.evaluateJavascript("window.enfocarCliente(${JSONObject.quote(idCliente)});", null)
        } else if (enfocar && estado?.ubicacion == null && estado != null) {
            Toast.makeText(
                this,
                "${estado.cliente.nombre}: ${estado.error.ifBlank { "sin ubicación disponible" }}",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun actualizarPanelInferiorSeleccionado() {
        val estado = estadosPorId[idClienteSeleccionado] ?: estadosPorId.values.firstOrNull()
        if (estado == null) {
            txtCoordenadas.text = "Sin clientes seleccionados"
            txtDetalleUbicacion.text = ""
            btnAbrirMaps.isEnabled = false
            btnAbrirMaps.alpha = 0.5f
            return
        }
        val u = estado.ubicacion
        if (u == null) {
            txtCoordenadas.text = "${estado.cliente.nombre} · Sin lectura"
            txtDetalleUbicacion.text = estado.error.ifBlank { "Esperando lectura de ubicación del Cliente…" }
            btnAbrirMaps.isEnabled = false
            btnAbrirMaps.alpha = 0.5f
            return
        }

        btnAbrirMaps.isEnabled = true
        btnAbrirMaps.alpha = 1f
        val coords = String.format(Locale.US, "%.6f, %.6f", u.latitud, u.longitud)
        val hora = SimpleDateFormat("dd/MM HH:mm:ss", Locale.getDefault()).format(Date(u.timestampUbicacion))
        val precisionTxt = if (u.precisionMetros > 0f) "±${u.precisionMetros.toInt()} m" else "sin dato"
        val estadoLinea = if (estado.enLinea) "En línea" else "Última lectura conocida"

        txtCoordenadas.text = if (modoTodos) "${estado.cliente.nombre} · $coords" else coords
        txtDetalleUbicacion.text = "$estadoLinea · Precisión: $precisionTxt · ${u.proveedor} · $hora"
    }

    private fun pintarMarcadoresEnMapa(encuadrarTodos: Boolean) {
        if (!mapaListo) return
        val arr = JSONArray()
        for (estado in estadosPorId.values) {
            val u = estado.ubicacion ?: continue
            arr.put(
                JSONObject().apply {
                    put("id", estado.cliente.idDispositivo)
                    put("name", estado.cliente.nombre)
                    put("lat", u.latitud)
                    put("lon", u.longitud)
                    put("acc", u.precisionMetros.coerceAtLeast(0f).toDouble())
                    put("color", estado.colorHex)
                    put("selected", estado.cliente.idDispositivo == idClienteSeleccionado)
                    put("online", estado.enLinea)
                }
            )
        }
        val js = "window.setMarcadores(${arr}, ${if (encuadrarTodos) "true" else "false"});"
        webMapa.evaluateJavascript(js, null)
    }

    private inner class PuenteJsMapa {
        @JavascriptInterface
        fun seleccionarCliente(idCliente: String?) {
            val limpio = idCliente?.trim().orEmpty()
            if (limpio.isEmpty()) return
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    seleccionarClienteEnMapa(limpio, enfocar = true)
                }
            }
        }
    }

    companion object {
        const val EXTRA_ID_CLIENTE = "id_cliente"
        const val EXTRA_MODO_TODOS = "modo_todos"

        private const val INTERVALO_EN_VIVO_MS = 10_000L

        private val PALETA_COLORES = listOf(
            "#128C5C",
            "#5F33E1",
            "#1D6FD8",
            "#E07A1F",
            "#C93B72",
            "#0B8A9C",
            "#7C4DFF",
            "#B84A27"
        )

        private const val HTML_MAPA_OSM = """<!DOCTYPE html>
<html lang="es">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no" />
<style>
  html, body, #map {
    margin: 0; padding: 0; width: 100%; height: 100%;
    overflow: hidden; background: #E9F4EF; touch-action: none;
    font-family: sans-serif;
  }
  #tiles { position: absolute; inset: 0; pointer-events: none; }
  .tile { position: absolute; width: 256px; height: 256px; image-rendering: auto; }
  #overlay { position: absolute; inset: 0; pointer-events: none; }
  #accuracy {
    position: absolute; border-radius: 50%;
    background: rgba(18, 140, 92, 0.14);
    border: 1.5px solid rgba(18, 140, 92, 0.55);
    transform: translate(-50%, -50%); display: none;
    pointer-events: none;
  }
  .pin-wrap {
    position: absolute; transform: translate(-50%, -50%);
    pointer-events: auto; cursor: pointer;
    z-index: 2;
  }
  .pin-wrap.selected { z-index: 5; }
  .pin-halo {
    position: absolute; left: 50%; top: 50%; width: 34px; height: 34px;
    margin-left: -17px; margin-top: -17px; border-radius: 50%;
    animation: pulso 1.8s infinite ease-out;
    pointer-events: none;
  }
  .pin-dot {
    position: relative; width: 18px; height: 18px; border-radius: 50%;
    border: 3px solid #FFFFFF;
    box-shadow: 0 2px 6px rgba(0,0,0,0.35);
    transition: transform 0.2s ease;
  }
  .pin-wrap.selected .pin-dot {
    transform: scale(1.22);
    box-shadow: 0 3px 10px rgba(0,0,0,0.45);
  }
  .pin-wrap.offline .pin-dot {
    opacity: 0.65;
  }
  .pin-label {
    position: absolute; left: 50%; bottom: 26px; transform: translateX(-50%);
    background: rgba(23, 21, 34, 0.86); color: #FFFFFF;
    padding: 3px 8px; border-radius: 8px; font-size: 11px; font-weight: 700;
    white-space: nowrap; box-shadow: 0 2px 5px rgba(0,0,0,0.25);
    pointer-events: auto;
  }
  .pin-wrap.selected .pin-label {
    background: #128C5C;
  }
  @keyframes pulso {
    0% { transform: scale(0.7); opacity: 0.85; }
    100% { transform: scale(1.95); opacity: 0; }
  }
  #attrib {
    position: absolute; left: 8px; bottom: 8px;
    background: rgba(255,255,255,0.85); color: #333;
    padding: 2px 7px; border-radius: 6px; font-size: 10px;
    pointer-events: none;
  }
</style>
</head>
<body>
<div id="map">
  <div id="tiles"></div>
  <div id="overlay">
    <div id="accuracy"></div>
    <div id="markersLayer"></div>
  </div>
  <div id="attrib">© OpenStreetMap contributors</div>
</div>
<script>
(function() {
  var mapEl = document.getElementById('map');
  var tilesEl = document.getElementById('tiles');
  var markersLayer = document.getElementById('markersLayer');
  var accEl = document.getElementById('accuracy');

  var zoom = 3;
  var centerLat = 20.0;
  var centerLon = 0.0;
  var markers = [];
  var pinDom = {};
  var tileCache = {};

  function lat2tileY(lat, z) {
    var rad = lat * Math.PI / 180;
    return (1 - Math.log(Math.tan(rad) + 1 / Math.cos(rad)) / Math.PI) / 2 * Math.pow(2, z);
  }
  function lon2tileX(lon, z) {
    return (lon + 180) / 360 * Math.pow(2, z);
  }
  function tileY2lat(y, z) {
    var n = Math.PI - 2 * Math.PI * y / Math.pow(2, z);
    return 180 / Math.PI * Math.atan(0.5 * (Math.exp(n) - Math.exp(-n)));
  }
  function tileX2lon(x, z) {
    return x / Math.pow(2, z) * 360 - 180;
  }

  function crearElementoPin(m) {
    var wrap = document.createElement('div');
    wrap.className = 'pin-wrap';
    var halo = document.createElement('div');
    halo.className = 'pin-halo';
    var dot = document.createElement('div');
    dot.className = 'pin-dot';
    var label = document.createElement('div');
    label.className = 'pin-label';
    wrap.appendChild(halo);
    wrap.appendChild(dot);
    wrap.appendChild(label);

    wrap.addEventListener('click', function(ev) {
      ev.stopPropagation();
      if (window.AndroidMapa && window.AndroidMapa.seleccionarCliente) {
        window.AndroidMapa.seleccionarCliente(m.id);
      }
    });

    markersLayer.appendChild(wrap);
    return { wrap: wrap, halo: halo, dot: dot, label: label };
  }

  function render() {
    var w = mapEl.clientWidth || 360;
    var h = mapEl.clientHeight || 480;
    var maxT = Math.pow(2, zoom);
    var cx = lon2tileX(centerLon, zoom) * 256;
    var cy = lat2tileY(centerLat, zoom) * 256;
    var leftPx = cx - w / 2;
    var topPx = cy - h / 2;

    var minTx = Math.floor(leftPx / 256) - 1;
    var maxTx = Math.floor((leftPx + w) / 256) + 1;
    var minTy = Math.max(0, Math.floor(topPx / 256) - 1);
    var maxTy = Math.min(maxT - 1, Math.floor((topPx + h) / 256) + 1);

    var visibles = {};
    for (var tx = minTx; tx <= maxTx; tx++) {
      var wrapTx = ((tx % maxT) + maxT) % maxT;
      for (var ty = minTy; ty <= maxTy; ty++) {
        var key = zoom + '/' + tx + '/' + ty;
        visibles[key] = true;
        var img = tileCache[key];
        if (!img) {
          img = document.createElement('img');
          img.className = 'tile';
          img.src = 'https://tile.openstreetmap.org/' + zoom + '/' + wrapTx + '/' + ty + '.png';
          tilesEl.appendChild(img);
          tileCache[key] = img;
        }
        img.style.left = Math.round(tx * 256 - leftPx) + 'px';
        img.style.top = Math.round(ty * 256 - topPx) + 'px';
      }
    }
    for (var k in tileCache) {
      if (!visibles[k]) {
        tilesEl.removeChild(tileCache[k]);
        delete tileCache[k];
      }
    }

    var activos = {};
    var seleccionado = null;
    for (var i = 0; i < markers.length; i++) {
      var m = markers[i];
      activos[m.id] = true;
      var dom = pinDom[m.id];
      if (!dom) {
        dom = crearElementoPin(m);
        pinDom[m.id] = dom;
      }
      var mx = lon2tileX(m.lon, zoom) * 256 - leftPx;
      var my = lat2tileY(m.lat, zoom) * 256 - topPx;
      dom.wrap.style.left = mx + 'px';
      dom.wrap.style.top = my + 'px';
      dom.wrap.className = 'pin-wrap' + (m.selected ? ' selected' : '') + (m.online ? '' : ' offline');
      dom.dot.style.background = m.color || '#128C5C';
      dom.halo.style.background = (m.color || '#128C5C') + '44';
      dom.halo.style.display = (m.online || m.selected) ? 'block' : 'none';
      dom.label.textContent = m.name || '';
      if (m.selected) {
        dom.label.style.background = m.color || '#128C5C';
        seleccionado = { m: m, mx: mx, my: my };
      } else {
        dom.label.style.background = 'rgba(23, 21, 34, 0.86)';
      }
    }
    for (var id in pinDom) {
      if (!activos[id]) {
        markersLayer.removeChild(pinDom[id].wrap);
        delete pinDom[id];
      }
    }

    if (seleccionado && seleccionado.m.acc > 0) {
      var mpp = 156543.03392 * Math.cos(seleccionado.m.lat * Math.PI / 180) / Math.pow(2, zoom);
      var diam = Math.max(24, Math.min(480, (seleccionado.m.acc / mpp) * 2));
      accEl.style.display = 'block';
      accEl.style.left = seleccionado.mx + 'px';
      accEl.style.top = seleccionado.my + 'px';
      accEl.style.width = diam + 'px';
      accEl.style.height = diam + 'px';
    } else {
      accEl.style.display = 'none';
    }
  }

  function ajustarEncuadreTodos() {
    if (!markers || markers.length === 0) return;
    if (markers.length === 1) {
      centerLat = markers[0].lat;
      centerLon = markers[0].lon;
      zoom = 16;
      render();
      return;
    }
    var minLat = 90, maxLat = -90, minLon = 180, maxLon = -180;
    for (var i = 0; i < markers.length; i++) {
      var m = markers[i];
      if (m.lat < minLat) minLat = m.lat;
      if (m.lat > maxLat) maxLat = m.lat;
      if (m.lon < minLon) minLon = m.lon;
      if (m.lon > maxLon) maxLon = m.lon;
    }
    centerLat = (minLat + maxLat) / 2;
    centerLon = (minLon + maxLon) / 2;

    var w = (mapEl.clientWidth || 360) * 0.72;
    var h = (mapEl.clientHeight || 480) * 0.68;
    var mejorZ = 16;
    for (var z = 17; z >= 3; z--) {
      var spanX = Math.abs(lon2tileX(maxLon, z) - lon2tileX(minLon, z)) * 256;
      var spanY = Math.abs(lat2tileY(minLat, z) - lat2tileY(maxLat, z)) * 256;
      if (spanX <= w && spanY <= h) {
        mejorZ = z;
        break;
      }
      mejorZ = z;
    }
    zoom = Math.max(3, Math.min(16, mejorZ));
    render();
  }

  var dragging = false;
  var lastX = 0, lastY = 0;
  var pinchDist = 0;

  mapEl.addEventListener('touchstart', function(e) {
    if (e.touches.length === 1) {
      dragging = true;
      lastX = e.touches[0].clientX;
      lastY = e.touches[0].clientY;
    } else if (e.touches.length === 2) {
      dragging = false;
      var dx = e.touches[0].clientX - e.touches[1].clientX;
      var dy = e.touches[0].clientY - e.touches[1].clientY;
      pinchDist = Math.hypot(dx, dy);
    }
  }, { passive: true });

  mapEl.addEventListener('touchmove', function(e) {
    if (dragging && e.touches.length === 1) {
      var nx = e.touches[0].clientX;
      var ny = e.touches[0].clientY;
      var dx = nx - lastX;
      var dy = ny - lastY;
      lastX = nx; lastY = ny;
      var cx = lon2tileX(centerLon, zoom) * 256 - dx;
      var cy = lat2tileY(centerLat, zoom) * 256 - dy;
      var maxPx = Math.pow(2, zoom) * 256;
      cy = Math.max(0, Math.min(maxPx, cy));
      centerLon = tileX2lon(cx / 256, zoom);
      if (centerLon > 180) centerLon -= 360;
      if (centerLon < -180) centerLon += 360;
      centerLat = Math.max(-85, Math.min(85, tileY2lat(cy / 256, zoom)));
      render();
    } else if (e.touches.length === 2 && pinchDist > 0) {
      var d = Math.hypot(
        e.touches[0].clientX - e.touches[1].clientX,
        e.touches[0].clientY - e.touches[1].clientY
      );
      if (d > pinchDist * 1.28) {
        pinchDist = d;
        window.zoomMapa(1);
      } else if (d < pinchDist * 0.78) {
        pinchDist = d;
        window.zoomMapa(-1);
      }
    }
  }, { passive: true });

  mapEl.addEventListener('touchend', function() {
    dragging = false;
    pinchDist = 0;
  }, { passive: true });

  window.addEventListener('resize', render);

  window.setMarcadores = function(lista, encuadrarTodos) {
    markers = lista || [];
    if (encuadrarTodos) {
      ajustarEncuadreTodos();
    } else {
      render();
    }
  };

  window.enfocarCliente = function(id) {
    for (var i = 0; i < markers.length; i++) {
      if (markers[i].id === id) {
        centerLat = markers[i].lat;
        centerLon = markers[i].lon;
        if (zoom < 15) zoom = 16;
        render();
        return;
      }
    }
  };

  window.zoomMapa = function(delta) {
    var nuevo = Math.max(3, Math.min(19, zoom + delta));
    if (nuevo !== zoom) {
      zoom = nuevo;
      render();
    }
  };

  window.centrarMapa = function() {
    ajustarEncuadreTodos();
  };

  render();
})();
</script>
</body>
</html>"""
    }
}
