package com.example

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.example.databinding.ActivityExamBinding
import com.example.databinding.DialogProctorPinBinding
import com.example.security.DeviceSecurityChecker
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Halaman Ujian Terkunci (Secure WebView + Anti-Cheat + Sirine Alarm).
 * Mencegah screenshot, split-screen, pengurangan volume, aplikasi overlay,
 * aktivasi Bluetooth, serta percobaan keluar aplikasi (Home/Recent Apps).
 */
class ExamActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_EXAM_URL = "extra_exam_url"
        const val PROCTOR_PIN = "ujian3636"
        private const val OVERLAY_WATCHDOG_INTERVAL_MS = 3000L
        private const val MAX_RENDERER_RECOVERIES = 2
        private var activeExitPlayer: MediaPlayer? = null
    }

    private lateinit var binding: ActivityExamBinding
    private lateinit var audioManager: AudioManager

    private var activeWebView: WebView? = null
    private var initialExamUrl: String = ""
    private var currentExamUrl: String = ""
    private var rendererRecoveryCount = 0

    private var mediaPlayer: MediaPlayer? = null
    private var activePinDialog: AlertDialog? = null

    private var isExamFinished = false
    private var isViolationActive = false
    private var isProctorDialogShowing = false
    private var hasGainedInitialFocus = false
    private var isBluetoothReceiverRegistered = false

    private val watchdogHandler = Handler(Looper.getMainLooper())

    /**
     * Watchdog berkala untuk memantau jika ada aplikasi overlay baru muncul
     * atau Bluetooth dinyalakan di tengah sesi ujian.
     */
    private val securityWatchdogRunnable = object : Runnable {
        override fun run() {
            if (!isExamFinished) {
                runLiveEnvironmentChecks()
                watchdogHandler.postDelayed(this, OVERLAY_WATCHDOG_INTERVAL_MS)
            }
        }
    }

    /**
     * BroadcastReceiver real-time untuk memantau perubahan status Bluetooth selama ujian.
     */
    private val examBluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED && !isExamFinished) {
                val state = intent.getIntExtra(
                    BluetoothAdapter.EXTRA_STATE,
                    BluetoothAdapter.ERROR
                )
                if (state == BluetoothAdapter.STATE_ON ||
                    state == BluetoothAdapter.STATE_TURNING_ON
                ) {
                    triggerSecurityViolation(getString(R.string.violation_reason_bluetooth_on))
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 1. Blokir Screenshot, Screen Record, dan preview di Recent Apps
        window.addFlags(
            WindowManager.LayoutParams.FLAG_SECURE or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        )
        WindowCompat.setDecorFitsSystemWindows(window, false)

        super.onCreate(savedInstanceState)
        binding = ActivityExamBinding.inflate(layoutInflater)
        setContentView(binding.root)

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        // 2. Paksa volume ke level maksimal & aktifkan mode layar penuh sticky
        enforceMaxVolume()
        enableImmersiveFullscreen()
        applyCutoutPadding()

        // 3. Blokir tombol Back fisik & gestur Back sistem Android sepenuhnya
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    // Sengaja dikosongkan agar siswa tidak bisa keluar lewat tombol Back sistem
                }
            }
        )

        val examUrl = intent.getStringExtra(EXTRA_EXAM_URL)?.trim().orEmpty()
        if (examUrl.isEmpty()) {
            isExamFinished = true
            finish()
            return
        }

        initialExamUrl = examUrl
        currentExamUrl = examUrl
        activeWebView = binding.webViewExam

        setupControlBar()
        activeWebView?.let { configureAndLoadWebView(it, examUrl, useSoftwareLayer = false) }
        setupViolationOverlayControls()
        checkSplitScreenViolation()
    }

    override fun onStart() {
        super.onStart()
        registerExamReceivers()
        watchdogHandler.removeCallbacks(securityWatchdogRunnable)
        watchdogHandler.postDelayed(securityWatchdogRunnable, OVERLAY_WATCHDOG_INTERVAL_MS)
    }

    override fun onResume() {
        super.onResume()
        activeWebView?.onResume()
        DeviceSecurityChecker.enableExamDndMode(this)
        enforceMaxVolume()
        enableImmersiveFullscreen()
        if (!isExamFinished) {
            checkSplitScreenViolation()
            runLiveEnvironmentChecks()
        }
    }

    override fun onPause() {
        activeWebView?.onPause()
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        watchdogHandler.removeCallbacks(securityWatchdogRunnable)
        unregisterExamReceivers()

        // 4. Deteksi keluar paksa / Home / Recent Apps / Pindah Aplikasi saat ujian belum selesai
        if (!isExamFinished && !isChangingConfigurations) {
            triggerSecurityViolation(getString(R.string.violation_reason_left_app))
        }
    }

    /**
     * Terpicu seketika saat pengguna menekan tombol Home atau Recent Apps untuk meninggalkan aplikasi.
     */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!isExamFinished) {
            triggerSecurityViolation(getString(R.string.violation_reason_left_app))
        }
    }

    /**
     * Memantau kehilangan fokus jendela (mis. muncul pop-up aplikasi lain, chat heads, atau panel sistem).
     * Mengabaikan kehilangan fokus yang sah saat Dialog PIN Pengawas sedang ditampilkan.
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hasGainedInitialFocus = true
            enableImmersiveFullscreen()
        } else if (hasGainedInitialFocus && !isExamFinished && !isProctorDialogShowing) {
            triggerSecurityViolation(getString(R.string.violation_reason_focus_lost))
        }
    }

    /**
     * Mendeteksi apabila pengguna memaksa masuk ke mode Split-Screen / Multi-Window.
     */
    override fun onMultiWindowModeChanged(
        isInMultiWindowMode: Boolean,
        newConfig: Configuration
    ) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        if (isInMultiWindowMode && !isExamFinished) {
            triggerSecurityViolation(getString(R.string.violation_reason_split_screen))
        }
    }

    /**
     * Memblokir tombol volume fisik (Volume Up / Down / Mute) dan tombol App Switch
     * agar siswa tidak bisa mengecilkan suara sirine maupun berpindah aplikasi.
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_MUTE -> {
                enforceMaxVolume()
                true
            }
            KeyEvent.KEYCODE_APP_SWITCH -> {
                if (!isExamFinished) {
                    triggerSecurityViolation(getString(R.string.violation_reason_left_app))
                }
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        watchdogHandler.removeCallbacksAndMessages(null)
        activePinDialog?.dismiss()
        stopSirenAlarm()
        disposeWebView(activeWebView)
        activeWebView = null
    }

    /**
     * Melepaskan WebView dari parent view sebelum memanggil destroy() untuk mencegah
     * race condition pada renderer Chromium saat Activity ditutup.
     */
    private fun disposeWebView(webView: WebView?) {
        if (webView == null) return
        try {
            webView.stopLoading()
            webView.onPause()
            webView.clearHistory()
            webView.removeAllViews()
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        } catch (_: Exception) {
            // Abaikan jika WebView sudah dihancurkan sebelumnya
        }
    }

    /**
     * Mengatur mode layar penuh Immersive Sticky agar status bar dan navigation bar tersembunyi.
     */
    private fun enableImmersiveFullscreen() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    /**
     * Menambahkan padding aman bila perangkat memiliki notch / punch-hole kamera.
     */
    private fun applyCutoutPadding() {
        val initialTop = binding.examControlBar.paddingTop
        ViewCompat.setOnApplyWindowInsetsListener(binding.examControlBar) { view, insets ->
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            view.setPadding(
                view.paddingLeft,
                initialTop + cutout.top,
                view.paddingRight,
                view.paddingBottom
            )
            insets
        }
    }

    /**
     * Memaksa volume STREAM_MUSIC dan STREAM_ALARM ke tingkat maksimal.
     */
    private fun enforceMaxVolume() {
        try {
            val maxMusic = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val maxAlarm = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, maxMusic, 0)
            audioManager.setStreamVolume(AudioManager.STREAM_ALARM, maxAlarm, 0)
        } catch (_: SecurityException) {
            // Abaikan jika perangkat dalam kebijakan Do Not Disturb ketat pada ROM tertentu
        }
    }

    private fun setupControlBar() {
        // 1. Tombol Back WebView: HANYA kembali ke riwayat halaman WebView, tidak keluar ujian
        binding.btnBack.setOnClickListener {
            val webView = activeWebView
            if (webView != null && webView.canGoBack()) {
                webView.goBack()
            }
            updateBackButtonState()
        }

        // 2. Tombol Reload: memuat ulang halaman ujian apabila macet atau koneksi sempat terputus
        binding.btnReload.setOnClickListener {
            reloadOrRecreateWebView()
        }

        binding.btnRetryLoad.setOnClickListener {
            rendererRecoveryCount = 0
            reloadOrRecreateWebView()
        }

        // 3. Tombol Exit: meminta PIN Pengawas sebelum menghentikan alarm atau keluar ujian
        binding.btnExit.setOnClickListener {
            showProctorPinDialog()
        }

        updateBackButtonState()
    }

    private fun reloadOrRecreateWebView() {
        binding.layoutWebError.visibility = View.GONE
        val current = activeWebView
        if (current != null) {
            current.visibility = View.VISIBLE
            if (current.url.isNullOrBlank()) {
                current.loadUrl(currentExamUrl.ifBlank { initialExamUrl })
            } else {
                current.reload()
            }
        } else {
            recreateWebView(useSoftwareLayer = true)
        }
    }

    private fun updateBackButtonState() {
        val canGoBack = activeWebView?.canGoBack() == true
        binding.btnBack.isEnabled = canGoBack
        binding.btnBack.alpha = if (canGoBack) 1.0f else 0.45f
    }

    /**
     * Mengonfigurasi WebView agar aman: mengaktifkan JavaScript ujian, memblokir
     * seleksi teks, long-press, copy-paste, mencegah navigasi ke aplikasi eksternal,
     * serta menangani crash proses renderer Chromium tanpa mematikan aplikasi utama.
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun configureAndLoadWebView(
        webView: WebView,
        examUrl: String,
        useSoftwareLayer: Boolean
    ) {
        webView.apply {
            // Prioritaskan proses renderer WebView agar tidak dimatikan paksa oleh sistem
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            }

            if (useSoftwareLayer) {
                setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            }

            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.setSupportZoom(false)
            settings.builtInZoomControls = false
            settings.displayZoomControls = false

            // Blokir long-press, seleksi teks, dan context menu copy-paste
            isLongClickable = false
            isHapticFeedbackEnabled = false
            setOnLongClickListener { true }
            setOnCreateContextMenuListener { menu, _, _ -> menu.clear() }

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    binding.progressBarExam.progress = newProgress
                    binding.progressBarExam.visibility =
                        if (newProgress in 1..99) View.VISIBLE else View.GONE
                }
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val uri = request?.url ?: return true
                    val scheme = uri.scheme?.lowercase().orEmpty()
                    // Hanya izinkan skema web HTTP/HTTPS tetap di dalam WebView ujian
                    return scheme != "http" && scheme != "https"
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    binding.layoutWebError.visibility = View.GONE
                    binding.progressBarExam.visibility = View.VISIBLE
                    url?.let {
                        currentExamUrl = it
                    }
                    updateBackButtonState()
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    binding.progressBarExam.visibility = View.GONE
                    rendererRecoveryCount = 0
                    updateBackButtonState()
                    // Suntikkan proteksi CSS/JS tambahan untuk mencegah blok teks & context menu
                    view?.evaluateJavascript(
                        """
                        (function() {
                            var style = document.createElement('style');
                            style.innerHTML = '* { -webkit-user-select: none !important; user-select: none !important; -webkit-touch-callout: none !important; } input, textarea { -webkit-user-select: text !important; user-select: text !important; }';
                            document.head.appendChild(style);
                            document.addEventListener('contextmenu', function(e) { e.preventDefault(); });
                            document.addEventListener('copy', function(e) { e.preventDefault(); });
                            document.addEventListener('cut', function(e) { e.preventDefault(); });
                        })();
                        """.trimIndent(),
                        null
                    )
                }

                override fun doUpdateVisitedHistory(
                    view: WebView?,
                    url: String?,
                    isReload: Boolean
                ) {
                    super.doUpdateVisitedHistory(view, url, isReload)
                    updateBackButtonState()
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true) {
                        binding.progressBarExam.visibility = View.GONE
                        binding.layoutWebError.visibility = View.VISIBLE
                    }
                }

                /**
                 * Menangani jika proses renderer Chromium mati / crash (mis. kode -1)
                 * agar aplikasi tidak ikut force-close, lalu memulihkan WebView secara otomatis.
                 */
                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    if (view != activeWebView) return true

                    disposeWebView(view)
                    activeWebView = null
                    binding.progressBarExam.visibility = View.GONE

                    if (isFinishing || isDestroyed || isExamFinished) {
                        return true
                    }

                    if (rendererRecoveryCount < MAX_RENDERER_RECOVERIES) {
                        rendererRecoveryCount++
                        val useSoftwareFallback =
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                detail?.didCrash() == true || rendererRecoveryCount > 0
                            } else {
                                true
                            }
                        recreateWebView(useSoftwareLayer = useSoftwareFallback)
                    } else {
                        binding.layoutWebError.visibility = View.VISIBLE
                    }
                    return true
                }
            }

            loadUrl(examUrl)
        }
    }

    /**
     * Membuat ulang instance WebView yang sehat ketika proses renderer Chromium sebelumnya
     * mengalami crash atau dihentikan sistem.
     */
    private fun recreateWebView(useSoftwareLayer: Boolean) {
        if (isFinishing || isDestroyed || isExamFinished) return

        val layoutParams = ConstraintLayout.LayoutParams(0, 0).apply {
            topToBottom = R.id.progressBarExam
            bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
            startToStart = ConstraintLayout.LayoutParams.PARENT_ID
            endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
        }

        val freshWebView = WebView(this).apply {
            id = R.id.webViewExam
            this.layoutParams = layoutParams
        }

        // Sisipkan di bawah layoutWebError & layoutViolationOverlay
        val errorIndex = binding.examRootContainer.indexOfChild(binding.layoutWebError)
        val insertIndex = if (errorIndex >= 0) errorIndex else 0
        binding.examRootContainer.addView(freshWebView, insertIndex)

        activeWebView = freshWebView
        val urlToLoad = currentExamUrl.ifBlank { initialExamUrl }
        configureAndLoadWebView(freshWebView, urlToLoad, useSoftwareLayer = useSoftwareLayer)
        updateBackButtonState()
    }

    private fun setupViolationOverlayControls() {
        binding.btnOverlayEnterPin.setOnClickListener {
            showProctorPinDialog()
        }
    }

    private fun registerExamReceivers() {
        if (!isBluetoothReceiverRegistered) {
            val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
            ContextCompat.registerReceiver(
                this,
                examBluetoothReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            isBluetoothReceiverRegistered = true
        }
    }

    private fun unregisterExamReceivers() {
        if (isBluetoothReceiverRegistered) {
            try {
                unregisterReceiver(examBluetoothReceiver)
            } catch (_: Exception) {
                // Abaikan jika sudah dilepas
            }
            isBluetoothReceiverRegistered = false
        }
    }

    private fun checkSplitScreenViolation() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInMultiWindowMode) {
            triggerSecurityViolation(getString(R.string.violation_reason_split_screen))
        }
    }

    /**
     * Memeriksa kondisi lingkungan secara langsung saat ujian berlangsung (Bluetooth, Overlay, dan Pinned App).
     */
    private fun runLiveEnvironmentChecks() {
        DeviceSecurityChecker.enableExamDndMode(this)

        val btStatus = DeviceSecurityChecker.getBluetoothStatus(this)
        if (btStatus == DeviceSecurityChecker.BluetoothStatus.FAIL_ON) {
            triggerSecurityViolation(getString(R.string.violation_reason_bluetooth_on))
            return
        }

        if (!DeviceSecurityChecker.isAppInPinnedMode(this)) {
            triggerSecurityViolation(getString(R.string.violation_reason_unpinned))
            return
        }

        val overlayApps = DeviceSecurityChecker.detectThirdPartyOverlayApps(this)
        if (overlayApps.isNotEmpty()) {
            triggerSecurityViolation(
                "${getString(R.string.violation_reason_overlay_detected)} (${overlayApps.joinToString(", ")})"
            )
        }
    }

    /**
     * Mengaktifkan layar merah peringatan pelanggaran dan membunyikan sirine alarm
     * secara terus-menerus dengan volume maksimal hingga PIN Pengawas dimasukkan.
     */
    private fun triggerSecurityViolation(reason: String) {
        if (isExamFinished) return

        isViolationActive = true
        binding.tvViolationReason.text = reason
        binding.layoutViolationOverlay.visibility = View.VISIBLE
        startSirenAlarm()
    }

    /**
     * Memutar audio R.raw.siren_alarm secara looping pada STREAM_ALARM dengan volume maksimal.
     */
    private fun startSirenAlarm() {
        enforceMaxVolume()

        val existingPlayer = mediaPlayer
        if (existingPlayer != null) {
            try {
                if (!existingPlayer.isPlaying) {
                    existingPlayer.start()
                }
                return
            } catch (_: IllegalStateException) {
                stopSirenAlarm()
            }
        }

        try {
            val afd = resources.openRawResourceFd(R.raw.siren_alarm) ?: return
            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                afd.close()
                isLooping = true
                prepare()
                start()
            }
            mediaPlayer = player
        } catch (_: Exception) {
            // Fallback bila file raw gagal dimuat pada perangkat tertentu
        }
    }

    private fun stopSirenAlarm() {
        mediaPlayer?.let { player ->
            try {
                if (player.isPlaying) {
                    player.stop()
                }
                player.reset()
                player.release()
            } catch (_: Exception) {
                // Abaikan exception saat pelepasan resource audio
            }
        }
        mediaPlayer = null
    }

    /**
     * Memutar suara konfirmasi (R.raw.exam_exit_sound) saat siswa selesai mengerjakan
     * soal dan keluar resmi dari sesi ujian menggunakan PIN Pengawas.
     * Disimpan sementara pada companion object dan otomatis dilepas setelah selesai
     * agar audio tetap tuntas meski ExamActivity langsung ditutup.
     */
    private fun playExamExitSound() {
        enforceMaxVolume()
        releaseActiveExitPlayer()

        try {
            val appCtx = applicationContext
            val afd = appCtx.resources.openRawResourceFd(R.raw.exam_exit_sound) ?: return
            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                afd.close()
                isLooping = false
                setOnCompletionListener { releaseActiveExitPlayer() }
                setOnErrorListener { _, _, _ ->
                    releaseActiveExitPlayer()
                    true
                }
                prepare()
                start()
            }
            activeExitPlayer = player
        } catch (_: Exception) {
            releaseActiveExitPlayer()
        }
    }

    private fun releaseActiveExitPlayer() {
        activeExitPlayer?.let { player ->
            try {
                if (player.isPlaying) {
                    player.stop()
                }
                player.reset()
                player.release()
            } catch (_: Exception) {
                // Abaikan jika resource sudah dilepas sebelumnya
            }
        }
        activeExitPlayer = null
    }

    /**
     * Menampilkan dialog verifikasi PIN Pengawas (ujian3636).
     * Satu-satunya cara resmi untuk menghentikan sirine alarm dan mengakhiri sesi ujian.
     */
    private fun showProctorPinDialog() {
        if (activePinDialog?.isShowing == true) return

        val dialogBinding = DialogProctorPinBinding.inflate(LayoutInflater.from(this))
        isProctorDialogShowing = true

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.proctor_dialog_title)
            .setView(dialogBinding.root)
            .setCancelable(false)
            .setPositiveButton(R.string.proctor_btn_end_exam, null)
            .setNegativeButton(R.string.proctor_btn_cancel) { d, _ ->
                d.dismiss()
            }
            .create()

        dialog.setOnDismissListener {
            isProctorDialogShowing = false
            activePinDialog = null
            enableImmersiveFullscreen()
        }

        dialog.setOnShowListener {
            // Override tombol positif agar dialog tidak otomatis tertutup jika PIN salah
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val enteredPin = dialogBinding.etProctorPin.text?.toString()?.trim().orEmpty()
                if (enteredPin == PROCTOR_PIN) {
                    isExamFinished = true
                    isViolationActive = false
                    stopSirenAlarm()
                    playExamExitSound()
                    try {
                        stopLockTask()
                    } catch (_: Exception) {
                        // Abaikan jika task tidak sedang dalam mode Lock Task
                    }
                    dialog.dismiss()
                    finish()
                } else {
                    dialogBinding.tilProctorPin.error = getString(R.string.proctor_pin_wrong)
                }
            }
        }

        activePinDialog = dialog
        dialog.show()
    }
}
