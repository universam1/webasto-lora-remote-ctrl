/**
 * Simple LoRa test - based on RandomNerdTutorials TTGO LoRa32 example
 * https://randomnerdtutorials.com/ttgo-lora32-sx1276-arduino-ide/
 * 
 * Usage:
 *   Type 't' to transmit a test packet
 *   Type 'r' to put into receive mode and wait for packets
 *   Type 'f' to cycle through frequencies
 *   Type 'p' to toggle TX power (low/high) - use low when boards are close!
 *   Type 'n' to scan the 433 MHz SRD band for noise and activity (RSSI per 125 kHz channel)
 *   Type 'v' on the receiving board, then 'w' on the transmitting board: link sweep over the same channels
 *     (RSSI and SNR of probe packets per channel, both boards running this tool)
 */

#include <Arduino.h>
#include <SPI.h>
#include <LoRa.h>

// TTGO LoRa32-OLED V1.0 pins (verified from tutorial)
#define LORA_SCK 5
#define LORA_MISO 19
#define LORA_MOSI 27
#define LORA_CS 18
#define LORA_RST 14
#define LORA_DIO0 26

// Multiple frequencies to try - our boards are 433 MHz variants!
const long frequencies[] = {
  (long)433E6,   // 433 MHz ISM band (our boards!)
  (long)868E6,   // Standard EU868
  (long)866E6,   // Tutorial example
  (long)915E6,   // US915
  869500000L     // Specific EU frequency
};
const int NUM_FREQUENCIES = sizeof(frequencies) / sizeof(frequencies[0]);
int currentFreqIndex = 0;  // Start at 433 MHz

#define SYNC_WORD 0x12
#define BANDWIDTH 125E3
#define SPREADING_FACTOR 7
#define CODING_RATE 5

// TX power levels
#define TX_POWER_LOW 2     // Minimum power for close-range testing
#define TX_POWER_HIGH 17   // Default/normal power

uint32_t txCount = 0;
uint32_t rxCount = 0;
bool receiveMode = false;
bool callbackMode = false;
int txPower = TX_POWER_LOW;  // Start with low power for close-range testing

// ISR call counter for diagnostics
volatile uint32_t isrCallCount = 0;

// Callback for interrupt-based receive
void onReceiveCallback(int packetSize) {
  isrCallCount++;  // Track ISR invocations
  Serial.printf("*** CALLBACK #%lu: Received packet! size=%d ***\n", isrCallCount, packetSize);
  Serial.print("  Data: ");
  while (LoRa.available()) {
    char c = (char)LoRa.read();
    Serial.print(c);
  }
  Serial.println();
  Serial.printf("  RSSI=%d SNR=%.1f\n", LoRa.packetRssi(), LoRa.packetSnr());
  rxCount++;
}

void initLoRa() {
  long frequency = frequencies[currentFreqIndex];
  
  // Initialize SPI with explicit pins (critical for TTGO board)
  SPI.begin(LORA_SCK, LORA_MISO, LORA_MOSI, LORA_CS);
  
  // Set LoRa pins
  LoRa.setPins(LORA_CS, LORA_RST, LORA_DIO0);
  
  if (!LoRa.begin(frequency)) {
    Serial.println("LoRa init FAILED!");
    while (1) {
      delay(1000);
      Serial.println("LoRa init FAILED - halted");
    }
  }
  
  // Configure LoRa parameters
  LoRa.setTxPower(txPower);
  LoRa.setSyncWord(SYNC_WORD);
  LoRa.setSignalBandwidth(BANDWIDTH);
  LoRa.setSpreadingFactor(SPREADING_FACTOR);
  LoRa.setCodingRate4(CODING_RATE);
  LoRa.enableCrc();
  
  // Put in standby (idle) mode first, then explicitly go to receive
  LoRa.idle();
  
  Serial.printf("LoRa init OK! Freq=%lu Hz (index %d)\n", frequency, currentFreqIndex);
}

