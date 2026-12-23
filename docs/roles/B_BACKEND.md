# B 역할: 백엔드 및 통합 API

사용자가 `난 B 역할이야`라고 말하면 이 문서를 기준으로 작업한다.

## 목표

A가 만든 점수와 이벤트, E가 만든 위치추정 결과를 상태 저장소에 반영하고 D가 사용할 snapshot·SSE·리뷰·위치 API를 제공한다. 실제 모델과 위치 엔진이 준비되지 않아도 계약 예시로 서버를 실행할 수 있어야 한다.

## 담당

- 모델 출력 수신 어댑터
- 위치추정 출력 수신 어댑터
- 센서, 세션, 모델 상태 관리
- 이벤트 생성·갱신·종료 저장
- dashboard snapshot API
- SSE 실시간 메시지
- 감독관 리뷰 API
- 중복 메시지와 재연결 처리
- API 계약 및 통합 테스트

## 담당하지 않는 것

- 이상 점수와 경고 임계값 결정
- RF 원본 수집과 특징 계산
- 애플리케이션 CSS와 화면 배치
- 설명 애니메이션 제작

## 반드시 지킬 계약

- `docs/CONTRACTS.md`
- `contracts/dashboard.snapshot.schema.json`
- `contracts/dashboard.stream-message.schema.json`
- `contracts/dashboard.review-request.schema.json`
- `contracts/dashboard.review-response.schema.json`
- `contracts/location.observation.schema.json`
- `contracts/location.estimate.schema.json`

동일한 `event_id`는 기존 이벤트를 갱신한다. 감독관 리뷰는 RF 이벤트 상태를 바꾸지 않는다. 서버 재시작과 스트림 재연결 뒤에도 snapshot으로 현재 상태를 복구할 수 있어야 한다.

## 첫 작업 순서

1. 예시 JSON을 반환하는 snapshot API
2. 예시 메시지를 순서대로 보내는 SSE
3. 이벤트 upsert와 close 저장소
4. 리뷰 API
5. A 모델 출력 어댑터
6. E 위치추정 출력 어댑터
7. 장애와 재연결 통합 테스트
