# RFHackertone

시험장의 정상 RF 환경과 다른 무선 활동을 찾는 모델과, 탐지 이벤트를 확인·추적하는 감독관용 애플리케이션을 설계하는 해커톤 프로젝트다. 시스템은 부정행위를 확정하지 않는다. 감독관이 확인할 이상징후와 위치 범위를 제공한다.

## V1.0 실행 안내

HackRF Pro → Windows 감시 프로그램 → 서버 → 감독관 Android 앱 순서로 연결한다. 서버를 아래와 같이 `RF_EVENT_SOURCE=model`로 실행하고 Windows와 앱에 같은 서버 주소를 입력한다.

- **Windows x64**에서 `RFHackertone_Monitor.exe`를 실행한다. 실시간 수신에는 HackRF Pro용 `hackrf_sweep.exe`와 DLL이 필요하다. [설치와 실내외 판정 조건](location/README.md)을 확인한다.
- **Android 8 이상 ARM64**용 발표 APK는 프로젝트 설정에 따라 디버그 키로 서명한다. 배포본에서 좌석의 줄과 칸을 직접 지정할 수 있다. 카메라로 책상을 인식하려면 [앱 빌드 안내](app/README.md)에 따라 별도 ONNX 모델을 넣고 빌드한다.
- **웹 대시보드**의 배포용 빌드는 `dashboard`에서 `VITE_DATA_SOURCE=api npm run build`로 만든다. 서버는 기본적으로 `dashboard/dist`를 제공한다. 다른 위치에 압축을 풀었다면 `RF_DASHBOARD_DIR`에 `index.html`이 들어 있는 폴더를 지정한다.

## 5인 역할

| 역할 | 담당 |
|---|---|
| A | 이상치 모델, 점수 보정, 탐지 상태 |
| B | 사진 촬영·책상 인식, 시험실 구조도 생성, 감독관 이동 경로 계산, 백엔드·DB 유지 |
| C | RF 데이터 수집, 윈도우 생성, 특징 전처리 |
| D | 감독관 앱 UI 전체, 구조도 편집·동선 표시, 발표용 애니메이션 |
| E | RSSI 다변측량 기반 RF 신호원 위치추정·추적 |

세부 경계와 인수인계는 [`docs/TEAM.md`](docs/TEAM.md)에 정리돼 있다.

## 전체 실행

모델이 낸 경고가 서버를 거쳐 감독관 앱에 뜨기까지 한 번에 확인하는 순서다. 저장소 루트에서 실행한다. 윈도우는 `.venv/bin/` 대신 `.venv/Scripts/`를 쓴다.

```bash
python3 -m venv .venv
.venv/bin/python -m pip install -e ".[lstm,dev]" -e "./backend[dev]"

# 1. 서버. A의 이벤트를 받으려면 RF_EVENT_SOURCE=model이 필요하다.
RF_EVENT_SOURCE=model .venv/bin/python -m rf_backend --port 8000

# 2. 다른 터미널에서 실측 HackRF Pro 스펙트럼 세션을 B 서버로 재생한다.
.venv/bin/python model/hackrf_spectrum/replay_to_backend.py \
  --zip model/hackrf_spectrum/measured_v2/hackrf_20261223T173951Z-60fb4e_corner-active-01_2.4g_active_hotspot.zip \
  --url http://127.0.0.1:8000 --interval 0.5 --end-session

# 3. 앱을 휴대폰에 설치하고 USB로 서버에 잇는다. 앱의 서버 주소는 localhost로 넣는다.
gradle -p app :mobile:installDebug
adb reverse tcp:8000 tcp:8000
```

- 앱의 사진 인식에는 저장소에 없는 모델 파일이 필요하다. [앱 README](app/README.md)대로 넣는다. 없어도 구조도를 직접 만들어 나머지 기능을 모두 쓸 수 있다.
- 같은 기록은 서버에 한 번만 보낼 수 있다. 다시 재생하려면 `RF_DB_PATH`로 새 DB를 쓴다.
- 서버가 없으면 앱에서 예시를 재생한다. 웹 대시보드는 [dashboard/README.md](dashboard/README.md)를 본다.
- 앱의 "측정 경로"에서 USB로 꽂은 ESP32를 들고 여섯 곳에 5초씩 멈춰 서면, 고른 대역(2.4GHz 또는 BLE)에서 들리는 기기 모두의 위치를 구조도에 한꺼번에 그린다. 찾는 것은 특정 와이파이가 아니라 등록하지 않은 신호다. 시험 전에 "신호 감시"에서 주변 공유기를 등록해 뺀다. HackRF가 대역과 채널을 알려 주면 보드가 저절로 맞추고, 위치를 재는 동안에는 모든 채널을 듣는다. 시험 전에 점검해 두면 새로 나타난 핫스팟이 먼저 나온다. 자리를 모르는 경고에서 "위치 찾기"를 누르면 경고의 대역(`wifi-2g`, `ble`)에 맞춰 보드의 대역을 바꾸고 바로 재기 시작한다. `lte`와 5GHz는 보드가 듣지 못해 직접 둘러보라고 알린다. 보드에는 `firmware/hotspot_alarm` 펌웨어 5가 필요하고(4도 되지만 등록한 것이 대역을 바꿀 때 사라진다), 5GHz와 클래식 블루투스는 듣지 못한다

