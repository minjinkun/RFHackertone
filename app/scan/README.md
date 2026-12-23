# 신호 세기 측정과 위치 추정 모듈 (E)

폰이 들을 수 있는 블루투스 광고와 핫스팟·공유기의 신호 세기를 기기별로 잰다. 3곳 이상에서 잰 값으로 기기마다 위치도 추정한다. 허용 기기 판단과 화면은 들어 있지 않다.

공유기에 접속한 기기, LTE/5G 기기, 블루투스 광고를 멈춘 기기는 들을 수 없다. **결과가 비었다고 기기가 없다는 뜻은 아니다.**

## 앱에 붙이기

`mobile/build.gradle.kts`의 `dependencies`에 `implementation(project(":scan"))`을 넣는다. 권한은 모듈의 매니페스트에서 합쳐진다.

```kotlin
val scanner = SignalScanner(context)

scanProblems(context)            // 권한, 블루투스, 위치, Wi-Fi 검색 제한 확인
// scanPermissions를 요청해 허용된 뒤
lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { scanner.run() }   // 켜 두는 동안 계속 스캔

val zone = scanner.measure("front-left")   // 그 자리에서 10~25초 측정
scanner.live().collect { devices -> }      // 걸으면서 보는 게이지
```

- `SignalScanner`는 하나만 만들어 계속 쓴다. 구역마다 껐다 켜면 안드로이드가 스캔을 막는다.
- `device_key`는 같은 `SignalScanner`에서만 이어진다. 앱을 다시 켠 뒤에도 비교하려면 `DeviceKeys`의 비밀값을 저장해 넘긴다.
- 블루투스 기기는 주소를 주기적으로 바꾸므로 시간이 지나면 다른 기기로 보일 수 있다.
- Wi-Fi는 한 번 훑는 데 몇 초가 걸린다(S26 Ultra에서 약 6초). 걸으면서 찾기에는 느리므로 `heardMsAgo`를 함께 보여준다. 블루투스는 훨씬 자주 들린다.
- 화면이 꺼지면 스캔 결과가 오지 않는다.
- 학습 데이터 수집 앱([`:hotspot`](../hotspot/README.md))은 `SignalScanner.wifiOnly()`와 `wifiEvents()`로 표본을 하나씩 받는다.

## 결과

```json
{"zone_id":"front-left","started_at":"2026-12-23T05:00:00Z","duration_ms":10000,"wifi_scan_count":2,
 "unmeasured":[],"devices":[{"device_key":"a1b2c3d4e5f60718","type":"WIFI_AP","name":"hotspot",
 "median_rssi_dbm":-52.5,"max_rssi_dbm":-48,"sample_count":2,"manufacturer_ids":[]}]}
```

`unmeasured`에 있는 신호는 제대로 재지 못한 것이다. "기기 없음"으로 표시하면 안 된다.

## 위치 추정

구역마다 잰 결과와 구역의 좌표를 넘기면, 3곳 이상에서 들린 기기마다 점과 오차 범위를 돌려준다. 구조도가 아직 없으면 측정 결과를 `toJson()`으로 저장해 두고 나중에 계산한다.

```kotlin
val zones = saved.map(::zoneMeasurementFromJson)
val positions = mapOf("1" to PositionM(0.0, 0.0), "2" to PositionM(6.5, 0.0), "3" to PositionM(6.5, 5.0))   // 구역 이름 → 좌표(m)
val desks = listOf(DeskSpot("A1", 0.5, 1.0))                  // 없어도 된다. 넣으면 유력한 책상도 나온다

val found = withContext(Dispatchers.Default) { locateDevices(zones, positions, desks) }
found.toJson()
```

```json
[{"device_key":"a1b2c3d4e5f60718","type":"WIFI_AP","name":"hotspot",
  "position":{"x_m":4.2,"y_m":2.7},
  "uncertainty":{"confidence":0.95,"major_axis_m":4.8,"minor_axis_m":3.1,"angle_deg":18.0},
  "circles":[{"chance":0.5,"radius_m":1.6},{"chance":0.8,"radius_m":2.7}],
  "outside_chance":0.08,"heard_zone_ids":["1","2","3"],
  "likely_desks":[{"desk_id":"B3","chance":0.31}]}]
```

