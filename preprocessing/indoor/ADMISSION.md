# 강의실 출석 비컨과 외부 신호 제외

학교용 초기 상태는 **HOLD_ENROLLMENT**다. 이 상태에서는 정상 점수도 경보도 보내지 않는다. 적용 대상은 송신원별로 구분되는 BLE 관측이다. 전화기의 인터넷 검색이나 AI 사용 여부를 판별하지 않는다.

## 세종대 출석 방식

[세종대 전자출결 학생 매뉴얼 13·15쪽](https://www.sejong.ac.kr/graduate/information/notice.do?articleNo=892629&attachNo=237142&mode=download#page=13)은 강의실 비콘, 담당 교수 휴대폰 발신, 인증키 방식을 구분한다. 공개 앱 2.2.0(46)의 안내문에서 BLE 출석을 확인했다. 강의실별 등록 목록이나 모든 기기의 광고 형식은 확인하지 못했다. 공개 앱 파일과 학교 식별값을 배포하지 않는다.

[Apple의 iBeacon 설명](https://developer.apple.com/ibeacon/Getting-Started-with-iBeacon.pdf)과 [Eddystone-UID 규격](https://github.com/google/eddystone/blob/master/eddystone-uid/README.md)에 맞춰 전체 키를 비교한다. 기기 이름, 제조사, 서비스 번호나 RSSI 하나만으로 허용하지 않는다. 같은 식별값을 내는 서로 다른 송신기를 인증하거나 구분할 수는 없다.

1. [로컬 설정 예시](policy.example.json)를 저장소 밖에 복사한다. B의 방 이름 세 항목과 저장 시각 `savedAt`을 그대로 쓴다. `session_id`, 좌표계 `frame`, 층 `floor`는 문자열이다. `from_ms` 이상 `until_ms` 미만은 UTC epoch 밀리초다.
2. 담당자가 확인한 고정 비컨의 모든 송신 설정을 `fixed`에 넣는다. iBeacon은 `ibeacon:<소문자 32자리 hex>:<major 0–65535>:<minor 0–65535>`, Eddystone은 `uid:<20자리 hex>:<12자리 hex>`다. 장치 식별에 필요한 필드가 비어 있으면 보류한다. 이 파일을 B의 공유 교실 문서에 넣지 않는다.
3. `attendance`는 `fixed`, `code`, `inactive`, `phone` 중 하나다. 교수 폰 방식에서는 확인한 `temporary` 키와 해당 수업에만 유효한 시간을 사용한다. 임시 등록이 없으면 보류한다. 출석 방식이나 시간이 바뀌면 설정을 교체한다.
4. 강의실 외부에 설치됐음을 별도로 확인한 고정 송신원만 `verified_external_fixed`에 지정한다. 폰 한 대에서도 해당 식별값은 위치 계산 없이 제외한다. 확인을 완료한 경우에만 `verified`를 켠다. 공개 자료의 비컨 번호는 여기에 사용할 수 없다.

[UEx 실험](https://www.mdpi.com/2306-5729/5/3/67)처럼 기기 하나가 슬롯 6개로 다른 광고를 보낼 수 있다. 배치별 1–29번을 허용, 30번을 대조군으로 정했다. 유효 관측 1,728,736건에서 허용 대상은 1,675,963건이다. 첫 슬롯만 등록하면 1,232,962건을 놓친다. 전체 슬롯을 대조하면 허용 대상 전부가 일치하고 대조군 52,773건의 일치는 없다. 이 검사는 동일한 공개 별칭 체계에서 수행한 조회 검증이다. 실제 광고 해석률, 학교 목록의 완전성이나 비컨 탐지 정확도를 측정하지 않는다.

## 위치가 있는 송신원의 처리

[교실 iBeacon 선행 연구 §5](https://nsl.cau.ac.kr/~jpaek/docs/ibeacon-mis-published.pdf#page=9)에도 벽 너머에서 신호가 수신되는 사례가 있다. [D의 RoomScale](https://github.com/minjinkun/RFHackertone/blob/82c08c1/app/mobile/src/main/kotlin/com/nyangi/proctor/core/Layout.kt)에는 첫 책상과 마지막 책상의 중심이 있다. 이 좌표가 뒤집혀도 허용한다. 같은 좌표계의 직사각형 실측 벽 `walls_m = [xmin, ymin, xmax, ymax]`을 별도로 제공해야 한다. 축척 누락이나 위치 미연결 시 책상 바깥을 복도로 간주하지 않는다.

- [B의 RoomStore](https://github.com/minjinkun/RFHackertone/blob/5cc87ae/backend/rf_backend/rooms.py)에서 해당 방 문서를 읽는다. 다른 수업, 만료, 다른 구조도 버전, 알 수 없는 광고는 보류한다.
- 등록된 출석 신호는 `DROP_ATTENDANCE`다. 확인된 외부 고정 신호는 `DROP_OUTSIDE`다. 이 두 종류는 위치 계산이 필요 없다.
- 그 외에는 해당 신호원의 [E 위치 자료](https://github.com/minjinkun/RFHackertone/blob/5cc87ae/contracts/location.estimate.schema.json)를 지역 수집기가 확실하게 연결했을 때만 검사한다. 세션, 이벤트, 트랙, 층, 좌표계, 구조도 버전이 일치해야 한다. `FIXED/TRACKING`, 센서 3개 이상, 품질 0.7 이상, 0–2초 전의 95% 타원이 조건이다. 0.7, 2초, 아래 0.5m는 임시 설정으로 학교 보정 결과가 없다.
- [D의 축 길이 정의](https://github.com/minjinkun/RFHackertone/blob/82c08c1/app/mobile/src/main/kotlin/com/nyangi/proctor/place/RoomMapping.kt)에 따라 장축과 단축을 반으로 나눠 회전 타원의 x·y 투영 폭을 구한다. 양쪽에 0.5m씩 여유를 추가한 사각형 전체가 벽 밖이면 제외, 전체가 안이면 통과한다. 경계에 닿거나 겹치면 보류한다. 불규칙한 강의실 도면은 지원하지 않는다.
- 위치가 없는 미등록 이동 신호는 `HOLD_LOCATION`이다. 구조도와 한 지점의 RSSI만으로 벽 안팎을 확정할 수 없다. B의 기존 위치 API는 RF 이벤트가 먼저 있어야 한다. 사전 위치 자료가 없는 첫 이벤트에는 이 위치 필터가 자동으로 작동하지 않는다.

## 공개 실측으로 한 공간 검증

[UVic](https://doi.org/10.5281/zenodo.10862916)의 대학 건물 4개 층에서 BLE 다중 수신만 썼다. [구역 좌표](victoria.py)는 각 층 도면의 아래쪽을 감시 대상으로 정한 실험 기준이다. 실제 강의실 벽 라벨은 없다. 측정 지점별로 시간을 구분하고 비정상 RSSI가 포함된 행을 제거했다. 2초 단위에 3건 이상인 표본의 중앙값을 입력으로 사용했다.

공식 시험 좌표와 겹친 학습 구간 471개를 제외했다. 학습 지점별 RSSI 중앙값을 저장하고 거리가 가까운 5개 지점의 역거리 가중치로 위치를 추정했다. 학습 지점을 하나씩 통째로 뺀 오차의 95백분위수를 반경으로 썼다. 시험 좌표는 분할 중복 제거와 정답 대조에만 썼다. 시험 시 반경의 실제 포함률이 95%라는 보장은 없다.

| 송신 구역 정답 | 위치 중심만으로 외부 제외 | 중심만으로 통과 | 보수적 외부 제외 | 경계 보류 | 보수적 통과 |
|---|---:|---:|---:|---:|---:|
| 내부 2,087 | 150 | 1,937 | 6 | 484 | 1,597 |
| 외부 1,495 | 1,414 | 81 | 1,163 | 329 | 3 |

[검증 집계](spatial-results.json)에서 내부 신호 490건이 즉시 모델에 도달하지 못했다. 내부 보류까지 미탐으로 계산하면 23.48%다. ECS 1층은 273건 전부 보류했다. 다른 실험인 SHiB 분류 결과와 곱하거나 합산할 수 없다.

## 실행과 전달

[폰용 Java 필터](../../collector/android/BleAdmission.java)는 순수 Java 8이다. [Android ScanRecord](https://developer.android.com/reference/android/bluetooth/le/ScanRecord)에서 제조사 0x004c의 값, FEAA의 서비스 데이터만 넘긴다. 전체 광고나 주소는 저장하지 않는다. 양쪽이 모두 있거나 알 수 없는 형식은 보류한다. `NEEDS_LOCATION`은 후속 검사가 필요하다는 뜻이다. Android 화면이나 스캔 콜백 연결은 D의 작업으로 남아 있다.

```bash
classes=$(mktemp -d)
javac --release 8 -d "$classes" collector/android/*.java
java -ea -cp "$classes" com.nyangi.proctor.collector.BleAdmissionTest
```

[Python 필터](gate.py)는 같은 기기 또는 신뢰하는 로컬 환경에서 유한한 기록을 재생한다. 입력 관측은 `time_ms, rssi_dbm, key, session_id, savedAt, frame, floor, event_id, track_id, source_bound, estimate`를 가진 JSONL이다. `key`는 등록 파일과 같은 형식이다. `estimate`는 E 1.0이며 로컬에서 동일한 송신원에 귀속된 경우에만 `source_bound=true`를 준다. 단순 시각 일치나 단일 활성 이벤트로 대신하지 않는다. 등록 키는 모델에 전달하지 않는다.

```bash
python -m preprocessing.indoor.gate "$ROOM_DB" "$PRIVATE_POLICY" < "$LOCAL_OBSERVATIONS" \
  | PYTHONPATH="$work/a/src" python -m rfhackertone.model.indoor_replay "$work/results/one.json"
```

표준 오류는 제외·보류·통과 건수다. 통과 자료만 임시 스트림별로 묶고 연속 두 초 모두 수신됐을 때 2초·8초 특징을 출력한다. 해당 스트림에서 2초 연속 수신 공백이 있으면 과거 기록을 끊는다. 공개 벤치마크는 두 초의 위치 주석이 모두 있고 그중 한 번이라도 수신된 창을 평가하므로 이 엄격한 재생 조건과 구분한다. 운영 경보를 보내지 않는다.
