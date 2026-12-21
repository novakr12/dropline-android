package io.github.novakr12.dropline

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class QrScannerActivity : AppCompatActivity() {
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val handled = AtomicBoolean(false)
    private var reusableBuffer = ByteArray(0)
    private var lastAnalyzeMs = 0L

    private val reader = MultiFormatReader().apply {
        setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
    }

    private val camPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else {
            findViewById<TextView>(R.id.scannerHint).text = "Camera permission denied"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_qr_scanner)
        val bottomBar = findViewById<View>(R.id.scannerBottomBar)
        val baseLeft = bottomBar.paddingLeft
        val baseTop = bottomBar.paddingTop
        val baseRight = bottomBar.paddingRight
        val baseBottom = bottomBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(bottomBar) { v, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(
                baseLeft + insets.left,
                baseTop,
                baseRight + insets.right,
                baseBottom + insets.bottom,
            )
            windowInsets
        }
        findViewById<View>(R.id.btnCancelScan).setOnClickListener { finish() }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            camPerm.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val preview = Preview.Builder().build().also {
                it.surfaceProvider = findViewById<PreviewView>(R.id.previewView).surfaceProvider
            }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(cameraExecutor) { proxy -> decodeFrame(proxy) }

            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (_: Exception) {
                findViewById<TextView>(R.id.scannerHint).text = "Camera unavailable"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun decodeFrame(proxy: ImageProxy) {
        if (handled.get()) {
            proxy.close()
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastAnalyzeMs < 150L) {
            proxy.close()
            return
        }
        lastAnalyzeMs = now
        try {
            val plane = proxy.planes.firstOrNull() ?: return
            val buf = plane.buffer
            val len = buf.remaining()
            if (reusableBuffer.size < len) {
                reusableBuffer = ByteArray(len)
            }
            buf.get(reusableBuffer, 0, len)
            val source = PlanarYUVLuminanceSource(
                reusableBuffer,
                plane.rowStride,
                proxy.height,
                0,
                0,
                proxy.width,
                proxy.height,
                false,
            )
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            val result = reader.decodeWithState(bitmap)
            val text = result.text
            if (text.startsWith("dropline://pair?") && handled.compareAndSet(false, true)) {
                runOnUiThread {
                    setResult(RESULT_OK, Intent().putExtra(EXTRA_QR_RESULT, text))
                    finish()
                }
            }
        } catch (_: NotFoundException) {
        } catch (_: Exception) {
        } finally {
            reader.reset()
            proxy.close()
        }
    }

    override fun onDestroy() {
        cameraExecutor.shutdown()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_QR_RESULT = "qr_result"
    }
}
