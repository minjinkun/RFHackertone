# C → A 입력 호환성 및 데이터 저장 위치

**현재 확인한 범위** · [공개 실측 전력 행렬](preprocessing/public_rf/README.md)은 기존 입력 1.0으로 전처리해 B에 저장할 수 있다. Android 폰 기본 BLE·Wi-Fi 스캔으로는 이 9개를 전부 측정할 수 없다. 아래 BLE 제안은 미승인 상태다.

2026-12-23 기준 [A PR #1](https://github.com/minjinkun/RFHackertone/pull/1)의 [입력 계약](https://github.com/minjinkun/RFHackertone/blob/fa1feb4/docs/MODEL_INPUT_CONTRACT.md), [스키마](https://github.com/minjinkun/RFHackertone/blob/fa1feb4/contracts/model.feature-window.schema.json), [로더](https://github.com/minjinkun/RFHackertone/blob/fa1feb4/src/rfhackertone/model/dataset.py)와 [B의 학습 API](https://github.com/minjinkun/RFHackertone/blob/f89e436/backend/TRAINING_API.md)를 확인했다. C 브랜치에서는 공동 계약과 A·B 코드를 변경하지 않았다.

[A용 지속 송신 라벨과 실행 방법](preprocessing/ground_truth/README.md)을 별도로 제공한다. 오프라인 DB에서만 기존 phase를 평가 역할에 대응시킨다. 공개 자연 송신과 실제 시험장 통제 실험은 분리한다.

## 1. C가 맞출 수 있는 구조

UTF-8 JSONL 한 줄은 센서 하나·대역 하나·시간 창 하나다. 아래 값은 개별적으로 준비할 수 있지만 `features`가 불완전하면 그 줄 전체를 A에 제출하지 않는다.

| 필드 | C의 생성 방법 및 제약 |
|---|---|
| `schema_version` | A 입력은 문자열 `"1.0"`만 허용한다. A가 저장하는 모델 파일 버전 `2.0`과 별개다. |
| `sensor_id`, `sample_id` | 수신 폰의 고정 별칭과 창별 고유 ID다. 주변 기기 주소를 센서 ID로 쓰지 않는다. |
| `timestamp`, `window_seconds` | 관측 시각을 UTC ISO 8601로 변환한다. C는 창 시작 기준으로 2초 폭·1초 이동을 사용한다. 관측 시각순으로 정렬한다. 동일 세션·센서·대역 이름·시각의 중복은 ID를 바꿔도 거절된다. |
| `band.name`, `band.start_mhz`, `band.end_mhz` | 설정한 대역의 이름과 MHz 경계를 기록한다. Wi-Fi AP의 중심 주파수는 대역 양 끝값이 아니다. BLE 명목 대역은 관측 유형과 함께 합의한다. 학습·추론의 센서, 대역 이름, 경계와 창 폭이 일치해야 한다. |
| `collection.session_id`, `collection.scenario` | 수집 회차 ID와 실험 조건을 기록한다. `scenario` 키는 필수이며 값은 문자열 또는 `null`이다. |
| `collection.phase`, `collection.ground_truth` | 승인된 기준은 `BASELINE_EMPTY` 또는 `BASELINE_PRE_EXAM`과 `NORMAL`, 정상 검증은 `VALIDATION_NORMAL`과 `NORMAL`, 통제 송신은 `INJECTED_ANOMALY`와 `ANOMALY`로 보낸다. 미확정 구간은 저장 전에 제외한다. 이 값들은 특징으로 학습하지 않는다. |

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
| C 원본 | 공개 측정 파일은 Git 외부 캐시에 보관한다. B에는 출처 URL, SHA-256, 센서 정보와 전처리 설정을 남긴다. 폰 실험의 임시 기기 키와 광고 내용은 업로드하지 않는다. |
| C → B 학습 저장 | B와 같은 컴퓨터에서 `/internal/v1/training` 아래 `PUT /sessions`, `PUT /sensors`, `POST /windows` 순으로 요청한다. 실측 출처는 `REAL`이다. 검토 전 파일은 C의 비공개 측정 캐시에만 둔다. |
| B → A 재생 | `POST /datasets`에 정확한 세션 목록과 `REAL`, `NORMAL`·`ANOMALY` 필터를 준다. `GET /datasets/{name}/{version}/export` 해시를 확인하고 A의 로더로 원래 행과 대조한다. 기본 학습 필터에는 미확인 행이 들어가지 않는다. |
| C → A | [A의 파일 입력](https://github.com/minjinkun/RFHackertone/blob/fa1feb4/docs/MODEL_DESIGN.md#L5-L23)은 개발용 `data/dev.jsonl`, 이후 별도 최종 평가용 `data/test.jsonl`, 단일 세션 재생용 `data/replay.jsonl`을 예로 든다. 경로는 CLI 인자로 지정한다. 승인된 특징만 전달한다. `pooled`는 센서·대역마다 수집한 정상 기준 단계들을 함께 쓰는 학습 옵션이다. |
| C → A 실시간 | [`rf-model send <모델파일> -`](https://github.com/minjinkun/RFHackertone/blob/fa1feb4/src/rfhackertone/model/cli.py#L93-L126)는 시간순 JSONL을 표준 입력으로 읽는다. 파일·표준 입력 모두 실행당 한 세션만 허용한다. 같은 시각의 센서는 연달아 쓴다. 폰에서 A 프로세스로 전달하는 전송 수단은 별도 합의가 필요하다. |
| A → B | [`rf-model send`](https://github.com/minjinkun/RFHackertone/blob/fa1feb4/src/rfhackertone/model/delivery.py#L50-L132)는 B의 `RF_EVENT_SOURCE=model`을 확인하고 `PUT /internal/v1/session`으로 세션을 등록한다. 점수는 `POST /internal/v1/predictions`, 이벤트는 `POST /internal/v1/messages`로 보낸다. `--end-session`이면 마지막 이벤트를 닫고 세션을 종료한다. |
| C·B → E | [`POST /api/v1/location/observations`](https://github.com/minjinkun/RFHackertone/blob/f89e436/backend/rf_backend/location.py#L42-L79)는 현재 세션에 등록된 이벤트·대역에 맞는 위치용 RSSI와 보정값을 받는다. E가 `GET /internal/v1/location/observations?after=0`으로 읽는다. 일반 수집 로그나 A 학습 행을 넣는 곳이 아니다. |

[B 서버 설정](https://github.com/minjinkun/RFHackertone/blob/f89e436/backend/rf_backend/config.py)은 학습 DB `backend/data/rf_training.sqlite3`와 운영 DB `backend/data/rf.sqlite3`를 분리한다. 각각 `RF_TRAINING_DB_PATH`와 `RF_DB_PATH`로 설정한다. 재생용 9개 특징은 학습 DB에 남고 A의 실시간 점수·이벤트는 운영 DB에 저장된다. `--demo`의 학습 DB는 임시 파일이다.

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

BLE 승인 전에도 스펙트럼 1.0의 공개 실측 재생과 저장은 가능하다. 폰에서 얻은 BLE 관측값은 별도 품질 보고서에만 담는다. 센서·대역 키만 달리해 기존 모델에 6개 값을 넣는 방식은 지원하지 않는다.

## 5. 실내 BLE 송신원별 오프라인 후보

2026-12-23 구현한 [실내 실측 검증](preprocessing/indoor/README.md)은 운영 승인 전 별도 실험이다. 4절의 6개 통합 통계만으로는 등록 비컨과 외부 송신원이 섞인 뒤 개별 신호를 제외할 수 없다. C가 기기 내에서 먼저 [허용 목록과 위치 근거](preprocessing/indoor/ADMISSION.md)를 확인하고 통과한 송신원마다 2초·8초 통계를 4개씩 계산한다. 이 실험 프로필 이름은 `shib-indoor-v1`이다.

- C와 A가 로컬 재생에서 쓰는 값은 `profile`, 일회성 정수 `stream`, 마지막 1초 구간 번호 `second`, `values`다. `values`는 `median2, count2, iqr2, max2, median8, count8, iqr8, max8`만 받는다. 신호 세기는 dBm, 범위는 dB, 건수는 정수다. BLE 식별값과 위치·허용 정답은 모델에 보내지 않는다.
- B의 `rooms`를 읽기 전용으로 사용한다. BLE는 별도 학습 DB와 별도 모델에서 검증하며 기존 B 스펙트럼 수집 API, 대시보드와 상태 머신에 전달하지 않는다.
- D가 방의 실측 벽 경계와 등록 상태를 채우고 E가 추정 위치를 해당 송신원·좌표계·시간에 귀속하는 절차가 필요하다. 운영 중인 이벤트에 붙는 E 위치 응답만으로 최초 모델 입력 전에 이 관계가 성립하지는 않는다.
- 기존 1.0·4절 제안과 자동 변환하지 않는다. 공유 계약으로 승격하려면 C의 필터 검사, A의 재생 결과 일치 검사, B의 독립 입력 검증, D/E의 미등록·오래된 위치·교실 변경 시 입력 제외를 함께 확인한다.

## 6. ADALM-PLUTO와 감독관 폰의 실험 입력

[실측 자료와 검증 절차](preprocessing/activity/README.md)는 별도 연구용이다. 보정 전 IQ는 상대 전력만 알 수 있다. 기존 1.0에서 요구하는 절대 전력과 잡음 바닥을 임의로 채우면 학습 데이터의 단위가 깨진다.

- C가 1.92 MS/s의 2초 구간에서 계산한 스펙트럼·시간 특징 7개와 감독관 폰의 선택적 상태 관측을 분리한다. 공개 PLUTO 자료는 원자료가 6 ms 스펙트로그램이므로 5장마다 10개 특징을 추출한다. 두 입력은 변환 호환되지 않는다.
- C와 A의 실험용 판정은 `NORMAL`과 `ANOMALY` 두 개다. 등록·시간·위치 검사에서 제외된 자료는 모델 호출, JSONL, 학습 DB, 지표에 들어가지 않는다. 기존 B·D 상태와 이벤트 형식은 유지한다.
- B에 새 형식을 연결하려면 별도 프로필과 단위, 수신기 보정, 표본 누락 규칙을 합의하고 각 형식의 잘못된 입력 거부 및 Java·Python의 판정 일치를 검사한다. 그 전에는 오프라인 SQLite를 사용한다.
