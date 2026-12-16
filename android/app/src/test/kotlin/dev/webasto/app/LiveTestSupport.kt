package dev.webasto.app

import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import webasto.protocol.Status
import webasto.protocol.parseStatus

// Phrases in words, from the real string files: the tests assert the German texts of the PWA and the English ones.
object Words {
    private val res = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }
    private val nameById: Map<Int, String> = R.string::class.java.fields.filter { it.type == Int::class.javaPrimitiveType }.associate { it.getInt(null) to it.name }

    private fun load(dir: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        File(res, dir).listFiles { f -> f.name.startsWith("strings_") }!!.forEach { f ->
            val list = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(f).getElementsByTagName("string")
            for (i in 0 until list.length) out[list.item(i).attributes.getNamedItem("name").nodeValue] = list.item(i).textContent
        }
        return out
    }

    private val de = load("values")
    private val en = load("values-en")

    private fun resolve(p: Phrase, table: Map<String, String>, locale: Locale): String = p.resolve { id, a ->
        val name = nameById[id] ?: error("unknown string id $id")
        String.format(locale, table[name] ?: error("no string $name"), *a)
    }

    fun de(p: Phrase): String = resolve(p, de, Locale.GERMANY)
    fun en(p: Phrase): String = resolve(p, en, Locale.US)
}

val de: (Phrase) -> String = Words::de

// A 53 byte Status frame with the fields the tests care about; everything else unknown.
fun statusOf(
    phase: Int = 1, errorCode: Int = 0, errorStored: Boolean = false, kl30Lost: Boolean = false,
    climateActive: Boolean = false, climateStatus: Int = 0, targetC: Int = 21, durationMin: Int = 0, remainingMin: Int = 0,
    interior: Double? = 18.4, interiorValid: Boolean = true, outside: Double? = null, coolant: Double? = null, engineCoolant: Double? = null,
    assumed: Boolean = false, stale: Boolean = false, busAwake: Boolean = true, ignition: Boolean = false,
    aux: Boolean = false, powerW: Int = 0, fuelUsedMl: Int = 0, fuelRateMlph: Int = 0,
    starterMv: Int = 0, boardMv: Int = 0, pvW: Int? = null, yieldWh: Int? = null, currentDa: Int? = null, solarState: Int? = null, solarError: Int? = null,
    rssi: Int = 0, snr: Int = 0, linkAgeS: Int = 0, lastCmdId: Int = 0, lastCmdResult: Int = 0,
    rpm: Int? = null, speedDkmh: Int? = null, fuelLevelL: Int? = null, engineRunning: Boolean? = null,
    clutch: Boolean? = null, brake: Boolean? = null, door: Boolean? = null, lowBeam: Boolean? = null, reverse: Boolean? = null,
    blower: Boolean? = null, gear: Int? = null, transportHealthy: Boolean = true,
): Status {
    val b = ByteArray(53)
    fun u8(o: Int, v: Int) { b[o] = v.toByte() }
    fun u16(o: Int, v: Int) { b[o] = v.toByte(); b[o + 1] = (v shr 8).toByte() }
    b[0] = 1
    u8(1, phase or (if (busAwake) 8 else 0) or (if (climateActive) 16 else 0) or (if (interiorValid) 32 else 0) or (if (transportHealthy) 64 else 0) or (if (ignition) 128 else 0))
    u8(2, (errorCode and 15) or (if (errorStored) 16 else 0) or (if (kl30Lost) 32 else 0) or (if (assumed) 64 else 0) or (if (stale) 128 else 0))
    u8(3, climateStatus)
    u16(4, powerW); u16(6, fuelUsedMl); u16(8, fuelRateMlph)
    fun dc(v: Double?) = if (v == null) -32768 else Math.round(v * 10).toInt()
    u16(10, dc(interior)); u16(12, dc(outside)); u16(14, dc(coolant)); u16(16, dc(engineCoolant))
    u16(18, starterMv)
    for (i in 0 until 4) b[20 + i] = 0xFF.toByte()
    u8(24, targetC); u16(25, durationMin); u16(27, remainingMin)
    u8(29, rssi); u8(30, snr); u8(31, linkAgeS); u8(32, lastCmdId); u8(33, lastCmdResult)
    u8(34, 10)
    u16(35, rpm ?: 0xFFFF); u16(37, speedDkmh ?: 0xFFFF); u8(39, fuelLevelL ?: 0xFF)
    u8(40, (if (engineRunning != null) 0x10 else 0) or (if (engineRunning == true) 1 else 0) or (if (clutch != null) 0x20 else 0) or
        (if (clutch == true) 2 else 0) or (if (brake == true) 4 else 0))
    u8(41, (if (door == true) 1 else 0) or (if (lowBeam == true) 2 else 0) or (if (reverse == true) 4 else 0) or (if (blower == true) 8 else 0) or
        (if (aux) 0x10 else 0) or (if (door != null || lowBeam != null || reverse != null) 0x20 else 0) or (if (blower != null) 0x40 else 0))
    u8(42, gear ?: 0xFF)
    u16(43, boardMv); u16(45, pvW ?: 0xFFFF); u16(47, yieldWh ?: 0xFFFF); u16(49, currentDa ?: -32768); u8(51, solarState ?: 0xFF); u8(52, solarError ?: 0xFF)
    return parseStatus(b)!!
}
