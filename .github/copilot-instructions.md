# RFHackertone Copilot Instructions

항상 루트의 `AGENTS.md`와 `docs/TEAM.md`를 먼저 읽는다.

사용자의 역할 선언에 따라 다음 문서를 적용한다.

- A: `docs/roles/A_MODEL.md`
- B: `docs/roles/B_BACKEND.md`, `docs/ROOM_ROUTING.md` (촬영·구조도·감독관 경로 계산, 백엔드 유지)
- C: `docs/roles/C_DATA.md`
- D: `docs/roles/D_PRODUCT_UI.md`, `docs/ROOM_ROUTING.md` (앱 UI 전체와 화면 연결)
- E: `docs/roles/E_LOCATION.md`

`TASKS.md`에서 해당 역할의 미완료 작업만 선택한다. 다른 역할의 소유 영역을 대규모로 수정하지 않는다. 계약 변경이 필요하면 영향을 받는 생산자와 소비자를 밝히고 스키마와 예시를 함께 수정한다.

A와 C는 `model.feature-window` 계약을 공유한다. B와 D는 기존 dashboard REST/SSE와 안드로이드의 구조도 형식을 사용한다. E는 RF 신호원의 위치 범위와 이동 이력을 추정한다. B가 감독관이 걸을 경로를 계산하고 D가 두 정보를 구분해 그린다.
