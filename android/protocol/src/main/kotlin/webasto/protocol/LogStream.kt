package webasto.protocol

// Log characteristic (receiver only): sealed notifications of whole lines, each ended by '\n', several per
// notification. A line longer than one notification is split across notifications (lib/webasto_core/log_stream.h).
// Mirrors logPush and logRender of pwa/app.js. Bytes are decoded per line, so a split multibyte character survives.
class LogStream(private val maxLines: Int = LOG_MAX) {
    private val lines = ArrayDeque<String>()
    private var partial = ByteArray(0)

    // Plaintext of one opened notification. Returns the complete lines it finished.
    fun push(chunk: ByteArray): List<String> {
        val done = mutableListOf<String>()
        var buf = partial + chunk
        while (true) {
            val nl = buf.indexOf('\n'.code.toByte())
            if (nl < 0) break
            done.add(String(buf, 0, nl, Charsets.UTF_8))
            buf = buf.copyOfRange(nl + 1, buf.size)
        }
        partial = buf
        for (l in done) lines.addLast(l)
        while (lines.size > maxLines) lines.removeFirst()
        return done
    }

    fun lines(): List<String> = lines.toList()

    // The text filter of the log card: a line matches when it starts with "[filter" or contains the filter
    // (case ignored). An empty filter matches everything.
    fun filtered(filter: String): List<String> = filterLines(lines.toList(), filter)

    fun clear() { lines.clear(); partial = ByteArray(0) }

    companion object {
        const val LOG_MAX = 500
        // The console commands of the quick buttons.
        val QUICK_COMMANDS = listOf("status", "can", "can wake")
    }
}

fun filterLines(lines: List<String>, filter: String): List<String> {
    val f = filter.trim().lowercase()
    if (f.isEmpty()) return lines
    return lines.filter { val l = it.lowercase(); l.startsWith("[$f") || l.contains(f) }
}

// "[can] ..." gives "can"; null for a line without a leading tag.
fun logTag(line: String): String? {
    if (!line.startsWith("[")) return null
    val end = line.indexOf(']')
    return if (end > 1) line.substring(1, end) else null
}

// The receiver writes "[log] dropped N" first when its ring was full. Null for any other line.
fun logDropped(line: String): Int? = Regex("^\\[log] dropped (\\d+)$").find(line)?.groupValues?.get(1)?.toIntOrNull()