- 구역과 책상은 같은 원점과 축을 쓰는 미터 좌표여야 한다. 앱의 `ClassroomLayout.metersOf()`로 만들고, 결과는 `toGrid()`로 구조도에 그린다. `toGrid()`는 구조도에 `scale`이 있어야 한다.
- `position`과 `uncertainty`의 이름과 뜻은 `contracts/location.estimate.schema.json`과 같다. 이벤트 ID와 추적 상태는 없으므로 그 계약의 전체 메시지는 아니다.
- 구역 이름은 서로 달라야 하고, 모든 구역을 같은 `SignalScanner`로 재야 같은 기기로 이어진다.
- `outside_chance`가 크면 점을 그대로 믿지 않는다. 다만 옆 교실 기기를 잘 가려내지는 못한다.
- 점 하나로 단정하지 말고 `circles`를 함께 그린다. `position`이 중심이고 `radius_m`이 반지름이다. 문구는 "이 원 안에 있을 가능성 약 80%"처럼 쓴다. 신호가 잡혔다는 것이 부정행위라는 뜻은 아니다.
- 구역이 한 줄로 늘어서면 양쪽을 구분할 수 없다. 교실에 고르게 퍼뜨린다.
- 한 기기만 찾을 때는 `locateDesk(desks, stops)`를 쓴다. 유력한 책상 옆에서 더 재어 함께 넣으면 정확해진다.

### 신호가 세지면 진동

```kotlin
scanner.vibrateWhenStrong(context, deviceKey)          // 기준 ALERT_DBM(-10dBm). 취소할 때까지 돈다
scanner.vibrateWhenStrong(context, deviceKey, -35.0)   // 기준을 바꿀 때
// 화면도 바꾸려면: scanner.live().strongerThan(deviceKey, -35.0).collect { strong -> }
```

`run()` 중이어야 한다. 한 번 울린 뒤에는 기준보다 4dB 넘게 약해졌다가 다시 세져야 또 울린다. 위치 추정 결과와는 상관없이 세기만 본다. 핫스팟은 약 6초마다 갱신되므로 늦게 울릴 수 있다.

**-10dBm은 매우 센 값이다.** 시연 준비 중 S26 Ultra로 들은 핫스팟은 가장 셀 때도 -26dBm이었다(거리는 재지 않았다). 이 기준으로는 거의 울리지 않는다. 시연할 기기로 재어 보고 정한다.

### USB로 꽂은 ESP32 보드

ESP32-S3에 `firmware/hotspot_alarm`(fw 4 이상)을 넣고 폰과 USB-C로 이으면, 폰이 전원을 주면서 고른 대역에서 들리는 기기를 모두 받는다. 이름을 미리 알 필요가 없다. `BoardTarget`의 `band`가 `HOTSPOT`이면 2.4GHz 핫스팟과 공유기, `BLE`면 저전력 블루투스 기기다. 한 번에 한 대역만 듣고, 바꿀 때 보드가 다시 켜진다.

```kotlin
val board = HotspotBoard(context, BoardTarget(alertDbm = -35))
launch { board.run() }                       // 화면이 켜져 있는 동안. 뽑았다 꽂으면 다시 잇는다
launch { board.vibrateOnAlarm(context) }     // 기준을 넘을 때 진동
launch { board.beepOnAlarm() }                // 기준을 넘는 동안 경보음. 폰의 알람 음량을 따른다
board.state.collect { state -> }             // 가장 센 기기. BoardState.Hearing이면 rssiDbm, alarm
board.sightings.collect { heard -> }         // 들리는 모든 기기. id, rssiDbm, atMs. 이름은 board.names[id]
board.target = BoardTarget(-45, BoardBand.BLE)   // 연결 중에도 바꿀 수 있다
```

