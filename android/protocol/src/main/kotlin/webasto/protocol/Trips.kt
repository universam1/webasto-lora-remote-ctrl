package webasto.protocol

// Trip list on the History characteristic (lib/webasto_core/trip_ble.h): kind 3 data [3][seq][19 byte trips],
// kind 2 end [2][seq][chunks u16][trips u16][status u8]. Oldest trip first.
class Trip(
    val id: Long, val startKm: Int?, val endKm: Int?,
    val dated: Boolean, val open: Boolean, val guess: Boolean, val startHome: Boolean, val endHome: Boolean,
    val startMs: Long?, val endMs: Long?, val km: Int?,
) {
    // The same trip with other home flags (the firmware sends them false; the app decides them).
    fun withHome(startHome: Boolean, endHome: Boolean): Trip =
        if (startHome == this.startHome && endHome == this.endHome) this
        else Trip(id, startKm, endKm, dated, open, guess, startHome, endHome, startMs, endMs, km)
}

sealed interface TripFeed {
    object More : TripFeed
    object Done : TripFeed
    class Error(val reason: String) : TripFeed
}

private const val TRIP_REC = 19
private const val KM_UNKNOWN = 0xFFFFFF

private fun parseTrip(b: ByteArray, o: Int): Trip {
    val fl = b.u8(o + 18)
    val s = b.u32(o + 4)
    val e = b.u32(o + 8)
    val sk = b.u24(o + 12).takeIf { it != KM_UNKNOWN }
    val ek = b.u24(o + 15).takeIf { it != KM_UNKNOWN }
    val dated = fl and 4 != 0
    return Trip(
        id = b.u32(o), startKm = sk, endKm = ek,
        dated = dated, open = fl and 1 != 0, guess = fl and 2 != 0, startHome = fl and 8 != 0, endHome = fl and 16 != 0,
        startMs = if (dated) s * 1000 else null,
        endMs = if (dated && e != 0L) e * 1000 else null,
        km = if (sk != null && ek != null && ek >= sk) ek - sk else null,
    )
}

// Feed the opened History notifications in order. Any gap, wrong count or cut-short end is an error.
class TripReader {
    private val trips = mutableListOf<Trip>()
    private var seq = 0
    private var chunks = 0

    fun feed(b: ByteArray): TripFeed {
        if (b.size < 2) return TripFeed.Error("packet too short")
        val kind = b.u8(0)
        if (b.u8(1) != (seq and 255)) return TripFeed.Error("packet missing")
        seq++
        return when (kind) {
            3 -> {
                if ((b.size - 2) % TRIP_REC != 0) return TripFeed.Error("invalid packet")
                var o = 2
                while (o < b.size) { trips.add(parseTrip(b, o)); o += TRIP_REC }
                chunks++
                TripFeed.More
            }
            2 -> when {
                b.size < 7 -> TripFeed.Error("invalid end")
                b.u8(6) != 0 -> TripFeed.Error("aborted by the receiver")
                b.u16(2) != chunks || b.u16(4) != trips.size -> TripFeed.Error("incomplete")
                else -> TripFeed.Done
            }
            else -> TripFeed.Error("unknown packet")
        }
    }

    fun result(): List<Trip> = trips.toList()
}
