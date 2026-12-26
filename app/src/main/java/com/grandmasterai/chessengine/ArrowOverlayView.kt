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
 * View transparan TEMBUS SENTUH dengan 3 panah super ramping & non-intrusive untuk layar HP:
 * - Garis tipis semi-transparan agar bidak & petak tetap terlihat jelas 100%
 * - 🔴 Beresiko, 🟡 Biasa, 🔵 Terbaik (atau 💎 Cyan Brilian !!) + micro badge persentase
 * - Badge diletakkan sedikit berjarak di sepanjang batang panah agar tidak saling menumpuk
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
        strokeWidth = 1.4f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val lockBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6622C55E")
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }

    fun updateState(rect: RectF, flipped: Boolean, newArrows: List<EngineArrow>) {
        boardRect = RectF(rect)
        isFlipped = flipped
        arrows = newArrows
        postInvalidate()
    }

    fun flashBoardLocked(rect: RectF) {
        boardRect = RectF(rect)
        showLockFrameUntil = System.currentTimeMillis() + 420L
        postInvalidate()
        postDelayed({ postInvalidate() }, 460L)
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

        // Garis hijau sangat tipis selama 0.42 dtk saat papan terkunci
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

            // Padding lebar agar pangkal & ujung panah tidak menutupi bidak
            val startPad = sqSize * 0.28f
            val endPad = sqSize * 0.30f
            val x1 = sx + ux * startPad
            val y1 = sy + uy * startPad
            val x2 = ex - ux * endPad
            val y2 = ey - uy * endPad

            // Panah super tipis, bersih, & semi-transparan agar tidak menghalangi layar HP
            val (strokeColor, textColor, widthRatio, alphaVal, badgeFrac) = when {
                arrow.type == ArrowType.BEST && arrow.isBrilliant ->
                    StyleSpec(Color.parseColor("#06B6D4"), Color.parseColor("#CFFAFE"), 0.046f, 215, 0.56f)
                arrow.type == ArrowType.BEST ->
                    StyleSpec(Color.parseColor("#3B82F6"), Color.parseColor("#DBEAFE"), 0.042f, 200, 0.56f)
                arrow.type == ArrowType.NORMAL ->
                    StyleSpec(Color.parseColor("#FACC15"), Color.parseColor("#FEF9C3"), 0.032f, 165, 0.46f)
                else ->
                    StyleSpec(Color.parseColor("#EF4444"), Color.parseColor("#FEE2E2"), 0.030f, 145, 0.64f)
            }

            val sw = (sqSize * widthRatio).coerceAtLeast(3.2f)
            val headLen = sw * 2.15f
            val headHalfW = sw * 1.25f

            val lx2 = x2 - ux * (headLen * 0.68f)
            val ly2 = y2 - uy * (headLen * 0.68f)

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
            headPaint.alpha = (alphaVal + 18).coerceAtMost(245)
            canvas.drawPath(path, headPaint)

            // Micro-badge persentase super ringkas (tidak mengganggu pandangan layar!)
            val bx = x1 + (x2 - x1) * badgeFrac
            val by = y1 + (y2 - y1) * badgeFrac
            val label = if (arrow.isBrilliant) "!! ${arrow.pct}%" else "${arrow.pct}%"
            textPaint.textSize = (sqSize * 0.115f).coerceIn(11f, 16f)
            val textW = textPaint.measureText(label)
            val bw = textW + sqSize * 0.11f
            val bh = textPaint.textSize * 1.34f
            val pill = RectF(bx - bw / 2f, by - bh / 2f, bx + bw / 2f, by + bh / 2f)

            badgeBgPaint.color = if (arrow.isBrilliant) Color.parseColor("#C8083344") else Color.parseColor("#B80F172A")
            badgeStrokePaint.color = strokeColor
            badgeStrokePaint.alpha = alphaVal
            canvas.drawRoundRect(pill, bh / 2f, bh / 2f, badgeBgPaint)
            canvas.drawRoundRect(pill, bh / 2f, bh / 2f, badgeStrokePaint)

            textPaint.color = textColor
            val fm = textPaint.fontMetrics
            val textY = by - (fm.ascent + fm.descent) / 2f
            canvas.drawText(label, bx, textY, textPaint)
        }
    }

    private data class StyleSpec(
        val stroke: Int,
        val text: Int,
        val widthRatio: Float,
        val alpha: Int,
        val badgeFrac: Float
    )
}
