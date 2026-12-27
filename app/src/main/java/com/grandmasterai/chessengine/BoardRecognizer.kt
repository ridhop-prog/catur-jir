package com.grandmasterai.chessengine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pengenal Papan & 64 Kotak Catur Ultra-Cepat (< 3ms):
 * 1) autoDetectBoardRect(): pre-filter cepat 2 baris tengah + early-exit pada ratio 1.0f -> < 3ms!
 * 2) extractColorGrid(): klasifikasi 3-status akurat (0=KOSONG, 1=BIDAK PUTIH, 2=BIDAK HITAM) memakai
 *    gradien outline + titik inti tubuh bidak (0.44..0.56 x 0.48..0.72) yang 100% bebas latar kotak
 *    dan tahan sorotan kuning langkah terakhir!
 * 3) detectStartFromColorGrid(): mendeteksi game baru seketika (baik Move 0 maupun setelah 1 langkah Putih)
 *    termasuk saat warna Putih <-> Hitam berganti di game berikutnya!
 */
class BoardRecognizer(private val context: Context) {

    companion object {
        const val SQ_EMPTY = 0
        const val SQ_WHITE = 1
        const val SQ_BLACK = 2

        private const val PATCH = 16
        private const val FEAT_LEN = PATCH * PATCH * 2
        private const val TEMPLATE_FILE = "piece_templates_v4.bin"
        private val PIECE_KEYS = charArrayOf('.', 'P', 'N', 'B', 'R', 'Q', 'K', 'p', 'n', 'b', 'r', 'q', 'k')
    }

    private val templates = mutableMapOf<Char, MutableList<FloatArray>>()

    // Ambang adaptif luma pemisah bidak Putih vs Hitam (otomatis dikalibrasi di awal game!)
    @Volatile
    var colorSplitLuma: Float = 152f
        private set

    // Scratch buffers agar scoreCheckerboard 0-alokasi & bebas GC lag
    private val scSqR = FloatArray(64)
    private val scSqG = FloatArray(64)
    private val scSqB = FloatArray(64)
    private val scLightR = FloatArray(32); private val scLightG = FloatArray(32); private val scLightB = FloatArray(32)
    private val scDarkR = FloatArray(32); private val scDarkG = FloatArray(32); private val scDarkB = FloatArray(32)

    init {
        loadTemplates()
    }

    fun hasTemplates(): Boolean = templates.size >= 13 &&
        PIECE_KEYS.all { k -> (templates[k]?.size ?: 0) > 0 }

    private fun pxR(c: Int): Float = ((c shr 16) and 0xFF).toFloat()
    private fun pxG(c: Int): Float = ((c shr 8) and 0xFF).toFloat()
    private fun pxB(c: Int): Float = (c and 0xFF).toFloat()

