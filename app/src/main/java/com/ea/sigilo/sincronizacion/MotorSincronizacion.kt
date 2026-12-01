package com.ea.sigilo.sincronizacion

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import com.ea.sigilo.BuildConfig
import com.ea.sigilo.datos.BaseDatosSync
import com.ea.sigilo.datos.CarpetaSincronizacion
import com.ea.sigilo.datos.DireccionSync
import com.ea.sigilo.datos.DispositivoConfianza
import com.ea.sigilo.datos.PreferenciasSeguras
import com.ea.sigilo.datos.ProgresoSincronizacion
import com.ea.sigilo.datos.RegistroArchivo
import com.ea.sigilo.datos.ResultadoSincronizacion
import com.ea.sigilo.red.ClienteSigilo
import com.ea.sigilo.red.ProtocoloWan
import com.ea.sigilo.red.ServidorSigilo
import com.ea.sigilo.red.TransferenciaCanceladaException
import com.ea.sigilo.widget.WidgetAcceso
import com.ea.sigilo.widget.WidgetServidorHosts
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Instantánea del estado de sincronización de un Cliente para consultas GET_SYNC_STATUS del Servidor.
 */
data class InstantaneaSyncRemota(
    val enCurso: Boolean,
    val indeterminado: Boolean,
    val porcentaje: Int,
    val procesados: Int,
    val totalArchivos: Int,
    val archivoActual: String,
    val detalle: String,
    val cancelando: Boolean,
    val sesionId: Long,
    val ultimoResumen: String,
    val ultimosSubidos: Int,
    val ultimosActualizados: Int,
    val ultimosErrores: Int,
    val ultimoCancelado: Boolean
)

/**
 * Motor central de sincronización directa por Internet (Cliente/Servidor):
 * - En APK Cliente: sube carpetas CLIENTE_A_SERVIDOR o BIDIRECCIONAL directamente a la IP pública y puerto del Servidor.
 * - En APK Servidor: dispara sincronizaciones y empuja carpetas SERVIDOR_A_CLIENTE / BIDIRECCIONAL a través
 *   del túnel inverso persistente y canales de datos bajo demanda de cada Cliente conectado.
 */
object MotorSincronizacion {

    const val ACCION_ACTUALIZAR_UI = "com.ea.sigilo.ACCION_ACTUALIZAR_UI"
    const val ACCION_PROGRESO_SYNC = "com.ea.sigilo.ACCION_PROGRESO_SYNC"

    private const val INTERVALO_MIN_BROADCAST_MS = 180L
    private const val INTERVALO_SONDEO_REMOTO_MS = 600L
    private const val MAX_FALLOS_SONDEO_CONSECUTIVOS = 5
    private const val LIMPIEZA_PASIVA_INACTIVIDAD_MS = 2_600L

    private val enEjecucion = AtomicBoolean(false)
    private val cancelacionSolicitada = AtomicBoolean(false)
    private val sesionRemotaActual = AtomicLong(0L)
    private val ejecutorSyncRemota = Executors.newSingleThreadExecutor()
    private val ejecutorCancelacionRemota = Executors.newSingleThreadExecutor()
    private val programadorPasivo = Executors.newSingleThreadScheduledExecutor()

    @Volatile
    var progresoActual: ProgresoSincronizacion = ProgresoSincronizacion()
        private set

    @Volatile
    private var ultimoBroadcastProgresoMs: Long = 0L

    @Volatile
    private var ultimoResultadoCliente: ResultadoSincronizacion = ResultadoSincronizacion()

    @Volatile
    private var clienteRemotoActivo: DispositivoConfianza? = null

    @Volatile
    private var nombreClientePasivoActivo: String = ""

    @Volatile
    private var tareaLimpiezaPasiva: ScheduledFuture<*>? = null

    fun estaSincronizando(): Boolean = enEjecucion.get()

    fun solicitarCancelacion(context: Context) {
        val appCtx = context.applicationContext
        if (enEjecucion.get()) {
            cancelacionSolicitada.set(true)
            emitirProgreso(
                appCtx,
                progresoActual.copy(
                    enCurso = true,
                    cancelando = true,
                    detalle = "Cancelando sincronización…"
                ),
                forzar = true
            )
            ClienteSigilo.cancelarTransferenciaActiva()
            val remoto = clienteRemotoActivo
            if (remoto != null) {
                ejecutorCancelacionRemota.execute {
                    try {
                        ClienteSigilo.cancelarSyncEnCliente(appCtx, remoto)
                    } catch (_: Exception) {
                    }
                }
            }
            return
        }

        if (progresoActual.enCurso && nombreClientePasivoActivo.isNotBlank()) {
            val nombreObjetivo = nombreClientePasivoActivo
            emitirProgreso(
                appCtx,
                progresoActual.copy(
                    enCurso = true,
                    cancelando = true,
                    detalle = "Cancelando recepción de $nombreObjetivo…"
                ),
                forzar = true
            )
            ejecutorCancelacionRemota.execute {
                try {
                    val peer = BaseDatosSync.obtener(appCtx)
                        .listarClientesActivos()
                        .firstOrNull { it.nombre == nombreObjetivo }
                    if (peer != null) {
                        ClienteSigilo.cancelarSyncEnCliente(appCtx, peer)
                    }
                } catch (_: Exception) {
                } finally {
                    limpiarRecepcionPasiva(appCtx)
                }
            }
        }
    }

