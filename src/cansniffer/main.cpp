// CAN sniffer for the VW T5.2 Webasto (WWZH) reverse engineering.
//
// Hardware: LOLIN ESP32-S2 mini + SN65HVD230 transceiver (pins via build flags).
//   CAN_TX_PIN -> transceiver D/CTX (TXD), CAN_RX_PIN <- transceiver R/CRX (RXD),
//   CAN_RS_PIN -> transceiver Rs (HIGH = standby/driver off, LOW = normal),
//   -1 if Rs is not wired. Without Rs the controller's listen-only mode is the
//   only guard; TX is held recessive (HIGH) from the first instruction.
//   Do NOT add a 120 ohm terminator when tapping the vehicle bus.
//
// Host protocol: GVRET (SavvyCAN compatible). On the S2 this runs over native
//   USB CDC (baud rate ignored, host must assert DTR). On a classic ESP32 with
//   a CP2102 use 921600 baud (the CP2102 garbles 1 Mbaud).
//   Before the host sends E7 E7 the device is in text mode (human readable,
//   type "help"). After E7 E7 it speaks binary GVRET until reset.
//
// Safety: the bus is opened listen-only (no ACK, no error frames). Transmit
// is only compiled in with -D CAN_ALLOW_TX=1 and must additionally be enabled
// at runtime (text "tx on" or GVRET vendor command F1 41 01).

#include <Arduino.h>
#include <driver/twai.h>
#include <esp_timer.h>

#if defined(SNIFFER_BAP) && SNIFFER_BAP
#include "bap_demo.h"
#include "bap_fsg.h"
#endif

#ifndef CAN_TX_PIN
#define CAN_TX_PIN 21
#endif
#ifndef CAN_RX_PIN
#define CAN_RX_PIN 22
#endif
#ifndef CAN_RS_PIN
#define CAN_RS_PIN -1  // -1: Rs not wired (module ties Rs to GND)
#endif
#ifndef CAN_BITRATE
#define CAN_BITRATE 100000
#endif
#ifndef CAN_ALLOW_TX
#define CAN_ALLOW_TX 0
#endif
#ifndef SNIFFER_SERIAL_BAUD
#define SNIFFER_SERIAL_BAUD 921600
#endif

static constexpr uint16_t kBuildNumber = 1;

// ---------------------------------------------------------------------------
// TWAI handling
// ---------------------------------------------------------------------------

enum class BusState : uint8_t { Stopped = 0, Running = 1, BusOff = 2, Recovering = 3 };

struct Stats {
  uint32_t rxFrames = 0;
  uint32_t rxMissed = 0;    // driver queue overruns
  uint32_t busErrors = 0;   // bus error alerts (bit/stuff/form/CRC)
  uint32_t txFrames = 0;
  uint32_t txFailed = 0;
};

static Stats gStats;
static BusState gState = BusState::Stopped;
static uint32_t gBitrate = CAN_BITRATE;
static bool gTxEnabled = false;   // runtime switch, only effective if CAN_ALLOW_TX
static bool gInstalled = false;

static bool timingFor(uint32_t bitrate, twai_timing_config_t &t) {
  switch (bitrate) {
    case 1000000: t = TWAI_TIMING_CONFIG_1MBITS(); return true;
    case 500000:  t = TWAI_TIMING_CONFIG_500KBITS(); return true;
    case 250000:  t = TWAI_TIMING_CONFIG_250KBITS(); return true;
    case 125000:  t = TWAI_TIMING_CONFIG_125KBITS(); return true;
    case 100000:  t = TWAI_TIMING_CONFIG_100KBITS(); return true;
    case 50000:   t = TWAI_TIMING_CONFIG_50KBITS(); return true;
    case 25000:   t = TWAI_TIMING_CONFIG_25KBITS(); return true;
    case 83333:   // 80 MHz / 32 = 2.5 MHz, 30 tq
      t = {.brp = 32, .tseg_1 = 22, .tseg_2 = 7, .sjw = 3, .triple_sampling = false};
      return true;
    case 33333:   // 80 MHz / 80 = 1 MHz, 30 tq
      t = {.brp = 80, .tseg_1 = 22, .tseg_2 = 7, .sjw = 3, .triple_sampling = false};
      return true;
    default:
      return false;
  }
}

