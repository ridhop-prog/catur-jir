package com.grandmasterai.chessengine

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Bingkai Kalibrasi 8x8 interaktif — pengguna cukup menggeser / menarik sudut
 * bingkai hijau agar pas tepat di tepi papan catur aplikasi Chess.com HP, lalu klik SIMPAN.
 */
class CalibrationOverlayView(
    context: Context,
    initialRect: RectF,
    private val onSaved: (RectF) -> Unit,
    private val onCancelled: () -> Unit
) : View(context) {

    private val rect = RectF(initialRect)
    private val locOnScreen = IntArray(2)
    private var syncedOffset = false
    private var dragMode = 0 // 0=none, 1=move, 2=resize-BR, 3=resize-TL
    private var lastX = 0f
    private var lastY = 0f

    private val saveBtnRect = RectF()
    private val cancelBtnRect = RectF()

    private val dimPaint = Paint().apply { color = Color.parseColor("#66000000") }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22C55E")
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#AA22C55E")
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22C55E")
        style = Paint.Style.FILL
    }
    private val btnSavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#16A34A") }
    private val btnCancelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#475569") }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 36f
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!syncedOffset) {
            getLocationOnScreen(locOnScreen)
            rect.offset(-locOnScreen[0].toFloat(), -locOnScreen[1].toFloat())
            syncedOffset = true
        }
        val w = width.toFloat()
        val h = height.toFloat()

        // Gelapkan area di luar papan
        canvas.drawRect(0f, 0f, w, rect.top, dimPaint)
        canvas.drawRect(0f, rect.bottom, w, h, dimPaint)
        canvas.drawRect(0f, rect.top, rect.left, rect.bottom, dimPaint)
        canvas.drawRect(rect.right, rect.top, w, rect.bottom, dimPaint)

        // Garis grid 8x8
        val step = rect.width() / 8f
        for (i in 1..7) {
            canvas.drawLine(rect.left + i * step, rect.top, rect.left + i * step, rect.bottom, gridPaint)
            canvas.drawLine(rect.left, rect.top + i * step, rect.right, rect.top + i * step, gridPaint)
        }
        canvas.drawRect(rect, borderPaint)

        // Pegangan sudut (kiri-atas & kanan-bawah) untuk resize ukuran persegi papan
        canvas.drawCircle(rect.left, rect.top, 26f, handlePaint)
        canvas.drawCircle(rect.right, rect.bottom, 26f, handlePaint)

        // Petunjuk & Tombol Simpan / Batal di bawah papan
        val btnY = if (rect.bottom + 150f < h) rect.bottom + 40f else max(120f, rect.top - 120f)
        val btnW = w * 0.38f
        val btnH = 96f
        cancelBtnRect.set(w * 0.09f, btnY, w * 0.09f + btnW, btnY + btnH)
        saveBtnRect.set(w * 0.53f, btnY, w * 0.53f + btnW, btnY + btnH)

        canvas.drawRoundRect(cancelBtnRect, 20f, 20f, btnCancelPaint)
        canvas.drawRoundRect(saveBtnRect, 20f, 20f, btnSavePaint)

        textPaint.textSize = 34f
        canvas.drawText("Batal", cancelBtnRect.centerX(), cancelBtnRect.centerY() + 12f, textPaint)
        canvas.drawText("✓ Simpan Papan", saveBtnRect.centerX(), saveBtnRect.centerY() + 12f, textPaint)

        textPaint.textSize = 30f
        val tipY = if (rect.top > 120f) rect.top - 36f else rect.bottom + 180f
        canvas.drawText("Geser bingkai / tarik bulatan hijau pas ke tepi papan 8×8", w / 2f, tipY, textPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (saveBtnRect.contains(x, y)) {
                    getLocationOnScreen(locOnScreen)
                    val screenRect = RectF(rect)
                    screenRect.offset(locOnScreen[0].toFloat(), locOnScreen[1].toFloat())
                    onSaved(screenRect)
                    return true
                }
                if (cancelBtnRect.contains(x, y)) {
                    onCancelled()
                    return true
                }
                dragMode = when {
                    hypot((x - rect.right).toDouble(), (y - rect.bottom).toDouble()) < 75 -> 2
                    hypot((x - rect.left).toDouble(), (y - rect.top).toDouble()) < 75 -> 3
                    rect.contains(x, y) -> 1
                    else -> 0
                }
                lastX = x
                lastY = y
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = x - lastX
                val dy = y - lastY
                lastX = x
                lastY = y
                when (dragMode) {
                    1 -> {
                        rect.offset(dx, dy)
                        if (rect.left < 0) rect.offset(-rect.left, 0f)
                        if (rect.top < 0) rect.offset(0f, -rect.top)
                        if (rect.right > width) rect.offset(width - rect.right, 0f)
                        if (rect.bottom > height) rect.offset(0f, height - rect.bottom)
                    }
                    2 -> {
                        val size = max(240f, min(width - rect.left, max(rect.width() + dx, rect.height() + dy)))
                        rect.right = rect.left + size
                        rect.bottom = rect.top + size
                    }
                    3 -> {
                        val delta = (dx + dy) / 2f
                        val newLeft = (rect.left + delta).coerceIn(0f, rect.right - 240f)
                        val size = rect.right - newLeft
                        val newTop = (rect.bottom - size).coerceAtLeast(0f)
                        rect.left = rect.right - (rect.bottom - newTop)
                        rect.top = newTop
                    }
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragMode = 0
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