void setup() {
  Serial.begin(115200);
  delay(1000);
  
  Serial.println("\n\n=== LORA TEST (Multi-frequency) ===");
  Serial.printf("Pins: SCK=%d MISO=%d MOSI=%d CS=%d RST=%d DIO0=%d\n",
                LORA_SCK, LORA_MISO, LORA_MOSI, LORA_CS, LORA_RST, LORA_DIO0);
  Serial.printf("Config: bw=%lu sf=%d cr=%d sync=0x%02X\n",
                (unsigned long)BANDWIDTH, SPREADING_FACTOR, CODING_RATE, SYNC_WORD);
  Serial.printf("TX Power: %d dBm (LOW for close-range testing)\n", txPower);
  Serial.printf("Available frequencies:\n");
  for (int i = 0; i < NUM_FREQUENCIES; i++) {
    Serial.printf("  [%d] %lu Hz%s\n", i, frequencies[i], i == currentFreqIndex ? " <-- current" : "");
  }
  
  initLoRa();
  
  Serial.println("\nCommands:");
  Serial.println("  't' = transmit test packet");
  Serial.println("  'r' = enter receive mode (polling)");
  Serial.println("  'c' = enter receive mode (callback/interrupt)");
  Serial.println("  's' = stop receive mode");
  Serial.println("  'f' = cycle to next frequency");
  Serial.println("  'p' = toggle TX power (2dBm / 17dBm)");
  Serial.println("  'd' = diagnostics");
  Serial.println("  'i' = re-init LoRa");
  Serial.println("  'x' = register dump");
  Serial.println();
}

void transmitTest() {
  Serial.printf("Transmitting packet #%lu...", txCount);
  
  LoRa.beginPacket();
  LoRa.print("Hello ");
  LoRa.print(txCount);
  int result = LoRa.endPacket();
  
  if (result == 1) {
    Serial.println(" OK!");
    txCount++;
  } else {
    Serial.printf(" FAILED (result=%d)\n", result);
  }
}

void checkReceive() {
  int packetSize = LoRa.parsePacket();
  if (packetSize > 0) {
    Serial.printf("Received packet! size=%d rssi=%d snr=%.1f\n",
                  packetSize, LoRa.packetRssi(), LoRa.packetSnr());
    Serial.print("  Data: ");
    while (LoRa.available()) {
      char c = (char)LoRa.read();
      Serial.print(c);
    }
    Serial.println();
    rxCount++;
    Serial.printf("Total received: %lu\n", rxCount);
  }
}

// Band scan ('n'): 433.05..434.79 MHz SRD band, channel centres every 50 kHz from 433.1125 so that a 125 kHz
// channel stays inside the band. Per channel the radio sits in continuous RX and samples the current RSSI
// (RegRssiValue) every 2 ms for kDwellMs. Reported: average, 95th percentile and maximum in dBm, and the share
// of samples more than 6 dB above the quietest channel's average (activity). kPasses rounds over the band
// spread a burst over time; the result is the mean of the rounds.
static const long kScanFirstHz = 433112500L, kScanLastHz = 434737500L, kScanStepHz = 50000L;
static const int kScanCh = (int)((kScanLastHz - kScanFirstHz) / kScanStepHz) + 1;
static const uint32_t kDwellMs = 1500;
static const int kPasses = 4;

static void bandScan() {
  LoRa.onReceive(NULL);
  receiveMode = false;
  callbackMode = false;
  static int16_t samples[800];
  static float avgSum[kScanCh], p95Sum[kScanCh], busySum[kScanCh];
  static int maxAll[kScanCh];
  for (int c = 0; c < kScanCh; c++) { avgSum[c] = p95Sum[c] = busySum[c] = 0; maxAll[c] = -200; }
  Serial.printf("SCAN start: %d channels, %u ms each, %d passes (about %u s)\n", kScanCh, (unsigned)kDwellMs, kPasses,
                (unsigned)(kScanCh * kDwellMs * kPasses / 1000));
  for (int pass = 0; pass < kPasses; pass++) {
    float avgPass[kScanCh];
    int nPass[kScanCh];
    float minAvg = 0;
    static int16_t all[kScanCh][800];
    for (int c = 0; c < kScanCh; c++) {
      const long f = kScanFirstHz + c * kScanStepHz;
      LoRa.idle();
      LoRa.setFrequency(f);
      LoRa.receive();
      delay(5);
      int n = 0;
      long sum = 0;
      const uint32_t t0 = millis();
      while (millis() - t0 < kDwellMs && n < 800) {
        const int r = LoRa.rssi();
        all[c][n++] = (int16_t)r;
        sum += r;
        if (r > maxAll[c]) maxAll[c] = r;
        delay(2);
      }
      nPass[c] = n;
      avgPass[c] = n ? (float)sum / n : 0;
      if (c == 0 || avgPass[c] < minAvg) minAvg = avgPass[c];
      // 95th percentile by partial sort into samples[]
      memcpy(samples, all[c], n * sizeof(int16_t));
      for (int i = 0; i < n; i++)
        for (int j = i + 1; j < n; j++)
          if (samples[j] < samples[i]) { int16_t t = samples[i]; samples[i] = samples[j]; samples[j] = t; }
      p95Sum[c] += n ? samples[(n * 95) / 100] : 0;
      avgSum[c] += avgPass[c];
    }
    for (int c = 0; c < kScanCh; c++) {
      int busy = 0;
      for (int i = 0; i < nPass[c]; i++) busy += all[c][i] > minAvg + 6 ? 1 : 0;
      busySum[c] += nPass[c] ? 100.0f * busy / nPass[c] : 0;
    }
    Serial.printf("SCAN pass %d of %d done\n", pass + 1, kPasses);
  }
  int best = 0;
  Serial.println("SCAN freq_kHz avg_dBm p95_dBm max_dBm busy_pct");
  for (int c = 0; c < kScanCh; c++) {
    const long f = kScanFirstHz + c * kScanStepHz;
    Serial.printf("SCAN %ld %.1f %.1f %d %.1f\n", f / 1000L, avgSum[c] / kPasses, p95Sum[c] / kPasses, maxAll[c],
                  busySum[c] / kPasses);
    if (p95Sum[c] < p95Sum[best] || (p95Sum[c] == p95Sum[best] && busySum[c] < busySum[best])) best = c;
  }
  Serial.printf("SCAN best (lowest p95): %ld Hz\n", kScanFirstHz + best * kScanStepHz);
  initLoRa();
}

