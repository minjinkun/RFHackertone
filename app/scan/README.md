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
- 들리지 않은 구역은 신호가 약한 곳으로 본다. 놓쳤을 수 있으면 `couldMiss`로 알려 빼게 한다.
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

ESP32-S3에 `firmware/hotspot_alarm`(펌웨어 5)을 넣고 폰과 USB-C로 이으면, 폰이 전원을 주면서 고른 대역에서 들리는 기기를 모두 받는다. `BoardTarget`의 `band`가 `HOTSPOT`이면 2.4GHz 핫스팟과 공유기, `BLE`면 저전력 블루투스다. 한 번에 한 대역만 듣고, 바꿀 때 보드가 다시 켜진다.

```kotlin
val board = HotspotBoard(context, BoardTarget(alertDbm = -35))
launch { board.run() }                       // 화면이 켜져 있는 동안. 뽑았다 꽂으면 다시 잇는다
launch { board.vibrateOnAlarm(context) }     // 기준을 넘을 때 진동
launch { board.beepOnAlarm() }                // 기준을 넘는 동안 경보음. 폰의 알람 음량을 따른다
board.seen.collect { heard -> }               // 기기마다 해시한 주소, 세기, 채널, 들은 때
board.names.value[id]                         // 기기가 알린 이름. 숨겼으면 없다
board.state.collect { state -> }             // 가장 센 기기. BoardState.Hearing이면 rssiDbm, alarm
board.target = BoardTarget(-40, focus = id)   // 하나만 추적. 핫스팟이면 그 채널에 머물러 훨씬 자주 듣는다
```

- 앱의 "기기 위치 찾기"는 `seen`을 지점과 기기별로 묶어 `locateDevices()`에 넣는다. 하나만 추적하며 잰 지점은 `focus_key`에 그 기기를 적는다. 그 지점에서 다른 기기는 안 들린 것이 아니라 듣지 않은 것이다.
- `id`는 보드에만 있는 값과 섞어 해시한 주소다. 같은 보드면 다시 켜도 같고, **다른 보드로 바꾸면 모두 달라진다.** 원래 주소는 보드 밖으로 나오지 않는다.
- 펌웨어 3 이하는 기기 하나만 들으므로 `BoardState.Outdated`가 된다.
- 휴대폰 자신도 BLE를 낸다. `skipNearby()`로 지금 들리는 기기를 뺀다. 주소를 바꾸는 기기는 다시 들릴 수 있다.
- 폰이 처음 한 번 USB 사용을 허용할지 묻는다. 거절했으면 `askPermission()`으로 다시 묻는다.
- `Hearing.heardMsAgo`가 2초를 넘으면 지금 값으로 보여주지 않는다.
- 등록한 것 말고는 이름과 상관없이 모두 알린다. `skipNearby()`를 부르면 보드가 10초 안에 들은 기기를 등록해 뺀다. 여러 번 부르면 더해지고, `skipNearby(false)`면 모두 지운다. 512대까지다. 펌웨어 5는 등록한 것을 대역마다 기억해 다시 켜져도 남는다. 펌웨어 4는 대역을 바꾸면 사라진다.
- 등록한 자리에서 안 들리던 같은 이름의 학교 공유기까지 빼려고, `HotspotBoard`의 `ignored`로 이름을 걸러 가장 센 기기와 경보를 다시 정한다. 앱은 등록할 때 두 대 이상이 함께 쓰던 이름만 넣는다. 보드의 LED는 이름을 보지 않아 이런 공유기에는 켜질 수 있다.
- `BoardTarget.cueChannel`이 1~13이면 HackRF가 지목한 그 채널만 듣는다. 다른 채널의 기기는 그동안 들리지 않는다. 앱은 위치를 재거나 등록할 때 0으로 돌린다.
- 핫스팟뿐 아니라 데이터를 보내는 Wi-Fi 기기도 들린다. 학교 와이파이에 접속만 한 휴대폰이 "이름 없는 Wi-Fi 기기"로 나올 수 있다. 데이터를 주고받을 때만 들린다.
- 보드와 폰은 같은 자리에서도 세기를 다르게 잴 수 있다. 한 번의 위치 계산에 보드 값과 폰 값을 섞지 않는다. 앱은 보드 값만 쓴다.

한 줄에 JSON 하나씩, 줄바꿈으로 끝난다.

