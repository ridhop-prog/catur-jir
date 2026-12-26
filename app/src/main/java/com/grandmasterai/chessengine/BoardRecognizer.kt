package com.grandmasterai.chessengine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pengenal Papan & 64 Kotak Catur Otomatis (Akurat di semua tema Chess.com / Lichess HP):
 * 1) autoDetectBoardRect(): memindai layar penuh dengan fokus area pinggir kotak & baris tengah
 *    sehingga tetap mengunci papan 8x8 secara presisi di tema hijau, coklat, biru, maupun kayu.
 * 2) detectStartingPositionFlipped(): mendeteksi game baru (baik 32 bidak awal maupun setelah
 *    langkah 1 Putih!) memakai deteksi kontras outline + gradien dalam kotak (akurat bahkan untuk
 *    pion putih di atas kotak krem terang!).
 * 3) learnFromStartingPosition() & recognizeBoard(): ekstraksi fitur 16x16 tahan sorotan kuning.
 */
class BoardRecognizer(private val context: Context) {

    companion object {
        private const val PATCH = 16
        private const val FEAT_LEN = PATCH * PATCH * 2
        private const val TEMPLATE_FILE = "piece_templates_v3.bin"
        private val PIECE_KEYS = charArrayOf('.', 'P', 'N', 'B', 'R', 'Q', 'K', 'p', 'n', 'b', 'r', 'q', 'k')
    }

    private val templates = mutableMapOf<Char, MutableList<FloatArray>>()

    init {
        loadTemplates()
    }

    fun hasTemplates(): Boolean = templates.size >= 13

    /**
     * Pindai otomatis bitmap layar penuh untuk menemukan kotak papan catur 8x8.
     */
    fun autoDetectBoardRect(screenBmp: Bitmap): RectF? {
        val sw = screenBmp.width
        val sh = screenBmp.height
        if (sw < 280 || sh < 380) return null

        // Chess.com & Lichess mobile portrait umumnya 100% lebar layar (atau sedikit padding 94%-98%)
        val widthRatios = floatArrayOf(1.0f, 0.98f, 0.95f, 0.92f)
        var bestScore = 0f
        var bestRect: RectF? = null

        for (ratio in widthRatios) {
            val size = (sw * ratio).toInt()
            if (size >= sh - 40) continue
            val left = (sw - size) / 2
            val minY = (sh * 0.06f).toInt()
            val maxY = (sh - size - sh * 0.06f).toInt().coerceAtLeast(minY)

            var coarseBestY = -1
            var coarseBestScore = 0f
            var y = minY
            while (y <= maxY) {
                val sc = scoreCheckerboard(screenBmp, left, y, size)
                if (sc > coarseBestScore) {
                    coarseBestScore = sc
                    coarseBestY = y
                }
                y += 12
            }

            if (coarseBestY >= 0 && coarseBestScore > 0.38f) {
                val rStart = (coarseBestY - 14).coerceAtLeast(minY)
                val rEnd = (coarseBestY + 14).coerceAtMost(maxY)
                var ry = rStart
                while (ry <= rEnd) {
                    val sc = scoreCheckerboard(screenBmp, left, ry, size)
                    if (sc > bestScore) {
                        bestScore = sc
                        bestRect = RectF(left.toFloat(), ry.toFloat(), (left + size).toFloat(), (ry + size).toFloat())
                    }
                    ry += 2
                }
            }
        }

        return if (bestScore >= 0.54f) bestRect else null
    }