// Link sweep ('w' transmits, 'v' receives): the same channel grid as the band scan. The transmitting board sends
// three start packets on kSweepHomeHz, each with the time left until slot 0. From there both boards follow the
// same schedule: slot k lasts kSlotMs on channel k % kScanCh, kSweepPasses rounds. In each slot the transmitter
// waits kGuardMs (absorbs the airtime of the start packet and the retune) and sends kProbes probe packets at
// the current TX power ('p'). The receiver logs RSSI and SNR of every probe whose slot matches its own.
// Result per channel: packets received of expected, average and minimum RSSI, average SNR. Both TX and RX
// matching are in the result, as in the real link.
static const long kSweepHomeHz = 433175000L;
static const uint32_t kSlotMs = 600, kGuardMs = 120, kProbeGapMs = 80, kStartLeadMs = 1500;
static const int kProbes = 4, kSweepPasses = 3, kStartPackets = 3;

static void sweepTx() {
  LoRa.onReceive(NULL);
  receiveMode = false;
  callbackMode = false;
  LoRa.idle();
  LoRa.setFrequency(kSweepHomeHz);
  const uint32_t slot0 = millis() + kStartLeadMs;
  Serial.printf("SWEEP tx: %d channels x %d passes, %u ms per slot, %d probes, %d dBm\n", kScanCh, kSweepPasses,
                (unsigned)kSlotMs, kProbes, txPower);
  for (int i = 0; i < kStartPackets; i++) {
    const uint32_t left = slot0 - millis();
    const uint8_t pkt[7] = {'S', 'W', 'S', (uint8_t)(left & 0xFF), (uint8_t)(left >> 8), (uint8_t)kScanCh,
                            (uint8_t)kSweepPasses};
    LoRa.beginPacket();
    LoRa.write(pkt, sizeof pkt);
    LoRa.endPacket();  // blocking, about 30 ms at SF7
    delay(250);
  }
  const int slots = kScanCh * kSweepPasses;
  for (int k = 0; k < slots; k++) {
    const uint32_t start = slot0 + (uint32_t)k * kSlotMs;
    while ((int32_t)(millis() - start) < 0) delay(1);
    LoRa.idle();
    LoRa.setFrequency(kScanFirstHz + (k % kScanCh) * kScanStepHz);
    while ((int32_t)(millis() - (start + kGuardMs)) < 0) delay(1);
    for (int n = 0; n < kProbes; n++) {
      const uint8_t pkt[5] = {'S', 'W', 'P', (uint8_t)k, (uint8_t)n};
      LoRa.beginPacket();
      LoRa.write(pkt, sizeof pkt);
      LoRa.endPacket();
      delay(kProbeGapMs - 30);
    }
    if (k % kScanCh == kScanCh - 1) Serial.printf("SWEEP tx pass %d of %d done\n", k / kScanCh + 1, kSweepPasses);
  }
  Serial.println("SWEEP tx done");
  initLoRa();
}

