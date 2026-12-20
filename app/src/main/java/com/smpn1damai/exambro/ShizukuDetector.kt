package com.smpn1damai.exambro

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import rikka.shizuku.Shizuku

data class ShizukuRisk(
    val binderActive: Boolean,
    val managerTrace: Boolean,
    val adbEnabled: Boolean,
    val wirelessDebuggingEnabled: Boolean
) {
    val blockStart: Boolean
        get() = binderActive ||
            (managerTrace && (adbEnabled || wirelessDebuggingEnabled))
}

object ShizukuDetector {
    // Sebagian besar fork kompatibel memakai package resmi yang sama.
    // Jejak permission di bawah menangkap drop-in replacement itu walau
    // nama aplikasinya diganti. Package berbeda yang terverifikasi
    // ditambahkan eksplisit; jangan menebak applicationId fork lain.
    val knownPackages = listOf(
        "moe.shizuku.privileged.api",
        "shiroikuma.shizuku"
    )

    @Volatile
    private var binderReceived = false
    @Volatile
    private var initialized = false

    fun initialize() {
        if (initialized) return
        initialized = true
        try {
            Shizuku.addBinderReceivedListenerSticky(
                Shizuku.OnBinderReceivedListener { binderReceived = true }
            )
            Shizuku.addBinderDeadListener(
                Shizuku.OnBinderDeadListener { binderReceived = false }
            )
        } catch (_: Throwable) {
            // pingBinder tetap dipakai sebagai fallback.
        }
    }

    fun inspect(context: Context): ShizukuRisk {
        initialize()
        val binderActive = binderReceived || try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
        return ShizukuRisk(
            binderActive = binderActive,
            managerTrace = hasManagerTrace(context),
            adbEnabled = globalSettingEnabled(context, Settings.Global.ADB_ENABLED),
            wirelessDebuggingEnabled = globalSettingEnabled(context, "adb_wifi_enabled")
        )
    }

    private fun hasManagerTrace(context: Context): Boolean {
        val pm = context.packageManager
        for (packageName in knownPackages) {
            try {
                pm.getPackageInfo(packageName, 0)
                return true
            } catch (_: PackageManager.NameNotFoundException) {
                // lanjut
            } catch (_: Exception) {
                // lanjut
            }
        }
        return try {
            val permission = pm.getPermissionInfo(
                "moe.shizuku.manager.permission.API_V23",
                0
            )
            !permission.packageName.isNullOrBlank() &&
                permission.packageName != context.packageName
        } catch (_: Exception) {
            false
        }
    }

    private fun globalSettingEnabled(context: Context, key: String): Boolean {
        return try {
            Settings.Global.getInt(context.contentResolver, key, 0) == 1
        } catch (_: Exception) {
            false
        }
    }
}