    fun iniciarSyncHaciaServidorEnFondo(
        context: Context,
        idServidor: String,
        origen: String
    ): Pair<Boolean, Long> {
        if (!enEjecucion.compareAndSet(false, true)) {
            return false to sesionRemotaActual.get()
        }
        val appCtx = context.applicationContext
        val sid = sesionRemotaActual.incrementAndGet()
        cancelacionSolicitada.set(false)
        cancelarLimpiezaPasiva()
        emitirProgreso(
            appCtx,
            ProgresoSincronizacion(
                enCurso = true,
                indeterminado = true,
                detalle = "Iniciando sincronización solicitada por el Servidor…"
            ),
            forzar = true
        )

        ejecutorSyncRemota.execute {
            try {
                val db = BaseDatosSync.obtener(appCtx)
                val carpetas = db.listarCarpetasActivas()
                val servidor = db.obtenerDispositivoPorIdRemoto(idServidor)
                    ?: db.listarServidoresActivos().firstOrNull()

                val resultado = when {
                    servidor == null -> ResultadoSincronizacion(
                        errores = 1,
                        mensaje = "Servidor solicitante no encontrado en el Cliente."
                    )
                    carpetas.isEmpty() -> ResultadoSincronizacion(
                        mensaje = "El Cliente no tiene carpetas activas configuradas."
                    )
                    else -> ejecutarClienteAServidor(
                        context = appCtx,
                        carpetas = carpetas,
                        servidores = listOf(servidor),
                        origen = origen,
                        ignorarRestricciones = true,
                        yaAdquirioBloqueo = true
                    )
                }
                ultimoResultadoCliente = resultado
            } catch (e: Exception) {
                ultimoResultadoCliente = ResultadoSincronizacion(
                    errores = 1,
                    mensaje = e.message ?: "Error al ejecutar sincronización remota."
                )
            } finally {
                if (enEjecucion.get()) {
                    finalizarProgreso(appCtx)
                }
            }
        }
        return true to sid
    }

    fun obtenerInstantaneaSyncRemota(): InstantaneaSyncRemota {
        val p = progresoActual
        val res = ultimoResultadoCliente
        val activa = enEjecucion.get() || p.enCurso
        return InstantaneaSyncRemota(
            enCurso = activa,
            indeterminado = p.indeterminado,
            porcentaje = p.porcentaje,
            procesados = p.procesados,
            totalArchivos = p.totalArchivos,
            archivoActual = p.archivoActual,
            detalle = p.detalle,
            cancelando = p.cancelando,
            sesionId = sesionRemotaActual.get(),
            ultimoResumen = res.mensaje,
            ultimosSubidos = res.subidos,
            ultimosActualizados = res.actualizados,
            ultimosErrores = res.errores,
            ultimoCancelado = res.cancelado
        )
    }

    fun notificarRecepcionPasiva(
        context: Context,
        nombreCliente: String,
        carpetaRemota: String,
        nombreArchivo: String,
        indiceArchivo: Int,
        totalArchivos: Int,
        bytesRecibidosArchivo: Long,
        tamanoArchivo: Long
    ) {
        if (enEjecucion.get()) return
        val appCtx = context.applicationContext
        nombreClientePasivoActivo = nombreCliente

        val indeterminado: Boolean
        val porcentaje: Int
        val procesados: Int
        if (totalArchivos > 0 && indiceArchivo > 0) {
            indeterminado = false
            val completadosPrevios = (indiceArchivo - 1).coerceIn(0, totalArchivos)
            val fraccionActual = if (tamanoArchivo > 0L) {
                (bytesRecibidosArchivo.coerceIn(0L, tamanoArchivo).toDouble() / tamanoArchivo.toDouble())
            } else {
                0.0
            }
            porcentaje = (((completadosPrevios + fraccionActual) * 100.0) / totalArchivos.toDouble())
                .toInt()
                .coerceIn(0, 100)
            procesados = completadosPrevios
        } else if (tamanoArchivo > 0L) {
            indeterminado = false
            porcentaje = ((bytesRecibidosArchivo.coerceIn(0L, tamanoArchivo) * 100L) / tamanoArchivo)
                .toInt()
                .coerceIn(0, 100)
            procesados = 0
        } else {
            indeterminado = true
            porcentaje = 0
            procesados = 0
        }

        emitirProgreso(
            appCtx,
            ProgresoSincronizacion(
                enCurso = true,
                indeterminado = indeterminado,
                porcentaje = porcentaje,
                procesados = procesados,
                totalArchivos = totalArchivos.coerceAtLeast(0),
                archivoActual = nombreArchivo,
                detalle = "Recibiendo de $nombreCliente ($carpetaRemota)",
                cancelando = false
            ),
            forzar = bytesRecibidosArchivo == 0L
        )
        reprogramarLimpiezaPasiva(appCtx, LIMPIEZA_PASIVA_INACTIVIDAD_MS)
    }

    fun notificarFinArchivoRecepcionPasiva(
        context: Context,
        nombreCliente: String,
        carpetaRemota: String,
        nombreArchivo: String,
        indiceArchivo: Int,
        totalArchivos: Int
    ) {
        if (enEjecucion.get()) return
        val appCtx = context.applicationContext
        val esUltimo = totalArchivos > 0 && indiceArchivo >= totalArchivos
        if (totalArchivos > 0 && indiceArchivo > 0) {
            val hechos = indiceArchivo.coerceIn(0, totalArchivos)
            emitirProgreso(
                appCtx,
                ProgresoSincronizacion(
                    enCurso = true,
                    indeterminado = false,
                    porcentaje = ((hechos * 100) / totalArchivos).coerceIn(0, 100),
                    procesados = hechos,
                    totalArchivos = totalArchivos,
                    archivoActual = nombreArchivo,
                    detalle = if (esUltimo) {
                        "Recepción completada desde $nombreCliente"
                    } else {
                        "Recibiendo de $nombreCliente ($carpetaRemota)"
                    },
                    cancelando = false
                ),
                forzar = true
            )
        }
        reprogramarLimpiezaPasiva(appCtx, if (esUltimo) 700L else LIMPIEZA_PASIVA_INACTIVIDAD_MS)
    }

    private fun reprogramarLimpiezaPasiva(appCtx: Context, retrasoMs: Long) {
        cancelarLimpiezaPasiva()
        tareaLimpiezaPasiva = programadorPasivo.schedule({
            if (!enEjecucion.get()) {
                limpiarRecepcionPasiva(appCtx)
            }
        }, retrasoMs, TimeUnit.MILLISECONDS)
    }

