#include <unity.h>
#include <string.h>
#include "oled_home_logic.h"

using namespace wh;

void setUp() {}
void tearDown() {}

static HomeInput base() {
  HomeInput in;
  in.haveData = true;
  in.p.phase = HeaterPhase::Off;
  in.p.interiorValid = true;
  in.p.interior_dC = 185;
  return in;
}

static void test_no_data() {
  HomeInput in;
  HomeText t = formatHome(in);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Warte auf Daten", "Waiting for data"), t.status);
  TEST_ASSERT_EQUAL_STRING("--", t.value);
  TEST_ASSERT_FALSE(t.alert);
}

static void test_off_shows_interior() {
  HomeText t = formatHome(base());
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Aus", "Off"), t.status);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("18,5", "18.5"), t.value);
  TEST_ASSERT_EQUAL_STRING("C", t.unit);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Innen", "Inside"), t.side1);
  TEST_ASSERT_TRUE(t.icons & kIconRadio);
  TEST_ASSERT_FALSE(t.icons & kIconWarn);
}

static void test_outside_fallback() {
  HomeInput in = base();
  in.p.interiorValid = false;
  in.p.outsideValid = true;
  in.p.outside_dC = -35;
  HomeText t = formatHome(in);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("-3,5", "-3.5"), t.value);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Aussen", "Outside"), t.side1);
  in.p.outsideValid = false;
  TEST_ASSERT_EQUAL_STRING("--", formatHome(in).value);
}

static void test_climate_target_and_left() {
  HomeInput in = base();
  in.p.climateActive = true;
  in.p.climateStatus = ClimateStatus::Idle;
  in.p.climateTargetC = 22;
  in.p.climateRemainingMin = 95;
  HomeText t = formatHome(in);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Klima: am Ziel", "Climate: on target"), t.status);
  TEST_ASSERT_EQUAL_STRING("22C", t.side2);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("noch 1h35", "1h35 left"), t.sub);
  in.p.climateRemainingMin = 40;
  TEST_ASSERT_EQUAL_STRING(UI_TXT("noch 40 min", "40 min left"), formatHome(in).sub);
}

static void test_heating_and_runon() {
  HomeInput in = base();
  in.p.phase = HeaterPhase::Heating;
  in.p.powerW = 1800;
  HomeText t = formatHome(in);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Heizt", "Heating"), t.status);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Heizt mit 1,8 kW", "Heating at 1.8 kW"), t.sub);
  // A climate session adds the remaining time to the same sentence.
  in.p.climateActive = true;
  in.p.climateStatus = ClimateStatus::HeaterRunning;
  in.p.climateRemainingMin = 95;
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Heizt 1,8 kW, noch 1h35", "Heating 1.8 kW, 1h35 left"), formatHome(in).sub);
  in.p.climateActive = false;
  in.p.climateRemainingMin = 0;
  in.auxHeater = true;
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Zuheizer", "Aux heater"), formatHome(in).status);
  in.auxHeater = false;
  in.p.phase = HeaterPhase::RunOn;
  in.p.coolant_dC = 712;
  t = formatHome(in);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Nachlauf", "Run-on"), t.status);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Kuehlt ab, Wasser 71C", "Cooling down, water 71C"), t.sub);
}

static void test_error_alert() {
  HomeInput in = base();
  in.p.errorCode = 2;
  HomeText t = formatHome(in);
  TEST_ASSERT_TRUE(t.alert);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Tank leer", "Tank empty"), t.errTitle);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Tank fuellen", "Refuel"), t.errHint);
  TEST_ASSERT_TRUE(t.icons & kIconWarn);
}

static void test_sentence_priority() {
  HomeInput in = base();
  in.stale = true;
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Funk zum Fahrzeug schwach", "Weak link to the vehicle"), formatHome(in).sub);
  TEST_ASSERT_FALSE(formatHome(in).icons & kIconRadio);
  TEST_ASSERT_TRUE(formatHome(in).icons & kIconWarn);
  in.busFault = true;
  in.faultDetail = 4;
  TEST_ASSERT_EQUAL_STRING(UI_TXT("W-Bus gestoert", "W-Bus fault"), formatHome(in).sub);
  in.loraOk = false;
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Funkmodul defekt", "Radio module fault"), formatHome(in).sub);
}

