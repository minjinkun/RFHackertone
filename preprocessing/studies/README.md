# 공개 BLE 로그 사전 조사

2026-12-23에 직접 내려받은 두 ZIP에서 수신 공백, RSSI 중첩, 기준선 오염 예시를 확인했다. 두 자료 모두 BLE 수신 로그다. IQ·전력 스펙트럼이나 시험장 부정행위 라벨은 없다. 원본은 Git에 포함하지 않는다. 측정값을 집계했고 아래에 표시한 두 조건에만 합성 신호를 추가했다.

## 다시 실행

저장소 루트에서 Python 3.11 이상 표준 라이브러리로 실행한다. 임시 경로에 저장하며 스크립트가 원본 ZIP의 SHA-256을 확인한다.

```bash
traces=$(mktemp -d)
curl -fLsS 'https://archive.ics.uci.edu/static/public/586/ble+rssi+dataset+for+indoor+localization.zip' -o "$traces/uci.zip"
curl -fLsS 'https://zenodo.org/records/4753189/files/ble-room-location.zip?download=1' -o "$traces/room.zip"
python3 preprocessing/studies/check_traces.py "$traces"
```

### 1. 같은 2분에도 관측 기회가 다르다

Emilio Sansano-Sansano, [BLE room location](https://doi.org/10.5281/zenodo.4753189), 2021, [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). 가정 4곳의 비컨 관측이며 파일마다 익명 키 5개를 사용한다. `user1.csv`의 같은 방 라벨에서 길이가 같은 두 구간을 의도적으로 골랐다. `ts`는 상대 밀리초다. 전 파일을 무조건 이어 붙이면 시각 역전이나 긴 공백이 섞이므로 각 구간을 따로 재생한다.

| 원본 ts 범위 [시작, 끝) | 관측 수 | 2초 폭·1초 이동 중 한 건 이상 있는 창 | 관측 없는 창 |
|---|---:|---:|---:|
| [0, 120000) | 319 | 31/119 | 88 |
| [80275655, 80395655) | 1,002 | 119/119 | 0 |

첫 구간에서 수신기가 꺼졌다고 단정할 수 없다. 스캐너 상태 로그가 없기 때문이다. 두 번째는 데이터가 조밀한 예시로 선택했으므로 대표 수신률로 해석할 수 없다. 상대 시각을 UTC로 바꿔 시연할 때는 재생 시작 기준시각임을 manifest에 명시한다.

### 2. 짧은 유입과 처음부터 있던 송신원을 구분해야 한다

조밀한 구간의 첫 60초를 10초씩 자르고 매 블록에서 익명 키별 RSSI 중앙값 중 가장 큰 값을 택했다. 블록 6개에 대한 중앙값을 m, 절대편차의 중앙값을 MAD라 두고, 각 값이 m에서 `3 × max(3 dB, 1.4826 × MAD)`보다 멀면 검토 후보로 표시했다. 이 실험은 세기 규칙 하나만 확인한다.

| 입력 | 블록별 대표 세기(dBm) | m(dBm) | 검토 후보 |
|---|---|---:|---|
| 원자료 | −70, −72, −75, −72, −73.5, −75 | −72.75 | 없음 |
| 합성 키 −50 dBm, 200 ms마다 [22, 27)초에 추가 | −70, −72, −50, −72, −73.5, −75 | −72 | 3번째 블록 |
| 같은 합성 키를 [0, 60)초 내내 추가 | −50, −50, −50, −50, −50, −50 | −50 | 없음 |

마지막 사례가 중요하다. 계속 켜진 송신원은 이 검사에서 배경과 구별되지 않는다. 허용 설비는 운영자가 확인하고, 가능한 경우 별도 ON/OFF 대조를 둔다. 원인을 확인하지 못하면 보류한다. 이 결과는 합성 신호를 더한 회귀 예시 1세트이며 사람의 위치나 실측 탐지율을 보여주지 않는다.

### 3. RSSI 경계가 실내외 경계와 일치하지 않는다

[BLE RSSI dataset for Indoor localization](https://doi.org/10.24432/C5B62T), UCI Machine Learning Repository, 2019, [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). 출입구 부근의 iTAG 12개를 스마트폰으로 측정했다. `raw_rssi.csv`의 `rssiOne`을 행 단위로 집계했다. 분위수는 선형 보간을 사용했다.

| 위치 라벨 | 행 수 | P10 / 중앙값 / P90 (dBm) |
|---|---:|---|
| INSIDE | 4,416 | −95 / −90 / −83 |
| IN_VESTIBULE | 4,549 | −89 / −80 / −71 |
| OUTSIDE | 4,619 | −92 / −83 / −72 |

원본 13,584행 중 완전히 같은 행을 한 번씩만 세면 10,742행이다. 표는 중복을 보존했다. 두 RSSI 열이 원본의 **13,584행 모두에서 동일**해서 이 파일로 두 폰의 차이를 검증하지 않는다. 위치 라벨은 구역을 가리키며 복도 통과나 이상 여부를 나타내지 않는다. 원본의 식별자를 내보내지 않는다.

### 4. 모델 버전별 정상 상수 입력 비교

[PR #1의 afe9b21](https://github.com/minjinkun/RFHackertone/blob/afe9b21/docs/MODEL_DESIGN.md#L33)에서는 동률에 중간 순위를 사용한다. 아래 합성 예시를 같은 방식으로 다시 실행해 12개 모두 0.5점, NORMAL을 확인했다. 아래 ALERT는 이전 커밋의 결과다.

팀 [모델 9937bcc](https://github.com/minjinkun/RFHackertone/tree/9937bcc)에서 기본 테스트 6개가 통과했다. 다음 합성 입력 시험은 각 커밋의 저장소 루트에서 실행한다. Python 3.12.3, NumPy 2.5.5, scikit-learn 1.10.0에서 확인했다. 위 공개 데이터를 모델에 넣은 결과가 아니다.

```bash
PYTHONPATH=src python3 - <<'PY'
from rfhackertone.model.dataset import load_jsonl
from rfhackertone.model.detector import CalibratedAnomalyDetector
from rfhackertone.model.state_machine import AlertStateMachine
x = load_jsonl("contracts/examples/model.feature-windows.jsonl")[0].features
model = CalibratedAnomalyDetector(random_state=42).fit([x]*90, [x]*30)
state = AlertStateMachine()
for i, score in enumerate(model.score_samples([x]*12), 1):
    print(i, float(score), state.update(score).current.name)
PY
```

9937bcc에서 같은 벡터로 학습·보정·평가하면 모든 점수가 1.0이고 5번째 OBSERVE, 8번째 WATCH, 12번째 ALERT로 전환됐다. [경험적 순위 계산](https://github.com/minjinkun/RFHackertone/blob/9937bcc/src/rfhackertone/model/detector.py)은 동률 전부를 오른쪽 끝 순위로 보낸다. C는 분산과 고유 벡터 수를 보고하고 데이터에 임의 잡음을 넣지 않는다.