    private fun cancelarLimpiezaPasiva() {
        try {
            tareaLimpiezaPasiva?.cancel(false)
        } catch (_: Exception) {
        }
        tareaLimpiezaPasiva = null
    }

    private fun limpiarRecepcionPasiva(appCtx: Context) {
        cancelarLimpiezaPasiva()
        nombreClientePasivoActivo = ""
        if (!enEjecucion.get()) {
            emitirProgreso(appCtx, ProgresoSincronizacion(enCurso = false), forzar = true)
            notificarCambiosUi(appCtx)
        }
    }

    fun sincronizarTodosDesdeServidor(
        context: Context,
        origen: String = "Servidor"
    ): ResultadoSincronizacion {
        val clientes = BaseDatosSync.obtener(context).listarClientesActivos()
        if (clientes.isEmpty()) {
            val msg = "No hay Clientes activos vinculados para sincronizar."
            return ResultadoSincronizacion(errores = 1, mensaje = msg)
        }
        return ejecutarSincronizacionDesdeServidor(context, clientes, origen)
    }

    fun sincronizarClienteDesdeServidor(
        context: Context,
        clienteBase: DispositivoConfianza,
        origen: String = "Servidor"
    ): ResultadoSincronizacion {
        val cli = BaseDatosSync.obtener(context).obtenerDispositivoPorIdRemoto(clienteBase.idDispositivo)
            ?: clienteBase
        return ejecutarSincronizacionDesdeServidor(context, listOf(cli), origen)
    }

    private fun ejecutarSincronizacionDesdeServidor(
        context: Context,
        clientes: List<DispositivoConfianza>,
        origen: String
    ): ResultadoSincronizacion {
        if (!enEjecucion.compareAndSet(false, true)) {
            return ResultadoSincronizacion(mensaje = "Ya hay una sincronización en curso.")
        }
        cancelacionSolicitada.set(false)
        cancelarLimpiezaPasiva()
        nombreClientePasivoActivo = ""

        val appCtx = context.applicationContext
        val prefs = PreferenciasSeguras(appCtx)
        val db = BaseDatosSync.obtener(appCtx)

        emitirProgreso(
            appCtx,
            ProgresoSincronizacion(
                enCurso = true,
                indeterminado = true,
                detalle = "Preparando sincronización con ${clientes.size} cliente(s)…"
            ),
            forzar = true
        )

        try {
            val fallo = comprobarRestricciones(appCtx, prefs, ignorarRestricciones = true)
            if (fallo != null) {
                return ResultadoSincronizacion(errores = 1, mensaje = fallo)
            }

            var totalRecibidos = 0
            var totalActualizados = 0
            var totalEnviados = 0
            var totalErrores = 0
            var clientesInalcanzables = 0
            var cancelado = false

            for (cliBase in clientes) {
                if (cancelacionSolicitada.get()) {
                    cancelado = true
                    break
                }
                val cli = db.obtenerDispositivoPorIdRemoto(cliBase.idDispositivo) ?: cliBase

                emitirProgreso(
                    appCtx,
                    ProgresoSincronizacion(
                        enCurso = true,
                        indeterminado = true,
                        detalle = "Conectando por túnel con ${cli.nombre}…",
                        cancelando = cancelacionSolicitada.get()
                    ),
                    forzar = true
                )

                var clienteAccesible = true
                clienteRemotoActivo = cli
                try {
                    val disparo = try {
                        ClienteSigilo.solicitarSincronizacionACliente(appCtx, cli)
                    } catch (e: Exception) {
                        clienteAccesible = false
                        clientesInalcanzables++
                        totalErrores++
                        val err = e.message ?: "sin túnel activo"
                        db.registrarEvento(
                            "AVISO",
                            "[$origen] ${cli.nombre} no respondió ($err). Comprueba que Sigilo Cliente esté en línea."
                        )
                        null
                    }

                    if (disparo != null) {
                        var fallosConsecutivos = 0
                        var cancelacionRemotaEnviada = false
                        while (true) {
                            if (cancelacionSolicitada.get() && !cancelacionRemotaEnviada) {
                                cancelacionRemotaEnviada = true
                                try {
                                    ClienteSigilo.cancelarSyncEnCliente(appCtx, cli)
                                } catch (_: Exception) {
                                }
                            }

                            val estado = try {
                                val st = ClienteSigilo.consultarEstadoSyncCliente(appCtx, cli)
                                fallosConsecutivos = 0
                                st
                            } catch (e: Exception) {
                                fallosConsecutivos++
                                if (fallosConsecutivos >= MAX_FALLOS_SONDEO_CONSECUTIVOS) {
                                    totalErrores++
                                    clienteAccesible = false
                                    db.registrarEvento(
                                        "ERROR",
                                        "[$origen] Se perdió el túnel con ${cli.nombre} al consultar el progreso: ${e.message ?: "red"}"
                                    )
                                    break
                                }
                                try {
                                    Thread.sleep(INTERVALO_SONDEO_REMOTO_MS)
                                } catch (_: InterruptedException) {
                                    break
                                }
                                continue
                            }

                            val detalleMostrar = if (estado.detalle.isNotBlank()) {
                                "Recibiendo de ${cli.nombre}: ${estado.detalle}"
                            } else {
                                "Recibiendo de ${cli.nombre}…"
                            }
                            emitirProgreso(
                                appCtx,
                                ProgresoSincronizacion(
                                    enCurso = true,
                                    indeterminado = estado.indeterminado,
                                    porcentaje = estado.porcentaje,
                                    procesados = estado.procesados,
                                    totalArchivos = estado.totalArchivos,
                                    archivoActual = estado.archivoActual,
                                    detalle = detalleMostrar,
                                    cancelando = cancelacionSolicitada.get() || estado.cancelando
                                ),
                                forzar = true
                            )

                            if (!estado.enCurso) {
                                totalRecibidos += estado.ultimosSubidos
                                totalActualizados += estado.ultimosActualizados
                                totalErrores += estado.ultimosErrores
                                if (estado.ultimoCancelado || cancelacionSolicitada.get()) {
                                    cancelado = true
                                }
                                break
                            }

                            try {
                                Thread.sleep(INTERVALO_SONDEO_REMOTO_MS)
                            } catch (_: InterruptedException) {
                                break
                            }
                        }
                    }
                } finally {
                    clienteRemotoActivo = null
                }

                if (cancelado || cancelacionSolicitada.get()) {
                    cancelado = true
                    break
                }

                if (clienteAccesible) {
                    val resPush = ejecutarEnvioServidorAClienteInterno(
                        appCtx = appCtx,
                        clienteBase = cli,
                        origen = origen,
                        ignorarRestricciones = true,
                        registrarResumenIndividual = false
                    )
                    totalEnviados += resPush.subidos
                    totalErrores += resPush.errores
                    if (resPush.cancelado) {
                        cancelado = true
                        break
                    }
                }
            }

            val transferidos = totalRecibidos + totalActualizados + totalEnviados
            val resumen = if (cancelado) {
                "Sincronización cancelada (recibidos: ${totalRecibidos + totalActualizados}, enviados: $totalEnviados)."
            } else {
                buildString {
                    if (totalRecibidos + totalActualizados > 0) {
                        append("Recibidos: ").append(totalRecibidos + totalActualizados)
                    }
                    if (totalEnviados > 0) {
                        if (isNotEmpty()) append(", ")
                        append("enviados: ").append(totalEnviados)
                    }
                    if (isEmpty() && totalErrores == 0) {
                        append("Todo al día")
                    }
                    if (clientesInalcanzables > 0) {
                        if (isNotEmpty()) append(" · ")
                        append("$clientesInalcanzables cliente(s) desconectado(s)")
                    } else if (totalErrores > 0) {
                        if (isNotEmpty()) append(" · ")
                        append("$totalErrores error(es)")
                    }
                }
            }

            prefs.ultimaSyncGlobal = System.currentTimeMillis()
            prefs.ultimoResumenGlobal = resumen
            val tipoFinal = when {
                cancelado -> "CANCELADO"
                totalErrores > 0 -> "AVISO"
                else -> "SYNC"
            }
            db.registrarEvento(tipoFinal, "[$origen] $resumen")
            notificarCambiosUi(appCtx)
            return ResultadoSincronizacion(
                subidos = transferidos,
                actualizados = totalActualizados,
                errores = totalErrores,
                mensaje = resumen,
                cancelado = cancelado
            )
        } catch (e: Exception) {
            val msg = e.message ?: "Error al sincronizar desde el Servidor."
            db.registrarEvento("ERROR", "[$origen] $msg")
            notificarCambiosUi(appCtx)
            return ResultadoSincronizacion(errores = 1, mensaje = msg)
        } finally {
            clienteRemotoActivo = null
            finalizarProgreso(appCtx)
        }
    }