    /**
     * Evaluasi pola papan catur 8x8 dengan sampling tepi aman (terutama 4 baris tengah + sudut atas-kanan
     * tiap kotak agar tidak terganggu bidak maupun angka koordinat).
     */
    private fun scoreCheckerboard(bmp: Bitmap, left: Int, top: Int, size: Int): Float {
        val sq = size / 8f
        val lightR = FloatArray(32); val lightG = FloatArray(32); val lightB = FloatArray(32)
        val darkR = FloatArray(32); val darkG = FloatArray(32); val darkB = FloatArray(32)
        var lIdx = 0; var dIdx = 0

        for (r in 0..7) {
            // Titik (0.90, 0.12) selalu bebas dari kepala bidak & bebas angka koordinat (koordinat di kiri/bawah)
            val py = (top + (r + 0.12f) * sq).toInt().coerceIn(0, bmp.height - 1)
            for (c in 0..7) {
                val px = (left + (c + 0.90f) * sq).toInt().coerceIn(0, bmp.width - 1)
                val pxColor = bmp.getPixel(px, py)
                val cr = Color.red(pxColor).toFloat()
                val cg = Color.green(pxColor).toFloat()
                val cb = Color.blue(pxColor).toFloat()
                if ((r + c) % 2 == 0) {
                    lightR[lIdx] = cr; lightG[lIdx] = cg; lightB[lIdx] = cb; lIdx++
                } else {
                    darkR[dIdx] = cr; darkG[dIdx] = cg; darkB[dIdx] = cb; dIdx++
                }
            }
        }

        fun trimmedMean(arr: FloatArray): Float {
            val sorted = arr.sortedArray()
            var sum = 0f
            for (i in 6 until 26) sum += sorted[i]
            return sum / 20f
        }

        val mLR = trimmedMean(lightR); val mLG = trimmedMean(lightG); val mLB = trimmedMean(lightB)
        val mDR = trimmedMean(darkR); val mDG = trimmedMean(darkG); val mDB = trimmedMean(darkB)

        val contrast = (abs(mLR - mDR) + abs(mLG - mDG) + abs(mLB - mDB)) / 3f
        if (contrast < 18f) return 0f

        var consistent = 0
        for (i in 0 until 32) {
            val dl = (abs(lightR[i] - mLR) + abs(lightG[i] - mLG) + abs(lightB[i] - mLB)) / 3f
            if (dl < 32f) consistent++
            val dd = (abs(darkR[i] - mDR) + abs(darkG[i] - mDG) + abs(darkB[i] - mDB)) / 3f
            if (dd < 32f) consistent++
        }
        val consistencyRatio = consistent / 64f
        if (consistencyRatio < 0.58f) return 0f

        // Verifikasi juga kontras antar kolom bersebelahan di baris tengah (r = 3 & 4)
        var altPairs = 0
        for (r in 3..4) {
            val py = (top + (r + 0.50f) * sq).toInt().coerceIn(0, bmp.height - 1)
            for (c in 0..6) {
                val p1 = bmp.getPixel((left + (c + 0.50f) * sq).toInt().coerceIn(0, bmp.width - 1), py)
                val p2 = bmp.getPixel((left + (c + 1.50f) * sq).toInt().coerceIn(0, bmp.width - 1), py)
                val diff = (abs(Color.red(p1) - Color.red(p2)) + abs(Color.green(p1) - Color.green(p2)) + abs(Color.blue(p1) - Color.blue(p2))) / 3f
                if (diff >= 16f) altPairs++
            }
        }
        val altScore = (altPairs / 14f)

        var edgeBonus = 0f
        if (top >= 8) {
            val above = bmp.getPixel((left + sq * 0.5f).toInt(), top - 6)
            val dAbove = (abs(Color.red(above) - mLR) + abs(Color.green(above) - mLG) + abs(Color.blue(above) - mLB)) / 3f
            if (dAbove > 20f) edgeBonus += 0.08f
        }
        if (top + size + 8 < bmp.height) {
            val below = bmp.getPixel((left + sq * 7.5f).toInt(), top + size + 6)
            val dBelow = (abs(Color.red(below) - mLR) + abs(Color.green(below) - mLG) + abs(Color.blue(below) - mLB)) / 3f
            if (dBelow > 20f) edgeBonus += 0.08f
        }

        return (consistencyRatio * 0.60f + altScore * 0.25f + (contrast / 120f).coerceAtMost(0.15f) + edgeBonus).coerceAtMost(1f)
    }

    /**
     * Hasil deteksi posisi awal papan:
     * - isFlipped: false = Putih di bawah, true = Hitam di bawah
     * - isExactStart: true jika 32 bidak utuh di posisi awal (langkah 0)
     */
    data class StartBoardInfo(val isFlipped: Boolean, val isExactStart: Boolean)

