#include "lora_link.h"

#include <SPI.h>
#include <driver/gpio.h>
#include <stddef.h>

#include "secrets.h"

// Static members for ISR
volatile bool LoRaLink::packetAvailable = false;
uint8_t LoRaLink::isrPacketBuffer[256];
volatile int LoRaLink::isrPacketSize = 0;
volatile int LoRaLink::isrPacketRssi = 0;
volatile float LoRaLink::isrPacketSnr = 0.0f;
volatile uint32_t LoRaLink::isrCallCount = 0;
volatile bool LoRaLink::txDoneFlag = false;
bool LoRaLink::txInFlight = false;
uint32_t LoRaLink::txStartMs = 0;
volatile bool LoRaLink::irqPaused = false;
volatile bool LoRaLink::rearmWanted = false;
static volatile bool s_irqMode = false;  // enableInterrupt() ran (pauseIrq/resumeIrq are static)

// Async TX notes (LoRa 0.8.0, checked in LoRa.cpp): endPacket(true) maps DIO0 to TxDone (REG_DIO_MAPPING_1=0x40)
// and returns. onReceive() and onTxDone() attach the same DIO0 interrupt, and handleDio0Rise() dispatches on
// the IRQ flags (RxDone -> _onReceive, TxDone -> _onTxDone). LoRa.receive() maps DIO0 back to RxDone, so the
// radio must be re-armed with receive() after every TX. That is done in service(), not in the ISR (SPI access).
static const uint32_t kTxTimeoutMs = 4000;  // lost TxDone IRQ: airtime of the largest packet is ~1.81 s at SF12/BW125/CR4-5, 2.5 s at CR4-8

// Register read like the library does it (same SPI settings, CS low, address with bit 7 = 0).
static uint8_t readRadioReg(uint8_t addr) {
  SPI.beginTransaction(SPISettings(8E6, MSBFIRST, SPI_MODE0));
  digitalWrite(LORA_CS, LOW);
  SPI.transfer(addr & 0x7F);
  const uint8_t v = SPI.transfer(0x00);
  digitalWrite(LORA_CS, HIGH);
  SPI.endTransaction();
  return v;
}

static void writeRadioReg(uint8_t addr, uint8_t val) {
  SPI.beginTransaction(SPISettings(8E6, MSBFIRST, SPI_MODE0));
  digitalWrite(LORA_CS, LOW);
  SPI.transfer(addr | 0x80);
  SPI.transfer(val);
  digitalWrite(LORA_CS, HIGH);
  SPI.endTransaction();
}

// SX1276 registers and bits used for CAD (datasheet rev 5, LoRa mode).
static const uint8_t kRegOpMode = 0x01, kRegIrqFlags = 0x12, kRegDioMapping1 = 0x40;
static const uint8_t kModeLora = 0x80, kModeStdby = 0x01, kModeCad = 0x07;
static const uint8_t kIrqCadDone = 0x04, kIrqCadDetected = 0x01;
static const uint8_t kDio0None = 0xC0;  // DIO0 mapping 11: no signal, so the LoRa library's ISR stays quiet

#define LORA_ISR_ATTR IRAM_ATTR

void LORA_ISR_ATTR LoRaLink::onTxDoneISR() {
  txDoneFlag = true;
}

// Payload size by message type for the receive length check (Command 5, Status 19, Ack 0, Ping 0, Pong 4).
static int payloadSizeForType(uint8_t type) {
  switch (static_cast<proto::MsgType>(type)) {
    case proto::MsgType::Command: return sizeof(proto::CommandPayload);
    case proto::MsgType::Status:  return sizeof(proto::StatusPayload);
    case proto::MsgType::Ack:     return 0;
    case proto::MsgType::Ping:    return 0;
    case proto::MsgType::Pong:    return sizeof(proto::PongPayload);
    default:                      return -1;
  }
}

void LoRaLink::sleep() { LoRa.sleep(); }

void LoRaLink::pauseIrq() {
  if (!s_irqMode) return;
  irqPaused = true;
  detachInterrupt(digitalPinToInterrupt(LORA_DIO0));
}

