package com.smpn1damai.exambro

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.provider.Settings
import android.view.accessibility.AccessibilityManager

object ExamSecurity {
    fun blockedAccessibilityServices(context: Context): List<String> {
        val packageManager = context.packageManager
        val blocked = linkedMapOf<String, String>()

        fun addService(packageName: String?, label: String?) {
            if (packageName.isNullOrBlank() || packageName == context.packageName) return
            val appInfo = try {
                packageManager.getApplicationInfo(packageName, 0)
            } catch (e: Exception) {
                null
            }
            // Entri usang dari aplikasi yang sudah di-uninstall tidak
            // bisa dimatikan siswa; abaikan, jangan blokir.
            if (appInfo == null) return
            val isSystem =
                (appInfo.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
            if (isSystem) return

            val appLabel = try {
                appInfo?.let { packageManager.getApplicationLabel(it).toString() }
            } catch (e: Exception) {
                null
            }
            val cleanLabel = label?.takeIf { it.isNotBlank() } ?: appLabel
            blocked[packageName] = if (cleanLabel.isNullOrBlank() || cleanLabel == packageName) {
                packageName
            } else {
                "$cleanLabel ($packageName)"
            }
        }

        val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        manager?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            ?.forEach { info ->
                val serviceInfo = info.resolveInfo?.serviceInfo
                val label = try {
                    info.resolveInfo?.loadLabel(packageManager)?.toString()
                } catch (e: Exception) {
                    null
                }
                addService(serviceInfo?.packageName, label)
            }

        // Di sebagian HP string ENABLED_ACCESSIBILITY_SERVICES bisa
        // menyimpan nama paket lama walau aksesibilitas global sudah mati;
        // parsing string hanya bila ACCESSIBILITY_ENABLED == 1 supaya
        // siswa yang sudah mematikan layanan tidak salah terblokir.
        val accessibilityEnabled = try {
            Settings.Secure.getInt(
                context.contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                0
            ) == 1
        } catch (e: Exception) {
            true
        }
        val enabledSetting = if (!accessibilityEnabled) null else try {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
        } catch (e: Exception) {
            null
        }
        enabledSetting?.split(':')?.forEach { flattened ->
            val component = ComponentName.unflattenFromString(flattened) ?: return@forEach
            val label = try {
                packageManager.getServiceInfo(component, PackageManager.GET_META_DATA)
                    .loadLabel(packageManager).toString()
            } catch (e: Exception) {
                null
            }
            addService(component.packageName, label)
        }

        return blocked.values.toList()
    }
}
