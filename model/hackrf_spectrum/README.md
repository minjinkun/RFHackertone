# HackRF Pro 84-Bin Spectral ML & Channel Cueing (`model/hackrf_spectrum`)

고정 **HackRF Pro**의 2.4 GHz 84빈(1 MHz 단위, 2400~2484 MHz) 스펙트럼에서 **`p95_relative_db` + `occupancy_6db` 다변량 ML**로 이상 신호를 탐지하고, 유력 Wi-Fi 채널 번호와 확률 분포(`channel_probs`)를 E의 휴대 추적 모듈에 전달하는 모델·벤치마크 패키지다. *(ESP32-S3 펌웨어·휴대 추적 구현은 E 역할로 분리)*

## 구성

- `hackrf_cue_model.py`: 정상 기준선 학습(`SpectralCueDetector`), `p95 + occupancy_6db` + PCA 잔차 기반 이상 탐지, `NARROWBAND_WIFI_CANDIDATE` / `WIDEBAND_FHSS_CANDIDATE` 분류, 채널 확률 추론 및 SVG 리포트 생성기
- `replay_to_backend.py`: 실측 HackRF v2 ZIP을 B 백엔드(`/internal/v1/session`, `/internal/v1/predictions`, `/internal/v1/messages`)로 실시간 재생하는 A→B 연동 어댑터
- `A10_EVALUATION_REPORT.md`: 1차 7세션(Idle) + 2차 3세션(Active·광고 OFF 블루투스) 총 10세션 통합 실측 평가 보고서
- `test_hackrf_cue.py`, `test_hackrf_replay.py`: 실측 v2 회귀 테스트 및 B FastAPI 실서버 계약 E2E 테스트
- `collector/`: HackRF Pro 단독 Windows 수집 스크립트 (`measure_hackrf.py`, `03_HACKRF_CHECK.cmd`, `04_HACKRF_START.cmd`)
- `measured_v2/`: 실측 v2 세션 ZIP 3종 + `SHA256SUMS` (`middle-active-01`, `corner-active-01`, `back-BLE-01`)
- `reports/`: 벤치마크 요약(`REPORT.md`, `v2_results.json`) 및 발표용 SVG 그래프(`charts/*.svg`)

## 실행 및 검증

```bash
python3 model/hackrf_spectrum/hackrf_cue_model.py \
  --v2-dir model/hackrf_spectrum/measured_v2 \
  --out model/hackrf_spectrum/reports

pytest -v model/hackrf_spectrum/test_hackrf_cue.py
```

## E 모듈 전달 인터페이스 (채널 힌트)

`SpectralCueDetector.score_window()`는 각 10초 창마다 `CueResult`를 반환한다:
- `is_alert`: 2연속 임계값 초과 여부
- `signal_class`: `NORMAL` | `NARROWBAND_WIFI_CANDIDATE` | `WIDEBAND_FHSS_CANDIDATE`
- `top_channel` / `top_channel_prob` / `channel_probs`: 2.4 GHz 1~13채널 확률 분포 (E가 휴대 수신기 채널 락온에 사용)

## 실측 성능 그래프

![10세션 A10 진화 비교](reports/charts/a10_evolution_v1_to_v2.svg)

![v2 AUROC 비교](reports/charts/v2_auroc_comparison.svg)

![구석 Active 시계열](reports/charts/corner_active_timeline.svg)
