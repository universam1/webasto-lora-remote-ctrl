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
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Noch 1h35", "1h35 left"), t.sub);
  in.p.climateRemainingMin = 40;
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Noch 40 min", "40 min left"), formatHome(in).sub);
}

static void test_heating_and_runon() {
  HomeInput in = base();
  in.p.phase = HeaterPhase::Heating;
  in.p.powerW = 1800;
  HomeText t = formatHome(in);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Heizt", "Heating"), t.status);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Heizt mit 1,8 kW", "Heating at 1.8 kW"), t.sub);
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
  in.p.outsideValid = true;
  in.p.outside_dC = 45;
  in.p.voltageValid = true;
  in.p.voltage_mV = 12800;
  TEST_ASSERT_EQUAL(5, homePageCount(in));
  HomePage want[] = {HomePage::Outside, HomePage::Voltage, HomePage::Fuel, HomePage::Link, HomePage::Home};
  HomePage p = HomePage::Home;
  for (HomePage w : want) {
    p = nextHomePage(p, in);
    TEST_ASSERT_EQUAL((int)w, (int)p);
  }
  TEST_ASSERT_EQUAL(3, homePageIndex(HomePage::Fuel, in));
}

static void test_battery_page() {
  HomeInput in = base();
  TEST_ASSERT_FALSE(homePageAvailable(HomePage::Battery, in));
  in.battValid = true;
  in.batt_mV = 3925;
  TEST_ASSERT_EQUAL(4, homePageCount(in));  // Home, Battery, Fuel, Link
  TEST_ASSERT_EQUAL((int)HomePage::Battery, (int)nextHomePage(HomePage::Home, in));
  PageText t = formatHomePage(HomePage::Battery, in);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("AKKU", "BATTERY"), t.title);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("3,93", "3.93"), t.value);
  TEST_ASSERT_EQUAL_STRING("V", t.unit);
  HomeInput none;
  none.battValid = true;
  none.batt_mV = 4100;
  TEST_ASSERT_EQUAL(3, homePageCount(none));  // Home, Battery, Link
}

static void test_solar_page() {
  HomeInput in = base();
  TEST_ASSERT_FALSE(homePageAvailable(HomePage::Solar, in));
  in.solarValid = true;
  in.solarBatt_mV = 13880;
  in.solarPv_W = 19;
  in.solarPvValid = true;
  TEST_ASSERT_TRUE(homePageAvailable(HomePage::Solar, in));
  TEST_ASSERT_EQUAL(4, homePageCount(in));  // Home, Solar, Fuel, Link
  TEST_ASSERT_EQUAL((int)HomePage::Solar, (int)nextHomePage(HomePage::Home, in));
  PageText t = formatHomePage(HomePage::Solar, in);
  TEST_ASSERT_EQUAL_STRING("SOLAR", t.title);
  TEST_ASSERT_EQUAL_STRING("19", t.value);
  TEST_ASSERT_EQUAL_STRING("W", t.unit);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Bordbatt. 13,88 V", "House 13.88 V"), t.sub);
  in.solarPvValid = false;
  TEST_ASSERT_EQUAL_STRING("--", formatHomePage(HomePage::Solar, in).value);
  HomeInput none;  // no heater data yet: the page still shows once the charger was heard
  none.solarValid = true;
  TEST_ASSERT_TRUE(homePageAvailable(HomePage::Solar, none));
}

static void test_pages_skip_without_data() {
  HomeInput in = base();
  TEST_ASSERT_EQUAL(3, homePageCount(in));  // Home, Fuel, Link
  TEST_ASSERT_EQUAL((int)HomePage::Fuel, (int)nextHomePage(HomePage::Home, in));
  HomeInput none;
  TEST_ASSERT_EQUAL(2, homePageCount(none));  // Home, Link
}

static void test_nav_timeout_and_fallback() {
  HomeInput in = base();
  HomeNav nav;
  nav.press(1000, in);
  TEST_ASSERT_EQUAL((int)HomePage::Fuel, (int)nav.tick(1100, in));
  TEST_ASSERT_EQUAL((int)HomePage::Fuel, (int)nav.tick(10999, in));
  TEST_ASSERT_EQUAL((int)HomePage::Home, (int)nav.tick(11000, in));
  in.p.outsideValid = true;
  in.p.outside_dC = 10;
  nav = HomeNav();
  nav.press(0, in);
  TEST_ASSERT_EQUAL((int)HomePage::Outside, (int)nav.tick(10, in));
  in.p.outsideValid = false;
  TEST_ASSERT_EQUAL((int)HomePage::Home, (int)nav.tick(20, in));
}

static void test_nav_millis_wrap() {
  HomeInput in = base();
  HomeNav nav;
  nav.press(0xFFFFFF00u, in);
  TEST_ASSERT_EQUAL((int)HomePage::Fuel, (int)nav.tick(0x100u, in));  // 512 ms later
  TEST_ASSERT_EQUAL((int)HomePage::Home, (int)nav.tick(0x3000u, in));
}

static void test_page_text() {
  HomeInput in = base();
  in.p.outsideValid = true;
  in.p.outside_dC = -20;
  PageText t = formatHomePage(HomePage::Outside, in);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("-2,0", "-2.0"), t.value);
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
  in.battValid = true;
  in.batt_mV = 3920;
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Akku 3,9 V", "Battery 3.9 V"), formatHomePage(HomePage::Link, in).sub);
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
  RUN_TEST(test_battery_page);
  RUN_TEST(test_solar_page);
  RUN_TEST(test_pages_skip_without_data);
  RUN_TEST(test_nav_timeout_and_fallback);
  RUN_TEST(test_nav_millis_wrap);
  RUN_TEST(test_page_text);
  RUN_TEST(test_menu_window);
  RUN_TEST(test_overlay);
  return UNITY_END();
}
