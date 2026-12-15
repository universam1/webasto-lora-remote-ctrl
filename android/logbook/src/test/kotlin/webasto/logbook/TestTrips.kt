package webasto.logbook

import webasto.protocol.Trip

fun trip(
    id: Long, startMs: Long? = null, endMs: Long? = null, open: Boolean = false,
    startKm: Int? = null, endKm: Int? = null, startHome: Boolean = false, endHome: Boolean = false, guess: Boolean = false,
) = Trip(
    id = id, startKm = startKm, endKm = endKm, dated = startMs != null, open = open, guess = guess,
    startHome = startHome, endHome = endHome, startMs = startMs, endMs = endMs,
    km = if (startKm != null && endKm != null && endKm >= startKm) endKm - startKm else null,
)
