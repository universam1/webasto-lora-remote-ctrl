package webasto.logbook

import webasto.protocol.Status
import java.util.Locale

// The MQTT messages of the receiver (lib/common/mqtt_codec.h, docs/mqtt-ha.md) rebuilt from the BLE Status, so the
// existing Home Assistant entities keep working while the phone is the uplink. Unknown values are omitted.
object StateJson {
    private val PHASES = mapOf(1 to "off", 2 to "heating", 3 to "run_on", 4 to "ventilating", 5 to "error")
    private val CLIMATE = listOf("off", "idle", "starting", "heater_running", "pause", "sensor_fault", "low_board_battery", "failed")
    private val GEARS = mapOf(0 to "none", 1 to "1", 2 to "2", 3 to "3", 4 to "higher")
    private val SOLAR = mapOf(
        0 to "off", 1 to "low_power", 2 to "fault", 3 to "bulk", 4 to "absorption", 5 to "float",
        6 to "storage", 7 to "equalize", 245 to "starting", 252 to "external_control",
    )

    private fun dec(v: Double, digits: Int): String = String.format(Locale.ROOT, "%.${digits}f", v)

    fun state(s: Status): String {
        val j = Obj()
        PHASES[s.phase]?.let { j.str("phase", it) }
        if (s.phase != 0) {
            j.raw("power_w", s.powerW.toString())
            j.raw("fuel_ml", s.fuelUsedMl.toString())
            j.raw("fuel_lph", dec(s.fuelRateLph, 2))
            s.coolant?.let { j.raw("coolant", dec(it, 1)) }
            j.raw("aux_heater", s.auxHeater.toString())
        }
        s.outside?.let { j.raw("outside", dec(it, 1)) }
        if (s.interiorValid) s.interior?.let { j.raw("interior", dec(it, 1)) }
        s.starterV?.let { j.raw("starter_battery", dec(it, 2)) }
        s.boardV?.let { j.raw("board_battery", dec(it, 2)) }
        s.solar?.let { v ->
            v.currentA?.let { j.raw("solar_current", dec(it, 1)) }
            v.pvW?.let { j.raw("solar_power_w", it.toString()) }
            v.yieldWh?.let { j.raw("solar_yield", dec(it / 1000.0, 2)) }
            v.state?.let { st -> SOLAR[st]?.let { j.str("solar_state", it) } }
            v.error?.let { j.raw("solar_error", it.toString()) }
        }
        s.odometerKm?.let { j.raw("odometer", it.toString()) }
        j.str("error", if (s.errorCode in 0..6) (if (s.errorCode == 0) "none" else "code_${s.errorCode}") else "code_unknown")
        j.raw("bus_awake", s.busAwake.toString())
        j.raw("ign", s.ignitionOn.toString())
        s.engineRunning?.let { j.raw("engine_running", it.toString()) }
        s.engineCoolant?.let { j.raw("engine_coolant", dec(it, 1)) }
        s.rpm?.let { j.raw("rpm", it.toString()) }
        s.speedKmh?.let { j.raw("speed", dec(it, 1)) }
        s.clutchPressed?.let { j.raw("clutch", it.toString()) }
        s.brakePressed?.let { j.raw("brake", it.toString()) }
        s.fuelLevelL?.let { j.raw("fuel_l", it.toString()) }
        s.driverDoorOpen?.let { j.raw("door_driver", it.toString()) }
        s.lowBeam?.let { j.raw("low_beam", it.toString()) }
        s.reverseGear?.let { j.raw("reverse", it.toString()) }
        s.cabinBlowerOn?.let { j.raw("blower", it.toString()) }
        s.gear?.let { g -> GEARS[g]?.let { j.str("gear", it) } }
        j.str("climate", CLIMATE.getOrElse(s.climateStatus) { "off" })
        j.raw("climate_active", s.climateActive.toString())
        j.raw("target", s.targetC.toString())
        j.raw("duration", s.durationMin.toString())
        j.raw("remaining", s.remainingMin.toString())
        j.raw("assumed", s.assumed.toString())
        return j.finish()
    }

    // The side topics next to `state`: mode, temperature and power, each only when known.
    fun mode(s: Status): String = if (s.phase == 2) "heat" else "off"
    fun temperature(s: Status): String? = (if (s.interiorValid) s.interior else null)?.let { dec(it, 1) } ?: s.coolant?.let { dec(it, 1) }
    fun power(s: Status): String? = if (s.phase != 0) s.powerW.toString() else null

    private class Obj {
        private val sb = StringBuilder("{")
        private var first = true

        private fun key(k: String) {
            if (!first) sb.append(',')
            first = false
            sb.append('"').append(k).append("\":")
        }

        fun str(k: String, v: String) { key(k); sb.append('"').append(v).append('"') }
        fun raw(k: String, v: String) { key(k); sb.append(v) }
        fun finish(): String = sb.append('}').toString()
    }
}
