package dev.webasto.app

import java.io.File
import java.io.IOException
import java.time.ZoneId
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import webasto.logbook.Journey
import webasto.protocol.Status
import webasto.protocol.Trip

class UplinkTest {
    @get:Rule val tmp = TemporaryFolder()

    private val min = 60_000L
    private val t0 = 1_700_000_000_000L

    private class Store(val trips: List<Trip>) : UploadStore {
        val done = mutableSetOf<Long>()
        override fun trips(receiver: String) = trips
        override fun uploaded(receiver: String, target: String) = done.toSet()
        override fun markUploaded(receiver: String, target: String, journeyId: Long) { done.add(journeyId) }
    }

    private class Sink(val fail: Boolean = false) : JourneySink {
        override val name = "nextcloud"
        val sent = mutableListOf<Journey>()
        override fun push(j: Journey) { if (fail) throw IOException("HTTP 500"); sent.add(j) }
    }

    private val nc = NextcloudConfig("https://nc.example/", "u", "pw", 7)
    private val mqtt = MqttConfig("broker", 8883, true, "u", "p", "webasto/receiver")
    private val trips = listOf(trip(1, t0, t0 + 10 * min), trip(2, t0 + 100 * min, t0 + 110 * min))
    private val now = { t0 + 300 * min }

    @Test
    fun nothingConfiguredSendsNothing() {
        assertEquals("", UplinkRunner(UplinkConfig.EMPTY, Store(trips), now).run("rx", status(1, true)))
    }

    @Test
    fun mqttAndNextcloudAreIndependent() {
        val sink = Sink()
        val relayed = mutableListOf<Status>()
        val text = UplinkRunner(UplinkConfig(nc, mqtt), Store(trips), now, { _, s -> relayed.add(s) }, { sink }).run("rx", status(5, true))
        assertEquals("${Texts.MQTT_OK}; ${Texts.nextcloudSent(2)}", text)
        assertEquals(1, relayed.size)
        assertEquals(2, sink.sent.size)
    }

    @Test
    fun aFailingMqttDoesNotStopNextcloud() {
        val sink = Sink()
        val text = UplinkRunner(UplinkConfig(nc, mqtt), Store(trips), now, { _, _ -> throw IOException("timeout") }, { sink }).run("rx", status(5, true))
        assertEquals("${Texts.mqttFailed("timeout")}; ${Texts.nextcloudSent(2)}", text)
    }

    @Test
    fun aFailingNextcloudKeepsTheJourneysPending() {
        val text = UplinkRunner(UplinkConfig(nc, null), Store(trips), now, sink = { Sink(fail = true) }).run("rx", null)
        assertEquals(Texts.nextcloudFailed(0, 2, "HTTP 500"), text)
    }

    @Test
    fun noStatusMeansNoMqtt() {
        var called = false
        UplinkRunner(UplinkConfig(null, mqtt), Store(trips), now, { _, _ -> called = true }).run("rx", null)
        assertEquals(false, called)
    }

    @Test
    fun markAllSentSkipsTheOldJourneys() {
        val store = Store(trips)
        assertEquals(2, markAllSent(store, "nextcloud", "rx", now()))
        val sink = Sink()
        assertEquals("", UplinkRunner(UplinkConfig(nc, null), store, now, sink = { sink }).run("rx", null))
        assertTrue(sink.sent.isEmpty())
    }

    @Test
    fun nextcloudSinkPostsTheRowWithBasicAuth() {
        var url = ""; var auth = ""; var body = ""
        val sink = NextcloudSink(nc, ZoneId.of("UTC"), { _, _ -> (1L..9L).toList() }) { u, a, b -> url = u; auth = a; body = b; 200 }
        sink.push(Journey(t0, t0 + 10 * min, 1000, 1010, 10, false, true, 1))
        assertEquals("https://nc.example/index.php/apps/tables/api/1/tables/7/rows", url)
        assertEquals("Basic dTpwdw==", auth)
        assertTrue(body.startsWith("{\"data\":{\"1\":1700000000,"), body)
    }