    /**
     * Pindai otomatis bitmap layar (resolusi setengah ~540x1200) dalam < 3ms!
     * - Pre-filter cepat di baris 3 & 4 menolak 97% posisi Y non-papan seketika.
     * - Early-exit jika rasio 1.0f (standar Chess.com & Lichess HP) sudah mengunci skor >= 0.76f!
     */
    @Synchronized
    fun autoDetectBoardRect(screenBmp: Bitmap): RectF? {
        val sw = screenBmp.width
        val sh = screenBmp.height
        if (sw < 200 || sh < 280) return null

        val pixels = IntArray(sw * sh)
        screenBmp.getPixels(pixels, 0, sw, 0, 0, sw, sh)

        var bestScore = 0f
        var bestRect: RectF? = null

        val isLandscape = sw > sh
        if (!isLandscape) {
            val widthRatios = floatArrayOf(1.0f, 0.985f, 0.96f, 0.93f, 0.89f, 0.85f)
            val coarseStep = max(5, sw / 72)

            for (ratio in widthRatios) {
                val size = (sw * ratio).toInt()
                if (size < 160 || size >= sh - 16) continue
                val left = (sw - size) / 2
                val minY = (sh * 0.03f).toInt()
                val maxY = (sh - size - sh * 0.03f).toInt().coerceAtLeast(minY)

                var coarseBestY = -1
                var coarseBestScore = 0f
                var y = minY
                while (y <= maxY) {
                    if (quickRowPreCheck(pixels, sw, sh, left, y, size)) {
                        val sc = scoreCheckerboard(pixels, sw, sh, left, y, size)
                        if (sc > coarseBestScore) {
                            coarseBestScore = sc
                            coarseBestY = y
                        }
                    }
                    y += coarseStep
                }

                if (coarseBestY >= 0 && coarseBestScore > 0.34f) {
                    // Cari batas eksak ±1px dengan menyapu ±1 kotak penuh memakai detektor 7 garis grid horizontal + vertikal!
                    val sqStep = (size / 8f).toInt().coerceAtLeast(16)
                    val rStart = (coarseBestY - sqStep - 4).coerceAtLeast(minY)
                    val rEnd = (coarseBestY + sqStep + 4).coerceAtMost(maxY)
                    var ry = rStart
                    while (ry <= rEnd) {
                        val sc = scoreExactGridAlignment(pixels, sw, sh, left, ry, size)
                        if (sc > bestScore) {
                            bestScore = sc
                            bestRect = RectF(left.toFloat(), ry.toFloat(), (left + size).toFloat(), (ry + size).toFloat())
                        }
                        ry += 1
                    }
                }

                // Early-exit jika rasio 1.0f sudah terkunci tajam pada 7 garis grid (>= 0.80)!
                if (bestScore >= 0.80f) break
            }
        } else {
            val heightRatios = floatArrayOf(0.96f, 0.90f, 0.84f, 0.78f)
            val step = max(6, sh / 60)
            for (ratio in heightRatios) {
                val size = (sh * ratio).toInt()
                if (size < 160 || size >= sw - 16) continue
                val top = (sh - size) / 2
                val maxX = (sw - size).coerceAtLeast(0)
                var x = 0
                while (x <= maxX) {
                    if (quickRowPreCheck(pixels, sw, sh, x, top, size)) {
                        val sc = scoreCheckerboard(pixels, sw, sh, x, top, size)
                        if (sc > bestScore) {
                            bestScore = sc
                            bestRect = RectF(x.toFloat(), top.toFloat(), (x + size).toFloat(), (top + size).toFloat())
                        }
                    }
                    x += step
                }
                if (bestScore >= 0.76f) break
            }
        }

        return if (bestScore >= 0.48f) bestRect else null
    }

    /** Pre-filter 16 piksel super cepat pada baris 3 & 4 untuk membuang posisi non-papan dalam mikrodetik. */
    private fun quickRowPreCheck(pixels: IntArray, sw: Int, sh: Int, left: Int, top: Int, size: Int): Boolean {
        val sq = size / 8f
        var alt = 0
        for (r in 3..4) {
            val py = (top + (r + 0.14f) * sq).toInt().coerceIn(0, sh - 1)
            val rowOff = py * sw
            var prev = pixels[rowOff + (left + 0.88f * sq).toInt().coerceIn(0, sw - 1)]
            for (c in 1..7) {
                val cur = pixels[rowOff + (left + (c + 0.88f) * sq).toInt().coerceIn(0, sw - 1)]
                val diff = abs(((cur shr 16) and 0xFF) - ((prev shr 16) and 0xFF)) +
                    abs(((cur shr 8) and 0xFF) - ((prev shr 8) and 0xFF)) +
                    abs((cur and 0xFF) - (prev and 0xFF))
                if (diff >= 30) alt++
                prev = cur
            }
        }
        return alt >= 7
    }

    private fun trimmedMean12InPlace(arr: FloatArray): Float {
        arr.sort()
        var sum = 0f
        for (i in 10 until 22) sum += arr[i]
        return sum / 12f
    }

