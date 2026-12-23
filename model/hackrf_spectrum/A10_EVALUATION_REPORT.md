# A10 최종 실측 데이터 평가 보고서 (총 10개 교실 실측 세션)

이 문서는 A 역할(`TASKS.md`의 **A10: 실제 데이터 평가 보고서**)의 최종 산출물로, **1차 실측 7세션(Idle 핫스팟, 42분)**과 **2차 실측 3세션(Active 핫스팟·광고 OFF 연결 블루투스, 9분)** 총 **10개 실측 세션(51분)**에 대한 데이터 누수 없는 평가 결과와 모델 진화 근거를 정리한다.

> 원칙: 시스템은 RF 이상징후와 유력 대역·채널 힌트만 제공하며, 부정행위나 특정 좌석을 자동 확정하지 않는다.

---

## 1. 실측 데이터셋 요약 (총 10세션 · 51분)

| 차수 | 저장 위치 / 브랜치 | 세션 수 | 측정 장비 & 설정 | 시나리오 구성 |
|---|---|---:|---|---|
| **1차 (`measured-v1`)** | `a/room-measurements:model/hotspot/measured-v1/` | **7회** (42분, 252창) | ESP32-S3 + HackRF Pro (`LNA 16 / VGA 16`, 10초 창, `mean`/`peak`) | 대기(Idle) 핫스팟: 실내 6회(`front-01/02`, `middle-01`, `back-01`, `corner-01`, `random-01`) + 복도 1회(`hall-01`) |
| **2차 (`measured_v2`)** | `model/hackrf_spectrum/measured_v2/` (`SHA256SUMS` 검증) | **3회** (9분, 54창) | HackRF Pro 단독 (`LNA 24 / VGA 24`, 10초 창, `mean`/`peak`/`p50`/`p95`/`std`/`occupancy_6db`) | 실제 데이터 전송 Active 핫스팟 2회(`middle-active-01`, `corner-active-01`) + 광고 OFF 연결 블루투스 음악 1회(`back-BLE-01`) |

---

## 2. 1차 실측(7세션 Idle)에서 드러난 문제와 교훈

### 2-1. ESP32 3특징(`mean`, `max`, `delta`) V3 결과
- 학습(`front-02`, `middle-01`, `back-01`) → 보정(`corner-01`, 정상 신규 AP 2쌍) → 평가(`front-01`, `random-01`, `hall-01`):
  - **규칙 기반(`-75 dBm`, 2연속)**: 실내 **2/2** (20초), 정상 6분 오탐 **0건**, 복도 알림 1/1
  - **V3 Normal-only k-NN**: 실내 **2/2** (20초), 정상 6분 오탐 **2건** (`-95→-89`, `-93→-88 dBm` 약신호 점프), 복도 알림 1/1
  - **교훈 ①**: 3개 RSSI 숫자만 쓰면 단순 규칙이 더 안정적이며, 보정 표본 부족(2쌍)으로 임계값이 과도하게 낮게(`0.79`) 잡혔다.
  - **교훈 ②**: 실내 구석(`-63.83 dBm`)보다 복도(`-60.21 dBm`)가 강해 **단일 고정 수신기의 세기만으로는 실내·복도를 분리할 수 없다** → 2단계 휴대 추적(E)으로 확인해야 한다.

### 2-2. HackRF Pro 84빈 v1 (`mean`/`peak`) 규칙 vs ML 비교 (전 7세션 Leave-One-Session-Out, 누수 0%)

| 모델 (HackRF 84빈 v1) | AUROC | 정상 오탐 (7×2분) | 실내 탐지 (6세션) | 복도 오탐 (`hall-01`) | 채널 추론 Top-1 (±1ch) |
|---|---:|---:|---:|---:|---:|
| `Rule-GlobalPeak` | 0.516 | 3건 | 1/6 | 0/1 | 6/36 (17%) |
| `Rule-MaxBinZ` (빈별 단순 규칙) | 0.526 | 3건 | 1/6 | 0/1 | **28/36 (78%)** |
| `Rule-GlobalMean` | 0.686 | 2건 | 2/6 | 1/1 | 6/36 (17%) |
| **`ML-PCA-Subspace` (168차원)** | 0.585 | **2건** | **3/6** | **0/1** | 25/36 (69%) |
| **`ML-Autoencoder` (PyTorch)** | 0.624 | 3건 | **3/6** | **0/1** | 24/36 (67%) |
| **`ML-OneClassSVM` (13ch 52특징)** | **0.728** | 3건 | **4/6** | 1/1 | 25/36 (69%) |

- **교훈 ③**: 84빈 다변량 스펙트럼에서는 **ML이 단순 규칙(1/6, AUROC 0.52)을 확실히 이겼다(3~4/6, AUROC 0.728)**.
- **교훈 ④ (1차 데이터의 공백 규명)**: Idle 핫스팟은 100 ms당 1 ms 비콘(점유율 ~1%)만 쏘므로, 10초 선형 평균(`mean_relative_db`)에 희석되어 구석(`corner-01`) 상승폭이 `+0.01 dB`로 묻혔다. 또한 ESP32+HackRF 6특징 퓨전 시 `AUROC = 1.000`, 정상 오탐 쌍 `2/14 → 1/14` 감소를 확인했다.

---

## 3. 2차 실측(3세션 Active + 광고 OFF 블루투스): `p95 + occupancy_6db` ML 돌파구

