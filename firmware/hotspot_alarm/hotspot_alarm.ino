// ESP32-S3로 고른 대역의 기기를 모두 듣고, 기기마다의 세기를 USB로 보낸다. 기준보다 센 기기가 있으면 경보를 낸다.
// 감독관 휴대폰 앱(app/scan의 HotspotBoard)이나 monitor.html과 잇는다. 2.4GHz만 들을 수 있다.
//
// 받는 명령(한 줄에 하나)
//   B0, B1     핫스팟, 블루투스(BLE). 무선 회로가 하나라 바꿀 때마다 다시 켜서 하나만 쓴다
//   T-35       경보 기준(dBm)
//   C6         HackRF가 지목한 Wi-Fi 채널(1~13)에 집중한다. "C0"은 1~13 전체 스윕으로 복귀
//   F3fa2...   이 기기만 듣는다. 핫스팟이면 그 채널에 머물러 훨씬 자주 잰다. "F"만 보내면 모두 듣는다
//   X, Y       10초 안에 들린 기기(교내 Wi-Fi 등)를 등록해 빼기, 등록한 것 모두 지우기. 여러 번 보내면 더해지고, 꺼져도 대역마다 기억한다
//   Sms1234    특정 핫스팟 이름 필터. "S"만 보내면 이름 없이 모든 미등록 2.4GHz 신호를 듣는다
//   P50        기기 하나만 들을 때 묻는 간격(ms). 0이면 묻지 않고 듣기만 한다
//
// 기기 주소는 그대로 보내지 않고, 이 보드에만 있는 값과 섞어 해시한 것을 보낸다. 접속하거나 내용을 읽지 않는다.
// 이어폰이 소리를 보내는 클래식 블루투스는 듣지 못한다.
#if __has_include(<BLEDevice.h>)
#include <BLEDevice.h>
#define RF_BLE_INIT() BLEDevice::init("")
#else
#include <BLE.h>
#define RF_BLE_INIT() BLE.begin("")
#endif
#include <Preferences.h>
#include <WiFi.h>
#include <esp_wifi.h>
#include <host/ble_gap.h>
#if __has_include(<mbedtls/sha256.h>)
#include <mbedtls/sha256.h>
#else
#include <SHA2Builder.h>
#endif
#include <algorithm>

String target = "";             // 이름으로 찾을 핫스팟. 비어 있으면 모두 듣는다
String focus = "";              // 이 기기만 들을 때 그 기기의 해시
int cueChannel = 0;             // 1~13이면 HackRF가 지목한 해당 채널에 집중, 0이면 전체 스윕
float alarmDbm = -35;
const float REARM_DB = 4;       // 기준 근처에서 켜졌다 꺼졌다 하지 않게 한다
const int BUZZER_PIN = -1;      // 능동 부저를 달면 그 핀 번호
const uint32_t REPORT_MS = 30;    // 하나만 들을 때, 새로 들은 것이 있으면 이 간격까지 바로 보낸다
const uint32_t QUIET_REPORT_MS = 200;
uint32_t askMs = 50;
const uint32_t LOST_MS = 3000;  // 이만큼 못 들으면 채널이 바뀌었을 수 있어 다시 찾는다
const uint32_t WINDOW_MS = 250; // 하나만 들을 때 이 시간 안의 중앙값을 쓴다
const uint32_t LEAST = 3;       // 드물게 들리면 시간이 지났어도 마지막 이만큼은 쓴다
const int KEEP = 16;

portMUX_TYPE lock_ = portMUX_INITIALIZER_UNLOCKED;
uint8_t salt[16];
bool ble = false;               // 듣는 대역. 꺼져도 기억한다
bool alarming = false;

// 하나만 들을 때
uint8_t bssid[6];
String askName;
struct Heard { int8_t rssi; uint32_t at; };
Heard recent[KEEP];
uint32_t heard = 0, lastHeard = 0;
volatile int channel = 0;       // 0이면 아직 찾는 중

