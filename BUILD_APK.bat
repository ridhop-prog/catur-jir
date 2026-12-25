@echo off
title Build Grandmaster AI Live Engine APK
cd /d "%~dp0"

echo ============================================================
echo   Grandmaster AI Live Engine - Android APK Builder
echo ============================================================
echo.

set "SF_TARGET=app\src\main\jniLibs\arm64-v8a\libstockfish.so"
if exist "%SF_TARGET%" goto :sf_ready

echo [1/3] Mengunduh Stockfish Android ARM64...
if not exist "app\src\main\jniLibs\arm64-v8a" mkdir "app\src\main\jniLibs\arm64-v8a"
powershell -NoProfile -Command "try { Invoke-WebRequest -Uri 'https://github.com/official-stockfish/Stockfish/releases/latest/download/stockfish-android-armv8.tar' -OutFile 'sf_arm64.tar' -UseBasicParsing; tar -xf sf_arm64.tar; $bin = Get-ChildItem -Path stockfish -Recurse -File | Where-Object { $_.Name -like 'stockfish*' -and $_.Extension -eq '' } | Select-Object -First 1; if ($bin) { Copy-Item $bin.FullName '%SF_TARGET%' -Force; Write-Host 'OK: Stockfish ARM64 berhasil dipasang!' } } catch { Write-Host 'Info: Gagal unduh Stockfish, APK tetap bisa jalan via Hybrid Cloud.' }"
if exist "sf_arm64.tar" del /q "sf_arm64.tar"
if exist "stockfish" rmdir /s /q "stockfish"
goto :check_gradle

:sf_ready
echo [1/3] Stockfish ARM64 sudah ada.

:check_gradle
echo.
echo [2/3] Memeriksa Gradle...
where gradle >nul 2>nul
if not errorlevel 1 (
    echo Menjalankan gradle assembleDebug...
    call gradle assembleDebug --no-daemon
    goto :check_output
)
if exist "gradlew.bat" (
    call gradlew.bat assembleDebug --no-daemon
    goto :check_output
)

echo.
echo [INFO] Gradle / Android SDK belum terpasang di PATH Windows ini.
echo Pilihan tercepat untuk menghasilkan file APK:
echo   A. Klik 2x UPLOAD_TO_GITHUB.bat lalu download APK dari GitHub Actions
echo   B. Atau buka folder ini di Android Studio lalu klik Build APK
echo.
pause
exit /b 1

:check_output
if exist "app\build\outputs\apk\debug\app-debug.apk" (
    copy /y "app\build\outputs\apk\debug\app-debug.apk" "GrandmasterAI-Live-Engine.apk" >nul
    echo.
    echo ============================================================
    echo   [3/3] BERHASIL! File APK siap install di HP:
    echo   %CD%\GrandmasterAI-Live-Engine.apk
    echo ============================================================
) else (
    echo.
    echo Build gagal. Pastikan JDK 17 dan Android SDK sudah terpasang, atau pakai UPLOAD_TO_GITHUB.bat.
)
echo.
pause
