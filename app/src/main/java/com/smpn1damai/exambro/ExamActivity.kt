package com.smpn1damai.exambro

import android.app.ActivityManager
import android.content.*
import android.content.res.ColorStateList
import android.graphics.Color
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ActionMode
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.webkit.*
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.smpn1damai.exambro.databinding.ActivityExamBinding
import java.net.InetSocketAddress
import java.net.Socket

class ExamActivity : AppCompatActivity() {
    private lateinit var binding: ActivityExamBinding
    private var exitPasswordVerifier: ExitPasswordVerifier? = null
    private var sessionId = ""
    private var sessionToken = ""
    private var sessionCode = "--"
    private var pollAfterMs = 5_000L
    private var pollInFlight = false
    private var lastViolation: String? = null
    private var lastIntegrity: IntegrityReport? = null
    private var integrityCheckCounter = 0
    private lateinit var batteryReceiver: BroadcastReceiver
    private var cheatCount = 0
    private var isFirstLaunch = true
    private var wasPinned = false
    private var accessibilityListener: AccessibilityManager.AccessibilityStateChangeListener? = null
    private var hideWarningRunnable: Runnable? = null
    private var isFabHidden = false
    private var isExiting = false
    private var lastUiRevealWarningMs = 0L
    private var lastImeVisibleMs = 0L
    private var securityBlocked = false
    private var overlayBlocked = false
    private var examFocusEstablished = false
    private var focusLostDuringExam = false
    private var stoppedDuringExam = false
    private var cleanTouchVerified = false

    private val securityHandler = Handler(Looper.getMainLooper())
    private val securityRunnable = object : Runnable {
        override fun run() {
            integrityCheckCounter++
            if (integrityCheckCounter == 1 || integrityCheckCounter % 5 == 0) {
                enforceIntegrityBlock()
            }
            enforceShizukuBlock()
            enforceAccessibilityBlock()
            checkWindowState()
            securityHandler.postDelayed(this, 2000)
        }
    }

    private val pollHandler = Handler(Looper.getMainLooper())
    private val pollRunnable = object : Runnable {
        override fun run() {
            pollSession()
        }
    }

    // Label peringatan di dalam jendela aplikasi. Toast tidak dipakai
    // selama ujian: di Android 10-11 jendela Toast dapat memicu
    // FLAG_WINDOW_IS_PARTIALLY_OBSCURED pada sentuhan siswa sehingga
    // siswa jujur ikut terkunci.
    private fun showWarning(message: String) {
        if (!::binding.isInitialized) return
        binding.tvWarning.text = message
        binding.tvWarning.visibility = View.VISIBLE
        hideWarningRunnable?.let { securityHandler.removeCallbacks(it) }
        val hide = Runnable { binding.tvWarning.visibility = View.GONE }
        hideWarningRunnable = hide
        securityHandler.postDelayed(hide, 3000)
    }

    private fun checkWindowState() {
        if (isExiting) return
        if (isInMultiWindowMode || isInPictureInPictureMode) {
            enforceOverlayBlock()
            return
        }
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        if (am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE) {
            wasPinned = true
        } else if (wasPinned && examFocusEstablished) {
            enforceOverlayBlock()
        }
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean) {
        super.onMultiWindowModeChanged(isInMultiWindowMode)
        if (isInMultiWindowMode) enforceOverlayBlock()
    }

    override fun onActionModeStarted(mode: ActionMode?) {
        super.onActionModeStarted(mode)
        mode?.finish()
    }

    private val networkHandler = Handler(Looper.getMainLooper())
    private val pingRunnable = object : Runnable {
        override fun run() {
            checkActiveInternetAndPing()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_FULLSCREEN
                )
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        // Layar tidak boleh mati sendiri saat membaca soal: layar mati
        // memicu onStop yang mengunci ujian siswa jujur.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            window.setHideOverlayWindows(true)
        }