// 모두 들을 때
const int NEAR = 256, SAMPLES = 8;   // 다 차면 가장 오래 못 들은 것을 지운다
const uint32_t NOW_MS = 2000;        // 이 안에 들은 것만 지금 있는 것으로 본다
const uint32_t SEEN_MS = 400;        // 같은 기기를 다시 보내는 간격
const uint32_t NAME_MS = 8000;       // 이름은 길어서 가끔만 보낸다
const uint32_t BUSY_MS = 60, IDLE_MS = 35;   // 핫스팟이 있는 채널과 없는 채널에 머무는 시간
struct Near {
  uint8_t mac[6], n, fresh, ch;      // n은 지금까지 들은 수, fresh는 아직 보내지 않은 수
  int8_t rssi[SAMPLES];
  uint32_t at[SAMPLES], sentAt, namedAt;
  char name[33], id[13];
};
Near nearby[NEAR], view[NEAR];
const int SKIPS = 512;
uint8_t skipped[SKIPS][6];
int skips = 0;

uint32_t lastAt(const Near &d) { return d.n ? d.at[(d.n - 1) % SAMPLES] : 0; }

// 무선 스레드에서 부른다. lock_을 쥔 채로 부른다.
void note(const uint8_t *mac, int rssi, int ch, const uint8_t *name, int len) {
  for (int i = 0; i < skips; i++) if (memcmp(skipped[i], mac, 6) == 0) return;
  int at = -1, oldest = 0;
  for (int i = 0; i < NEAR && at < 0; i++) {
    if (nearby[i].n && memcmp(nearby[i].mac, mac, 6) == 0) at = i;
    if (lastAt(nearby[i]) < lastAt(nearby[oldest])) oldest = i;
  }
  if (at < 0) {
    at = oldest;
    memset(&nearby[at], 0, sizeof(Near));
    memcpy(nearby[at].mac, mac, 6);
  }
  Near &d = nearby[at];
  d.rssi[d.n % SAMPLES] = rssi;
  d.at[d.n % SAMPLES] = millis();
  if (++d.n == 248) d.n = SAMPLES * 10;   // 넘쳐서 0이 되지 않게, 적는 자리는 그대로인 작은 수로 되돌린다
  if (d.fresh < SAMPLES) d.fresh++;
  d.ch = ch;
  if (len > 0 && name[0]) {               // 이름을 숨긴 핫스팟은 0으로 채워 보내기도 한다
    len = min<int>(len, sizeof d.name - 1);
    memcpy(d.name, name, len);
    d.name[len] = 0;
  }
}

void onPacket(void *buf, wifi_promiscuous_pkt_type_t type) {
  auto *p = (wifi_promiscuous_pkt_t *)buf;
  int end = p->rx_ctrl.sig_len - 4;
  if (end < 24) return;
  if (type == WIFI_PKT_DATA) {
    // 이름 미지정(순수 미등록 신호 추적) 모드에서는 비콘 없는 Wi-Fi 데이터 송신 기기도 잡는다.
    if (channel || target.length()) return;
    const uint8_t *ta = p->payload + 10;
    if (ta[0] & 1) return;      // 멀티캐스트/브로드캐스트 송신자 제외
    portENTER_CRITICAL(&lock_);
    note(ta, p->rx_ctrl.rssi, p->rx_ctrl.channel, nullptr, 0);
    portEXIT_CRITICAL(&lock_);
    return;
  }
  if (type != WIFI_PKT_MGMT) return;
  if (p->payload[0] != 0x80 && p->payload[0] != 0x50) return;
  if (channel) {
    if (memcmp(p->payload + 16, bssid, 6) != 0) return;
    portENTER_CRITICAL(&lock_);
    lastHeard = millis();
    recent[heard++ % KEEP] = {(int8_t)p->rx_ctrl.rssi, lastHeard};
    portEXIT_CRITICAL(&lock_);
    return;
  }
  const uint8_t *name = nullptr;
  int len = 0, ch = 0;
  for (int i = 36; i + 2 <= end && i + 2 + p->payload[i + 1] <= end; i += 2 + p->payload[i + 1]) {
    if (p->payload[i] == 0) { name = p->payload + i + 2; len = p->payload[i + 1]; }
    if (p->payload[i] == 3 && p->payload[i + 1] == 1) ch = p->payload[i + 2];
  }
  // 옆 채널의 신호가 새어 들리면 실제보다 약하게 재진다.
  if (ch && ch != p->rx_ctrl.channel) return;
  portENTER_CRITICAL(&lock_);
  note(p->payload + 16, p->rx_ctrl.rssi, p->rx_ctrl.channel, name, len);
  portEXIT_CRITICAL(&lock_);
}

