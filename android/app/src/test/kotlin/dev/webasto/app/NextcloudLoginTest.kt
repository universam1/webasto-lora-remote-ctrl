package dev.webasto.app

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

class NextcloudLoginTest {
    private val startJson = """{"poll":{"token":"tok123","endpoint":"https://cloud.example.org/login/v2/poll"},"login":"https://cloud.example.org/login/v2/flow/abc"}"""
    private val resultJson = """{"server":"https://cloud.example.org","loginName":"fahrer","appPassword":"s3cr3t-pw"}"""

    // Answers by URL; the poll answers come from a list, the last one repeats.
    private class FakeHttp(val start: LoginReply, val polls: List<() -> LoginReply>) : LoginHttp {
        val calls = CopyOnWriteArrayList<Pair<String, String>>()
        private var n = 0
        override fun post(url: String, form: String, call: HttpCall): LoginReply {
            calls.add(url to form)
            if (url.endsWith("/index.php/login/v2")) return start
            val i = minOf(n++, polls.size - 1)
            return polls[i]()
        }
    }

    private fun login(http: LoginHttp, deadlineMs: Long = 5_000, maxErrors: Int = 3, logs: MutableList<String> = mutableListOf()) =
        NextcloudLogin(CoroutineScope(Dispatchers.Default), http, Dispatchers.Default, pollMs = 1, deadlineMs = deadlineMs, maxErrors = maxErrors, log = { logs.add(it) })

    private fun waitFor(cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 5000
        while (!cond() && System.currentTimeMillis() < end) Thread.sleep(5)
        assertTrue(cond(), "condition not reached")
    }

    private fun id(p: Phrase?) = (p as? Phrase.Res)?.id

    @Test
    fun rootAcceptsOnlyHttps() {
        assertEquals("https://cloud.example.org", LoginFlowV2.root(" https://cloud.example.org/ "))
        assertEquals("https://example.org/nextcloud", LoginFlowV2.root("https://example.org/nextcloud/"))
        assertNull(LoginFlowV2.root("http://cloud.example.org"))
        assertNull(LoginFlowV2.root("cloud.example.org"))
        assertNull(LoginFlowV2.root("https://"))
        assertNull(LoginFlowV2.root("https://cloud example.org"))
        assertNull(LoginFlowV2.root(""))
    }

    @Test
    fun startAnswerIsParsedAndChecked() {
        val s = LoginFlowV2.parseStart(startJson)
        assertEquals("tok123", s.token)
        assertEquals("https://cloud.example.org/login/v2/poll", s.pollUrl)
        assertEquals("https://cloud.example.org/login/v2/flow/abc", s.loginUrl)
        assertFailsWith<LoginException> { LoginFlowV2.parseStart("not json") }
        assertFailsWith<LoginException> { LoginFlowV2.parseStart("""{"poll":{"token":"","endpoint":"https://x/p"},"login":"https://x/l"}""") }
        assertFailsWith<LoginException> { LoginFlowV2.parseStart(startJson.replace("https://cloud.example.org/login/v2/poll", "http://cloud.example.org/login/v2/poll")) }
        assertFailsWith<LoginException> { LoginFlowV2.parseStart(startJson.replace("https://cloud.example.org/login/v2/flow/abc", "javascript:alert(1)")) }
    }

    @Test
    fun parseErrorNeverHoldsTheBody() {
        val e = assertFailsWith<LoginException> { LoginFlowV2.parseResult("""{"loginName":"fahrer","appPassword":""}""") }
        assertTrue(!e.message!!.contains("fahrer"))
        assertFailsWith<LoginException> { LoginFlowV2.parseResult("""{"server":"x"}""") }
        val r = LoginFlowV2.parseResult(resultJson)
        assertEquals("fahrer", r.user)
        assertEquals("s3cr3t-pw", r.appPassword)
    }

