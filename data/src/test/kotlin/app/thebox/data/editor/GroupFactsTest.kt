package app.thebox.data.editor

import app.thebox.core.editor.EditorWrite
import app.thebox.core.editor.GroupFact
import app.thebox.core.editor.GroupTarget
import app.thebox.core.parental.ParentalAccess
import app.thebox.data.guide.exec
import app.thebox.data.repo.writeTransaction
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * docs/design/m6-phone-editor.md §10.2 `GroupFactsTest` (§3.4 `groupFacts`, N1): the user's order, hidden by the user or a
 * rule, locked out per access (the `accessOrdinal` convention: nothing with no PIN), missing groups left out, 5,000 cap.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GroupFactsTest {
    private lateinit var w: EditorWorld
    private val p get() = w.p

    @Before fun setUp() = runBlocking<Unit> {
        w = EditorWorld()
        w.group("g:a", "Alpha", sort = 0)
        w.group("g:x", "Adult", sort = 1, adult = true)
        w.group("g:m", "Manual", sort = 2)
        w.group("g:h", "Hidden", sort = 3)
        w.group("g:r", "Ruled", sort = 4)
        w.group("g:gone", "Gone", sort = 5)
        w.db.exec("UPDATE channel_group SET missing_since = 1 WHERE group_key = 'g:gone'")
        w.db.exec("UPDATE channel_group SET rule_hidden = 1 WHERE group_key = 'g:r'")
        w.write(EditorWrite.LockGroups(p, GroupTarget.Keys(setOf("g:m")), true))
        w.write(EditorWrite.HideGroups(p, GroupTarget.Keys(setOf("g:h")), true))
        w.write(EditorWrite.RenameGroup(p, "g:a", "Mine"))
    }

    @After fun tearDown() = w.close()

    @Test
    fun orderHiddenAndLockedOutPerAccess() = runBlocking {
        val k = w.customKey()
        w.phone(EditorWrite.CreateGroup(p, k, "Custom"))
        w.write(EditorWrite.ReorderGroups(p, listOf("g:h"), 1)) // custom order: k, h, a, x, m, r
        fun f(key: String, name: String, custom: Boolean = false, hidden: Boolean = false, lockedOut: Boolean = false) = GroupFact(key, name, custom, hidden, lockedOut)
        val open = listOf(
            f(k, "Custom", custom = true), f("g:h", "Hidden", hidden = true), f("g:a", "Mine"), f("g:x", "Adult"), f("g:m", "Manual"),
            f("g:r", "Ruled", hidden = true),
        )
        assertEquals(open, w.repo.groupFacts(p, ParentalAccess.OPEN))
        assertEquals("no PIN: nothing locked out", open, w.repo.groupFacts(p, ParentalAccess.FILTERED_NO_PIN))
        suspend fun lockedOut(access: ParentalAccess) = w.repo.groupFacts(p, access).filter { it.lockedOut }.map { it.groupKey }
        assertEquals(listOf("g:x", "g:m"), lockedOut(ParentalAccess.LOCKED_AUTO))
        assertEquals("manual only: no adult detection", listOf("g:m"), lockedOut(ParentalAccess.LOCKED_MANUAL_ONLY))
        w.write(EditorWrite.LockGroups(p, GroupTarget.Keys(setOf("g:x")), false))
        assertEquals("an explicit unlock wins over adult detection", listOf("g:m"), lockedOut(ParentalAccess.LOCKED_AUTO))
        assertEquals(emptyList<GroupFact>(), w.repo.groupFacts(p + 99, ParentalAccess.OPEN))
    }

    @Test
    fun capsAtFiveThousand() = runBlocking {
        w.db.writeTransaction {
            usePrepared("INSERT INTO channel_group(playlist_id, kind, group_key, name, sort_index, is_adult) VALUES (?, 0, ?, ?, ?, 0)") { st ->
                for (i in 0 until 5_010) {
                    st.bindLong(1, p); st.bindText(2, "g:n$i"); st.bindText(3, "N$i"); st.bindLong(4, 100L + i)
                    st.step(); st.reset(); st.clearBindings()
                }
            }
        }
        val facts = w.repo.groupFacts(p, ParentalAccess.OPEN)
        assertEquals(5_000, facts.size)
        assertEquals("g:a", facts.first().groupKey)
        assertEquals("the user's order, cut at the end", "g:n${5_000 - 6}", facts.last().groupKey)
    }
}
