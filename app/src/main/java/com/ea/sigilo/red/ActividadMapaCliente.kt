package com.ea.sigilo.red

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.ea.sigilo.R
import com.ea.sigilo.datos.BaseDatosSync
import com.ea.sigilo.datos.DispositivoConfianza
import com.ea.sigilo.datos.SesionBloqueo
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Pantalla exclusiva del APK Servidor para mostrar en un mapa interactivo (OpenStreetMap)
 * la ubicación actual consultada al dispositivo Cliente vinculado (cuando el Cliente tiene
 * activada la opción de localización en sus Ajustes).
 */
class ActividadMapaCliente : Activity() {

    private lateinit var cliente: DispositivoConfianza
    private lateinit var txtTitulo: TextView
    private lateinit var txtSubtitulo: TextView
    private lateinit var progreso: ProgressBar
    private lateinit var webMapa: WebView
    private lateinit var txtEstadoMapa: TextView
    private lateinit var txtCoordenadas: TextView
    private lateinit var txtDetalleUbicacion: TextView
    private lateinit var btnActualizar: Button
    private lateinit var btnAbrirMaps: Button

    private val ejecutor = Executors.newSingleThreadExecutor()
    private var mapaListo: Boolean = false
    private var ultimaUbicacion: UbicacionRemotaCliente? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Tema_Servidor)
        super.onCreate(savedInstanceState)

        val idCliente = intent?.getStringExtra(EXTRA_ID_CLIENTE).orEmpty()
        val encontrado = BaseDatosSync.obtener(this).obtenerDispositivoPorIdRemoto(idCliente)
        if (encontrado == null) {
            Toast.makeText(this, "Dispositivo Cliente no encontrado.", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        cliente = encontrado

        setContentView(R.layout.actividad_mapa_cliente)
        enlazarVistas()
        configurarMapa()
        configurarEventos()
        solicitarUbicacionAsync()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        SesionBloqueo.registrarActividad()
    }

    override fun onDestroy() {
        ejecutor.shutdownNow()
        try {
            webMapa.destroy()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun enlazarVistas() {
        txtTitulo = findViewById(R.id.txtTituloMapaCliente)
        txtSubtitulo = findViewById(R.id.txtSubtituloMapaCliente)
        progreso = findViewById(R.id.progresoMapaCliente)
        webMapa = findViewById(R.id.webMapaCliente)
        txtEstadoMapa = findViewById(R.id.txtEstadoMapaCliente)
        txtCoordenadas = findViewById(R.id.txtCoordenadasMapa)
        txtDetalleUbicacion = findViewById(R.id.txtDetalleUbicacionMapa)
        btnActualizar = findViewById(R.id.btnActualizarUbicacionMapa)
        btnAbrirMaps = findViewById(R.id.btnAbrirEnMapsExterno)

        txtTitulo.text = "Ubicación · ${cliente.nombre}"
        txtSubtitulo.text = "Mapa interactivo · OpenStreetMap"

        val raiz = findViewById<View>(R.id.raizMapaCliente)
        val cabecera = findViewById<View>(R.id.cabeceraMapaCliente)
        val panelInf = findViewById<View>(R.id.panelInfoMapaCliente)
        val padTopBase = cabecera.paddingTop
        val padBottomBase = panelInf.paddingBottom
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
            panelInf.setPadding(panelInf.paddingLeft, panelInf.paddingTop, panelInf.paddingRight, padBottomBase + bottom)
            insets
        }
        raiz.requestApplyInsets()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configurarMapa() {
        webMapa.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            cacheMode = WebSettings.LOAD_DEFAULT
            builtInZoomControls = false
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            userAgentString = "Sigilo/0.5.5 (Android; https://github.com/ApostolWario/Sigilo)"
        }
        webMapa.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                mapaListo = true
                ultimaUbicacion?.let { pintarUbicacionEnMapa(it) }
            }
        }
        webMapa.loadDataWithBaseURL("https://tile.openstreetmap.org/", HTML_MAPA_OSM, "text/html", "UTF-8", null)
    }

    private fun configurarEventos() {
        findViewById<Button>(R.id.btnVolverMapaCliente).setOnClickListener { finish() }

        btnActualizar.setOnClickListener {
            solicitarUbicacionAsync()
        }

        findViewById<Button>(R.id.btnZoomMasMapa).setOnClickListener {
            if (mapaListo) webMapa.evaluateJavascript("window.zoomMapa(1);", null)
        }

        findViewById<Button>(R.id.btnZoomMenosMapa).setOnClickListener {
            if (mapaListo) webMapa.evaluateJavascript("window.zoomMapa(-1);", null)
        }

        findViewById<Button>(R.id.btnCentrarMapa).setOnClickListener {
            if (mapaListo) webMapa.evaluateJavascript("window.centrarMapa();", null)
        }

        btnAbrirMaps.setOnClickListener {
            val u = ultimaUbicacion ?: return@setOnClickListener
            val etiqueta = Uri.encode(cliente.nombre)
            val uri = Uri.parse(
                String.format(Locale.US, "geo:%.6f,%.6f?q=%.6f,%.6f(%s)", u.latitud, u.longitud, u.latitud, u.longitud, etiqueta)
            )
            SesionBloqueo.iniciarFlujoExterno()
            try {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
            } catch (_: Exception) {
                val webUri = Uri.parse(
                    String.format(Locale.US, "https://www.openstreetmap.org/?mlat=%.6f&mlon=%.6f#map=16/%.6f/%.6f", u.latitud, u.longitud, u.latitud, u.longitud)
                )
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, webUri))
                } catch (_: Exception) {
                    Toast.makeText(this, "No se encontró ninguna app de mapas instalada.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun solicitarUbicacionAsync() {
        progreso.visibility = View.VISIBLE
        btnActualizar.isEnabled = false
        btnActualizar.text = "Consultando…"
        if (ultimaUbicacion == null) {
            txtEstadoMapa.visibility = View.VISIBLE
            txtEstadoMapa.text = "Consultando ubicación de ${cliente.nombre} por el túnel cifrado…"
            txtEstadoMapa.setTextColor(getColor(R.color.tinta))
        }

        ejecutor.execute {
            val res = try {
                Result.success(ClienteSigilo.obtenerUbicacionCliente(applicationContext, cliente))
            } catch (e: Exception) {
                Result.failure(e)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                progreso.visibility = View.GONE
                btnActualizar.isEnabled = true
                btnActualizar.text = "Actualizar ubicación"

                res.onSuccess { ubicacion ->
                    ultimaUbicacion = ubicacion
                    txtEstadoMapa.visibility = View.GONE
                    btnAbrirMaps.isEnabled = true
                    btnAbrirMaps.alpha = 1f

                    val coords = String.format(Locale.US, "%.6f, %.6f", ubicacion.latitud, ubicacion.longitud)
                    val hora = SimpleDateFormat("dd/MM HH:mm:ss", Locale.getDefault())
                        .format(Date(ubicacion.timestampUbicacion))
                    val precisionTxt = if (ubicacion.precisionMetros > 0f) {
                        "±${ubicacion.precisionMetros.toInt()} m"
                    } else {
                        "sin dato"
                    }
                    txtCoordenadas.text = coords
                    txtDetalleUbicacion.text = "Precisión: $precisionTxt · ${ubicacion.proveedor} · Lectura: $hora"
                    pintarUbicacionEnMapa(ubicacion)
                }.onFailure { err ->
                    val msg = err.message ?: "No se pudo obtener la ubicación del Cliente."
                    if (ultimaUbicacion == null) {
                        txtEstadoMapa.visibility = View.VISIBLE
                        txtEstadoMapa.text = msg
                        txtEstadoMapa.setTextColor(getColor(R.color.rojo_alerta))
                    } else {
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun pintarUbicacionEnMapa(u: UbicacionRemotaCliente) {
        if (!mapaListo) return
        val nombreJson = JSONObject.quote(cliente.nombre)
        val js = String.format(
            Locale.US,
            "window.setUbicacion(%.7f, %.7f, %.1f, %s);",
            u.latitud,
            u.longitud,
            u.precisionMetros.coerceAtLeast(0f),
            nombreJson
        )
        webMapa.evaluateJavascript(js, null)
    }

    companion object {
        const val EXTRA_ID_CLIENTE = "id_cliente"

        private const val HTML_MAPA_OSM = """<!DOCTYPE html>
<html lang="es">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no" />
<style>
  html, body, #map {
    margin: 0; padding: 0; width: 100%; height: 100%;
    overflow: hidden; background: #E9F4EF; touch-action: none;
    font-family: sans-serif;
  }
  #tiles { position: absolute; inset: 0; pointer-events: none; }
  .tile { position: absolute; width: 256px; height: 256px; image-rendering: auto; }
  #overlay { position: absolute; inset: 0; pointer-events: none; }
  #accuracy {
    position: absolute; border-radius: 50%;
    background: rgba(18, 140, 92, 0.16);
    border: 1.5px solid rgba(18, 140, 92, 0.55);
    transform: translate(-50%, -50%); display: none;
  }
  #pin {
    position: absolute; transform: translate(-50%, -50%); display: none;
  }
  .pin-halo {
    position: absolute; left: 50%; top: 50%; width: 34px; height: 34px;
    margin-left: -17px; margin-top: -17px; border-radius: 50%;
    background: rgba(18, 140, 92, 0.28);
    animation: pulso 1.8s infinite ease-out;
  }
  .pin-dot {
    position: relative; width: 18px; height: 18px; border-radius: 50%;
    background: #128C5C; border: 3px solid #FFFFFF;
    box-shadow: 0 2px 6px rgba(0,0,0,0.35);
  }
  .pin-label {
    position: absolute; left: 50%; bottom: 26px; transform: translateX(-50%);
    background: rgba(23, 21, 34, 0.86); color: #FFFFFF;
    padding: 3px 8px; border-radius: 8px; font-size: 11px; font-weight: 700;
    white-space: nowrap; box-shadow: 0 2px 5px rgba(0,0,0,0.25);
  }
  @keyframes pulso {
    0% { transform: scale(0.7); opacity: 0.9; }
    100% { transform: scale(1.9); opacity: 0; }
  }
  #attrib {
    position: absolute; left: 8px; bottom: 8px;
    background: rgba(255,255,255,0.85); color: #333;
    padding: 2px 7px; border-radius: 6px; font-size: 10px;
  }
</style>
</head>
<body>
<div id="map">
  <div id="tiles"></div>
  <div id="overlay">
    <div id="accuracy"></div>
    <div id="pin">
      <div class="pin-halo"></div>
      <div class="pin-dot"></div>
      <div class="pin-label" id="pinLabel"></div>
    </div>
  </div>
  <div id="attrib">© OpenStreetMap contributors</div>
</div>
<script>
(function() {
  var mapEl = document.getElementById('map');
  var tilesEl = document.getElementById('tiles');
  var pinEl = document.getElementById('pin');
  var pinLabel = document.getElementById('pinLabel');
  var accEl = document.getElementById('accuracy');

  var zoom = 3;
  var centerLat = 20.0;
  var centerLon = 0.0;
  var marker = null;
  var tileCache = {};

  function lat2tileY(lat, z) {
    var rad = lat * Math.PI / 180;
    return (1 - Math.log(Math.tan(rad) + 1 / Math.cos(rad)) / Math.PI) / 2 * Math.pow(2, z);
  }
  function lon2tileX(lon, z) {
    return (lon + 180) / 360 * Math.pow(2, z);
  }
  function tileY2lat(y, z) {
    var n = Math.PI - 2 * Math.PI * y / Math.pow(2, z);
    return 180 / Math.PI * Math.atan(0.5 * (Math.exp(n) - Math.exp(-n)));
  }
  function tileX2lon(x, z) {
    return x / Math.pow(2, z) * 360 - 180;
  }

  function render() {
    var w = mapEl.clientWidth || 360;
    var h = mapEl.clientHeight || 480;
    var maxT = Math.pow(2, zoom);
    var cx = lon2tileX(centerLon, zoom) * 256;
    var cy = lat2tileY(centerLat, zoom) * 256;
    var leftPx = cx - w / 2;
    var topPx = cy - h / 2;

    var minTx = Math.floor(leftPx / 256) - 1;
    var maxTx = Math.floor((leftPx + w) / 256) + 1;
    var minTy = Math.max(0, Math.floor(topPx / 256) - 1);
    var maxTy = Math.min(maxT - 1, Math.floor((topPx + h) / 256) + 1);

    var visibles = {};
    for (var tx = minTx; tx <= maxTx; tx++) {
      var wrapTx = ((tx % maxT) + maxT) % maxT;
      for (var ty = minTy; ty <= maxTy; ty++) {
        var key = zoom + '/' + tx + '/' + ty;
        visibles[key] = true;
        var img = tileCache[key];
        if (!img) {
          img = document.createElement('img');
          img.className = 'tile';
          img.src = 'https://tile.openstreetmap.org/' + zoom + '/' + wrapTx + '/' + ty + '.png';
          tilesEl.appendChild(img);
          tileCache[key] = img;
        }
        img.style.left = Math.round(tx * 256 - leftPx) + 'px';
        img.style.top = Math.round(ty * 256 - topPx) + 'px';
      }
    }
    for (var k in tileCache) {
      if (!visibles[k]) {
        tilesEl.removeChild(tileCache[k]);
        delete tileCache[k];
      }
    }

    if (marker) {
      var mx = lon2tileX(marker.lon, zoom) * 256 - leftPx;
      var my = lat2tileY(marker.lat, zoom) * 256 - topPx;
      pinEl.style.display = 'block';
      pinEl.style.left = mx + 'px';
      pinEl.style.top = my + 'px';
      pinLabel.textContent = marker.name || '';

      if (marker.acc > 0) {
        var mpp = 156543.03392 * Math.cos(marker.lat * Math.PI / 180) / Math.pow(2, zoom);
        var diam = Math.max(24, Math.min(480, (marker.acc / mpp) * 2));
        accEl.style.display = 'block';
        accEl.style.left = mx + 'px';
        accEl.style.top = my + 'px';
        accEl.style.width = diam + 'px';
        accEl.style.height = diam + 'px';
      } else {
        accEl.style.display = 'none';
      }
    }
  }

  var dragging = false;
  var lastX = 0, lastY = 0;
  var pinchDist = 0;

  mapEl.addEventListener('touchstart', function(e) {
    if (e.touches.length === 1) {
      dragging = true;
      lastX = e.touches[0].clientX;
      lastY = e.touches[0].clientY;
    } else if (e.touches.length === 2) {
      dragging = false;
      var dx = e.touches[0].clientX - e.touches[1].clientX;
      var dy = e.touches[0].clientY - e.touches[1].clientY;
      pinchDist = Math.hypot(dx, dy);
    }
  }, { passive: true });

  mapEl.addEventListener('touchmove', function(e) {
    if (dragging && e.touches.length === 1) {
      var nx = e.touches[0].clientX;
      var ny = e.touches[0].clientY;
      var dx = nx - lastX;
      var dy = ny - lastY;
      lastX = nx; lastY = ny;
      var cx = lon2tileX(centerLon, zoom) * 256 - dx;
      var cy = lat2tileY(centerLat, zoom) * 256 - dy;
      var maxPx = Math.pow(2, zoom) * 256;
      cy = Math.max(0, Math.min(maxPx, cy));
      centerLon = tileX2lon(cx / 256, zoom);
      if (centerLon > 180) centerLon -= 360;
      if (centerLon < -180) centerLon += 360;
      centerLat = Math.max(-85, Math.min(85, tileY2lat(cy / 256, zoom)));
      render();
    } else if (e.touches.length === 2 && pinchDist > 0) {
      var d = Math.hypot(
        e.touches[0].clientX - e.touches[1].clientX,
        e.touches[0].clientY - e.touches[1].clientY
      );
      if (d > pinchDist * 1.28) {
        pinchDist = d;
        window.zoomMapa(1);
      } else if (d < pinchDist * 0.78) {
        pinchDist = d;
        window.zoomMapa(-1);
      }
    }
  }, { passive: true });

  mapEl.addEventListener('touchend', function() {
    dragging = false;
    pinchDist = 0;
  }, { passive: true });

  window.addEventListener('resize', render);

  window.setUbicacion = function(lat, lon, acc, name) {
    marker = { lat: lat, lon: lon, acc: acc, name: name };
    centerLat = lat;
    centerLon = lon;
    zoom = 16;
    render();
  };

  window.zoomMapa = function(delta) {
    var nuevo = Math.max(3, Math.min(19, zoom + delta));
    if (nuevo !== zoom) {
      zoom = nuevo;
      render();
    }
  };

  window.centrarMapa = function() {
    if (marker) {
      centerLat = marker.lat;
      centerLon = marker.lon;
      if (zoom < 15) zoom = 16;
      render();
    }
  };

  render();
})();
</script>
</body>
</html>"""
    }
}
