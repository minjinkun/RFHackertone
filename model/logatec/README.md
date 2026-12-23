> 과거 시연 기록이다. 당시의 미검토·합성 예시는 현행 데이터에서 제외했다. 현재 학습과 재생에는 [검토된 실측 실험](../logatec-v2/README.md)을 사용한다. 과거 명령을 재현하려면 이전 커밋 `29f2ffb`를 사용한다.

# LSTM 경고 시연

같은 60개 관측 구간에 신호를 추가하기 전과 후를 비교한다. `control.jsonl`은 실측 배경이고 `continuous_105.jsonl`은 여기에 20초 동안 합성 신호를 더한 파일이다. 첫 구간을 시연용으로 고정했다. 모델은 A의 Python 프로세스에서 실행하고, B가 점수와 경고를 받아 감독관 앱에 전달한다.

[그래프가 포함된 검증 보고서](RF-detection-report.pdf)에서 반복 신호 경고 전후와 임계값별 결과를 비교할 수 있다.

## 1. 노트북에서 재생

저장소 루트에서 실행한다. Python 3.12, CPU용 PyTorch 2.16.0, joblib 1.6.0으로 확인했다. `joblib`은 로드할 때 코드를 실행할 수 있으므로 출처를 신뢰하는 파일만 사용한다.

```bash
python3 -m venv .venv
source .venv/bin/activate
python -m pip install 'torch==2.16.0' --index-url https://download.pytorch.org/whl/cpu
python -m pip install -e '.[lstm,dev]'
(cd model/logatec && sha256sum -c SHA256SUMS)
mkdir -p artifacts/demo
export OMP_NUM_THREADS=2 MKL_NUM_THREADS=2
for clip in control continuous_105 brief_95 periodic_95
do
  rf-model score model/logatec/lstm.joblib "model/logatec/$clip.jsonl" \
    --output "artifacts/demo/$clip-scores.jsonl"
done
grep '"state": "ALERT"' artifacts/demo/continuous_105-scores.jsonl | head -1
```

원본은 WATCH까지 올라가지만 ALERT는 발생하지 않는다. 합성본은 시작 20초 뒤에 신호가 들어오고 28초 시점에 첫 경고를 확인할 수 있다. 파일 시각은 2초 관측 창의 시작을 가리킨다. 지연 시간은 창을 다 읽은 뒤부터 계산해 신호 시작 후 8초다. 실제 측정 날짜와 무관한 재생 시계다.

### 반복 신호 시연

`lstm.joblib`은 기존 판정을 유지한다. `lstm-repeated.joblib`은 같은 가중치와 경고 기준을 사용하면서 2초 창·1초 간격으로 들어오는 신호의 반복도 확인한다. 새로 학습하는 LSTM에도 이 기능이 적용된다.

```bash
rf-model events model/logatec/lstm-repeated.joblib model/logatec/periodic_95.jsonl \
  --end-session --output artifacts/demo/repeated.jsonl
grep REPEATED_SIGNAL artifacts/demo/repeated.jsonl | head -1
```

시연 파일에는 20초부터 4초마다 1초씩 합성 신호가 들어온다. 기존 모델은 WATCH까지 올라갔고, 반복 규칙을 추가하면 30초에 첫 ALERT가 발생한다. 아래 B 전송 예시에서도 모델과 입력 파일을 위 두 파일로 바꾸면 반복 경고를 볼 수 있다.

[반복 규칙 적용 결과](repeated-results.json)에서는 두 LSTM 버전의 원본 경고가 없는 공통 74개 구간을 비교했다. 기존 앙상블까지 비교한 아래 표는 73개 구간이다. [임계값 점검](sensitivity.json)은 같은 날 기록 중 앞서 합성 신호를 넣지 않았던 49개 구간을 사용했다.

## 2. B 대시보드 연결

B의 백엔드가 있는 별도 작업 폴더에서 `RF_EVENT_SOURCE=model`로 서버를 실행한다. 운영 세션과 겹치지 않도록 시연용 DB를 따로 쓴다. 이미 시연 서버가 있으면 이 단계는 건너뛴다.

```bash
# b/backend 또는 team/room-routing 브랜치의 저장소 루트
python3 -m venv .venv
source .venv/bin/activate
python -m pip install -e ./backend
demo_dir=$(mktemp -d)
RF_DB_PATH="$demo_dir/app.sqlite3" RF_TRAINING_DB_PATH="$demo_dir/training.sqlite3" \
  RF_EVENT_SOURCE=model python -m rf_backend --port 8000
```

A 폴더의 첫 터미널에서 아래 명령을 실행한다. 1초마다 관측값을 보내고 재생이 끝나면 세션을 닫는다. 서버에서 인증을 쓰면 A에도 같은 `RF_INGEST_TOKEN`을 설정한다. B는 종료한 세션을 다시 열지 않으므로 같은 파일을 다시 시연하려면 새 시연 DB로 서버를 시작한다.

```bash
rf-model send model/logatec/lstm.joblib model/logatec/continuous_105.jsonl \
  --url http://127.0.0.1:8000 --mode REPLAY --interval 1 --end-session
```