static void sweepRx() {
  LoRa.onReceive(NULL);
  receiveMode = false;
  callbackMode = false;
  LoRa.idle();
  LoRa.setFrequency(kSweepHomeHz);
  LoRa.receive();
  Serial.printf("SWEEP rx: waiting up to 120 s for the start packet on %ld Hz (press 'w' on the other board)\n",
                kSweepHomeHz);
  uint32_t slot0 = 0;
  const uint32_t waitStart = millis();
  while (millis() - waitStart < 120000) {
    const int size = LoRa.parsePacket();
    if (size == 7) {
      uint8_t b[7];
      for (int i = 0; i < 7; i++) b[i] = (uint8_t)LoRa.read();
      if (b[0] == 'S' && b[1] == 'W' && b[2] == 'S' && b[5] == kScanCh && b[6] == kSweepPasses) {
        slot0 = millis() + (uint32_t)(b[3] | (b[4] << 8));
        Serial.printf("SWEEP rx: start packet rssi=%d snr=%.1f, slot 0 in %u ms\n", LoRa.packetRssi(),
                      LoRa.packetSnr(), (unsigned)(slot0 - millis()));
        break;
      }
    }
    delay(1);
  }
  if (!slot0) {
    Serial.println("SWEEP rx: no start packet, aborted");
    initLoRa();
    return;
  }
  static int cnt[kScanCh], minRssi[kScanCh];
  static long sumRssi[kScanCh];
  static float sumSnr[kScanCh];
  for (int c = 0; c < kScanCh; c++) { cnt[c] = 0; sumRssi[c] = 0; sumSnr[c] = 0; minRssi[c] = 0; }
  const int slots = kScanCh * kSweepPasses;
  for (int k = 0; k < slots; k++) {
    const uint32_t start = slot0 + (uint32_t)k * kSlotMs;
    while ((int32_t)(millis() - start) < 0) delay(1);
    const int c = k % kScanCh;
    LoRa.idle();
    LoRa.setFrequency(kScanFirstHz + c * kScanStepHz);
    LoRa.receive();
    while ((int32_t)(millis() - (start + kSlotMs - 10)) < 0) {
      const int size = LoRa.parsePacket();
      if (size == 5) {
        uint8_t b[5];
        for (int i = 0; i < 5; i++) b[i] = (uint8_t)LoRa.read();
        if (b[0] == 'S' && b[1] == 'W' && b[2] == 'P' && b[3] == (uint8_t)k) {
          const int r = LoRa.packetRssi();
          if (cnt[c] == 0 || r < minRssi[c]) minRssi[c] = r;
          cnt[c]++;
          sumRssi[c] += r;
          sumSnr[c] += LoRa.packetSnr();
        }
      }
      delay(1);
    }
    if (c == kScanCh - 1) Serial.printf("SWEEP rx pass %d of %d done\n", k / kScanCh + 1, kSweepPasses);
  }
  const int expected = kProbes * kSweepPasses;
  int best = -1;
  Serial.println("SWEEP freq_kHz rx_of_expected avg_rssi_dBm min_rssi_dBm avg_snr_dB");
  for (int c = 0; c < kScanCh; c++) {
    const long f = kScanFirstHz + c * kScanStepHz;
    if (cnt[c] == 0) {
      Serial.printf("SWEEP %ld 0/%d -- -- --\n", f / 1000L, expected);
      continue;
    }
    Serial.printf("SWEEP %ld %d/%d %.1f %d %.1f\n", f / 1000L, cnt[c], expected, (float)sumRssi[c] / cnt[c],
                  minRssi[c], sumSnr[c] / cnt[c]);
    if (best < 0 || (float)sumRssi[c] / cnt[c] > (float)sumRssi[best] / cnt[best]) best = c;
  }
  if (best >= 0) Serial.printf("SWEEP best (highest avg RSSI): %ld Hz\n", kScanFirstHz + best * kScanStepHz);
  initLoRa();
}

