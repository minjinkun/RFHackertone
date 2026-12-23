// 시리얼로 "B1"을 보내면 블루투스(BLE)를, "B0"을 보내면 핫스팟을 듣는다. 무선 회로가 하나라 바꿀 때마다 다시 켜서 하나만 쓴다.
// 블루투스는 이름을 정하지 않고, 지금 가장 세게 들리는 기기의 세기를 보낸다. 이어폰이 소리를 보내는 클래식 블루투스는 듣지 못한다.
//
// ESP32-S3로 핫스팟 하나의 세기를 빠르게 재고, 기준보다 세면 경보를 낸다.
// 처음 한 번 전체 채널을 훑어 대상을 찾은 뒤 그 채널에 머문다. 2.4GHz만 들을 수 있다.
// 비콘은 초당 약 10번뿐이라, 폰이 와이파이를 찾을 때처럼 대상에게 짧게 물어(프로브) 답까지 듣는다. 접속하지는 않는다. 감독관 휴대폰 앱(app/scan의 HotspotBoard)이나 monitor.html과 USB로 연결한다.
#include <BLEDevice.h>
#include <Preferences.h>
#include <WiFi.h>
#include <esp_wifi.h>
#include <host/ble_gap.h>
#include <algorithm>

String target = "ms1234";       // 시리얼로 "S이름"을 보내면 바뀐다
float alarmDbm = -35;           // 시리얼로 "T-35"를 보내면 바뀐다
const float REARM_DB = 4;       // 기준 근처에서 켜졌다 꺼졌다 하지 않게 한다
const int BUZZER_PIN = -1;      // 능동 부저를 달면 그 핀 번호
const uint32_t REPORT_MS = 30;    // 새로 들은 것이 있으면 이 간격까지 바로 보낸다
const uint32_t QUIET_REPORT_MS = 200;
uint32_t askMs = 50;            // 대상에게 묻는 간격. 시리얼로 "P0"을 보내면 묻지 않고 듣기만 한다
const uint32_t LOST_MS = 3000;  // 이만큼 못 들으면 채널이 바뀌었을 수 있어 다시 찾는다
const uint32_t WINDOW_MS = 250; // 이 시간 안에 들은 것의 중앙값을 쓴다. 길면 튀는 값이 줄고 늦어진다
const uint32_t LEAST = 3;       // 드물게 들리면 시간이 지났어도 마지막 이만큼은 쓴다
const int KEEP = 16;

portMUX_TYPE lock_ = portMUX_INITIALIZER_UNLOCKED;
uint8_t bssid[6];
struct Heard { int8_t rssi; uint32_t at; };
Heard recent[KEEP];
uint32_t heard = 0, lastHeard = 0;
int channel = 0;
bool alarming = false;

bool ble = false;                    // 듣는 대역. 꺼져도 기억한다
const int NEAR = 128, SAMPLES = 5;   // 사람이 많은 곳에서는 수백 대가 들린다. 다 차면 가장 오래 못 들은 것을 지운다
const uint32_t BLE_WINDOW_MS = 1500; // 광고는 0.1~1초에 한 번이라 핫스팟보다 길게 본다
struct Near { uint8_t mac[6]; uint8_t n; int8_t rssi[SAMPLES]; uint32_t at[SAMPLES]; char name[21]; };
Near nearby[NEAR];
uint8_t skipped[NEAR][6];            // "X"를 보냈을 때 들리던 기기
int skips = 0;

void onPacket(void *buf, wifi_promiscuous_pkt_type_t type) {
  if (type != WIFI_PKT_MGMT) return;
  auto *p = (wifi_promiscuous_pkt_t *)buf;
  if (p->rx_ctrl.sig_len < 24 || (p->payload[0] != 0x80 && p->payload[0] != 0x50) || memcmp(p->payload + 16, bssid, 6) != 0) return;
  portENTER_CRITICAL(&lock_);
  lastHeard = millis();
  recent[heard++ % KEEP] = {(int8_t)p->rx_ctrl.rssi, lastHeard};
  portEXIT_CRITICAL(&lock_);
}

void say(const String &line) {
  Serial.println(line);
#if ARDUINO_USB_CDC_ON_BOOT
  Serial0.println(line);        // USB 단자가 두 개인 보드는 어느 쪽에 꽂아도 보인다
#endif
}

// 받는 쪽이 설정이 맞는지 확인하도록 이름과 기준을 항상 함께 보낸다.
String settings() {
  String name;
  for (char c : target) {
    if (c == '"' || c == '\\') name += '\\';
    name += c;
  }
  return "\"fw\":3,\"band\":\"" + String(ble ? "ble" : "wifi") + "\",\"ssid\":\"" + name + "\",\"limit\":" + String((int)lroundf(alarmDbm));
}

