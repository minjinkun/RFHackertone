# 5인 역할과 인수인계

## 역할

| 역할 | 책임 | 주 소유 영역 |
|---|---|---|
| A | 이상치 모델, 점수 보정, 탐지 상태 | `src/rfhackertone/model/`, `model/` |
| B | 백엔드 API, 실시간 이벤트, 통합 | `backend/`, `service/` |
| C | RF 데이터 수집, 윈도우 생성, 특징 전처리 | `collector/`, `preprocessing/` |
| D | 설명 애니메이션과 감독관용 애플리케이션 UI | `assets/explainer/`, `app/`, `dashboard/` |
| E | RSSI 다변측량 기반 위치추정과 추적 | `src/rfhackertone/location/`, `location/` |

`contracts/`와 계약 문서는 공동 소유다. 계약 변경은 생산자와 소비자가 모두 확인한 뒤 반영한다.

## 연결 관계

```text
C 데이터 수집·전처리 ─────► A 이상치 모델·탐지 상태
        │                          │ 이벤트
        │ 센서 좌표·RSSI           ▼
        └─────────────────────► E 위치추정·추적
                                   │ 위치·불확실성
A 이벤트 ──────────────────────► B 백엔드·실시간 API ─────► D 앱 UI
                                   │
                                   └──── 검증된 처리 흐름 ─────► D 설명 애니메이션
```

## 인수인계 기준

### C → A

- `contracts/model.feature-window.schema.json`을 통과하는 JSONL
- 수집 세션, 센서 위치, 대역, 전처리 설정 기록
- 정상 데이터와 통제된 이상 데이터의 구분
- 결측, 중단, 설정 변경 사항이 포함된 수집 보고서

### A → B

- 센서·대역별 0~1 이상 점수
- `NORMAL`, `OBSERVE`, `WATCH`, `ALERT` 상태
- 이벤트 ID, 시작·종료 시각, 탐지 근거
- 모델 버전과 지원하는 특징 계약 버전

### B → D

- `GET /api/v1/dashboard/snapshot`
- `GET /api/v1/dashboard/stream` SSE
- `POST /api/v1/events/{event_id}/review`
- `contracts/dashboard.*.schema.json`과 일치하는 응답

### C·A·B → E

- 활성 이벤트 ID와 대역
- 센서 좌표, 같은 시각의 RSSI와 보정 계수
- `location.observation` 입력
- `location.estimate` 위치, 불확실성 및 진단 출력

### A·B·C·E → D

- 실제 구현과 일치하는 처리 순서
- 검증된 용어와 화면 캡처
- 실제 측정 결과와 합성 예시의 구분
- 이벤트와 위치추정 결과의 불확실성

## 충돌 방지

- 각 역할은 자신의 디렉터리에서 작업한다.
- 공유 계약은 별도 커밋으로 변경한다.
- 다른 역할의 코드를 고쳐야 하면 변경 이유와 영향을 PR에 남긴다.
- 대용량 RF 원본과 렌더링 결과는 Git에 바로 올리지 않는다.
- `ALERT`를 부정행위 확정으로 표현하지 않는다.