void loop() {
  // Check for serial commands
  if (Serial.available()) {
    char cmd = Serial.read();
    switch (cmd) {
      case 't':
      case 'T':
        transmitTest();
        break;
      case 'r':
      case 'R':
        Serial.println("Entering receive mode (polling)...");
        LoRa.receive();
        receiveMode = true;
        Serial.println("Now listening for packets...");
        break;
      case 'c':
      case 'C':
      {
        // Callback-based receive (uses DIO0 interrupt)
        Serial.println("Entering receive mode (callback/interrupt)...");
        Serial.printf("DIO0 pin %d -> interrupt %d\n", LORA_DIO0, digitalPinToInterrupt(LORA_DIO0));
        pinMode(LORA_DIO0, INPUT);
        int dio0State = digitalRead(LORA_DIO0);
        Serial.printf("DIO0 initial state: %s\n", dio0State ? "HIGH" : "LOW");
        isrCallCount = 0;  // Reset counter
        LoRa.onReceive(onReceiveCallback);
        LoRa.receive();
        receiveMode = false;  // Don't poll, use callback
        callbackMode = true;
        Serial.println("Now listening via interrupt callback...");
        Serial.println("Watch for DIO0 state changes and ISR call count...");
        break;
      }
      case 's':
      case 'S':
        Serial.println("Stopping receive mode");
        LoRa.onReceive(NULL);  // Disable callback if set
        LoRa.idle();
        receiveMode = false;
        callbackMode = false;
        break;
      case 'f':
      case 'F':
        // Cycle to next frequency
        LoRa.onReceive(NULL);  // Disable callback
        receiveMode = false;
        currentFreqIndex = (currentFreqIndex + 1) % NUM_FREQUENCIES;
        Serial.printf("\n*** Switching to frequency %lu Hz ***\n", frequencies[currentFreqIndex]);
        initLoRa();
        break;
      case 'p':
      case 'P':
        // Toggle TX power between low (2dBm) and high (17dBm)
        if (txPower == TX_POWER_LOW) {
          txPower = TX_POWER_HIGH;
          Serial.printf("TX Power set to HIGH (%d dBm)\n", txPower);
        } else {
          txPower = TX_POWER_LOW;
          Serial.printf("TX Power set to LOW (%d dBm) for close-range testing\n", txPower);
        }
        LoRa.setTxPower(txPower);
        break;
      case 'd':
      case 'D':
        // Diagnostic dump
        Serial.println("=== LoRa Diagnostics ===");
        Serial.printf("  Current RSSI: %d\n", LoRa.rssi());  // Current RSSI (not packet)
        Serial.printf("  Last packet RSSI: %d\n", LoRa.packetRssi());
        Serial.printf("  Last packet SNR: %.1f\n", LoRa.packetSnr());
        Serial.printf("  Frequency error: %ld Hz\n", LoRa.packetFrequencyError());
        Serial.printf("  DIO0 pin state: %s\n", digitalRead(LORA_DIO0) ? "HIGH" : "LOW");
        Serial.printf("  ISR call count: %lu\n", isrCallCount);
        Serial.printf("  Callback mode: %s\n", callbackMode ? "ACTIVE" : "inactive");
        Serial.println("  NOTE: RSSI around -127 to -157 means no signal detected");
        Serial.println("  Check that antennas are connected on BOTH boards!");
        break;
      case 'i':
      case 'I':
        // Re-init LoRa (workaround from tutorial comments)
        Serial.println("Re-initializing LoRa...");
        initLoRa();
        if (receiveMode) {
          LoRa.receive();
          Serial.println("Re-entered receive mode");
        }
        break;
      case 'n':
      case 'N':
        bandScan();
        break;
      case 'w':
      case 'W':
        sweepTx();
        break;
      case 'v':
      case 'V':
        sweepRx();
        break;
      case 'x':
      case 'X':
        // Dump registers to verify SPI communication
        Serial.println("=== LoRa Register Dump ===");
        LoRa.dumpRegisters(Serial);
        break;
    }
  }
  
  // If in receive mode, continuously check for packets
  if (receiveMode) {
    checkReceive();
    
    // Print status every 5 seconds
    static uint32_t lastStatus = 0;
    if (millis() - lastStatus > 5000) {
      Serial.printf("[Status] Listening... rxCount=%lu rssi_floor=%d\n", rxCount, LoRa.packetRssi());
      lastStatus = millis();
    }
  }
  
  // If in callback mode, monitor DIO0 and ISR status
  if (callbackMode) {
    static uint32_t lastDio0Check = 0;
    static uint32_t lastIsrCount = 0;
    static uint8_t lastDio0State = 0;
    
    if (millis() - lastDio0Check > 3000) {
      int dio0 = digitalRead(LORA_DIO0);
      if (isrCallCount != lastIsrCount) {
        Serial.printf("[Callback] ISR active! Count=%lu (delta=%lu), DIO0=%d\n", 
                      isrCallCount, isrCallCount - lastIsrCount, dio0);
        lastIsrCount = isrCallCount;
      } else {
        Serial.printf("[Callback] No ISR calls (count still %lu), DIO0=%d\n", isrCallCount, dio0);
      }
      
      if (dio0 != lastDio0State) {
        Serial.printf("[Callback] DIO0 changed: %d -> %d\n", lastDio0State, dio0);
      }
      
      lastDio0State = dio0;
      lastDio0Check = millis();
    }
  }
  
  delay(1);
}
