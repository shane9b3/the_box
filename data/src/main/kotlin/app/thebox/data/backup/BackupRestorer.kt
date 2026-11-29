package app.thebox.data.backup

import androidx.room.PooledConnection
import app.thebox.core.backup.BackupCrypto
import app.thebox.core.backup.BackupCryptoException
import app.thebox.core.backup.BackupFormatException
import app.thebox.core.backup.BackupHeader
import app.thebox.core.backup.BackupJson
import app.thebox.core.backup.BackupReader
import app.thebox.core.backup.BackupRecord
import app.thebox.core.backup.MatchTarget
import app.thebox.core.backup.MergePlanner
import app.thebox.core.backup.PlaylistMatch
import app.thebox.core.backup.RestoreFailure
import app.thebox.core.backup.RestoreMode
import app.thebox.core.backup.RestorePreview
import app.thebox.core.backup.RestoreResult
import app.thebox.core.common.BoxLog
import app.thebox.core.common.Outcome
import app.thebox.core.editor.GroupNames
import app.thebox.core.identity.GroupKeys
import app.thebox.core.settings.SettingsStore
import app.thebox.core.source.PlaylistType
import app.thebox.data.contracts.CredentialStore
import app.thebox.data.contracts.PlaylistSecret
import app.thebox.data.db.LibraryDatabase
import app.thebox.data.db.entity.EpgSourceEntity
import app.thebox.data.repo.bindBool
import app.thebox.data.repo.bindIntOrNull
import app.thebox.data.repo.bindTextOrNull
import app.thebox.data.repo.exec
import app.thebox.data.repo.queryLong
import app.thebox.data.repo.writeTransaction
import app.thebox.data.rules.RuleHiddenPass
import app.thebox.data.work.ImportMutex
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/**
 * Preview and restore of a `.thebox` file (docs/design/m5-setup-settings.md §3.10.4). Three streaming passes, never
 * the whole file in memory: (1) preview/validate (header, every line parses, `End` matches, limits) collecting only
 * the playlists, the settings documents and the secrets record; (2) the passphrase opens the secrets, so a wrong one
 * fails before anything is written; (3) apply under [ImportMutex] in **one** library.db transaction, including
 * `SettingsStore.importInTransaction`. Secrets are written to the credential store before the transaction (the
 * Keystore is not transactional); if the transaction fails, the refs written for this restore are deleted.
 */
