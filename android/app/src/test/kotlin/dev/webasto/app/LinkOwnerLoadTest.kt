package dev.webasto.app

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

// The key load of a session (file read, Keystore) on real threads: it must not block the caller of connect() or the lock.
@OptIn(ExperimentalCoroutinesApi::class)
class LinkOwnerLoadTest {
    private val k = ByteArray(32) { (it + 1).toByte() }
    private val address = "AA:BB:CC:DD:EE:01"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private val rx = FakeReceiver(k)

    @AfterTest
    fun tearDown() { scope.cancel() }

    @Test
    fun connectReturnsAtOnceAndTheSessionAppearsWhenTheLoadIsDone() {
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        var loadThread: Thread? = null
        val owner = LinkOwner(scope, real = {
            loadThread = Thread.currentThread()
            started.countDown()
            gate.await(5, TimeUnit.SECONDS)
            GattSession(it, rx, k, scope)
        }, graceMs = 0)

        assertNull(owner.connect(address))
        assertTrue(started.await(2, TimeUnit.SECONDS))
        assertNotSame(Thread.currentThread(), loadThread)
        // the slow load holds neither the lock nor the session dispatcher
        assertEquals(0, owner.holds("AA:BB:CC:DD:EE:02"))
        assertNull(owner.current(address))
        runBlocking { withTimeout(2000) { owner.session(address).first() } }

        gate.countDown()
        val s = runBlocking { withTimeout(5000) { owner.session(address).filterNotNull().first() } }
        assertEquals(1, owner.holds(address))
        runBlocking { withTimeout(5000) { s.awaitReady() } }
        assertSame(s, owner.connect(address), "an existing session is returned at once")
    }

    @Test
    fun aScreenThatLeavesBeforeTheLoadEndsGetsNoSession() {
        val gate = CountDownLatch(1)
        val created = CountDownLatch(1)
        val owner = LinkOwner(scope, real = {
            gate.await(5, TimeUnit.SECONDS)
            GattSession(it, rx, k, scope).also { created.countDown() }
        }, graceMs = 0)

        owner.connect(address)
        owner.release(address)
        gate.countDown()
        assertTrue(created.await(2, TimeUnit.SECONDS))
        Thread.sleep(200)
        assertNull(owner.current(address))
        assertEquals(0, rx.connects)
    }

    @Test
    fun aFailingLoadIsLoggedAndTheNextConnectTriesAgain() {
        val logged = mutableListOf<String>()
        var calls = 0
        val again = CountDownLatch(2)
        val owner = LinkOwner(scope, real = {
            calls++
            again.countDown()
            throw LinkException(Texts.BLUETOOTH_UNAVAILABLE)
        }, graceMs = 0, log = { synchronized(logged) { logged.add(it) } })

        assertNull(owner.connect(address))
        val t0 = System.currentTimeMillis()
        while (synchronized(logged) { logged.isEmpty() } && System.currentTimeMillis() - t0 < 2000) Thread.sleep(10)
        assertTrue(synchronized(logged) { logged.single().startsWith("LINK_OPEN_FAIL LinkException") })
        assertNull(owner.connect(address))
        assertTrue(again.await(2, TimeUnit.SECONDS))
        assertEquals(2, calls)
    }
}
