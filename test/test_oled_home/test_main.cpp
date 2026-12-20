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
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Keine Daten", "No data"), t.status);
  TEST_ASSERT_EQUAL_STRING("--", t.value);
}

static void test_off_shows_interior() {
  HomeText t = formatHome(base());
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Aus", "Off"), t.status);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("18,5", "18.5"), t.value);
  TEST_ASSERT_EQUAL_STRING("C", t.unit);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Innen", "Inside"), t.side1);
  TEST_ASSERT_FALSE(t.tiles);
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

static void test_tiles_when_both_temps_known() {
  HomeInput in = base();
  in.p.outsideValid = true;
  in.p.outside_dC = -123;
  HomeText t = formatHome(in);
  TEST_ASSERT_TRUE(t.tiles);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Innen", "In"), t.tileLabel[0]);
  TEST_ASSERT_EQUAL_STRING("18", t.tileValue[0]);  // whole degrees large, decimal small
  TEST_ASSERT_EQUAL_STRING(UI_TXT(",5", ".5"), t.tileDec[0]);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Aussen", "Out"), t.tileLabel[1]);
  TEST_ASSERT_EQUAL_STRING("-12", t.tileValue[1]);
  TEST_ASSERT_EQUAL_STRING(UI_TXT(",3", ".3"), t.tileDec[1]);
  in.p.outside_dC = -5;  // below zero but less than one degree keeps the sign
  t = formatHome(in);
  TEST_ASSERT_EQUAL_STRING("-0", t.tileValue[1]);
  TEST_ASSERT_EQUAL_STRING(UI_TXT(",5", ".5"), t.tileDec[1]);
  in.p.outside_dC = -123;
  TEST_ASSERT_EQUAL_STRING("C", t.unit);
  in.p.interiorValid = false;  // one value: the single big value
  t = formatHome(in);
  TEST_ASSERT_FALSE(t.tiles);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("-12,3", "-12.3"), t.value);
}

static void test_climate_status_word() {
  HomeInput in = base();
  in.p.climateActive = true;
  in.p.climateStatus = ClimateStatus::Idle;
  in.p.climateTargetC = 22;
  in.p.climateRemainingMin = 95;
  HomeText t = formatHome(in);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Klima am Ziel", "Climate ok"), t.status);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Innen", "Inside"), t.side1);  // no sentence line: target and time are not on Home
}

static void test_heating_and_runon() {
  HomeInput in = base();
  in.p.phase = HeaterPhase::Heating;
  in.p.powerW = 1800;
  HomeText t = formatHome(in);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Heizt", "Heating"), t.status);
  TEST_ASSERT_NULL(strstr(t.value, "kW"));  // the power is on the Heater page
  in.p.climateActive = true;
  in.p.climateStatus = ClimateStatus::HeaterRunning;
  in.p.climateRemainingMin = 95;
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Klima heizt", "Climate heat"), formatHome(in).status);
  in.p.climateActive = false;
  in.p.climateRemainingMin = 0;
  in.auxHeater = true;
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Zuheizer", "Aux heater"), formatHome(in).status);
  in.auxHeater = false;
  in.p.phase = HeaterPhase::RunOn;
  in.p.coolant_dC = 712;
  t = formatHome(in);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Nachlauf", "Run-on"), t.status);
}

