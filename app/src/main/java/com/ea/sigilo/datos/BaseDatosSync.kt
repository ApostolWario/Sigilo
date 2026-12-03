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
                canal TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_notif_fecha ON registro_notificaciones(timestamp DESC)")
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
        timestamp: Long = System.currentTimeMillis()
    ): Boolean {
        val db = writableDatabase
        val paq = paquete.trim().take(160)
        val app = nombreApp.trim().ifBlank { paq }.take(120)
        val tit = titulo.trim().take(300)
        val txt = texto.trim().take(1500)
        val largo = textoLargo.trim().take(3000)
        val sub = subTexto.trim().take(300)
        val can = canal.trim().take(120)

        // Evita duplicados inmediatos emitidos en ráfaga por apps de mensajería (ventana de 10 s).
        val ventanaMin = timestamp - 10_000L
        db.query(
            "registro_notificaciones",
            arrayOf("id"),
            "paquete = ? AND titulo = ? AND texto = ? AND texto_largo = ? AND timestamp >= ?",
            arrayOf(paq, tit, txt, largo, ventanaMin.toString()),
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
        }
        db.insert("registro_notificaciones", null, cv)

        // Poda automática: conserva últimos 14 días y máximo 1000 registros.
        val corte14d = timestamp - (14L * 24L * 60L * 60L * 1000L)
        db.execSQL(
            """
            DELETE FROM registro_notificaciones
            WHERE timestamp < ?
               OR id NOT IN (
                   SELECT id FROM registro_notificaciones ORDER BY timestamp DESC LIMIT 1000
               )
            """.trimIndent(),
            arrayOf(corte14d)
        )
        return true
    }

    fun listarNotificaciones(
        limite: Int = 300,
        busqueda: String = ""
    ): List<RegistroNotificacion> {
        val lista = mutableListOf<RegistroNotificacion>()
        val lim = limite.coerceIn(1, 500)
        val q = busqueda.trim()
        val seleccion: String?
        val args: Array<String>?
        if (q.isEmpty()) {
            seleccion = null
            args = null
        } else {
            val patron = "%$q%"
            seleccion = "nombre_app LIKE ? OR paquete LIKE ? OR titulo LIKE ? OR texto LIKE ? OR texto_largo LIKE ?"
            args = arrayOf(patron, patron, patron, patron, patron)
        }
        readableDatabase.query(
            "registro_notificaciones",
            null,
            seleccion,
            args,
            null,
            null,
            "timestamp DESC",
            lim.toString()
        ).use { c ->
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
                        canal = c.getString(c.getColumnIndexOrThrow("canal"))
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
        private const val VERSION_BD = 5

        @Volatile
        private var instancia: BaseDatosSync? = null

        fun obtener(context: Context): BaseDatosSync {
            return instancia ?: synchronized(this) {
                instancia ?: BaseDatosSync(context.applicationContext).also { instancia = it }
            }
        }
    }
}
