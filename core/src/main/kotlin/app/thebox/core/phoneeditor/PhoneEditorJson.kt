package app.thebox.core.phoneeditor

import app.thebox.core.editor.EditorChannelRow
import app.thebox.core.editor.EditorGroupRow
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * The phone editor's JSON (docs/design/m6-phone-editor.md §5.2). Row shapes:
 * - `G = {k, n, pn, cu, ad, ch, hch, h, rh, ren, ord}`: group key, shown name, provider name, custom, adult chip (only
 *   when no PIN is set), channels, hidden channels, hidden (by the user or a rule), rule-hidden, renamed, custom order.
 * - `C = {k, n, pn, num, h, rh, rp?, ne, mv?, ren, g}`: **handle** (never the stable key), shown name, provider name,
 *   shown number (display only), hidden (by the user or a rule), rule-hidden, rule pattern, no-event, moved-from name
 *   ("" when that group is locked out for the phone, K2), renamed, effective group.
 *
 * Never on the wire: a stable key, a logo or stream URL, a row id, a lock flag. Optional fields are left out when null.
 */
object PhoneEditorJson {
    fun group(r: EditorGroupRow, pinSet: Boolean): JsonObject = buildJsonObject {
        put("k", r.groupKey)
        put("n", r.name)
        put("pn", r.providerName)
        put("cu", r.custom)
        // The 18+ chip only exists without a PIN (§2.2); with a PIN locked groups are not listed at all.
        put("ad", !pinSet && r.adult)
        put("ch", r.channels)
        put("hch", r.hiddenChannels)
        // (Fix pass 2026-11-29, review "unverified suspicions" 1) `h` = hidden by the user or a rule, the meaning the
        // lists' hidden filter and count use and the page expects (`rh` then disables the switch).
        put("h", r.hidden || r.ruleHidden)
        put("rh", r.ruleHidden)
        put("ren", r.renamed)
        put("ord", r.customOrder)
    }

    /** [handle] is the row's per-session handle; [groupName] the effective group's name (the row's own, else the list's group). */
    fun channel(r: EditorChannelRow, handle: String, groupName: String?): JsonObject = buildJsonObject {
        put("k", handle)
        put("n", r.name)
        put("pn", r.providerName)
        put("num", r.number)
        put("h", r.hidden || r.ruleHidden) // as for groups: a rule-hidden channel is not "Shown"
        put("rh", r.ruleHidden)
        r.rulePattern?.let { put("rp", it) }
        put("ne", r.noEvent)
        r.movedFrom?.let { put("mv", it) }
        put("ren", r.renamed)
        put("g", groupName)
    }

    /** One group of the Move-to picker: `{k, n, cu, h}`. */
    fun name(groupKey: String, name: String, custom: Boolean, hidden: Boolean): JsonObject = buildJsonObject {
        put("k", groupKey)
        put("n", name)
        put("cu", custom)
        put("h", hidden)
    }

    /** `{"error": code}` (+ `why` on a 410) plus the fields every answer carries. */
    fun error(code: String, version: Long, pinSet: Boolean, why: String? = null): JsonObject = buildJsonObject {
        put("error", code)
        if (why != null) put("why", why)
        common(version, pinSet)
    }

    fun JsonObjectBuilder.common(version: Long, pinSet: Boolean) {
        put("version", version)
        put("pinSet", pinSet)
    }

    fun bytes(o: JsonObject): ByteArray = o.toString().encodeToByteArray()

    // ---- request parsing (bodies are ≤ EDITOR_BODY_MAX bytes)

    fun parse(bytes: ByteArray): JsonObject? = try {
        Json.parseToJsonElement(bytes.decodeToString()) as? JsonObject
    } catch (e: SerializationException) {
        null
    } catch (e: IllegalArgumentException) {
        null
    }

    /** A JSON string; null when absent, JSON null or not a string. */
    fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }?.longOrNull

    fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }?.booleanOrNull

    fun JsonObject.has(key: String): Boolean = this[key].let { it != null && it !is JsonNull }

    /**
     * A JSON array of strings of at most [max] items; null when absent, not an array, too long or holding a non-string.
     * Duplicates are kept out (first occurrence wins).
     */
    fun JsonObject.strings(key: String, max: Int): List<String>? = (this[key] as? JsonArray)?.let { strings(it, max) }

    fun strings(e: JsonElement?, max: Int): List<String>? {
        val a = e as? JsonArray ?: return null
        if (a.size > max) return null
        val out = LinkedHashSet<String>(a.size)
        for (x in a) {
            val p = x as? JsonPrimitive ?: return null
            if (!p.isString) return null
            out += p.content
        }
        return out.toList()
    }
}
