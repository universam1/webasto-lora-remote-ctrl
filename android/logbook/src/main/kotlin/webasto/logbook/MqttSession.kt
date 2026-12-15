package webasto.logbook

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

class MqttException(message: String) : Exception(message)

// The few MQTT 3.1.1 packets a short publish job needs: CONNECT, PUBLISH with QoS 0 or 1 and retain, DISCONNECT. The
// caller owns the socket (TLS, timeouts) and passes its streams. No will, no subscription, no keep-alive pings.
class MqttSession(input: InputStream, private val out: OutputStream) : AutoCloseable {
    private val inp = DataInputStream(input)
    private var packetId = 0

    fun connect(clientId: String, user: String?, password: String?, keepAliveS: Int = 30) {
        val body = ByteArrayOutputStream()
        body.writeString("MQTT")
        body.write(4)
        var flags = 0x02  // clean session
        if (!user.isNullOrEmpty()) flags = flags or 0x80 or (if (password.isNullOrEmpty()) 0 else 0x40)
        body.write(flags)
        body.write(keepAliveS shr 8)
        body.write(keepAliveS and 0xFF)
        body.writeString(clientId)
        if (!user.isNullOrEmpty()) {
            body.writeString(user)
            if (!password.isNullOrEmpty()) body.writeString(password)
        }
        send(0x10, body.toByteArray())
        val (type, payload) = read()
        if (type != 0x20 || payload.size != 2) throw MqttException("no CONNACK")
        if (payload[1].toInt() != 0) throw MqttException(connackText(payload[1].toInt() and 0xFF))
    }

    // QoS 1 waits for the PUBACK of this packet.
    fun publish(topic: String, payload: ByteArray, retain: Boolean = false, qos1: Boolean = true) {
        val body = ByteArrayOutputStream()
        body.writeString(topic)
        var id = 0
        if (qos1) {
            id = nextId()
            body.write(id shr 8)
            body.write(id and 0xFF)
        }
        body.write(payload)
        send(0x30 or (if (qos1) 0x02 else 0) or (if (retain) 0x01 else 0), body.toByteArray())
        if (qos1) {
            val (type, p) = read()
            if (type != 0x40 || p.size != 2) throw MqttException("no PUBACK")
            if (((p[0].toInt() and 0xFF) shl 8 or (p[1].toInt() and 0xFF)) != id) throw MqttException("wrong PUBACK id")
        }
    }

    fun disconnect() = send(0xE0, ByteArray(0))

    override fun close() {
        runCatching { disconnect() }
    }

    private fun nextId(): Int {
        packetId = packetId % 0xFFFF + 1
        return packetId
    }

    private fun send(header: Int, body: ByteArray) {
        val o = ByteArrayOutputStream()
        o.write(header)
        var n = body.size
        do {
            var b = n and 0x7F
            n = n ushr 7
            if (n > 0) b = b or 0x80
            o.write(b)
        } while (n > 0)
        o.write(body)
        out.write(o.toByteArray())
        out.flush()
    }

    // Returns the packet type (high nibble of the header, shifted back) and the body.
    private fun read(): Pair<Int, ByteArray> {
        try {
            val header = inp.readUnsignedByte()
            var len = 0
            var shift = 0
            while (true) {
                val b = inp.readUnsignedByte()
                len = len or ((b and 0x7F) shl shift)
                if (b and 0x80 == 0) break
                shift += 7
                if (shift > 21) throw MqttException("bad length")
            }
            if (len > 4096) throw MqttException("packet too large")
            val body = ByteArray(len)
            inp.readFully(body)
            return (header and 0xF0) to body
        } catch (e: EOFException) {
            throw MqttException("connection closed")
        }
    }

    private fun ByteArrayOutputStream.writeString(s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        write(b.size shr 8)
        write(b.size and 0xFF)
        write(b)
    }

    private fun connackText(rc: Int) = when (rc) {
        1 -> "MQTT: protocol version refused"
        2 -> "MQTT: client id refused"
        3 -> "MQTT: broker unavailable"
        4 -> "MQTT: bad user or password"
        5 -> "MQTT: not authorized"
        else -> "MQTT: refused ($rc)"
    }
}

// One status to the topics of the receiver, retained, so Home Assistant has the last values after its own restart.
object MqttRelay {
    fun publishStatus(session: MqttSession, base: String, s: webasto.protocol.Status) {
        val b = base.trim().trimEnd('/')
        fun put(topic: String, v: String) = session.publish("$b/$topic", v.toByteArray(Charsets.UTF_8), retain = true)
        put("state", StateJson.state(s))
        put("mode/state", StateJson.mode(s))
        StateJson.temperature(s)?.let { put("temperature/state", it) }
        StateJson.power(s)?.let { put("power/state", it) }
    }
}