int onAdvert(struct ble_gap_event *event, void *) {
  if (event->type != BLE_GAP_EVENT_DISC || event->disc.rssi > 20) return 0;   // 127은 재지 못했다는 뜻
  auto &x = event->disc;
  const uint8_t *name = nullptr;
  int len = 0;
  for (int i = 0; i + 1 < x.length_data && x.data[i] && i + 1 + x.data[i] <= x.length_data; i += x.data[i] + 1)
    if (x.data[i + 1] == 8 || x.data[i + 1] == 9) { name = x.data + i + 2; len = x.data[i] - 1; }
  portENTER_CRITICAL(&lock_);
  note(x.addr.val, x.rssi, 0, name, len);
  portEXIT_CRITICAL(&lock_);
  return 0;
}

void say(const String &line) {
  Serial.println(line);
#if ARDUINO_USB_CDC_ON_BOOT
  Serial0.println(line);        // USB 단자가 두 개인 보드는 어느 쪽에 꽂아도 보인다
#endif
}

// 선이 밀리면 듣는 일까지 늦어진다. 자리가 없으면 다음에 보낸다.
bool roomFor(int bytes) {
#if ARDUINO_USB_CDC_ON_BOOT
  return Serial0.availableForWrite() > bytes;
#else
  return Serial.availableForWrite() > bytes;
#endif
}

String quoted(const char *s) {
  String out = "\"";
  for (; *s; s++) {
    if (*s == '"' || *s == '\\') out += '\\';
    out += (uint8_t)*s < 32 ? '?' : *s;
  }
  return out + "\"";
}

// 받는 쪽이 설정이 맞는지 확인하도록 항상 함께 보낸다.
String settings() {
  return "\"fw\":5,\"band\":\"" + String(ble ? "ble" : "wifi") + "\",\"ssid\":" + quoted(target.c_str()) + ",\"focus\":\"" + focus +
         "\",\"skipped\":" + String(skips) + ",\"cue\":" + String(cueChannel) + ",\"limit\":" + String((int)lroundf(alarmDbm));
}

void setAlarm(bool on) {
  alarming = on;
#ifdef RGB_BUILTIN
  rgbLedWrite(RGB_BUILTIN, on ? 80 : 0, 0, 0);
#endif
  if (BUZZER_PIN >= 0) digitalWrite(BUZZER_PIN, on);
}

void lockOn(const uint8_t *mac, int ch, const String &name) {
  memcpy(bssid, mac, 6);
  askName = name;
  portENTER_CRITICAL(&lock_);
  heard = 0;
  lastHeard = millis();
  portEXIT_CRITICAL(&lock_);
  channel = ch;
  esp_wifi_set_promiscuous(true);
  esp_wifi_set_channel(ch, WIFI_SECOND_CHAN_NONE);
}

// 예전 방식. 이름으로 찾는다.
void find() {
  esp_wifi_set_promiscuous(false);
  setAlarm(false);
  channel = 0;
  say("{\"state\":\"searching\"," + settings() + "}");
  int n = WiFi.scanNetworks(false, false, false, 120), best = -1;
  for (int i = 0; i < n; i++)
    if (WiFi.SSID(i) == target && (best < 0 || WiFi.RSSI(i) > WiFi.RSSI(best))) best = i;
  if (best >= 0) lockOn(WiFi.BSSID(best), WiFi.channel(best), target);
  WiFi.scanDelete();
}

// 프로브 요청. 이름을 넣으면 그 핫스팟만, 비우면 이름을 숨기지 않은 모든 핫스팟이 답한다.
void ask(const String &name) {
  static const uint8_t rates[] = {1, 8, 0x82, 0x84, 0x8b, 0x96, 0x0c, 0x12, 0x18, 0x24};
  uint8_t f[24 + 2 + 32 + sizeof rates] = {0x40};
  memset(f + 4, 0xff, 6);
  esp_wifi_get_mac(WIFI_IF_STA, f + 10);
  memset(f + 16, 0xff, 6);
  int n = min<int>(name.length(), 32);
  f[25] = n;
  memcpy(f + 26, name.c_str(), n);
  memcpy(f + 26 + n, rates, sizeof rates);
  esp_wifi_80211_tx(WIFI_IF_STA, f, 26 + n + sizeof rates, true);
}