// An error does not replace the Home screen: the values stay, the status line names the error and the Fehler page
// (one press away) has the details.
static void test_error_status_and_page() {
  HomeInput in = base();
  TEST_ASSERT_FALSE(homePageAvailable(HomePage::Error, in));
  in.p.errorCode = 2;
  HomeText t = formatHome(in);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Tank leer", "Tank empty"), t.status);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("18,5", "18.5"), t.value);  // the interior temperature stays
  TEST_ASSERT_TRUE(t.icons & kIconWarn);
  TEST_ASSERT_TRUE(homePageAvailable(HomePage::Error, in));
  TEST_ASSERT_EQUAL((int)HomePage::Error, (int)nextHomePage(HomePage::Home, in));  // first page after Home
  PageText p = formatHomePage(HomePage::Error, in);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("FEHLER 2", "ERROR 2"), p.title);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Tank leer", "Tank empty"), p.value);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Tank fuellen", "Refuel"), p.sub);
  in.p.errorCode = 3;  // a hint longer than one line wraps into two
  p = formatHomePage(HomePage::Error, in);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Heizg. defekt", "Heater fault"), p.value);
  TEST_ASSERT_NOT_NULL(strchr(p.sub, '\n'));
  in.p.errorCode = 0;
  in.p.phase = HeaterPhase::Error;  // error phase without a code
  TEST_ASSERT_TRUE(homePageAvailable(HomePage::Error, in));
  TEST_ASSERT_EQUAL_STRING(UI_TXT("FEHLER", "ERROR"), formatHomePage(HomePage::Error, in).title);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Stoerung", "Fault"), formatHome(in).status);
}

// A fault replaces the state in the status line, the most important first.
static void test_fault_replaces_status() {
  HomeInput in = base();
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Aus", "Off"), formatHome(in).status);
  in.stale = true;
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Funk schwach", "Weak radio"), formatHome(in).status);
  TEST_ASSERT_FALSE(formatHome(in).icons & kIconRadio);
  TEST_ASSERT_TRUE(formatHome(in).icons & kIconWarn);
  in.busFault = true;
  TEST_ASSERT_EQUAL_STRING(UI_TXT("CAN-Fehler", "CAN fault"), formatHome(in).status);
  in.faultDetail = 4;
  TEST_ASSERT_EQUAL_STRING(UI_TXT("WBUS-Fehler", "WBUS fault"), formatHome(in).status);
  in.loraOk = false;
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Funk defekt", "Radio fault"), formatHome(in).status);
  HomeInput none;  // no data: the radio fault still shows
  none.loraOk = false;
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Funk defekt", "Radio fault"), formatHome(none).status);
  // The estimated phase (bus asleep) has no sentence any more: the state stays in the status line.
  in = base();
  in.assumed = true;
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Aus", "Off"), formatHome(in).status);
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
  TEST_ASSERT_EQUAL(3, wifiArcs(0));  // unknown: full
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
  // Home, Heater, Temps, Battery, Link (sender: no PV, Link shown)
  TEST_ASSERT_EQUAL(5, homePageCount(in));
  HomePage want[] = {HomePage::Heater, HomePage::Temps, HomePage::Battery, HomePage::Link, HomePage::Home};
  HomePage p = HomePage::Home;
  for (HomePage w : want) {
    p = nextHomePage(p, in);
    TEST_ASSERT_EQUAL((int)w, (int)p);
  }
  TEST_ASSERT_EQUAL(3, homePageIndex(HomePage::Battery, in));
  // Receiver with PV and WiFi, without the Link page: Home, Solar, Heater, Temps, Battery, Wifi
  in.pvValid = true;
  in.pv_W = 120;
  in.linkPage = false;
  in.net = HomeNet::Up;
  TEST_ASSERT_EQUAL(6, homePageCount(in));
  HomePage want2[] = {HomePage::Solar, HomePage::Heater, HomePage::Temps, HomePage::Battery, HomePage::Wifi,
                      HomePage::Home};
  p = HomePage::Home;
  for (HomePage w : want2) {
    p = nextHomePage(p, in);
    TEST_ASSERT_EQUAL((int)w, (int)p);
  }
  TEST_ASSERT_FALSE(homePageAvailable(HomePage::Link, in));
  TEST_ASSERT_EQUAL(1, homePageIndex(HomePage::Solar, in));
}