## 3. 모델이 경고를 내는 과정

- 같은 센서와 대역의 9개 특징을 1초마다 읽는다. 최근 12개 관측 창까지 기억하고, 세션을 구분한다. 관측 간격이 1.5초를 넘으면 기억과 경고 판정을 초기화한다.
- LSTM 인코더가 흐름을 8개 값으로 압축한다. 디코더가 각 시점의 특징을 복원한다. 가장 최근 관측의 복원 오차를 보정 구간의 오차 분포와 비교해서 0~1 점수로 바꾼다.
- 최근 12개 중 8개 이상이 0.965 이상이면 경고 후보가 된다. 현재 점수와 해제 기준까지 확인한 뒤 ALERT로 전환한다. 점수는 부정행위 확률을 뜻하지 않는다.

## 4. 학습과 검증 범위

LOG-a-TEC의 24시간 기록에서 12시간을 학습에, 이어지는 4시간씩을 점수 보정, 경고 기준 선택, 최종 재생에 썼다. 경계를 걸친 3개 창을 뺐다. 원본의 정답은 UNKNOWN으로 유지하고 앞 구간을 평상시 배경으로 가정했다. 학습은 12회 반복했다. 모델과 임계값은 합성 신호를 넣기 전에 고정했다.

[학습 결과](training.json)에서 마지막 4시간 중 관측 공백을 뺀 약 3시간 47분에 경고 1건이 발생했다. 실제 정답이 없어 이 경고의 오탐 여부는 알 수 없다.

[신호 추가 결과](summary.json)와 [구간별 기록](pairs.json)은 연속 관측 60개 이상인 74개 구간에서 얻었다. 각 구간의 20초 지점부터 좁은 대역에 합성 전력을 mW 단위로 더하고 C 코드로 9개 특징을 다시 계산했다. 원본에서 이미 경고 중이거나 같은 20초 동안 경고가 발생한 구간은 집계에서 뺐다. LSTM은 74개, 앙상블은 73개가 남았다. 두 모델을 직접 비교할 때는 공통 73개를 쓴다. 각 시연 파일은 첫 구간 하나만 담았다.

| 추가한 신호 | LSTM 새 경고 | 앙상블 새 경고 |
|---|---:|---:|
| 20초 연속 −120 dBm | 1/73 | 0/73 |
| 20초 연속 −112 dBm | 73/73 | 0/73 |
| 20초 연속 −105 또는 −95 dBm | 각각 73/73 | 각각 73/73 |
| 4초마다 1초씩 −95 dBm | 39/73 | 15/73 |
| 한 번만 1초간 −95 dBm | 2/73 | 2/73 |

세기는 합성한 신호의 중심 주파수 칸에 더한 전력이다. 결과는 868 MHz 대역에서 관측한 192 kHz 폭의 배경에만 해당한다. 실제 시험장이나 2.4 GHz 장비에 쓰려면 그 센서와 대역에서 새로 수집한 기준선으로 학습해야 한다.

## 5. 다시 학습할 때

일반 학습은 `rf-model train data/baseline.jsonl artifacts/lstm.joblib --candidate lstm`으로 실행한다. [입력 계약](../../docs/MODEL_INPUT_CONTRACT.md)에 맞춘 정상 기준선이 필요하다. 기본 후보는 기존 앙상블이다.

공개 데이터로 같은 과정을 반복하려면 [C의 도구](https://github.com/minjinkun/RFHackertone/blob/9e03bc2/preprocessing/public_rf/README.md)로 `logatec`을 빌드하고 B에서 첫 버전을 내보낸다. C의 코드 폴더, 원본 캐시, 내보낸 파일 경로를 아래와 같이 맞춘다. 출력 폴더는 새로 만든다.

```bash
base=artifacts/public-rf-9e03bc2
mkdir -p "$base/code"
git fetch origin c/rf-data
git archive 9e03bc2 preprocessing/public_rf | tar -x -C "$base/code"
export PYTHONPATH="$PWD/$base/code"
# 원본은 $base/raw/ws.zip, B에서 내보낸 파일은 아래 input 경로에 둔다.
input="$base/public-logatec-replay-v1.jsonl"
python -m rfhackertone.model.logatec "$input" artifacts/logatec-lstm --methods lstm
python -m rfhackertone.model.logatec "$input" artifacts/logatec-v1 --methods ensemble
python -m rfhackertone.model.signal_replay
python -m rfhackertone.model.sensitivity
```

## 출처와 이용 조건

[LOG-a-TEC](https://log-a-tec.eu/datasets.html) © SensorLab, Jožef Stefan Institute 2019. Gale 외, *Automatic Detection of Wireless Transmissions*, IEEE Access 2020. [원본 ZIP](https://log-a-tec.eu/dataset-files/ws_traffic_20170606.zip)에서 관측 구간을 추출하고, 일부 사본에 합성 전력을 더해 특징으로 변환했다. 이 폴더의 데이터와 파생 자료에는 원본과 같은 [CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/) 조건을 적용한다.