| 방향 | 내용 |
|---|---|
| 보드 → 폰, 들은 기기 | `{"state":"seen","band":"wifi","t":19435,"seen":[["d33424be7b08",-45,1,93]]}` 순서는 해시한 주소, dBm, 채널(BLE는 0), 몇 ms 전. 같은 기기는 0.4초에 한 번까지 온다 |
| 보드 → 폰, 이름 | `{"state":"names","band":"wifi","names":{"d33424be7b08":"이름"}}` 약 8초마다 |
| 보드 → 폰, 가장 센 기기 | `{"state":"ok","rssi":-42,"ago":20,"t":51234,"ch":6,"alarm":false,"devices":99,"id":"d33424be7b08","name":"이름","fw":5,"skipped":87,"cue":0,"band":"wifi","ssid":"","focus":"","limit":-35}`. 하나만 추적하는 핫스팟이면 `count`가 붙고 초당 약 33줄 온다 |
| 보드 → 폰, 아무것도 안 들릴 때 | `{"state":"searching", ...}` |
| 폰 → 보드 | `T-35`는 경보 기준, `F<주소>`는 하나만 추적, `F`는 모두 듣기, `B0`/`B1`은 핫스팟/블루투스, `X`는 10초 안에 들린 기기 등록, `Y`는 등록한 것 모두 지우기, `C6`은 6번 채널에 머물기, `C0`은 모든 채널. `S`는 예전 앱이 남긴 이름을 지운다. 이름이 남아 있으면 `seen`이 오지 않는다 |

#### 못 들은 지점을 다루는 법

보드는 채널을 돌며 들어서, 한 곳에서 5초 듣는 동안 약한 기기는 한두 번밖에 듣지 못한다. 그래서 한 번만 들려도 쓰고, 안 들린 지점은 그 기기가 다른 곳에서 들린 빈도로 볼 때 90% 넘게 들렸어야 할 만큼 오래 들은 곳만 "신호가 약한 곳"으로 본다. 나머지는 모르는 곳으로 둔다.

지금은 뺀 걸으며 재기를 가상으로 돌려 세 가지를 비교했다(교실 셋, 경우마다 360대, 책상 자리에 둔 핫스팟). **실제 교실의 정확도가 아니다.**

| 안 들린 지점을 | 약한 기기의 오차 중앙값 / 90% | 드물게 들리는 기기의 80% 원에 든 비율 |
|---|---|---|
| 늘 약하다고 봄 | 1.2m / 2.7m | 62~90% |
| 늘 모른다고 봄 | 1.4m / 3.2m | 90~93% |
| 빈도로 가림(지금) | 1.4m / 2.9m | 90~93% |

#### 한계

- 2.4GHz만 듣는다. 5GHz로 켠 핫스팟과 이어폰이 소리를 보내는 클래식 블루투스는 듣지 못한다. 접속만 한 기기는 데이터를 보낼 때만 들린다. **안 들려도 없다는 뜻이 아니다.**
- 서버의 `ble` 경고는 "블루투스 추정"이다. HackRF는 연결된 채 광고를 끈 이어폰도 잡지만 보드는 BLE 광고만 듣는다. 경고를 따라 재어도 그 이어폰은 나오지 않고, 목록의 다른 BLE 기기는 경고와 상관없을 수 있다.
- BLE 기기는 주소를 바꿔 새 기기로 보일 수 있다. 재는 도중에 바뀌면 둘로 나뉘거나 위치를 구하지 못한다.
- BLE는 주변 기기만으로 -36dBm까지 나와 기준 -35dBm 근처에서 울린 적이 있다. 앱의 BLE 기본 기준 -45dBm도 재어서 정한 값이 아니다. 시연할 기기로 맞추고, 원래 있던 기기를 먼저 뺀다.
- 전체를 듣는 방식의 위치 정확도는 **아직 교실에서 재지 않았다.** 예전에 이름으로 하나만 추적하며 걸은 두 번은 실제 자리와 약 2.9m, 2.5m 차이였다. 책상 간격은 가정한 값이다.
- 교실에서 15초씩 들었을 때 핫스팟 99대(펌웨어 4, 기기당 보고의 중앙값 4번), BLE 296대(9번)가 들렸다. BLE는 초당 약 9.9KB로 선의 한계(11.5KB)에 가까워, 더 많으면 약한 기기부터 빠진다.
- Galaxy S26 Ultra와 ESP32-S3를 이어 거리별 세기와 경보를 확인한 것은 하나만 듣던 예전 펌웨어다.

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
