package dev.webasto.app

import webasto.protocol.Status
import webasto.protocol.Trip
import webasto.protocol.parseStatus

fun trip(
    id: Long, startMs: Long? = 1_700_000_000_000L, endMs: Long? = startMs?.plus(600_000),
    startKm: Int? = 1000, endKm: Int? = 1010, open: Boolean = false, guess: Boolean = false,
    startHome: Boolean = false, endHome: Boolean = false,
) = Trip(
    id = id, startKm = startKm, endKm = endKm, dated = startMs != null, open = open, guess = guess,
    startHome = startHome, endHome = endHome, startMs = startMs, endMs = endMs,
    km = if (startKm != null && endKm != null && endKm >= startKm) endKm - startKm else null,
)

// A 53 byte Status: version 1, flags byte with the ignition bit, odometer at byte 20.
fun status(odometerKm: Long, ignition: Boolean): Status {
    val b = ByteArray(53)
    b[0] = 1
    b[1] = if (ignition) 0x80.toByte() else 0
    for (i in 0 until 4) b[20 + i] = (odometerKm ushr (8 * i)).toByte()
    return parseStatus(b)!!
}

fun same(a: Trip, b: Trip) {
    kotlin.test.assertEquals(
        listOf(a.id, a.startKm, a.endKm, a.dated, a.open, a.guess, a.startHome, a.endHome, a.startMs, a.endMs, a.km),
        listOf(b.id, b.startKm, b.endKm, b.dated, b.open, b.guess, b.startHome, b.endHome, b.startMs, b.endMs, b.km),
    )
}
