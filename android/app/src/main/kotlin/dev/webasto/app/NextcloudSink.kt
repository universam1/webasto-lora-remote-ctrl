package dev.webasto.app

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.ZoneId
import java.util.Base64
import webasto.logbook.Journey
import webasto.logbook.JourneyRow

// Appends a row to a Nextcloud Tables table (API v1, app password as basic auth). The API has no idempotency key, so
// a journey is sent once and recorded in the database only after the server answered 200 or 201.
class NextcloudSink(
    private val cfg: NextcloudConfig,
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val post: (url: String, auth: String, body: String) -> Int = ::httpPost,
) : JourneySink {
    override val name = "nextcloud"

    override fun push(j: Journey) {
        val url = "${cfg.root}/index.php/apps/tables/api/1/tables/${cfg.tableId}/rows"
        val auth = "Basic " + Base64.getEncoder().encodeToString("${cfg.user}:${cfg.appPassword}".toByteArray(Charsets.UTF_8))
        val code = post(url, auth, JourneyRow.json(j, zone))
        if (code !in 200..201) throw IOException(Texts.nextcloudHttp(code))
    }

    companion object {
        fun httpPost(url: String, auth: String, body: String): Int {
            val c = URL(url).openConnection() as HttpURLConnection
            try {
                c.requestMethod = "POST"
                c.instanceFollowRedirects = false
                c.connectTimeout = 8_000
                c.readTimeout = 10_000
                c.doOutput = true
                c.setRequestProperty("Authorization", auth)
                c.setRequestProperty("OCS-APIRequest", "true")
                c.setRequestProperty("Accept", "application/json")
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = c.responseCode
                (if (code in 200..299) c.inputStream else c.errorStream)?.use { it.readBytes() }
                return code
            } finally {
                c.disconnect()
            }
        }
    }
}
