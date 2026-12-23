// ESP32-S3로 핫스팟 하나의 세기를 빠르게 재고, 기준보다 세면 경보를 낸다.
// 처음 한 번 전체 채널을 훑어 대상을 찾은 뒤 그 채널에 머문다. 2.4GHz만 들을 수 있다.
// 비콘은 초당 약 10번뿐이라, 폰이 와이파이를 찾을 때처럼 대상에게 짧게 물어(프로브) 답까지 듣는다. 접속하지는 않는다. 감독관 휴대폰 앱(app/scan의 HotspotBoard)이나 monitor.html과 USB로 연결한다.
#include <WiFi.h>
#include <esp_wifi.h>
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
  return "\"fw\":2,\"ssid\":\"" + name + "\",\"limit\":" + String((int)lroundf(alarmDbm));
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

void command(String s) {
  s.trim();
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
