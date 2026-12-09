#include <unity.h>
#include <vector>

#include "../../src/receiver/command_router.cpp"  // host build of the router (no Arduino includes)

using namespace rx;

struct FakeHeater : heater::IHeater {
  bool accept = true;
  std::vector<heater::HeaterRequest> got;
  bool begin() override { return true; }
  bool submit(const heater::HeaterRequest& r) override {
    if (!accept) return false;
    got.push_back(r);
    return true;
  }
  bool busy() const override { return !accept; }
  bool awake = false;
  wh::HeaterSnapshot snapshot() const override {
    wh::HeaterSnapshot s;
    s.busAwake = awake;
    return s;
  }
  bool popEvent(heater::HeaterEvent&) override { return false; }
  const char* transport() const override { return "fake"; }
  bool supportsVentilation() const override { return false; }
  bool supportsRunMinutes() const override { return false; }
};

struct Sink : EventSink {
  std::vector<rt::CmdEvent> ev;
  void emit(const rt::CmdEvent& e) override { ev.push_back(e); }
  int forced = 0;
  void forceStatus() override { forced++; }
};

static wh::ClimateController* climate;
static FakeHeater* heat;
static Sink* sink;
static CommandRouter* router;

void setUp() {
  climate = new wh::ClimateController();
  heat = new FakeHeater();
  sink = new Sink();
  router = new CommandRouter(*climate, *heat, *sink);
}
void tearDown() {
  delete router; delete sink; delete heat; delete climate;
}

static rt::Command cmd(rt::CmdType t, rt::Source s = rt::Source::Lora, uint16_t seq = 0) {
  rt::Command c{};
  c.type = t;
  c.src = s;
  c.loraSeq = seq;
  return c;
}

static int countEv(uint16_t seq, wh::CmdResult r, uint8_t stage) {
  int n = 0;
  for (auto& e : sink->ev)
    if (e.loraSeq == seq && e.result == (uint8_t)r && e.stage == stage) n++;
  return n;
}

static void startClimate() {
  wh::ClimateSettings st;
  st.targetC = 20;
  st.durationMin = 60;
  climate->configure(st);
  climate->enable(0);
}

// Finding 1: a Stop parked behind a running start survives kRetryMs and ends the session only
// when the heater accepts it.
void test_parked_stop_survives_timeout_and_ends_climate_on_accept() {
  startClimate();
  heat->accept = false;
  router->route(cmd(rt::CmdType::Stop, rt::Source::Lora, 5), 1000);
  TEST_ASSERT_TRUE(climate->enabled());  // not ended while only requested
  TEST_ASSERT_FALSE(router->takePersist());
  router->service(1000 + CommandRouter::kRetryMs + 5000);
  TEST_ASSERT_EQUAL(0, countEv(5, wh::CmdResult::Busy, 4));  // no final failure
  TEST_ASSERT_EQUAL(1, countEv(5, wh::CmdResult::Pending, 1));  // "still pending" reported once
  router->service(1000 + CommandRouter::kRetryMs + 6000);
  TEST_ASSERT_EQUAL(1, countEv(5, wh::CmdResult::Pending, 1));
  TEST_ASSERT_TRUE(climate->enabled());
  heat->accept = true;
  router->service(60000);
  TEST_ASSERT_EQUAL(1, (int)heat->got.size());
  TEST_ASSERT_TRUE(heat->got[0].kind == wh::CmdKind::Stop);
  TEST_ASSERT_FALSE(climate->enabled());
  TEST_ASSERT_TRUE(router->takePersist());
}

void test_stop_accepted_at_once_ends_climate() {
  startClimate();
  router->route(cmd(rt::CmdType::Stop), 0);
  TEST_ASSERT_FALSE(climate->enabled());
  TEST_ASSERT_TRUE(router->takePersist());
}

