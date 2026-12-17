package dev.webasto.app

import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

class AppUpdateTest {
    private val apk = ByteArray(3000) { (it * 7).toByte() }
    private val sum = OtaRelease.sha256(apk)
    private val own = ApkInfo("dev.webasto.app", 2024000, setOf("aa"))

    private fun releaseJson(tag: String = "v2.25.0", withApk: Boolean = true, withSums: Boolean = true): String {
        val a = mutableListOf<String>()
        if (withApk) a.add("""{"name":"webasto-app.apk","browser_download_url":"https://example.org/webasto-app.apk"}""")
        if (withSums) a.add("""{"name":"SHA256SUMS-app","browser_download_url":"https://example.org/SHA256SUMS-app"}""")
        return """{"tag_name":"$tag","assets":[${a.joinToString(",")}]}"""
    }

    private class FakeHttp(val files: Map<String, ByteArray>) : Http {
        override fun get(url: String, accept: String, maxBytes: Int, call: HttpCall): ByteArray {
            val b = files[url] ?: throw IOException("HTTP 404")
            if (b.size > maxBytes) throw IOException("too large")
            return b
        }
    }

    private class FakeDownload(val body: ByteArray) : Download {
        var calls = 0
        override fun to(url: String, file: File, maxBytes: Long, call: HttpCall, progress: (Long) -> Unit) {
            calls++
            file.writeBytes(body)
            progress(body.size.toLong())
        }
    }

    private class FakeInspector(val archive: ApkInfo?, val installed: ApkInfo) : ApkInspector {
        override fun archive(file: File) = archive
        override fun installed() = installed
    }

    private class FakeInstaller : ApkInstaller {
        val installed = mutableListOf<File>()
        override fun install(file: File, sha256: String) { installed.add(file) }
    }

    private fun updater(
        release: String = releaseJson(), sums: String = "$sum  webasto-app.apk\n", download: Download = FakeDownload(apk),
        archive: ApkInfo? = ApkInfo("dev.webasto.app", 2025000, setOf("aa")), installer: ApkInstaller = FakeInstaller(), dir: File,
    ) = AppUpdater(
        CoroutineScope(Dispatchers.Unconfined),
        FakeHttp(mapOf(OtaRelease.LATEST_URL to release.toByteArray(), "https://example.org/SHA256SUMS-app" to sums.toByteArray())),
        download, FakeInspector(archive, own), installer, dir, "2.24.0",
    )

    private fun tmp() = java.nio.file.Files.createTempDirectory("appupdate").toFile()

    @Test
    fun sumFileParsing() {
        assertEquals(sum, AppRelease.sumOf("$sum  webasto-app.apk\n", "webasto-app.apk"))
        assertEquals(sum, AppRelease.sumOf("${sum.uppercase()} *webasto-app.apk", "webasto-app.apk"))
        assertNull(AppRelease.sumOf("$sum  other.apk", "webasto-app.apk"))
        assertNull(AppRelease.sumOf("abc  webasto-app.apk", "webasto-app.apk"))
    }

    @Test
    fun latestReadsTagUrlAndHash() = runBlocking {
        val o = updater(dir = tmp()).latest()
        assertEquals("2.25.0", o.version)
        assertEquals("https://example.org/webasto-app.apk", o.apkUrl)
        assertEquals(sum, o.sha256)
    }

    @Test
    fun latestRefusesAReleaseWithoutApkOrHash() = runBlocking {
        assertEquals(AppFail.NO_APK, assertFailsWith<AppUpdateException> { updater(release = releaseJson(withApk = false), dir = tmp()).latest() }.kind)
        assertEquals(AppFail.NO_APK, assertFailsWith<AppUpdateException> { updater(release = releaseJson(withSums = false), dir = tmp()).latest() }.kind)
        assertEquals(AppFail.BAD_RELEASE, assertFailsWith<AppUpdateException> { updater(sums = "nothing", dir = tmp()).latest() }.kind)
        assertEquals(AppFail.BAD_RELEASE, assertFailsWith<AppUpdateException> { updater(release = releaseJson("nightly"), dir = tmp()).latest() }.kind)
        Unit
    }

    @Test
    fun prepareLoadsChecksAndKeepsTheFile() = runBlocking {
        val d = FakeDownload(apk)
        val dir = tmp()
        val u = updater(download = d, dir = dir)
        val file = u.prepare(u.latest())
        assertTrue(file.isFile)
        assertEquals(1, d.calls)
        // A second call uses the cached file.
        u.prepare(u.latest())
        assertEquals(1, d.calls)
    }

    @Test
    fun prepareRejectsAWrongHash() = runBlocking {
        val dir = tmp()
        val u = updater(download = FakeDownload(apk.copyOf().also { it[0] = 1 }), dir = dir)
        assertEquals(AppFail.BAD_FILE, assertFailsWith<AppUpdateException> { u.prepare(u.latest()) }.kind)
        assertFalse(File(dir, "webasto-app-2.25.0.apk").exists())
    }

