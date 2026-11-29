package app.thebox.data.db

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import app.thebox.data.db.dao.ChannelDao
import app.thebox.data.db.dao.ChannelPrefsDao
import app.thebox.data.db.dao.CredentialDao
import app.thebox.data.db.dao.EpgMappingDao
import app.thebox.data.db.dao.EpgMatchDao
import app.thebox.data.db.dao.EpgSourceDao
import app.thebox.data.db.dao.FavouriteDao
import app.thebox.data.db.dao.GroupDao
import app.thebox.data.db.dao.MaintenanceDao
import app.thebox.data.db.dao.PlaylistDao
import app.thebox.data.db.dao.RefreshLogDao
import app.thebox.data.db.dao.ReminderDao
import app.thebox.data.db.dao.XtreamAccountDao
import app.thebox.data.db.entity.AppSettingEntity
import app.thebox.data.db.entity.ChannelEntity
import app.thebox.data.db.entity.HideRuleEntity
import app.thebox.data.db.entity.ChannelFtsEntity
import app.thebox.data.db.entity.ChannelGroupEntity
import app.thebox.data.db.entity.ChannelPrefsEntity
import app.thebox.data.db.entity.CredentialEntity
import app.thebox.data.db.entity.EpgMappingEntity
import app.thebox.data.db.entity.EpgMatchEntity
import app.thebox.data.db.entity.EpgSourceEntity
import app.thebox.data.db.entity.FavouriteEntity
import app.thebox.data.db.entity.FavouriteListEntity
import app.thebox.data.db.entity.GroupPrefsEntity
import app.thebox.data.db.entity.PlaylistEntity
import app.thebox.data.db.entity.PurgedKeyEntity
import app.thebox.data.db.entity.RefreshLogEntity
import app.thebox.data.db.entity.ReminderEntity
import app.thebox.data.db.entity.StreamSourceEntity
import app.thebox.data.db.entity.XtreamAccountEntity
import kotlinx.coroutines.CoroutineDispatcher

/**
 * library.db (docs/design/m1-data-layer.md §2.1). Room 2.8.5 on the bundled SQLite driver, WAL.
 * No open callback: Room's open delegate enables foreign keys on every pooled connection (§2.1.3, S2).
 * Migration policy: [Migrations].
 *
 * v2 (docs/design/m2-playback-core.md §2.10, review S10): additive `channel_prefs.playback_flags`,
 * `channel_prefs.fps_milli` and `playlist.xtream_output_learned`, auto-migrated (three `ALTER TABLE … ADD COLUMN`s,
 * no table rebuild).
 *
 * v3 (docs/design/m3-guide.md §2.9): additive `channel.display_name`, `playlist.name_prefix_{mode,custom,ver}`,
 * `reminder.shift_min` and the reverse-lookup indexes `index_epg_match_ref`/`index_epg_mapping_ref`, by the
 * hand-written [Migrations.MIGRATION_2_3] (five `ALTER TABLE … ADD COLUMN`s and two `CREATE INDEX`es, no table
 * rebuild; an `@AutoMigration` would rebuild the two indexed tables).
 *
 * v4 (docs/design/m5-setup-settings.md §4.2): `app_setting` and `hide_rule`, derived `rule_hidden` on `channel` and
 * `channel_group`, `playlist.uid` (backfilled, unique) and `playlist.hide_rules_ver`, by the hand-written
 * [Migrations.MIGRATION_3_4] (no table rebuild).
 *
 * v5 (docs/design/m6-channel-editor.md §3.6): `channel_prefs.custom_group_key` (Move to group) and
 * `index_channel_prefs_group`, by the hand-written [Migrations.MIGRATION_4_5] (no table rebuild).
 *
 * v6 (docs/design/m6-event-channels.md §4.5): `playlist.hide_empty_events`, `refresh_interval_auto`, `event_zone`,
 * `event_zone_n` and `event_count`, by the hand-written [Migrations.MIGRATION_5_6] (`ADD COLUMN` only, no rebuild).
 *
 * v7 (docs/design/m6-phone-editor.md §3.1): `channel_group.custom` (user-made groups, key `u:…`), by the hand-written
 * [Migrations.MIGRATION_6_7] (`ADD COLUMN` only, no rebuild).
 */
@Database(
    version = LibraryDatabase.VERSION,
    exportSchema = true,
    autoMigrations = [AutoMigration(from = 1, to = 2)],
    entities = [
        PlaylistEntity::class,
        CredentialEntity::class,
        XtreamAccountEntity::class,
        ChannelGroupEntity::class,
        ChannelEntity::class,
        ChannelFtsEntity::class,
        StreamSourceEntity::class,
        GroupPrefsEntity::class,
        ChannelPrefsEntity::class,
        FavouriteListEntity::class,
        FavouriteEntity::class,
        EpgSourceEntity::class,
        EpgMappingEntity::class,
        EpgMatchEntity::class,
        ReminderEntity::class,
        RefreshLogEntity::class,
        PurgedKeyEntity::class,
        // v4 (docs/design/m5-setup-settings.md §4.2)
        AppSettingEntity::class,
        HideRuleEntity::class,
    ],
)
@TypeConverters(Converters::class)
abstract class LibraryDatabase : RoomDatabase() {
    abstract fun playlistDao(): PlaylistDao
    abstract fun credentialDao(): CredentialDao
    abstract fun xtreamAccountDao(): XtreamAccountDao
    abstract fun groupDao(): GroupDao
    abstract fun channelDao(): ChannelDao
    abstract fun favouriteDao(): FavouriteDao
    abstract fun channelPrefsDao(): ChannelPrefsDao
    abstract fun epgSourceDao(): EpgSourceDao
    abstract fun epgMappingDao(): EpgMappingDao
    abstract fun epgMatchDao(): EpgMatchDao
    abstract fun reminderDao(): ReminderDao
    abstract fun refreshLogDao(): RefreshLogDao
    abstract fun maintenanceDao(): MaintenanceDao
    // M5 commit 0 (docs/design/m5-setup-settings.md §1.3a): signatures; the named WPs write the real queries.
    abstract fun appSettingDao(): app.thebox.data.db.dao.AppSettingDao
    abstract fun hideRuleDao(): app.thebox.data.db.dao.HideRuleDao
    abstract fun hiddenChannelsDao(): app.thebox.data.db.dao.HiddenChannelsDao
    abstract fun groupAdminDao(): app.thebox.data.db.dao.GroupAdminDao
    // M6 (docs/design/m6-channel-editor.md §3.5): the channel editor's column-targeted writes.
    abstract fun editorDao(): app.thebox.data.db.dao.EditorDao

    companion object {
        const val VERSION = 7
        const val NAME = "library.db"

        /** Production builder (§2.1.3). Tests pass `AndroidSQLiteDriver` (Robolectric) instead. */
        fun build(
            context: Context,
            io: CoroutineDispatcher,
            driver: SQLiteDriver = BundledSQLiteDriver(),
            name: String? = NAME,
        ): LibraryDatabase {
            val builder = if (name == null) {
                Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java)
            } else {
                Room.databaseBuilder(context, LibraryDatabase::class.java, name)
            }
            return builder
                .setDriver(driver)
                .setQueryCoroutineContext(io)
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .addMigrations(*Migrations.ALL)
                .build()
        }
    }
}
