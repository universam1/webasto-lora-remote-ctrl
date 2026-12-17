package webasto.logbook

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RidePolicyTest {
    private val s = 1_000L
    private val min = 60_000L
    private val p = RidePolicy(startMs = 0)

    private fun next(t: Long, ign: Boolean? = true, up: Boolean = true, age: Long = 2_000, on: Boolean = true) =
        p.next(t, up, ign, age, on)

    private fun assertEnd(reason: RideEnd, a: RideAction) = assertEquals(reason, assertIs<RideAction.End>(a).reason)

    @Test
    fun ignitionOnHolds() {
        for (t in listOf(0L, 10 * s, 5 * min, 5 * 3_600_000L)) assertSame(RideAction.Hold, next(t))
        assertSame(RideAction.Hold, next(6 * s, ign = null))
        assertEquals(RidePolicy.Phase.HOLD, p.phase)
    }

    @Test
    fun ignitionOffDownloadsAfterTheSettleTimeThenEvaluatesThenEnds() {
        assertSame(RideAction.Hold, next(100 * s))
        assertSame(RideAction.Hold, next(101 * s, ign = false))
        assertSame(RideAction.Hold, next(105 * s, ign = false))
        assertSame(RideAction.Download, next(106 * s, ign = false))
        p.downloaded(106 * s, newestOpen = false)
        assertSame(RideAction.Evaluate, next(106 * s, ign = false))
        p.evaluated(106 * s, retry = false)
        assertEnd(RideEnd.ARRIVED, next(107 * s, ign = false))
        assertEnd(RideEnd.ARRIVED, next(200 * s, ign = true))
    }

    @Test
    fun theSsidReadIsRetriedEvery20SecondsFor3MinutesThenTheRideEnds() {
        next(0, ign = false)
        assertSame(RideAction.Download, next(6 * s, ign = false))
        p.downloaded(6 * s, false)
        var t = 6 * s
        var reads = 0
        while (true) {
            val a = next(t, ign = false)
            if (a is RideAction.End) { assertEnd(RideEnd.SSID_TIMEOUT, a); break }
            if (a === RideAction.Evaluate) { reads++; p.evaluated(t, retry = true); continue }
            assertSame(RideAction.Hold, a)
            t += s
        }
        assertEquals(10, reads, "at 0, 20 ... 180 s")
    }

    @Test
    fun aKnownSsidAfterTwoRetriesEnds() {
        next(0, ign = false)
        next(6 * s, ign = false)
        p.downloaded(6 * s, false)
        assertSame(RideAction.Evaluate, next(6 * s, ign = false))
        p.evaluated(6 * s, retry = true)
        assertSame(RideAction.Hold, next(25 * s, ign = false))
        assertSame(RideAction.Evaluate, next(26 * s, ign = false))
        p.evaluated(26 * s, retry = true)
        assertSame(RideAction.Hold, next(45 * s, ign = false))
        assertSame(RideAction.Evaluate, next(46 * s, ign = false))
        p.evaluated(46 * s, retry = false)
        assertEnd(RideEnd.ARRIVED, next(47 * s, ign = false))
    }

    @Test
    fun anIgnitionBlipInsideTheSettleTimeIsNoArrival() {
        assertSame(RideAction.Hold, next(10 * s, ign = false))
        assertSame(RideAction.Hold, next(12 * s, ign = true))
        assertEquals(RidePolicy.Phase.HOLD, p.phase)
        assertSame(RideAction.Hold, next(14 * s, ign = false))
        assertSame(RideAction.Hold, next(18 * s, ign = false), "the settle time counts from the new ignition off")
        assertSame(RideAction.Download, next(19 * s, ign = false))
    }

    @Test
    fun anOpenNewestTripRepeatsTheDownloadThenEvaluatesAnyway() {
        next(0, ign = false)
        var t = 5 * s
        var downloads = 0
        while (next(t, ign = false) === RideAction.Download) {
            downloads++
            p.downloaded(t, newestOpen = true)
            t += 3 * s
        }
        assertEquals(RidePolicy.MAX_REPEATS + 1, downloads)
        assertEquals(RidePolicy.Phase.EVAL, p.phase)
    }

    @Test
    fun ignitionBackOnDuringTheSsidRetryReturnsToTheHold() {
        next(0, ign = false)
        next(5 * s, ign = false)
        p.downloaded(5 * s, false)
        assertSame(RideAction.Evaluate, next(5 * s, ign = false))
        p.evaluated(5 * s, true)
        assertSame(RideAction.Hold, next(10 * s, ign = true))
        assertEquals(RidePolicy.Phase.HOLD, p.phase)
        assertSame(RideAction.Hold, next(11 * s, ign = true))
    }

    @Test
    fun aLostLinkWhileTheIgnitionWasOnHoldsAndTheRideGoesOnAfterTheReconnect() {
        assertSame(RideAction.Hold, next(10 * s, up = false))
        assertSame(RideAction.Hold, next(11 * s, up = false, age = 40 * s))
        assertSame(RideAction.Hold, next(12 * s, up = true, age = 40 * s), "reconnected, the first Status is not here yet")
        assertSame(RideAction.Hold, next(13 * s))
        assertEquals(RidePolicy.Phase.HOLD, p.phase)
        assertSame(RideAction.Hold, next(14 * s, ign = false), "the new Status shows the ignition off: settle time")
        assertEquals(RidePolicy.Phase.OFF, p.phase)
    }

    @Test
    fun aLostLinkWithTheIgnitionOffEndsAtOnceWithoutDownloadAlsoWhileWaitingToDownload() {
        next(0, ign = false)
        assertEnd(RideEnd.LINK_LOST, next(2 * s, ign = false, up = false))
        assertEnd(RideEnd.LINK_LOST, next(3 * s, ign = false))
    }

    @Test
    fun aLostLinkWithoutKnownIgnitionEnds() {
        assertEnd(RideEnd.LINK_LOST, next(10 * s, ign = null, up = false))
    }

    @Test
    fun aSessionThatGaveUpEndsTheRideEvenWithTheIgnitionOn() {
        assertEnd(RideEnd.LINK_LOST, p.next(10 * s, false, true, 2_000, true, linkGaveUp = true))
    }

    @Test
    fun aMissingHeartbeatHoldsWhileTheIgnitionWasOnAndEndsAfterTheIgnitionWentOff() {
        assertSame(RideAction.Hold, next(10 * s, age = RidePolicy.STALE_MS))
        assertSame(RideAction.Hold, next(11 * s, age = RidePolicy.STALE_MS + 1))
        assertEquals(RidePolicy.Phase.HOLD, p.phase)
        assertSame(RideAction.Hold, next(12 * s, ign = false))
        assertSame(RideAction.Hold, next(13 * s, ign = false, age = RidePolicy.STALE_MS))
        assertEnd(RideEnd.LINK_LOST, next(14 * s, ign = false, age = RidePolicy.STALE_MS + 1))
    }

    @Test
    fun theLinkIsNotNeededWhileTheSsidIsRetried() {
        next(0, ign = false)
        next(5 * s, ign = false)
        p.downloaded(5 * s, false)
        assertSame(RideAction.Evaluate, next(5 * s, ign = false, up = false, age = 60 * s))
    }

    @Test
    fun theCapEndsTheRideWithoutDownload() {
        assertSame(RideAction.Hold, next(RidePolicy.CAP_MS - 1))
        assertEnd(RideEnd.CAP, next(RidePolicy.CAP_MS))
        assertEnd(RideEnd.CAP, next(RidePolicy.CAP_MS + s, ign = false))
    }

    @Test
    fun anOutageOf4MinutesHoldsAndOneOf5MinutesEnds() {
        assertSame(RideAction.Hold, next(10 * s))
        assertSame(RideAction.Hold, next(20 * s, up = false))
        assertSame(RideAction.Hold, next(20 * s + 4 * min, up = false))
        assertEnd(RideEnd.LINK_LOST, next(20 * s + RidePolicy.OUTAGE_MS, up = false))
    }

    @Test
    fun aReconnectStartsTheOutageClockAgain() {
        next(20 * s, up = false)
        assertSame(RideAction.Hold, next(20 * s + 4 * min, up = false))
        assertSame(RideAction.Hold, next(20 * s + 4 * min + s))
        assertSame(RideAction.Hold, next(20 * s + 8 * min, up = false))
        assertSame(RideAction.Hold, next(20 * s + 8 * min + 4 * min, up = false))
    }

    @Test
    fun theCapEndsTheRideWhileTheLinkIsDown() {
        assertSame(RideAction.Hold, next(RidePolicy.CAP_MS - 1, up = false, age = Long.MAX_VALUE))
        assertEnd(RideEnd.CAP, next(RidePolicy.CAP_MS, up = false, age = Long.MAX_VALUE))
    }

    @Test
    fun switchingTheFeatureOffEndsAtOnceInEveryPhase() {
        assertEnd(RideEnd.DISABLED, next(s, on = false))

        val q = RidePolicy(0)
        q.next(0, true, false, 0, true)
        assertEquals(RideEnd.DISABLED, (q.next(s, true, false, 0, false) as RideAction.End).reason)

        val r = RidePolicy(0)
        r.next(0, true, false, 0, true)
        r.next(5 * s, true, false, 0, true)
        r.downloaded(5 * s, false)
        assertEquals(RideEnd.DISABLED, (r.next(6 * s, true, false, 0, false) as RideAction.End).reason)
    }

    @Test
    fun anAbortIsStickyAndTheFirstReasonWins() {
        p.abort(RideEnd.DOWNLOAD_FAILED)
        p.abort(RideEnd.CAP)
        assertEnd(RideEnd.DOWNLOAD_FAILED, next(s))
        assertTrue(p.phase == RidePolicy.Phase.DONE)
    }

    @Test
    fun aVisitThatStartsWithTheIgnitionOffDownloadsAtOnceThenRetriesTheSsid() {
        val q = RidePolicy(startMs = 50 * s, startOff = true)
        assertSame(RideAction.Download, q.next(50 * s, true, false, 1_000, true))
        q.downloaded(51 * s, newestOpen = false)
        assertSame(RideAction.Evaluate, q.next(51 * s, true, false, 1_000, true))
        q.evaluated(51 * s, retry = true)
        assertSame(RideAction.Hold, q.next(60 * s, true, false, 1_000, true))
        assertSame(RideAction.Evaluate, q.next(71 * s, true, false, 1_000, true))
        q.evaluated(71 * s, retry = false)
        assertEnd(RideEnd.ARRIVED, q.next(72 * s, true, false, 1_000, true))
    }

    @Test
    fun theDownloadOfTheVisitCountsAsTheFirstOneOnTheArrivalPath() {
        val q = RidePolicy(startMs = 50 * s, startOff = true)
        q.downloaded(50 * s, newestOpen = false)
        assertSame(RideAction.Evaluate, q.next(50 * s, true, false, 1_000, true))
    }

    @Test
    fun anOpenNewestTripInTheDownloadOfTheVisitRepeatsTheDownloadOnTheArrivalPath() {
        val q = RidePolicy(startMs = 50 * s, startOff = true)
        q.downloaded(50 * s, newestOpen = true)
        assertSame(RideAction.Hold, q.next(52 * s, true, false, 1_000, true))
        assertSame(RideAction.Download, q.next(50 * s + RidePolicy.REPEAT_MS, true, false, 1_000, true))
        q.downloaded(54 * s, newestOpen = false)
        assertSame(RideAction.Evaluate, q.next(54 * s, true, false, 1_000, true))
    }
}
