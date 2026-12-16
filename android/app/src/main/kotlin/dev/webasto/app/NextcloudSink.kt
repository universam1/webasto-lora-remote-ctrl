package dev.webasto.app

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.ZoneId
import java.util.Base64
import org.json.JSONArray
import webasto.logbook.Journey
import webasto.logbook.JourneyRow

// Appends a row to a Nextcloud Tables table (API v1, app password as basic auth). The API has no idempotency key, so
// a journey is sent once and recorded in the database only after the server answered 200 or 201. The first nine columns
// of the table, by ascending id, take the nine values of JourneyRow.
class NextcloudSink(
    private val cfg: NextcloudConfig,
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val columns: (url: String, auth: String) -> List<Long> = ::httpColumns,
    private val post: (url: String, auth: String, body: String) -> Int = ::httpPost,
) : JourneySink {
    override val name = "nextcloud"
    private var ids: List<Long>? = null

    override fun push(j: Journey) {
        val table = "${cfg.root}/index.php/apps/tables/api/1/tables/${cfg.tableId}"
        val auth = "Basic " + Base64.getEncoder().encodeToString("${cfg.user}:${cfg.appPassword}".toByteArray(Charsets.UTF_8))
        val cols = ids ?: columns("$table/columns", auth).sorted().also { found ->
            if (found.size < JourneyRow.COLUMNS) throw IOException(Texts.nextcloudColumns(found.size, JourneyRow.COLUMNS))
            ids = found
        }
        val code = post("$table/rows", auth, JourneyRow.json(j, zone, cols.take(JourneyRow.COLUMNS)))
        if (code !in 200..201) throw IOException(Texts.nextcloudHttp(code))
    }

    companion object {
        fun httpColumns(url: String, auth: String): List<Long> {
            val c = URL(url).openConnection() as HttpURLConnection
            try {
                c.instanceFollowRedirects = false
                c.connectTimeout = 8_000
                c.readTimeout = 10_000
                c.setRequestProperty("Authorization", auth)
                c.setRequestProperty("OCS-APIRequest", "true")
                c.setRequestProperty("Accept", "application/json")
                val code = c.responseCode
                if (code != 200) {
                    val text = c.errorStream?.use { String(it.readBytes(), Charsets.UTF_8) }.orEmpty().replace(Regex("\\s+"), " ").take(200)
                    throw IOException("${Texts.nextcloudHttp(code)}: $text")
                }
                val array = JSONArray(c.inputStream.use { String(it.readBytes(), Charsets.UTF_8) })
                return (0 until array.length()).map { array.getJSONObject(it).getLong("id") }
            } finally {
                c.disconnect()
            }
        }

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
                val answer = (if (code in 200..299) c.inputStream else c.errorStream)?.use { it.readBytes() }
                if (code !in 200..201 && answer != null) {
                    val text = String(answer, Charsets.UTF_8).replace(Regex("\\s+"), " ").take(200)
                    throw IOException("${Texts.nextcloudHttp(code)}: $text")
                }
                return code
            } finally {
                c.disconnect()
            }
        }
    }
}