// Heat expires as before.
void test_parked_heat_expires_with_busy() {
  heat->accept = false;
  router->route(cmd(rt::CmdType::Heat, rt::Source::Lora, 3), 0);
  router->service(CommandRouter::kRetryMs - 1);
  TEST_ASSERT_EQUAL(0, countEv(3, wh::CmdResult::Busy, 4));
  router->service(CommandRouter::kRetryMs);
  TEST_ASSERT_EQUAL(1, countEv(3, wh::CmdResult::Busy, 4));
  heat->accept = true;
  router->service(CommandRouter::kRetryMs + 100);
  TEST_ASSERT_EQUAL(0, (int)heat->got.size());  // expired, not submitted later
}

// Finding 2: a parked Stop is sticky.
void test_heat_after_parked_stop_is_rejected() {
  heat->accept = false;
  router->route(cmd(rt::CmdType::Stop, rt::Source::Lora, 5), 0);
  router->route(cmd(rt::CmdType::Heat, rt::Source::Ble, 6), 10);
  TEST_ASSERT_EQUAL(1, countEv(6, wh::CmdResult::Busy, 4));
  heat->accept = true;
  router->service(20);
  TEST_ASSERT_EQUAL(1, (int)heat->got.size());
  TEST_ASSERT_TRUE(heat->got[0].kind == wh::CmdKind::Stop);
}

// Even if the heater is free again, a Heat must not overtake a parked Stop.
void test_heat_does_not_overtake_parked_stop() {
  heat->accept = false;
  router->route(cmd(rt::CmdType::Stop, rt::Source::Lora, 5), 0);
  heat->accept = true;
  router->route(cmd(rt::CmdType::Heat, rt::Source::Lora, 6), 5);
  TEST_ASSERT_EQUAL(0, (int)heat->got.size());
  TEST_ASSERT_EQUAL(1, countEv(6, wh::CmdResult::Busy, 4));
}

void test_stop_replaces_parked_heat() {
  heat->accept = false;
  router->route(cmd(rt::CmdType::Heat, rt::Source::Lora, 3), 0);
  router->route(cmd(rt::CmdType::Stop, rt::Source::Lora, 4), 10);
  TEST_ASSERT_EQUAL(1, countEv(3, wh::CmdResult::Busy, 4));
  heat->accept = true;
  router->service(20);
  TEST_ASSERT_EQUAL(1, (int)heat->got.size());
  TEST_ASSERT_TRUE(heat->got[0].kind == wh::CmdKind::Stop);
}

void test_newer_stop_replaces_parked_stop() {
  heat->accept = false;
  router->route(cmd(rt::CmdType::Stop, rt::Source::Lora, 5), 0);
  router->route(cmd(rt::CmdType::Stop, rt::Source::Ble, 0), 10);
  TEST_ASSERT_EQUAL(1, countEv(5, wh::CmdResult::Busy, 4));
  heat->accept = true;
  router->service(20);
  TEST_ASSERT_EQUAL(1, (int)heat->got.size());
  TEST_ASSERT_TRUE(heat->got[0].src == heater::Source::Ble);
}

void test_climate_start_blocked_by_parked_stop() {
  heat->accept = false;
  router->route(cmd(rt::CmdType::Stop), 0);
  heat->accept = true;
  router->startClimate(10);
  TEST_ASSERT_EQUAL(0, (int)heat->got.size());
}

// TxPower is a radio setting: the router must not forward it to the heater or touch the climate session.
void test_tx_power_never_reaches_heater() {
  startClimate();
  router->route(cmd(rt::CmdType::TxPower, rt::Source::Ble, 3), 1000);
  TEST_ASSERT_EQUAL(0, (int)heat->got.size());
  TEST_ASSERT_TRUE(climate->enabled());
  TEST_ASSERT_FALSE(router->takePersist());
  TEST_ASSERT_EQUAL(1, countEv(3, wh::CmdResult::Unsupported, 4));
}

