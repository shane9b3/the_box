package app.thebox.core.editor

/** (Phone editor commit 0, docs/design/m6-phone-editor.md §5.1) The one rule for a user-typed group name. Pure. */
object GroupNames {
    const val MAX_CODE_POINTS = 80

    /**
     * Drops control and format characters (Unicode `Cc` / `Cf`: bidi overrides U+202A–202E and U+2066–2069, zero-width
     * characters), collapses runs of whitespace to one space, trims, and keeps at most [MAX_CODE_POINTS] code points.
     * Null when nothing is left.
     */
    fun clean(raw: String?): String? {
        if (raw == null) return null
        val sb = StringBuilder(raw.length)
        var space = false
        var i = 0
        while (i < raw.length) {
            val cp = raw.codePointAt(i)
            i += Character.charCount(cp)
            val type = Character.getType(cp)
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                space = sb.isNotEmpty()
                continue
            }
            if (type == Character.CONTROL.toInt() || type == Character.FORMAT.toInt()) continue
            if (space) { sb.append(' '); space = false }
            sb.appendCodePoint(cp)
        }
        if (sb.isEmpty()) return null
        val n = sb.codePointCount(0, sb.length)
        return if (n <= MAX_CODE_POINTS) sb.toString() else sb.substring(0, sb.offsetByCodePoints(0, MAX_CODE_POINTS)).trimEnd()
    }
}
