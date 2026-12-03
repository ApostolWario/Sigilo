package com.ea.sigilo.red

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.ea.sigilo.R
import com.ea.sigilo.datos.BaseDatosSync
import com.ea.sigilo.datos.ConfigAppNotificacion
import com.ea.sigilo.datos.DispositivoConfianza
import com.ea.sigilo.datos.EstadisticaAppNotificacion
import com.ea.sigilo.datos.RegistroNotificacion
import com.ea.sigilo.datos.SesionBloqueo
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Pantalla exclusiva de Sigilo Servidor para consultar el registro de notificaciones
 * capturado por un Cliente vinculado:
 * - Todas (listado cronológico con badges de app, chat/grupo y eliminadas)
 * - Chats (conversaciones/grupos agrupados con vista de hilo en burbujas por día)
 * - Eliminadas (notificaciones y mensajes recuperados tras ser borrados)
 * - Estadísticas y apps (gráfica de barras por app + control remoto de Chat / Ignorar en el Cliente)
 */
class ActividadNotificacionesCliente : Activity() {

    private data class ConversacionChat(
        val clave: String,
        val paquete: String,
        val nombreApp: String,
        val nombreConversacion: String,
        val esGrupo: Boolean,
        val mensajes: List<RegistroNotificacion>,
        val ultimoTimestamp: Long,
        val eliminados: Int
    )

    private lateinit var db: BaseDatosSync
    private lateinit var cliente: DispositivoConfianza

    private lateinit var btnVolver: Button
    private lateinit var txtTitulo: TextView
    private lateinit var txtSubtitulo: TextView
    private lateinit var btnActualizar: Button
    private lateinit var progreso: ProgressBar
    private lateinit var barraTabs: View
    private lateinit var tabTodas: TextView
    private lateinit var tabChats: TextView
    private lateinit var tabEliminadas: TextView
    private lateinit var tabStats: TextView
    private lateinit var scrollPrincipal: ScrollView
    private lateinit var bannerAviso: View
    private lateinit var txtBannerAviso: TextView
    private lateinit var bloqueFiltros: View
    private lateinit var edtBuscar: EditText
    private lateinit var btnFiltroApp: TextView
    private lateinit var txtContador: TextView
    private lateinit var btnExportar: TextView
    private lateinit var btnVaciar: TextView
    private lateinit var txtVacio: TextView
    private lateinit var contenedorLista: LinearLayout
    private lateinit var scrollHiloChat: ScrollView
    private lateinit var contenedorHiloChat: LinearLayout

    private val ejecutor = Executors.newSingleThreadExecutor()

    private var notificacionesCargadas: List<RegistroNotificacion> = emptyList()
    private var estadisticasCargadas: List<EstadisticaAppNotificacion> = emptyList()
    private var appsCargadas: List<ConfigAppNotificacion> = emptyList()
    private var totalRemoto: Int = 0
    private var totalChatsRemoto: Int = 0
    private var totalEliminadasRemoto: Int = 0
    private var permisoRemotoConcedido: Boolean = true

    private var pestanaActual: Int = TAB_TODAS
    private var filtroPaquete: String = ""
    private var conversacionAbierta: ConversacionChat? = null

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
        actualizarEstilosPestanas()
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

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (conversacionAbierta != null) {
            cerrarHiloChat()
            return
        }
        super.onBackPressed()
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
        btnVolver = findViewById(R.id.btnVolverNotifCliente)
        txtTitulo = findViewById(R.id.txtTituloNotifCliente)
        txtSubtitulo = findViewById(R.id.txtSubtituloNotifCliente)
        btnActualizar = findViewById(R.id.btnActualizarNotifCliente)
        progreso = findViewById(R.id.progresoNotifCliente)
        barraTabs = findViewById(R.id.barraTabsNotif)
        tabTodas = findViewById(R.id.tabNotifTodas)
        tabChats = findViewById(R.id.tabNotifChats)
        tabEliminadas = findViewById(R.id.tabNotifEliminadas)
        tabStats = findViewById(R.id.tabNotifStats)
        scrollPrincipal = findViewById(R.id.scrollNotifCliente)
        bannerAviso = findViewById(R.id.bannerAvisoNotif)
        txtBannerAviso = findViewById(R.id.txtBannerAvisoNotif)
        bloqueFiltros = findViewById(R.id.bloqueFiltrosNotif)
        edtBuscar = findViewById(R.id.edtBuscarNotifCliente)
        btnFiltroApp = findViewById(R.id.btnFiltroAppNotif)
        txtContador = findViewById(R.id.txtContadorNotifCliente)
        btnExportar = findViewById(R.id.btnExportarNotifCliente)
        btnVaciar = findViewById(R.id.btnVaciarNotifCliente)
        txtVacio = findViewById(R.id.txtVacioNotifCliente)
        contenedorLista = findViewById(R.id.contenedorNotificacionesCliente)
        scrollHiloChat = findViewById(R.id.scrollHiloChatNotif)
        contenedorHiloChat = findViewById(R.id.contenedorHiloChatNotif)

