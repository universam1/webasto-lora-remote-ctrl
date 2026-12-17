package dev.webasto.app

import android.content.Context
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

// Nextcloud Login Flow v2: the app asks the server for a login page, the user signs in in the browser (password or
// passkey) and the app polls until the server hands out a new app password. Only https is accepted, because the poll
// answer carries the password. The server address stays the one the user typed.

enum class LoginFail { URL, UNSUPPORTED, ANSWER, NETWORK, TIMEOUT, BROWSER, CHANGED }

class LoginException(val kind: LoginFail, message: String) : Exception(message)

class LoginReply(val code: Int, val body: String)

fun interface LoginHttp {
    // POST of a form body, no redirects. IOException for a network error or a call that was cancelled.
    fun post(url: String, form: String, call: HttpCall): LoginReply
}

object UrlLoginHttp : LoginHttp {
    private const val MAX_BODY = 64 * 1024

    override fun post(url: String, form: String, call: HttpCall): LoginReply {
        if (!url.startsWith("https://")) throw IOException("no https")
        val c = URL(url).openConnection() as HttpURLConnection
        call.onCancel { c.disconnect() }
        try {
            c.instanceFollowRedirects = false
            c.connectTimeout = 10_000
            c.readTimeout = 15_000
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            // Nextcloud lists the new app password under this name.
            c.setRequestProperty("User-Agent", "Webasto Fahrtenbuch")
            c.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = stream?.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(4096)
                while (true) {
                    if (call.cancelled) throw IOException("cancelled")
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_BODY) throw IOException("too large")
                }
                out.toString(Charsets.UTF_8.name())
            }.orEmpty()
            return LoginReply(code, text)
        } finally {
            c.disconnect()
        }
    }
}

class LoginStart(val loginUrl: String, val pollUrl: String, val token: String)

// No toString on purpose: the password must not end up in a log line.
class LoginResult(val user: String, val appPassword: String)

object LoginFlowV2 {
    const val PATH = "/index.php/login/v2"

    // The instance root from what the user typed, or null when it is not an https address.
    fun root(url: String): String? {
        val u = url.trim().trimEnd('/')
        if (!u.startsWith("https://") || u.length <= "https://".length || u.any { it.isWhitespace() }) return null
        return u
    }

    // Throws LoginException(ANSWER); the message never holds the body.
    fun parseStart(body: String): LoginStart {
        try {
            val o = JSONObject(body)
            val poll = o.getJSONObject("poll")
            val start = LoginStart(o.getString("login"), poll.getString("endpoint"), poll.getString("token"))
            if (start.token.isEmpty()) throw LoginException(LoginFail.ANSWER, "empty token")
            if (!start.loginUrl.startsWith("https://") || !start.pollUrl.startsWith("https://")) throw LoginException(LoginFail.ANSWER, "address is not https, check overwriteprotocol of the server")
            return start
        } catch (e: org.json.JSONException) {
            throw LoginException(LoginFail.ANSWER, "no login data")
        }
    }

    fun parseResult(body: String): LoginResult {
        try {
            val o = JSONObject(body)
            val user = o.getString("loginName")
            val password = o.getString("appPassword")
            if (user.isEmpty() || password.isEmpty()) throw LoginException(LoginFail.ANSWER, "empty credentials")
            return LoginResult(user, password)
        } catch (e: org.json.JSONException) {
            throw LoginException(LoginFail.ANSWER, "no credentials")
        }
    }
}

enum class LoginRun { IDLE, STARTING, WAITING, DONE, FAILED }

// openUrl is the login page while the flow waits. The new password is not part of the state: consume() hands it over once.
class LoginState(
    val run: LoginRun = LoginRun.IDLE,
    val message: Phrase? = null,
    val tone: Tone = Tone.NEUTRAL,
    val openUrl: String? = null,
) {
    val busy: Boolean get() = run == LoginRun.STARTING || run == LoginRun.WAITING
}

