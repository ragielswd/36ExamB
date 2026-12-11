package com.example.security

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Process
import android.util.Patterns
import androidx.core.content.ContextCompat

/**
 * Utilitas terpusat untuk memverifikasi keamanan dan kesiapan perangkat
 * sebelum maupun selama sesi ujian berlangsung.
 */
object DeviceSecurityChecker {

    enum class BluetoothStatus {
        PASS_OFF,
        PASS_UNSUPPORTED,
        FAIL_ON,
        FAIL_NO_PERMISSION
    }

    data class ReadinessSnapshot(
        val internetConnected: Boolean,
        val bluetoothStatus: BluetoothStatus,
        val overlayAppsDetected: List<String>,
        val isSplitScreenActive: Boolean,
        val isAppPinned: Boolean
    ) {
        val isBluetoothReady: Boolean
            get() = bluetoothStatus == BluetoothStatus.PASS_OFF ||
                bluetoothStatus == BluetoothStatus.PASS_UNSUPPORTED

        val isOverlayReady: Boolean
            get() = overlayAppsDetected.isEmpty()

        val isSplitScreenReady: Boolean
            get() = !isSplitScreenActive

        val arePrerequisitesReady: Boolean
            get() = internetConnected &&
                isBluetoothReady &&
                isOverlayReady &&
                isSplitScreenReady

        val isAllReady: Boolean
            get() = arePrerequisitesReady && isAppPinned
    }

    /**
     * Melakukan evaluasi lengkap 5 syarat kesiapan perangkat secara sinkron:
     * Internet, Bluetooth, Aplikasi Overlay, Split-Screen, dan Pinned App.
     */
    fun evaluateAll(activity: Activity): ReadinessSnapshot {
        return ReadinessSnapshot(
            internetConnected = isInternetConnected(activity),
            bluetoothStatus = getBluetoothStatus(activity),
            overlayAppsDetected = detectThirdPartyOverlayApps(activity),
            isSplitScreenActive = isSplitScreenMode(activity),
            isAppPinned = isAppInPinnedMode(activity)
        )
    }

