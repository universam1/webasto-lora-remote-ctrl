package webasto.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class StatusTest {
    @Suppress("UNCHECKED_CAST")
    private val vectors = Vectors.root["bleStatusV1"] as List<Map<String, Any?>>

    private fun status(i: Int, len: Int = 53) = assertNotNull(parseStatus(unhex(vectors[i]["hex"] as String).copyOf(len)))

    // Maps every key of a vector's expect block; an unmapped key fails the test.
    private fun actual(s: Status, key: String): Any? {
        val r = s.raw
        return when (key) {
            "phase" -> s.phase; "busAwake" -> s.busAwake; "climateActive" -> s.climateActive
            "interiorValid" -> s.interiorValid; "transportHealthy" -> s.transportHealthy; "ignitionOn" -> s.ignitionOn
            "errorCode" -> s.errorCode; "errorStored" -> s.errorStored; "kl30Lost" -> s.kl30Lost
            "assumed" -> s.assumed; "stale" -> s.stale; "climateStatus" -> s.climateStatus
            "powerW" -> r.powerW; "fuelUsedMl" -> r.fuelUsedMl; "fuelRate_mlph" -> r.fuelRateMlph
            "interior_dC" -> r.interiorDc; "outside_dC" -> r.outsideDc
            "coolant_dC" -> r.coolantDc; "engineCoolant_dC" -> r.engineCoolantDc
            "starter_mV" -> r.starterMv; "odometer_km" -> r.odometerKm
            "targetC" -> r.targetC; "durationMin" -> r.durationMin; "remainingMin" -> r.remainingMin
            "rssi" -> r.rssi; "snr" -> r.snr; "linkAgeS" -> r.linkAgeS
            "lastCmdId" -> r.lastCmdId; "lastCmdResult" -> r.lastCmdResult
            "txDbm" -> s.txDbm; "rpm" -> r.rpm; "speed_dKmh" -> r.speedDkmh; "fuelLevel_l" -> r.fuelLevelL
            "engineRunning" -> s.engineRunning; "clutchPressed" -> s.clutchPressed; "brakePressed" -> s.brakePressed
            "driverDoorOpen" -> s.driverDoorOpen; "lowBeam" -> s.lowBeam; "reverseGear" -> s.reverseGear
            "cabinBlowerOn" -> s.cabinBlowerOn; "auxHeater" -> s.auxHeater; "gear" -> r.gear
            else -> error("vector key not mapped: $key")
        }
    }

    private fun norm(v: Any?): Any? = if (v is Int) v.toLong() else v

    @Test
    fun vectorsMatchTheExpectedFields() {
        assertEquals(4, vectors.size)
        for ((i, v) in vectors.withIndex()) {
            val s = status(i)
            @Suppress("UNCHECKED_CAST")
            val expect = v["expect"] as Map<String, Any?>
            for ((k, want) in expect) assertEquals(want, norm(actual(s, k)), "${v["name"]}.$k")

            fun t(dc: Any?) = if (dc == -32768L) null else (dc as Long) / 10.0
            assertEquals(t(expect["interior_dC"]), s.interior)
            assertEquals(t(expect["outside_dC"]), s.outside)
            assertEquals(t(expect["coolant_dC"]), s.coolant)
            assertEquals(t(expect["engineCoolant_dC"]), s.engineCoolant)
            assertEquals(if (expect["starter_mV"] == 0L) null else (expect["starter_mV"] as Long) / 1000.0, s.starterV)
            assertEquals(if (expect["odometer_km"] == 4294967295L) null else expect["odometer_km"], norm(s.odometerKm))
            assertEquals(if (expect["rpm"] == 0xFFFFL) null else expect["rpm"], norm(s.rpm))
            assertEquals(if (expect["speed_dKmh"] == 0xFFFFL) null else (expect["speed_dKmh"] as Long) / 10.0, s.speedKmh)
            assertEquals(if (expect["fuelLevel_l"] == 0xFFL) null else expect["fuelLevel_l"], norm(s.fuelLevelL))
            assertEquals(if (expect["gear"] == 0xFFL) null else expect["gear"], norm(s.gear))
        }
    }

    @Test
    fun signedFieldsAndSentinels() {
        val heating = status(1)
        assertEquals(-87, heating.rssi)
        assertEquals(7, heating.snr)
        val unknown = status(2)
        assertNull(unknown.interior)
        assertNull(unknown.odometerKm)
        assertNull(unknown.rpm)
        assertNull(unknown.gear)
        assertNull(unknown.starterV)
        assertNull(unknown.solar)
    }

    @Test
    fun solarBlockOfTheFirmwareVector() {
        val s = status(1)
        assertEquals(13520, s.raw.boardMv)
        assertEquals(13.52, s.boardV)
        val sol = assertNotNull(s.solar)
        assertEquals(87, sol.pvW)
        assertEquals(412, sol.yieldWh)
        assertEquals(-3.5, sol.currentA)
        assertEquals(5, sol.state)
        assertEquals(0, sol.error)
        for (i in listOf(0, 2, 3)) assertNull(status(i).solar, "vector $i has no Victron record")
    }

    @Test
    fun solarSentinelsAndZeroBoard() {
        fun with(f: (ByteArray) -> Unit) = assertNotNull(parseStatus(unhex(vectors[1]["hex"] as String).also(f)))
        val sent = with { b ->
            b[45] = 0xFF.toByte(); b[46] = 0xFF.toByte(); b[47] = 0xFF.toByte(); b[48] = 0xFF.toByte()
            b[49] = 0; b[50] = 0x80.toByte(); b[51] = 0xFF.toByte(); b[52] = 0xFF.toByte()
        }.solar!!
        assertNull(sent.pvW); assertNull(sent.yieldWh); assertNull(sent.currentA); assertNull(sent.state); assertNull(sent.error)
        assertNull(with { it[43] = 0; it[44] = 0 }.solar, "board 0 gives no solar")
        assertEquals(0, with { it[45] = 0; it[46] = 0 }.solar!!.pvW, "0 W is a value")
        assertEquals(-2.3, with { it[49] = (-23).toByte(); it[50] = 0xFF.toByte() }.solar!!.currentA)
    }

    @Test
    fun shorterLayoutsAreAcceptedWithUnknownFields() {
        for (n in listOf(34, 35, 41, 43, 48, 52)) assertNull(status(1, n).solar, "len $n")
        val old = status(1, 34)
        assertNull(old.txDbm)
        assertNull(old.txAuto)
        assertNull(old.rpm)
        assertNull(old.gear)
        assertNull(old.engineRunning)
        assertNull(old.driverDoorOpen)
        assertEquals(10, status(1, 35).txDbm)
        val veh = status(1, 41)
        assertEquals(1547, veh.rpm)
        assertNull(veh.gear)
        assertNull(veh.txAuto)
        assertEquals(0, status(1, 43).gear)
        assertNotNull(status(1, 43).txAuto)
        assertEquals(4989, old.powerW)
    }

    @Test
    fun incompatibleStatusIsRejected() {
        val b = unhex(vectors[0]["hex"] as String)
        assertNull(parseStatus(b.copyOf(33)))
        assertNull(parseStatus(b.copyOf().also { it[0] = 2 }))
        assertNull(parseStatus(ByteArray(0)))
    }

    @Test
    fun longerStatusIsAccepted() {
        assertNotNull(parseStatus(unhex(vectors[1]["hex"] as String).copyOf(60)))
    }
}
