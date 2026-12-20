package com.smpn1damai.exambro

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

data class IntegrityReport(
    val signingCertSha256: String?,
    val signingCertsSha256: List<String>,
    val tampered: Boolean,
    val rootScore: Int,
    val rootSignals: List<String>
) {
    // Root/custom ROM hanya telemetri flag dashboard. Skornya tidak
    // pernah memblokir mulai atau mengunci ujian; satu-satunya blokir
    // lokal adalah sertifikat APK yang tidak cocok (speed-bump repack).
    val blockStart: Boolean
        get() = tampered

    fun toJson(): JSONObject = JSONObject()
        .put("signingCertSha256", signingCertSha256 ?: JSONObject.NULL)
        .put("tampered", tampered)
        .put("rootScore", rootScore)
        .put("rootSignals", JSONArray(rootSignals))
}

/**
 * Skor root hanya untuk mengurutkan prioritas flag kuning di dashboard
 * pengawas. Ini laporan klien, bukan bukti HP bersih/root, dan tidak
 * dipakai sebagai ambang blokir lokal maupun server.
 */
object RootSignalScoring {

    val weights: Map<String, Int> = mapOf(
        // Sinyal keras: keberadaannya sangat khas root aktif/terpasang.
        "su_binary_path" to 60,
        "root_manager_path" to 60,
        "magisk_mount" to 60,
        "kernelsu_mount" to 60,
        "apatch_mount" to 60,
        "magisk_package" to 50,
        "kernelsu_package" to 50,
        "apatch_package" to 50,
        "which_su" to 45,
        "dangerous_root_app" to 35,
        // Sinyal pendukung/lunak: hanya berarti bila berkumpul.
        "selinux_permissive" to 30,
        "ro_debuggable" to 25,
        "ro_secure_0" to 25,
        "busybox_path" to 15,
        "test_keys" to 10,
        "verified_boot_not_green" to 10,
        "bootloader_unlocked" to 10
    )

    fun score(signals: Collection<String>): Int =
        signals.toSet().sumOf { weights[it] ?: 0 }

}

object SigningCertPolicy {
    const val EXPECTED_SHA256 =
        "de53f9194fadc33fe4546199af4f5798da898f564d8f861bd2630a102bf3e460"

    fun isTampered(certificatesSha256: Collection<String>): Boolean {
        val normalized = certificatesSha256.map { it.trim().lowercase() }.toSet()
        return EXPECTED_SHA256 !in normalized
    }
}

object IntegrityDetector {
    val rootManagerPackages: Map<String, String> = mapOf(
        "com.topjohnwu.magisk" to "magisk_package",
        "com.topjohnwu.magisk.debug" to "magisk_package",
        "io.github.vvb2060.magisk" to "magisk_package",
        "io.github.huskydg.magisk" to "magisk_package",
        "me.weishu.kernelsu" to "kernelsu_package",
        "com.rifsxd.ksunext" to "kernelsu_package",
        "me.bmax.apatch" to "apatch_package"
    )

    val dangerousRootPackages = listOf(
        "eu.chainfire.supersu",
        "com.noshufou.android.su",
        "com.koushikdutta.superuser",
        "com.thirdparty.superuser",
        "com.yellowes.su",
        "com.kingroot.kinguser",
        "com.kingo.root",
        "com.smedialink.oneclickroot",
        "com.zhiqupk.root.global",
        "com.alephzain.framaroot",
        "com.dimonvideo.luckypatcher"
    )

    private val suPaths = listOf(
        "/system/bin/su", "/system/xbin/su", "/sbin/su", "/system/sbin/su",
        "/vendor/bin/su", "/su/bin/su", "/data/local/xbin/su",
        "/data/local/bin/su", "/data/local/su", "/system/bin/.ext/.su",
        "/system/usr/we-need-root/su", "/cache/su", "/data/su", "/dev/su"
    )

    private val rootManagerPaths = listOf(
        "/data/adb/magisk", "/data/adb/magisk.db", "/data/adb/modules",
        "/data/adb/ksu", "/data/adb/ap", "/data/adb/service.d",
        "/sbin/.magisk", "/sbin/.core", "/debug_ramdisk/.magisk",
        "/data/adb/post-fs-data.d"
    )

    private val busyboxPaths = listOf(
        "/system/bin/busybox", "/system/xbin/busybox", "/sbin/busybox",
        "/vendor/bin/busybox", "/data/local/busybox"
    )

