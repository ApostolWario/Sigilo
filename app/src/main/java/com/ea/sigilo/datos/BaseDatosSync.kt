package com.ea.sigilo.datos

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.concurrent.atomic.AtomicInteger

/**
 * Base de datos SQLite local de Sigilo para carpetas configuradas,
 * dispositivos de confianza por Internet (IP pública/host + puerto TCP), índice de archivos e historial.
 */
class BaseDatosSync(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    NOMBRE_BD,
    null,
    VERSION_BD
) {

    private val prefs = PreferenciasSeguras(context.applicationContext)

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE carpetas (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                uri_arbol TEXT NOT NULL UNIQUE,
                nombre_mostrar TEXT NOT NULL,
                carpeta_remota TEXT NOT NULL,
                incluir_subcarpetas INTEGER NOT NULL DEFAULT 1,
                modo_caliente INTEGER NOT NULL DEFAULT 1,
                activa INTEGER NOT NULL DEFAULT 1,
                direccion_sync TEXT NOT NULL DEFAULT 'CLIENTE_A_SERVIDOR',
                ultima_sincronizacion INTEGER NOT NULL DEFAULT 0,
                archivos_subidos INTEGER NOT NULL DEFAULT 0,
                estado_ultimo TEXT NOT NULL DEFAULT 'Sin sincronizar'
            )
            """.trimIndent()
        )

        crearTablaDispositivos(db)
        crearTablaArchivos(db)

        db.execSQL(
            """
            CREATE TABLE historial_eventos (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                timestamp INTEGER NOT NULL,
                tipo TEXT NOT NULL,
                mensaje TEXT NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL("CREATE INDEX idx_eventos_fecha ON historial_eventos(timestamp DESC)")
        crearTablaNotificaciones(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 1) {
            onCreate(db)
            return
        }
        if (oldVersion < 2) {
            try {
                db.execSQL("ALTER TABLE dispositivos_confianza ADD COLUMN ip_local TEXT NOT NULL DEFAULT ''")
            } catch (_: Exception) {
            }
        }
        if (oldVersion < 3) {
            val migraciones = listOf(
                "ALTER TABLE dispositivos_confianza ADD COLUMN relay_host TEXT NOT NULL DEFAULT ''",
                "ALTER TABLE dispositivos_confianza ADD COLUMN relay_puerto INTEGER NOT NULL DEFAULT 0",
                "ALTER TABLE dispositivos_confianza ADD COLUMN relay_token_cifrado TEXT NOT NULL DEFAULT ''",
                "ALTER TABLE dispositivos_confianza ADD COLUMN relay_usar_tls INTEGER NOT NULL DEFAULT 1"
            )
            for (sql in migraciones) {
                try {
                    db.execSQL(sql)
                } catch (_: Exception) {
                }
            }
        }
        if (oldVersion < 4) {
            try {
                db.execSQL("ALTER TABLE dispositivos_confianza ADD COLUMN ip_tailscale TEXT NOT NULL DEFAULT ''")
            } catch (_: Exception) {
            }
        }
        if (oldVersion < 5) {
            crearTablaNotificaciones(db)
        }
        if (oldVersion < 6) {
            val migracionesV6 = listOf(
                "ALTER TABLE registro_notificaciones ADD COLUMN clave_notif TEXT NOT NULL DEFAULT ''",
                "ALTER TABLE registro_notificaciones ADD COLUMN titulo_conversacion TEXT NOT NULL DEFAULT ''",
                "ALTER TABLE registro_notificaciones ADD COLUMN personas TEXT NOT NULL DEFAULT ''",
                "ALTER TABLE registro_notificaciones ADD COLUMN es_chat INTEGER NOT NULL DEFAULT 0",
                "ALTER TABLE registro_notificaciones ADD COLUMN es_grupo INTEGER NOT NULL DEFAULT 0",
                "ALTER TABLE registro_notificaciones ADD COLUMN eliminada INTEGER NOT NULL DEFAULT 0",
                "ALTER TABLE registro_notificaciones ADD COLUMN motivo_eliminacion TEXT NOT NULL DEFAULT ''",
                "ALTER TABLE registro_notificaciones ADD COLUMN fecha_when INTEGER NOT NULL DEFAULT 0"
            )
            for (sql in migracionesV6) {
                try {
                    db.execSQL(sql)
                } catch (_: Exception) {
                }
            }
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_notif_clave ON registro_notificaciones(clave_notif)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_notif_paquete ON registro_notificaciones(paquete, timestamp DESC)")
            crearTablaAppsNotif(db)
        }
    }

    private fun crearTablaNotificaciones(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS registro_notificaciones (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                timestamp INTEGER NOT NULL,
                paquete TEXT NOT NULL,
                nombre_app TEXT NOT NULL,
                titulo TEXT NOT NULL,
                texto TEXT NOT NULL,
                texto_largo TEXT NOT NULL DEFAULT '',
                sub_texto TEXT NOT NULL DEFAULT '',
                canal TEXT NOT NULL DEFAULT '',
                clave_notif TEXT NOT NULL DEFAULT '',
                titulo_conversacion TEXT NOT NULL DEFAULT '',
                personas TEXT NOT NULL DEFAULT '',
                es_chat INTEGER NOT NULL DEFAULT 0,
                es_grupo INTEGER NOT NULL DEFAULT 0,
                eliminada INTEGER NOT NULL DEFAULT 0,
                motivo_eliminacion TEXT NOT NULL DEFAULT '',
                fecha_when INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_notif_fecha ON registro_notificaciones(timestamp DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_notif_clave ON registro_notificaciones(clave_notif)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_notif_paquete ON registro_notificaciones(paquete, timestamp DESC)")
        crearTablaAppsNotif(db)
    }

    private fun crearTablaAppsNotif(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS notif_apps_config (
                paquete TEXT PRIMARY KEY,
                nombre_app TEXT NOT NULL,
                en_lista_negra INTEGER NOT NULL DEFAULT 0,
                es_chat INTEGER NOT NULL DEFAULT 0,
                ultima_vez INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
    }

    private fun crearTablaDispositivos(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS dispositivos_confianza (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                id_dispositivo TEXT NOT NULL UNIQUE,
                nombre TEXT NOT NULL,
                ultima_ip TEXT NOT NULL,
                ip_local TEXT NOT NULL DEFAULT '',
                puerto INTEGER NOT NULL,
                clave_cifrada TEXT NOT NULL,
                rol_remoto TEXT NOT NULL DEFAULT 'SERVIDOR',
                activo INTEGER NOT NULL DEFAULT 1,
                fecha_vinculacion INTEGER NOT NULL DEFAULT 0,
                ultima_conexion INTEGER NOT NULL DEFAULT 0,
                relay_host TEXT NOT NULL DEFAULT '',
                relay_puerto INTEGER NOT NULL DEFAULT 0,
                relay_token_cifrado TEXT NOT NULL DEFAULT '',
                relay_usar_tls INTEGER NOT NULL DEFAULT 1,
                ip_tailscale TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
    }

    private fun crearTablaArchivos(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS archivos_sincronizados (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                carpeta_id INTEGER NOT NULL,
                id_dispositivo_destino TEXT NOT NULL,
                uri_documento TEXT NOT NULL,
                ruta_relativa TEXT NOT NULL,
                nombre TEXT NOT NULL,
                tamano INTEGER NOT NULL DEFAULT 0,
                ultima_modificacion INTEGER NOT NULL DEFAULT 0,
                fecha_subida INTEGER NOT NULL DEFAULT 0,
                estado TEXT NOT NULL DEFAULT 'OK',
                UNIQUE(carpeta_id, id_dispositivo_destino, ruta_relativa),
                FOREIGN KEY(carpeta_id) REFERENCES carpetas(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_archivos_carpeta_peer ON archivos_sincronizados(carpeta_id, id_dispositivo_destino)")
    }

    // --- Dispositivos de confianza ---

    fun guardarDispositivoConfianza(dispositivo: DispositivoConfianza): Long {
        val db = writableDatabase
        val existente = obtenerDispositivoPorIdRemoto(dispositivo.idDispositivo)
        val cv = ContentValues().apply {
            put("id_dispositivo", dispositivo.idDispositivo)
            put("nombre", dispositivo.nombre)
            put("ultima_ip", dispositivo.ultimaIp)
            put("ip_local", dispositivo.ipLocal)
            put("puerto", dispositivo.puerto)
            put("clave_cifrada", prefs.cifrarSecreto(dispositivo.claveCompartidaBase64))
            put("rol_remoto", dispositivo.rolRemoto.codigo)
            put("activo", if (dispositivo.activo) 1 else 0)
            put("fecha_vinculacion", dispositivo.fechaVinculacion)
            put("ultima_conexion", dispositivo.ultimaConexion)
            put("relay_host", dispositivo.relayHost.trim())
            put("relay_puerto", dispositivo.relayPuerto)
            put(
                "relay_token_cifrado",
                if (dispositivo.relayToken.isBlank()) "" else prefs.cifrarSecreto(dispositivo.relayToken.trim())
            )
            put("relay_usar_tls", if (dispositivo.relayUsarTls) 1 else 0)
            put("ip_tailscale", dispositivo.ipTailscale.trim())
        }
        return if (existente != null) {
            db.update("dispositivos_confianza", cv, "id = ?", arrayOf(existente.id.toString()))
            existente.id
        } else {
            db.insert("dispositivos_confianza", null, cv)
        }
    }

    fun obtenerDispositivoPorIdRemoto(idDispositivo: String): DispositivoConfianza? {
        readableDatabase.query(
            "dispositivos_confianza",
            null,
            "id_dispositivo = ?",
            arrayOf(idDispositivo),
            null,
            null,
            null
        ).use { c ->
            if (c.moveToFirst()) return leerDispositivo(c)
        }
        return null
    }

    fun listarDispositivosConfianza(): List<DispositivoConfianza> {
        val lista = mutableListOf<DispositivoConfianza>()
        readableDatabase.query(
            "dispositivos_confianza",
            null,
            null,
            null,
            null,
            null,
            "id DESC"
        ).use { c ->
            while (c.moveToNext()) {
                lista.add(leerDispositivo(c))
            }
        }
        return lista
    }

    fun listarServidoresActivos(): List<DispositivoConfianza> {
        return listarDispositivosConfianza().filter { it.activo && it.rolRemoto == RolRemoto.SERVIDOR }
    }

    fun listarClientesActivos(): List<DispositivoConfianza> {
        return listarDispositivosConfianza().filter { it.activo && it.rolRemoto == RolRemoto.CLIENTE }
    }

    fun listarDispositivosConfianzaActivos(): List<DispositivoConfianza> {
        return listarDispositivosConfianza().filter { it.activo }
    }

    fun actualizarDireccionDispositivo(
        idDispositivo: String,
        ip: String,
        puerto: Int,
        nombre: String? = null,
        ipLocal: String? = null
    ) {
        val cv = ContentValues().apply {
            if (ip.isNotBlank()) put("ultima_ip", ip)
            if (!ipLocal.isNullOrBlank()) put("ip_local", ipLocal)
            if (puerto > 0) put("puerto", puerto)
            if (!nombre.isNullOrBlank()) put("nombre", nombre)
        }
        if (cv.size() > 0) {
            writableDatabase.update("dispositivos_confianza", cv, "id_dispositivo = ?", arrayOf(idDispositivo))
        }
    }

    fun actualizarIpLocalDispositivo(idDispositivo: String, ipLocal: String, puerto: Int = 0, nombre: String? = null) {
        if (ipLocal.isBlank()) return
        val cv = ContentValues().apply {
            put("ip_local", ipLocal.trim())
            if (puerto > 0) put("puerto", puerto)
            if (!nombre.isNullOrBlank()) put("nombre", nombre.trim())
        }
        writableDatabase.update("dispositivos_confianza", cv, "id_dispositivo = ?", arrayOf(idDispositivo))
    }

    fun actualizarIpTailscaleDispositivo(
        idDispositivo: String,
        ipTailscale: String,
        puerto: Int = 0,
        nombre: String? = null
    ) {
        if (ipTailscale.isBlank()) return
        val cv = ContentValues().apply {
            put("ip_tailscale", ipTailscale.trim())
            if (puerto > 0) put("puerto", puerto)
            if (!nombre.isNullOrBlank()) put("nombre", nombre.trim())
        }
        writableDatabase.update("dispositivos_confianza", cv, "id_dispositivo = ?", arrayOf(idDispositivo))
    }

    fun actualizarRelayDispositivo(
        idDispositivo: String,
        relayHost: String,
        relayPuerto: Int,
        relayToken: String? = null,
        relayUsarTls: Boolean? = null
    ) {
        if (relayHost.isBlank() || relayPuerto !in 1..65535) return
        val cv = ContentValues().apply {
            put("relay_host", relayHost.trim())
            put("relay_puerto", relayPuerto)
            if (relayToken != null) {
                val limpio = relayToken.trim()
                put("relay_token_cifrado", if (limpio.isEmpty()) "" else prefs.cifrarSecreto(limpio))
            }
            if (relayUsarTls != null) {
                put("relay_usar_tls", if (relayUsarTls) 1 else 0)
            }
        }
        writableDatabase.update("dispositivos_confianza", cv, "id_dispositivo = ?", arrayOf(idDispositivo))
    }

    fun marcarUltimaConexionDispositivo(idDispositivo: String, timestamp: Long = System.currentTimeMillis()) {
        val cv = ContentValues().apply {
            put("ultima_conexion", timestamp)
        }
        writableDatabase.update("dispositivos_confianza", cv, "id_dispositivo = ?", arrayOf(idDispositivo))
    }

    fun cambiarEstadoDispositivo(id: Long, activo: Boolean) {
        val cv = ContentValues().apply { put("activo", if (activo) 1 else 0) }
        writableDatabase.update("dispositivos_confianza", cv, "id = ?", arrayOf(id.toString()))
    }

    fun revocarDispositivo(id: Long) {
        val objetivo = listarDispositivosConfianza().firstOrNull { it.id == id }
        writableDatabase.delete("dispositivos_confianza", "id = ?", arrayOf(id.toString()))
        if (objetivo != null) {
            writableDatabase.delete(
                "archivos_sincronizados",
                "id_dispositivo_destino = ?",
                arrayOf(objetivo.idDispositivo)
            )
        }
    }

    // --- Carpetas ---

    fun insertarOActualizarCarpeta(carpeta: CarpetaSincronizacion): Long {
        val db = writableDatabase
        val existente = obtenerCarpetaPorUri(carpeta.uriArbol)
        val cv = ContentValues().apply {
            put("uri_arbol", carpeta.uriArbol)
            put("nombre_mostrar", carpeta.nombreMostrar)
            put("carpeta_remota", carpeta.carpetaRemota)
            put("incluir_subcarpetas", if (carpeta.incluirSubcarpetas) 1 else 0)
            put("modo_caliente", if (carpeta.modoCaliente) 1 else 0)
            put("activa", if (carpeta.activa) 1 else 0)
            put("direccion_sync", carpeta.direccionSync.codigo)
            put("ultima_sincronizacion", carpeta.ultimaSincronizacion)
            put("archivos_subidos", carpeta.archivosSubidos)
            put("estado_ultimo", carpeta.estadoUltimo)
        }
        return if (existente != null) {
            db.update("carpetas", cv, "id = ?", arrayOf(existente.id.toString()))
            existente.id
        } else {
            db.insert("carpetas", null, cv)
        }
    }

    fun obtenerCarpetaPorUri(uriArbol: String): CarpetaSincronizacion? {
        readableDatabase.query(
            "carpetas",
            null,
            "uri_arbol = ?",
            arrayOf(uriArbol),
            null,
            null,
            null
        ).use { cursor ->
            if (cursor.moveToFirst()) return leerCarpeta(cursor)
        }
        return null
    }

    fun obtenerCarpetaPorId(id: Long): CarpetaSincronizacion? {
        readableDatabase.query(
            "carpetas",
            null,
            "id = ?",
            arrayOf(id.toString()),
            null,
            null,
            null
        ).use { cursor ->
            if (cursor.moveToFirst()) return leerCarpeta(cursor)
        }
        return null
    }

    fun obtenerCarpetaPorNombreRemoto(carpetaRemota: String): CarpetaSincronizacion? {
        readableDatabase.query(
            "carpetas",
            null,
            "carpeta_remota = ?",
            arrayOf(carpetaRemota),
            null,
            null,
            null
        ).use { cursor ->
            if (cursor.moveToFirst()) return leerCarpeta(cursor)
        }
        return null
    }

    fun listarCarpetas(): List<CarpetaSincronizacion> {
        val lista = mutableListOf<CarpetaSincronizacion>()
        readableDatabase.query(
            "carpetas",
            null,
            null,
            null,
            null,
            null,
            "id DESC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                lista.add(leerCarpeta(cursor))
            }
        }
        return lista
    }

    fun listarCarpetasActivas(): List<CarpetaSincronizacion> = listarCarpetas().filter { it.activa }

    fun listarCarpetasCalientes(): List<CarpetaSincronizacion> =
        listarCarpetas().filter {
            it.activa && it.modoCaliente &&
                (it.direccionSync == DireccionSync.CLIENTE_A_SERVIDOR || it.direccionSync == DireccionSync.BIDIRECCIONAL)
        }

    fun actualizarOpcionesCarpeta(
        id: Long,
        activa: Boolean,
        modoCaliente: Boolean,
        incluirSubcarpetas: Boolean,
        carpetaRemota: String
    ) {
        val cv = ContentValues().apply {
            put("activa", if (activa) 1 else 0)
            put("modo_caliente", if (modoCaliente) 1 else 0)
            put("incluir_subcarpetas", if (incluirSubcarpetas) 1 else 0)
            put("carpeta_remota", carpetaRemota)
        }
        writableDatabase.update("carpetas", cv, "id = ?", arrayOf(id.toString()))
    }

    fun actualizarDireccionSyncCarpeta(id: Long, direccion: DireccionSync) {
        val cv = ContentValues().apply {
            put("direccion_sync", direccion.codigo)
        }
        writableDatabase.update("carpetas", cv, "id = ?", arrayOf(id.toString()))
    }

    fun actualizarResultadoCarpeta(
        id: Long,
        ultimaSync: Long,
        archivosSubidos: Int,
        estadoUltimo: String
    ) {
        val cv = ContentValues().apply {
            put("ultima_sincronizacion", ultimaSync)
            put("archivos_subidos", archivosSubidos)
            put("estado_ultimo", estadoUltimo)
        }
        writableDatabase.update("carpetas", cv, "id = ?", arrayOf(id.toString()))
    }

    fun eliminarCarpeta(id: Long) {
        writableDatabase.delete("archivos_sincronizados", "carpeta_id = ?", arrayOf(id.toString()))
        writableDatabase.delete("carpetas", "id = ?", arrayOf(id.toString()))
    }

    // --- Índice de archivos sincronizados por carpeta y dispositivo ---

    fun obtenerMapaArchivosPorCarpetaYPeer(
        carpetaId: Long,
        idDispositivoDestino: String
    ): Map<String, RegistroArchivo> {
        val mapa = HashMap<String, RegistroArchivo>()
        readableDatabase.query(
            "archivos_sincronizados",
            null,
            "carpeta_id = ? AND id_dispositivo_destino = ?",
            arrayOf(carpetaId.toString(), idDispositivoDestino),
            null,
            null,
            null
        ).use { c ->
            while (c.moveToNext()) {
                val reg = RegistroArchivo(
                    id = c.getLong(c.getColumnIndexOrThrow("id")),
                    carpetaId = c.getLong(c.getColumnIndexOrThrow("carpeta_id")),
                    idDispositivoDestino = c.getString(c.getColumnIndexOrThrow("id_dispositivo_destino")),
                    uriDocumento = c.getString(c.getColumnIndexOrThrow("uri_documento")),
                    rutaRelativa = c.getString(c.getColumnIndexOrThrow("ruta_relativa")),
                    nombre = c.getString(c.getColumnIndexOrThrow("nombre")),
                    tamano = c.getLong(c.getColumnIndexOrThrow("tamano")),
                    ultimaModificacion = c.getLong(c.getColumnIndexOrThrow("ultima_modificacion")),
                    fechaSubida = c.getLong(c.getColumnIndexOrThrow("fecha_subida")),
                    estado = c.getString(c.getColumnIndexOrThrow("estado"))
                )
                mapa[reg.rutaRelativa] = reg
            }
        }
        return mapa
    }

    fun guardarRegistroArchivo(registro: RegistroArchivo) {
        val cv = ContentValues().apply {
            put("carpeta_id", registro.carpetaId)
            put("id_dispositivo_destino", registro.idDispositivoDestino)
            put("uri_documento", registro.uriDocumento)
            put("ruta_relativa", registro.rutaRelativa)
            put("nombre", registro.nombre)
            put("tamano", registro.tamano)
            put("ultima_modificacion", registro.ultimaModificacion)
            put("fecha_subida", registro.fechaSubida)
            put("estado", registro.estado)
        }
        writableDatabase.insertWithOnConflict(
            "archivos_sincronizados",
            null,
            cv,
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    fun contarArchivosCarpeta(carpetaId: Long): Int {
        readableDatabase.rawQuery(
            "SELECT COUNT(DISTINCT ruta_relativa) FROM archivos_sincronizados WHERE carpeta_id = ?",
            arrayOf(carpetaId.toString())
        ).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    // --- Historial de eventos ---

    private val contadorInsercionesEvento = AtomicInteger(0)

    fun registrarEvento(tipo: String, mensaje: String) {
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("timestamp", System.currentTimeMillis())
            put("tipo", tipo)
            put("mensaje", mensaje)
        }
        db.insert("historial_eventos", null, cv)
        if (contadorInsercionesEvento.incrementAndGet() % 25 == 0) {
            val hace7Dias = System.currentTimeMillis() - (7L * 24L * 60L * 60L * 1000L)
            db.execSQL(
                """
                DELETE FROM historial_eventos
                WHERE timestamp < ?
                   OR id NOT IN (
                       SELECT id FROM historial_eventos ORDER BY timestamp DESC LIMIT 2000
                   )
                """.trimIndent(),
                arrayOf(hace7Dias.toString())
            )
        }
    }

    fun listarEventosUltimas24Horas(limite: Int = 2000): List<RegistroEvento> {
        val desdeMs = System.currentTimeMillis() - (24L * 60L * 60L * 1000L)
        val lista = mutableListOf<RegistroEvento>()
        readableDatabase.query(
            "historial_eventos",
            null,
            "timestamp >= ?",
            arrayOf(desdeMs.toString()),
            null,
            null,
            "timestamp DESC",
            limite.toString()
        ).use { c ->
            while (c.moveToNext()) {
                lista.add(
                    RegistroEvento(
                        id = c.getLong(c.getColumnIndexOrThrow("id")),
                        timestamp = c.getLong(c.getColumnIndexOrThrow("timestamp")),
                        tipo = c.getString(c.getColumnIndexOrThrow("tipo")),
                        mensaje = c.getString(c.getColumnIndexOrThrow("mensaje"))
                    )
                )
            }
        }
        return lista
    }

    fun listarEventos(limite: Int = 50): List<RegistroEvento> {
        val lista = mutableListOf<RegistroEvento>()
        readableDatabase.query(
            "historial_eventos",
            null,
            null,
            null,
            null,
            null,
            "timestamp DESC",
            limite.toString()
        ).use { c ->
            while (c.moveToNext()) {
                lista.add(
                    RegistroEvento(
                        id = c.getLong(c.getColumnIndexOrThrow("id")),
                        timestamp = c.getLong(c.getColumnIndexOrThrow("timestamp")),
                        tipo = c.getString(c.getColumnIndexOrThrow("tipo")),
                        mensaje = c.getString(c.getColumnIndexOrThrow("mensaje"))
                    )
                )
            }
        }
        return lista
    }

    fun limpiarEventos() {
        writableDatabase.delete("historial_eventos", null, null)
    }

    // --- Registro de notificaciones (Sigilo Cliente) ---

    fun insertarNotificacion(
        paquete: String,
        nombreApp: String,
        titulo: String,
        texto: String,
        textoLargo: String = "",
        subTexto: String = "",
        canal: String = "",
        timestamp: Long = System.currentTimeMillis(),
        claveNotif: String = "",
        tituloConversacion: String = "",
        personas: String = "",
        esChat: Boolean = false,
        esGrupo: Boolean = false,
        eliminada: Boolean = false,
        motivoEliminacion: String = "",
        fechaWhen: Long = timestamp
    ): Boolean {
        val db = writableDatabase
        val paq = paquete.trim().take(160)
        val app = nombreApp.trim().ifBlank { paq }.take(120)
        val tit = titulo.trim().take(300)
        val txt = texto.trim().take(1500)
        val largo = textoLargo.trim().take(3000)
        val sub = subTexto.trim().take(300)
        val can = canal.trim().take(120)
        val clave = claveNotif.trim().take(240)
        val conv = tituloConversacion.trim().take(240)
        val pers = personas.trim().take(400)
        val mot = motivoEliminacion.trim().take(160)

        // Evita duplicados inmediatos emitidos en ráfaga (ventana de 30 s por conversación/título/texto).
        val ventanaMin = timestamp - 30_000L
        db.query(
            "registro_notificaciones",
            arrayOf("id"),
            "paquete = ? AND titulo_conversacion = ? AND titulo = ? AND texto = ? AND texto_largo = ? AND timestamp >= ?",
            arrayOf(paq, conv, tit, txt, largo, ventanaMin.toString()),
            null,
            null,
            "timestamp DESC",
            "1"
        ).use { c ->
            if (c.moveToFirst()) return false
        }

        val cv = ContentValues().apply {
            put("timestamp", timestamp)
            put("paquete", paq)
            put("nombre_app", app)
            put("titulo", tit)
            put("texto", txt)
            put("texto_largo", largo)
            put("sub_texto", sub)
            put("canal", can)
            put("clave_notif", clave)
            put("titulo_conversacion", conv)
            put("personas", pers)
            put("es_chat", if (esChat) 1 else 0)
            put("es_grupo", if (esGrupo) 1 else 0)
            put("eliminada", if (eliminada) 1 else 0)
            put("motivo_eliminacion", mot)
            put("fecha_when", fechaWhen)
        }
        db.insert("registro_notificaciones", null, cv)

        registrarOActualizarAppNotif(db, paq, app, esChat, timestamp)

        // Poda automática: conserva últimos 30 días y máximo 3000 registros.
        val corte30d = timestamp - (30L * 24L * 60L * 60L * 1000L)
        db.execSQL(
            """
            DELETE FROM registro_notificaciones
            WHERE timestamp < ?
               OR id NOT IN (
                   SELECT id FROM registro_notificaciones ORDER BY timestamp DESC LIMIT 3000
               )
            """.trimIndent(),
            arrayOf(corte30d)
        )
        return true
    }

    private fun registrarOActualizarAppNotif(
        db: SQLiteDatabase,
        paquete: String,
        nombreApp: String,
        esChatDetectado: Boolean,
        ahora: Long
    ) {
        val existe = db.query(
            "notif_apps_config",
            arrayOf("es_chat"),
            "paquete = ?",
            arrayOf(paquete),
            null,
            null,
            null,
            "1"
        ).use { c ->
            if (c.moveToFirst()) c.getInt(0) == 1 else null
        }
        if (existe == null) {
            val cv = ContentValues().apply {
                put("paquete", paquete)
                put("nombre_app", nombreApp)
                put("en_lista_negra", 0)
                put("es_chat", if (esChatDetectado) 1 else 0)
                put("ultima_vez", ahora)
            }
            db.insertWithOnConflict("notif_apps_config", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        } else {
            val cv = ContentValues().apply {
                put("nombre_app", nombreApp)
                put("ultima_vez", ahora)
                if (esChatDetectado && !existe) {
                    put("es_chat", 1)
                }
            }
            db.update("notif_apps_config", cv, "paquete = ?", arrayOf(paquete))
        }
    }

    /**
     * Marca una notificación ya registrada como eliminada conservando su texto original.
     * Busca primero por clave exacta de StatusBarNotification, luego por (paquete, fechaWhen, titulo)
     * y por último por coincidencia reciente de (paquete, titulo, texto).
     */
    fun marcarNotificacionEliminada(
        paquete: String,
        claveNotif: String,
        titulo: String,
        textoNuevo: String,
        fechaWhen: Long,
        motivo: String,
        soloSiTextoDistinto: Boolean = false
    ): Boolean {
        val db = writableDatabase
        val paq = paquete.trim()
        val clave = claveNotif.trim()
        val tit = titulo.trim()
        val txt = textoNuevo.trim()
        val corte24h = System.currentTimeMillis() - (24L * 60L * 60L * 1000L)

        var idObjetivo: Long? = null

        // 1. Coincidencia por fecha_when + paquete + título (patrón clásico de reemplazo "mensaje eliminado")
        if (fechaWhen > 0L && tit.isNotEmpty()) {
            val sql = if (soloSiTextoDistinto) {
                "paquete = ? AND fecha_when = ? AND titulo = ? AND texto != ? AND eliminada = 0"
            } else {
                "paquete = ? AND fecha_when = ? AND titulo = ? AND eliminada = 0"
            }
            val args = if (soloSiTextoDistinto) {
                arrayOf(paq, fechaWhen.toString(), tit, txt)
            } else {
                arrayOf(paq, fechaWhen.toString(), tit)
            }
            db.query("registro_notificaciones", arrayOf("id"), sql, args, null, null, "timestamp DESC", "1").use { c ->
                if (c.moveToFirst()) idObjetivo = c.getLong(0)
            }
        }

        // 2. Coincidencia por clave_notif (misma notificación actualizada o retirada por la app)
        if (idObjetivo == null && clave.isNotEmpty()) {
            val sql = if (soloSiTextoDistinto) {
                "clave_notif = ? AND paquete = ? AND texto != ? AND timestamp >= ? AND eliminada = 0"
            } else {
                "clave_notif = ? AND paquete = ? AND timestamp >= ? AND eliminada = 0"
            }
            val args = if (soloSiTextoDistinto) {
                arrayOf(clave, paq, txt, corte24h.toString())
            } else {
                arrayOf(clave, paq, corte24h.toString())
            }
            db.query("registro_notificaciones", arrayOf("id"), sql, args, null, null, "timestamp DESC", "1").use { c ->
                if (c.moveToFirst()) idObjetivo = c.getLong(0)
            }
        }

        // 3. Coincidencia reciente por paquete + título (si es borrado por texto de reemplazo)
        if (idObjetivo == null && tit.isNotEmpty() && soloSiTextoDistinto) {
            val corte2h = System.currentTimeMillis() - (2L * 60L * 60L * 1000L)
            db.query(
                "registro_notificaciones",
                arrayOf("id"),
                "paquete = ? AND titulo = ? AND texto != ? AND timestamp >= ? AND eliminada = 0",
                arrayOf(paq, tit, txt, corte2h.toString()),
                null,
                null,
                "timestamp DESC",
                "1"
            ).use { c ->
                if (c.moveToFirst()) idObjetivo = c.getLong(0)
            }
        }

        val id = idObjetivo ?: return false
        val cv = ContentValues().apply {
            put("eliminada", 1)
            put("motivo_eliminacion", motivo.trim().take(160))
        }
        return db.update("registro_notificaciones", cv, "id = ?", arrayOf(id.toString())) > 0
    }

    fun existeNotificacionExacta(paquete: String, titulo: String, texto: String, fechaWhen: Long): Boolean {
        val args = arrayOf(paquete.trim(), titulo.trim(), texto.trim(), fechaWhen.toString())
        readableDatabase.query(
            "registro_notificaciones",
            arrayOf("id"),
            "paquete = ? AND titulo = ? AND texto = ? AND fecha_when = ?",
            args,
            null,
            null,
            null,
            "1"
        ).use { c ->
            return c.moveToFirst()
        }
    }

    fun listarNotificaciones(
        limite: Int = 400,
        busqueda: String = "",
        vista: String = "TODAS",
        paquete: String = ""
    ): List<RegistroNotificacion> {
        val lista = mutableListOf<RegistroNotificacion>()
        val lim = limite.coerceIn(1, 600)
        val clausulas = mutableListOf<String>()
        val args = mutableListOf<String>()

        when (vista.uppercase()) {
            "CHATS" -> clausulas.add("es_chat = 1")
            "GRUPOS" -> clausulas.add("es_grupo = 1")
            "ELIMINADAS" -> clausulas.add("eliminada = 1")
        }

        val paq = paquete.trim()
        if (paq.isNotEmpty()) {
            clausulas.add("paquete = ?")
            args.add(paq)
        }

        val q = busqueda.trim()
        if (q.isNotEmpty()) {
            val patron = "%$q%"
            clausulas.add(
                "(nombre_app LIKE ? OR paquete LIKE ? OR titulo LIKE ? OR titulo_conversacion LIKE ? OR texto LIKE ? OR texto_largo LIKE ? OR personas LIKE ?)"
            )
            repeat(7) { args.add(patron) }
        }

        val seleccion = if (clausulas.isEmpty()) null else clausulas.joinToString(" AND ")
        val argsArr = if (args.isEmpty()) null else args.toTypedArray()

        readableDatabase.query(
            "registro_notificaciones",
            null,
            seleccion,
            argsArr,
            null,
            null,
            "timestamp DESC",
            lim.toString()
        ).use { c ->
            val idxClave = c.getColumnIndex("clave_notif")
            val idxConv = c.getColumnIndex("titulo_conversacion")
            val idxPers = c.getColumnIndex("personas")
            val idxChat = c.getColumnIndex("es_chat")
            val idxGrupo = c.getColumnIndex("es_grupo")
            val idxElim = c.getColumnIndex("eliminada")
            val idxMot = c.getColumnIndex("motivo_eliminacion")
            val idxWhen = c.getColumnIndex("fecha_when")
            while (c.moveToNext()) {
                lista.add(
                    RegistroNotificacion(
                        id = c.getLong(c.getColumnIndexOrThrow("id")),
                        timestamp = c.getLong(c.getColumnIndexOrThrow("timestamp")),
                        paquete = c.getString(c.getColumnIndexOrThrow("paquete")),
                        nombreApp = c.getString(c.getColumnIndexOrThrow("nombre_app")),
                        titulo = c.getString(c.getColumnIndexOrThrow("titulo")),
                        texto = c.getString(c.getColumnIndexOrThrow("texto")),
                        textoLargo = c.getString(c.getColumnIndexOrThrow("texto_largo")),
                        subTexto = c.getString(c.getColumnIndexOrThrow("sub_texto")),
                        canal = c.getString(c.getColumnIndexOrThrow("canal")),
                        claveNotif = if (idxClave >= 0) c.getString(idxClave).orEmpty() else "",
                        tituloConversacion = if (idxConv >= 0) c.getString(idxConv).orEmpty() else "",
                        personas = if (idxPers >= 0) c.getString(idxPers).orEmpty() else "",
                        esChat = idxChat >= 0 && c.getInt(idxChat) == 1,
                        esGrupo = idxGrupo >= 0 && c.getInt(idxGrupo) == 1,
                        eliminada = idxElim >= 0 && c.getInt(idxElim) == 1,
                        motivoEliminacion = if (idxMot >= 0) c.getString(idxMot).orEmpty() else "",
                        fechaWhen = if (idxWhen >= 0) c.getLong(idxWhen) else 0L
                    )
                )
            }
        }
        return lista
    }

    fun contarNotificaciones(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM registro_notificaciones", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun contarResumenNotificaciones(): Triple<Int, Int, Int> {
        readableDatabase.rawQuery(
            "SELECT COUNT(*), SUM(CASE WHEN es_chat = 1 THEN 1 ELSE 0 END), SUM(CASE WHEN eliminada = 1 THEN 1 ELSE 0 END) FROM registro_notificaciones",
            null
        ).use { c ->
            if (c.moveToFirst()) {
                return Triple(c.getInt(0), c.getInt(1), c.getInt(2))
            }
        }
        return Triple(0, 0, 0)
    }

    fun estadisticasNotificacionesPorApp(limite: Int = 25): List<EstadisticaAppNotificacion> {
        val lista = mutableListOf<EstadisticaAppNotificacion>()
        readableDatabase.rawQuery(
            """
            SELECT paquete,
                   MAX(nombre_app) AS nombre_app,
                   COUNT(*) AS total,
                   SUM(CASE WHEN eliminada = 1 THEN 1 ELSE 0 END) AS eliminadas,
                   MAX(es_chat) AS es_chat
            FROM registro_notificaciones
            GROUP BY paquete
            ORDER BY total DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(limite.coerceIn(1, 100).toString())
        ).use { c ->
            while (c.moveToNext()) {
                lista.add(
                    EstadisticaAppNotificacion(
                        paquete = c.getString(0),
                        nombreApp = c.getString(1).orEmpty().ifBlank { c.getString(0) },
                        total = c.getInt(2),
                        eliminadas = c.getInt(3),
                        esChat = c.getInt(4) == 1
                    )
                )
            }
        }
        return lista
    }

    fun listarConfigsAppsNotificaciones(): List<ConfigAppNotificacion> {
        val lista = mutableListOf<ConfigAppNotificacion>()
        readableDatabase.rawQuery(
            """
            SELECT a.paquete,
                   a.nombre_app,
                   a.en_lista_negra,
                   a.es_chat,
                   a.ultima_vez,
                   COALESCE(n.total, 0) AS total
            FROM notif_apps_config a
            LEFT JOIN (
                SELECT paquete, COUNT(*) AS total
                FROM registro_notificaciones
                GROUP BY paquete
            ) n ON n.paquete = a.paquete
            ORDER BY total DESC, a.ultima_vez DESC
            LIMIT 100
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                lista.add(
                    ConfigAppNotificacion(
                        paquete = c.getString(0),
                        nombreApp = c.getString(1).orEmpty().ifBlank { c.getString(0) },
                        enListaNegra = c.getInt(2) == 1,
                        esChat = c.getInt(3) == 1,
                        ultimaVez = c.getLong(4),
                        totalNotificaciones = c.getInt(5)
                    )
                )
            }
        }
        return lista
    }

    fun obtenerConfigAppNotificacion(paquete: String): ConfigAppNotificacion? {
        readableDatabase.query(
            "notif_apps_config",
            null,
            "paquete = ?",
            arrayOf(paquete.trim()),
            null,
            null,
            null,
            "1"
        ).use { c ->
            if (c.moveToFirst()) {
                return ConfigAppNotificacion(
                    paquete = c.getString(c.getColumnIndexOrThrow("paquete")),
                    nombreApp = c.getString(c.getColumnIndexOrThrow("nombre_app")),
                    enListaNegra = c.getInt(c.getColumnIndexOrThrow("en_lista_negra")) == 1,
                    esChat = c.getInt(c.getColumnIndexOrThrow("es_chat")) == 1,
                    ultimaVez = c.getLong(c.getColumnIndexOrThrow("ultima_vez"))
                )
            }
        }
        return null
    }

    fun guardarConfigAppNotificacion(
        paquete: String,
        nombreApp: String = "",
        enListaNegra: Boolean,
        esChat: Boolean
    ): ConfigAppNotificacion {
        val db = writableDatabase
        val paq = paquete.trim().take(160)
        val existente = obtenerConfigAppNotificacion(paq)
        val nombreFinal = nombreApp.trim().ifBlank { existente?.nombreApp ?: paq }.take(120)
        val ahora = System.currentTimeMillis()
        val cv = ContentValues().apply {
            put("paquete", paq)
            put("nombre_app", nombreFinal)
            put("en_lista_negra", if (enListaNegra) 1 else 0)
            put("es_chat", if (esChat) 1 else 0)
            put("ultima_vez", ahora)
        }
        db.insertWithOnConflict("notif_apps_config", null, cv, SQLiteDatabase.CONFLICT_REPLACE)

        // Propaga el ajuste de app de chat a las entradas ya existentes de ese paquete.
        val cvNotif = ContentValues().apply {
            put("es_chat", if (esChat) 1 else 0)
        }
        db.update("registro_notificaciones", cvNotif, "paquete = ?", arrayOf(paq))

        return ConfigAppNotificacion(
            paquete = paq,
            nombreApp = nombreFinal,
            enListaNegra = enListaNegra,
            esChat = esChat,
            ultimaVez = ahora
        )
    }

    fun limpiarNotificaciones(): Int {
        return writableDatabase.delete("registro_notificaciones", null, null)
    }

    private fun leerDispositivo(c: android.database.Cursor): DispositivoConfianza {
        val claveDescifrada = prefs.descifrarSecreto(c.getString(c.getColumnIndexOrThrow("clave_cifrada"))) ?: ""
        val idxRol = c.getColumnIndex("rol_remoto")
        val rol = if (idxRol >= 0) RolRemoto.desdeCodigo(c.getString(idxRol)) else RolRemoto.SERVIDOR
        val idxIpLocal = c.getColumnIndex("ip_local")
        val ipLocal = if (idxIpLocal >= 0) c.getString(idxIpLocal).orEmpty() else ""
        val idxRelayHost = c.getColumnIndex("relay_host")
        val relayHost = if (idxRelayHost >= 0) c.getString(idxRelayHost).orEmpty() else ""
        val idxRelayPuerto = c.getColumnIndex("relay_puerto")
        val relayPuerto = if (idxRelayPuerto >= 0) c.getInt(idxRelayPuerto) else 0
        val idxRelayToken = c.getColumnIndex("relay_token_cifrado")
        val relayToken = if (idxRelayToken >= 0) {
            prefs.descifrarSecreto(c.getString(idxRelayToken))?.trim().orEmpty()
        } else {
            ""
        }
        val idxRelayTls = c.getColumnIndex("relay_usar_tls")
        val relayUsarTls = if (idxRelayTls >= 0) c.getInt(idxRelayTls) == 1 else true
        val idxIpTailscale = c.getColumnIndex("ip_tailscale")
        val ipTailscale = if (idxIpTailscale >= 0) c.getString(idxIpTailscale).orEmpty() else ""
        return DispositivoConfianza(
            id = c.getLong(c.getColumnIndexOrThrow("id")),
            idDispositivo = c.getString(c.getColumnIndexOrThrow("id_dispositivo")),
            nombre = c.getString(c.getColumnIndexOrThrow("nombre")),
            ultimaIp = c.getString(c.getColumnIndexOrThrow("ultima_ip")),
            ipLocal = ipLocal,
            puerto = c.getInt(c.getColumnIndexOrThrow("puerto")),
            claveCompartidaBase64 = claveDescifrada,
            rolRemoto = rol,
            activo = c.getInt(c.getColumnIndexOrThrow("activo")) == 1,
            fechaVinculacion = c.getLong(c.getColumnIndexOrThrow("fecha_vinculacion")),
            ultimaConexion = c.getLong(c.getColumnIndexOrThrow("ultima_conexion")),
            relayHost = relayHost,
            relayPuerto = relayPuerto,
            relayToken = relayToken,
            relayUsarTls = relayUsarTls,
            ipTailscale = ipTailscale
        )
    }

    private fun leerCarpeta(c: android.database.Cursor): CarpetaSincronizacion {
        val idxDir = c.getColumnIndex("direccion_sync")
        val dir = if (idxDir >= 0) DireccionSync.desdeCodigo(c.getString(idxDir)) else DireccionSync.CLIENTE_A_SERVIDOR
        return CarpetaSincronizacion(
            id = c.getLong(c.getColumnIndexOrThrow("id")),
            uriArbol = c.getString(c.getColumnIndexOrThrow("uri_arbol")),
            nombreMostrar = c.getString(c.getColumnIndexOrThrow("nombre_mostrar")),
            carpetaRemota = c.getString(c.getColumnIndexOrThrow("carpeta_remota")),
            incluirSubcarpetas = c.getInt(c.getColumnIndexOrThrow("incluir_subcarpetas")) == 1,
            modoCaliente = c.getInt(c.getColumnIndexOrThrow("modo_caliente")) == 1,
            activa = c.getInt(c.getColumnIndexOrThrow("activa")) == 1,
            direccionSync = dir,
            ultimaSincronizacion = c.getLong(c.getColumnIndexOrThrow("ultima_sincronizacion")),
            archivosSubidos = c.getInt(c.getColumnIndexOrThrow("archivos_subidos")),
            estadoUltimo = c.getString(c.getColumnIndexOrThrow("estado_ultimo"))
        )
    }

    companion object {
        private const val NOMBRE_BD = "sigilo.db"
        private const val VERSION_BD = 6

        @Volatile
        private var instancia: BaseDatosSync? = null

        fun obtener(context: Context): BaseDatosSync {
            return instancia ?: synchronized(this) {
                instancia ?: BaseDatosSync(context.applicationContext).also { instancia = it }
            }
        }
    }
}
