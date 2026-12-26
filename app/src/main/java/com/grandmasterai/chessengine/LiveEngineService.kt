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

/**
 * Foreground Service Live Screen Engine dengan Pemindai Papan Otomatis:
 * Begitu dinyalakan, langsung memindai layar mencari papan catur 8x8.
 * Saat permainan mulai, otomatis mengunci posisi papan, mendeteksi warna Putih/Hitam,
 * merekam tema 32 bidak, dan langsung memunculkan 3 panah Stockfish tanpa setup manual!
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

    private var arrowView: ArrowOverlayView? = null
    private var controlView: View? = null
    private var calibrationView: CalibrationOverlayView? = null
    private var tvOverlayStatus: TextView? = null
    private var btnFlipSide: TextView? = null
    private var btnPauseOverlay: TextView? = null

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

        imageReader = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 2)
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

    private fun setupOverlays() {
        val aView = ArrowOverlayView(this)
        val arrowParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        windowManager.addView(aView, arrowParams)
        arrowView = aView

        val panel = LayoutInflater.from(this).inflate(R.layout.overlay_control_panel, null)
        val ctrlParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 110
        }

        tvOverlayStatus = panel.findViewById(R.id.tvOverlayStatus)
        btnFlipSide = panel.findViewById(R.id.btnFlipSide)
        btnPauseOverlay = panel.findViewById(R.id.btnPauseOverlay)
        updateSideIcon()

        val dragHandle = panel.findViewById<View>(R.id.tvDragHandle)
        var initX = 0; var initY = 0; var touchX = 0f; var touchY = 0f
        dragHandle.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = ctrlParams.x; initY = ctrlParams.y
                    touchX = ev.rawX; touchY = ev.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    ctrlParams.x = initX + (ev.rawX - touchX).toInt()
                    ctrlParams.y = initY + (ev.rawY - touchY).toInt()
                    try { windowManager.updateViewLayout(panel, ctrlParams) } catch (_: Exception) {}
                    true
                }
                else -> false
            }
        }

        panel.findViewById<View>(R.id.btnCalibrate).setOnClickListener { openCalibrationOverlay() }
        panel.findViewById<View>(R.id.btnLearnStart).setOnClickListener { captureStartingTemplates() }
        btnFlipSide?.setOnClickListener {
            myIsWhite = !myIsWhite
            autoSideDetect = false
            updateSideIcon()
            lastBoardSig = 0L
            lastAnalyzedFen = ""
            arrowView?.clearArrows()
            setOverlayStatus(if (myIsWhite) "Sisi: Putih ⚪" else "Sisi: Hitam ⚫")
        }
        btnPauseOverlay?.setOnClickListener {
            isPaused = !isPaused
            btnPauseOverlay?.text = if (isPaused) "▶" else "⏸"
            if (isPaused) {
                arrowView?.clearArrows()
                setOverlayStatus("Dijeda")
            } else {
                lastBoardSig = 0L
                setOverlayStatus("Memindai...")
            }
        }
        panel.findViewById<View>(R.id.btnStopOverlay).setOnClickListener { stopSelf() }

        windowManager.addView(panel, ctrlParams)
        controlView = panel
        setOverlayStatus("🔍 Memindai papan...")
    }

    private fun updateSideIcon() {
        mainHandler.post {
            btnFlipSide?.text = if (myIsWhite) "⚪" else "⚫"
        }
    }

    private fun setOverlayStatus(msg: String) {
        mainHandler.post {
            tvOverlayStatus?.text = msg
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
                setOverlayStatus("Papan disimpan ✓")
                Toast.makeText(this, "Posisi papan dikunci secara manual.", Toast.LENGTH_SHORT).show()
            },
            onCancelled = { closeCalibrationOverlay() }
        )
        val calParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        windowManager.addView(calView, calParams)
        calibrationView = calView
    }

    private fun closeCalibrationOverlay() {
        calibrationView?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        calibrationView = null
    }

    private fun captureStartingTemplates() {
        serviceScope.launch {
            val full = grabFullScreenBitmap() ?: return@launch
            val detected = if (!hasManualRect) recognizer.autoDetectBoardRect(full) else null
            if (detected != null) {
                saveBoardRect(detected, manual = false)
                boardLocked = true
            }
            val bmp = cropBoard(full, boardRect)
            full.recycle()
            if (bmp == null) return@launch

            val autoFlip = recognizer.detectStartingPositionFlipped(bmp)
            if (autoFlip != null) {
                myIsWhite = !autoFlip
                updateSideIcon()
            }
            val ok = recognizer.learnFromStartingPosition(bmp, !myIsWhite)
            bmp.recycle()
            if (ok) {
                currentBoard.resetStart()
                lastBoardSig = 0L
                lastAnalyzedFen = ""
                setOverlayStatus("Tema direkam ✓")
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@LiveEngineService, "✅ Papan & 32 bidak direkam!", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun grabFullScreenBitmap(): Bitmap? {
        val reader = imageReader ?: return null
        val image = try { reader.acquireLatestImage() } catch (_: Exception) { null } ?: return null
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * screenW
            val fullBmp = Bitmap.createBitmap(
                screenW + rowPadding / pixelStride,
                screenH,
                Bitmap.Config.ARGB_8888
            )
            fullBmp.copyPixelsFromBuffer(buffer)
            if (fullBmp.width > screenW) {
                val trimmed = Bitmap.createBitmap(fullBmp, 0, 0, screenW, screenH)
                fullBmp.recycle()
                return trimmed
            }
            return fullBmp
        } catch (_: Exception) {
            return null
        } finally {
            image.close()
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

    private fun startMonitoringLoop() {
        monitorJob?.cancel()
        monitorJob = serviceScope.launch {
            while (isActive) {
                delay(220)
                if (isPaused || calibrationView != null) continue

                val fullBmp = grabFullScreenBitmap() ?: continue
                val nowMs = System.currentTimeMillis()

                // 1. PEMINDAI PAPAN OTOMATIS:
                //    - Aktif langsung sejak service dimulai!
                //    - Jika papan belum terkunci, scan tiap ~350ms sampai papan 8x8 terlihat di layar.
                //    - Jika papan sudah terkunci (mode auto), verifikasi ulang tiap 3 detik agar kalau user
                //      keluar dari papan, panah otomatis bersih dan siap mendeteksi game berikutnya.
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
                        setOverlayStatus("🔍 Memindai papan...")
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
                            setOverlayStatus("Papan terkunci ✓")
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

                // Tunggu 130ms agar animasi perpindahan bidak selesai
                boardBmp.recycle()
                delay(130)
                val fullStable = grabFullScreenBitmap() ?: continue
                val stableBmp = cropBoard(fullStable, boardRect)
                fullStable.recycle()
                if (stableBmp == null) continue

                lastBoardSig = recognizer.computeBoardSignature(stableBmp)

                // 2. DETEKSI OTOMATIS GAME BARU (32 BIDAK AWAL) + AUTO-DETECT WARNA + AUTO-LEARN TEMA!
                val startFlip = recognizer.detectStartingPositionFlipped(stableBmp)
                if (startFlip != null) {
                    if (autoSideDetect) {
                        myIsWhite = !startFlip
                        updateSideIcon()
                    }
                    // Otomatis rekam template 32 bidak langsung dari layar begitu game mulai!
                    recognizer.learnFromStartingPosition(stableBmp, !myIsWhite)
                    currentBoard.resetStart()
                    lastAnalyzedFen = ""
                    stableBmp.recycle()

                    if (myIsWhite) {
                        setOverlayStatus("⚪ Game mulai...")
                        val arrows = engine.analyzeThreeArrows(currentBoard.copy(), speedMode)
                        if (arrows.isNotEmpty()) {
                            lastAnalyzedFen = currentBoard.toFen()
                            val best = arrows.find { it.type == ArrowType.BEST }
                            val lbl = if (best != null) {
                                if (best.isBrilliant) "💎 !! ${best.san} ${best.pct}%" else "🔵 ${best.san} ${best.pct}%"
                            } else "Siap"
                            setOverlayStatus(lbl)
                            arrowView?.updateState(boardRect, false, arrows)
                        }
                    } else {
                        arrowView?.clearArrows()
                        setOverlayStatus("⚫ Tunggu Putih...")
                    }
                    continue
                }

                if (!recognizer.hasTemplates()) {
                    stableBmp.recycle()
                    setOverlayStatus("Tunggu awal game / 📸")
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
                    setOverlayStatus("Giliran lawan...")
                    continue
                }

                val fenNow = currentBoard.toFen()
                if (fenNow == lastAnalyzedFen) continue
                lastAnalyzedFen = fenNow

                setOverlayStatus("Menganalisis...")
                val arrows = engine.analyzeThreeArrows(currentBoard.copy(), speedMode)
                if (arrows.isNotEmpty()) {
                    val best = arrows.find { it.type == ArrowType.BEST }
                    val label = if (best != null) {
                        if (best.isBrilliant) "💎 !! ${best.san} ${best.pct}%" else "🔵 ${best.san} ${best.pct}%"
                    } else "Siap"
                    setOverlayStatus(label)
                    arrowView?.updateState(boardRect, isFlipped, arrows)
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
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        try { mediaProjection?.stop() } catch (_: Exception) {}
        engine.close()
        sendBroadcast(Intent(BROADCAST_STATE).setPackage(packageName))
        super.onDestroy()
    }
}
