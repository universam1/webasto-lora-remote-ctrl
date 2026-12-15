package dev.webasto.app

import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import webasto.logbook.MqttRelay
import webasto.logbook.MqttSession
import webasto.protocol.Status

// What happens after the BLE part of a visit: the status goes to MQTT, finished journeys go to Nextcloud. The two are
// independent; a failure of one never stops the other, and nothing is retried inside the visit.
class UplinkRunner(
    private val cfg: UplinkConfig,
    private val store: UploadStore,
    private val clockMs: () -> Long,
    private val relay: (MqttConfig, Status) -> Unit = ::mqttRelay,
    private val sink: (NextcloudConfig) -> JourneySink = { NextcloudSink(it) },
    private val log: (String) -> Unit = {},
) {
    // The text for the visit message; empty when nothing is configured or there was nothing to send.
    fun run(receiver: String, status: Status?): String {
        val parts = mutableListOf<String>()
        val mqtt = cfg.mqtt
        if (mqtt != null && status != null) {
            parts.add(
                try {
                    relay(mqtt, status)
                    Texts.MQTT_OK
                } catch (e: Exception) {
                    log("MQTT_FAIL ${e.javaClass.simpleName}: ${e.message}")
                    Texts.mqttFailed(e.message ?: e.javaClass.simpleName)
                },
            )
        }
        val nc = cfg.nextcloud
        if (nc != null) {
            val r = JourneyUploader(store, sink(nc), clockMs).run(receiver)
            if (r.error != null) {
                log("NEXTCLOUD_FAIL ${r.error}")
                parts.add(Texts.nextcloudFailed(r.sent, r.pending, r.error))
            } else if (r.sent > 0) {
                parts.add(Texts.nextcloudSent(r.sent))
            }
        }
        return parts.joinToString("; ")
    }

    companion object {
        private const val TIMEOUT_MS = 8_000

        fun mqttRelay(c: MqttConfig, s: Status) {
            val plain = Socket()
            try {
                plain.connect(InetSocketAddress(c.host, c.port), TIMEOUT_MS)
                plain.soTimeout = TIMEOUT_MS
                val socket: Socket = if (c.tls) {
                    (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(plain, c.host, c.port, true).also {
                        val ssl = it as SSLSocket
                        ssl.sslParameters = ssl.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                        ssl.startHandshake()
                    }
                } else plain
                MqttSession(socket.getInputStream(), socket.getOutputStream()).use { m ->
                    m.connect("webasto-app-" + UUID.randomUUID().toString().take(8), c.user, c.password)
                    MqttRelay.publishStatus(m, c.topicBase, s)
                }
            } finally {
                runCatching { plain.close() }
            }
        }
    }
}