void LoRaLink::resumeIrq() {
  if (!s_irqMode || !irqPaused) return;
  rearmWanted = true;  // service() attaches again, in the task that owns the radio
}

void LoRaLink::service() {
  if (rearmWanted) {
    rearmWanted = false;
    irqPaused = false;
    LoRa.onReceive(onReceiveISR);  // attachInterrupt on DIO0 again (onTxDone shares the same handler)
    if (!txInFlight) {
      writeRadioReg(kRegIrqFlags, 0xFF);  // a RxDone during the pause keeps DIO0 high: no new rising edge
      restoreRx();
    }
  }
  if (!txInFlight) return;
  if (txDoneFlag || (uint32_t)(millis() - txStartMs) > kTxTimeoutMs) {
    if (!txDoneFlag) Serial.println("[LORA] TX timeout, re-arming RX");
    txDoneFlag = false;
    txInFlight = false;
    restoreRx();  // DIO0 back to RxDone; onReceive callback stays registered
  }
}

void LoRaLink::restoreRx() {
#if defined(DEVICE_ROLE_RECEIVER)
  LoRa.idle();  // after the reply: back to the long preamble in the register, which the receiver needs for RX
  LoRa.setPreambleLength(lora::kCommandPreambleSyms);
#endif
  if (cadWanted) {
    cadState = CadState::Idle;
    LoRa.sleep();  // the next cadService() scans from here
  } else {
    LoRa.receive();
  }
}

void LoRaLink::wakeRadio() {
  if (cadWanted) {
    LoRa.idle();
    delayMicroseconds(1000);  // oscillator start-up after sleep mode (250 us typical)
  }
}

void LoRaLink::setCad(bool on) {
  if (on == cadWanted) return;
  if (on && (!configured || !interruptMode)) return;
  cadWanted = on;
  if (on) {
    cadState = CadState::Idle;  // cadService() takes the radio from continuous RX
  } else {
    cadState = CadState::Off;
    if (!txInFlight && configured) LoRa.receive();  // else service() re-arms after TxDone
  }
}

bool LoRaLink::cadScanOnce() {
  static const uint32_t kScanTimeoutMs = []() {
    const uint32_t ms = (uint32_t)(((uint64_t)10 << LORA_SF) * 1000ULL / (uint32_t)LORA_BW);  // 10 symbols
    return ms < 20 ? 20 : ms;
  }();
  cadStat.scans++;
  // No SPI access from the DIO0 ISR while the mode changes (see recv()).
  gpio_intr_disable((gpio_num_t)LORA_DIO0);
  writeRadioReg(kRegOpMode, kModeLora | kModeStdby);
  delayMicroseconds(1000);
  writeRadioReg(kRegDioMapping1, kDio0None);
  writeRadioReg(kRegIrqFlags, kIrqCadDone | kIrqCadDetected);
  writeRadioReg(kRegOpMode, kModeLora | kModeCad);
  const uint32_t t0 = millis();
  uint8_t flags = 0;
  do {
    vTaskDelay(pdMS_TO_TICKS(5));
    flags = readRadioReg(kRegIrqFlags);
  } while (!(flags & kIrqCadDone) && (uint32_t)(millis() - t0) < kScanTimeoutMs);
  writeRadioReg(kRegIrqFlags, kIrqCadDone | kIrqCadDetected);
  const bool done = flags & kIrqCadDone;
  const bool hit = done && (flags & kIrqCadDetected);
  if (!done) cadStat.timeouts++;
  if (hit) {
    cadStat.hits++;
    LoRa.receive();  // DIO0 = RxDone, continuous RX: the preamble continues into the packet
  } else {
    LoRa.sleep();
  }
  gpio_intr_enable((gpio_num_t)LORA_DIO0);
  return hit;
}

