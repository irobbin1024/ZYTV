package com.dpadtv.client

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 手机端扫码页：扫电视「设置」页顶部的配对二维码。
 *
 * CameraX 出预览 + 逐帧分析，用 ZXing（项目里本来就有，用来生成二维码）解码亮度通道。
 * 扫到内容就带着文本返回，不在这里判断是不是 ZYTV 的码（MainActivity 统一处理并提示）。
 */
class ScanActivity : ComponentActivity() {

    companion object {
        const val EXTRA_TEXT = "text"
        private const val REQ_CAMERA = 2001
    }

    private lateinit var previewView: PreviewView
    private val analyzer: ExecutorService = Executors.newSingleThreadExecutor()
    private val reader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true,
            ),
        )
    }

    @Volatile
    private var done = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this)
        root.setBackgroundColor(android.graphics.Color.BLACK)
        previewView = PreviewView(this)
        root.addView(previewView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        // 取景框：中间一个方框提示对准位置（只是视觉引导，整帧都会解码）
        val frameSize = (resources.displayMetrics.widthPixels * 0.66f).toInt()
        root.addView(android.view.View(this).apply {
            background = Ui.bg(this@ScanActivity, android.graphics.Color.TRANSPARENT, 18, 0, 3, Ui.ACCENT)
        }, FrameLayout.LayoutParams(frameSize, frameSize, Gravity.CENTER))
        root.addView(TextView(this).apply {
            text = "对准电视「设置」页顶部的二维码"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(24, 24, 24, 24)
            setBackgroundColor(0x99000000.toInt())
        }, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        setContentView(root)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_CAMERA) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            Toast.makeText(this, "没有相机权限，扫不了码", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = runCatching { future.get() }.getOrNull()
            if (provider == null) {
                Toast.makeText(this, "相机打不开", Toast.LENGTH_SHORT).show()
                finish()
                return@addListener
            }
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(analyzer) { image -> analyze(image) }
            runCatching {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            }.onFailure {
                Toast.makeText(this, "相机打不开：${it.message}", Toast.LENGTH_SHORT).show()
                finish()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /** 只用 Y（亮度）平面：二维码黑白分明，亮度足够解码，也省掉 YUV → RGB 转换 */
    private fun analyze(image: ImageProxy) {
        try {
            if (done) return
            val plane = image.planes[0]
            val buffer = plane.buffer
            val data = ByteArray(buffer.remaining())
            buffer.get(data)
            val width = image.width
            val height = image.height
            val stride = plane.rowStride
            if (stride < width || data.size < stride * (height - 1) + width) return
            val source = PlanarYUVLuminanceSource(data, stride, height, 0, 0, width, height, false)
            val result = runCatching { reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))) }.getOrNull()
            reader.reset()
            if (result != null && !done) {
                done = true
                runOnUiThread {
                    setResult(RESULT_OK, Intent().putExtra(EXTRA_TEXT, result.text))
                    finish()
                }
            }
        } finally {
            image.close()
        }
    }

    override fun onDestroy() {
        analyzer.shutdown()
        super.onDestroy()
    }
}
