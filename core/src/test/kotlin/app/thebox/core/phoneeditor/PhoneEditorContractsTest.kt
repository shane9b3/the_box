package app.thebox.core.phoneeditor

import app.thebox.core.parental.ParentalAccess
import app.thebox.core.parental.ParentalPolicy
import app.thebox.core.parental.ParentalState
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.Test

/** Phone editor commit 0 (docs/design/m6-phone-editor.md §3.6, §5.1): the pure wire and access contracts. */
class PhoneEditorContractsTest {
    private val secret = ByteArray(32) { it.toByte() }

    @Test fun `handle matches the reference vector and its format`() {
        // Python: hmac.new(bytes(range(32)), struct.pack('>q', 42) + key, sha256).digest()[:16], urlsafe b64, no padding.
        val h = PhoneEditorWire.handle(secret, 42, "tvg:bbc1.uk|bbc one")
        assertEquals("lSRi-vbkGy_qKMjRtVNJfg", h)
        assertEquals(PhoneEditorWire.HANDLE_CHARS, h.length)
        assertTrue(PhoneEditorWire.isHandle(h))
    }

    @Test fun `handle depends on secret, playlist and key`() {
        val a = PhoneEditorWire.handle(secret, 1, "xc:1")
        assertNotEquals(a, PhoneEditorWire.handle(secret, 2, "xc:1"))
        assertNotEquals(a, PhoneEditorWire.handle(secret, 1, "xc:2"))
        assertNotEquals(a, PhoneEditorWire.handle(ByteArray(32), 1, "xc:1"))
    }

    @Test fun `handle and rid formats`() {
        assertFalse(PhoneEditorWire.isHandle("tvg:bbc1.uk|bbc one"))
        assertFalse(PhoneEditorWire.isHandle("abc"))
        assertTrue(PhoneEditorWire.isRid("AbCd-_0123456789"))
        assertFalse(PhoneEditorWire.isRid("AbCd-_012345678!"))
        assertFalse(PhoneEditorWire.isRid("short"))
    }

    private fun state(pinSet: Boolean, unlocked: Boolean, auto: Boolean, lost: Boolean = false) =
        ParentalState(pinSet, unlocked, ParentalPolicy(autoLockAdult = auto), pinLostToKeyReset = lost)

    @Test fun `a PIN set always gives a locked access, also while the TV is unlocked`() {
        assertEquals(ParentalAccess.LOCKED_AUTO, PhoneEditorAccess.of(state(pinSet = true, unlocked = true, auto = true)))
        assertEquals(ParentalAccess.LOCKED_AUTO, PhoneEditorAccess.of(state(pinSet = true, unlocked = false, auto = true)))
        assertEquals(ParentalAccess.LOCKED_MANUAL_ONLY, PhoneEditorAccess.of(state(pinSet = true, unlocked = true, auto = false)))
        assertEquals(ParentalAccess.LOCKED_MANUAL_ONLY, PhoneEditorAccess.of(state(pinSet = true, unlocked = false, auto = false)))
    }

    @Test fun `no PIN gives the TV's no-PIN access`() {
        for (s in listOf(state(false, false, true), state(false, false, false), state(false, false, false, lost = true), state(false, true, true))) {
            assertEquals(s.access, PhoneEditorAccess.of(s))
        }
        assertEquals(ParentalAccess.FILTERED_NO_PIN, PhoneEditorAccess.of(state(false, false, true)))
        assertEquals(ParentalAccess.OPEN, PhoneEditorAccess.of(state(false, false, false)))
    }
}
