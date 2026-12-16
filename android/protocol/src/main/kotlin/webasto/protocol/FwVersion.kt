package webasto.protocol

// A firmware version as the device reports it ("2.24.0", or "2.24.0-3-g1a2b3c4" and "-dirty" after the tag, see
// tools/fw_version.py) or as a release tag ("v2.24.0"). ahead: commits after the tag; unknown tails count as ahead.
class FwVersion(val major: Int, val minor: Int, val patch: Int, val ahead: Boolean) : Comparable<FwVersion> {
    override fun compareTo(other: FwVersion): Int =
        compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })

    override fun equals(other: Any?) = other is FwVersion && compareTo(other) == 0 && ahead == other.ahead
    override fun hashCode() = (major * 31 + minor) * 31 + patch
    override fun toString() = "$major.$minor.$patch" + if (ahead) "+" else ""

    companion object {
        private val re = Regex("^v?(\\d{1,5})\\.(\\d{1,5})\\.(\\d{1,5})(.*)$")

        // Null when the text does not start with major.minor.patch.
        fun parse(text: String?): FwVersion? {
            val m = re.find(text?.trim().orEmpty()) ?: return null
            val (a, b, c, tail) = m.destructured
            return FwVersion(a.toInt(), b.toInt(), c.toInt(), tail.isNotEmpty())
        }

        // True when the release is newer than the installed firmware. An installed version that cannot be read (or the
        // placeholder 0.0.0-unknown) counts as outdated; a release that cannot be read never is an update. The same
        // triple is no update, also for a build after the tag.
        fun isUpdate(installed: String?, latest: String?): Boolean {
            val l = parse(latest) ?: return false
            val i = parse(installed) ?: return true
            return l > i
        }

        // "2.24.0" for "v2.24.0" and "2.24.0-3-gabc"; null when it does not parse.
        fun release(text: String?): String? = parse(text)?.let { "${it.major}.${it.minor}.${it.patch}" }
    }
}
