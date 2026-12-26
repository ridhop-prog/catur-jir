package com.grandmasterai.chessengine

import android.content.Context
import kotlinx.coroutines.Dispatchers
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
 * Dual-Mode Chess Engine untuk Android:
 * 1) Primary (100% OFFLINE): Native Stockfish ARM64 binary (libstockfish.so di nativeLibraryDir) via UCI.
 *    Menggunakan 2-Tahap: Single-PV murni untuk Panah Biru/Brilian + MultiPV=3 kilat untuk Panah Kuning/Merah.
 * 2) Automatic Cloud Fallback: Jika APK belum dibundle libstockfish.so, otomatis memakai Lichess Cloud /
 *    stockfish.online / chess-api.com agar APK langsung bisa dipakai di HP sejak install pertama!
 */
class StockfishEngine(private val context: Context) {

    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null
    private val lock = Any()

    fun isNativeAvailable(): Boolean = findNativeBinary() != null

    /** Panaskan proses Stockfish ARM64 di latar belakang sejak overlay dimulai agar langkah pertama 0 delay! */
    fun preWarm() {
        ensureStarted()
    }

    private fun findNativeBinary(): File? {
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val libFile = File(nativeDir, "libstockfish.so")
        if (libFile.exists() && libFile.canExecute()) return libFile
        val filesBin = File(context.filesDir, "stockfish")
        if (filesBin.exists() && filesBin.canExecute()) return filesBin
        return null
    }

    @Synchronized
    private fun ensureStarted(): Boolean {
        if (process != null && writer != null && reader != null) {
            return try {
                process!!.exitValue()
                // sudah mati -> restart
                close()
                startNativeProcess()
            } catch (_: IllegalThreadStateException) {
                true // masih hidup
            }
        }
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
            waitForToken("uciok", 3000)
            val cores = max(1, min(4, Runtime.getRuntime().availableProcessors() / 2))
            sendCmd("setoption name Threads value $cores")
            sendCmd("setoption name Hash value 64")
            sendCmd("setoption name Skill Level value 20")
            sendCmd("isready")
            waitForToken("readyok", 3000)
            true
        } catch (_: Exception) {
            close()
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

    private fun waitForToken(token: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val line = reader?.readLine() ?: return false
            if (line.contains(token)) return true
        }
        return false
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

            // 1. Coba Stockfish Native ARM64 Offline dulu
            if (ensureStarted()) {
                synchronized(lock) {
                    try {
                        // Tahap 1: Single-PV fokus 100% node -> Panah Biru paling tajam!
                        sendCmd("setoption name MultiPV value 1")
                        sendCmd("position fen $fen")
                        sendCmd("go depth ${speedMode.depth} movetime ${speedMode.moveTimeMs}")
                        val r1 = readSearchOutput(speedMode.moveTimeMs + 900L)
                        if (r1.bestMove != null) {
                            sfBestUci = r1.bestMove
                            if (r1.pvScores.containsKey(1)) {
                                sfScores[r1.bestMove] = r1.pvScores[1]!!
                            }
                        }
                        // Tahap 2: MultiPV=3 super kilat (35ms) untuk pembanding Panah Kuning & Merah
                        if (legalMoves.size >= 2) {
                            val mpv = min(3, legalMoves.size)
                            sendCmd("setoption name MultiPV value $mpv")
                            sendCmd("position fen $fen")
                            sendCmd("go depth 9 movetime 35")
                            val r2 = readSearchOutput(350L)
                            for ((idx, mv) in r2.pvMoves) {
                                val sc = r2.pvScores[idx]
                                if (sc != null && !sfScores.containsKey(mv)) {
                                    sfScores[mv] = sc
                                }
                            }
                        }
                    } catch (_: Exception) {
                        close()
                    }
                }
            }

            // 2. Fallback Cloud API otomatis jika binary Stockfish ARM64 belum dibundle
            if (sfBestUci == null) {
                val cloud = queryCloudBestMove(fen, speedMode.depth)
                if (cloud != null) {
                    sfBestUci = cloud.first
                    sfScores[cloud.first] = cloud.second
                }
            }

            // 3. Lengkapi skor langkah lain dengan scan 1-ply lokal (untuk memilih Panah Kuning & Merah)
            val usWhite = board.whiteToMove
            val scored = legalMoves.map { mv ->
                val uci = mv.toUci()
                val cp = sfScores[uci] ?: run {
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
            val line = reader?.readLine() ?: break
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
        }
        return UciResult(bestMove, pvMoves, pvScores)
    }

    private fun queryCloudBestMove(fen: String, depth: Int): Pair<String, Int>? {
        // 1. Lichess Cloud Eval (depth 40-65 gratis, respon ~150ms)
        try {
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
        } catch (_: Exception) {}

        // 2. Chess-API.com (lebih cepat untuk middlegame non-cloud)
        try {
            val conn = URL("https://chess-api.com/v1").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.doOutput = true
            conn.connectTimeout = 1300; conn.readTimeout = 1300
            val body = JSONObject().put("fen", fen).put("depth", depth.coerceIn(10, 15)).toString()
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode == 200) {
                val json = JSONObject(conn.inputStream.bufferedReader().readText())
                val mv = json.optString("move", "").ifEmpty { json.optString("lan", "") }
                val ev = (json.optDouble("eval", 0.0) * 100.0).toInt()
                if (mv.length >= 4) return mv.lowercase() to ev
            }
        } catch (_: Exception) {}

        // 3. Stockfish.online API (fallback terakhir)
        try {
            val enc = URLEncoder.encode(fen, "UTF-8")
            val d = depth.coerceIn(10, 14)
            val conn = URL("https://stockfish.online/api/s/v2.php?fen=$enc&depth=$d").openConnection() as HttpURLConnection
            conn.connectTimeout = 1500; conn.readTimeout = 1500
            if (conn.responseCode == 200) {
                val json = JSONObject(conn.inputStream.bufferedReader().readText())
                if (json.optBoolean("success", false)) {
                    val bm = json.optString("bestmove", "").split(" ").getOrNull(1)
                    val ev = (json.optDouble("evaluation", 0.0) * 100.0).toInt()
                    if (!bm.isNullOrEmpty() && bm.length >= 4) return bm.lowercase() to ev
                }
            }
        } catch (_: Exception) {}

        return null
    }
}