static void test_radio_bars() {
  TEST_ASSERT_EQUAL(0, radioBars(false, -40));
  TEST_ASSERT_EQUAL(4, radioBars(true, -40));
  TEST_ASSERT_EQUAL(4, radioBars(true, -100));
  TEST_ASSERT_EQUAL(3, radioBars(true, -101));
  TEST_ASSERT_EQUAL(3, radioBars(true, -115));
  TEST_ASSERT_EQUAL(2, radioBars(true, -116));
  TEST_ASSERT_EQUAL(2, radioBars(true, -125));
  TEST_ASSERT_EQUAL(1, radioBars(true, -126));
  TEST_ASSERT_EQUAL(1, radioBars(true, -140));
  HomeInput in = base();
  in.rssiValid = true;
  in.rssi_dBm = -118;
  TEST_ASSERT_EQUAL(2, formatHome(in).radioBars);
  in.rssiValid = false;
  TEST_ASSERT_EQUAL_MESSAGE(0, formatHome(in).radioBars, "no RSSI: empty bars, not full ones");
}

static void test_wifi_arcs() {
  TEST_ASSERT_EQUAL(3, wifiArcs(0));  // unknown: as before
  TEST_ASSERT_EQUAL(3, wifiArcs(-50));
  TEST_ASSERT_EQUAL(3, wifiArcs(-67));
  TEST_ASSERT_EQUAL(2, wifiArcs(-68));
  TEST_ASSERT_EQUAL(2, wifiArcs(-75));
  TEST_ASSERT_EQUAL(1, wifiArcs(-76));
  TEST_ASSERT_EQUAL(1, wifiArcs(-90));
  HomeInput in = base();
  in.net = HomeNet::Up;
  in.wifiRssi_dBm = -88;
  TEST_ASSERT_EQUAL_MESSAGE(1, formatHome(in).wifiArcs, "weak WiFi: one arc, not full");
}

static void test_icons() {
  HomeInput in = base();
  in.net = HomeNet::Up;
  in.bleConnected = true;
  HomeText t = formatHome(in);
  TEST_ASSERT_EQUAL(kIconRadio | kIconWifi | kIconBle, t.icons);
  in.net = HomeNet::Connecting;
  TEST_ASSERT_FALSE(formatHome(in).icons & kIconWifi);
}

static void test_pages_cycle() {
  HomeInput in = base();
  in.p.phase = HeaterPhase::Heating;
  in.p.powerW = 1800;
  in.p.coolant_dC = 712;
  in.p.starterValid = true;
  in.p.starter_mV = 12800;
  in.boardValid = true;
  in.board_mV = 13300;
  // Home, Heater, Fuel, Temps, Starter, Board, Link
  TEST_ASSERT_EQUAL(7, homePageCount(in));
  HomePage want[] = {HomePage::Heater, HomePage::Fuel, HomePage::Temps, HomePage::Starter, HomePage::Board,
                     HomePage::Link, HomePage::Home};
  HomePage p = HomePage::Home;
  for (HomePage w : want) {
    p = nextHomePage(p, in);
    TEST_ASSERT_EQUAL((int)w, (int)p);
  }
  TEST_ASSERT_EQUAL(4, homePageIndex(HomePage::Starter, in));
}

static void test_heater_page_only_while_heating() {
  HomeInput in = base();
  TEST_ASSERT_FALSE(homePageAvailable(HomePage::Heater, in));
  in.p.phase = HeaterPhase::RunOn;
  TEST_ASSERT_FALSE(homePageAvailable(HomePage::Heater, in));
  in.p.phase = HeaterPhase::Heating;
  in.p.powerW = 2070;
  in.p.fuelRate_mlph = 482;
  TEST_ASSERT_TRUE(homePageAvailable(HomePage::Heater, in));
  PageText t = formatHomePage(HomePage::Heater, in);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("HEIZUNG", "HEATER"), t.title);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("2,1", "2.1"), t.value);
  TEST_ASSERT_EQUAL_STRING("kW", t.unit);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("0,48 l/h", "0.48 l/h"), t.sub);
  in.p.powerW = 850;
  t = formatHomePage(HomePage::Heater, in);
  TEST_ASSERT_EQUAL_STRING("850", t.value);
  TEST_ASSERT_EQUAL_STRING("W", t.unit);
}

static void test_fuel_page_is_one_page() {
  HomeInput in = base();
  in.p.fuelUsedMl = 26;
  in.p.fuelRate_mlph = 482;
  PageText t = formatHomePage(HomePage::Fuel, in);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("VERBRAUCH", "FUEL"), t.title);
  TEST_ASSERT_EQUAL_STRING("26", t.value);
  TEST_ASSERT_EQUAL_STRING("ml", t.unit);
  TEST_ASSERT_EQUAL_STRING("", t.sub);  // the rate sits on the heater page
}