void LoRaLink::cadService() {
  if (!cadWanted || !configured || !interruptMode || txInFlight) return;
  if (cadState == CadState::Hold) {
    // The hold ends with a packet (the ISR counted it, recv() consumes it this pass) or when the longest
    // wake packet must be over. A hold that ends without a packet was a false hit.
    static const uint32_t kHoldMs =
        lora::airtimeUs(proto::wireSizeFor(sizeof(proto::CommandPayload)), LORA_SF,
                        (uint32_t)LORA_BW, LORA_CR, lora::kCommandPreambleSyms) / 1000 + 500;
    if (isrCallCount != holdIsrCount) {
      cadState = CadState::Idle;  // radio stays in RX; the next scan or a reply takes it from there
      return;
    }
    if ((uint32_t)(millis() - holdStartMs) < kHoldMs) return;
    cadStat.falseHits++;
    Serial.println("[LORA] CAD hit without a packet");
    cadState = CadState::Idle;
  }
  if (cadState != CadState::Idle) return;
  // One scan per scan period. In Sleep every pass is that long; outside Sleep loraTask runs every 10 ms. The gap is a
  // little shorter than the period, so a Sleep pass is never skipped and the long preamble always spans a scan.
  constexpr uint32_t kMinScanGapMs = RX_SLEEP_FLOOR_MS * 9 / 10;
  const uint32_t now = millis();
  if (scanned_ && (uint32_t)(now - lastScanMs) < kMinScanGapMs) return;
  scanned_ = true;
  lastScanMs = now;
  holdIsrCount = isrCallCount;
  if (cadScanOnce()) {
    holdStartMs = millis();
    cadState = CadState::Hold;
  }
}

void LoRaLink::onReceiveISR(int pktSize) {
  // CRITICAL: This runs in ISR context - must read packet data NOW!
  // The LoRa library makes packet data available only during this callback.
  // After this callback returns, the data may be lost.
  
  isrCallCount++;  // Debug counter - increment every time ISR is called
  
  if (pktSize <= 0 || pktSize > 256) return;  // Sanity check
  
  // Read all packet bytes immediately into buffer
  for (int i = 0; i < pktSize; i++) {
    if (LoRa.available()) {
      isrPacketBuffer[i] = LoRa.read();
    } else {
      // Packet data exhausted early - abort
      return;
    }
  }
  
  // Capture RSSI and SNR while packet context is valid
  isrPacketRssi = LoRa.packetRssi();
  isrPacketSnr = LoRa.packetSnr();
  
  // Store size and set flag last
  isrPacketSize = pktSize;
  packetAvailable = true;
  
  // Note: Serial.println() in ISR is generally unsafe on ESP32
}

void LoRaLink::logTxPower() {
  Serial.printf("[LORA] TX power %d dBm (PaConfig=0x%02X PaDac=0x%02X)\n", currentDbm, readRadioReg(0x09),
                readRadioReg(0x4D));
}

// Expected registers with arduino-LoRa 0.8 (wh::expectedPaConfig / expectedPaDac, tested natively):
//   2 dBm PaConfig 0x80 PaDac 0x84; 10 dBm 0x88/0x84; 17 dBm 0x8F/0x84; 18 dBm 0x8D/0x87;
//   19 dBm 0x8E/0x87; 20 dBm 0x8F/0x87.
bool LoRaLink::setTxPowerDbm(int dbm) {
  if (!configured) return false;
  service();
  if (txInFlight || rxHold()) return false;  // never change the PA while a packet is on air or arriving
  dbm = wh::clampTxDbm(dbm);
  currentDbm = dbm;
  LoRa.setTxPower(dbm, PA_OUTPUT_PA_BOOST_PIN);  // PaConfig + PaDac + OCP, valid in any mode
  restoreRx();                                   // back to RX (DIO0 = RxDone), or radio sleep in CAD mode
  logTxPower();
  return true;
}

