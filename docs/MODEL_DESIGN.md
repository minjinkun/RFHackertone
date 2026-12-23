# RF 이상징후 모델 설계

감독관이 실제로 받는 경고를 기준으로 모델을 고른다. 정상 세션에서 시간당 오탐이 목표를 넘는 후보는 제외하고, 남은 후보가 통제된 이상 신호를 몇 건이나 감지했는지 비교한다. RF 이상징후는 감독관이 현장을 확인할 단서로 사용한다.

## C가 전달할 데이터

[입력 계약](MODEL_INPUT_CONTRACT.md)의 JSONL을 아래처럼 나눈다. 파일 이름은 예시다. 센서별로 시계를 맞추고, 한 시험실에서 함께 관측한 센서에는 같은 세션 ID를 쓴다. 기본 설정은 2초 윈도우와 1초 이동 간격이다.

| 파일 | 필요한 구간 | 용도 |
|---|---|---|
| `data/dev.jsonl` | `BASELINE_EMPTY`, `BASELINE_PRE_EXAM` | 빈 시험실과 입실 후 정상 환경에서 학습·보정 |
| 같은 개발 파일 | 이후의 `VALIDATION_NORMAL`, `INJECTED_ANOMALY` | 임계값 탐색과 후보 비교 |
| `data/test.jsonl` | 개발 데이터 수집이 끝난 뒤 별도로 수집한 정상 검증·통제 이상 구간 | 선택한 모델의 최종 평가 |
| `data/replay.jsonl` | 재생할 한 세션의 관측값 | B 연동과 시연 |

- 정상 구간에는 `ground_truth=NORMAL`, 통제한 이상 구간에는 `ANOMALY`를 쓴다. 센서 간에 같은 실험의 `scenario`를 통일한다. 모델은 9개 RF 특징만 학습한다.
- 정상 검증에는 시험 중에도 허용하는 장비, 감독관 이동, 주변 교실 무선 활동을 포함한다. 야간에 없던 신호가 입실 후 얼마나 자주 경고를 만드는지 확인할 수 있다.
- 센서·대역별로 기준선의 마지막 25%를 점수 보정에 쓴다. 앞 구간에서 보정 구간과 겹치는 윈도우를 뺀다. 학습 20개와 보정 10개가 최소 수량이다.
- 마지막 정상 검증 세션을 남겨 두고, 그전에 수집한 정상 데이터로 임계값을 찾는다. 한 세션이면 시간순으로 절반을 나눈다. 검증 구간과 겹치는 윈도우는 임계값 탐색에서 뺀다. 탐색·검증·최종 평가의 각 정상 구간에 센서·대역별로 연속 12개 이상이 필요하다. 이는 경고 규칙을 실행할 수 있는 최소 길이다.

## 후보와 점수

기본값 `pooled`는 두 정상 기준선 중 수집한 구간을 모두 쓴다. `empty`는 빈 시험실, `pre_exam`은 입실 후 기준선만 쓴다. 세 가지를 함께 비교하려면 각 기준선에 충분한 관측값이 있어야 한다.

| 후보 | 계산 방법 |
|---|---|
| `robust` | 특징별 중앙값에서 벗어난 정도를 MAD로 표준화하고 절댓값의 90백분위를 사용 |
| `isolation_forest` | Isolation Forest로 드문 특징 조합을 탐지 |
| `ensemble` | 위 두 점수의 백분위를 같은 비중으로 결합한 뒤 다시 보정 |
| `one_class_svm` | RBF 커널로 정상 영역의 경계를 학습 |
| `lof` | 주변 정상 표본과의 밀도 차이를 계산 |

센서·대역별로 원시 점수를 정상 보정 표본과 비교해 0~1로 변환한다. 같은 값은 순위의 중간을 쓴다. 보정값과 새 값이 전부 같으면 0.5다. 점수 0.99는 정상 분포에서 상위권에 있다는 뜻이다. 부정행위 확률로 해석하면 안 된다.

## 경고 규칙

| 상태 | 센서 하나가 해당 단계에 진입하는 조건 |
|---|---|
| `OBSERVE` | 최근 5개 중 3개 이상이 관찰 임계값 이상 |
| `WATCH` | 최근 8개 중 5개 이상이 주의 임계값 이상 |
| `ALERT` | 최근 12개 중 8개 이상이 경고 임계값 이상 |

해제 임계값보다 낮은 점수가 8개 연속이면 한 단계 내린다. 센서별로 관측 간격이 이동 간격의 1.5배를 넘으면 이전 점수 기록을 비운다. 세션과 대역이 다르면 경고를 따로 관리한다.

같은 세션·대역에서 최근 2초 이내의 센서별 최신 관측을 모은다. 두 센서 이상이 `WATCH` 이상이고 각각의 최신 점수도 주의 임계값 이상이면 통합 상태를 `ALERT`로 올린다. 기본 정책은 센서 하나로도 경고할 수 있다. 복수 센서 확인을 요구하는 정책(`require_multiple`)은 한 센서의 상태를 `WATCH`까지로 제한한다. 여러 센서가 외부 신호를 함께 받을 수 있으므로 신호의 위치는 미정으로 둔다.

복수 센서 정책을 비교하려면 탐색과 검증에 쓰는 모든 정상 세션·대역에서 두 센서가 함께 경고를 낼 수 있을 만큼 관측 시간이 겹쳐야 한다. 이 정책을 선택하면 최종 평가에서도 같은 조건을 확인한다.

## 실행과 판독

