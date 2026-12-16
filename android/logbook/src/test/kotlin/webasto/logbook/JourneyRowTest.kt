package webasto.logbook

import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals

class JourneyRowTest {
    @Test
    fun rowLikeTheOldAutomation() {
        // 2023-11-14 22:13:20 UTC = 23:13 in Berlin
        val j = Journey(1_700_000_000_000L, 1_700_000_000_000L + 25 * 60_000L, 1000, 1030, 30, true, false, 2)
        assertEquals(
            "{\"data\":{\"1\":1700000000,\"2\":\"2023-11-14 23:13\",\"3\":\"2023-11-14 23:38\",\"4\":1000,\"5\":1030,\"6\":30," +
                "\"7\":\"true\",\"8\":\"false\",\"9\":\"false\"}}",
            JourneyRow.json(j, ZoneId.of("Europe/Berlin")),
        )
    }

    @Test
    fun unknownKmIsLeftOut() {
        val j = Journey(1_700_000_000_000L, 1_700_000_060_000L, null, null, null, false, false, 1)
        assertEquals(
            "{\"data\":{\"1\":1700000000,\"2\":\"2023-11-14 22:13\",\"3\":\"2023-11-14 22:14\",\"7\":\"false\",\"8\":\"false\",\"9\":\"false\"}}",
            JourneyRow.json(j, ZoneId.of("UTC")),
        )
    }

    @Test
    fun columnIdsComeFromTheTable() {
        val j = Journey(1_700_000_000_000L, 1_700_000_060_000L, null, null, null, false, false, 1)
        assertEquals(
            "{\"data\":{\"21\":1700000000,\"22\":\"2023-11-14 22:13\",\"23\":\"2023-11-14 22:14\",\"27\":\"false\",\"28\":\"false\",\"29\":\"false\"}}",
            JourneyRow.json(j, ZoneId.of("UTC"), (21L..29L).toList()),
        )
    }
}