// 채널을 돌며 묻고 듣는다. cueChannel이 1~13이면 HackRF가 지목한 채널에 머물러 반응 속도를 높인다.
void sweep() {
  static int ch = 0;
  static uint32_t since = 0, stay = 0, asked = 0;
  static uint32_t busyAt[14];
  uint32_t now = millis();
  if (cueChannel >= 1 && cueChannel <= 13) {
    if (ch != cueChannel) {
      ch = cueChannel;
      since = now;
      esp_wifi_set_channel(ch, WIFI_SECOND_CHAN_NONE);
      ask("");
    } else if (now - since >= 120) {
      since = now;
      ask("");
    }
    return;
  }
  if (now - since >= stay) {
    ch = ch % 13 + 1;
    since = now;
    asked = 0;
    stay = busyAt[ch] && now - busyAt[ch] < 10000 ? BUSY_MS : IDLE_MS;
    esp_wifi_set_channel(ch, WIFI_SECOND_CHAN_NONE);
  }
  if (now - since >= asked * 20 && asked < 2) {
    asked++;
    ask("");
  }
  static uint32_t lookedAt = 0;
  if (now - lookedAt < 1000) return;
  lookedAt = now;
  for (Near &d : view) if (d.n && now - lastAt(d) < NOW_MS && d.ch < 14) busyAt[d.ch] = now;
}

static void sha256_bytes(const uint8_t *in, size_t len, uint8_t out[32]) {
#if __has_include(<mbedtls/sha256.h>)
  mbedtls_sha256(in, len, out, 0);
#else
  SHA256Builder h;
  h.begin();
  h.add(in, len);
  h.calculate();
  h.getBytes(out);
#endif
}

void nameId(Near &d) {
  uint8_t in[22], out[32];
  memcpy(in, salt, 16);
  memcpy(in + 16, d.mac, 6);
  sha256_bytes(in, sizeof in, out);
  for (int i = 0; i < 6; i++) sprintf(d.id + i * 2, "%02x", out[i]);
}