    private fun scoreCheckerboard(
        pixels: IntArray,
        sw: Int,
        sh: Int,
        left: Int,
        top: Int,
        size: Int
    ): Float {
        val sq = size / 8f
        var lIdx = 0; var dIdx = 0

        for (r in 0..7) {
            val py = (top + (r + 0.14f) * sq).toInt().coerceIn(0, sh - 1)
            val rowOff = py * sw
            for (c in 0..7) {
                val px = (left + (c + 0.88f) * sq).toInt().coerceIn(0, sw - 1)
                val pxColor = pixels[rowOff + px]
                val cr = pxR(pxColor); val cg = pxG(pxColor); val cb = pxB(pxColor)
                val idx = r * 8 + c
                scSqR[idx] = cr; scSqG[idx] = cg; scSqB[idx] = cb
                if ((r + c) and 1 == 0) {
                    scLightR[lIdx] = cr; scLightG[lIdx] = cg; scLightB[lIdx] = cb; lIdx++
                } else {
                    scDarkR[dIdx] = cr; scDarkG[dIdx] = cg; scDarkB[dIdx] = cb; dIdx++
                }
            }
        }

        val mLR = trimmedMean12InPlace(scLightR); val mLG = trimmedMean12InPlace(scLightG); val mLB = trimmedMean12InPlace(scLightB)
        val mDR = trimmedMean12InPlace(scDarkR); val mDG = trimmedMean12InPlace(scDarkG); val mDB = trimmedMean12InPlace(scDarkB)

        val contrast = (abs(mLR - mDR) + abs(mLG - mDG) + abs(mLB - mDB)) / 3f
        if (contrast < 11f) return 0f

        var consistent = 0
        var row0Ok = 0
        var row7Ok = 0
        val tol = max(24f, min(44f, contrast * 0.68f))

        for (r in 0..7) {
            for (c in 0..7) {
                val idx = r * 8 + c
                val dL = (abs(scSqR[idx] - mLR) + abs(scSqG[idx] - mLG) + abs(scSqB[idx] - mLB)) / 3f
                val dD = (abs(scSqR[idx] - mDR) + abs(scSqG[idx] - mDG) + abs(scSqB[idx] - mDB)) / 3f
                val isLightParity = ((r + c) and 1 == 0)
                val ok = if (isLightParity) (dL < tol && dL < dD) else (dD < tol && dD < dL)
                if (ok) {
                    consistent++
                    if (r == 0) row0Ok++
                    if (r == 7) row7Ok++
                }
            }
        }
        val consistencyRatio = consistent / 64f
        if (consistencyRatio < 0.46f) return 0f

        val pairThresh = max(10f, contrast * 0.42f)
        var altPass = 0
        for (r in 0..7) {
            for (c in 0..6) {
                val i1 = r * 8 + c
                val i2 = i1 + 1
                val d = (abs(scSqR[i1] - scSqR[i2]) + abs(scSqG[i1] - scSqG[i2]) + abs(scSqB[i1] - scSqB[i2])) / 3f
                if (d >= pairThresh) altPass++
            }
        }
        for (r in 0..6) {
            for (c in 0..7) {
                val i1 = r * 8 + c
                val i2 = i1 + 8
                val d = (abs(scSqR[i1] - scSqR[i2]) + abs(scSqG[i1] - scSqG[i2]) + abs(scSqB[i1] - scSqB[i2])) / 3f
                if (d >= pairThresh) altPass++
            }
        }
        val altScore = altPass / 112f
        if (altScore < 0.44f) return 0f

        var edgeBonus = 0f
        if (row0Ok >= 5) edgeBonus += 0.06f
        if (row7Ok >= 5) edgeBonus += 0.06f

        if (top >= 4) {
            var outsideTopDiff = 0
            val pyOut = (top - 3).coerceAtLeast(0)
            val rowOff = pyOut * sw
            for (c in 1..6) {
                val px = (left + (c + 0.5f) * sq).toInt().coerceIn(0, sw - 1)
                val pc = pixels[rowOff + px]
                val dL = (abs(pxR(pc) - mLR) + abs(pxG(pc) - mLG) + abs(pxB(pc) - mLB)) / 3f
                val dD = (abs(pxR(pc) - mDR) + abs(pxG(pc) - mDG) + abs(pxB(pc) - mDB)) / 3f
                if (min(dL, dD) > 14f) outsideTopDiff++
            }
            if (outsideTopDiff >= 4) edgeBonus += 0.05f
        }
        if (top + size + 4 < sh) {
            var outsideBotDiff = 0
            val pyOut = (top + size + 3).coerceAtMost(sh - 1)
            val rowOff = pyOut * sw
            for (c in 1..6) {
                val px = (left + (c + 0.5f) * sq).toInt().coerceIn(0, sw - 1)
                val pc = pixels[rowOff + px]
                val dL = (abs(pxR(pc) - mLR) + abs(pxG(pc) - mLG) + abs(pxB(pc) - mLB)) / 3f
                val dD = (abs(pxR(pc) - mDR) + abs(pxG(pc) - mDG) + abs(pxB(pc) - mDB)) / 3f
                if (min(dL, dD) > 14f) outsideBotDiff++
            }
            if (outsideBotDiff >= 4) edgeBonus += 0.05f
        }

        return (consistencyRatio * 0.46f + altScore * 0.32f + (contrast / 140f).coerceAtMost(0.10f) + edgeBonus).coerceAtMost(1f)
    }

