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
import android.os.HandlerThread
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
 * Foreground Service Live Screen Engine (Ultra-Cepat & Minim Delay):
 * - ImageReader resolusi setengah + OnImageAvailableListener di HandlerThread (4x lebih ringan & 0 frame stall!)
 * - Pemindai papan 8x8 otomatis (< 10ms) begitu papan muncul langsung kunci & munculkan 3 panah tipis
 * - Anti self-pollution: membersihkan panah lama secara sinkron sebelum membaca langkah baru + 2-ply sync
 * - Popup menu modern mengambang yang bisa diminimalkan jadi gelembung kecil 48dp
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
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private val frameLock = Any()
    private var cachedCapFrame: Bitmap? = null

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

    // Dimensi layar penuh (untuk overlay panah & kalibrasi presisi)
    private var screenW = 1080
    private var screenH = 2400
    private var screenDpi = 420

    // Dimensi tangkapan setengah resolusi (4x lebih cepat untuk CV)
    private var capW = 540
    private var capH = 1200
    private var scaleX = 2f
    private var scaleY = 2f

    private var boardRect = RectF(0f, 480f, 1080f, 1560f)
    private var hasManualRect = false
    private var boardLocked = false

    private var myIsWhite = true
    private var autoSideDetect = true
    private var speedMode = SpeedMode.GM_BYONE
    private var isPaused = false
    @Volatile
    private var isRescanning = false

    private val currentBoard = ChessBoard()
    private var hasActiveGame = false
    private var arrowsShowing = false
    private var lastArrows: List<EngineArrow> = emptyList()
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

        // Panaskan Stockfish ARM64 di latar belakang agar siap sebelum papan dibuka!
        serviceScope.launch(Dispatchers.IO) { engine.preWarm() }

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

        capW = (screenW / 2).coerceAtLeast(360)
        capH = (screenH / 2).coerceAtLeast(600)
        scaleX = screenW.toFloat() / capW.toFloat()
        scaleY = screenH.toFloat() / capH.toFloat()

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
            .setContentText("Pemindai papan cepat aktif — buka game catur di HP")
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

        val thread = HandlerThread("GMAICaptureThread").apply { start() }
        val handler = Handler(thread.looper)
        captureThread = thread
        captureHandler = handler

        val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 3)
        reader.setOnImageAvailableListener({ r ->
            drainLatestImage(r)
        }, handler)
        imageReader = reader

        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "GMAIChessCapture",
            capW,
            capH,
            (screenDpi / 2).coerceAtLeast(160),
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
    }

    private fun drainLatestImage(reader: ImageReader) {
        val image = try { reader.acquireLatestImage() } catch (_: Exception) { null } ?: return
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride.coerceAtLeast(1)
            val rowStride = plane.rowStride
            val rowPadding = (rowStride - pixelStride * capW).coerceAtLeast(0)
            val rawBmp = Bitmap.createBitmap(
                capW + rowPadding / pixelStride,
                capH,
                Bitmap.Config.ARGB_8888
            )
            rawBmp.copyPixelsFromBuffer(buffer)
            val clean = if (rawBmp.width > capW) {
                val trimmed = Bitmap.createBitmap(rawBmp, 0, 0, capW, capH)
                rawBmp.recycle()
                trimmed
            } else {
                rawBmp
            }
            synchronized(frameLock) {
                cachedCapFrame?.recycle()
                cachedCapFrame = clean
            }
        } catch (_: Exception) {
            // abaikan frame rusak sementara
        } finally {
            try { image.close() } catch (_: Exception) {}
        }
    }

    private fun grabLatestCapBitmap(): Bitmap? {
        synchronized(frameLock) {
            val c = cachedCapFrame
            if (c != null && !c.isRecycled) return c.copy(Bitmap.Config.ARGB_8888, false)
        }
        // Fallback jika callback belum sempat menembak frame pertama
        imageReader?.let { drainLatestImage(it) }
        synchronized(frameLock) {
            val c = cachedCapFrame
            return if (c != null && !c.isRecycled) c.copy(Bitmap.Config.ARGB_8888, false) else null
        }
    }

    private fun capToFullRect(capRect: RectF): RectF = RectF(
        capRect.left * scaleX,
        capRect.top * scaleY,
        capRect.right * scaleX,
        capRect.bottom * scaleY
    )

    private fun cropBoardFromCap(capBmp: Bitmap, fullRect: RectF): Bitmap? {
        return try {
            val x = (fullRect.left / scaleX).toInt().coerceIn(0, capBmp.width - 1)
            val y = (fullRect.top / scaleY).toInt().coerceIn(0, capBmp.height - 1)
            val w = (fullRect.width() / scaleX).toInt().coerceIn(1, capBmp.width - x)
            val h = (fullRect.height() / scaleY).toInt().coerceIn(1, capBmp.height - y)
            if (w < 64 || h < 64) null else Bitmap.createBitmap(capBmp, x, y, w, h)
        } catch (_: Exception) {
            null
        }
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
            // Posisi tinggi di bar atas agar tidak menutupi papan catur
            x = 16
            y = 48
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

        val headerDrag = panel.findViewById<View>(R.id.cardHeaderDrag)
        attachDragHandler(headerDrag, panel, params, onShortClick = null)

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
            clearArrowsSafe()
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
                clearArrowsSafe()
                setOverlayReadout("⏸ Pemindai dijeda", "Tekan Lanjut untuk mengaktifkan panah", "JEDA")
            } else {
                lastBoardSig = 0L
                lastAnalyzedFen = ""
                setOverlayReadout("🔍 Memindai papan...", "Mencari papan catur 8×8", "LIVE")
            }
        }

        windowManager.addView(panel, params)
        controlView = panel
        setOverlayReadout("🔍 Memindai papan...", "Buka game di Chess.com — panah muncul instan", "SCAN")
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
                    params.y = (initY + dy.toInt()).coerceIn(30, screenH - 120)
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

    private fun clearArrowsSafe() {
        arrowsShowing = false
        arrowView?.clearArrows()
    }

    private suspend fun showArrowsAndSyncSignature(isFlipped: Boolean, arrows: List<EngineArrow>) {
        lastArrows = arrows
        arrowsShowing = true
        arrowView?.updateState(boardRect, isFlipped, arrows)
        // Tunggu 65ms agar frame hasil render panah masuk VirtualDisplay, lalu simpan signature-nya
        // supaya panah milik kita sendiri TIDAK memicu deteksi perubahan palsu!
        delay(65)
        val postCap = grabLatestCapBitmap()
        if (postCap != null) {
            val postBoard = cropBoardFromCap(postCap, boardRect)
            postCap.recycle()
            if (postBoard != null) {
                lastBoardSig = recognizer.computeBoardSignature(postBoard)
                postBoard.recycle()
            }
        }
    }

    private fun openCalibrationOverlay() {
        if (calibrationView != null) return
        clearArrowsSafe()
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
        if (isRescanning) return
        serviceScope.launch {
            isRescanning = true
            try {
            clearArrowsSafe()
            setOverlayReadout("🔍 Memindai cepat...", "Mencari papan catur di layar", "SCAN")
            hasManualRect = false
            boardLocked = false
            lastBoardSig = 0L
            lastAnalyzedFen = ""
            lastAutoScanMs = 0L
            delay(50)

            val cap = grabLatestCapBitmap() ?: return@launch
            val foundCap = recognizer.autoDetectBoardRect(cap)
            if (foundCap == null) {
                cap.recycle()
                setOverlayReadout("Papan belum terlihat", "Buka game atau tekan 📐 Area manual", "?")
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@LiveEngineService, "Papan belum terdeteksi — pastikan papan penuh terlihat atau tekan 📐 Area.", Toast.LENGTH_SHORT).show()
                }
                return@launch
            }

            val fullRect = capToFullRect(foundCap)
            saveBoardRect(fullRect, manual = false)
            boardLocked = true
            arrowView?.flashBoardLocked(boardRect)

            val bmp = cropBoardFromCap(cap, boardRect)
            cap.recycle()
            if (bmp == null) return@launch

            lastBoardSig = recognizer.computeBoardSignature(bmp)
            val startInfo = recognizer.detectStartingPosition(bmp, defaultIsFlipped = !myIsWhite)
            if (startInfo != null && startInfo.isExactStart) {
                if (autoSideDetect) {
                    myIsWhite = !startInfo.isFlipped
                    updateSideBadge()
                }
                val isFlipped = !myIsWhite
                recognizer.learnFromStartingPosition(bmp, isFlipped, isExactStart = true)
                currentBoard.resetStart()
                hasActiveGame = true
                bmp.recycle()
                if (myIsWhite) {
                    analyzeAndDrawCurrentBoard(isFlipped = false)
                } else {
                    setOverlayReadout("⚫ Hitam siap", "Panah muncul otomatis setelah Putih jalan", "SIAP")
                }
                return@launch
            }

            if (startInfo != null && !recognizer.hasTemplates()) {
                if (autoSideDetect) {
                    myIsWhite = !startInfo.isFlipped
                    updateSideBadge()
                }
                recognizer.learnFromStartingPosition(bmp, !myIsWhite, isExactStart = false)
                currentBoard.resetStart()
                hasActiveGame = true
            }

            if (!recognizer.hasTemplates()) {
                bmp.recycle()
                setOverlayReadout("Mulai game baru (1×)", "Buka posisi awal agar bidak terkalibrasi", "AWAL")
                return@launch
            }

            // Pindai paksa di tengah game -> langsung baca & tampilkan 3 panah untuk giliran kita!
            val isFlipped = !myIsWhite
            val grid = recognizer.recognizeBoard(bmp, isFlipped)
            bmp.recycle()
            if (grid != null && grid.contains('K') && grid.contains('k')) {
                val rebuilt = ChessBoard.fromGrid(grid, myIsWhite)
                rebuilt.squares.copyInto(currentBoard.squares)
                currentBoard.whiteToMove = myIsWhite
                currentBoard.castleWK = rebuilt.castleWK
                currentBoard.castleWQ = rebuilt.castleWQ
                currentBoard.castleBK = rebuilt.castleBK
                currentBoard.castleBQ = rebuilt.castleBQ
                currentBoard.epSquare = -1
                hasActiveGame = true
                lastAnalyzedFen = ""
                analyzeAndDrawCurrentBoard(isFlipped)
            } else {
                setOverlayReadout("✓ Papan terkunci", "Menunggu langkah terdeteksi...", "OK")
            }
            } finally {
                isRescanning = false
            }
        }
    }

    private suspend fun analyzeAndDrawCurrentBoard(isFlipped: Boolean) {
        val fenNow = currentBoard.toFen()
        if (fenNow == lastAnalyzedFen && arrowsShowing && lastArrows.isNotEmpty()) return
        lastAnalyzedFen = fenNow

        setOverlayReadout("⚡ Menghitung...", "Stockfish menyiapkan 3 panah...", "...")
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
            showArrowsAndSyncSignature(isFlipped, arrows)
        } else {
            setOverlayReadout("Permainan selesai", "Menunggu game berikutnya...", "END")
            clearArrowsSafe()
        }
    }

    private fun startMonitoringLoop() {
        monitorJob?.cancel()
        monitorJob = serviceScope.launch {
            while (isActive) {
                delay(70)
                if (isPaused || isRescanning || calibrationView != null) continue

                val capBmp = grabLatestCapBitmap() ?: continue
                val nowMs = System.currentTimeMillis()

                // 1. Pemindai Papan 8x8 Ultra-Cepat (< 10ms)
                val shouldAutoScan = !hasManualRect && (!boardLocked || (!arrowsShowing && nowMs - lastAutoScanMs >= 3500L))
                if (shouldAutoScan) {
                    lastAutoScanMs = nowMs
                    val foundCap = recognizer.autoDetectBoardRect(capBmp)
                    if (foundCap == null) {
                        if (boardLocked) {
                            boardLocked = false
                            hasActiveGame = false
                            lastBoardSig = 0L
                            lastAnalyzedFen = ""
                            clearArrowsSafe()
                        }
                        setOverlayReadout("🔍 Memindai papan...", "Buka game di Chess.com", "SCAN")
                        capBmp.recycle()
                        continue
                    } else {
                        val foundFull = capToFullRect(foundCap)
                        val movedSignificantly = !boardLocked ||
                            abs(foundFull.top - boardRect.top) > 10f ||
                            abs(foundFull.width() - boardRect.width()) > 10f
                        if (movedSignificantly) {
                            saveBoardRect(foundFull, manual = false)
                            boardLocked = true
                            lastBoardSig = 0L
                            lastAnalyzedFen = ""
                            arrowView?.flashBoardLocked(boardRect)
                            setOverlayReadout("✓ Papan terkunci!", "Membaca bidak...", "LOCK")
                        }
                    }
                }

                val firstBoardBmp = cropBoardFromCap(capBmp, boardRect)
                capBmp.recycle()
                if (firstBoardBmp == null) continue

                val sig = recognizer.computeBoardSignature(firstBoardBmp)
                if (sig == lastBoardSig) {
                    firstBoardBmp.recycle()
                    continue
                }

                // 2. Minim delay: jika baru mengunci papan (lastBoardSig == 0) dan tanpa panah lama, langsung pakai frame ini!
                val stableBmp: Bitmap
                if (lastBoardSig == 0L && !arrowsShowing) {
                    stableBmp = firstBoardBmp
                } else {
                    firstBoardBmp.recycle()
                    if (arrowsShowing) clearArrowsSafe()
                    // Satu jeda singkat 65ms gabungan untuk menghilangkan panah lama & menuntaskan animasi bidak
                    delay(65)
                    val stableCap = grabLatestCapBitmap() ?: continue
                    val cropped = cropBoardFromCap(stableCap, boardRect)
                    stableCap.recycle()
                    if (cropped == null) continue
                    stableBmp = cropped
                }

                lastBoardSig = recognizer.computeBoardSignature(stableBmp)

                // 3. Deteksi posisi awal game (Move 0 persis ATAU bootstrap pertama di Move 1)
                val startInfo = recognizer.detectStartingPosition(stableBmp, defaultIsFlipped = !myIsWhite)
                if (startInfo != null && startInfo.isExactStart) {
                    if (autoSideDetect) {
                        myIsWhite = !startInfo.isFlipped
                        updateSideBadge()
                    }
                    val isFlipped = !myIsWhite
                    recognizer.learnFromStartingPosition(stableBmp, isFlipped, isExactStart = true)
                    currentBoard.resetStart()
                    hasActiveGame = true
                    lastAnalyzedFen = ""
                    stableBmp.recycle()

                    if (myIsWhite) {
                        analyzeAndDrawCurrentBoard(isFlipped = false)
                    } else {
                        clearArrowsSafe()
                        setOverlayReadout("⚫ Hitam siap", "Panah muncul otomatis setelah Putih jalan", "SIAP")
                    }
                    continue
                } else if (startInfo != null && !recognizer.hasTemplates()) {
                    // Bootstrap sekali saat user membuka overlay tepat setelah 1 langkah Putih (Move 1)
                    if (autoSideDetect) {
                        myIsWhite = !startInfo.isFlipped
                        updateSideBadge()
                    }
                    recognizer.learnFromStartingPosition(stableBmp, !myIsWhite, isExactStart = false)
                    currentBoard.resetStart()
                    hasActiveGame = true
                    lastAnalyzedFen = ""
                    // Sengaja lanjut ke tahap recognition di bawah agar langkah pertama langsung terbaca!
                }

                if (!recognizer.hasTemplates()) {
                    stableBmp.recycle()
                    setOverlayReadout("Mulai game baru (1×)", "Buka posisi awal agar bidak terkalibrasi", "AWAL")
                    continue
                }

                val isFlipped = !myIsWhite
                val grid = recognizer.recognizeBoard(stableBmp, isFlipped)
                stableBmp.recycle()
                if (grid == null) continue

                var sameDiff = 0
                for (i in 0..63) if (grid[i] != currentBoard.squares[i]) sameDiff++

                // Jika papan ternyata tidak berubah (mis. sentuhan jari / notifikasi lewat), pulihkan panah instan!
                if (sameDiff <= 1 && hasActiveGame) {
                    if (currentBoard.whiteToMove == myIsWhite) {
                        if (lastArrows.isNotEmpty() && currentBoard.toFen() == lastAnalyzedFen) {
                            showArrowsAndSyncSignature(isFlipped, lastArrows)
                        } else {
                            analyzeAndDrawCurrentBoard(isFlipped)
                        }
                    }
                    continue
                }

                // 4. Sinkronisasi langkah: coba 1-ply -> coba 2-ply (premove/balasan bot kilat!) -> fallback rebuild
                val matched1 = currentBoard.matchLegalMoveFromGrid(grid)
                if (matched1 != null) {
                    currentBoard.push(matched1)
                    hasActiveGame = true
                } else {
                    val matched2 = currentBoard.matchTwoLegalMovesFromGrid(grid)
                    if (matched2 != null) {
                        currentBoard.push(matched2.first)
                        currentBoard.push(matched2.second)
                        hasActiveGame = true
                    } else if (sameDiff >= 2 && grid.contains('K') && grid.contains('k')) {
                        val rebuilt = ChessBoard.fromGrid(grid, myIsWhite)
                        rebuilt.squares.copyInto(currentBoard.squares)
                        currentBoard.whiteToMove = myIsWhite
                        currentBoard.castleWK = rebuilt.castleWK
                        currentBoard.castleWQ = rebuilt.castleWQ
                        currentBoard.castleBK = rebuilt.castleBK
                        currentBoard.castleBQ = rebuilt.castleBQ
                        currentBoard.epSquare = -1
                        hasActiveGame = true
                        lastAnalyzedFen = ""
                    }
                }

                if (currentBoard.whiteToMove != myIsWhite) {
                    clearArrowsSafe()
                    setOverlayReadout("Menunggu lawan...", "Panah muncul otomatis saat giliranmu", "LAWAN")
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
            try { cachedCapFrame?.recycle() } catch (_: Exception) {}
            cachedCapFrame = null
        }
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        try { captureThread?.quitSafely() } catch (_: Exception) {}
        try { mediaProjection?.stop() } catch (_: Exception) {}
        engine.close()
        sendBroadcast(Intent(BROADCAST_STATE).setPackage(packageName))
        super.onDestroy()
    }
}