static void test_solar_page() {
  HomeInput in;  // no heater data: the page needs only the Victron record
  TEST_ASSERT_FALSE(homePageAvailable(HomePage::Solar, in));
  in.pvValid = true;
  in.pv_W = 19;
  TEST_ASSERT_TRUE(homePageAvailable(HomePage::Solar, in));
  PageText t = formatHomePage(HomePage::Solar, in);
  TEST_ASSERT_EQUAL_STRING("SOLAR", t.title);
  TEST_ASSERT_EQUAL_STRING("19", t.value);
  TEST_ASSERT_EQUAL_STRING("W", t.unit);
  TEST_ASSERT_EQUAL_STRING("", t.sub);  // no load output: nothing below the value
  in.pv_W = 1250;
  t = formatHomePage(HomePage::Solar, in);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("1,3", "1.3"), t.value);
  TEST_ASSERT_EQUAL_STRING("kW", t.unit);
  in.loadValid = true;  // with a load output: PV and load current side by side
  in.load_dA = 12;
  in.pv_W = 85;
  t = formatHomePage(HomePage::Solar, in);
  TEST_ASSERT_TRUE(t.tiles);
  TEST_ASSERT_EQUAL_STRING("PV", t.tileLabel[0]);
  TEST_ASSERT_EQUAL_STRING("85", t.tileValue[0]);
  TEST_ASSERT_EQUAL_STRING("", t.tileDec[0]);
  TEST_ASSERT_EQUAL_STRING("W", t.tileUnit[0]);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Last", "Load"), t.tileLabel[1]);
  TEST_ASSERT_EQUAL_STRING("1", t.tileValue[1]);
  TEST_ASSERT_EQUAL_STRING(UI_TXT(",2", ".2"), t.tileDec[1]);
  TEST_ASSERT_EQUAL_STRING("A", t.tileUnit[1]);
  TEST_ASSERT_EQUAL(home_detail::kSolarTileSplit, t.tileSplit);  // wider PV tile for three digit watts
  in.pv_W = 220;  // the charger's maximum, still in watts
  t = formatHomePage(HomePage::Solar, in);
  TEST_ASSERT_EQUAL_STRING("220", t.tileValue[0]);
  TEST_ASSERT_EQUAL_STRING("W", t.tileUnit[0]);
}

static void test_link_page_only_with_flag() {
  HomeInput in = base();
  TEST_ASSERT_TRUE(homePageAvailable(HomePage::Link, in));  // sender default
  in.linkPage = false;
  TEST_ASSERT_FALSE(homePageAvailable(HomePage::Link, in));
  HomeInput none;
  none.linkPage = false;
  TEST_ASSERT_EQUAL(1, homePageCount(none));  // Home only
}