internal class BackupRestorer(
    private val db: LibraryDatabase,
    private val creds: CredentialStore,
    private val store: SettingsStore,
    private val importMutex: ImportMutex,
    private val nowMs: () -> Long,
) {
    /** What pass 1 keeps (small: playlists, settings documents, one secrets record). */
    class Scan(
        val header: BackupHeader,
        val headerBytes: ByteArray,
        val playlists: List<BackupRecord.Playlist>,
        val settings: Map<String, JsonElement>,
        val secrets: BackupRecord.Secrets?,
        val records: Int,
    )

    /** Outcome of the apply pass for the follow-up work after commit. */
    class Applied(
        val result: RestoreResult.Done,
        val newPlaylists: List<Long>,
        val reloginPlaylists: List<Long>,
        val affected: List<Long>,
        val carriedLocks: Boolean,
        /** Credential refs replaced by this restore: deleted after the commit. */
        val oldRefs: List<String>,
        /** C-S8: uids of the backup's playlists that carried a group or channel lock, and the locked groups among them. */
        val lockedUids: Set<String> = emptySet(),
        val lockedGroups: Int = 0,
    )

    fun scan(file: File): Scan {
        FileInputStream(file).use { input ->
            val r = BackupReader(input)
            val header = r.readHeader()
            val playlists = ArrayList<BackupRecord.Playlist>()
            val settings = LinkedHashMap<String, JsonElement>()
            var secrets: BackupRecord.Secrets? = null
            var n = 0
            while (true) {
                val rec = r.next() ?: break
                n++
                when (rec) {
                    is BackupRecord.Playlist -> playlists += rec
                    is BackupRecord.Settings -> settings[rec.domain] = rec.json
                    is BackupRecord.Secrets -> if (secrets == null) secrets = rec
                    else -> Unit
                }
            }
            return Scan(header, r.headerBytes, playlists, settings, secrets, n)
        }
    }

    suspend fun preview(file: File): RestorePreview {
        val scan = scan(file)
        val matches = match(scan, null)
        val problems = ArrayList<String>()
        if (scan.header.includesLogins && scan.secrets == null) problems += "logins missing"
        return RestorePreview(scan.header, matches, needsPassphrase = scan.header.includesLogins && scan.secrets != null, problems = problems)
    }

    /** Decrypts the logins; throws [BackupCryptoException] (WRONG_PASSPHRASE / CORRUPT_SECRETS). */
    fun openSecrets(scan: Scan, passphrase: CharArray, isActive: () -> Boolean = { true }): Map<String, PlaylistSecret> {
        val s = scan.secrets ?: return emptyMap()
        val plain = BackupCrypto.open(s, passphrase, scan.headerBytes, isActive)
        try {
            return BackupJson.decodeFromString(BackupExporter.SECRETS_SERIALIZER, plain.decodeToString())
        } catch (e: SerializationException) {
            throw BackupCryptoException(RestoreFailure.CORRUPT_SECRETS, "secrets do not parse")
        } catch (e: IllegalArgumentException) {
            throw BackupCryptoException(RestoreFailure.CORRUPT_SECRETS, "secrets do not parse")
        } finally {
            plain.fill(0)
        }
    }

    private suspend fun match(scan: Scan, secrets: Map<String, PlaylistSecret>?): List<PlaylistMatch> {
        val local = db.playlistDao().all().map { p ->
            val s = if (secrets != null) (creds.get(p.credentialRef) as? Outcome.Ok)?.value else null
            MergePlanner.LocalPlaylist(p.id, p.uid, p.type.name, p.displaySource, s?.urls, s?.username)
        }
        val backup = scan.playlists.map { b ->
            val s = secrets?.get(BackupExporter.secretRef(b.uid))
            MergePlanner.BackupPlaylist(b.uid, b.name, b.type, b.displaySource, s?.urls, s?.username)
        }
        return MergePlanner.match(backup, local)
    }

    suspend fun restore(file: File, passphrase: CharArray?, mode: RestoreMode): Pair<RestoreResult, Applied?> {
        val scan = try {
            scan(file)
        } catch (e: BackupFormatException) {
            return RestoreResult.Failed(e.failure) to null
        } catch (e: IOException) {
            return RestoreResult.Failed(RestoreFailure.IO) to null
        }
        val secrets: Map<String, PlaylistSecret>? = if (scan.secrets != null && passphrase != null && passphrase.isNotEmpty()) {
            try {
                // C-L9: a cancelled restore stops the key derivation.
                val ctx = kotlin.coroutines.coroutineContext
                openSecrets(scan, passphrase) { ctx[kotlinx.coroutines.Job]?.isActive != false }
            } catch (e: BackupCryptoException) {
                return RestoreResult.Failed(e.failure) to null
            }
        } else {
            null
        }
        // Secrets first, each under a fresh ref (deleted again if the transaction fails).
        val written = ArrayList<String>()
        val refFor = HashMap<String, String>() // backup secretRef → new local ref
        val usedRefs = HashSet<String>()
        val applied: Applied = try {
            for ((ref, secret) in secrets.orEmpty()) {
                val newRef = creds.newRef()
                when (val r = creds.put(newRef, secret)) {
                    is Outcome.Ok -> { written += newRef; refFor[ref] = newRef }
                    is Outcome.Err -> BoxLog.w(TAG, "a login could not be stored (${r.error.code}); that playlist asks for it again")
                }
            }
            importMutex.withLock {
                usedRefs.clear()
                // (Review 2026-11-23, L3) Matched under the lock: an import running until now may have changed the playlists.
                val matches = match(scan, secrets)
                db.writeTransaction { apply(this, file, scan, matches, refFor, mode, usedRefs) }
            }
        } catch (e: Exception) {
            // Nothing committed: nothing of the backup reaches memory (D-S4) and the logins written for it go.
            // (Review 2026-11-23, L3) Also when the restore was cancelled: a suspending delete in a cancelled coroutine
            // would end at once and leave the logins behind.
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                runCatching { store.commitImport(committed = false) }
                for (r in written) runCatching { creds.delete(r) }
            }
            if (e is kotlinx.coroutines.CancellationException) throw e
            BoxLog.e(TAG, "restore failed; nothing kept", e)
            val failure = when (e) {
                is BackupFormatException -> e.failure
                else -> RestoreFailure.IO
            }
            return RestoreResult.Failed(failure) to null
        }
        // The transaction committed: the restored playlists now point at the new logins, so from here on nothing is
        // undone. A failed step below is logged and the restore still counts (review 2026-11-23: a throwing cleanup
        // used to delete every new login under the committed rows).
        try {
            // D-S4 (§3.10.4 step 5): the settings documents go live only now that the transaction committed.
            store.commitImport(committed = true)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            BoxLog.e(TAG, "restored settings not applied in memory (they are stored; a restart reads them)", e)
        }
        // Old refs of playlists that got a new login go, and so do logins written for nothing (a USER guide that
        // already existed keeps its own; correctness review F7). One that cannot be deleted stays as an unused row.
        for (r in applied.oldRefs + written.filter { it !in usedRefs }) {
            try {
                creds.delete(r)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                BoxLog.w(TAG, "an unused login could not be deleted (${e.javaClass.simpleName}); it stays unused")
            }
        }
        return applied.result to applied
    }

    private suspend fun apply(
        conn: PooledConnection,
        file: File,
        scan: Scan,
        matches: List<PlaylistMatch>,
        refFor: Map<String, String>,
        mode: RestoreMode,
        usedRefs: MutableSet<String>,
    ): Applied {
        val now = nowMs()
        val idOf = HashMap<String, Long>() // backup uid → local id
        val newIds = ArrayList<Long>()
        val relogin = ArrayList<Long>()
        val oldRefs = ArrayList<String>()
        var added = 0
        var updated = 0
        var needsLogin = 0
        var logins = 0
        val byUid = scan.playlists.associateBy { it.uid }

        for (m in matches) {
            val b = byUid.getValue(m.uid)
            val newRef = refFor[BackupExporter.secretRef(b.uid)]
            val type = PlaylistType.entries.firstOrNull { it.name == b.type } ?: PlaylistType.M3U_URL
            if (m.existingId == null) {
                val ref = newRef ?: creds.newRef()
                usedRefs += ref
                conn.exec(
                    "INSERT INTO playlist(name, type, credential_ref, display_source, sort_index, enabled, needs_reauth, uid, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                ) {
                    bindText(1, b.name); bindText(2, type.name); bindText(3, ref); bindText(4, b.displaySource); bindLong(5, b.sortIndex.toLong())
                    bindBool(6, b.enabled); bindBool(7, newRef == null); bindText(8, b.uid); bindLong(9, now)
                }
                val id = conn.queryLong("SELECT last_insert_rowid()")
                idOf[b.uid] = id
                newIds += id
                added++
                if (newRef == null) needsLogin++ else logins++
            } else {
                val id = m.existingId!!
                idOf[b.uid] = id
                updated++
                // Adopt the backup's uid so the next restore of this file matches by uid (idempotent, §3.10.4).
                val taken = conn.queryLong("SELECT COUNT(*) FROM playlist WHERE uid = ? AND id <> ?") { bindText(1, b.uid); bindLong(2, id) } > 0
                conn.exec("UPDATE playlist SET name = ?, enabled = ?, sort_index = ?" + (if (taken) "" else ", uid = ?") + " WHERE id = ?") {
                    bindText(1, b.name); bindBool(2, b.enabled); bindLong(3, b.sortIndex.toLong())
                    if (taken) bindLong(4, id) else { bindText(4, b.uid); bindLong(5, id) }
                }
                if (newRef != null) {
                    usedRefs += newRef
                    conn.usePrepared("SELECT credential_ref FROM playlist WHERE id = ?") { st -> st.bindLong(1, id); if (st.step()) oldRefs += st.getText(0) }
                    conn.exec("UPDATE playlist SET credential_ref = ?, needs_reauth = 0 WHERE id = ?") { bindText(1, newRef); bindLong(2, id) }
                    relogin += id
                    logins++
                }
            }
            applyPlaylistColumns(conn, idOf.getValue(b.uid), b.settings)
        }
        val affected = idOf.values.distinct()

        if (mode == RestoreMode.REPLACE) clearUserRows(conn, affected)

        // Pass 3: every keyed record, streamed again.
        var rows = 0
        var carriedLocks = false
        val lockedUids = HashSet<String>()
        var lockedGroups = 0
        val listIdOf = HashMap<String, Long>()
        val localOf = HashMap<Long, LocalState?>() // pid → the local playlist's type and refresh_seq, read once per pass
        val problems = HashSet<String>()
        val restoredCustom = HashSet<Long>() // playlists that got a custom group (their hide-rule flag is recomputed below)
        FileInputStream(file).use { input ->
            val r = BackupReader(input)
            r.readHeader()
            while (true) {
                val rec = r.next() ?: break
                when (rec) {
                    is BackupRecord.GroupPref -> {
                        val pid = idOf[rec.playlistUid] ?: run { problems += rec.playlistUid; null } ?: continue
                        conn.exec(
                            "INSERT INTO group_prefs(playlist_id, kind, group_key, hidden, locked, custom_sort_index, custom_name, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?) " +
                                "ON CONFLICT(playlist_id, kind, group_key) DO UPDATE SET hidden = excluded.hidden, locked = excluded.locked, " +
                                "custom_sort_index = excluded.custom_sort_index, custom_name = excluded.custom_name, updated_at = excluded.updated_at",
                        ) {
                            bindLong(1, pid); bindLong(2, rec.kind.toLong()); bindText(3, rec.groupKey); bindBool(4, rec.hidden)
                            if (rec.locked == null) bindNull(5) else bindBool(5, rec.locked!!)
                            bindIntOrNull(6, rec.sortIndex); bindTextOrNull(7, rec.customName); bindLong(8, now)
                        }
                        if (rec.locked == true) { carriedLocks = true; lockedUids += rec.playlistUid; lockedGroups++ }
                        rows++
                    }
                    is BackupRecord.ChannelPref -> {
                        val pid = idOf[rec.playlistUid] ?: run { problems += rec.playlistUid; null } ?: continue
                        val fields = rec.fields.filterKeys { it in MergePlanner.CHANNEL_PREF_COLUMNS }.let { f -> dropDanglingGroup(conn, pid, f) }
                        conn.exec("INSERT OR IGNORE INTO channel_prefs(playlist_id, stable_key, updated_at) VALUES (?, ?, ?)") {
                            bindLong(1, pid); bindText(2, rec.stableKey); bindLong(3, now)
                        }
                        if (fields.isNotEmpty()) {
                            val names = fields.keys.toList()
                            conn.exec("UPDATE channel_prefs SET ${names.joinToString { "$it = ?" }}, updated_at = ? WHERE playlist_id = ? AND stable_key = ?") {
                                names.forEachIndexed { i, n -> bindJson(this, i + 1, fields.getValue(n)) }
                                bindLong(names.size + 1, now); bindLong(names.size + 2, pid); bindText(names.size + 3, rec.stableKey)
                            }
                        }
                        if ((fields["locked"] as? JsonPrimitive)?.let { it.booleanOrNull ?: (it.longOrNull == 1L) } == true) { carriedLocks = true; lockedUids += rec.playlistUid }
                        rows++
                    }
                    is BackupRecord.FavouriteList -> {
                        val existing = conn.usePrepared("SELECT id FROM favourite_list WHERE name = ? ORDER BY id LIMIT 1") { st -> st.bindText(1, rec.name); if (st.step()) st.getLong(0) else null }
                        val id = existing ?: run {
                            conn.exec("INSERT INTO favourite_list(name, sort_index, created_at) VALUES (?, ?, ?)") { bindText(1, rec.name); bindLong(2, rec.sortIndex.toLong()); bindLong(3, now) }
                            conn.queryLong("SELECT last_insert_rowid()")
                        }
                        if (existing != null) conn.exec("UPDATE favourite_list SET sort_index = ? WHERE id = ?") { bindLong(1, rec.sortIndex.toLong()); bindLong(2, id) }
                        listIdOf[rec.key] = id
                        rows++
                    }
                    is BackupRecord.Favourite -> {
                        val pid = idOf[rec.playlistUid] ?: run { problems += rec.playlistUid; null } ?: continue
                        val list = listIdOf[rec.listKey] ?: continue
                        conn.exec(
                            "INSERT INTO favourite(list_id, playlist_id, stable_key, sort_index, added_at) VALUES (?, ?, ?, ?, ?) " +
                                "ON CONFLICT(list_id, playlist_id, stable_key) DO UPDATE SET sort_index = excluded.sort_index",
                        ) { bindLong(1, list); bindLong(2, pid); bindText(3, rec.stableKey); bindLong(4, rec.sortIndex.toLong()); bindLong(5, rec.addedAtMs) }
                        rows++
                    }
                    is BackupRecord.Reminder -> {
                        val pid = idOf[rec.playlistUid] ?: run { problems += rec.playlistUid; null } ?: continue
                        if (!MergePlanner.reminderTravels(0, rec.startMin, now)) continue
                        conn.exec(
                            "INSERT OR IGNORE INTO reminder(playlist_id, stable_key, start_min, end_min, title_hash, title, channel_name, lead_sec, state, created_at, shift_min) " +
                                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?)",
                        ) {
                            bindLong(1, pid); bindText(2, rec.stableKey); bindLong(3, rec.startMin.toLong()); bindLong(4, rec.endMin.toLong()); bindLong(5, rec.titleHash)
                            bindText(6, rec.title); bindText(7, rec.channelName); bindLong(8, rec.leadSec.toLong()); bindLong(9, now); bindLong(10, rec.shiftMin.toLong())
                        }
                        rows++
                    }
                    is BackupRecord.EpgSource -> {
                        // Playlist-derived sources (§3.10.2; docs/design/m5-restore-placeholder-guides.md §1): (a) the
                        // overrides go onto the row the playlist already has; (b) a playlist that never refreshed gets a
                        // placeholder row the first refresh fills in; (c) anything else is skipped.
                        val pid = rec.playlistUid?.let { idOf[it] }
                        if (rec.origin != EpgSourceEntity.ORIGIN_USER && pid != null) {
                            val has = conn.queryLong("SELECT COUNT(*) FROM epg_source WHERE playlist_id = ? AND origin = ? AND ordinal = ?") {
                                bindLong(1, pid); bindText(2, rec.origin); bindLong(3, rec.ordinal.toLong())
                            } > 0
                            if (has) {
                                conn.exec("UPDATE epg_source SET enabled = ?, priority = ?, shift_min = ?, assume_zone = ? WHERE playlist_id = ? AND origin = ? AND ordinal = ?") {
                                    bindBool(1, rec.enabled); bindLong(2, rec.priority.toLong()); bindLong(3, rec.shiftMin.toLong()); bindTextOrNull(4, rec.assumeZone)
                                    bindLong(5, pid); bindText(6, rec.origin); bindLong(7, rec.ordinal.toLong())
                                }
                                rows++
                            } else if (placeholderFits(rec, localOf.getOrPut(pid) { localPlaylist(conn, pid) })) {
                                insertPlaceholder(conn, rec, pid, now)
                                rows++
                            }
                        } else if (rec.origin == EpgSourceEntity.ORIGIN_USER) {
                            rows += restoreUserSource(conn, rec, refFor, now, usedRefs)
                        }
                    }
                    is BackupRecord.EpgMapping -> {
                        val pid = idOf[rec.playlistUid] ?: run { problems += rec.playlistUid; null } ?: continue
                        val sourceId: Long? = rec.sourceKey?.let { key -> resolveSource(conn, key, idOf) ?: return@let -1L }
                        if (sourceId == -1L) continue // the source is not on this TV (yet)
                        conn.exec(
                            "INSERT INTO epg_mapping(playlist_id, stable_key, source_id, xmltv_id, created_at) VALUES (?, ?, ?, ?, ?) " +
                                "ON CONFLICT(playlist_id, stable_key) DO UPDATE SET source_id = excluded.source_id, xmltv_id = excluded.xmltv_id",
                        ) { bindLong(1, pid); bindText(2, rec.stableKey); if (sourceId == null) bindNull(3) else bindLong(3, sourceId); bindTextOrNull(4, rec.xmltvId); bindLong(5, now) }
                        rows++
                    }
                    is BackupRecord.HideRule -> {
                        val pid = idOf[rec.playlistUid] ?: run { problems += rec.playlistUid; null } ?: continue
                        val same = conn.queryLong("SELECT COUNT(*) FROM hide_rule WHERE playlist_id = ? AND target = ? AND pattern = ? AND is_regex = ?") {
                            bindLong(1, pid); bindLong(2, rec.target.toLong()); bindText(3, rec.pattern); bindBool(4, rec.isRegex)
                        }
                        if (same == 0L) {
                            conn.exec("INSERT INTO hide_rule(playlist_id, target, pattern, is_regex, enabled, created_at) VALUES (?, ?, ?, ?, ?, ?)") {
                                bindLong(1, pid); bindLong(2, rec.target.toLong()); bindText(3, rec.pattern); bindBool(4, rec.isRegex); bindBool(5, rec.enabled); bindLong(6, now)
                            }
                            conn.exec("UPDATE playlist SET hide_rules_ver = hide_rules_ver + 1 WHERE id = ?") { bindLong(1, pid) }
                        }
                        rows++
                    }
                    is BackupRecord.CustomGroup -> {
                        // (docs/design/m6-phone-editor.md §3.5) A user-made group. Only `u:` keys: anything else would
                        // plant a row the refresh owns. An existing custom row takes the file's name and order; a
                        // provider row with the same key (impossible by construction) is left alone.
                        val pid = idOf[rec.playlistUid] ?: run { problems += rec.playlistUid; null } ?: continue
                        if (!GroupKeys.isCustom(rec.groupKey)) { problems += "custom_group key"; continue }
                        val name = GroupNames.clean(rec.name) ?: run { problems += "custom_group name"; null } ?: continue
                        conn.exec(
                            "INSERT INTO channel_group(playlist_id, kind, group_key, name, sort_index, is_adult, custom) VALUES (?, 0, ?, ?, ?, 0, 1) " +
                                "ON CONFLICT(playlist_id, kind, group_key) DO UPDATE SET name = excluded.name, sort_index = excluded.sort_index " +
                                "WHERE channel_group.custom = 1",
                        ) { bindLong(1, pid); bindText(2, rec.groupKey); bindText(3, name); bindLong(4, rec.sortIndex.toLong()) }
                        restoredCustom += pid
                        rows++
                    }
                    is BackupRecord.Playlist, is BackupRecord.Settings, is BackupRecord.Secrets, is BackupRecord.End -> Unit
                }
            }
        }
        if (problems.isNotEmpty()) BoxLog.w(TAG, "${problems.size} unknown playlist uid(s) or bad custom groups in keyed records; skipped")
        // (Phone editor §3.4, S14) A restored custom group a group-name rule matches is hidden now, not at the next refresh.
        for (pid in restoredCustom) {
            conn.usePrepared("SELECT group_key, name FROM channel_group WHERE playlist_id = ? AND kind = 0 AND custom = 1") { st ->
                st.bindLong(1, pid)
                buildList { while (st.step()) add(st.getText(0) to st.getText(1)) }
            }.forEach { (key, name) ->
                val hit = RuleHiddenPass.groupRule(conn, pid, name) != null
                conn.exec("UPDATE channel_group SET rule_hidden = ? WHERE playlist_id = ? AND kind = 0 AND group_key = ?") { bindBool(1, hit); bindLong(2, pid); bindText(3, key) }
            }
        }

        // Settings last, inside this transaction (§3.10.4; the store cancels pending writes of the domains it replaces).
        store.importInTransaction(scan.settings, replace = mode == RestoreMode.REPLACE)

        return Applied(RestoreResult.Done(added, updated, rows, logins, needsLogin), newIds, relogin, affected, carriedLocks, oldRefs, lockedUids, lockedGroups)
    }

    /**
     * (docs/design/m6-channel-editor.md §3.6 c, amended by the data review 2026-10-18) A restored `custom_group_key` is
     * kept unless this device's playlist already has LIVE groups and none of them has the key. A playlist the restore has
     * just added has no `channel_group` rows until its first refresh, so its moves are kept: readers fall back to the
     * provider group while the target is absent (`ChannelDao.GROUP_TAIL`), and the move applies once the group arrives.
     * When the key is dropped, the record's `custom_sort_index` goes with it (it indexed the target's order, rule b);
     * merge then keeps the device's values, replace leaves the cleared NULLs.
     */
    private suspend fun dropDanglingGroup(conn: PooledConnection, pid: Long, fields: Map<String, JsonElement>): Map<String, JsonElement> {
        val key = (fields[CUSTOM_GROUP_KEY] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return fields
        // (docs/design/m6-phone-editor.md §3.2) Provider groups only: a fresh restore has restored custom groups (pass 3
        // writes them first) but no provider groups until the first refresh, and moves into those must be kept.
        val groups = conn.queryLong("SELECT COUNT(*) FROM channel_group WHERE playlist_id = ? AND kind = 0 AND custom = 0") { bindLong(1, pid) }
        if (groups == 0L) return fields
        val exists = conn.queryLong("SELECT COUNT(*) FROM channel_group WHERE playlist_id = ? AND kind = 0 AND group_key = ?") {
            bindLong(1, pid); bindText(2, key)
        } > 0
        return if (exists) fields else fields - CUSTOM_GROUP_KEY - CUSTOM_SORT_INDEX
    }

    private suspend fun clearUserRows(conn: PooledConnection, playlistIds: List<Long>) {
        val user = MergePlanner.CHANNEL_PREF_COLUMNS.filter { it != "hidden" && it != "watch_count" }
        for (pid in playlistIds) {
            conn.exec("DELETE FROM group_prefs WHERE playlist_id = ?") { bindLong(1, pid) }
            // (docs/design/m6-phone-editor.md §3.5) Custom groups are user data: REPLACE keeps only the file's.
            conn.exec("DELETE FROM channel_group WHERE playlist_id = ? AND custom = 1") { bindLong(1, pid) }
            // Learned columns (playback_flags, fps_milli) stay: only the user's choices are replaced.
            conn.exec("UPDATE channel_prefs SET hidden = 0, watch_count = 0, ${user.joinToString { "$it = NULL" }} WHERE playlist_id = ?") { bindLong(1, pid) }
            conn.exec("DELETE FROM reminder WHERE playlist_id = ? AND state = 0") { bindLong(1, pid) }
            conn.exec("DELETE FROM epg_mapping WHERE playlist_id = ?") { bindLong(1, pid) }
            conn.exec("DELETE FROM hide_rule WHERE playlist_id = ?") { bindLong(1, pid) }
        }
        conn.exec("DELETE FROM favourite")
        conn.exec("DELETE FROM favourite_list")
    }

    private suspend fun applyPlaylistColumns(conn: PooledConnection, id: Long, settings: Map<String, JsonElement>) {
        val fields = withLegacyIntervalAuto(settings.filterKeys { it in MergePlanner.PLAYLIST_COLUMNS }.filterValues { it is JsonPrimitive })
        if (fields.isEmpty()) return
        val names = fields.keys.toList()
        conn.exec("UPDATE playlist SET ${names.joinToString { "$it = ?" }} WHERE id = ?") {
            names.forEachIndexed { i, n -> bindJson(this, i + 1, fields.getValue(n)) }
            bindLong(names.size + 1, id)
        }
    }

    private suspend fun resolveSource(conn: PooledConnection, key: String, idOf: Map<String, Long>): Long? {
        val k = MergePlanner.parseSourceKey(key) ?: return null
        return if (k.origin == EpgSourceEntity.ORIGIN_USER) {
            conn.usePrepared("SELECT id FROM epg_source WHERE origin = 'USER' AND url_hash = ? LIMIT 1") { st -> st.bindLong(1, k.urlHash); if (st.step()) st.getLong(0) else null }
        } else {
            val pid = k.playlistUid?.let { idOf[it] } ?: return null
            conn.usePrepared("SELECT id FROM epg_source WHERE playlist_id = ? AND origin = ? AND ordinal = ?") { st ->
                st.bindLong(1, pid); st.bindText(2, k.origin); st.bindLong(3, k.ordinal.toLong()); if (st.step()) st.getLong(0) else null
            }
        }
    }

    /** The local playlist row's type and `refresh_seq` (not the backup's type: a SAME_UID match does not compare types). */
    private class LocalState(val type: PlaylistType?, val refreshSeq: Long)

    private suspend fun localPlaylist(conn: PooledConnection, pid: Long): LocalState? =
        conn.usePrepared("SELECT type, refresh_seq FROM playlist WHERE id = ?") { st ->
            st.bindLong(1, pid)
            if (st.step()) LocalState(PlaylistType.entries.firstOrNull { it.name == st.getText(0) }, st.getLong(1)) else null
        }

    /**
     * Case (b) of docs/design/m5-restore-placeholder-guides.md §1. Only for a playlist that never completed a merge
     * (`refresh_seq = 0`): that is race-free against a refresh, because the merge commits `refresh_seq` under
     * [ImportMutex] before `syncSources` runs and this restore holds the same mutex. The origin must fit the local
     * playlist's type, and the ordinal must be one `syncSources` can produce (else it would never prune the row).
     */
    private fun placeholderFits(rec: BackupRecord.EpgSource, local: LocalState?): Boolean {
        if (local == null || local.refreshSeq != 0L) return false
        return when (rec.origin) {
            EpgSourceEntity.ORIGIN_XTREAM -> local.type == PlaylistType.XTREAM && rec.ordinal == 0
            EpgSourceEntity.ORIGIN_PLAYLIST_HEADER ->
                (local.type == PlaylistType.M3U_URL || local.type == PlaylistType.M3U_FILE) && rec.ordinal in 0 until EpgSourceEntity.MAX_HEADER_GUIDES
            else -> false
        }
    }

    /**
     * A placeholder: the user's overrides, `url_hash` = [EpgSourceEntity.PLACEHOLDER_HASH], no address, and a fresh
     * credential ref with **no** secret (the column is NOT NULL; `syncSources` writes the secret under it later). The
     * ref is not in `usedRefs`/`written`: nothing is stored under it, so neither cleanup has anything to do.
     */
    private suspend fun insertPlaceholder(conn: PooledConnection, rec: BackupRecord.EpgSource, pid: Long, now: Long) {
        conn.exec(
            "INSERT INTO epg_source(name, origin, playlist_id, ordinal, credential_ref, url_hash, display_source, priority, enabled, shift_min, assume_zone, created_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, '', ?, ?, ?, ?, ?)",
        ) {
            bindText(1, rec.name); bindText(2, rec.origin); bindLong(3, pid); bindLong(4, rec.ordinal.toLong()); bindText(5, creds.newRef())
            bindLong(6, EpgSourceEntity.PLACEHOLDER_HASH); bindLong(7, rec.priority.toLong()); bindBool(8, rec.enabled)
            bindLong(9, rec.shiftMin.toLong()); bindTextOrNull(10, rec.assumeZone); bindLong(11, now)
        }
    }

    /** A USER guide source needs its URL (a login): restored only when the logins were opened. */
    private suspend fun restoreUserSource(
        conn: PooledConnection,
        rec: BackupRecord.EpgSource,
        refFor: Map<String, String>,
        now: Long,
        usedRefs: MutableSet<String>,
    ): Int {
        val secretRef = rec.secretRef ?: return 0
        val ref = refFor[secretRef] ?: return 0
        val hash = secretRef.removePrefix("epg:").toLongOrNull() ?: return 0
        val exists = conn.queryLong("SELECT COUNT(*) FROM epg_source WHERE origin = 'USER' AND url_hash = ?") { bindLong(1, hash) } > 0
        if (exists) {
            conn.exec("UPDATE epg_source SET enabled = ?, priority = ?, shift_min = ?, assume_zone = ? WHERE origin = 'USER' AND url_hash = ?") {
                bindBool(1, rec.enabled); bindLong(2, rec.priority.toLong()); bindLong(3, rec.shiftMin.toLong()); bindTextOrNull(4, rec.assumeZone); bindLong(5, hash)
            }
        } else {
            usedRefs += ref
            conn.exec(
                "INSERT INTO epg_source(name, origin, playlist_id, ordinal, credential_ref, url_hash, display_source, priority, enabled, shift_min, assume_zone, created_at) " +
                    "VALUES (?, 'USER', NULL, 0, ?, ?, ?, ?, ?, ?, ?, ?)",
            ) {
                bindText(1, rec.name); bindText(2, ref); bindLong(3, hash); bindText(4, rec.name); bindLong(5, rec.priority.toLong())
                bindBool(6, rec.enabled); bindLong(7, rec.shiftMin.toLong()); bindTextOrNull(8, rec.assumeZone); bindLong(9, now)
            }
        }
        return 1
    }

    private fun bindJson(st: androidx.sqlite.SQLiteStatement, i: Int, v: JsonElement) {
        val p = v as? JsonPrimitive
        when {
            p == null || p is kotlinx.serialization.json.JsonNull -> st.bindNull(i)
            p.isString -> st.bindText(i, p.content)
            p.booleanOrNull != null -> st.bindLong(i, if (p.booleanOrNull == true) 1 else 0)
            p.longOrNull != null -> st.bindLong(i, p.longOrNull!!)
            p.doubleOrNull != null -> st.bindDouble(i, p.doubleOrNull!!)
            else -> st.bindText(i, p.content)
        }
    }

    private companion object { const val TAG = "BackupRestorer" }
}

/**
 * (Event channels integration, docs/design/m6-event-channels.md §4.5, §10) A pre-v6 backup carries `refresh_interval_h`
 * but no `refresh_interval_auto`. Without this, a restored playlist would keep whatever the device row holds (a new row
 * starts on auto), so a user's 12 h could turn into the 6 h event default. The migration's rule applies instead: auto
 * only when the interval is the old default, 24 h. A field the backup does carry is left as it is.
 */
internal fun withLegacyIntervalAuto(fields: Map<String, JsonElement>): Map<String, JsonElement> {
    if (REFRESH_INTERVAL_AUTO in fields) return fields
    val hours = (fields[REFRESH_INTERVAL_H] as? JsonPrimitive)?.content?.toLongOrNull() ?: return fields
    return fields + (REFRESH_INTERVAL_AUTO to JsonPrimitive(if (hours == 24L) 1 else 0))
}

private const val REFRESH_INTERVAL_H = "refresh_interval_h"
private const val REFRESH_INTERVAL_AUTO = "refresh_interval_auto"

/** The v5 move column (docs/design/m6-channel-editor.md §3.6). */
private const val CUSTOM_GROUP_KEY = "custom_group_key"
private const val CUSTOM_SORT_INDEX = "custom_sort_index"
