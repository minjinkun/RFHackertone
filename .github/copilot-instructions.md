# RFHackertone Copilot Instructions

항상 루트의 `AGENTS.md`와 `docs/TEAM.md`를 먼저 읽는다.

사용자의 역할 선언에 따라 다음 문서를 적용한다.

- A: `docs/roles/A_MODEL.md`
- B: `docs/roles/B_BACKEND.md`
- C: `docs/roles/C_DATA.md`
- D: `docs/roles/D_PRODUCT_UI.md`
- E: `docs/roles/E_LOCATION.md`

`TASKS.md`에서 해당 역할의 미완료 작업만 선택한다. 다른 역할의 소유 영역을 대규모로 수정하지 않는다. 계약 변경이 필요하면 영향을 받는 생산자와 소비자를 밝히고 스키마와 예시를 함께 수정한다.

A와 C는 `model.feature-window` 계약을 공유한다. B와 D는 dashboard REST/SSE 계약을 공유한다. E는 C의 센서 관측과 A/B의 이벤트를 위치추정 결과로 바꾼다. D는 A·B·C·E가 확인한 기능과 수치만 화면과 애니메이션에 사용한다.
