package com.example

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.databinding.ActivityMainBinding
import com.example.security.DeviceSecurityChecker
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar

/**
 * Halaman Utama (Device Readiness Dashboard) untuk memvalidasi 5 syarat kesiapan perangkat
 * (Internet, Bluetooth, Aplikasi Floating, Split-Screen, dan Pinned App)
 * sebelum mengizinkan siswa memulai ujian ke Portal Asesmen.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val READINESS_POLL_INTERVAL_MS = 1000L
    }

    private lateinit var binding: ActivityMainBinding
    private var latestSnapshot: DeviceSecurityChecker.ReadinessSnapshot? = null
    private var isNetworkCallbackRegistered = false
    private var isBluetoothReceiverRegistered = false
    private var hasPromptedDndAccess = false

    private val uiHandler = Handler(Looper.getMainLooper())

    /**
     * Pemantauan berkala ringan agar perubahan status Screen Pinning (Pinned App) dan
     * Split-Screen langsung tercermin secara real-time di dashboard.
     */
    private val readinessPollRunnable = object : Runnable {
        override fun run() {
            refreshDeviceReadiness()
            uiHandler.postDelayed(this, READINESS_POLL_INTERVAL_MS)
        }
    }

    private val connectivityManager by lazy {
        getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }

    /**
     * Callback real-time untuk memantau perubahan koneksi internet tanpa polling manual.
     */
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            runOnUiThread { refreshDeviceReadiness() }
        }

        override fun onLost(network: Network) {
            runOnUiThread { refreshDeviceReadiness() }
        }

        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities
        ) {
            runOnUiThread { refreshDeviceReadiness() }
        }
    }

    /**
     * BroadcastReceiver real-time untuk memantau status ON/OFF modul Bluetooth.
     */
    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                refreshDeviceReadiness()
            }
        }
    }

    /**
     * Launcher izin runtime BLUETOOTH_CONNECT untuk Android 12+ (API 31+).
     */
    private val bluetoothPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            showSnackbar(getString(R.string.bluetooth_permission_denied))
        }
        refreshDeviceReadiness()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()
        setupListeners()
        requestBluetoothPermissionIfNeededOnLaunch()
        activateDndOnStartup()
        refreshDeviceReadiness()
    }

    override fun onStart() {
        super.onStart()
        registerRealtimeMonitors()
    }

    override fun onResume() {
        super.onResume()
        DeviceSecurityChecker.enableExamDndMode(this)
        refreshDeviceReadiness()
        uiHandler.removeCallbacks(readinessPollRunnable)
        uiHandler.postDelayed(readinessPollRunnable, READINESS_POLL_INTERVAL_MS)
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(readinessPollRunnable)
    }

    override fun onStop() {
        super.onStop()
        unregisterRealtimeMonitors()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) {
            DeviceSecurityChecker.restorePreviousDndMode(this)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            refreshDeviceReadiness()
        }
    }

    override fun onMultiWindowModeChanged(
        isInMultiWindowMode: Boolean,
        newConfig: Configuration
    ) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        refreshDeviceReadiness()
    }

    /**
     * Menjaga area aman terhadap status bar, notch kamera, dan navigation bar sistem.
     */
    private fun applySystemBarInsets() {
        val initialHeaderTopPadding = binding.headerContainer.paddingTop
        val initialContentBottomPadding = binding.dashboardContentContainer.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.headerContainer.setPadding(
                binding.headerContainer.paddingLeft,
                initialHeaderTopPadding + systemBars.top,
                binding.headerContainer.paddingRight,
                binding.headerContainer.paddingBottom
            )
            binding.dashboardContentContainer.setPadding(
                binding.dashboardContentContainer.paddingLeft,
                binding.dashboardContentContainer.paddingTop,
                binding.dashboardContentContainer.paddingRight,
                initialContentBottomPadding + systemBars.bottom
            )
            insets
        }
    }

    private fun setupListeners() {
        binding.btnStartExam.setOnClickListener {
            attemptStartExam()
        }

        binding.btnRefreshChecks.setOnClickListener {
            refreshDeviceReadiness()
        }

        binding.btnOverlayAction.setOnClickListener {
            openOverlaySettings()
        }

        binding.btnPinAppAction.setOnClickListener {
            tryStartAppPinning()
        }
    }

    private fun requestBluetoothPermissionIfNeededOnLaunch() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !DeviceSecurityChecker.hasBluetoothPermission(this)
        ) {
            bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }
    }

    /**
     * Mengaktifkan Mode Jangan Ganggu (DND) segera saat aplikasi dijalankan.
     * Jika akses kebijakan DND belum diberikan, arahkan pengguna ke pengaturan sistem.
     */
    private fun activateDndOnStartup() {
        if (DeviceSecurityChecker.enableExamDndMode(this)) return
        if (hasPromptedDndAccess || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return

        hasPromptedDndAccess = true
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dnd_dialog_title)
            .setMessage(R.string.dnd_dialog_message)
            .setPositiveButton(R.string.dnd_dialog_btn_enable) { _, _ ->
                openDndAccessSettings()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openDndAccessSettings() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
            } else {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    /**
     * Mendaftarkan NetworkCallback dan Bluetooth BroadcastReceiver agar status perangkat
     * diperbarui seketika saat ada perubahan konektivitas atau Bluetooth.
     */
    private fun registerRealtimeMonitors() {
        if (!isNetworkCallbackRegistered) {
            try {
                connectivityManager.registerDefaultNetworkCallback(networkCallback)
                isNetworkCallbackRegistered = true
            } catch (_: Exception) {
                isNetworkCallbackRegistered = false
            }
        }

        if (!isBluetoothReceiverRegistered) {
            val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
            ContextCompat.registerReceiver(
                this,
                bluetoothStateReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            isBluetoothReceiverRegistered = true
        }
    }

    private fun unregisterRealtimeMonitors() {
        if (isNetworkCallbackRegistered) {
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback)
            } catch (_: Exception) {
                // Abaikan jika callback sudah dilepas oleh sistem
            }
            isNetworkCallbackRegistered = false
        }

        if (isBluetoothReceiverRegistered) {
            try {
                unregisterReceiver(bluetoothStateReceiver)
            } catch (_: Exception) {
                // Abaikan jika receiver sudah dilepas
            }
            isBluetoothReceiverRegistered = false
        }
    }

    /**
     * Mengevaluasi ulang seluruh 5 indikator kesiapan perangkat dan memperbarui UI dashboard.
     */
    private fun refreshDeviceReadiness(): DeviceSecurityChecker.ReadinessSnapshot {
        val snapshot = DeviceSecurityChecker.evaluateAll(this)
        latestSnapshot = snapshot

        updateInternetRow(snapshot.internetConnected)
        updateBluetoothRow(snapshot.bluetoothStatus)
        updateOverlayRow(snapshot.overlayAppsDetected)
        updateSplitScreenRow(snapshot.isSplitScreenActive)
        updatePinnedAppRow(
            isAppPinned = snapshot.isAppPinned,
            prerequisitesReady = snapshot.arePrerequisitesReady
        )
        updateOverallReadinessState(snapshot.isAllReady)

        return snapshot
    }

    private fun updateInternetRow(connected: Boolean) {
        if (connected) {
            binding.ivInternetStatusIcon.setImageResource(R.drawable.ic_status_check)
            binding.tvInternetStatusDetail.text = getString(R.string.check_internet_pass)
            binding.tvInternetStatusDetail.setTextColor(
                ContextCompat.getColor(this, R.color.status_pass_fg)
            )
        } else {
            binding.ivInternetStatusIcon.setImageResource(R.drawable.ic_status_error)
            binding.tvInternetStatusDetail.text = getString(R.string.check_internet_fail)
            binding.tvInternetStatusDetail.setTextColor(
                ContextCompat.getColor(this, R.color.status_fail_fg)
            )
        }
    }

    private fun updateBluetoothRow(status: DeviceSecurityChecker.BluetoothStatus) {
        when (status) {
            DeviceSecurityChecker.BluetoothStatus.PASS_OFF -> {
                binding.ivBluetoothStatusIcon.setImageResource(R.drawable.ic_status_check)
                binding.tvBluetoothStatusDetail.text = getString(R.string.check_bluetooth_pass)
                binding.tvBluetoothStatusDetail.setTextColor(
                    ContextCompat.getColor(this, R.color.status_pass_fg)
                )
                binding.btnBluetoothAction.visibility = View.GONE
            }

            DeviceSecurityChecker.BluetoothStatus.PASS_UNSUPPORTED -> {
                binding.ivBluetoothStatusIcon.setImageResource(R.drawable.ic_status_check)
                binding.tvBluetoothStatusDetail.text =
                    getString(R.string.check_bluetooth_unavailable)
                binding.tvBluetoothStatusDetail.setTextColor(
                    ContextCompat.getColor(this, R.color.status_pass_fg)
                )
                binding.btnBluetoothAction.visibility = View.GONE
            }

            DeviceSecurityChecker.BluetoothStatus.FAIL_ON -> {
                binding.ivBluetoothStatusIcon.setImageResource(R.drawable.ic_status_error)
                binding.tvBluetoothStatusDetail.text = getString(R.string.check_bluetooth_fail)
                binding.tvBluetoothStatusDetail.setTextColor(
                    ContextCompat.getColor(this, R.color.status_fail_fg)
                )
                binding.btnBluetoothAction.visibility = View.VISIBLE
                binding.btnBluetoothAction.text = getString(R.string.btn_bluetooth_settings)
                binding.btnBluetoothAction.setOnClickListener {
                    openBluetoothSettings()
                }
            }

            DeviceSecurityChecker.BluetoothStatus.FAIL_NO_PERMISSION -> {
                binding.ivBluetoothStatusIcon.setImageResource(R.drawable.ic_status_error)
                binding.tvBluetoothStatusDetail.text = getString(R.string.check_bluetooth_no_perm)
                binding.tvBluetoothStatusDetail.setTextColor(
                    ContextCompat.getColor(this, R.color.status_fail_fg)
                )
                binding.btnBluetoothAction.visibility = View.VISIBLE
                binding.btnBluetoothAction.text = getString(R.string.btn_grant_bluetooth)
                binding.btnBluetoothAction.setOnClickListener {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
                    }
                }
            }
        }
    }

    private fun updateOverlayRow(overlayApps: List<String>) {
        if (overlayApps.isEmpty()) {
            binding.ivOverlayStatusIcon.setImageResource(R.drawable.ic_status_check)
            binding.tvOverlayStatusDetail.text = getString(R.string.check_overlay_pass)
            binding.tvOverlayStatusDetail.setTextColor(
                ContextCompat.getColor(this, R.color.status_pass_fg)
            )
            binding.btnOverlayAction.visibility = View.GONE
        } else {
            val previewNames = overlayApps.take(3).joinToString(", ") +
                if (overlayApps.size > 3) " (+${overlayApps.size - 3})" else ""
            binding.ivOverlayStatusIcon.setImageResource(R.drawable.ic_status_error)
            binding.tvOverlayStatusDetail.text =
                getString(R.string.check_overlay_fail, overlayApps.size, previewNames)
            binding.tvOverlayStatusDetail.setTextColor(
                ContextCompat.getColor(this, R.color.status_fail_fg)
            )
            binding.btnOverlayAction.visibility = View.VISIBLE
        }
    }

    private fun updateSplitScreenRow(isSplitScreenActive: Boolean) {
        if (!isSplitScreenActive) {
            binding.ivSplitScreenStatusIcon.setImageResource(R.drawable.ic_status_check)
            binding.tvSplitScreenStatusDetail.text = getString(R.string.check_split_screen_pass)
            binding.tvSplitScreenStatusDetail.setTextColor(
                ContextCompat.getColor(this, R.color.status_pass_fg)
            )
        } else {
            binding.ivSplitScreenStatusIcon.setImageResource(R.drawable.ic_status_error)
            binding.tvSplitScreenStatusDetail.text = getString(R.string.check_split_screen_fail)
            binding.tvSplitScreenStatusDetail.setTextColor(
                ContextCompat.getColor(this, R.color.status_fail_fg)
            )
        }
    }

    private fun updatePinnedAppRow(isAppPinned: Boolean, prerequisitesReady: Boolean) {
        if (isAppPinned) {
            binding.ivPinnedAppStatusIcon.setImageResource(R.drawable.ic_status_check)
            binding.tvPinnedAppStatusDetail.text = getString(R.string.check_pinned_app_pass)
            binding.tvPinnedAppStatusDetail.setTextColor(
                ContextCompat.getColor(this, R.color.status_pass_fg)
            )
            binding.btnPinAppAction.visibility = View.GONE
        } else {
            binding.ivPinnedAppStatusIcon.setImageResource(R.drawable.ic_status_error)
            binding.btnPinAppAction.visibility = View.VISIBLE
            binding.btnPinAppAction.isEnabled = prerequisitesReady
            binding.btnPinAppAction.alpha = if (prerequisitesReady) 1.0f else 0.45f
            binding.tvPinnedAppStatusDetail.text = if (prerequisitesReady) {
                getString(R.string.check_pinned_app_fail)
            } else {
                getString(R.string.check_pinned_app_wait_others)
            }
            binding.tvPinnedAppStatusDetail.setTextColor(
                ContextCompat.getColor(this, R.color.status_fail_fg)
            )
        }
    }

    /**
     * Meminta sistem Android menyematkan (Screen Pinning / Lock Task) aplikasi ini.
     * Hanya dapat diaktifkan apabila seluruh 4 status kesiapan di atasnya sudah hijau.
     */
    private fun tryStartAppPinning() {
        val current = refreshDeviceReadiness()
        if (!current.arePrerequisitesReady) {
            showSnackbar(getString(R.string.error_pin_prerequisites_not_ready))
            return
        }

        try {
            startLockTask()
        } catch (_: Exception) {
            showPinAppHelpDialog()
            return
        }

        uiHandler.postDelayed({
            if (!isFinishing && !isDestroyed) {
                val snapshot = refreshDeviceReadiness()
                if (!snapshot.isAppPinned && hasWindowFocus()) {
                    showPinAppHelpDialog()
                }
            }
        }, 700L)
    }

    private fun showPinAppHelpDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.pin_app_help_title)
            .setMessage(R.string.pin_app_help_message)
            .setPositiveButton(R.string.btn_open_security_settings) { _, _ ->
                openSecuritySettings()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Mengunci tombol "Mulai Ujian" kecuali seluruh 5 syarat kesiapan perangkat terpenuhi.
     */
    private fun updateOverallReadinessState(allReady: Boolean) {
        binding.btnStartExam.isEnabled = allReady
        binding.btnStartExam.alpha = if (allReady) 1.0f else 0.5f

        if (allReady) {
            binding.tvOverallStatusBadge.text = getString(R.string.badge_ready)
            binding.tvOverallStatusBadge.setBackgroundResource(R.drawable.bg_status_pill_pass)
            binding.tvOverallStatusBadge.setTextColor(
                ContextCompat.getColor(this, R.color.status_pass_fg)
            )
        } else {
            binding.tvOverallStatusBadge.text = getString(R.string.badge_not_ready)
            binding.tvOverallStatusBadge.setBackgroundResource(R.drawable.bg_status_pill_fail)
            binding.tvOverallStatusBadge.setTextColor(
                ContextCompat.getColor(this, R.color.status_fail_fg)
            )
        }
    }

    /**
     * Validasi gerbang akhir sebelum meluncurkan ExamActivity ke Portal Asesmen:
     * hanya mengizinkan masuk jika seluruh 5 syarat kesiapan berwarna hijau.
     */
    private fun attemptStartExam() {
        val snapshot = refreshDeviceReadiness()
        if (!snapshot.isAllReady) {
            showSnackbar(getString(R.string.error_device_not_ready))
            return
        }

        val examIntent = Intent(this, ExamActivity::class.java).apply {
            putExtra(ExamActivity.EXTRA_EXAM_URL, getString(R.string.default_exam_url))
        }
        startActivity(examIntent)
    }

    private fun openBluetoothSettings() {
        try {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun openOverlaySettings() {
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun openSecuritySettings() {
        try {
            startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun showSnackbar(message: String) {
        Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG).show()
    }
}
