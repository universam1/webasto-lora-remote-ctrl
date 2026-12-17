#include <unity.h>
#include "power_policy.h"

using namespace wh;

static const uint32_t S = 1000UL;
static const uint32_t MIN = 60000UL;
static const uint32_t H = 3600000UL;

void setUp() {}
void tearDown() {}

static PowerInputs at(uint32_t now) {
  PowerInputs i;
  i.now = now;
  return i;
}

static PowerPolicy asleep(uint32_t t0 = 0) {
  PowerPolicy pp;
  pp.begin(t0);
  pp.step(at(t0 + 10 * MIN));
  return pp;
}

void test_active_falls_asleep_after_idle() {
  PowerPolicy pp;
  pp.begin(0);
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(at(10 * MIN - 1)).state);
  PowerOutputs o = pp.step(at(10 * MIN));
  TEST_ASSERT_EQUAL(PowerState::Sleep, o.state);
  TEST_ASSERT_FALSE(o.bleOn);
}

void test_heater_and_ble_keep_active() {
  PowerPolicy pp;
  pp.begin(0);
  PowerInputs i = at(30 * MIN);
  i.heaterBusy = true;
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(i).state);
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(at(39 * MIN)).state);
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(at(40 * MIN)).state);
  PowerInputs b = at(41 * MIN);
  b.bleConnected = true;
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(b).state);
  b.now = 90 * MIN;
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(b).state);
}

void test_force_sleep_leaves_active_at_once() {
  PowerPolicy pp;
  pp.begin(0);
  PowerInputs i = at(1 * S);
  i.forceSleep = true;
  PowerOutputs o = pp.step(i);
  TEST_ASSERT_EQUAL(PowerState::Sleep, o.state);
  TEST_ASSERT_FALSE(o.bleOn);
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(at(2 * S)).state);  // stays asleep without the flag
}

void test_force_sleep_refused_while_heater_busy_or_user_wakes() {
  PowerPolicy pp;
  pp.begin(0);
  PowerInputs i = at(1 * S);
  i.forceSleep = true;
  i.heaterBusy = true;
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(i).state);
  i = at(2 * S);
  i.forceSleep = true;
  i.wakeButton = true;
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(i).state);
}

void test_user_wakes_from_sleep() {
  PowerPolicy pp = asleep();
  PowerInputs i = at(11 * MIN);
  i.wakeLora = true;
  PowerOutputs o = pp.step(i);
  TEST_ASSERT_EQUAL(PowerState::Active, o.state);
  TEST_ASSERT_TRUE(o.bleOn);
}

void test_passive_ok_wakes_bus_once_and_publishes() {
  PowerPolicy pp = asleep();
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(at(12 * H - 1)).state);
  PowerOutputs o = pp.step(at(12 * H));
  TEST_ASSERT_EQUAL(PowerState::Passive, o.state);
  TEST_ASSERT_FALSE(o.bleOn);
  TEST_ASSERT_FALSE(o.requestBusWake);
  PowerInputs w = at(12 * H + 5 * S);
  w.wifiConnected = true;
  TEST_ASSERT_TRUE(pp.step(w).requestBusWake);
  w.now += S;
  TEST_ASSERT_FALSE(pp.step(w).requestBusWake);
  w.now = 12 * H + 11 * S;
  o = pp.step(w);  // listen ends, publish phase
  TEST_ASSERT_EQUAL(PowerState::Passive, o.state);
  TEST_ASSERT_TRUE(o.requestPublish);
  w.now += S;
  w.published = true;
  o = pp.step(w);
  TEST_ASSERT_EQUAL(PowerState::Sleep, o.state);
  TEST_ASSERT_TRUE(o.passiveDone);
  TEST_ASSERT_EQUAL_UINT32(w.now + 12 * H, o.nextTimerMs);
  TEST_ASSERT_EQUAL_UINT8(0, pp.wifiFails());
}

static PowerInputs inListen(PowerPolicy& pp, bool solarWanted) {
  pp.step(at(12 * H));
  PowerInputs w = at(12 * H + 5 * S);
  w.wifiConnected = true;
  w.solarWanted = solarWanted;
  pp.step(w);  // WiFi up: listen phase starts here
  return w;
}

