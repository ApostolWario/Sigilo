package com.ea.sigilo.red

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import com.ea.sigilo.R
import com.ea.sigilo.datos.PreferenciasSeguras
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Escáner QR nativo basado en Camera2 + ZXing core para Sigilo Cliente.
 */
class ActividadEscanerQr : Activity() {

    private lateinit var vistaCamara: TextureView
    private lateinit var barraSuperior: View
    private lateinit var barraInferior: View
    private lateinit var btnCerrar: Button
    private lateinit var btnLinterna: Button
    private lateinit var txtEstado: TextView

    private var camara: CameraDevice? = null
    private var sesionCaptura: CameraCaptureSession? = null
    private var constructorPreview: CaptureRequest.Builder? = null
    private var lectorImagenes: ImageReader? = null
    private var hiloCamara: HandlerThread? = null
    private var handlerCamara: Handler? = null

    private var tamanoPreview: Size = Size(1280, 720)
    private var orientacionSensor: Int = 90
    private var soportaFlash: Boolean = false
    private var soportaAutofocoContinuo: Boolean = false
    private var linternaEncendida: Boolean = false

    private val yaDetectado = AtomicBoolean(false)
    private var ultimoIntentoMs: Long = 0L
    private var ultimoAvisoInvalidoMs: Long = 0L

    private val lectorQr: MultiFormatReader by lazy {
        MultiFormatReader().apply {
            setHints(
                mapOf(
                    DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                    DecodeHintType.TRY_HARDER to true
                )
            )
        }
    }