    fun sincronizarTodas(
        context: Context,
        origen: String,
        ignorarRestricciones: Boolean = false
    ): ResultadoSincronizacion {
        val db = BaseDatosSync.obtener(context)
        if (BuildConfig.ES_SERVIDOR) {
            return sincronizarTodosDesdeServidor(context, origen)
        }

        val carpetas = db.listarCarpetasActivas()
        val servidores = db.listarServidoresActivos()
        if (servidores.isEmpty()) {
            val msg = "Vincula un Servidor Sigilo por IP pública y puerto antes de sincronizar."
            db.registrarEvento("AVISO", msg)
            return ResultadoSincronizacion(errores = 1, mensaje = msg)
        }
        if (carpetas.isEmpty()) {
            return ResultadoSincronizacion(mensaje = "No hay carpetas activas configuradas.")
        }
        return ejecutarClienteAServidor(context, carpetas, servidores, origen, ignorarRestricciones)
    }

    fun sincronizarCarpeta(
        context: Context,
        carpetaId: Long,
        origen: String = "Manual"
    ): ResultadoSincronizacion {
        val db = BaseDatosSync.obtener(context)
        val carpeta = db.obtenerCarpetaPorId(carpetaId)
            ?: return ResultadoSincronizacion(errores = 1, mensaje = "Carpeta no encontrada.")
        if (carpeta.direccionSync == DireccionSync.SERVIDOR_A_CLIENTE) {
            return ResultadoSincronizacion(
                mensaje = "Esta carpeta está en modo Servidor → Cliente (se sincroniza desde el Servidor)."
            )
        }
        val servidores = db.listarServidoresActivos()
        if (servidores.isEmpty()) {
            return ResultadoSincronizacion(errores = 1, mensaje = "No hay ningún Servidor vinculado.")
        }
        return ejecutarClienteAServidor(context, listOf(carpeta), servidores, origen, ignorarRestricciones = true)
    }

    fun sincronizarServidorHaciaCliente(
        context: Context,
        clienteBase: DispositivoConfianza,
        origen: String = "Servidor",
        ignorarRestricciones: Boolean = true
    ): ResultadoSincronizacion {
        if (!enEjecucion.compareAndSet(false, true)) {
            return ResultadoSincronizacion(mensaje = "Ya hay una sincronización en curso.")
        }
        cancelacionSolicitada.set(false)
        cancelarLimpiezaPasiva()
        val appCtx = context.applicationContext
        return try {
            ejecutarEnvioServidorAClienteInterno(
                appCtx = appCtx,
                clienteBase = clienteBase,
                origen = origen,
                ignorarRestricciones = ignorarRestricciones,
                registrarResumenIndividual = true
            )
        } finally {
            finalizarProgreso(appCtx)
        }
    }

