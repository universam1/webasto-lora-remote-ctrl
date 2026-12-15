package webasto.logbook

import webasto.protocol.Status
import webasto.protocol.parseStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StateJsonTest {
    companion object {
        fun status(): Status = StateJsonTest().st(StateJsonTest().frame())
    }

    private fun put16(b: ByteArray, o: Int, v: Int) { b[o] = (v and 0xFF).toByte(); b[o + 1] = (v shr 8 and 0xFF).toByte() }
    private fun put32(b: ByteArray, o: Int, v: Long) { for (i in 0..3) b[o + i] = (v shr (8 * i) and 0xFF).toByte() }

    // 53 byte frame (see android/protocol Status.kt for the layout); every unknown value at its marker.
    fun frame(phase: Int = 2, ign: Boolean = true, climate: Int = 3): ByteArray {
        val b = ByteArray(53)
        b[0] = 1
        b[1] = (phase or 8 or 16 or 32 or (if (ign) 128 else 0)).toByte()
        b[2] = 0
        b[3] = climate.toByte()
        put16(b, 4, 1200); put16(b, 6, 350); put16(b, 8, 1500)
        put16(b, 10, 215); put16(b, 12, 32768 - 65536 + 65536 - 0)
        put16(b, 12, -35 and 0xFFFF)
        put16(b, 14, 802)
        put16(b, 16, 0x8000)
        put16(b, 18, 12800)
        put32(b, 20, 123456)
        b[24] = 21; put16(b, 25, 60); put16(b, 27, 25)
        b[34] = 0
        put16(b, 35, 0xFFFF); put16(b, 37, 0xFFFF); b[39] = 0xFF.toByte()
        b[40] = 0; b[41] = 0; b[42] = 0xFF.toByte()
        put16(b, 43, 13250); put16(b, 45, 85); put16(b, 47, 1234); put16(b, 49, 32); b[51] = 5; b[52] = 0
        return b
    }

    fun st(b: ByteArray): Status = assertNotNull(parseStatus(b))

    @Test
    fun documentHasTheExpectedFields() {
        val j = StateJson.state(st(frame()))
        assertTrue(j.startsWith("{\"phase\":\"heating\",\"power_w\":1200,\"fuel_ml\":350,\"fuel_lph\":1.50,\"coolant\":80.2,\"aux_heater\":false"), j)
        assertTrue(j.contains("\"outside\":-3.5"), j)
        assertTrue(j.contains("\"interior\":21.5"), j)
        assertTrue(j.contains("\"starter_battery\":12.80"), j)
        assertTrue(j.contains("\"board_battery\":13.25"), j)
        assertTrue(j.contains("\"solar_current\":3.2,\"solar_power_w\":85,\"solar_yield\":1.23,\"solar_state\":\"float\",\"solar_error\":0"), j)
        assertTrue(j.contains("\"odometer\":123456,\"error\":\"none\",\"bus_awake\":true,\"ign\":true"), j)
        assertTrue(j.endsWith("\"climate\":\"heater_running\",\"climate_active\":true,\"target\":21,\"duration\":60,\"remaining\":25,\"assumed\":false}"), j)
        assertFalse(j.contains("rpm"), j)
        assertFalse(j.contains("engine_coolant"), j)
        assertFalse(j.contains("gear"), j)
    }

    @Test
    fun unknownPhaseOmitsTheHeaterBlock() {
        val j = StateJson.state(st(frame(phase = 0)))
        assertFalse(j.contains("\"phase\""), j)
        assertFalse(j.contains("\"power_w\""), j)
        assertNull(StateJson.power(st(frame(phase = 0))))
    }

    @Test
    fun sideTopics() {
        val s = st(frame())
        assertEquals("heat", StateJson.mode(s))
        assertEquals("21.5", StateJson.temperature(s))
        assertEquals("1200", StateJson.power(s))
        assertEquals("off", StateJson.mode(st(frame(phase = 1))))
    }
}
