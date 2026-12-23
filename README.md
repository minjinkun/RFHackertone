# RFHackertone Dashboard Contract

RF 기반 이상징후 탐지 결과를 감독관 대시보드에 전달하기 위한 계약 저장소다. 모델 구현과 대시보드 스타일은 이 저장소에서 정하지 않는다.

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
