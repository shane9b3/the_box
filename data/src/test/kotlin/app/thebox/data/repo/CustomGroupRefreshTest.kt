package app.thebox.data.repo

import app.thebox.core.editor.ChannelTarget
import app.thebox.core.editor.EditorList
import app.thebox.core.editor.EditorWrite
import app.thebox.core.refresh.EntryProducer
import app.thebox.core.refresh.MergeContext
import app.thebox.core.source.ParsedChannel
import app.thebox.core.source.PlaylistType
import app.thebox.data.editor.EditorWorld
import app.thebox.data.testutil.FakeDiffer
import app.thebox.data.testutil.pc
import app.thebox.data.testutil.scalar
import app.thebox.data.testutil.strings
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * docs/design/m6-phone-editor.md §10.2 `CustomGroupRefreshTest` (§3.2 `RoomMergeSink.updateGroups`): refreshes of an
 * M3U and of an Xtream playlist past the grace never mark a custom group missing nor purge it; its moves and the group
 * order are kept; a provider group's purge still clears the moves into it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CustomGroupRefreshTest {
    private lateinit var w: EditorWorld
    private var seq = 0L
    private val day = 24L * 3600 * 1000
    private val t0 = 1_760_000_000_000L

    @Before fun setUp() { w = EditorWorld() }
    @After fun tearDown() { w.close() }

    private fun refresh(entries: List<ParsedChannel>, now: Long, type: PlaylistType) {
        seq++
        val sink = RoomMergeSink(w.db, w.p, now, seq)
        FakeDiffer().merge(EntryProducer { c -> entries.forEach(c) }, RoomExistingChannels(w.db, w.p), sink, MergeContext(w.p, type, seq, now, previousLiveCount = 0))
    }

    private suspend fun key(name: String) = w.db.strings("SELECT stable_key FROM channel WHERE name = ?", name).single()
    private suspend fun groupKey(name: String) = w.db.strings("SELECT group_key FROM channel_group WHERE name = ? AND custom = 0", name).single()

    private fun m3u(withKids: Boolean) = listOfNotNull(
        pc("A1", position = 0, group = "News"), pc("A2", position = 1, group = "News"),
        if (withKids) pc("K1", position = 2, group = "Kids") else null,
    )

    private fun xtream(withKids: Boolean) = m3u(withKids).map { it.copy(xtreamCategoryId = if (it.groupTitle == "News") "1" else "2") }

    @Test fun m3u() = survives(PlaylistType.M3U_URL, ::m3u)

    @Test fun xtream() = survives(PlaylistType.XTREAM, ::xtream)

    private fun survives(type: PlaylistType, entries: (Boolean) -> List<ParsedChannel>) = runBlocking {
        refresh(entries(true), t0, type)
        val a1 = key("A1"); val a2 = key("A2"); val k1 = key("K1")
        val news = groupKey("News"); val kids = groupKey("Kids")
        val custom = w.customKey()
        w.phone(EditorWrite.CreateGroup(w.p, custom, "Picks"))
        w.phone(EditorWrite.MoveChannels(w.p, ChannelTarget.Keys(setOf(a2, a1)), custom))
        w.phone(EditorWrite.PlaceChannels(w.p, custom, listOf(a2), afterKey = null, beforeKey = a1))
        w.phone(EditorWrite.PlaceGroups(w.p, listOf(custom), afterKey = news, beforeKey = null))
        assertEquals(listOf(news, custom, kids), w.groupOrder())
        assertEquals(listOf(a2, a1), w.list(EditorList.Group(custom)))
        // K1 goes away for good: Kids is missing, then purged past the grace.
        refresh(entries(false), t0 + day, type)
        refresh(entries(false), t0 + 9 * day, type)
        refresh(entries(false), t0 + 20 * day, type)
        assertEquals(0L, w.db.scalar("SELECT COUNT(*) FROM channel WHERE stable_key = ?", k1))
        assertEquals("the provider group is purged", 0L, w.db.scalar("SELECT COUNT(*) FROM channel_group WHERE group_key = ?", kids))
        assertEquals("the custom group stays, never missing", listOf("null|1|Picks"), w.db.strings("SELECT COALESCE(missing_since, 'null') || '|' || custom || '|' || name FROM channel_group WHERE group_key = ?", custom))
        assertEquals("moves kept", custom to custom, w.pref(a1, "custom_group_key") to w.pref(a2, "custom_group_key"))
        assertEquals("its channel order kept", listOf(a2, a1), w.list(EditorList.Group(custom)))
        assertEquals("the group order kept", listOf(news, custom), w.groupOrder())
        assertEquals(emptyList<String>(), w.list(EditorList.Group(news)))
    }

    @Test
    fun aProviderPurgeStillClearsItsOwnMoves() = runBlocking {
        val type = PlaylistType.M3U_URL
        refresh(m3u(true), t0, type)
        val a1 = key("A1"); val kids = groupKey("Kids")
        w.phone(EditorWrite.CreateGroup(w.p, w.customKey(), "Keep"))
        w.write(EditorWrite.MoveChannels(w.p, ChannelTarget.Keys(setOf(a1)), kids))
        refresh(m3u(false), t0 + day, type)
        refresh(m3u(false), t0 + 9 * day, type)
        assertEquals(0L, w.db.scalar("SELECT COUNT(*) FROM channel_group WHERE group_key = ?", kids))
        assertEquals("null", w.pref(a1, "custom_group_key"))
        assertEquals(1L, w.db.scalar("SELECT COUNT(*) FROM channel_group WHERE custom = 1"))
    }
}
