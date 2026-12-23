# A · 지속 송신 재학습 결과

같은 [LOG-a-TEC](https://log-a-tec.eu/datasets.html) 실측 구간에 세 가지 설정을 적용했다. 2초 관측 창을 1초씩 옮겼다. 전문가 두 명의 시간·주파수 표시를 이용해 공통 3초 이상 송신을 양성으로 정했다. 시험장 내 허용 여부나 스마트폰 이용은 이 자료로 확인할 수 없다.

| 입력과 모델 | 검증 ROC-AUC | 평가 ROC-AUC | 평가 평균 정밀도 | 분리 재생 시 탐지 |
|---|---:|---:|---:|---:|
| 기존 고정 기준과 LSTM | 0.661 | 0.517 | 0.204 | 0/6 |
| 주파수별 기준과 재학습한 LSTM | 0.690 | 0.619 | 0.235 | 0/6 |
| 주파수별 기준과 지속성 모델 | 0.922 | 0.851 | 0.477 | 1/6 |

[ROC 곡선](roc.html)을 내려받아 브라우저로 열면 점수 기준에 따른 창별 탐지율과 오탐률을 확인할 수 있다. [전체 결과](comparison.json)에는 창별 점수와 경고 집계를 구분했다. ROC-AUC와 평균 정밀도는 이력을 포함해 먼저 재생하고 정답이 있는 검증 490개와 평가 251개 창만 채점한 값이다. 최종 평가는 정상 208개, 이상 43개다. 43개 중 24개는 한 사건에 속한다. 1초 간격으로 겹치는 창을 독립 시행으로 해석하지 않는다.

**경고 성능은 아직 낮다.** A의 `assess`는 각 이상 사건과 정상을 따로 재생한다. 이 기준으로 검증에서 22건 중 10건, 평가에서 6건 중 1건을 탐지했다. 평가의 정상 구간만 재생하면 오경고가 0건이다. 직전 이력과 미판정 창까지 포함한 1,031개 창을 순서대로 재생하면 ALERT가 시작된 지점은 이상 1건, 정상 1건, 미판정 6건이다. 미판정 경고의 정오를 확정하지 않았다. 이 차이 때문에 실제 운영에서의 시간당 오경고율을 주장할 수 없다.

## 무엇을 학습했나

- `lstm-v2.joblib`은 기존 LSTM 오토인코더를 v2의 정상 창 96개로 처음부터 재학습하고 32개로 점수를 보정했다. 기존 구조, 시드 42, 12회 반복, 기본 경고 기준 0.995를 유지했다.
- `selected.joblib`은 개발 구간에서 선택한 `persistence` 후보와 경고 정책이다. C가 고른 12 kHz 구간의 시간 점유 비율을 `occupancy_ratio / active_bin_ratio`로 복원한다. 활성 구간이 없으면 측정된 점유 시간은 0이다. 학습 96개와 이후 보정 32개의 정상 분포에서 각각 해당 값의 백분위 순위를 구해 평균한다. 이 점수는 정상 대비 점유가 높은 정도다.
- 258개 정상 창에서 기존 경고 임계값 탐색을 수행했다. 개발 검증 후보 7개 중 선택한 모델의 임계값은 0.956이다. 2초 창 두 개가 연속으로 이 값 이상이면 ALERT로 올린다. 두 창은 1초 겹친다. 1.5초 초과 공백에 이력을 초기화하고 해제 기준 미만이 2회 연속이면 한 단계 낮춘다. 인접 창에서 선택된 주파수가 같거나 송신원이 같다는 보장은 없다.
- 이 후보는 센서 별칭이 `-adaptive-v2`로 끝나는 2초 창, 1초 간격에서만 선택한다. 9개 특징 계약과 기존 후보의 경고 조건은 유지했다. `rf-model evaluate`에 `--candidates persistence`를 명시한다. 단순 `train`에는 임계값 탐색이 포함되지 않는다.
- 평가일과 같은 날의 기존 모델 실패 사례를 전처리 설계에 참고했다. 새로운 후보의 선택과 임계값 조정에는 개발 자료만 사용했다. 숫자는 같은 기록에서의 비교이며 일반화 성능은 별도 날짜·공간에서 검증해야 한다.

## 사용법

이 브랜치 루트에서 실행한다. Python 3.12와 scikit-learn 1.10.0, NumPy 2.5.5, joblib 1.6.0으로 확인했다. 모델 파일은 신뢰하는 출처에서만 받아 사용한다. 지속성 모델은 PyTorch 없이 동작한다.

```bash
D="$(mktemp -d)"
git fetch origin c/rf-data
git show FETCH_HEAD:preprocessing/ground_truth/logatec-v2.zip > "$D/data.zip"
python -m zipfile -e "$D/data.zip" "$D/data"
python -m pip install -e .
(cd model/logatec-v2 && sha256sum -c SHA256SUMS)
rf-model assess model/logatec-v2/selected.joblib "$D/data/test.jsonl" --output "$D/assess.json"
rf-model score model/logatec-v2/selected.joblib "$D/data/test-context.jsonl" --output "$D/scores.jsonl"
rf-model events model/logatec-v2/selected.joblib "$D/data/test-context.jsonl" --end-session --output "$D/events.jsonl"
```

[데이터와 재학습 절차](https://github.com/minjinkun/RFHackertone/tree/c/rf-data/preprocessing/ground_truth/ADAPTIVE.md)는 C 브랜치에 있다. v1 입력용 가중치와 v2 입력용 가중치를 서로 바꿔 쓰지 않는다.

[SensorLab, Jožef Stefan Institute](https://log-a-tec.eu/datasets.html) © 2019. Gale 외, *Automatic Detection of Wireless Transmissions*, IEEE Access 2020. 실측 스펙트럼 및 공개 주석을 변환한 이 폴더의 파생 자료는 [CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/) 조건을 따른다.
