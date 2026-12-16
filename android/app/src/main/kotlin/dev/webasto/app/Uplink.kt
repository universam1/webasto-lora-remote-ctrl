package dev.webasto.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Properties

// Where the phone sends data after a visit. Both targets are optional; an empty field means off.
class NextcloudConfig(val baseUrl: String, val user: String, val appPassword: String, val tableId: Long) {
    // Base URL without trailing slash, no path beyond the instance root.
    val root: String get() = baseUrl.trim().trimEnd('/')
}

class MqttConfig(
    val host: String, val port: Int, val tls: Boolean, val user: String, val password: String, val topicBase: String,
)

class UplinkConfig(val nextcloud: NextcloudConfig?, val mqtt: MqttConfig?) {
    fun toBytes(): ByteArray {
        val p = Properties()
        nextcloud?.let {
            p["nc.url"] = it.baseUrl; p["nc.user"] = it.user; p["nc.password"] = it.appPassword; p["nc.table"] = it.tableId.toString()
        }
        mqtt?.let {
            p["mqtt.host"] = it.host; p["mqtt.port"] = it.port.toString(); p["mqtt.tls"] = it.tls.toString()
            p["mqtt.user"] = it.user; p["mqtt.password"] = it.password; p["mqtt.base"] = it.topicBase
        }
        return ByteArrayOutputStream().also { p.store(it, null) }.toByteArray()
    }

    companion object {
        const val DEFAULT_TOPIC_BASE = "webasto/receiver"

        val EMPTY = UplinkConfig(null, null)

        fun fromBytes(b: ByteArray): UplinkConfig {
            val p = Properties().apply { load(ByteArrayInputStream(b)) }
            val nc = p.getProperty("nc.url")?.takeIf { it.isNotBlank() }?.let {
                val table = p.getProperty("nc.table")?.toLongOrNull() ?: return@let null
                NextcloudConfig(it, p.getProperty("nc.user", ""), p.getProperty("nc.password", ""), table)
            }
            val mqtt = p.getProperty("mqtt.host")?.takeIf { it.isNotBlank() }?.let {
                MqttConfig(
                    it, p.getProperty("mqtt.port")?.toIntOrNull() ?: 8883, p.getProperty("mqtt.tls", "true").toBoolean(),
                    p.getProperty("mqtt.user", ""), p.getProperty("mqtt.password", ""),
                    p.getProperty("mqtt.base", DEFAULT_TOPIC_BASE).ifBlank { DEFAULT_TOPIC_BASE },
                )
            }
            return UplinkConfig(nc, mqtt)
        }
    }
}

class UplinkStore(private val file: SealedFile) {
    fun load(): UplinkConfig = file.load()?.let { runCatching { UplinkConfig.fromBytes(it) }.getOrNull() } ?: UplinkConfig.EMPTY
    fun save(c: UplinkConfig) = file.save(c.toBytes())
}

// The text fields of the setup card. An empty group means the target is off; a half filled one is invalid.
data class ForwardingForm(
    val ncUrl: String = "", val ncUser: String = "", val ncPassword: String = "", val ncTable: String = "",
    val mqttHost: String = "", val mqttPort: String = "8883", val mqttTls: Boolean = true,
    val mqttUser: String = "", val mqttPassword: String = "", val mqttBase: String = UplinkConfig.DEFAULT_TOPIC_BASE,
) {
    // Null when a group is filled in only in part or a value cannot be read.
    fun toConfig(): UplinkConfig? {
        val ncFields = listOf(ncUrl, ncUser, ncPassword, ncTable).map { it.trim() }
        val nc = if (ncFields.all { it.isEmpty() }) null else {
            val table = ncFields[3].toLongOrNull()
            val url = ncFields[0]
            if (ncFields.any { it.isEmpty() } || table == null || table < 0 || !(url.startsWith("https://") || url.startsWith("http://"))) return null
            NextcloudConfig(url, ncFields[1], ncPassword, table)
        }
        val host = mqttHost.trim().replace(Regex("^[A-Za-z][A-Za-z0-9+.-]*://"), "").trimEnd('/')
        val mqtt = if (host.isEmpty()) null else {
            val port = mqttPort.trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            MqttConfig(host, port, mqttTls, mqttUser.trim(), mqttPassword, mqttBase.trim().ifEmpty { UplinkConfig.DEFAULT_TOPIC_BASE })
        }
        return UplinkConfig(nc, mqtt)
    }

    companion object {
        fun of(c: UplinkConfig) = ForwardingForm(
            ncUrl = c.nextcloud?.baseUrl ?: "", ncUser = c.nextcloud?.user ?: "", ncPassword = c.nextcloud?.appPassword ?: "",
            ncTable = c.nextcloud?.tableId?.toString() ?: "",
            mqttHost = c.mqtt?.host ?: "", mqttPort = (c.mqtt?.port ?: 8883).toString(), mqttTls = c.mqtt?.tls ?: true,
            mqttUser = c.mqtt?.user ?: "", mqttPassword = c.mqtt?.password ?: "",
            mqttBase = c.mqtt?.topicBase ?: UplinkConfig.DEFAULT_TOPIC_BASE,
        )
    }
}
