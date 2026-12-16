package dev.webasto.app

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.json.JSONObject
import webasto.protocol.HistorySample

class HistoryCacheTest {
    @Test
    fun aSampleSurvivesTheEntityRoundTrip() {
        val s = HistorySample(
            1_700_000_000_000, phase = 2, powerW = 4500, fuelUsedMl = 12, coolant = 70.5, interior = 18.5, outside = -3.5,
            starterMv = 12600, boardMv = 13300, pvW = 40, yieldWh = 100, climateStatus = 3, targetC = 21,
            gap = true, weight = 24, periodMs = 240000, remote = true,
        )
        assertEquals(s, s.toEntity("AA:BB").toSample())
        val e = s.toEntity("AA:BB")
        assertEquals(listOf("AA:BB", 1_700_000_000_000), listOf(e.receiver, e.tMs))
        val sparse = HistorySample(5)
        assertEquals(sparse, sparse.toEntity("x").toSample())
        assertEquals(1, HistorySampleEntity("x", 1, null, null, null, null, null, null, null, null, null, null, null, null, false, 0, 0, false).toSample().weight)
    }

    @Test
    fun theMemoryStoreAppendsReplacesAndClears() {
        val st = MemoryHistoryStore()
        st.append("a", listOf(HistorySample(1), HistorySample(100)), 50)
        assertEquals(listOf(100L), st.load("a").map { it.tMs })
        st.replace("a", listOf(HistorySample(7), HistorySample(8)))
        assertEquals(listOf(7L, 8L), st.load("a").map { it.tMs })
        st.clear("a")
        assertTrue(st.load("a").isEmpty())
    }

    // The migration must create exactly what Room creates for version 3 (schemas/dev.webasto.app.AppDb/3.json).
    @Test
    fun theMigrationSqlIsTheCreateSqlOfRoom() {
        val file = listOf(File("schemas/dev.webasto.app.AppDb/3.json"), File("app/schemas/dev.webasto.app.AppDb/3.json")).first { it.isFile }
        val db = JSONObject(file.readText()).getJSONObject("database")
        assertEquals(3, db.getInt("version"))
        val entities = db.getJSONArray("entities")
        val create = (0 until entities.length()).map { entities.getJSONObject(it) }.associate {
            it.getString("tableName") to it.getString("createSql").replace("\${TABLE_NAME}", it.getString("tableName"))
        }
        assertEquals(setOf("trips", "visits", "uploads", "history_samples"), create.keys)
        assertEquals(create.getValue("history_samples"), AppDb.HISTORY_SQL.single())
        val room = (0 until entities.length()).map { entities.getJSONObject(it) }.first { it.getString("tableName") == "history_samples" }
        assertTrue((room.optJSONArray("indices")?.length() ?: 0) == 0, "an index would need its own statement in the migration")
    }
}