// Heating: power and fuel used side by side. Otherwise the fuel used of the last run alone.
static void test_heater_page_power_and_fuel() {
  HomeInput in = base();
  in.p.phase = HeaterPhase::Heating;
  in.p.powerW = 2070;
  in.p.fuelUsedMl = 26;
  TEST_ASSERT_TRUE(homePageAvailable(HomePage::Heater, in));
  PageText t = formatHomePage(HomePage::Heater, in);
  TEST_ASSERT_TRUE(t.tiles);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("HEIZUNG", "HEATER"), t.title);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Leistung", "Power"), t.tileLabel[0]);
  TEST_ASSERT_EQUAL_STRING("2", t.tileValue[0]);
  TEST_ASSERT_EQUAL_STRING(UI_TXT(",1", ".1"), t.tileDec[0]);
  TEST_ASSERT_EQUAL_STRING("kW", t.tileUnit[0]);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Verbrauch", "Fuel"), t.tileLabel[1]);
  TEST_ASSERT_EQUAL_STRING("0", t.tileValue[1]);  // litres with two decimals: home tile size, two digits at most
  TEST_ASSERT_EQUAL_STRING(UI_TXT(",03", ".03"), t.tileDec[1]);
  TEST_ASSERT_EQUAL_STRING("l", t.tileUnit[1]);
  in.p.powerW = 850;
  in.p.fuelUsedMl = 1260;
  t = formatHomePage(HomePage::Heater, in);
  TEST_ASSERT_EQUAL_STRING("0", t.tileValue[0]);  // always kW
  TEST_ASSERT_EQUAL_STRING(UI_TXT(",9", ".9"), t.tileDec[0]);
  TEST_ASSERT_EQUAL_STRING("kW", t.tileUnit[0]);
  TEST_ASSERT_EQUAL_STRING("1", t.tileValue[1]);
  TEST_ASSERT_EQUAL_STRING(UI_TXT(",26", ".26"), t.tileDec[1]);
  in.p.fuelUsedMl = 9994;  // last value with two decimals
  TEST_ASSERT_EQUAL_STRING(UI_TXT(",99", ".99"), formatHomePage(HomePage::Heater, in).tileDec[1]);
  in.p.fuelUsedMl = 16383;  // 14 bit maximum: one decimal from 10 l
  TEST_ASSERT_EQUAL_STRING("16", formatHomePage(HomePage::Heater, in).tileValue[1]);
  TEST_ASSERT_EQUAL_STRING(UI_TXT(",4", ".4"), formatHomePage(HomePage::Heater, in).tileDec[1]);
  in.p.phase = HeaterPhase::RunOn;  // no power: the fuel used alone, full screen
  in.p.fuelUsedMl = 26;
  t = formatHomePage(HomePage::Heater, in);
  TEST_ASSERT_FALSE(t.tiles);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("VERBRAUCH", "FUEL"), t.title);
  TEST_ASSERT_EQUAL_STRING("26", t.value);
  TEST_ASSERT_EQUAL_STRING("ml", t.unit);
  TEST_ASSERT_EQUAL_STRING("", t.sub);
  in.p.phase = HeaterPhase::Off;
  TEST_ASSERT_TRUE(homePageAvailable(HomePage::Heater, in));
  TEST_ASSERT_FALSE(formatHomePage(HomePage::Heater, in).tiles);
}

static void test_climate_page_only_in_a_session() {
  HomeInput in = base();
  TEST_ASSERT_FALSE(homePageAvailable(HomePage::Climate, in));
  in.p.climateActive = true;
  in.p.climateStatus = ClimateStatus::HeaterRunning;
  in.p.climateTargetC = 22;
  in.p.climateRemainingMin = 95;
  TEST_ASSERT_TRUE(homePageAvailable(HomePage::Climate, in));
  TEST_ASSERT_EQUAL((int)HomePage::Climate, (int)nextHomePage(HomePage::Home, in));  // first page after Home
  PageText t = formatHomePage(HomePage::Climate, in);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("KLIMA", "CLIMATE"), t.title);
  TEST_ASSERT_EQUAL_STRING("1:35", t.value);
  TEST_ASSERT_EQUAL_STRING("h", t.unit);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Ziel 22C", "Goal 22C"), t.sub);
  in.p.climateRemainingMin = 600;
  TEST_ASSERT_EQUAL_STRING("10:00", formatHomePage(HomePage::Climate, in).value);
  in.p.climateRemainingMin = 40;
  t = formatHomePage(HomePage::Climate, in);
  TEST_ASSERT_EQUAL_STRING("40", t.value);
  TEST_ASSERT_EQUAL_STRING("min", t.unit);
  in.p.climateRemainingMin = 0;  // no time known
  t = formatHomePage(HomePage::Climate, in);
  TEST_ASSERT_EQUAL_STRING("--", t.value);
  TEST_ASSERT_EQUAL_STRING("", t.unit);
  in.p.climateActive = false;  // session over: the page is skipped
  TEST_ASSERT_FALSE(homePageAvailable(HomePage::Climate, in));
}