    @Test
    fun prepareRejectsOtherPackageOlderVersionAndOtherSigner() = runBlocking {
        suspend fun kind(a: ApkInfo?): AppFail {
            val u = updater(archive = a, dir = tmp())
            return assertFailsWith<AppUpdateException> { u.prepare(u.latest()) }.kind
        }
        assertEquals(AppFail.WRONG_PACKAGE, kind(ApkInfo("other.app", 2025000, setOf("aa"))))
        assertEquals(AppFail.NOT_NEWER, kind(ApkInfo("dev.webasto.app", 2024000, setOf("aa"))))
        assertEquals(AppFail.SIGNATURE, kind(ApkInfo("dev.webasto.app", 2025000, setOf("bb"))))
        assertEquals(AppFail.SIGNATURE, kind(ApkInfo("dev.webasto.app", 2025000, emptySet())))
        assertEquals(AppFail.BAD_FILE, kind(null))
    }

    @Test
    fun aDownloadErrorIsANetworkFailureAndLeavesNoFile() = runBlocking {
        val dir = tmp()
        val failing = Download { _, f, _, _, _ -> f.writeBytes(byteArrayOf(1)); throw IOException("reset") }
        val u = updater(download = failing, dir = dir)
        assertEquals(AppFail.NETWORK, assertFailsWith<AppUpdateException> { u.prepare(u.latest()) }.kind)
        assertFalse(File(dir, "webasto-app-2.25.0.apk").exists())
    }

    @Test
    fun checkAndInstallRunThroughTheStateAndTheInstaller() {
        val inst = FakeInstaller()
        val u = updater(installer = inst, dir = tmp())
        u.check()
        waitFor { u.state.value.latest != null }
        assertEquals("2.25.0", u.state.value.latest)
        u.install()
        waitFor { inst.installed.isNotEmpty() }
        assertEquals(AppRun.INSTALLING, u.state.value.run)
    }

    @Test
    fun noUpdateWhenTheReleaseIsNotNewer() {
        val u = updater(release = releaseJson("v2.24.0"), dir = tmp())
        u.check()
        waitFor { u.state.value.message != null && u.state.value.run == AppRun.IDLE }
        assertNull(u.state.value.latest)
        assertEquals(Tone.OK, u.state.value.tone)
    }

    @Test
    fun missingInstallPermissionIsShownWithItsButton() {
        val u = updater(installer = ApkInstaller { _, _ -> throw AppUpdateException(AppFail.NEED_PERMISSION, "x") }, dir = tmp())
        u.check()
        waitFor { u.state.value.latest != null }
        u.install()
        waitFor { u.state.value.run == AppRun.FAILED }
        assertTrue(u.state.value.needsPermission)
    }

    private fun waitFor(cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 5000
        while (!cond() && System.currentTimeMillis() < end) Thread.sleep(10)
        assertTrue(cond(), "condition not reached")
    }

    @Test
    fun aRejectedFileIsDeleted() = runBlocking {
        val dir = tmp()
        val u = updater(archive = ApkInfo("dev.webasto.app", 2025000, setOf("bb")), dir = dir)
        assertEquals(AppFail.SIGNATURE, assertFailsWith<AppUpdateException> { u.prepare(u.latest()) }.kind)
        assertFalse(File(dir, "webasto-app-2.25.0.apk").exists())
    }

    @Test
    fun cancelDuringTheDownloadEndsIdleAndLeavesNoFile() {
        val dir = tmp()
        val started = java.util.concurrent.CountDownLatch(1)
        val stalled = Download { _, f, _, call, _ ->
            f.writeBytes(byteArrayOf(1))
            val gone = java.util.concurrent.CountDownLatch(1)
            call.onCancel { gone.countDown() }
            started.countDown()
            gone.await()
            throw IOException("cancelled")
        }
        val u = updater(download = stalled, dir = dir)
        u.check()
        waitFor { u.state.value.latest != null }
        u.install()
        assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue(u.state.value.cancellable)
        u.cancel()
        waitFor { u.state.value.run == AppRun.IDLE && u.state.value.message != null }
        assertFalse(u.state.value.busy)
        assertEquals("2.25.0", u.state.value.latest)
        assertFalse(File(dir, "webasto-app-2.25.0.apk").exists())
    }

    @Test
    fun noPermissionStopsBeforeTheDownload() {
        val d = FakeDownload(apk)
        val u = updater(download = d, installer = object : ApkInstaller {
            override fun install(file: File, sha256: String) = Unit
            override fun canInstall() = false
        }, dir = tmp())
        u.check()
        waitFor { u.state.value.latest != null }
        u.install()
        waitFor { u.state.value.run == AppRun.FAILED }
        assertTrue(u.state.value.needsPermission)
        assertEquals(0, d.calls)
    }

    @Test
    fun installResultClearsOrReportsTheInstallingState() {
        val u = updater(dir = tmp())
        u.check()
        waitFor { u.state.value.latest != null }
        u.install()
        waitFor { u.state.value.run == AppRun.INSTALLING }
        assertFalse(u.state.value.busy)
        u.installResult(false, "declined")
        assertEquals(AppRun.FAILED, u.state.value.run)
        assertEquals(Tone.ERR, u.state.value.tone)
        u.installResult(true, null)
        assertEquals(AppRun.IDLE, u.state.value.run)
    }
}
