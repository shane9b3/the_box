package app.thebox.core.phoneeditor

import app.thebox.core.editor.EditorChannelRow
import app.thebox.core.editor.EditorGroupRow
import app.thebox.core.phoneeditor.PhoneEditorJson.strings
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** The row shapes of docs/design/m6-phone-editor.md §5.2 (`G`, `C`) and the request helpers. */
class PhoneEditorJsonTest {
    private val group = EditorGroupRow(
        "xcat:3", "Adult", "Adult (provider)", 12, 4, hidden = true, ruleHidden = false, locked = true, adult = true,
        notProtected = true, renamed = true, customOrder = false, custom = false,
    )
    private val channel = EditorChannelRow(
        "tvg:bbc1.uk|bbc one", "BBC One", "BBC One HD", 101, 101, "http://logos.example/bbc1.png?user=u&pass=p", hidden = false,
        ruleHidden = true, rulePattern = "HD", locked = true, lockedByGroup = "News", favorite = true, movedFrom = "News", renamed = true,
        noEvent = false, groupName = "Picks",
    )

    @Test
    fun aGroupRowHasExactlyTheWireFields() {
        val g = PhoneEditorJson.group(group, pinSet = false)
        assertEquals(listOf("k", "n", "pn", "cu", "ad", "ch", "hch", "h", "rh", "ren", "ord"), g.keys.toList())
        assertEquals("xcat:3", g["k"]!!.jsonPrimitive.content)
        assertEquals("true", g["ad"]!!.jsonPrimitive.content, "the 18+ chip without a PIN")
        assertEquals("false", PhoneEditorJson.group(group, pinSet = true)["ad"]!!.jsonPrimitive.content, "never with a PIN")
        assertEquals(12, g["ch"]!!.jsonPrimitive.content.toInt())
        assertEquals(4, g["hch"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun aChannelRowCarriesTheHandleAndNoKeyLogoLockOrId() {
        val c = PhoneEditorJson.channel(channel, "lSRi-vbkGy_qKMjRtVNJfg", "Picks")
        assertEquals(listOf("k", "n", "pn", "num", "h", "rh", "rp", "ne", "mv", "ren", "g"), c.keys.toList())
        assertEquals("lSRi-vbkGy_qKMjRtVNJfg", c["k"]!!.jsonPrimitive.content)
        assertEquals("News", c["mv"]!!.jsonPrimitive.content)
        assertEquals("Picks", c["g"]!!.jsonPrimitive.content)
        val text = c.toString()
        for (bad in listOf("tvg:", "logo", "http", "pass", "\"id\"", "locked", "fav")) assertFalse(bad in text, "$bad in $text")
        // Optional fields are left out when null.
        val plain = PhoneEditorJson.channel(channel.copy(rulePattern = null, movedFrom = null), "lSRi-vbkGy_qKMjRtVNJfg", null)
        assertFalse("rp" in plain || "mv" in plain)
        assertEquals(kotlinx.serialization.json.JsonNull, plain["g"])
    }

    /** (Fix pass 2026-11-29) `h` is hidden by the user or a rule, so a rule-hidden row never shows as "Shown". */
    @Test
    fun hiddenIncludesRuleHidden() {
        val c = PhoneEditorJson.channel(channel, "lSRi-vbkGy_qKMjRtVNJfg", null)
        assertEquals("true" to "true", c["h"]!!.jsonPrimitive.content to c["rh"]!!.jsonPrimitive.content)
        val shown = PhoneEditorJson.channel(channel.copy(ruleHidden = false, rulePattern = null), "lSRi-vbkGy_qKMjRtVNJfg", null)
        assertEquals("false", shown["h"]!!.jsonPrimitive.content)
        val g = PhoneEditorJson.group(group.copy(hidden = false, ruleHidden = true), pinSet = false)
        assertEquals("true" to "true", g["h"]!!.jsonPrimitive.content to g["rh"]!!.jsonPrimitive.content)
        assertEquals("false", PhoneEditorJson.group(group.copy(hidden = false), pinSet = false)["h"]!!.jsonPrimitive.content)
    }

    @Test
    fun errorsCarryVersionPinAndWhy() {
        val e = PhoneEditorJson.error("ended", 9, pinSet = true, why = "stopped_on_tv")
        assertEquals("""{"error":"ended","why":"stopped_on_tv","version":9,"pinSet":true}""", e.toString())
        assertEquals("""{"error":"gone","version":1,"pinSet":false}""", PhoneEditorJson.error("gone", 1, false).toString())
    }

    @Test
    fun requestHelpers() {
        val o = PhoneEditorJson.parse("""{"a":["x","y","x"],"b":[1],"s":"t","n":5,"q":"5","f":true}""".encodeToByteArray())!!
        assertEquals(listOf("x", "y"), o.strings("a", 3))
        assertNull(o.strings("a", 2), "over the cap")
        assertNull(o.strings("b", 5), "not strings")
        with(PhoneEditorJson) {
            assertEquals("t", o.str("s"))
            assertNull(o.str("n"))
            assertEquals(5L, o.long("n"))
            assertNull(o.long("q"), "a quoted number is not a number")
            assertEquals(true, o.bool("f"))
        }
        assertNull(PhoneEditorJson.parse("[1]".encodeToByteArray()))
        assertNull(PhoneEditorJson.parse("{nope".encodeToByteArray()))
    }
}
