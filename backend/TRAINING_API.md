# 학습 데이터 API 명세

A와 C가 사용하는 내부 API다. C는 RF 특징을 저장하고, A는 버전이 고정된 데이터셋을 JSONL로 받는다. B는 저장, 관리, 제공만 담당하며 특징을 계산하거나 모델을 학습하지 않는다. 원시 IQ는 저장하지 않는다.

## 공통 규칙

- 기본 주소: `http://127.0.0.1:8000/internal/v1/training`
- 권한: 같은 컴퓨터의 요청만 받는다. 서버에 `RF_INGEST_TOKEN`을 설정했다면 `Authorization: Bearer <토큰>`이 필요하다.
- 시간: 시간대가 있는 ISO 8601. 서버는 UTC 밀리초로 저장하고 반환한다. 주소에 `+09:00`을 넣을 때는 `%2B09:00`으로 쓴다.
- 한 요청은 최대 5,000건, 8MiB다.
- 모르는 필드나 조회 조건은 무시하지 않고 400으로 거부한다.
- 오류 형식은 `{"error": {"code", "message", "request_id"}}`다.

| HTTP | 코드 | 처리 |
|---:|---|---|
| 400 | `INVALID_REQUEST` | 입력을 고친다. |
| 401, 403 | `UNAUTHORIZED`, `FORBIDDEN` | 토큰을 확인한다. |
| 409 | 아래 각 항목 참고 | 저장된 데이터와 충돌한다. 재시도하지 않는다. |
| 413 | `BODY_TOO_LARGE` | 나누어 보낸다. |
| 503 | `TRAINING_BUSY`, `TRAINING_UNAVAILABLE` | 잠시 후 같은 요청을 다시 보낸다. |
| 503 | `TRAINING_STORAGE_FULL` | 디스크 공간을 확보한다. |

503은 학습용 DB의 문제이며, 실시간 탐지와 운영 API는 계속 동작한다. **C와 A는 이 API가 실패해도 실시간 탐지를 멈추지 않아야 한다.**

## C: 특징 데이터 저장

### 1. 세션 등록 `PUT /sessions`

```json
{
  "session_id": "baseline-night-01",
  "source": "REAL",
  "display_name": "A 시험실 야간",
  "started_at": "2026-12-23T01:00:00Z",
  "config": {"fft_size": 1024, "occupancy_threshold_db": 6},
  "raw_uri": "nas://rf/baseline-night-01",
  "raw_sha256": null
}
```

- `session_id`만 필수다. 보낸 필드만 갱신한다. `ended_at`, `note`도 사용할 수 있다.
- `source`는 `REAL`, `SYNTHETIC`, `UNKNOWN`이다. **합성 데이터는 반드시 `SYNTHETIC`으로 등록한다.**
- 원시 데이터는 보내지 않고 저장 위치와 해시만 기록한다.
- 윈도우를 저장한 뒤 `config`나 `source`를 다른 값으로 바꾸면 409 `SESSION_CONFLICT`다. 새 `session_id`를 사용한다.
- 등록하지 않고 특징부터 보내도 되며, 이때 `source`는 `UNKNOWN`이 된다.
- 실시간 탐지와 함께 저장할 때는 `PUT /internal/v1/session`에 등록한 것과 같은 `session_id`를 사용해야 이벤트와 연결된다.

### 2. 센서 정보 `PUT /sensors`

```json
{
  "session_id": "baseline-night-01", "sensor_id": "sensor-01",
  "display_name": "앞쪽 센서", "location": "교실 앞쪽",
  "hardware": "RTL-SDR v4", "antenna": "omni",
  "position": {"x_m": 0, "y_m": 0, "z_m": 1.5},
  "settings": {"gain_db": 20}
}
```

`session_id`와 `sensor_id`만 필수다. 배치가 바뀔 수 있으므로 세션별로 기록한다.

### 3. 특징 저장 `POST /windows`

본문은 [`model.feature-window` 계약](../docs/MODEL_INPUT_CONTRACT.md)을 그대로 사용한다.

| 입력 | 형식 | 응답 |
|---|---|---|
| 실시간 | JSON 객체 하나 | `{"result": "accepted"}` 또는 `"duplicate"`. 잘못된 데이터는 400 또는 409 |
| 일괄 | JSON 배열 | 항상 200과 건수. **`rejected`를 확인해야 한다.** |
| 일괄 | JSONL. `Content-Type: application/x-ndjson` | 위와 같음 |

```bash
curl -X POST http://127.0.0.1:8000/internal/v1/training/windows \
  -H 'Content-Type: application/x-ndjson' --data-binary @features.jsonl
```

```json
{"accepted": 4998, "duplicate": 1, "rejected": 1,
 "errors": [{"index": 17, "sample_id": "s-18", "code": "INVALID_REQUEST", "message": "..."}]}
```

