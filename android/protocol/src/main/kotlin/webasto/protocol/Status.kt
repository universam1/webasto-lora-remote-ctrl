package webasto.protocol

// Status notification (53 bytes, little endian), see lib/webasto_core/ble_profile.h and pwa/parser.js.
// Readers accept 34, 35, 41 and 43 bytes too; missing fields read as unknown.
object StatusLen {
    const val MIN = 34
    const val VEHICLE = 41
    const val BODY = 43
    const val SOLAR = 53
}

class StatusRaw(
    val powerW: Int, val fuelUsedMl: Int, val fuelRateMlph: Int,
    val interiorDc: Int, val outsideDc: Int, val coolantDc: Int, val engineCoolantDc: Int,
    val starterMv: Int, val odometerKm: Long,
    val targetC: Int, val durationMin: Int, val remainingMin: Int,
    val rssi: Int, val snr: Int, val linkAgeS: Int, val lastCmdId: Int, val lastCmdResult: Int,
    val rpm: Int, val speedDkmh: Int, val fuelLevelL: Int, val gear: Int,
    val boardMv: Int, val solarPvW: Int, val solarYieldWh: Int, val solarCurrentDa: Int, val solarState: Int, val solarError: Int,
)

class Solar(val pvW: Int?, val yieldWh: Int?, val currentA: Double?, val state: Int?, val error: Int?)

class Status(
    val raw: StatusRaw,
    val phase: Int, val busAwake: Boolean, val climateActive: Boolean, val interiorValid: Boolean,
    val transportHealthy: Boolean, val ignitionOn: Boolean,
    val errorCode: Int, val errorStored: Boolean, val kl30Lost: Boolean, val assumed: Boolean, val stale: Boolean,
    val climateStatus: Int,
    val txDbm: Int?, val txAuto: Boolean?,
    val interior: Double?, val outside: Double?, val coolant: Double?, val engineCoolant: Double?,
    val starterV: Double?, val boardV: Double?, val odometerKm: Long?, val fuelRateLph: Double,
    val rpm: Int?, val speedKmh: Double?, val fuelLevelL: Int?,
    val engineRunning: Boolean?, val clutchPressed: Boolean?, val brakePressed: Boolean?,
    val driverDoorOpen: Boolean?, val lowBeam: Boolean?, val reverseGear: Boolean?, val cabinBlowerOn: Boolean?,
    val auxHeater: Boolean, val gear: Int?, val solar: Solar?,
) {
    val powerW get() = raw.powerW
    val fuelUsedMl get() = raw.fuelUsedMl
    val targetC get() = raw.targetC
    val durationMin get() = raw.durationMin
    val remainingMin get() = raw.remainingMin
    val rssi get() = raw.rssi
    val snr get() = raw.snr
    val linkAgeS get() = raw.linkAgeS
    val lastCmdId get() = raw.lastCmdId
    val lastCmdResult get() = raw.lastCmdResult
}

private const val TX_DBM_MIN = 2
private const val TX_DBM_MAX = 20
private const val INT16_MIN = -32768

private fun temp(dc: Int): Double? = if (dc == INT16_MIN) null else dc / 10.0

