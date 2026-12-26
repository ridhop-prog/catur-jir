package com.grandmasterai.chessengine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.math.abs

/**
 * Pengenal Papan & 64 Kotak Catur Otomatis (Auto-Scanner Live Screen):
 * 1) autoDetectBoardRect(): memindai seluruh layar secara otomatis untuk menemukan posisi
 *    papan 8x8 (tanpa perlu kalibrasi manual!).
 * 2) detectStartingOrientation(): otomatis mengenali saat game baru mulai (32 bidak awal)
 *    sekaligus mendeteksi apakah kamu bermain Putih (bawah) atau Hitam (terbalik).
 * 3) learnFromStartingPosition(): otomatis merekam template 12 jenis bidak langsung dari layar
 *    HP-mu begitu game dimulai.
 */
class BoardRecognizer(private val context: Context) {

    companion object {
        private const val PATCH = 16
        private const val FEAT_LEN = PATCH * PATCH * 2
        private const val TEMPLATE_FILE = "piece_templates_v2.bin"
        private val PIECE_KEYS = charArrayOf('.', 'P', 'N', 'B', 'R', 'Q', 'K', 'p', 'n', 'b', 'r', 'q', 'k')
    }

    private val templates = mutableMapOf<Char, MutableList<FloatArray>>()

    init {
        loadTemplates()
    }

    fun hasTemplates(): Boolean = templates.size >= 13