bool LoRaLink::begin() {
  SPI.begin(LORA_SCK, LORA_MISO, LORA_MOSI, LORA_CS);
  LoRa.setPins(LORA_CS, LORA_RST, LORA_DIO0);

  Serial.printf("[LORA] Init: freq=%lu sync=0x%02X bw=%lu sf=%d cr=%d\n",
                (unsigned long)LORA_FREQUENCY_HZ, LORA_SYNC_WORD,
                (unsigned long)LORA_BW, LORA_SF, LORA_CR);
  Serial.printf("[LORA] Pins: SCK=%d MISO=%d MOSI=%d CS=%d RST=%d DIO0=%d\n",
                LORA_SCK, LORA_MISO, LORA_MOSI, LORA_CS, LORA_RST, LORA_DIO0);

  if (!LoRa.begin(LORA_FREQUENCY_HZ)) {
    Serial.println("[LORA] LoRa.begin() FAILED!");
    configured = false;
    return false;
  }

  LoRa.setSyncWord(LORA_SYNC_WORD);
  LoRa.setSignalBandwidth(LORA_BW);
  LoRa.setSpreadingFactor(LORA_SF);
  LoRa.setCodingRate4(LORA_CR);
  LoRa.enableCrc();
  // The preamble register serves TX and RX. A receiver whose register is shorter than the sender's
  // preamble never locks (bench: register 8 receives 12 symbols, not 16 or 29). Both roles therefore hold
  // the long value. The receiver sets 8 only for its own packets (send(), restoreRx()).
  LoRa.setPreambleLength(lora::kCommandPreambleSyms);
  Serial.printf("[LORA] preamble %u symbols\n", (unsigned)lora::kCommandPreambleSyms);

  // TX power at the PA_BOOST pin (the board's antenna is wired to it). Always set explicitly.
  currentDbm = wh::dbmFromBuildFlag(LORA_TX_POWER_DBM);
  LoRa.setTxPower(currentDbm, PA_OUTPUT_PA_BOOST_PIN);
  logTxPower();

  // Put radio into continuous receive mode
  LoRa.receive();

  epoch_ = secrets::nextLoraEpoch();
  Serial.printf("[LORA] Init OK, epoch %u\n", (unsigned)epoch_);
  configured = true;
  return true;
}

void LoRaLink::enableInterrupt() {
  if (!configured) {
    Serial.println("[LORA] Cannot enable interrupt - not configured!");
    return;
  }
  
  Serial.printf("[LORA] Registering ISR on DIO0 (pin %d)...\n", LORA_DIO0);
  Serial.printf("[LORA] DIO0 is digitalPinToInterrupt(%d) = %d\n", LORA_DIO0, digitalPinToInterrupt(LORA_DIO0));
  
  // Read initial DIO0 pin state (should be LOW in idle)
  pinMode(LORA_DIO0, INPUT);
  int dio0State = digitalRead(LORA_DIO0);
  Serial.printf("[LORA] DIO0 pin initial state: %s\n", dio0State ? "HIGH" : "LOW");
  
  // Ensure radio is idle before setting up interrupt
  LoRa.idle();
  delay(10);  // Let radio settle in idle mode
  
  // Set up interrupt on DIO0 pin for RX done
  LoRa.onReceive(onReceiveISR);
  LoRa.onTxDone(onTxDoneISR);  // same DIO0 pin and attachInterrupt; dispatch by IRQ flag inside the library
  packetAvailable = false;
  interruptMode = true;  // Track that we're in interrupt mode
  s_irqMode = true;
  
  delay(50);  // Give time for interrupt to register (timing jitter)
  
  Serial.printf("[LORA] ISR registered, calling LoRa.receive() to start RX mode...\n");
  
  // CRITICAL: Must call receive() to start RX mode after setting up interrupt
  LoRa.receive();
  
  delay(50);  // Let RX mode stabilize (timing jitter)
  
  Serial.println("[LORA] Interrupt-based reception enabled on DIO0");
  Serial.printf("[LORA] Verify: packetAvailable=%d, interruptMode=%d, isrCallCount=%lu\n",
                packetAvailable, interruptMode, (unsigned long)isrCallCount);
  
  // Final DIO0 state check
  dio0State = digitalRead(LORA_DIO0);
  Serial.printf("[LORA] DIO0 pin after setup: %s\n", dio0State ? "HIGH" : "LOW");
}

void LoRaLink::enablePolling() {
  if (!configured) {
    Serial.println("[LORA] Cannot enable polling - not configured!");
    return;
  }
  
  Serial.println("[LORA] Enabling polling-based reception (DIO0 interrupt bypassed)");
  pollingMode = true;
  
  // Put radio in continuous RX mode
  LoRa.receive();
  
  Serial.println("[LORA] Polling-based reception enabled");
}

