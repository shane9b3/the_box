package app.thebox.data.editor

import app.thebox.core.editor.ChannelTarget
import app.thebox.core.editor.EditorList
import app.thebox.core.editor.EditorWrite
import app.thebox.core.editor.GroupTarget
import app.thebox.core.editor.WriteFailure
import app.thebox.core.editor.WriteResult
import app.thebox.core.guide.GuideSource
import app.thebox.core.parental.ParentalAccess
import app.thebox.data.guide.GuideGraph
import app.thebox.data.guide.exec
import app.thebox.data.testutil.TestGraph
import app.thebox.data.testutil.scalar
import app.thebox.data.testutil.strings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** docs/design/m6-phone-editor.md §10.2 `CustomGroupWritesTest` (§3.1, §3.4: CreateGroup, RenameGroup, DeleteGroups; S7, S9). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CustomGroupWritesTest {
    private lateinit var w: EditorWorld
    private val p get() = w.p
    private val done = WriteResult.Done(1)

    @Before fun setUp() = runBlocking<Unit> {
        w = EditorWorld()
        w.group("g:a", "Alpha", sort = 0)
        w.group("g:b", "Beta", sort = 1)
        w.group("g:c", "Gamma", sort = 2)
        w.channel("a1", "g:a", 0); w.channel("a2", "g:a", 1)
        w.channel("b1", "g:b", 2); w.channel("b2", "g:b", 3)
        w.channel("c1", "g:c", 4)
    }

    @After fun tearDown() = w.close()

    private suspend fun row(key: String, col: String) = w.db.strings("SELECT $col FROM channel_group WHERE playlist_id = ? AND group_key = ?", p, key).single()
    private suspend fun prefsRows() = w.db.scalar("SELECT COUNT(*) FROM group_prefs WHERE playlist_id = ?", p)

    @Test
    fun createUnderProviderOrderLeadsWithoutFreezingTheOrder() = runBlocking {
        val k1 = w.customKey()
        assertEquals(done, w.phone(EditorWrite.CreateGroup(p, k1, "  Sports‮  picks ")))
        assertEquals("cleaned name, custom row", "Sports picks", row(k1, "name"))
        assertEquals("1|0|0|null|-1", row(k1, "custom || '|' || kind || '|' || is_adult || '|' || COALESCE(missing_since, 'null') || '|' || sort_index"))
        assertEquals("no order rewrite: the provider order stays unfrozen", 0L, prefsRows())
        val k2 = w.customKey()
        w.phone(EditorWrite.CreateGroup(p, k2, "Later"))
        assertEquals("distinct and decreasing", "-2", row(k2, "sort_index"))
        assertEquals(listOf(k2, k1, "g:a", "g:b", "g:c"), w.groupOrder())
        assertEquals(0L, prefsRows())
    }

    @Test
    fun createWithACustomOrderGoesFirstByRewrite() = runBlocking {
        w.write(EditorWrite.ReorderGroups(p, listOf("g:c"), 0)) // c a b
        val k = w.customKey()
        w.phone(EditorWrite.CreateGroup(p, k, "New"))
        assertEquals(listOf(k, "g:c", "g:a", "g:b"), w.groupOrder())
        assertEquals("0", w.groupPref(k, "custom_sort_index"))
    }

    @Test
    fun createBeforeAnAnchor() = runBlocking {
        val k = w.customKey()
        w.phone(EditorWrite.CreateGroup(p, k, "Mid", beforeKey = "g:b"))
        assertEquals(listOf("g:a", k, "g:b", "g:c"), w.groupOrder())
        val k2 = w.customKey()
        w.phone(EditorWrite.CreateGroup(p, k2, "Nowhere", beforeKey = "g:gone"))
        assertEquals("an absent anchor puts it first", k2, w.groupOrder().first())
    }

    @Test
    fun createRefusesBadKeysAndNamesAndAnswersGoneForAGonePlaylist() = runBlocking {
        val refused = WriteResult.Failed(WriteFailure.REFUSED)
        assertEquals(refused, w.phone(EditorWrite.CreateGroup(p, "g:x", "Provider-like key")))
        assertEquals(refused, w.phone(EditorWrite.CreateGroup(p, w.customKey(), " ​\t ")))
        assertEquals(WriteResult.Failed(WriteFailure.GONE), w.phone(EditorWrite.CreateGroup(p + 99, w.customKey(), "X")))
        val k = w.customKey()
        w.phone(EditorWrite.CreateGroup(p, k, "Once"))
        assertEquals("a key conflict is a storage failure (the API retries with a new key)", WriteResult.Failed(WriteFailure.STORAGE), w.phone(EditorWrite.CreateGroup(p, k, "Twice")))
        assertEquals(1L, w.db.scalar("SELECT COUNT(*) FROM channel_group WHERE custom = 1"))
    }

    @Test
    fun renameACustomGroupRenamesTheRow() = runBlocking {
        val k = w.customKey()
        w.phone(EditorWrite.CreateGroup(p, k, "Old"))
        assertEquals(done, w.phone(EditorWrite.RenameGroup(p, k, " New⁦ name ")))
        assertEquals("New name", row(k, "name"))
        assertEquals("none", w.groupPref(k, "custom_name"))
        assertEquals("a name that cleans to nothing changes nothing", WriteResult.Done(0), w.phone(EditorWrite.RenameGroup(p, k, null)))
        assertEquals(WriteResult.Done(0), w.write(EditorWrite.RenameGroup(p, k, "   ")))
        assertEquals("New name", row(k, "name"))
        // The TV editor's rename of a custom group goes to the row too.
        w.write(EditorWrite.RenameGroup(p, k, "From TV"))
        assertEquals("From TV", row(k, "name"))
        val r = w.repo.groupRows(p, listOf(k, "g:a"), ParentalAccess.OPEN)
        assertTrue(r[0].custom); assertFalse(r[1].custom)
        assertEquals("From TV" to "From TV", r[0].name to r[0].providerName)
        assertFalse(r[0].renamed)
        // A provider group's rename is unchanged (group_prefs.custom_name).
        w.phone(EditorWrite.RenameGroup(p, "g:a", "Mine"))
        assertEquals("Mine", w.groupPref("g:a", "custom_name"))
        assertEquals("Alpha", row("g:a", "name"))
    }

    @Test
    fun deleteSendsMembersHomeAndRemovesPrefsAndRow() = runBlocking {
        val k = w.customKey()
        w.phone(EditorWrite.CreateGroup(p, k, "Picks"))
        w.phone(EditorWrite.MoveChannels(p, ChannelTarget.Keys(setOf("a1", "b2")), k))
        w.phone(EditorWrite.HideGroups(p, GroupTarget.Keys(setOf(k)), true))
        assertEquals(listOf("a1", "b2"), w.list(EditorList.Group(k)))
        assertEquals(k to "0", w.pref("a1", "custom_group_key") to w.pref("a1", "custom_sort_index"))
        assertEquals(WriteResult.Done(1), w.phone(EditorWrite.DeleteGroups(p, setOf(k, "g:a", "g:nope"))))
        assertEquals("null|null", w.pref("a1", "custom_group_key") + "|" + w.pref("a1", "custom_sort_index"))
        assertEquals("null", w.pref("b2", "custom_group_key"))
        assertEquals("none", w.groupPref(k, "hidden"))
        assertEquals(0L, w.db.scalar("SELECT COUNT(*) FROM channel_group WHERE group_key = ?", k))
        assertEquals("members back home", listOf("a1", "a2"), w.list(EditorList.Group("g:a")))
        assertEquals(listOf("b1", "b2"), w.list(EditorList.Group("g:b")))
        assertEquals("provider keys are ignored", listOf("g:a", "g:b", "g:c"), w.groupOrder())
        assertEquals("only provider keys → GONE", WriteResult.Failed(WriteFailure.GONE), w.phone(EditorWrite.DeleteGroups(p, setOf("g:a"))))
    }

    @Test
    fun deleteIsRefusedForALockedMemberIncludingOneWhoseProviderGroupIsPurged() = runBlocking {
        val k = w.customKey()
        w.phone(EditorWrite.CreateGroup(p, k, "Locked picks"))
        w.write(EditorWrite.MoveChannels(p, ChannelTarget.Keys(setOf("a1")), k))
        w.write(EditorWrite.LockGroups(p, GroupTarget.Keys(setOf(k)), true))
        w.lockSession() // refusesLowering(): a1 is locked by the custom group and would not be in g:a
        val refused = WriteResult.Failed(WriteFailure.REFUSED)
        assertEquals(refused, w.write(EditorWrite.DeleteGroups(p, setOf(k))))
        // S9: the member's provider group is gone (purged): ungrouped, its own lock only → still lowering.
        w.db.exec("UPDATE channel SET group_id = NULL WHERE stable_key = 'a1'")
        assertEquals(refused, w.write(EditorWrite.DeleteGroups(p, setOf(k))))
        // Its own lock keeps it locked at home: the delete lowers nothing.
        w.db.exec("UPDATE channel_prefs SET locked = 1 WHERE stable_key = 'a1'")
        assertEquals(WriteResult.Done(1), w.write(EditorWrite.DeleteGroups(p, setOf(k))))
        assertEquals("null", w.pref("a1", "custom_group_key"))
    }

    @Test
    fun movedInMembersAreListedByTheGuideLineupAndTheEditor() = runBlocking {
        val k = w.customKey()
        w.phone(EditorWrite.CreateGroup(p, k, "Mixed"))
        assertEquals("an empty custom group lists nothing", emptyList<String>(), w.list(EditorList.Group(k)))
        w.phone(EditorWrite.MoveChannels(p, ChannelTarget.Keys(setOf("c1")), k))
        w.phone(EditorWrite.MoveChannels(p, ChannelTarget.Keys(setOf("a2", "b1")), k))
        assertEquals(listOf("c1", "a2", "b1"), w.list(EditorList.Group(k)))
        val gq = GuideGraph(TestGraph(w.db)).queries
        assertEquals(listOf("c1", "a2", "b1"), w.keysOf(gq.lineup(GuideSource.Group(p, k), ParentalAccess.OPEN).ids))
        val counts = w.repo.groupRows(p, listOf(k), ParentalAccess.OPEN).single()
        assertEquals(3, counts.channels)
        assertTrue("moving in froze the order", counts.customOrder)
        assertTrue("the guide's Groups panel lists it", w.db.groupDao().panelGroups(p, 0, 0).first().any { it.group.groupKey == k && it.group.custom && it.channelCount == 3 })
    }
}
