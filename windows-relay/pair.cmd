@echo off
setlocal
cd /d "%~dp0"
if not exist "bin\MuseHandRelay.exe" (
  powershell.exe -NoProfile -File ".\build.ps1" -Test
  if errorlevel 1 goto failed
)
choice /C 12 /M "1 USB (ADB)   2 Wireless LAN (no ADB)"
if errorlevel 3 goto failed
if errorlevel 2 goto lan
echo Connect one USB phone. Enable Bluetooth. Enter the SDK token only on Android.
"bin\MuseHandRelay.exe" --pair-flag
if errorlevel 1 goto failed
pause
exit /b 0
:lan
"bin\MuseHandRelay.exe" --lan
if errorlevel 1 goto failed
pause
exit /b 0
:failed
echo Check README.md for build and pairing instructions.
pause
exit /b 1
