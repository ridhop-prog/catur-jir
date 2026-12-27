package com.grandmasterai.chessengine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.widget.ImageView
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Overlay Panah berbasis ImageView + Bitmap native (100% tampil di semua HP Android 8-15!):
 * - Ukurannya diposisikan tepat seukuran `boardRect` (bukan MATCH_PARENT + NO_LIMITS yang sering
 *   diblokir/hilang di layer GPU OEM Xiaomi/Samsung/Oppo/Vivo!).
 * - Semua pembaruan bitmap dipanggil di Main UI Thread lewat setImageBitmap() -> 0 masalah redraw!
 * - 3 panah ramping & tajam dengan halo tipis agar jelas di petak terang maupun gelap:
 *   🔴 Beresiko, 🟡 Biasa, 🔵 Terbaik (atau 💎 Cyan Brilian !!) + badge persentase ringkas.
 */
class ArrowOverlayView(context: Context) : ImageView(context) {

    private var currentBitmap: Bitmap? = null

    private val haloLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#660F172A")
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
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
        strokeWidth = 2.0f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val lockBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#AA22C55E")
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }

    init {
        scaleType = ScaleType.FIT_XY
        setBackgroundColor(Color.TRANSPARENT)
    }

    /** Harus dipanggil di Main UI Thread! Menggambar 3 panah ramping + badge ke Bitmap baru lalu menampilkannya. */
    fun renderArrowsOnUiThread(widthPx: Int, heightPx: Int, isFlipped: Boolean, arrows: List<EngineArrow>) {
        if (widthPx < 64 || heightPx < 64 || arrows.isEmpty()) {
            clearOnUiThread()
            return
        }

        val bmp = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val sqW = widthPx / 8f
        val sqH = heightPx / 8f
        val sqSize = sqW

        for (arrow in arrows) {
            val (sx, sy) = sqCenter(arrow.fromSq, isFlipped, sqW, sqH)
            val (ex, ey) = sqCenter(arrow.toSq, isFlipped, sqW, sqH)
            val dx = ex - sx
            val dy = ey - sy
            val len = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
            val ux = dx / len
            val uy = dy / len

            // Padding rapi agar bidak di kotak asal & tujuan tidak tertutup
            val startPad = sqSize * 0.24f
            val endPad = sqSize * 0.24f
            val x1 = sx + ux * startPad
            val y1 = sy + uy * startPad
            val x2 = ex - ux * endPad
            val y2 = ey - uy * endPad

            // Proporsi ramping namun tajam & jelas terlihat di layar HP 1080p/440dpi
            val spec = when {
                arrow.type == ArrowType.BEST && arrow.isBrilliant ->
                    StyleSpec(Color.parseColor("#06B6D4"), Color.parseColor("#ECFEFF"), 0.068f, 238, 0.56f)
                arrow.type == ArrowType.BEST ->
                    StyleSpec(Color.parseColor("#3B82F6"), Color.parseColor("#EFF6FF"), 0.064f, 232, 0.56f)
                arrow.type == ArrowType.NORMAL ->
                    StyleSpec(Color.parseColor("#FACC15"), Color.parseColor("#FEF9C3"), 0.050f, 208, 0.45f)
                else ->
                    StyleSpec(Color.parseColor("#EF4444"), Color.parseColor("#FEE2E2"), 0.048f, 192, 0.65f)
            }

            val sw = (sqSize * spec.widthRatio).coerceAtLeast(5.5f)
            val headLen = sw * 2.35f
            val headHalfW = sw * 1.42f

            val lx2 = x2 - ux * (headLen * 0.68f)
            val ly2 = y2 - uy * (headLen * 0.68f)

            // Halo gelap sangat tipis agar panah kontras di petak terang maupun gelap
            haloLinePaint.strokeWidth = sw + 2.5f
            canvas.drawLine(x1, y1, lx2, ly2, haloLinePaint)

            linePaint.color = spec.stroke
            linePaint.alpha = spec.alpha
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
            headPaint.color = spec.stroke
            headPaint.alpha = (spec.alpha + 15).coerceAtMost(250)
            canvas.drawPath(path, headPaint)

            // Badge persentase ringkas & tajam terbaca di layar HP
            val bx = x1 + (x2 - x1) * spec.badgeFrac
            val by = y1 + (y2 - y1) * spec.badgeFrac
            val label = if (arrow.isBrilliant) "!! ${arrow.pct}%" else "${arrow.pct}%"
            textPaint.textSize = (sqSize * 0.175f).coerceIn(19f, 27f)
            val textW = textPaint.measureText(label)
            val bw = textW + sqSize * 0.16f
            val bh = textPaint.textSize * 1.38f
            val pill = RectF(bx - bw / 2f, by - bh / 2f, bx + bw / 2f, by + bh / 2f)

            badgeBgPaint.color = if (arrow.isBrilliant) Color.parseColor("#E0083344") else Color.parseColor("#D90F172A")
            badgeStrokePaint.color = spec.stroke
            badgeStrokePaint.alpha = spec.alpha
            canvas.drawRoundRect(pill, bh / 2f, bh / 2f, badgeBgPaint)
            canvas.drawRoundRect(pill, bh / 2f, bh / 2f, badgeStrokePaint)

            textPaint.color = spec.text
            val fm = textPaint.fontMetrics
            val textY = by - (fm.ascent + fm.descent) / 2f
            canvas.drawText(label, bx, textY, textPaint)
        }

        val prev = currentBitmap
        currentBitmap = bmp
        setImageBitmap(bmp)
        visibility = VISIBLE
        if (prev != null && !prev.isRecycled) {
            prev.recycle()
        }
    }

    /** Harus dipanggil di Main UI Thread! Menampilkan bingkai hijau tipis sejenak saat papan baru terkunci. */
    fun renderLockBorderOnUiThread(widthPx: Int, heightPx: Int) {
        if (widthPx < 64 || heightPx < 64) return
        val bmp = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawRect(3f, 3f, widthPx - 3f, heightPx - 3f, lockBorderPaint)
        val prev = currentBitmap
        currentBitmap = bmp
        setImageBitmap(bmp)
        visibility = VISIBLE
        if (prev != null && !prev.isRecycled) {
            prev.recycle()
        }
    }

    /** Harus dipanggil di Main UI Thread! */
    fun clearOnUiThread() {
        setImageDrawable(null)
        visibility = INVISIBLE
        val prev = currentBitmap
        currentBitmap = null
        if (prev != null && !prev.isRecycled) {
            prev.recycle()
        }
    }

    private fun sqCenter(sq: Int, isFlipped: Boolean, sqW: Float, sqH: Float): Pair<Float, Float> {
        val file = sq % 8
        val rank = sq / 8
        val col = if (isFlipped) 7 - file else file
        val row = if (isFlipped) rank else 7 - rank
        return (col + 0.5f) * sqW to (row + 0.5f) * sqH
    }

    private data class StyleSpec(
        val stroke: Int,
        val text: Int,
        val widthRatio: Float,
        val alpha: Int,
        val badgeFrac: Float
    )
}