void test_passive_scan_runs_for_the_listen_time_then_publishes() {
  PowerPolicy pp = asleep();
  PowerInputs w = inListen(pp, true);
  const uint32_t t0 = w.now;
  w.now = t0 + 1 * S;
  PowerOutputs o = pp.step(w);
  TEST_ASSERT_TRUE(o.scanOn);
  TEST_ASSERT_FALSE(o.bleOn);  // scan only, the GATT side is not an "Active" reason
  w.now = t0 + 6 * S - 1;
  o = pp.step(w);
  TEST_ASSERT_FALSE(o.requestPublish);
  TEST_ASSERT_TRUE(o.scanOn);
  w.now = t0 + 6 * S;  // listenMs over: BLE off, publish requested, no record needed
  o = pp.step(w);
  TEST_ASSERT_TRUE(o.requestPublish);
  TEST_ASSERT_FALSE(o.scanOn);
  w.now += S;
  w.published = true;
  o = pp.step(w);
  TEST_ASSERT_EQUAL(PowerState::Sleep, o.state);
  TEST_ASSERT_FALSE(o.scanOn);
  TEST_ASSERT_EQUAL_UINT8(0, pp.wifiFails());  // a missing record is no WiFi failure
}

void test_passive_without_key_does_not_scan_or_wait() {
  PowerPolicy pp = asleep();
  PowerInputs w = inListen(pp, false);
  const uint32_t t0 = w.now;
  w.now = t0 + 1 * S;
  TEST_ASSERT_FALSE(pp.step(w).scanOn);
  w.now = t0 + 6 * S;
  TEST_ASSERT_TRUE(pp.step(w).requestPublish);
}

void test_scan_is_off_while_waiting_for_wifi_and_in_peek() {
  PowerPolicy pp = asleep();
  PowerInputs w = at(12 * H);
  w.solarWanted = true;
  PowerOutputs o = pp.step(w);  // passive, no WiFi yet
  TEST_ASSERT_EQUAL(PowerState::Passive, o.state);
  TEST_ASSERT_FALSE(o.scanOn);
  w.now += 3 * S;
  TEST_ASSERT_FALSE(pp.step(w).scanOn);
}

void test_passive_without_wifi_never_wakes_bus() {
  PowerPolicy pp = asleep();
  pp.step(at(12 * H));
  PowerOutputs o = pp.step(at(12 * H + 30 * S));
  TEST_ASSERT_EQUAL(PowerState::Sleep, o.state);
  TEST_ASSERT_FALSE(o.requestBusWake);
  TEST_ASSERT_TRUE(o.passiveDone);
  TEST_ASSERT_EQUAL_UINT8(1, pp.wifiFails());
  const uint32_t d = o.nextTimerMs - (12 * H + 30 * S);
  TEST_ASSERT_TRUE(d > 0 && d <= 12 * H);
}

void test_retry_delay_bounds() {
  PowerParams p;
  uint32_t prev = 0;
  for (int f = 1; f <= 255; f++) {
    uint32_t d = wifiRetryDelayMs((uint8_t)f, p);
    TEST_ASSERT_TRUE(d > 0);
    TEST_ASSERT_TRUE(d <= p.passiveIntervalMs);
    TEST_ASSERT_TRUE(d >= prev);  // never shorter after more failures
    prev = d;
  }
}

void test_can_rx_wake_skips_bus_wake() {
  PowerPolicy pp = asleep();
  PowerInputs c = at(1 * H);
  c.wakeCanRx = true;
  TEST_ASSERT_EQUAL(PowerState::Passive, pp.step(c).state);
  PowerInputs w = at(1 * H + S);
  w.wifiConnected = true;
  TEST_ASSERT_FALSE(pp.step(w).requestBusWake);
}

void test_can_rx_holdoff_after_passive() {
  PowerPolicy pp = asleep();
  pp.step(at(12 * H));
  pp.step(at(12 * H + 30 * S));  // no WiFi: window ends
  PowerInputs c = at(12 * H + 5 * MIN);
  c.wakeCanRx = true;
  TEST_ASSERT_TRUE(pp.step(c).peek);  // inside the hold-off (10 min): only a look at the bus, no window
  c.now += 2 * S;
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(c).state);
  c.now = 12 * H + 30 * S + 10 * MIN;
  TEST_ASSERT_EQUAL(PowerState::Passive, pp.step(c).state);
}