static void test_temps_page() {
  HomeInput in = base();  // interior 18.5
  TEST_ASSERT_TRUE(homePageAvailable(HomePage::Temps, in));
  in.p.coolant_dC = 712;  // "71" in whole degrees: one decimal is too wide
  in.p.outsideValid = true;
  in.p.outside_dC = 85;
  PageText t = formatHomePage(HomePage::Temps, in);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("KUEHLMITTEL", "COOLANT"), t.title);
  TEST_ASSERT_EQUAL_STRING("71", t.value);
  TEST_ASSERT_EQUAL_STRING("C", t.unit);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Innen 18,5  Aussen 8,5", "In 18.5  Out 8.5"), t.sub);
  in.p.coolant_dC = kUnknownDC;
  TEST_ASSERT_EQUAL_STRING("--", formatHomePage(HomePage::Temps, in).value);
  in.p.interiorValid = false;
  in.p.outsideValid = false;
  TEST_ASSERT_FALSE(homePageAvailable(HomePage::Temps, in));
}

static void test_starter_battery_page() {
  HomeInput in = base();
  TEST_ASSERT_FALSE(homePageAvailable(HomePage::Starter, in));
  in.p.starterValid = true;
  in.p.starter_mV = 12800;
  TEST_ASSERT_TRUE(homePageAvailable(HomePage::Starter, in));
  PageText t = formatHomePage(HomePage::Starter, in);
  TEST_ASSERT_EQUAL_STRING("STARTER", t.title);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("12,80", "12.80"), t.value);
  TEST_ASSERT_EQUAL_STRING("V", t.unit);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Starterbatterie", "Starter battery"), t.sub);
}

static void test_board_battery_page() {
  HomeInput in = base();
  TEST_ASSERT_FALSE(homePageAvailable(HomePage::Board, in));
  in.boardValid = true;
  in.board_mV = 13880;
  in.pvValid = true;
  in.pv_W = 19;
  TEST_ASSERT_TRUE(homePageAvailable(HomePage::Board, in));
  PageText t = formatHomePage(HomePage::Board, in);
  TEST_ASSERT_EQUAL_STRING("BOARD", t.title);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("13,88", "13.88"), t.value);
  TEST_ASSERT_EQUAL_STRING("V", t.unit);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Boardbatterie PV 19 W", "Board battery PV 19 W"), t.sub);
  in.pvValid = false;  // W-BUS build or a record without PV
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Boardbatterie", "Board battery"), formatHomePage(HomePage::Board, in).sub);
  HomeInput none;  // no heater data yet: the page still shows once the board voltage is known
  none.boardValid = true;
  none.board_mV = 13200;
  TEST_ASSERT_TRUE(homePageAvailable(HomePage::Board, none));
}

static void test_pages_skip_without_data() {
  HomeInput in = base();
  TEST_ASSERT_EQUAL(4, homePageCount(in));  // Home, Fuel, Temps (interior known), Link
  TEST_ASSERT_EQUAL((int)HomePage::Fuel, (int)nextHomePage(HomePage::Home, in));
  in.p.interiorValid = false;
  TEST_ASSERT_EQUAL(3, homePageCount(in));  // Home, Fuel, Link
  HomeInput none;
  TEST_ASSERT_EQUAL(2, homePageCount(none));  // Home, Link
}

static void test_nav_timeout_and_fallback() {
  HomeInput in = base();
  HomeNav nav;
  nav.press(1000, in);
  TEST_ASSERT_EQUAL((int)HomePage::Fuel, (int)nav.tick(1100, in));
  TEST_ASSERT_EQUAL_UINT32(300000, HomeNav::kReturnMs);  // 5 minutes
  TEST_ASSERT_EQUAL((int)HomePage::Fuel, (int)nav.tick(1000 + HomeNav::kReturnMs - 1, in));
  TEST_ASSERT_EQUAL((int)HomePage::Home, (int)nav.tick(1000 + HomeNav::kReturnMs, in));
  // Every press starts the time again.
  in.p.starterValid = true;
  in.p.starter_mV = 12800;
  nav = HomeNav();
  nav.press(0, in);       // Fuel
  nav.press(200000, in);  // Temps
  TEST_ASSERT_EQUAL((int)HomePage::Temps, (int)nav.tick(200000 + HomeNav::kReturnMs - 1, in));
  TEST_ASSERT_EQUAL((int)HomePage::Home, (int)nav.tick(200000 + HomeNav::kReturnMs, in));
  // A page that lost its data falls back to Home at once.
  nav = HomeNav();
  nav.press(0, in);   // Fuel
  nav.press(10, in);  // Temps
  nav.press(20, in);  // Starter
  TEST_ASSERT_EQUAL((int)HomePage::Starter, (int)nav.tick(30, in));
  in.p.starterValid = false;
  TEST_ASSERT_EQUAL((int)HomePage::Home, (int)nav.tick(40, in));
}