    private fun ejecutarEnvioServidorAClienteInterno(
        appCtx: Context,
        clienteBase: DispositivoConfianza,
        origen: String,
        ignorarRestricciones: Boolean,
        registrarResumenIndividual: Boolean
    ): ResultadoSincronizacion {
        val prefs = PreferenciasSeguras(appCtx)
        val db = BaseDatosSync.obtener(appCtx)
        val filtro = FiltroExclusion.desdeTexto(prefs.patronesExcluidos, prefs.directoriosExcluidos)

        emitirProgreso(
            appCtx,
            ProgresoSincronizacion(
                enCurso = true,
                indeterminado = true,
                detalle = "Consultando carpetas de ${clienteBase.nombre}…",
                cancelando = cancelacionSolicitada.get()
            ),
            forzar = true
        )

        try {
            val fallo = comprobarRestricciones(appCtx, prefs, ignorarRestricciones)
            if (fallo != null) {
                return ResultadoSincronizacion(mensaje = fallo)
            }

            val cliente = db.obtenerDispositivoPorIdRemoto(clienteBase.idDispositivo) ?: clienteBase
            val carpetasRemotas = ClienteSigilo.listarCarpetasSyncDeCliente(appCtx, cliente)
                .filter {
                    it.activa && (
                        it.direccionSync == DireccionSync.SERVIDOR_A_CLIENTE ||
                            it.direccionSync == DireccionSync.BIDIRECCIONAL
                        )
                }

            if (carpetasRemotas.isEmpty()) {
                return ResultadoSincronizacion(
                    mensaje = "No hay carpetas en modo Servidor → Cliente o Bidireccional para ${cliente.nombre}."
                )
            }

            val tareasEnvio = mutableListOf<Pair<String, ArchivoLocalSaf>>()
            for (carpeta in carpetasRemotas) {
                if (cancelacionSolicitada.get()) break
                val archivosEnServidor = listarArchivosServidorParaCliente(
                    appCtx,
                    cliente.nombre,
                    carpeta.carpetaRemota,
                    filtro
                )
                for (a in archivosEnServidor) {
                    tareasEnvio.add(carpeta.carpetaRemota to a)
                }
            }

            val totalArchivos = tareasEnvio.size
            val totalBytes = tareasEnvio.sumOf { it.second.tamano.coerceAtLeast(1L) }
            var bytesPrevios = 0L
            var enviados = 0
            var errores = 0
            var cancelado = cancelacionSolicitada.get()

            for ((indice, par) in tareasEnvio.withIndex()) {
                if (cancelacionSolicitada.get()) {
                    cancelado = true
                    break
                }
                val (carpetaRemota, archivo) = par
                val tamArchivo = archivo.tamano.coerceAtLeast(1L)

                emitirProgreso(
                    appCtx,
                    ProgresoSincronizacion(
                        enCurso = true,
                        indeterminado = false,
                        porcentaje = calcularPorcentaje(bytesPrevios, totalBytes, indice, totalArchivos),
                        procesados = indice,
                        totalArchivos = totalArchivos,
                        archivoActual = archivo.nombre,
                        detalle = "Enviando a ${cliente.nombre} ($carpetaRemota)",
                        cancelando = cancelacionSolicitada.get()
                    ),
                    forzar = true
                )

                try {
                    ClienteSigilo.enviarArchivoACliente(
                        context = appCtx,
                        cliente = cliente,
                        carpetaRemota = carpetaRemota,
                        rutaRelativa = archivo.rutaRelativa,
                        mimeType = archivo.mimeType,
                        tamano = archivo.tamano,
                        ultimaModificacion = archivo.ultimaModificacion,
                        abrirEntrada = { ExploradorSaf.abrirEntradaArchivo(appCtx, archivo) },
                        estaCancelado = { cancelacionSolicitada.get() },
                        alAvanzarBytes = { bytesArchivo ->
                            emitirProgreso(
                                appCtx,
                                ProgresoSincronizacion(
                                    enCurso = true,
                                    indeterminado = false,
                                    porcentaje = calcularPorcentaje(
                                        bytesPrevios + bytesArchivo,
                                        totalBytes,
                                        indice,
                                        totalArchivos
                                    ),
                                    procesados = indice,
                                    totalArchivos = totalArchivos,
                                    archivoActual = archivo.nombre,
                                    detalle = "Enviando a ${cliente.nombre} ($carpetaRemota)",
                                    cancelando = cancelacionSolicitada.get()
                                ),
                                forzar = false
                            )
                        }
                    )
                    enviados++
                    bytesPrevios += tamArchivo
                    db.registrarEvento(
                        "ENVIADO",
                        "$carpetaRemota/${archivo.rutaRelativa} → ${cliente.nombre} (${formatearTamanoCorto(archivo.tamano)})"
                    )
                    notificarCambiosUi(appCtx)
                } catch (_: TransferenciaCanceladaException) {
                    cancelado = true
                    break
                } catch (e: Exception) {
                    errores++
                    bytesPrevios += tamArchivo
                    db.registrarEvento("ERROR", "Servidor → ${cliente.nombre} (${archivo.nombre}): ${e.message ?: "fallo"}")
                    if (e is java.net.ConnectException || e is java.net.SocketTimeoutException) break
                }
            }

            val msg = if (cancelado) {
                "Cancelado hacia ${cliente.nombre}: $enviados/$totalArchivos enviado(s)."
            } else {
                "Servidor → ${cliente.nombre}: $enviados archivo(s) enviados" +
                    if (errores > 0) ", $errores error(es)" else ""
            }
            if (registrarResumenIndividual) {
                prefs.ultimaSyncGlobal = System.currentTimeMillis()
                prefs.ultimoResumenGlobal = msg
                val tipoFinal = when {
                    cancelado -> "CANCELADO"
                    errores > 0 -> "AVISO"
                    else -> "SYNC"
                }
                db.registrarEvento(tipoFinal, "[$origen] $msg")
                notificarCambiosUi(appCtx)
            }
            return ResultadoSincronizacion(subidos = enviados, errores = errores, mensaje = msg, cancelado = cancelado)
        } catch (e: Exception) {
            val msg = e.message ?: "Error sincronizando hacia ${clienteBase.nombre}."
            db.registrarEvento("ERROR", "[$origen] $msg")
            notificarCambiosUi(appCtx)
            return ResultadoSincronizacion(errores = 1, mensaje = msg)
        }
    }