void test_vehicle_on_wakes_and_holds_active() {
  PowerPolicy pp = asleep();
  PowerInputs v = at(1 * H);
  v.vehicleOn = true;
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(v).state);
  v.now = 1 * H + 3 * H;  // hours later, still on (ignition only or engine): no idle sleep
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(v).state);
  v.vehicleOn = false;
  v.now += 89 * S;
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(v).state);
  v.now += 1 * S;  // 90 s after the last vehicleOn
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(v).state);
}

void test_ignition_off_hold_is_90_s() {
  TEST_ASSERT_EQUAL_UINT32(90000, kVehicleOffBurstHoldMs);
  TEST_ASSERT_EQUAL_UINT32(kVehicleOffBurstHoldMs, PowerParams().vehicleOffBurstHoldMs);
  TEST_ASSERT_EQUAL_UINT32(30000, PowerParams().vehicleOffHoldMs);
  TEST_ASSERT_TRUE(PowerParams().ignitionOffBurst);
}

void test_ignition_off_requests_burst_once() {
  PowerPolicy pp;
  pp.begin(0);
  PowerInputs v = at(1 * MIN);
  v.vehicleOn = true;
  TEST_ASSERT_FALSE(pp.step(v).advBurst);  // rising edge: BLE just runs
  v.now += 1 * H;
  TEST_ASSERT_FALSE(pp.step(v).advBurst);
  v.vehicleOn = false;
  v.now += 200;
  TEST_ASSERT_TRUE(pp.step(v).advBurst);   // falling edge, nobody connected
  v.now += 200;
  TEST_ASSERT_FALSE(pp.step(v).advBurst);  // one shot
  v.now += 60 * S;
  TEST_ASSERT_FALSE(pp.step(v).advBurst);
}

void test_ignition_off_with_client_no_burst_and_30_s_after_it_left() {
  PowerPolicy pp;
  pp.begin(0);
  PowerInputs v = at(1 * MIN);
  v.vehicleOn = true;
  v.bleConnected = true;
  pp.step(v);
  v.vehicleOn = false;
  v.now += 200;
  TEST_ASSERT_FALSE(pp.step(v).advBurst);  // a client is connected: no burst
  v.now += 20 * MIN;
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(v).state);  // the client keeps Active
  // the client leaves after this step: the ignition-off wait (30 s, no burst) counts from there, not activeIdleMs
  const uint32_t left = v.now;
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(at(left + 30 * S - 1)).state);
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(at(left + 30 * S)).state);
}

// Phone wake latency (3.5 to 33 s, median 5 to 20 s) fits into the hold; a link then holds Active.
void test_phone_connects_late_in_ignition_off_hold() {
  PowerPolicy pp;
  pp.begin(0);
  PowerInputs v = at(1 * MIN);
  v.vehicleOn = true;
  pp.step(v);
  const uint32_t off = v.now;  // last vehicleOn
  v.vehicleOn = false;
  v.now += 200;
  TEST_ASSERT_TRUE(pp.step(v).advBurst);
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(at(off + 33 * S)).state);
  PowerInputs b = at(off + 40 * S);
  b.bleConnected = true;
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(b).state);
  b.now = off + 5 * MIN;  // far past the 90 s
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(b).state);
  // it leaves after the step at 5 min: 30 s from there, neither the 90 s of the burst nor activeIdleMs
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(at(off + 5 * MIN + 30 * S - 1)).state);
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(at(off + 5 * MIN + 30 * S)).state);
}

// A client that connected and left without any ignition in this Active period (cold boot, wake by button): activeIdleMs.
void test_client_leaving_without_ignition_waits_active_idle() {
  PowerPolicy pp;
  pp.begin(0);
  PowerInputs b = at(1 * MIN);
  b.bleConnected = true;
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(b).state);
  b.now = 5 * MIN;
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(b).state);
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(at(5 * MIN + 10 * MIN - 1)).state);
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(at(5 * MIN + 10 * MIN)).state);
}