// Heater coolant (0x3E5) and engine coolant (0x35B) side by side; with the bus asleep the engine value is not fresh.
static void test_temps_page() {
  HomeInput in = base();  // interior 18.5: on the Home screen, not a reason for this page
  TEST_ASSERT_FALSE(homePageAvailable(HomePage::Temps, in));
  in.p.coolant_dC = 712;
  in.p.engineCoolantValid = true;
  in.p.engineCoolant_dC = -135;
  TEST_ASSERT_TRUE(homePageAvailable(HomePage::Temps, in));
  PageText t = formatHomePage(HomePage::Temps, in);
  TEST_ASSERT_TRUE(t.tiles);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("KUEHLMITTEL", "COOLANT"), t.title);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Heizung", "Heater"), t.tileLabel[0]);
  TEST_ASSERT_EQUAL_STRING("71", t.tileValue[0]);  // as the home tiles: whole degrees and the decimal
  TEST_ASSERT_EQUAL_STRING(UI_TXT(",2", ".2"), t.tileDec[0]);
  TEST_ASSERT_EQUAL_STRING("C", t.tileUnit[0]);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Motor", "Engine"), t.tileLabel[1]);
  TEST_ASSERT_EQUAL_STRING("-13", t.tileValue[1]);
  TEST_ASSERT_EQUAL_STRING(UI_TXT(",5", ".5"), t.tileDec[1]);
  TEST_ASSERT_EQUAL_STRING("C", t.tileUnit[1]);
  in.p.engineCoolantValid = false;  // bus asleep: the heater value alone, full screen
  t = formatHomePage(HomePage::Temps, in);
  TEST_ASSERT_FALSE(t.tiles);
  TEST_ASSERT_EQUAL_STRING("71", t.value);
  TEST_ASSERT_EQUAL_STRING("C", t.unit);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Heizung", "Heater"), t.sub);
  in.p.engineCoolantValid = true;  // heater coolant unknown: the engine value alone
  in.p.coolant_dC = kUnknownDC;
  t = formatHomePage(HomePage::Temps, in);
  TEST_ASSERT_FALSE(t.tiles);
  TEST_ASSERT_EQUAL_STRING("-14", t.value);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Motor", "Engine"), t.sub);
  in.p.engineCoolantValid = false;  // neither: no page
  TEST_ASSERT_FALSE(homePageAvailable(HomePage::Temps, in));
}

// Starter (0x571) and board battery (Victron) side by side, otherwise the one that is known.
static void test_battery_page() {
  HomeInput in = base();
  TEST_ASSERT_FALSE(homePageAvailable(HomePage::Battery, in));
  in.p.starterValid = true;
  in.p.starter_mV = 12450;
  in.boardValid = true;
  in.board_mV = 13880;
  TEST_ASSERT_TRUE(homePageAvailable(HomePage::Battery, in));
  PageText t = formatHomePage(HomePage::Battery, in);
  TEST_ASSERT_TRUE(t.tiles);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("BATTERIE", "BATTERY"), t.title);
  TEST_ASSERT_EQUAL_STRING("Starter", t.tileLabel[0]);
  TEST_ASSERT_EQUAL_STRING("12", t.tileValue[0]);
  TEST_ASSERT_EQUAL_STRING(UI_TXT(",5", ".5"), t.tileDec[0]);  // one decimal: home tile size
  TEST_ASSERT_EQUAL_STRING("V", t.tileUnit[0]);
  TEST_ASSERT_EQUAL_STRING("Board", t.tileLabel[1]);
  TEST_ASSERT_EQUAL_STRING("13", t.tileValue[1]);
  TEST_ASSERT_EQUAL_STRING(UI_TXT(",9", ".9"), t.tileDec[1]);
  in.board_mV = 9050;
  TEST_ASSERT_EQUAL_STRING("9", formatHomePage(HomePage::Battery, in).tileValue[1]);
  TEST_ASSERT_EQUAL_STRING(UI_TXT(",1", ".1"), formatHomePage(HomePage::Battery, in).tileDec[1]);
  in.board_mV = 13880;
  in.p.starterValid = false;  // bus asleep: the board battery alone, full screen
  t = formatHomePage(HomePage::Battery, in);
  TEST_ASSERT_FALSE(t.tiles);
  TEST_ASSERT_EQUAL_STRING("BOARD", t.title);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("13,88", "13.88"), t.value);
  TEST_ASSERT_EQUAL_STRING("V", t.unit);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Boardbatterie", "Board battery"), t.sub);
  in.p.starterValid = true;  // no Victron record (sender): the starter battery alone
  in.boardValid = false;
  t = formatHomePage(HomePage::Battery, in);
  TEST_ASSERT_FALSE(t.tiles);
  TEST_ASSERT_EQUAL_STRING("STARTER", t.title);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("12,45", "12.45"), t.value);
  TEST_ASSERT_EQUAL_STRING(UI_TXT("Starterbatterie", "Starter battery"), t.sub);
  HomeInput none;  // no heater data yet: the page still shows once the board voltage is known
  none.boardValid = true;
  none.board_mV = 13200;
  TEST_ASSERT_TRUE(homePageAvailable(HomePage::Battery, none));
  TEST_ASSERT_EQUAL_STRING("BOARD", formatHomePage(HomePage::Battery, none).title);
}

