# C · LOG-a-TEC 지속 송신 라벨 v1

[주파수별 배경 추정과 재학습 v2](ADAPTIVE.md)에서 같은 정답으로 전처리 변경 전후를 비교한다.

[학습·평가 파일 받기](logatec-v1.zip) · [원본과 라벨 설명](https://log-a-tec.eu/datasets.html) · [전처리 계산식](../public_rf/README.md)

**이 자료의 정답은 전문가가 표시한 지속 송신이다.** 시험장 허용 목록이 없어서 짧은 송신은 배경으로 허용하고, 3초 이상 이어진 송신을 탐지 대상으로 가정했다. 한 건물 옥상에서 하루 동안 관측한 868 MHz 대역의 192 kHz 구간이다. 실제 시험장 반입 금지 기기, 실내외 위치, 단말 소유자, AI·검색 이용은 확인할 수 없다.

## A에서 바로 실행

[A PR #1의 29f2ffb](https://github.com/minjinkun/RFHackertone/tree/29f2ffb) 환경에서 실행한다. ZIP은 B에서 내보낸 9개 특징과 판정 근거를 담고 있다. A의 모델은 정상 자료로 학습한다. 개발용 이상 사례는 후보 검증에 쓴다. 검증과 최종 평가 파일은 합치거나 무작위로 나누지 않는다.

| 파일과 역할 | 정상 창 | 이상 창 | 사용처 |
|---|---:|---:|---|
| dev.jsonl · baseline | 128 | 0 | A 기본 분할로 학습 96, 점수 보정 32 |
| dev.jsonl · tune | 258 | 0 | 경고 임계값 선택 |
| dev.jsonl · validation | 405 | 85 | 개발 검증, 이상 사건 22건 |
| test.jsonl · test | 208 | 43 | 이후 4시간에서 추린 평가, 이상 사건 6건 |
| 합계 | **999** | **128** | 2초 창, 1초 간격, 합성 0건 |

이미 A 브랜치에 `rf-model`이 설치돼 있으면 다음 명령으로 C 파일만 받을 수 있다. 작업 중인 브랜치는 유지된다.

```bash
D="$(mktemp -d)"
git fetch origin c/rf-data
git show FETCH_HEAD:preprocessing/ground_truth/logatec-v1.zip > "$D/logatec-v1.zip"
python -m zipfile -e "$D/logatec-v1.zip" "$D/data"
rf-model evaluate "$D/data/dev.jsonl" --output "$D/evaluation.json"
rf-model benchmark "$D/data/dev.jsonl" "$D/data/test.jsonl" --source real --output-dir "$D/benchmark"
```

아래는 C 브랜치 루트에서 전체 절차를 재현하는 방법이다. Python 3.12, scikit-learn 1.10.0, NumPy 2.5.5, PyTorch 2.16.0 CPU로 확인했다. LSTM이 필요 없는 환경은 PyTorch 설치를 생략하고 기본 `rf-model evaluate`와 `benchmark`를 사용할 수 있다.

```bash
D="$(mktemp -d)"
mkdir -p "$D/a" "$D/data"
git fetch origin c/rf-model
git archive FETCH_HEAD | tar -xf - -C "$D/a"
python3 -m venv "$D/venv"
source "$D/venv/bin/activate"
python -m pip install -e "$D/a"
python -m pip install 'torch==2.16.0' --index-url https://download.pytorch.org/whl/cpu
python -m zipfile -e preprocessing/ground_truth/logatec-v1.zip "$D/data"
export OMP_NUM_THREADS=2 MKL_NUM_THREADS=2 OPENBLAS_NUM_THREADS=2
rf-model train "$D/data/dev.jsonl" "$D/lstm.joblib" --candidate lstm
rf-model evaluate "$D/data/dev.jsonl" --output "$D/evaluation.json" \
    --candidates robust isolation_forest ensemble one_class_svm lof lstm
rf-model benchmark "$D/data/dev.jsonl" "$D/data/test.jsonl" \
    --source real --output-dir "$D/benchmark"
rf-model assess "$D/lstm.joblib" "$D/data/test.jsonl" --output "$D/lstm-assess.json"
```

### 이진 판정과 채점

`*-context.jsonl`은 검토된 검증 490개 또는 평가 251개만 시간 순서대로 담는다. 파일 이름은 기존 명령과 호환된다. 시간 공백은 그대로 두고 이력을 초기화한다. 모델 입력은 9개 특징이다. 검증용 정답으로 오탐률과 미탐률 중 큰 값을 최소화하는 기준을 정한다.

```bash
python -m rfhackertone.model.logatec "$D/lstm.joblib" "$D/data/test-context.jsonl" \
  "$D/test-scores.jsonl" --validation "$D/data/validation-context.jsonl"
python -m preprocessing.ground_truth.check_scores "$D/data" test "$D/test-scores.jsonl"
```

### 실제 실행 결과

- 기본 비교 7개 방법과 별도로 학습한 LSTM 모두 최종 평가 경고 **0/6건**이다. 개발 검증에서도 A가 추천한 후보는 없다. 정상 평가 시간은 A의 계산 기준으로 208초여서 오경고가 없었다는 사실만으로 시간당 오경고 목표를 검증할 수 없다.
- 최종 평가에서 연속 이상 창 수는 24, 5, 5, 3, 3, 3개다. 5건은 단독으로 재생하면 지속 경고에 필요한 12개 창을 못 채운다. 반복 경고는 별도 조건이다. 학습 기준선의 가장 긴 연속 구간도 8개 창이다.
- 이진 재생의 LSTM ROC-AUC는 검증 0.671, 최종 평가 0.528이다. 평균 정밀도는 각각 0.334, 0.208이다. [v2 실험](ADAPTIVE.md)은 같은 정답에 적응형 전처리를 적용한다.
- 3초 기준을 정할 때 주석 길이와 연속 구간 수를 살펴봤다. 같은 날 자료를 A의 기존 시연에서도 사용했다. 이 분리는 모델 입력과 평가 흐름을 확인하는 용도다. 새 장소나 날짜에서의 성능 검증은 별도 실측이 필요하다.

## 라벨 근거와 제외 기준

1. [SensorLab 도구](https://github.com/sensorlab/spectrum-labeling-tool)는 전문가에게 보여 준 구간의 첫·마지막 시각과 송신 표시의 시간·주파수 사각형을 기록한다. 두 전문가가 0, 3, 6, 10 dB 표시 설정으로 본 공통 112개 구간만 쓴다. 설정 4개는 같은 자료의 다른 표시 방식이다. 원본 시각에 시간대가 없어 UTC+02로 맞춘 뒤 표시 구간과 사각형의 모든 끝점이 실제 측정 시각과 μs 단위로 일치하는지 검사한다. JSONL의 2000년 날짜는 C의 재생 시계다.
2. **ANOMALY**는 같은 표시 설정 하나 이상에서 두 전문가가 표시한 공통 시간이 3초 이상이고 두 주파수 구간의 교집합이 합집합의 50% 이상인 경우다. 그 공통 시간과 2초 창이 적어도 1초 겹쳐야 한다. 전력 임계값이나 모델 점수로 정답을 정하지 않는다.
3. **NORMAL**은 검토 구간에 완전히 포함되며 두 전문가의 주석 파일 8개 모두에서 해당 창에 걸친 3초 이상 송신 표시가 0개인 경우다. 짧은 송신이 포함될 수 있다. 검토 화면 끝에 잘려 지속시간이 불확실한 표시는 정상 판정에서 제외한다.
4. 미검토·경계·근거 부족 창은 라벨을 생성하지 않는다. 두 검토자가 합의한 정상 1,059개와 이상 129개만 근거표에 남긴다. 분할 간 누수를 막기 위해 같은 검토 구간에 속한 61개를 학습·평가에서 더 제외한다.
5. 원본 시작 후 0–3시간의 이상 표시 없는 검토 구간에서 정상 기준을 만들고, 3–10시간의 같은 조건으로 임계값을 맞춘다. 이때 이상이 있는 검토 구간은 이상 창만 개발 검증에 쓴다. 10–20시간은 두 클래스 모두 개발 검증, 20–24시간은 두 클래스 모두 최종 평가다. 같은 검토 구간을 두 역할에 쓰지 않는다. 시간상 인접한 2초 창은 같은 역할과 라벨 안에서만 겹친다.

`labels.csv`는 검토된 각 창의 원본 ID, 상대 초, 검토 구간 양끝(μs), 판정, 근거와 용도를 기록한다. `shared_span` 참조는 설정 dB/전문가 1 파일 행/전문가 2 파일 행이다. `uncertain`은 설정 dB/전문가 번호/해당 파일 행이다. 원본 행 번호는 1부터 센다. `held_back`은 판정은 있지만 분리 규칙으로 뺀 창이다. `manifest.json`에 원본·특징·내보내기 해시와 B 버전을 보관한다.

## B 학습 DB 재생성

[B f89e436](https://github.com/minjinkun/RFHackertone/tree/f89e436)의 `TrainingStore`와 `Exporter`로 오프라인 전용 `logatec-proxy.sqlite3`를 만든다. 원본 캐시는 별도 보관하고 검토된 두 라벨만 B에 넣는다.

앞의 C 루트와 가상환경에서 실행한다. 기존 C 캐시는 `--raw`와 `--public`을 해당 폴더로 지정하면 재사용할 수 있다. 원본·DB는 Git 외부에 둔다.

```bash
mkdir -p "$D/b"
git fetch origin b/backend
git archive f89e436 | tar -xf - -C "$D/b"
python -m pip install -r preprocessing/public_rf/requirements.txt -e "$D/b/backend"
python -m preprocessing.public_rf build logatec --fetch --raw "$D/raw" --out "$D/public" \
    --schema "$D/a/contracts/model.feature-window.schema.json"
python -m preprocessing.ground_truth --raw "$D/raw" --public "$D/public" --out "$D/rebuilt"
export RF_TRAINING_DB_PATH="$D/rebuilt/logatec-proxy.sqlite3"
python -m rf_backend.training_admin check
python -m rf_backend.training_admin export logatec-persistent-dev 1 "$D/dev-from-b.jsonl"
python -m rf_backend.training_admin export logatec-persistent-test 1 "$D/test-from-b.jsonl"
PUBLIC_RF_RAW="$D/raw" PUBLIC_RF_OUT="$D/public" python -m unittest \
    preprocessing.ground_truth.test_ground_truth preprocessing.public_rf.test_public_rf
```

학습 DB에는 정상·이상을 `collection.ground_truth`로 구분해 저장한다. A의 단일 센서 시간 순서를 유지하기 위해 두 클래스는 한 파일에 둔다. B의 `ground_truth` 필터로 클래스별 조회가 가능하다. 기존 WSS24와 NIST LTE 속도별 기록에는 같은 기준의 검토 자료가 없어 합치지 않았다.

## 출처와 이용 조건

[LOG-a-TEC](https://log-a-tec.eu/datasets.html) © SensorLab, Jožef Stefan Institute 2019. Gale 외, *Automatic Detection of Wireless Transmissions*, IEEE Access 2020. [원본](https://log-a-tec.eu/dataset-files/ws_traffic_20170606.zip)의 실측 전력과 전문가 표시를 시간 창, 특징, 판정 자료로 변환했다. ZIP과 파생 데이터에 원본과 같은 [CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/)을 적용한다.
