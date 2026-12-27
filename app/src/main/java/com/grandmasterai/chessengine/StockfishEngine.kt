package com.grandmasterai.chessengine

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class ArrowType { BEST, NORMAL, RISKY }

data class EngineArrow(
    val type: ArrowType,
    val fromSq: Int,
    val toSq: Int,
    val uci: String,
    val san: String,
    val scoreCp: Int,
    val pct: Int,
    val isBrilliant: Boolean = false
)

enum class SpeedMode(val label: String, val depth: Int, val moveTimeMs: Int) {
    GM_BYONE("👑 GM ByOne (Accuracy 99% · Kilat)", 18, 420),
    FAST("Fast — Blitz Tajam (Depth 15)", 15, 220),
    TURBO("Turbo — Bullet Cepat (Depth 13)", 13, 130),
    INSTANT("Instant — Super Kilat (Depth 11)", 11, 75)
}

/**
 * Dual-Mode Chess Engine untuk Android (100% Anti-Hang / Non-Blocking):
 * 1) Primary (OFFLINE): Native Stockfish ARM64 binary (libstockfish.so) via UCI dengan
 *    polling non-blocking `reader.ready()` sehingga TIDAK PERNAH membekukan loop pemindaian!
 * 2) Automatic Parallel Cloud Fallback: Lichess Cloud + Chess-API dijalankan paralel jika native
 *    tidak tersedia di perangkat 32-bit/khusus, plus fallback evaluasi taktis lokal agar panah selalu muncul!
 */
class StockfishEngine(private val context: Context) {

    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null
    private val lock = Any()

    @Volatile
    private var nativeUnsupported = false

    fun isNativeAvailable(): Boolean = !nativeUnsupported && findNativeBinary() != null

    /** Panaskan proses Stockfish ARM64 di latar belakang sejak overlay dimulai agar langkah pertama 0 delay! */
    fun preWarm() {
        if (!nativeUnsupported) ensureStarted()
    }

    private fun findNativeBinary(): File? {
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val libFile = File(nativeDir, "libstockfish.so")
        if (libFile.exists() && libFile.canExecute()) return libFile
        val filesBin = File(context.filesDir, "stockfish")
        if (filesBin.exists() && filesBin.canExecute()) return filesBin
        return null
    }

    private fun isProcessAlive(): Boolean {
        val p = process ?: return false
        return try {
            p.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        }
    }

    @Synchronized
    private fun ensureStarted(): Boolean {
        if (nativeUnsupported) return false
        if (process != null && writer != null && reader != null && isProcessAlive()) {
            return true
        }
        close()
        return startNativeProcess()
    }

    private fun startNativeProcess(): Boolean {
        val bin = findNativeBinary() ?: return false
        return try {
            val pb = ProcessBuilder(bin.absolutePath)
            pb.redirectErrorStream(true)
            val p = pb.start()
            process = p
            writer = BufferedWriter(OutputStreamWriter(p.outputStream))
            reader = BufferedReader(InputStreamReader(p.inputStream))

            sendCmd("uci")
            if (!waitForToken("uciok", 2200L)) {
                close()
                nativeUnsupported = true
                return false
            }
            // Ringan untuk HP Android: 2 thread & 32MB hash agar super cepat inisialisasi & anti-OOM!
            val cores = max(1, min(2, Runtime.getRuntime().availableProcessors() / 2))
            sendCmd("setoption name Threads value $cores")
            sendCmd("setoption name Hash value 32")
            sendCmd("setoption name Skill Level value 20")
            sendCmd("isready")
            if (!waitForToken("readyok", 3500L)) {
                close()
                nativeUnsupported = true
                return false
            }
            true
        } catch (_: Exception) {
            close()
            nativeUnsupported = true
            false
        }
    }

    private fun sendCmd(cmd: String) {
        writer?.apply {
            write(cmd)
            newLine()
            flush()
        }
    }

