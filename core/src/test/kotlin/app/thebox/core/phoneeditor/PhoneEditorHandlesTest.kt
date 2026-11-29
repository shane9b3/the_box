package app.thebox.core.phoneeditor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [PhoneEditorHandles] (docs/design/m6-phone-editor.md §5.2, review B3): filled only by encoding, LRU, per-session secret. */
class PhoneEditorHandlesTest {
    private val secret = ByteArray(32) { it.toByte() }

    @Test
    fun aHandleIsTheWireHmacAndResolvesOnlyOnceEmitted() {
        val h = PhoneEditorHandles(secret)
        val expected = PhoneEditorWire.handle(secret, 42, "tvg:bbc1.uk|bbc one")
        assertNull(h.resolve(42, expected), "never emitted")
        assertEquals("lSRi-vbkGy_qKMjRtVNJfg", h.encode(42, "tvg:bbc1.uk|bbc one"))
        assertEquals("tvg:bbc1.uk|bbc one", h.resolve(42, expected))
        assertNull(h.resolve(43, expected), "another playlist's handle")
        assertNull(h.resolve(42, "not a handle"))
    }

    @Test
    fun theMapIsAnLru() {
        val h = PhoneEditorHandles(secret, max = 3)
        val a = h.encode(1, "a")
        val b = h.encode(1, "b")
        h.encode(1, "c")
        h.resolve(1, a) // a is used again: b is now the eldest
        h.encode(1, "d")
        assertEquals(3, h.size)
        assertEquals("a", h.resolve(1, a))
        assertNull(h.resolve(1, b), "evicted")
        h.clear()
        assertNull(h.resolve(1, a))
    }

    @Test
    fun everySessionHasItsOwnSecret() {
        val one = PhoneEditorHandles()
        val two = PhoneEditorHandles()
        val x = one.encode(1, "xc:1")
        assertNotEquals(x, two.encode(1, "xc:1"))
        assertNull(two.resolve(1, x))
        assertTrue(PhoneEditorWire.isHandle(x))
        assertEquals(PhoneEditorHandles.SECRET_BYTES, PhoneEditorHandles.newSecret().size)
    }

    /** (Code review 2026-11-29 nit) The default cap is 20,000 entries (memory on a Fire TV Stick), well above what a phone holds. */
    @Test
    fun theDefaultCapIsTwentyThousand() {
        val h = PhoneEditorHandles(secret)
        val first = h.encode(1, "xc:0")
        for (i in 1 until 20_000) h.encode(1, "xc:$i")
        assertEquals(20_000, h.size)
        assertEquals("xc:0", h.resolve(1, first), "the 20,000th entry still fits (and refreshes the first)")
        h.encode(1, "xc:20000")
        assertEquals(20_000, h.size)
        assertNull(h.resolve(1, PhoneEditorWire.handle(secret, 1, "xc:1")), "the eldest went")
        assertTrue(12 * 60 + 500 < 20_000 / 10, "at least 10x what the phone can address at once")
    }
}
