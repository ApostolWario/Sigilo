package com.ea.sigilo.red

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.ea.sigilo.R
import com.ea.sigilo.datos.BaseDatosSync
import com.ea.sigilo.datos.CarpetaRemotaCliente
import com.ea.sigilo.datos.DireccionSync
import com.ea.sigilo.datos.DispositivoConfianza
import com.ea.sigilo.datos.SesionBloqueo
import com.ea.sigilo.sincronizacion.MotorSincronizacion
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
    private lateinit var txtEstadoSubida: TextView
    private lateinit var txtEstadoCarpetas: TextView
    private lateinit var contenedorCarpetas: LinearLayout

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
        txtEstadoSubida = findViewById(R.id.txtEstadoSubidaDetalle)
        txtEstadoCarpetas = findViewById(R.id.txtEstadoCarpetasDetalle)
        contenedorCarpetas = findViewById(R.id.contenedorCarpetasDetalle)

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

        findViewById<TextView>(R.id.btnRefrescarCarpetasDetalle).setOnClickListener {
            cargarCarpetasAutorizadas()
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
        txtIp.text = if (cliente.ultimaIp.isNotBlank()) {
            "Última IP: ${cliente.ultimaIp}"
        } else {
            "Última IP: esperando primera conexión"
        }
    }

    private fun cargarCarpetasAutorizadas() {
        if (!ServidorSigilo.tieneTunelActivo(cliente.idDispositivo)) {
            carpetasAutorizadas = emptyList()
            contenedorCarpetas.removeAllViews()
            txtEstadoCarpetas.visibility = View.VISIBLE
            txtEstadoCarpetas.text = "El Cliente está desconectado. Cuando se conecte podrás consultar sus carpetas autorizadas."
            return
        }
        progreso.visibility = View.VISIBLE
        txtEstadoCarpetas.visibility = View.VISIBLE
        txtEstadoCarpetas.text = "Consultando carpetas autorizadas…"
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
                    txtEstadoCarpetas.visibility = View.VISIBLE
                    txtEstadoCarpetas.text = err.message ?: "No se pudieron consultar las carpetas del Cliente."
                }
            }
        }
    }

    private fun renderizarCarpetasAutorizadas(lista: List<CarpetaRemotaCliente>) {
        contenedorCarpetas.removeAllViews()
        if (lista.isEmpty()) {
            txtEstadoCarpetas.visibility = View.VISIBLE
            txtEstadoCarpetas.text =
                "Todavía no hay directorios seleccionados para sincronizar.\nPulsa «Explorar» arriba para ver todo el almacenamiento del Cliente y elegir qué carpetas sincronizar."
            return
        }
        txtEstadoCarpetas.visibility = View.GONE
        val d = resources.displayMetrics.density
        val pad = (12 * d).toInt()
        val margen = (8 * d).toInt()

        for (carpeta in lista) {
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

            val titulo = TextView(this).apply {
                text = "/$rutaReal"
                setTextColor(getColor(R.color.tinta))
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            val meta = TextView(this).apply {
                text = "Dirección: ${carpeta.direccionSync.etiqueta} · ${carpeta.estadoUltimo}"
                setTextColor(getColor(R.color.tinta_suave))
                textSize = 12f
                setPadding(0, (3 * d).toInt(), 0, 0)
            }

            val filaBtns = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, (8 * d).toInt(), 0, 0)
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
            val btnDir = Button(this).apply {
                text = "Opciones"
                isAllCaps = false
                textSize = 12f
                setTextColor(getColor(R.color.verde_servidor))
                setBackgroundResource(R.drawable.fondo_boton_secundario_verde)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    (34 * d).toInt()
                ).apply {
                    marginStart = (8 * d).toInt()
                }
                setPadding((10 * d).toInt(), 0, (10 * d).toInt(), 0)
                setOnClickListener { mostrarDialogoDireccionCarpeta(carpeta) }
            }

            filaBtns.addView(btnAbrir)
            filaBtns.addView(btnSubirAqui)
            filaBtns.addView(btnDir)

            tarjeta.addView(titulo)
            tarjeta.addView(meta)
            tarjeta.addView(filaBtns)
            contenedorCarpetas.addView(tarjeta)
        }
    }

    private fun mostrarDialogoDireccionCarpeta(carpeta: CarpetaRemotaCliente) {
        val modos = DireccionSync.entries
        val etiquetas = modos.map { it.etiqueta }.toTypedArray()
        val actual = modos.indexOf(carpeta.direccionSync).coerceAtLeast(0)
        val rutaReal = carpeta.rutaLocal.ifBlank { carpeta.nombreMostrar }
        AlertDialog.Builder(this)
            .setTitle("Dirección de /$rutaReal")
            .setSingleChoiceItems(etiquetas, actual) { dialog, which ->
                dialog.dismiss()
                val nuevaDir = modos[which]
                progreso.visibility = View.VISIBLE
                ejecutor.execute {
                    val msg = try {
                        ClienteSigilo.cambiarDireccionSyncEnCliente(applicationContext, cliente, carpeta.id, nuevaDir)
                        "Dirección actualizada a ${nuevaDir.etiqueta}."
                    } catch (e: Exception) {
                        e.message ?: "No se pudo cambiar la dirección."
                    }
                    runOnUiThread {
                        progreso.visibility = View.GONE
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                        cargarCarpetasAutorizadas()
                    }
                }
            }
            .setNeutralButton("Quitar") { _, _ ->
                progreso.visibility = View.VISIBLE
                ejecutor.execute {
                    val msg = try {
                        ClienteSigilo.eliminarCarpetaSyncEnCliente(
                            context = applicationContext,
                            cliente = cliente,
                            carpetaId = carpeta.id,
                            rutaRelativa = rutaReal
                        )
                        "Carpeta /$rutaReal quitada de sincronización."
                    } catch (e: Exception) {
                        e.message ?: "No se pudo quitar la carpeta."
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