// Other activity while the client is connected (here a button press) still ends the short wait for good.
void test_client_leaving_after_other_activity_waits_active_idle() {
  PowerPolicy pp;
  pp.begin(0);
  PowerInputs v = at(1 * MIN);
  v.vehicleOn = true;
  pp.step(v);
  PowerInputs b = at(1 * MIN + 10 * S);
  b.bleConnected = true;
  pp.step(b);
  b.now = 3 * MIN;
  b.wakeButton = true;
  pp.step(b);
  b.wakeButton = false;
  b.now = 4 * MIN;
  pp.step(b);
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(at(4 * MIN + 10 * MIN - 1)).state);
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(at(4 * MIN + 10 * MIN)).state);
}

// Reconnecting inside the 30 s starts the count again from the next disconnect.
void test_client_reconnect_inside_wait_counts_from_last_disconnect() {
  PowerPolicy pp;
  pp.begin(0);
  PowerInputs v = at(1 * MIN);
  v.vehicleOn = true;
  v.bleConnected = true;
  pp.step(v);
  v.vehicleOn = false;
  v.now += 1 * S;
  pp.step(v);
  const uint32_t left = v.now;
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(at(left + 20 * S)).state);
  PowerInputs b = at(left + 25 * S);
  b.bleConnected = true;
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(b).state);
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(at(b.now + 30 * S - 1)).state);
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(at(b.now + 30 * S)).state);
}

void test_ignition_off_without_burst_keeps_30_s() {
  PowerParams prm;
  prm.ignitionOffBurst = false;  // build without BLE
  PowerPolicy pp(prm);
  pp.begin(0);
  PowerInputs v = at(1 * MIN);
  v.vehicleOn = true;
  pp.step(v);
  const uint32_t lastOn = v.now;
  v.vehicleOn = false;
  v.now += 200;
  TEST_ASSERT_FALSE(pp.step(v).advBurst);
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(at(lastOn + 30 * S - 1)).state);
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(at(lastOn + 30 * S)).state);
}

void test_burst_hold_is_forgotten_by_other_activity_and_next_ignition() {
  PowerPolicy pp;
  pp.begin(0);
  PowerInputs v = at(1 * MIN);
  v.vehicleOn = true;
  pp.step(v);
  v.vehicleOn = false;
  v.now += 200;
  pp.step(v);
  PowerInputs b = at(v.now + 20 * S);  // a button press inside the hold: activeIdleMs from there
  b.wakeButton = true;
  pp.step(b);
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(at(b.now + 10 * MIN - 1)).state);
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(at(b.now + 10 * MIN)).state);
  // the next ignition cycle has its own burst and its own 90 s
  PowerInputs on = at(2 * H);
  on.vehicleOn = true;
  pp.step(on);
  on.vehicleOn = false;
  on.now += 200;
  TEST_ASSERT_TRUE(pp.step(on).advBurst);
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(at(2 * H + 90 * S - 1)).state);
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(at(2 * H + 90 * S)).state);
}

void test_vehicle_off_hold_not_applied_if_never_on() {
  PowerPolicy pp;
  pp.begin(0);
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(at(10 * MIN - 1)).state);
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(at(10 * MIN)).state);
}

void test_vehicle_off_hold_is_forgotten_after_sleep() {
  PowerPolicy pp = asleep();
  PowerInputs v = at(1 * H);
  v.vehicleOn = true;
  pp.step(v);
  v.vehicleOn = false;
  v.now += kVehicleOffBurstHoldMs;
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(v).state);
  PowerInputs b = at(2 * H);
  b.wakeButton = true;
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(b).state);
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(at(2 * H + 10 * MIN - 1)).state);
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(at(2 * H + 10 * MIN)).state);  // no hold: ignition was not on in this period
}