    /**
     * Deteksi otomatis posisi awal game (langkah 0 ATAU setelah 1 langkah pertama Putih)
     * sekaligus tentukan warna Putih vs Hitam dari kecerahan isi bidak (bukan warna kotak!).
     */
    fun detectStartingPosition(boardBmp: Bitmap): StartBoardInfo? {
        if (boardBmp.width < 64 || boardBmp.height < 64) return null
        var topOcc = 0; var botOcc = 0; var midOcc = 0
        var topBrightSum = 0f; var topBrightCnt = 0
        var botBrightSum = 0f; var botBrightCnt = 0

        for (row in 0..7) {
            for (col in 0..7) {
                val st = measureSquareStats(boardBmp, col, row)
                // Rasio piksel konten/outline >= 0.065 sudah pasti ada bidak (bahkan pion putih di kotak krem!)
                val occupied = st.occupancyRatio >= 0.065f
                when {
                    row <= 1 -> {
                        if (occupied) {
                            topOcc++
                            topBrightSum += st.coreLuma
                            topBrightCnt++
                        }
                    }
                    row >= 6 -> {
                        if (occupied) {
                            botOcc++
                            botBrightSum += st.coreLuma
                            botBrightCnt++
                        }
                    }
                    else -> {
                        if (occupied) midOcc++
                    }
                }
            }
        }

        // Cocok posisi awal persis (0 langkah) ATAU sudah 1 langkah (mis. 1. e4)
        val isExactStart = (topOcc >= 14 && botOcc >= 14 && midOcc <= 1)
        val isAfterOneMove = (topOcc >= 13 && botOcc >= 13 && midOcc <= 2)
        if ((isExactStart || isAfterOneMove) && topBrightCnt >= 8 && botBrightCnt >= 8) {
            val avgTop = topBrightSum / topBrightCnt
            val avgBot = botBrightSum / botBrightCnt
            if (avgBot > avgTop + 10f) return StartBoardInfo(isFlipped = false, isExactStart = isExactStart)
            if (avgTop > avgBot + 10f) return StartBoardInfo(isFlipped = true, isExactStart = isExactStart)
        }
        return null
    }

    private data class SquareStats(val occupancyRatio: Float, val coreLuma: Float)

    /**
     * Ukur kepadatan bidak (occupancyRatio 0..1) dan kecerahan inti bidak (coreLuma 0..255).
     * Mengukur perbedaan warna terhadap tepi kotak + kekuatan tepi internal (outline gelap bidak putih!).
     */
    private fun measureSquareStats(boardBmp: Bitmap, col: Int, rowFromTop: Int): SquareStats {
        val sqW = boardBmp.width / 8f
        val sqH = boardBmp.height / 8f
        val x0 = (col * sqW).toInt()
        val y0 = (rowFromTop * sqH).toInt()
        val bw = boardBmp.width
        val bh = boardBmp.height

        var bgR = 0f; var bgG = 0f; var bgB = 0f
        val edgePoints = arrayOf(
            0.50f to 0.05f, 0.50f to 0.95f, 0.06f to 0.50f, 0.94f to 0.50f,
            0.90f to 0.10f, 0.10f to 0.90f
        )
        for ((fx, fy) in edgePoints) {
            val px = (x0 + fx * sqW).toInt().coerceIn(0, bw - 1)
            val py = (y0 + fy * sqH).toInt().coerceIn(0, bh - 1)
            val c = boardBmp.getPixel(px, py)
            bgR += Color.red(c); bgG += Color.green(c); bgB += Color.blue(c)
        }
        bgR /= edgePoints.size; bgG /= edgePoints.size; bgB /= edgePoints.size

        var fgHits = 0
        var total = 0
        var centerLumaSum = 0f
        var centerLumaCnt = 0
        var maxCenterLuma = 0f
        var minCenterLuma = 255f

        val gridN = 10
        for (iy in 0 until gridN) {
            val fy = 0.16f + (iy + 0.5f) / gridN * 0.68f
            val py = (y0 + fy * sqH).toInt().coerceIn(0, bh - 1)
            for (ix in 0 until gridN) {
                val fx = 0.16f + (ix + 0.5f) / gridN * 0.68f
                val px = (x0 + fx * sqW).toInt().coerceIn(0, bw - 1)
                val c = boardBmp.getPixel(px, py)
                val r = Color.red(c).toFloat()
                val g = Color.green(c).toFloat()
                val b = Color.blue(c).toFloat()
                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                val diff = (abs(r - bgR) + abs(g - bgG) + abs(b - bgB)) / (3f * 255f)
                total++
                // Ambang 0.055 cukup sensitif untuk menangkap pion putih di atas kotak krem + outline gelapnya!
                if (diff > 0.055f) {
                    fgHits++
                }
                // Area inti tengah (35%..65%) untuk membedakan isi bidak Putih (terang ~220-255) vs Hitam (gelap ~30-90)
                if (fx in 0.34f..0.66f && fy in 0.34f..0.68f) {
                    centerLumaSum += luma
                    centerLumaCnt++
                    maxCenterLuma = max(maxCenterLuma, luma)
                    minCenterLuma = min(minCenterLuma, luma)
                }
            }
        }
        // Gunakan kombinasi rata-rata & kecerahan puncak inti agar bidak putih (punya isi terang >215) jelas beda dari bidak hitam!
        val avgCore = if (centerLumaCnt > 0) centerLumaSum / centerLumaCnt else 128f
        val coreLuma = avgCore * 0.65f + maxCenterLuma * 0.35f
        return SquareStats(fgHits.toFloat() / total.coerceAtLeast(1), coreLuma)
    }

