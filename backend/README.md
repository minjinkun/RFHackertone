# 백엔드 및 통합 API

A 모델의 점수와 상태를 저장하고, `docs/CONTRACTS.md`의 snapshot, SSE, 리뷰 API를 D2에 제공한다. FastAPI와 SQLite를 사용한다.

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

```bash
.venv/bin/rf-model score model.joblib live.jsonl --output predictions.jsonl
.venv/bin/python -m rf_backend.feed predictions.jsonl --interval 1
```

입력용 경로는 대시보드 계약에 포함되지 않는 내부 API다.

| 경로 | 용도 |
|---|---|
| `PUT /internal/v1/session` | 세션과 센서 이름·위치 등록. 본문은 `{"session": {...}, "sensors": [{"sensor_id", "display_name", "location"}]}` |
| `POST /internal/v1/predictions` | `rf-model score` 출력 한 건 또는 배열 |
| `POST /internal/v1/messages` | 계약의 stream 메시지. 센서 오류, 모델 상태, A가 만든 이벤트를 전달할 때 사용 |

등록하지 않은 센서도 점수가 들어오면 자동으로 추가되며, 이때는 센서 ID를 이름으로 표시한다.

### 이벤트 생성 방식

- `RF_EVENT_SOURCE=derive`(기본값): A의 `state`가 `NORMAL`을 벗어난 연속 구간을 센서·대역별 이벤트 하나로 기록한다. 점수 임계값은 사용하지 않는다. 현재 A 출력에 측정값과 기준값이 없어 `evidence`는 비어 있다.
- `RF_EVENT_SOURCE=model`: A의 변환기(A6)가 `event_upsert`와 `event_closed`를 직접 보낼 때 사용한다.

## 설정

| 환경 변수 | 기본값 | 용도 |
|---|---|---|
| `RF_DB_PATH` | `backend/data/rf.sqlite3` | DB 파일 경로 |
| `RF_EVENT_SOURCE` | `derive` | 이벤트 생성 방식 |
| `RF_INGEST_TOKEN` | 없음 | 내부 API의 Bearer 토큰. 없으면 같은 컴퓨터의 요청만 받는다. |
| `RF_CORS_ORIGINS` | 없음 | 허용할 출처를 쉼표로 구분 |
| `RF_SENSOR_STALE_S`, `RF_SENSOR_OFFLINE_S` | 5, 30 | 센서를 지연, 연결 안 됨으로 바꾸는 시간(초) |
| `RF_MODEL_OFFLINE_S` | 15 | 모델을 중단됨으로 바꾸는 시간(초) |

snapshot과 리뷰 API에는 계약상 인증이 없다. `--host 0.0.0.0`으로 열면 같은 네트워크의 누구나 조회하고 리뷰할 수 있다.

## D2가 알아야 할 동작

- heartbeat는 연결 직후와 메시지가 없는 5초마다 보낸다. heartbeat에는 SSE `id`가 없다.
- 스트림을 먼저 연 다음 snapshot을 받아야 그 사이의 변경을 놓치지 않는다.
- 세션, 센서 목록 또는 모델 버전이 바뀌면 서버가 스트림을 끊는다. 이를 전달하는 메시지가 계약에 없으므로 다시 연결하고 snapshot을 받아야 한다.
- 재전송할 수 없는 `Last-Event-ID`를 받으면 `RESYNC_REQUIRED` 코드의 `error` 메시지를 보낸다.
- 리뷰가 저장되면 활성 이벤트는 `event_upsert`, 종료된 이벤트는 `event_closed`로 알린다. RF 필드와 `updated_at`은 바뀌지 않는다.
- 감독관 인증이 없으므로 `reviewed_by`는 항상 `null`이다.

## 제약

프로세스 하나로 실행해야 한다. 여러 worker로 실행하면 다른 worker의 변경을 실시간으로 전달하지 못한다.
