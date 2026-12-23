@echo off
chcp 65001 >nul
setlocal
cd /d "%~dp0"

echo ============================================================
echo   RFHackertone_Monitor.exe (Windows PE) 단일 실행파일 빌더
echo ============================================================

python -m PyInstaller --version >nul 2>&1
if errorlevel 1 (
  echo [1/3] PyInstaller 설치 중...
  python -m pip install pyinstaller
)

set "BIN_DIR="
if exist "collector\bin\hackrf_sweep.exe" set "BIN_DIR=collector\bin"
if "%BIN_DIR%"=="" if exist "%USERPROFILE%\Downloads\RF_Measure\bin\hackrf_sweep.exe" set "BIN_DIR=%USERPROFILE%\Downloads\RF_Measure\bin"

set "ADD_BIN="
if not "%BIN_DIR%"=="" (
  echo [정보] HackRF 바이너리 번들 포함: %BIN_DIR%
  set ADD_BIN=--add-data "%BIN_DIR%;bin"
) else (
  echo [주의] hackrf_sweep.exe를 찾지 못해 실행 시 자동 탐색 모드로 빌드합니다.
)

set "ADD_SERVER="
if exist "server.txt" (
  echo [정보] 로컬 server.txt를 PE 내부에 내장합니다 (무입력 자동 연결).
  set "ADD_SERVER=--add-data server.txt;."
) else (
  echo [안내] server.txt가 없습니다. 서버 주소 무입력 자동 연결을 원하면
  echo        이 폴더의 server.txt 첫 줄에 서버 URL을 적고 다시 빌드하세요. 토큰은 선택 사항입니다.
)

echo.
echo [2/3] PyInstaller 단일 PE(.exe) 빌드 시작...
python -m PyInstaller ^
  --noconfirm ^
  --clean ^
  --onefile ^
  --windowed ^
  --name RFHackertone_Monitor ^
  --paths . ^
  --paths collector ^
  --paths "..\..\src" ^
  --add-data "measured_v2;measured_v2" ^
  %ADD_BIN% ^
  %ADD_SERVER% ^
  desktop_app.py

if errorlevel 1 (
  echo [오류] 빌드 실패. 위 로그를 확인하세요.
  pause
  exit /b 1
)

echo.
echo [3/3] 빌드 완료!
echo   생성 파일: %cd%\dist\RFHackertone_Monitor.exe
echo   이제 노트북에 HackRF Pro를 C-to-C로 꽂고 RFHackertone_Monitor.exe만 더블클릭하면 됩니다!
pause
