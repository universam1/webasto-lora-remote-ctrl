package webasto.protocol

// Ambient light (docs/light.md, lib/webasto_core/light_logic.h). Levels are perceived brightness in 0.01 %.
object Light {
    const val LEVEL_MAX = 10000
    const val SUB_SET = 1
    const val SUB_TOGGLE = 2
    const val SUB_FULL = 3
    const val SUB_CONFIG = 4
    const val SUB_CLOCK = 5
}

// The settings in key order. decimals is the scale of the displayed value (2: 0.01 % steps shown as %), clock a
// minute of the day shown as h:mm.
enum class LightSetting(val min: Int, val max: Int, val decimals: Int = 0, val clock: Boolean = false) {
    DOOR_LEVEL(1, Light.LEVEL_MAX, 2),
    CAMP_LEVEL(1, Light.LEVEL_MAX, 2),
    DOOR_FADE_MS(0, 5000),
    CAMP_FADE_MS(0, 5000),
    GAMMA(10, 50, 1),
    DOOR_TIMEOUT_MIN(1, 120),
    MANUAL_TIMEOUT_MIN(1, 720),
    MIN_PULSE_HZ(100, 1000),
    AWAKE_S(10, 600),
    MIN_PULSE(1, 500),
    NIGHT_START(0, 1439, clock = true),
    NIGHT_END(0, 1439, clock = true),
    NIGHT_DOOR_LEVEL(1, Light.LEVEL_MAX, 2),
    NIGHT_CAMP_LEVEL(1, Light.LEVEL_MAX, 2);

    val key: Int get() = ordinal + 1

    private val scale: Int get() = if (decimals == 2) 100 else if (decimals == 1) 10 else 1

    fun format(value: Int, decimal: Char = '.'): String =
        if (clock) "${value / 60}:${(value % 60).toString().padStart(2, '0')}"
        else if (decimals == 0) value.toString()
        else "${value / scale}$decimal${(value % scale).toString().padStart(decimals, '0')}"

    // The typed value (comma or point) in the unit of the device; null when malformed, too precise or out of range.
    fun parse(text: String): Int? {
        val t = text.trim().replace(',', '.')
        if (clock) {
            val m = Regex("([01]?[0-9]|2[0-3]):([0-5][0-9])").matchEntire(t) ?: return null
            return m.groupValues[1].toInt() * 60 + m.groupValues[2].toInt()
        }
        if (!t.matches(Regex("[0-9]+(\\.[0-9]+)?"))) return null
        val v = runCatching { java.math.BigDecimal(t).movePointRight(decimals).intValueExact() }.getOrNull() ?: return null
        return v.takeIf { it in min..max }
    }
}

// Status notification of the light: [0] version 1, [1] b0 on, b1 door open, b2 manual, b3 door blocked,
// b4 night, [2..3] level u16, [4..31] the settings as u16 in key order, little endian. It is not a heater Status.
// A firmware without the night window sends 0 for its settings.
class LightStatus(
    val on: Boolean, val doorOpen: Boolean, val manual: Boolean, val doorBlocked: Boolean, val night: Boolean, val level: Int,
    private val settings: List<Int>,
) {
    operator fun get(s: LightSetting): Int = settings[s.ordinal]
    val hasNight: Boolean get() = this[LightSetting.NIGHT_CAMP_LEVEL] != 0
    val campLevel: Int get() = this[if (night) LightSetting.NIGHT_CAMP_LEVEL else LightSetting.CAMP_LEVEL]
}

// Null for another version or a short frame.
fun parseLightStatus(b: ByteArray): LightStatus? {
    if (b.size < 4 + 2 * LightSetting.entries.size || b.u8(0) != 1) return null
    val f = b.u8(1)
    return LightStatus(
        on = f and 1 != 0, doorOpen = f and 2 != 0, manual = f and 4 != 0, doorBlocked = f and 8 != 0, night = f and 16 != 0, level = b.u16(2),
        settings = LightSetting.entries.map { b.u16(4 + 2 * it.ordinal) },
    )
}
