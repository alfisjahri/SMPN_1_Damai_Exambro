package com.smpn1damai.exambro

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

object UpdateGate {
    data class Decision(
        val blocked: Boolean,
        val message: String,
        val downloadUrl: String
    )

    private const val POLICY_URL = "https://exambro.smpn1damai.web.id/version.json"
    private const val DEFAULT_DOWNLOAD_URL = "https://exambro.smpn1damai.web.id/"
    private const val DEFAULT_MESSAGE = "Versi Exambro ini sudah kedaluarsa. Install versi terbaru dulu."
    private const val PREFS = "update_gate"

    fun check(context: Context, callback: (Decision) -> Unit) {
        Thread {
            val decision = checkSync(context.applicationContext)
            Handler(Looper.getMainLooper()).post { callback(decision) }
        }.start()
    }

    private fun checkSync(context: Context): Decision {
        val currentVersionCode = currentVersionCode(context)
        val policy = fetchPolicy(context) ?: cachedPolicy(context)
        if (policy == null) {
            return Decision(false, DEFAULT_MESSAGE, DEFAULT_DOWNLOAD_URL)
        }

        val now = System.currentTimeMillis()
        val belowMinimum = currentVersionCode < policy.minVersionCode
        val expired = policy.expiresAtEpochMillis > 0L &&
            now > policy.expiresAtEpochMillis &&
            currentVersionCode < policy.expiresBelowVersionCode

        return Decision(
            blocked = belowMinimum || expired,
            message = policy.message.ifBlank { DEFAULT_MESSAGE },
            downloadUrl = policy.downloadUrl.ifBlank { DEFAULT_DOWNLOAD_URL }
        )
    }

    private data class Policy(
        val minVersionCode: Long,
        val expiresAtEpochMillis: Long,
        val expiresBelowVersionCode: Long,
        val downloadUrl: String,
        val message: String
    )

    private fun fetchPolicy(context: Context): Policy? {
        var connection: HttpURLConnection? = null
        return try {
            val url = URL(POLICY_URL + "?ts=" + System.currentTimeMillis())
            connection = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 2500
                readTimeout = 2500
                useCaches = false
                setRequestProperty("Cache-Control", "no-cache")
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            // downloadUrl dibuka via ACTION_VIEW: hanya terima https di
            // host resmi, selain itu pakai default.
            val rawDownloadUrl = json.optString("downloadUrl", DEFAULT_DOWNLOAD_URL)
            val safeDownloadUrl = try {
                val u = URL(rawDownloadUrl)
                if (u.protocol == "https" && u.host == "exambro.smpn1damai.web.id") rawDownloadUrl
                else DEFAULT_DOWNLOAD_URL
            } catch (e: Exception) { DEFAULT_DOWNLOAD_URL }
            val policy = Policy(
                minVersionCode = json.optLong("minVersionCode", 0L),
                expiresAtEpochMillis = json.optLong("expiresAtEpochMillis", 0L),
                expiresBelowVersionCode = json.optLong("expiresBelowVersionCode", 0L),
                downloadUrl = safeDownloadUrl,
                message = json.optString("message", DEFAULT_MESSAGE)
            )
            cachePolicy(context, policy)
            policy
        } catch (e: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun cachePolicy(context: Context, policy: Policy) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong("minVersionCode", policy.minVersionCode)
            .putLong("expiresAtEpochMillis", policy.expiresAtEpochMillis)
            .putLong("expiresBelowVersionCode", policy.expiresBelowVersionCode)
            .putString("downloadUrl", policy.downloadUrl)
            .putString("message", policy.message)
            .putLong("fetchedAt", System.currentTimeMillis())
            .apply()
    }

    private fun cachedPolicy(context: Context): Policy? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.contains("fetchedAt")) return null
        return Policy(
            minVersionCode = prefs.getLong("minVersionCode", 0L),
            expiresAtEpochMillis = prefs.getLong("expiresAtEpochMillis", 0L),
            expiresBelowVersionCode = prefs.getLong("expiresBelowVersionCode", 0L),
            downloadUrl = prefs.getString("downloadUrl", DEFAULT_DOWNLOAD_URL) ?: DEFAULT_DOWNLOAD_URL,
            message = prefs.getString("message", DEFAULT_MESSAGE) ?: DEFAULT_MESSAGE
        )
    }

    private fun currentVersionCode(context: Context): Long {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
        } catch (e: Exception) {
            0L
        }
    }
}
