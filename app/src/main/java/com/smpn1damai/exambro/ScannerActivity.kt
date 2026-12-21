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
    @Volatile private var lastRejectedPayload: String? = null
    @Volatile private var lastRejectedAtMs: Long = 0L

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
            text = "0.3.3 • ANDROID ${Build.VERSION.RELEASE}"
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
            val cameraProvider: ProcessCameraProvider = try {
                cameraProviderFuture.get()
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Kamera tidak bisa dibuka. Pakai Ketik Kode atau Dari Galeri.", Toast.LENGTH_LONG).show()
                }
                return@addListener
            }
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
                        // QR lama/invalid, aksesibilitas asing, Shizuku, atau join gagal: izinkan scan lagi.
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
        input.hint = "Contoh: EXAMBRO1:token-ujian"
        input.setPadding(40, 40, 40, 40)

        AlertDialog.Builder(this)
            .setTitle("Masukkan Kode Ujian")
            .setView(input)
            .setPositiveButton("MULAI") { _, _ ->
                val code = input.text.toString().trim()
                if (code.isNotEmpty()) goToExam(code)
            }
            .setNegativeButton("BATAL", null)
            .show()
    }

    private fun goToExam(rawPayload: String): Boolean {
        val token = ExamQrPayload.extractToken(rawPayload)
        if (token.isNullOrBlank()) {
            val nowMs = System.currentTimeMillis()
            if (rawPayload == lastRejectedPayload && nowMs - lastRejectedAtMs < 15_000L) return false
            lastRejectedPayload = rawPayload
            lastRejectedAtMs = nowMs
            val message = if (ExamQrPayload.isLegacy(rawPayload)) {
                "QR lama tidak diterima di Exambro 0.3.3. Minta QR baru ke pengawas."
            } else {
                "QR/kode ujian tidak valid. Cek lagi QR dari pengawas."
            }
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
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
        val integrity = IntegrityDetector.inspect(this)
        if (integrity.tampered) {
            AlertDialog.Builder(this)
                .setTitle("Aplikasi tidak resmi")
                .setMessage(
                    "Tanda tangan aplikasi Exambro tidak cocok dengan versi resmi sekolah. " +
                        "Hapus aplikasi ini, pasang ulang dari exambro.smpn1damai.web.id, lalu lapor ke pengawas."
                )
                .setPositiveButton("OK", null)
                .show()
            return false
        }
        if (ShizukuDetector.inspect(this).blockStart) {
            AlertDialog.Builder(this)
                .setTitle("Shizuku/ADB aktif")
                .setMessage(
                    "Ujian tidak bisa dimulai karena Shizuku atau jalur ADB terdeteksi aktif. " +
                        "Matikan Shizuku serta USB/wireless debugging, restart HP bila perlu, lalu lapor ke pengawas."
                )
                .setPositiveButton("OK", null)
                .show()
            return false
        }

        val progress = AlertDialog.Builder(this)
            .setTitle("Menghubungi server ujian")
            .setMessage("Mendaftarkan HP ke ruang ujian…")
            .setCancelable(false)
            .create()
        progress.show()

        Thread {
            try {
                val session = ExamSessionApi.join(this, token, integrity)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && progress.isShowing) progress.dismiss()
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    when (session.status.lowercase()) {
                        "active" -> startExam(session)
                        "released" -> {
                            scanHandled.set(false)
                            Toast.makeText(
                                this,
                                "Sesi kode ${session.code} sudah dilepas pengawas.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        "closed" -> {
                            scanHandled.set(false)
                            Toast.makeText(this, "Sesi ujian sudah ditutup pengawas.", Toast.LENGTH_LONG).show()
                        }
                        else -> {
                            scanHandled.set(false)
                            Toast.makeText(this, "Status sesi tidak dikenal. Lapor ke pengawas.", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && progress.isShowing) progress.dismiss()
                    scanHandled.set(false)
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(
                            this,
                            e.message ?: "Gagal masuk sesi ujian. Lapor ke pengawas.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }.start()
        return true
    }

    private fun startExam(session: JoinedExamSession) {
        val intent = Intent(this, ExamActivity::class.java)
        intent.putExtra("TARGET_URL", session.formUrl)
        intent.putExtra("SESSION_ID", session.sessionId)
        intent.putExtra("SESSION_TOKEN", session.sessionToken)
        intent.putExtra("SESSION_CODE", session.code)
        intent.putExtra("SESSION_ROOM", session.room)
        intent.putExtra("SESSION_TITLE", session.title)
        intent.putExtra("POLL_AFTER_MS", session.pollAfterMs)
        intent.putExtra("EXIT_VERIFIER_ALGORITHM", session.exitPasswordVerifier.algorithm)
        intent.putExtra("EXIT_VERIFIER_SALT", session.exitPasswordVerifier.salt)
        intent.putExtra("EXIT_VERIFIER_HASH", session.exitPasswordVerifier.hash)
        intent.putExtra("EXIT_VERIFIER_ITERATIONS", session.exitPasswordVerifier.iterations)
        startActivity(intent)
        finish()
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
