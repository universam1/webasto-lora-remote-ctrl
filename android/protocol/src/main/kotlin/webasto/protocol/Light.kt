package webasto.protocol

// Ambient light (docs/light.md, lib/webasto_core/light_logic.h). Levels are perceived brightness in 0.01 %.
object Light {
    const val LEVEL_MAX = 10000
    const val SUB_SET = 1
    const val SUB_TOGGLE = 2
    const val SUB_FULL = 3
    const val SUB_CONFIG = 4
}

// The settings in key order. decimals is the scale of the displayed value (2: 0.01 % steps shown as %).
enum class LightSetting(val min: Int, val max: Int, val decimals: Int = 0) {
    DOOR_LEVEL(1, Light.LEVEL_MAX, 2),
    CAMP_LEVEL(1, Light.LEVEL_MAX, 2),
    DOOR_FADE_MS(0, 5000),
    CAMP_FADE_MS(0, 5000),
    GAMMA(10, 50, 1),
    DOOR_TIMEOUT_MIN(1, 120),
    MANUAL_TIMEOUT_MIN(1, 720),
    MIN_PULSE_HZ(100, 1000),
    AWAKE_S(10, 600),
    MIN_PULSE(1, 500);

    val key: Int get() = ordinal + 1

    private val scale: Int get() = if (decimals == 2) 100 else if (decimals == 1) 10 else 1

    fun format(value: Int, decimal: Char = '.'): String =
        if (decimals == 0) value.toString()
        else "${value / scale}$decimal${(value % scale).toString().padStart(decimals, '0')}"

    // The typed value (comma or point) in the unit of the device; null when malformed, too precise or out of range.
    fun parse(text: String): Int? {
        val t = text.trim().replace(',', '.')
        if (!t.matches(Regex("[0-9]+(\\.[0-9]+)?"))) return null
        val v = runCatching { java.math.BigDecimal(t).movePointRight(decimals).intValueExact() }.getOrNull() ?: return null
        return v.takeIf { it in min..max }
    }
}

// Status notification of the light: [0] version 1, [1] b0 on, b1 door open, b2 manual, b3 door blocked,
// [2..3] level u16, [4..23] the settings as u16 in key order, little endian. It is not a heater Status.
class LightStatus(
    val on: Boolean, val doorOpen: Boolean, val manual: Boolean, val doorBlocked: Boolean, val level: Int,
    private val settings: List<Int>,
) {
    operator fun get(s: LightSetting): Int = settings[s.ordinal]
}

// Null for another version or a short frame.
fun parseLightStatus(b: ByteArray): LightStatus? {
    if (b.size < 4 + 2 * LightSetting.entries.size || b.u8(0) != 1) return null
    val f = b.u8(1)
    return LightStatus(
        on = f and 1 != 0, doorOpen = f and 2 != 0, manual = f and 4 != 0, doorBlocked = f and 8 != 0, level = b.u16(2),
        settings = LightSetting.entries.map { b.u16(4 + 2 * it.ordinal) },
    )
}