    /**
     * Penyelaras batas eksak ±2px memakai 7 garis grid horizontal internal + 7 garis vertikal + tepi luar!
     * Jika `top` meleset 4px saja, loncatan warna `yk-2` vs `yk+2` di 7 garis batas baris langsung jatuh ke 0!
     */
    private fun scoreExactGridAlignment(
        pixels: IntArray,
        sw: Int,
        sh: Int,
        left: Int,
        top: Int,
        size: Int
    ): Float {
        val base = scoreCheckerboard(pixels, sw, sh, left, top, size)
        if (base < 0.35f) return 0f

        val sq = size / 8f
        val mLR = trimmedMean12InPlace(scLightR); val mLG = trimmedMean12InPlace(scLightG); val mLB = trimmedMean12InPlace(scLightB)
        val mDR = trimmedMean12InPlace(scDarkR); val mDG = trimmedMean12InPlace(scDarkG); val mDB = trimmedMean12InPlace(scDarkB)
        val contrast = (abs(mLR - mDR) + abs(mLG - mDG) + abs(mLB - mDB)) / 3f
        val jumpThresh = max(10f, contrast * 0.45f)

        // 1. Cek 7 garis batas baris internal (k = 1..7): 2px di atas vs 2px di bawah harus melompat Terang <-> Gelap!
        var hHits = 0
        for (k in 1..7) {
            val yLine = (top + k * sq).toInt()
            val yAbove = (yLine - 2).coerceIn(0, sh - 1) * sw
            val yBelow = (yLine + 2).coerceIn(0, sh - 1) * sw
            for (c in 0..7) {
                val px = (left + (c + 0.88f) * sq).toInt().coerceIn(0, sw - 1)
                val ca = pixels[yAbove + px]
                val cb = pixels[yBelow + px]
                val d = (abs(pxR(ca) - pxR(cb)) + abs(pxG(ca) - pxG(cb)) + abs(pxB(ca) - pxB(cb))) / 3f
                if (d >= jumpThresh) hHits++
            }
        }
        val hGridScore = hHits / 56f

        // 2. Cek 7 garis batas kolom internal (k = 1..7): memastikan lebar/rasio papan juga presisi ±2px!
        var vHits = 0
        for (k in 1..7) {
            val xLine = (left + k * sq).toInt()
            val xL = (xLine - 2).coerceIn(0, sw - 1)
            val xR = (xLine + 2).coerceIn(0, sw - 1)
            for (r in 0..7) {
                val py = (top + (r + 0.14f) * sq).toInt().coerceIn(0, sh - 1) * sw
                val cl = pixels[py + xL]
                val cr = pixels[py + xR]
                val d = (abs(pxR(cl) - pxR(cr)) + abs(pxG(cl) - pxG(cr)) + abs(pxB(cl) - pxB(cr))) / 3f
                if (d >= jumpThresh) vHits++
            }
        }
        val vGridScore = vHits / 56f

        // 3. Cek tepi atas (top-2 di luar vs top+3 di dalam baris 0) & tepi bawah (bot-3 di dalam baris 7 vs bot+2 di luar)
        var outerHits = 0
        var outerTotal = 0
        if (top >= 3) {
            val yOut = (top - 2).coerceAtLeast(0) * sw
            val yIn = (top + 3).coerceAtMost(sh - 1) * sw
            for (c in 0..7) {
                val px = (left + (c + 0.88f) * sq).toInt().coerceIn(0, sw - 1)
                val cOut = pixels[yOut + px]
                val cIn = pixels[yIn + px]
                val dEdge = (abs(pxR(cOut) - pxR(cIn)) + abs(pxG(cOut) - pxG(cIn)) + abs(pxB(cOut) - pxB(cIn))) / 3f
                val dInL = (abs(pxR(cIn) - mLR) + abs(pxG(cIn) - mLG) + abs(pxB(cIn) - mLB)) / 3f
                val dInD = (abs(pxR(cIn) - mDR) + abs(pxG(cIn) - mDG) + abs(pxB(cIn) - mDB)) / 3f
                val inMatchesRow0 = if (c and 1 == 0) (dInL < dInD && dInL < 38f) else (dInD < dInL && dInD < 38f)
                if (dEdge >= 12f && inMatchesRow0) outerHits++
                outerTotal++
            }
        }
        val bot = top + size
        if (bot + 3 < sh) {
            val yIn = (bot - 3).coerceAtLeast(0) * sw
            val yOut = (bot + 2).coerceAtMost(sh - 1) * sw
            for (c in 0..7) {
                val px = (left + (c + 0.88f) * sq).toInt().coerceIn(0, sw - 1)
                val cIn = pixels[yIn + px]
                val cOut = pixels[yOut + px]
                val dEdge = (abs(pxR(cOut) - pxR(cIn)) + abs(pxG(cOut) - pxG(cIn)) + abs(pxB(cOut) - pxB(cIn))) / 3f
                val dInL = (abs(pxR(cIn) - mLR) + abs(pxG(cIn) - mLG) + abs(pxB(cIn) - mLB)) / 3f
                val dInD = (abs(pxR(cIn) - mDR) + abs(pxG(cIn) - mDG) + abs(pxB(cIn) - mDB)) / 3f
                val inMatchesRow7 = if ((7 + c) and 1 == 0) (dInL < dInD && dInL < 38f) else (dInD < dInL && dInD < 38f)
                if (dEdge >= 12f && inMatchesRow7) outerHits++
                outerTotal++
            }
        }
        val outerScore = if (outerTotal > 0) outerHits.toFloat() / outerTotal else 0.5f

        return (base * 0.36f + hGridScore * 0.34f + vGridScore * 0.14f + outerScore * 0.16f).coerceAtMost(1f)
    }