    /** Hash cepat untuk mendeteksi perubahan visual pada papan. */
    fun computeBoardSignature(boardBmp: Bitmap): Long {
        val w = boardBmp.width
        val h = boardBmp.height
        if (w < 32 || h < 32) return 0L
        var hash = 1125899906842597L
        val stepX = w / 16
        val stepY = h / 16
        for (iy in 1 until 16) {
            val y = iy * stepY
            for (ix in 1 until 16) {
                val x = ix * stepX
                val px = boardBmp.getPixel(x, y)
                val q = ((Color.red(px) shr 4) shl 8) or ((Color.green(px) shr 4) shl 4) or (Color.blue(px) shr 4)
                hash = hash * 31L + q
            }
        }
        return hash
    }

    private fun extractSquareFeature(boardBmp: Bitmap, col: Int, rowFromTop: Int): FloatArray {
        val sqW = boardBmp.width / 8f
        val sqH = boardBmp.height / 8f
        val x0 = (col * sqW).toInt()
        val y0 = (rowFromTop * sqH).toInt()
        val bw = boardBmp.width
        val bh = boardBmp.height

        var bgR = 0f; var bgG = 0f; var bgB = 0f; var bgN = 0
        val edgePoints = arrayOf(
            0.50f to 0.05f, 0.50f to 0.95f, 0.06f to 0.50f, 0.94f to 0.50f,
            0.90f to 0.10f, 0.10f to 0.90f
        )
        for ((fx, fy) in edgePoints) {
            val px = (x0 + fx * sqW).toInt().coerceIn(0, bw - 1)
            val py = (y0 + fy * sqH).toInt().coerceIn(0, bh - 1)
            val c = boardBmp.getPixel(px, py)
            bgR += Color.red(c)
            bgG += Color.green(c)
            bgB += Color.blue(c)
            bgN++
        }
        bgR /= bgN; bgG /= bgN; bgB /= bgN
        val bgLuma = 0.299f * bgR + 0.587f * bgG + 0.114f * bgB

        val feat = FloatArray(FEAT_LEN)
        var idx = 0
        for (pyIdx in 0 until PATCH) {
            val fy = 0.12f + (pyIdx + 0.5f) / PATCH * 0.76f
            val py = (y0 + fy * sqH).toInt().coerceIn(0, bh - 1)
            for (pxIdx in 0 until PATCH) {
                val fx = 0.12f + (pxIdx + 0.5f) / PATCH * 0.76f
                val px = (x0 + fx * sqW).toInt().coerceIn(0, bw - 1)
                val c = boardBmp.getPixel(px, py)
                val r = Color.red(c).toFloat()
                val g = Color.green(c).toFloat()
                val b = Color.blue(c).toFloat()
                val luma = 0.299f * r + 0.587f * g + 0.114f * b

                val diffColor = (abs(r - bgR) + abs(g - bgG) + abs(b - bgB)) / (3f * 255f)
                val deltaLuma = (luma - bgLuma) / 255f
                // Ambang 0.055 menangkap baik bidak putih di kotak terang maupun bidak hitam di kotak gelap
                feat[idx] = if (diffColor > 0.055f) deltaLuma else 0f
                feat[PATCH * PATCH + idx] = if (diffColor > 0.06f) diffColor.coerceAtMost(1f) else 0f
                idx++
            }
        }
        return feat
    }

