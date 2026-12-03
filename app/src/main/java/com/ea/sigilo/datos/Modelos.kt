package com.ea.sigilo.datos

/**
 * Rol local fijado por el APK instalado (Sigilo Cliente o Sigilo Servidor).
 */
enum class RolLocal(val codigo: String, val etiqueta: String) {
    NO_DEFINIDO("NO_DEFINIDO", "Sin definir"),
    CLIENTE("CLIENTE", "Cliente"),
    SERVIDOR("SERVIDOR", "Servidor");

    companion object {
        fun desdeCodigo(codigo: String?): RolLocal {
            return entries.firstOrNull { it.codigo == codigo } ?: NO_DEFINIDO
        }
    }
}

/**
 * Rol del dispositivo remoto dentro de la relación de confianza:
 * - En el APK Servidor, cada par vinculado es un CLIENTE.
 * - En el APK Cliente, cada par vinculado es un SERVIDOR.
 */
enum class RolRemoto(val codigo: String, val etiqueta: String) {
    CLIENTE("CLIENTE", "Cliente"),
    SERVIDOR("SERVIDOR", "Servidor");

    companion object {
        fun desdeCodigo(codigo: String?): RolRemoto {
            return entries.firstOrNull { it.codigo == codigo } ?: SERVIDOR
        }
    }
}

/**
 * Dirección de sincronización de una carpeta.
 * Por defecto en el Cliente es CLIENTE_A_SERVIDOR; SERVIDOR_A_CLIENTE y BIDIRECCIONAL
 * solo pueden establecerse desde el Servidor.
 */
enum class DireccionSync(val codigo: String, val etiqueta: String) {
    CLIENTE_A_SERVIDOR("CLIENTE_A_SERVIDOR", "Cliente → Servidor"),
    SERVIDOR_A_CLIENTE("SERVIDOR_A_CLIENTE", "Servidor → Cliente"),
    BIDIRECCIONAL("BIDIRECCIONAL", "Bidireccional");

    companion object {
        fun desdeCodigo(codigo: String?): DireccionSync {
            return entries.firstOrNull { it.codigo == codigo } ?: CLIENTE_A_SERVIDOR
        }
    }
}

/**
 * Carpeta local configurada para sincronizar.
 * [uriArbol] puede ser un URI SAF (content://...) o una ruta local directa (path:DCIM/Camera).
 */
data class CarpetaSincronizacion(
    val id: Long = 0L,
    val uriArbol: String,
    val nombreMostrar: String,
    val carpetaRemota: String,
    val incluirSubcarpetas: Boolean = true,
    val modoCaliente: Boolean = true,
    val activa: Boolean = true,
    val direccionSync: DireccionSync = DireccionSync.CLIENTE_A_SERVIDOR,
    val ultimaSincronizacion: Long = 0L,
    val archivosSubidos: Int = 0,
    val estadoUltimo: String = "Sin sincronizar"
)

/**
 * Modo de transporte de red elegido por el usuario:
 * - TAILSCALE (predeterminado): conexión cifrada mediante la red Tailscale (tsnet embebido en Cliente, app oficial en Servidor).
 * - LOCAL: conexión directa por red Wi-Fi local con descubrimiento automático del Servidor.
 */
enum class ModoConexion(val codigo: String, val etiqueta: String) {
    TAILSCALE("TAILSCALE", "Tailscale"),
    LOCAL("LOCAL", "Wi-Fi local");

    companion object {
        fun desdeCodigo(codigo: String?): ModoConexion {
            return entries.firstOrNull { it.codigo == codigo } ?: TAILSCALE
        }
    }
}

/**
 * Dispositivo visible dentro de la red Tailscale (tailnet) del usuario.
 */
data class PeerTailscale(
    val nombre: String,
    val dnsName: String,
    val ip: String,
    val enLinea: Boolean,
    val os: String
)

/**
 * Servidor Sigilo descubierto automáticamente en la red local (LAN / Wi-Fi).
 */
data class ServidorDescubiertoLocal(
    val idDispositivo: String,
    val nombre: String,
    val ipLocal: String,
    val puerto: Int,
    val vistoEnMs: Long = System.currentTimeMillis()
)

/**
 * Dispositivo Sigilo con relación de confianza establecida por Internet, red local o Relay.
 * Para el Cliente, [ultimaIp] almacena la IP pública o dominio del Servidor, [ipLocal] su IP en LAN,
 * [puerto] su puerto TCP y los campos [relayHost]/[relayPuerto]/[relayToken]/[relayUsarTls]
 * su puente Relay opcional.
 * Para el Servidor, [ultimaIp] guarda la última IP desde la que conectó el túnel del Cliente.
 */
data class DispositivoConfianza(
    val id: Long = 0L,
    val idDispositivo: String,
    val nombre: String,
    val ultimaIp: String,
    val ipLocal: String = "",
    val puerto: Int,
    val claveCompartidaBase64: String,
    val rolRemoto: RolRemoto = RolRemoto.SERVIDOR,
    val activo: Boolean = true,
    val fechaVinculacion: Long = System.currentTimeMillis(),
    val ultimaConexion: Long = 0L,
    val relayHost: String = "",
    val relayPuerto: Int = 0,
    val relayToken: String = "",
    val relayUsarTls: Boolean = true,
    val ipTailscale: String = ""
)

/**
 * Elemento de un directorio remoto explorado desde el Servidor en un Cliente vinculado.
 */