    @Test
    fun nextcloudSinkUsesTheColumnIdsOfTheTable() {
        var body = ""; var asked = ""
        val sink = NextcloudSink(nc, ZoneId.of("UTC"), { u, _ -> asked = u; listOf(40L, 12L, 11L, 13L, 14L, 15L, 16L, 17L, 18L, 19L) }) { _, _, b -> body = b; 200 }
        sink.push(Journey(t0, t0 + 10 * min, 1000, 1010, 10, false, true, 1))
        assertEquals("https://nc.example/index.php/apps/tables/api/1/tables/7/columns", asked)
        assertTrue(body.startsWith("{\"data\":{\"11\":1700000000,\"12\":"), body)
        assertTrue(body.contains("\"19\":\"false\""), body)
    }

    @Test
    fun nextcloudSinkNeedsNineColumns() {
        val j = Journey(t0, t0 + min, null, null, null, false, false, 1)
        val e = assertFailsWith<IOException> { NextcloudSink(nc, columns = { _, _ -> listOf(1L, 2L) }) { _, _, _ -> 200 }.push(j) }
        assertEquals(Texts.nextcloudColumns(2, 9), e.message)
    }

    @Test
    fun nextcloudSinkMapsFailures() {
        val j = Journey(t0, t0 + min, null, null, null, false, false, 1)
        assertEquals(Texts.nextcloudHttp(401), assertFailsWith<IOException> { NextcloudSink(nc, columns = { _, _ -> (1L..9L).toList() }) { _, _, _ -> 401 }.push(j) }.message)
        assertEquals("HTTP 500", assertFailsWith<IOException> { NextcloudSink(nc, columns = { _, _ -> (1L..9L).toList() }) { _, _, _ -> 500 }.push(j) }.message)
        NextcloudSink(nc, columns = { _, _ -> (1L..9L).toList() }) { _, _, _ -> 201 }.push(j)
    }

    @Test
    fun formParsing() {
        assertNotNull(ForwardingForm().toConfig())
        assertNull(ForwardingForm().toConfig()!!.nextcloud)
        assertNull(ForwardingForm().toConfig()!!.mqtt)
        assertEquals("broker.example", ForwardingForm(mqttHost = " tcp://broker.example/ ").toConfig()!!.mqtt!!.host)
        assertNull(ForwardingForm(ncUrl = "https://x").toConfig())
        assertNull(ForwardingForm(ncUrl = "ftp://x", ncUser = "u", ncPassword = "p", ncTable = "1").toConfig())
        assertNull(ForwardingForm(mqttHost = "b", mqttPort = "70000").toConfig())
        val c = ForwardingForm(ncUrl = " https://x/ ", ncUser = "u", ncPassword = " p ", ncTable = "3", mqttHost = "b", mqttBase = "").toConfig()!!
        assertEquals("https://x", c.nextcloud!!.root)
        assertEquals(" p ", c.nextcloud!!.appPassword)
        assertEquals(3, c.nextcloud!!.tableId)
        assertEquals(UplinkConfig.DEFAULT_TOPIC_BASE, c.mqtt!!.topicBase)
    }

    @Test
    fun configSurvivesTheSealedFile() {
        val wrap = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val store = UplinkStore(SealedFile(File(tmp.root, "d/uplink.cfg")) { wrap })
        assertNull(store.load().nextcloud)
        store.save(UplinkConfig(nc, mqtt))
        val back = store.load()
        assertEquals("pw", back.nextcloud!!.appPassword)
        assertEquals(7, back.nextcloud!!.tableId)
        assertEquals("p", back.mqtt!!.password)
        assertEquals(8883, back.mqtt!!.port)
        assertTrue(back.mqtt!!.tls)
        val raw = File(tmp.root, "d/uplink.cfg").readBytes()
        assertTrue(!String(raw, Charsets.ISO_8859_1).contains("pw"))
    }

    @Test
    fun sealedFileRejectsAChangedFile() {
        val wrap = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val f = File(tmp.root, "x.cfg")
        val s = SealedFile(f) { wrap }
        s.save(ByteArray(100) { 3 })
        assertContentEquals(ByteArray(100) { 3 }, s.load())
        val b = f.readBytes()
        b[b.size - 1] = (b[b.size - 1] + 1).toByte()
        f.writeBytes(b)
        assertNull(s.load())
    }
}