    fun learnFromStartingPosition(boardBmp: Bitmap, isFlipped: Boolean): Boolean {
        if (boardBmp.width < 64 || boardBmp.height < 64) return false
        val startBoard = ChessBoard()
        startBoard.resetStart()

        templates.clear()
        for (k in PIECE_KEYS) templates[k] = mutableListOf()

        for (sq in 0..63) {
            val piece = startBoard.squares[sq]
            val file = sq % 8
            val rank = sq / 8
            val col = if (isFlipped) 7 - file else file
            val rowFromTop = if (isFlipped) rank else 7 - rank
            // Jangan rekam kotak yang ternyata sudah kosong (mis. pion yang baru saja maju 1 langkah)
            if (piece != '.') {
                val st = measureSquareStats(boardBmp, col, rowFromTop)
                if (st.occupancyRatio < 0.05f) continue
            }
            val feat = extractSquareFeature(boardBmp, col, rowFromTop)
            val list = templates[piece] ?: continue
            if (list.size < 4) list.add(feat)
        }
        saveTemplates()
        return hasTemplates()
    }

    fun recognizeBoard(boardBmp: Bitmap, isFlipped: Boolean): CharArray? {
        if (!hasTemplates() || boardBmp.width < 64 || boardBmp.height < 64) return null
        val out = CharArray(64) { '.' }

        for (sq in 0..63) {
            val file = sq % 8
            val rank = sq / 8
            val col = if (isFlipped) 7 - file else file
            val rowFromTop = if (isFlipped) rank else 7 - rank
            val feat = extractSquareFeature(boardBmp, col, rowFromTop)

            var fgEnergy = 0f
            for (i in (PATCH * PATCH) until FEAT_LEN) fgEnergy += feat[i]
            if (fgEnergy < 1.8f) {
                out[sq] = '.'
                continue
            }

            var bestChar = '.'
            var bestDist = Float.MAX_VALUE
            for ((pieceChar, protos) in templates) {
                for (proto in protos) {
                    var dist = 0f
                    for (i in 0 until FEAT_LEN) {
                        val d = feat[i] - proto[i]
                        dist += d * d
                    }
                    if (dist < bestDist) {
                        bestDist = dist
                        bestChar = pieceChar
                    }
                }
            }
            out[sq] = bestChar
        }
        return out
    }

    private fun saveTemplates() {
        try {
            val file = File(context.filesDir, TEMPLATE_FILE)
            DataOutputStream(file.outputStream().buffered()).use { dos ->
                dos.writeInt(templates.size)
                for ((ch, list) in templates) {
                    dos.writeChar(ch.code)
                    dos.writeInt(list.size)
                    for (arr in list) {
                        dos.writeInt(arr.size)
                        for (v in arr) dos.writeFloat(v)
                    }
                }
            }
        } catch (_: Exception) {}
    }

    private fun loadTemplates() {
        try {
            val file = File(context.filesDir, TEMPLATE_FILE)
            if (!file.exists()) return
            templates.clear()
            DataInputStream(file.inputStream().buffered()).use { dis ->
                val mapCount = dis.readInt()
                repeat(mapCount) {
                    val ch = dis.readChar()
                    val listCount = dis.readInt()
                    val list = mutableListOf<FloatArray>()
                    repeat(listCount) {
                        val len = dis.readInt()
                        val arr = FloatArray(len) { dis.readFloat() }
                        list.add(arr)
                    }
                    templates[ch] = list
                }
            }
        } catch (_: Exception) {
            templates.clear()
        }
    }
}
