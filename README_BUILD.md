# Grandmaster AI Live Engine (Android APK)

Aplikasi Android **Live Screen Engine Overlay** yang berjalan langsung di atas **aplikasi Chess.com HP** (maupun aplikasi catur lainnya), tanpa perlu membuka browser web.

## Fitur Utama
- **Live Screen Capture (`MediaProjection`)** — membaca papan langsung dari layar HP tanpa root.
- **1-Tap Auto-Learn Tema (`📸`)** — cukup tekan sekali di posisi awal 32 bidak, otomatis mengenali tema bidak & resolusi layar HP-mu.
- **Stockfish ARM64 Offline + Fallback Cloud** — langsung jalan offline di HP bila `libstockfish.so` dibundle, dan otomatis pakai Hybrid Cloud (Lichess + Stockfish Online) bila binary belum dipasang.
- **3 Panah Tembus Sentuh (`SYSTEM_ALERT_WINDOW`)**:
  - 🔵 **Terbaik** / 💎 **Brilian (`!! 99%`)**
  - 🟡 **Biasa** + `%`
  - 🔴 **Beresiko** + `%`
- **4 Speed Mode**: `👑 GM ByOne (Depth 20)`, `Fast (Depth 16)`, `Turbo (Depth 14)`, `Instant (Depth 12)`.

---

## Cara Build Menjadi File `.apk`

### Cara 1 — Otomatis di Cloud (Gratis, Tanpa Install Android Studio)
1. Buat repository baru di GitHub, lalu upload seluruh isi folder `D:\MY FULL PROJECT\catur_android` (termasuk folder `.github`).
2. Buka tab **Actions** → pilih **Build Grandmaster AI Live Engine APK** → klik **Run workflow**.
3. Tunggu ~2 menit, lalu download **`GrandmasterAI-Live-Engine-APK`** di bagian **Artifacts** (sudah lengkap dengan Stockfish ARM64 offline!).
4. Pindahkan file `GrandmasterAI-Live-Engine.apk` ke HP Android dan install.

### Cara 2 — Build Lokal di PC (Jika Punya Android Studio / Gradle)
- **Android Studio**: Buka folder `D:\MY FULL PROJECT\catur_android` → menu **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
- **Script Cepat**: Klik 2x `BUILD_APK.bat` (otomatis mengunduh Stockfish ARM64 + build menjadi `GrandmasterAI-Live-Engine.apk`).

---

## Cara Pakai di Aplikasi Chess.com HP
1. Install dan buka **Grandmaster AI Live**.
2. Aktifkan izin **Tampil di atas aplikasi lain (Overlay)**.
3. Pilih warna bidak (**Putih** / **Hitam**) & **Speed Mode**, lalu tekan **▶ Mulai Live Engine Overlay** → izinkan **Rekam Layar**.
4. Buka **aplikasi Chess.com** di HP dan masuk ke papan permainan.
5. **Kalibrasi 1x saja**:
   - Tekan ikon **`📐`** di bar mengambang → geser bingkai hijau pas ke tepi papan 8×8 → tekan **✓ Simpan Papan**.
   - Saat papan masih di posisi awal 32 bidak, tekan ikon **`📸`** → aplikasi merekam semua bidak HP-mu secara otomatis.
6. Selesai! Setiap giliranmu di aplikasi Chess.com HP, **3 panah rekomendasi + persentase** akan muncul live secara otomatis di atas papan.
   - Ganti sisi Putih/Hitam kapan saja dengan ikon **`⚪`/`⚫`** di bar mengambang.

> **Catatan:** Mode ini murni visual engine overlay tanpa klik otomatis. Gunakan untuk latihan, analisis, atau melawan bot/komputer (bukan pertandingan online ber-rating).
