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
 * View transparan TEMBUS SENTUH yang menggambar 3 panah engine + persentase
 * (🔴 Beresiko, 🟡 Biasa, 🔵 Terbaik / 💎 Brilian !!) tepat di atas papan aplikasi Chess.com HP.
 */
class ArrowOverlayView(context: Context) : View(context) {

    private var boardRect: RectF = RectF()
    private var isFlipped: Boolean = false
    private var arrows: List<EngineArrow> = emptyList()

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
        strokeWidth = 3.5f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    fun updateState(rect: RectF, flipped: Boolean, newArrows: List<EngineArrow>) {
        boardRect = RectF(rect)
        isFlipped = flipped
        arrows = newArrows
        postInvalidate()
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
        if (boardRect.width() < 50f || arrows.isEmpty()) return

        val sqSize = boardRect.width() / 8f

        for (arrow in arrows) {
            val (sx, sy) = sqCenter(arrow.fromSq)
            val (ex, ey) = sqCenter(arrow.toSq)
            val dx = ex - sx
            val dy = ey - sy
            val len = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
            val ux = dx / len
            val uy = dy / len

            val startPad = sqSize * 0.18f
            val endPad = sqSize * 0.24f
            val x1 = sx + ux * startPad
            val y1 = sy + uy * startPad
            val x2 = ex - ux * endPad
            val y2 = ey - uy * endPad

            val (strokeColor, textColor, strokeWidthRatio) = when {
                arrow.type == ArrowType.BEST && arrow.isBrilliant ->
                    Triple(Color.parseColor("#06B6D4"), Color.parseColor("#CFFAFE"), 0.135f)
                arrow.type == ArrowType.BEST ->
                    Triple(Color.parseColor("#3B82F6"), Color.parseColor("#BFDBFE"), 0.125f)
                arrow.type == ArrowType.NORMAL ->
                    Triple(Color.parseColor("#FACC15"), Color.parseColor("#FEF08A"), 0.095f)
                else ->
                    Triple(Color.parseColor("#EF4444"), Color.parseColor("#FECACA"), 0.095f)
            }

            val sw = sqSize * strokeWidthRatio
            val headLen = sw * 2.4f
            val headHalfW = sw * 1.45f

            // Garis panah berhenti tepat di pangkal kepala panah
            val lx2 = x2 - ux * (headLen * 0.72f)
            val ly2 = y2 - uy * (headLen * 0.72f)

            linePaint.color = strokeColor
            linePaint.alpha = if (arrow.type == ArrowType.BEST) 242 else 215
            linePaint.strokeWidth = sw
            canvas.drawLine(x1, y1, lx2, ly2, linePaint)

            // Kepala panah segitiga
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
            headPaint.alpha = if (arrow.type == ArrowType.BEST) 248 else 220
            canvas.drawPath(path, headPaint)

            // Badge persentase (plus !! untuk Langkah Brilian)
            val bx = x1 + (x2 - x1) * 0.58f
            val by = y1 + (y2 - y1) * 0.58f
            val label = if (arrow.isBrilliant) "!! ${arrow.pct}%" else "${arrow.pct}%"
            textPaint.textSize = (sqSize * 0.22f).coerceIn(20f, 32f)
            val textW = textPaint.measureText(label)
            val bw = textW + sqSize * 0.24f
            val bh = textPaint.textSize * 1.55f
            val pill = RectF(bx - bw / 2f, by - bh / 2f, bx + bw / 2f, by + bh / 2f)

            badgeBgPaint.color = if (arrow.isBrilliant) Color.parseColor("#F0083344") else Color.parseColor("#E80F172A")
            badgeStrokePaint.color = strokeColor
            canvas.drawRoundRect(pill, bh / 2f, bh / 2f, badgeBgPaint)
            canvas.drawRoundRect(pill, bh / 2f, bh / 2f, badgeStrokePaint)

            textPaint.color = textColor
            val fm = textPaint.fontMetrics
            val textY = by - (fm.ascent + fm.descent) / 2f
            canvas.drawText(label, bx, textY, textPaint)
        }
    }
}
