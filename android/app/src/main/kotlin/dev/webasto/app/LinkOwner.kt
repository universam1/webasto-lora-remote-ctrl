package dev.webasto.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

// The single owner of the connections of the process: one DeviceSession per unit address, shared by the open screen and
// the visit (presence event). Each user takes a hold; the session closes when the last hold is released, so the link
// never outlives its use (a connection keeps the receiver Active, docs/power.md).
//
// Screen: connect(address) on coming to the foreground, release(address) on leaving; it connects with the back-off of
// the PWA. Visit: acquireVisit(address) runs its steps on whatever session exists and connects once without retry
// when there is none. A visit always uses the real unit; the screen gets the demo session while demo mode is on.
// The screen lets go after graceMs, so a rotation does not reconnect.
class LinkOwner(
    private val scope: CoroutineScope,
    // A real session for an address; null when it cannot be made (no key).
    private val real: (address: String) -> DeviceSession?,
    // The demo scenario while demo mode is on.
    private val demo: () -> DemoScenario? = { null },
    private val fake: (DemoScenario) -> DeviceSession = { error("no demo support") },
    private val graceMs: Long = 2000,
    private val log: (String) -> Unit = {},
) {
    private class Entry(val session: DeviceSession) {
        var screen = false
        var visits = 0
        var closing: Job? = null
    }

    private val entries = HashMap<String, Entry>()
    private val live = MutableStateFlow<Map<String, DeviceSession>>(emptyMap())

    private fun keyOf(address: String) = address.uppercase()

    private fun publish() { live.value = entries.mapValues { it.value.session } }

    private fun screenKey(address: String?): String? {
        val sc = demo()
        return if (sc != null) DEMO_PREFIX + sc.key else address?.let(::keyOf)
    }

    // The session the screen should show for a unit, null while there is none. A new object appears after the link was
    // closed and opened again, so a screen collects this with flatMapLatest instead of keeping a session.
    fun session(address: String?): Flow<DeviceSession?> = live.map { m -> screenKey(address)?.let { m[it] } }.distinctUntilChanged()

    // Screen hold on a unit; starts connecting with retry. In demo mode the address is ignored.
    // Null when there is no session to give (no key, no address).
    @Synchronized
    fun connect(address: String?): DeviceSession? {
        val sc = demo()
        val key = if (sc != null) DEMO_PREFIX + sc.key else keyOf(address ?: return null)
        dropDemoExcept(if (sc != null) key else null)
        val e = entries[key] ?: run {
            val s = (if (sc != null) fake(sc) else real(address!!)) ?: return null
            Entry(s).also { entries[key] = it; publish() }
        }
        e.closing?.cancel()
        e.closing = null
        e.screen = true
        e.session.start(retry = true)
        return e.session
    }

    // The session of the screen's hold without taking one (null if there is none).
    @Synchronized
    fun current(address: String?): DeviceSession? {
        val sc = demo()
        val key = if (sc != null) DEMO_PREFIX + sc.key else keyOf(address ?: return null)
        return entries[key]?.session
    }

    // The screen lets go. The link closes after graceMs unless a visit still needs it or the screen takes it again.
    @Synchronized
    fun release(address: String?) {
        val keys = if (address == null) entries.keys.toList() else listOf(keyOf(address), *demoKeys().toTypedArray())
        for (k in keys) {
            val e = entries[k] ?: continue
            if (!e.screen) continue
            e.screen = false
            if (e.visits == 0) scheduleClose(k, e)
        }
    }

    @Synchronized
    fun releaseAll() = release(null)

    // The visit takes a hold on the real unit. Null without a key. A session that exists keeps its settings; a new one
    // connects once, without retry.
    @Synchronized
    fun acquireVisit(address: String): DeviceSession? {
        val key = keyOf(address)
        val e = entries[key] ?: run {
            val s = real(address) ?: return null
            Entry(s).also { entries[key] = it; publish() }
        }
        e.closing?.cancel()
        e.closing = null
        e.visits++
        e.session.start(retry = false)
        return e.session
    }

    // Returns the job that completes when the link is closed (an already completed one when it stays open).
    @Synchronized
    fun releaseVisit(address: String): Job {
        val key = keyOf(address)
        val e = entries[key] ?: return doneJob()
        if (e.visits > 0) e.visits--
        if (e.visits == 0 && !e.screen) return closeNow(key, e)
        return doneJob()
    }

    // Closes every link now, for a changed key: the sessions hold the old one.
    @Synchronized
    fun resetAll() {
        for ((k, e) in entries.toList()) closeNow(k, e)
    }

    @Synchronized
    fun holds(address: String): Int = entries[keyOf(address)]?.let { (if (it.screen) 1 else 0) + it.visits } ?: 0

    private fun demoKeys() = entries.keys.filter { it.startsWith(DEMO_PREFIX) }

    private fun dropDemoExcept(keep: String?) {
        for (k in demoKeys()) if (k != keep) entries[k]?.let { closeNow(k, it) }
    }

    private fun scheduleClose(key: String, e: Entry) {
        e.closing?.cancel()
        if (graceMs <= 0) { closeNow(key, e); return }
        e.closing = scope.launch {
            delay(graceMs)
            synchronized(this@LinkOwner) {
                if (entries[key] === e && !e.screen && e.visits == 0) closeNow(key, e)
            }
        }
    }

    private fun closeNow(key: String, e: Entry): Job {
        e.closing = null
        entries.remove(key)
        publish()
        log("LINK_CLOSE $key")
        return e.session.close()
    }

    private fun doneJob(): Job = Job().also { it.complete() }

    companion object {
        const val DEMO_PREFIX = "demo:"
    }
}
