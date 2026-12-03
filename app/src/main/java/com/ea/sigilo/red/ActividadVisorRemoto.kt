package com.ea.sigilo.red

import android.app.Activity
import android.app.AlertDialog
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.MediaController
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import com.ea.sigilo.R
import com.ea.sigilo.datos.BaseDatosSync
import com.ea.sigilo.datos.DispositivoConfianza
import com.ea.sigilo.datos.EntradaRemota
import com.ea.sigilo.datos.SesionBloqueo
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

data class ItemMediaRemoto(
    var rutaRelativa: String,
    var nombre: String,
    var mimeType: String
)

/**
 * Visor multimedia en streaming desde el Servidor hacia archivos alojados en un Cliente por Internet.
 */
class ActividadVisorRemoto : Activity() {

    private lateinit var cliente: DispositivoConfianza
    private lateinit var txtTitulo: TextView
    private lateinit var txtContador: TextView
    private lateinit var contenedorMedia: FrameLayout
    private lateinit var imgFoto: VistaImagenZoom
    private lateinit var videoView: VideoView
    private lateinit var scrollVisorTexto: ScrollView
    private lateinit var txtVisorTexto: TextView
    private lateinit var progreso: ProgressBar
    private lateinit var txtError: TextView
    private lateinit var btnAnterior: Button
    private lateinit var btnSiguiente: Button
    private lateinit var btnDescargar: Button
    private lateinit var btnRenombrar: Button
    private lateinit var btnEliminar: Button

    private val ejecutorCarga = Executors.newSingleThreadExecutor()
    private val ejecutorAcciones = Executors.newSingleThreadExecutor()
    private val generacionCarga = AtomicInteger(0)

    private var proxyStream: ProxyStreamLocal? = null
    private val listaMedia = mutableListOf<ItemMediaRemoto>()
    private var indiceActual: Int = 0
    private var sesionGaleriaId: Long = -1L

