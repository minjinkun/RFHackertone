@echo off
chcp 65001 >nul
setlocal
cd /d "%~dp0"

set "B_URL=%~1"
if "%B_URL%"=="" (
  set /p "B_URL=B 백엔드 주소 (기본 http://127.0.0.1:8000) > "
)
if "%B_URL%"=="" set "B_URL=http://127.0.0.1:8000"

echo.
echo [HackRF Pro 실시간 이상 탐지 -> B 서버 -> 감독관 폰(ESP32) 자동 대역 전환]
echo 서버: %B_URL%
echo 초반 6창(60초) 정상 기준선 학습 후 실시간 감시를 시작합니다. (중단: Ctrl+C)
echo.
python "..\live_to_backend.py" --url "%B_URL%" --window 10 --baseline-windows 6 --end-session
pause
