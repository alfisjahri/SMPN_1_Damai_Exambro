package com.smpn1damai.exambro

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

class SplashActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_splash)
        findViewById<TextView>(R.id.splashVersion).text = "Versi " + packageManager.getPackageInfo(packageName, 0).versionName

        Handler(Looper.getMainLooper()).postDelayed({
            UpdateGate.check(this) { decision ->
                if (isFinishing || isDestroyed) return@check
                if (decision.blocked) {
                    AlertDialog.Builder(this)
                        .setTitle("Update wajib")
                        .setMessage(decision.message)
                        .setCancelable(false)
                        .setPositiveButton("UPDATE") { _, _ ->
                            try {
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(decision.downloadUrl)))
                            } catch (e: Exception) {
                                Toast.makeText(this, "Gagal membuka halaman download", Toast.LENGTH_LONG).show()
                            }
                            finish()
                        }
                        .setNegativeButton("TUTUP") { _, _ -> finish() }
                        .show()
                } else {
                    startActivity(Intent(this, ScannerActivity::class.java))
                    finish()
                }
            }
        }, 2000)
    }
}