    private lateinit var detectorGestos: GestureDetector
    private var gestoEnContenedor: Boolean = false
    private val ubicacionContenedor = IntArray(2)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.actividad_visor_remoto)
        enlazarVistas()

        val idCliente = intent?.getStringExtra(EXTRA_ID_CLIENTE).orEmpty()
        val encontrado = BaseDatosSync.obtener(this).obtenerDispositivoPorIdRemoto(idCliente)
        if (encontrado == null) {
            mostrarError("No se encontró el dispositivo Cliente.")
            deshabilitarAcciones()
            return
        }
        cliente = encontrado

        sesionGaleriaId = intent?.getLongExtra(EXTRA_SESION_GALERIA, -1L) ?: -1L
        val listaSesion = if (sesionGaleriaId > 0L) sesionesGaleria[sesionGaleriaId] else null

        if (!listaSesion.isNullOrEmpty()) {
            listaMedia.addAll(listaSesion.map { it.copy() })
            val indiceGuardado = savedInstanceState?.getInt(STATE_INDICE, -1) ?: -1
            val indiceIntent = intent?.getIntExtra(EXTRA_INDICE_INICIAL, 0) ?: 0
            indiceActual = (if (indiceGuardado >= 0) indiceGuardado else indiceIntent)
                .coerceIn(0, listaMedia.lastIndex)
        } else {
            val rutaRelativa = intent?.getStringExtra(EXTRA_RUTA_RELATIVA).orEmpty()
            val nombre = intent?.getStringExtra(EXTRA_NOMBRE).orEmpty().ifEmpty { rutaRelativa.substringAfterLast('/') }
            val mime = intent?.getStringExtra(EXTRA_MIME).orEmpty()
            if (rutaRelativa.isEmpty()) {
                mostrarError("No se indicó ningún archivo para mostrar.")
                deshabilitarAcciones()
                return
            }
            listaMedia.add(ItemMediaRemoto(rutaRelativa, nombre, mime))
            indiceActual = 0
        }

        configurarGestosYEventos()
        mostrarItemActual()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_INDICE, indiceActual)
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        SesionBloqueo.registrarActividad()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val zoomActivo = ::imgFoto.isInitialized &&
            imgFoto.visibility == View.VISIBLE &&
            imgFoto.estaConZoom()
        if (::detectorGestos.isInitialized && listaMedia.size > 1 && !zoomActivo && ev.pointerCount == 1) {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                gestoEnContenedor = estaDentroDeContenedorMedia(ev)
            }
            if (gestoEnContenedor) {
                detectorGestos.onTouchEvent(ev)
            }
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                gestoEnContenedor = false
            }
        } else if (ev.pointerCount > 1 || zoomActivo) {
            gestoEnContenedor = false
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onDestroy() {
        generacionCarga.incrementAndGet()
        detenerReproduccionActual()
        if (isFinishing && sesionGaleriaId > 0L) {
            sesionesGaleria.remove(sesionGaleriaId)
        }
        ejecutorCarga.shutdownNow()
        ejecutorAcciones.shutdownNow()
        super.onDestroy()
    }

    private fun enlazarVistas() {
        txtTitulo = findViewById(R.id.txtTituloVisor)
        txtContador = findViewById(R.id.txtContadorVisor)
        contenedorMedia = findViewById(R.id.contenedorVisorMedia)
        imgFoto = findViewById(R.id.imgVisorFoto)
        videoView = findViewById(R.id.videoVisorStream)
        scrollVisorTexto = findViewById(R.id.scrollVisorTexto)
        txtVisorTexto = findViewById(R.id.txtVisorTexto)
        progreso = findViewById(R.id.progresoVisor)
        txtError = findViewById(R.id.txtErrorVisor)
        btnAnterior = findViewById(R.id.btnAnteriorVisor)
        btnSiguiente = findViewById(R.id.btnSiguienteVisor)
        btnDescargar = findViewById(R.id.btnDescargarVisor)
        btnRenombrar = findViewById(R.id.btnRenombrarVisor)
        btnEliminar = findViewById(R.id.btnEliminarVisor)

        findViewById<Button>(R.id.btnCerrarVisor).setOnClickListener { finish() }

        val raiz = findViewById<View>(R.id.raizVisor)
        val barraSup = findViewById<View>(R.id.barraSuperiorVisor)
        val barraInf = findViewById<View>(R.id.barraInferiorVisor)
        val padTopBase = barraSup.paddingTop
        val padBottomBase = barraInf.paddingBottom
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
            barraSup.setPadding(barraSup.paddingLeft, padTopBase + top, barraSup.paddingRight, barraSup.paddingBottom)
            barraInf.setPadding(barraInf.paddingLeft, barraInf.paddingTop, barraInf.paddingRight, padBottomBase + bottom)
            insets
        }
        raiz.requestApplyInsets()
    }

    private fun deshabilitarAcciones() {
        btnAnterior.visibility = View.GONE
        btnSiguiente.visibility = View.GONE
        btnDescargar.isEnabled = false
        btnRenombrar.isEnabled = false
        btnEliminar.isEnabled = false
    }

    private fun configurarGestosYEventos() {
        val umbralDistancia = (72 * resources.displayMetrics.density).coerceAtLeast(80f)
        val umbralVelocidad = 120f

        detectorGestos = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onFling(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    velocityX: Float,
                    velocityY: Float
                ): Boolean {
                    val inicio = e1 ?: return false
                    val dx = e2.x - inicio.x
                    val dy = e2.y - inicio.y
                    if (abs(dx) > abs(dy) && abs(dx) >= umbralDistancia && abs(velocityX) >= umbralVelocidad) {
                        if (dx < 0f) {
                            navegarSiguiente()
                        } else {
                            navegarAnterior()
                        }
                        return true
                    }
                    return false
                }
            }
        )

        btnAnterior.setOnClickListener { navegarAnterior() }
        btnSiguiente.setOnClickListener { navegarSiguiente() }
        btnDescargar.setOnClickListener { descargarActual() }
        btnRenombrar.setOnClickListener { mostrarDialogoRenombrarActual() }
        btnEliminar.setOnClickListener { confirmarEliminarActual() }
    }

    private fun estaDentroDeContenedorMedia(ev: MotionEvent): Boolean {
        contenedorMedia.getLocationOnScreen(ubicacionContenedor)
        val x = ev.rawX
        val y = ev.rawY
        val left = ubicacionContenedor[0].toFloat()
        val top = ubicacionContenedor[1].toFloat()
        val right = left + contenedorMedia.width
        val bottom = top + contenedorMedia.height
        return x in left..right && y in top..bottom
    }

    private fun navegarAnterior() {
        if (indiceActual > 0) {
            indiceActual--
            mostrarItemActual()
        } else if (listaMedia.size > 1) {
            Toast.makeText(this, "Primer elemento del directorio.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun navegarSiguiente() {
        if (indiceActual < listaMedia.lastIndex) {
            indiceActual++
            mostrarItemActual()
        } else if (listaMedia.size > 1) {
            Toast.makeText(this, "Último elemento del directorio.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun itemActual(): ItemMediaRemoto? = listaMedia.getOrNull(indiceActual)

    private fun actualizarBarraEstado() {
        val item = itemActual() ?: return
        txtTitulo.text = item.nombre
        val total = listaMedia.size
        txtContador.text = if (total > 1) {
            "${indiceActual + 1} / $total · Desliza ← / → para cambiar"
        } else {
            "1 / 1"
        }

        val mostrarNavegacion = total > 1
        btnAnterior.visibility = if (mostrarNavegacion) View.VISIBLE else View.GONE
        btnSiguiente.visibility = if (mostrarNavegacion) View.VISIBLE else View.GONE

        val hayAnterior = indiceActual > 0
        val haySiguiente = indiceActual < listaMedia.lastIndex
        btnAnterior.isEnabled = hayAnterior
        btnAnterior.alpha = if (hayAnterior) 1f else 0.35f
        btnSiguiente.isEnabled = haySiguiente
        btnSiguiente.alpha = if (haySiguiente) 1f else 0.35f
    }

    private fun detenerReproduccionActual() {
        try {
            videoView.setOnPreparedListener(null)
            videoView.setOnErrorListener(null)
            videoView.stopPlayback()
            videoView.setMediaController(null)
        } catch (_: Exception) {
        }
        proxyStream?.detener()
        proxyStream = null
    }

    private fun mostrarItemActual() {
        val item = itemActual() ?: run {
            finish()
            return
        }

        val gen = generacionCarga.incrementAndGet()
        detenerReproduccionActual()

        imgFoto.setImageDrawable(null)
        imgFoto.restablecerZoom()
        imgFoto.visibility = View.GONE
        videoView.visibility = View.GONE
        scrollVisorTexto.visibility = View.GONE
        txtVisorTexto.text = ""
        scrollVisorTexto.scrollTo(0, 0)
        txtError.visibility = View.GONE
        progreso.visibility = View.VISIBLE

        actualizarBarraEstado()

        when {
            item.mimeType.startsWith("video/") -> iniciarStreamingVideo(item, gen)
            EntradaRemota.esArchivoTexto(item.nombre, item.mimeType) -> cargarTextoRemoto(item, gen)
            else -> cargarFotoRemota(item, gen)
        }
    }

    private fun cargarTextoRemoto(item: ItemMediaRemoto, gen: Int) {
        ejecutorCarga.execute {
            if (gen != generacionCarga.get()) return@execute
            try {
                val info = ClienteSigilo.obtenerInfoArchivoRemoto(applicationContext, cliente, item.rutaRelativa)
                if (gen != generacionCarga.get()) return@execute

                val contenido = if (info.tamano <= 0L) {
                    "(Archivo vacío)"
                } else {
                    val bytesLeer = minOf(info.tamano, MAX_BYTES_TEXTO)
                    val baos = ByteArrayOutputStream(bytesLeer.toInt().coerceAtMost(262_144))
                    ClienteSigilo.descargarRangoAFlujo(
                        context = applicationContext,
                        cliente = cliente,
                        rutaRelativa = item.rutaRelativa,
                        offset = 0L,
                        longitud = bytesLeer,
                        destino = baos
                    )
                    if (gen != generacionCarga.get()) return@execute
                    val textoBase = baos.toByteArray().toString(Charsets.UTF_8)
                    if (info.tamano > MAX_BYTES_TEXTO) {
                        val totalMb = String.format("%.2f MB", info.tamano / (1024.0 * 1024.0))
                        "$textoBase\n\n--- Vista previa limitada a 2 MB (tamaño total: $totalMb). Usa «Descargar» para obtener el archivo completo. ---"
                    } else {
                        textoBase
                    }
                }

                runOnUiThread {
                    if (gen != generacionCarga.get() || isFinishing || isDestroyed) return@runOnUiThread
                    progreso.visibility = View.GONE
                    txtVisorTexto.text = contenido
                    scrollVisorTexto.visibility = View.VISIBLE
                    scrollVisorTexto.scrollTo(0, 0)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (gen != generacionCarga.get() || isFinishing || isDestroyed) return@runOnUiThread
                    mostrarError(e.message ?: "No se pudo leer el archivo de texto.")
                }
            }
        }
    }

    private fun cargarFotoRemota(item: ItemMediaRemoto, gen: Int) {
        ejecutorCarga.execute {
            if (gen != generacionCarga.get()) return@execute
            try {
                val info = ClienteSigilo.obtenerInfoArchivoRemoto(applicationContext, cliente, item.rutaRelativa)
                if (gen != generacionCarga.get()) return@execute

                val archivoCache = CacheStreamServidor.obtenerFotoCacheada(
                    context = applicationContext,
                    idCliente = cliente.idDispositivo,
                    rutaRelativa = item.rutaRelativa,
                    tamano = info.tamano,
                    ultimaModificacion = info.ultimaModificacion
                ) ?: CacheStreamServidor.guardarFotoCache(
                    context = applicationContext,
                    idCliente = cliente.idDispositivo,
                    rutaRelativa = item.rutaRelativa,
                    tamano = info.tamano,
                    ultimaModificacion = info.ultimaModificacion
                ) { destino ->
                    ClienteSigilo.descargarRangoAFlujo(
                        context = applicationContext,
                        cliente = cliente,
                        rutaRelativa = item.rutaRelativa,
                        offset = 0L,
                        longitud = info.tamano,
                        destino = destino
                    )
                }
                if (gen != generacionCarga.get()) return@execute

                val optsBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(archivoCache.absolutePath, optsBounds)
                var sample = 1
                val maxDim = maxOf(optsBounds.outWidth, optsBounds.outHeight)
                while (maxDim / sample > 2048) {
                    sample *= 2
                }
                val optsDecode = BitmapFactory.Options().apply { inSampleSize = sample }
                val bmp = BitmapFactory.decodeFile(archivoCache.absolutePath, optsDecode)
                    ?: throw IllegalStateException("No se pudo decodificar la imagen.")

                runOnUiThread {
                    if (gen != generacionCarga.get() || isFinishing || isDestroyed) {
                        bmp.recycle()
                        return@runOnUiThread
                    }
                    progreso.visibility = View.GONE
                    imgFoto.visibility = View.VISIBLE
                    imgFoto.setImageBitmap(bmp)
                    imgFoto.restablecerZoom()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (gen != generacionCarga.get() || isFinishing || isDestroyed) return@runOnUiThread
                    mostrarError(e.message ?: "No se pudo cargar la imagen.")
                }
            }
        }
    }

    private fun iniciarStreamingVideo(item: ItemMediaRemoto, gen: Int) {
        ejecutorCarga.execute {
            if (gen != generacionCarga.get()) return@execute
            try {
                val info = ClienteSigilo.obtenerInfoArchivoRemoto(applicationContext, cliente, item.rutaRelativa)
                if (gen != generacionCarga.get()) return@execute

                val proxy = ProxyStreamLocal(applicationContext, cliente, item.rutaRelativa, info)
                val urlLocal = proxy.iniciar()
                if (gen != generacionCarga.get()) {
                    proxy.detener()
                    return@execute
                }
                proxyStream = proxy

                runOnUiThread {
                    if (gen != generacionCarga.get() || isFinishing || isDestroyed) {
                        proxy.detener()
                        if (proxyStream === proxy) proxyStream = null
                        return@runOnUiThread
                    }
                    videoView.visibility = View.VISIBLE
                    val controller = MediaController(this)
                    controller.setAnchorView(videoView)
                    videoView.setMediaController(controller)
                    videoView.setOnPreparedListener {
                        if (gen != generacionCarga.get()) return@setOnPreparedListener
                        progreso.visibility = View.GONE
                        videoView.start()
                    }
                    videoView.setOnErrorListener { _, what, extra ->
                        if (gen == generacionCarga.get()) {
                            mostrarError("Error reproduciendo vídeo en streaming ($what/$extra).")
                        }
                        true
                    }
                    videoView.setVideoURI(Uri.parse(urlLocal))
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (gen != generacionCarga.get() || isFinishing || isDestroyed) return@runOnUiThread
                    mostrarError(e.message ?: "No se pudo iniciar el streaming del vídeo.")
                }
            }
        }
    }

    private fun descargarActual() {
        val item = itemActual() ?: return
        btnDescargar.isEnabled = false
        Toast.makeText(this, "Descargando ${item.nombre}…", Toast.LENGTH_SHORT).show()
        ejecutorAcciones.execute {
            val msg = try {
                val res = ClienteSigilo.descargarArchivoRemoto(applicationContext, cliente, item.rutaRelativa)
                "Descargado (${formatearTamano(res.bytes)}):\n${res.ubicacion}"
            } catch (e: Exception) {
                e.message ?: "No se pudo descargar el archivo."
            }
            runOnUiThread {
                btnDescargar.isEnabled = true
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun mostrarDialogoRenombrarActual() {
        val item = itemActual() ?: return
        val campo = EditText(this).apply {
            setText(item.nombre)
            isSingleLine = true
            hint = "Nuevo nombre"
            val punto = item.nombre.lastIndexOf('.')
            if (punto > 0) {
                setSelection(0, punto)
            } else {
                setSelection(item.nombre.length)
            }
        }

        val paddingPx = (20 * resources.displayMetrics.density).toInt()
        val contenedor = FrameLayout(this).apply {
            setPadding(paddingPx, paddingPx / 2, paddingPx, 0)
            addView(campo)
        }

        AlertDialog.Builder(this)
            .setTitle("Renombrar archivo en ${cliente.nombre}")
            .setView(contenedor)
            .setPositiveButton("Renombrar") { _, _ ->
                val nuevoNombre = campo.text.toString().trim()
                if (nuevoNombre.isEmpty() || nuevoNombre == item.nombre) return@setPositiveButton
                btnRenombrar.isEnabled = false
                ejecutorAcciones.execute {
                    val rutaAnterior = item.rutaRelativa
                    val resultado = try {
                        val res = ClienteSigilo.renombrarArchivoRemoto(
                            applicationContext,
                            cliente,
                            rutaAnterior,
                            nuevoNombre
                        )
                        CacheStreamServidor.invalidarRuta(applicationContext, cliente.idDispositivo, rutaAnterior)
                        Result.success(res)
                    } catch (e: Exception) {
                        Result.failure(e)
                    }
                    runOnUiThread {
                        btnRenombrar.isEnabled = true
                        resultado.onSuccess { res ->
                            item.rutaRelativa = res.nuevaRuta
                            item.nombre = res.nuevoNombre
                            item.mimeType = res.mimeType
                            sincronizarSesionGaleria()
                            setResult(RESULT_OK)
                            actualizarBarraEstado()
                            Toast.makeText(this, "Renombrado a «${res.nuevoNombre}».", Toast.LENGTH_SHORT).show()
                        }.onFailure { err ->
                            Toast.makeText(
                                this,
                                err.message ?: "No se pudo renombrar el archivo.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun confirmarEliminarActual() {
        val item = itemActual() ?: return
        AlertDialog.Builder(this)
            .setTitle("Eliminar archivo remoto")
            .setMessage("¿Eliminar «${item.nombre}» de forma permanente en ${cliente.nombre}?")
            .setPositiveButton("Eliminar") { _, _ ->
                btnEliminar.isEnabled = false
                ejecutorAcciones.execute {
                    val rutaBorrada = item.rutaRelativa
                    val error = try {
                        ClienteSigilo.eliminarArchivoRemoto(applicationContext, cliente, rutaBorrada)
                        CacheStreamServidor.invalidarRuta(applicationContext, cliente.idDispositivo, rutaBorrada)
                        null
                    } catch (e: Exception) {
                        e.message ?: "No se pudo eliminar el archivo."
                    }
                    runOnUiThread {
                        btnEliminar.isEnabled = true
                        if (error != null) {
                            Toast.makeText(this, error, Toast.LENGTH_LONG).show()
                        } else {
                            setResult(RESULT_OK)
                            Toast.makeText(this, "Eliminado «${item.nombre}».", Toast.LENGTH_SHORT).show()
                            val idxBorrado = listaMedia.indexOf(item)
                            if (idxBorrado >= 0) {
                                listaMedia.removeAt(idxBorrado)
                                sincronizarSesionGaleria()
                            }
                            if (listaMedia.isEmpty()) {
                                finish()
                            } else {
                                indiceActual = indiceActual.coerceIn(0, listaMedia.lastIndex)
                                mostrarItemActual()
                            }
                        }
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun sincronizarSesionGaleria() {
        if (sesionGaleriaId > 0L) {
            sesionesGaleria[sesionGaleriaId] = listaMedia.map { it.copy() }
        }
    }

    private fun mostrarError(mensaje: String) {
        progreso.visibility = View.GONE
        if (::scrollVisorTexto.isInitialized) {
            scrollVisorTexto.visibility = View.GONE
        }
        txtError.visibility = View.VISIBLE
        txtError.text = mensaje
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
        const val EXTRA_RUTA_RELATIVA = "ruta_relativa"
        const val EXTRA_NOMBRE = "nombre"
        const val EXTRA_MIME = "mime"
        const val EXTRA_SESION_GALERIA = "sesion_galeria"
        const val EXTRA_INDICE_INICIAL = "indice_inicial"

        private const val STATE_INDICE = "state_indice_visor"
        private const val MAX_BYTES_TEXTO = 2L * 1024L * 1024L

        private val contadorSesiones = AtomicLong(1L)
        private val sesionesGaleria = ConcurrentHashMap<Long, List<ItemMediaRemoto>>()

        fun prepararListaGaleria(items: List<ItemMediaRemoto>): Long {
            val id = contadorSesiones.getAndIncrement()
            if (sesionesGaleria.size > 8) {
                sesionesGaleria.clear()
            }
            sesionesGaleria[id] = items
            return id
        }
    }
}