    private data class LotePendienteCarpeta(
        val carpeta: CarpetaSincronizacion,
        val totalArchivosLocales: Int,
        val enviosPorServidor: List<Triple<DispositivoConfianza, Map<String, RegistroArchivo>, List<ArchivoLocalSaf>>>
    )

    private fun ejecutarClienteAServidor(
        context: Context,
        carpetas: List<CarpetaSincronizacion>,
        servidores: List<DispositivoConfianza>,
        origen: String,
        ignorarRestricciones: Boolean,
        yaAdquirioBloqueo: Boolean = false
    ): ResultadoSincronizacion {
        if (!yaAdquirioBloqueo) {
            if (!enEjecucion.compareAndSet(false, true)) {
                return ResultadoSincronizacion(mensaje = "Ya hay una sincronización en curso.")
            }
            cancelacionSolicitada.set(false)
        }
        cancelarLimpiezaPasiva()

        val appCtx = context.applicationContext
        val prefs = PreferenciasSeguras(appCtx)
        val db = BaseDatosSync.obtener(appCtx)
        val filtro = FiltroExclusion.desdeTexto(prefs.patronesExcluidos, prefs.directoriosExcluidos)

        emitirProgreso(
            appCtx,
            ProgresoSincronizacion(
                enCurso = true,
                indeterminado = true,
                detalle = "Analizando carpetas y filtros…"
            ),
            forzar = true
        )

        try {
            val elegibles = carpetas.filter {
                it.direccionSync == DireccionSync.CLIENTE_A_SERVIDOR ||
                    it.direccionSync == DireccionSync.BIDIRECCIONAL
            }
            if (elegibles.isEmpty()) {
                val resVacio = ResultadoSincronizacion(mensaje = "No hay carpetas configuradas para enviar al Servidor.")
                ultimoResultadoCliente = resVacio
                return resVacio
            }

            val falloRestriccion = comprobarRestricciones(appCtx, prefs, ignorarRestricciones)
            if (falloRestriccion != null) {
                db.registrarEvento("OMITIDO", "[$origen] $falloRestriccion")
                val resOmitido = ResultadoSincronizacion(mensaje = falloRestriccion)
                ultimoResultadoCliente = resOmitido
                return resOmitido
            }

            var totalSubidos = 0
            var totalActualizados = 0
            var totalOmitidos = 0
            var totalErrores = 0
            var cancelado = false

            val lotes = mutableListOf<LotePendienteCarpeta>()
            var totalPendientesGlobal = 0
            var totalBytesGlobal = 0L

            for (carpeta in elegibles) {
                if (cancelacionSolicitada.get()) {
                    cancelado = true
                    break
                }
                emitirProgreso(
                    appCtx,
                    ProgresoSincronizacion(
                        enCurso = true,
                        indeterminado = true,
                        detalle = "Analizando ${carpeta.nombreMostrar}…",
                        cancelando = cancelacionSolicitada.get()
                    ),
                    forzar = false
                )

                val archivosLocales = try {
                    ExploradorSaf.listarArchivos(
                        context = appCtx,
                        uriOPath = carpeta.uriArbol,
                        incluirSubcarpetas = carpeta.incluirSubcarpetas,
                        filtro = filtro,
                        estaCancelado = { cancelacionSolicitada.get() }
                    )
                } catch (e: Exception) {
                    totalErrores++
                    val err = e.message ?: "No se pudo leer la carpeta local."
                    db.actualizarResultadoCarpeta(
                        id = carpeta.id,
                        ultimaSync = System.currentTimeMillis(),
                        archivosSubidos = db.contarArchivosCarpeta(carpeta.id),
                        estadoUltimo = "Error: ${err.take(55)}"
                    )
                    db.registrarEvento("ERROR", "[$origen] ${carpeta.nombreMostrar}: $err")
                    continue
                }

                if (cancelacionSolicitada.get()) {
                    cancelado = true
                    break
                }

                val enviosSrv = mutableListOf<Triple<DispositivoConfianza, Map<String, RegistroArchivo>, List<ArchivoLocalSaf>>>()
                for (srvBase in servidores) {
                    val srv = db.obtenerDispositivoPorIdRemoto(srvBase.idDispositivo) ?: srvBase
                    val indicePrevio = db.obtenerMapaArchivosPorCarpetaYPeer(carpeta.id, srv.idDispositivo)
                    val pendientes = archivosLocales.filter { local ->
                        val reg = indicePrevio[local.rutaRelativa]
                        reg == null ||
                            reg.tamano != local.tamano ||
                            (local.ultimaModificacion > 0L && reg.ultimaModificacion != local.ultimaModificacion)
                    }
                    totalOmitidos += (archivosLocales.size - pendientes.size)
                    totalPendientesGlobal += pendientes.size
                    totalBytesGlobal += pendientes.sumOf { it.tamano.coerceAtLeast(1L) }
                    enviosSrv.add(Triple(srv, indicePrevio, pendientes))
                }
                lotes.add(LotePendienteCarpeta(carpeta, archivosLocales.size, enviosSrv))
            }

            var procesadosGlobal = 0
            var bytesCompletadosGlobal = 0L

            if (!cancelado) {
                for (lote in lotes) {
                    if (cancelacionSolicitada.get()) {
                        cancelado = true
                        break
                    }
                    val carpeta = lote.carpeta
                    var subidosCarpeta = 0
                    var actualizadosCarpeta = 0
                    var erroresCarpeta = 0

                    for ((srv, indicePrevio, pendientes) in lote.enviosPorServidor) {
                        if (cancelacionSolicitada.get()) {
                            cancelado = true
                            break
                        }
                        for (archivo in pendientes) {
                            if (cancelacionSolicitada.get()) {
                                cancelado = true
                                break
                            }
                            val previo = indicePrevio[archivo.rutaRelativa]
                            val tamArchivo = archivo.tamano.coerceAtLeast(1L)

                            emitirProgreso(
                                appCtx,
                                ProgresoSincronizacion(
                                    enCurso = true,
                                    indeterminado = false,
                                    porcentaje = calcularPorcentaje(
                                        bytesCompletadosGlobal,
                                        totalBytesGlobal,
                                        procesadosGlobal,
                                        totalPendientesGlobal
                                    ),
                                    procesados = procesadosGlobal,
                                    totalArchivos = totalPendientesGlobal,
                                    archivoActual = archivo.nombre,
                                    detalle = "${carpeta.nombreMostrar} → ${srv.nombre}",
                                    cancelando = cancelacionSolicitada.get()
                                ),
                                forzar = true
                            )

                            try {
                                ClienteSigilo.subirArchivoAServidor(
                                    context = appCtx,
                                    servidor = srv,
                                    carpetaRemota = carpeta.carpetaRemota,
                                    rutaRelativa = archivo.rutaRelativa,
                                    mimeType = archivo.mimeType,
                                    tamano = archivo.tamano,
                                    ultimaModificacion = archivo.ultimaModificacion,
                                    abrirEntrada = { ExploradorSaf.abrirEntradaArchivo(appCtx, archivo) },
                                    estaCancelado = { cancelacionSolicitada.get() },
                                    alAvanzarBytes = { bytesArchivo ->
                                        emitirProgreso(
                                            appCtx,
                                            ProgresoSincronizacion(
                                                enCurso = true,
                                                indeterminado = false,
                                                porcentaje = calcularPorcentaje(
                                                    bytesCompletadosGlobal + bytesArchivo,
                                                    totalBytesGlobal,
                                                    procesadosGlobal,
                                                    totalPendientesGlobal
                                                ),
                                                procesados = procesadosGlobal,
                                                totalArchivos = totalPendientesGlobal,
                                                archivoActual = archivo.nombre,
                                                detalle = "${carpeta.nombreMostrar} → ${srv.nombre}",
                                                cancelando = cancelacionSolicitada.get()
                                            ),
                                            forzar = false
                                        )
                                    },
                                    indiceArchivo = procesadosGlobal + 1,
                                    totalArchivos = totalPendientesGlobal
                                )

                                db.guardarRegistroArchivo(
                                    RegistroArchivo(
                                        carpetaId = carpeta.id,
                                        idDispositivoDestino = srv.idDispositivo,
                                        uriDocumento = archivo.uriDocumento.toString(),
                                        rutaRelativa = archivo.rutaRelativa,
                                        nombre = archivo.nombre,
                                        tamano = archivo.tamano,
                                        ultimaModificacion = archivo.ultimaModificacion,
                                        fechaSubida = System.currentTimeMillis(),
                                        estado = "OK"
                                    )
                                )
                                db.marcarUltimaConexionDispositivo(srv.idDispositivo)
                                if (previo == null) subidosCarpeta++ else actualizadosCarpeta++
                                procesadosGlobal++
                                bytesCompletadosGlobal += tamArchivo

                                val tipoEv = if (previo == null) "SUBIDO" else "ACTUALIZADO"
                                db.registrarEvento(
                                    tipoEv,
                                    "${carpeta.nombreMostrar}/${archivo.rutaRelativa} → ${srv.nombre} (${formatearTamanoCorto(archivo.tamano)})"
                                )
                                notificarCambiosUi(appCtx)
                            } catch (_: TransferenciaCanceladaException) {
                                cancelado = true
                                break
                            } catch (e: Exception) {
                                erroresCarpeta++
                                procesadosGlobal++
                                bytesCompletadosGlobal += tamArchivo
                                db.registrarEvento(
                                    "ERROR",
                                    "Archivo '${archivo.nombre}' → ${srv.nombre}: ${e.message ?: "fallo"}"
                                )
                                if (e is java.net.ConnectException ||
                                    e is java.net.SocketTimeoutException ||
                                    e is java.net.NoRouteToHostException ||
                                    e is java.net.UnknownHostException
                                ) {
                                    break
                                }
                            }
                        }
                        if (cancelado) break
                    }

                    totalSubidos += subidosCarpeta
                    totalActualizados += actualizadosCarpeta
                    totalErrores += erroresCarpeta

                    val totalIndexados = db.contarArchivosCarpeta(carpeta.id)
                    val cambiosCarpeta = subidosCarpeta + actualizadosCarpeta
                    val estadoTexto = when {
                        cancelado && cambiosCarpeta > 0 -> "Cancelada (+$cambiosCarpeta)"
                        cancelado -> "Cancelada"
                        erroresCarpeta > 0 && cambiosCarpeta > 0 -> "Parcial (+$cambiosCarpeta, $erroresCarpeta err.)"
                        erroresCarpeta > 0 -> "Servidor no accesible ($erroresCarpeta err.)"
                        cambiosCarpeta > 0 -> "Sincronizada (+$cambiosCarpeta)"
                        else -> "Al día ($totalIndexados archivos)"
                    }
                    db.actualizarResultadoCarpeta(
                        id = carpeta.id,
                        ultimaSync = System.currentTimeMillis(),
                        archivosSubidos = totalIndexados,
                        estadoUltimo = estadoTexto
                    )
                }
            }

            val resumen = if (cancelado) {
                "Cancelada por el usuario ($procesadosGlobal/$totalPendientesGlobal archivos)."
            } else {
                buildString {
                    append("Enviados: ").append(totalSubidos)
                    if (totalActualizados > 0) append(", actualizados: ").append(totalActualizados)
                    if (totalErrores > 0) append(", errores: ").append(totalErrores)
                    if (totalSubidos == 0 && totalActualizados == 0 && totalErrores == 0) {
                        append(" (todo al día)")
                    }
                }
            }

            val ahora = System.currentTimeMillis()
            prefs.ultimaSyncGlobal = ahora
            prefs.ultimoResumenGlobal = resumen
            val tipoFinal = when {
                cancelado -> "CANCELADO"
                totalErrores > 0 -> "AVISO"
                else -> "SYNC"
            }
            db.registrarEvento(tipoFinal, "[$origen] $resumen")

            notificarCambiosUi(appCtx)
            val resultado = ResultadoSincronizacion(
                subidos = totalSubidos,
                actualizados = totalActualizados,
                omitidos = totalOmitidos,
                errores = totalErrores,
                mensaje = resumen,
                cancelado = cancelado
            )
            ultimoResultadoCliente = resultado
            return resultado
        } catch (e: Exception) {
            val msg = e.message ?: "Error inesperado durante la sincronización por Internet."
            db.registrarEvento("ERROR", "[$origen] $msg")
            notificarCambiosUi(appCtx)
            val resultado = ResultadoSincronizacion(errores = 1, mensaje = msg)
            ultimoResultadoCliente = resultado
            return resultado
        } finally {
            finalizarProgreso(appCtx)
        }
    }

