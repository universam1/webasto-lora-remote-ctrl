package dev.webasto.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HomeSourceTest {
    private fun source(r: HomeReading, now: Long = 1_000L) = HomeSource({ r }, { now })

    @Test
    fun matchingSsidIsHome() {
        val (ctx, r) = source(HomeReading("HomeNet", SsidState.KNOWN, "HomeNet")).context(true)
        assertNotNull(ctx)
        assertTrue(ctx.onHome)
        assertEquals(true, ctx.ignitionOn)
        assertEquals(1_000L, ctx.nowMs)
        assertEquals("HOMENET ssid=HomeNet home=true trips=2", r.logLine(2))
    }

    @Test
    fun otherSsidIsNotHome() {
        val (ctx, r) = source(HomeReading("HomeNet", SsidState.KNOWN, "CafeNet")).context(false)
        assertFalse(ctx!!.onHome)
        assertEquals("HOMENET ssid=other home=false trips=0", r.logLine(0))
    }

    @Test
    fun onlyTheHomeNameIsEverLogged() {
        val line = HomeReading("HomeNet", SsidState.KNOWN, "CafeNet").logLine(1)
        assertFalse("CafeNet" in line)
        assertEquals("HOMENET ssid=other home=false trips=1", line)
    }

    @Test
    fun aThrowingReaderCountsAsAHiddenNameAndNeverAborts() {
        val (ctx, r) = HomeSource({ throw SecurityException("no") }, { 5L }).context(true)
        assertNotNull(ctx)
        assertFalse(ctx.onHome)
        assertEquals(SsidState.UNKNOWN, r.state)
        assertEquals("HOMENET ssid=unknown home=false trips=0", r.logLine(0))
    }

    @Test
    fun hiddenAndDeniedAndNoWifiAreNeverHome() {
        assertEquals("HOMENET ssid=unknown home=false trips=0", HomeReading("HomeNet", SsidState.UNKNOWN, null).logLine(0))
        assertEquals("HOMENET ssid=denied home=false trips=0", HomeReading("HomeNet", SsidState.DENIED, null).logLine(0))
        assertEquals("HOMENET ssid=none home=false trips=0", HomeReading("HomeNet", SsidState.NONE, null).logLine(0))
        for (st in listOf(SsidState.UNKNOWN, SsidState.DENIED, SsidState.NONE)) {
            assertFalse(source(HomeReading("HomeNet", st, null)).context(true).first!!.onHome)
        }
    }

    @Test
    fun emptySettingTurnsTheFeatureOff() {
        val (ctx, r) = source(HomeReading("", SsidState.OFF, null)).context(true)
        assertNull(ctx)
        assertFalse(r.onHome)
    }

    @Test
    fun ssidMatchIsExact() {
        assertFalse(HomeReading("HomeNet", SsidState.KNOWN, "homenet").onHome)
        assertFalse(HomeReading("", SsidState.KNOWN, "HomeNet").onHome)
    }
}
