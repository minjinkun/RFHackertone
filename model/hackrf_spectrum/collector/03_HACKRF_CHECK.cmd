@echo off
setlocal
chcp 65001 >nul
cd /d "%~dp0"
set "PYTHONUTF8=1"
"%LOCALAPPDATA%\RFMeasure\venv\Scripts\python.exe" -u measure_hackrf.py --check %*
set "rc=%errorlevel%"
if not defined RF_MEASURE_NOPAUSE pause
exit /b %rc%
