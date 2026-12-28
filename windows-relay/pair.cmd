@echo off
setlocal
cd /d "%~dp0"
if not exist "bin\MuseHandRelay.exe" (
  powershell.exe -NoProfile -File ".\build.ps1" -Test
  if errorlevel 1 goto failed
)
echo Connect one USB phone. Enable Bluetooth. Enter the SDK token only on Android.
"bin\MuseHandRelay.exe" --pair-flag
if errorlevel 1 goto failed
pause
exit /b 0
:failed
echo Check README.md for build and pairing instructions.
pause
exit /b 1