// The vehicle values from the CAN count only while fresh: 0x35B and 0x571 stop when the bus sleeps.
static void test_oled_input_freshness() {
  SystemSnapshot s;
  s.nowMs = 1000000;
  s.heater.engineCoolant_dC.set(885, s.nowMs - kEngineCoolantMaxAgeMs);
  s.heater.starter_mV.set(12450, s.nowMs - kStarterMaxAgeMs);
  OledInput p = makeOledInput(s);
  TEST_ASSERT_TRUE(p.engineCoolantValid);
  TEST_ASSERT_EQUAL_INT16(885, p.engineCoolant_dC);
  TEST_ASSERT_TRUE(p.starterValid);
  s.nowMs += 1;
  p = makeOledInput(s);
  TEST_ASSERT_FALSE(p.engineCoolantValid);
  TEST_ASSERT_FALSE(p.starterValid);
  TEST_ASSERT_FALSE(makeOledInput(SystemSnapshot()).engineCoolantValid);  // never seen
}

static void test_pages_skip_without_data() {
  HomeInput in = base();
  TEST_ASSERT_EQUAL(3, homePageCount(in));  // Home, Heater (fuel used), Link
  in.linkPage = false;
  TEST_ASSERT_EQUAL(2, homePageCount(in));  // receiver: no Link
  in.linkPage = true;
  TEST_ASSERT_EQUAL((int)HomePage::Heater, (int)nextHomePage(HomePage::Home, in));
  in.p.coolant_dC = 712;
  TEST_ASSERT_EQUAL(4, homePageCount(in));  // Home, Heater, Temps, Link
  HomeInput none;
  TEST_ASSERT_EQUAL(2, homePageCount(none));  // Home, Link
}

static void test_nav_timeout_and_fallback() {
  HomeInput in = base();
  HomeNav nav;
  nav.press(1000, in);
  TEST_ASSERT_EQUAL((int)HomePage::Heater, (int)nav.tick(1100, in));
  TEST_ASSERT_EQUAL_UINT32(300000, HomeNav::kReturnMs);  // 5 minutes
  TEST_ASSERT_EQUAL((int)HomePage::Heater, (int)nav.tick(1000 + HomeNav::kReturnMs - 1, in));
  TEST_ASSERT_EQUAL((int)HomePage::Home, (int)nav.tick(1000 + HomeNav::kReturnMs, in));
  // Every press starts the time again.
  in.p.coolant_dC = 712;
  in.p.starterValid = true;
  in.p.starter_mV = 12800;
  nav = HomeNav();
  nav.press(0, in);       // Heater
  nav.press(200000, in);  // Temps
  TEST_ASSERT_EQUAL((int)HomePage::Temps, (int)nav.tick(200000 + HomeNav::kReturnMs - 1, in));
  TEST_ASSERT_EQUAL((int)HomePage::Home, (int)nav.tick(200000 + HomeNav::kReturnMs, in));
  // A page that lost its data falls back to Home at once.
  nav = HomeNav();
  nav.press(0, in);   // Heater
  nav.press(10, in);  // Temps
  nav.press(20, in);  // Battery
  TEST_ASSERT_EQUAL((int)HomePage::Battery, (int)nav.tick(30, in));
  in.p.starterValid = false;
  TEST_ASSERT_EQUAL((int)HomePage::Home, (int)nav.tick(40, in));
}