// 들은 것을 기기마다 묶어 보낸다.
void report() {
  static uint32_t statusAt = 0, seenAt = 0;
  uint32_t now = millis();
  if (now - seenAt < 50) return;
  seenAt = now;
  portENTER_CRITICAL(&lock_);
  memcpy(view, nearby, sizeof view);
  portEXIT_CRITICAL(&lock_);
  now = millis();

  int best = -1, bestRssi = -128, devices = 0;
  static int order[NEAR];
  static int8_t level[NEAR];
  int due = 0;
  for (int i = 0; i < NEAR; i++) {
    Near &d = view[i];
    if (!d.n || now - lastAt(d) > NOW_MS) continue;
    if (!d.id[0]) {
      nameId(d);
      portENTER_CRITICAL(&lock_);
      if (memcmp(nearby[i].mac, d.mac, 6) == 0) memcpy(nearby[i].id, d.id, sizeof d.id);
      portEXIT_CRITICAL(&lock_);
    }
    devices++;
    bool wanted = focus.length() == 0 || focus == d.id;
    int w[SAMPLES], n = 0;
    for (int k = 0; k < min<int>(d.n, SAMPLES); k++) if (now - d.at[k] <= NOW_MS) w[n++] = d.rssi[k];
    std::sort(w, w + n);
    level[i] = w[n / 2];
    if (wanted && n >= 2 && level[i] > bestRssi) {   // 한 번 튄 값으로 울리지 않게 한다
      bestRssi = level[i];
      best = i;
    }
    if (wanted && d.fresh && now - d.sentAt >= SEEN_MS) order[due++] = i;
  }
  // 다 보내지 못할 만큼 많으면 센 것부터 보낸다.
  std::sort(order, order + due, [](int a, int b) { return level[a] > level[b]; });

  if (!ble && focus.length() && best >= 0 && now - lastAt(view[best]) < 1000) {
    lockOn(view[best].mac, view[best].ch, view[best].name);
    return;
  }

  String line, names;
  for (int k = 0; k < due && line.length() < 600; k++) {
    Near &d = view[order[k]];
    int w[SAMPLES], n = 0;
    uint32_t age = 0;
    for (int j = 1; j <= d.fresh; j++) {
      int at = (d.n - j) % SAMPLES;
      w[n++] = d.rssi[at];
      age += now - d.at[at];
    }
    std::sort(w, w + n);
    line += String(line.length() ? "," : "") + "[\"" + d.id + "\"," + w[n / 2] + "," + d.ch + "," + age / n + "]";
    bool tell = d.name[0] && (d.namedAt == 0 || now - d.namedAt > NAME_MS) && names.length() < 300;
    if (tell) names += String(names.length() ? "," : "") + "\"" + d.id + "\":" + quoted(d.name);
    if (!roomFor(line.length() + names.length() + 300)) { if (k == 0) return; }
    portENTER_CRITICAL(&lock_);
    Near &real = nearby[order[k]];
    if (memcmp(real.mac, d.mac, 6) == 0) {
      real.fresh = 0;
      real.sentAt = now;
      if (tell) real.namedAt = now;
    }
    portEXIT_CRITICAL(&lock_);
    if (!roomFor(line.length() + names.length() + 300)) break;
  }
  String band = ble ? "ble" : "wifi";
  if (names.length()) say("{\"state\":\"names\",\"band\":\"" + band + "\",\"names\":{" + names + "}}");
  if (line.length()) say("{\"state\":\"seen\",\"band\":\"" + band + "\",\"t\":" + now + ",\"seen\":[" + line + "]}");

  bool on = best >= 0 && bestRssi >= alarmDbm - (alarming ? REARM_DB : 0);
  bool turned = on != alarming;
  if (turned) setAlarm(on);
  if (!turned && now - statusAt < QUIET_REPORT_MS) return;
  statusAt = now;
  if (best < 0) return say("{\"state\":\"searching\"," + settings() + "}");
  say("{\"state\":\"ok\",\"rssi\":" + String(bestRssi) + ",\"ago\":" + (now - lastAt(view[best])) + ",\"t\":" + now + ",\"ch\":" + view[best].ch +
      ",\"alarm\":" + (alarming ? "true" : "false") + ",\"devices\":" + devices + ",\"id\":\"" + view[best].id + "\",\"name\":" +
      quoted(view[best].name) + "," + settings() + "}");
}

// HackRF의 제안으로 대역을 바꾸면 보드가 다시 켜진다. 그때마다 등록한 것이 사라지지 않게 남긴다.
void saveSkips() {
  Preferences saved;
  saved.begin("alarm");
  const char *key = ble ? "skipBle" : "skipWifi";
  if (skips) saved.putBytes(key, skipped, skips * 6);
  else saved.remove(key);
  saved.end();
}

// 감독관 휴대폰이나 학교 공유기처럼 원래 있던 기기를 뺀다. 주소를 바꾸는 기기는 얼마 뒤 다시 들린다.
void skipNearby() {
  portENTER_CRITICAL(&lock_);
  for (Near &d : nearby) {
    if (d.n && millis() - lastAt(d) < 10000 && skips < SKIPS) memcpy(skipped[skips++], d.mac, 6);
    memset(&d, 0, sizeof d);
  }
  portEXIT_CRITICAL(&lock_);
  saveSkips();
}

void setBand(bool wantBle) {
  if (wantBle == ble) return;
  Preferences saved;
  saved.begin("alarm");
  saved.putBool("ble", wantBle);
  saved.end();
  ESP.restart();
}

void command(String s) {
  s.trim();
  if (s == "B0" || s == "B1") setBand(s == "B1");
  if (s == "X") skipNearby();
  if (s == "Y") {
    skips = 0;
    saveSkips();
  }
  if (s.startsWith("T") && s.substring(1).toFloat() < 0) alarmDbm = s.substring(1).toFloat();
  if (s.startsWith("P")) askMs = s.substring(1).toInt();
  if (s.startsWith("C")) {
    int c = s.substring(1).toInt();
    if (c >= 0 && c <= 13) cueChannel = c;
  }
  if (s.startsWith("F") && s.substring(1) != focus) {
    focus = s.substring(1);
    channel = 0;
  }
  if (s.startsWith("S") && s.substring(1) != target) {
    target = s.substring(1);
    channel = 0;                // loop()가 새로 찾는다
    if (!ble) esp_wifi_set_promiscuous(true);
  }
}