// Null for a version other than 1 or fewer than 34 bytes (incompatible firmware).
fun parseStatus(b: ByteArray): Status? {
    if (b.size < StatusLen.MIN || b.u8(0) != 1) return null
    val f = b.u8(1)
    val e = b.u8(2)
    val hasTx = b.size >= 35
    val hasVeh = b.size >= StatusLen.VEHICLE
    val hasBody = b.size >= StatusLen.BODY
    val hasSolar = b.size >= StatusLen.SOLAR
    val vf = if (hasVeh) b.u8(40) else 0
    val bf = if (hasBody) b.u8(41) else 0
    val raw = StatusRaw(
        powerW = b.u16(4), fuelUsedMl = b.u16(6), fuelRateMlph = b.u16(8),
        interiorDc = b.i16(10), outsideDc = b.i16(12), coolantDc = b.i16(14), engineCoolantDc = b.i16(16),
        starterMv = b.u16(18), odometerKm = b.u32(20),
        targetC = b.u8(24), durationMin = b.u16(25), remainingMin = b.u16(27),
        rssi = b.i8(29), snr = b.i8(30), linkAgeS = b.u8(31), lastCmdId = b.u8(32), lastCmdResult = b.u8(33),
        rpm = if (hasVeh) b.u16(35) else 0xFFFF,
        speedDkmh = if (hasVeh) b.u16(37) else 0xFFFF,
        fuelLevelL = if (hasVeh) b.u8(39) else 0xFF,
        gear = if (hasBody) b.u8(42) else 0xFF,
        boardMv = if (hasSolar) b.u16(43) else 0,
        solarPvW = if (hasSolar) b.u16(45) else 0xFFFF,
        solarYieldWh = if (hasSolar) b.u16(47) else 0xFFFF,
        solarCurrentDa = if (hasSolar) b.i16(49) else INT16_MIN,
        solarState = if (hasSolar) b.u8(51) else 0xFF,
        solarError = if (hasSolar) b.u8(52) else 0xFF,
    )
    val td = if (hasTx) b.u8(34) else 0
    val solar = if (raw.boardMv == 0) null else Solar(
        pvW = raw.solarPvW.takeIf { it != 0xFFFF },
        yieldWh = raw.solarYieldWh.takeIf { it != 0xFFFF },
        currentA = raw.solarCurrentDa.takeIf { it != INT16_MIN }?.let { it / 10.0 },
        state = raw.solarState.takeIf { it != 0xFF },
        error = raw.solarError.takeIf { it != 0xFF },
    )
    return Status(
        raw = raw,
        phase = f and 7, busAwake = f and 8 != 0, climateActive = f and 16 != 0, interiorValid = f and 32 != 0,
        transportHealthy = f and 64 != 0, ignitionOn = f and 128 != 0,
        errorCode = e and 15, errorStored = e and 16 != 0, kl30Lost = e and 32 != 0, assumed = e and 64 != 0, stale = e and 128 != 0,
        climateStatus = b.u8(3),
        txDbm = td.takeIf { it in TX_DBM_MIN..TX_DBM_MAX },
        txAuto = if (hasBody) bf and 0x80 != 0 else null,
        interior = temp(raw.interiorDc), outside = temp(raw.outsideDc),
        coolant = temp(raw.coolantDc), engineCoolant = temp(raw.engineCoolantDc),
        starterV = if (raw.starterMv == 0) null else raw.starterMv / 1000.0,
        boardV = if (raw.boardMv == 0) null else raw.boardMv / 1000.0,
        odometerKm = if (raw.odometerKm == 0xFFFFFFFFL) null else raw.odometerKm,
        fuelRateLph = raw.fuelRateMlph / 1000.0,
        rpm = raw.rpm.takeIf { it != 0xFFFF },
        speedKmh = if (raw.speedDkmh == 0xFFFF) null else raw.speedDkmh / 10.0,
        fuelLevelL = raw.fuelLevelL.takeIf { it != 0xFF },
        engineRunning = if (vf and 0x10 != 0) vf and 0x01 != 0 else null,
        clutchPressed = if (vf and 0x20 != 0) vf and 0x02 != 0 else null,
        brakePressed = if (vf and 0x20 != 0) vf and 0x04 != 0 else null,
        driverDoorOpen = if (bf and 0x20 != 0) bf and 0x01 != 0 else null,
        lowBeam = if (bf and 0x20 != 0) bf and 0x02 != 0 else null,
        reverseGear = if (bf and 0x20 != 0) bf and 0x04 != 0 else null,
        cabinBlowerOn = if (bf and 0x40 != 0) bf and 0x08 != 0 else null,
        auxHeater = bf and 0x10 != 0,
        gear = raw.gear.takeIf { it != 0xFF },
        solar = solar,
    )
}
