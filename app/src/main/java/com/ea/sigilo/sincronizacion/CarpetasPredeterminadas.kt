package com.ea.sigilo.sincronizacion

import android.content.Context
import com.ea.sigilo.BuildConfig
import com.ea.sigilo.datos.BaseDatosSync
import com.ea.sigilo.datos.CarpetaSincronizacion
import com.ea.sigilo.datos.PreferenciasSeguras

/**
 * Carpetas de WhatsApp y WhatsApp Business que Sigilo Cliente ofrece de forma predeterminada.
 *
 * En un mismo teléfono puede haber WhatsApp normal, WhatsApp Business o los dos, así que
 * antes de registrarlas se comprueba que la carpeta exista de verdad en el almacenamiento:
 * solo las que existen llegan a la interfaz y a la sincronización.
 *
 * Se usan rutas locales directas (prefijo «path:») porque el sistema no permite obtener un
 * permiso SAF duradero de una carpeta sin que el usuario la elija a mano; el Cliente ya
 * funciona con «Acceso a todos los archivos», que es lo que hace legible /Android/media.
 */
object CarpetasPredeterminadas {

    data class Plantilla(
        val rutaRelativa: String,
        val nombreMostrar: String,
        val carpetaRemota: String
    )

    val PLANTILLAS: List<Plantilla> = listOf(
        Plantilla(
            rutaRelativa = "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images/Sent",
            nombreMostrar = "WhatsApp · Imágenes enviadas",
            carpetaRemota = "WhatsApp Images"
        ),
        Plantilla(
            rutaRelativa = "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Video/Sent",
            nombreMostrar = "WhatsApp · Vídeos enviados",
            carpetaRemota = "WhatsApp Video"
        ),
        Plantilla(
            rutaRelativa = "Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Business Images/Sent",
            nombreMostrar = "WhatsApp Business · Imágenes enviadas",
            carpetaRemota = "WhatsApp Business Images"
        ),
        Plantilla(
            rutaRelativa = "Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Business Video/Sent",
            nombreMostrar = "WhatsApp Business · Vídeos enviados",
            carpetaRemota = "WhatsApp Business Video"
        )
    )

    /** Identificador interno (uri_arbol) de una plantilla. */
    fun identificador(plantilla: Plantilla): String =
        ExploradorSaf.crearIdentificadorRutaLocal(plantilla.rutaRelativa)

    /** True si [uriArbol] corresponde a alguna de las carpetas predeterminadas. */
    fun esPredeterminada(uriArbol: String): Boolean =
        PLANTILLAS.any { identificador(it).equals(uriArbol.trim(), ignoreCase = true) }

    /** True si la carpeta de la plantilla existe y es legible ahora mismo en este dispositivo. */
    fun existe(plantilla: Plantilla): Boolean {
        val rutaRelativa = ExploradorSaf.extraerRutaRelativaSiExiste(identificador(plantilla)) ?: return false
        val dir = ExploradorSaf.resolverArchivoEnAlmacenamientoONull(rutaRelativa) ?: return false
        if (!dir.exists() || !dir.isDirectory) return false
        // list() devuelve null cuando no hay permiso de lectura: sin acceso no se ofrece la carpeta.
        return dir.list() != null
    }

    /** Plantillas presentes en el dispositivo, sin tocar la base de datos. */
    fun disponibles(): List<Plantilla> = PLANTILLAS.filter { existe(it) }

    /**
     * Registra las carpetas predeterminadas que existan y aún no estén dadas de alta.
     * Las que el usuario quitó a mano no vuelven a aparecer.
     *
     * @return plantillas recién registradas.
     */
    fun sembrar(context: Context): List<Plantilla> {
        if (BuildConfig.ES_SERVIDOR) return emptyList()
        val app = context.applicationContext
        val prefs = PreferenciasSeguras(app)
        val db = BaseDatosSync.obtener(app)
        val nuevas = mutableListOf<Plantilla>()

        for (plantilla in PLANTILLAS) {
            val uriArbol = identificador(plantilla)
            if (prefs.estaDescartadaRutaPredeterminada(uriArbol)) continue
            if (db.obtenerCarpetaPorUri(uriArbol) != null) continue
            if (!existe(plantilla)) continue
            try {
                db.insertarOActualizarCarpeta(
                    CarpetaSincronizacion(
                        uriArbol = uriArbol,
                        nombreMostrar = plantilla.nombreMostrar,
                        carpetaRemota = plantilla.carpetaRemota,
                        incluirSubcarpetas = true,
                        modoCaliente = true,
                        activa = true
                    )
                )
                db.registrarEvento(
                    "CARPETA",
                    "Carpeta predeterminada «${plantilla.nombreMostrar}» detectada y activada."
                )
                nuevas.add(plantilla)
            } catch (_: Exception) {
                // Si la ruta cambia de forma entre la comprobación y el alta, se ignora esa plantilla.
            }
        }
        if (nuevas.isNotEmpty()) {
            MotorSincronizacion.notificarCambiosUi(app)
        }
        return nuevas
    }

    /**
     * Marca una carpeta predeterminada como descartada para que no se vuelva a sembrar
     * cuando el usuario la quita desde la lista.
     */
    fun descartarSiEsPredeterminada(context: Context, uriArbol: String) {
        if (!esPredeterminada(uriArbol)) return
        PreferenciasSeguras(context.applicationContext)
            .descartarRutaPredeterminada(uriArbol.trim())
    }

    /**
     * Olvida los descartes del usuario y vuelve a dar de alta las carpetas disponibles.
     * Es lo que hace el botón «Añadir carpetas de WhatsApp de nuevo».
     */
    fun readmitirTodas(context: Context): List<Plantilla> {
        if (BuildConfig.ES_SERVIDOR) return emptyList()
        val app = context.applicationContext
        PreferenciasSeguras(app).readmitirRutasPredeterminadas()
        return sembrar(app)
    }
}
