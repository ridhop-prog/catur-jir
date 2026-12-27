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
 * View transparan TEMBUS SENTUH dengan 3 panah super ramping & presisi 1 piksel:
 * - Otomatis mengompensasi posisi layar (status bar / notch) via getLocationOnScreen()
 *   sehingga panah TIDAK PERNAH bergeser turun 1 kotak di HP Samsung/Xiaomi/Oppo/Vivo!
 * - 🔴 Beresiko, 🟡 Biasa, 🔵 Terbaik (atau 💎 Cyan Brilian !!) + micro badge persentase
 */
class ArrowOverlayView(context: Context) : View(context) {

    private var boardRect: RectF = RectF()
    private var isFlipped: Boolean = false
    private var arrows: List<EngineArrow> = emptyList()
    private var showLockFrameUntil: Long = 0L
    private val locOnScreen = IntArray(2)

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
        color = Color.parseColor("#8822C55E")
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    fun updateState(rect: RectF, flipped: Boolean, newArrows: List<EngineArrow>) {
        boardRect = RectF(rect)
        isFlipped = flipped
        arrows = newArrows
        postInvalidate()
    }

    fun flashBoardLocked(rect: RectF) {
        boardRect = RectF(rect)
        showLockFrameUntil = System.currentTimeMillis() + 550L
        postInvalidate()
        postDelayed({ postInvalidate() }, 600L)
    }

    fun clearArrows() {
        arrows = emptyList()
        postInvalidate()
    }

    private fun sqCenter(sq: Int, drawLeft: Float, drawTop: Float, sqW: Float, sqH: Float): Pair<Float, Float> {
        val file = sq % 8
        val rank = sq / 8
        val col = if (isFlipped) 7 - file else file
        val row = if (isFlipped) rank else 7 - rank
        val cx = drawLeft + (col + 0.5f) * sqW
        val cy = drawTop + (row + 0.5f) * sqH
        return cx to cy
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (boardRect.width() < 50f) return

        // Kompensasi otomatis offset status bar / notch agar koordinat MediaProjection sejajar 100%!
        getLocationOnScreen(locOnScreen)
        val drawLeft = boardRect.left - locOnScreen[0].toFloat()
        val drawTop = boardRect.top - locOnScreen[1].toFloat()
        val drawRight = drawLeft + boardRect.width()
        val drawBottom = drawTop + boardRect.height()

        if (System.currentTimeMillis() < showLockFrameUntil) {
            canvas.drawRect(drawLeft, drawTop, drawRight, drawBottom, lockBorderPaint)
        }

        if (arrows.isEmpty()) return

        val sqW = boardRect.width() / 8f
        val sqH = boardRect.height() / 8f
        val sqSize = sqW

        for (arrow in arrows) {
            val (sx, sy) = sqCenter(arrow.fromSq, drawLeft, drawTop, sqW, sqH)
            val (ex, ey) = sqCenter(arrow.toSq, drawLeft, drawTop, sqW, sqH)
            val dx = ex - sx
            val dy = ey - sy
            val len = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
            val ux = dx / len
            val uy = dy / len

            val startPad = sqSize * 0.28f
            val endPad = sqSize * 0.30f
            val x1 = sx + ux * startPad
            val y1 = sy + uy * startPad
            val x2 = ex - ux * endPad
            val y2 = ey - uy * endPad

            val (strokeColor, textColor, widthRatio, alphaVal, badgeFrac) = when {
                arrow.type == ArrowType.BEST && arrow.isBrilliant ->
                    StyleSpec(Color.parseColor("#06B6D4"), Color.parseColor("#CFFAFE"), 0.046f, 218, 0.56f)
                arrow.type == ArrowType.BEST ->
                    StyleSpec(Color.parseColor("#3B82F6"), Color.parseColor("#DBEAFE"), 0.042f, 205, 0.56f)
                arrow.type == ArrowType.NORMAL ->
                    StyleSpec(Color.parseColor("#FACC15"), Color.parseColor("#FEF9C3"), 0.032f, 168, 0.46f)
                else ->
                    StyleSpec(Color.parseColor("#EF4444"), Color.parseColor("#FEE2E2"), 0.030f, 148, 0.64f)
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
