package keiyoushi.runtime.webviewpatch

/**
 * The features one Chromium version declares in `runtime_enabled_features.json5`, each with its status on
 * Android: a name declared without one there (off by default) maps to null.
 *
 * Reads only what [FeatureNameDriftTest] needs: the `name` and `status` of each entry. The
 * file is written by hand and full of comments holding example entries, so comments are dropped first.
 */
internal object BlinkRuntimeFeatures {
    private val TOKEN = Regex(""""(?:[^"\\]|\\.)*"|//[^\n]*|/\*[\s\S]*?\*/""")
    private val NAME = Regex("""\bname\s*:\s*"([^"]+)"""")
    private val STATUS = Regex("""\bstatus\s*:\s*(?:"([^"]*)"|\{([^}]*)\})""")
    private val PLATFORM = Regex(""""?(\w+)"?\s*:\s*"([^"]*)"""")

    fun parse(json5: String): Map<String, String?> {
        // A string is matched first and kept, so a "//" inside one is not taken for a comment.
        val text = TOKEN.replace(json5) { m -> if (m.value.startsWith('"')) m.value else "" }
        val entries = NAME.findAll(text).toList()
        return entries.withIndex().associate { (i, entry) ->
            val end = entries.getOrNull(i + 1)?.range?.first ?: text.length
            entry.groupValues[1] to STATUS.find(text.substring(entry.range.last + 1, end))?.let(::androidStatus)
        }
    }

    private fun androidStatus(status: MatchResult): String? {
        val (single, perPlatform) = status.destructured
        if (single.isNotEmpty()) return single
        val platforms = PLATFORM.findAll(perPlatform).associate { it.groupValues[1] to it.groupValues[2] }
        return (platforms["Android"] ?: platforms["default"])?.takeIf { it.isNotEmpty() }
    }
}
