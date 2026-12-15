package dev.webasto.app

import webasto.logbook.Journey
import webasto.logbook.Journeys
import webasto.protocol.Trip

// One delivery target for finished journeys. push() blocks and throws on any failure; the journey then stays pending.
interface JourneySink {
    val name: String
    fun push(j: Journey)
}

interface UploadStore {
    fun trips(receiver: String): List<Trip>
    fun uploaded(receiver: String, target: String): Set<Long>
    fun markUploaded(receiver: String, target: String, journeyId: Long)
}

class UploadResult(val sent: Int, val pending: Int, val error: String?)

// Sends the final journeys that the target has not seen, oldest first, and stops at the first failure so the order
// stays intact and the next visit retries. A journey is marked only after push() returned.
private val LOCK = Any()

class JourneyUploader(
    private val store: UploadStore,
    private val sink: JourneySink,
    private val clockMs: () -> Long,
    private val gapMs: Long = Journeys.DEFAULT_GAP_MS,
) {
    // One run at a time in the process: a visit and the button must not both send the same journey.
    fun run(receiver: String): UploadResult = synchronized(LOCK) {
        val now = clockMs()
        val done = store.uploaded(receiver, sink.name)
        val todo = Journeys.finals(store.trips(receiver), now, gapMs).filter { it.id !in done }
        var sent = 0
        for (j in todo) {
            try {
                sink.push(j)
                store.markUploaded(receiver, sink.name, j.id)
            } catch (e: Exception) {
                return UploadResult(sent, todo.size - sent, e.message ?: e.javaClass.simpleName)
            }
            sent++
        }
        return UploadResult(sent, 0, null)
    }
}

// First setup of a target that already holds the old journeys: mark the final ones as delivered without sending them.
fun markAllSent(store: UploadStore, target: String, receiver: String, nowMs: Long, gapMs: Long = Journeys.DEFAULT_GAP_MS): Int {
    val done = store.uploaded(receiver, target)
    val todo = Journeys.finals(store.trips(receiver), nowMs, gapMs).filter { it.id !in done }
    todo.forEach { store.markUploaded(receiver, target, it.id) }
    return todo.size
}

class RoomUploadStore(private val dao: LogDao) : UploadStore {
    override fun trips(receiver: String) = dao.trips(receiver).map { it.toTrip() }
    override fun uploaded(receiver: String, target: String) = dao.uploaded(receiver, target).toSet()
    override fun markUploaded(receiver: String, target: String, journeyId: Long) = dao.markUploaded(UploadEntity(receiver, target, journeyId))
}