```bash
rf-model evaluate data/dev.jsonl \
  --baselines pooled empty pre_exam \
  --target-false-alerts-per-hour 1 --stride-seconds 1 \
  --output artifacts/comparison.json --save-best artifacts/best.joblib
```

1. 경고 임계값을 0.900부터 1.000까지 0.001씩 올린다. 주의·관찰·해제 임계값은 각각 경고 임계값보다 0.015, 0.045, 0.095 낮다. 탐색 구간에서 목표를 처음 만족한 설정을 검증 구간에 적용한다.
2. `threshold_search.metrics`는 탐색 결과, `validation.normal`은 별도 검증 결과다. 두 구간 모두 기본 목표인 시간당 1건 이하를 만족해야 한다. 목표는 운영 전 조정할 수 있다.
3. 통제된 이상을 한 건 이상 감지한 후보 중 이벤트 탐지율이 높은 순으로 고른다. 동률이면 시간당 오탐, 정상 관측 중 경고가 켜진 시간 비율, 평균 탐지 지연이 작은 순으로 비교하고 이후 평균 정밀도와 ROC-AUC를 본다.
4. 추천 후보가 없으면 `--save-best`는 보고서만 쓰고 종료 코드 2를 반환한다. 이전에 저장한 모델은 그대로 남으므로 실행 결과와 `recommended_candidate`를 확인한다.

```bash
rf-model assess artifacts/best.joblib data/test.jsonl --output artifacts/test.json
rf-model score artifacts/best.joblib data/replay.jsonl --output artifacts/scores.jsonl
rf-model events artifacts/best.joblib data/replay.jsonl --output artifacts/events.jsonl --end-session
```

`assess`는 모델과 임계값을 고정하고 평가한다. 개발에 쓴 마지막 윈도우와 겹치는 평가 데이터는 거부한다. 실제 성능 보고서에는 다음 수치를 함께 기록한다.

- 시간당 오탐은 정상 구간에서 이벤트별 첫 `ALERT` 횟수를 관측 시간으로 나눈 값이다. 같은 세션에서 센서와 대역의 관측 시간이 겹치면 한 번만 더한다. 각 관측은 이동 간격만큼만 시간을 더하므로 긴 공백은 제외된다. 짧은 정상 구간의 0건은 장시간 운영 결과를 보장하지 않는다.
- 장시간 켜진 경고도 한 건으로 집계된다. `alert_time_fraction`은 정상 관측 시간 중 한 대역 이상에서 `ALERT`가 켜진 시간의 비율이다. 예를 들어 0.3이면 정상 관측 시간의 30% 동안 경고가 켜졌다.
- 이벤트 탐지율은 세션·대역·시나리오별로 이어진 이상 구간 중 `ALERT`에 도달한 비율이다. 각 구간은 초기 상태에서 시작한다. 관측 공백이 이동 간격의 1.5배를 넘으면 별도 시도로 센다. 같은 대역에서 동시 발생한 여러 신호원을 따로 구분할 수 없다.
- 탐지 지연은 첫 이상 윈도우와 첫 경고의 타임스탬프 차이다. 미탐은 `episodes[].delay_seconds`에 `null`로 남고 평균 지연 계산에서만 빠진다. 수집·네트워크·화면 표시 지연은 별도다.

모델 파일 2.0에는 학습한 후보와 기준선, 임계값, 센서 융합 정책을 함께 저장한다. 이전 1.0 파일은 다시 학습한다. 직접 만든 신뢰할 수 있는 joblib 파일만 불러온다. `rf-model train`은 후보를 직접 지정해 기본 경고 임계값 0.995로 학습할 때 쓴다.

## B 연동

[`rf-model send` 실행 방법](A_TO_B.md)에 따라 B 서버로 점수와 통합 이벤트를 보낸다. B가 센서별 점수에서 `score_update`를 발행하므로 A가 같은 메시지를 추가로 보내지 않는다.

`events`는 [대시보드 계약 1.0](CONTRACTS.md)의 SSE 데이터 객체를 한 줄씩 쓴다. 실시간 처리에서는 세션 동안 아래 객체를 유지한다.

```python
from rfhackertone.model import ChannelModelRegistry, DashboardEvents, EventPipeline

registry = ChannelModelRegistry.load("artifacts/best.joblib")
pipeline = EventPipeline(registry.policy)
adapter = DashboardEvents(registry.model_version)

def on_batch(records):
    # 같은 세션·대역·시각의 센서 관측을 모아 시간순으로 호출한다.
    windows = [w for w, _ in registry.score_batch(records)]
    return adapter.apply(pipeline.update(windows))
```

- `score_update`에는 개별 센서 상태가 담긴다. 감독관 알림은 통합 이벤트가 처음 `ALERT`에 도달할 때 한 번만 울린다.
- 통합 상태가 `WATCH` 이상인 동안 같은 `event_id`로 `event_upsert`를 보낸다. 근거에는 표준화한 편차가 큰 특징의 측정값과 학습 중앙값이 담긴다. 위치는 E가 추정한다.
- `WATCH` 아래로 내려가거나 관측 단절 후 다음 입력이 오면 `event_closed`를 보낸다. 세션이 끝날 때만 `adapter.finish(session_id)`를 호출한다. 파일 재생 시 같은 동작을 하려면 `--end-session`을 쓴다.
- B는 세션별로 메시지를 전달하고 `message_id`로 중복을 제거한다. A가 보내는 `UNREVIEWED`는 초기값이다. B는 이벤트 갱신과 종료 시 저장된 감독관 리뷰를 유지한다. 스냅샷 생성, 센서 연결 상태와 SSE 전송도 B가 담당한다.
