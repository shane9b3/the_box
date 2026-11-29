package app.thebox.data.db

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.platform.app.InstrumentationRegistry
import app.thebox.data.guide.exec
import kotlinx.coroutines.Dispatchers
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
import java.io.File

/**
 * library.db v6 → v7 (docs/design/m6-phone-editor.md §3.1): exactly one column, `channel_group.custom` (NOT NULL DEFAULT
 * 0, so every existing group stays a provider group), no other table touched, every user row kept, and the migrated file
 * opens through the production builder and reads custom rows.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Migration6To7Test {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var file: File

    @Before fun setUp() {
        file = context.getDatabasePath("m67-${System.nanoTime()}.db")
        file.parentFile?.mkdirs()
        file.delete()
    }

    @After fun tearDown() { context.deleteDatabase(file.name) }

    @Test
    fun addsTheCustomColumnAndKeepsEveryRow() {
        val helper = MigrationTestHelper(instrumentation, file, AndroidSQLiteDriver(), LibraryDatabase::class)
        var v6TableSql: Map<String, String> = emptyMap()
        var v6Indexes: Map<String, String> = emptyMap()
        var v6GroupColumns: List<String> = emptyList()
        helper.createDatabase(6).closing { c ->
            c.execSQL(
                "INSERT INTO playlist(id, name, type, credential_ref, display_source, sort_index, created_at, uid) " +
                    "VALUES (1, 'P', 'XTREAM', 'r1', 'h', 0, 1, 'u1')",
            )
            c.execSQL("INSERT INTO channel_group(id, playlist_id, kind, group_key, name, sort_index, is_adult, missing_since, rule_hidden) VALUES (10, 1, 0, 'xcat:1', 'News', 0, 0, NULL, 0)")
            c.execSQL("INSERT INTO channel_group(id, playlist_id, kind, group_key, name, sort_index, is_adult, missing_since, rule_hidden) VALUES (11, 1, 0, 'xcat:2', 'Adult', 1, 1, 5, 1)")
            c.execSQL("INSERT INTO group_prefs(playlist_id, kind, group_key, hidden, locked, custom_sort_index, custom_name, updated_at) VALUES (1, 0, 'xcat:2', 1, 1, 0, 'Late', 2)")
            c.execSQL("INSERT INTO channel_prefs(playlist_id, stable_key, hidden, custom_name, watch_count, updated_at, custom_group_key, custom_sort_index) VALUES (1, 'xc:9', 0, 'Mine', 2, 4, 'xcat:2', 3)")
            v6TableSql = c.tableSql()
            v6Indexes = c.indexSql()
            v6GroupColumns = c.columns("channel_group")
        }
        helper.runMigrationsAndValidate(7, Migrations.ALL.toList()).closing { c ->
            val v7TableSql = c.tableSql()
            for (t in v6TableSql.keys - "channel_group") assertEquals(t, v6TableSql[t], v7TableSql[t])
            assertEquals("no index changed", v6Indexes, c.indexSql())
            assertEquals(listOf("custom"), c.columns("channel_group") - v6GroupColumns.toSet())
            c.prepare("SELECT id, group_key, name, sort_index, is_adult, COALESCE(missing_since, -1), rule_hidden, custom FROM channel_group ORDER BY id").use { st ->
                val rows = buildList { while (st.step()) add((0 until 8).joinToString("|") { st.getText(it) }) }
                assertEquals(listOf("10|xcat:1|News|0|0|-1|0|0", "11|xcat:2|Adult|1|1|5|1|0"), rows)
            }
            c.prepare("SELECT hidden, locked, custom_sort_index, custom_name FROM group_prefs").use { st ->
                assertTrue(st.step()); assertEquals("1|1|0|Late", (0 until 4).joinToString("|") { st.getText(it) })
            }
            c.prepare("SELECT custom_name, custom_group_key, custom_sort_index, watch_count FROM channel_prefs WHERE stable_key = 'xc:9'").use { st ->
                assertTrue(st.step()); assertEquals("Mine|xcat:2|3|2", (0 until 4).joinToString("|") { st.getText(it) })
            }
        }
        val db = LibraryDatabase.build(context, Dispatchers.IO, AndroidSQLiteDriver(), file.name)
        try {
            runBlocking {
                val all = db.groupDao().all(1)
                assertEquals(listOf(false, false), all.map { it.custom })
                db.exec("INSERT INTO channel_group(playlist_id, kind, group_key, name, sort_index, is_adult, custom) VALUES (1, 0, 'u:aaaaaaaaaaaaaaaa', 'Picks', -1, 0, 1)")
                val listed = db.groupDao().groups(1, 0, true).first()
                assertEquals("a custom row reads back through the entity", true, listed.single { it.group.groupKey == "u:aaaaaaaaaaaaaaaa" }.group.custom)
                assertFalse(listed.single { it.group.groupKey == "xcat:1" }.group.custom)
            }
        } finally {
            db.close()
        }
    }

    private fun SQLiteConnection.tableSql(): Map<String, String> =
        prepare("SELECT name, sql FROM sqlite_master WHERE type = 'table' AND sql IS NOT NULL").use { st ->
            buildMap { while (st.step()) put(st.getText(0), st.getText(1)) }
        }

    private fun SQLiteConnection.indexSql(): Map<String, String> =
        prepare("SELECT name, sql FROM sqlite_master WHERE type = 'index' AND sql IS NOT NULL").use { st ->
            buildMap { while (st.step()) put(st.getText(0), st.getText(1)) }
        }

    private fun SQLiteConnection.columns(table: String): List<String> =
        prepare("SELECT name FROM pragma_table_info('$table')").use { st -> buildList { while (st.step()) add(st.getText(0)) } }

    private inline fun <R> SQLiteConnection.closing(block: (SQLiteConnection) -> R): R = try {
        block(this)
    } finally {
        close()
    }
}