- 채널을 돌아가며 들으므로 5초 동안 한두 번만 들리는 기기도 있다. 클래식 블루투스만 쓰는 이어폰은 들리지 않는다. 안 들려도 없다는 뜻이 아니다.
- 학교 공유기도 들리고, 휴대폰 자신도 BLE를 낸다. `skipNearby()`로 지금 들리는 기기를 뺀다. 대역을 바꾸면 되돌아간다. 주소를 바꾸는 기기는 다시 들릴 수 있다.
- 폰이 처음 한 번 USB 사용을 허용할지 묻는다. 거절했으면 `askPermission()`으로 다시 묻는다.
- `Hearing.heardMsAgo`가 2초를 넘으면 지금 값으로 보여주지 않는다.
- 보드와 폰은 같은 자리에서도 세기를 다르게 잴 수 있다. 한 번의 위치 계산에 보드 값과 폰 값을 섞지 않는다. 앱의 "기기 위치 찾기"는 보드 값만 쓴다.
- Galaxy S26 Ultra와 ESP32-S3를 이어 거리별 세기와 경보를 확인했다. 여섯 곳을 재서 위치를 맞춰 본 적은 아직 없다.

한 줄에 JSON 하나씩, 줄바꿈으로 끝난다.

| 방향 | 내용 |
|---|---|
| 보드 → 폰, 모든 기기 | `{"state":"seen","band":"wifi","t":51234,"seen":[["d33424be7b08",-45,1,93]]}`. 해시한 주소, 세기, 채널(BLE는 0), 몇 ms 전에 들었는지 |
| 보드 → 폰, 이름 | `{"state":"names","band":"wifi","names":{"d33424be7b08":"이름"}}`. 8초쯤마다 |
| 보드 → 폰, 가장 센 기기 | `{"state":"ok","rssi":-42,"ago":20,"t":51234,"ch":6,"alarm":false,"devices":42,"id":"d33424be7b08","name":"이름","fw":4,"band":"wifi","ssid":"","focus":"","limit":-35}` |
| 보드 → 폰, 들리는 것이 없을 때 | `{"state":"searching","fw":4,"band":"wifi","ssid":"","focus":"","limit":-35}` |
| 폰 → 보드 | `T-35`는 경보 기준, `B0`/`B1`은 핫스팟/블루투스, `X`는 지금 들리는 기기 빼기, `Y`는 되돌리기. `S이름`과 `F주소`는 하나만 듣게 좁히고, 빈 `S`와 `F`는 푼다. 앱은 늘 풀어 둔다 |

### 실측 자료로 계산한 오차

공개 자료 [CampusRSSI](https://github.com/jinyi-yoon/CampusRSSI)의 약 10×10m 공간 네 곳, 공유기 48대의 Wi-Fi 세기로 480번 계산했다. 방 크기는 아는 것으로 했다. **교실에서 S26 Ultra로 잰 값이 아니다.**

| 잰 곳 | 80% 원의 반지름 중앙값 | 실제로 원 안에 든 비율 |
|---|---|---|
| 3곳 | 4.0m | 85% |
| 4곳 | 3.4m | 81% |
| 6곳 | 3.0m | 83% |
| 6곳 + 추정 위치 근처 6곳 | 2.0m | 86% |

더 큰 방에서는 오차가 훨씬 커진다. 16.7×10.8m 사무실에서 휴대폰끼리 4곳만 잰 [공개 자료](https://zenodo.org/records/6463354)로는 오차 중앙값이 4.8m였다.

### 합성 신호로 계산한 오차

크기가 매번 다른 교실 400개에 흔들림 5dB를 넣은 결과다. **실제 교실의 정확도가 아니다.**

| 고르게 퍼진 구역 | 오차 중앙값 | 90% |
|---|---|---|
| 3곳 | 1.3m | 2.5m |
| 4곳 | 1.2m | 2.5m |
| 6곳 | 0.9m | 2.0m |
| 9곳 | 0.8m | 1.6m |

## 시험

```bash
gradle -p app :scan:testDebugUnitTest
```
