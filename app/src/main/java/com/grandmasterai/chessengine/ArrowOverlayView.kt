package com.grandmasterai.chessengine

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * View transparan TEMBUS SENTUH bergaya ramping seperti versi Desktop Laptop:
 * - 3 panah tipis & presisi: 🔴 Beresiko, 🟡 Biasa, 🔵 Terbaik (atau 💎 Cyan Brilian !!)
 * - Badge persentase ringkas agar tidak menutupi bidak di layar HP
 * - Indikator bingkai tipis sekilas saat pemindai papan otomatis mengunci papan 8x8
 */
class ArrowOverlayView(context: Context) : View(context) {

    private var boardRect: RectF = RectF()
    private var isFlipped: Boolean = false
    private var arrows: List<EngineArrow> = emptyList()
    private var showLockFrameUntil: Long = 0L

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val badgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val lockBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8822C55E")
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }

    fun updateState(rect: RectF, flipped: Boolean, newArrows: List<EngineArrow>) {
        boardRect = RectF(rect)
        isFlipped = flipped
        arrows = newArrows
        postInvalidate()
    }

    fun flashBoardLocked(rect: RectF) {
        boardRect = RectF(rect)
        showLockFrameUntil = System.currentTimeMillis() + 900L
        postInvalidate()
        postDelayed({ postInvalidate() }, 950L)
    }

    fun clearArrows() {
        arrows = emptyList()
        postInvalidate()
    }

    private fun sqCenter(sq: Int): Pair<Float, Float> {
        val file = sq % 8
        val rank = sq / 8
        val col = if (isFlipped) 7 - file else file
        val row = if (isFlipped) rank else 7 - rank
        val sqW = boardRect.width() / 8f
        val sqH = boardRect.height() / 8f
        val cx = boardRect.left + (col + 0.5f) * sqW
        val cy = boardRect.top + (row + 0.5f) * sqH
        return cx to cy
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (boardRect.width() < 50f) return

        // Garis hijau halus selama 0.9 dtk saat pemindai papan otomatis mengunci papan baru
        if (System.currentTimeMillis() < showLockFrameUntil) {
            canvas.drawRect(boardRect, lockBorderPaint)
        }

        if (arrows.isEmpty()) return

        val sqSize = boardRect.width() / 8f

        for (arrow in arrows) {
            val (sx, sy) = sqCenter(arrow.fromSq)
            val (ex, ey) = sqCenter(arrow.toSq)
            val dx = ex - sx
            val dy = ey - sy
            val len = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
            val ux = dx / len
            val uy = dy / len

            // Padding lebih lega agar tidak menutupi bidak asal & tujuan (mirip versi laptop)
            val startPad = sqSize * 0.22f
            val endPad = sqSize * 0.26f
            val x1 = sx + ux * startPad
            val y1 = sy + uy * startPad
            val x2 = ex - ux * endPad
            val y2 = ey - uy * endPad

            // Panah ramping & elegan (sama seperti preset laptop terbaru)
            val (strokeColor, textColor, widthRatio, alphaVal) = when {
                arrow.type == ArrowType.BEST && arrow.isBrilliant ->
                    Quad(Color.parseColor("#06B6D4"), Color.parseColor("#CFFAFE"), 0.080f, 240)
                arrow.type == ArrowType.BEST ->
                    Quad(Color.parseColor("#3B82F6"), Color.parseColor("#BFDBFE"), 0.072f, 230)
                arrow.type == ArrowType.NORMAL ->
                    Quad(Color.parseColor("#FACC15"), Color.parseColor("#FEF08A"), 0.056f, 198)
                else ->
                    Quad(Color.parseColor("#EF4444"), Color.parseColor("#FECACA"), 0.056f, 184)
            }

            val sw = sqSize * widthRatio
            val headLen = sw * 2.35f
            val headHalfW = sw * 1.45f

            val lx2 = x2 - ux * (headLen * 0.70f)
            val ly2 = y2 - uy * (headLen * 0.70f)

            linePaint.color = strokeColor
            linePaint.alpha = alphaVal
            linePaint.strokeWidth = sw
            canvas.drawLine(x1, y1, lx2, ly2, linePaint)

            val angle = atan2(dy.toDouble(), dx.toDouble())
            val path = Path().apply {
                moveTo(x2, y2)
                lineTo(
                    (x2 - headLen * cos(angle) + headHalfW * sin(angle)).toFloat(),
                    (y2 - headLen * sin(angle) - headHalfW * cos(angle)).toFloat()
                )
                lineTo(
                    (x2 - headLen * cos(angle) - headHalfW * sin(angle)).toFloat(),
                    (y2 - headLen * sin(angle) + headHalfW * cos(angle)).toFloat()
                )
                close()
            }
            headPaint.color = strokeColor
            headPaint.alpha = (alphaVal + 12).coerceAtMost(255)
            canvas.drawPath(path, headPaint)

            // Badge persentase ringkas (tidak mengganggu papan)
            val bx = x1 + (x2 - x1) * 0.58f
            val by = y1 + (y2 - y1) * 0.58f
            val label = if (arrow.isBrilliant) "!! ${arrow.pct}%" else "${arrow.pct}%"
            textPaint.textSize = (sqSize * 0.165f).coerceIn(15f, 23f)
            val textW = textPaint.measureText(label)
            val bw = textW + sqSize * 0.18f
            val bh = textPaint.textSize * 1.48f
            val pill = RectF(bx - bw / 2f, by - bh / 2f, bx + bw / 2f, by + bh / 2f)

            badgeBgPaint.color = if (arrow.isBrilliant) Color.parseColor("#E6083344") else Color.parseColor("#D40F172A")
            badgeStrokePaint.color = strokeColor
            canvas.drawRoundRect(pill, bh / 2f, bh / 2f, badgeBgPaint)
            canvas.drawRoundRect(pill, bh / 2f, bh / 2f, badgeStrokePaint)

            textPaint.color = textColor
            val fm = textPaint.fontMetrics
            val textY = by - (fm.ascent + fm.descent) / 2f
            canvas.drawText(label, bx, textY, textPaint)
        }
    }

    private data class Quad(val stroke: Int, val text: Int, val widthRatio: Float, val alpha: Int)
}