    fun inspect(context: Context): IntegrityReport {
        val certs = signingCertificates(context)
        val signals = linkedSetOf<String>()

        if (suPaths.any { path -> isExecutableFile(path) }) {
            signals += "su_binary_path"
        }
        if (whichSu() != null) signals += "which_su"
        if (rootManagerPaths.any { path -> fileExists(path) }) {
            signals += "root_manager_path"
        }
        signals += mountSignals()
        signals += packageSignals(context)
        if (busyboxPaths.any { path -> isExecutableFile(path) }) {
            signals += "busybox_path"
        }
        if (Build.TAGS?.contains("test-keys") == true) signals += "test_keys"
        if (systemProperty("ro.debuggable") == "1") signals += "ro_debuggable"
        if (systemProperty("ro.secure") == "0") signals += "ro_secure_0"

        val verifiedBoot = systemProperty("ro.boot.verifiedbootstate")
        if (!verifiedBoot.isNullOrBlank() && !verifiedBoot.equals("green", true)) {
            signals += "verified_boot_not_green"
        }
        val flashLocked = systemProperty("ro.boot.flash.locked")
        val vbmetaState = systemProperty("ro.boot.vbmeta.device_state")
        if (flashLocked == "0" || vbmetaState.equals("unlocked", true)) {
            signals += "bootloader_unlocked"
        }
        if (isSelinuxPermissive()) signals += "selinux_permissive"

        val sortedSignals = signals.sorted()
        return IntegrityReport(
            signingCertSha256 = certs.firstOrNull {
                it.equals(SigningCertPolicy.EXPECTED_SHA256, true)
            } ?: certs.firstOrNull(),
            signingCertsSha256 = certs,
            tampered = SigningCertPolicy.isTampered(certs),
            rootScore = RootSignalScoring.score(sortedSignals),
            rootSignals = sortedSignals
        )
    }

    private fun signingCertificates(context: Context): List<String> {
        return try {
            val pm = context.packageManager
            val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val info = pm.getPackageInfo(
                    context.packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES
                )
                val signingInfo = info.signingInfo
                // Hanya signer APK saat ini, bukan riwayat rotasi:
                // sertifikat lama di lineage tidak boleh meloloskan APK
                // yang sekarang ditandatangani pihak lain.
                signingInfo?.apkContentsSigners ?: emptyArray()
            } else {
                @Suppress("DEPRECATION")
                val info = pm.getPackageInfo(
                    context.packageName,
                    PackageManager.GET_SIGNATURES
                )
                @Suppress("DEPRECATION")
                info.signatures ?: emptyArray()
            }
            signatures.map { signature ->
                MessageDigest.getInstance("SHA-256")
                    .digest(signature.toByteArray())
                    .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
            }.distinct()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun packageSignals(context: Context): Set<String> {
        val signals = linkedSetOf<String>()
        for ((packageName, signal) in rootManagerPackages) {
            if (isPackageInstalled(context, packageName)) signals += signal
        }
        if (dangerousRootPackages.any { isPackageInstalled(context, it) }) {
            signals += "dangerous_root_app"
        }
        return signals
    }

    private fun isPackageInstalled(context: Context, packageName: String): Boolean {
        return try {
            context.packageManager.getPackageInfo(packageName, 0)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun mountSignals(): Set<String> {
        val signals = linkedSetOf<String>()
        for (path in listOf("/proc/self/mounts", "/proc/mounts")) {
            val lines = try {
                File(path).readLines()
            } catch (_: Exception) {
                emptyList()
            }
            for (line in lines) {
                val lower = line.lowercase()
                if ("magisk" in lower) signals += "magisk_mount"
                if ("kernelsu" in lower || "/ksu" in lower || " ksu " in lower) {
                    signals += "kernelsu_mount"
                }
                if ("apatch" in lower || "/data/adb/ap" in lower) {
                    signals += "apatch_mount"
                }
            }
            if (signals.isNotEmpty()) break
        }
        return signals
    }

    private fun whichSu(): String? {
        val path = System.getenv("PATH") ?: return null
        for (dir in path.split(':')) {
            if (dir.isBlank()) continue
            val candidate = File(dir, "su")
            if (candidate.isFile && candidate.canExecute()) {
                return candidate.absolutePath
            }
        }
        return null
    }

    private fun isExecutableFile(path: String): Boolean = try {
        val file = File(path)
        file.isFile && file.canExecute()
    } catch (_: Exception) {
        false
    }

    private fun fileExists(path: String): Boolean = try {
        File(path).exists()
    } catch (_: Exception) {
        false
    }

    private fun isSelinuxPermissive(): Boolean = try {
        File("/sys/fs/selinux/enforce").readText().trim() == "0"
    } catch (_: Exception) {
        false
    }

    private fun systemProperty(key: String): String? {
        return try {
            val clazz = Class.forName("android.os.SystemProperties")
            val method = clazz.getMethod("get", String::class.java, String::class.java)
            (method.invoke(null, key, "") as? String)?.trim()?.ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }
}
