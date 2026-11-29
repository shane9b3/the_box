package app.thebox.data.editor

import app.thebox.core.editor.EditorWrite
import app.thebox.core.editor.WriteResult
import app.thebox.data.repo.writeTransaction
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
 * docs/design/m6-phone-editor.md §10.2 `CustomGroupRuleTest` (review S14): CreateGroup and RenameGroup of a custom group
 * run the group half of the hide-rule pass inside the write: `rule_hidden` and `Done.ruleHidden` = the matching pattern.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CustomGroupRuleTest {
    private lateinit var w: EditorWorld
    private val p get() = w.p

    @Before fun setUp() = runBlocking<Unit> {
        w = EditorWorld()
        w.group("g:a", "Alpha")
        w.rule("nope", enabled = false)
        w.rule("^xxx", regex = true)
        w.rule("sport")
        w.rule("picks") // a later rule: the first match (by id) is reported
        w.rule("Kids", groupName = false) // a channel-name rule never hides a group
    }

    @After fun tearDown() = w.close()

    private suspend fun ruleHidden(key: String) = w.db.strings("SELECT rule_hidden FROM channel_group WHERE group_key = ?", key).single()

    @Test
    fun createAndRenameApplyTheGroupRules() = runBlocking {
        val k = w.customKey()
        assertEquals(WriteResult.Done(1, ruleHidden = "sport"), w.phone(EditorWrite.CreateGroup(p, k, "Sports picks")))
        assertEquals("1", ruleHidden(k))
        assertEquals("hidden on the TV too", true, w.repo.groups(p, false, app.thebox.core.parental.ParentalAccess.OPEN).keys.none { it == k })
        assertEquals(WriteResult.Done(1, ruleHidden = null), w.phone(EditorWrite.RenameGroup(p, k, "Kids corner")))
        assertEquals("a rename away from the rule shows it again", "0", ruleHidden(k))
        assertEquals(WriteResult.Done(1, ruleHidden = "^xxx"), w.phone(EditorWrite.RenameGroup(p, k, "XXX late")))
        assertEquals("1", ruleHidden(k))
        val k2 = w.customKey()
        assertEquals(WriteResult.Done(1, ruleHidden = null), w.phone(EditorWrite.CreateGroup(p, k2, "Nope news")))
        assertEquals("a disabled rule does not count", "0", ruleHidden(k2))
        // A provider group's rename leaves its flag to the pass (unchanged).
        assertEquals(WriteResult.Done(1), w.phone(EditorWrite.RenameGroup(p, "g:a", "Sport")))
        assertEquals("0", ruleHidden("g:a"))
    }

    @Test
    fun theRefreshPassAgreesWithTheWrite() = runBlocking {
        val k = w.customKey()
        w.phone(EditorWrite.CreateGroup(p, k, "My sport"))
        w.db.writeTransaction { app.thebox.data.rules.RuleHiddenPass.run(this, p) }
        assertEquals("1", ruleHidden(k))
    }
}