    @Test
    fun flowPollsUntilTheUserConfirmed() {
        val http = FakeHttp(LoginReply(200, startJson), listOf({ LoginReply(404, "") }, { LoginReply(404, "") }, { LoginReply(200, resultJson) }))
        val opened = mutableListOf<String>()
        val l = login(http)
        l.start("https://cloud.example.org/") { opened.add(it) }
        waitFor { l.state.value.run == LoginRun.DONE }
        assertEquals(listOf("https://cloud.example.org/login/v2/flow/abc"), opened)
        assertEquals("https://cloud.example.org/index.php/login/v2", http.calls.first().first)
        assertEquals("token=tok123", http.calls.last().second)
        assertEquals(4, http.calls.size)
        val r = assertNotNull(l.consume("https://cloud.example.org"))
        assertEquals("fahrer", r.user)
        assertEquals("s3cr3t-pw", r.appPassword)
        assertNull(l.consume("https://cloud.example.org"))
        assertEquals(LoginRun.IDLE, l.state.value.run)
        assertEquals(R.string.nclogin_done, id(l.state.value.message))
    }

    @Test
    fun theLogNeverHoldsThePasswordOrToken() {
        val http = FakeHttp(LoginReply(200, startJson), listOf({ LoginReply(200, resultJson) }))
        val logs = CopyOnWriteArrayList<String>()
        val l = login(http, logs = logs)
        l.start("https://cloud.example.org") { true }
        waitFor { l.state.value.run == LoginRun.DONE }
        assertTrue(logs.isNotEmpty())
        assertTrue(logs.none { it.contains("s3cr3t") || it.contains("tok123") })
    }

    @Test
    fun aChangedAddressDropsTheResult() {
        val http = FakeHttp(LoginReply(200, startJson), listOf({ LoginReply(200, resultJson) }))
        val l = login(http)
        l.start("https://cloud.example.org") { true }
        waitFor { l.state.value.run == LoginRun.DONE }
        assertNull(l.consume("https://other.example.org"))
        assertEquals(R.string.nclogin_err_changed, id(l.state.value.message))
        assertNull(l.consume("https://cloud.example.org"))
    }

    @Test
    fun noBrowserEndsTheFlow() {
        val http = FakeHttp(LoginReply(200, startJson), listOf({ LoginReply(404, "") }))
        val l = login(http)
        l.start("https://cloud.example.org") { false }
        waitFor { l.state.value.run == LoginRun.FAILED }
        assertEquals(R.string.nclogin_err_browser, id(l.state.value.message))
    }

    @Test
    fun aNotHttpsLoginAddressNamesTheServerSetting() {
        val e = assertFailsWith<LoginException> { LoginFlowV2.parseStart(startJson.replace("https://cloud.example.org/login/v2/poll", "http://cloud.example.org/login/v2/poll")) }
        assertTrue(e.message!!.contains("overwriteprotocol"))
    }

    @Test
    fun theLogOfAFailedFlowHoldsNoToken() {
        val http = FakeHttp(LoginReply(200, startJson), listOf({ LoginReply(500, "tok123 s3cr3t-pw") }))
        val logs = CopyOnWriteArrayList<String>()
        val l = login(http, maxErrors = 2, logs = logs)
        l.start("https://cloud.example.org") { true }
        waitFor { l.state.value.run == LoginRun.FAILED }
        assertTrue(logs.none { it.contains("s3cr3t") || it.contains("tok123") })
    }

    @Test
    fun anAddressWithoutHttpsFailsAtOnce() {
        val http = FakeHttp(LoginReply(200, startJson), listOf({ LoginReply(200, resultJson) }))
        val l = login(http)
        l.start("http://cloud.example.org") { true }
        assertEquals(LoginRun.FAILED, l.state.value.run)
        assertEquals(R.string.nclogin_err_url, id(l.state.value.message))
        assertTrue(http.calls.isEmpty())
    }

    @Test
    fun aServerWithoutLoginFlowIsReported() {
        val l = login(FakeHttp(LoginReply(404, "<html>"), listOf({ LoginReply(200, resultJson) })))
        l.start("https://cloud.example.org") { true }
        waitFor { l.state.value.run == LoginRun.FAILED }
        assertEquals(R.string.nclogin_err_unsupported, id(l.state.value.message))
    }

