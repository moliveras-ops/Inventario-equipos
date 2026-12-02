package cl.iqs.inventario

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.util.Size
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Envuelve la webapp "Inventario Equipos" (GitHub Pages) y le agrega:
 *  - escáner de QR nativo (CameraX + ML Kit) que alimenta el evento de inventario,
 *  - guardado de Excel/PDF/imágenes en Descargas,
 *  - selector de archivos y cámara para fotos y documentos.
 * Los datos, la sesión y la sincronización siguen siendo los de la webapp (Firebase).
 */
class MainActivity : AppCompatActivity() {

    private val appUrl = "https://moliveras-ops.github.io/Inventario-equipos/"

    private lateinit var root: FrameLayout
    private lateinit var web: WebView
    private var preview: PreviewView? = null
    private var camera: Camera? = null
    private var provider: ProcessCameraProvider? = null
    private var scanner: BarcodeScanner? = null
    private val analysisExec: ExecutorService = Executors.newSingleThreadExecutor()
    private var pendingRect: IntArray? = null

    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var camUri: Uri? = null

    private val camPerm =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            if (ok) {
                pendingRect?.let { startCamera(it) }
            } else {
                toast("Permiso de cámara denegado")
                js("window.scNativoError&&scNativoError('permiso')")
            }
        }

    private val fileLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            val cb = fileCallback
            fileCallback = null
            var res: Array<Uri>? = null
            if (r.resultCode == RESULT_OK) {
                val d = r.data
                val clip = d?.clipData
                res = when {
                    clip != null -> Array(clip.itemCount) { clip.getItemAt(it).uri }
                    d?.data != null -> arrayOf(d.data!!)
                    camUri != null -> arrayOf(camUri!!)
                    else -> null
                }
            }
            cb?.onReceiveValue(res)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = FrameLayout(this)
        web = WebView(this)
        root.addView(
            web,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        setContentView(root)

        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = true
        }
        web.addJavascriptInterface(ScannerBridge(), "AndroidScanner")
        web.addJavascriptInterface(FilesBridge(), "AndroidFiles")

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                val u = r.url
                val interno = u.host == "moliveras-ops.github.io" ||
                    u.scheme == "blob" || u.scheme == "data" || u.scheme == "about"
                if (interno) return false
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, u))
                } catch (_: Exception) {
                }
                return true
            }

            override fun onPageFinished(v: WebView, url: String) {
                v.evaluateJavascript(DOWNLOAD_SHIM, null)
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                w: WebView,
                cb: ValueCallback<Array<Uri>>,
                p: FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = cb
                camUri = null
                val extra = mutableListOf<Intent>()
                val acepta = p.acceptTypes.filter { it.isNotBlank() }
                val quiereImagen = acepta.isEmpty() || acepta.any { it.startsWith("image") }
                if (quiereImagen && hasCam()) {
                    try {
                        val f = File.createTempFile("foto_", ".jpg", cacheDir)
                        val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fp", f)
                        camUri = uri
                        extra.add(Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, uri))
                    } catch (_: Exception) {
                    }
                }
                val chooser = Intent(Intent.ACTION_CHOOSER)
                    .putExtra(Intent.EXTRA_INTENT, p.createIntent())
                    .putExtra(Intent.EXTRA_INITIAL_INTENTS, extra.toTypedArray())
                return try {
                    fileLauncher.launch(chooser)
                    true
                } catch (_: Exception) {
                    fileCallback = null
                    cb.onReceiveValue(null)
                    false
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript(
                    "(function(){var d=document.querySelector('dialog[open]');if(d){d.close();return 1}return 0})()"
                ) { r ->
                    if (r != "1") {
                        if (web.canGoBack()) web.goBack() else finish()
                    }
                }
            }
        })

        web.loadUrl(appUrl)
    }

    override fun onDestroy() {
        stopCamera()
        analysisExec.shutdown()
        web.destroy()
        super.onDestroy()
    }

    /* ---------- Escáner nativo ---------- */

    inner class ScannerBridge {
        /** x, y, w, h en píxeles CSS del recuadro de video de la webapp. */
        @JavascriptInterface
        fun iniciar(x: Double, y: Double, w: Double, h: Double) {
            runOnUiThread {
                val d = resources.displayMetrics.density
                val r = intArrayOf((x * d).toInt(), (y * d).toInt(), (w * d).toInt(), (h * d).toInt())
                pendingRect = r
                if (hasCam()) startCamera(r) else camPerm.launch(Manifest.permission.CAMERA)
            }
        }

        @JavascriptInterface
        fun mover(x: Double, y: Double, w: Double, h: Double) {
            runOnUiThread {
                val d = resources.displayMetrics.density
                val r = intArrayOf((x * d).toInt(), (y * d).toInt(), (w * d).toInt(), (h * d).toInt())
                pendingRect = r
                preview?.let {
                    val lp = it.layoutParams as FrameLayout.LayoutParams
                    lp.leftMargin = r[0]
                    lp.topMargin = r[1]
                    lp.width = r[2]
                    lp.height = r[3]
                    it.layoutParams = lp
                }
            }
        }

        @JavascriptInterface
        fun detener() {
            runOnUiThread { stopCamera() }
        }

        @JavascriptInterface
        fun linterna(on: Boolean) {
            runOnUiThread { camera?.cameraControl?.enableTorch(on) }
        }
    }

    private fun startCamera(r: IntArray) {
        stopCamera()
        val pv = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        val lp = FrameLayout.LayoutParams(r[2], r[3]).apply {
            leftMargin = r[0]
            topMargin = r[1]
        }
        root.addView(pv, lp)
        preview = pv

        val fut = ProcessCameraProvider.getInstance(this)
        fut.addListener({
            try {
                val prov = fut.get()
                provider = prov
                val pr = Preview.Builder().build().also { it.setSurfaceProvider(pv.surfaceProvider) }
                @Suppress("DEPRECATION")
                val an = ImageAnalysis.Builder()
                    .setTargetResolution(Size(1280, 720))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                val sc = BarcodeScanning.getClient(
                    BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
                )
                scanner = sc
                an.setAnalyzer(analysisExec) { proxy ->
                    val img = proxy.image
                    if (img == null) {
                        proxy.close()
                    } else {
                        val input = InputImage.fromMediaImage(img, proxy.imageInfo.rotationDegrees)
                        sc.process(input)
                            .addOnSuccessListener { codes ->
                                val v = codes.firstOrNull()?.rawValue
                                if (!v.isNullOrBlank()) {
                                    runOnUiThread { js("window.nativoQR&&nativoQR(${JSONObject.quote(v)})") }
                                }
                            }
                            .addOnCompleteListener { proxy.close() }
                    }
                }
                prov.unbindAll()
                val cam = prov.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pr, an)
                camera = cam
                js("window.scNativoLuz&&scNativoLuz(${cam.cameraInfo.hasFlashUnit()})")
            } catch (e: Exception) {
                toast("No se pudo abrir la cámara: ${e.message}")
                js("window.scNativoError&&scNativoError('camara')")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun stopCamera() {
        try {
            provider?.unbindAll()
        } catch (_: Exception) {
        }
        preview?.let { root.removeView(it) }
        preview = null
        camera = null
        try {
            scanner?.close()
        } catch (_: Exception) {
        }
        scanner = null
    }

    /* ---------- Guardado de archivos ---------- */

    inner class FilesBridge {
        @JavascriptInterface
        fun guardar(nombre: String, mime: String, b64: String) {
            try {
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                val cv = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, nombre)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                    ?: throw IllegalStateException("sin acceso a Descargas")
                contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
                runOnUiThread {
                    toast("Guardado en Descargas: $nombre")
                    try {
                        val ver = Intent(Intent.ACTION_VIEW)
                            .setDataAndType(uri, mime)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        startActivity(Intent.createChooser(ver, "Abrir con"))
                    } catch (_: Exception) {
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { toast("No se pudo guardar: ${e.message}") }
            }
        }
    }

    /* ---------- Utilidades ---------- */

    private fun hasCam() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun js(code: String) = web.evaluateJavascript(code, null)

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    companion object {
        // Las descargas de la webapp son enlaces <a download> con blob:/data:, que WebView no maneja.
        private const val DOWNLOAD_SHIM = """
(function(){
  if(window.__natShim||!window.AndroidFiles)return;window.__natShim=1;
  var orig=HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click=function(){
    var a=this,h=a.href||"";
    if(a.hasAttribute("download")&&(h.indexOf("blob:")===0||h.indexOf("data:")===0)){
      fetch(h).then(function(r){return r.blob()}).then(function(b){
        var fr=new FileReader();
        fr.onload=function(){AndroidFiles.guardar(a.download||"archivo",b.type||"application/octet-stream",String(fr.result).split(",")[1]);};
        fr.readAsDataURL(b);
      });
      return;
    }
    return orig.call(a);
  };
})();
"""
    }
}
