# 검토 요청 · Android BLE 관측용 모델 입력

**제안 단계** · C가 작성하고 A가 파서와 모델 적용 여부를 검토한다. B는 수집 공백과 전송 경로를 확인한다. 현재 브랜치의 `contracts/`, API, 역할 문서에는 변경이 없다. [실험 계획](collector/PLAN.md)과 [사전 조사](preprocessing/studies/README.md)를 함께 본다.

## 결정이 필요한 이유

팀 [PR #1](https://github.com/minjinkun/RFHackertone/pull/1)의 [모델 입력 1.0](https://github.com/minjinkun/RFHackertone/blob/9937bcc/docs/MODEL_INPUT_CONTRACT.md)과 [스키마](https://github.com/minjinkun/RFHackertone/blob/9937bcc/contracts/model.feature-window.schema.json)는 시간·주파수 셀에서 계산한 9개 특징을 필수로 둔다. 2026-12-23 확인한 `main`에는 대시보드 계약만 있다.

현장 장비가 Android 폰으로 한정된다. [BLE ScanResult](https://developer.android.com/reference/android/bluetooth/le/ScanResult)는 광고 수신 시각과 RSSI 등을, [Wi-Fi 스캔](https://developer.android.com/develop/connectivity/wifi/wifi-scan)은 주변 AP 목록을 제공한다. 두 API로 연속 스펙트럼 전력 행렬을 얻을 수 없다.

| 1.0 필드 | 폰에서 생기는 문제 |
|---|---|
| `mean_rssi_dbm`, `max_rssi_dbm`, `rssi_delta_db` | 수신에 성공한 광고의 통계와 전체 시간·주파수 셀의 통계는 모집단이 다르다. |
| `noise_floor_dbm`, `occupancy_ratio`, `active_bin_ratio`, `spectral_entropy` | 잡음 바닥과 미수신 셀의 전력을 모른다. 관측 최솟값이나 광고 건수로 대체할 수 없다. |
| `burst_count`, `mean_burst_ms` | OS 콜백 간격으로 실제 RF 송신 시작·끝을 복원할 수 없다. |

## 제안 형식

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
| B | 초기에 파일 재생으로 통합. 실시간 수집 입력 경로와 세션 시작·중단 신호는 별도 합의 | 누락 구간을 정상 점수로 채우지 않고 기존 센서 상태와 마지막 갱신 시각을 전달 |
| D2·D1 | 폰 화면은 기존 snapshot·SSE·review와 A의 상태를 사용. 설명에 ‘광고 관측 수’ 등 실측 단위 사용 | 데이터 지연·재생 표시, 스펙트럼 점유율·좌석·기기 주인으로 해석하는 문구가 없는지 확인 |

[현 A 로더](https://github.com/minjinkun/RFHackertone/blob/9937bcc/src/rfhackertone/model/dataset.py)는 1.0만 수용한다. 승인 전에는 C 내부 재생 파일과 품질 보고서까지만 만든다. A와 합의하지 못하면 폰 실측 시연과 모델의 1.0 예시 시연을 분리해 표시한다. 센서·대역 키만 달리해 기존 모델에 6개 값을 넣는 방식은 지원하지 않는다.
