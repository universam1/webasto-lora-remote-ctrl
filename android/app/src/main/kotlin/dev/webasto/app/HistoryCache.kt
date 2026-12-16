package dev.webasto.app

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import webasto.protocol.HistorySample

// The history of a unit on the phone: one row per sample, in the Room database that the backup covers. The rows keep
// what HistoryLog needs (compaction, fill, charts, CSV); the record flags of a download are not kept.
@Entity(tableName = "history_samples", primaryKeys = ["receiver", "tMs"])
data class HistorySampleEntity(
    val receiver: String,
    val tMs: Long,
    val phase: Int?,
    val powerW: Int?,
    val fuelUsedMl: Int?,
    val coolant: Double?,
    val interior: Double?,
    val outside: Double?,
    val starterMv: Int?,
    val boardMv: Int?,
    val pvW: Int?,
    val yieldWh: Int?,
    val climateStatus: Int?,
    val targetC: Int?,
    val gap: Boolean,
    val weight: Int,
    val periodMs: Long,
    val remote: Boolean,
)

fun HistorySample.toEntity(receiver: String) = HistorySampleEntity(
    receiver = receiver, tMs = tMs, phase = phase, powerW = powerW, fuelUsedMl = fuelUsedMl, coolant = coolant,
    interior = interior, outside = outside, starterMv = starterMv, boardMv = boardMv, pvW = pvW, yieldWh = yieldWh,
    climateStatus = climateStatus, targetC = targetC, gap = gap, weight = weight, periodMs = periodMs, remote = remote,
)

fun HistorySampleEntity.toSample() = HistorySample(
    tMs = tMs, phase = phase, powerW = powerW, fuelUsedMl = fuelUsedMl, coolant = coolant, interior = interior, outside = outside,
    starterMv = starterMv, boardMv = boardMv, pvW = pvW, yieldWh = yieldWh, climateStatus = climateStatus, targetC = targetC,
    gap = gap, weight = weight.coerceAtLeast(1), periodMs = periodMs, remote = remote,
)

@Dao
abstract class HistoryDao {
    @Query("SELECT * FROM history_samples WHERE receiver = :receiver ORDER BY tMs")
    abstract fun load(receiver: String): List<HistorySampleEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract fun insert(rows: List<HistorySampleEntity>)

    @Query("DELETE FROM history_samples WHERE receiver = :receiver")
    abstract fun delete(receiver: String)

    @Query("DELETE FROM history_samples WHERE receiver = :receiver AND tMs < :beforeMs")
    abstract fun deleteBefore(receiver: String, beforeMs: Long)

    @Transaction
    open fun replace(receiver: String, rows: List<HistorySampleEntity>) {
        delete(receiver)
        insert(rows)
    }

    @Transaction
    open fun append(receiver: String, rows: List<HistorySampleEntity>, minTMs: Long) {
        insert(rows)
        deleteBefore(receiver, minTMs)
    }
}

// Blocking calls; HistorySync runs them on an IO dispatcher.
interface HistoryStore {
    fun load(receiver: String): List<HistorySample>

    // Adds samples and drops what is older than minTMs.
    fun append(receiver: String, samples: List<HistorySample>, minTMs: Long)

    // The stored history of the receiver becomes exactly these samples (after fill and compaction).
    fun replace(receiver: String, samples: List<HistorySample>)

    fun clear(receiver: String)
}

class RoomHistoryStore(private val dao: HistoryDao) : HistoryStore {
    override fun load(receiver: String) = dao.load(receiver).map { it.toSample() }
    override fun append(receiver: String, samples: List<HistorySample>, minTMs: Long) =
        dao.append(receiver, samples.map { it.toEntity(receiver) }, minTMs)
    override fun replace(receiver: String, samples: List<HistorySample>) = dao.replace(receiver, samples.map { it.toEntity(receiver) })
    override fun clear(receiver: String) = dao.delete(receiver)
}

class MemoryHistoryStore : HistoryStore {
    val rows = HashMap<String, MutableList<HistorySample>>()
    override fun load(receiver: String) = rows[receiver]?.toList() ?: emptyList()
    override fun append(receiver: String, samples: List<HistorySample>, minTMs: Long) {
        val l = rows.getOrPut(receiver) { ArrayList() }
        l.addAll(samples)
        l.removeAll { it.tMs < minTMs }
    }
    override fun replace(receiver: String, samples: List<HistorySample>) { rows[receiver] = samples.toMutableList() }
    override fun clear(receiver: String) { rows.remove(receiver) }
}