data class EntradaRemota(
    val nombre: String,
    val rutaRelativa: String,
    val esDirectorio: Boolean,
    val tamano: Long,
    val ultimaModificacion: Long,
    val mimeType: String,
    val estaSincronizada: Boolean = false
) {
    val esImagen: Boolean get() = !esDirectorio && mimeType.startsWith("image/")
    val esVideo: Boolean get() = !esDirectorio && mimeType.startsWith("video/")
    val esMultimedia: Boolean get() = esImagen || esVideo
    val esTexto: Boolean get() = !esDirectorio && esArchivoTexto(nombre, mimeType)
    val esVisualizable: Boolean get() = esMultimedia || esTexto

    companion object {
        private val EXTENSIONES_TEXTO = setOf(
            "txt", "md", "markdown", "log", "json", "xml", "csv", "tsv",
            "ini", "cfg", "conf", "yml", "yaml", "toml", "properties", "env",
            "kt", "kts", "java", "py", "js", "ts", "jsx", "tsx", "html", "htm",
            "css", "scss", "sh", "bash", "bat", "sql", "c", "cpp", "h", "hpp",
            "go", "rs", "rb", "php", "gradle", "gitignore"
        )

        fun esArchivoTexto(nombre: String, mimeType: String): Boolean {
            val mime = mimeType.lowercase()
            if (mime.startsWith("text/") ||
                mime == "application/json" ||
                mime == "application/xml" ||
                mime == "application/javascript" ||
                mime == "application/x-sh"
            ) {
                return true
            }
            val ext = nombre.substringAfterLast('.', "").lowercase()
            return ext.isNotEmpty() && EXTENSIONES_TEXTO.contains(ext)
        }
    }
}

/**
 * Resumen de una carpeta sincronizada en un Cliente, consultada y gestionada por el Servidor.
 */
data class CarpetaRemotaCliente(
    val id: Long,
    val rutaLocal: String,
    val nombreMostrar: String,
    val carpetaRemota: String,
    val direccionSync: DireccionSync,
    val modoCaliente: Boolean,
    val activa: Boolean,
    val archivosSubidos: Int,
    val estadoUltimo: String,
    val incluirSubcarpetas: Boolean = true,
    val ultimaSincronizacion: Long = 0L
)

/**
 * Estado persistido de cada archivo sincronizado hacia/desde un dispositivo de confianza.
 */
data class RegistroArchivo(
    val id: Long = 0L,
    val carpetaId: Long,
    val idDispositivoDestino: String,
    val uriDocumento: String,
    val rutaRelativa: String,
    val nombre: String,
    val tamano: Long,
    val ultimaModificacion: Long,
    val fechaSubida: Long,
    val estado: String = "OK"
)

/**
 * Evento registrado en el historial visible dentro de la app.
 */
data class RegistroEvento(
    val id: Long = 0L,
    val timestamp: Long,
    val tipo: String,
    val mensaje: String
)

/**
 * Notificación capturada localmente en Sigilo Cliente mediante NotificationListenerService.
 */
data class RegistroNotificacion(
    val id: Long = 0L,
    val timestamp: Long,
    val paquete: String,
    val nombreApp: String,
    val titulo: String,
    val texto: String,
    val textoLargo: String = "",
    val subTexto: String = "",
    val canal: String = "",
    val claveNotif: String = "",
    val tituloConversacion: String = "",
    val personas: String = "",
    val esChat: Boolean = false,
    val esGrupo: Boolean = false,
    val eliminada: Boolean = false,
    val motivoEliminacion: String = "",
    val fechaWhen: Long = 0L
)

/**
 * Configuración por aplicación en el registro de notificaciones del Cliente
 * (controlable remotamente desde Sigilo Servidor).
 */
data class ConfigAppNotificacion(
    val paquete: String,
    val nombreApp: String,
    val enListaNegra: Boolean = false,
    val esChat: Boolean = false,
    val totalNotificaciones: Int = 0,
    val ultimaVez: Long = 0L
)

/**
 * Estadística agregada de notificaciones por aplicación.
 */
data class EstadisticaAppNotificacion(
    val paquete: String,
    val nombreApp: String,
    val total: Int,
    val eliminadas: Int = 0,
    val esChat: Boolean = false
)

/**
 * Respuesta remota del Cliente al consultar su registro de notificaciones desde el Servidor.
 */
data class ResultadoNotificacionesRemotas(
    val permisoConcedido: Boolean,
    val total: Int,
    val totalChats: Int = 0,
    val totalEliminadas: Int = 0,
    val notificaciones: List<RegistroNotificacion>,
    val estadisticas: List<EstadisticaAppNotificacion> = emptyList(),
    val apps: List<ConfigAppNotificacion> = emptyList()
)

/**
 * Estado en tiempo real de la sincronización activa para la barra de progreso y cancelación.
 */
data class ProgresoSincronizacion(
    val enCurso: Boolean = false,
    val indeterminado: Boolean = true,
    val porcentaje: Int = 0,
    val procesados: Int = 0,
    val totalArchivos: Int = 0,
    val archivoActual: String = "",
    val detalle: String = "",
    val cancelando: Boolean = false
)

/**
 * Resumen de una ejecución de sincronización por Internet.
 */
data class ResultadoSincronizacion(
    val subidos: Int = 0,
    val actualizados: Int = 0,
    val omitidos: Int = 0,
    val errores: Int = 0,
    val mensaje: String = "",
    val cancelado: Boolean = false
) {
    val totalCambios: Int get() = subidos + actualizados
}
