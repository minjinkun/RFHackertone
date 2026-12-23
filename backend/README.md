# 백엔드 및 통합 API

A 모델의 점수와 상태를 저장하고, `docs/CONTRACTS.md`의 snapshot, SSE, 리뷰 API를 D에 제공한다. E의 위치추정 결과도 저장하고 전달한다. FastAPI와 SQLite를 사용한다.

## 실행

저장소 루트에서 실행한다.

```bash
python3 -m venv .venv
.venv/bin/pip install -e "backend[dev]"
.venv/bin/python -m rf_backend --demo   # 모델 없이 계약 예시를 재생
.venv/bin/python -m rf_backend          # A 모델의 출력을 받는 실제 모드
cd backend && ../.venv/bin/pytest
```

기본 주소는 `http://127.0.0.1:8000`이다. demo 모드는 예시의 시각을 현재 시각으로 옮기고 세션을 `REPLAY`로 표시한다. 처음부터 다시 재생하려면 `curl -X POST http://127.0.0.1:8000/internal/v1/demo/restart`를 실행한다.

## A 모델 연결

A가 여러 센서를 통합해 만든 이벤트를 받으려면 **반드시 `model` 모드로 실행한다.** 기본값인 `derive` 모드에서는 A의 이벤트를 409 `EVENT_SOURCE_MISMATCH`로 거부한다.

```bash
RF_EVENT_SOURCE=model .venv/bin/python -m rf_backend
curl -sD - -o /dev/null http://127.0.0.1:8000/api/v1/dashboard/snapshot | grep -i x-rf-event-source
```

A는 다음 순서로 보낸다.

1. snapshot 응답의 `X-RF-Event-Source` 헤더가 `model`인지 확인한다. 아니면 전송을 중단한다.
2. `PUT /internal/v1/session`으로 세션을 `RUNNING`으로 등록한다.
3. 센서별 점수와 `model_version`을 `POST /internal/v1/predictions`로 보낸다. 모델 버전은 이 경로로만 전달된다.
4. 통합 `event_upsert`와 `event_closed`를 `POST /internal/v1/messages`로 한 건씩 보낸다. 점수는 3번에서 보냈으므로 `score_update`는 보내지 않아도 된다.
5. 마지막 이벤트를 닫은 뒤 2번과 같은 `session`에서 `status`만 `FINISHED`로 바꿔 다시 보낸다.

응답을 받지 못하면 같은 요청을 그대로 다시 보내도 된다. 이미 처리한 점수와 메시지는 `duplicate`로 응답한다.

### 세션 종료

- `FINISHED`가 되면 센서의 마지막 상태가 `ALERT`여도 `overall_state`와 대역 상태를 `NORMAL`로 표시한다. 점수 이력, 이벤트, 리뷰는 바꾸지 않는다.
- 닫히지 않은 이벤트가 있으면 그 이벤트와 해당 대역의 경고는 유지한다. 나중에 `event_closed`를 받으면 해제한다. 서버가 이벤트를 대신 닫지 않으므로 `derive` 모드에서도 `NORMAL` 점수를 받아야 닫힌다.
- 종료 후 늦게 도착한 점수는 이력에만 저장하며 경고를 다시 켜지 않는다.

### 통합 이벤트 없이 점수만 재생

`derive` 모드에서는 점수 파일만으로 센서·대역별 이벤트를 만든다.

```bash
.venv/bin/python -m rf_backend
.venv/bin/rf-model score model.joblib live.jsonl --output predictions.jsonl
.venv/bin/python -m rf_backend.feed predictions.jsonl --interval 1
```

### 입력 경로

입력용 경로는 대시보드 계약에 포함되지 않는 내부 API다.

| 경로 | 용도 |
|---|---|
| `PUT /internal/v1/session` | 세션과 센서 이름·위치 등록. 본문은 `{"session": {...}, "sensors": [{"sensor_id", "display_name", "location"}]}` |
| `POST /internal/v1/predictions` | `rf-model score` 출력 한 건 또는 배열 |
| `POST /internal/v1/messages` | 계약의 stream 메시지. 센서 오류, 모델 상태, A가 만든 이벤트를 전달할 때 사용 |