        txtSubtitulo.text = "${cliente.nombre} · Túnel cifrado"

        val raiz = findViewById<View>(R.id.raizNotifCliente)
        val cabecera = findViewById<View>(R.id.cabeceraNotifCliente)
        val padTopBase = cabecera.paddingTop
        val padBottomBase = scrollPrincipal.paddingBottom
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
            scrollPrincipal.setPadding(
                scrollPrincipal.paddingLeft,
                scrollPrincipal.paddingTop,
                scrollPrincipal.paddingRight,
                padBottomBase + bottom
            )
            scrollHiloChat.setPadding(
                scrollHiloChat.paddingLeft,
                scrollHiloChat.paddingTop,
                scrollHiloChat.paddingRight,
                padBottomBase + bottom
            )
            insets
        }
        raiz.requestApplyInsets()
    }

    private fun configurarEventos() {
        btnVolver.setOnClickListener {
            if (conversacionAbierta != null) {
                cerrarHiloChat()
            } else {
                finish()
            }
        }

        btnActualizar.setOnClickListener {
            cargarNotificacionesRemotas()
        }

        tabTodas.setOnClickListener { seleccionarPestana(TAB_TODAS) }
        tabChats.setOnClickListener { seleccionarPestana(TAB_CHATS) }
        tabEliminadas.setOnClickListener { seleccionarPestana(TAB_ELIMINADAS) }
        tabStats.setOnClickListener { seleccionarPestana(TAB_STATS) }

        edtBuscar.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                pintarContenidoPestana()
            }
        })

        btnFiltroApp.setOnClickListener {
            mostrarSelectorFiltroApp()
        }

        btnExportar.setOnClickListener {
            iniciarExportacionTxt()
        }

        btnVaciar.setOnClickListener {
            confirmarVaciarRegistro()
        }
    }

    private fun seleccionarPestana(tab: Int) {
        pestanaActual = tab
        if (conversacionAbierta != null) {
            cerrarHiloChat()
        }
        actualizarEstilosPestanas()
        pintarContenidoPestana()
    }

    private fun actualizarEstilosPestanas() {
        val colorActivo = getColor(R.color.blanco)
        val colorInactivo = getColor(R.color.tinta_suave)

        fun estilizar(tv: TextView, activa: Boolean) {
            tv.setBackgroundResource(if (activa) R.drawable.fondo_tab_activa_servidor else R.drawable.fondo_tab_inactiva)
            tv.setTextColor(if (activa) colorActivo else colorInactivo)
            tv.setTypeface(null, if (activa) Typeface.BOLD else Typeface.NORMAL)
        }

        tabTodas.text = if (totalRemoto > 0) "Todas ($totalRemoto)" else "Todas"
        tabChats.text = if (totalChatsRemoto > 0) "Chats ($totalChatsRemoto)" else "Chats"
        tabEliminadas.text = if (totalEliminadasRemoto > 0) "Eliminadas ($totalEliminadasRemoto)" else "Eliminadas"
        tabStats.text = "Estadísticas y apps"

        estilizar(tabTodas, pestanaActual == TAB_TODAS)
        estilizar(tabChats, pestanaActual == TAB_CHATS)
        estilizar(tabEliminadas, pestanaActual == TAB_ELIMINADAS)
        estilizar(tabStats, pestanaActual == TAB_STATS)

        bloqueFiltros.visibility = if (pestanaActual == TAB_STATS) View.GONE else View.VISIBLE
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
                        limite = 600,
                        vista = "TODAS"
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
                    estadisticasCargadas = datos.estadisticas
                    appsCargadas = datos.apps
                    totalRemoto = datos.total
                    totalChatsRemoto = datos.totalChats
                    totalEliminadasRemoto = datos.totalEliminadas
                    permisoRemotoConcedido = datos.permisoConcedido

                    val hora = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                    if (conversacionAbierta == null) {
                        txtSubtitulo.text = "${cliente.nombre} · Actualizado $hora"
                    }
                    if (!datos.permisoConcedido) {
                        bannerAviso.visibility = View.VISIBLE
                        txtBannerAviso.text =
                            "Sigilo Cliente aún no tiene concedido «Acceso a notificaciones» en Android. Ábrelo en el dispositivo Cliente y pulsa «Conceder acceso»."
                    } else {
                        bannerAviso.visibility = View.GONE
                    }
                    actualizarEstilosPestanas()
                    val convActiva = conversacionAbierta
                    if (convActiva != null) {
                        val actualizada = construirConversacionesChat().firstOrNull { it.clave == convActiva.clave }
                        if (actualizada != null) {
                            abrirHiloChat(actualizada)
                        } else {
                            cerrarHiloChat()
                        }
                    } else {
                        pintarContenidoPestana()
                    }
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

    private fun mostrarSelectorFiltroApp() {
        val opciones = mutableListOf("" to "Todas las aplicaciones")
        val vistas = LinkedHashMap<String, String>()
        for (st in estadisticasCargadas) {
            vistas[st.paquete] = "${st.nombreApp} (${st.total})"
        }
        for (n in notificacionesCargadas) {
            if (!vistas.containsKey(n.paquete)) {
                vistas[n.paquete] = n.nombreApp.ifBlank { n.paquete }
            }
        }
        for ((paq, etiq) in vistas) {
            opciones.add(paq to etiq)
        }
        val etiquetas = opciones.map { it.second }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Filtrar por aplicación")
            .setItems(etiquetas) { _, which ->
                val elegida = opciones[which]
                filtroPaquete = elegida.first
                btnFiltroApp.text = if (filtroPaquete.isEmpty()) {
                    "App: Todas ▾"
                } else {
                    val nombreCorto = elegida.second.substringBefore(" (").take(16)
                    "App: $nombreCorto ▾"
                }
                pintarContenidoPestana()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun filtrarBase(lista: List<RegistroNotificacion>): List<RegistroNotificacion> {
        val q = edtBuscar.text?.toString()?.trim().orEmpty()
        return lista.filter { n ->
            val okPaq = filtroPaquete.isEmpty() || n.paquete == filtroPaquete
            val okQ = q.isEmpty() ||
                n.nombreApp.contains(q, ignoreCase = true) ||
                n.paquete.contains(q, ignoreCase = true) ||
                n.titulo.contains(q, ignoreCase = true) ||
                n.tituloConversacion.contains(q, ignoreCase = true) ||
                n.texto.contains(q, ignoreCase = true) ||
                n.textoLargo.contains(q, ignoreCase = true) ||
                n.personas.contains(q, ignoreCase = true) ||
                n.subTexto.contains(q, ignoreCase = true)
            okPaq && okQ
        }
    }

    private fun pintarContenidoPestana() {
        contenedorLista.removeAllViews()
        when (pestanaActual) {
            TAB_TODAS -> pintarListaCronologica(filtrarBase(notificacionesCargadas), soloEliminadas = false)
            TAB_CHATS -> pintarListaConversacionesChat()
            TAB_ELIMINADAS -> pintarListaCronologica(
                filtrarBase(notificacionesCargadas.filter { it.eliminada }),
                soloEliminadas = true
            )
            TAB_STATS -> pintarEstadisticasYApps()
        }
    }

    private fun pintarListaCronologica(lista: List<RegistroNotificacion>, soloEliminadas: Boolean) {
        val q = edtBuscar.text?.toString()?.trim().orEmpty()
        txtContador.text = "${lista.size} elemento(s)"

        if (lista.isEmpty()) {
            txtVacio.text = when {
                q.isNotEmpty() || filtroPaquete.isNotEmpty() -> "No hay coincidencias con el filtro actual."
                soloEliminadas -> "No se han detectado notificaciones ni mensajes eliminados todavía."
                !permisoRemotoConcedido -> "Sin notificaciones guardadas. Concede «Acceso a notificaciones» en Sigilo Cliente para comenzar a registrar."
                else -> "Sin notificaciones registradas todavía."
            }
            txtVacio.visibility = View.VISIBLE
            return
        }
        txtVacio.visibility = View.GONE

        val density = resources.displayMetrics.density
        val fmtFecha = SimpleDateFormat("dd/MM HH:mm:ss", Locale.getDefault())

        for (n in lista) {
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

            // Fila superior: badge app + badges Chat/Grupo/Eliminada + hora
            val filaTop = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            val badgeApp = crearPill(
                texto = n.nombreApp.ifBlank { n.paquete },
                colorTexto = getColor(R.color.verde_servidor),
                fondoRes = R.drawable.fondo_pill_estado_verde,
                peso = 1f
            )
            filaTop.addView(badgeApp)

            if (n.esGrupo) {
                filaTop.addView(crearPillCompacta("Grupo", getColor(R.color.violeta), Color.parseColor("#EFE9FF")))
            } else if (n.esChat) {
                filaTop.addView(crearPillCompacta("Chat", getColor(R.color.verde_servidor), Color.parseColor("#E3F5ED")))
            }

            if (n.eliminada) {
                filaTop.addView(crearPillCompacta("Eliminada", getColor(R.color.rojo_alerta), Color.parseColor("#FDECEC")))
            }

            val txtHora = TextView(this).apply {
                text = if (n.timestamp > 0L) fmtFecha.format(Date(n.timestamp)) else "—"
                setTextColor(getColor(R.color.tinta_suave))
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setPadding((6 * density).toInt(), 0, 0, 0)
            }
            filaTop.addView(txtHora)
            tarjeta.addView(filaTop)

            if (n.eliminada && n.motivoEliminacion.isNotBlank()) {
                val txtMot = TextView(this).apply {
                    text = "⚠ ${n.motivoEliminacion}"
                    setTextColor(getColor(R.color.rojo_alerta))
                    textSize = 11.5f
                    setTypeface(null, Typeface.BOLD)
                    setPadding(0, (5 * density).toInt(), 0, 0)
                }
                tarjeta.addView(txtMot)
            }

            if (n.tituloConversacion.isNotBlank() && n.tituloConversacion != n.titulo) {
                val txtConv = TextView(this).apply {
                    text = "Conversación: ${n.tituloConversacion}"
                    setTextColor(getColor(R.color.verde_servidor))
                    textSize = 11.5f
                    setTypeface(null, Typeface.BOLD)
                    setPadding(0, (4 * density).toInt(), 0, 0)
                }
                tarjeta.addView(txtConv)
            }

            if (n.titulo.isNotBlank()) {
                val txtTit = TextView(this).apply {
                    text = n.titulo
                    setTextColor(getColor(R.color.tinta))
                    textSize = 14f
                    setTypeface(null, Typeface.BOLD)
                    setTextIsSelectable(true)
                    setPadding(0, (6 * density).toInt(), 0, 0)
                }
                tarjeta.addView(txtTit)
            }

            val cuerpo = obtenerCuerpoLegible(n)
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

            val metaPartes = mutableListOf(n.paquete)
            if (n.personas.isNotBlank()) metaPartes.add(n.personas)
            if (n.subTexto.isNotBlank()) metaPartes.add(n.subTexto)
            val txtMeta = TextView(this).apply {
                text = metaPartes.joinToString(" · ")
                setTextColor(getColor(R.color.tinta_suave))
                textSize = 10.5f
                typeface = Typeface.MONOSPACE
                setPadding(0, (6 * density).toInt(), 0, 0)
            }
            tarjeta.addView(txtMeta)

            contenedorLista.addView(tarjeta)
        }
    }

    private fun construirConversacionesChat(): List<ConversacionChat> {
        val chats = filtrarBase(notificacionesCargadas.filter { it.esChat })
        val grupos = LinkedHashMap<String, MutableList<RegistroNotificacion>>()
        for (n in chats) {
            val nombreConv = resolverNombreConversacion(n)
            val clave = "${n.paquete}|${nombreConv.lowercase()}"
            grupos.getOrPut(clave) { mutableListOf() }.add(n)
        }
        return grupos.entries.map { (clave, mensajes) ->
            val ordenadosAsc = mensajes.sortedBy { it.timestamp }
            val ultimo = ordenadosAsc.last()
            val nombreConv = resolverNombreConversacion(ultimo)
            ConversacionChat(
                clave = clave,
                paquete = ultimo.paquete,
                nombreApp = ultimo.nombreApp.ifBlank { ultimo.paquete },
                nombreConversacion = nombreConv,
                esGrupo = mensajes.any { it.esGrupo },
                mensajes = ordenadosAsc,
                ultimoTimestamp = ultimo.timestamp,
                eliminados = mensajes.count { it.eliminada }
            )
        }.sortedByDescending { it.ultimoTimestamp }
    }

    private fun resolverNombreConversacion(n: RegistroNotificacion): String {
        if (n.tituloConversacion.isNotBlank()) return n.tituloConversacion
        val tit = n.titulo.trim()
        if (tit.contains(":")) {
            val antes = tit.substringBefore(":").trim()
            if (antes.isNotEmpty()) return antes
        }
        return tit.ifBlank { n.nombreApp.ifBlank { n.paquete } }
    }

    private fun pintarListaConversacionesChat() {
        val conversaciones = construirConversacionesChat()
        txtContador.text = "${conversaciones.size} chat(s)"

        if (conversaciones.isEmpty()) {
            txtVacio.text = "No hay conversaciones de chat registradas todavía (puedes marcar cualquier app como «Chat» en Estadísticas y apps)."
            txtVacio.visibility = View.VISIBLE
            return
        }
        txtVacio.visibility = View.GONE

        val density = resources.displayMetrics.density
        val fmtFecha = SimpleDateFormat("dd/MM HH:mm", Locale.getDefault())

        for (conv in conversaciones) {
            val ultimo = conv.mensajes.last()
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
                setOnClickListener { abrirHiloChat(conv) }
            }

            val filaTop = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            val txtNombre = TextView(this).apply {
                text = conv.nombreConversacion
                setTextColor(getColor(R.color.tinta))
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (8 * density).toInt()
                }
            }
            filaTop.addView(txtNombre)

            val txtHora = TextView(this).apply {
                text = if (conv.ultimoTimestamp > 0L) fmtFecha.format(Date(conv.ultimoTimestamp)) else "—"
                setTextColor(getColor(R.color.tinta_suave))
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
            }
            filaTop.addView(txtHora)
            tarjeta.addView(filaTop)

            val preview = obtenerCuerpoLegible(ultimo).replace('\n', ' ')
            val txtPrev = TextView(this).apply {
                text = preview.ifBlank { "(Sin texto)" }
                setTextColor(getColor(R.color.tinta_suave))
                textSize = 13f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, (5 * density).toInt(), 0, 0)
            }
            tarjeta.addView(txtPrev)

            val filaBadges = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (8 * density).toInt(), 0, 0)
            }
            filaBadges.addView(crearPillCompacta(conv.nombreApp, getColor(R.color.verde_servidor), Color.parseColor("#E3F5ED")))
            if (conv.esGrupo) {
                filaBadges.addView(crearPillCompacta("Grupo", getColor(R.color.violeta), Color.parseColor("#EFE9FF")))
            }
            filaBadges.addView(crearPillCompacta("${conv.mensajes.size} msg", getColor(R.color.tinta_suave), Color.parseColor("#F1F3F5")))
            if (conv.eliminados > 0) {
                filaBadges.addView(
                    crearPillCompacta(
                        "${conv.eliminados} borrado(s)",
                        getColor(R.color.rojo_alerta),
                        Color.parseColor("#FDECEC")
                    )
                )
            }
            val txtAbrir = TextView(this).apply {
                text = "Abrir →"
                setTextColor(getColor(R.color.verde_servidor))
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            filaBadges.addView(txtAbrir)
            tarjeta.addView(filaBadges)

            contenedorLista.addView(tarjeta)
        }
    }

    private fun abrirHiloChat(conv: ConversacionChat) {
        conversacionAbierta = conv
        btnVolver.text = "← Chats"
        txtTitulo.text = conv.nombreConversacion
        txtSubtitulo.text = "${conv.nombreApp} · ${conv.mensajes.size} mensaje(s)" +
            if (conv.esGrupo) " · Grupo" else ""
        barraTabs.visibility = View.GONE
        scrollPrincipal.visibility = View.GONE
        scrollHiloChat.visibility = View.VISIBLE

        contenedorHiloChat.removeAllViews()
        val density = resources.displayMetrics.density
        val fmtDia = SimpleDateFormat("dd MMM yyyy", Locale.getDefault())
        val fmtHora = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        var ultimoDia = ""

        for (m in conv.mensajes) {
            val dia = if (m.timestamp > 0L) fmtDia.format(Date(m.timestamp)) else "Sin fecha"
            if (dia != ultimoDia) {
                ultimoDia = dia
                val separadorDia = TextView(this).apply {
                    text = dia
                    setTextColor(getColor(R.color.tinta_suave))
                    textSize = 11.5f
                    setTypeface(null, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    val bg = GradientDrawable().apply {
                        setColor(Color.parseColor("#E9F2EE"))
                        cornerRadius = 14 * density
                    }
                    background = bg
                    setPadding((12 * density).toInt(), (4 * density).toInt(), (12 * density).toInt(), (4 * density).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                        topMargin = (8 * density).toInt()
                        bottomMargin = (10 * density).toInt()
                    }
                }
                contenedorHiloChat.addView(separadorDia)
            }

            val burbuja = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                val bg = GradientDrawable().apply {
                    setColor(if (m.eliminada) Color.parseColor("#FFF4F4") else Color.WHITE)
                    setStroke(
                        (if (m.eliminada) 1.5f * density else 1f * density).toInt(),
                        if (m.eliminada) Color.parseColor("#E57373") else Color.parseColor("#DCECE4")
                    )
                    cornerRadius = 14 * density
                }
                background = bg
                elevation = 1.5f * density
                val p = (12 * density).toInt()
                setPadding(p, (10 * density).toInt(), p, (10 * density).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (8 * density).toInt()
                    marginEnd = (18 * density).toInt()
                }
            }

            val remitente = when {
                m.esGrupo && m.titulo.isNotBlank() && m.titulo != conv.nombreConversacion ->
                    m.titulo.removePrefix("${conv.nombreConversacion}:").trim().ifBlank { m.titulo }
                m.personas.isNotBlank() && m.personas != conv.nombreConversacion -> m.personas
                else -> ""
            }
            if (remitente.isNotBlank()) {
                val txtRem = TextView(this).apply {
                    text = remitente
                    setTextColor(getColor(R.color.verde_servidor))
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                    setPadding(0, 0, 0, (3 * density).toInt())
                }
                burbuja.addView(txtRem)
            }

            if (m.eliminada) {
                val txtElim = TextView(this).apply {
                    text = "⚠ Mensaje eliminado (recuperado)" +
                        if (m.motivoEliminacion.isNotBlank()) " · ${m.motivoEliminacion}" else ""
                    setTextColor(getColor(R.color.rojo_alerta))
                    textSize = 11f
                    setTypeface(null, Typeface.BOLD)
                    setPadding(0, 0, 0, (4 * density).toInt())
                }
                burbuja.addView(txtElim)
            }

            val cuerpo = obtenerCuerpoLegible(m)
            val txtMsg = TextView(this).apply {
                text = cuerpo.ifBlank { m.titulo }
                setTextColor(getColor(R.color.tinta))
                textSize = 13.5f
                setTextIsSelectable(true)
            }
            burbuja.addView(txtMsg)

            val txtHora = TextView(this).apply {
                text = if (m.timestamp > 0L) fmtHora.format(Date(m.timestamp)) else "—"
                setTextColor(getColor(R.color.tinta_suave))
                textSize = 10.5f
                typeface = Typeface.MONOSPACE
                gravity = Gravity.END
                setPadding(0, (4 * density).toInt(), 0, 0)
            }
            burbuja.addView(txtHora)

            contenedorHiloChat.addView(burbuja)
        }

        scrollHiloChat.post {
            scrollHiloChat.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun cerrarHiloChat() {
        conversacionAbierta = null
        btnVolver.text = "← Volver"
        txtTitulo.text = "Registro de notificaciones"
        txtSubtitulo.text = "${cliente.nombre} · Túnel cifrado"
        scrollHiloChat.visibility = View.GONE
        barraTabs.visibility = View.VISIBLE
        scrollPrincipal.visibility = View.VISIBLE
        pintarContenidoPestana()
    }

    private fun pintarEstadisticasYApps() {
        txtVacio.visibility = View.GONE
        val density = resources.displayMetrics.density

        // 1. Tarjeta de resumen global
        val tarjetaResumen = crearTarjetaContenedor(density)
        tarjetaResumen.addView(crearTituloSeccion("Resumen general", density))

        val filaMetricas = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (10 * density).toInt(), 0, 0)
        }
        filaMetricas.addView(crearCajaMetrica("Total", totalRemoto.toString(), getColor(R.color.verde_servidor), density))
        filaMetricas.addView(crearCajaMetrica("Chats", totalChatsRemoto.toString(), getColor(R.color.violeta), density))
        filaMetricas.addView(crearCajaMetrica("Eliminadas", totalEliminadasRemoto.toString(), getColor(R.color.rojo_alerta), density))
        tarjetaResumen.addView(filaMetricas)
        contenedorLista.addView(tarjetaResumen)

        // 2. Gráfica nativa de barras horizontales por aplicación
        val tarjetaGrafica = crearTarjetaContenedor(density)
        tarjetaGrafica.addView(crearTituloSeccion("Notificaciones por aplicación", density))
        if (estadisticasCargadas.isEmpty()) {
            tarjetaGrafica.addView(
                TextView(this).apply {
                    text = "Todavía no hay datos suficientes para estadísticas."
                    setTextColor(getColor(R.color.tinta_suave))
                    textSize = 12.5f
                    setPadding(0, (8 * density).toInt(), 0, 0)
                }
            )
        } else {
            val maxVal = estadisticasCargadas.maxOf { it.total }.coerceAtLeast(1)
            val sumaTotal = estadisticasCargadas.sumOf { it.total }.coerceAtLeast(1)
            for (st in estadisticasCargadas.take(15)) {
                val pct = (st.total * 100) / sumaTotal
                val bloque = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, (10 * density).toInt(), 0, 0)
                    setOnClickListener {
                        filtroPaquete = st.paquete
                        btnFiltroApp.text = "App: ${st.nombreApp.take(16)} ▾"
                        seleccionarPestana(TAB_TODAS)
                    }
                }
                val filaEtiqueta = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val txtApp = TextView(this).apply {
                    text = st.nombreApp + if (st.esChat) " · Chat" else ""
                    setTextColor(getColor(R.color.tinta))
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val txtNum = TextView(this).apply {
                    text = buildString {
                        append("${st.total} ($pct%)")
                        if (st.eliminadas > 0) append(" · ${st.eliminadas} elim.")
                    }
                    setTextColor(getColor(R.color.tinta_suave))
                    textSize = 11.5f
                    typeface = Typeface.MONOSPACE
                }
                filaEtiqueta.addView(txtApp)
                filaEtiqueta.addView(txtNum)
                bloque.addView(filaEtiqueta)

                // Barra proporcional nativa
                val fondoBarra = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    val bg = GradientDrawable().apply {
                        setColor(Color.parseColor("#E6F2EC"))
                        cornerRadius = 6 * density
                    }
                    background = bg
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        (10 * density).toInt()
                    ).apply {
                        topMargin = (4 * density).toInt()
                    }
                }
                val proporcion = (st.total.toFloat() / maxVal.toFloat()).coerceIn(0.04f, 1f)
                val relleno = View(this).apply {
                    val bg = GradientDrawable().apply {
                        setColor(getColor(if (st.esChat) R.color.verde_servidor else R.color.violeta))
                        cornerRadius = 6 * density
                    }
                    background = bg
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, proporcion)
                }
                val resto = View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        (1f - proporcion).coerceAtLeast(0f)
                    )
                }
                fondoBarra.addView(relleno)
                fondoBarra.addView(resto)
                bloque.addView(fondoBarra)

                tarjetaGrafica.addView(bloque)
            }
        }
        contenedorLista.addView(tarjetaGrafica)

        // 3. Reglas por aplicación en el Cliente (Chat / Ignorar lista negra)
        val tarjetaApps = crearTarjetaContenedor(density)
        tarjetaApps.addView(crearTituloSeccion("Control por aplicación en el Cliente", density))
        tarjetaApps.addView(
            TextView(this).apply {
                text = "Marca apps como «Chat» para agruparlas en burbujas o activa «Ignorar» (lista negra) para que el Cliente deje de registrar sus notificaciones."
                setTextColor(getColor(R.color.tinta_suave))
                textSize = 12f
                setPadding(0, (4 * density).toInt(), 0, (6 * density).toInt())
            }
        )
        if (appsCargadas.isEmpty()) {
            tarjetaApps.addView(
                TextView(this).apply {
                    text = "Aún no se han detectado aplicaciones en el Cliente."
                    setTextColor(getColor(R.color.tinta_suave))
                    textSize = 12.5f
                    setPadding(0, (6 * density).toInt(), 0, 0)
                }
            )
        } else {
            for (appCfg in appsCargadas) {
                val filaApp = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    val bg = GradientDrawable().apply {
                        setColor(Color.parseColor("#F7FAF8"))
                        cornerRadius = 10 * density
                        setStroke((1 * density).toInt(), Color.parseColor("#E0ECE6"))
                    }
                    background = bg
                    val p = (10 * density).toInt()
                    setPadding(p, p, p, p)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = (8 * density).toInt()
                    }
                }

                val txtNombreApp = TextView(this).apply {
                    text = "${appCfg.nombreApp} (${appCfg.totalNotificaciones})"
                    setTextColor(getColor(R.color.tinta))
                    textSize = 13.5f
                    setTypeface(null, Typeface.BOLD)
                }
                val txtPaq = TextView(this).apply {
                    text = appCfg.paquete
                    setTextColor(getColor(R.color.tinta_suave))
                    textSize = 10.5f
                    typeface = Typeface.MONOSPACE
                }
                filaApp.addView(txtNombreApp)
                filaApp.addView(txtPaq)

                val filaChecks = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, (6 * density).toInt(), 0, 0)
                }
                val chkChat = CheckBox(this).apply {
                    text = "App de chat"
                    textSize = 12.5f
                    setTextColor(getColor(R.color.tinta))
                    isChecked = appCfg.esChat
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val chkIgnorar = CheckBox(this).apply {
                    text = "Ignorar (lista negra)"
                    textSize = 12.5f
                    setTextColor(getColor(R.color.rojo_alerta))
                    isChecked = appCfg.enListaNegra
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val listenerCambio = {
                    guardarConfigAppRemota(
                        paquete = appCfg.paquete,
                        nombreApp = appCfg.nombreApp,
                        enListaNegra = chkIgnorar.isChecked,
                        esChat = chkChat.isChecked
                    )
                }
                chkChat.setOnClickListener { listenerCambio() }
                chkIgnorar.setOnClickListener { listenerCambio() }

                filaChecks.addView(chkChat)
                filaChecks.addView(chkIgnorar)
                filaApp.addView(filaChecks)

                tarjetaApps.addView(filaApp)
            }
        }
        contenedorLista.addView(tarjetaApps)
    }

    private fun guardarConfigAppRemota(
        paquete: String,
        nombreApp: String,
        enListaNegra: Boolean,
        esChat: Boolean
    ) {
        progreso.visibility = View.VISIBLE
        ejecutor.execute {
            val res = try {
                Result.success(
                    ClienteSigilo.actualizarConfigAppNotificacionCliente(
                        context = applicationContext,
                        cliente = cliente,
                        paquete = paquete,
                        nombreApp = nombreApp,
                        enListaNegra = enListaNegra,
                        esChat = esChat
                    )
                )
            } catch (e: Exception) {
                Result.failure(e)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                progreso.visibility = View.GONE
                res.onSuccess { cfg ->
                    appsCargadas = appsCargadas.map {
                        if (it.paquete == cfg.paquete) {
                            it.copy(enListaNegra = cfg.enListaNegra, esChat = cfg.esChat)
                        } else {
                            it
                        }
                    }
                    notificacionesCargadas = notificacionesCargadas.map {
                        if (it.paquete == cfg.paquete) it.copy(esChat = cfg.esChat) else it
                    }
                    totalChatsRemoto = notificacionesCargadas.count { it.esChat }
                    actualizarEstilosPestanas()
                    Toast.makeText(
                        this,
                        "Regla actualizada en Cliente para ${cfg.nombreApp}.",
                        Toast.LENGTH_SHORT
                    ).show()
                }.onFailure { err ->
                    Toast.makeText(
                        this,
                        err.message ?: "No se pudo guardar la regla en el Cliente.",
                        Toast.LENGTH_LONG
                    ).show()
                    pintarContenidoPestana()
                }
            }
        }
    }

    private fun crearTarjetaContenedor(density: Float): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.fondo_tarjeta)
            elevation = 2 * density
            val p = (16 * density).toInt()
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (12 * density).toInt()
            }
        }
    }

    private fun crearTituloSeccion(texto: String, density: Float): TextView {
        return TextView(this).apply {
            text = texto
            setTextColor(getColor(R.color.tinta))
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, (2 * density).toInt())
        }
    }

    private fun crearCajaMetrica(etiqueta: String, valor: String, colorValor: Int, density: Float): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val bg = GradientDrawable().apply {
                setColor(Color.parseColor("#F5F9F7"))
                cornerRadius = 10 * density
            }
            background = bg
            val p = (10 * density).toInt()
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (6 * density).toInt()
            }
            addView(
                TextView(this@ActividadNotificacionesCliente).apply {
                    text = valor
                    setTextColor(colorValor)
                    textSize = 20f
                    setTypeface(null, Typeface.BOLD)
                    gravity = Gravity.CENTER
                }
            )
            addView(
                TextView(this@ActividadNotificacionesCliente).apply {
                    text = etiqueta
                    setTextColor(getColor(R.color.tinta_suave))
                    textSize = 11.5f
                    gravity = Gravity.CENTER
                }
            )
        }
    }

    private fun crearPill(texto: String, colorTexto: Int, fondoRes: Int, peso: Float): TextView {
        val density = resources.displayMetrics.density
        return TextView(this).apply {
            text = texto
            setTextColor(colorTexto)
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setBackgroundResource(fondoRes)
            setPadding((8 * density).toInt(), (3 * density).toInt(), (8 * density).toInt(), (3 * density).toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, peso).apply {
                marginEnd = (6 * density).toInt()
            }
        }
    }

    private fun crearPillCompacta(texto: String, colorTexto: Int, colorFondo: Int): TextView {
        val density = resources.displayMetrics.density
        return TextView(this).apply {
            text = texto
            setTextColor(colorTexto)
            textSize = 10.5f
            setTypeface(null, Typeface.BOLD)
            background = GradientDrawable().apply {
                setColor(colorFondo)
                cornerRadius = 10 * density
            }
            setPadding((7 * density).toInt(), (2 * density).toInt(), (7 * density).toInt(), (2 * density).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = (5 * density).toInt()
            }
        }
    }

    private fun obtenerCuerpoLegible(n: RegistroNotificacion): String {
        return when {
            n.textoLargo.isNotBlank() && n.texto.isNotBlank() && !n.textoLargo.contains(n.texto) ->
                "${n.texto}\n${n.textoLargo}"
            n.textoLargo.isNotBlank() -> n.textoLargo
            else -> n.texto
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
                            estadisticasCargadas = emptyList()
                            totalRemoto = 0
                            totalChatsRemoto = 0
                            totalEliminadasRemoto = 0
                            actualizarEstilosPestanas()
                            pintarContenidoPestana()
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
        val base = when (pestanaActual) {
            TAB_CHATS -> notificacionesCargadas.filter { it.esChat }
            TAB_ELIMINADAS -> notificacionesCargadas.filter { it.eliminada }
            else -> notificacionesCargadas
        }
        val lista = filtrarBase(base)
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
            val flags = buildList {
                if (n.esGrupo) add("GRUPO") else if (n.esChat) add("CHAT")
                if (n.eliminada) add("ELIMINADA")
            }.joinToString(", ")
            sb.append('[').append(fecha).append("] ")
                .append(n.nombreApp.ifBlank { n.paquete })
                .append(" (").append(n.paquete).append(')')
            if (flags.isNotEmpty()) sb.append(" [").append(flags).append(']')
            sb.appendLine()
            if (n.tituloConversacion.isNotBlank() && n.tituloConversacion != n.titulo) {
                sb.appendLine("  Conversación: ${n.tituloConversacion}")
            }
            if (n.titulo.isNotBlank()) sb.appendLine("  Título: ${n.titulo}")
            if (n.eliminada && n.motivoEliminacion.isNotBlank()) {
                sb.appendLine("  Motivo eliminación: ${n.motivoEliminacion}")
            }
            val cuerpo = obtenerCuerpoLegible(n)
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
        val (_, total) = construirTextoExportacion()
        if (total == 0) {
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
                    val (contenido, cant) = construirTextoExportacion()
                    destino.writeText(contenido, Charsets.UTF_8)
                    Result.success("Exportadas $cant notificaciones en ${destino.absolutePath}")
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

        private const val TAB_TODAS = 0
        private const val TAB_CHATS = 1
        private const val TAB_ELIMINADAS = 2
        private const val TAB_STATS = 3
    }
}
