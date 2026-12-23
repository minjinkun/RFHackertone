# C → A 입력 호환성 및 데이터 저장 위치

**결론** · 순정 Android 수신 폰 1대로 C가 시각·센서·세션 정보를 만들고 관측된 RSSI를 집계할 수 있다. 하지만 [A PR #1](https://github.com/minjinkun/RFHackertone/pull/1)이 요구하는 9개 특징을 다 채운 실측 행은 만들 수 없다. B에도 C의 학습 행을 수집하는 API가 없다. 아래의 BLE 입력안은 미승인 상태다.

2026-12-23 확인 기준은 [A 입력 계약 afe9b21](https://github.com/minjinkun/RFHackertone/blob/afe9b21/docs/MODEL_INPUT_CONTRACT.md), [스키마](https://github.com/minjinkun/RFHackertone/blob/afe9b21/contracts/model.feature-window.schema.json), [실제 로더](https://github.com/minjinkun/RFHackertone/blob/afe9b21/src/rfhackertone/model/dataset.py#L74-L216), [B 브랜치 eba8c78](https://github.com/minjinkun/RFHackertone/tree/eba8c78/backend)다. 조회 시점에 B의 별도 PR은 없었다. C 브랜치에서는 공동 계약과 A·B 코드를 변경하지 않았다.

## 1. C가 맞출 수 있는 구조

UTF-8 JSONL 한 줄은 센서 하나·대역 하나·시간 창 하나다. 아래 값은 개별적으로 준비할 수 있지만 `features`가 불완전하면 그 줄 전체를 A에 제출하지 않는다.

| 필드 | C의 생성 방법 및 제약 |
|---|---|
| `schema_version` | A 입력은 문자열 `"1.0"`만 허용한다. A가 저장하는 모델 파일 버전 `2.0`과 별개다. |
| `sensor_id`, `sample_id` | 수신 폰의 고정 별칭과 창별 고유 ID다. 주변 기기 주소를 센서 ID로 쓰지 않는다. |
| `timestamp`, `window_seconds` | 관측 시각을 UTC ISO 8601로 변환한다. C는 창 시작 기준으로 2초 폭·1초 이동을 사용한다. 관측 시각순으로 정렬한다. 동일 세션·센서·대역 이름·시각의 중복은 ID를 바꿔도 거절된다. |
| `band.name`, `band.start_mhz`, `band.end_mhz` | 설정한 대역의 이름과 MHz 경계를 기록한다. Wi-Fi AP의 중심 주파수는 대역 양 끝값이 아니다. BLE 명목 대역은 관측 유형과 함께 합의한다. 학습·추론의 센서, 대역 이름, 경계와 창 폭이 일치해야 한다. |
| `collection.session_id`, `collection.scenario` | 수집 회차 ID와 실험 조건을 기록한다. `scenario` 키는 필수이며 값은 문자열 또는 `null`이다. |
| `collection.phase`, `collection.ground_truth` | 승인된 기준은 `BASELINE_EMPTY` 또는 `BASELINE_PRE_EXAM`과 `NORMAL`, 정상 검증은 `VALIDATION_NORMAL`과 `NORMAL`, 통제 송신은 `INJECTED_ANOMALY`와 `ANOMALY`로 보낸다. 실시간 미판정은 `LIVE`와 `UNKNOWN`이다. 이 값들은 특징으로 학습하지 않는다. |

## 2. A의 필수 특징 9개

[BLE ScanResult](https://developer.android.com/reference/android/bluetooth/le/ScanResult)는 수신한 광고의 RSSI와 관측 시각을, [Wi-Fi ScanResult](https://developer.android.com/reference/android/net/wifi/ScanResult)는 발견한 AP의 RSSI·주파수·시각 등을 준다. 수신에 실패한 구간까지 포함하는 시간×주파수별 전력은 제공하지 않는다. [Wi-Fi 스캔 제한과 캐시](https://developer.android.com/develop/connectivity/wifi/wifi-scan) 때문에 같은 스캔 결과를 1초마다 복제하지 않는다.

| A 1.0 특징 | 폰에서 가능한 범위 | 판단 근거 |
|---|---|---|
| `mean_rssi_dbm` | 관측값 평균만 가능 | A는 전체 시간·주파수 셀의 평균을 요구한다. 광고를 많이 내는 송신원이 표본 평균을 좌우할 수 있다. |
| `max_rssi_dbm` | 유효 표본이 있을 때 관측 최댓값 가능 | 수신한 표본 중 최댓값이다. 측정 대상을 이 표본으로 한정할지 A의 확인이 필요하다. |
| `rssi_delta_db` | 전반·후반에 모두 표본이 있을 때 가능 | 같은 집계 대상·대표값·부호를 합의해야 한다. 한쪽이 비면 결측이다. |
| `noise_floor_dbm` | 산출 불가 | 가장 약하게 수신한 광고도 송신 신호다. 배경 잡음을 따로 관측하지 못한다. |
| `occupancy_ratio` | 산출 불가 | 임계값을 넘은 셀 수와 전체 셀 수를 모른다. [BSS Load](https://www.cs.mun.ca/~yzchen/bib/802.11-2007.pdf#page=177)가 있어도 AP가 채널을 바쁘다고 감지한 시간 비율이다. |
| `active_bin_ratio` | 산출 불가 | AP가 보이는 채널 수로 전체 주파수 bin의 활성 여부를 복원할 수 없다. |
| `spectral_entropy` | 산출 불가 | 주파수별 평균 전력 분포가 필요하다. 기기별 광고 빈도의 엔트로피는 다른 통계다. |
| `burst_count` | 산출 불가 | 광고 콜백 수로 실제 RF 비활성→활성 전환 횟수를 알 수 없다. |
| `mean_burst_ms` | 산출 불가 | 광고 사이 간격은 송신 지속시간이 아니다. 송신 시작·끝 시각이 없다. |

**C의 처리** · 관측 RSSI 통계 3개는 별도 BLE 입력에서 정의할 수 있다. 3개만 보낸 행, 필수값 누락·`null`, 임의 필드 추가는 현재 A에서 거절된다. 0으로 채우면 검사에 통과할 수도 있어 C가 계산 불가 창을 제외하고 품질 보고서에 이유를 남긴다. AP 부하, 광고 수·간격, 기기 이동, 센서 보정값은 현재 특징에 덧붙이지 않는다. [공개 BLE 로그 두 종](preprocessing/studies/README.md)도 같은 제약이 있다.

## 3. 학습 데이터와 운영 DB의 경계

| 구간 | 경로 및 책임 |
|---|---|
| C 수집·보관 **제안** | 폰 앱 전용 저장소에 세션별 관측·수집 상태·manifest를 둔다. 참여자가 동의한 실험에서 식별 정보를 제거한 자료는 전처리용 PC에서 Git 저장소 밖의 `data/c/<session_id>/`에 모은다. 원본은 Git과 B DB에 넣지 않는다. |
| C → A | [A의 파일 입력](https://github.com/minjinkun/RFHackertone/blob/afe9b21/docs/MODEL_DESIGN.md#L5-L23)은 개발용 `data/dev.jsonl`, 이후 별도 최종 평가용 `data/test.jsonl`, 단일 세션 재생용 `data/replay.jsonl`을 예로 든다. 경로는 CLI 인자로 지정한다. 승인된 특징만 전달한다. `pooled`는 센서·대역마다 수집한 정상 기준 단계들을 함께 쓰는 학습 옵션이다. |
| C → A 실시간 | [`rf-model send <모델파일> -`](https://github.com/minjinkun/RFHackertone/blob/afe9b21/src/rfhackertone/model/cli.py#L93-L126)는 시간순 JSONL을 표준 입력으로 읽는다. 파일·표준 입력 모두 실행당 한 세션만 허용한다. 같은 시각의 센서는 연달아 쓴다. 폰에서 A 프로세스로 전달하는 전송 수단은 별도 합의가 필요하다. |
| A → B | [`rf-model send`](https://github.com/minjinkun/RFHackertone/blob/afe9b21/src/rfhackertone/model/delivery.py#L50-L132)는 B의 `RF_EVENT_SOURCE=model`을 확인하고 `PUT /internal/v1/session`으로 세션을 등록한다. 점수는 `POST /internal/v1/predictions`, 이벤트는 `POST /internal/v1/messages`로 보낸다. `--end-session`이면 마지막 이벤트를 닫고 세션을 종료한다. |
| C·B → E | [`POST /api/v1/location/observations`](https://github.com/minjinkun/RFHackertone/blob/eba8c78/backend/rf_backend/location.py#L42-L79)는 현재 세션에 등록된 이벤트·대역에 맞는 위치용 RSSI와 보정값을 받는다. E가 `GET /internal/v1/location/observations?after=0`으로 읽는다. 일반 수집 로그나 A 학습 행을 넣는 곳이 아니다. |

**B 저장 방식** · [설정](https://github.com/minjinkun/RFHackertone/blob/eba8c78/backend/rf_backend/config.py#L12-L46)의 기본값은 서버의 `backend/data/rf.sqlite3`다. `RF_DB_PATH`로 바꿀 수 있고 `--demo`는 `:memory:`를 사용한다. [Service](https://github.com/minjinkun/RFHackertone/blob/eba8c78/backend/rf_backend/service.py#L41-L94)가 SQLite 연결 하나를 열고 위치 저장소도 이를 공유한다. 별도 DB 연결 풀은 없다. [scores 보관](https://github.com/minjinkun/RFHackertone/blob/eba8c78/backend/rf_backend/service.py#L395-L417)은 기본 세션·센서·대역별 최근 300개 점수로 제한된다. 학습 데이터셋을 복원할 수 없다.

**연동 확인** · 위 두 커밋을 분리해서 합성 데이터로 검사했다. A에서 유효한 특징 행을 B의 예측·메시지·위치 관측 API에 직접 보내면 세 경로 모두 HTTP 400이다. 합성 1.0 특징 16개 창을 A의 `rf-model send`에 파일과 표준 입력으로 각각 넣었다. B의 임시 DB마다 점수 16건과 이벤트 1건, 위치 관측 0건이 남았다. 안드로이드 실측이나 탐지 성능 검증은 포함하지 않았다.

## 4. A와 협의할 BLE 전용 입력안

기존 1.0 스펙트럼 계약을 그대로 지원하고 별도 `contracts/model.ble-window.schema.json`과 `contracts/examples/model.ble-windows.jsonl`을 추가하는 안이다. 아래 `2.0`은 **미승인 후보**다. 승인되면 스키마, 예시, 계약 문서, C3·C4 완료 기준을 한 커밋에 갱신한다. 대시보드 버전은 독립적으로 1.0을 유지한다.

센서별로 [t, t+2초) 관측을 1초씩 이동한다. `timestamp`는 구간 시작 UTC다. `band`의 범위는 BLE 운용 대역을 식별하는 명목상 범위이며 전체 스펙트럼을 측정했다는 뜻이 없다. ID는 앱 메모리에서 한 번의 수집 동안만 유지하는 임시 키다. 주소가 회전하면 한 기기가 두 키로 잡힐 수 있다. 주소, 키, 이름, 광고 내용은 모델에 전달하지 않는다.

| 순서 | 제안 필드 | 형식·계산 |
|---|---|---|
| 1 | `observation_count` | 정수 ≥ 1. 중복과 무효 RSSI를 제외한 BLE 관측 수 |
| 2 | `observed_id_count` | 정수 1~관측 수. 구간 내 서로 다른 임시 키 수 |
| 3 | `repeat_id_count` | 정수 0~키 수. 앞 1초와 뒤 1초 모두에서 관측된 키 수 |
| 4 | `median_id_rssi_dbm` | 각 키의 RSSI 중앙값을 먼저 구한 뒤 그 값들의 중앙값, dBm |
| 5 | `strongest_id_median_dbm` | 키별 중앙값 중 최댓값, dBm |
| 6 | `id_rssi_iqr_db` | 키별 중앙값의 Q75−Q25, dB. 정렬 후 (n−1)q 위치에서 선형 보간. 키 1개면 0 |

앞 1초에 X −80, Y −60 dBm, 뒤 1초에 X −78 dBm을 받은 합성 예시다. 키별 중앙값은 −79와 −60이다.

```json
{"schema_version":"2.0","sample_id":"demo01-phone01-ble-000000","timestamp":"2026-12-23T03:00:00.000Z","sensor_id":"phone01","window_seconds":2.0,"band":{"name":"ble-adv","start_mhz":2400.0,"end_mhz":2483.5},"features":{"observation_count":3,"observed_id_count":2,"repeat_id_count":1,"median_id_rssi_dbm":-69.5,"strongest_id_median_dbm":-60.0,"id_rssi_iqr_db":9.5},"collection":{"session_id":"demo01","phase":"LIVE","scenario":null,"ground_truth":"UNKNOWN"}}
```

- 기존 `collection` 열거형을 유지한다. `phase`, `scenario`, `ground_truth`, 품질 판정, 이름, 위치 라벨은 특징 벡터에서 제외한다.
- 필드 추가, 미지원 버전, 중복 ID, 비유한 수, 잘못된 대역·시각·개수 관계는 거절한다. 같은 ID로 같은 구간을 재전송할 때 중복 삽입을 막는다.
- 유효 관측이 없거나 수집 중단을 걸치는 윈도우는 생략하고 품질 기록에 사유를 남긴다. 수집 중단과 관측 0건은 구분한다. 0건을 의미하는 가짜 RSSI는 만들지 않는다.
- A의 점수 입력은 2초 특징이다. 10초 블록은 C의 학습 후보 품질 관리에만 사용한다. 60초 재등장 기록과 Wi-Fi는 이번 벡터에서 제외한다. 간헐적 신호만으로 A의 지속성 조건을 통과한다고 보장할 수 없다.

## 호환과 인수 조건

| 담당 | 합의할 동작 | 확인 방법 |
|---|---|---|
| C | 전처리 설정·버전과 수신 공백을 별도 manifest 및 품질 로그에 보관 | 경계, 늦은 콜백, 단일 키, 무수신, 주소 교체, 반복 재생 테스트 |
| A | 버전별 파서와 특징 이름·차원·설명·모델 파일 분리. 동일 센서에 다른 위치나 설정의 학습값을 섞지 않음 | 1.0 회귀 테스트, 2.0 예시 로드→학습→점수화, 교차 버전 파일 거부, 고정 정상값과 공백 테스트 |
| B | A의 점수·이벤트를 model 모드로 수신. 수집 중단 보고 방식은 별도 합의 | 누락 구간을 정상 점수로 채우지 않고 기존 센서 상태와 마지막 갱신 시각을 전달 |
| D | 폰 화면은 기존 snapshot·SSE·review와 A의 상태를 사용. 설명에 ‘광고 관측 수’ 등 실측 단위 사용 | 데이터 지연·재생 표시, 스펙트럼 점유율·좌석·기기 주인으로 해석하는 문구가 없는지 확인 |

승인 전에는 C 내부 재생 파일과 품질 보고서까지만 만든다. A와 합의하지 못하면 폰 실측 시연과 모델의 1.0 예시 시연을 분리해 표시한다. 센서·대역 키만 달리해 기존 모델에 6개 값을 넣는 방식은 지원하지 않는다.