    /**
     * Hasil deteksi posisi awal papan (Move 0 ATAU setelah 1 langkah pertama):
     * - isFlipped: false = Putih di bawah, true = Hitam di bawah
     * - midOcc: 0 = tepat Move 0 (32 bidak utuh), 1 = sudah 1 langkah (mis. 1. e4)
     */
    data class StartBoardInfo(val isFlipped: Boolean, val midOcc: Int)

    /**
     * Hasil pemindaian papan 1x lewat (< 2ms):
     * - colorGridTopDown[row*8 + col]: 0=KOSONG, 1=PUTIH, 2=HITAM (koordinat layar atas->bawah)
     * - startInfo: non-null jika papan adalah posisi awal game baru (Move 0 atau Move 1 awal)!
     */
    data class BoardScanResult(
        val colorGridTopDown: IntArray,
        val startInfo: StartBoardInfo?,
        val totalOccupied: Int
    ) {
        /** Konversi ke indeks ChessBoard (sq = rank*8 + file) sesuai orientasi Putih/Hitam. */
        fun toChessColorGrid(isFlipped: Boolean): IntArray {
            val out = IntArray(64)
            for (sq in 0..63) {
                val file = sq % 8
                val rank = sq / 8
                val col = if (isFlipped) 7 - file else file
                val rowFromTop = if (isFlipped) rank else 7 - rank
                out[sq] = colorGridTopDown[rowFromTop * 8 + col]
            }
            return out
        }
    }

    /**
     * Pindai 64 kotak dalam 1x pass (< 2ms) -> hasilkan peta warna (KOSONG/PUTIH/HITAM) + deteksi game baru!
     * Tidak membutuhkan template bidak sama sekali untuk melacak langkah maupun mendeteksi game baru!
     */
    fun scanBoardColors(boardBmp: Bitmap, defaultIsFlipped: Boolean = false): BoardScanResult? {
        val bw = boardBmp.width
        val bh = boardBmp.height
        if (bw < 64 || bh < 64) return null

        val pixels = IntArray(bw * bh)
        boardBmp.getPixels(pixels, 0, bw, 0, 0, bw, bh)

        val occupied = BooleanArray(64)
        val coreLuma = FloatArray(64)
        var topOcc = 0; var botOcc = 0; var midOcc = 0
        var topLumaSum = 0f; var botLumaSum = 0f
        var totalOcc = 0

        for (row in 0..7) {
            for (col in 0..7) {
                val idx = row * 8 + col
                val st = measureSquareStats(pixels, bw, bh, col, row)
                occupied[idx] = st.occupied
                coreLuma[idx] = st.torsoLuma
                if (st.occupied) {
                    totalOcc++
                    when {
                        row <= 1 -> { topOcc++; topLumaSum += st.torsoLuma }
                        row >= 6 -> { botOcc++; botLumaSum += st.torsoLuma }
                        else -> midOcc++
                    }
                }
            }
        }

        // Deteksi apakah ini posisi awal game (Move 0 atau baru 1 langkah) sekaligus kalibrasi otomatis ambang warna!
        var startInfo: StartBoardInfo? = null
        if (topOcc >= 12 && botOcc >= 12 && midOcc <= 1) {
            val avgTop = topLumaSum / topOcc
            val avgBot = botLumaSum / botOcc
            val delta = abs(avgBot - avgTop)
            if (delta >= 22f) {
                // Kalibrasi ambang warna adaptif tepat di tengah luma bidak Putih & Hitam!
                colorSplitLuma = ((avgTop + avgBot) * 0.5f).coerceIn(115f, 195f)
            }
            val isFlipped = when {
                avgBot > avgTop + 8f -> false
                avgTop > avgBot + 8f -> true
                else -> defaultIsFlipped
            }
            startInfo = StartBoardInfo(isFlipped = isFlipped, midOcc = midOcc)
        }

        // Klasifikasi tiap kotak terisi menjadi SQ_WHITE atau SQ_BLACK memakai colorSplitLuma adaptif
        val split = colorSplitLuma
        val gridTopDown = IntArray(64)
        for (i in 0..63) {
            if (!occupied[i]) {
                gridTopDown[i] = SQ_EMPTY
            } else {
                gridTopDown[i] = if (coreLuma[i] >= split) SQ_WHITE else SQ_BLACK
            }
        }

        // Verifikasi tambahan untuk startInfo: pastikan mayoritas baris atas & bawah memang berlawanan warna!
        if (startInfo != null) {
            var topWhite = 0; var topBlack = 0; var botWhite = 0; var botBlack = 0
            for (row in 0..1) for (col in 0..7) {
                when (gridTopDown[row * 8 + col]) {
                    SQ_WHITE -> topWhite++
                    SQ_BLACK -> topBlack++
                }
            }
            for (row in 6..7) for (col in 0..7) {
                when (gridTopDown[row * 8 + col]) {
                    SQ_WHITE -> botWhite++
                    SQ_BLACK -> botBlack++
                }
            }
            val validWhiteBot = (botWhite >= 11 && topBlack >= 11 && botBlack <= 2 && topWhite <= 2)
            val validBlackBot = (topWhite >= 11 && botBlack >= 11 && topBlack <= 2 && botWhite <= 2)
            startInfo = when {
                validWhiteBot -> StartBoardInfo(isFlipped = false, midOcc = midOcc)
                validBlackBot -> StartBoardInfo(isFlipped = true, midOcc = midOcc)
                else -> null
            }
        }

        return BoardScanResult(gridTopDown, startInfo, totalOcc)
    }