void LoRaLink::poll() {
  if (!pollingMode || !configured) return;
  
  // Check if packet is available using parsePacket (non-blocking)
  int pktSize = LoRa.parsePacket();
  if (pktSize > 0 && pktSize <= 256) {
    // Read packet data into buffer (same as ISR does)
    for (int i = 0; i < pktSize; i++) {
      if (LoRa.available()) {
        isrPacketBuffer[i] = LoRa.read();
      } else {
        return;  // Data exhausted early
      }
    }
    
    // Capture RSSI and SNR
    isrPacketRssi = LoRa.packetRssi();
    isrPacketSnr = LoRa.packetSnr();
    
    // Store size and set flag
    isrPacketSize = pktSize;
    packetAvailable = true;
  }
}


bool LoRaLink::send(const proto::Packet& pkt) {
  if (!configured) {
    Serial.println("[LORA] send: not configured!");
    return false;
  }
  service();
  if (txInFlight || rxHold()) return false;  // previous transmission on air, or a packet arriving
  wakeRadio();

  // A wrapped seq would repeat a counter (and the CTR nonce) of this epoch: start a new epoch first.
  if (pkt.h.seq < lastTxSeq_ && (uint16_t)(lastTxSeq_ - pkt.h.seq) > 0x8000) {
    epoch_ = secrets::nextLoraEpoch();
    Serial.printf("[LORA] seq wrapped, new epoch %u\n", (unsigned)epoch_);
  }
  lastTxSeq_ = pkt.h.seq;

  // Copy, set the epoch, encrypt and MAC (protocol.h sealPacket)
  proto::Packet encrypted_pkt = pkt;
  encrypted_pkt.h.epoch = epoch_;
  if (!proto::sealPacket(encrypted_pkt)) {
    Serial.println("[LORA] send: MAC failed");
    return false;
  }

  if (!LoRa.beginPacket()) {  // switches the radio to standby; fails if it is transmitting
    Serial.println("[LORA] send: beginPacket failed!");
    restoreRx();
    return false;
  }

#if defined(DEVICE_ROLE_RECEIVER)
  LoRa.setPreambleLength(8);  // the sender listens continuously while awake, the reply needs no long preamble
#endif

  size_t wireSize = proto::getWirePacketSize(encrypted_pkt);
  size_t payloadSize = proto::getPayloadSize(encrypted_pkt);

  if (LoRa.write(reinterpret_cast<const uint8_t*>(&encrypted_pkt.h), sizeof(encrypted_pkt.h)) != sizeof(encrypted_pkt.h) ||
      LoRa.write(reinterpret_cast<const uint8_t*>(&encrypted_pkt.p), payloadSize) != payloadSize ||
      LoRa.write(encrypted_pkt.mac, proto::kMacLen) != proto::kMacLen) {
    Serial.println("[LORA] send: FIFO write failed");
    restoreRx();
    return false;
  }

  if (interruptMode) {
    // Asynchronous: returns right after switching to TX. TxDone arrives on DIO0 -> onTxDoneISR.
    txDoneFlag = false;
    txInFlight = true;
    txStartMs = millis();
    LoRa.endPacket(true);
  } else {
    // Polling fallback has no DIO0 interrupt: keep the blocking variant.
    LoRa.endPacket(false);
    restoreRx();
  }

  Serial.printf("[LORA] send: %s %d bytes (seq=%d, type=%d)\n", interruptMode ? "async" : "sync",
                (int)wireSize, encrypted_pkt.h.seq, static_cast<int>(encrypted_pkt.h.type));
  return true;
}

