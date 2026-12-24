# RFHackertone

**시험장 무선(RF) 이상징후 탐지 및 감독관 현장 추적 지원 시스템**

![Version](https://img.shields.io/badge/release-v1.1-2563EB?style=flat-square)
![Python](https://img.shields.io/badge/Python-3.12+-3776AB?style=flat-square&logo=python&logoColor=white)
![Kotlin](https://img.shields.io/badge/Android-Kotlin%20%7C%20Compose-7F52FF?style=flat-square&logo=kotlin&logoColor=white)
![FastAPI](https://img.shields.io/badge/Backend-FastAPI%20%7C%20SQLite-009688?style=flat-square&logo=fastapi&logoColor=white)
![React](https://img.shields.io/badge/Dashboard-React%20%7C%20Vite-61DAFB?style=flat-square&logo=react&logoColor=black)
![Hardware](https://img.shields.io/badge/RF%20Hardware-HackRF%20Pro%20%2B%20ESP32--S3-EA580C?style=flat-square)

시험장의 정상 RF(무선 주파수) 환경에서 벗어나는 비인가 무선 활동(핫스팟·광고 OFF 연결 블루투스 등)을 **HackRF Pro 스펙트럼 머신러닝 모델**로 1차 탐지하고, **FastAPI 중앙 서버**를 거쳐 **감독관 Android 앱 + 휴대용 ESP32-S3**의 2단계 현장 다변측량으로 신호원의 추정 위치 범위를 안내하는 End-to-End 시스템입니다.

> [!NOTE]
> **운영 원칙:** 본 시스템은 부정행위나 특정 좌석을 자동 확정하지 않습니다. 감독관이 현장에서 우선 확인할 **이상징후, 유력 대역·채널 힌트, 추정 위치 범위(핵심 원)**만 제공합니다.

---

## 1. 시스템 아키텍처

![시험장 무선 이상징후 감독 지원 시스템 아키텍처](docs/assets/architecture.jpg)

### v1.1 실시간 End-to-End 통합 파이프라인 (`main` 기준 전체 연동 완료)

위 설계도에서 점선으로 표시되었던 **ESP32-S3 USB 실시간 연동**과 **HackRF Pro 실시간 감시·서버 인증**까지 현재 `main` 브랜치에 모두 통합되어 동작합니다.

```mermaid
flowchart LR
    H["HackRF Pro (SDR)"] --> M["Windows Monitor (84-Bin ML + 3-NN)"]
    M -->|"Bearer Auth / Predictions"| S["FastAPI Server + SQLite"]
    S -->|"SSE / Snapshot"| W["React Web Dashboard"]
    S -->|"SSE / Snapshot + Auth"| A["Android Proctor App"]
    E["ESP32-S3 USB (Firmware 5)"] -->|"2.4GHz / BLE RSSI"| A
    A -->|"Desk Recognition (AR/Photo)"| L["Classroom Seat Map & Circle Localization"]
    A -->|"Review & Room Layout Sync"| S
```

| 계층 | 주요 구성 요소 | 핵심 기능 |
|---|---|---|
| **1단계 광역 감지** | `HackRF Pro` + `model/hackrf_spectrum` (`RFHackertone_Monitor_V1.exe`) | 2.4 GHz 84-Bin 스펙트럼(`p95` + `occupancy_6db`) 정상 기준선 학습(2분, 85백분위수 강건 임계값), 이상 탐지·채널 추론, 3-NN 실내외 판별 토글, 좀비 프로세스 자동 정리 |
| **중앙 서버 · 웹** | `backend/` (`FastAPI` + `SQLite`) + `dashboard/` (`React` + `Vite`) | 모델 예측 이벤트 수집·상태 전이, SSE 실시간 스트림, ID/PW 기반 로그인 및 Bearer 토큰 인증, 강의실 구조도 공유, 보조 웹 대시보드 |
| **2단계 현장 추적** | `app/` (`Kotlin` + `Compose`) + `firmware/hotspot_alarm` (`ESP32-S3` Firmware 5) | AR/사진 기반 책상 자동 인식(ONNX), 교내 공용 Wi-Fi 자동 제외 및 시험 전 AP 등록, 경고 대역 자동 채널 락온, 6지점 이동 측정 기반 원형 위치추정(`DeskLocator` / `DeviceLocator`) |

---

## 2. 실측 검증 성과

### ① HackRF Pro 84-Bin 스펙트럼 이상 탐지 (총 10세션 · 51분 실측, 데이터 누수 0%)

1차 실측 7세션(`measured-v1`, Idle 핫스팟 42분)에서 확인된 선형 평균 희석 한계를 개선하기 위해 `p95_relative_db` + `occupancy_6db` 특징을 도입하고, 2차 실측 3세션(`measured_v2`, Active 핫스팟 · 광고 OFF 연결 블루투스)을 추가 평가했습니다. ([상세 보고서: A10_EVALUATION_REPORT.md](model/hackrf_spectrum/A10_EVALUATION_REPORT.md))

| 세션 (`measured_v2`) | 시나리오 | 기존 Mean AUROC | **개선 `p95+Occ` ML AUROC** | 정상 오탐 | 탐지 / 지연 | 자동 분류 및 ESP32 채널 힌트 |
|---|---|---:|---:|---:|---|---|
| `corner-active-01` | 구석 Active 핫스팟 | 0.625 | **1.000** | **0건** | **탐지 (20초)** | `NARROWBAND_WIFI_CANDIDATE` → **`CH 6` (83.4%)** |
| `middle-active-01` | 중앙 Active 핫스팟 | 0.625 | **0.917** | **0건** | **탐지 (20초)** | `NARROWBAND_WIFI_CANDIDATE` → **`CH 7` (±1ch)** |
| `back-BLE-01` | 뒷자리 광고 OFF 블루투스 | 0.917 | **0.875** | **0건** | **탐지 (20초)** | `WIDEBAND_FHSS_CANDIDATE` (비-Wi-Fi 광대역 분리) |

<details>
<summary><b>📊 실측 평가 차트 보기 (10세션 성능 진화 & 구석 Active 시계열 분리)</b></summary>

![10세션 성능 진화 비교](model/hackrf_spectrum/reports/charts/a10_evolution_v1_to_v2.svg)
![구석 Active 핫스팟 시계열 분리](model/hackrf_spectrum/reports/charts/corner_active_timeline.svg)

</details>

### ② ESP32-S3 + Android 다변측량 원형 위치추정 (`:scan` + `SurveyTest` 58개 단위 테스트 통과)

근거리 지점 반발 편향을 제거(`HEIGHT_GAP_M = 0.8`, `STANDING_ERROR_M = 0.2`)하고 원거리 다중경로 약신호 가중치를 완화해 핵심 원 반경 상한(`1.6 m`) 내에서 일관된 위치 추정을 달성했습니다.

| 검증 스위트 | 측정 조건 (합성 다중경로 벤치마크) | 오차 중앙값 | 핵심 지표 |
|---|---|---:|---|
| `DeskLocatorTest` | 흔들림 3.0 dB · 고른 6곳 | **0.9 m** | 3순위 안 **79%** / 6순위 안 **93%** |
| `DeskLocatorTest` | 흔들림 3.0 dB · 고른 6곳 + 후보 옆 3곳 | **0.3 m** | 정확한 책상 **69%** / 3순위 안 **90%** |
| `DeviceLocatorTest` | 흔들림 5.0 dB · 지점 6곳 | **1.1 m** | 95% 신뢰 타원 실제 포함률 **96%** |
| `DeviceLocatorTest` | 흔들림 5.0 dB · 지점 9곳 | **0.9 m** | 95% 신뢰 타원 실제 포함률 **95%** |

### ③ 정직한 기술 범위 및 한계

- **5 GHz / LTE / 클래식 블루투스 직접 스캔:** 휴대용 ESP32-S3는 2.4 GHz Wi-Fi · BLE만 수신하므로, HackRF Pro가 5 GHz·LTE·광대역 이상을 알리면 앱이 감독관에게 현장 직접 확인을 안내합니다.
- **단일 고정 수신기의 실내외 분리:** 단일 위치의 세기만으로는 복도 신호가 실내 구석보다 강할 수 있어, 1단계 HackRF 감지는 알림·채널 힌트를 담당하고 2단계 휴대 측정 + 감독관 확인으로 완결합니다.

---

## 3. 저장소 구조

```text
RFHackertone/
├── app/                     # Android 감독관 앱 (Kotlin/Compose) — mobile, scan, hotspot 모듈
├── backend/                 # 중앙 서버 (FastAPI + SQLite + ID/PW Bearer 인증 + SSE)
├── dashboard/               # 감독관 보조 웹 대시보드 (React + Vite + TypeScript)
├── firmware/hotspot_alarm/  # ESP32-S3 실시간 2.4GHz/BLE 스캐너 (Firmware 5)
├── model/
│   ├── hackrf_spectrum/     # HackRF Pro 84-Bin ML, Windows Monitor GUI, 실측 v2 및 보고서
│   └── hotspot/             # 1차 실측 데이터(measured-v1) 및 베이스라인 비교 실험
├── location/                # 3-NN 실내외 판정·위치추정 벤치마크 및 검증 스크립트
├── src/rfhackertone/        # 공용 Python 모델·위치추정 패키지
├── contracts/               # 모듈 간 JSON Schema 계약 및 샘플 페이로드
├── docs/                    # 시스템 명세, 역할 문서(A~E), 아키텍처 자산
└── tests/                   # 모델 파이프라인·상태기계·임계값 단위 테스트
```

---

## 4. 빠른 실행 및 검증

### 로컬 End-to-End 리플레이 실행

```bash
python3 -m venv .venv
.venv/bin/python -m pip install -e ".[lstm,dev]" -e "./backend[dev]"

# 1) 중앙 서버 실행 (모델 이벤트 수신 모드)
RF_EVENT_SOURCE=model .venv/bin/python -m rf_backend --port 8000

# 2) 실측 HackRF Pro 세션을 서버로 실시간 재생
.venv/bin/python model/hackrf_spectrum/replay_to_backend.py \
  --zip model/hackrf_spectrum/measured_v2/hackrf_20261223T173951Z-60fb4e_corner-active-01_2.4g_active_hotspot.zip \
  --url http://127.0.0.1:8000 --interval 0.5 --end-session

# 3) Android 앱 설치 및 USB 포트 포워딩 (선택)
gradle -p app :mobile:installDebug
adb reverse tcp:8000 tcp:8000
```

<details>
<summary><b>🛠 배포 빌드 안내 (Windows PE / Android APK / 웹 대시보드 / ESP32-S3)</b></summary>

- **Windows 실시간 감시 프로그램 (`RFHackertone_Monitor_V1.exe`):** `model/hackrf_spectrum/build_exe.cmd`로 패키징합니다. 실시간 수신에는 HackRF Pro 드라이버와 `hackrf_sweep.exe`가 필요합니다. ([실내외 판정 조건](location/README.md))
- **Android 감독관 앱 (Android 8+ ARM64):** 카메라 기반 책상 자동 인식을 포함하려면 [app/README.md](app/README.md) 안내에 따라 ONNX 모델(`dfine_s_obj365.onnx`)을 `app/mobile/src/main/assets/`에 배치한 뒤 `:mobile:assembleRelease`로 빌드합니다. (모델 없이도 수동 구조도 편집 및 RF 측정 기능 모두 동작)
- **ESP32-S3 펌웨어:** `firmware/hotspot_alarm/hotspot_alarm.ino` (Firmware 5, Arduino-ESP32 4.0 호환)를 플래시한 뒤 감독관 폰 USB-C로 연결합니다.
- **웹 대시보드:** `dashboard/`에서 `VITE_DATA_SOURCE=api npm run build` 실행 시 서버가 `dashboard/dist`를 자동 서빙합니다. ([dashboard/README.md](dashboard/README.md))

</details>

### 모듈별 자동화 테스트

```bash
# Python 모델 · 스펙트럼 · 위치추정 테스트
.venv/bin/python -m pytest -q tests model location

# FastAPI 백엔드 · 인증 · SSE 통합 테스트
(cd backend && ../.venv/bin/python -m pytest -q)

# Android 위치추정(:scan) · 앱(:mobile) · 수집기(:hotspot) 단위 테스트
gradle -p app :scan:testDebugUnitTest :mobile:testDebugUnitTest :hotspot:testDebugUnitTest

# React 웹 대시보드 빌드 및 테스트
(cd dashboard && npm ci && npm run build && npm test)
```

---

## 5. 팀원 (Contributors) 및 계약 기반 AI/SW 협업 체계

5개 도메인(A~E)을 **JSON Schema 계약(`contracts/`)**과 **역할별 문서(`docs/roles/`)**로 분리해 병렬 개발·통합 검증을 수행했습니다.

| 역할 | 팀원 | 담당 영역 | 상세 문서 |
|---|---|---|---|
| **A** | [@minjinkun](https://github.com/minjinkun) | HackRF 스펙트럼 이상치 모델, 점수 보정, 탐지 상태기계, 통합 관리 | [A_MODEL.md](docs/roles/A_MODEL.md) |
| **B** | [@eriwa0313](https://github.com/eriwa0313) | 카메라·AR 책상 인식, 교실 구조도·이동경로 생성, FastAPI 백엔드·DB·인증 | [B_BACKEND.md](docs/roles/B_BACKEND.md) |
| **C** | [MarryJane](https://github.com/1byteis8bit) | RF 실측 데이터 수집, 윈도우 생성, 스펙트럼 특징 전처리·실내외 판별 | [C_DATA.md](docs/roles/C_DATA.md) |
| **D** | [@malrang-me](https://github.com/malrang-me) | 감독관 Android 앱 UI(`ui_v4`), 구조도 편집·동선 표시, 웹 대시보드 | [D_PRODUCT_UI.md](docs/roles/D_PRODUCT_UI.md) |
| **E** | [KimMinSeok](https://github.com/will060623) | ESP32-S3 펌웨어, RSSI 다변측량 원형 위치추정·현장 추적 | [E_LOCATION.md](docs/roles/E_LOCATION.md) |

- **모듈 간 공식 계약:** [C → A 입력 계약](docs/MODEL_INPUT_CONTRACT.md) · [B → D 서버/스트림 계약](docs/CONTRACTS.md) · [C·A·B → E → D 위치추정 설계](docs/LOCATION_DESIGN.md) · [기계 판독 스키마](contracts)
- **팀 작업 관리 및 AI 에이전트 협업 규약:** [docs/TEAM.md](docs/TEAM.md) · [TASKS.md](TASKS.md) · [AGENTS.md](AGENTS.md) · [CONTRACT_CHANGE.md](CONTRACT_CHANGE.md)

---

## 6. 시연 영상

[![시연 미리보기. 누르면 전체 영상이 열립니다](docs/demo/preview.gif)](https://cdn.jsdelivr.net/gh/minjinkun/RFHackertone@65718fb/docs/demo/demo.mp4)

**[전체 영상 보기 (1분 54초)](https://cdn.jsdelivr.net/gh/minjinkun/RFHackertone@65718fb/docs/demo/demo.mp4)** · [영상 파일 폴더 (1080p)](demo-video) · 실제 강의실(광개토관 204호)에서 촬영

평소 전파 측정 → 강의실 구조 만들기 → 이상 신호 발견 → 한 바퀴 순회 → 의심 위치 좁히기 → ESP32로 찾기

> 순회와 위치 장면의 앱 화면은 시뮬레이션이며, 영상에도 표시했습니다.
