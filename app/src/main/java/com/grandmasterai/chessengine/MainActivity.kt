package com.grandmasterai.chessengine

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.RadioButton
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatusBadge: TextView
    private lateinit var tvEngineInfo: TextView
    private lateinit var tvOverlayPerm: TextView
    private lateinit var tvCalibrationInfo: TextView
    private lateinit var btnGrantOverlay: Button
    private lateinit var btnToggleLive: Button
    private lateinit var rbAuto: RadioButton
    private lateinit var rbWhite: RadioButton
    private lateinit var spSpeedMode: Spinner

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional */ }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val selectedMode = SpeedMode.entries[spSpeedMode.selectedItemPosition]
            val svcIntent = Intent(this, LiveEngineService::class.java).apply {
                action = LiveEngineService.ACTION_START
                putExtra(LiveEngineService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(LiveEngineService.EXTRA_RESULT_DATA, result.data)
                putExtra(LiveEngineService.EXTRA_AUTO_SIDE, rbAuto.isChecked)
                putExtra(LiveEngineService.EXTRA_MY_WHITE, rbAuto.isChecked || rbWhite.isChecked)
                putExtra(LiveEngineService.EXTRA_SPEED_MODE, selectedMode.name)
            }
            ContextCompat.startForegroundService(this, svcIntent)
            Toast.makeText(this, "Pemindai papan otomatis aktif! Buka aplikasi Chess.com di HP.", Toast.LENGTH_LONG).show()
            moveTaskToBack(true)
        } else {
            Toast.makeText(this, "Izin Tangkap Layar dibutuhkan untuk membaca papan live.", Toast.LENGTH_SHORT).show()
        }
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshUiState()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatusBadge = findViewById(R.id.tvStatusBadge)
        tvEngineInfo = findViewById(R.id.tvEngineInfo)
        tvOverlayPerm = findViewById(R.id.tvOverlayPerm)
        tvCalibrationInfo = findViewById(R.id.tvCalibrationInfo)
        btnGrantOverlay = findViewById(R.id.btnGrantOverlay)
        btnToggleLive = findViewById(R.id.btnToggleLive)
        rbAuto = findViewById(R.id.rbAuto)
        rbWhite = findViewById(R.id.rbWhite)
        spSpeedMode = findViewById(R.id.spSpeedMode)

        val adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            SpeedMode.entries.map { it.label }
        )
        spSpeedMode.adapter = adapter
        spSpeedMode.setSelection(0) // Default: GM ByOne

        btnGrantOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        btnToggleLive.setOnClickListener {
            if (LiveEngineService.isRunning) {
                val stopIntent = Intent(this, LiveEngineService::class.java).apply {
                    action = LiveEngineService.ACTION_STOP
                }
                startService(stopIntent)
            } else {
                if (!Settings.canDrawOverlays(this)) {
                    Toast.makeText(this, "Aktifkan dulu izin 'Tampil di atas aplikasi lain'!", Toast.LENGTH_SHORT).show()
                    btnGrantOverlay.performClick()
                    return@setOnClickListener
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
                val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                screenCaptureLauncher.launch(mgr.createScreenCaptureIntent())
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(LiveEngineService.BROADCAST_STATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(stateReceiver, filter)
        }
        refreshUiState()
    }

    override fun onPause() {
        super.onPause()
        try { unregisterReceiver(stateReceiver) } catch (_: Exception) {}
    }

    private fun refreshUiState() {
        val hasOverlay = Settings.canDrawOverlays(this)
        tvOverlayPerm.text = if (hasOverlay) "Izin Overlay: Aktif ✓" else "Izin Overlay: Belum aktif (wajib)"
        tvOverlayPerm.setTextColor(
            ContextCompat.getColor(this, if (hasOverlay) R.color.status_ok else R.color.status_warn)
        )
        btnGrantOverlay.visibility = if (hasOverlay) View.GONE else View.VISIBLE

        val sf = StockfishEngine(this)
        tvEngineInfo.text = if (sf.isNativeAvailable()) {
            "Engine: ⚡ Stockfish ARM64 Offline Aktif ✓"
        } else {
            "Engine: ☁️ Mode Hybrid Cloud (Stockfish Online + Lichess)"
        }

        val rec = BoardRecognizer(this)
        val sp = getSharedPreferences(LiveEngineService.PREFS_NAME, Context.MODE_PRIVATE)
        val hasRect = sp.contains("rect_left")
        tvCalibrationInfo.text = when {
            hasRect && rec.hasTemplates() -> "Pemindai Papan Otomatis: Siap ✓ (tema tersimpan)"
            else -> "Pemindai Papan Otomatis: Aktif begitu game dimulai ✨"
        }

        if (LiveEngineService.isRunning) {
            tvStatusBadge.text = "LIVE"
            tvStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
            btnToggleLive.text = "⏹ Hentikan Live Engine"
            btnToggleLive.backgroundTintList = ContextCompat.getColorStateList(this, R.color.status_err)
        } else {
            tvStatusBadge.text = "Siap"
            tvStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            btnToggleLive.text = "▶ Mulai Live Engine Overlay"
            btnToggleLive.backgroundTintList = ContextCompat.getColorStateList(this, R.color.accent_dark)
        }
    }
}
