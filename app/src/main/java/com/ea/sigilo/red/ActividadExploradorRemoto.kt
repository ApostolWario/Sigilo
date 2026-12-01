package com.ea.sigilo.red

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.GridView
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.ea.sigilo.R
import com.ea.sigilo.datos.BaseDatosSync
import com.ea.sigilo.datos.CarpetaRemotaCliente
import com.ea.sigilo.datos.DireccionSync
import com.ea.sigilo.datos.DispositivoConfianza
import com.ea.sigilo.datos.EntradaRemota
import com.ea.sigilo.datos.SesionBloqueo
import com.ea.sigilo.sincronizacion.MotorSincronizacion
import java.util.concurrent.Executors

/**
 * Pantalla exclusiva del APK Servidor para explorar los directorios de un Cliente conectado por túnel,
 * ver miniaturas cifradas, abrir fotos/vídeos en streaming y gestionar sus carpetas sincronizadas.
 */
class ActividadExploradorRemoto : Activity() {

    private lateinit var cliente: DispositivoConfianza
    private lateinit var txtTitulo: TextView
    private lateinit var txtRutaActual: TextView
    private lateinit var btnSubirNivel: Button
    private lateinit var btnAlternarSyncActual: Button
    private lateinit var btnGestionarCarpetas: Button
    private lateinit var progreso: ProgressBar
    private lateinit var txtEstado: TextView
    private lateinit var grid: GridView

    private val ejecutorAcciones = Executors.newSingleThreadExecutor()
    private val ejecutorMiniaturas = Executors.newFixedThreadPool(3)

    private val cacheMiniaturas = object : LruCache<String, Bitmap>(120) {}
    private var generacionCacheVista: Long = 0L