bool LoRaLink::recv(proto::Packet& pkt, int& rssi, float& snr) {
  if (!configured) return false;
  service();

  int pktSize = 0;
  uint8_t rawBuffer[256];
  
  if (packetAvailable) {
    // ISR already read the packet into buffer - copy it out
    packetAvailable = false;  // Clear flag first
    pktSize = isrPacketSize;
    rssi = isrPacketRssi;
    snr = isrPacketSnr;
    
    if (pktSize <= 0 || pktSize > 256) {
      Serial.printf("[LORA] recv: invalid ISR packet size %d\n", pktSize);
      return false;
    }
    
    // Copy packet data from ISR buffer
    memcpy(rawBuffer, (const uint8_t*)isrPacketBuffer, pktSize);
    Serial.printf("[LORA] recv: ISR packet size=%d rssi=%d snr=%.1f\n", pktSize, rssi, snr);
  } else {
    // No interrupt flag - poll for packet (backwards compatibility). Never touch the radio during TX.
    if (txInFlight) return false;
    // With the DIO0 interrupt armed the ISR owns the radio: an SPI transaction here that the
    // interrupt preempts makes the ISR block on the SPI lock (interrupt watchdog, seen on IDF).
    if (interruptMode && !pollingMode) return false;
    pktSize = LoRa.parsePacket();
    if (pktSize <= 0) return false;
    
    // Read packet data directly from LoRa
    for (int i = 0; i < pktSize && i < 256; i++) {
      if (LoRa.available()) {
        rawBuffer[i] = LoRa.read();
      } else {
        Serial.println("[LORA] recv: packet data exhausted");
        return false;
      }
    }
    
    rssi = LoRa.packetRssi();
    snr = LoRa.packetSnr();
  }
  
  // Wire format (v7): header (8) + payload (by type) + mac (4). Accept only the exact length for the type:
  // command 17 B, status 31 B, ack 12 B, ping 12 B, pong 16 B. Everything else is dropped.
  const int kHeaderSize = sizeof(proto::PacketHeader);
  const int kCrcSize = (int)proto::kMacLen;
  if (pktSize < kHeaderSize + kCrcSize) {
    Serial.printf("[LORA] drop: size=%d too short\n", pktSize);
    return false;
  }
  const int expectedPayloadBytes = payloadSizeForType(rawBuffer[offsetof(proto::PacketHeader, type)]);
  if (expectedPayloadBytes < 0) {
    Serial.printf("[LORA] drop: unknown type=%d size=%d\n", rawBuffer[offsetof(proto::PacketHeader, type)], pktSize);
    return false;
  }
  if (pktSize != kHeaderSize + expectedPayloadBytes + kCrcSize) {
    Serial.printf("[LORA] drop: size=%d, expected %d for type=%d\n", pktSize,
                  kHeaderSize + expectedPayloadBytes + kCrcSize, rawBuffer[offsetof(proto::PacketHeader, type)]);
    return false;
  }

  // Parse header and payload from buffer
  int bufferPos = 0;
  memcpy(&pkt.h, &rawBuffer[bufferPos], sizeof(pkt.h));
  bufferPos += sizeof(pkt.h);
  memcpy(&pkt.p, &rawBuffer[bufferPos], expectedPayloadBytes);
  bufferPos += expectedPayloadBytes;

  // Clear the rest of the union to avoid stale data
  if (expectedPayloadBytes < static_cast<int>(sizeof(pkt.p))) {
    memset(reinterpret_cast<uint8_t*>(&pkt.p) + expectedPayloadBytes, 0, sizeof(pkt.p) - expectedPayloadBytes);
  }

  memcpy(pkt.mac, &rawBuffer[bufferPos], proto::kMacLen);
  bufferPos += proto::kMacLen;

  // Magic and MAC over header + ciphertext, then decrypt in place
  if (!proto::openPacket(pkt)) {
    Serial.printf("[LORA] drop: %s (type=%d size=%d)\n",
                  pkt.h.magic_version != proto::kMagicVersion ? "other protocol version" : "MAC check failed, wrong key or altered",
                  rawBuffer[offsetof(proto::PacketHeader, type)], pktSize);
    return false;
  }

  // Continuous RX stays active after a packet. Re-arm only when no TX is on air (it would abort the TX).
  if (!txInFlight && !cadWanted) LoRa.receive();

  Serial.printf("[LORA] recv: packet OK (epoch=%u, seq=%u, type=%d, wireSize=%d, payloadSize=%d)\n",
                (unsigned)pkt.h.epoch, (unsigned)pkt.h.seq, static_cast<uint8_t>(pkt.h.type), pktSize,
                expectedPayloadBytes);
  return true;
}
