package com.grandmasterai.chessengine

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Foreground Service Live Screen Engine:
 * - Frame cache tahan layar statis (ImageReader tidak lagi membuang frame saat papan diam!)
 * - Penjajaran presisi penuh hingga area notch/status bar (LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES)
 * - Pemindai papan 8x8 otomatis + deteksi Putih/Hitam otomatis (Move 0 & Move 1)
 * - Popup menu modern yang bisa diminimalkan jadi gelembung mengambang 48dp
 */
class LiveEngineService : Service() {

    companion object {
        const val ACTION_START = "com.grandmasterai.chessengine.START"
        const val ACTION_STOP = "com.grandmasterai.chessengine.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_MY_WHITE = "my_white"
        const val EXTRA_AUTO_SIDE = "auto_side"
        const val EXTRA_SPEED_MODE = "speed_mode"
        const val PREFS_NAME = "gmai_live_prefs"
        const val BROADCAST_STATE = "com.grandmasterai.chessengine.STATE"

        @Volatile
        var isRunning: Boolean = false
    }

    private lateinit var windowManager: WindowManager
    private lateinit var recognizer: BoardRecognizer
    private lateinit var engine: StockfishEngine

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private val frameLock = Any()
    private var cachedFullScreen: Bitmap? = null

    private var arrowView: ArrowOverlayView? = null
    private var controlView: View? = null
    private var ctrlParams: WindowManager.LayoutParams? = null
    private var calibrationView: CalibrationOverlayView? = null

    private var miniBubbleRoot: View? = null
    private var expandedCardRoot: View? = null
    private var tvOverlayStatus: TextView? = null
    private var tvOverlaySub: TextView? = null
    private var tvSidePill: TextView? = null
    private var tvMiniMove: TextView? = null
    private var btnPauseOverlay: TextView? = null

    private var isMinimized = false

    private var screenW = 1080
    private var screenH = 2400
    private var screenDpi = 420
    private var boardRect = RectF(0f, 480f, 1080f, 1560f)
    private var hasManualRect = false
    private var boardLocked = false

    private var myIsWhite = true
    private var autoSideDetect = true
    private var speedMode = SpeedMode.GM_BYONE
    private var isPaused = false

    private val currentBoard = ChessBoard()
    private var lastBoardSig = 0L
    private var lastAnalyzedFen = ""
    private var lastAutoScanMs = 0L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var monitorJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        recognizer = BoardRecognizer(this)
        engine = StockfishEngine(this)
        readDisplayMetrics()
        loadSavedBoardRect()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        myIsWhite = intent?.getBooleanExtra(EXTRA_MY_WHITE, true) ?: true
        autoSideDetect = intent?.getBooleanExtra(EXTRA_AUTO_SIDE, true) ?: true
        val smName = intent?.getStringExtra(EXTRA_SPEED_MODE) ?: SpeedMode.GM_BYONE.name
        speedMode = runCatching { SpeedMode.valueOf(smName) }.getOrDefault(SpeedMode.GM_BYONE)

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundNotif()
        setupMediaProjection(resultCode, resultData)
        setupOverlays()

        isRunning = true
        sendBroadcast(Intent(BROADCAST_STATE).setPackage(packageName))
        startMonitoringLoop()

