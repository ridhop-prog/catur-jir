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
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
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
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Foreground Service Live Screen Engine (Instan, Zero-GC, Auto-Track Tiap Langkah & Auto-Reset Game Baru):
 * 1) Tangkapan layar setengah resolusi + buffer Bitmap reuse + throttling 45ms -> ZERO GC lag!
 * 2) Pelacakan langkah 3-status (Kosong / Bidak Putih / Bidak Hitam) + 1-ply & 2-ply legal move match:
 *    - Tidak butuh template 12 bidak untuk melangkah!
 *    - Kebal sorotan kuning langkah terakhir & kebal salah klasifikasi Raja/Menteri!
 * 3) Sinkronisasi frame exact berbasis `frameSeq` saat menggambar/menghapus panah + tunggu stabil animasi:
 *    - Panah lama hilang 100% sebelum membaca langkah baru, dan panah baru tidak memicu deteksi palsu!
 * 4) Deteksi Game Baru otomatis pada setiap perubahan papan (baik Move 0 maupun setelah 1 langkah Putih),
 *    termasuk saat warna Putih <-> Hitam berganti di game berikutnya!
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

        private const val START_BOARD_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR"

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
    private var reuseRawBmp: Bitmap? = null
    private var frontCapFrame: Bitmap? = null
    private var backCapFrame: Bitmap? = null
    private var hasValidFrame = false
    private val frameSeq = AtomicLong(0L)

    private var arrowView: ArrowOverlayView? = null
    private var arrowParams: WindowManager.LayoutParams? = null
    private var controlView: View? = null
    private var ctrlParams: WindowManager.LayoutParams? = null
    private var calibrationView: CalibrationOverlayView? = null
    private var statusBarOffsetY: Int = -1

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

        // Panaskan Stockfish ARM64 di latar belakang agar siap sebelum langkah ke-2!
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
        // Abaikan koordinat lama dari versi sebelumnya agar detektor garis grid ±2px bekerja bersih!
        if (sp.getInt("rect_ver", 0) < 2) {
            hasManualRect = false
            return
        }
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
            .putInt("rect_ver", 2)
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

    /**
     * Zero-GC, Zero-Drop Double-Buffer Frame Drain:
     * - Tidak pernah membuang frame terakhir saat layar diam (penting untuk sinkronisasi panah!)
     * - Memakai 2 buffer Bitmap statis (`frontCapFrame` & `backCapFrame`) sehingga 0 alokasi GC per frame!
     */
    private fun drainLatestImage(reader: ImageReader) {
        val image = try { reader.acquireLatestImage() } catch (_: Exception) { null } ?: return
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride.coerceAtLeast(1)
            val rowStride = plane.rowStride
            val rowPadding = (rowStride - pixelStride * capW).coerceAtLeast(0)
            val rawW = capW + rowPadding / pixelStride

            synchronized(frameLock) {
                val existingBack = backCapFrame
                val back: Bitmap = if (existingBack == null || existingBack.isRecycled || existingBack.width != capW || existingBack.height != capH) {
                    try { existingBack?.recycle() } catch (_: Exception) {}
                    Bitmap.createBitmap(capW, capH, Bitmap.Config.ARGB_8888).also { backCapFrame = it }
                } else {
                    existingBack
                }

                if (rawW == capW) {
                    back.copyPixelsFromBuffer(buffer)
                } else {
                    val existingRaw = reuseRawBmp
                    val raw: Bitmap = if (existingRaw == null || existingRaw.isRecycled || existingRaw.width != rawW || existingRaw.height != capH) {
                        try { existingRaw?.recycle() } catch (_: Exception) {}
                        Bitmap.createBitmap(rawW, capH, Bitmap.Config.ARGB_8888).also { reuseRawBmp = it }
                    } else {
                        existingRaw
                    }
                    raw.copyPixelsFromBuffer(buffer)
                    val srcRect = Rect(0, 0, capW, capH)
                    Canvas(back).drawBitmap(raw, srcRect, srcRect, null)
                }

                // Swap front <-> back secara atomik (0 alokasi heap!)
                val oldFront = frontCapFrame
                frontCapFrame = back
                backCapFrame = oldFront
                hasValidFrame = true
            }
            frameSeq.incrementAndGet()
        } catch (_: Exception) {
            // abaikan frame rusak sementara
        } finally {
            try { image.close() } catch (_: Exception) {}
        }
    }

    private fun grabLatestCapBitmap(forceFresh: Boolean = false): Bitmap? {
        if (forceFresh) {
            imageReader?.let { drainLatestImage(it) }
        }
        synchronized(frameLock) {
            val c = frontCapFrame
            if (hasValidFrame && c != null && !c.isRecycled) return c.copy(Bitmap.Config.ARGB_8888, false)
        }
        imageReader?.let { drainLatestImage(it) }
        synchronized(frameLock) {
            val c = frontCapFrame
            return if (hasValidFrame && c != null && !c.isRecycled) c.copy(Bitmap.Config.ARGB_8888, false) else null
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

    private fun boardOverlayParams(rect: RectF): WindowManager.LayoutParams {
        val w = rect.width().toInt().coerceAtLeast(100)
        val h = rect.height().toInt().coerceAtLeast(100)
        val yOffset = if (statusBarOffsetY > 0) statusBarOffsetY else 0
        return WindowManager.LayoutParams(
            w,
            h,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = rect.left.toInt().coerceAtLeast(0)
            y = (rect.top.toInt() - yOffset).coerceAtLeast(0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    /** Perbarui posisi & ukuran jendela panah tepat di atas papan catur (di Main Thread) + kompensasi otomatis status bar! */
    private fun syncArrowWindowOnUiThread(rect: RectF) {
        val aView = arrowView ?: return
        val p = arrowParams ?: return
        val targetX = rect.left.toInt().coerceAtLeast(0)
        val targetTopScreen = rect.top.toInt().coerceAtLeast(0)
        val targetW = rect.width().toInt().coerceAtLeast(100)
        val targetH = rect.height().toInt().coerceAtLeast(100)

        // Deteksi otomatis apakah OEM menambahkan tinggi status bar ke params.y
        if (statusBarOffsetY < 0 && aView.isAttachedToWindow) {
            val loc = IntArray(2)
            aView.getLocationOnScreen(loc)
            val diff = loc[1] - p.y
            statusBarOffsetY = if (diff in 1..220) diff else 0
        }
        val yOffset = if (statusBarOffsetY > 0) statusBarOffsetY else 0

        p.x = targetX
        p.y = (targetTopScreen - yOffset).coerceAtLeast(0)
        p.width = targetW
        p.height = targetH
        try {
            windowManager.updateViewLayout(aView, p)
        } catch (_: Exception) {}
    }

    private fun flashLockBorderSafe(rect: RectF) {
        val rectCopy = RectF(rect)
        mainHandler.post {
            syncArrowWindowOnUiThread(rectCopy)
            arrowView?.renderLockBorderOnUiThread(
                rectCopy.width().toInt().coerceAtLeast(100),
                rectCopy.height().toInt().coerceAtLeast(100)
            )
        }
        mainHandler.postDelayed({
            if (!arrowsShowing) {
                arrowView?.clearOnUiThread()
            }
        }, 550L)
    }

    private fun setupOverlays() {
        val aView = ArrowOverlayView(this)
        aView.visibility = View.INVISIBLE
        val aParams = boardOverlayParams(boardRect)
        windowManager.addView(aView, aParams)
        arrowView = aView
        arrowParams = aParams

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
            clearArrowsImmediate()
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
                clearArrowsImmediate()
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

    private fun clearArrowsImmediate() {
        arrowsShowing = false
        mainHandler.post {
            arrowView?.clearOnUiThread()
        }
    }

    /** Hapus panah dan tunggu frame baru dari SurfaceFlinger masuk agar papan 100% bersih tanpa bekas panah! */
    private suspend fun clearArrowsAndWaitClean() {
        if (!arrowsShowing) return
        val seqBefore = frameSeq.get()
        arrowsShowing = false
        mainHandler.post {
            arrowView?.clearOnUiThread()
        }
        var waited = 0
        while (waited < 110 && frameSeq.get() == seqBefore) {
            delay(15)
            waited += 15
        }
        delay(20)
        imageReader?.let { drainLatestImage(it) }
    }

    /** Gambar 3 panah di Main Thread lalu tunggu frame hasil render masuk sebelum menyimpan signature! */
    private suspend fun showArrowsAndSyncSignature(isFlipped: Boolean, arrows: List<EngineArrow>) {
        val seqBefore = frameSeq.get()
        lastArrows = arrows
        arrowsShowing = true
        val rectCopy = RectF(boardRect)
        val arrowsCopy = arrows.toList()
        withContext(Dispatchers.Main) {
            syncArrowWindowOnUiThread(rectCopy)
            arrowView?.renderArrowsOnUiThread(
                rectCopy.width().toInt().coerceAtLeast(100),
                rectCopy.height().toInt().coerceAtLeast(100),
                isFlipped,
                arrowsCopy
            )
        }
        var waited = 0
        while (waited < 140 && frameSeq.get() == seqBefore) {
            delay(15)
            waited += 15
        }
        delay(25)
        val postCap = grabLatestCapBitmap(forceFresh = true)
        if (postCap != null) {
            val postBoard = cropBoardFromCap(postCap, boardRect)
            postCap.recycle()
            if (postBoard != null) {
                lastBoardSig = recognizer.computeBoardSignature(postBoard)
                postBoard.recycle()
            }
        }
    }

    /**
     * Tunggu animasi geser bidak selesai hingga papan benar-benar diam (stabil 2 frame beruntun).
     * Jika sudah diam -> hanya 80ms; jika masih bergerak/diseret jari -> tunggu max 240ms.
     */
    private suspend fun captureStableCleanBoard(): Bitmap? {
        if (arrowsShowing) clearArrowsAndWaitClean()
        delay(55)
        val prevCap = grabLatestCapBitmap(forceFresh = true) ?: return null
        val firstCrop = cropBoardFromCap(prevCap, boardRect)
        prevCap.recycle()
        var prevBoard: Bitmap = firstCrop ?: return null
        var prevSig = recognizer.computeBoardSignature(prevBoard)

        for (attempt in 0 until 2) {
            delay(55)
            val nextCap = grabLatestCapBitmap(forceFresh = true) ?: break
            val nextCrop = cropBoardFromCap(nextCap, boardRect)
            nextCap.recycle()
            val nextBoard: Bitmap = nextCrop ?: break
            val nextSig = recognizer.computeBoardSignature(nextBoard)
            if (nextSig == prevSig) {
                nextBoard.recycle()
                return prevBoard
            }
            prevBoard.recycle()
            prevBoard = nextBoard
            prevSig = nextSig
        }
        return prevBoard
    }

    private fun openCalibrationOverlay() {
        if (calibrationView != null) return
        clearArrowsImmediate()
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
                clearArrowsAndWaitClean()
                setOverlayReadout("🔍 Memindai cepat...", "Mencari papan catur di layar", "SCAN")
                hasManualRect = false
                boardLocked = false
                lastBoardSig = 0L
                lastAnalyzedFen = ""
                lastAutoScanMs = 0L

                val cap = grabLatestCapBitmap(forceFresh = true) ?: return@launch
                val foundCap = recognizer.autoDetectBoardRect(cap)
                if (foundCap == null) {
                    cap.recycle()
                    setOverlayReadout("Papan belum terlihat", "Buka game atau tekan 📐 Area manual", "?")
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@LiveEngineService, "Papan belum terdeteksi — buka game atau tekan 📐 Area.", Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }

                val fullRect = capToFullRect(foundCap)
                saveBoardRect(fullRect, manual = false)
                boardLocked = true
                flashLockBorderSafe(boardRect)

                val bmp = cropBoardFromCap(cap, boardRect)
                cap.recycle()
                if (bmp == null) return@launch

                lastBoardSig = recognizer.computeBoardSignature(bmp)
                val scan = recognizer.scanBoardColors(bmp, defaultIsFlipped = !myIsWhite)
                if (scan == null) {
                    bmp.recycle()
                    return@launch
                }

                // Jika posisi awal game (Move 0, Move 1, atau Move 2!)
                val startInfo = scan.startInfo
                if (startInfo != null) {
                    if (autoSideDetect) {
                        myIsWhite = !startInfo.isFlipped
                        updateSideBadge()
                    }
                    val isFlipped = !myIsWhite
                    currentBoard.resetStart()
                    hasActiveGame = true
                    lastAnalyzedFen = ""
                    if (startInfo.midOcc == 0) {
                        if (!recognizer.hasTemplates()) {
                            recognizer.learnFromStartingPosition(bmp, isFlipped, isExactStart = true)
                        }
                        bmp.recycle()
                        if (myIsWhite) {
                            analyzeAndDrawCurrentBoard(isFlipped = false)
                        } else {
                            setOverlayReadout("⚫ Hitam siap", "Panah muncul otomatis setelah Putih jalan", "HITAM")
                        }
                        return@launch
                    } else {
                        val colorGrid = scan.toChessColorGrid(isFlipped)
                        val m1 = currentBoard.matchLegalMoveFromColorGrid(colorGrid)
                        if (m1 != null) {
                            currentBoard.push(m1)
                        } else {
                            val m2 = currentBoard.matchTwoLegalMovesFromColorGrid(colorGrid)
                            if (m2 != null) {
                                currentBoard.push(m2.first)
                                currentBoard.push(m2.second)
                            }
                        }
                        bmp.recycle()
                        if (currentBoard.whiteToMove == myIsWhite) {
                            analyzeAndDrawCurrentBoard(isFlipped)
                        } else {
                            setOverlayReadout("Menunggu lawan...", "Panah muncul otomatis saat giliranmu", "LAWAN")
                        }
                        return@launch
                    }
                }

                // Jika ditekan di tengah game & papan sudah aktif -> langsung coba cocokkan / paksa hitung ulang!
                val isFlipped = !myIsWhite
                val colorGrid = scan.toChessColorGrid(isFlipped)
                if (hasActiveGame) {
                    val m1 = currentBoard.matchLegalMoveFromColorGrid(colorGrid)
                    if (m1 != null) {
                        currentBoard.push(m1)
                    } else {
                        val m2 = currentBoard.matchTwoLegalMovesFromColorGrid(colorGrid)
                        if (m2 != null) {
                            currentBoard.push(m2.first)
                            currentBoard.push(m2.second)
                        } else {
                            // Paksa giliran kita agar panah langsung muncul saat user menekan Pindai!
                            currentBoard.whiteToMove = myIsWhite
                        }
                    }
                    bmp.recycle()
                    lastAnalyzedFen = ""
                    analyzeAndDrawCurrentBoard(isFlipped)
                    return@launch
                }

                // Belum ada game aktif (baru dibuka di tengah game) -> coba template cadangan
                if (recognizer.hasTemplates()) {
                    val grid = recognizer.recognizeBoard(bmp, isFlipped)
                    bmp.recycle()
                    if (grid != null) {
                        val rebuilt = ChessBoard.fromGrid(grid, myIsWhite)
                        if (rebuilt.hasValidKings()) {
                            copyBoardState(rebuilt, myIsWhite)
                            hasActiveGame = true
                            lastAnalyzedFen = ""
                            analyzeAndDrawCurrentBoard(isFlipped)
                            return@launch
                        }
                    }
                } else {
                    bmp.recycle()
                }
                setOverlayReadout(
                    "Buka awal game / tekan 📐",
                    "Terbaca A:${scan.topOcc} B:${scan.botOcc} T:${scan.midOcc} — rapikan area jika meleset",
                    "AREA"
                )
            } finally {
                isRescanning = false
            }
        }
    }

    private fun copyBoardState(src: ChessBoard, whiteTurn: Boolean) {
        src.squares.copyInto(currentBoard.squares)
        currentBoard.whiteToMove = whiteTurn
        currentBoard.castleWK = src.castleWK
        currentBoard.castleWQ = src.castleWQ
        currentBoard.castleBK = src.castleBK
        currentBoard.castleBQ = src.castleBQ
        currentBoard.epSquare = -1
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
            clearArrowsImmediate()
        }
    }

    private fun startMonitoringLoop() {
        monitorJob?.cancel()
        monitorJob = serviceScope.launch {
            while (isActive) {
                delay(55)
                if (isPaused || isRescanning || calibrationView != null) continue

                val capBmp = grabLatestCapBitmap(forceFresh = false) ?: continue
                val nowMs = System.currentTimeMillis()

                // 1. Pemindai Papan 8x8 Instan (< 3ms): selalu cek saat belum terkunci, atau verifikasi tiap 2.5 dtk!
                val shouldAutoScan = !hasManualRect && (!boardLocked || (nowMs - lastAutoScanMs >= 2500L))
                if (shouldAutoScan) {
                    lastAutoScanMs = nowMs
                    val foundCap = recognizer.autoDetectBoardRect(capBmp)
                    if (foundCap == null) {
                        if (boardLocked) {
                            boardLocked = false
                            hasActiveGame = false
                            lastBoardSig = 0L
                            lastAnalyzedFen = ""
                            lastArrows = emptyList()
                            clearArrowsImmediate()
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
                            flashLockBorderSafe(boardRect)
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

                // 2. Dapatkan frame bersih (tanpa panah lama & animasi selesai)
                val stableBmp: Bitmap
                if (lastBoardSig == 0L && !arrowsShowing) {
                    // Pertama kali papan terkunci -> 0ms delay!
                    stableBmp = firstBoardBmp
                } else {
                    firstBoardBmp.recycle()
                    val clean = captureStableCleanBoard() ?: continue
                    stableBmp = clean
                }

                lastBoardSig = recognizer.computeBoardSignature(stableBmp)

                // 3. Pindai warna 3-status 64 kotak (< 2ms!) — tanpa bergantung pada template 12 bidak!
                val scan = recognizer.scanBoardColors(stableBmp, defaultIsFlipped = !myIsWhite)
                if (scan == null) {
                    stableBmp.recycle()
                    continue
                }

                // Jika papan tertutup dialog menu / lobi (jumlah kotak terisi tidak masuk akal untuk catur)
                if (scan.totalOccupied < 2 || scan.totalOccupied > 40) {
                    stableBmp.recycle()
                    if (arrowsShowing) clearArrowsImmediate()
                    continue
                }

                // 4. DETEKSI GAME BARU OTOMATIS (berfungsi di Game 1, Game 2, Game 3... bahkan saat ganti warna!)
                val startInfo = scan.startInfo
                if (startInfo != null) {
                    val detectedMyWhite = !startInfo.isFlipped
                    val sideChanged = autoSideDetect && (myIsWhite != detectedMyWhite)
                    val isDifferentGame = !hasActiveGame ||
                        sideChanged ||
                        currentBoard.fullmove > 1 ||
                        (startInfo.midOcc == 0 && currentBoard.boardFen() != START_BOARD_FEN)

                    if (startInfo.midOcc == 0) {
                        if (isDifferentGame) {
                            if (autoSideDetect) {
                                myIsWhite = detectedMyWhite
                                updateSideBadge()
                            }
                            val isFlipped = !myIsWhite
                            currentBoard.resetStart()
                            hasActiveGame = true
                            lastAnalyzedFen = ""
                            lastArrows = emptyList()
                            if (!recognizer.hasTemplates()) {
                                recognizer.learnFromStartingPosition(stableBmp, isFlipped, isExactStart = true)
                            }
                            stableBmp.recycle()
                            if (myIsWhite) {
                                analyzeAndDrawCurrentBoard(isFlipped = false)
                            } else {
                                clearArrowsImmediate()
                                setOverlayReadout("⚫ Hitam siap", "Panah muncul otomatis setelah Putih jalan", "HITAM")
                            }
                            continue
                        } else {
                            // Sudah di Move 0 game yang sama -> pastikan panah Putih tampil jika sempat tertutup
                            stableBmp.recycle()
                            if (myIsWhite && !arrowsShowing) {
                                analyzeAndDrawCurrentBoard(isFlipped = false)
                            }
                            continue
                        }
                    } else {
                        // midOcc == 1 atau 2: cek apakah ini game baru (Move 1 atau Move 2 awal)
                        val checkFlipped = if (autoSideDetect) startInfo.isFlipped else !myIsWhite
                        val checkColorGrid = scan.toChessColorGrid(checkFlipped)
                        val freshBoard = ChessBoard()
                        val freshMatch = (freshBoard.matchLegalMoveFromColorGrid(checkColorGrid) != null) ||
                            (freshBoard.matchTwoLegalMovesFromColorGrid(checkColorGrid) != null)
                        val isNewGameEarly = isDifferentGame ||
                            (freshMatch && currentBoard.colorGridDiff(checkColorGrid) >= 2 &&
                                currentBoard.matchLegalMoveFromColorGrid(checkColorGrid) == null &&
                                currentBoard.matchTwoLegalMovesFromColorGrid(checkColorGrid) == null)
                        if (isNewGameEarly) {
                            if (autoSideDetect) {
                                myIsWhite = detectedMyWhite
                                updateSideBadge()
                            }
                            currentBoard.resetStart()
                            hasActiveGame = true
                            lastAnalyzedFen = ""
                            lastArrows = emptyList()
                            // Sengaja lanjut ke langkah 5 di bawah agar Move 1 / Move 2 langsung dicocokkan!
                        }
                    }
                }

                val isFlipped = !myIsWhite
                val colorGrid = scan.toChessColorGrid(isFlipped)

                // 5. Pelacakan langkah legal 3-status (1-ply -> 2-ply -> opposite 1-ply -> fallback template)
                if (hasActiveGame) {
                    val curDiff = currentBoard.colorGridDiff(colorGrid)

                    // Jika papan sebenarnya tidak berubah (mis. sentuhan jari / notif lewat), pulihkan panah instan!
                    if (curDiff == 0) {
                        stableBmp.recycle()
                        if (currentBoard.whiteToMove == myIsWhite) {
                            if (lastArrows.isNotEmpty() && currentBoard.toFen() == lastAnalyzedFen) {
                                showArrowsAndSyncSignature(isFlipped, lastArrows)
                            } else {
                                analyzeAndDrawCurrentBoard(isFlipped)
                            }
                        }
                        continue
                    }

                    val m1 = currentBoard.matchLegalMoveFromColorGrid(colorGrid)
                    if (m1 != null) {
                        currentBoard.push(m1)
                        stableBmp.recycle()
                    } else {
                        val m2 = currentBoard.matchTwoLegalMovesFromColorGrid(colorGrid)
                        if (m2 != null) {
                            currentBoard.push(m2.first)
                            currentBoard.push(m2.second)
                            stableBmp.recycle()
                        } else {
                            // Cek 1-ply sisi berlawanan jika tepat 0 error (pemulihan otomatis jika giliran terlewat!)
                            val altBoard = currentBoard.copy().apply { whiteToMove = !whiteToMove }
                            val mAlt = altBoard.matchLegalMoveFromColorGrid(colorGrid)
                            if (mAlt != null && altBoard.copy().apply { push(mAlt) }.colorGridDiff(colorGrid) == 0) {
                                currentBoard.whiteToMove = !currentBoard.whiteToMove
                                currentBoard.push(mAlt)
                                stableBmp.recycle()
                            } else if (curDiff >= 3 && recognizer.hasTemplates()) {
                                // Cadangan jika user melompat banyak langkah / buka ulang tengah game
                                val grid = recognizer.recognizeBoard(stableBmp, isFlipped)
                                stableBmp.recycle()
                                if (grid != null) {
                                    val rebuilt = ChessBoard.fromGrid(grid, myIsWhite)
                                    if (rebuilt.hasValidKings()) {
                                        copyBoardState(rebuilt, myIsWhite)
                                        lastAnalyzedFen = ""
                                    }
                                }
                            } else {
                                stableBmp.recycle()
                                // Belum cocok langkah legal valid (mis. popup menang/kalah di atas papan) -> jangan rusak state!
                                continue
                            }
                        }
                    }

                    if (currentBoard.whiteToMove != myIsWhite) {
                        clearArrowsImmediate()
                        setOverlayReadout("Menunggu lawan...", "Panah muncul otomatis saat giliranmu", "LAWAN")
                        continue
                    }

                    analyzeAndDrawCurrentBoard(isFlipped)
                } else {
                    // Overlay baru dibuka di tengah game yang sedang berjalan
                    if (recognizer.hasTemplates()) {
                        val grid = recognizer.recognizeBoard(stableBmp, isFlipped)
                        stableBmp.recycle()
                        if (grid != null) {
                            val rebuilt = ChessBoard.fromGrid(grid, myIsWhite)
                            if (rebuilt.hasValidKings()) {
                                copyBoardState(rebuilt, myIsWhite)
                                hasActiveGame = true
                                lastAnalyzedFen = ""
                                analyzeAndDrawCurrentBoard(isFlipped)
                                continue
                            }
                        }
                    } else {
                        stableBmp.recycle()
                    }
                    setOverlayReadout(
                        "Menunggu awal game...",
                        "Papan A:${scan.topOcc} B:${scan.botOcc} T:${scan.midOcc} — tekan 📐 jika bingkai meleset",
                        "CEK"
                    )
                }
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
            hasValidFrame = false
            try { frontCapFrame?.recycle() } catch (_: Exception) {}
            frontCapFrame = null
            try { backCapFrame?.recycle() } catch (_: Exception) {}
            backCapFrame = null
            try { reuseRawBmp?.recycle() } catch (_: Exception) {}
            reuseRawBmp = null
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
