package com.friend.ios.amuless

/**
 * Fixes words Whisper keeps mishearing. The list lives in a Memoria note called [TITLE] in the transcript
 * section: one rule per line, "before after" separated by a space (e.g. "公表先生 教頭先生").
 * Blank lines and lines starting with # are ignored.
 */
object ReplacementList {
    const val TITLE = "置換ワードリスト"

    fun parse(text: String): List<Pair<String, String>> =
        text.lines().mapNotNull { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@mapNotNull null
            val i = line.indexOfFirst { it == ' ' || it == '	' || it == '　' }
            if (i <= 0) return@mapNotNull null
            val before = line.substring(0, i)
            val after = line.substring(i + 1).trim()
            if (after.isEmpty() || before == after) null else before to after
        }.sortedByDescending { it.first.length } // longest first, so "公表先生方" wins over "公表先生"

    /** Applies the rules to every segment. Returns the new segments and how many replacements were made. */
    fun apply(rules: List<Pair<String, String>>, segments: List<Segment>): Pair<List<Segment>, Int> {
        if (rules.isEmpty()) return segments to 0
        var count = 0
        val out = segments.map { seg ->
            var t = seg.text
            for ((before, after) in rules) {
                if (t.contains(before)) {
                    count += t.split(before).size - 1
                    t = t.replace(before, after)
                }
            }
            if (t == seg.text) seg else seg.copy(text = t)
        }
        return out to count
    }
}
