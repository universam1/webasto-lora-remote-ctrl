package dev.webasto.app

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow
import webasto.logbook.HomeContext
import webasto.logbook.HomeFlags
import webasto.logbook.HomeMarked
import webasto.logbook.TripMerge
import webasto.protocol.Trip

// Room rejects a nullable key column, so an undated trip keeps this value in startMs.
const val NO_START = Long.MIN_VALUE

@Entity(tableName = "trips", primaryKeys = ["receiver", "tripId", "startMs"])
data class TripEntity(
    val receiver: String,
    val tripId: Long,
    val startMs: Long,
    val endMs: Long?,
    val startKm: Int?,
    val endKm: Int?,
    val km: Int?,
    val dated: Boolean,
    val open: Boolean,
    val guess: Boolean,
    val startHome: Boolean,
    val endHome: Boolean,
)

@Entity(tableName = "visits")
data class VisitEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val receiver: String,
    val timeMs: Long,
    val odometerKm: Long?,
    val ignitionOn: Boolean?,
    val ok: Boolean,
    val message: String,
)

// A journey that was delivered to a target ("nextcloud"), so it is not sent twice.
@Entity(tableName = "uploads", primaryKeys = ["receiver", "target", "journeyId"])
data class UploadEntity(val receiver: String, val target: String, val journeyId: Long)

fun Trip.toEntity(receiver: String) = TripEntity(
    receiver = receiver, tripId = id, startMs = startMs ?: NO_START, endMs = endMs,
    startKm = startKm, endKm = endKm, km = km,
    dated = dated, open = open, guess = guess, startHome = startHome, endHome = endHome,
)

fun TripEntity.toTrip() = Trip(
    id = tripId, startKm = startKm, endKm = endKm,
    dated = dated, open = open, guess = guess, startHome = startHome, endHome = endHome,
    startMs = startMs.takeIf { it != NO_START }, endMs = endMs, km = km,
)

fun Visit.toEntity() = VisitEntity(
    receiver = receiver, timeMs = timeMs, odometerKm = odometerKm, ignitionOn = ignitionOn, ok = ok, message = message,
)

@Dao
abstract class LogDao {
    @Query("SELECT * FROM trips WHERE receiver = :receiver ORDER BY tripId, startMs")
    abstract fun trips(receiver: String): List<TripEntity>

    @Query("DELETE FROM trips WHERE receiver = :receiver")
    abstract fun deleteTrips(receiver: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract fun insertTrips(trips: List<TripEntity>)

    @Insert
    abstract fun insertVisit(visit: VisitEntity)

    // Load, merge (stored home flags stay), set the home flags that the phone decides now, replace; one transaction.
    @Transaction
    open fun mergeTrips(receiver: String, incoming: List<Trip>, home: HomeContext?): HomeMarked {
        val merged = TripMerge.merge(trips(receiver).map { it.toTrip() }, incoming)
        val marked = HomeFlags.mark(merged, home)
        deleteTrips(receiver)
        insertTrips(marked.trips.map { it.toEntity(receiver) })
        return marked
    }

    // The trips of one receiver, newest first.
    @Query("SELECT * FROM trips WHERE receiver = :receiver ORDER BY tripId DESC, startMs DESC")
    abstract fun tripsOf(receiver: String): Flow<List<TripEntity>>

    @Query("SELECT DISTINCT receiver FROM trips")
    abstract fun receivers(): List<String>

    @Query("SELECT journeyId FROM uploads WHERE receiver = :receiver AND target = :target")
    abstract fun uploaded(receiver: String, target: String): List<Long>

    @Query("DELETE FROM uploads WHERE target = :target")
    abstract fun clearUploads(target: String)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract fun markUploaded(upload: UploadEntity)

    @Query("SELECT * FROM visits ORDER BY timeMs DESC, id DESC LIMIT 1")
    abstract fun lastVisit(): Flow<VisitEntity?>

    // The trips of the receiver of the newest visit, newest first.
    @Query(
        "SELECT * FROM trips WHERE receiver = (SELECT receiver FROM visits ORDER BY timeMs DESC, id DESC LIMIT 1) " +
            "ORDER BY tripId DESC, startMs DESC"
    )
    abstract fun currentTrips(): Flow<List<TripEntity>>
}

// The schema JSON of each version goes to android/app/schemas; HistorySchemaTest compares the migration SQL with it.
@Database(
    entities = [TripEntity::class, VisitEntity::class, UploadEntity::class, HistorySampleEntity::class],
    version = 3, exportSchema = true,
)
abstract class AppDb : RoomDatabase() {
    abstract fun log(): LogDao
    abstract fun history(): HistoryDao

    companion object {
        @Volatile private var instance: AppDb? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `uploads` (`receiver` TEXT NOT NULL, `target` TEXT NOT NULL, " +
                        "`journeyId` INTEGER NOT NULL, PRIMARY KEY(`receiver`, `target`, `journeyId`))",
                )
            }
        }

        // The statements are the createSql of version 3 in schemas/dev.webasto.app.AppDb/3.json.
        val HISTORY_SQL = listOf(
            "CREATE TABLE IF NOT EXISTS `history_samples` (`receiver` TEXT NOT NULL, `tMs` INTEGER NOT NULL, `phase` INTEGER, " +
                "`powerW` INTEGER, `fuelUsedMl` INTEGER, `coolant` REAL, `interior` REAL, `outside` REAL, `starterMv` INTEGER, " +
                "`boardMv` INTEGER, `pvW` INTEGER, `yieldWh` INTEGER, `climateStatus` INTEGER, `targetC` INTEGER, " +
                "`gap` INTEGER NOT NULL, `weight` INTEGER NOT NULL, `periodMs` INTEGER NOT NULL, `remote` INTEGER NOT NULL, " +
                "PRIMARY KEY(`receiver`, `tMs`))",
        )

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                HISTORY_SQL.forEach(db::execSQL)
            }
        }

        fun get(ctx: Context): AppDb = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(ctx.applicationContext, AppDb::class.java, "logbook.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3).build().also { instance = it }
        }
    }
}

class RoomStore(private val dao: LogDao, private val home: HomeSource) : VisitStore {
    override fun mergeTrips(receiver: String, incoming: List<Trip>, ignitionOn: Boolean?): Int =
        home.merge(dao, receiver, incoming, ignitionOn).total
    override fun mergeForRide(receiver: String, incoming: List<Trip>, ignitionOn: Boolean?): Merged =
        home.merge(dao, receiver, incoming, ignitionOn)
    override fun addVisit(visit: Visit) = dao.insertVisit(visit.toEntity())
}