- 일괄 입력은 정상인 줄만 저장한다. 거부한 줄은 이유를 수집 오류로 기록한다. `index`는 0부터 세며, JSONL에서는 빈 줄을 제외한 순서다.
- JSONL은 NaN이 있는 줄만 거부한다. JSON 배열은 NaN이 하나라도 있으면 전체가 400이다.
- 응답을 받지 못했다면 같은 요청을 다시 보낸다. 내용이 같으면 `duplicate`다.
- 같은 세션에서 `sample_id` 또는 `센서+대역+시각`이 겹치는데 내용이 다르면 `WINDOW_CONFLICT`로 거부하고 기존 값을 유지한다.
- 같은 세션과 채널에서 대역 범위나 `window_seconds`가 바뀌면 `CHANNEL_SPEC_CONFLICT`다.
- 5,000건이 넘는 파일은 나누어 보내거나 서버 컴퓨터에서 `training_admin import`를 사용한다.

## 조회와 통계

### `GET /windows`

| 조건 | 설명 |
|---|---|
| `session_id`, `sensor_id`, `band_name`, `phase`, `ground_truth`, `source` | 같은 이름을 반복하면 그중 하나와 일치하는 데이터를 찾는다. |
| `start`, `end` | 시작은 포함하고 끝은 포함하지 않는다. |
| `date`, `tz` | 하루 단위 조회. 예: `date=2026-12-23&tz=Asia/Seoul`. `tz` 기본값은 UTC |
| `limit`, `after` | 한 번에 최대 1,000건, 기본 500건. 응답의 `next`를 `after`로 보낸다. `null`이면 끝이다. |

각 항목의 `record`는 계약 형식이다. `record.collection.ground_truth`는 아래 라벨 규칙을 적용한 값이고, C가 보낸 원래 값은 `reported_ground_truth`에 있다.

### `GET /stats`

`GET /windows`와 같은 조건을 사용한다. 세션, phase, 라벨, 출처, 센서·대역별 수량과 다음 품질 항목을 반환한다.

| `quality` 항목 | 의미 |
|---|---|
| `gaps` | 간격이 `stride_seconds`(기본 1초)의 1.5배를 넘은 횟수 |
| `normal_anomaly_overlaps` | 같은 세션·대역에서 정상과 이상 윈도우의 시간이 겹친 횟수 |
| `mean_above_max_rssi` | 평균 RSSI가 최대 RSSI보다 큰 윈도우 |
| `zero_dbm_values` | dBm 값이 정확히 0인 윈도우. 계산 실패를 0으로 기록했을 수 있다. |
| `phase_truth_mismatches` | 정상 구간이 `NORMAL`이 아니거나, 통제된 이상 구간이 `ANOMALY`가 아닌 윈도우 |
| `unverified_live` | 아직 검증하지 않은 `LIVE` 윈도우 |

`rejected_by_code`와 `labels_by_status`에는 `session_id` 조건만 적용된다. 수집 오류는 최근 10,000건까지 보관하며, 세션 ID를 읽지 못한 오류는 `session_id` 조건을 주면 빠진다.

## 라벨

| 데이터 | 적용되는 라벨 |
|---|---|
| 사람이 검증한 구간 | 검증한 값. 여러 개면 가장 최근 값 |
| `LIVE` | 검증 전까지 항상 `UNKNOWN`. C가 `NORMAL`로 보내도 같다. |
| 그 외 phase | C가 수집할 때 보낸 `ground_truth` |

### 오탐 검토 후보

감독관이 이벤트를 기각했다고 해서 정상으로 확정하지 않는다. 검토 후보로만 저장한다.

1. `POST /candidates/sync`: 운영 DB의 기각 기록을 후보로 복사한다. 자동으로 실행되지 않으므로 검토하기 전에 호출한다. 여러 번 호출해도 된다.
2. `GET /labels?status=CANDIDATE`: 후보를 조회한다. `window_count`는 연결된 윈도우 수다.
3. `GET /events/{event_id}/windows?margin_seconds=10`: 이벤트와 세션, 센서, 대역, 시각이 일치하는 특징을 조회한다. 기각하지 않은 이벤트에도 사용할 수 있다.
4. `POST /labels/{label_id}/decision`: 사람이 판정한다.

```json
{"status": "VERIFIED", "label": "NORMAL", "verified_by": "검토자 이름", "note": "허용된 장비로 확인"}
```

`status`는 `VERIFIED` 또는 `REJECTED`다. `VERIFIED`에는 `label`(`NORMAL` 또는 `ANOMALY`)이 필요하다. 진행 중인 이벤트는 409 `EVENT_ACTIVE`이므로 종료 후 다시 동기화한다. 감독관이 기각을 취소하면 후보는 `WITHDRAWN`이 된다. 이미 판정한 라벨은 동기화로 바뀌지 않는다.

`verified_by`는 보낸 값을 그대로 기록하며, 서버가 본인 여부를 확인하지는 않는다.

### 직접 라벨 등록 `POST /labels`

```json
{"session_id": "exam-1", "sensor_id": "sensor-01", "band_name": "wifi-2g",
 "start_at": "2026-12-23T04:00:00Z", "end_at": "2026-12-23T04:10:00Z",
 "label": "NORMAL", "verified_by": "검토자 이름"}
```

