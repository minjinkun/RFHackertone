# 대시보드 API 계약 1.0

기계 판독 원본은 `contracts/*.schema.json`이다. 이 문서는 전송 방식과 필드 의미를 설명한다.

## 기본 규칙

- API prefix: `/api/v1`
- 시간: UTC ISO 8601
- 점수 범위: `0.0`부터 `1.0`
- 현재 계약 버전: `1.0`
- JSON 응답의 `Content-Type`: `application/json`
- 스키마에 없는 필드는 계약 오류로 기록한다.
- 대시보드는 알 수 없는 `schema_version`을 지원된 것으로 가정하면 안 된다.
- `null`은 측정값 없음 또는 판단 불가를 뜻한다. 숫자 `0`과 다르다.

## 상태 정의

### RF 상태

| 값 | 의미 |
|---|---|
| `NORMAL` | 현재 기준에서 유의한 이상징후 없음 |
| `OBSERVE` | 짧거나 약한 변화가 있어 관찰 중 |
| `WATCH` | 지속되는 이상징후가 있어 감독관 확인 권장 |
| `ALERT` | 강하거나 복수 센서에서 확인된 이상징후 |

화면은 `anomaly_score`를 자체 임계값과 비교해 상태를 다시 계산하지 않는다. 서버가 준 `state`를 사용한다.

### 이벤트 상태

| 값 | 의미 |
|---|---|
| `ACTIVE` | 모델이 아직 같은 이상징후를 추적 중 |
| `RESOLVED` | 모델이 이벤트 종료를 판단함 |

### 감독관 리뷰 상태

| 값 | 의미 |
|---|---|
| `UNREVIEWED` | 아직 확인하지 않음 |
| `ACKNOWLEDGED` | 감독관이 이벤트를 확인함 |
| `DISMISSED` | 감독관이 확인 후 조치 불필요로 표시함 |

리뷰 상태는 이벤트 상태와 별개다. 감독관이 `DISMISSED`로 바꿔도 모델의 `ACTIVE` 이벤트가 종료되는 것은 아니다.

### 센서 상태

| 값 | 의미 |
|---|---|
| `ONLINE` | 정상적으로 데이터를 받고 있음 |
| `STALE` | 마지막 데이터가 허용 지연을 넘김 |
| `OFFLINE` | 연결되지 않음 |
| `ERROR` | 센서 또는 수집 파이프라인 오류 |

`STALE` 판정 시간은 서버가 관리한다. 대시보드는 서버가 준 상태와 `last_seen_at`을 표시한다.

## 1. 초기 상태

```http
GET /api/v1/dashboard/snapshot
```

응답은 `contracts/dashboard.snapshot.schema.json`을 따른다. 앱 시작, 실시간 연결 복구, 데이터 불일치 발생 시 snapshot을 다시 받는다.

```http
200 OK
ETag: "snapshot-20261223-132015-120"
```

클라이언트는 `generated_at`보다 오래된 실시간 메시지로 현재 상태를 덮어쓰지 않는다.

## 2. 실시간 변경

```http
GET /api/v1/dashboard/stream
Accept: text/event-stream
```

SSE의 각 `data`는 `contracts/dashboard.stream-message.schema.json`을 따른다.

```text
id: msg-000043
event: event_upsert
data: { ...JSON... }
```

메시지 종류:

| `type` | 동작 |
|---|---|
| `system_status` | 시스템, 모델, 세션 상태 갱신 |
| `sensor_status` | 센서 한 개의 상태 갱신 |
| `score_update` | 센서·대역별 현재 점수 및 시계열 추가 |
| `event_upsert` | `event_id` 기준 이벤트 생성 또는 갱신 |
| `event_closed` | 이벤트를 종료 상태로 이동 |
| `heartbeat` | 연결 생존과 서버 시각 확인 |
| `error` | 복구 가능 여부를 포함한 스트림 오류 |

처리 규칙:

- 같은 `message_id`는 한 번만 적용한다.
- 같은 `event_id`의 `event_upsert`는 기존 이벤트를 갱신한다.
- `event_closed`는 같은 이벤트를 활성 목록에서 제거하고 최근 목록에 둔다.
- 메시지 순서가 바뀌면 도메인 `timestamp` 또는 이벤트의 `updated_at`이 최신인 값을 유지한다.
- 연결이 끊기면 마지막 SSE ID를 `Last-Event-ID`로 보낼 수 있다.
- 서버가 재전송을 지원하지 않거나 공백이 확인되면 snapshot으로 다시 동기화한다.
- SSE를 구현하지 못한 MVP는 snapshot을 주기 조회할 수 있지만 데이터 형태는 바꾸지 않는다.

## 3. 이벤트 리뷰

```http
POST /api/v1/events/{event_id}/review
Content-Type: application/json
Idempotency-Key: review-evt-0042-01
```

요청은 `dashboard.review-request.schema.json`, 응답은 `dashboard.review-response.schema.json`을 따른다.

지원 동작:

- `ACKNOWLEDGE`: 감독관이 확인함
- `DISMISS`: 확인 후 조치 불필요로 표시
- `RESET`: 리뷰하지 않은 상태로 복원

리뷰 API는 RF 이벤트의 `state`, `status`, `anomaly_score`를 수정하지 않는다.

## 4. 위치추정 및 추적

E의 위치추정 입력과 출력은 dashboard 이벤트 계약과 분리한다.

```http
POST /api/v1/location/observations
GET  /api/v1/events/{event_id}/location
GET  /api/v1/location/stream
```

- observation 요청: `contracts/location.observation.schema.json`
- 현재 위치 및 stream 데이터: `contracts/location.estimate.schema.json`
- 위치 stream 전송 방식: SSE

같은 `event_id`는 같은 `track_id`를 유지한다. `UNAVAILABLE` 또는 `LOST` 상태에서 이전 위치를 현재 위치처럼 갱신하지 않는다. D는 위치 점과 함께 불확실성 타원, 품질과 마지막 정상 시각을 표시한다.

## 이벤트 근거

`reason_codes`는 필터와 로깅에 쓰는 안정적인 코드다. `explanation`은 화면에 바로 표시할 수 있는 짧은 설명이다. `evidence`는 상세 화면에 표시할 수 있는 비교값이다.

```json
{
  "reason_codes": ["OCCUPANCY_INCREASE", "PERSISTENT_SIGNAL"],
  "explanation": "평소보다 대역 점유율이 높고 12초 동안 지속됨",
  "evidence": [
    {"label": "대역 점유율", "current": 0.31, "baseline": 0.06, "unit": "ratio"}
  ]
}
```

대시보드는 알 수 없는 `reason_codes`가 와도 이벤트 자체를 버리지 않는다. `explanation`을 우선 표시한다.

## 오류 응답

REST 오류는 다음 형태를 사용한다.

```json
{
  "error": {
    "code": "EVENT_NOT_FOUND",
    "message": "Requested event does not exist",
    "request_id": "req-7c81"
  }
}
```

| HTTP | 코드 | 처리 |
|---:|---|---|
| 400 | `INVALID_REQUEST` | 입력을 고치기 전 재시도하지 않음 |
| 404 | `EVENT_NOT_FOUND` | snapshot으로 다시 동기화 |
| 409 | `REVIEW_CONFLICT` | 최신 이벤트를 다시 받은 뒤 표시 |
| 429 | `RATE_LIMITED` | 서버가 지정한 시간 뒤 재시도 |
| 500/503 | `SERVICE_UNAVAILABLE` | 연결 오류 표시 후 제한적으로 재시도 |

## 계약 변경

필드 추가·삭제, 타입 또는 상태 의미 변경은 계약 버전을 올려야 한다. 스키마를 바꾸면 대응하는 예시도 같은 커밋에서 수정한다.