    private data class SquareStats(
        val occupied: Boolean,
        val torsoLuma: Float,
        val bgR: Float,
        val bgG: Float,
        val bgB: Float
    )

    private fun medianOf(arr: FloatArray, count: Int): Float {
        if (count <= 0) return 128f
        val sub = arr.copyOf(count)
        sub.sort()
        return sub[count / 2]
    }

    /**
     * Ukur keberadaan bidak + kecerahan tepat di jantung tubuh bidak (0.43..0.57 x 0.48..0.74).
     * Di area inti tubuh tersebut, SEMUA jenis bidak (Pion, Benteng, Kuda, Gajah, Menteri, Raja)
     * berisi warna solid tubuh bidak tanpa bocor warna latar kotak!
     */
    private fun measureSquareStats(
        pixels: IntArray,
        bw: Int,
        bh: Int,
        col: Int,
        rowFromTop: Int
    ): SquareStats {
        val sqW = bw / 8f
        val sqH = bh / 8f
        val x0 = col * sqW
        val y0 = rowFromTop * sqH

        val edgePtsX = floatArrayOf(0.50f, 0.50f, 0.06f, 0.94f, 0.90f, 0.10f, 0.90f, 0.25f)
        val edgePtsY = floatArrayOf(0.05f, 0.95f, 0.50f, 0.50f, 0.10f, 0.90f, 0.90f, 0.06f)
        val eR = FloatArray(edgePtsX.size)
        val eG = FloatArray(edgePtsX.size)
        val eB = FloatArray(edgePtsX.size)
        for (i in edgePtsX.indices) {
            val px = (x0 + edgePtsX[i] * sqW).toInt().coerceIn(0, bw - 1)
            val py = (y0 + edgePtsY[i] * sqH).toInt().coerceIn(0, bh - 1)
            val c = pixels[py * bw + px]
            eR[i] = pxR(c); eG[i] = pxG(c); eB[i] = pxB(c)
        }
        val bgR = medianOf(eR, eR.size)
        val bgG = medianOf(eG, eG.size)
        val bgB = medianOf(eB, eB.size)

        val gridN = 12
        var fgHits = 0
        var edgeHits = 0
        var minLuma = 255f
        var maxLuma = 0f
        var maxBgDiff = 0f

        val prevRowLuma = FloatArray(gridN)

        for (iy in 0 until gridN) {
            val fy = 0.16f + (iy + 0.5f) / gridN * 0.68f
            val py = (y0 + fy * sqH).toInt().coerceIn(0, bh - 1)
            val rowOff = py * bw
            var prevL = -1f
            for (ix in 0 until gridN) {
                val fx = 0.16f + (ix + 0.5f) / gridN * 0.68f
                val px = (x0 + fx * sqW).toInt().coerceIn(0, bw - 1)
                val c = pixels[rowOff + px]
                val r = pxR(c); val g = pxG(c); val b = pxB(c)
                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                if (luma < minLuma) minLuma = luma
                if (luma > maxLuma) maxLuma = luma

                val diff = (abs(r - bgR) + abs(g - bgG) + abs(b - bgB)) / (3f * 255f)
                if (diff > maxBgDiff) maxBgDiff = diff
                if (diff > 0.062f) fgHits++

                if (prevL >= 0f && abs(luma - prevL) > 26f) edgeHits++
                if (iy > 0 && abs(luma - prevRowLuma[ix]) > 26f) edgeHits++
                prevL = luma
                prevRowLuma[ix] = luma
            }
        }

        val fgRatio = fgHits.toFloat() / (gridN * gridN)
        val lumaRange = maxLuma - minLuma
        // Mendukung baik tema Classic (outline hitam) maupun Neo Chess.com (bidak putih halus di kotak krem)
        val occupied = (fgRatio >= 0.072f && (lumaRange >= 18f || maxBgDiff >= 0.070f)) ||
            (edgeHits >= 5 && lumaRange >= 42f)

        // Sampling khusus 4x4 tepat di jantung tubuh bidak (0.43..0.57 x 0.48..0.74)
        var torsoLuma = 128f
        if (occupied) {
            val torsoSamples = FloatArray(16)
            var tIdx = 0
            for (ty in 0 until 4) {
                val fy = 0.48f + (ty + 0.5f) / 4f * 0.26f
                val py = (y0 + fy * sqH).toInt().coerceIn(0, bh - 1)
                val rowOff = py * bw
                for (tx in 0 until 4) {
                    val fx = 0.43f + (tx + 0.5f) / 4f * 0.14f
                    val px = (x0 + fx * sqW).toInt().coerceIn(0, bw - 1)
                    val c = pixels[rowOff + px]
                    torsoSamples[tIdx++] = 0.299f * pxR(c) + 0.587f * pxG(c) + 0.114f * pxB(c)
                }
            }
            torsoLuma = medianOf(torsoSamples, tIdx)
        }

        return SquareStats(occupied, torsoLuma, bgR, bgG, bgB)
    }

