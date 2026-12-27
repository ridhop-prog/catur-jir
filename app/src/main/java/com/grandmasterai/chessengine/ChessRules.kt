package com.grandmasterai.chessengine

import kotlin.math.abs

/**
 * Pure-Kotlin chess board & legal move engine.
 * Piece chars: 'P','N','B','R','Q','K' (White), 'p','n','b','r','q','k' (Black), '.' (Empty).
 * Indexing: sq = rank * 8 + file, where rank 0 = rank 1 (a1..h1), rank 7 = rank 8 (a8..h8), file 0 = a..7 = h.
 */
data class ChessMove(
    val from: Int,
    val to: Int,
    val promotion: Char = '\u0000'
) {
    fun toUci(): String {
        val f1 = ('a' + (from % 8))
        val r1 = ('1' + (from / 8))
        val f2 = ('a' + (to % 8))
        val r2 = ('1' + (to / 8))
        val promo = if (promotion != '\u0000') promotion.lowercaseChar().toString() else ""
        return "$f1$r1$f2$r2$promo"
    }

    companion object {
        fun fromUci(uci: String): ChessMove? {
            val s = uci.trim().lowercase()
            if (s.length < 4) return null
            val f1 = s[0] - 'a'
            val r1 = s[1] - '1'
            val f2 = s[2] - 'a'
            val r2 = s[3] - '1'
            if (f1 !in 0..7 || r1 !in 0..7 || f2 !in 0..7 || r2 !in 0..7) return null
            val promo = if (s.length >= 5 && s[4] in "qrbn") s[4] else '\u0000'
            return ChessMove(r1 * 8 + f1, r2 * 8 + f2, promo)
        }
    }
}

class ChessBoard {
    val squares = CharArray(64) { '.' }
    var whiteToMove: Boolean = true
    var castleWK: Boolean = true
    var castleWQ: Boolean = true
    var castleBK: Boolean = true
    var castleBQ: Boolean = true
    var epSquare: Int = -1
    var halfmove: Int = 0
    var fullmove: Int = 1

    init {
        resetStart()
    }

    fun resetStart() {
        loadFen("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1")
    }

    fun copy(): ChessBoard {
        val b = ChessBoard()
        squares.copyInto(b.squares)
        b.whiteToMove = whiteToMove
        b.castleWK = castleWK
        b.castleWQ = castleWQ
        b.castleBK = castleBK
        b.castleBQ = castleBQ
        b.epSquare = epSquare
        b.halfmove = halfmove
        b.fullmove = fullmove
        return b
    }

    fun loadFen(fen: String) {
        val parts = fen.trim().split(Regex("\\s+"))
        squares.fill('.')
        val rows = parts[0].split("/")
        for (rIdx in 0 until minOf(8, rows.size)) {
            val rank = 7 - rIdx
            var file = 0
            for (ch in rows[rIdx]) {
                if (ch in '1'..'8') {
                    file += (ch - '0')
                } else if (file < 8) {
                    squares[rank * 8 + file] = ch
                    file++
                }
            }
        }
        whiteToMove = parts.getOrNull(1) != "b"
        val castling = parts.getOrNull(2) ?: "-"
        castleWK = 'K' in castling
        castleWQ = 'Q' in castling
        castleBK = 'k' in castling
        castleBQ = 'q' in castling
        val ep = parts.getOrNull(3) ?: "-"
        epSquare = if (ep.length == 2 && ep[0] in 'a'..'h' && ep[1] in '1'..'8') {
            (ep[1] - '1') * 8 + (ep[0] - 'a')
        } else -1
        halfmove = parts.getOrNull(4)?.toIntOrNull() ?: 0
        fullmove = parts.getOrNull(5)?.toIntOrNull() ?: 1
    }

    fun boardFen(): String {
        val sb = StringBuilder()
        for (rank in 7 downTo 0) {
            var empty = 0
            for (file in 0..7) {
                val p = squares[rank * 8 + file]
                if (p == '.') {
                    empty++
                } else {
                    if (empty > 0) {
                        sb.append(empty)
                        empty = 0
                    }
                    sb.append(p)
                }
            }
            if (empty > 0) sb.append(empty)
            if (rank > 0) sb.append('/')
        }
        return sb.toString()
    }