void setAlarm(bool on) {
  alarming = on;
#ifdef RGB_BUILTIN
  rgbLedWrite(RGB_BUILTIN, on ? 80 : 0, 0, 0);
#endif
  if (BUZZER_PIN >= 0) digitalWrite(BUZZER_PIN, on);
}

void find() {
  esp_wifi_set_promiscuous(false);
  setAlarm(false);
  channel = 0;
  say("{\"state\":\"searching\"," + settings() + "}");
  int n = WiFi.scanNetworks(false, false, false, 120), best = -1;
  for (int i = 0; i < n; i++)
    if (WiFi.SSID(i) == target && (best < 0 || WiFi.RSSI(i) > WiFi.RSSI(best))) best = i;
  if (best >= 0) {
    memcpy(bssid, WiFi.BSSID(best), 6);
    channel = WiFi.channel(best);
    portENTER_CRITICAL(&lock_);
    heard = 0;
    lastHeard = millis();
    portEXIT_CRITICAL(&lock_);
    esp_wifi_set_promiscuous(true);
    esp_wifi_set_channel(channel, WIFI_SECOND_CHAN_NONE);
  }
  WiFi.scanDelete();
}

// 이름을 넣은 프로브 요청. 같은 이름의 핫스팟만 답한다.
void ask() {
  static const uint8_t rates[] = {1, 8, 0x82, 0x84, 0x8b, 0x96, 0x0c, 0x12, 0x18, 0x24};
  uint8_t f[24 + 2 + 32 + sizeof rates] = {0x40};
  memset(f + 4, 0xff, 6);
  esp_wifi_get_mac(WIFI_IF_STA, f + 10);
  memset(f + 16, 0xff, 6);
  int n = min<int>(target.length(), 32);
  f[25] = n;
  memcpy(f + 26, target.c_str(), n);
  memcpy(f + 26 + n, rates, sizeof rates);
  esp_wifi_80211_tx(WIFI_IF_STA, f, 26 + n + sizeof rates, true);
}

uint32_t lastAt(const Near &d) { return d.n ? d.at[(d.n - 1) % SAMPLES] : 0; }

int onAdvert(struct ble_gap_event *event, void *) {
  if (event->type != BLE_GAP_EVENT_DISC || event->disc.rssi > 20) return 0;   // 127은 재지 못했다는 뜻
  auto &x = event->disc;
  portENTER_CRITICAL(&lock_);
  bool skip = false;
  for (int i = 0; i < skips && !skip; i++) skip = memcmp(skipped[i], x.addr.val, 6) == 0;
  if (!skip) {
    int at = -1, oldest = 0;
    for (int i = 0; i < NEAR && at < 0; i++) {
      if (nearby[i].n && memcmp(nearby[i].mac, x.addr.val, 6) == 0) at = i;
      if (lastAt(nearby[i]) < lastAt(nearby[oldest])) oldest = i;
    }
    if (at < 0) {
      at = oldest;
      nearby[at] = {};
      memcpy(nearby[at].mac, x.addr.val, 6);
    }
    Near &d = nearby[at];
    d.rssi[d.n % SAMPLES] = x.rssi;
    d.at[d.n % SAMPLES] = millis();
    if (++d.n == 250) d.n = SAMPLES * 10;   // 넘쳐서 0이 되지 않게, 적는 자리는 그대로인 작은 수로 되돌린다
    for (int i = 0; i + 1 < x.length_data && x.data[i]; i += x.data[i] + 1) {
      int len = min<int>(x.data[i] - 1, x.length_data - i - 2);
      if ((x.data[i + 1] != 8 && x.data[i + 1] != 9) || len <= 0) continue;
      len = min<int>(len, sizeof d.name - 1);
      memcpy(d.name, x.data + i + 2, len);
      d.name[len] = 0;
    }
  }
  portEXIT_CRITICAL(&lock_);
  return 0;
}

