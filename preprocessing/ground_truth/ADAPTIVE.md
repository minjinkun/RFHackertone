# C · 주파수별 배경 추정 및 재학습 v2

[데이터 ZIP](logatec-v2.zip) · [기존 정답과 분할](README.md) · [A 모델과 결과](https://github.com/minjinkun/RFHackertone/tree/c/rf-model/model/logatec-v2)

기존 첫 2초의 전체 중앙값에 15 dB를 더해 만든 고정 기준을 없앴다. 실측 원본에서 점유와 버스트를 다시 계산했다. v1과 v2의 `labels.csv`는 바이트 단위로 같으며 네 JSONL의 시간, 사용 목적과 정답도 같다. 전문가가 표시한 주파수와 시간은 특징 계산에 전달하지 않는다. v2에 합성 데이터는 없다.

## C 전처리

1. 각 2초 창 직전 30초에서 FFT 1,024칸 각각의 전력 25백분위수를 계산한다. 배경 표본이 명목상 150개 중 120개 미만이면 계산을 중단한다. 현재 창의 결측·공백 규칙은 v1과 동일하다. 관측값을 보간하지 않는다.
2. 각 시각에 칸별 배경보다 5 dB 이상 높은 측정값을 찾는다. 64칸씩 32칸 간격으로 이동해 12 kHz 폭의 구간을 검사한다. 한 구간에서 2칸 이상이 기준을 넘으면 해당 시각에 그 구간이 활성이다.
3. 2초 창의 앞뒤 1초에 모두 나타나는 구간을 찾는다. 두 절반의 활성 관측 비율 중 작은 값에 직전 2초와 현재 2초를 합친 활성 비율을 곱한다. 이 값이 가장 높은 구간 하나만 점유 계산에 쓴다. 동률이면 낮은 인덱스를 택한다. 창 끝 이후의 자료는 사용하지 않는다.
4. 선택 구간의 활성 시각에 해당 구간 전체 폭을 점유로 집계한다. 따라서 `active_bin_ratio`는 0 또는 64/1024이고 `occupancy_ratio`는 이 폭 비율에 현재 창의 활성 관측 비율을 곱한 값이다. 이는 주요 구간을 12 kHz 해상도로 본 점유다. 동시 송신 개수나 전체 대역 사용량으로 해석하지 않는다. 버스트 전환 횟수·평균 길이도 선택 구간에서 계산한다. 후보가 없을 때만 활성 시각이 없다.
5. 평균·최대 전력, 전체 잡음 바닥, 엔트로피, 전후 전력차는 기존 전체 1,024칸의 정의를 유지한다. `noise_floor_dbm`은 창의 10백분위 수준이다. 점유 판단에 쓰는 칸별 과거 기준은 내부 연산에만 쓴다. 스키마는 A/B 1.0으로 유지하며 센서 별칭 `logatec-adaptive-v2`와 별도 세션 ID로 v1 모델의 오사용을 방지한다.

개발 구간에서 32칸과 64칸, 칸별 기준 5–9 dB, 필요한 칸 수와 시간 조건을 비교했다. 같은 날의 기존 미탐 사례를 참고했으므로 새 환경에서의 성능 보장은 없다. 기존 24개 창의 긴 사건에서 점유가 0인 창은 16개에서 1개로 줄었지만 이 사건에는 여전히 경고가 발생하지 않았다.

## 데이터만 받아 재학습하기

C 루트에서 시작한다. 이미 A 변경본을 가지고 있으면 `$WORK/model` 대신 해당 경로를 사용한다. Python 3.12 환경에서 확인했다.

```bash
WORK="$(mktemp -d)"
mkdir -p "$WORK/model"
git fetch origin c/rf-model
git archive FETCH_HEAD | tar -xf - -C "$WORK/model"
python3 -m venv "$WORK/venv"
source "$WORK/venv/bin/activate"
python -m pip install -e "$WORK/model" -r preprocessing/public_rf/requirements.txt
python -m pip install 'torch==2.16.0' --index-url https://download.pytorch.org/whl/cpu
export OMP_NUM_THREADS=2 MKL_NUM_THREADS=2 OPENBLAS_NUM_THREADS=2
python -m preprocessing.ground_truth.retrain --out "$WORK/run"
```

이 절차는 새 폴더에서 v1·v2 LSTM을 재학습하고 v2의 후보 7개를 비교한다. 선택 후 두 종류의 평가를 실시한다. `assess`는 사건마다 초기화하고, `score`는 이전 실측 이력과 보류 구간을 함께 재생한다. `comparison.json`의 `alert_run_starts`는 후자의 경고 시작 시점이 속한 라벨을 표시한다. UNKNOWN은 점수 지표나 정상 오경고에 포함하지 않는다. 기존 라벨의 의미는 지속 송신이다. 실제 시험실의 허용 여부와 단말 사용은 판별할 수 없다.

## 원본에서 다시 만들기

위 가상환경에서 B 백엔드를 추가한다. [기존 C 빌드](../public_rf/README.md)의 `ws.zip`이 있는 폴더를 `--raw`로 지정한다. `--fetch`는 캐시가 비어 있을 때만 원본을 내려받는다.

```bash
mkdir -p "$WORK/backend"
git fetch origin b/backend
git archive 5cc87ae | tar -xf - -C "$WORK/backend"
python -m pip install -e "$WORK/backend/backend"
python -m preprocessing.ground_truth.adaptive --fetch --raw "$WORK/raw" --out "$WORK/v2"
RF_TRAINING_DB_PATH="$WORK/v2/logatec-v2.sqlite3" python -m rf_backend.training_admin check
PUBLIC_RF_RAW="$WORK/raw" python -m unittest preprocessing.ground_truth.test_adaptive
```

B의 별도 `logatec-v2.sqlite3`에서 `logatec-adaptive-dev`와 `logatec-adaptive-test`의 첫 버전을 내보낸다. 두 파일만 학습·검증에 사용한다. 이력 파일은 같은 측정을 포함하므로 추가 학습용으로 합치지 않는다. v1 DB는 그대로 유지한다.

[LOG-a-TEC](https://log-a-tec.eu/datasets.html) © SensorLab, Jožef Stefan Institute 2019. Gale 외, *Automatic Detection of Wireless Transmissions*, IEEE Access 2020. 원자료를 전력 특징, 주석 기반 라벨과 재생 구간으로 변환한 데이터에 [CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/)을 적용한다.