void test_vehicle_off_hold_with_activity_during_hold() {
  PowerPolicy pp;
  pp.begin(0);
  PowerInputs v = at(1 * MIN);
  v.vehicleOn = true;
  pp.step(v);
  PowerInputs b = at(1 * MIN + 20 * S);  // ignition off, a button press 20 s later
  b.wakeButton = true;
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(b).state);
  // the normal idle time counts from the press: the 90 s wait no longer applies
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(at(1 * MIN + 20 * S + 10 * MIN - 1)).state);
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(at(1 * MIN + 20 * S + 10 * MIN)).state);
  // an MQTT command inside the 90 s does the same
  PowerPolicy q;
  q.begin(0);
  q.step(v);
  PowerInputs c = at(1 * MIN + 20 * S);
  c.wakeMqtt = true;
  TEST_ASSERT_EQUAL(PowerState::Active, q.step(c).state);
  TEST_ASSERT_EQUAL(PowerState::Active, q.step(at(1 * MIN + 20 * S + 10 * MIN - 1)).state);
  TEST_ASSERT_EQUAL(PowerState::Sleep, q.step(at(1 * MIN + 20 * S + 10 * MIN)).state);
}

void test_vehicle_off_hold_ble_connected_and_heater_busy_still_hold() {
  PowerPolicy pp;
  pp.begin(0);
  PowerInputs v = at(1 * MIN);
  v.vehicleOn = true;
  pp.step(v);
  PowerInputs b = at(2 * H);
  b.bleConnected = true;
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(b).state);  // ignition off long ago, BLE holds Active
  b.now = 2 * H + 40 * MIN;
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(b).state);
  PowerInputs h = at(2 * H + 40 * MIN + 5 * MIN);
  h.heaterBusy = true;
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(h).state);
  // the hold ran out long ago, only the idle time after the last activity counts
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(at(2 * H + 55 * MIN - 1)).state);
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(at(2 * H + 55 * MIN)).state);
}

void test_force_sleep_ignores_vehicle_off_hold() {
  PowerPolicy pp;
  pp.begin(0);
  PowerInputs v = at(1 * MIN);
  v.vehicleOn = true;
  pp.step(v);
  PowerInputs f = at(5 * MIN);  // 4 min after the ignition went off
  f.forceSleep = true;
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(f).state);
  PowerPolicy q;
  q.begin(0);
  q.step(v);
  f.heaterBusy = true;  // refused while the heater is busy
  TEST_ASSERT_EQUAL(PowerState::Active, q.step(f).state);
}

void test_vehicle_off_hold_wraparound() {
  const uint32_t t0 = 0xFFFFFFFFUL - 1 * MIN;
  PowerPolicy pp;
  pp.begin(t0);
  PowerInputs v = at(t0 + 1 * MIN);  // the last value before the wrap
  v.vehicleOn = true;
  pp.step(v);
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(at(t0 + 1 * MIN + 90 * S - 1)).state);  // past the wrap
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(at(t0 + 1 * MIN + 90 * S)).state);
}

void test_vehicle_edge_fires_once_after_settle() {
  VehicleEdge e;
  TEST_ASSERT_FALSE(e.step(1000, false));
  TEST_ASSERT_FALSE(e.step(2000, true));   // rising edge, settling
  TEST_ASSERT_FALSE(e.step(3999, true));
  TEST_ASSERT_TRUE(e.step(4000, true));    // 2 s later: values are in
  TEST_ASSERT_FALSE(e.step(4100, true));   // once
  TEST_ASSERT_FALSE(e.step(1 * H, true));  // level, no new edge
}

void test_vehicle_edge_rate_limited_and_cancelled() {
  VehicleEdge e;
  e.step(0, false);
  e.step(1000, true);
  TEST_ASSERT_TRUE(e.step(3000, true));
  e.step(10 * S, false);                   // 0x575 gap or ignition off
  e.step(20 * S, true);                    // new edge inside 10 min: no action
  TEST_ASSERT_FALSE(e.step(30 * S, true));
  e.step(40 * S, false);
  e.step(3 * S + 10 * MIN, true);          // edge after 10 min since the last action
  TEST_ASSERT_FALSE(e.step(3 * S + 10 * MIN + 1000, true));
  TEST_ASSERT_TRUE(e.step(3 * S + 10 * MIN + 2000, true));
  // an edge that drops inside the settle time is cancelled
  VehicleEdge f;
  f.step(0, false);
  f.step(1000, true);
  f.step(1500, false);
  TEST_ASSERT_FALSE(f.step(4000, false));
}