시험은 부분별로 돌린다.

```bash
.venv/bin/python -m pytest -q tests model location
(cd backend && ../.venv/bin/python -m pytest -q)
gradle -p app :mobile:testDebugUnitTest :scan:testDebugUnitTest :hotspot:testDebugUnitTest
(cd dashboard && npm ci && npm run build && npm test)
```

새 작업은 `main`에서 브랜치를 만들어 시작한다.

## AI 에이전트로 시작하기

저장소를 연 뒤 자신의 역할을 정확히 알려준다.

```text
난 A 역할이야. AGENTS.md와 A 역할 문서를 읽고 다음 미완료 작업을 진행해줘.
난 B 역할이야. AGENTS.md와 B 역할 문서를 읽고 기존 촬영·인식 코드를 이어받아 B9부터 진행해줘.
난 C 역할이야. AGENTS.md와 C 역할 문서를 읽고 다음 미완료 작업을 진행해줘.
난 D 역할이야. AGENTS.md와 D 역할 문서를 읽고 D9부터 촬영 화면, 구조도 편집과 경로 표시를 연결해줘.
난 E 역할이야. AGENTS.md와 E 역할 문서를 읽고 다음 미완료 작업을 진행해줘.
```

에이전트는 `TASKS.md`에서 해당 역할의 작업만 선택한다. 공유 계약 변경이 필요하면 생산자와 소비자에게 미치는 영향을 먼저 기록한다.

## 역할 문서

- [A: 모델 및 탐지 정책](docs/roles/A_MODEL.md)
- [B: 촬영, 구조도, 감독관 경로 및 백엔드](docs/roles/B_BACKEND.md)
- [C: RF 데이터 수집 및 전처리](docs/roles/C_DATA.md)
- [D: 감독관 앱 UI 및 설명 애니메이션](docs/roles/D_PRODUCT_UI.md)
- [E: RF 위치추정 및 추적](docs/roles/E_LOCATION.md)

## 주요 계약

- C → A: [`docs/MODEL_INPUT_CONTRACT.md`](docs/MODEL_INPUT_CONTRACT.md)
- B → D: [`docs/CONTRACTS.md`](docs/CONTRACTS.md)
- C·A·B → E → D: [`docs/LOCATION_DESIGN.md`](docs/LOCATION_DESIGN.md)
- 기계 판독 스키마: [`contracts/`](contracts)

## A 개발 명령

[**HackRF Pro 스펙트럼 ML & ESP32 채널 큐잉**](model/hackrf_spectrum/README.md)과 [**A10 10세션 통합 평가 보고서**](model/hackrf_spectrum/A10_EVALUATION_REPORT.md)에서 실측 스펙트럼 기반 이상 탐지, 채널 지목, B 대시보드 재생을 실행할 수 있다.

규칙 기반 탐지와 ML을 비교하려면 설치 후 `rf-model benchmark --demo`를 실행한다. [실험 방법과 합성 데이터 그래프](docs/BENCHMARK.md)에서 실측 파일로 실행하는 방법도 확인할 수 있다.

B 서버와 연동하려면 [A 모델에서 B 서버로 이벤트 보내기](docs/A_TO_B.md)를 참고한다. 담당자에게 전달할 프롬프트와 파일 재생, 실시간 전송, 통합 테스트 방법을 정리했다.

```bash
python3 -m venv .venv
source .venv/bin/activate
python -m pip install -e ".[dev]"

pytest -q
rf-model evaluate data/dev.jsonl --output artifacts/comparison.json --save-best artifacts/best.joblib
rf-model assess artifacts/best.joblib data/test.jsonl --output artifacts/test.json
rf-model score artifacts/best.joblib data/replay.jsonl
rf-model events artifacts/best.joblib data/replay.jsonl --output artifacts/events.jsonl --end-session
```

데이터 경로는 예시다. C가 수집한 개발용 데이터로 후보를 고른 뒤 이후에 수집한 별도 세션에서 오탐과 탐지율을 확인한다. 추천 후보가 없으면 `--save-best`는 종료 코드 2를 반환하고 기존 파일을 그대로 둔다. 이 경우 다음 명령을 실행하지 않는다.

[모델 설계와 실행 방법](docs/MODEL_DESIGN.md)에 입력 구간, 평가 지표, B 연동 방법을 정리했다. 기존 1.0 모델 파일은 재학습해야 한다.
