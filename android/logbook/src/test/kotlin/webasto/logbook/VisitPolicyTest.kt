package webasto.logbook

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VisitPolicyTest {
    @Test
    fun firstSightingStartsVisit() {
        assertTrue(VisitPolicy().onSighting(0))
    }

    @Test
    fun repeatedSightingsWithinGapAreSameVisit() {
        val p = VisitPolicy()
        assertTrue(p.onSighting(1_000))
        assertFalse(p.onSighting(11_000))
        assertFalse(p.onSighting(21_000))
    }

    @Test
    fun gapIsMeasuredFromTheLastSighting() {
        val p = VisitPolicy()
        p.onSighting(0)
        for (t in 100_000L..500_000L step 100_000L) assertFalse(p.onSighting(t))
    }

    @Test
    fun sightingAfterGapStartsNewVisit() {
        val p = VisitPolicy()
        p.onSighting(0)
        assertTrue(p.onSighting(300_000))
        assertFalse(p.onSighting(310_000))
    }

    @Test
    fun exactBoundary() {
        val p = VisitPolicy()
        p.onSighting(1_000)
        assertFalse(p.onSighting(1_000 + 119_999))
        assertTrue(p.onSighting(1_000 + 119_999 + 120_000))
        val q = VisitPolicy(gapMs = 5)
        q.onSighting(0)
        assertTrue(q.onSighting(5))
    }
}