    private val listenerTextura = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            abrirCamara(width, height)
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
            configurarTransformacionPreview(width, height)
        }

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true

        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
    }

    private val callbackCamara = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            camara = camera
            crearSesionPreview()
        }

        override fun onDisconnected(camera: CameraDevice) {
            camera.close()
            if (camara === camera) camara = null
        }

        override fun onError(camera: CameraDevice, error: Int) {
            camera.close()
            if (camara === camera) camara = null
            runOnUiThread {
                mostrarErrorYPermitirSalida("No se pudo abrir la cámara (código $error).")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (PreferenciasSeguras(this).bloquearCapturas) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK

        setContentView(R.layout.actividad_escaner_qr)

        vistaCamara = findViewById(R.id.vistaCamaraQr)
        barraSuperior = findViewById(R.id.barraSuperiorQr)
        barraInferior = findViewById(R.id.barraInferiorQr)
        btnCerrar = findViewById(R.id.btnCerrarQr)
        btnLinterna = findViewById(R.id.btnLinternaQr)
        txtEstado = findViewById(R.id.txtEstadoQr)

        aplicarWindowInsets()

        btnCerrar.setOnClickListener {
            setResult(RESULT_CANCELED)
            finish()
        }

        btnLinterna.setOnClickListener {
            alternarLinterna()
        }
    }

    override fun onResume() {
        super.onResume()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Se necesita permiso de cámara para escanear el QR.", Toast.LENGTH_LONG).show()
            setResult(RESULT_CANCELED)
            finish()
            return
        }
        iniciarHiloCamara()
        if (vistaCamara.isAvailable) {
            abrirCamara(vistaCamara.width, vistaCamara.height)
        } else {
            vistaCamara.surfaceTextureListener = listenerTextura
        }
    }

    override fun onPause() {
        cerrarCamara()
        detenerHiloCamara()
        super.onPause()
    }

    private fun aplicarWindowInsets() {
        val padSupBase = barraSuperior.paddingTop
        val padInfBase = barraInferior.paddingBottom
        findViewById<View>(R.id.raizEscanerQr).setOnApplyWindowInsetsListener { _, insets ->
            val top: Int
            val bottom: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val barras = insets.getInsets(WindowInsets.Type.systemBars())
                top = barras.top
                bottom = barras.bottom
            } else {
                @Suppress("DEPRECATION")
                top = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                bottom = insets.systemWindowInsetBottom
            }
            barraSuperior.setPadding(
                barraSuperior.paddingLeft,
                padSupBase + top,
                barraSuperior.paddingRight,
                barraSuperior.paddingBottom
            )
            barraInferior.setPadding(
                barraInferior.paddingLeft,
                barraInferior.paddingTop,
                barraInferior.paddingRight,
                padInfBase + bottom
            )
            insets
        }
    }

    private fun iniciarHiloCamara() {
        if (hiloCamara != null) return
        val thread = HandlerThread("CamaraQrSigilo").apply { start() }
        hiloCamara = thread
        handlerCamara = Handler(thread.looper)
    }

    private fun detenerHiloCamara() {
        val thread = hiloCamara ?: return
        thread.quitSafely()
        try {
            thread.join(1000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        hiloCamara = null
        handlerCamara = null
    }

    @SuppressLint("MissingPermission")
    private fun abrirCamara(anchoVista: Int, altoVista: Int) {
        if (camara != null || yaDetectado.get()) return
        val gestor = getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        if (gestor == null) {
            mostrarErrorYPermitirSalida("Servicio de cámara no disponible en este dispositivo.")
            return
        }

        try {
            val idCamara = elegirIdCamaraTrasera(gestor)
            if (idCamara == null) {
                mostrarErrorYPermitirSalida("No se encontró ninguna cámara disponible.")
                return
            }

            val caracteristicas = gestor.getCameraCharacteristics(idCamara)
            orientacionSensor = caracteristicas.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            soportaFlash = caracteristicas.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            val modosAf = caracteristicas.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            soportaAutofocoContinuo = modosAf?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true

            runOnUiThread {
                btnLinterna.visibility = if (soportaFlash) View.VISIBLE else View.GONE
            }

            val mapa = caracteristicas.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (mapa == null) {
                mostrarErrorYPermitirSalida("La cámara no devolvió formatos de captura compatibles.")
                return
            }

            val tamanosPreview = mapa.getOutputSizes(SurfaceTexture::class.java)
            tamanoPreview = elegirTamanoOptimo(tamanosPreview, 1280, 720)

            val tamanosYuv = mapa.getOutputSizes(ImageFormat.YUV_420_888)
            val tamanoAnalisis = elegirTamanoOptimo(tamanosYuv, 960, 720)

            lectorImagenes?.close()
            lectorImagenes = ImageReader.newInstance(
                tamanoAnalisis.width,
                tamanoAnalisis.height,
                ImageFormat.YUV_420_888,
                2
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val imagen = try {
                        reader.acquireLatestImage()
                    } catch (_: Exception) {
                        null
                    } ?: return@setOnImageAvailableListener
                    try {
                        procesarFotograma(imagen)
                    } finally {
                        imagen.close()
                    }
                }, handlerCamara)
            }

            configurarTransformacionPreview(anchoVista, altoVista)
            gestor.openCamera(idCamara, callbackCamara, handlerCamara)
        } catch (e: SecurityException) {
            mostrarErrorYPermitirSalida("Permiso de cámara denegado.")
        } catch (e: Exception) {
            mostrarErrorYPermitirSalida("No se pudo iniciar la cámara: ${e.message ?: "error desconocido"}")
        }
    }

    private fun elegirIdCamaraTrasera(gestor: CameraManager): String? {
        val ids = gestor.cameraIdList
        if (ids.isEmpty()) return null
        for (id in ids) {
            val car = gestor.getCameraCharacteristics(id)
            if (car.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                return id
            }
        }
        return ids.first()
    }

    private fun elegirTamanoOptimo(tamanos: Array<Size>?, objetivoAncho: Int, objetivoAlto: Int): Size {
        if (tamanos.isNullOrEmpty()) return Size(objetivoAncho, objetivoAlto)
        val candidatos = tamanos.filter { it.width in 480..1920 && it.height in 360..1440 }
        val lista = if (candidatos.isNotEmpty()) candidatos else tamanos.toList()
        return lista.minByOrNull { s ->
            abs(s.width - objetivoAncho) + abs(s.height - objetivoAlto)
        } ?: tamanos.first()
    }

    private fun configurarTransformacionPreview(anchoVista: Int, altoVista: Int) {
        if (anchoVista <= 0 || altoVista <= 0) return
        val matriz = Matrix()
        val rectVista = RectF(0f, 0f, anchoVista.toFloat(), altoVista.toFloat())
        val rotado = orientacionSensor == 90 || orientacionSensor == 270
        val anchoBuffer = if (rotado) tamanoPreview.height.toFloat() else tamanoPreview.width.toFloat()
        val altoBuffer = if (rotado) tamanoPreview.width.toFloat() else tamanoPreview.height.toFloat()
        val centroX = rectVista.centerX()
        val centroY = rectVista.centerY()

        val escalaX = anchoVista / anchoBuffer
        val escalaY = altoVista / altoBuffer
        val escala = maxOf(escalaX, escalaY)
        val anchoEscalado = anchoBuffer * escala
        val altoEscalado = altoBuffer * escala

        matriz.setScale(anchoEscalado / anchoVista, altoEscalado / altoVista, centroX, centroY)
        runOnUiThread {
            vistaCamara.setTransform(matriz)
        }
    }

    private fun crearSesionPreview() {
        val dispositivo = camara ?: return
        val textura = vistaCamara.surfaceTexture ?: return
        val reader = lectorImagenes ?: return

        try {
            textura.setDefaultBufferSize(tamanoPreview.width, tamanoPreview.height)
            val superficiePreview = Surface(textura)
            val superficieAnalisis = reader.surface

            val builder = dispositivo.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(superficiePreview)
                addTarget(superficieAnalisis)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                if (soportaAutofocoContinuo) {
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                }
                if (soportaFlash && linternaEncendida) {
                    set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                }
            }
            constructorPreview = builder

            @Suppress("DEPRECATION")
            dispositivo.createCaptureSession(
                listOf(superficiePreview, superficieAnalisis),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (camara == null) return
                        sesionCaptura = session
                        try {
                            session.setRepeatingRequest(builder.build(), null, handlerCamara)
                        } catch (e: Exception) {
                            mostrarErrorYPermitirSalida("No se pudo iniciar la vista previa: ${e.message}")
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        mostrarErrorYPermitirSalida("Error al configurar la sesión de cámara.")
                    }
                },
                handlerCamara
            )
        } catch (e: Exception) {
            mostrarErrorYPermitirSalida("No se pudo preparar la cámara: ${e.message}")
        }
    }

    private fun alternarLinterna() {
        if (!soportaFlash) return
        val sesion = sesionCaptura ?: return
        val builder = constructorPreview ?: return
        linternaEncendida = !linternaEncendida
        try {
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (linternaEncendida) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
            )
            sesion.setRepeatingRequest(builder.build(), null, handlerCamara)
            btnLinterna.text = if (linternaEncendida) "Apagar" else "Linterna"
        } catch (_: Exception) {
            linternaEncendida = !linternaEncendida
        }
    }

    private fun procesarFotograma(imagen: Image) {
        if (yaDetectado.get()) return
        val ahora = System.currentTimeMillis()
        if (ahora - ultimoIntentoMs < 180L) return
        ultimoIntentoMs = ahora

        val ancho = imagen.width
        val alto = imagen.height
        val planos = imagen.planes
        if (planos.isEmpty() || ancho <= 0 || alto <= 0) return

        val yPlane = planos[0]
        val yBytes = extraerLuminanciaCompacta(yPlane.buffer, ancho, alto, yPlane.rowStride)

        val textoDecodificado = decodificarLuminancia(yBytes, ancho, alto)
            ?: run {
                val rotado = rotar90Grados(yBytes, ancho, alto)
                decodificarLuminancia(rotado, alto, ancho)
            }
            ?: return

        val datos = QrVinculacion.parsearQrVinculacion(textoDecodificado)
        if (datos == null) {
            if (ahora - ultimoAvisoInvalidoMs > 2000L) {
                ultimoAvisoInvalidoMs = ahora
                runOnUiThread {
                    txtEstado.text = "Ese código QR no pertenece a Sigilo. Apunta al QR de Sigilo Servidor."
                }
            }
            return
        }

        if (!yaDetectado.compareAndSet(false, true)) return

        runOnUiThread {
            val resultado = Intent().apply {
                putExtra(EXTRA_HOST, datos.host)
                putExtra(EXTRA_PUERTO, datos.puerto)
                putExtra(EXTRA_CODIGO, datos.codigo)
                putExtra(EXTRA_NOMBRE, datos.nombre)
                putExtra(EXTRA_RELAY_HOST, datos.relayHost)
                putExtra(EXTRA_RELAY_PUERTO, datos.relayPuerto)
                putExtra(EXTRA_SERVER_ID, datos.serverId)
                putExtra(EXTRA_RELAY_TOKEN, datos.relayToken)
                putExtra(EXTRA_RELAY_TLS, datos.relayUsarTls)
                putExtra(EXTRA_TAILSCALE_IP, datos.ipTailscale)
                putExtra(EXTRA_TAILSCALE_AUTH_KEY, datos.authKeyTailscale)
            }
            setResult(RESULT_OK, resultado)
            finish()
        }
    }

    private fun extraerLuminanciaCompacta(
        buffer: java.nio.ByteBuffer,
        ancho: Int,
        alto: Int,
        rowStride: Int
    ): ByteArray {
        buffer.rewind()
        val salida = ByteArray(ancho * alto)
        if (rowStride == ancho) {
            buffer.get(salida, 0, salida.size)
            return salida
        }
        val filaTemporal = ByteArray(rowStride)
        val limite = buffer.remaining()
        for (fila in 0 until alto) {
            val inicio = fila * rowStride
            if (inicio >= limite) break
            val disponibles = minOf(rowStride, limite - inicio)
            buffer.position(inicio)
            buffer.get(filaTemporal, 0, disponibles)
            System.arraycopy(filaTemporal, 0, salida, fila * ancho, minOf(ancho, disponibles))
        }
        return salida
    }

    private fun rotar90Grados(datos: ByteArray, ancho: Int, alto: Int): ByteArray {
        val salida = ByteArray(datos.size)
        for (y in 0 until alto) {
            val baseFila = y * ancho
            val destCol = alto - 1 - y
            for (x in 0 until ancho) {
                salida[x * alto + destCol] = datos[baseFila + x]
            }
        }
        return salida
    }

    private fun decodificarLuminancia(datos: ByteArray, ancho: Int, alto: Int): String? {
        return try {
            val fuente = PlanarYUVLuminanceSource(
                datos,
                ancho,
                alto,
                0,
                0,
                ancho,
                alto,
                false
            )
            val bitmap = BinaryBitmap(HybridBinarizer(fuente))
            lectorQr.decodeWithState(bitmap).text
        } catch (_: NotFoundException) {
            null
        } catch (_: Exception) {
            null
        } finally {
            lectorQr.reset()
        }
    }

    private fun mostrarErrorYPermitirSalida(mensaje: String) {
        runOnUiThread {
            txtEstado.text = mensaje
            btnLinterna.visibility = View.GONE
        }
    }

    private fun cerrarCamara() {
        linternaEncendida = false
        try {
            sesionCaptura?.close()
        } catch (_: Exception) {
        } finally {
            sesionCaptura = null
        }
        try {
            camara?.close()
        } catch (_: Exception) {
        } finally {
            camara = null
        }
        try {
            lectorImagenes?.close()
        } catch (_: Exception) {
        } finally {
            lectorImagenes = null
        }
        constructorPreview = null
    }

    companion object {
        const val EXTRA_HOST = "extra_qr_host"
        const val EXTRA_PUERTO = "extra_qr_puerto"
        const val EXTRA_CODIGO = "extra_qr_codigo"
        const val EXTRA_NOMBRE = "extra_qr_nombre"
        const val EXTRA_RELAY_HOST = "extra_qr_relay_host"
        const val EXTRA_RELAY_PUERTO = "extra_qr_relay_puerto"
        const val EXTRA_SERVER_ID = "extra_qr_server_id"
        const val EXTRA_RELAY_TOKEN = "extra_qr_relay_token"
        const val EXTRA_RELAY_TLS = "extra_qr_relay_tls"
        const val EXTRA_TAILSCALE_IP = "extra_qr_tailscale_ip"
        const val EXTRA_TAILSCALE_AUTH_KEY = "extra_qr_tailscale_auth_key"
    }
}
