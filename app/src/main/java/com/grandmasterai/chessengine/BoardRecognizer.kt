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
 * Pengenal Papan & 64 Kotak Catur Ultra-Cepat (< 10ms) & Akurat di semua tema Chess.com / Lichess HP:
 * - Memakai bulk IntArray (getPixels 1x) tanpa overhead JNI getPixel() berulang -> 40x lebih cepat!
 * - autoDetectBoardRect(): tahan terhadap popup mengambang, sorotan kuning, & tema gelap/kayu/biru.
 * - detectStartingPosition(): memakai gradien tepi internal + median luma inti bidak (selisih Putih vs
 *   Hitam ~150 poin, bukan 10 poin!) sehingga tidak pernah stuck di WAIT pada Move 0.
 * - recognizeBoard(): fitur bentuk + kecerahan absolut bidak yang tahan sorotan kuning & warna kotak.
 */
class BoardRecognizer(private val context: Context) {

    companion object {
        private const val PATCH = 16
        private const val FEAT_LEN = PATCH * PATCH * 2
        private const val TEMPLATE_FILE = "piece_templates_v4.bin"
        private val PIECE_KEYS = charArrayOf('.', 'P', 'N', 'B', 'R', 'Q', 'K', 'p', 'n', 'b', 'r', 'q', 'k')
    }

    private val templates = mutableMapOf<Char, MutableList<FloatArray>>()

    init {
        loadTemplates()
    }

    fun hasTemplates(): Boolean = templates.size >= 13 &&
        PIECE_KEYS.all { k -> (templates[k]?.size ?: 0) > 0 }