static void setTransceiverStandby(bool standby) {
  if (CAN_RS_PIN < 0) return;
  pinMode(CAN_RS_PIN, OUTPUT);
  digitalWrite(CAN_RS_PIN, standby ? HIGH : LOW);
}

static bool txActive() { return CAN_ALLOW_TX && gTxEnabled; }

static void canStop() {
  if (!gInstalled) return;
  twai_stop();
  twai_driver_uninstall();
  gInstalled = false;
  gState = BusState::Stopped;
}

static bool canStart(uint32_t bitrate) {
  canStop();
  twai_timing_config_t timing;
  if (!timingFor(bitrate, timing)) return false;

  const bool normal = txActive();
  setTransceiverStandby(!normal);

  twai_general_config_t g = TWAI_GENERAL_CONFIG_DEFAULT(
      (gpio_num_t)CAN_TX_PIN, (gpio_num_t)CAN_RX_PIN,
      normal ? TWAI_MODE_NORMAL : TWAI_MODE_LISTEN_ONLY);
  g.rx_queue_len = 256;
  g.tx_queue_len = normal ? 16 : 0;
  g.alerts_enabled = TWAI_ALERT_BUS_ERROR | TWAI_ALERT_RX_QUEUE_FULL |
                     TWAI_ALERT_BUS_OFF | TWAI_ALERT_BUS_RECOVERED |
                     TWAI_ALERT_ERR_PASS | TWAI_ALERT_TX_FAILED;
  twai_filter_config_t f = TWAI_FILTER_CONFIG_ACCEPT_ALL();

  if (twai_driver_install(&g, &timing, &f) != ESP_OK) return false;
  if (twai_start() != ESP_OK) {
    twai_driver_uninstall();
    return false;
  }
  gInstalled = true;
  gBitrate = bitrate;
  gState = BusState::Running;
  return true;
}

static void handleAlerts() {
  if (!gInstalled) return;
  uint32_t alerts = 0;
  if (twai_read_alerts(&alerts, 0) != ESP_OK) return;
  if (alerts & TWAI_ALERT_BUS_ERROR) {
    twai_status_info_t s;
    if (twai_get_status_info(&s) == ESP_OK) gStats.busErrors = s.bus_error_count;
    else gStats.busErrors++;
  }
  if (alerts & TWAI_ALERT_TX_FAILED) gStats.txFailed++;
  if (alerts & TWAI_ALERT_BUS_OFF) {
    gState = BusState::Recovering;
    twai_initiate_recovery();
  }
  if (alerts & TWAI_ALERT_BUS_RECOVERED) {
    twai_start();
    gState = BusState::Running;
  }
  twai_status_info_t s;
  if (twai_get_status_info(&s) == ESP_OK) gStats.rxMissed = s.rx_missed_count;
}

// ---------------------------------------------------------------------------
// Host side: text mode and GVRET binary mode
// ---------------------------------------------------------------------------

static bool gBinary = false;
static bool gMonitor = false;  // text mode frame printing

static void sendBytes(const uint8_t *b, size_t n) { Serial.write(b, n); }

static void putU32(uint8_t *p, uint32_t v) {
  p[0] = v & 0xFF; p[1] = (v >> 8) & 0xFF; p[2] = (v >> 16) & 0xFF; p[3] = (v >> 24) & 0xFF;
}

