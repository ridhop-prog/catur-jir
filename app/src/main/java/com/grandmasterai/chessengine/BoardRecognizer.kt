package com.grandmasterai.chessengine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.math.abs

/**
 * Pengenal Papan & 64 Kotak Catur dari Live Screen (Computer Vision ringan, < 15ms/frame).
 *
 * Cara kerja (1-Tap Auto-Learn):
 * - Saat posisi awal 32 bidak di aplikasi Chess.com HP, pengguna menekan tombol '📸' sekali.
 * - Aplikasi otomatis mengekstrak fitur bentuk & warna (background-subtracted 16x16) dari
 *   ke-12 jenis bidak + kotak kosong, sehingga bekerja di SEMUA ukuran layar HP, DPI, dan
 *   tema papan/bidak Chess.com maupun Lichess (termasuk kotak yang sedang di-highlight kuning!).
 */
class BoardRecognizer(private val context: Context) {

    companion object {
        private const val PATCH = 16
        private const val FEAT_LEN = PATCH * PATCH * 2 // [0..255]: signed delta luma, [256..511]: chroma/fill mask
        private const val TEMPLATE_FILE = "piece_templates_v1.bin"
        private val PIECE_KEYS = charArrayOf('.', 'P', 'N', 'B', 'R', 'Q', 'K', 'p', 'n', 'b', 'r', 'q', 'k')
    }

    // Map pieceChar -> daftar prototype feature vector (bisa lebih dari 1 contoh per bidak)
    private val templates = mutableMapOf<Char, MutableList<FloatArray>>()

    init {
        loadTemplates()
    }

    fun hasTemplates(): Boolean = templates.size >= 13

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
                // Kuantisasi kasar agar kebal noise kompresi/animasi mikro
                val q = ((Color.red(px) shr 4) shl 8) or ((Color.green(px) shr 4) shl 4) or (Color.blue(px) shr 4)
                hash = hash * 31L + q
            }
        }
        return hash
    }

    /**
     * Ekstrak fitur kotak (16x16) dengan pengurangan warna latar tepi kotak.
     * Ini membuat bidak yang direkam di kotak terang tetap dikenali persis di kotak gelap
     * maupun kotak yang sedang disorot kuning (last-move highlight)!
     */
    private fun extractSquareFeature(boardBmp: Bitmap, col: Int, rowFromTop: Int): FloatArray {
        val sqW = boardBmp.width / 8f
        val sqH = boardBmp.height / 8f
        val x0 = (col * sqW).toInt()
        val y0 = (rowFromTop * sqH).toInt()
        val bw = boardBmp.width
        val bh = boardBmp.height

        // 1. Estimasi warna background kotak dari 4 tepi sudut (hindari pojok angka koordinat kiri-atas/kanan-bawah)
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

        // 2. Sample area dalam kotak (margin 12%..88% agar bebas angka/huruf koordinat & border)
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

                // Channel 0: perbedaan kecerahan vs latar (+ = bidak putih, - = bidak hitam, ~0 = kosong)
                val diffColor = (abs(r - bgR) + abs(g - bgG) + abs(b - bgB)) / (3f * 255f)
                val deltaLuma = (luma - bgLuma) / 255f
                feat[idx] = if (diffColor > 0.10f) deltaLuma else 0f
                // Channel 1: siluet kepadatan foreground (0 = kosong, >0 = ada bagian bidak)
                feat[PATCH * PATCH + idx] = if (diffColor > 0.12f) diffColor.coerceAtMost(1f) else 0f
                idx++
            }
        }
        return feat
    }

    /**
     * Rekam template 12 bidak + kotak kosong langsung dari layar pada posisi awal 32 bidak.
     */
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

            // Batasi maksimal 4 sampel per jenis bidak agar pencocokan tetap super cepat
            val list = templates[piece] ?: continue
            if (list.size < 4) {
                list.add(feat)
            }
        }
        saveTemplates()
        return hasTemplates()
    }

    /**
     * Kenali seluruh 64 kotak pada bitmap papan menjadi CharArray(64) (indeks 0=a1 .. 63=h8).
     */
    fun recognizeBoard(boardBmp: Bitmap, isFlipped: Boolean): CharArray? {
        if (!hasTemplates() || boardBmp.width < 64 || boardBmp.height < 64) return null
        val out = CharArray(64) { '.' }

        for (sq in 0..63) {
            val file = sq % 8
            val rank = sq / 8
            val col = if (isFlipped) 7 - file else file
            val rowFromTop = if (isFlipped) rank else 7 - rank
            val feat = extractSquareFeature(boardBmp, col, rowFromTop)

            // Cek cepat: apakah kotak benar-benar kosong (energi siluet sangat kecil)?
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
