package webasto.logbook

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MqttSessionTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private fun session(reply: ByteArray, out: ByteArrayOutputStream = ByteArrayOutputStream()) =
        MqttSession(ByteArrayInputStream(reply), out) to out

    @Test
    fun connectWithCredentials() {
        val (s, out) = session(bytes(0x20, 0x02, 0x00, 0x00))
        s.connect("cid", "u", "p", 30)
        val want = bytes(
            0x10, 0x1A, 0x00, 0x04, 'M'.code, 'Q'.code, 'T'.code, 'T'.code, 0x04, 0xC2, 0x00, 0x1E,
            0x00, 0x03, 'c'.code, 'i'.code, 'd'.code, 0x00, 0x01, 'u'.code, 0x00, 0x01, 'p'.code,
        )
        // remaining length: 10 header bytes + 5 client id + 3 user + 3 password = 21 -> 0x15
        want[1] = 0x15
        assertContentEquals(want, out.toByteArray())
    }

    @Test
    fun connectWithoutCredentials() {
        val (s, out) = session(bytes(0x20, 0x02, 0x00, 0x00))
        s.connect("c", null, null)
        assertEquals(0x02, out.toByteArray()[9].toInt())
    }

    @Test
    fun refusedConnect() {
        val (s, _) = session(bytes(0x20, 0x02, 0x00, 0x05))
        assertEquals("MQTT: not authorized", assertFailsWith<MqttException> { s.connect("c", "u", "p") }.message)
    }

    @Test
    fun retainedQos1PublishWaitsForTheAck() {
        val (s, out) = session(bytes(0x40, 0x02, 0x00, 0x01))
        s.publish("a/b", "hi".toByteArray(), retain = true)
        assertContentEquals(bytes(0x33, 0x09, 0x00, 0x03, 'a'.code, '/'.code, 'b'.code, 0x00, 0x01, 'h'.code, 'i'.code), out.toByteArray())
    }

    @Test
    fun wrongAckIdFails() {
        val (s, _) = session(bytes(0x40, 0x02, 0x00, 0x09))
        assertFailsWith<MqttException> { s.publish("t", ByteArray(0)) }
    }

    @Test
    fun missingAckFails() {
        val (s, _) = session(ByteArray(0))
        assertEquals("connection closed", assertFailsWith<MqttException> { s.publish("t", ByteArray(0)) }.message)
    }

    @Test
    fun longPayloadUsesAMultiByteLength() {
        val (s, out) = session(ByteArray(0))
        s.publish("t", ByteArray(200), qos1 = false)
        val b = out.toByteArray()
        assertEquals(0x30, b[0].toInt())
        // remaining = 2 + 1 + 200 = 203 -> 0xCB 0x01
        assertEquals(0xCB, b[1].toInt() and 0xFF)
        assertEquals(0x01, b[2].toInt())
        assertEquals(3 + 203, b.size)
    }

    @Test
    fun closeSendsDisconnect() {
        val (s, out) = session(ByteArray(0))
        s.close()
        assertContentEquals(bytes(0xE0, 0x00), out.toByteArray())
    }

    @Test
    fun statusGoesToTheFourTopics() {
        val ack = ByteArrayOutputStream()
        for (id in 1..4) ack.write(bytes(0x40, 0x02, 0x00, id))
        val (s, out) = session(ack.toByteArray())
        MqttRelay.publishStatus(s, "webasto/receiver/", StateJsonTest.status())
        val text = String(out.toByteArray(), Charsets.ISO_8859_1)
        for (t in listOf("webasto/receiver/state", "webasto/receiver/mode/state", "webasto/receiver/temperature/state", "webasto/receiver/power/state")) {
            assertTrue(text.contains(t), t)
        }
    }
}