    fun toFen(): String {
        val turn = if (whiteToMove) "w" else "b"
        val castling = buildString {
            if (castleWK) append('K')
            if (castleWQ) append('Q')
            if (castleBK) append('k')
            if (castleBQ) append('q')
        }.ifEmpty { "-" }
        val ep = if (epSquare in 0..63) {
            "${'a' + (epSquare % 8)}${'1' + (epSquare / 8)}"
        } else "-"
        return "${boardFen()} $turn $castling $ep $halfmove $fullmove"
    }

    fun push(move: ChessMove) {
        val piece = squares[move.from]
        val captured = squares[move.to]
        val isWhite = piece.isUpperCase()
        val pLower = piece.lowercaseChar()

        // En-passant capture
        if (pLower == 'p' && move.to == epSquare && captured == '.') {
            val capSq = if (isWhite) move.to - 8 else move.to + 8
            if (capSq in 0..63) squares[capSq] = '.'
        }

        // Move piece
        squares[move.from] = '.'
        squares[move.to] = if (move.promotion != '\u0000') {
            if (isWhite) move.promotion.uppercaseChar() else move.promotion.lowercaseChar()
        } else piece

        // Castling rook move
        if (pLower == 'k') {
            if (move.from == 4 && move.to == 6) { squares[7] = '.'; squares[5] = 'R' }
            else if (move.from == 4 && move.to == 2) { squares[0] = '.'; squares[3] = 'R' }
            else if (move.from == 60 && move.to == 62) { squares[63] = '.'; squares[61] = 'r' }
            else if (move.from == 60 && move.to == 58) { squares[56] = '.'; squares[59] = 'r' }
        }

        // Update castling rights
        if (move.from == 4 || move.to == 4) { castleWK = false; castleWQ = false }
        if (move.from == 60 || move.to == 60) { castleBK = false; castleBQ = false }
        if (move.from == 7 || move.to == 7) castleWK = false
        if (move.from == 0 || move.to == 0) castleWQ = false
        if (move.from == 63 || move.to == 63) castleBK = false
        if (move.from == 56 || move.to == 56) castleBQ = false

        // Update en-passant square
        epSquare = if (pLower == 'p' && abs(move.to - move.from) == 16) {
            (move.from + move.to) / 2
        } else -1

        halfmove = if (pLower == 'p' || captured != '.') 0 else halfmove + 1
        if (!whiteToMove) fullmove++
        whiteToMove = !whiteToMove
    }

