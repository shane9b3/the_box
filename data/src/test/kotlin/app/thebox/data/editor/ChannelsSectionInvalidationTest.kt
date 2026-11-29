package app.thebox.data.editor

import app.thebox.core.editor.EditorWrite
import app.thebox.core.editor.GroupTarget
import app.thebox.core.settings.PhonePurpose
import app.thebox.core.settings.SectionId
import app.thebox.core.settings.SettingsRoute
import app.thebox.core.settings.tree.BackupTexts
import app.thebox.core.setup.fakes.FakePhoneLink
import app.thebox.core.setup.lan.ServerPhase
import app.thebox.data.rules.ChannelsPagesImpl
import app.thebox.data.rules.HideRulesImpl
import app.thebox.data.work.ImportMutex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The Channels and groups section's invalidations (`ChannelsPagesImpl.invalidations`):
 * - (Phone editor integration) the "Groups … hidden" summary follows edits made in the TV editor or on the phone
 *   (`ChannelEditorRepository.changes`), but only when its counts really change;
 * - (Code review 2026-11-29 K12, review S4) the phone session's state ticking (`lastRequestAtMs`, `expiresAtMs`, every
 *   poll) never invalidates; only a phase or paired-address change does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChannelsSectionInvalidationTest {
    private val w = EditorWorld()
    private val p get() = w.p
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val texts = BackupTexts { k, _ -> k.name }
    private val section = SettingsRoute.Section(SectionId.CHANNELS)

    @After fun tearDown() {
        scope.cancel()
        w.close()
    }

    private fun pages(phone: FakePhoneLink = FakePhoneLink(), editor: Boolean = true) = ChannelsPagesImpl(
        w.db, HideRulesImpl(w.db, ImportMutex(), w.clock), texts, w.settings, w.session, w.clock,
        phone = phone, editor = if (editor) w.repo else null,
    )

    private fun collect(pages: ChannelsPagesImpl): MutableList<SettingsRoute> {
        val seen = CopyOnWriteArrayList<SettingsRoute>()
        scope.launch { pages.invalidations.collect { seen += it } }
        return seen
    }

    private fun waitFor(ms: Long = 5_000, ok: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (ok()) return true
            Thread.sleep(25)
        }
        return ok()
    }

    @Test
    fun anEditorEditThatChangesTheCountsInvalidatesTheSectionOnce() = runBlocking<Unit> {
        w.group("g:a", "Alpha", sort = 0); w.group("g:b", "Beta", sort = 1)
        w.channel("a1", "g:a", 0); w.channel("b1", "g:b", 1)
        val pages = pages()
        pages.page(section, advanced = false) // the section shows playlist p
        val seen = collect(pages)
        Thread.sleep(400) // subscribed, first counts read
        w.phone(EditorWrite.HideGroups(p, GroupTarget.Keys(setOf("g:a")), true))
        assertTrue("a phone hide moves the summary", waitFor { seen.isNotEmpty() })
        Thread.sleep(1_200)
        assertEquals(listOf<SettingsRoute>(section), seen.toList())
        // A rename leaves every count alone: no rebuild.
        w.write(EditorWrite.RenameGroup(p, "g:b", "Bravo"))
        Thread.sleep(1_500)
        assertEquals("no churn on an edit that changes no count", 1, seen.size)
        // The TV editor's hide counts as well.
        w.write(EditorWrite.HideGroups(p, GroupTarget.Keys(setOf("g:b")), true))
        assertTrue(waitFor { seen.size == 2 })
    }

    @Test
    fun theTickingPhoneStateNeverInvalidates() = runBlocking<Unit> {
        val phone = FakePhoneLink()
        val pages = pages(phone, editor = false)
        val seen = collect(pages)
        phone.start(PhonePurpose.CHANNEL_EDITOR, null)
        Thread.sleep(200)
        val base = seen.size
        phone.pair("192.168.1.23")
        assertTrue(waitFor { seen.size == base + 1 })
        // Ten polls: only the request clock and the deadline move.
        repeat(10) { i -> phone.state.value = phone.state.value.copy(lastRequestAtMs = 1_000L * i, expiresAtMs = 99_000L + i); Thread.sleep(20) }
        Thread.sleep(300)
        assertEquals("pairing invalidates once, the polls never", base + 1, seen.size)
        assertEquals(ServerPhase.PAIRED, phone.state.value.phase)
    }
}
