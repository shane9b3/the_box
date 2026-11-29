package app.thebox.core.backup

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The `custom_group` record (docs/design/m6-phone-editor.md §3.5, §10.1): round trip, line shape, skipped when unknown. */
class BackupCodecCustomGroupTest {
    private val header = BackupHeader(createdAtMs = 1, appVersionName = "1.0", appVersionCode = 3, includesLogins = false, counts = mapOf("custom_groups" to 2))

    private fun file(lines: (BackupWriter) -> Unit): ByteArray {
        val out = ByteArrayOutputStream()
        val w = BackupWriter(out)
        w.writeHeader(header)
        lines(w)
        w.finish()
        return out.toByteArray()
    }

    private fun read(bytes: ByteArray): Pair<BackupReader, List<BackupRecord>> {
        val r = BackupReader(ByteArrayInputStream(bytes))
        r.readHeader()
        return r to generateSequence { r.next() }.toList()
    }

    @Test
    fun customGroupsRoundTripWithTheirSortIndex() {
        val records = listOf(
            BackupRecord.CustomGroup("uid1", "u:abcdefghijklmnop", "Sports picks", -3),
            BackupRecord.CustomGroup("uid1", "u:qrstuvwxyz234567", "Kids été", -4),
        )
        val bytes = file { w -> records.forEach(w::write) }
        val (r, got) = read(bytes)
        assertEquals(records, got)
        assertEquals(0, r.skipped)
        val line = bytes.decodeToString().split('\n')[1]
        assertEquals("""{"t":"custom_group","playlistUid":"uid1","groupKey":"u:abcdefghijklmnop","name":"Sports picks","sortIndex":-3}""", line)
    }

    @Test
    fun aReaderSkipsARecordTypeItDoesNotKnowAndKeepsTheRest() {
        // An older app does not list "custom_group": the same path as any unknown type. Simulated with a later type.
        val bytes = file { w ->
            w.write(BackupRecord.CustomGroup("uid1", "u:abcdefghijklmnop", "Picks", -1))
            w.write(BackupRecord.HideRule("uid1", 0, "Sports", isRegex = false, enabled = true))
        }
        val text = bytes.decodeToString().replace("\"t\":\"custom_group\"", "\"t\":\"custom_group_v9\"")
        val (r, got) = read(text.encodeToByteArray())
        assertEquals(1, r.skipped)
        assertEquals(listOf<BackupRecord>(BackupRecord.HideRule("uid1", 0, "Sports", isRegex = false, enabled = true)), got)
        assertTrue("custom_group" in KNOWN_RECORD_TYPES)
    }
}