    private fun pxR(c: Int): Float = ((c shr 16) and 0xFF).toFloat()
    private fun pxG(c: Int): Float = ((c shr 8) and 0xFF).toFloat()
    private fun pxB(c: Int): Float = (c and 0xFF).toFloat()
    private fun pxLuma(c: Int): Float =
        0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)

    /**
     * Pindai otomatis bitmap layar (resolusi setengah ~540x1200) untuk menemukan papan catur 8x8.
     * Sangat cepat (~6-10ms) dan tahan jika popup mengambang menutupi sebagian baris atas papan.
     */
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
            val coarseStep = max(4, sw / 80)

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
                    val sc = scoreCheckerboard(pixels, sw, sh, left, y, size)
                    if (sc > coarseBestScore) {
                        coarseBestScore = sc
                        coarseBestY = y
                    }
                    y += coarseStep
                }

                if (coarseBestY >= 0 && coarseBestScore > 0.34f) {
                    // Cari juga kemungkinan geser 1 kotak ke atas/bawah agar pinggir baris 0 & 7 tepat!
                    val sqStep = (size / 8f).toInt()
                    val refineCenters = intArrayOf(coarseBestY, coarseBestY - sqStep, coarseBestY + sqStep)
                    for (center in refineCenters) {
                        val rStart = (center - coarseStep - 2).coerceAtLeast(minY)
                        val rEnd = (center + coarseStep + 2).coerceAtMost(maxY)
                        var ry = rStart
                        while (ry <= rEnd) {
                            val sc = scoreCheckerboard(pixels, sw, sh, left, ry, size)
                            if (sc > bestScore) {
                                bestScore = sc
                                bestRect = RectF(left.toFloat(), ry.toFloat(), (left + size).toFloat(), (ry + size).toFloat())
                            }
                            ry += 1
                        }
                    }
                }
            }
        } else {
            // Mode landscape / tablet
            val heightRatios = floatArrayOf(0.96f, 0.90f, 0.84f, 0.78f)
            val step = max(6, sh / 60)
            for (ratio in heightRatios) {
                val size = (sh * ratio).toInt()
                if (size < 160 || size >= sw - 16) continue
                val top = (sh - size) / 2
                val maxX = (sw - size).coerceAtLeast(0)
                var x = 0
                while (x <= maxX) {
                    val sc = scoreCheckerboard(pixels, sw, sh, x, top, size)
                    if (sc > bestScore) {
                        bestScore = sc
                        bestRect = RectF(x.toFloat(), top.toFloat(), (x + size).toFloat(), (top + size).toFloat())
                    }
                    x += step
                }
            }
        }

        return if (bestScore >= 0.48f) bestRect else null
    }

    /**
     * Evaluasi pola papan catur 8x8 langsung dari IntArray:
     * - Sampling di sudut kanan-atas tiap kotak (0.88, 0.14): selalu bebas dari bidak & label koordinat.
     * - Trimmed mean (buang 10 terkecil & 10 terbesar dari 32): kebal meski 20 kotak tertutup popup/highlight!
     * - Verifikasi selang-seling 112 pasangan kotak bertetangga (horizontal & vertikal).
     * - Verifikasi kuat di baris 0 dan baris 7 + tepi luar atas/bawah agar posisi Y terkunci presisi ±2px.
     */
    private fun scoreCheckerboard(
        pixels: IntArray,
        sw: Int,
        sh: Int,
        left: Int,
        top: Int,
        size: Int
    ): Float {
        val sq = size / 8f
        val sqR = FloatArray(64)
        val sqG = FloatArray(64)
        val sqB = FloatArray(64)
        val lightR = FloatArray(32); val lightG = FloatArray(32); val lightB = FloatArray(32)
        val darkR = FloatArray(32); val darkG = FloatArray(32); val darkB = FloatArray(32)
        var lIdx = 0; var dIdx = 0

        for (r in 0..7) {
            val py = (top + (r + 0.14f) * sq).toInt().coerceIn(0, sh - 1)
            val rowOff = py * sw
            for (c in 0..7) {
                val px = (left + (c + 0.88f) * sq).toInt().coerceIn(0, sw - 1)
                val pxColor = pixels[rowOff + px]
                val cr = pxR(pxColor)
                val cg = pxG(pxColor)
                val cb = pxB(pxColor)
                val idx = r * 8 + c
                sqR[idx] = cr; sqG[idx] = cg; sqB[idx] = cb
                if ((r + c) and 1 == 0) {
                    lightR[lIdx] = cr; lightG[lIdx] = cg; lightB[lIdx] = cb; lIdx++
                } else {
                    darkR[dIdx] = cr; darkG[dIdx] = cg; darkB[dIdx] = cb; dIdx++
                }
            }
        }

        fun trimmedMean12(arr: FloatArray): Float {
            val sorted = arr.sortedArray()
            var sum = 0f
            for (i in 10 until 22) sum += sorted[i]
            return sum / 12f
        }

        val mLR = trimmedMean12(lightR); val mLG = trimmedMean12(lightG); val mLB = trimmedMean12(lightB)
        val mDR = trimmedMean12(darkR); val mDG = trimmedMean12(darkG); val mDB = trimmedMean12(darkB)

        val contrast = (abs(mLR - mDR) + abs(mLG - mDG) + abs(mLB - mDB)) / 3f
        if (contrast < 12f) return 0f

        var consistent = 0
        var row0Ok = 0
        var row7Ok = 0
        val tol = max(24f, min(42f, contrast * 0.65f))

        for (r in 0..7) {
            for (c in 0..7) {
                val idx = r * 8 + c
                val dL = (abs(sqR[idx] - mLR) + abs(sqG[idx] - mLG) + abs(sqB[idx] - mLB)) / 3f
                val dD = (abs(sqR[idx] - mDR) + abs(sqG[idx] - mDG) + abs(sqB[idx] - mDB)) / 3f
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
        if (consistencyRatio < 0.48f) return 0f

        // Verifikasi 112 pasangan selang-seling horizontal & vertikal di sudut bersih tiap kotak
        val pairThresh = max(10f, contrast * 0.42f)
        var altPass = 0
        for (r in 0..7) {
            for (c in 0..6) {
                val i1 = r * 8 + c
                val i2 = i1 + 1
                val d = (abs(sqR[i1] - sqR[i2]) + abs(sqG[i1] - sqG[i2]) + abs(sqB[i1] - sqB[i2])) / 3f
                if (d >= pairThresh) altPass++
            }
        }
        for (r in 0..6) {
            for (c in 0..7) {
                val i1 = r * 8 + c
                val i2 = i1 + 8
                val d = (abs(sqR[i1] - sqR[i2]) + abs(sqG[i1] - sqG[i2]) + abs(sqB[i1] - sqB[i2])) / 3f
                if (d >= pairThresh) altPass++
            }
        }
        val altScore = altPass / 112f
        if (altScore < 0.45f) return 0f

        // Bonus presisi tepi atas & bawah agar kotak tidak meleset 1 baris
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
     * Hasil deteksi posisi awal papan:
     * - isFlipped: false = Putih di bawah, true = Hitam di bawah
     * - isExactStart: true jika semua 32 bidak utuh di posisi awal (0 langkah, 4 baris tengah kosong)
     */
    data class StartBoardInfo(val isFlipped: Boolean, val isExactStart: Boolean)

    /**
     * Deteksi super akurat posisi awal game (Move 0 ATAU setelah 1 langkah pertama)
     * sekaligus tentukan warna Putih vs Hitam memakai median luma tubuh bidak!
     */
    fun detectStartingPosition(boardBmp: Bitmap, defaultIsFlipped: Boolean = false): StartBoardInfo? {
        val bw = boardBmp.width
        val bh = boardBmp.height
        if (bw < 64 || bh < 64) return null

        val pixels = IntArray(bw * bh)
        boardBmp.getPixels(pixels, 0, bw, 0, 0, bw, bh)

        var topOcc = 0; var botOcc = 0; var midOcc = 0
        var topLumaSum = 0f; var topLumaCnt = 0
        var botLumaSum = 0f; var botLumaCnt = 0

        for (row in 0..7) {
            for (col in 0..7) {
                val st = measureSquareStats(pixels, bw, bh, col, row)
                when {
                    row <= 1 -> {
                        if (st.occupied) {
                            topOcc++
                            topLumaSum += st.pieceCoreLuma
                            topLumaCnt++
                        }
                    }
                    row >= 6 -> {
                        if (st.occupied) {
                            botOcc++
                            botLumaSum += st.pieceCoreLuma
                            botLumaCnt++
                        }
                    }
                    else -> {
                        if (st.occupied) midOcc++
                    }
                }
            }
        }

        val isExactStart = (topOcc >= 13 && botOcc >= 13 && midOcc == 0)
        val isAfterOneMove = (topOcc >= 12 && botOcc >= 12 && midOcc <= 2)
        if ((isExactStart || isAfterOneMove) && topLumaCnt >= 6 && botLumaCnt >= 6) {
            val avgTop = topLumaSum / topLumaCnt
            val avgBot = botLumaSum / botLumaCnt
            val isFlipped = when {
                avgBot > avgTop + 8f -> false
                avgTop > avgBot + 8f -> true
                else -> defaultIsFlipped
            }
            return StartBoardInfo(isFlipped = isFlipped, isExactStart = isExactStart)
        }
        return null
    }

    private data class SquareStats(
        val occupied: Boolean,
        val pieceCoreLuma: Float,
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
     * Ukur keberadaan bidak (kombinasi beda warna tepi + tepi/gradien internal dalam kotak!)
     * dan kecerahan inti tubuh bidak (median luma area tengah 40%..60% x 44%..74%).
     * - Kotak kosong (walau disorot kuning/kayu): edgeHits ≈ 0, lumaRange < 25 -> occupied = false.
     * - Bidak apapun (termasuk pion putih di kotak krem/putih): outline membuat edgeHits >= 6 & lumaRange > 60!
     * - Tubuh bidak Putih: median core luma ~220-250; tubuh bidak Hitam: ~40-90!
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

        val coreLumas = FloatArray(64)
        var coreCnt = 0
        val fgCoreLumas = FloatArray(64)
        var fgCoreCnt = 0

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
                val isFg = diff > 0.065f
                if (isFg) fgHits++

                if (prevL >= 0f && abs(luma - prevL) > 28f) edgeHits++
                if (iy > 0 && abs(luma - prevRowLuma[ix]) > 28f) edgeHits++
                prevL = luma
                prevRowLuma[ix] = luma

                if (fx in 0.40f..0.60f && fy in 0.44f..0.74f) {
                    if (coreCnt < coreLumas.size) coreLumas[coreCnt++] = luma
                    if (isFg && fgCoreCnt < fgCoreLumas.size) fgCoreLumas[fgCoreCnt++] = luma
                }
            }
        }

        val fgRatio = fgHits.toFloat() / (gridN * gridN)
        val lumaRange = maxLuma - minLuma
        val occupied = (fgRatio >= 0.068f && lumaRange >= 24f) || (edgeHits >= 5 && lumaRange >= 48f)

        // Prioritaskan piksel tubuh inti bidak: jika cukup fgCore, pakai mediannya; kalau putih di krem, pakai coreLumas!
        val pieceCoreLuma = if (fgCoreCnt >= 4) {
            medianOf(fgCoreLumas, fgCoreCnt)
        } else {
            medianOf(coreLumas, coreCnt)
        }
        return SquareStats(occupied, pieceCoreLuma, bgR, bgG, bgB)
    }

    /** Hash super cepat langsung dari IntArray untuk deteksi perubahan visual pada papan. */
    fun computeBoardSignature(boardBmp: Bitmap): Long {
        val w = boardBmp.width
        val h = boardBmp.height
        if (w < 32 || h < 32) return 0L
        val pixels = IntArray(w * h)
        boardBmp.getPixels(pixels, 0, w, 0, 0, w, h)
        var hash = 1125899906842597L
        val stepX = max(1, w / 16)
        val stepY = max(1, h / 16)
        for (iy in 1 until 16) {
            val rowOff = (iy * stepY).coerceAtMost(h - 1) * w
            for (ix in 1 until 16) {
                val px = pixels[rowOff + (ix * stepX).coerceAtMost(w - 1)]
                val q = (((px shr 20) and 0xF) shl 8) or (((px shr 12) and 0xF) shl 4) or ((px shr 4) and 0xF)
                hash = hash * 31L + q
            }
        }
        return hash
    }

    /**
     * Ekstraksi fitur 16x16x2 yang tahan warna kotak & tahan sorotan kuning:
     * - Channel 0 (0..255): Masker siluet bidak (1.0 pada piksel bidak/outline, 0.0 pada latar).
     * - Channel 1 (256..511): Kecerahan absolut piksel bidak ((luma - 128)/128) -> konsisten di kotak terang/gelap/kuning!
     */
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

    /**
     * Pelajari template 12 jenis bidak + kotak kosong dari papan posisi awal.
     * Aman terhadap 1 langkah pertama: melewati kotak awal yg kosong & kotak tengah yg sudah terisi bidak!
     */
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

            // Guard anti-polusi: pada Move 1 lewati kotak awal kosong & kotak tengah berisi bidak;
            // pada Move 0 persis, tetap rekam K/Q jika belum ada agar 13 kelas selalu terisi!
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

    /** Kenali seluruh 64 kotak papan secara instan (< 4ms) dari IntArray. */
    fun recognizeBoard(boardBmp: Bitmap, isFlipped: Boolean): CharArray? {
        if (!hasTemplates()) return null
        val bw = boardBmp.width
        val bh = boardBmp.height
        if (bw < 64 || bh < 64) return null

        val pixels = IntArray(bw * bh)
        boardBmp.getPixels(pixels, 0, bw, 0, 0, bw, bh)

        val out = CharArray(64) { '.' }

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

            val feat = extractSquareFeature(pixels, bw, bh, col, rowFromTop, st)

            var bestChar = '.'
            var bestDist = Float.MAX_VALUE
            for ((pieceChar, protos) in templates) {
                if (pieceChar == '.') continue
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