class NextcloudLogin(
    private val scope: CoroutineScope,
    private val http: LoginHttp,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val pollMs: Long = POLL_MS,
    private val deadlineMs: Long = DEADLINE_MS,
    private val maxErrors: Int = MAX_ERRORS,
    private val log: (String) -> Unit = {},
) {
    private val _state = MutableStateFlow(LoginState())
    val state: StateFlow<LoginState> get() = _state
    @Volatile private var job: Job? = null
    @Volatile private var result: LoginResult? = null
    @Volatile private var resultRoot: String? = null
    @Volatile private var resultAt = 0L

    // Starts the flow for the address typed by the user; open gets the login page once the server has named it and
    // returns false when no browser could be started.
    @Synchronized
    fun start(address: String, open: (String) -> Boolean) {
        if (_state.value.busy) return
        result = null
        val root = LoginFlowV2.root(address)
        if (root == null) { fail(LoginException(LoginFail.URL, "not an https address")); return }
        _state.value = LoginState(LoginRun.STARTING, phrase(R.string.nclogin_starting))
        log("nextcloud login: started")
        job = scope.launch {
            try {
                val reply = request("$root${LoginFlowV2.PATH}", "", START_DEADLINE_MS)
                if (reply.code != 200) throw LoginException(LoginFail.UNSUPPORTED, "HTTP ${reply.code}")
                val start = LoginFlowV2.parseStart(reply.body)
                _state.value = LoginState(LoginRun.WAITING, phrase(R.string.nclogin_waiting), openUrl = start.loginUrl)
                if (!open(start.loginUrl)) throw LoginException(LoginFail.BROWSER, "no browser")
                val r = poll(start)
                currentCoroutineContext().ensureActive()
                resultRoot = root
                resultAt = System.currentTimeMillis()
                result = r
                log("nextcloud login: done")
                _state.value = LoginState(LoginRun.DONE, phrase(R.string.nclogin_done, r.user), Tone.OK)
            } catch (e: CancellationException) {
                cancelled()
                throw e
            } catch (e: Exception) {
                // A call that was disconnected by the cancel can end in any exception.
                if (!currentCoroutineContext().isActive) { cancelled(); throw CancellationException("cancelled") }
                fail(e)
            }
        }
    }

    fun cancel() { job?.cancel() }

    private fun cancelled() {
        result = null
        _state.value = LoginState(message = phrase(R.string.nclogin_cancelled))
    }

    // The new credentials, once; null when there are none. They belong to the address they were issued for: when the
    // address was changed meanwhile, or the result is older than RESULT_TTL_MS, they are dropped.
    @Synchronized
    fun consume(address: String): LoginResult? {
        val r = result ?: return null
        result = null
        if (LoginFlowV2.root(address) != resultRoot) { fail(LoginException(LoginFail.CHANGED, "address changed")); return null }
        if (System.currentTimeMillis() - resultAt > RESULT_TTL_MS) { fail(LoginException(LoginFail.TIMEOUT, "result too old")); return null }
        _state.value = LoginState(message = phrase(R.string.nclogin_done, r.user), tone = Tone.OK)
        return r
    }

    private suspend fun poll(start: LoginStart): LoginResult {
        val form = "token=" + java.net.URLEncoder.encode(start.token, "UTF-8")
        val end = System.nanoTime() + deadlineMs * 1_000_000L
        var errors = 0
        while (System.nanoTime() < end) {
            val reply = try {
                request(start.pollUrl, form, POLL_REQUEST_DEADLINE_MS)
            } catch (e: LoginException) {
                if (++errors >= maxErrors) throw e
                delay(pollMs)
                continue
            }
            when (reply.code) {
                200 -> return LoginFlowV2.parseResult(reply.body)
                404 -> errors = 0
                else -> if (++errors >= maxErrors) throw LoginException(LoginFail.NETWORK, "HTTP ${reply.code}")
            }
            delay(pollMs)
        }
        throw LoginException(LoginFail.TIMEOUT, "not confirmed in time")
    }

    // One request with a deadline that also ends a blocked read.
    private suspend fun request(url: String, form: String, deadline: Long): LoginReply = withContext(io) {
        val call = HttpCall()
        try {
            coroutineScope {
                val watch = launch(start = CoroutineStart.UNDISPATCHED) { try { delay(deadline) } finally { call.cancel() } }
                try {
                    http.post(url, form, call)
                } finally {
                    watch.cancel()
                }
            }
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            throw LoginException(LoginFail.NETWORK, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun fail(e: Exception) {
        log("nextcloud login: ${e.javaClass.simpleName}: ${e.message}")
        val kind = (e as? LoginException)?.kind
        val msg = e.message ?: ""
        val text = when (kind) {
            LoginFail.URL -> phrase(R.string.nclogin_err_url)
            LoginFail.UNSUPPORTED -> phrase(R.string.nclogin_err_unsupported, msg)
            LoginFail.ANSWER -> phrase(R.string.nclogin_err_answer, msg)
            LoginFail.TIMEOUT -> phrase(R.string.nclogin_err_timeout)
            LoginFail.BROWSER -> phrase(R.string.nclogin_err_browser)
            LoginFail.CHANGED -> phrase(R.string.nclogin_err_changed)
            LoginFail.NETWORK, null -> phrase(R.string.nclogin_err_network, msg)
        }
        _state.value = LoginState(LoginRun.FAILED, text, Tone.ERR)
    }

    companion object {
        const val POLL_MS = 2_000L
        const val DEADLINE_MS = 20 * 60_000L
        const val MAX_ERRORS = 10
        const val RESULT_TTL_MS = 10 * 60_000L
        const val START_DEADLINE_MS = 20_000L
        const val POLL_REQUEST_DEADLINE_MS = 20_000L

        @Volatile private var instance: NextcloudLogin? = null

        fun of(ctx: Context): NextcloudLogin = instance ?: synchronized(this) {
            instance ?: run {
                val app = ctx.applicationContext
                NextcloudLogin(CoroutineScope(SupervisorJob() + Dispatchers.Default), UrlLoginHttp, log = { AppLog.add(app, it) })
                    .also { instance = it }
            }
        }
    }
}
