# 감독관 대시보드

React, TypeScript, Vite로 구현했다. `../contracts/`의 스키마와 예시를 직접 읽으므로 계약 파일을 복사하지 않는다.

```bash
npm install
npm run dev      # http://localhost:5173
npm test
npm run build
```

## 데이터 소스

화면 오른쪽 위에서 전환하거나 주소에 `?source=mock` 또는 `?source=api`를 붙인다. 기본값은 mock이다.

| 환경 변수 | 용도 |
|---|---|
| `API_PROXY_TARGET` | 개발 서버가 `/api` 요청을 전달할 백엔드 주소. 기본값은 `http://localhost:8000` |
| `VITE_DATA_SOURCE` | 기본 데이터 소스(`mock` 또는 `api`). 운영 빌드에서는 `api`로 지정한다. |
| `VITE_API_BASE_URL` | 백엔드가 다른 출처에 있을 때의 주소. 백엔드에 CORS 설정이 필요하다. |

mock 모드는 계약 예시를 `emitted_at` 간격대로 재생한다. 예시 사이의 점수와 시스템 상태는 `src/sources/mock.ts`에 작성한 시연용 값이다.

## 구조

- `src/core/contract.ts`: JSON Schema 검증
- `src/core/state.ts`: snapshot과 메시지를 병합하는 순수 함수
- `src/core/controller.ts`: 연결, 재동기화, 주기 조회, 리뷰 요청
- `src/sources/`: API와 mock 데이터 소스
- `src/ui/`: 화면

## 연결 동작

- 스트림이 끊기면 5초 간격의 snapshot 조회로 전환하고, 1초에서 30초까지 간격을 늘리며 스트림을 다시 연다.
- 15초 동안 메시지가 없으면 수신 지연을 표시하고, 30초가 지나면 다시 연결한다. 계약에 heartbeat 주기가 없어 이 화면에서 정한 값이며, 백엔드는 15초보다 짧은 간격으로 heartbeat를 보내야 한다. 값은 `controller.ts`의 `timing`에서 바꾼다.
- 알 수 없는 `schema_version`을 받으면 자동 재시도를 멈추고 연결 오류를 표시한다.