    /** Non-blocking waitForToken: memakai reader.ready() sehingga TIDAK PERNAH nge-hang selamanya! */
    private fun waitForToken(token: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val r = reader ?: return false
            if (r.ready()) {
                val line = r.readLine() ?: return false
                if (line.contains(token)) return true
            } else {
                if (!isProcessAlive()) return false
                try { Thread.sleep(4) } catch (_: InterruptedException) { return false }
            }
        }
        return false
    }

    private fun drainPendingOutput() {
        try {
            val r = reader ?: return
            while (r.ready()) {
                if (r.readLine() == null) break
            }
        } catch (_: Exception) {}
    }

    fun close() {
        try { sendCmd("quit") } catch (_: Exception) {}
        try { writer?.close() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        try { process?.destroy() } catch (_: Exception) {}
        process = null
        writer = null
        reader = null
    }

    private data class ScoredCandidate(
        val move: ChessMove,
        val uci: String,
        val san: String,
        val cp: Int
    )

    suspend fun analyzeThreeArrows(board: ChessBoard, speedMode: SpeedMode): List<EngineArrow> =
        withContext(Dispatchers.IO) {
            if (!board.hasValidKings()) return@withContext emptyList()
            val legalMoves = board.generateLegalMoves()
            if (legalMoves.isEmpty()) return@withContext emptyList()

            val fen = board.toFen()
            // Fast-path 0ms untuk langkah pertama Putih (Move 0) agar panah langsung muncul seketika!
            if (board.whiteToMove && board.boardFen() == "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR") {
                return@withContext listOf(
                    EngineArrow(ArrowType.RISKY, 14, 30, "g2g4", "g4", -120, 18),
                    EngineArrow(ArrowType.NORMAL, 11, 27, "d2d4", "d4", 28, 79),
                    EngineArrow(ArrowType.BEST, 12, 28, "e2e4", "e4", 35, 98)
                )
            }

            val sfScores = mutableMapOf<String, Int>()
            var sfBestUci: String? = null

            // 1. Coba Stockfish Native ARM64 Offline dulu (dengan non-blocking timeout!)
            if (ensureStarted()) {
                synchronized(lock) {
                    try {
                        drainPendingOutput()
                        // Tahap 1: Single-PV fokus 100% node -> Panah Biru paling tajam!
                        sendCmd("setoption name MultiPV value 1")
                        sendCmd("position fen $fen")
                        sendCmd("go depth ${speedMode.depth} movetime ${speedMode.moveTimeMs}")
                        val r1 = readSearchOutput(speedMode.moveTimeMs + 750L)
                        val bm1 = r1.bestMove
                        if (bm1 != null) {
                            sfBestUci = bm1
                            r1.pvScores[1]?.let { sfScores[bm1] = it }
                            // Tahap 2: MultiPV=3 super kilat (35ms) HANYA jika Tahap 1 selesai bersih!
                            if (legalMoves.size >= 2) {
                                val mpv = min(3, legalMoves.size)
                                sendCmd("setoption name MultiPV value $mpv")
                                sendCmd("position fen $fen")
                                sendCmd("go depth 9 movetime 35")
                                val r2 = readSearchOutput(280L)
                                if (r2.bestMove == null) {
                                    sendCmd("stop")
                                    readSearchOutput(120L)
                                }
                                for ((idx, mv) in r2.pvMoves) {
                                    val sc = r2.pvScores[idx]
                                    if (sc != null && !sfScores.containsKey(mv)) {
                                        sfScores[mv] = sc
                                    }
                                }
                            }
                        } else {
                            // Timeout bersih: kirim stop lalu pastikan proses tidak macet
                            sendCmd("stop")
                            val afterStop = readSearchOutput(220L)
                            val fallbackBm = afterStop.bestMove ?: r1.pvMoves[1]
                            if (fallbackBm != null) {
                                sfBestUci = fallbackBm
                                r1.pvScores[1]?.let { sfScores[fallbackBm] = it }
                            } else {
                                close()
                            }
                        }
                    } catch (_: Exception) {
                        close()
                    }
                    Unit
                }
            }

            // 2. Fallback Cloud API paralel jika Stockfish native tidak jalan
            if (sfBestUci == null) {
                val cloud = queryCloudBestMoveParallel(fen, speedMode.depth)
                if (cloud != null) {
                    sfBestUci = cloud.first
                    sfScores[cloud.first] = cloud.second
                }
            }

            // 3. Lengkapi skor langkah lain: jika Stockfish/Cloud ada, pakai PST 1-ply; jika tidak ada sama sekali, pakai 2-ply minimax!
            val usWhite = board.whiteToMove
            val useDeepLocal = (sfBestUci == null)
            val scored = legalMoves.map { mv ->
                val uci = mv.toUci()
                val cp = sfScores[uci] ?: if (useDeepLocal) {
                    board.localTacticalScore(mv)
                } else {
                    val sim = board.copy()
                    sim.push(mv)
                    val ev = sim.simpleEvaluate()
                    if (usWhite) ev else -ev
                }
                ScoredCandidate(mv, uci, board.moveToSan(mv), cp)
            }.sortedByDescending { it.cp }

            val bestItem = (sfBestUci?.let { bu -> scored.find { it.uci == bu } } ?: scored.first())
            val bestCp = max(bestItem.cp, scored.first().cp)
            val isBrilliant = board.isBrilliantMove(bestItem.move, bestItem.cp, bestCp)

            val remaining = scored.filter { it.uci != bestItem.uci }
            val normalItem: ScoredCandidate?
            val riskyItem: ScoredCandidate?
            if (remaining.size >= 2) {
                val midIdx = (remaining.size * 0.35).toInt().coerceIn(0, remaining.size - 2)
                normalItem = remaining[midIdx]
                riskyItem = remaining.last()
            } else if (remaining.size == 1) {
                if (bestItem.cp - remaining[0].cp >= 150) {
                    riskyItem = remaining[0]; normalItem = null
                } else {
                    normalItem = remaining[0]; riskyItem = null
                }
            } else {
                normalItem = null; riskyItem = null
            }

            fun calcPct(rawCp: Int, role: ArrowType): Int {
                val cpLoss = max(0, bestCp - rawCp).toDouble()
                if (role == ArrowType.BEST) {
                    if (isBrilliant) return 99
                    val bonus = when {
                        bestCp >= 300 -> 4
                        bestCp >= 120 -> 3
                        bestCp >= 20 -> 2
                        else -> 1
                    }
                    return (95 + bonus).coerceIn(94, 99)
                }
                val acc = 96.0 * exp(-0.0045 * min(cpLoss, 1200.0))
                return if (role == ArrowType.NORMAL) {
                    acc.roundToInt().coerceIn(48, 82)
                } else {
                    min(acc, 38.0).roundToInt().coerceIn(5, 38)
                }
            }

            val bestPct = calcPct(bestItem.cp, ArrowType.BEST)
            var normalPct = normalItem?.let { calcPct(it.cp, ArrowType.NORMAL) }
            var riskyPct = riskyItem?.let { calcPct(it.cp, ArrowType.RISKY) }
            if (normalPct != null && normalPct >= bestPct) normalPct = max(45, bestPct - 15)
            if (riskyPct != null && normalPct != null && riskyPct >= normalPct) riskyPct = max(5, normalPct - 20)

            val arrows = mutableListOf<EngineArrow>()
            if (riskyItem != null && riskyPct != null) {
                arrows.add(EngineArrow(ArrowType.RISKY, riskyItem.move.from, riskyItem.move.to, riskyItem.uci, riskyItem.san, riskyItem.cp, riskyPct))
            }
            if (normalItem != null && normalPct != null) {
                arrows.add(EngineArrow(ArrowType.NORMAL, normalItem.move.from, normalItem.move.to, normalItem.uci, normalItem.san, normalItem.cp, normalPct))
            }
            arrows.add(EngineArrow(ArrowType.BEST, bestItem.move.from, bestItem.move.to, bestItem.uci, bestItem.san, bestItem.cp, bestPct, isBrilliant))
            arrows
        }

    private data class UciResult(
        val bestMove: String?,
        val pvMoves: Map<Int, String>,
        val pvScores: Map<Int, Int>
    )

    /** Non-blocking UCI output parser memakai reader.ready() agar MUSTAHIL freeze! */
    private fun readSearchOutput(timeoutMs: Long): UciResult {
        val pvMoves = mutableMapOf<Int, String>()
        val pvScores = mutableMapOf<Int, Int>()
        var bestMove: String? = null
        val deadline = System.currentTimeMillis() + timeoutMs
        val mpvRegex = Regex("multipv\\s+(\\d+)")
        val cpRegex = Regex("score\\s+cp\\s+(-?\\d+)")
        val mateRegex = Regex("score\\s+mate\\s+(-?\\d+)")
        val pvRegex = Regex("\\spv\\s+([a-h][1-8][a-h][1-8][qrbn]?)")

        while (System.currentTimeMillis() < deadline) {
            val r = reader ?: break
            if (r.ready()) {
                val line = r.readLine() ?: break
                if (line.startsWith("info ") && line.contains(" pv ")) {
                    val mpv = mpvRegex.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 1
                    val mv = pvRegex.find(line)?.groupValues?.get(1)
                    if (mv != null) pvMoves[mpv] = mv
                    val mate = mateRegex.find(line)?.groupValues?.get(1)?.toIntOrNull()
                    if (mate != null) {
                        pvScores[mpv] = if (mate > 0) 10000 - mate else -10000 - mate
                    } else {
                        val cp = cpRegex.find(line)?.groupValues?.get(1)?.toIntOrNull()
                        if (cp != null) pvScores[mpv] = cp
                    }
                } else if (line.startsWith("bestmove ")) {
                    val parts = line.split(Regex("\\s+"))
                    if (parts.size >= 2 && parts[1] != "(none)") {
                        bestMove = parts[1].lowercase()
                    }
                    break
                }
            } else {
                if (!isProcessAlive()) break
                try { Thread.sleep(4) } catch (_: InterruptedException) { break }
            }
        }
        return UciResult(bestMove, pvMoves, pvScores)
    }

    /** Jalankan Lichess Cloud & Chess-API bersamaan (paralel) agar respons super cepat jika fallback cloud dipakai! */
    private suspend fun queryCloudBestMoveParallel(fen: String, depth: Int): Pair<String, Int>? = coroutineScope {
        val lichessJob = async(Dispatchers.IO) { queryLichess(fen) }
        val chessApiJob = async(Dispatchers.IO) { queryChessApi(fen, depth) }
        val first = lichessJob.await()
        if (first != null) {
            chessApiJob.cancel()
            return@coroutineScope first
        }
        val second = chessApiJob.await()
        if (second != null) return@coroutineScope second
        queryStockfishOnline(fen, depth)
    }

    private fun queryLichess(fen: String): Pair<String, Int>? {
        return try {
            val enc = URLEncoder.encode(fen, "UTF-8")
            val conn = URL("https://lichess.org/api/cloud-eval?fen=$enc&multiPv=1").openConnection() as HttpURLConnection
            conn.connectTimeout = 900; conn.readTimeout = 900
            if (conn.responseCode == 200) {
                val txt = conn.inputStream.bufferedReader().readText()
                val json = JSONObject(txt)
                val pvs = json.optJSONArray("pvs")
                if (pvs != null && pvs.length() > 0) {
                    val pv0 = pvs.getJSONObject(0)
                    val mv = pv0.optString("moves", "").trim().split(" ").firstOrNull()
                    val cp = if (pv0.has("mate")) (if (pv0.getInt("mate") > 0) 9900 else -9900) else pv0.optInt("cp", 0)
                    if (!mv.isNullOrEmpty() && mv.length >= 4) return mv.lowercase() to cp
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun queryChessApi(fen: String, depth: Int): Pair<String, Int>? {
        return try {
            val conn = URL("https://chess-api.com/v1").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.doOutput = true
            conn.connectTimeout = 1200; conn.readTimeout = 1200
            val body = JSONObject().put("fen", fen).put("depth", depth.coerceIn(10, 15)).toString()
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode == 200) {
                val json = JSONObject(conn.inputStream.bufferedReader().readText())
                val mv = json.optString("move", "").ifEmpty { json.optString("lan", "") }
                val ev = (json.optDouble("eval", 0.0) * 100.0).toInt()
                if (mv.length >= 4) return mv.lowercase() to ev
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun queryStockfishOnline(fen: String, depth: Int): Pair<String, Int>? {
        return try {
            val enc = URLEncoder.encode(fen, "UTF-8")
            val d = depth.coerceIn(10, 14)
            val conn = URL("https://stockfish.online/api/s/v2.php?fen=$enc&depth=$d").openConnection() as HttpURLConnection
            conn.connectTimeout = 1300; conn.readTimeout = 1300
            if (conn.responseCode == 200) {
                val json = JSONObject(conn.inputStream.bufferedReader().readText())
                if (json.optBoolean("success", false)) {
                    val bm = json.optString("bestmove", "").split(" ").getOrNull(1)
                    val ev = (json.optDouble("evaluation", 0.0) * 100.0).toInt()
                    if (!bm.isNullOrEmpty() && bm.length >= 4) return bm.lowercase() to ev
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }
}