    @Test
    fun aBadStartAnswerIsReported() {
        val l = login(FakeHttp(LoginReply(200, "{}"), listOf({ LoginReply(200, resultJson) })))
        l.start("https://cloud.example.org") { true }
        waitFor { l.state.value.run == LoginRun.FAILED }
        assertEquals(R.string.nclogin_err_answer, id(l.state.value.message))
    }

    @Test
    fun aNetworkErrorAtStartIsReported() {
        val http = LoginHttp { _, _, _ -> throw IOException("unreachable") }
        val l = login(http)
        l.start("https://cloud.example.org") { true }
        waitFor { l.state.value.run == LoginRun.FAILED }
        assertEquals(R.string.nclogin_err_network, id(l.state.value.message))
    }

    @Test
    fun aFewPollErrorsAreTolerated() {
        val http = FakeHttp(
            LoginReply(200, startJson),
            listOf({ throw IOException("reset") }, { LoginReply(502, "") }, { LoginReply(200, resultJson) }),
        )
        val l = login(http, maxErrors = 3)
        l.start("https://cloud.example.org") { true }
        waitFor { l.state.value.run == LoginRun.DONE }
        assertNotNull(l.consume("https://cloud.example.org"))
    }

    @Test
    fun manyPollErrorsInARowFail() {
        val http = FakeHttp(LoginReply(200, startJson), listOf({ LoginReply(500, "") }))
        val l = login(http, maxErrors = 3)
        l.start("https://cloud.example.org") { true }
        waitFor { l.state.value.run == LoginRun.FAILED }
        assertEquals(R.string.nclogin_err_network, id(l.state.value.message))
        assertNull(l.consume("https://cloud.example.org"))
    }

    @Test
    fun notConfirmedInTimeEndsTheFlow() {
        val http = FakeHttp(LoginReply(200, startJson), listOf({ LoginReply(404, "") }))
        val l = login(http, deadlineMs = 40)
        l.start("https://cloud.example.org") { true }
        waitFor { l.state.value.run == LoginRun.FAILED }
        assertEquals(R.string.nclogin_err_timeout, id(l.state.value.message))
    }

    @Test
    fun cancelEndsTheWaitingFlowAndDropsAnyResult() {
        val http = FakeHttp(LoginReply(200, startJson), listOf({ LoginReply(404, "") }))
        val l = login(http)
        l.start("https://cloud.example.org") { true }
        waitFor { l.state.value.run == LoginRun.WAITING }
        assertEquals("https://cloud.example.org/login/v2/flow/abc", l.state.value.openUrl)
        l.cancel()
        waitFor { l.state.value.run == LoginRun.IDLE }
        assertEquals(R.string.nclogin_cancelled, id(l.state.value.message))
        assertNull(l.consume("https://cloud.example.org"))
    }

    @Test
    fun cancelReachesABlockedRequest() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val http = LoginHttp { _, _, call ->
            val done = java.util.concurrent.CountDownLatch(1)
            call.onCancel { done.countDown() }
            gate.countDown()
            done.await()
            throw IOException("cancelled")
        }
        val l = login(http)
        l.start("https://cloud.example.org") { true }
        assertTrue(gate.await(5, java.util.concurrent.TimeUnit.SECONDS))
        l.cancel()
        waitFor { l.state.value.run == LoginRun.IDLE }
        assertEquals(R.string.nclogin_cancelled, id(l.state.value.message))
    }

    @Test
    fun aSecondStartWhileRunningIsIgnored() {
        val http = FakeHttp(LoginReply(200, startJson), listOf({ LoginReply(404, "") }))
        val l = login(http)
        val opened = CopyOnWriteArrayList<String>()
        l.start("https://cloud.example.org") { opened.add(it) }
        waitFor { l.state.value.run == LoginRun.WAITING }
        l.start("https://cloud.example.org") { opened.add(it) }
        l.cancel()
        waitFor { l.state.value.run == LoginRun.IDLE }
        assertEquals(1, opened.size)
        assertEquals(1, http.calls.count { it.first.endsWith("/index.php/login/v2") })
    }
}
