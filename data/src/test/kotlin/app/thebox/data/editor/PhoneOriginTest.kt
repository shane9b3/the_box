package app.thebox.data.editor

import app.thebox.core.editor.ChannelSort
import app.thebox.core.editor.ChannelTarget
import app.thebox.core.editor.EditorFilter
import app.thebox.core.editor.EditorList
import app.thebox.core.editor.EditorWrite
import app.thebox.core.editor.GroupSort
import app.thebox.core.editor.GroupTarget
import app.thebox.core.editor.WriteFailure
import app.thebox.core.editor.WriteResult
import app.thebox.core.parental.ParentalAccess
import app.thebox.data.guide.exec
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

/**
 * docs/design/m6-phone-editor.md §10.2 `PhoneOriginTest` (§3.4, §3.6; review B3): the PHONE rules of
 * `ChannelEditorRepositoryImpl.write`. Locked out under the phone's access = absent (GONE, never REFUSED); with a PIN the
 * phone never lowers protection even while the TV is unlocked; with no PIN the TV's rules apply.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PhoneOriginTest {
    private lateinit var w: EditorWorld
    private val p get() = w.p
    private val gone = WriteResult.Failed(WriteFailure.GONE)
    private val refused = WriteResult.Failed(WriteFailure.REFUSED)
    private val locked = ParentalAccess.LOCKED_AUTO

    @Before fun setUp() = runBlocking<Unit> {
        w = EditorWorld()
        w.group("g:a", "Alpha", sort = 0)
        w.group("g:x", "Adult 18+", sort = 1, adult = true) // locked out under LOCKED_AUTO
        w.group("g:m", "Manual", sort = 2) // locked by hand: locked out under both locked accesses
        w.channel("a1", "g:a", 0); w.channel("a2", "g:a", 1)
        w.channel("ad", "g:a", 2, adult = true) // an adult channel in an unlocked group
        w.channel("x1", "g:x", 3)
        w.channel("m1", "g:m", 4)
        w.write(EditorWrite.LockGroups(p, GroupTarget.Keys(setOf("g:m")), true))
    }

    @After fun tearDown() = w.close()

    @Test
    fun everyRefusedOpKind() = runBlocking {
        val k = ChannelTarget.Keys(setOf("a1"))
        val g = GroupTarget.Keys(setOf("g:a"))
        val ops = listOf(
            EditorWrite.LockChannels(p, k, true), EditorWrite.LockChannels(p, k, false),
            EditorWrite.LockGroups(p, g, true), EditorWrite.LockGroups(p, g, false),
            EditorWrite.ResetChannels(p, k), EditorWrite.ResetGroups(p, g),
            EditorWrite.Favorite(p, k, true), EditorWrite.Favorite(p, k, false),
            EditorWrite.SetNumber(p, "a1", 7), EditorWrite.SetNumber(p, "a1", null),
            EditorWrite.SortChannels(p, "g:a", ChannelSort.NAME_AZ), EditorWrite.SortGroups(p, GroupSort.NAME_AZ), EditorWrite.SortGroups(p, GroupSort.PROVIDER),
            EditorWrite.ReorderChannels(p, "g:a", listOf("a2"), 0), EditorWrite.ReorderGroups(p, listOf("g:m"), 0),
        )
        for (op in ops) for (access in ParentalAccess.entries) assertEquals("$op $access", refused, w.phone(op, access))
        assertEquals("nothing written", "none", w.pref("a1", "custom_number"))
        assertEquals(listOf("g:a", "g:x", "g:m"), w.groupOrder())
        assertEquals("the TV still may", WriteResult.Done(1), w.write(EditorWrite.SetNumber(p, "a1", 7)))
    }

    @Test
    fun keysTargetsDropLockedOutRows() = runBlocking {
        assertEquals(WriteResult.Done(1), w.phone(EditorWrite.HideChannels(p, ChannelTarget.Keys(setOf("a1", "ad", "x1")), true), locked))
        assertEquals("1" to "none", w.pref("a1", "hidden") to w.pref("ad", "hidden"))
        assertEquals("none", w.pref("x1", "hidden"))
        assertEquals(gone, w.phone(EditorWrite.HideChannels(p, ChannelTarget.Keys(setOf("ad", "x1", "m1")), true), locked))
        assertEquals(gone, w.phone(EditorWrite.RenameChannel(p, "x1", "Peek"), locked))
        assertEquals(gone, w.phone(EditorWrite.MoveChannels(p, ChannelTarget.Keys(setOf("m1")), "g:a"), locked))
        // LOCKED_MANUAL_ONLY: adult detection is off; only explicit locks are locked out.
        assertEquals(WriteResult.Done(2), w.phone(EditorWrite.HideChannels(p, ChannelTarget.Keys(setOf("ad", "x1", "m1")), true), ParentalAccess.LOCKED_MANUAL_ONLY))
        assertEquals("none", w.pref("m1", "hidden"))
        // The TV keeps its own rule (Keys not filtered).
        assertEquals(WriteResult.Done(1), w.write(EditorWrite.HideChannels(p, ChannelTarget.Keys(setOf("m1")), true), locked))
    }

    @Test
    fun lockedOutDestinationsAnchorsAndGroupTargetsAreGone() = runBlocking {
        val k = w.customKey()
        w.phone(EditorWrite.CreateGroup(p, k, "Picks"))
        w.write(EditorWrite.LockGroups(p, GroupTarget.Keys(setOf(k)), true))
        assertEquals("destination", gone, w.phone(EditorWrite.MoveChannels(p, ChannelTarget.Keys(setOf("a1")), "g:x"), locked))
        assertEquals(gone, w.phone(EditorWrite.MoveChannels(p, ChannelTarget.Keys(setOf("a1")), k), locked))
        assertEquals("place group", gone, w.phone(EditorWrite.PlaceChannels(p, "g:x", listOf("x1"), null, null), locked))
        assertEquals("channel anchor", gone, w.phone(EditorWrite.PlaceChannels(p, "g:a", listOf("a1"), "ad", null), locked))
        assertEquals("group anchor", gone, w.phone(EditorWrite.PlaceGroups(p, listOf("g:a"), "g:m", null), locked))
        assertEquals("group target", gone, w.phone(EditorWrite.HideGroups(p, GroupTarget.Keys(setOf("g:x", "g:m")), true), locked))
        assertEquals(gone, w.phone(EditorWrite.RenameGroup(p, "g:m", "Peek"), locked))
        assertEquals(gone, w.phone(EditorWrite.DeleteGroups(p, setOf(k)), locked))
        assertEquals(WriteResult.Done(1), w.phone(EditorWrite.HideGroups(p, GroupTarget.AllOf(true, emptySet()), true), locked))
        assertEquals("none" to "0", w.groupPref("g:x", "hidden") to w.groupPref(k, "hidden"))
        assertEquals("1", w.groupPref("g:a", "hidden"))
        // Never REFUSED for any of them: a lock is never revealed.
        assertEquals("Manual", w.repo.groupRows(p, listOf("g:m"), ParentalAccess.OPEN).single().name)
        // A locked-out create anchor puts the group first, as an absent one does.
        val k2 = w.customKey()
        assertEquals(WriteResult.Done(1), w.phone(EditorWrite.CreateGroup(p, k2, "Top", beforeKey = "g:m"), locked))
        assertEquals(k2, w.groupOrder().first())
    }

    @Test
    fun loweringIsRefusedWithAPinEvenWhileTheTvIsUnlocked() = runBlocking {
        w.lockSession()
        w.session.unlock(w.clock.now())
        assertFalse("the TV session is unlocked", w.session.refusesLowering())
        w.write(EditorWrite.LockGroups(p, GroupTarget.Keys(setOf("g:a")), false)) // an explicit "not locked" home
        // LOCKED_MANUAL_ONLY: the adult channel `ad` in a group with no lock decision is locked now (adult detection)
        // but not locked out of the phone's lists; in g:a (lock off) it would not be locked.
        val manual = ParentalAccess.LOCKED_MANUAL_ONLY
        val k = w.customKey()
        w.write(EditorWrite.CreateGroup(p, k, "Picks"))
        w.write(EditorWrite.MoveChannels(p, ChannelTarget.Keys(setOf("ad")), k))
        assertEquals("out of its lock, PIN set, TV unlocked", refused, w.phone(EditorWrite.MoveChannels(p, ChannelTarget.Keys(setOf("ad")), "g:a"), manual))
        assertEquals("a delete that sends it home lowers it too", refused, w.phone(EditorWrite.DeleteGroups(p, setOf(k)), manual))
        assertEquals("still in the custom group", k, w.pref("ad", "custom_group_key"))
        // The TV (unlocked) may.
        assertEquals(WriteResult.Done(1), w.write(EditorWrite.DeleteGroups(p, setOf(k)), ParentalAccess.OPEN))
        assertEquals("null", w.pref("ad", "custom_group_key"))
    }

    @Test
    fun withNoPinTheTvRulesApply() = runBlocking {
        assertFalse(w.session.refusesLowering())
        for (access in listOf(ParentalAccess.FILTERED_NO_PIN, ParentalAccess.OPEN)) {
            assertEquals("adult group listed and addressable", WriteResult.Done(1), w.phone(EditorWrite.MoveChannels(p, ChannelTarget.Keys(setOf("a1")), "g:x"), access))
            assertEquals("lowering allowed (refusesLowering() is false)", WriteResult.Done(1), w.phone(EditorWrite.MoveChannels(p, ChannelTarget.Keys(setOf("a1")), "g:a"), access))
            assertEquals(WriteResult.Done(1), w.phone(EditorWrite.RenameGroup(p, "g:m", "Mine"), access))
            assertEquals(WriteResult.Done(1), w.phone(EditorWrite.HideChannels(p, ChannelTarget.Keys(setOf("m1")), true), access))
        }
        assertTrue("x1" in w.list(EditorList.Group("g:x"), EditorFilter.ALL, ParentalAccess.FILTERED_NO_PIN))
    }

    /** Code review 2026-11-29 K2: a channel moved out of a locked-out provider group is "moved" with no name under that access. */
    @Test
    fun movedFromNeverNamesALockedOutProviderGroup() = runBlocking {
        // On the TV (unlocked): x1 out of the adult group, m1 out of the hand-locked one, a2 out of Alpha, all into a custom group.
        val k = w.customKey()
        w.write(EditorWrite.CreateGroup(p, k, "Picks"))
        w.write(EditorWrite.MoveChannels(p, ChannelTarget.Keys(setOf("x1", "m1", "a2")), k))
        val ids = w.repo.channels(p, EditorList.Group(k), EditorFilter.ALL, ParentalAccess.OPEN).ids
        suspend fun moved(access: ParentalAccess?): Map<String, String?> =
            (if (access == null) w.repo.channelRows(ids, 0, ids.size) else w.repo.channelRows(ids, 0, ids.size, access))
                .filterNotNull().associate { it.stableKey to it.movedFrom }
        val names = mapOf("x1" to "Adult 18+", "m1" to "Manual", "a2" to "Alpha")
        assertEquals("the TV's rows name every group", names, moved(null))
        assertEquals(names, moved(ParentalAccess.OPEN))
        assertEquals(names, moved(ParentalAccess.FILTERED_NO_PIN))
        assertEquals("locked out: still moved, no name", mapOf("x1" to "", "m1" to "", "a2" to "Alpha"), moved(ParentalAccess.LOCKED_AUTO))
        assertEquals("adult detection off: only the hand lock", mapOf("x1" to "Adult 18+", "m1" to "", "a2" to "Alpha"), moved(ParentalAccess.LOCKED_MANUAL_ONLY))
    }
}