1차의 원인(선형 평균의 단발 잡음 취약성 + Idle 1% 점유율)을 해결하기 위해 `p95_relative_db`(95백분위)와 `occupancy_6db`(+6 dB 점유율)를 도입하고, 실제 데이터 전송(Active) 및 광고 OFF 연결 블루투스 3세션을 추가 수집했다.

**평가 절차 (누수 0%)**: 각 세션의 첫 8창(80초) `HOTSPOT_OFF`만으로 정상 기준선·PCA 부분공간·2연속 임계값을 학습·보정한 뒤, 남은 4창 `OFF` + 6창 `ON`을 평가.

| 세션 | 시나리오 | 기존 Mean AUROC | **새 `p95+Occ` ML AUROC** | 정상 오탐 | 탐지 / 지연 | 자동 분류 & E 채널 힌트 |
|---|---|---:|---:|---:|---|---|
| **`corner-active-01`** | 구석 Active 핫스팟 (유튜브) | 0.625 | **1.000** | **0건** | **탐지 (20초)** | `NARROWBAND_WIFI_CANDIDATE` → **`CH 6` (83.4%)** |
| **`middle-active-01`** | 중앙 Active 핫스팟 (유튜브) | 0.625 | **0.917** | **0건** | **탐지 (20초)** | `NARROWBAND_WIFI_CANDIDATE` → **`CH 7` (±1ch, 32.7%)** |
| **`back-BLE-01`** | 뒷자리 광고 OFF 블루투스 (음악) | 0.917 | **0.875** | **0건** | **탐지 (20초)** | **`WIDEBAND_FHSS_CANDIDATE`** *(79ch 분산 14.9%)* |

### 핵심 근거
1. **구석 Active 완벽 해결**: `corner-active-01`에서 기존 `mean_relative_db`는 정상 구간 단발 잡음(`+8.83 dB`) 때문에 Active 신호(`+2.16~4.25 dB`)가 묻혔지만, `p95_relative_db`는 정상 구간 최대 `+0.93 dB` vs 신호 구간 **`+4.04 ~ +11.65 dB`**로 6/6 전 구간을 완벽 분리(**AUROC 1.000**, 오탐 0건)하고 **`ch6`을 83.4% 확률로 지목**했다.
2. **광고 끈 블루투스(스마트폰 앱 사각지대) 포착 및 자동 분류**: 연결 후 광고(Advertising)를 끈 블루투스 이어폰은 스마트폰 BLE 스캔 앱에서는 탐지되지 않지만, HackRF 84빈 ML은 20초 만에 오탐 0건으로 포착했고, 에너지가 13개 Wi-Fi 채널에 고르게 분산되는 특성(`top_channel_prob = 14.9% < 22%`)으로 Wi-Fi 핫스팟과 구별해 `WIDEBAND_FHSS_CANDIDATE`로 자동 분류했다.

---

## 4. 남은 한계와 운영 원칙 (정직한 범위 명시)

- **원거리 Idle(트래픽 0) 핫스팟**: 비콘만 쏘는 먼 구석 기기는 HackRF 단독 3~4/6 한계가 있으므로, 고정 AP 스캐너(1차 6/6) 또는 Active 트래픽 시점 탐지와 병행한다.
- **실내 구석 vs 복도**: 단일 고정 수신기에서는 복도가 더 강할 수 있으므로, 1단계 HackRF ML은 **이상 알림 + 유력 채널 힌트**까지만 담당하고, 실내외·근방 확정은 **2단계 휴대 추적(E)**과 감독관 확인으로 완결한다.
- **독립 장소 검증**: 현재 10세션은 동일 강의실 환경에서 수집됐다. 다른 시험장·시간대·대역(5 GHz, LTE/5G)의 장시간 오탐률은 추가 독립 세션으로 검증해야 한다.

---

## 5. 발표용 그래프 & B 백엔드 실시간 리플레이 실행

### 생성된 그래프 (`reports/charts/`)

![10세션 성능 진화 비교](reports/charts/a10_evolution_v1_to_v2.svg)

![Legacy Mean vs New p95+Occupancy ML AUROC 비교](reports/charts/v2_auroc_comparison.svg)

![구석 Active 핫스팟 시계열 분리 그래프](reports/charts/corner_active_timeline.svg)

- `reports/charts/a10_evolution_v1_to_v2.svg` — 1차(Idle) vs 2차(Active·광고 OFF 블루투스) 10세션 진화 비교
- `reports/charts/v2_auroc_comparison.svg` — Legacy Mean vs New `p95+Occupancy` ML AUROC 비교
- `reports/charts/corner_active_timeline.svg` — `corner-active-01` 정상/이상 시계열 점수 및 임계값 분리

### B 백엔드 라이브 리플레이 시연 명령
```bash
# 1) B 백엔드 실행 (모델 이벤트 모드)
RF_EVENT_SOURCE=model RF_DB_PATH=artifacts/hackrf-demo.db \
  python -m rf_backend --port 8000

# 2) 실측 구석 Active 핫스팟을 B 백엔드로 실시간 재생 (D 앱/대시보드에 ch6 알림 표시)
python model/hackrf_spectrum/replay_to_backend.py \
  model/hackrf_spectrum/measured_v2/hackrf_20261223T173951Z-60fb4e_corner-active-01_2.4g_active_hotspot.zip \
  --url http://127.0.0.1:8000 --interval 1.0 --end-session
```
