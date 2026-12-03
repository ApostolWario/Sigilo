package com.ea.sigilo.red

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.ea.sigilo.R
import com.ea.sigilo.datos.BaseDatosSync
import com.ea.sigilo.datos.DispositivoConfianza
import com.ea.sigilo.datos.RegistroNotificacion
import com.ea.sigilo.datos.SesionBloqueo
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Pantalla exclusiva de Sigilo Servidor para consultar, filtrar, exportar y vaciar
 * el registro de notificaciones capturado por un Cliente vinculado.
 */
class ActividadNotificacionesCliente : Activity() {

    private lateinit var db: BaseDatosSync
    private lateinit var cliente: DispositivoConfianza

    private lateinit var txtSubtitulo: TextView
    private lateinit var btnActualizar: Button
    private lateinit var progreso: ProgressBar
    private lateinit var bannerAviso: View
    private lateinit var txtBannerAviso: TextView
    private lateinit var edtBuscar: EditText
    private lateinit var txtContador: TextView
    private lateinit var btnExportar: TextView
    private lateinit var btnVaciar: TextView
    private lateinit var txtVacio: TextView
    private lateinit var contenedorLista: LinearLayout

    private val ejecutor = Executors.newSingleThreadExecutor()
    private var notificacionesCargadas: List<RegistroNotificacion> = emptyList()
    private var totalRemoto: Int = 0
    private var permisoRemotoConcedido: Boolean = true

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