static void test_nav_millis_wrap() {
  HomeInput in = base();
  HomeNav nav;
  nav.press(0xFFFFFF00u, in);
  TEST_ASSERT_EQUAL((int)HomePage::Heater, (int)nav.tick(0x100u, in));  // 512 ms later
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
  TEST_ASSERT_EQUAL_STRING("Webasto-RX-89CA", t.sub);  // SNR and the name do not fit in 21 characters: the name stays
  in.bleName[0] = 0;
  t = formatHomePage(HomePage::Link, in);
  TEST_ASSERT_EQUAL_STRING("SNR -7 dB", t.sub);
  strcpy(in.bleName, "Webasto-RX-89CA");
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

// ---- Text width: every sentence fits 6x12 in 128 px (21 characters) ----

static void expectLines(const char* s, size_t maxCols, const char* what) {
  char msg[96];
  const char* line = s;
  for (;;) {
    const char* nl = strchr(line, '\n');
    const size_t n = nl ? (size_t)(nl - line) : strlen(line);
    snprintf(msg, sizeof msg, "%s: \"%s\" has %u characters in a line", what, s, (unsigned)n);
    TEST_ASSERT_TRUE_MESSAGE(n <= maxCols, msg);
    if (!nl) break;
    line = nl + 1;
  }
}

static void test_wrap_hint() {
  char b[48];
  home_detail::wrapHint(b, sizeof b, "Aus und neu starten");
  TEST_ASSERT_EQUAL_STRING("Aus und neu starten", b);
  home_detail::wrapHint(b, sizeof b, "Charge the board battery");
  TEST_ASSERT_EQUAL_STRING("Charge the board\nbattery", b);
  home_detail::wrapHint(b, sizeof b, "Heizung pruefen lassen");
  TEST_ASSERT_EQUAL_STRING("Heizung pruefen\nlassen", b);
  home_detail::wrapHint(b, sizeof b, "AAAAAAAAAAAAAAAAAAAAAAAAAAAA");  // no space: hard break, second line cut
  TEST_ASSERT_EQUAL(21 + 1 + 7, strlen(b));
  char tiny[8];
  home_detail::wrapHint(tiny, sizeof tiny, "Charge the board battery");  // never overruns
  TEST_ASSERT_TRUE(strlen(tiny) < sizeof tiny);
}

static void checkHome(const HomeInput& in, const char* name) {
  const HomeText t = formatHome(in);
  expectLines(t.status, kOledStatusCols, name);
}

static void test_all_texts_fit() {
  HomeInput none;  // no data, radio fine and broken
  checkHome(none, "nodata");
  none.loraOk = false;
  checkHome(none, "nodata lora fault");
  for (int code = 0; code <= 7; code++) {
    HomeInput in = base();
    in.p.errorCode = (uint8_t)code;
    checkHome(in, "error");
  }
  const HeaterPhase phases[] = {HeaterPhase::Off, HeaterPhase::Heating, HeaterPhase::RunOn, HeaterPhase::Ventilating,
                                HeaterPhase::Unknown};
  const ClimateStatus cs[] = {ClimateStatus::Off, ClimateStatus::Idle, ClimateStatus::Starting,
                              ClimateStatus::HeaterRunning, ClimateStatus::Pause, ClimateStatus::SensorFault,
                              ClimateStatus::LowBoardBattery, ClimateStatus::Failed};
  for (HeaterPhase ph : phases)
    for (ClimateStatus c : cs)
      for (int flags = 0; flags < 32; flags++) {
        HomeInput in = base();
        in.p.phase = ph;
        in.p.climateActive = c != ClimateStatus::Off;
        in.p.climateStatus = c;
        in.p.climateTargetC = 30;
        in.p.climateRemainingMin = (flags & 16) ? 480 : 59;
        in.p.outsideValid = flags & 1;
        in.p.outside_dC = -123;
        in.assumed = flags & 2;
        in.stale = flags & 4;
        in.busFault = flags & 8;
        in.faultDetail = (flags & 1) ? 4 : 0;
        in.auxHeater = flags & 16;
        in.loraOk = flags != 31;
        checkHome(in, "home");
      }
  // Pages, every state that changes a sub text.
  HomeInput in = base();
  in.p.phase = HeaterPhase::Heating;
  in.p.powerW = 2070;
  in.p.fuelUsedMl = 16383;
  in.p.coolant_dC = 712;
  in.p.engineCoolantValid = true;
  in.p.engineCoolant_dC = -135;
  in.p.outsideValid = true;
  in.p.outside_dC = -123;
  in.p.starterValid = true;
  in.p.starter_mV = 12800;
  in.boardValid = true;
  in.board_mV = 13880;
  in.pvValid = true;
  in.pv_W = 1250;
  in.net = HomeNet::Up;
  in.wifiRssi_dBm = -80;
  in.rssiValid = true;
  in.rssi_dBm = -97;
  in.snrValid = true;
  in.snr_dB = -17;
  in.bleShown = true;
  strcpy(in.bleName, "Webasto-RX-89CA");
  for (int variant = 0; variant < 4; variant++) {
    in.stale = variant & 1;
    in.remoteCellValid = variant & 2;
    in.remoteCell_mV = 3920;
    if (variant & 2) in.bleShown = false;
    for (uint8_t pg = 0; pg < (uint8_t)HomePage::Count; pg++) {
      const PageText t = formatHomePage((HomePage)pg, in);
      expectLines(t.sub, kOledCols, "page");
      expectLines(t.title, 11, "page title");
      for (int i = 0; i < 2; i++) expectLines(t.tileLabel[i], 10, "tile label");  // 6x12 in a 64 px tile
    }
  }
  for (int code = 0; code <= 7; code++) {  // the Fehler page: hint lines fit, title fits
    in.p.errorCode = (uint8_t)code;
    const PageText t = formatHomePage(HomePage::Error, in);
    expectLines(t.sub, kOledCols, "error page");
    expectLines(t.title, 11, "error page title");
  }
  in.p.errorCode = 0;
  in.wifiRssi_dBm = 0;
  in.net = HomeNet::Connecting;
  expectLines(formatHomePage(HomePage::Wifi, in).sub, kOledCols, "wifi searching");
  expectLines(menuHelp(), kOledCols, "menu help");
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
  RUN_TEST(test_tiles_when_both_temps_known);
  RUN_TEST(test_climate_status_word);
  RUN_TEST(test_heating_and_runon);
  RUN_TEST(test_error_status_and_page);
  RUN_TEST(test_fault_replaces_status);
  RUN_TEST(test_radio_bars);
  RUN_TEST(test_wifi_arcs);
  RUN_TEST(test_icons);
  RUN_TEST(test_pages_cycle);
  RUN_TEST(test_solar_page);
  RUN_TEST(test_link_page_only_with_flag);
  RUN_TEST(test_heater_page_power_and_fuel);
  RUN_TEST(test_climate_page_only_in_a_session);
  RUN_TEST(test_temps_page);
  RUN_TEST(test_battery_page);
  RUN_TEST(test_oled_input_freshness);
  RUN_TEST(test_pages_skip_without_data);
  RUN_TEST(test_nav_timeout_and_fallback);
  RUN_TEST(test_nav_millis_wrap);
  RUN_TEST(test_page_text);
  RUN_TEST(test_wrap_hint);
  RUN_TEST(test_all_texts_fit);
  RUN_TEST(test_menu_window);
  RUN_TEST(test_overlay);
  return UNITY_END();
}