static int wakes() {
  int n = 0;
  for (auto& r : heat->got)
    if (r.kind == wh::CmdKind::Wake) n++;
  return n;
}

// A person's query wakes the bus; the answer does not wait for it.
void test_query_from_a_person_wakes_the_bus() {
  const rt::Source people[] = {rt::Source::Menu, rt::Source::Ble, rt::Source::Mqtt};
  for (rt::Source s : people) {
    heat->got.clear();
    sink->ev.clear();
    router->route(cmd(rt::CmdType::Query, s, 0), 1000);
    TEST_ASSERT_EQUAL(1, wakes());
    TEST_ASSERT_EQUAL((int)s, (int)heat->got.back().src);
    TEST_ASSERT_EQUAL(1, (int)sink->ev.size());  // Ok at once, before the wake finishes
    TEST_ASSERT_EQUAL((int)wh::CmdResult::Ok, (int)sink->ev[0].result);
  }
}

// The sender's keep-alive is a plain QueryStatus and must not wake the bus; QueryWake does.
void test_lora_query_wakes_the_bus_only_with_the_wake_flag() {
  router->route(cmd(rt::CmdType::Query, rt::Source::Lora, 7), 1000);
  TEST_ASSERT_EQUAL(0, wakes());
  rt::Command w = cmd(rt::CmdType::Query, rt::Source::Lora, 8);
  w.targetC = 1;
  router->route(w, 2000);
  TEST_ASSERT_EQUAL(1, wakes());
}

void test_query_does_not_wake_a_bus_that_is_awake_or_busy() {
  heat->awake = true;
  router->route(cmd(rt::CmdType::Query, rt::Source::Menu, 0), 1000);
  TEST_ASSERT_EQUAL(0, wakes());
  heat->awake = false;
  heat->accept = false;  // heater busy: nothing is parked, the query still answers Ok
  router->route(cmd(rt::CmdType::Query, rt::Source::Menu, 0), 2000);
  TEST_ASSERT_EQUAL(0, wakes());
  TEST_ASSERT_EQUAL(2, (int)sink->ev.size());
  router->service(3000);
  heat->accept = true;
  router->service(4000);
  TEST_ASSERT_EQUAL(0, wakes());  // a wake is never retried
}

// The wake of a query sends the fresh values as a second status; the internal climate wake does not.
void test_wake_result_of_a_query_forces_a_status() {
  heater::HeaterEvent ev;
  ev.req.kind = wh::CmdKind::Wake;
  ev.req.src = heater::Source::Ble;
  ev.result = wh::CmdResult::Ok;
  router->onHeaterEvent(ev, 1000);
  TEST_ASSERT_EQUAL(1, sink->forced);
  ev.req.src = heater::Source::Climate;
  router->onHeaterEvent(ev, 2000);
  TEST_ASSERT_EQUAL(1, sink->forced);
}

int main(int, char**) {
  UNITY_BEGIN();
  RUN_TEST(test_parked_stop_survives_timeout_and_ends_climate_on_accept);
  RUN_TEST(test_stop_accepted_at_once_ends_climate);
  RUN_TEST(test_parked_heat_expires_with_busy);
  RUN_TEST(test_heat_after_parked_stop_is_rejected);
  RUN_TEST(test_heat_does_not_overtake_parked_stop);
  RUN_TEST(test_stop_replaces_parked_heat);
  RUN_TEST(test_newer_stop_replaces_parked_stop);
  RUN_TEST(test_climate_start_blocked_by_parked_stop);
  RUN_TEST(test_tx_power_never_reaches_heater);
  RUN_TEST(test_query_from_a_person_wakes_the_bus);
  RUN_TEST(test_lora_query_wakes_the_bus_only_with_the_wake_flag);
  RUN_TEST(test_query_does_not_wake_a_bus_that_is_awake_or_busy);
  RUN_TEST(test_wake_result_of_a_query_forces_a_status);
  return UNITY_END();
}