        setContentView(R.layout.actividad_notificaciones_cliente)
        enlazarVistas()
        configurarEventos()
        cargarNotificacionesRemotas()
    }

    override fun onDestroy() {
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
        if (requestCode == REQ_EXPORTAR_NOTIF) {
            SesionBloqueo.finalizarFlujoExterno()
            if (resultCode == RESULT_OK) {
                val uri = data?.data ?: return
                exportarEnUri(uri)
            }
        }
    }

    private fun enlazarVistas() {
        txtSubtitulo = findViewById(R.id.txtSubtituloNotifCliente)
        btnActualizar = findViewById(R.id.btnActualizarNotifCliente)
        progreso = findViewById(R.id.progresoNotifCliente)
        bannerAviso = findViewById(R.id.bannerAvisoNotif)
        txtBannerAviso = findViewById(R.id.txtBannerAvisoNotif)
        edtBuscar = findViewById(R.id.edtBuscarNotifCliente)
        txtContador = findViewById(R.id.txtContadorNotifCliente)
        btnExportar = findViewById(R.id.btnExportarNotifCliente)
        btnVaciar = findViewById(R.id.btnVaciarNotifCliente)
        txtVacio = findViewById(R.id.txtVacioNotifCliente)
        contenedorLista = findViewById(R.id.contenedorNotificacionesCliente)

        txtSubtitulo.text = "${cliente.nombre} · Túnel cifrado"

        val raiz = findViewById<View>(R.id.raizNotifCliente)
        val cabecera = findViewById<View>(R.id.cabeceraNotifCliente)
        val scroll = findViewById<View>(R.id.scrollNotifCliente)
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
        findViewById<Button>(R.id.btnVolverNotifCliente).setOnClickListener { finish() }

        btnActualizar.setOnClickListener {
            cargarNotificacionesRemotas()
        }

        edtBuscar.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                pintarListaFiltrada()
            }
        })

        btnExportar.setOnClickListener {
            iniciarExportacionTxt()
        }

        btnVaciar.setOnClickListener {
            confirmarVaciarRegistro()
        }
    }

    private fun cargarNotificacionesRemotas() {
        btnActualizar.isEnabled = false
        progreso.visibility = View.VISIBLE
        bannerAviso.visibility = View.GONE
        txtSubtitulo.text = "${cliente.nombre} · Consultando…"

        ejecutor.execute {
            val res = try {
                Result.success(
                    ClienteSigilo.obtenerNotificacionesCliente(
                        context = applicationContext,
                        cliente = cliente,
                        limite = 400
                    )
                )
            } catch (e: Exception) {
                Result.failure(e)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                btnActualizar.isEnabled = true
                progreso.visibility = View.GONE
                res.onSuccess { datos ->
                    notificacionesCargadas = datos.notificaciones
                    totalRemoto = datos.total
                    permisoRemotoConcedido = datos.permisoConcedido
                    val hora = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                    txtSubtitulo.text = "${cliente.nombre} · Actualizado $hora"
                    if (!datos.permisoConcedido) {
                        bannerAviso.visibility = View.VISIBLE
                        txtBannerAviso.text =
                            "Sigilo Cliente aún no tiene concedido «Acceso a notificaciones» en Android. Ábrelo en el dispositivo Cliente y pulsa «Conceder acceso»."
                    } else {
                        bannerAviso.visibility = View.GONE
                    }
                    pintarListaFiltrada()
                }.onFailure { err ->
                    txtSubtitulo.text = "${cliente.nombre} · Sin respuesta"
                    bannerAviso.visibility = View.VISIBLE
                    txtBannerAviso.text = err.message ?: "No se pudo consultar el registro de notificaciones."
                    if (notificacionesCargadas.isEmpty()) {
                        txtVacio.text = "No se pudieron cargar las notificaciones del Cliente."
                        txtVacio.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    private fun obtenerListaFiltrada(): List<RegistroNotificacion> {
        val q = edtBuscar.text?.toString()?.trim().orEmpty()
        if (q.isEmpty()) return notificacionesCargadas
        return notificacionesCargadas.filter { n ->
            n.nombreApp.contains(q, ignoreCase = true) ||
                n.paquete.contains(q, ignoreCase = true) ||
                n.titulo.contains(q, ignoreCase = true) ||
                n.texto.contains(q, ignoreCase = true) ||
                n.textoLargo.contains(q, ignoreCase = true) ||
                n.subTexto.contains(q, ignoreCase = true)
        }
    }

    private fun pintarListaFiltrada() {
        val filtradas = obtenerListaFiltrada()
        val q = edtBuscar.text?.toString()?.trim().orEmpty()
        txtContador.text = if (q.isEmpty()) {
            if (totalRemoto > filtradas.size) {
                "Mostrando ${filtradas.size} de $totalRemoto"
            } else {
                "${filtradas.size} notificación(es)"
            }
        } else {
            "${filtradas.size} coincidencia(s) de ${notificacionesCargadas.size}"
        }

        contenedorLista.removeAllViews()
        if (filtradas.isEmpty()) {
            txtVacio.text = when {
                q.isNotEmpty() -> "No hay notificaciones que coincidan con «$q»."
                !permisoRemotoConcedido -> "Sin notificaciones guardadas. Concede «Acceso a notificaciones» en Sigilo Cliente para comenzar a registrar."
                else -> "Sin notificaciones registradas todavía."
            }
            txtVacio.visibility = View.VISIBLE
            return
        }
        txtVacio.visibility = View.GONE

        val density = resources.displayMetrics.density
        val fmtFecha = SimpleDateFormat("dd/MM HH:mm:ss", Locale.getDefault())

        for (n in filtradas) {
            val tarjeta = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.fondo_tarjeta)
                elevation = 2 * density
                val p = (14 * density).toInt()
                setPadding(p, p, p, p)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (10 * density).toInt()
                }
            }

            // Fila superior: badge de app + fecha/hora
            val filaTop = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            val badgeApp = TextView(this).apply {
                text = n.nombreApp.ifBlank { n.paquete }
                setTextColor(getColor(R.color.verde_servidor))
                textSize = 12f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setBackgroundResource(R.drawable.fondo_pill_estado_verde)
                setPadding((8 * density).toInt(), (3 * density).toInt(), (8 * density).toInt(), (3 * density).toInt())
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply {
                    marginEnd = (8 * density).toInt()
                }
            }

            val txtHora = TextView(this).apply {
                text = if (n.timestamp > 0L) fmtFecha.format(Date(n.timestamp)) else "—"
                setTextColor(getColor(R.color.tinta_suave))
                textSize = 11.5f
                typeface = android.graphics.Typeface.MONOSPACE
            }

            filaTop.addView(badgeApp)
            filaTop.addView(txtHora)
            tarjeta.addView(filaTop)

            if (n.subTexto.isNotBlank()) {
                val txtSub = TextView(this).apply {
                    text = n.subTexto
                    setTextColor(getColor(R.color.tinta_suave))
                    textSize = 11.5f
                    setPadding(0, (4 * density).toInt(), 0, 0)
                }
                tarjeta.addView(txtSub)
            }

            if (n.titulo.isNotBlank()) {
                val txtTit = TextView(this).apply {
                    text = n.titulo
                    setTextColor(getColor(R.color.tinta))
                    textSize = 14f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setTextIsSelectable(true)
                    setPadding(0, (6 * density).toInt(), 0, 0)
                }
                tarjeta.addView(txtTit)
            }

            val cuerpo = when {
                n.textoLargo.isNotBlank() && n.texto.isNotBlank() && !n.textoLargo.contains(n.texto) ->
                    "${n.texto}\n${n.textoLargo}"
                n.textoLargo.isNotBlank() -> n.textoLargo
                else -> n.texto
            }
            if (cuerpo.isNotBlank()) {
                val txtCuerpo = TextView(this).apply {
                    text = cuerpo
                    setTextColor(getColor(R.color.tinta))
                    textSize = 13f
                    setTextIsSelectable(true)
                    setPadding(0, (4 * density).toInt(), 0, 0)
                }
                tarjeta.addView(txtCuerpo)
            }

            val txtMeta = TextView(this).apply {
                text = if (n.canal.isNotBlank()) "${n.paquete} · ${n.canal}" else n.paquete
                setTextColor(getColor(R.color.tinta_suave))
                textSize = 10.5f
                typeface = android.graphics.Typeface.MONOSPACE
                setPadding(0, (6 * density).toInt(), 0, 0)
            }
            tarjeta.addView(txtMeta)

            contenedorLista.addView(tarjeta)
        }
    }

    private fun confirmarVaciarRegistro() {
        AlertDialog.Builder(this)
            .setTitle("Vaciar registro de notificaciones")
            .setMessage("¿Eliminar todas las notificaciones guardadas en ${cliente.nombre}?")
            .setPositiveButton("Vaciar") { _, _ ->
                progreso.visibility = View.VISIBLE
                btnActualizar.isEnabled = false
                ejecutor.execute {
                    val res = try {
                        Result.success(ClienteSigilo.limpiarNotificacionesCliente(applicationContext, cliente))
                    } catch (e: Exception) {
                        Result.failure(e)
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        progreso.visibility = View.GONE
                        btnActualizar.isEnabled = true
                        res.onSuccess { eliminadas ->
                            notificacionesCargadas = emptyList()
                            totalRemoto = 0
                            pintarListaFiltrada()
                            Toast.makeText(
                                this,
                                "Registro vaciado ($eliminadas notificaciones eliminadas).",
                                Toast.LENGTH_LONG
                            ).show()
                        }.onFailure { err ->
                            Toast.makeText(
                                this,
                                err.message ?: "No se pudo vaciar el registro.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun construirTextoExportacion(): Pair<String, Int> {
        val lista = obtenerListaFiltrada()
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        val sb = StringBuilder()
        sb.appendLine("====================================================")
        sb.appendLine("Sigilo Servidor - Registro de notificaciones")
        sb.appendLine("Cliente: ${cliente.nombre} (${cliente.idDispositivo.take(8)})")
        sb.appendLine("Exportado: ${fmt.format(Date())}")
        sb.appendLine("Total exportado: ${lista.size}")
        sb.appendLine("====================================================")
        sb.appendLine()
        for (n in lista) {
            val fecha = if (n.timestamp > 0L) fmt.format(Date(n.timestamp)) else "—"
            sb.append('[').append(fecha).append("] ")
                .append(n.nombreApp.ifBlank { n.paquete })
                .append(" (").append(n.paquete).appendLine(')')
            if (n.titulo.isNotBlank()) sb.appendLine("  Título: ${n.titulo}")
            val cuerpo = when {
                n.textoLargo.isNotBlank() && n.texto.isNotBlank() && !n.textoLargo.contains(n.texto) ->
                    "${n.texto}\n${n.textoLargo}"
                n.textoLargo.isNotBlank() -> n.textoLargo
                else -> n.texto
            }
            if (cuerpo.isNotBlank()) {
                for (linea in cuerpo.lines()) {
                    sb.appendLine("  $linea")
                }
            }
            sb.appendLine()
        }
        return sb.toString() to lista.size
    }

    private fun iniciarExportacionTxt() {
        val lista = obtenerListaFiltrada()
        if (lista.isEmpty()) {
            Toast.makeText(this, "No hay notificaciones para exportar.", Toast.LENGTH_SHORT).show()
            return
        }
        val sello = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date())
        val nombreLimpio = cliente.nombre.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(24).ifBlank { "cliente" }
        val nombreArchivo = "sigilo-notificaciones-$nombreLimpio-$sello.txt"
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/plain"
            putExtra(Intent.EXTRA_TITLE, nombreArchivo)
        }
        SesionBloqueo.iniciarFlujoExterno()
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_EXPORTAR_NOTIF)
        } catch (_: Exception) {
            SesionBloqueo.finalizarFlujoExterno()
            ejecutor.execute {
                val res = try {
                    val dir = getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: filesDir
                    dir.mkdirs()
                    val destino = File(dir, nombreArchivo)
                    val (contenido, total) = construirTextoExportacion()
                    destino.writeText(contenido, Charsets.UTF_8)
                    Result.success("Exportadas $total notificaciones en ${destino.absolutePath}")
                } catch (e: Exception) {
                    Result.failure(e)
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    res.onSuccess { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
                        .onFailure { Toast.makeText(this, it.message ?: "Error al exportar.", Toast.LENGTH_LONG).show() }
                }
            }
        }
    }

    private fun exportarEnUri(uri: Uri) {
        ejecutor.execute {
            val res = try {
                val (contenido, total) = construirTextoExportacion()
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
                    Toast.makeText(this, "Exportadas $total notificaciones.", Toast.LENGTH_LONG).show()
                }.onFailure { err ->
                    Toast.makeText(this, err.message ?: "No se pudo exportar.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    companion object {
        const val EXTRA_ID_CLIENTE = "id_cliente_remoto"
        private const val REQ_EXPORTAR_NOTIF = 941
    }
}