        return START_NOT_STICKY
    }

    private fun readDisplayMetrics() {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(dm)
        screenW = dm.widthPixels.coerceAtLeast(480)
        screenH = dm.heightPixels.coerceAtLeast(800)
        screenDpi = dm.densityDpi
        val top = (screenH - screenW) / 2f
        boardRect = RectF(0f, top, screenW.toFloat(), top + screenW.toFloat())
    }

    private fun loadSavedBoardRect() {
        val sp = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (sp.contains("rect_left")) {
            val l = sp.getFloat("rect_left", boardRect.left)
            val t = sp.getFloat("rect_top", boardRect.top)
            val r = sp.getFloat("rect_right", boardRect.right)
            val b = sp.getFloat("rect_bottom", boardRect.bottom)
            if ((r - l) >= 200f && (b - t) >= 200f) {
                boardRect = RectF(l, t, r, b)
                hasManualRect = sp.getBoolean("rect_manual", false)
            }
        }
    }

    private fun saveBoardRect(rect: RectF, manual: Boolean) {
        boardRect = RectF(rect)
        hasManualRect = manual
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putFloat("rect_left", rect.left)
            .putFloat("rect_top", rect.top)
            .putFloat("rect_right", rect.right)
            .putFloat("rect_bottom", rect.bottom)
            .putBoolean("rect_manual", manual)
            .apply()
    }

    private fun startForegroundNotif() {
        val channelId = "gmai_live_channel"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, getString(R.string.notif_channel_name), NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
        val notif: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Grandmaster AI Live Engine")
            .setContentText("Pemindai papan otomatis aktif — buka game catur di HP")
            .setSmallIcon(R.drawable.ic_notif_chess)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1001, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1001, notif)
        }
    }

    private fun setupMediaProjection(resultCode: Int, data: Intent) {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mgr.getMediaProjection(resultCode, data)
        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, mainHandler)

        imageReader = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 3)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "GMAIChessCapture",
            screenW,
            screenH,
            screenDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface,
            null,
            mainHandler
        )
    }

    private fun overlayWindowType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun fullScreenOverlayParams(touchable: Boolean): WindowManager.LayoutParams {
        var flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (!touchable) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayWindowType(),
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            // Wajib agar y=0 overlay sejajar 100% dengan y=0 tangkapan MediaProjection (termasuk area notch!)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun setupOverlays() {
        val aView = ArrowOverlayView(this)
        windowManager.addView(aView, fullScreenOverlayParams(touchable = false))
        arrowView = aView

        val panel = LayoutInflater.from(this).inflate(R.layout.overlay_control_panel, null)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 105
        }
        ctrlParams = params

        miniBubbleRoot = panel.findViewById(R.id.miniBubbleRoot)
        expandedCardRoot = panel.findViewById(R.id.expandedCardRoot)
        tvOverlayStatus = panel.findViewById(R.id.tvOverlayStatus)
        tvOverlaySub = panel.findViewById(R.id.tvOverlaySub)
        tvSidePill = panel.findViewById(R.id.tvSidePill)
        tvMiniMove = panel.findViewById(R.id.tvMiniMove)
        btnPauseOverlay = panel.findViewById(R.id.btnPauseOverlay)
        updateSideBadge()

        // Drag untuk header kartu penuh
        val headerDrag = panel.findViewById<View>(R.id.cardHeaderDrag)
        attachDragHandler(headerDrag, panel, params, onShortClick = null)

        // Drag + tap singkat untuk gelembung minimal (tap -> buka kembali kartu menu!)
        val miniBubbleBtn = panel.findViewById<View>(R.id.miniBubbleBtn)
        attachDragHandler(miniBubbleBtn, panel, params, onShortClick = {
            setMinimized(false)
        })

        panel.findViewById<View>(R.id.btnMinimizeOverlay).setOnClickListener {
            setMinimized(true)
        }
        panel.findViewById<View>(R.id.btnStopOverlay).setOnClickListener {
            stopSelf()
        }
        panel.findViewById<View>(R.id.btnForceScan).setOnClickListener {
            triggerForceRescan()
        }
        panel.findViewById<View>(R.id.btnCalibrate).setOnClickListener {
            openCalibrationOverlay()
        }
        panel.findViewById<View>(R.id.btnFlipSide).setOnClickListener {
            // Siklus: Auto -> Putih -> Hitam -> Auto
            when {
                autoSideDetect -> {
                    autoSideDetect = false
                    myIsWhite = true
                }
                myIsWhite -> {
                    autoSideDetect = false
                    myIsWhite = false
                }
                else -> {
                    autoSideDetect = true
                }
            }
            updateSideBadge()
            lastBoardSig = 0L
            lastAnalyzedFen = ""
            arrowView?.clearArrows()
            setOverlayReadout(
                if (autoSideDetect) "Sisi: Auto ✨" else if (myIsWhite) "Sisi: Putih ⚪" else "Sisi: Hitam ⚫",
                "Memindai ulang papan...",
                "SCAN"
            )
        }
        btnPauseOverlay?.setOnClickListener {
            isPaused = !isPaused
            btnPauseOverlay?.text = if (isPaused) "▶ Lanjut" else "⏸ Jeda"
            if (isPaused) {
                arrowView?.clearArrows()
                setOverlayReadout("⏸ Pemindai dijeda", "Tekan Lanjut untuk mengaktifkan panah", "JEDA")
            } else {
                lastBoardSig = 0L
                lastAnalyzedFen = ""
                setOverlayReadout("🔍 Memindai papan...", "Mencari papan catur 8×8", "LIVE")
            }
        }

        windowManager.addView(panel, params)
        controlView = panel
        setOverlayReadout("🔍 Memindai papan...", "Buka game di Chess.com — otomatis aktif", "SCAN")
    }

    private fun attachDragHandler(
        target: View,
        panel: View,
        params: WindowManager.LayoutParams,
        onShortClick: (() -> Unit)?
    ) {
        var initX = 0; var initY = 0; var downX = 0f; var downY = 0f; var moved = false
        target.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x; initY = params.y
                    downX = ev.rawX; downY = ev.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (hypot(dx.toDouble(), dy.toDouble()) > 12.0) moved = true
                    params.x = (initX + dx.toInt()).coerceIn(0, screenW - 80)
                    params.y = (initY + dy.toInt()).coerceIn(40, screenH - 120)
                    try { windowManager.updateViewLayout(panel, params) } catch (_: Exception) {}
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved && onShortClick != null) onShortClick()
                    true
                }
                else -> false
            }
        }
    }

    private fun setMinimized(minimized: Boolean) {
        isMinimized = minimized
        mainHandler.post {
            miniBubbleRoot?.visibility = if (minimized) View.VISIBLE else View.GONE
            expandedCardRoot?.visibility = if (minimized) View.GONE else View.VISIBLE
            val p = ctrlParams
            val v = controlView
            if (p != null && v != null) {
                try { windowManager.updateViewLayout(v, p) } catch (_: Exception) {}
            }
        }
    }

    private fun updateSideBadge() {
        mainHandler.post {
            tvSidePill?.text = when {
                autoSideDetect -> if (myIsWhite) "AUTO ⚪" else "AUTO ⚫"
                myIsWhite -> "PUTIH ⚪"
                else -> "HITAM ⚫"
            }
        }
    }

    private fun setOverlayReadout(title: String, sub: String, miniTag: String? = null) {
        mainHandler.post {
            tvOverlayStatus?.text = title
            tvOverlaySub?.text = sub
            if (miniTag != null) tvMiniMove?.text = miniTag
        }
    }

    private fun openCalibrationOverlay() {
        if (calibrationView != null) return
        arrowView?.clearArrows()
        val calView = CalibrationOverlayView(
            this,
            boardRect,
            onSaved = { newRect ->
                saveBoardRect(newRect, manual = true)
                boardLocked = true
                closeCalibrationOverlay()
                lastBoardSig = 0L
                lastAnalyzedFen = ""
                setOverlayReadout("✓ Area papan disimpan", "Memindai bidak sekarang...", "OK")
            },
            onCancelled = { closeCalibrationOverlay() }
        )
        windowManager.addView(calView, fullScreenOverlayParams(touchable = true))
        calibrationView = calView
    }

    private fun closeCalibrationOverlay() {
        calibrationView?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        calibrationView = null
    }

    private fun triggerForceRescan() {
        serviceScope.launch {
            setOverlayReadout("🔍 Memindai ulang...", "Mencari papan catur di layar", "SCAN")
            hasManualRect = false
            boardLocked = false
            lastBoardSig = 0L
            lastAnalyzedFen = ""
            lastAutoScanMs = 0L

            val full = grabFullScreenBitmap() ?: return@launch
            val found = recognizer.autoDetectBoardRect(full)
            if (found != null) {
                saveBoardRect(found, manual = false)
                boardLocked = true
                arrowView?.flashBoardLocked(boardRect)
                val bmp = cropBoard(full, boardRect)
                full.recycle()
                if (bmp != null) {
                    val startInfo = recognizer.detectStartingPosition(bmp)
                    if (startInfo != null) {
                        if (autoSideDetect) {
                            myIsWhite = !startInfo.isFlipped
                            updateSideBadge()
                        }
                        recognizer.learnFromStartingPosition(bmp, !myIsWhite)
                        currentBoard.resetStart()
                    }
                    bmp.recycle()
                    setOverlayReadout("✓ Papan ditemukan!", "Menghitung 3 panah terbaik...", "OK")
                }
            } else {
                full.recycle()
                setOverlayReadout("Papan belum terdeteksi", "Pastikan papan penuh terlihat atau tekan 📐 Area", "?")
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@LiveEngineService, "Papan belum terdeteksi — pastikan game terbuka atau pakai 📐 Area.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /**
     * Ambil bitmap layar penuh TERBARU.
     * PENTING: Jika layar sedang diam (acquireLatestImage() == null), kembalikan salinan frame
     * terakhir yang di-cache agar pemindaian TIDAK PERNAH gagal atau terlewat!
     */
    private fun grabFullScreenBitmap(): Bitmap? {
        val reader = imageReader ?: return null
        val image = try { reader.acquireLatestImage() } catch (_: Exception) { null }
        if (image != null) {
            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * screenW
                val rawBmp = Bitmap.createBitmap(
                    screenW + rowPadding / pixelStride,
                    screenH,
                    Bitmap.Config.ARGB_8888
                )
                rawBmp.copyPixelsFromBuffer(buffer)
                val clean = if (rawBmp.width > screenW) {
                    val trimmed = Bitmap.createBitmap(rawBmp, 0, 0, screenW, screenH)
                    rawBmp.recycle()
                    trimmed
                } else {
                    rawBmp
                }
                synchronized(frameLock) {
                    cachedFullScreen?.recycle()
                    cachedFullScreen = clean
                    return clean.copy(Bitmap.Config.ARGB_8888, false)
                }
            } catch (_: Exception) {
                // fallback ke cache di bawah
            } finally {
                image.close()
            }
        }
        synchronized(frameLock) {
            val c = cachedFullScreen
            return if (c != null && !c.isRecycled) c.copy(Bitmap.Config.ARGB_8888, false) else null
        }
    }

    private fun cropBoard(fullBmp: Bitmap, rect: RectF): Bitmap? {
        return try {
            val x = rect.left.toInt().coerceIn(0, fullBmp.width - 1)
            val y = rect.top.toInt().coerceIn(0, fullBmp.height - 1)
            val w = rect.width().toInt().coerceIn(1, fullBmp.width - x)
            val h = rect.height().toInt().coerceIn(1, fullBmp.height - y)
            if (w < 64 || h < 64) null else Bitmap.createBitmap(fullBmp, x, y, w, h)
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun analyzeAndDrawCurrentBoard(isFlipped: Boolean) {
        val fenNow = currentBoard.toFen()
        if (fenNow == lastAnalyzedFen) return
        lastAnalyzedFen = fenNow

        setOverlayReadout("⚡ Menghitung langkah...", "Stockfish menganalisis 3 panah...", "...")
        val arrows = engine.analyzeThreeArrows(currentBoard.copy(), speedMode)
        if (arrows.isNotEmpty()) {
            val best = arrows.find { it.type == ArrowType.BEST }
            val norm = arrows.find { it.type == ArrowType.NORMAL }
            val risk = arrows.find { it.type == ArrowType.RISKY }

            val topTitle = if (best != null) {
                if (best.isBrilliant) "💎 BRILIAN !! ${best.san} (${best.pct}%)"
                else "🔵 Terbaik: ${best.san} (${best.pct}%)"
            } else "Siap"

            val subParts = mutableListOf<String>()
            if (norm != null) subParts.add("🟡 ${norm.san} ${norm.pct}%")
            if (risk != null) subParts.add("🔴 ${risk.san} ${risk.pct}%")
            val subText = if (subParts.isNotEmpty()) subParts.joinToString("  ·  ") else "Panah aktif di papan"

            val miniTag = if (best != null) {
                if (best.isBrilliant) "!! ${best.san}" else best.san
            } else "LIVE"

            setOverlayReadout(topTitle, subText, miniTag)
            arrowView?.updateState(boardRect, isFlipped, arrows)
        } else {
            setOverlayReadout("Permainan selesai", "Menunggu game berikutnya...", "END")
            arrowView?.clearArrows()
        }
    }

    private fun startMonitoringLoop() {
        monitorJob?.cancel()
        monitorJob = serviceScope.launch {
            while (isActive) {
                delay(240)
                if (isPaused || calibrationView != null) continue

                val fullBmp = grabFullScreenBitmap() ?: continue
                val nowMs = System.currentTimeMillis()

                // 1. Pemindai Papan 8x8 Otomatis (aktif langsung sejak start!)
                if (!hasManualRect && (!boardLocked || nowMs - lastAutoScanMs >= 3000L)) {
                    lastAutoScanMs = nowMs
                    val found = recognizer.autoDetectBoardRect(fullBmp)
                    if (found == null) {
                        if (boardLocked) {
                            boardLocked = false
                            lastBoardSig = 0L
                            lastAnalyzedFen = ""
                            arrowView?.clearArrows()
                        }
                        setOverlayReadout("🔍 Memindai papan...", "Buka game di aplikasi Chess.com", "SCAN")
                        fullBmp.recycle()
                        continue
                    } else {
                        val movedSignificantly = !boardLocked ||
                            abs(found.top - boardRect.top) > 10f ||
                            abs(found.width() - boardRect.width()) > 10f
                        if (movedSignificantly) {
                            saveBoardRect(found, manual = false)
                            boardLocked = true
                            lastBoardSig = 0L
                            lastAnalyzedFen = ""
                            arrowView?.flashBoardLocked(boardRect)
                            setOverlayReadout("✓ Papan 8×8 terkunci!", "Membaca posisi bidak...", "LOCK")
                        }
                    }
                }

                val boardBmp = cropBoard(fullBmp, boardRect)
                fullBmp.recycle()
                if (boardBmp == null) continue

                val sig = recognizer.computeBoardSignature(boardBmp)
                if (sig == lastBoardSig) {
                    boardBmp.recycle()
                    continue
                }

                // Tunggu 120ms anti-animasi, lalu ambil frame terbaru (jika layar sudah statis, tetap gunakan cache!)
                boardBmp.recycle()
                delay(120)
                val fullStable = grabFullScreenBitmap() ?: continue
                val stableBmp = cropBoard(fullStable, boardRect)
                fullStable.recycle()
                if (stableBmp == null) continue

                lastBoardSig = recognizer.computeBoardSignature(stableBmp)

                // 2. Deteksi otomatis awal game (Move 0 ATAU setelah Move 1 Putih) + auto warna + auto-learn bidak!
                val startInfo = recognizer.detectStartingPosition(stableBmp)
                if (startInfo != null) {
                    if (autoSideDetect) {
                        myIsWhite = !startInfo.isFlipped
                        updateSideBadge()
                    }
                    val isFlipped = !myIsWhite
                    recognizer.learnFromStartingPosition(stableBmp, isFlipped)
                    currentBoard.resetStart()
                    lastAnalyzedFen = ""

                    if (startInfo.isExactStart) {
                        stableBmp.recycle()
                        if (myIsWhite) {
                            analyzeAndDrawCurrentBoard(isFlipped = false)
                        } else {
                            arrowView?.clearArrows()
                            setOverlayReadout("⚫ Giliran Putih dulu", "Panah muncul otomatis setelah lawan jalan", "WAIT")
                        }
                        continue
                    } else {
                        // Sudah 1 langkah berjalan (mis. lawan Putih baru saja 1. e4) -> langsung kenali & gambar panah!
                        val grid1 = recognizer.recognizeBoard(stableBmp, isFlipped)
                        stableBmp.recycle()
                        if (grid1 != null) {
                            val m1 = currentBoard.matchLegalMoveFromGrid(grid1)
                            if (m1 != null) currentBoard.push(m1)
                        }
                        if (currentBoard.whiteToMove == myIsWhite) {
                            analyzeAndDrawCurrentBoard(isFlipped)
                        } else {
                            arrowView?.clearArrows()
                            setOverlayReadout("Menunggu lawan...", "Giliran lawan melangkah", "WAIT")
                        }
                        continue
                    }
                }

                if (!recognizer.hasTemplates()) {
                    stableBmp.recycle()
                    setOverlayReadout("Menunggu awal game...", "Atau tekan 🔍 Pindai di awal permainan", "WAIT")
                    continue
                }

                val isFlipped = !myIsWhite
                val grid = recognizer.recognizeBoard(stableBmp, isFlipped)
                stableBmp.recycle()
                if (grid == null) continue

                val matched = currentBoard.matchLegalMoveFromGrid(grid)
                if (matched != null) {
                    currentBoard.push(matched)
                } else {
                    var sameDiff = 0
                    for (i in 0..63) if (grid[i] != currentBoard.squares[i]) sameDiff++
                    if (sameDiff > 2) {
                        val rebuilt = ChessBoard.fromGrid(grid, myIsWhite)
                        rebuilt.squares.copyInto(currentBoard.squares)
                        currentBoard.whiteToMove = myIsWhite
                        currentBoard.castleWK = rebuilt.castleWK
                        currentBoard.castleWQ = rebuilt.castleWQ
                        currentBoard.castleBK = rebuilt.castleBK
                        currentBoard.castleBQ = rebuilt.castleBQ
                        currentBoard.epSquare = -1
                    }
                }

                val isMyTurn = (currentBoard.whiteToMove == myIsWhite)
                if (!isMyTurn) {
                    arrowView?.clearArrows()
                    setOverlayReadout("Menunggu lawan...", "Giliran lawan melangkah", "WAIT")
                    continue
                }

                analyzeAndDrawCurrentBoard(isFlipped)
            }
        }
    }

    override fun onDestroy() {
        isRunning = false
        monitorJob?.cancel()
        serviceScope.cancel()
        closeCalibrationOverlay()
        arrowView?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        controlView?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        synchronized(frameLock) {
            try { cachedFullScreen?.recycle() } catch (_: Exception) {}
            cachedFullScreen = null
        }
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        try { mediaProjection?.stop() } catch (_: Exception) {}
        engine.close()
        sendBroadcast(Intent(BROADCAST_STATE).setPackage(packageName))
        super.onDestroy()
    }
}