static uint32_t getU32(const uint8_t *p) {
  return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

static void emitFrame(const twai_message_t &m, uint32_t ts) {
  if (gBinary) {
    uint8_t buf[4 + 4 + 4 + 1 + 8 + 1];
    size_t n = 0;
    buf[n++] = 0xF1;
    buf[n++] = 0x00;
    putU32(&buf[n], ts); n += 4;
    uint32_t id = m.identifier | (m.extd ? 0x80000000UL : 0);
    putU32(&buf[n], id); n += 4;
    uint8_t len = m.rtr ? 0 : (m.data_length_code > 8 ? 8 : m.data_length_code);
    buf[n++] = (0 << 4) | len;  // bus 0
    for (uint8_t i = 0; i < len; i++) buf[n++] = m.data[i];
    buf[n++] = 0x00;
    sendBytes(buf, n);
  } else if (gMonitor) {
    char line[64];
    int p = snprintf(line, sizeof(line), "%10lu %s%03lX [%u]", (unsigned long)ts,
                     m.extd ? "x" : " ", (unsigned long)m.identifier, m.data_length_code);
    for (uint8_t i = 0; i < m.data_length_code && i < 8 && p < (int)sizeof(line) - 4; i++)
      p += snprintf(line + p, sizeof(line) - p, " %02X", m.data[i]);
    Serial.println(line);
  }
}

static void sendStatus() {  // vendor extension F1 40
  uint8_t b[2 + 1 + 12 + 1];
  b[0] = 0xF1; b[1] = 0x40;
  b[2] = (CAN_ALLOW_TX ? 0x01 : 0) | (txActive() ? 0x02 : 0);
  putU32(&b[3], gStats.rxFrames);
  putU32(&b[7], gStats.rxMissed);
  putU32(&b[11], gStats.busErrors);
  b[15] = (uint8_t)gState;
  sendBytes(b, sizeof(b));
}

static bool transmit(uint32_t id, bool ext, const uint8_t *data, uint8_t len) {
  if (!txActive() || !gInstalled) return false;
  twai_message_t m = {};
  m.identifier = id;
  m.extd = ext;
  m.data_length_code = len > 8 ? 8 : len;
  memcpy(m.data, data, m.data_length_code);
  if (twai_transmit(&m, pdMS_TO_TICKS(20)) == ESP_OK) {
    gStats.txFrames++;
    return true;
  }
  gStats.txFailed++;
  return false;
}

static void setTxEnabled(bool on) {
  if (!CAN_ALLOW_TX) on = false;
  if (on == gTxEnabled) return;
  gTxEnabled = on;
  canStart(gBitrate);  // reinstall in the new mode
}

#if defined(SNIFFER_BAP) && SNIFFER_BAP
// ---------------------------------------------------------------------------
// BAP test FSG (LSG 0x2B). Everything is built from the BAP_RE documentation (Passat B7), nothing
// is known for the T5. Text console: "bap help".
// ---------------------------------------------------------------------------
static wh::BapFsg gBap;
static wh::BapDemo gDemo;
static wh::BapCell gCustom[wh::BapFsg::kMaxCells];
static uint8_t gCustomN = 0;
static bool gCustomMode = false;
static bool gBapLog = true;

static void bapPush() {
  if (gCustomMode) {
    gBap.setCells(gCustom, gCustomN);
    return;
  }
  wh::BapCell c[wh::BapFsg::kMaxCells];
  const uint8_t n = gDemo.build(c);
  gBap.setCells(c, n);
}

static void bapEvent(const char *what, uint32_t a, uint32_t b) {
  if (!gBapLog || gBinary) return;
  Serial.printf("[bap] %s %lX %lX\n", what, (unsigned long)a, (unsigned long)b);
}

static void bapInit() {
  gBap.onEvent = bapEvent;
  bapPush();
}

static bool bapKeyFromName(const char *s, wh::bap::Key &k) {
  if (!strcmp(s, "up")) k = wh::bap::KeyUp;
  else if (!strcmp(s, "down")) k = wh::bap::KeyDown;
  else if (!strcmp(s, "left")) k = wh::bap::KeyLeft;
  else if (!strcmp(s, "right")) k = wh::bap::KeyRight;
  else if (!strcmp(s, "ok")) k = wh::bap::KeyOk;
  else if (!strcmp(s, "back")) k = wh::bap::KeyBack;
  else return false;
  return true;
}

static void bapKey(wh::bap::Key k) {
  if (gCustomMode) {  // custom screens have no logic: only report the key
    Serial.printf("[bap] key %u (custom screen)\n", (unsigned)k);
    return;
  }
  if (!gDemo.onKey(k)) return;
  Serial.printf("[bap] page %u focus %u %s\n", gDemo.page(), gDemo.focus(), gDemo.lastAction);
  bapPush();
}

// Keys of the car (0x5C1 and the like) and the console both come here.
static void bapPumpKeys() {
  wh::bap::Key k;
  while ((k = gBap.takeKey()) != wh::bap::KeyNone) bapKey(k);
}

static void bapStatus() {
  Serial.printf("bap: %s tx=%s page=%u focus=%u visible=%d acked=%u lsg=%u custom=%d queued=%u\n",
                gBap.running() ? "running" : "stopped", txActive() ? "on" : "off", gDemo.page(),
                gDemo.focus(), gBap.pageVisible(), gBap.lastAckedFrame(), gBap.clusterLsgStatus(),
                gCustomMode, gBap.queued());
  Serial.printf("ids: tx 0x%03lX rx 0x%03lX key 0x%03lX keybyte %u frame %u\n", (unsigned long)gBap.txId,
                (unsigned long)gBap.rxId, (unsigned long)gBap.keyId, gBap.keyByte, gBap.pageFrame);
  Serial.printf("keymap up/down/left/right/ok/back: %02X %02X %02X %02X %02X %02X\n", gBap.keyCodes[0],
                gBap.keyCodes[1], gBap.keyCodes[2], gBap.keyCodes[3], gBap.keyCodes[4], gBap.keyCodes[5]);
  Serial.printf("stats: rx_msgs=%lu tx_frames=%lu dropped=%lu acks=%lu keys=%lu unknown_fs=%lu\n",
                (unsigned long)gBap.stats.rxMsgs, (unsigned long)gBap.stats.txFrames,
                (unsigned long)gBap.stats.dropped, (unsigned long)gBap.stats.acks,
                (unsigned long)gBap.stats.keys, (unsigned long)gBap.stats.unknownFrameStatus);
}

static void bapHelp() {
  Serial.println("bap start|stop|status|help|log on|off");
  Serial.println("bap page <0 status|1 menu|2 types>   bap key up|down|left|right|ok|back");
  Serial.println("bap val <interior_dC> <target_dC> <coolant_dC> <phase 0-2> <remaining_min>");
  Serial.println("bap set <cell> <type hex> <attr hex> <text>   (custom screen, cell 0..11)");
  Serial.println("bap clear | bap demo        (custom screen off / demo screens again)");
  Serial.println("bap ids <tx hex> <rx hex> <key hex>   bap keybyte <n>   bap frame <1..7>");
  Serial.println("bap keymap <up> <down> <left> <right> <ok> <back>  (hex codes of the key frame)");
  Serial.println("needs 'tx on' (build cansniffer_bap). Bench only: sends on the BAP ID of the phone module.");
}

static void bapCommand(const char *a) {
  while (*a == ' ') a++;
  if (!*a || !strcmp(a, "help")) { bapHelp(); return; }
  if (!strcmp(a, "status")) { bapStatus(); return; }
  if (!strcmp(a, "start")) {
    if (!txActive()) { Serial.println("bap: 'tx on' first"); return; }
    gBap.begin(millis());
    bapPush();
    Serial.println("bap: started (config reset queued)");
    return;
  }
  if (!strcmp(a, "stop")) { gBap.stop(); Serial.println("bap: stopped"); return; }
  if (!strcmp(a, "log on")) { gBapLog = true; return; }
  if (!strcmp(a, "log off")) { gBapLog = false; return; }
  if (!strcmp(a, "demo")) { gCustomMode = false; bapPush(); return; }
  if (!strcmp(a, "clear")) { gCustomN = 0; gCustomMode = true; bapPush(); return; }
  if (!strncmp(a, "page ", 5)) {
    const int p = atoi(a + 5);
    for (int i = 0; i < 6; i++) gDemo.onKey(wh::bap::KeyBack);
    for (int i = 0; i < p && i < 2; i++) gDemo.onKey(wh::bap::KeyRight);
    gCustomMode = false;
    bapPush();
    return;
  }
  if (!strncmp(a, "key ", 4)) {
    wh::bap::Key k;
    if (!bapKeyFromName(a + 4, k)) { Serial.println("bap key: up down left right ok back"); return; }
    bapKey(k);
    return;
  }
  if (!strncmp(a, "val ", 4)) {
    int i, t, c, p, r;
    if (sscanf(a + 4, "%d %d %d %d %d", &i, &t, &c, &p, &r) != 5) { Serial.println("bap val: 5 numbers"); return; }
    gDemo.v.interior_dC = (int16_t)i;
    gDemo.v.target_dC = (int16_t)t;
    gDemo.v.coolant_dC = (int16_t)c;
    gDemo.v.phase = (uint8_t)p;
    gDemo.v.remainingMin = (uint16_t)r;
    if (!gCustomMode) bapPush();
    return;
  }
  if (!strncmp(a, "set ", 4)) {
    unsigned cell, type, attr;
    int off = 0;
    if (sscanf(a + 4, "%u %x %x %n", &cell, &type, &attr, &off) < 3 || cell >= wh::BapFsg::kMaxCells) {
      Serial.println("bap set <cell 0..11> <type hex> <attr hex> <text>");
      return;
    }
    const char *text = a + 4 + off;
    gCustom[cell].set((uint8_t)type, (uint8_t)attr, off ? text : "");
    if (cell + 1 > gCustomN) gCustomN = (uint8_t)(cell + 1);
    gCustomMode = true;
    bapPush();
    return;
  }
  if (!strncmp(a, "ids ", 4)) {
    unsigned t, r, k;
    if (sscanf(a + 4, "%x %x %x", &t, &r, &k) != 3) { Serial.println("bap ids <tx> <rx> <key> (hex)"); return; }
    gBap.txId = t;
    gBap.rxId = r;
    gBap.keyId = k;
    return;
  }
  if (!strncmp(a, "keybyte ", 8)) { gBap.keyByte = (uint8_t)(atoi(a + 8) & 7); return; }
  if (!strncmp(a, "frame ", 6)) { gBap.pageFrame = (uint8_t)atoi(a + 6); return; }
  if (!strncmp(a, "keymap ", 7)) {
    unsigned k[6];
    if (sscanf(a + 7, "%x %x %x %x %x %x", &k[0], &k[1], &k[2], &k[3], &k[4], &k[5]) != 6) {
      Serial.println("bap keymap: 6 hex codes");
      return;
    }
    for (int i = 0; i < 6; i++) gBap.keyCodes[i] = (uint8_t)k[i];
    return;
  }
  bapHelp();
}

// Called from loop(): every received frame, then the FSG's own transmit queue.
static void bapOnRx(const twai_message_t &m) {
  if (m.extd || m.rtr) return;
  gBap.onFrame(m.identifier, m.data, m.data_length_code > 8 ? 8 : m.data_length_code,
               (uint32_t)(esp_timer_get_time() / 1000));
}

static void bapLoop() {
  bapPumpKeys();
  if (!gBap.running()) return;
  if (!txActive()) {
    gBap.stop();
    Serial.println("bap: tx is off, stopped");
    return;
  }
  wh::BapCan c;
  if (gBap.poll(millis(), c)) transmit(c.id, false, c.d, c.dlc);
}
#endif  // SNIFFER_BAP

// GVRET parser state
enum class GState { Idle, Cmd, Payload };
static GState gs = GState::Idle;
static uint8_t gCmd = 0;
static uint8_t gPay[32];
static uint8_t gPayLen = 0;
static uint8_t gPayNeed = 0;

static void gvretExec() {
  switch (gCmd) {
    case 0x00: {  // TX frame: id[4] bus len data[len]
      uint32_t raw = getU32(gPay);
      uint8_t len = gPay[5] & 0x0F;
      transmit(raw & 0x1FFFFFFF, raw & 0x80000000UL, &gPay[6], len);
      break;
    }
    case 0x01: {  // time sync
      uint8_t b[6] = {0xF1, 0x01};
      putU32(&b[2], (uint32_t)esp_timer_get_time());
      sendBytes(b, sizeof(b));
      break;
    }
    case 0x05: {  // set bus config
      uint32_t v = getU32(gPay);
      uint32_t rate = v & 0x0FFFFFFF;
      bool listenOnly = v & 0x20000000UL;
      if (listenOnly && gTxEnabled) gTxEnabled = false;
      if (rate > 0 && (v & 0x40000000UL)) canStart(rate);
      break;
    }
    case 0x06: {  // get bus params
      uint8_t b[12] = {0xF1, 0x06};
      b[2] = (gInstalled ? 0x01 : 0) | (txActive() ? 0 : 0x10);
      putU32(&b[3], gBitrate);
      b[7] = 0;
      putU32(&b[8], 0);
      sendBytes(b, sizeof(b));
      break;
    }
    case 0x07: {  // device info
      uint8_t b[8] = {0xF1, 0x07, (uint8_t)(kBuildNumber & 0xFF), (uint8_t)(kBuildNumber >> 8),
                      0x20, 0, 0, 0};
      sendBytes(b, sizeof(b));
      break;
    }
    case 0x09: {  // keepalive
      uint8_t b[4] = {0xF1, 0x09, 0xDE, 0xAD};
      sendBytes(b, sizeof(b));
      break;
    }
    case 0x0C: {  // number of buses
      uint8_t b[3] = {0xF1, 0x0C, 1};
      sendBytes(b, sizeof(b));
      break;
    }
    case 0x40:  // vendor: status
      sendStatus();
      break;
    case 0x41:  // vendor: tx enable
      setTxEnabled(gPay[0] != 0);
      sendStatus();
      break;
    default:
      break;
  }
}

// Number of payload bytes after the command byte. For 0x00 the length depends
// on the len byte, handled in gvretByte().
static int payloadLenFor(uint8_t cmd) {
  switch (cmd) {
    case 0x00: return 6;   // id[4] bus len  (+data, added dynamically)
    case 0x05: return 8;
    case 0x41: return 1;
    case 0x01: case 0x06: case 0x07: case 0x09: case 0x0C: case 0x40: return 0;
    default: return -1;
  }
}

static void gvretByte(uint8_t c) {
  switch (gs) {
    case GState::Idle:
      if (c == 0xF1) gs = GState::Cmd;
      break;  // E7 and anything else ignored
    case GState::Cmd: {
      gCmd = c;
      int need = payloadLenFor(c);
      if (need < 0) { gs = GState::Idle; break; }
      gPayLen = 0;
      gPayNeed = (uint8_t)need;
      if (need == 0) { gvretExec(); gs = GState::Idle; }
      else gs = GState::Payload;
      break;
    }
    case GState::Payload:
      if (gPayLen < sizeof(gPay)) gPay[gPayLen++] = c;
      if (gCmd == 0x00 && gPayLen == 6) gPayNeed = 6 + (gPay[5] & 0x0F);
      if (gPayLen >= gPayNeed) { gvretExec(); gs = GState::Idle; }
      break;
  }
}

// --------------------------- text mode -------------------------------------

static void printStats() {
  Serial.printf("bitrate=%lu state=%u mode=%s rx=%lu missed=%lu buserr=%lu tx=%lu txfail=%lu\n",
                (unsigned long)gBitrate, (unsigned)gState, txActive() ? "NORMAL" : "LISTEN_ONLY",
                (unsigned long)gStats.rxFrames, (unsigned long)gStats.rxMissed,
                (unsigned long)gStats.busErrors, (unsigned long)gStats.txFrames,
                (unsigned long)gStats.txFailed);
}

static void scanBitrates() {
  static const uint32_t rates[] = {100000, 125000, 83333, 50000, 500000, 33333, 250000};
  const bool hadTx = gTxEnabled;
  const uint32_t prevRate = gBitrate;  // canStart() overwrites gBitrate
  gTxEnabled = false;  // scan always listen-only
  Serial.println("scan: listen-only, 1.5 s per bitrate");
  for (uint32_t r : rates) {
    if (!canStart(r)) { Serial.printf("  %7lu: start failed\n", (unsigned long)r); continue; }
    uint32_t frames = 0, errs = 0;
    uint32_t t0 = millis();
    while (millis() - t0 < 1500) {
      twai_message_t m;
      while (twai_receive(&m, 0) == ESP_OK) frames++;
      uint32_t a;
      if (twai_read_alerts(&a, pdMS_TO_TICKS(5)) == ESP_OK && (a & TWAI_ALERT_BUS_ERROR)) errs++;
    }
    twai_status_info_t s = {};
    twai_get_status_info(&s);
    Serial.printf("  %7lu: frames=%lu bus_errors=%lu (alerts=%lu)\n", (unsigned long)r,
                  (unsigned long)frames, (unsigned long)s.bus_error_count, (unsigned long)errs);
  }
  gTxEnabled = hadTx;
  canStart(prevRate);
  Serial.printf("scan done, back on %lu\n", (unsigned long)gBitrate);
}

static void printHelp() {
  Serial.println("commands: help | stats | mon on|off | rate <bps> | scan | tx on|off");
  Serial.println("binary GVRET: send E7 E7 (SavvyCAN / mcp-can-capture do this)");
#if defined(SNIFFER_BAP) && SNIFFER_BAP
  Serial.println("BAP test FSG: bap help");
#endif
}

static char gLine[64];
static uint8_t gLineLen = 0;

static void textCommand(const char *cmd) {
  if (!strcmp(cmd, "help") || !*cmd) { printHelp(); return; }
  if (!strcmp(cmd, "stats")) { printStats(); return; }
  if (!strcmp(cmd, "mon on")) { gMonitor = true; return; }
  if (!strcmp(cmd, "mon off")) { gMonitor = false; return; }
  if (!strcmp(cmd, "scan")) { scanBitrates(); return; }
  if (!strncmp(cmd, "rate ", 5)) {
    uint32_t r = strtoul(cmd + 5, nullptr, 10);
    Serial.println(canStart(r) ? "ok" : "unsupported bitrate");
    return;
  }
  if (!strcmp(cmd, "tx on")) {
    if (!CAN_ALLOW_TX) { Serial.println("tx not compiled in (CAN_ALLOW_TX=0)"); return; }
    setTxEnabled(true); printStats(); return;
  }
  if (!strcmp(cmd, "tx off")) { setTxEnabled(false); printStats(); return; }
#if defined(SNIFFER_BAP) && SNIFFER_BAP
  if (!strncmp(cmd, "bap", 3) && (cmd[3] == ' ' || cmd[3] == 0)) { bapCommand(cmd + 3); return; }
#endif
  Serial.println("unknown command, type help");
}

static uint8_t gLastByte = 0;

static void hostInput() {
  while (Serial.available()) {
    uint8_t c = (uint8_t)Serial.read();
    if (gBinary) { gvretByte(c); continue; }
    if (c == 0xE7 && gLastByte == 0xE7) {
      gBinary = true;
      gMonitor = false;
      gs = GState::Idle;
      continue;
    }
    gLastByte = c;
    if (c == 0xE7) continue;
    if (c == 0xF1) { gBinary = true; gs = GState::Cmd; continue; }  // host skipped E7 E7
    if (c == '\r' || c == '\n') {
      gLine[gLineLen] = 0;
      if (gLineLen) textCommand(gLine);
      gLineLen = 0;
    } else if (gLineLen < sizeof(gLine) - 1 && c >= 0x20 && c < 0x7F) {
      gLine[gLineLen++] = (char)c;
    }
  }
}

// ---------------------------------------------------------------------------

void setup() {
  // Keep the transceiver's TXD recessive until the TWAI driver owns the pin.
  pinMode(CAN_TX_PIN, OUTPUT);
  digitalWrite(CAN_TX_PIN, HIGH);
  Serial.setRxBufferSize(1024);
#if ARDUINO_USB_CDC_ON_BOOT
  Serial.setTxTimeoutMs(0);  // never block the CAN loop when no host is attached
#else
  Serial.setTxBufferSize(8192);
#endif
  Serial.begin(SNIFFER_SERIAL_BAUD);
  setTransceiverStandby(true);
  delay(200);
  Serial.printf("\ncansniffer build %u, tx=%s rx=%s rs=%d, tx_compiled=%d\n", kBuildNumber,
                String(CAN_TX_PIN).c_str(), String(CAN_RX_PIN).c_str(), CAN_RS_PIN, CAN_ALLOW_TX);
  if (canStart(gBitrate)) Serial.printf("TWAI listen-only @ %lu bit/s\n", (unsigned long)gBitrate);
  else Serial.println("TWAI start FAILED");
  printHelp();
#if defined(SNIFFER_BAP) && SNIFFER_BAP
  bapInit();
#endif
}

void loop() {
  hostInput();
  if (gInstalled) {
    twai_message_t m;
    // Drain up to 64 frames per loop so host input stays responsive.
    for (int i = 0; i < 64 && twai_receive(&m, 0) == ESP_OK; i++) {
      gStats.rxFrames++;
      emitFrame(m, (uint32_t)esp_timer_get_time());
#if defined(SNIFFER_BAP) && SNIFFER_BAP
      bapOnRx(m);
#endif
    }
  }
#if defined(SNIFFER_BAP) && SNIFFER_BAP
  bapLoop();
#endif
  handleAlerts();
  delay(0);
}