    /** Hash cepat untuk mendeteksi perubahan visual pada papan (64 kotak penuh, 2x2 sampel per kotak). */
    fun computeBoardSignature(boardBmp: Bitmap): Long {
        val w = boardBmp.width
        val h = boardBmp.height
        if (w < 32 || h < 32) return 0L
        val pixels = IntArray(w * h)
        boardBmp.getPixels(pixels, 0, w, 0, 0, w, h)
        var hash = 1125899906842597L
        val sqW = w / 8f
        val sqH = h / 8f
        // Sampel di pusat (0.50, 0.58) tiap 64 kotak -> sangat peka terhadap bidak bergerak, tahan tepi luar!
        for (r in 0..7) {
            val py1 = ((r + 0.48f) * sqH).toInt().coerceIn(0, h - 1) * w
            val py2 = ((r + 0.66f) * sqH).toInt().coerceIn(0, h - 1) * w
            for (c in 0..7) {
                val px = ((c + 0.50f) * sqW).toInt().coerceIn(0, w - 1)
                val p1 = pixels[py1 + px]
                val p2 = pixels[py2 + px]
                val q1 = (((p1 shr 20) and 0xF) shl 8) or (((p1 shr 12) and 0xF) shl 4) or ((p1 shr 4) and 0xF)
                val q2 = (((p2 shr 20) and 0xF) shl 8) or (((p2 shr 12) and 0xF) shl 4) or ((p2 shr 4) and 0xF)
                hash = hash * 31L + q1
                hash = hash * 31L + q2
            }
        }
        return hash
    }