    /**
     * Pindai otomatis bitmap layar penuh untuk menemukan kotak papan catur 8x8.
     * Return RectF papan jika ditemukan dengan keyakinan tinggi, atau null jika bukan layar papan catur.
     */
    fun autoDetectBoardRect(screenBmp: Bitmap): RectF? {
        val sw = screenBmp.width
        val sh = screenBmp.height
        if (sw < 300 || sh < 400) return null

        // Kandidat lebar papan (Chess.com & Lichess portrait biasanya 100% lebar layar, atau 94%-98% di beberapa HP)
        val widthRatios = floatArrayOf(1.0f, 0.96f, 0.92f)
        var bestScore = 0f
        var bestRect: RectF? = null

        for (ratio in widthRatios) {
            val size = (sw * ratio).toInt()
            if (size >= sh) continue
            val left = (sw - size) / 2
            val minY = (sh * 0.08f).toInt()
            val maxY = (sh - size - sh * 0.08f).toInt().coerceAtLeast(minY)

            var coarseBestY = -1
            var coarseBestScore = 0f
            var y = minY
            while (y <= maxY) {
                val sc = scoreCheckerboard(screenBmp, left, y, size)
                if (sc > coarseBestScore) {
                    coarseBestScore = sc
                    coarseBestY = y
                }
                y += 10
            }

            if (coarseBestY >= 0 && coarseBestScore > 0.45f) {
                // Haluskan posisi Y dengan langkah 2 piksel agar grid 8x8 presisi 100%
                val rStart = (coarseBestY - 12).coerceAtLeast(minY)
                val rEnd = (coarseBestY + 12).coerceAtMost(maxY)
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

        return if (bestScore >= 0.62f) bestRect else null
    }

    /**
     * Hitung skor pola papan catur 8x8 (0.0 .. 1.0) berdasarkan konsistensi warna tepi kotak terang/gelap
     * serta kontras berselang-seling antar kotak yang bersebelahan.
     */
    private fun scoreCheckerboard(bmp: Bitmap, left: Int, top: Int, size: Int): Float {
        val sq = size / 8f
        val lightR = FloatArray(32); val lightG = FloatArray(32); val lightB = FloatArray(32)
        val darkR = FloatArray(32); val darkG = FloatArray(32); val darkB = FloatArray(32)
        var lIdx = 0; var dIdx = 0

        // Ambil warna sudut tepi tiap kotak (hindari tengah kotak tempat bidak berdiri)
        for (r in 0..7) {
            val py = (top + (r + 0.14f) * sq).toInt().coerceIn(0, bmp.height - 1)
            for (c in 0..7) {
                val px = (left + (c + 0.84f) * sq).toInt().coerceIn(0, bmp.width - 1)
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

        // Median-like trimmed mean: buang 4 kotak ekstrem (mis. 2 kotak highlight langkah terakhir!)
        fun meanColor(arr: FloatArray): Float {
            val sorted = arr.sortedArray()
            var sum = 0f
            for (i in 4 until 28) sum += sorted[i]
            return sum / 24f
        }

        val mLR = meanColor(lightR); val mLG = meanColor(lightG); val mLB = meanColor(lightB)
        val mDR = meanColor(darkR); val mDG = meanColor(darkG); val mDB = meanColor(darkB)

        val contrast = (abs(mLR - mDR) + abs(mLG - mDG) + abs(mLB - mDB)) / 3f
        if (contrast < 24f) return 0f

        // Hitung berapa banyak kotak yang warnanya cocok persis dengan warna terang/gelap papan
        var consistent = 0
        for (i in 0 until 32) {
            val dl = (abs(lightR[i] - mLR) + abs(lightG[i] - mLG) + abs(lightB[i] - mLB)) / 3f
            if (dl < 22f) consistent++
            val dd = (abs(darkR[i] - mDR) + abs(darkG[i] - mDG) + abs(darkB[i] - mDB)) / 3f
            if (dd < 22f) consistent++
        }
        val consistencyRatio = consistent / 64f
        if (consistencyRatio < 0.72f) return 0f

        // Bonus jika batas atas/bawah papan benar-benar berubah warna dari kotak baris 0 & baris 7
        var edgeBonus = 0f
        if (top >= 8) {
            val above = bmp.getPixel((left + sq * 0.5f).toInt(), top - 6)
            val dAbove = (abs(Color.red(above) - mLR) + abs(Color.green(above) - mLG) + abs(Color.blue(above) - mLB)) / 3f
            if (dAbove > 25f) edgeBonus += 0.08f
        }
        if (top + size + 8 < bmp.height) {
            val below = bmp.getPixel((left + sq * 7.5f).toInt(), top + size + 6)
            val dBelow = (abs(Color.red(below) - mLR) + abs(Color.green(below) - mLG) + abs(Color.blue(below) - mLB)) / 3f
            if (dBelow > 25f) edgeBonus += 0.08f
        }

        return (consistencyRatio * 0.85f + (contrast / 120f).coerceAtMost(0.15f) + edgeBonus).coerceAtMost(1f)
    }

    /**
     * Deteksi otomatis apakah papan berada di posisi awal 32 bidak (game baru dimulai!),
     * sekaligus tentukan orientasinya:
     * - return false -> Putih di bawah (kita main Putih)
     * - return true  -> Hitam di bawah / papan terbalik (kita main Hitam)
     * - return null  -> bukan posisi awal 32 bidak
     */
    fun detectStartingPositionFlipped(boardBmp: Bitmap): Boolean? {
        if (boardBmp.width < 64 || boardBmp.height < 64) return null
        var topOcc = 0; var botOcc = 0; var midEmpty = 0
        var topLumaSum = 0f; var topLumaCnt = 0
        var botLumaSum = 0f; var botLumaCnt = 0

        for (row in 0..7) {
            for (col in 0..7) {
                val stats = measureSquareOccupancy(boardBmp, col, row)
                val occupied = stats.first >= 3.8f
                when {
                    row <= 1 -> {
                        if (occupied) {
                            topOcc++
                            topLumaSum += stats.second
                            topLumaCnt++
                        }
                    }
                    row >= 6 -> {
                        if (occupied) {
                            botOcc++
                            botLumaSum += stats.second
                            botLumaCnt++
                        }
                    }
                    else -> {
                        if (!occupied) midEmpty++
                    }
                }
            }
        }

        // Posisi awal persis: baris atas >= 14 bidak, baris bawah >= 14 bidak, 4 baris tengah >= 30 kotak kosong
        if (topOcc >= 14 && botOcc >= 14 && midEmpty >= 30 && topLumaCnt > 0 && botLumaCnt > 0) {
            val avgTop = topLumaSum / topLumaCnt
            val avgBot = botLumaSum / botLumaCnt
            // Bidak Putih lebih terang (luma lebih tinggi) daripada bidak Hitam!
            if (avgBot > avgTop + 12f) return false // Putih di bawah -> normal
            if (avgTop > avgBot + 12f) return true  // Putih di atas  -> flipped (Hitam di bawah)
        }
        return null
    }

    /** Return Pair(fgEnergy, meanFgLuma) untuk satu kotak. */
    private fun measureSquareOccupancy(boardBmp: Bitmap, col: Int, rowFromTop: Int): Pair<Float, Float> {
        val sqW = boardBmp.width / 8f
        val sqH = boardBmp.height / 8f
        val x0 = (col * sqW).toInt()
        val y0 = (rowFromTop * sqH).toInt()
        val bw = boardBmp.width
        val bh = boardBmp.height

        var bgR = 0f; var bgG = 0f; var bgB = 0f
        val edgePoints = arrayOf(
            0.50f to 0.06f, 0.50f to 0.94f, 0.06f to 0.50f, 0.94f to 0.50f
        )
        for ((fx, fy) in edgePoints) {
            val px = (x0 + fx * sqW).toInt().coerceIn(0, bw - 1)
            val py = (y0 + fy * sqH).toInt().coerceIn(0, bh - 1)
            val c = boardBmp.getPixel(px, py)
            bgR += Color.red(c); bgG += Color.green(c); bgB += Color.blue(c)
        }
        bgR /= 4f; bgG /= 4f; bgB /= 4f

        var fgEnergy = 0f
        var fgLumaSum = 0f
        var fgCount = 0
        for (iy in 0 until 8) {
            val py = (y0 + (0.18f + iy * 0.09f) * sqH).toInt().coerceIn(0, bh - 1)
            for (ix in 0 until 8) {
                val px = (x0 + (0.18f + ix * 0.09f) * sqW).toInt().coerceIn(0, bw - 1)
                val c = boardBmp.getPixel(px, py)
                val r = Color.red(c).toFloat()
                val g = Color.green(c).toFloat()
                val b = Color.blue(c).toFloat()
                val diff = (abs(r - bgR) + abs(g - bgG) + abs(b - bgB)) / (3f * 255f)
                if (diff > 0.13f) {
                    fgEnergy += diff
                    fgLumaSum += (0.299f * r + 0.587f * g + 0.114f * b)
                    fgCount++
                }
            }
        }
        val meanLuma = if (fgCount > 0) fgLumaSum / fgCount else 128f
        return fgEnergy to meanLuma
    }

    /** Hash cepat untuk mendeteksi perubahan visual pada papan (hemat CPU/baterai). */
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
            0.50f to 0.06f, 0.50f to 0.94f, 0.06f to 0.50f, 0.94f to 0.50f,
            0.88f to 0.10f, 0.12f to 0.88f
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
                feat[idx] = if (diffColor > 0.10f) deltaLuma else 0f
                feat[PATCH * PATCH + idx] = if (diffColor > 0.12f) diffColor.coerceAtMost(1f) else 0f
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
            val feat = extractSquareFeature(boardBmp, col, rowFromTop)

            val list = templates[piece] ?: continue
            if (list.size < 4) {
                list.add(feat)
            }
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
            if (fgEnergy < 3.5f) {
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
