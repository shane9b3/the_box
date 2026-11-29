package app.thebox.core.settings.tree

import app.thebox.core.guide.OpenGuideOn
import app.thebox.core.settings.PhonePurpose
import app.thebox.core.settings.RowKind
import app.thebox.core.settings.SettingsRoute
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The "Edit on your phone" row of Channels and groups (docs/design/m6-phone-editor.md §8.1). */
class ChannelsPagesTest {
    private val t = BackupTexts { key, args -> if (args.isEmpty()) key.name else key.name + args.joinToString(",", "(", ")") }

    private fun page(from: String?) =
        ChannelsPages.section(t, false, 1, listOf(PlaylistChoice(7, "A")), 7, ChannelsSummary(), OpenGuideOn.LAST, phoneEditorFrom = from)

    @Test
    fun phoneRowFollowsTheEditorRowAndOpensThePhoneEditorForThePlaylist() {
        val rows = page(null).rows
        val i = rows.indexOfFirst { it.id == ChannelsRows.EDITOR }
        val row = rows[i + 1]
        assertEquals(ChannelsRows.PHONE_EDITOR, row.id)
        assertEquals("CHANNELS_PHONE_EDITOR", row.label)
        assertEquals("CHANNELS_PHONE_EDITOR_VALUE", row.value)
        val kind = row.kind as RowKind.Link
        assertEquals(SettingsRoute.PhoneSetup(purpose = PhonePurpose.CHANNEL_EDITOR, playlistId = 7), kind.route)
    }

    @Test
    fun valueShowsTheAddressWhileLive() {
        val row = page("192.168.1.23").rows.first { it.id == ChannelsRows.PHONE_EDITOR }
        assertEquals("CHANNELS_PHONE_EDITOR_VALUE_LIVE(192.168.1.23)", row.value)
    }

    @Test
    fun phoneRowIsRegisteredSimple() {
        assertTrue(ChannelsRows.rows.any { it.id == ChannelsRows.PHONE_EDITOR })
    }
}
