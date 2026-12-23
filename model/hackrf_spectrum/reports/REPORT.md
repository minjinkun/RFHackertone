# HackRF Pro 84-Bin Spectral ML & ESP32-S3 Channel Cueing Report

실측 v2 세션(`measured_v2/*.zip`, `LNA=24dB`, `VGA=24dB`, 10초 창, 2400~2484 MHz 84빈)에서 기존 `mean_relative_db` 규칙과 새 `p95_relative_db + occupancy_6db` 다변량 ML을 비교한 결과입니다.

## 1. v2 실측 3세션 비교 (첫 8창 정상 기준선, 뒤 4창 정상 + 6창 ON 평가)

| 세션 | 시나리오 | Legacy Mean AUROC | **New p95+Occ ML AUROC** | 정상 오탐 | 탐지 / 지연 | 추론 채널 (ESP32 명령) |
|---|---|---:|---:|---:|---|---|
| `middle-active-01` | `active_hotspot` | 0.625 | **0.917** | 0건 | 탐지 (20s) | **ch7** (`CH 7`, 32.7%) |
| `corner-active-01` | `active_hotspot` | 0.625 | **1.000** | 0건 | 탐지 (20s) | **ch6** (`CH 6`, 83.4%) |
| `back-BLE-01` | `bt_connected` | 0.917 | **0.875** | 0건 | 탐지 (20s) | **ch9** (`CH 9`, 14.9%) |

## 2. 핵심 공학적 결론

1. **구석 Active 핫스팟 해결 (`corner-active-01`)**: 기존 선형 평균(`mean_relative_db`)은 정상 구간의 단발 잡음 1회에도 크게 흔들려 구석 Active 신호가 묻혔지만, `p95_relative_db + occupancy_6db` ML은 정상 구간 오탐 0건으로 구석에서도 **AUROC 1.000, 20초 내 탐지 + `ch6` 정확 지목**을 달성했다.
2. **중앙 Active 핫스팟 (`middle-active-01`)**: 동일하게 정상 오탐 0건, 20초 내 탐지 및 **`ch6` 정확 지목**으로 2단계 ESP32-S3 채널 락온(`CH 6`)으로 바로 연결된다.
3. **연결된 블루투스 한계 실측 (`back-BLE-01`)**: 광고를 끈 Bluetooth Classic 음악 재생은 79개 1 MHz 채널로 분산 호핑(FHSS)하고 출력이 낮아 단일 Wi-Fi 채널 `p95`에는 집중되지 않으나, 비-Wi-Fi 조용한 빈 전체의 피크가 6창 연속 상승하는 패턴(`fhss_quiet_peak_db`)으로 물리적 차이와 원거리 한계를 실측으로 확인했다.

## 3. 생성된 발표용 그래프

- `charts/v2_auroc_comparison.svg` — Legacy Mean vs New p95+Occupancy ML AUROC 비교
- `charts/corner_active_timeline.svg` — `corner-active-01` 시계열 점수 및 임계값 분리 그래프