    private fun listarArchivosServidorParaCliente(
        context: Context,
        nombreCliente: String,
        carpetaRemota: String,
        filtro: FiltroExclusion
    ): List<ArchivoLocalSaf> {
        val prefs = PreferenciasSeguras(context)
        val uriRecepcion = prefs.uriCarpetaRecepcion
        if (uriRecepcion.isNotBlank()) {
            try {
                val treeUri = Uri.parse(uriRecepcion)
                val clienteSeg = ProtocoloWan.sanitizarSegmento(nombreCliente)
                val carpetaSeg = ProtocoloWan.sanitizarSegmento(carpetaRemota)
                val todos = ExploradorSaf.listarArchivos(
                    context = context,
                    treeUri = treeUri,
                    incluirSubcarpetas = true,
                    filtro = filtro,
                    estaCancelado = { cancelacionSolicitada.get() }
                )
                val prefijo = "$clienteSeg/$carpetaSeg/"
                return todos.filter { it.rutaRelativa.startsWith(prefijo) }
                    .map { it.copy(rutaRelativa = it.rutaRelativa.removePrefix(prefijo)) }
            } catch (_: Exception) {
            }
        }
        val dir = ServidorSigilo.obtenerDirectorioRecepcionLocal(context, nombreCliente, carpetaRemota)
        return ExploradorSaf.listarArchivosEnDirectorio(
            directorio = dir,
            incluirSubcarpetas = true,
            filtro = filtro,
            estaCancelado = { cancelacionSolicitada.get() }
        )
    }

