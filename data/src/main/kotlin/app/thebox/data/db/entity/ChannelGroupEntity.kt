package app.thebox.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Refresh-owned, except `custom = 1` rows (user data, docs/design/m6-phone-editor.md §3.1: made and deleted by the
 * channel editor, never marked missing or purged by a refresh, backed up as `custom_group`). Identity = (playlist_id,
 * kind, group_key). RADIO shares LIVE groups (kind stored as 0).
 */
@Entity(
    tableName = "channel_group",
    foreignKeys = [ForeignKey(entity = PlaylistEntity::class, parentColumns = ["id"], childColumns = ["playlist_id"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["playlist_id", "kind", "group_key"], unique = true, name = "index_channel_group_identity")],
)
data class ChannelGroupEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "playlist_id") val playlistId: Long,
    val kind: Int,
    /** "xcat:<id>" | "g:<forGroup(name)>" | "g:" | "u:<16 base32>" (custom, [custom]) */
    @ColumnInfo(name = "group_key") val groupKey: String,
    val name: String,
    @ColumnInfo(name = "sort_index") val sortIndex: Int,
    @ColumnInfo(name = "is_adult", defaultValue = "0") val isAdult: Boolean = false,
    @ColumnInfo(name = "missing_since") val missingSince: Long? = null,
    /** v4 (docs/design/m5-setup-settings.md §4.2): derived by WP-D's hide-rule pass (never backed up). */
    @ColumnInfo(name = "rule_hidden", defaultValue = "0") val ruleHidden: Boolean = false,
    /**
     * v7 (docs/design/m6-phone-editor.md §3.1): a user-made group. `kind = 0`, `group_key` `u:…`, [name] the user's
     * name (`group_prefs.custom_name` stays NULL), `is_adult = 0`, never missing.
     */
    @ColumnInfo(name = "custom", defaultValue = "0") val custom: Boolean = false,
)