`timestamp`가 시작과 끝 사이(양 끝 포함)인 윈도우에 적용된다.

## A: 데이터셋

### 만들기 `POST /datasets`

```json
{
  "name": "room-a",
  "created_by": "A",
  "filters": {
    "session_ids": ["baseline-night-01"],
    "phases": ["BASELINE_EMPTY", "BASELINE_PRE_EXAM"],
    "sources": ["REAL"],
    "start": "2026-12-20T00:00:00Z"
  }
}
```

- `filters`에는 `session_ids`, `sensor_ids`, `band_names`, `phases`, `ground_truths`, `sources`, `start`, `end`를 쓸 수 있다.
- `ground_truths`의 기본값은 `["NORMAL", "ANOMALY"]`다. 검증되지 않은 데이터는 `UNKNOWN`을 명시해야 포함된다.
- 같은 이름으로 만들면 버전이 1씩 올라간다. 직전 버전과 내용이 같으면 새로 만들지 않고 `"result": "unchanged"`를 반환한다.
- 데이터가 많으면 만드는 동안(합성 데이터 20만 건에서 약 5초) 특징 저장 요청이 대기한다.
- 만든 뒤에 데이터나 라벨이 추가되어도 기존 버전의 내용은 바뀌지 않는다.
- 409 `EMPTY_DATASET`: 조건에 맞는 데이터가 없다.
- 409 `CHANNEL_SPEC_CONFLICT`: 같은 센서·대역의 범위나 윈도우 길이가 서로 다르다. A의 학습 코드도 이런 데이터를 거부한다.
- 409 `MIXED_SOURCES`: 합성 데이터와 다른 데이터가 섞였다. `sources`를 지정한다.

### 받기

| 경로 | 결과 |
|---|---|
| `GET /datasets?name=room-a` | 버전 목록과 구성 |
| `GET /datasets/room-a/1` | 버전 하나의 구성 |
| `GET /datasets/room-a/1/export` | 시간순 JSONL |

```bash
curl -f -o data/dev.jsonl http://127.0.0.1:8000/internal/v1/training/datasets/room-a/1/export
sha256sum data/dev.jsonl   # 응답 헤더 X-Dataset-SHA256, 데이터셋의 sha256과 같아야 한다.
rf-model evaluate data/dev.jsonl --output artifacts/comparison.json --save-best artifacts/best.joblib
```

- 서로 다른 세션의 `sample_id`가 겹치면 `세션ID:sample_id`로 바꿔 내보낸다.
- 전송 중 오류가 발생하면 연결이 비정상 종료된다. `curl`이 실패했거나 해시가 다르면 파일을 사용하지 않는다.
- 학습에 충분한 수량인지는 A가 판단한다.
- **검증한 `LIVE` 데이터도 `phase`는 `LIVE`로 유지된다.** A의 현재 학습 코드는 `BASELINE_*` 구간만 학습하므로 이 데이터를 사용하지 않는다. 사용 여부와 방법은 A가 정한다.

## 관리

저장소 루트에서 실행한다. 운영 DB는 열지 않는다.

```bash
.venv/bin/python -m rf_backend.training_admin init              # 없으면 만든다
.venv/bin/python -m rf_backend.training_admin check             # 무결성 검사
.venv/bin/python -m rf_backend.training_admin backup [파일]      # 기본 위치: backend/data/backups/
.venv/bin/python -m rf_backend.training_admin restore 파일
.venv/bin/python -m rf_backend.training_admin reset             # 빈 DB로 초기화
.venv/bin/python -m rf_backend.training_admin import 파일.jsonl
.venv/bin/python -m rf_backend.training_admin export 이름 버전 파일.jsonl
```

- `backup`은 서버가 실행 중일 때도 사용할 수 있다. `POST /backup`도 같은 위치에 사본을 만든다. 백업은 자동으로 실행되거나 삭제되지 않는다.
- **`restore`와 `reset`은 서버를 종료한 뒤 실행한다.** 기존 DB는 삭제하지 않고 `.before-restore-*`, `.before-reset-*` 이름으로 보관한다.
- `GET /health`로 연결 상태와 파일 크기를 확인한다.

## 테이블

| 테이블 | 내용 |
|---|---|
| `collection_sessions` | 수집 세션, 출처, 특징 계산 설정, 원본 위치와 해시 |
| `sensor_metadata` | 세션별 센서 장비, 안테나, 좌표 |
| `feature_windows` | 9개 특징과 수집 메타데이터. 저장 후 변경하지 않는다. |
| `data_labels` | 검토 후보와 사람이 검증한 라벨 |
| `datasets`, `dataset_samples` | 데이터셋 버전과 고정된 표본·라벨 |
| `ingest_errors` | 거부한 데이터의 이유. 계약의 "수집 오류로 별도 기록" 요구에 따라 추가했다. |

운영 DB와는 외래키나 `ATTACH` 없이 `session_id`, `sensor_id`, `band_name`, `timestamp`, `event_id` 값으로만 연결한다.