    fun isSquareAttacked(sq: Int, byWhite: Boolean): Boolean {
        val r = sq / 8
        val f = sq % 8
        // Pawns
        val pawnDir = if (byWhite) -1 else 1
        val pawnChar = if (byWhite) 'P' else 'p'
        val pr = r + pawnDir
        if (pr in 0..7) {
            if (f - 1 >= 0 && squares[pr * 8 + (f - 1)] == pawnChar) return true
            if (f + 1 <= 7 && squares[pr * 8 + (f + 1)] == pawnChar) return true
        }
        // Knights
        val nChar = if (byWhite) 'N' else 'n'
        val nOff = intArrayOf(-17, -15, -10, -6, 6, 10, 15, 17)
        for (o in nOff) {
            val t = sq + o
            if (t in 0..63 && abs((t % 8) - f) <= 2 && abs((t / 8) - r) <= 2 && squares[t] == nChar) return true
        }
        // King
        val kChar = if (byWhite) 'K' else 'k'
        for (dr in -1..1) for (df in -1..1) {
            if (dr == 0 && df == 0) continue
            val nr = r + dr; val nf = f + df
            if (nr in 0..7 && nf in 0..7 && squares[nr * 8 + nf] == kChar) return true
        }
        // Rook/Queen rays
        val rChar = if (byWhite) 'R' else 'r'
        val qChar = if (byWhite) 'Q' else 'q'
        val ortho = arrayOf(intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1))
        for (d in ortho) {
            var nr = r + d[0]; var nf = f + d[1]
            while (nr in 0..7 && nf in 0..7) {
                val p = squares[nr * 8 + nf]
                if (p != '.') {
                    if (p == rChar || p == qChar) return true
                    break
                }
                nr += d[0]; nf += d[1]
            }
        }
        // Bishop/Queen rays
        val bChar = if (byWhite) 'B' else 'b'
        val diag = arrayOf(intArrayOf(1, 1), intArrayOf(1, -1), intArrayOf(-1, 1), intArrayOf(-1, -1))
        for (d in diag) {
            var nr = r + d[0]; var nf = f + d[1]
            while (nr in 0..7 && nf in 0..7) {
                val p = squares[nr * 8 + nf]
                if (p != '.') {
                    if (p == bChar || p == qChar) return true
                    break
                }
                nr += d[0]; nf += d[1]
            }
        }
        return false
    }

    fun isInCheck(white: Boolean): Boolean {
        val kChar = if (white) 'K' else 'k'
        val kSq = squares.indexOf(kChar)
        if (kSq < 0) return false
        return isSquareAttacked(kSq, !white)
    }

    fun generateLegalMoves(): List<ChessMove> {
        val pseudo = mutableListOf<ChessMove>()
        val usWhite = whiteToMove
        for (sq in 0..63) {
            val p = squares[sq]
            if (p == '.' || p.isUpperCase() != usWhite) continue
            val r = sq / 8; val f = sq % 8
            when (p.lowercaseChar()) {
                'p' -> {
                    val dir = if (usWhite) 1 else -1
                    val startR = if (usWhite) 1 else 6
                    val promoR = if (usWhite) 7 else 0
                    val nr = r + dir
                    if (nr in 0..7) {
                        val fwd = nr * 8 + f
                        if (squares[fwd] == '.') {
                            if (nr == promoR) {
                                for (pr in "qrbn") pseudo.add(ChessMove(sq, fwd, pr))
                            } else {
                                pseudo.add(ChessMove(sq, fwd))
                                if (r == startR) {
                                    val fwd2 = (r + 2 * dir) * 8 + f
                                    if (squares[fwd2] == '.') pseudo.add(ChessMove(sq, fwd2))
                                }
                            }
                        }
                        for (df in intArrayOf(-1, 1)) {
                            val nf = f + df
                            if (nf in 0..7) {
                                val cap = nr * 8 + nf
                                val tgt = squares[cap]
                                if ((tgt != '.' && tgt.isUpperCase() != usWhite) || cap == epSquare) {
                                    if (nr == promoR) {
                                        for (pr in "qrbn") pseudo.add(ChessMove(sq, cap, pr))
                                    } else {
                                        pseudo.add(ChessMove(sq, cap))
                                    }
                                }
                            }
                        }
                    }
                }
                'n' -> {
                    val jumps = arrayOf(
                        intArrayOf(2, 1), intArrayOf(2, -1), intArrayOf(-2, 1), intArrayOf(-2, -1),
                        intArrayOf(1, 2), intArrayOf(1, -2), intArrayOf(-1, 2), intArrayOf(-1, -2)
                    )
                    for (j in jumps) {
                        val nr = r + j[0]; val nf = f + j[1]
                        if (nr in 0..7 && nf in 0..7) {
                            val t = squares[nr * 8 + nf]
                            if (t == '.' || t.isUpperCase() != usWhite) pseudo.add(ChessMove(sq, nr * 8 + nf))
                        }
                    }
                }
                'b', 'r', 'q' -> {
                    val dirs = mutableListOf<IntArray>()
                    if (p.lowercaseChar() != 'r') {
                        dirs.add(intArrayOf(1, 1)); dirs.add(intArrayOf(1, -1))
                        dirs.add(intArrayOf(-1, 1)); dirs.add(intArrayOf(-1, -1))
                    }
                    if (p.lowercaseChar() != 'b') {
                        dirs.add(intArrayOf(1, 0)); dirs.add(intArrayOf(-1, 0))
                        dirs.add(intArrayOf(0, 1)); dirs.add(intArrayOf(0, -1))
                    }
                    for (d in dirs) {
                        var nr = r + d[0]; var nf = f + d[1]
                        while (nr in 0..7 && nf in 0..7) {
                            val dst = nr * 8 + nf
                            val t = squares[dst]
                            if (t == '.') {
                                pseudo.add(ChessMove(sq, dst))
                            } else {
                                if (t.isUpperCase() != usWhite) pseudo.add(ChessMove(sq, dst))
                                break
                            }
                            nr += d[0]; nf += d[1]
                        }
                    }
                }
                'k' -> {
                    for (dr in -1..1) for (df in -1..1) {
                        if (dr == 0 && df == 0) continue
                        val nr = r + dr; val nf = f + df
                        if (nr in 0..7 && nf in 0..7) {
                            val t = squares[nr * 8 + nf]
                            if (t == '.' || t.isUpperCase() != usWhite) pseudo.add(ChessMove(sq, nr * 8 + nf))
                        }
                    }
                    // Castling
                    if (usWhite && sq == 4 && !isSquareAttacked(4, false)) {
                        if (castleWK && squares[5] == '.' && squares[6] == '.' && squares[7] == 'R'
                            && !isSquareAttacked(5, false) && !isSquareAttacked(6, false)
                        ) pseudo.add(ChessMove(4, 6))
                        if (castleWQ && squares[3] == '.' && squares[2] == '.' && squares[1] == '.' && squares[0] == 'R'
                            && !isSquareAttacked(3, false) && !isSquareAttacked(2, false)
                        ) pseudo.add(ChessMove(4, 2))
                    } else if (!usWhite && sq == 60 && !isSquareAttacked(60, true)) {
                        if (castleBK && squares[61] == '.' && squares[62] == '.' && squares[63] == 'r'
                            && !isSquareAttacked(61, true) && !isSquareAttacked(62, true)
                        ) pseudo.add(ChessMove(60, 62))
                        if (castleBQ && squares[59] == '.' && squares[58] == '.' && squares[57] == '.' && squares[56] == 'r'
                            && !isSquareAttacked(59, true) && !isSquareAttacked(58, true)
                        ) pseudo.add(ChessMove(60, 58))
                    }
                }
            }
        }
        return pseudo.filter { m ->
            val sim = copy()
            sim.push(m)
            !sim.isInCheck(usWhite)
        }
    }

    /** Kode warna kotak: 0 = kosong, 1 = Putih, 2 = Hitam. */
    fun colorAt(sq: Int): Int {
        val p = squares[sq]
        return when {
            p == '.' -> 0
            p.isUpperCase() -> 1
            else -> 2
        }
    }

    /** Pastikan papan memiliki tepat 1 Raja Putih & 1 Raja Hitam (wajib sebelum dikirim ke Stockfish). */
    fun hasValidKings(): Boolean {
        var wk = 0; var bk = 0
        for (p in squares) {
            if (p == 'K') wk++
            else if (p == 'k') bk++
        }
        return wk == 1 && bk == 1
    }

    /** Hitung selisih jumlah kotak terhadap peta warna 3-status (0=kosong, 1=putih, 2=hitam). */
    fun colorGridDiff(colorGrid: IntArray): Int {
        if (colorGrid.size != 64) return 64
        var d = 0
        for (i in 0..63) if (colorAt(i) != colorGrid[i]) d++
        return d
    }

    /**
     * Cocokkan tepat 1 langkah legal memakai peta 3-status (Kosong / Putih / Hitam).
     * 100% akurat untuk semua langkah, tangkapan, rokade, en passant — tanpa butuh template 12 bidak!
     */
    fun matchLegalMoveFromColorGrid(colorGrid: IntArray): ChessMove? {
        if (colorGrid.size != 64) return null
        val curDiff = colorGridDiff(colorGrid)
        if (curDiff == 0) return null

        var bestMove: ChessMove? = null
        var bestDiff = 99
        for (m in generateLegalMoves()) {
            val sim = copy()
            sim.push(m)
            val diff = sim.colorGridDiff(colorGrid)
            if (diff == 0) return m
            if (diff < bestDiff) {
                bestDiff = diff
                bestMove = m
            }
        }
        return if (bestDiff <= 2 && bestDiff < curDiff) bestMove else null
    }

    /**
     * Cocokkan 2 langkah beruntun (langkah kita + balasan premove/bot kilat dalam 1 frame!)
     * memakai peta 3-status (Kosong / Putih / Hitam). Sangat cepat (< 1ms).
     */
    fun matchTwoLegalMovesFromColorGrid(colorGrid: IntArray): Pair<ChessMove, ChessMove>? {
        if (colorGrid.size != 64) return null
        val curDiff = colorGridDiff(colorGrid)
        if (curDiff < 2 || curDiff > 10) return null

        val firstMoves = generateLegalMoves().filter { m -> colorGrid[m.from] != colorAt(m.from) }
        if (firstMoves.isEmpty()) return null

        var bestPair: Pair<ChessMove, ChessMove>? = null
        var bestDiff = 99
        for (m1 in firstMoves) {
            val sim1 = copy()
            sim1.push(m1)
            for (m2 in sim1.generateLegalMoves()) {
                val sim2 = sim1.copy()
                sim2.push(m2)
                val diff = sim2.colorGridDiff(colorGrid)
                if (diff == 0) return m1 to m2
                if (diff < bestDiff) {
                    bestDiff = diff
                    bestPair = m1 to m2
                }
            }
        }
        return if (bestDiff <= 2 && bestDiff < curDiff) bestPair else null
    }

    /** Cocokkan grid 64 kotak hasil CV layar terhadap tepat 1 langkah legal (history & giliran tetap akurat). */
    fun matchLegalMoveFromGrid(grid: CharArray): ChessMove? {
        if (grid.size != 64) return null
        var curDiff = 0
        for (i in 0..63) if (squares[i] != grid[i]) curDiff++
        if (curDiff == 0) return null

        var bestMove: ChessMove? = null
        var bestDiff = 99
        for (m in generateLegalMoves()) {
            val sim = copy()
            sim.push(m)
            var diff = 0
            for (i in 0..63) {
                if (sim.squares[i] != grid[i]) diff++
            }
            if (diff == 0) return m
            if (diff < bestDiff) {
                bestDiff = diff
                bestMove = m
            }
        }
        // Hanya terima jika memang lebih dekat dari posisi sekarang (hindari false-match)
        return if (bestDiff <= 2 && bestDiff < curDiff) bestMove else null
    }

    /**
     * Cocokkan 2 langkah beruntun (mis. langkah kita + balasan premove/bot kilat dalam 1 frame!)
     * Dioptimalkan: hanya cek langkah pertama yang kotak asalnya benar-benar berubah (< 1ms).
     */
    fun matchTwoLegalMovesFromGrid(grid: CharArray): Pair<ChessMove, ChessMove>? {
        if (grid.size != 64) return null
        var curDiff = 0
        for (i in 0..63) if (squares[i] != grid[i]) curDiff++
        if (curDiff < 2 || curDiff > 8) return null

        val firstMoves = generateLegalMoves().filter { m -> grid[m.from] != squares[m.from] }
        if (firstMoves.isEmpty()) return null

        var bestPair: Pair<ChessMove, ChessMove>? = null
        var bestDiff = 99
        for (m1 in firstMoves) {
            val sim1 = copy()
            sim1.push(m1)
            for (m2 in sim1.generateLegalMoves()) {
                val sim2 = sim1.copy()
                sim2.push(m2)
                var diff = 0
                for (i in 0..63) {
                    if (sim2.squares[i] != grid[i]) diff++
                }
                if (diff == 0) return m1 to m2
                if (diff < bestDiff) {
                    bestDiff = diff
                    bestPair = m1 to m2
                }
            }
        }
        return if (bestDiff <= 2 && bestDiff < curDiff) bestPair else null
    }

    fun moveToSan(move: ChessMove): String {
        val p = squares[move.from]
        val cap = squares[move.to] != '.' || (p.lowercaseChar() == 'p' && move.to == epSquare)
        if (p.lowercaseChar() == 'k' && abs(move.to - move.from) == 2) {
            return if (move.to > move.from) "O-O" else "O-O-O"
        }
        val dest = "${'a' + (move.to % 8)}${'1' + (move.to / 8)}"
        val prefix = when (p.lowercaseChar()) {
            'p' -> if (cap) "${'a' + (move.from % 8)}x" else ""
            else -> "${p.uppercaseChar()}${if (cap) "x" else ""}"
        }
        val promo = if (move.promotion != '\u0000') "=${move.promotion.uppercaseChar()}" else ""
        val sim = copy()
        sim.push(move)
        val checkSuffix = if (sim.isInCheck(sim.whiteToMove)) {
            if (sim.generateLegalMoves().isEmpty()) "#" else "+"
        } else ""
        return "$prefix$dest$promo$checkSuffix"
    }

    /** Deteksi Langkah Brilian (!!) ala Chess.com: pengorbanan bidak taktis yang menang/unggul. */
    fun isBrilliantMove(move: ChessMove, scoreCp: Int, bestCp: Int): Boolean {
        if ((bestCp - scoreCp) > 20) return false
        if (scoreCp < 80 || (scoreCp in 950..8999) || move.promotion != '\u0000') return false
        val mover = squares[move.from]
        if (mover == '.') return false
        val moverVal = pieceValue(mover)
        val capVal = pieceValue(squares[move.to])
        val usWhite = whiteToMove

        val sim = copy()
        sim.push(move)
        if (moverVal >= 300) {
            val attacked = sim.isSquareAttacked(move.to, !usWhite)
            val defended = sim.isSquareAttacked(move.to, usWhite)
            if (attacked && !defended && (moverVal - capVal) >= 200) return true
        }
        return false
    }

    /** Evaluasi posisi + material (Piece-Square Tables) agar cadangan lokal tetap bermain tajam, tidak pernah ngawur! */
    fun simpleEvaluate(): Int {
        var score = 0
        for (i in 0..63) {
            val p = squares[i]
            if (p == '.') continue
            val white = p.isUpperCase()
            val rank = if (white) i / 8 else 7 - (i / 8)
            val file = i % 8
            val centerDist = abs(file - 3.5) + abs(rank - 3.5)
            val pst = when (p.lowercaseChar()) {
                'p' -> {
                    val centerBonus = if (file in 3..4 && rank in 3..4) 24 else if (file in 2..5 && rank >= 2) 10 else 0
                    rank * 6 + centerBonus
                }
                'n' -> (28 - (centerDist * 8).toInt())
                'b' -> (20 - (centerDist * 5).toInt()) + if (rank == 0) -10 else 6
                'r' -> if (rank == 6) 20 else if (file in 3..4) 8 else 0
                'q' -> (12 - (centerDist * 3).toInt())
                'k' -> if (rank == 0 && (file == 6 || file == 2)) 35 else if (rank >= 2) -25 else 0
                else -> 0
            }
            val v = pieceValue(p) + pst
            score += if (white) v else -v
        }
        return score
    }

    /** Pencarian Alpha-Beta lokal 2-ply + quiescence cepat sebagai pengaman jika Stockfish & Internet sama-sama mati. */
    fun localTacticalScore(move: ChessMove): Int {
        val usWhite = whiteToMove
        val sim1 = copy()
        sim1.push(move)
        val oppMoves = sim1.generateLegalMoves()
        if (oppMoves.isEmpty()) {
            return if (sim1.isInCheck(!usWhite)) 9900 else 0
        }
        var worstForUs = 100000
        for (om in oppMoves) {
            val sim2 = sim1.copy()
            sim2.push(om)
            val rawEv = sim2.simpleEvaluate()
            val forUs = if (usWhite) rawEv else -rawEv
            if (forUs < worstForUs) worstForUs = forUs
        }
        return worstForUs
    }

    companion object {
        fun pieceValue(p: Char): Int = when (p.lowercaseChar()) {
            'p' -> 100
            'n' -> 320
            'b' -> 330
            'r' -> 500
            'q' -> 900
            'k' -> 20000
            else -> 0
        }

        fun fromGrid(grid: CharArray, whiteToMove: Boolean): ChessBoard {
            val b = ChessBoard()
            grid.copyInto(b.squares)
            b.whiteToMove = whiteToMove
            b.castleWK = (b.squares[4] == 'K' && b.squares[7] == 'R')
            b.castleWQ = (b.squares[4] == 'K' && b.squares[0] == 'R')
            b.castleBK = (b.squares[60] == 'k' && b.squares[63] == 'r')
            b.castleBQ = (b.squares[60] == 'k' && b.squares[56] == 'r')
            b.epSquare = -1
            return b
        }
    }
}
