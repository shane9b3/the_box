package app.thebox.data.setup

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The phone pages (docs/design/m6-phone-editor.md 10.3): the LAN server's strict CSP, its 4-sockets-per-address cap
 * (review B2) and the wordmark stay true. Reads the asset files straight from the source tree.
 */
class PhoneAssetsTest {
    private val dir: File = listOf("src/main/assets/phone", "data/src/main/assets/phone").map(::File).first { it.isDirectory }
    private val wordmark: File = listOf("../ui/src/main/res/drawable/wordmark.xml", "ui/src/main/res/drawable/wordmark.xml").map(::File).first { it.isFile }
    private val htmls = listOf("pair.html", "app.html", "editor.html")
    private val jss = listOf("pair.js", "app.js", "editor.js", "editor-core.js")

    private fun text(name: String) = File(dir, name).readText()

    /** Routes PhoneApi serves (design 6); each must exist as a file. */
    @Test
    fun everyRoutedAssetExists() {
        for (f in htmls + jss + "app.css") assertTrue("missing $f", File(dir, f).isFile)
    }

    @Test
    fun atMostThreeSubResourcesPerPage() {
        val tag = Regex("""<(link|script|img|source|iframe)\b[^>]*?\b(?:src|href)="([^"]*)"""")
        for (h in htmls) {
            val refs = tag.findAll(text(h)).map { it.groupValues[2] }.filter { !it.startsWith("data:") && !it.startsWith("#") }.toList()
            assertTrue("$h has ${refs.size} sub-resources: $refs", refs.size <= 3)
            refs.forEach { assertTrue("$h: $it must be same-origin and absolute-path", it.startsWith("/") && !it.startsWith("//")) }
        }
        assertEquals(3, tag.findAll(text("editor.html")).count { !it.groupValues[2].startsWith("data:") })
    }

    @Test
    fun htmlHasNoInlineScriptStyleOrHandlers() {
        for (h in htmls) {
            val t = text(h)
            assertFalse("$h: inline <script>", Regex("""<script(?![^>]*\bsrc=)""").containsMatchIn(t))
            assertFalse("$h: <style>", t.contains("<style"))
            assertFalse("$h: style=", Regex("""\sstyle\s*=""").containsMatchIn(t))
            assertFalse("$h: on...= handler", Regex("""\son[a-z]+\s*=""").containsMatchIn(t))
            assertFalse("$h: javascript:", t.contains("javascript:"))
        }
    }

    @Test
    fun jsNeverWritesMarkupOrStyleAttributes() {
        for (j in jss) {
            val t = text(j)
            for (bad in listOf(".innerHTML", "insertAdjacentHTML", "setAttribute('style'", "setAttribute(\"style\"", "style=\"", "document.write", "eval(", "new Function(")) {
                assertFalse("$j uses $bad", t.contains(bad))
            }
        }
    }

    @Test
    fun everyIdJsLooksUpExistsInItsHtml() {
        val pairs = mapOf("pair.js" to "pair.html", "app.js" to "app.html", "editor.js" to "editor.html")
        val lookup = Regex("""(?:\$|getElementById)\(\s*'([A-Za-z0-9_-]+)'\s*\)""")
        for ((js, html) in pairs) {
            val h = text(html)
            for (m in lookup.findAll(text(js))) {
                val id = m.groupValues[1]
                assertTrue("$js looks up #$id, which is not in $html", h.contains("id=\"$id\""))
            }
        }
    }

    @Test
    fun existingSetupIdsAreKept() {
        val app = text("app.html")
        for (id in listOf("status", "statusmsg", "tabs", "p-xtream", "x-send", "m-send", "m-fsend", "l-send", "r-send", "r-psend", "b-send", "b-link", "g-link", "n-form", "n-send", "msg", "f-netfolder")) {
            assertTrue("app.html lost #$id", app.contains("id=\"$id\""))
        }
        val pair = text("pair.html")
        for (id in listOf("form", "code", "go", "msg")) assertTrue("pair.html lost #$id", pair.contains("id=\"$id\""))
    }

    @Test
    fun inlineWordmarkEqualsTheAppsWordmark() {
        val want = Regex("""android:pathData="([^"]+)"""").find(wordmark.readText())!!.groupValues[1]
        for (h in htmls) {
            val svg = Regex("""<svg class="logo"[^>]*>\s*<path[^>]*\sd="([^"]+)"""").find(text(h))
            assertTrue("$h has no inline wordmark", svg != null)
            assertEquals("$h wordmark path differs from wordmark.xml", want, svg!!.groupValues[1])
            assertTrue("$h: aria-label", text(h).contains("aria-label=\"The Box\""))
        }
    }

    @Test
    fun noExternalHostsAnywhere() {
        for (f in htmls + jss + "app.css") {
            val t = text(f)
            // the w3.org svg namespace is not used; any other absolute URL would be blocked by the CSP anyway
            assertFalse("$f references http(s) host", Regex("""https?://[a-z0-9.-]+\.[a-z]{2,}""", RegexOption.IGNORE_CASE).containsMatchIn(t.replace("http://panel.example.com:8080", "")))
        }
    }

    @Test
    fun themeTokensAndReducedMotion() {
        val css = text("app.css")
        for (t in listOf("--canvas:#0A0D13", "--accent:#5CA8F2", "--fg:#EEF1F6", "prefers-reduced-motion", ":focus-visible", "touch-action:none")) assertTrue("app.css lacks $t", css.contains(t))
        assertFalse(".brand is gone", css.contains(".brand"))
        assertFalse("no real-time blur", css.contains("blur(") || css.contains("backdrop-filter"))
    }
}