등록하지 않은 센서도 점수가 들어오면 자동으로 추가되며, 이때는 센서 ID를 이름으로 표시한다.

### 이벤트 생성 방식

- `RF_EVENT_SOURCE=derive`(기본값): A의 `state`가 `NORMAL`을 벗어난 연속 구간을 센서·대역별 이벤트 하나로 기록한다. 점수 임계값은 사용하지 않는다. 점수 출력에는 측정값과 기준값이 없어 `evidence`는 비어 있다.
- `RF_EVENT_SOURCE=model`: A의 통합 이벤트(`event_upsert`, `event_closed`)만 기록한다. 점수의 상태로 이벤트를 만들지 않는다. A와 연동할 때 사용한다.

## E 위치 엔진 연결

위치는 이 서버에서 계산하지 않는다. E는 별도 프로세스로 실행하며 아래 경로를 사용한다.

| 경로 | 용도 |
|---|---|
| `POST /api/v1/location/observations` | 계약의 센서 관측 등록. 성공하면 202를 반환한다. |
| `GET /internal/v1/location/observations?after=0` | 쌓인 관측을 순서대로 조회. 응답의 `next`를 다음 `after`로 사용한다. 한 번에 최대 200건을 반환한다. |
| `POST /internal/v1/location/estimates` | 계약의 추정 결과 한 건 등록 |

- 입력 경로는 내부 API와 같은 권한(같은 컴퓨터 또는 `RF_INGEST_TOKEN`)을 요구한다.
- `event_id`는 현재 세션에 있어야 하고, 관측의 `band_name`은 이벤트의 대역과 같아야 한다.
- 같은 이벤트에 다른 `track_id`를 보내면 409를 반환한다. 더 오래된 결과는 `ignored`로 처리한다.
- `LOST`이면 `position`은 `null`이어야 한다.
- 진행 중인 이벤트의 결과가 `RF_LOCATION_LOST_S` 동안 없으면 서버가 `UNAVAILABLE`, `LOST`로 바꿔 알린다. 추적을 유지하려면 이보다 짧은 간격으로 보내야 한다. 종료된 이벤트의 마지막 위치는 바꾸지 않는다.

## 교실 구조도 공유

감독관의 휴대폰끼리 교실 구조도를 함께 쓰기 위한 API다. 시험 세션이 바뀌어도 지우지 않는다.

| 경로 | 용도 |
|---|---|
| `GET /api/v1/rooms` | 저장된 교실의 배열. `savedAt`이 큰 것부터 나오고, 없으면 `[]`다. |
| `PUT /api/v1/rooms` | 교실 하나를 저장하고 저장한 내용을 그대로 200으로 돌려준다. 학교·건물·강의실이 같으면 덮어쓴다. |

```json
{"name": {"school": "세종대학교", "building": "광개토관", "room": "101"}, "layout": {"rows": 3, "cols": 4}, "savedAt": 1798001125000}
```

- `layout`은 JSON 객체면 되고 서버가 해석하거나 고치지 않는다. `savedAt`은 정수(epoch 밀리초)다.
- `name`의 세 필드는 모두 있어야 한다. `school`과 `building`은 빈 문자열이어도 되고 `room`은 안 된다. 앞뒤 공백만 다르면 같은 교실로 본다.
- `savedAt`을 비교하지 않고 나중에 도착한 요청으로 덮어쓴다. 형식이 틀리면 400, 1MB를 넘으면 413이다.
- 인증이 없어 같은 네트워크의 누구나 읽고 덮어쓸 수 있다. 삭제 API는 없다.
- demo 모드는 메모리에만 저장하므로 서버를 끄면 교실도 사라진다.

## AI 학습용 DB

특징 데이터, 라벨, 데이터셋은 운영 DB와 분리된 `rf_training.sqlite3`에 저장한다. API와 백업·복구 방법은 [학습 데이터 API 명세](TRAINING_API.md)에 있다.