    private fun calcularPorcentaje(
        bytesActuales: Long,
        totalBytes: Long,
        procesados: Int,
        totalArchivos: Int
    ): Int {
        if (totalBytes > 0L) {
            return ((bytesActuales.coerceIn(0L, totalBytes) * 100L) / totalBytes).toInt().coerceIn(0, 100)
        }
        if (totalArchivos > 0) {
            return ((procesados.coerceIn(0, totalArchivos) * 100) / totalArchivos).coerceIn(0, 100)
        }
        return 0
    }

    private fun formatearTamanoCorto(bytes: Long): String {
        val mb = 1024.0 * 1024.0
        return when {
            bytes >= mb -> String.format("%.1f MB", bytes / mb)
            bytes >= 1024L -> "${bytes / 1024L} KB"
            bytes >= 0L -> "$bytes B"
            else -> "?"
        }
    }

    private fun emitirProgreso(context: Context, estado: ProgresoSincronizacion, forzar: Boolean) {
        progresoActual = estado
        val ahora = System.currentTimeMillis()
        if (!forzar && (ahora - ultimoBroadcastProgresoMs) < INTERVALO_MIN_BROADCAST_MS) {
            return
        }
        ultimoBroadcastProgresoMs = ahora
        val intent = Intent(ACCION_PROGRESO_SYNC).setPackage(context.packageName)
        context.sendBroadcast(intent)
    }

    private fun finalizarProgreso(context: Context) {
        cancelacionSolicitada.set(false)
        enEjecucion.set(false)
        emitirProgreso(context, ProgresoSincronizacion(enCurso = false), forzar = true)
        notificarCambiosUi(context)
    }

    private fun comprobarRestricciones(
        context: Context,
        prefs: PreferenciasSeguras,
        ignorarRestricciones: Boolean
    ): String? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val redActiva = cm?.activeNetwork
        val capacidades = if (redActiva != null) cm.getNetworkCapabilities(redActiva) else null
        val tieneInternet = capacidades?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        if (!tieneInternet) {
            return "Sin conexión a Internet disponible."
        }
        val esWifi = capacidades?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        if (!ignorarRestricciones && prefs.soloWifi && !esWifi) {
            return "En espera de conexión Wi-Fi según la configuración."
        }
        if (!ignorarRestricciones && prefs.soloCargando) {
            val bateriaIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val estado = bateriaIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val cargando = estado == BatteryManager.BATTERY_STATUS_CHARGING ||
                estado == BatteryManager.BATTERY_STATUS_FULL
            if (!cargando) {
                return "En espera de cargador según la configuración."
            }
        }
        return null
    }

    fun notificarCambiosUi(context: Context) {
        val intent = Intent(ACCION_ACTUALIZAR_UI).setPackage(context.packageName)
        context.sendBroadcast(intent)
        if (BuildConfig.ES_SERVIDOR) {
            WidgetServidorHosts.actualizarTodos(context)
        } else {
            WidgetAcceso.actualizarTodos(context)
        }
    }
}
