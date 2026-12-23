# RFHackertone Dashboard Contract

RF 기반 이상징후 모델과 감독관 대시보드의 데이터 계약을 함께 관리하는 저장소다. A는 모델을 구현하고 B는 계약에 맞춰 대시보드를 구현한다. 대시보드 스타일은 B가 정한다.

## A 역할로 시작하기

A는 수집 담당자가 전달한 특징 JSONL을 학습하고 이상 점수와 경고 상태를 만든다.

```text
난 A 역할이야. AGENTS.md와 docs/roles/A_MODEL.md를 읽고,
TASKS.md에서 A의 다음 작업을 진행해줘.
```

개발 환경과 기본 명령:

```bash
python3 -m venv .venv
source .venv/bin/activate
python -m pip install -e ".[dev]"

rf-model train collected-features.jsonl artifacts/model.joblib
rf-model score artifacts/model.joblib validation-features.jsonl
```

수집팀 입력 형식은 [`docs/MODEL_INPUT_CONTRACT.md`](docs/MODEL_INPUT_CONTRACT.md)와 `contracts/model.feature-window.schema.json`에 고정돼 있다. 코드 실행을 위한 기술적 최솟값은 센서·대역별 학습 20개와 보정 10개 윈도우다. 이 수량은 실제 성능을 보장하지 않는다.

## B 역할로 시작하기

저장소를 연 상태에서 AI 에이전트에게 다음처럼 요청한다.

```text
난 B 역할이야. AGENTS.md와 docs/roles/B_DASHBOARD.md를 읽고,
contracts/의 스키마와 예시를 기준으로 대시보드를 구현해줘.
스타일과 프레임워크는 네가 정하되 계약 필드와 상태 의미는 바꾸지 마.
```

B 역할은 대시보드를 구현한다. CSS, 색상, 컴포넌트 배치, 애니메이션, 웹 프레임워크는 B가 결정한다. 이 저장소가 고정하는 것은 다음뿐이다.

- 대시보드가 받아야 하는 데이터
- REST 및 실시간 메시지 형식
- 상태와 이벤트의 의미
- 연결 실패와 데이터 지연 시 동작
- 필수로 표시해야 하는 정보

## 문서

1. [`AGENTS.md`](AGENTS.md): 에이전트 행동 규칙
2. [`docs/PROJECT_SPEC.md`](docs/PROJECT_SPEC.md): 제품 범위
3. [`docs/CONTRACTS.md`](docs/CONTRACTS.md): API와 상태 의미
4. [`docs/roles/B_DASHBOARD.md`](docs/roles/B_DASHBOARD.md): B 역할 작업 지시서
5. [`TASKS.md`](TASKS.md): 구현 체크리스트

## 계약 파일

```text
contracts/
├── dashboard.snapshot.schema.json
├── dashboard.stream-message.schema.json
├── dashboard.review-request.schema.json
├── dashboard.review-response.schema.json
└── examples/
    ├── snapshot.live.json
    ├── stream.score-update.json
    ├── stream.event-upsert.json
    ├── stream.event-closed.json
    ├── review.request.json
    └── review.response.json
```

예시 데이터만으로도 백엔드 없이 화면 개발을 시작할 수 있다. 실제 백엔드는 같은 스키마를 반환해야 한다.