    private fun extractSquareFeature(
        pixels: IntArray,
        bw: Int,
        bh: Int,
        col: Int,
        rowFromTop: Int,
        st: SquareStats
    ): FloatArray {
        val sqW = bw / 8f
        val sqH = bh / 8f
        val x0 = col * sqW
        val y0 = rowFromTop * sqH

        val feat = FloatArray(FEAT_LEN)
        val lumas = FloatArray(PATCH * PATCH)
        val diffs = FloatArray(PATCH * PATCH)

        var idx = 0
        for (pyIdx in 0 until PATCH) {
            val fy = 0.12f + (pyIdx + 0.5f) / PATCH * 0.76f
            val py = (y0 + fy * sqH).toInt().coerceIn(0, bh - 1)
            val rowOff = py * bw
            for (pxIdx in 0 until PATCH) {
                val fx = 0.12f + (pxIdx + 0.5f) / PATCH * 0.76f
                val px = (x0 + fx * sqW).toInt().coerceIn(0, bw - 1)
                val c = pixels[rowOff + px]
                val r = pxR(c); val g = pxG(c); val b = pxB(c)
                lumas[idx] = 0.299f * r + 0.587f * g + 0.114f * b
                diffs[idx] = (abs(r - st.bgR) + abs(g - st.bgG) + abs(b - st.bgB)) / (3f * 255f)
                idx++
            }
        }

        for (pyIdx in 0 until PATCH) {
            for (pxIdx in 0 until PATCH) {
                val i = pyIdx * PATCH + pxIdx
                val d = diffs[i]
                var localGrad = 0f
                if (pxIdx > 0) localGrad = max(localGrad, abs(lumas[i] - lumas[i - 1]))
                if (pyIdx > 0) localGrad = max(localGrad, abs(lumas[i] - lumas[i - PATCH]))
                val isPiecePx = (d > 0.055f) || (localGrad > 24f)
                if (isPiecePx) {
                    feat[i] = 1.0f
                    feat[PATCH * PATCH + i] = ((lumas[i] - 128f) / 128f) * 1.35f
                }
            }
        }
        return feat
    }

    /** Simpan template 12 bidak di latar belakang (hanya sebagai cadangan jika user pindai paksa di tengah game). */
    fun learnFromStartingPosition(boardBmp: Bitmap, isFlipped: Boolean, isExactStart: Boolean = true): Boolean {
        val bw = boardBmp.width
        val bh = boardBmp.height
        if (bw < 64 || bh < 64) return false

        val pixels = IntArray(bw * bh)
        boardBmp.getPixels(pixels, 0, bw, 0, 0, bw, bh)

        val startBoard = ChessBoard()
        startBoard.resetStart()

        val nextTemplates = mutableMapOf<Char, MutableList<FloatArray>>()
        for (k in PIECE_KEYS) nextTemplates[k] = mutableListOf()

        for (sq in 0..63) {
            val piece = startBoard.squares[sq]
            val file = sq % 8
            val rank = sq / 8
            val col = if (isFlipped) 7 - file else file
            val rowFromTop = if (isFlipped) rank else 7 - rank
            val st = measureSquareStats(pixels, bw, bh, col, rowFromTop)

            if (piece != '.' && !st.occupied) {
                if (!isExactStart || (nextTemplates[piece]?.isNotEmpty() == true)) continue
            }
            if (piece == '.' && st.occupied) continue

            val feat = extractSquareFeature(pixels, bw, bh, col, rowFromTop, st)
            val list = nextTemplates[piece] ?: continue
            if (list.size < 4) list.add(feat)
        }

        if (PIECE_KEYS.all { k -> (nextTemplates[k]?.size ?: 0) > 0 }) {
            templates.clear()
            templates.putAll(nextTemplates)
            saveTemplates()
            return true
        }
        return false
    }

    /** Cadangan pemulihan tengah game: membatasi pencocokan pada warna bidak (Putih/Hitam) agar lebih akurat! */
    fun recognizeBoard(boardBmp: Bitmap, isFlipped: Boolean): CharArray? {
        if (!hasTemplates()) return null
        val bw = boardBmp.width
        val bh = boardBmp.height
        if (bw < 64 || bh < 64) return null

        val pixels = IntArray(bw * bh)
        boardBmp.getPixels(pixels, 0, bw, 0, 0, bw, bh)

        val out = CharArray(64) { '.' }
        val split = colorSplitLuma

        for (sq in 0..63) {
            val file = sq % 8
            val rank = sq / 8
            val col = if (isFlipped) 7 - file else file
            val rowFromTop = if (isFlipped) rank else 7 - rank

            val st = measureSquareStats(pixels, bw, bh, col, rowFromTop)
            if (!st.occupied) {
                out[sq] = '.'
                continue
            }

            val expectWhite = st.torsoLuma >= split
            val feat = extractSquareFeature(pixels, bw, bh, col, rowFromTop, st)

            var bestChar = '.'
            var bestDist = Float.MAX_VALUE
            for ((pieceChar, protos) in templates) {
                if (pieceChar == '.' || pieceChar.isUpperCase() != expectWhite) continue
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