void readCommands(Stream &in, String &line) {
  while (in.available()) {
    char c = in.read();
    if (c == '\n') {
      command(line);
      line = "";
    } else if (line.length() < 40) line += c;
  }
}

void setup() {
  Serial.begin(115200);
#if ARDUINO_USB_CDC_ON_BOOT
  Serial.setTxTimeoutMs(0);     // PC가 읽지 않아도 멈추지 않는다
  Serial0.setTxBufferSize(4096);
  Serial0.begin(115200);
#endif
  if (BUZZER_PIN >= 0) pinMode(BUZZER_PIN, OUTPUT);
  Preferences saved;
  saved.begin("alarm");
  ble = saved.getBool("ble", false);
  skips = saved.getBytes(ble ? "skipBle" : "skipWifi", skipped, sizeof skipped) / 6;
  if (saved.getBytes("salt", salt, sizeof salt) != sizeof salt) {
    esp_fill_random(salt, sizeof salt);
    saved.putBytes("salt", salt, sizeof salt);
  }
  saved.end();
  if (ble) {
    RF_BLE_INIT();
    ble_gap_disc_params want = {};
    want.itvl = want.window = 80;       // 쉬지 않고 듣는다
    ble_gap_disc(BLE_OWN_ADDR_PUBLIC, BLE_HS_FOREVER, &want, onAdvert, nullptr);
    return;
  }
  WiFi.mode(WIFI_STA);
  esp_wifi_set_country_code("KR", false);
  esp_wifi_set_ps(WIFI_PS_NONE);
  wifi_promiscuous_filter_t only = {.filter_mask = WIFI_PROMIS_FILTER_MASK_MGMT | WIFI_PROMIS_FILTER_MASK_DATA};
  esp_wifi_set_promiscuous_filter(&only);
  esp_wifi_set_promiscuous_rx_cb(onPacket);
  esp_wifi_set_promiscuous(true);
}

// 한 채널에 머물며 기기 하나를 자주 잰다.
void listenToOne() {
  static uint32_t sentAt = 0, sentCount = 0, askedAt = 0;
  uint32_t now = millis();
  if (askMs && now - askedAt >= askMs) {
    askedAt = now;
    ask(askName);
  }
  Heard v[KEEP];
  portENTER_CRITICAL(&lock_);
  uint32_t count = heard, last = lastHeard;
  memcpy(v, recent, sizeof v);
  portEXIT_CRITICAL(&lock_);
  now = millis();
  if (now - last > LOST_MS) {
    channel = 0;
    setAlarm(false);
    return;
  }
  if (count == 0 || now - sentAt < (count == sentCount ? QUIET_REPORT_MS : REPORT_MS)) {
    delay(2);
    return;
  }
  sentAt = now;
  sentCount = count;

  int w[KEEP], n = 0;
  for (uint32_t i = 0; i < min<uint32_t>(count, KEEP); i++) {
    const Heard &h = v[(count - 1 - i) % KEEP];
    if (i >= LEAST && now - h.at > WINDOW_MS) break;
    w[n++] = h.rssi;
  }
  int raw = w[0];
  std::sort(w, w + n);
  int rssi = w[n / 2];
  uint32_t ago = now - last;
  bool on = ago < 1000 && rssi >= alarmDbm - (alarming ? REARM_DB : 0);
  if (on != alarming) setAlarm(on);
  char line[160];
  snprintf(line, sizeof line, "{\"state\":\"ok\",\"rssi\":%d,\"raw\":%d,\"count\":%lu,\"ago\":%lu,\"t\":%lu,\"ch\":%d,\"alarm\":%s,\"id\":\"%s\",\"name\":",
           rssi, raw, (unsigned long)count, (unsigned long)ago, (unsigned long)now, (int)channel, alarming ? "true" : "false", focus.c_str());
  say(line + quoted(askName.c_str()) + "," + settings() + "}");
}

void loop() {
  static String usb, uart;
  readCommands(Serial, usb);
#if ARDUINO_USB_CDC_ON_BOOT
  readCommands(Serial0, uart);
#endif
  if (!ble && channel) return listenToOne();
  if (!ble && target.length()) return find();
  if (!ble) sweep();
  report();
  delay(1);
}
