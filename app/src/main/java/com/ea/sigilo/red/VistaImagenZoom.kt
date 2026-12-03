package com.ea.sigilo.red

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ImageView

/**
 * ImageView nativo (sin dependencias externas) con zoom por pellizco (1×–5×),
 * arrastre acotado al estar ampliada y doble toque para alternar 1× / 2.5×.
 */
class VistaImagenZoom @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : ImageView(context, attrs, defStyleAttr) {

    private val matriz = Matrix()
    private val valoresMatriz = FloatArray(9)
    private val rectImagen = RectF()

    private var escalaBase: Float = 1f
    private var escalaActual: Float = 1f
    private val escalaMin: Float = 1f
    private val escalaMax: Float = 5f

    private var ultimoX: Float = 0f
    private var ultimoY: Float = 0f
    private var arrastrando: Boolean = false
    private var escalandoEnCurso: Boolean = false
    private var punteroActivoId: Int = MotionEvent.INVALID_POINTER_ID

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                escalandoEnCurso = true
                arrastrando = false
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factorDeseado = detector.scaleFactor
                if (!factorDeseado.isFinite() || factorDeseado <= 0f) return false
                val nuevaEscala = (escalaActual * factorDeseado).coerceIn(escalaMin, escalaMax)
                val factorAplicado = nuevaEscala / escalaActual
                if (factorAplicado != 1f) {
                    escalaActual = nuevaEscala
                    matriz.postScale(factorAplicado, factorAplicado, detector.focusX, detector.focusY)
                    restringirTraslacion()
                    imageMatrix = matriz
                }
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                escalandoEnCurso = false
                if (escalaActual < 1.02f) {
                    restablecerZoom()
                }
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (estaConZoom()) {
                    restablecerZoom()
                } else {
                    val objetivo = 2.5f.coerceAtMost(escalaMax)
                    val factor = objetivo / escalaActual
                    escalaActual = objetivo
                    matriz.postScale(factor, factor, e.x, e.y)
                    restringirTraslacion()
                    imageMatrix = matriz
                }
                return true
            }
        }
    )

    init {
        scaleType = ScaleType.MATRIX
        isClickable = true
    }

    fun estaConZoom(): Boolean = escalaActual > 1.02f

    fun restablecerZoom() {
        ajustarAlCentro()
    }

    override fun setImageBitmap(bm: Bitmap?) {
        super.setImageBitmap(bm)
        ajustarAlCentro()
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        ajustarAlCentro()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        ajustarAlCentro()
    }

    private fun ajustarAlCentro() {
        val d = drawable ?: run {
            matriz.reset()
            escalaBase = 1f
            escalaActual = 1f
            imageMatrix = matriz
            return
        }
        val vw = (width - paddingLeft - paddingRight).toFloat()
        val vh = (height - paddingTop - paddingBottom).toFloat()
        val dw = d.intrinsicWidth.toFloat()
        val dh = d.intrinsicHeight.toFloat()
        if (vw <= 0f || vh <= 0f || dw <= 0f || dh <= 0f) return

        val escala = minOf(vw / dw, vh / dh)
        escalaBase = escala
        escalaActual = 1f

        val dx = (vw - dw * escala) * 0.5f
        val dy = (vh - dh * escala) * 0.5f

        matriz.reset()
        matriz.postScale(escala, escala)
        matriz.postTranslate(dx, dy)
        imageMatrix = matriz
    }

    private fun restringirTraslacion() {
        val d = drawable ?: return
        val vw = (width - paddingLeft - paddingRight).toFloat()
        val vh = (height - paddingTop - paddingBottom).toFloat()
        if (vw <= 0f || vh <= 0f) return

        rectImagen.set(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
        matriz.mapRect(rectImagen)

        var deltaX = 0f
        var deltaY = 0f

        if (rectImagen.width() <= vw) {
            deltaX = (vw - rectImagen.width()) * 0.5f - rectImagen.left
        } else {
            if (rectImagen.left > 0f) deltaX = -rectImagen.left
            else if (rectImagen.right < vw) deltaX = vw - rectImagen.right
        }

        if (rectImagen.height() <= vh) {
            deltaY = (vh - rectImagen.height()) * 0.5f - rectImagen.top
        } else {
            if (rectImagen.top > 0f) deltaY = -rectImagen.top
            else if (rectImagen.bottom < vh) deltaY = vh - rectImagen.bottom
        }

        if (deltaX != 0f || deltaY != 0f) {
            matriz.postTranslate(deltaX, deltaY)
        }
        matriz.getValues(valoresMatriz)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (drawable == null) return super.onTouchEvent(event)

        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                punteroActivoId = event.getPointerId(0)
                ultimoX = event.x
                ultimoY = event.y
                arrastrando = estaConZoom()
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                arrastrando = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!escalandoEnCurso && !scaleDetector.isInProgress && estaConZoom()) {
                    val idx = event.findPointerIndex(punteroActivoId)
                    if (idx >= 0) {
                        val x = event.getX(idx)
                        val y = event.getY(idx)
                        if (arrastrando) {
                            val dx = x - ultimoX
                            val dy = y - ultimoY
                            matriz.postTranslate(dx, dy)
                            restringirTraslacion()
                            imageMatrix = matriz
                        }
                        ultimoX = x
                        ultimoY = y
                        arrastrando = true
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val pointerIndex = event.actionIndex
                val pointerId = event.getPointerId(pointerIndex)
                if (pointerId == punteroActivoId) {
                    val nuevoIdx = if (pointerIndex == 0) 1 else 0
                    if (nuevoIdx < event.pointerCount) {
                        punteroActivoId = event.getPointerId(nuevoIdx)
                        ultimoX = event.getX(nuevoIdx)
                        ultimoY = event.getY(nuevoIdx)
                    }
                }
                arrastrando = false
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                punteroActivoId = MotionEvent.INVALID_POINTER_ID
                arrastrando = false
                escalandoEnCurso = false
            }
        }
        return true
    }
}
