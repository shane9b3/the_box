package app.thebox.data.editor

import app.thebox.core.editor.EditorWrite
import app.thebox.core.editor.GroupSort
import app.thebox.core.parental.ParentalAccess
import app.thebox.data.guide.exec
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * docs/design/m6-phone-editor.md §10.2 `CustomGroupOrderTest` (review S7): three custom groups after Sort › Provider
 * order are in the same order in `GroupDao.groups`, `GroupDao.panelGroups` and the editor's `groupKeys`, also when their
 * `sort_index` ties (a restore or a hand edit): `g.id` breaks it everywhere.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CustomGroupOrderTest {
    private lateinit var w: EditorWorld
    private val p get() = w.p

    @Before fun setUp() = runBlocking<Unit> {
        w = EditorWorld()
        w.group("g:a", "Alpha", sort = 0)
        w.group("g:b", "Beta", sort = 1)
        w.channel("a1", "g:a", 0)
        w.channel("b1", "g:b", 1)
    }

    @After fun tearDown() = w.close()

    private suspend fun orders(): Triple<List<String>, List<String>, List<String>> = Triple(
        w.db.groupDao().groups(p, 0, true).first().map { it.group.groupKey },
        w.db.groupDao().panelGroups(p, 0, ParentalAccess.OPEN.ordinal).first().map { it.group.groupKey },
        w.groupOrder(),
    )

    @Test
    fun sameOrderEverywhereAfterProviderOrder() = runBlocking {
        val keys = List(3) { w.customKey() }
        keys.forEachIndexed { i, k ->
            w.phone(EditorWrite.CreateGroup(p, k, "C$i"))
            // Non-empty so the guide's readers list them (GroupDao.groups / panelGroups skip nothing, but the guide does).
            w.channel("c$i", null, 10 + i)
            w.phone(EditorWrite.MoveChannels(p, app.thebox.core.editor.ChannelTarget.Keys(setOf("c$i")), k))
        }
        w.write(EditorWrite.ReorderGroups(p, listOf("g:b"), 0)) // a custom order …
        w.write(EditorWrite.SortGroups(p, GroupSort.PROVIDER)) // … cleared again
        val expected = keys.reversed() + listOf("g:a", "g:b")
        val (groups, panel, editor) = orders()
        assertEquals("GroupDao.groups", expected, groups)
        assertEquals("GroupDao.panelGroups", expected, panel)
        assertEquals("EditorQueries.groupKeys", expected, editor)
    }

    @Test
    fun tiedSortIndexesBreakByIdEverywhere() = runBlocking {
        val keys = List(3) { w.customKey() }
        keys.forEachIndexed { i, k -> w.phone(EditorWrite.CreateGroup(p, k, "C$i")) }
        w.db.exec("UPDATE channel_group SET sort_index = -1 WHERE custom = 1")
        val expected = keys + listOf("g:a", "g:b")
        val (groups, panel, editor) = orders()
        assertEquals(expected, groups)
        assertEquals(expected, panel)
        assertEquals(expected, editor)
    }
}
