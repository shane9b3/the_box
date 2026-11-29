package app.thebox.core.editor

import app.thebox.core.identity.GroupKeys
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.Test

/** Phone editor commit 0 (docs/design/m6-phone-editor.md §3.3, §5.1): anchors, custom keys and group names. */
class PhoneEditorEditorHelpersTest {
    private val rest = listOf("a", "b", "c")

    @Test fun `anchorIndex after, before, end, fallback and missing`() {
        assertEquals(1, EditorMoves.anchorIndex(rest, "a", null))
        assertEquals(3, EditorMoves.anchorIndex(rest, "c", null))
        assertEquals(0, EditorMoves.anchorIndex(rest, null, "a"))
        assertEquals(2, EditorMoves.anchorIndex(rest, null, "c"))
        assertEquals(3, EditorMoves.anchorIndex(rest, null, null))
        assertEquals(0, EditorMoves.anchorIndex(emptyList(), null, null))
        assertEquals(1, EditorMoves.anchorIndex(rest, "a", "c")) // after wins
        assertEquals(2, EditorMoves.anchorIndex(rest, "gone", "c")) // N2: falls back to before
        assertNull(EditorMoves.anchorIndex(rest, "gone", null))
        assertNull(EditorMoves.anchorIndex(rest, "gone", "also-gone"))
        assertNull(EditorMoves.anchorIndex(rest, null, "gone"))
    }

    @Test fun `custom keys`() {
        val k = GroupKeys.newCustom { b -> for (i in b.indices) b[i] = i.toByte() }
        assertEquals("u:aaaqeayeaudaocaj", k) // RFC 4648 base32 of bytes 0..9, lower case
        assertTrue(GroupKeys.isCustom(k))
        assertFalse(GroupKeys.isCustom("g:news"))
        assertFalse(GroupKeys.isCustom("xcat:12"))
        assertFalse(GroupKeys.isCustom(GroupKeys.UNGROUPED))
        assertEquals(18, k.length)
    }

    @Test fun `group names are cleaned`() {
        assertEquals("Sports picks", GroupNames.clean("  Sports \t\n picks  "))
        assertEquals("abc", GroupNames.clean("a‮b​c\u0007"))
        assertNull(GroupNames.clean("   "))
        assertNull(GroupNames.clean("‮⁦"))
        assertNull(GroupNames.clean(null))
        val long = "x".repeat(100)
        assertEquals(80, GroupNames.clean(long)!!.length)
        val emoji = "😀".repeat(90) // 90 code points, 180 chars
        val e = GroupNames.clean(emoji)!!
        assertEquals(80, e.codePointCount(0, e.length))
    }
}