void test_vehicle_edge_wraparound() {
  VehicleEdge e;
  const uint32_t t0 = 0xFFFFFFFFUL - 1000;
  e.step(t0 - 1000, false);
  e.step(t0, true);
  TEST_ASSERT_TRUE(e.step(t0 + 2000, true));  // across the wrap
}

void test_peek_inside_holdoff_finds_vehicle_on() {
  PowerPolicy pp = asleep();
  pp.step(at(12 * H));
  pp.step(at(12 * H + 30 * S));  // window ended without WiFi
  PowerInputs c = at(12 * H + 5 * MIN);
  c.wakeCanRx = true;
  PowerOutputs o = pp.step(c);  // inside the hold-off: a peek, not a window
  TEST_ASSERT_EQUAL(PowerState::Passive, o.state);
  TEST_ASSERT_TRUE(o.peek);
  TEST_ASSERT_FALSE(o.requestBusWake);
  c.now += 500;
  c.vehicleOn = true;
  o = pp.step(c);
  TEST_ASSERT_EQUAL(PowerState::Active, o.state);
  TEST_ASSERT_FALSE(o.peek);
}

void test_peek_without_vehicle_sleeps_and_backs_off() {
  PowerPolicy pp = asleep();
  pp.step(at(12 * H));
  pp.step(at(12 * H + 30 * S));
  uint32_t t = 12 * H + 1 * MIN;
  PowerInputs c = at(t);
  c.wakeCanRx = true;
  TEST_ASSERT_TRUE(pp.step(c).peek);
  c.now = t + 1500;
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(c).state);
  c.now = t + 1500 + 9 * S;  // backoff 10 s: too early
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(c).state);
  c.now = t + 1500 + 10 * S;
  TEST_ASSERT_TRUE(pp.step(c).peek);
  c.now += 1500;
  pp.step(c);  // back to Sleep, next backoff 20 s
  c.now += 19 * S;
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(c).state);
  c.now += 2 * S;
  TEST_ASSERT_TRUE(pp.step(c).peek);
}

void test_peek_never_requests_wake_or_publish() {
  PowerPolicy pp = asleep();
  pp.step(at(12 * H));
  pp.step(at(12 * H + 30 * S));
  PowerInputs c = at(12 * H + 10 * MIN);
  c.wakeCanRx = true;
  c.wifiConnected = true;
  PowerOutputs o = pp.step(c);
  TEST_ASSERT_TRUE(o.peek);
  TEST_ASSERT_FALSE(o.requestBusWake);
  TEST_ASSERT_FALSE(o.requestPublish);
  c.now += 1000;
  o = pp.step(c);
  TEST_ASSERT_FALSE(o.requestPublish);
}

void test_without_passive_windows_never_leaves_sleep_for_a_window() {
  PowerParams params;
  params.passiveWindows = false;  // build without WiFi
  PowerPolicy pp(params);
  pp.begin(0);
  pp.step(at(10 * MIN));
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(at(10 * MIN + S)).state);
  PowerOutputs o = pp.step(at(12 * H + 10 * MIN));  // the passive interval is over: no window, timer moves on
  TEST_ASSERT_EQUAL(PowerState::Sleep, o.state);
  TEST_ASSERT_FALSE(o.requestPublish);
  TEST_ASSERT_TRUE((int32_t)(o.nextTimerMs - (12 * H + 10 * MIN)) > 0);
  PowerInputs c = at(12 * H + 20 * MIN);
  c.wakeCanRx = true;  // CAN RX wake: a peek, never a window
  TEST_ASSERT_TRUE(pp.canWakeArmed(c.now));
  o = pp.step(c);
  TEST_ASSERT_EQUAL(PowerState::Passive, o.state);
  TEST_ASSERT_TRUE(o.peek);
  TEST_ASSERT_FALSE(o.scanOn);
  TEST_ASSERT_FALSE(o.requestBusWake);
  c.now += 1500;
  o = pp.step(c);
  TEST_ASSERT_EQUAL(PowerState::Sleep, o.state);
  TEST_ASSERT_FALSE(pp.canWakeArmed(c.now + 1000));  // peek back-off: the wake level stays off
  c.now += 20 * H;  // the next peek is allowed again
  TEST_ASSERT_TRUE(pp.canWakeArmed(c.now));
}