        binding = ActivityExamBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.tvExamSubtitle.text =
            "0.3.1 • ANDROID ${Build.VERSION.RELEASE}"
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            binding.tvExamSubtitle.setTextColor(Color.parseColor("#FF5252"))
        }

        // Sesi hanya sah bila scanner sudah join ke server. QR lama dan
        // intent tanpa sesi/verifier ditolak fail-closed.
        sessionId = intent.getStringExtra("SESSION_ID") ?: ""
        sessionToken = intent.getStringExtra("SESSION_TOKEN") ?: ""
        sessionCode = intent.getStringExtra("SESSION_CODE") ?: "--"
        pollAfterMs = intent.getLongExtra("POLL_AFTER_MS", 5_000L).coerceIn(2_000L, 30_000L)
        exitPasswordVerifier = ExitPasswordVerifier(
            algorithm = intent.getStringExtra("EXIT_VERIFIER_ALGORITHM") ?: "",
            salt = intent.getStringExtra("EXIT_VERIFIER_SALT") ?: "",
            hash = intent.getStringExtra("EXIT_VERIFIER_HASH") ?: "",
            iterations = intent.getIntExtra("EXIT_VERIFIER_ITERATIONS", 0)
        )
        binding.tvSessionCode.text = sessionCode
        if (sessionId.isBlank() || sessionToken.isBlank() ||
            !sessionCode.matches(Regex("^\\d{2}$")) ||
            exitPasswordVerifier?.salt.isNullOrBlank() ||
            exitPasswordVerifier?.hash.isNullOrBlank() ||
            (exitPasswordVerifier?.iterations ?: 0) <= 0
        ) {
            Toast.makeText(this, "Sesi ujian tidak valid. Scan QR baru dari pengawas!", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val integrity = IntegrityDetector.inspect(this)
        lastIntegrity = integrity
        if (integrity.tampered) {
            AlertDialog.Builder(this)
                .setTitle("Aplikasi tidak resmi")
                .setMessage(
                    "Tanda tangan aplikasi Exambro tidak cocok dengan versi resmi sekolah. Lapor ke pengawas."
                )
                .setCancelable(false)
                .setPositiveButton("TUTUP") { _, _ -> finish() }
                .show()
            return
        }
        if (ShizukuDetector.inspect(this).blockStart) {
            AlertDialog.Builder(this)
                .setTitle("Shizuku aktif")
                .setMessage("Ujian tidak bisa dimulai karena server Shizuku terdeteksi aktif. Lapor ke pengawas.")
                .setCancelable(false)
                .setPositiveButton("TUTUP") { _, _ -> finish() }
                .show()
            return
        }

        val blockedServices = ExamSecurity.blockedAccessibilityServices(this)
        if (blockedServices.isNotEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Aksesibilitas asing aktif")
                .setMessage("Matikan dulu layanan ini, lalu ulangi scan QR:\n\n" + blockedServices.joinToString("\n"))
                .setCancelable(false)
                .setPositiveButton("TUTUP") { _, _ -> finish() }
                .show()
            return
        }

        setupWebView(intent.getStringExtra("TARGET_URL") ?: "")
        setupPasswordKeypad()
        setupCleanTouchGate()

        startLockTask()
        setupBatteryAndNetwork()
        networkHandler.post(pingRunnable)
        securityHandler.post(securityRunnable)
        pollHandler.postDelayed(pollRunnable, pollAfterMs)

        // Kunci seketika saat status aksesibilitas berubah, tidak menunggu
        // polling 2 detik berikutnya.
        val accessibilityManager =
            getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        val listener = AccessibilityManager.AccessibilityStateChangeListener {
            enforceAccessibilityBlock()
        }
        accessibilityListener = listener
        accessibilityManager?.addAccessibilityStateChangeListener(listener)

        // Peringatan saat user swipe dari tepi layar (memunculkan navigation bar):
        // di mode immersive, swipe itu sendiri tidak memicu callback lain,
        // jadi dengarkan perubahan visibilitas system UI.
        @Suppress("DEPRECATION")
        window.decorView.setOnSystemUiVisibilityChangeListener { visibility ->
            val navVisible = (visibility and View.SYSTEM_UI_FLAG_HIDE_NAVIGATION) == 0
            // Keyboard Form yang terbuka juga bisa memunculkan nav bar;
            // itu bukan swipe, jadi jangan dihitung pelanggaran. Beri
            // jeda sesudah keyboard menutup dan abaikan saat jendela
            // tidak fokus (dialog pemilih tanggal/dropdown).
            if (isImeVisible()) lastImeVisibleMs = System.currentTimeMillis()
            val imeGrace = System.currentTimeMillis() - lastImeVisibleMs < 600
            if (navVisible && !isExiting && !isImeVisible() && !imeGrace && hasWindowFocus()) {
                val now = System.currentTimeMillis()
                if (now - lastUiRevealWarningMs > 3000) {
                    lastUiRevealWarningMs = now
                    triggerAlarm()
                }
            }
        }

        // HIDE FAB SAAT SCROLL
        binding.webView.setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
            if (scrollY > oldScrollY && !isFabHidden) {
                isFabHidden = true
                binding.btnKeluarFloat.animate().translationY(300f).setDuration(250).start()
            } else if (scrollY < oldScrollY && isFabHidden) {
                isFabHidden = false
                binding.btnKeluarFloat.animate().translationY(0f).setDuration(250).start()
            }
        }

        binding.btnKeluarFloat.setOnClickListener { view ->
            view.animate().scaleX(0.85f).scaleY(0.85f).setDuration(100).withEndAction {
                view.animate().scaleX(1f).scaleY(1f).setDuration(100).start()
                binding.exitOverlay.visibility = View.VISIBLE
                binding.etPassword.requestFocus()
            }.start()
        }

        binding.btnBatalKeluar.setOnClickListener {
            if (overlayBlocked || securityBlocked) {
                showWarning("MASUKKAN SANDI PENGAWAS!")
                return@setOnClickListener
            }
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            if (am.lockTaskModeState == ActivityManager.LOCK_TASK_MODE_NONE) {
                showWarning("MASUKKAN SANDI! ANDA MELANGGAR ATURAN!")
            } else {
                binding.exitOverlay.visibility = View.GONE
                cheatCount = 0
            }
        }

        binding.btnKonfirmasiKeluar.setOnClickListener {
            val candidate = binding.etPassword.text.toString()
            val verifier = exitPasswordVerifier
            if (verifier == null) {
                binding.etPassword.error = "Sandi tidak tersedia!"
                return@setOnClickListener
            }
            binding.btnKonfirmasiKeluar.isEnabled = false
            Thread {
                val ok = PasswordVerifier.verify(candidate, verifier)
                runOnUiThread {
                    binding.btnKonfirmasiKeluar.isEnabled = true
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (ok) exitApp() else {
                        binding.etPassword.error = "Sandi Salah!"
                        triggerAlarm()
                    }
                }
            }.start()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Back saat keyboard Form terbuka hanya menutup keyboard,
                // bukan pelanggaran.
                if (isImeVisible()) {
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE)
                        as android.view.inputmethod.InputMethodManager
                    imm.hideSoftInputFromWindow(binding.root.windowToken, 0)
                    return
                }
                val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                if (am.lockTaskModeState == ActivityManager.LOCK_TASK_MODE_NONE) {
                    triggerMaxAlarm()
                } else if (binding.exitOverlay.visibility == View.VISIBLE && !overlayBlocked && !securityBlocked) {
                    binding.exitOverlay.visibility = View.GONE
                    cheatCount = 0
                } else {
                    triggerAlarm()
                }
            }
        })
    }

    private fun pollSession() {
        if (isExiting || isFinishing || isDestroyed || pollInFlight) return
        pollInFlight = true
        val state = if (overlayBlocked || securityBlocked) "locked" else "active"
        val violation = lastViolation
        val integrity = lastIntegrity
        Thread {
            try {
                val result = ExamSessionApi.poll(sessionId, sessionToken, state, violation, integrity)
                runOnUiThread {
                    pollInFlight = false
                    if (isExiting || isFinishing || isDestroyed) return@runOnUiThread
                    pollAfterMs = result.pollAfterMs
                    when (result.status.lowercase()) {
                        "released" -> {
                            Toast.makeText(this, "Kode $sessionCode dilepas pengawas.", Toast.LENGTH_LONG).show()
                            exitApp()
                        }
                        "closed" -> {
                            Toast.makeText(this, "Sesi ujian ditutup pengawas.", Toast.LENGTH_LONG).show()
                            exitApp()
                        }
                        else -> pollHandler.postDelayed(pollRunnable, pollAfterMs)
                    }
                }
            } catch (_: Exception) {
                runOnUiThread {
                    pollInFlight = false
                    // Gangguan jaringan sesaat tidak mengunci/mengeluarkan
                    // siswa; coba lagi pada siklus berikutnya.
                    if (!isExiting && !isFinishing && !isDestroyed) {
                        pollHandler.postDelayed(pollRunnable, pollAfterMs)
                    }
                }
            }
        }.start()
    }

    private fun enforceIntegrityBlock(): Boolean {
        if (!::binding.isInitialized || isExiting) return false
        val integrity = IntegrityDetector.inspect(this)
        lastIntegrity = integrity
        // Root signals hanya memperbarui telemetri poll/dashboard.
        if (!integrity.tampered) return false
        val wasBlocked = securityBlocked
        securityBlocked = true
        lastViolation = "Aplikasi Exambro tidak resmi/termodifikasi"
        binding.webView.onPause()
        binding.webView.visibility = View.INVISIBLE
        binding.cleanTouchGate.visibility = View.GONE
        binding.btnBatalKeluar.visibility = View.GONE
        binding.exitOverlay.visibility = View.VISIBLE
        binding.etPassword.requestFocus()
        if (!wasBlocked) {
            showWarning("APLIKASI TIDAK RESMI: UJIAN DIKUNCI")
        }
        return true
    }

    private fun enforceShizukuBlock(): Boolean {
        if (!::binding.isInitialized || isExiting) return false
        if (!ShizukuDetector.inspect(this).blockStart) return false
        val wasBlocked = securityBlocked
        securityBlocked = true
        lastViolation = "Shizuku aktif"
        binding.webView.onPause()
        binding.webView.visibility = View.INVISIBLE
        binding.cleanTouchGate.visibility = View.GONE
        binding.btnBatalKeluar.visibility = View.GONE
        binding.exitOverlay.visibility = View.VISIBLE
        binding.etPassword.requestFocus()
        if (!wasBlocked) showWarning("SHIZUKU AKTIF: UJIAN DIKUNCI")
        return true
    }

    private fun isImeVisible(): Boolean {
        if (ViewCompat.getRootWindowInsets(binding.root)
                ?.isVisible(WindowInsetsCompat.Type.ime()) == true
        ) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return false
        val rect = android.graphics.Rect()
        binding.root.getWindowVisibleDisplayFrame(rect)
        val screenHeight = binding.root.rootView.height
        return screenHeight > 0 && screenHeight - rect.bottom > screenHeight * 0.15
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val obscured = (event.flags and MotionEvent.FLAG_WINDOW_IS_OBSCURED) != 0
        // FLAG_WINDOW_IS_PARTIALLY_OBSCURED ada sejak Android 10 (Q). Di
        // Android 10-11 flag ini pendeteksi utama handle melayang, tapi
        // keyboard IME yang terbuka juga bisa memicunya, jadi lewati cek
        // parsial saat IME tampil (cek obscured penuh tetap jalan).
        val partiallyObscured = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            (event.flags and MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED) != 0
        // Saat ujian sudah terkunci (panel sandi tampil), sentuhan parsial
        // dibiarkan lewat supaya pengawas tetap bisa mengetik sandi walau
        // handle overlay masih ada; soal sudah tersembunyi di balik kunci.
        val locked = overlayBlocked || securityBlocked
        if (obscured || (partiallyObscured && !isImeVisible() && !locked)) {
            enforceOverlayBlock()
            return true
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            or View.SYSTEM_UI_FLAG_FULLSCREEN
                    )
            if (enforceAccessibilityBlock()) return
            if (focusLostDuringExam) {
                focusLostDuringExam = false
                if (stoppedDuringExam) {
                    stoppedDuringExam = false
                    enforceOverlayBlock()
                    return
                }
                // Fokus hilang tanpa activity berhenti = dialog sistem
                // (mis. pemilih tanggal Form), bukan keluar aplikasi:
                // jangan jalankan alarm pinning di bawah.
                return
            }
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            if (am.lockTaskModeState == ActivityManager.LOCK_TASK_MODE_NONE) {
                if (isFirstLaunch) {
                    // Pinning ditolak di awal: ujian tetap dianggap sudah
                    // berjalan supaya kehilangan fokus / keluar aplikasi
                    // tetap mengunci layar (sebelumnya examFocusEstablished
                    // tetap false sehingga kunci fokus tidak pernah jalan).
                    isFirstLaunch = false
                    examFocusEstablished = true
                } else {
                    triggerMaxAlarm()
                }
            } else {
                isFirstLaunch = false
                examFocusEstablished = true
                wasPinned = true
            }
        } else {
            isFirstLaunch = false
            // Kehilangan fokus saja tidak mengunci: dialog sistem seperti
            // pemilih tanggal pada isian Form juga mengambil fokus.
            // Kunci keras hanya bila activity benar-benar berhenti
            // (siswa keluar aplikasi), lihat onStop.
            if (examFocusEstablished && !isExiting) {
                focusLostDuringExam = true
            }
        }
    }

    // Tombol navigasi (Home/Recents) juga memicu peringatan, bukan cuma swipe/back.
    override fun onStop() {
        super.onStop()
        if (examFocusEstablished && !isExiting) {
            stoppedDuringExam = true
            enforceOverlayBlock()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!isExiting) triggerAlarm()
    }

    private fun checkActiveInternetAndPing() {
        Thread {
            var pingResult = -1L
            try {
                val startTime = System.currentTimeMillis()
                val socket = Socket()
                socket.connect(InetSocketAddress("exambro.smpn1damai.web.id", 443), 2500)
                pingResult = System.currentTimeMillis() - startTime
                socket.close()
            } catch (e: Exception) { pingResult = -1L }
            runOnUiThread {
                updateSignalUI(pingResult)
                // Ping adaptif hemat baterai: koneksi sehat cukup dicek
                // tiap 30 detik; ping jelek/gagal baru rapat tiap 5 detik.
                if (!isExiting && !isFinishing && !isDestroyed) {
                    val nextDelayMs = if (pingResult in 0..300) 30_000L else 5_000L
                    networkHandler.removeCallbacks(pingRunnable)
                    networkHandler.postDelayed(pingRunnable, nextDelayMs)
                }
            }
        }.start()
    }

    private fun updateSignalUI(ping: Long) {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val cap = cm.getNetworkCapabilities(cm.activeNetwork)
        if (cap != null && ping != -1L) {
            when {
                ping < 100 -> {
                    binding.dotOnline.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#22C55E"))
                    binding.tvSignalWarn.visibility = View.GONE
                }
                ping in 100..300 -> {
                    binding.dotOnline.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#FFC107"))
                    binding.tvSignalWarn.text = "Ping ${ping}ms"
                    binding.tvSignalWarn.setTextColor(Color.parseColor("#FFC107"))
                    binding.tvSignalWarn.visibility = View.VISIBLE
                }
                else -> {
                    binding.dotOnline.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#FF5252"))
                    binding.tvSignalWarn.text = "Koneksi buruk"
                    binding.tvSignalWarn.setTextColor(Color.parseColor("#FF5252"))
                    binding.tvSignalWarn.visibility = View.VISIBLE
                }
            }
        } else {
            binding.dotOnline.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#FF5252"))
            binding.tvSignalWarn.text = "Tidak ada koneksi"
            binding.tvSignalWarn.setTextColor(Color.parseColor("#FF5252"))
            binding.tvSignalWarn.visibility = View.VISIBLE
        }
    }

    private fun triggerMaxAlarm() {
        // Jalur pinning tidak aktif: langsung mengunci, soal disembunyikan,
        // tombol BATAL hilang, dan satu-satunya jalan keluar adalah sandi
        // pengawas.
        enforceOverlayBlock()
        showWarning("PELANGGARAN: PINNING DITOLAK!")
    }

    private fun triggerSwipeMaxAlarm() {
        // Jalur hitungan swipe: popup sandi yang sama, tetapi tombol BATAL
        // tetap ada karena pemicu swipe bisa palsu (mis. nav bar muncul
        // saat siswa mengisi Form). Soal tidak disembunyikan; kunci keras
        // hanya untuk overlay, aksesibilitas, pinning lepas, dan keluar
        // aplikasi.
        if (overlayBlocked || securityBlocked) return
        binding.btnBatalKeluar.visibility = View.VISIBLE
        binding.exitOverlay.visibility = View.VISIBLE
        binding.etPassword.requestFocus()
        showWarning("Dilarang Swipe! (3/3)")
    }

    private fun triggerAlarm() {
        if (overlayBlocked || securityBlocked) return
        cheatCount++
        if (cheatCount < 3) {
            showWarning("Dilarang Swipe! ($cheatCount/3)")
        } else {
            triggerSwipeMaxAlarm()
        }
    }

    private fun setupPasswordKeypad() {
        binding.etPassword.setText("")
        val rows = listOf("1234567890", "QWERTYUIOP", "ASDFGHJKL", "ZXCVBNM")
        for ((index, row) in rows.withIndex()) {
            val rowLayout = LinearLayout(this)
            rowLayout.orientation = LinearLayout.HORIZONTAL
            rowLayout.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            if (index == 2) rowLayout.addView(spacer(0.5f))
            if (index == 3) rowLayout.addView(spacer(1.5f))
            for (ch in row) {
                rowLayout.addView(keyButton(ch.toString(), 1f) {
                    val current = binding.etPassword.text.toString()
                    if (current.length < 12) binding.etPassword.setText(current + ch)
                })
            }
            if (index == 2) rowLayout.addView(spacer(0.5f))
            if (index == 3) {
                rowLayout.addView(keyButton("⌫", 1.5f) {
                    val current = binding.etPassword.text.toString()
                    if (current.isNotEmpty()) binding.etPassword.setText(current.dropLast(1))
                })
            }
            binding.keypadContainer.addView(rowLayout)
        }
    }

    private fun spacer(weight: Float): View {
        val view = View(this)
        view.layoutParams = LinearLayout.LayoutParams(0, dp(54), weight)
        return view
    }

    private fun keyButton(label: String, weight: Float, onClick: () -> Unit): Button {
        val button = Button(this)
        button.text = label
        button.textSize = 20f
        button.isAllCaps = false
        button.setTextColor(Color.rgb(17, 17, 17))
        button.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        button.minWidth = 0
        button.minHeight = 0
        button.setPadding(0, 0, 0, 0)
        val bg = android.graphics.drawable.GradientDrawable()
        bg.shape = android.graphics.drawable.GradientDrawable.RECTANGLE
        bg.cornerRadius = dp(8).toFloat()
        bg.setColor(if (label == "⌫") Color.rgb(199, 205, 214) else Color.WHITE)
        bg.setStroke(dp(1), Color.rgb(160, 168, 180))
        button.background = bg
        button.stateListAnimator = null
        val params = LinearLayout.LayoutParams(0, dp(56), weight)
        params.setMargins(dp(2), dp(3), dp(2), dp(3))
        button.layoutParams = params
        button.setOnClickListener { onClick() }
        return button
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun setupCleanTouchGate() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            cleanTouchVerified = true
            return
        }
        binding.webView.visibility = View.INVISIBLE
        binding.webView.onPause()
        binding.cleanTouchGate.visibility = View.VISIBLE
        binding.btnVerifyCleanTouch.filterTouchesWhenObscured = true
        binding.btnVerifyCleanTouch.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                val obscured = (event.flags and MotionEvent.FLAG_WINDOW_IS_OBSCURED) != 0
                val partiallyObscured = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    (event.flags and MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED) != 0
                if (obscured || partiallyObscured) {
                    enforceOverlayBlock()
                    return@setOnTouchListener true
                }
            }
            false
        }
        binding.btnVerifyCleanTouch.setOnClickListener {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val pinningActive = am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
            if (!hasWindowFocus() || !pinningActive) {
                enforceOverlayBlock()
                return@setOnClickListener
            }
            if (enforceAccessibilityBlock()) return@setOnClickListener
            cleanTouchVerified = true
            binding.cleanTouchGate.visibility = View.GONE
            binding.webView.visibility = View.VISIBLE
            binding.webView.onResume()
        }
    }

    private fun enforceOverlayBlock() {
        if (!::binding.isInitialized || isExiting) return
        val wasBlocked = overlayBlocked
        overlayBlocked = true
        if (lastViolation.isNullOrBlank()) lastViolation = "Overlay/pinning/keluar aplikasi"
        binding.webView.onPause()
        binding.webView.visibility = View.INVISIBLE
        binding.cleanTouchGate.visibility = View.GONE
        binding.btnBatalKeluar.visibility = View.GONE
        binding.exitOverlay.visibility = View.VISIBLE
        binding.etPassword.requestFocus()
    }

    private fun enforceAccessibilityBlock(): Boolean {
        val blockedServices = ExamSecurity.blockedAccessibilityServices(this)
        if (blockedServices.isEmpty()) {
            // Latch: sekali terdeteksi di tengah ujian, kunci tidak terbuka
            // sendiri walau layanan aksesibilitasnya dimatikan lagi (mis.
            // lewat tombol notifikasi). Satu-satunya jalan keluar adalah
            // sandi pengawas (keluar + scan ulang).
            return securityBlocked
        }

        val wasBlocked = securityBlocked
        securityBlocked = true
        lastViolation = "Aksesibilitas asing aktif"
        binding.webView.onPause()
        binding.webView.visibility = View.INVISIBLE
        binding.btnBatalKeluar.visibility = View.GONE
        binding.exitOverlay.visibility = View.VISIBLE
        binding.etPassword.requestFocus()
        if (!wasBlocked) {
            showWarning("AKSESIBILITAS ASING AKTIF: " + blockedServices.joinToString(", "))
        }
        return true
    }

    private fun setupWebView(url: String) {
        val settings = binding.webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        // Halaman ujian selalu http(s); akses file/content lokal dimatikan.
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        @Suppress("DEPRECATION")
        settings.allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        settings.allowUniversalAccessFromFileURLs = false
        // Ini penting banget biar Google ngenalin webview kita dan ngizinin login
        settings.userAgentString = settings.userAgentString.replace("; wv", "")

        binding.webView.isLongClickable = true
        binding.webView.setOnLongClickListener { true }
        binding.webView.filterTouchesWhenObscured = true
        // Android 14+: sembunyikan isi WebView dari layanan aksesibilitas
        // non-tool (mis. Floatee "Ask AI reads protected apps as text").
        // Layanan bantu resmi (accessibility tool) tetap bisa membaca.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            binding.webView.setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
        } else {
            // Android <14 tidak punya setAccessibilityDataSensitive; sembunyikan
            // isi WebView dari pohon aksesibilitas supaya layanan asing tidak
            // bisa membaca soal sebagai teks.
            binding.webView.importantForAccessibility =
                View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }

        binding.webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                // Hanya http/https yang boleh dimuat di WebView ujian;
                // skema lain (file, intent, javascript, dll) diblokir.
                val scheme = request?.url?.scheme?.lowercase()
                return scheme != "http" && scheme != "https"
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val js = """
                    (function(){
                      var style=document.createElement('style');
                      style.innerHTML='*{ -webkit-user-select:none !important; user-select:none !important; -webkit-touch-callout:none !important; } input,textarea{ -webkit-user-select:text !important; user-select:text !important; }';
                      document.head.appendChild(style);
                      ['contextmenu','selectstart','copy'].forEach(function(ev){
                        document.addEventListener(ev,function(e){
                          var t=e.target;
                          if(t&&(t.tagName==='INPUT'||t.tagName==='TEXTAREA')) return;
                          e.preventDefault();
                        },true);
                      });
                    })();
                """.trimIndent()
                view?.evaluateJavascript(js, null)
            }
        }
        binding.webView.loadUrl(url)
    }

    private fun setupBatteryAndNetwork() {
        batteryReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
                if (level != -1 && scale != -1) {
                    val pct = level * 100 / scale
                    binding.tvBattery.text = "$pct%"
                }
            }
        }
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }

    private fun exitApp() {
        // HAPUS KODE COOKIE DI SINI. Dibiarkan kosong biar riwayat login nempel.
        isExiting = true
        networkHandler.removeCallbacks(pingRunnable)
        securityHandler.removeCallbacks(securityRunnable)
        pollHandler.removeCallbacks(pollRunnable)
        try { stopLockTask() } catch (_: Exception) {}
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(batteryReceiver) } catch (e: Exception) {}
        accessibilityListener?.let {
            (getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager)
                ?.removeAccessibilityStateChangeListener(it)
        }
        networkHandler.removeCallbacks(pingRunnable)
        securityHandler.removeCallbacks(securityRunnable)
        pollHandler.removeCallbacks(pollRunnable)
    }
}