    /**
     * Memeriksa apakah Activity sedang berjalan dalam mode Split-Screen / Multi-Window.
     */
    fun isSplitScreenMode(activity: Activity): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            activity.isInMultiWindowMode || activity.isInPictureInPictureMode
        } else {
            false
        }
    }

    /**
     * Memeriksa apakah aplikasi saat ini sedang disematkan (Screen Pinning / Lock Task Mode).
     */
    fun isAppInPinnedMode(context: Context): Boolean {
        val activityManager =
            context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            activityManager.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
        } else {
            @Suppress("DEPRECATION")
            activityManager.isInLockTaskMode
        }
    }

    /**
     * Memeriksa apakah perangkat terhubung ke jaringan dengan kapabilitas internet aktif.
     */
    fun isInternetConnected(context: Context): Boolean {
        val connectivityManager =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false

        val activeNetwork = connectivityManager.activeNetwork ?: return false
        val capabilities = connectivityManager.getNetworkCapabilities(activeNetwork) ?: return false

        val hasInternetCapability =
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val hasTransport = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)

        val isValidated = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
                hasTransport
        } else {
            hasTransport
        }

        return hasInternetCapability && isValidated
    }

    /**
     * Memeriksa apakah izin runtime BLUETOOTH_CONNECT sudah diberikan (wajib Android 12+ / API 31+).
     */
    fun hasBluetoothPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    /**
     * Memeriksa status Bluetooth secara aman terhadap izin Android 12+.
     */
    fun getBluetoothStatus(context: Context): BluetoothStatus {
        val bluetoothManager =
            context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter = bluetoothManager?.adapter
            ?: return BluetoothStatus.PASS_UNSUPPORTED

        if (!hasBluetoothPermission(context)) {
            return BluetoothStatus.FAIL_NO_PERMISSION
        }

        return try {
            if (adapter.isEnabled) {
                BluetoothStatus.FAIL_ON
            } else {
                BluetoothStatus.PASS_OFF
            }
        } catch (_: SecurityException) {
            BluetoothStatus.FAIL_NO_PERMISSION
        }
    }

    /**
     * Mendeteksi aplikasi pihak ketiga (non-sistem) yang memiliki izin aktif
     * SYSTEM_ALERT_WINDOW (potensi aplikasi melayang / floating window saat ujian).
     */
    fun detectThirdPartyOverlayApps(context: Context): List<String> {
        val pm = context.packageManager
        val appOpsManager = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
        val launcherIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val candidatePackages: List<PackageInfo> = try {
            val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    launcherIntent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
            }
            resolveInfos
                .mapNotNull { it.activityInfo?.packageName }
                .distinct()
                .mapNotNull { pkgName ->
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            pm.getPackageInfo(
                                pkgName,
                                PackageManager.PackageInfoFlags.of(
                                    PackageManager.GET_PERMISSIONS.toLong()
                                )
                            )
                        } else {
                            @Suppress("DEPRECATION")
                            pm.getPackageInfo(pkgName, PackageManager.GET_PERMISSIONS)
                        }
                    } catch (_: Exception) {
                        null
                    }
                }
        } catch (_: Exception) {
            return emptyList()
        }

        val suspiciousApps = mutableListOf<String>()

        for (pkg in candidatePackages) {
            if (pkg.packageName == context.packageName) continue
            val appInfo = pkg.applicationInfo ?: continue

            // Abaikan aplikasi sistem bawaan dan hanya periksa aplikasi pihak ketiga
            val isSystemApp = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            if (isSystemApp) continue

            val requestedPermissions = pkg.requestedPermissions ?: continue
            val permissionFlags = pkg.requestedPermissionsFlags

            val overlayPermIndex =
                requestedPermissions.indexOf(Manifest.permission.SYSTEM_ALERT_WINDOW)
            if (overlayPermIndex < 0) continue

            val isGrantedViaManifestFlags = permissionFlags != null &&
                overlayPermIndex < permissionFlags.size &&
                (permissionFlags[overlayPermIndex] and PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0

            val isAllowedViaAppOps = checkOverlayAppOpsAllowed(
                appOpsManager = appOpsManager,
                uid = appInfo.uid,
                packageName = pkg.packageName
            )

            if (isGrantedViaManifestFlags || isAllowedViaAppOps) {
                val appLabel = appInfo.loadLabel(pm).toString().ifBlank { pkg.packageName }
                suspiciousApps.add(appLabel)
            }
        }

        return suspiciousApps.distinct().sorted()
    }

    private fun checkOverlayAppOpsAllowed(
        appOpsManager: AppOpsManager?,
        uid: Int,
        packageName: String
    ): Boolean {
        if (appOpsManager == null) return false
        return try {
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOpsManager.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW,
                    uid,
                    packageName
                )
            } else {
                @Suppress("DEPRECATION")
                appOpsManager.checkOpNoThrow(
                    AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW,
                    uid,
                    packageName
                )
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Exception) {
            uid == Process.myUid() && false
        }
    }

    /**
     * Memvalidasi format tautan ujian agar hanya menerima URL HTTP/HTTPS yang sah.
     */
    fun normalizeAndValidateExamUrl(rawInput: String): String? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null

        val candidate = if (
            trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "https://$trimmed"
        }

        val isWebScheme = candidate.startsWith("http://", ignoreCase = true) ||
            candidate.startsWith("https://", ignoreCase = true)
        val hasValidHost = Patterns.WEB_URL.matcher(candidate).matches()

        return if (isWebScheme && hasValidHost) candidate else null
    }

    private var savedInterruptionFilter: Int? = null

    /**
     * Memeriksa apakah aplikasi telah diberi izin mengatur Mode Jangan Ganggu (DND).
     */
    fun isDndAccessGranted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return false
        return nm.isNotificationPolicyAccessGranted
    }

    /**
     * Mengaktifkan Mode Jangan Ganggu (INTERRUPTION_FILTER_ALARMS) agar semua notifikasi
     * dan panggilan dibisukan/disembunyikan selama ujian tanpa membisukan sirine alarm.
     */
    fun enableExamDndMode(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return false
        if (!nm.isNotificationPolicyAccessGranted) return false

        return try {
            val current = nm.currentInterruptionFilter
            if (savedInterruptionFilter == null &&
                current != NotificationManager.INTERRUPTION_FILTER_ALARMS
            ) {
                savedInterruptionFilter = current
            }
            if (current != NotificationManager.INTERRUPTION_FILTER_ALARMS) {
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS)
            }
            true
        } catch (_: SecurityException) {
            false
        }
    }

    /**
     * Mengembalikan mode DND perangkat ke kondisi awal ketika aplikasi ditutup dengan aman.
     */
    fun restorePreviousDndMode(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val previous = savedInterruptionFilter ?: return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        if (!nm.isNotificationPolicyAccessGranted) return

        try {
            nm.setInterruptionFilter(previous)
        } catch (_: SecurityException) {
            // Abaikan jika izin dicabut oleh pengguna
        } finally {
            savedInterruptionFilter = null
        }
    }
}