void test_user_wake_during_passive() {
  PowerPolicy pp = asleep();
  pp.step(at(12 * H));
  PowerInputs b = at(12 * H + S);
  b.wakeButton = true;
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(b).state);
}

void test_wraparound() {
  const uint32_t t0 = 0xFFFFFFFFUL - 5 * MIN;
  PowerPolicy pp;
  pp.begin(t0);
  TEST_ASSERT_EQUAL(PowerState::Active, pp.step(at(t0 + 9 * MIN)).state);
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(at(t0 + 10 * MIN)).state);
  TEST_ASSERT_EQUAL(PowerState::Sleep, pp.step(at(t0 + 12 * H - 1)).state);
  TEST_ASSERT_EQUAL(PowerState::Passive, pp.step(at(t0 + 12 * H)).state);
}

int main(int, char**) {
  UNITY_BEGIN();
  RUN_TEST(test_active_falls_asleep_after_idle);
  RUN_TEST(test_heater_and_ble_keep_active);
  RUN_TEST(test_force_sleep_leaves_active_at_once);
  RUN_TEST(test_force_sleep_refused_while_heater_busy_or_user_wakes);
  RUN_TEST(test_user_wakes_from_sleep);
  RUN_TEST(test_passive_ok_wakes_bus_once_and_publishes);
  RUN_TEST(test_passive_scan_runs_for_the_listen_time_then_publishes);
  RUN_TEST(test_passive_without_key_does_not_scan_or_wait);
  RUN_TEST(test_scan_is_off_while_waiting_for_wifi_and_in_peek);
  RUN_TEST(test_passive_without_wifi_never_wakes_bus);
  RUN_TEST(test_retry_delay_bounds);
  RUN_TEST(test_can_rx_wake_skips_bus_wake);
  RUN_TEST(test_can_rx_holdoff_after_passive);
  RUN_TEST(test_vehicle_on_wakes_and_holds_active);
  RUN_TEST(test_ignition_off_hold_is_90_s);
  RUN_TEST(test_ignition_off_requests_burst_once);
  RUN_TEST(test_ignition_off_with_client_no_burst_and_30_s_after_it_left);
  RUN_TEST(test_phone_connects_late_in_ignition_off_hold);
  RUN_TEST(test_client_leaving_without_ignition_waits_active_idle);
  RUN_TEST(test_client_leaving_after_other_activity_waits_active_idle);
  RUN_TEST(test_client_reconnect_inside_wait_counts_from_last_disconnect);
  RUN_TEST(test_ignition_off_without_burst_keeps_30_s);
  RUN_TEST(test_burst_hold_is_forgotten_by_other_activity_and_next_ignition);
  RUN_TEST(test_vehicle_off_hold_not_applied_if_never_on);
  RUN_TEST(test_vehicle_off_hold_is_forgotten_after_sleep);
  RUN_TEST(test_vehicle_off_hold_with_activity_during_hold);
  RUN_TEST(test_vehicle_off_hold_ble_connected_and_heater_busy_still_hold);
  RUN_TEST(test_force_sleep_ignores_vehicle_off_hold);
  RUN_TEST(test_vehicle_off_hold_wraparound);
  RUN_TEST(test_vehicle_edge_fires_once_after_settle);
  RUN_TEST(test_vehicle_edge_rate_limited_and_cancelled);
  RUN_TEST(test_vehicle_edge_wraparound);
  RUN_TEST(test_peek_inside_holdoff_finds_vehicle_on);
  RUN_TEST(test_peek_without_vehicle_sleeps_and_backs_off);
  RUN_TEST(test_peek_never_requests_wake_or_publish);
  RUN_TEST(test_without_passive_windows_never_leaves_sleep_for_a_window);
  RUN_TEST(test_user_wake_during_passive);
  RUN_TEST(test_wraparound);
  return UNITY_END();
}