    private var rutaActual: String = ""
    private var actualSincronizada: Boolean = false
    private var entradasActuales: List<EntradaRemota> = emptyList()
    private lateinit var adaptador: AdaptadorEntradas

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Tema_Servidor)
        super.onCreate(savedInstanceState)

        val idCliente = intent?.getStringExtra(EXTRA_ID_CLIENTE).orEmpty()
        val encontrado = BaseDatosSync.obtener(this).obtenerDispositivoPorIdRemoto(idCliente)
        if (encontrado == null) {
            Toast.makeText(this, "Dispositivo Cliente no encontrado.", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        cliente = encontrado

        setContentView(R.layout.actividad_explorador_remoto)
        generacionCacheVista = CacheStreamServidor.obtenerGeneracionVaciado()
        enlazarVistas()
        configurarEventos()
        cargarDirectorio("")
    }

    override fun onResume() {
        super.onResume()
        val genActual = CacheStreamServidor.obtenerGeneracionVaciado()
        if (genActual != generacionCacheVista) {
            generacionCacheVista = genActual
            cacheMiniaturas.evictAll()
            if (::adaptador.isInitialized) {
                adaptador.notifyDataSetChanged()
            }
        }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        SesionBloqueo.registrarActividad()
    }

    @Deprecated("Navegación estándar de Activity")
    override fun onBackPressed() {
        if (rutaActual.isNotEmpty()) {
            subirNivel()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    @Deprecated("Resultado estándar de Activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VISOR && resultCode == RESULT_OK) {
            cacheMiniaturas.evictAll()
            cargarDirectorio(rutaActual)
        }
    }

    override fun onDestroy() {
        ejecutorAcciones.shutdownNow()
        ejecutorMiniaturas.shutdownNow()
        super.onDestroy()
    }

    private fun enlazarVistas() {
        txtTitulo = findViewById(R.id.txtTituloExplorador)
        txtRutaActual = findViewById(R.id.txtRutaActual)
        btnSubirNivel = findViewById(R.id.btnSubirNivel)
        btnAlternarSyncActual = findViewById(R.id.btnAlternarSyncActual)
        btnGestionarCarpetas = findViewById(R.id.btnGestionarCarpetasCliente)
        progreso = findViewById(R.id.progresoExplorador)
        txtEstado = findViewById(R.id.txtEstadoExplorador)
        grid = findViewById(R.id.gridExplorador)

        txtTitulo.text = "Cliente: ${cliente.nombre}"
        adaptador = AdaptadorEntradas()
        grid.adapter = adaptador

        val raiz = findViewById<View>(R.id.raizExplorador)
        val cabecera = findViewById<View>(R.id.cabeceraExplorador)
        val padTopBase = cabecera.paddingTop
        val padBottomGridBase = grid.paddingBottom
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
            grid.setPadding(grid.paddingLeft, grid.paddingTop, grid.paddingRight, padBottomGridBase + bottom)
            insets
        }
        raiz.requestApplyInsets()
    }

    private fun configurarEventos() {
        findViewById<Button>(R.id.btnCerrarExplorador).setOnClickListener { finish() }
        btnSubirNivel.setOnClickListener { subirNivel() }

        btnAlternarSyncActual.setOnClickListener {
            if (rutaActual.isEmpty()) return@setOnClickListener
            if (actualSincronizada) {
                confirmarQuitarCarpetaRemota(rutaActual)
            } else {
                mostrarDialogoAnadirCarpetaRemota(rutaActual)
            }
        }

        btnGestionarCarpetas.setOnClickListener {
            abrirGestorCarpetasSincronizadas()
        }

        grid.setOnItemClickListener { _, _, position, _ ->
            val entrada = entradasActuales.getOrNull(position) ?: return@setOnItemClickListener
            if (entrada.esDirectorio) {
                cargarDirectorio(entrada.rutaRelativa)
            } else if (entrada.esMultimedia) {
                abrirEnVisor(entrada)
            } else {
                mostrarMenuArchivo(entrada)
            }
        }

        grid.setOnItemLongClickListener { _, _, position, _ ->
            val entrada = entradasActuales.getOrNull(position) ?: return@setOnItemLongClickListener false
            if (entrada.esDirectorio) {
                mostrarMenuCarpeta(entrada)
            } else {
                mostrarMenuArchivo(entrada)
            }
            true
        }
    }

    private fun abrirEnVisor(entrada: EntradaRemota) {
        val multimedia = entradasActuales.filter { !it.esDirectorio && it.esMultimedia }
        val listaGaleria = multimedia.map {
            ItemMediaRemoto(
                rutaRelativa = it.rutaRelativa,
                nombre = it.nombre,
                mimeType = it.mimeType
            )
        }
        val indiceInicial = listaGaleria.indexOfFirst { it.rutaRelativa == entrada.rutaRelativa }.coerceAtLeast(0)
        val sesionId = ActividadVisorRemoto.prepararListaGaleria(listaGaleria)

        val i = Intent(this, ActividadVisorRemoto::class.java).apply {
            putExtra(ActividadVisorRemoto.EXTRA_ID_CLIENTE, cliente.idDispositivo)
            putExtra(ActividadVisorRemoto.EXTRA_RUTA_RELATIVA, entrada.rutaRelativa)
            putExtra(ActividadVisorRemoto.EXTRA_NOMBRE, entrada.nombre)
            putExtra(ActividadVisorRemoto.EXTRA_MIME, entrada.mimeType)
            putExtra(ActividadVisorRemoto.EXTRA_SESION_GALERIA, sesionId)
            putExtra(ActividadVisorRemoto.EXTRA_INDICE_INICIAL, indiceInicial)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_VISOR)
    }

    private fun mostrarMenuArchivo(entrada: EntradaRemota) {
        val opciones = mutableListOf<String>()
        if (entrada.esMultimedia) {
            opciones.add("Ver / Reproducir")
        }
        opciones.add("Descargar a este dispositivo")
        opciones.add("Renombrar en ${cliente.nombre}")
        opciones.add("Eliminar en ${cliente.nombre}")

        AlertDialog.Builder(this)
            .setTitle("${entrada.nombre} (${formatearTamano(entrada.tamano)})")
            .setItems(opciones.toTypedArray()) { _, which ->
                when (opciones[which]) {
                    "Ver / Reproducir" -> abrirEnVisor(entrada)
                    "Descargar a este dispositivo" -> descargarEntrada(entrada)
                    "Renombrar en ${cliente.nombre}" -> mostrarDialogoRenombrar(entrada)
                    "Eliminar en ${cliente.nombre}" -> confirmarEliminarEntrada(entrada)
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun mostrarMenuCarpeta(entrada: EntradaRemota) {
        val etiquetaSync = if (entrada.estaSincronizada) {
            "Quitar de sincronización"
        } else {
            "Sincronizar esta carpeta"
        }
        val opciones = arrayOf(
            "Abrir carpeta",
            etiquetaSync,
            "Renombrar carpeta en ${cliente.nombre}",
            "Eliminar carpeta en ${cliente.nombre}"
        )

        AlertDialog.Builder(this)
            .setTitle("/${entrada.rutaRelativa}")
            .setItems(opciones) { _, which ->
                when (which) {
                    0 -> cargarDirectorio(entrada.rutaRelativa)
                    1 -> {
                        if (entrada.estaSincronizada) {
                            confirmarQuitarCarpetaRemota(entrada.rutaRelativa)
                        } else {
                            mostrarDialogoAnadirCarpetaRemota(entrada.rutaRelativa)
                        }
                    }
                    2 -> mostrarDialogoRenombrar(entrada)
                    3 -> confirmarEliminarEntrada(entrada)
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun descargarEntrada(entrada: EntradaRemota) {
        progreso.visibility = View.VISIBLE
        Toast.makeText(this, "Descargando ${entrada.nombre}…", Toast.LENGTH_SHORT).show()
        ejecutorAcciones.execute {
            val resultado = try {
                val res = ClienteSigilo.descargarArchivoRemoto(applicationContext, cliente, entrada.rutaRelativa)
                "Descargado (${formatearTamano(res.bytes)}):\n${res.ubicacion}"
            } catch (e: Exception) {
                e.message ?: "No se pudo descargar el archivo."
            }
            runOnUiThread {
                progreso.visibility = View.GONE
                Toast.makeText(this, resultado, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun mostrarDialogoRenombrar(entrada: EntradaRemota) {
        val campo = EditText(this).apply {
            setText(entrada.nombre)
            isSingleLine = true
            hint = "Nuevo nombre"
            val punto = if (!entrada.esDirectorio) entrada.nombre.lastIndexOf('.') else -1
            if (punto > 0) {
                setSelection(0, punto)
            } else {
                setSelection(entrada.nombre.length)
            }
        }

        val paddingPx = (20 * resources.displayMetrics.density).toInt()
        val contenedor = android.widget.FrameLayout(this).apply {
            setPadding(paddingPx, paddingPx / 2, paddingPx, 0)
            addView(campo)
        }

        AlertDialog.Builder(this)
            .setTitle(if (entrada.esDirectorio) "Renombrar carpeta" else "Renombrar archivo")
            .setView(contenedor)
            .setPositiveButton("Renombrar") { _, _ ->
                val nuevoNombre = campo.text.toString().trim()
                if (nuevoNombre.isEmpty() || nuevoNombre == entrada.nombre) return@setPositiveButton
                progreso.visibility = View.VISIBLE
                ejecutorAcciones.execute {
                    val (exito, msg) = try {
                        val res = ClienteSigilo.renombrarArchivoRemoto(
                            applicationContext,
                            cliente,
                            entrada.rutaRelativa,
                            nuevoNombre
                        )
                        CacheStreamServidor.invalidarRuta(applicationContext, cliente.idDispositivo, entrada.rutaRelativa)
                        true to "Renombrado a «${res.nuevoNombre}»."
                    } catch (e: Exception) {
                        false to (e.message ?: "No se pudo renombrar.")
                    }
                    runOnUiThread {
                        progreso.visibility = View.GONE
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                        if (exito) {
                            cacheMiniaturas.remove("${entrada.rutaRelativa}|${entrada.ultimaModificacion}")
                            cargarDirectorio(rutaActual)
                        }
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun confirmarEliminarEntrada(entrada: EntradaRemota) {
        val mensaje = if (entrada.esDirectorio) {
            "¿Eliminar la carpeta «${entrada.nombre}» y TODO su contenido en ${cliente.nombre}?\n\nEsta acción no se puede deshacer."
        } else {
            "¿Eliminar «${entrada.nombre}» (${formatearTamano(entrada.tamano)}) de forma permanente en ${cliente.nombre}?"
        }

        AlertDialog.Builder(this)
            .setTitle(if (entrada.esDirectorio) "Eliminar carpeta remota" else "Eliminar archivo remoto")
            .setMessage(mensaje)
            .setPositiveButton("Eliminar") { _, _ ->
                progreso.visibility = View.VISIBLE
                ejecutorAcciones.execute {
                    val (exito, msg) = try {
                        ClienteSigilo.eliminarArchivoRemoto(applicationContext, cliente, entrada.rutaRelativa)
                        CacheStreamServidor.invalidarRuta(applicationContext, cliente.idDispositivo, entrada.rutaRelativa)
                        true to "Eliminado «${entrada.nombre}» de ${cliente.nombre}."
                    } catch (e: Exception) {
                        false to (e.message ?: "No se pudo eliminar.")
                    }
                    runOnUiThread {
                        progreso.visibility = View.GONE
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                        if (exito) {
                            cacheMiniaturas.remove("${entrada.rutaRelativa}|${entrada.ultimaModificacion}")
                            cargarDirectorio(rutaActual)
                        }
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun subirNivel() {
        if (rutaActual.isEmpty()) return
        val padre = if (rutaActual.contains('/')) {
            rutaActual.substringBeforeLast('/')
        } else {
            ""
        }
        cargarDirectorio(padre)
    }

    private fun cargarDirectorio(ruta: String) {
        progreso.visibility = View.VISIBLE
        txtEstado.visibility = View.GONE
        ejecutorAcciones.execute {
            try {
                val resp = ClienteSigilo.listarDirectorioRemoto(applicationContext, cliente, ruta)
                runOnUiThread {
                    progreso.visibility = View.GONE
                    rutaActual = resp.rutaActual
                    actualSincronizada = resp.estaSincronizadaActual
                    entradasActuales = resp.entradas
                    actualizarCabeceraRuta()
                    adaptador.notifyDataSetChanged()
                    if (entradasActuales.isEmpty()) {
                        txtEstado.text = "Carpeta vacía."
                        txtEstado.visibility = View.VISIBLE
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    progreso.visibility = View.GONE
                    txtEstado.text = e.message ?: "No se pudo leer el directorio del Cliente."
                    txtEstado.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun actualizarCabeceraRuta() {
        val carpetas = entradasActuales.count { it.esDirectorio }
        val archivos = entradasActuales.size - carpetas
        val base = if (rutaActual.isEmpty()) "/ (Almacenamiento)" else "/$rutaActual"
        txtRutaActual.text = "$base · $carpetas carp., $archivos arch."
        btnSubirNivel.isEnabled = rutaActual.isNotEmpty()
        btnSubirNivel.alpha = if (rutaActual.isNotEmpty()) 1f else 0.45f

        if (rutaActual.isEmpty()) {
            btnAlternarSyncActual.visibility = View.GONE
        } else {
            btnAlternarSyncActual.visibility = View.VISIBLE
            btnAlternarSyncActual.text = if (actualSincronizada) {
                "✓ Quitar de sync"
            } else {
                "+ Sincronizar carpeta"
            }
        }
    }

    private fun mostrarDialogoAnadirCarpetaRemota(rutaRelativa: String) {
        val opciones = DireccionSync.entries.map { it.etiqueta }.toTypedArray()
        var seleccionada = 0
        AlertDialog.Builder(this)
            .setTitle("Sincronizar /$rutaRelativa")
            .setSingleChoiceItems(opciones, 0) { _, which ->
                seleccionada = which
            }
            .setPositiveButton("Añadir al Cliente") { _, _ ->
                val dir = DireccionSync.entries[seleccionada]
                progreso.visibility = View.VISIBLE
                ejecutorAcciones.execute {
                    val msg = try {
                        ClienteSigilo.anadirCarpetaSyncEnCliente(applicationContext, cliente, rutaRelativa, dir)
                        "Carpeta /$rutaRelativa añadida (${dir.etiqueta})."
                    } catch (e: Exception) {
                        e.message ?: "Error al añadir carpeta."
                    }
                    runOnUiThread {
                        progreso.visibility = View.GONE
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        cargarDirectorio(rutaActual)
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun confirmarQuitarCarpetaRemota(rutaRelativa: String) {
        AlertDialog.Builder(this)
            .setTitle("Quitar carpeta sincronizada")
            .setMessage("¿Dejar de sincronizar «/$rutaRelativa» en ${cliente.nombre}?")
            .setPositiveButton("Quitar") { _, _ ->
                progreso.visibility = View.VISIBLE
                ejecutorAcciones.execute {
                    val msg = try {
                        ClienteSigilo.eliminarCarpetaSyncEnCliente(
                            applicationContext,
                            cliente,
                            carpetaId = -1L,
                            rutaRelativa = rutaRelativa
                        )
                        "Carpeta /$rutaRelativa eliminada de la sincronización."
                    } catch (e: Exception) {
                        e.message ?: "No se pudo quitar la carpeta."
                    }
                    runOnUiThread {
                        progreso.visibility = View.GONE
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                        cargarDirectorio(rutaActual)
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun abrirGestorCarpetasSincronizadas() {
        progreso.visibility = View.VISIBLE
        ejecutorAcciones.execute {
            try {
                val carpetas = ClienteSigilo.listarCarpetasSyncDeCliente(applicationContext, cliente)
                runOnUiThread {
                    progreso.visibility = View.GONE
                    mostrarDialogoListaCarpetasCliente(carpetas)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    progreso.visibility = View.GONE
                    Toast.makeText(
                        this,
                        e.message ?: "No se pudieron consultar las carpetas del Cliente.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun mostrarDialogoListaCarpetasCliente(carpetas: List<CarpetaRemotaCliente>) {
        if (carpetas.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Carpetas de ${cliente.nombre}")
                .setMessage("Este Cliente todavía no tiene carpetas en sincronización. Navega por sus directorios y pulsa «+ Sincronizar carpeta» (o mantén pulsada cualquier carpeta).")
                .setPositiveButton("Entendido", null)
                .show()
            return
        }

        val etiquetas = carpetas.map { c ->
            "${c.nombreMostrar}\nModo: ${c.direccionSync.etiqueta} · ${c.estadoUltimo}"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Carpetas sincronizadas (${carpetas.size})")
            .setItems(etiquetas) { _, idx ->
                mostrarOpcionesCarpetaCliente(carpetas[idx])
            }
            .setNeutralButton("Sincronizar ahora") { _, _ ->
                progreso.visibility = View.VISIBLE
                ejecutorAcciones.execute {
                    val res = MotorSincronizacion.sincronizarClienteDesdeServidor(applicationContext, cliente, "Servidor")
                    runOnUiThread {
                        progreso.visibility = View.GONE
                        Toast.makeText(this, res.mensaje, Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setPositiveButton("Cerrar", null)
            .show()
    }

    private fun mostrarOpcionesCarpetaCliente(carpeta: CarpetaRemotaCliente) {
        val opciones = arrayOf(
            "Cambiar a: Cliente → Servidor",
            "Cambiar a: Servidor → Cliente",
            "Cambiar a: Bidireccional",
            "Eliminar de sincronización"
        )
        AlertDialog.Builder(this)
            .setTitle(carpeta.nombreMostrar)
            .setItems(opciones) { _, which ->
                progreso.visibility = View.VISIBLE
                ejecutorAcciones.execute {
                    val msg = try {
                        when (which) {
                            0 -> {
                                ClienteSigilo.cambiarDireccionSyncEnCliente(
                                    applicationContext, cliente, carpeta.id, DireccionSync.CLIENTE_A_SERVIDOR
                                )
                                "Dirección actualizada: Cliente → Servidor."
                            }
                            1 -> {
                                ClienteSigilo.cambiarDireccionSyncEnCliente(
                                    applicationContext, cliente, carpeta.id, DireccionSync.SERVIDOR_A_CLIENTE
                                )
                                "Dirección actualizada: Servidor → Cliente."
                            }
                            2 -> {
                                ClienteSigilo.cambiarDireccionSyncEnCliente(
                                    applicationContext, cliente, carpeta.id, DireccionSync.BIDIRECCIONAL
                                )
                                "Dirección actualizada: Bidireccional."
                            }
                            else -> {
                                ClienteSigilo.eliminarCarpetaSyncEnCliente(
                                    applicationContext, cliente, carpetaId = carpeta.id
                                )
                                "Carpeta eliminada de ${cliente.nombre}."
                            }
                        }
                    } catch (e: Exception) {
                        e.message ?: "No se pudo aplicar el cambio."
                    }
                    runOnUiThread {
                        progreso.visibility = View.GONE
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        cargarDirectorio(rutaActual)
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun formatearTamano(bytes: Long): String {
        val mb = 1024.0 * 1024.0
        return when {
            bytes >= mb -> String.format("%.1f MB", bytes / mb)
            bytes >= 1024L -> "${bytes / 1024L} KB"
            else -> "$bytes B"
        }
    }

    private inner class AdaptadorEntradas : BaseAdapter() {
        private val inflater = LayoutInflater.from(this@ActividadExploradorRemoto)

        override fun getCount(): Int = entradasActuales.size
        override fun getItem(position: Int): Any = entradasActuales[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val vista = convertView ?: inflater.inflate(R.layout.item_entrada_remota, parent, false)
            val entrada = entradasActuales[position]

            val imgMiniatura = vista.findViewById<ImageView>(R.id.imgMiniatura)
            val imgIcono = vista.findViewById<ImageView>(R.id.imgIconoTipo)
            val txtBadge = vista.findViewById<TextView>(R.id.txtBadgeSync)
            val txtNombre = vista.findViewById<TextView>(R.id.txtNombreEntrada)
            val txtMeta = vista.findViewById<TextView>(R.id.txtMetaEntrada)

            txtNombre.text = entrada.nombre
            txtBadge.visibility = if (entrada.estaSincronizada) View.VISIBLE else View.GONE

            val claveCache = "${entrada.rutaRelativa}|${entrada.ultimaModificacion}"
            imgMiniatura.tag = claveCache

            if (entrada.esDirectorio) {
                imgMiniatura.setImageDrawable(null)
                imgIcono.visibility = View.VISIBLE
                imgIcono.setImageResource(R.drawable.ic_carpeta)
                txtMeta.text = if (entrada.estaSincronizada) "Sincronizada" else "Carpeta"
            } else if (entrada.esMultimedia) {
                txtMeta.text = (if (entrada.esVideo) "Vídeo · " else "Foto · ") + formatearTamano(entrada.tamano)
                val cached = cacheMiniaturas.get(claveCache)
                if (cached != null) {
                    imgMiniatura.setImageBitmap(cached)
                    imgIcono.visibility = if (entrada.esVideo) View.VISIBLE else View.GONE
                    if (entrada.esVideo) imgIcono.setImageResource(R.drawable.ic_video)
                } else {
                    imgMiniatura.setImageDrawable(null)
                    imgIcono.visibility = View.VISIBLE
                    imgIcono.setImageResource(if (entrada.esVideo) R.drawable.ic_video else R.drawable.ic_archivo)
                    solicitarMiniaturaAsync(entrada, claveCache, imgMiniatura, imgIcono)
                }
            } else {
                imgMiniatura.setImageDrawable(null)
                imgIcono.visibility = View.VISIBLE
                imgIcono.setImageResource(R.drawable.ic_archivo)
                txtMeta.text = formatearTamano(entrada.tamano)
            }

            return vista
        }
    }

    private fun solicitarMiniaturaAsync(
        entrada: EntradaRemota,
        claveCache: String,
        imgMiniatura: ImageView,
        imgIcono: ImageView
    ) {
        ejecutorMiniaturas.execute {
            try {
                val bytesDisco = CacheStreamServidor.obtenerMiniaturaCacheada(
                    context = applicationContext,
                    idCliente = cliente.idDispositivo,
                    rutaRelativa = entrada.rutaRelativa,
                    ultimaModificacion = entrada.ultimaModificacion
                )
                val bytes = bytesDisco ?: ClienteSigilo.obtenerMiniaturaRemota(
                    applicationContext,
                    cliente,
                    entrada.rutaRelativa
                )?.also { descargados ->
                    CacheStreamServidor.guardarMiniaturaCache(
                        context = applicationContext,
                        idCliente = cliente.idDispositivo,
                        rutaRelativa = entrada.rutaRelativa,
                        ultimaModificacion = entrada.ultimaModificacion,
                        jpegBytes = descargados
                    )
                } ?: return@execute
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@execute
                cacheMiniaturas.put(claveCache, bmp)
                runOnUiThread {
                    if (imgMiniatura.tag == claveCache) {
                        imgMiniatura.setImageBitmap(bmp)
                        imgIcono.visibility = if (entrada.esVideo) View.VISIBLE else View.GONE
                        if (entrada.esVideo) imgIcono.setImageResource(R.drawable.ic_video)
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        const val EXTRA_ID_CLIENTE = "id_cliente"
        private const val REQ_VISOR = 4102
    }
}
