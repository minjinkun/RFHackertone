# A 모델에서 B 서버로 이벤트 보내기

## 이전 연동 작업 기록

아래 요청은 B가 `eba8c78`에서 완료했다. 현재 작업은 [B 역할 문서](roles/B_BACKEND.md)에서 확인한다.

```text
난 B 역할이야. b/backend에서 AGENTS.md와 B 역할 문서를 읽고 A 모델 연동을 마무리해줘.

A의 rf-model send는 센서 점수와 model_version을 POST /internal/v1/predictions로 보낸다. 통합 event_upsert와 event_closed는 POST /internal/v1/messages로 보낸다. --end-session을 쓰면 열린 이벤트를 닫고 PUT /internal/v1/session으로 같은 세션을 FINISHED 처리한다.

1. A와 연동할 때 RF_EVENT_SOURCE=model로 실행하도록 문서화해줘. 기존 derive 모드도 유지해줘.
2. 센서의 마지막 상태가 ALERT이면 세션 종료 후에도 전체 경고가 남는 문제가 있어. FINISHED 세션은 스냅샷과 SSE 재연결 후에도 현재 경고가 남지 않도록 해줘. 점수 이력과 리뷰는 보존해줘. 진행 중인 세션에서 한 이벤트가 닫혀도 다른 대역의 경고는 유지해야 해.
3. GET /api/v1/dashboard/snapshot 응답에 X-RF-Event-Source 헤더로 model 또는 derive를 알려줘. A가 첫 전송 전에 모드를 확인할 수 있어. JSON 계약은 그대로 유지해줘.
4. 두 센서 WATCH → 통합 ALERT 한 건 → 리뷰 → 이벤트 종료 → 세션 종료 흐름을 검증해줘. 모델 버전, 중복 전송, 재연결도 테스트해줘.

A 코드와 공유 스키마는 유지하고 b/backend에 푸시한 뒤 커밋과 검증 결과를 알려줘.
```

## 실행

B는 `b/backend`에서 다음과 같이 서버를 실행한다. 기본 주소는 `http://127.0.0.1:8000`이다.

```bash
python -m pip install -e "backend[dev]"
RF_EVENT_SOURCE=model python -m rf_backend
```

A는 `a/model-baseline`에서 모델 파일과 C가 제공한 **한 세션**의 특징 JSONL을 사용한다. 아래 예시는 서로 다른 시각 사이에 1초씩 기다리며 파일을 재생한다. 경로는 실제 파일에 맞춘다.

```bash
python -m pip install -e ".[dev]"
rf-model send artifacts/best.joblib data/replay.jsonl --interval 1 --end-session
```

- `--url`로 B 서버 주소를 지정할 수 있다. B가 `RF_INGEST_TOKEN`을 설정했다면 A도 같은 환경 변수를 설정한다. 토큰은 저장소에 올리지 않는다.
- 파일은 기본적으로 `REPLAY`로 등록한다. `--interval`을 생략하면 대기 없이 보낸다. 원본 시각은 그대로 유지한다.
- 실시간 입력은 C가 시간순으로 쓰는 JSONL을 `rf-model send artifacts/best.joblib -`의 표준 입력에 연결한다. 기본 모드는 `LIVE`다. 같은 시각의 센서 관측을 묶기 위해 다음 시각의 첫 줄이나 입력 종료를 기다린다. `--mode`로 모드를 직접 지정할 수 있다.
- 세션 동안 하나의 프로세스를 유지한다. 입력 종료 시 활성 이벤트와 세션까지 닫으려면 `--end-session`을 쓴다. 프로세스를 다시 시작하면 모델의 최근 점수 기록이 초기화된다. 중단된 세션은 동일한 모델로 처음부터 재생해야 같은 이벤트 ID를 복원할 수 있다.
- 서버에 다른 진행 중인 세션이 있거나 같은 ID의 세션이 이미 끝났다면 전송을 중단한다. 각 실험에는 새 세션 ID를 쓴다.

## 확인할 사항

| B에서 확인할 곳 | 기대 결과 |
|---|---|
| `GET /api/v1/dashboard/snapshot` | 세션 ID, 모델 버전, 센서별 점수 이력이 입력과 일치한다. |
| `GET /api/v1/dashboard/stream` | 같은 대역에서 두 센서가 함께 경고하면 같은 이벤트 ID로 통합 경고 한 건을 갱신한다. |
| 리뷰 후 재전송 | 같은 센서·대역·시각의 점수와 메시지 ID가 중복되지 않고 기존 리뷰가 유지된다. |
| `--end-session` 실행 후 | 열린 이벤트가 최근 이벤트로 이동하고 세션은 `FINISHED`가 된다. 활성 이벤트가 없으면 전체 경고가 해제된다. |

B가 `X-RF-Event-Source: derive`를 반환하면 A는 데이터를 보내기 전에 중단한다. B의 `6840ec8` 버전에는 이 헤더가 없다. 이 버전에서는 경고를 출력하고 전송을 계속하므로 **실행 전에 B의 model 설정을 확인한다.** derive로 실행하면 첫 통합 이벤트가 HTTP 409 `EVENT_SOURCE_MISMATCH`로 거부되기 전에 센서별 이벤트가 생성될 수 있다.

전송 중 연결 오류나 일시적인 서버 오류가 발생하면 같은 요청을 최대 세 번 다시 보낸다. 최종 실패 시 종료 코드는 2다. 이미 수신한 데이터는 B에 남는다.

## 통합 테스트

A와 B를 각각 체크아웃한 상태에서 A의 가상환경에 B 패키지를 추가한다. 아래는 B의 작업 폴더가 `../rf-b`인 경우다.

```bash
python -m pip install -e ".[dev]" -e "../rf-b/backend[dev]"
python -m pytest -q tests/test_delivery.py tests/test_model_workflow.py
```

테스트는 임시 SQLite 파일과 로컬 서버를 사용한다. B 패키지가 없으면 실제 서버를 사용하는 파일·표준 입력 테스트 두 건을 건너뛴다. 합성 입력으로 메시지 전달과 상태 변화를 검증하며 실측 오탐률은 별도 평가한다.
