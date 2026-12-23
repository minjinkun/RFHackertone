# RFHackertone Agent Guide

이 저장소는 A, B, C, D, E 다섯 역할이 함께 사용한다.

## 시작 절차

1. 사용자가 선언한 역할을 확인한다.
2. `docs/TEAM.md`와 자신의 역할 문서를 읽는다.
3. 역할에 연결된 계약과 예시를 읽는다.
4. 현재 Git 상태와 `TASKS.md`를 확인한다.
5. 자신의 역할에서 우선순위가 가장 높은 미완료 작업을 구현한다.
6. 관련 테스트나 결과물을 검증한 뒤 완료한 항목만 체크한다.

역할이 없으면 코드나 결과물을 수정하기 전에 A, B, C, D, E 중 어느 역할인지 묻는다. 사용자가 특정 작업을 지정하면 그 작업을 우선한다.

## 역할 선택

### A

`난 A 역할이야`라고 하면 `docs/roles/A_MODEL.md`, `docs/MODEL_DESIGN.md`, `docs/MODEL_INPUT_CONTRACT.md`, 모델 스키마를 읽는다. A는 모델과 탐지 정책만 담당한다.

### B

`난 B 역할이야`라고 하면 `docs/roles/B_BACKEND.md`, `docs/ROOM_ROUTING.md`, `app/README.md`를 읽는다. B는 사진 촬영, 책상 인식, 시험실 구조도 생성, 감독관 이동 경로 계산을 맡는다. 첫 작업은 B9다. 기존 백엔드와 두 DB도 B가 유지한다.

### C

`난 C 역할이야`라고 하면 `docs/roles/C_DATA.md`, `docs/MODEL_INPUT_CONTRACT.md`, 모델 입력 스키마를 읽는다. C는 RF 수집과 전처리를 담당한다.

### D

`난 D 역할이야`라고 하면 `docs/roles/D_PRODUCT_UI.md`, `docs/ROOM_ROUTING.md`, `app/README.md`를 읽는다. D는 카메라 화면부터 구조도 편집, 감독관 경로 표시, 알림과 리뷰까지 앱 UI 전체를 맡는다. 첫 작업은 D9다.

### E

`난 E 역할이야`라고 하면 `docs/roles/E_LOCATION.md`, `docs/LOCATION_DESIGN.md`, location 스키마와 예시를 읽는다. E는 RSSI 다변측량 기반 위치추정과 시간 추적을 담당한다.

## 소유 경계

- A: `src/rfhackertone/model/`, `model/`
- B: `backend/`, `service/`, 안드로이드의 `capture/`, `detect/`, `layout/`, `route/`와 `app/tools/`
- C: `collector/`, `preprocessing/`
- D: 안드로이드의 `ui/`, `MainActivity.kt`, `AppViewModel.kt`, `data/`, 화면 리소스, `dashboard/`, `assets/explainer/`
- E: `src/rfhackertone/location/`, `location/`
- 공동: `contracts/`, `docs/CONTRACTS.md`, `docs/MODEL_INPUT_CONTRACT.md`

안드로이드 패키지 기준 경로는 `app/mobile/src/main/kotlin/com/nyangi/proctor/`다. B와 D는 `team/room-routing`에서 분기한다. `core/`와 `place/`의 파일별 담당 및 경로 예시는 `docs/ROOM_ROUTING.md`를 따른다.

공유 계약을 임의로 바꾸지 않는다. 변경이 필요하면 이유, 기존 형식, 제안 형식, 영향을 받는 역할, 호환 방법과 검증 방법을 기록한다.

## 공통 원칙

- 실제 데이터가 없으면 mock이나 합성 데이터로 코드 경로만 검증한다.
- 합성 데이터 성능을 실제 탐지 성능처럼 보고하지 않는다.
- RF 이상징후를 부정행위 확정으로 표현하지 않는다.
- 결측값을 숫자 `0`으로 바꾸지 않는다.
- 원시 IQ, 대용량 RF 캡처와 영상 렌더링 결과를 Git에 직접 올리지 않는다.
- 자격 증명이나 개인 식별 정보를 커밋하지 않는다.
- 관련 없는 다른 역할의 변경을 되돌리지 않는다.

## 완료 보고

다음 내용을 짧게 보고한다.

1. 구현하거나 제작한 내용
2. 주요 파일
3. 실행한 검증과 결과
4. 다른 역할에 전달할 내용
5. 남은 제약 또는 다음 작업

실행하지 않은 테스트나 확인하지 않은 결과를 성공했다고 말하지 않는다.
