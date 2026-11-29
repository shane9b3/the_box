package app.thebox.data.editor

import app.thebox.core.editor.ChannelTarget
import app.thebox.core.editor.EditorList
import app.thebox.core.editor.EditorWrite
import app.thebox.core.editor.GroupTarget
import app.thebox.core.editor.WriteFailure
import app.thebox.core.editor.WriteResult
import app.thebox.core.parental.ParentalAccess
import app.thebox.data.guide.exec
import app.thebox.data.repo.read
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * docs/design/m6-phone-editor.md §10.2 `PlaceWritesTest` (§3.3, §3.4): PlaceChannels / PlaceGroups after, before and to
 * the end; an absent after-anchor falls back to the before-anchor (N2); no anchor left → GONE; hidden, missing and
 * locked-out members keep their slots.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaceWritesTest {
    private lateinit var w: EditorWorld
    private val p get() = w.p
    private val gone = WriteResult.Failed(WriteFailure.GONE)

    @Before fun setUp() = runBlocking<Unit> {
        w = EditorWorld()
        for ((i, g) in listOf("g:a", "g:b", "g:c", "g:d", "g:e").withIndex()) w.group(g, g.uppercase(), sort = i)
        for (i in 0 until 5) w.channel("a$i", "g:a", i)
    }

    @After fun tearDown() = w.close()

    private suspend fun place(block: List<String>, after: String?, before: String?, access: ParentalAccess = ParentalAccess.OPEN) =
        w.phone(EditorWrite.PlaceChannels(p, "g:a", block, after, before), access)

    private suspend fun order(access: ParentalAccess = ParentalAccess.OPEN) = w.list(EditorList.Group("g:a"), access = access)

    @Test
    fun channelsAfterBeforeAndEnd() = runBlocking {
        assertEquals(WriteResult.Done(1), place(listOf("a4"), "a0", null))
        assertEquals(listOf("a0", "a4", "a1", "a2", "a3"), order())
        assertEquals(WriteResult.Done(2), place(listOf("a2", "a0"), null, "a4"))
        assertEquals("the block keeps its own order", listOf("a2", "a0", "a4", "a1", "a3"), order())
        place(listOf("a2"), null, null)
        assertEquals(listOf("a0", "a4", "a1", "a3", "a2"), order())
        place(listOf("a3"), null, "a0")
        assertEquals(listOf("a3", "a0", "a4", "a1", "a2"), order())
        assertEquals("after wins when both are present", WriteResult.Done(1), place(listOf("a2"), "a3", "a1"))
        assertEquals(listOf("a3", "a2", "a0", "a4", "a1"), order())
    }

    @Test
    fun anAbsentAfterFallsBackToBeforeAndNoAnchorIsGone() = runBlocking {
        assertEquals(WriteResult.Done(1), place(listOf("a0"), "zz", "a3"))
        assertEquals(listOf("a1", "a2", "a0", "a3", "a4"), order())
        assertEquals("an anchor inside the block is absent", WriteResult.Done(1), place(listOf("a4"), "a4", "a1"))
        assertEquals(listOf("a4", "a1", "a2", "a0", "a3"), order())
        assertEquals(gone, place(listOf("a0"), "zz", null))
        assertEquals(gone, place(listOf("a0"), null, "zz"))
        assertEquals("a block of absent keys", gone, place(listOf("zz"), "a1", null))
        assertEquals("another group", gone, w.phone(EditorWrite.PlaceChannels(p, "g:nope", listOf("a1"), null, null)))
        assertEquals(listOf("a4", "a1", "a2", "a0", "a3"), order())
    }

    @Test
    fun hiddenMissingAndLockedOutMembersKeepTheirSlots() = runBlocking {
        w.phone(EditorWrite.HideChannels(p, ChannelTarget.Keys(setOf("a1")), true))
        w.db.exec("UPDATE channel SET missing_since = 5 WHERE stable_key = 'a2'")
        w.db.exec("UPDATE channel SET is_adult = 1 WHERE stable_key = 'a3'") // locked out under LOCKED_AUTO
        val locked = ParentalAccess.LOCKED_AUTO
        assertEquals("a hidden member is listed and placeable", listOf("a0", "a1", "a4"), order(locked))
        assertEquals(WriteResult.Done(1), place(listOf("a4"), null, "a0", locked))
        // Full order: a2 (missing) and a3 (locked out) keep slots 2 and 3; the visible ones take 0, 1, 4.
        assertEquals(listOf("a4", "a0", "a1"), order(locked))
        assertEquals(listOf("a4", "a0", "a2", "a3", "a1"), w.db.read { EditorQueries.members(this, p, "g:a").map { it.key } })
        assertEquals(listOf("a4", "a0", "a3", "a1"), order(ParentalAccess.OPEN))
        assertEquals("a locked-out anchor is absent", gone, place(listOf("a0"), "a3", null, locked))
    }

    @Test
    fun groupsAfterBeforeAndEndWithHiddenAndLockedOutGroupsKeepingSlots() = runBlocking {
        w.phone(EditorWrite.HideGroups(p, GroupTarget.Keys(setOf("g:c")), true))
        w.db.exec("UPDATE channel_group SET is_adult = 1 WHERE group_key = 'g:d'") // locked out under LOCKED_AUTO
        val locked = ParentalAccess.LOCKED_AUTO
        assertEquals(WriteResult.Done(1), w.phone(EditorWrite.PlaceGroups(p, listOf("g:e"), "g:a", null), locked))
        assertEquals(listOf("g:a", "g:e", "g:b", "g:c", "g:d"), w.groupOrder())
        assertEquals(WriteResult.Done(1), w.phone(EditorWrite.PlaceGroups(p, listOf("g:a"), null, null), locked))
        assertEquals(listOf("g:e", "g:b", "g:c", "g:d", "g:a"), w.groupOrder())
        assertEquals(WriteResult.Done(1), w.phone(EditorWrite.PlaceGroups(p, listOf("g:a"), "zz", "g:b"), locked))
        assertEquals("N2", listOf("g:e", "g:a", "g:b", "g:c", "g:d"), w.groupOrder())
        assertEquals("a hidden group is placeable", WriteResult.Done(1), w.phone(EditorWrite.PlaceGroups(p, listOf("g:c"), null, "g:e"), locked))
        assertEquals(listOf("g:c", "g:e", "g:a", "g:b", "g:d"), w.groupOrder())
        assertEquals("a locked-out block key is dropped", gone, w.phone(EditorWrite.PlaceGroups(p, listOf("g:d"), null, null), locked))
        assertEquals("a locked-out anchor is absent", gone, w.phone(EditorWrite.PlaceGroups(p, listOf("g:a"), "g:d", null), locked))
        assertEquals(gone, w.phone(EditorWrite.PlaceGroups(p, listOf("g:a"), "zz", "yy"), locked))
        assertEquals(listOf("g:c", "g:e", "g:a", "g:b", "g:d"), w.groupOrder())
        // Without a PIN (or OPEN) nothing is locked out: g:d is placeable.
        assertEquals(WriteResult.Done(1), w.phone(EditorWrite.PlaceGroups(p, listOf("g:d"), null, "g:c"), ParentalAccess.FILTERED_NO_PIN))
        assertEquals(listOf("g:d", "g:c", "g:e", "g:a", "g:b"), w.groupOrder())
    }
}
