package dev.webasto.app

import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// The real sockets against a local stand-in for the broker and for Nextcloud (plain, no TLS).
class UplinkNetworkTest {
    private fun DataInputStream.packet(): Pair<Int, ByteArray> {
        val header = readUnsignedByte()
        var len = 0
        var shift = 0
        while (true) {
            val b = readUnsignedByte()
            len = len or ((b and 0x7F) shl shift)
            if (b and 0x80 == 0) break
            shift += 7
        }
        return header to ByteArray(len).also { readFully(it) }
    }

    @Test
    fun mqttRelayPublishesRetainedTopicsOverARealSocket() {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val topics = mutableListOf<String>()
        var retained = true
        var connect = ByteArray(0)
        val t = thread {
            server.accept().use { s ->
                val i = DataInputStream(s.getInputStream())
                val o = s.getOutputStream()
                connect = i.packet().second
                o.write(byteArrayOf(0x20, 0x02, 0x00, 0x00))
                while (true) {
                    val (h, body) = i.packet()
                    if (h == 0xE0) break
                    if (h and 0xF1 != 0x31) retained = false
                    val n = (body[0].toInt() shl 8) or (body[1].toInt() and 0xFF)
                    topics.add(String(body, 2, n))
                    o.write(byteArrayOf(0x40, 0x02, body[2 + n], body[3 + n]))
                    o.flush()
                }
            }
        }
        UplinkRunner.mqttRelay(MqttConfig("127.0.0.1", server.localPort, false, "user", "pw", "webasto/receiver"), status(1, true))
        t.join(5_000)
        server.close()
        // The test Status has an unknown heater phase, so there is no power topic; its zero bytes give a coolant of 0.0.
        assertEquals(listOf("webasto/receiver/state", "webasto/receiver/mode/state", "webasto/receiver/temperature/state"), topics)
        assertTrue(retained)
        assertTrue(String(connect, Charsets.ISO_8859_1).contains("webasto-app-"))
    }

    // One request on a loopback socket; returns the head lines and the body after sending the answer.
    private fun serveOnce(server: ServerSocket, status: String, result: MutableList<String>) = thread {
        server.accept().use { s ->
            val inp = s.getInputStream()
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) head.append(inp.read().toChar())
            val len = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
            val body = ByteArray(len).also { DataInputStream(inp).readFully(it) }
            result.add(head.toString())
            result.add(String(body, Charsets.UTF_8))
            s.getOutputStream().write("HTTP/1.1 $status\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}".toByteArray())
        }
    }

    @Test
    fun nextcloudPostReachesTheServerWithHeadersAndBody() {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val got = mutableListOf<String>()
        val t = serveOnce(server, "200 OK", got)
        val t0 = 1_700_000_000_000L
        val cfg = NextcloudConfig("http://127.0.0.1:${server.localPort}/", "u", "pw", 7)
        NextcloudSink(cfg, columns = { _, _ -> (1L..9L).toList() }).push(webasto.logbook.Journey(t0, t0 + 600_000, 10, 20, 10, true, false, 1))
        t.join(5_000)
        server.close()
        val head = got[0]
        assertTrue(head.startsWith("POST /index.php/apps/tables/api/1/tables/7/rows HTTP/1.1"), head)
        assertTrue(head.contains("Authorization: Basic dTpwdw=="), head)
        assertTrue(head.contains("OCS-APIRequest: true"), head)
        assertTrue(got[1].contains("\"1\":1700000000") && got[1].contains("\"6\":10"), got[1])
    }

    @Test
    fun nextcloudErrorStatusIsReported() {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val t = serveOnce(server, "401 Unauthorized", mutableListOf())
        val sink = NextcloudSink(NextcloudConfig("http://127.0.0.1:${server.localPort}", "u", "bad", 1), columns = { _, _ -> (1L..9L).toList() })
        val e = runCatching { sink.push(webasto.logbook.Journey(0, 60_000, null, null, null, false, false, 1)) }.exceptionOrNull()
        t.join(5_000)
        server.close()
        assertTrue(e?.message.orEmpty().startsWith(Texts.nextcloudHttp(401)), e?.message)
    }
}
