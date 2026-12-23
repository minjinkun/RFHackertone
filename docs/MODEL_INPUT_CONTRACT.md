# 모델 입력 계약 1.0

수집 담당자는 RF 원본 대신 2초 윈도우의 특징을 JSONL로 전달한다. 한 줄이 센서 하나와 주파수 대역 하나의 관측값이다.

기계 판독 스키마는 `contracts/model.feature-window.schema.json`을 따른다.

## 파일 형식

- 인코딩: UTF-8
- 형식: JSON Lines
- 시간: UTC ISO 8601
- RSSI: dBm
- 주파수: MHz
- 윈도우 길이: 초
- 파일은 시간 오름차순을 권장한다.

## 필수 특징

| 필드 | 단위 | 정의 |
|---|---|---|
| `mean_rssi_dbm` | dBm | 전체 시간·주파수 셀의 평균 세기 |
| `max_rssi_dbm` | dBm | 윈도우에서 가장 강한 세기 |
| `noise_floor_dbm` | dBm | 추정 잡음 바닥 |
| `occupancy_ratio` | 0~1 | 점유 임계값을 넘은 셀의 비율 |
| `active_bin_ratio` | 0~1 | 한 번 이상 활성화된 주파수 bin 비율 |
| `spectral_entropy` | 0~1 | 평균 전력 분포의 정규화 엔트로피 |
| `burst_count` | count | 비활성 상태에서 활성 상태로 바뀐 횟수 |
| `mean_burst_ms` | ms | 활성 구간의 평균 길이 |
| `rssi_delta_db` | dB | 윈도우 앞부분과 뒷부분의 대표 세기 차이 |

특징 계산식, FFT 크기, 점유 임계값은 같은 수집 세션 안에서 바꾸지 않는다. 바꿨다면 새 `session_id`를 사용한다.

## 수집 구간

| `phase` | 용도 |
|---|---|
| `BASELINE_EMPTY` | 빈 시험실의 정상 기준선 |
| `BASELINE_PRE_EXAM` | 사람과 허용 장비가 있는 시험 직전 기준선 |
| `VALIDATION_NORMAL` | 오탐 측정용 정상 데이터 |
| `INJECTED_ANOMALY` | 통제된 이상 시나리오 |
| `LIVE` | 시험 중 실시간 입력 |

`phase`, `scenario`, `ground_truth`는 학습 데이터 선택과 평가에만 사용한다. 모델 특징 벡터에는 넣지 않는다.

## 전달 전 확인

- 모든 필수 특징이 존재한다.
- NaN과 Infinity가 없다.
- 계산 실패를 `0`으로 기록하지 않는다.
- `sample_id`가 파일 안에서 중복되지 않는다.
- 센서 ID와 대역 이름 표기가 세션 안에서 일정하다.
- 정상 데이터와 통제된 이상 데이터의 시각이 겹치지 않는다.

결측 특징이 있으면 해당 줄은 모델 학습에서 제외하고 수집 오류로 별도 기록한다.