void listenBle() {
  static uint32_t sentAt = 0;
  uint32_t now = millis();
  if (now - sentAt < 100) {
    delay(2);
    return;
  }
  sentAt = now;
  static Near all[NEAR];
  portENTER_CRITICAL(&lock_);
  memcpy(all, nearby, sizeof all);
  portEXIT_CRITICAL(&lock_);
  now = millis();
  int best = -1, rssi = -128, devices = 0;
  for (int i = 0; i < NEAR; i++) {
    int w[SAMPLES], n = 0;
    for (int k = 0; k < min<int>(all[i].n, SAMPLES); k++) if (now - all[i].at[k] <= BLE_WINDOW_MS) w[n++] = all[i].rssi[k];
    if (n) devices++;
    if (n < 2) continue;                // 한 번 튄 값으로 울리지 않게 한다
    std::sort(w, w + n);
    if (w[n / 2] > rssi) {
      rssi = w[n / 2];
      best = i;
    }
  }
  if (best < 0) {
    if (alarming) setAlarm(false);
    static uint32_t quietAt = 0;
    if (now - quietAt < 500) return;
    quietAt = now;
    say("{\"state\":\"searching\"," + settings() + "}");
    return;
  }
  bool on = rssi >= alarmDbm - (alarming ? REARM_DB : 0);
  if (on != alarming) setAlarm(on);
  for (char *c = all[best].name; *c; c++) if (*c < 32 || *c > 126 || *c == '"' || *c == '\\') *c = '?';
  char line[200];
  snprintf(line, sizeof line, "{\"state\":\"ok\",\"rssi\":%d,\"ago\":%lu,\"t\":%lu,\"ch\":0,\"alarm\":%s,\"devices\":%d,\"skipped\":%d,\"name\":\"%s\",",
           rssi, (unsigned long)(now - lastAt(all[best])), (unsigned long)now, alarming ? "true" : "false", devices, skips, all[best].name);
  say(line + settings() + "}");
}

// 감독관 휴대폰처럼 원래 있던 기기를 뺀다. 주소가 바뀌는 기기는 15분쯤 뒤 다시 들린다.
void skipNearby() {
  portENTER_CRITICAL(&lock_);
  for (Near &d : nearby) {
    if (d.n && millis() - lastAt(d) < 5000 && skips < NEAR) memcpy(skipped[skips++], d.mac, 6);
    d = {};
  }
  portEXIT_CRITICAL(&lock_);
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
  if (s == "Y") skips = 0;
  if (s.startsWith("T") && s.substring(1).toFloat() < 0) alarmDbm = s.substring(1).toFloat();
  if (s.startsWith("P")) askMs = s.substring(1).toInt();
  if (s.startsWith("S") && s.length() > 1 && s.substring(1) != target) {
    target = s.substring(1);
    channel = 0;                // loop()가 새로 찾는다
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
  Serial0.begin(115200);
#endif
  if (BUZZER_PIN >= 0) pinMode(BUZZER_PIN, OUTPUT);
  Preferences saved;
  saved.begin("alarm");
  ble = saved.getBool("ble", false);
  saved.end();
  if (ble) {
    BLEDevice::init("");
    ble_gap_disc_params want = {};
    want.itvl = want.window = 80;       // 쉬지 않고 듣는다
    ble_gap_disc(BLE_OWN_ADDR_PUBLIC, BLE_HS_FOREVER, &want, onAdvert, nullptr);
    return;
  }
  WiFi.mode(WIFI_STA);
  esp_wifi_set_country_code("KR", false);
  esp_wifi_set_ps(WIFI_PS_NONE);
  wifi_promiscuous_filter_t only = {.filter_mask = WIFI_PROMIS_FILTER_MASK_MGMT};
  esp_wifi_set_promiscuous_filter(&only);
  esp_wifi_set_promiscuous_rx_cb(onPacket);
}

void loop() {
  static String usb, uart;
  readCommands(Serial, usb);
#if ARDUINO_USB_CDC_ON_BOOT
  readCommands(Serial0, uart);
#endif
  if (ble) return listenBle();
  static uint32_t sentAt = 0, sentCount = 0, askedAt = 0;
  if (channel == 0) {
    find();
    return;
  }
  uint32_t now = millis();
  if (askMs && now - askedAt >= askMs) {
    askedAt = now;
    ask();
  }
  Heard v[KEEP];
  portENTER_CRITICAL(&lock_);
  uint32_t count = heard, last = lastHeard;
  memcpy(v, recent, sizeof v);
  portEXIT_CRITICAL(&lock_);
  now = millis();
  if (now - last > LOST_MS) {
    find();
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
  char line[144];
  snprintf(line, sizeof line, "{\"state\":\"ok\",\"rssi\":%d,\"raw\":%d,\"count\":%lu,\"ago\":%lu,\"t\":%lu,\"ch\":%d,\"alarm\":%s,",
           rssi, raw, (unsigned long)count, (unsigned long)ago, (unsigned long)now, channel, alarming ? "true" : "false");
  say(line + settings() + "}");
}