static void test_nav_millis_wrap() {
  HomeInput in = base();
  HomeNav nav;
  nav.press(0xFFFFFF00u, in);
  TEST_ASSERT_EQUAL((int)HomePage::Fuel, (int)nav.tick(0x100u, in));  // 512 ms later
  TEST_ASSERT_EQUAL((int)HomePage::Home, (int)nav.tick(0x100u + HomeNav::kReturnMs, in));
}

static void test_page_text() {
  HomeInput in = base();
  PageText t;
  in.rssiValid = true;
  in.rssi_dBm = -97;
  in.net = HomeNet::Up;
  in.bleShown = true;
  strcpy(in.bleName, "Webasto-RX-89CA");
  t = formatHomePage(HomePage::Link, in);
  TEST_ASSERT_EQUAL_STRING("-97", t.value);
  TEST_ASSERT_EQUAL_STRING("dBm", t.unit);
  TEST_ASSERT_NOT_NULL(strstr(t.sub, "Webasto-RX-89CA"));
  in.snrValid = true;
  in.snr_dB = -7;
  t = formatHomePage(HomePage::Link, in);
  TEST_ASSERT_NOT_NULL(strstr(t.sub, "SNR -7 dB"));
  TEST_ASSERT_NOT_NULL(strstr(t.sub, "Webasto-RX-89CA"));
  // WiFi page: only with a WiFi state, RSSI with a quality word.
  in.wifiRssi_dBm = -80;
  t = formatHomePage(HomePage::Wifi, in);
  TEST_ASSERT_EQUAL_STRING("-80", t.value);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Qualitaet schwach", "Quality weak"), t.sub);
  in.wifiRssi_dBm = -60;
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Qualitaet gut", "Quality good"), formatHomePage(HomePage::Wifi, in).sub);
  TEST_ASSERT_TRUE(homePageAvailable(HomePage::Wifi, in));
  in.net = HomeNet::None;
  TEST_ASSERT_FALSE(homePageAvailable(HomePage::Wifi, in));
  in.bleShown = false;
  in.snrValid = false;
  in.remoteCellValid = true;  // sender: the cell of the remote control, not a car battery
  in.remoteCell_mV = 3920;
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Akku 3,9 V", "Cell 3.9 V"), formatHomePage(HomePage::Link, in).sub);
  in.loraOk = false;
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Defekt", "Fault"), formatHomePage(HomePage::Link, in).value);
}

static void test_menu_window() {
  TEST_ASSERT_EQUAL(0, menuWindowStart(2, 1));
  TEST_ASSERT_EQUAL(0, menuWindowStart(6, 0));
  TEST_ASSERT_EQUAL(0, menuWindowStart(6, 1));
  TEST_ASSERT_EQUAL(1, menuWindowStart(6, 2));
  TEST_ASSERT_EQUAL(3, menuWindowStart(6, 5));
  TEST_ASSERT_EQUAL(3, menuWindowStart(6, 4));
}

static void test_overlay() {
  OledOverlay o;
  TEST_ASSERT_FALSE(o.active(0));
  o.show(OverlayKind::Ok, "Gesendet", "Heizen", 1000);
  TEST_ASSERT_TRUE(o.active(2999));
  TEST_ASSERT_FALSE(o.active(3000));
  TEST_ASSERT_EQUAL((int)OverlayKind::None, (int)o.kind);
  o.show(OverlayKind::Busy, "Sende", "", 1000);
  TEST_ASSERT_TRUE(o.active(900000));
  o.clear();
  TEST_ASSERT_FALSE(o.active(0));
  o.show(OverlayKind::Fail, "01234567890123456789", "x", 0);
  TEST_ASSERT_EQUAL(15, strlen(o.title));
}

int main() {
  UNITY_BEGIN();
  RUN_TEST(test_no_data);
  RUN_TEST(test_off_shows_interior);
  RUN_TEST(test_outside_fallback);
  RUN_TEST(test_climate_target_and_left);
  RUN_TEST(test_heating_and_runon);
  RUN_TEST(test_error_alert);
  RUN_TEST(test_sentence_priority);
  RUN_TEST(test_radio_bars);
  RUN_TEST(test_wifi_arcs);
  RUN_TEST(test_icons);
  RUN_TEST(test_pages_cycle);
  RUN_TEST(test_heater_page_only_while_heating);
  RUN_TEST(test_fuel_page_is_one_page);
  RUN_TEST(test_temps_page);
  RUN_TEST(test_starter_battery_page);
  RUN_TEST(test_board_battery_page);
  RUN_TEST(test_pages_skip_without_data);
  RUN_TEST(test_nav_timeout_and_fallback);
  RUN_TEST(test_nav_millis_wrap);
  RUN_TEST(test_page_text);
  RUN_TEST(test_menu_window);
  RUN_TEST(test_overlay);
  return UNITY_END();
}
