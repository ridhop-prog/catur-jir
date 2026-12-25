@echo off
title Upload Grandmaster AI Android ke GitHub
cd /d "%~dp0"

echo ============================================================
echo   Upload Project Android ke GitHub - Auto Build APK
echo ============================================================
echo.

set "GIT_EXE=git"
where git >nul 2>nul
if errorlevel 1 (
    if exist "C:\Program Files\Git\cmd\git.exe" (
        set "GIT_EXE=C:\Program Files\Git\cmd\git.exe"
    ) else (
        goto :no_git
    )
)

set "REPO_URL=https://github.com/ridhop-prog/catur-jir.git"
echo Target Repository: %REPO_URL%
echo.

echo [1/4] Inisialisasi Git...
if not exist ".git" (
    "%GIT_EXE%" init
)
"%GIT_EXE%" branch -M main

"%GIT_EXE%" config user.name >nul 2>nul
if errorlevel 1 "%GIT_EXE%" config user.name "ridhop-prog"
"%GIT_EXE%" config user.email >nul 2>nul
if errorlevel 1 "%GIT_EXE%" config user.email "ridhop-prog@users.noreply.github.com"

echo [2/4] Menambahkan semua file project Android dan workflow APK...
"%GIT_EXE%" add -A
"%GIT_EXE%" commit -m "Grandmaster AI Live Engine Android APK"

echo [3/4] Menghubungkan ke repository GitHub...
"%GIT_EXE%" remote remove origin >nul 2>nul
"%GIT_EXE%" remote add origin "%REPO_URL%"

echo [4/4] Mengunggah ke GitHub - login di popup jika diminta...
"%GIT_EXE%" push -u origin main --force
if errorlevel 1 goto :push_failed

echo.
echo ============================================================
echo   BERHASIL UPLOAD KE GITHUB!
echo   Buka: https://github.com/ridhop-prog/catur-jir/actions
echo   Tunggu sekitar 2 menit, lalu download APK di Artifacts!
echo ============================================================
echo.
pause
exit /b 0

:no_git
echo [ERROR] Git belum terpasang di Windows ini.
echo Download Git di: https://git-scm.com/download/win
echo Lalu install dan jalankan ulang file ini.
echo.
pause
exit /b 1

:push_failed
echo.
echo [GAGAL] Push ke GitHub gagal.
echo Pastikan sudah login akun GitHub ridhop-prog saat popup muncul.
echo.
pause
exit /b 1