- 학습용 DB는 전용 스레드와 별도 연결로만 사용한다. 파일이 손상되거나 잠기면 `/internal/v1/training` 경로만 503을 반환한다.
- 서버를 시작할 때는 열지 않고 첫 요청에서 만든다. demo 모드는 종료할 때 삭제되는 임시 파일을 사용한다.

## 설정

| 환경 변수 | 기본값 | 용도 |
|---|---|---|
| `RF_DB_PATH` | `backend/data/rf.sqlite3` | DB 파일 경로 |
| `RF_TRAINING_DB_PATH` | `backend/data/rf_training.sqlite3` | 학습용 DB 파일 경로. `RF_DB_PATH`와 달라야 한다. |
| `RF_TRAINING_MIN_FREE_MB` | 512 | 남은 디스크 공간이 이보다 적으면 학습 데이터 저장을 거부한다. |
| `RF_EVENT_SOURCE` | `derive` | 이벤트 생성 방식 |
| `RF_INGEST_TOKEN` | 없음 | 내부 API의 Bearer 토큰. 없으면 같은 컴퓨터의 요청만 받는다. |
| `RF_CORS_ORIGINS` | 없음 | 허용할 출처를 쉼표로 구분 |
| `RF_SENSOR_STALE_S`, `RF_SENSOR_OFFLINE_S` | 5, 30 | 센서를 지연, 연결 안 됨으로 바꾸는 시간(초) |
| `RF_MODEL_OFFLINE_S` | 15 | 모델을 중단됨으로 바꾸는 시간(초) |
| `RF_LOCATION_LOST_S` | 5 | 위치 추적을 LOST로 바꾸는 시간(초) |

snapshot, 위치 조회, 리뷰 API에는 계약상 인증이 없다. `--host 0.0.0.0`으로 열면 같은 네트워크의 누구나 조회하고 리뷰할 수 있다.

## D가 알아야 할 동작

- heartbeat는 연결 직후와 메시지가 없는 5초마다 보낸다. heartbeat에는 SSE `id`가 없다.
- 스트림을 먼저 연 다음 snapshot을 받아야 그 사이의 변경을 놓치지 않는다.
- 세션, 센서 목록 또는 모델 버전이 바뀌거나, 세션 종료 후 점수나 이벤트 종료가 도착하면 서버가 스트림을 끊는다. 이를 전달하는 메시지가 계약에 없으므로 다시 연결하고 snapshot을 받아야 한다.
- 재전송할 수 없는 `Last-Event-ID`를 받으면 `RESYNC_REQUIRED` 코드의 `error` 메시지를 보낸다.
- 리뷰가 저장되면 활성 이벤트는 `event_upsert`, 종료된 이벤트는 `event_closed`로 알린다. RF 필드와 `updated_at`은 바뀌지 않는다.
- 감독관 인증이 없으므로 `reviewed_by`는 항상 `null`이다.

### 위치

- `GET /api/v1/events/{event_id}/location`은 최신 결과를 반환한다. 아직 결과가 없으면 404와 `LOCATION_NOT_FOUND`를 반환한다.
- `GET /api/v1/location/stream`의 SSE 이벤트 이름은 `location_estimate`이고, 데이터는 `location.estimate` 문서다. 연결하면 진행 중인 이벤트의 현재 위치부터 보낸다.
- 계약에 위치 스트림의 heartbeat가 없어 연결 유지용 SSE 주석만 보낸다. `EventSource`에서는 이 주석을 볼 수 없다.
- 마지막 정상 시각은 계약에 필드가 없으므로 화면에서 마지막 `FIXED` 결과의 `timestamp`를 보관해야 한다.
- 위치 엔진 상태는 snapshot 계약에 필드가 없어 `LOST`로만 드러난다.

## 제약

프로세스 하나로 실행해야 한다. 여러 worker로 실행하면 다른 worker의 변경을 실시간으로 전달하지 못한다.
