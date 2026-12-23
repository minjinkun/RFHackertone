# RFHackertone

시험장의 정상 RF 환경과 다른 무선 활동을 찾는 모델과, 탐지 이벤트를 확인·추적하는 감독관용 애플리케이션을 설계하는 해커톤 프로젝트다. 시스템은 부정행위를 확정하지 않는다. 감독관이 확인할 이상징후와 위치 범위를 제공한다.

## 5인 역할

| 역할 | 담당 |
|---|---|
| A | 이상치 모델, 점수 보정, 탐지 상태 |
| B | 백엔드 API, 실시간 이벤트, 시스템 통합 |
| C | RF 데이터 수집, 윈도우 생성, 특징 전처리 |
| D | 설명 애니메이션과 감독관용 애플리케이션 UI |
| E | RSSI 다변측량 기반 위치추정·추적 |

세부 경계와 인수인계는 [`docs/TEAM.md`](docs/TEAM.md)에 정리돼 있다.

## AI 에이전트로 시작하기

저장소를 연 뒤 자신의 역할을 정확히 알려준다.

```text
난 A 역할이야. AGENTS.md와 A 역할 문서를 읽고 다음 미완료 작업을 진행해줘.
난 B 역할이야. AGENTS.md와 B 역할 문서를 읽고 다음 미완료 작업을 진행해줘.
난 C 역할이야. AGENTS.md와 C 역할 문서를 읽고 다음 미완료 작업을 진행해줘.
난 D 역할이야. AGENTS.md와 D 역할 문서를 읽고 다음 미완료 작업을 진행해줘.
난 E 역할이야. AGENTS.md와 E 역할 문서를 읽고 다음 미완료 작업을 진행해줘.
```

에이전트는 `TASKS.md`에서 해당 역할의 작업만 선택한다. 공유 계약 변경이 필요하면 생산자와 소비자에게 미치는 영향을 먼저 기록한다.

## 역할 문서

- [A: 모델 및 탐지 정책](docs/roles/A_MODEL.md)
- [B: 백엔드 및 통합 API](docs/roles/B_BACKEND.md)
- [C: RF 데이터 수집 및 전처리](docs/roles/C_DATA.md)
- [D: 설명 애니메이션 및 애플리케이션 UI](docs/roles/D_PRODUCT_UI.md)
- [E: RF 위치추정 및 추적](docs/roles/E_LOCATION.md)

## 주요 계약

- C → A: [`docs/MODEL_INPUT_CONTRACT.md`](docs/MODEL_INPUT_CONTRACT.md)
- B → D: [`docs/CONTRACTS.md`](docs/CONTRACTS.md)
- C·A·B → E → D: [`docs/LOCATION_DESIGN.md`](docs/LOCATION_DESIGN.md)
- 기계 판독 스키마: [`contracts/`](contracts)

## A 개발 명령

```bash
python3 -m venv .venv
source .venv/bin/activate
python -m pip install -e ".[dev]"

rf-model train collected-features.jsonl artifacts/model.joblib
rf-model score artifacts/model.joblib validation-features.jsonl
rf-model evaluate collected-features.jsonl --output artifacts/evaluation.json
```

센서·대역별 학습 20개와 보정 10개 윈도우는 코드 실행을 위한 최솟값일 뿐이다. 실제 성능은 C가 수집한 정상·통제된 이상 데이터로 따로 평가한다.
