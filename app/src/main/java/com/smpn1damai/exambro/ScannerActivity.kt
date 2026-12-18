package com.smpn1damai.exambro

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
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
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class ScannerActivity : AppCompatActivity() {
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var viewFinder: PreviewView
    private lateinit var btnSwitchCamera: Button
    private var useFrontCamera = false

    // Satu reader dipakai hanya di cameraExecutor (single thread).
    private val qrReader = MultiFormatReader().apply { setHints(qrHints()) }
    // Cegah satu QR yang sama memicu goToExam berkali-kali saat frame berikutnya masih masuk.
    private val scanHandled = AtomicBoolean(false)

    // PENANGKAP GAMBAR DARI GALERI
    private val galleryLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) scanGalleryUri(uri)
    }

    private val requestPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { isGranted ->
        if (isGranted) { startCamera() }
        else { Toast.makeText(this, "Izin kamera ditolak!", Toast.LENGTH_SHORT).show() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_scanner)

        viewFinder = findViewById(R.id.viewFinder)
        // Versi Android selalu ditampilkan untuk pengawas sejak layar scan.
        // Android <10 diberi warna merah karena deteksi overlay-nya lebih
        // lemah daripada Android 10+, jadi HP itu dicek lebih ketat.
        findViewById<TextView>(R.id.tvScannerSubtitle).apply {
            text = "EXAMBRO 0.2.1 • ANDROID ${Build.VERSION.RELEASE}"
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                setTextColor(Color.parseColor("#FF5252"))
            }
        }
        cameraExecutor = Executors.newSingleThreadExecutor()

        findViewById<Button>(R.id.btnGaleri).setOnClickListener { galleryLauncher.launch("image/*") }
        findViewById<Button>(R.id.btnManual).setOnClickListener { showManualInputDialog() }
        btnSwitchCamera = findViewById(R.id.btnSwitchCamera)
        btnSwitchCamera.setOnClickListener {
            useFrontCamera = !useFrontCamera
            updateSwitchCameraButton()
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                startCamera()
            } else {
                requestPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider: ProcessCameraProvider = cameraProviderFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(viewFinder.surfaceProvider)
            }

            val imageAnalyzer = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also {
                    it.setAnalyzer(cameraExecutor) { imageProxy -> processImageProxy(imageProxy) }
                }

            val cameraSelector = if (useFrontCamera) {
                CameraSelector.DEFAULT_FRONT_CAMERA
            } else {
                CameraSelector.DEFAULT_BACK_CAMERA
            }
            try {
                if (!cameraProvider.hasCamera(cameraSelector)) {
                    Toast.makeText(
                        this,
                        if (useFrontCamera) "Kamera depan tidak tersedia" else "Kamera belakang tidak tersedia",
                        Toast.LENGTH_SHORT
                    ).show()
                    useFrontCamera = !useFrontCamera
                    updateSwitchCameraButton()
                    return@addListener
                }
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(this, cameraSelector, preview, imageAnalyzer)
            } catch (e: Exception) {
                e.printStackTrace()
                Toast.makeText(this, "Gagal membuka kamera", Toast.LENGTH_SHORT).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun updateSwitchCameraButton() {
        btnSwitchCamera.text = if (useFrontCamera) "Kamera Belakang" else "Kamera Depan"
    }

    private fun processImageProxy(imageProxy: ImageProxy) {
        if (scanHandled.get()) {
            imageProxy.close()
            return
        }
        try {
            val frame = extractUprightLuminance(imageProxy)
            if (frame != null) {
                val url = decodeQrLuminance(frame.data, frame.width, frame.height)
                if (url != null && scanHandled.compareAndSet(false, true)) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        val ok = goToExam(url)
                        // Gagal validasi (tanpa ?pwd= atau aksesibilitas asing): izinkan scan lagi.
                        if (!ok) scanHandled.set(false)
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            imageProxy.close()
        }
    }

    private data class LuminanceFrame(val data: ByteArray, val width: Int, val height: Int)

    /**
     * Ambil plane Y dari frame CameraX, putar sesuai rotationDegrees, dan downscale
     * bila sisi terpanjang melebihi [MAX_DECODE_DIM] agar HP lemah tetap ringan.
     * Seluruh frame dipakai (bukan crop tengah) supaya QR besar di tepi frame tetap terbaca.
     */
    @androidx.annotation.OptIn(androidx.camera.core.ExperimentalGetImage::class)
    private fun extractUprightLuminance(imageProxy: ImageProxy): LuminanceFrame? {
        val image = imageProxy.image ?: return null
        val srcW = image.width
        val srcH = image.height
        if (srcW <= 0 || srcH <= 0) return null

        val yPlane = image.planes[0]
        val buffer = yPlane.buffer
        val rowStride = yPlane.rowStride
        val pixelStride = yPlane.pixelStride
        val limit = buffer.limit()

        val src = ByteArray(srcW * srcH)
        if (pixelStride == 1 && rowStride == srcW && buffer.remaining() >= src.size) {
            buffer.rewind()
            buffer.get(src, 0, src.size)
        } else {
            val row = ByteArray(rowStride)
            for (y in 0 until srcH) {
                val rowStart = y * rowStride
                if (rowStart >= limit) break
                val rowLen = minOf(rowStride, limit - rowStart)
                buffer.position(rowStart)
                buffer.get(row, 0, rowLen)
                if (pixelStride == 1) {
                    System.arraycopy(row, 0, src, y * srcW, minOf(srcW, rowLen))
                } else {
                    for (x in 0 until srcW) {
                        val idx = x * pixelStride
                        if (idx < rowLen) src[y * srcW + x] = row[idx]
                    }
                }
            }
        }

        val maxDim = maxOf(srcW, srcH)
        val scale = if (maxDim > MAX_DECODE_DIM) MAX_DECODE_DIM.toFloat() / maxDim else 1f
        val scaledW = (srcW * scale).toInt().coerceAtLeast(1)
        val scaledH = (srcH * scale).toInt().coerceAtLeast(1)

        val rotation = ((imageProxy.imageInfo.rotationDegrees % 360) + 360) % 360
        val outW: Int
        val outH: Int
        when (rotation) {
            90, 270 -> { outW = scaledH; outH = scaledW }
            else -> { outW = scaledW; outH = scaledH }
        }
        val out = ByteArray(outW * outH)
        val invScale = 1f / scale

        for (oy in 0 until outH) {
            for (ox in 0 until outW) {
                val sx: Int
                val sy: Int
                when (rotation) {
                    90 -> {
                        sx = (oy * invScale).toInt().coerceIn(0, srcW - 1)
                        sy = (srcH - 1 - ox * invScale).toInt().coerceIn(0, srcH - 1)
                    }
                    180 -> {
                        sx = (srcW - 1 - ox * invScale).toInt().coerceIn(0, srcW - 1)
                        sy = (srcH - 1 - oy * invScale).toInt().coerceIn(0, srcH - 1)
                    }
                    270 -> {
                        sx = (srcW - 1 - oy * invScale).toInt().coerceIn(0, srcW - 1)
                        sy = (ox * invScale).toInt().coerceIn(0, srcH - 1)
                    }
                    else -> {
                        sx = (ox * invScale).toInt().coerceIn(0, srcW - 1)
                        sy = (oy * invScale).toInt().coerceIn(0, srcH - 1)
                    }
                }
                out[oy * outW + ox] = src[sy * srcW + sx]
            }
        }
        return LuminanceFrame(out, outW, outH)
    }

    private fun decodeQrLuminance(data: ByteArray, width: Int, height: Int): String? {
        return try {
            val source = PlanarYUVLuminanceSource(data, width, height, 0, 0, width, height, false)
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            val result = qrReader.decodeWithState(bitmap)
            if (result.barcodeFormat == BarcodeFormat.QR_CODE) result.text else null
        } catch (e: ReaderException) {
            null
        } finally {
            qrReader.reset()
        }
    }

    private fun scanGalleryUri(uri: Uri) {
        Thread {
            var bitmap: Bitmap? = null
            try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, MAX_GALLERY_DIM)
                }
                bitmap = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                if (bitmap == null) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            Toast.makeText(this, "Gagal membaca gambar", Toast.LENGTH_SHORT).show()
                        }
                    }
                    return@Thread
                }
                val url = decodeQrBitmap(bitmap)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (!url.isNullOrEmpty()) {
                        goToExam(url)
                    } else {
                        Toast.makeText(this, "QR Code tidak ditemukan pada gambar", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this, "Gagal membaca gambar", Toast.LENGTH_SHORT).show()
                    }
                }
            } finally {
                bitmap?.recycle()
            }
        }.start()
    }

    private fun calculateInSampleSize(width: Int, height: Int, maxDim: Int): Int {
        var sample = 1
        var w = width
        var h = height
        while (w > 0 && h > 0 && maxOf(w, h) > maxDim) {
            sample *= 2
            w /= 2
            h /= 2
        }
        return sample
    }

    // Coba 4 orientasi bitmap (menangani EXIF/foto miring tanpa perlu membaca EXIF).
    private fun decodeQrBitmap(bitmap: Bitmap): String? {
        val reader = MultiFormatReader().apply { setHints(qrHints()) }
        var current = bitmap
        try {
            for (i in 0 until 4) {
                val w = current.width
                val h = current.height
                val pixels = IntArray(w * h)
                current.getPixels(pixels, 0, w, 0, 0, w, h)
                try {
                    val source = RGBLuminanceSource(w, h, pixels)
                    val result = reader.decodeWithState(BinaryBitmap(HybridBinarizer(source)))
                    if (result.barcodeFormat == BarcodeFormat.QR_CODE) return result.text
                } catch (_: ReaderException) {
                    // coba rotasi berikutnya
                } finally {
                    reader.reset()
                }
                if (i < 3) {
                    val matrix = Matrix().apply { postRotate(90f) }
                    val rotated = Bitmap.createBitmap(current, 0, 0, w, h, matrix, true)
                    if (rotated !== current && current !== bitmap) current.recycle()
                    current = rotated
                }
            }
        } finally {
            if (current !== bitmap) current.recycle()
        }
        return null
    }

    private fun showManualInputDialog() {
        val input = EditText(this)
        input.hint = "Contoh: https://ujian.com/?pwd=sandi"
        input.setPadding(40, 40, 40, 40)

        AlertDialog.Builder(this)
            .setTitle("Masukkan Link Ujian")
            .setView(input)
            .setPositiveButton("MULAI") { _, _ ->
                val url = input.text.toString().trim()
                if (url.isNotEmpty()) goToExam(url)
            }
            .setNegativeButton("BATAL", null)
            .show()
    }

    private fun goToExam(rawUrl: String): Boolean {
        val scannedUrl = normalizeUrl(rawUrl)
        val pwd = extractPwd(scannedUrl)
        if (pwd.isNullOrBlank()) {
            // Gagal di sini saja: tetap di scanner supaya bisa coba lagi,
            // jangan pindah ke ExamActivity yang langsung finish (mental ke home).
            Toast.makeText(this, "Link tidak berisi sandi pengawas (?pwd=). Cek lagi linknya!", Toast.LENGTH_LONG).show()
            return false
        }
        val blockedServices = ExamSecurity.blockedAccessibilityServices(this)
        if (blockedServices.isNotEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Aksesibilitas asing aktif")
                .setMessage("Matikan dulu layanan ini, lalu ulangi scan QR:\n\n" + blockedServices.joinToString("\n"))
                .setPositiveButton("OK", null)
                .show()
            return false
        }
        startExam(scannedUrl, pwd, lowAndroidSupervisorOk = true)
        return true
    }

    private fun startExam(scannedUrl: String, pwd: String, lowAndroidSupervisorOk: Boolean) {
        val intent = Intent(this, ExamActivity::class.java)
        intent.putExtra("TARGET_URL", scannedUrl)
        intent.putExtra("EXIT_PWD", pwd)
        intent.putExtra("LOW_ANDROID_SUPERVISOR_OK", lowAndroidSupervisorOk)
        startActivity(intent)
        finish()
    }

    // Normalisasi: "https:example.com/..." (tanpa //, gampang kejadian saat ketik
    // cepat di HP) -> "https://example.com/..." agar WebView + pembaca parameter jalan normal.
    private fun normalizeUrl(raw: String): String {
        val url = raw.trim()
        val match = Regex("^(https?:)(?!//)(.+)$").find(url)
        return if (match != null) "${match.groupValues[1]}//${match.groupValues[2]}" else url
    }

    // Ambil ?pwd= dengan dua cara: Uri standar, lalu cari mentah di string.
    // Uri Android mengembalikan null untuk URL tanpa // (bukan hierarchical),
    // jadi link "https:domain.com/?pwd=12345" sempat lolos padahal sandinya ada.
    private fun extractPwd(url: String): String? {
        try {
            val p = android.net.Uri.parse(url).getQueryParameter("pwd")
            if (!p.isNullOrBlank()) return p
        } catch (e: Exception) {}
        val idx = url.indexOf("pwd=")
        if (idx >= 0) {
            val rest = url.substring(idx + 4).substringBefore("&").substringBefore("#")
            if (rest.isNotBlank()) return rest
        }
        return null
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!cameraExecutor.isShutdown) cameraExecutor.shutdown()
    }

    companion object {
        // Batas sisi terpanjang frame kamera setelah downscale sebelum decode ZXing.
        private const val MAX_DECODE_DIM = 1280
        // Batas sisi terpanjang bitmap galeri agar hemat memori.
        private const val MAX_GALLERY_DIM = 1600

        private fun qrHints(): Map<DecodeHintType, Any> = mapOf(
            DecodeHintType.TRY_HARDER to true,
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.CHARACTER_SET to "UTF-8"
        )
    }
}
