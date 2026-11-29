package app.thebox.data.editor

import androidx.room.PooledConnection
import app.thebox.core.common.BoxLog
import app.thebox.core.editor.ChannelEditorRepository
import app.thebox.core.editor.ChannelSort
import app.thebox.core.editor.ChannelTarget
import app.thebox.core.editor.EditorChannelRow
import app.thebox.core.editor.EditorFilter
import app.thebox.core.editor.EditorGroupRow
import app.thebox.core.editor.EditorList
import app.thebox.core.editor.EditorMoves
import app.thebox.core.editor.EditorWrite
import app.thebox.core.editor.GroupFact
import app.thebox.core.editor.GroupNames
import app.thebox.core.editor.GroupSort
import app.thebox.core.editor.GroupTarget
import app.thebox.core.editor.SelectionSummary
import app.thebox.core.editor.WriteFailure
import app.thebox.core.editor.WriteOrigin
import app.thebox.core.editor.WriteResult
import app.thebox.core.identity.GroupKeys
import app.thebox.core.parental.ParentalAccess
import app.thebox.core.parental.ParentalControls
import app.thebox.core.settings.tree.RuleDraft
import app.thebox.core.settings.tree.RuleTarget
import app.thebox.data.db.LibraryDatabase
import app.thebox.data.db.dao.ChannelPrefsDao
import app.thebox.data.db.dao.EditorDao
import app.thebox.data.db.dao.GroupDao
import app.thebox.data.di.IoDispatcher
import app.thebox.data.di.WallClock
import app.thebox.data.editor.EditorQueries.Col
import app.thebox.data.editor.EditorQueries.marks
import app.thebox.data.guide.GuideQueries
import app.thebox.data.repo.ChannelRepository
import app.thebox.data.repo.FavouritesRepository
import app.thebox.data.repo.exec
import app.thebox.data.repo.forEachBound
import app.thebox.data.repo.queryLong
import app.thebox.data.repo.read
import app.thebox.data.repo.writeTransaction
import app.thebox.data.rules.RegexBudgetExceeded
import app.thebox.data.rules.RuleHiddenPass
import app.thebox.data.rules.RuleMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.Collator
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [ChannelEditorRepository] over `library.db` (docs/design/m6-channel-editor.md §3.4–§3.7, §4). Main-safe: everything
 * runs on [io]. Lists are ordered `LongArray`s of process-local row ids built by one raw statement ([EditorQueries]);
 * rows are fetched per page. Writes are keyed by `(playlist_id, stable_key)` / `(playlist_id, kind, group_key)` only.
 *
 * Each [write] is **one** `writeTransaction` on Room's writer connection (no `ImportMutex`, revision log item 1): an
 * AllOf target is re-resolved inside it under the same access. Locks go through [controls] (the one parental write path),
 * which resolves an AllOf inside its own transaction. Unlock, Reset and a move out of a locked group are refused under
 * [ParentalControls.refusesLowering] (`REFUSED`). Logs carry no names, keys or queries.
 *
 * (docs/design/m6-phone-editor.md §3.4) A [WriteOrigin.PHONE] write is strict: Lock*, Reset*, Favorite, SetNumber, Sort*
 * and Reorder* are REFUSED (the phone reorders with the anchor writes PlaceChannels / PlaceGroups); lowering is refused
 * whenever [access] is locked (a PIN is set), whatever `refusesLowering()` says; channel and group keys locked out under
 * [access] are dropped from every target, and a locked-out destination, anchor or Place group answers GONE, never
 * REFUSED (review B3: no lock oracle). Custom groups (`channel_group.custom = 1`, key `u:…`) are made, renamed and
 * deleted here (CreateGroup, RenameGroup, DeleteGroups).
 */
@Singleton
class ChannelEditorRepositoryImpl @Inject constructor(
    private val db: LibraryDatabase,
    private val controls: ParentalControls,
    private val clock: WallClock,
    @IoDispatcher private val io: CoroutineDispatcher,
) : ChannelEditorRepository {
    /** (Event channels WP-2, re-review E1) The switch's empty-slot test (`EventNameParser.isEmptySlot`); tests set a fake. */
    internal var isEmptySlot: (String) -> Boolean = app.thebox.core.events.EventNameParser::isEmptySlot

    override suspend fun playlistExists(playlistId: Long): Boolean = withContext(io) {
        db.read { queryLong("SELECT COUNT(*) FROM playlist WHERE id = ?") { bindLong(1, playlistId) } > 0 }
    }

    override suspend fun groups(playlistId: Long, showHidden: Boolean, access: ParentalAccess): ChannelEditorRepository.GroupList = withContext(io) {
        val all = db.read { EditorQueries.groupKeys(this, playlistId) }
        ChannelEditorRepository.GroupList(all.filter { showHidden || !it.second }.map { it.first }, all.count { it.second })
    }

    override suspend fun groupRows(playlistId: Long, keys: List<String>, access: ParentalAccess): List<EditorGroupRow> = withContext(io) {
        if (keys.isEmpty()) return@withContext emptyList()
        db.read {
            val facts = HashMap<String, EditorGroupRow>(keys.size * 2)
            for (chunk in keys.chunked(EditorQueries.CHUNK)) {
                usePrepared(
                    "SELECT g.group_key, COALESCE(gp.custom_name, g.name), g.name, COALESCE(gp.hidden, 0), g.rule_hidden, gp.locked, g.is_adult, " +
                        "gp.custom_name IS NOT NULL, g.custom ${EditorQueries.GROUPS_FROM}" +
                        "WHERE g.playlist_id = ?1 AND g.kind = 0 AND g.group_key IN (${marks(chunk.size, 2)})",
                ) { st ->
                    st.bindLong(1, playlistId)
                    chunk.forEachIndexed { i, k -> st.bindText(i + 2, k) }
                    while (st.step()) {
                        val explicit = if (st.isNull(5)) null else st.getLong(5) != 0L
                        val adult = st.getLong(6) != 0L
                        val locked = explicit ?: (adult && access != ParentalAccess.LOCKED_MANUAL_ONLY)
                        val key = st.getText(0)
                        // (Phone editor §3.2) A custom group's name is its own (`channel_group.name`): never "renamed".
                        val custom = st.getLong(8) != 0L
                        facts[key] = EditorGroupRow(
                            groupKey = key, name = st.getText(1), providerName = if (custom) st.getText(1) else st.getText(2), channels = 0, hiddenChannels = 0,
                            hidden = st.getLong(3) != 0L, ruleHidden = st.getLong(4) != 0L, locked = locked, adult = adult,
                            notProtected = locked && access == ParentalAccess.FILTERED_NO_PIN, renamed = !custom && st.getLong(7) != 0L,
                            customOrder = false, custom = custom,
                        )
                    }
                }
            }
            val countSql = "SELECT COUNT(*), TOTAL(x_h), TOTAL(x_o) FROM (\n" +
                GuideQueries.groupMembersSql(
                    "${EditorQueries.COL_HIDDEN.expr} AS x_h, (cp.custom_sort_index IS NOT NULL) AS x_o",
                    GuideQueries.LINEUP_BASE,
                    "",
                ) + ")"
            keys.mapNotNull { key ->
                val f = facts[key] ?: return@mapNotNull null
                usePrepared(countSql) { st ->
                    st.bindLong(2, playlistId); st.bindText(3, key)
                    st.step()
                    f.copy(channels = st.getLong(0).toInt(), hiddenChannels = st.getDouble(1).toInt(), customOrder = st.getDouble(2) > 0)
                }
            }
        }
    }

    override suspend fun channels(playlistId: Long, list: EditorList, filter: EditorFilter, access: ParentalAccess): ChannelEditorRepository.ChannelList =
        withContext(io) { db.read { EditorQueries.channelList(this, playlistId, list, filter, access) } }

    override suspend fun channelRows(ids: LongArray, from: Int, to: Int): List<EditorChannelRow?> = rowsUnder(ids, from, to, null)

    /**
     * (Code review 2026-11-29 K2) Under [access], a channel moved out of a provider group that is locked out (the
     * [EditorQueries.lockedOutGroups] predicate) is still "moved" but its `movedFrom` is "" (the shape a vanished
     * provider group already has), so the phone never learns the name of a group it may not list.
     */
    override suspend fun channelRows(ids: LongArray, from: Int, to: Int, access: ParentalAccess): List<EditorChannelRow?> =
        rowsUnder(ids, from, to, access)

    private suspend fun rowsUnder(ids: LongArray, from: Int, to: Int, access: ParentalAccess?): List<EditorChannelRow?> = withContext(io) {
        val lo = from.coerceIn(0, ids.size)
        val hi = to.coerceIn(lo, ids.size)
        if (lo >= hi) return@withContext emptyList()
        val wanted = LongArray(hi - lo) { ids[lo + it] }
        val raw = HashMap<Long, RawRow>(wanted.size * 2)
        db.read {
            for (chunk in wanted.asList().chunked(EditorQueries.CHUNK)) {
                usePrepared("$ROW_SELECT WHERE c.id IN (${marks(chunk.size, 1)})") { st ->
                    chunk.forEachIndexed { i, id -> st.bindLong(i + 1, id) }
                    while (st.step()) RawRow(st).let { raw[it.id] = it }
                }
            }
            if (access != null) {
                val moved = raw.values.filter { it.movedFrom != null && it.movedFromKey != null }
                for (pl in moved.map { it.playlistId }.toSet()) {
                    val out = EditorQueries.lockedOutGroups(this, pl, access)
                    if (out.isEmpty()) continue
                    for (r in moved) if (r.playlistId == pl && r.movedFromKey in out) r.movedFrom = ""
                }
            }
            val ruleRows = raw.values.filter { it.ruleHidden }
            if (ruleRows.isNotEmpty()) {
                val playlists = ruleRows.map { it.playlistId }.toSet()
                val matchers = channelRules(this, playlists)
                // (Event channels, re-review E1) A row the "Hide channels with no event" switch hides is never shown as
                // hidden by a user rule: its menu says D_NO_EVENT and points at the playlist's settings.
                val switchOn = playlists.filterTo(HashSet()) { RuleHiddenPass.hidesEmptyEvents(this, it) }
                for (r in ruleRows) {
                    // (Code review 2026-11-25, data m4) A user rule that matches wins: its reason, not the switch's.
                    r.rulePattern = matchers[r.playlistId]?.firstOrNull { (m, _) -> safeMatch(m, r.rawName) }?.second
                    if (r.rulePattern == null && RuleHiddenPass.hiddenByNoEvent(r.playlistId in switchOn, true, r.rawName, r.providerGroup, isEmptySlot)) {
                        r.noEvent = true
                    }
                }
            }
        }
        wanted.map { id -> raw[id]?.toRow() }
    }

    override suspend fun indexOf(ids: LongArray, playlistId: Long, stableKey: String): Int? = withContext(io) {
        val rowId = db.read {
            usePrepared("SELECT id FROM channel WHERE playlist_id = ? AND stable_key = ?") { st ->
                st.bindLong(1, playlistId); st.bindText(2, stableKey)
                if (st.step()) st.getLong(0) else null
            }
        } ?: return@withContext null
        ids.indexOf(rowId).takeIf { it >= 0 }
    }

    override suspend fun summarize(playlistId: Long, target: ChannelTarget, access: ParentalAccess): SelectionSummary = withContext(io) {
        db.read {
            when (target) {
                is ChannelTarget.Keys -> {
                    var acc = Sums()
                    val cols = summaryCols(EditorQueries.defaultListId(this))
                    for (chunk in target.keys.chunked(EditorQueries.CHUNK)) {
                        acc += sums(
                            "SELECT $SUMMARY_SUMS FROM (SELECT ${cols.joinToString { "${it.expr} AS ${it.alias}" }} ${EditorQueries.LIST_FROM} " +
                                "WHERE c.playlist_id = ?2 AND c.missing_since IS NULL AND c.stable_key IN (${marks(chunk.size, 3)}))",
                        ) { st -> st.bindLong(1, EditorQueries.accessOrdinal(access)); st.bindLong(2, playlistId); chunk.forEachIndexed { i, k -> st.bindText(i + 3, k) } }
                    }
                    acc.toSummary()
                }
                is ChannelTarget.AllOf -> {
                    if (target.list is EditorList.Group && EditorQueries.groupLockedOut(this, playlistId, (target.list as EditorList.Group).groupKey, access)) {
                        return@read SelectionSummary(0, 0, 0, 0, 0, 0, 0)
                    }
                    val s = EditorQueries.listSql(playlistId, target.list, access, summaryCols(EditorQueries.defaultListId(this)))
                    val where = "x_l = 0${EditorQueries.filterSql(target.filter)}"
                    var acc = sums("SELECT $SUMMARY_SUMS FROM (${s.sql}) WHERE $where", s.bind)
                    // "All of this list except these": the list's sums minus those of the excepted rows still in it.
                    for (chunk in target.except.chunked(EditorQueries.CHUNK)) {
                        acc -= sums("SELECT $SUMMARY_SUMS FROM (${s.sql}) WHERE $where AND x_k IN (${marks(chunk.size, s.next)})") { st ->
                            s.bind(st); chunk.forEachIndexed { i, k -> st.bindText(s.next + i, k) }
                        }
                    }
                    acc.toSummary()
                }
            }
        }
    }

    override suspend fun locate(playlistId: Long, list: EditorList, filter: EditorFilter, access: ParentalAccess, number: Int): Int? = withContext(io) {
        db.read {
            val mode = EditorQueries.numberingMode(this, playlistId) ?: return@read null
            val ids = EditorQueries.channelList(this, playlistId, list, filter, access).ids
            val hits = HashSet<Long>()
            usePrepared(
                "SELECT c.id FROM channel c LEFT JOIN channel_prefs cp ON cp.playlist_id = c.playlist_id AND cp.stable_key = c.stable_key " +
                    "WHERE c.playlist_id = ? AND c.missing_since IS NULL AND c.kind IN (0, 1) AND ${EditorQueries.shownNumberSql(mode)} = ?",
            ) { st ->
                st.bindLong(1, playlistId); st.bindLong(2, number.toLong())
                while (st.step()) hits += st.getLong(0)
            }
            if (hits.isEmpty()) null else ids.indexOfFirst { it in hits }.takeIf { it >= 0 }
        }
    }

    @OptIn(FlowPreview::class)
    override fun changes(playlistId: Long): Flow<Unit> {
        // §3.7: the tables plus channel_prefs through the guide's prefs signature (watch history and learned playback
        // writes leave it unchanged, so they never re-run the editor's list queries). Room's tracker is per table, so the
        // flow is not narrowed to [playlistId]; a change elsewhere re-runs at most one list query.
        val base = db.invalidationTracker.createFlow(*CHANGE_TABLES, emitInitialState = false).map { }
        val prefs = db.invalidationTracker.createFlow("channel_prefs")
            .map { GuideQueries.prefsSignature(db, withRecentCount = false) }
            .distinctUntilChanged()
            .drop(1) // the subscription's own value; only changes trigger
            .map { }
        // A refresh merge commits one transaction per batch (about 40 for 20,000 channels): debounce, so the open editor
        // re-runs its list once per merge, not once per batch (data review 2026-10-18; the guide's row tick does the same).
        return merge(base, prefs).debounce(CHANGES_DEBOUNCE_MS).conflate().flowOn(io)
    }

    // ------------------------------------------------------------------------------------------------ writes

    /** (docs/design/m6-phone-editor.md §3.4, N1) One statement, no counts, at most [GROUP_FACTS_MAX] rows. */
    override suspend fun groupFacts(playlistId: Long, access: ParentalAccess): List<GroupFact> = withContext(io) {
        db.read {
            usePrepared(EditorQueries.GROUP_FACTS_SQL) { st ->
                st.bindLong(1, playlistId); st.bindLong(2, EditorQueries.accessOrdinal(access)); st.bindLong(3, GROUP_FACTS_MAX.toLong())
                buildList {
                    while (st.step()) add(GroupFact(st.getText(0), st.getText(1), st.getLong(2) != 0L, st.getLong(3) != 0L, st.getLong(4) != 0L))
                }
            }
        }
    }

    override suspend fun write(write: EditorWrite, access: ParentalAccess, origin: WriteOrigin): WriteResult = withContext(io) {
        try {
            try {
                attempt(write, access, origin, 0)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!busy(e)) throw e
                BoxLog.w(TAG, "editor write busy; retrying once")
                delay(BUSY_RETRY_DELAY_MS)
                attempt(write, access, origin, 1)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            BoxLog.w(TAG, "editor write ${write.javaClass.simpleName} failed: ${e.javaClass.simpleName}")
            WriteResult.Failed(if (busy(e)) WriteFailure.BUSY else WriteFailure.STORAGE)
        }
    }

    /** Test seam: called before each attempt (0, then 1 on the busy retry); a throw stands for the driver's. */
    internal var beforeAttempt: (suspend (Int) -> Unit)? = null

    private suspend fun attempt(write: EditorWrite, access: ParentalAccess, origin: WriteOrigin, n: Int): WriteResult {
        beforeAttempt?.invoke(n)
        return run(write, access, origin)
    }

    /** The rules a write runs under (§3.4): the origin, and whether lowering protection is refused. */
    private inner class Rules(val access: ParentalAccess, origin: WriteOrigin) {
        val phone = origin == WriteOrigin.PHONE

        /** PHONE with a PIN set (a locked access) refuses lowering whatever the TV's session says; else the TV rule. */
        suspend fun refusesLowering(): Boolean =
            (phone && (access == ParentalAccess.LOCKED_AUTO || access == ParentalAccess.LOCKED_MANUAL_ONLY)) || controls.refusesLowering()

        /** Group keys this write may not address (locked out under [access]); none for a TV write. */
        suspend fun lockedOutGroups(conn: PooledConnection, pid: Long): Set<String> =
            if (phone) EditorQueries.lockedOutGroups(conn, pid, access) else emptySet()

        suspend fun groupLockedOut(conn: PooledConnection, pid: Long, key: String): Boolean =
            phone && EditorQueries.groupLockedOut(conn, pid, key, access)

        suspend fun keys(conn: PooledConnection, pid: Long, target: ChannelTarget): List<String> =
            EditorQueries.resolveKeys(conn, pid, target, access, dropLockedOut = phone)
    }

    private suspend fun run(write: EditorWrite, access: ParentalAccess, origin: WriteOrigin): WriteResult {
        val pid = write.playlistId
        val now = clock.now()
        val rules = Rules(access, origin)
        if (rules.phone && phoneRefuses(write)) return REFUSED
        return when (write) {
            is EditorWrite.HideChannels -> hideChannels(pid, write.target, write.hidden, rules, now)
            is EditorWrite.HideGroups -> db.writeTransaction {
                val keys = groupTargetKeys(this, pid, write.target, rules)
                if (keys.isEmpty()) return@writeTransaction GONE
                forEachBound(EditorQueries.UPSERT_GROUP_HIDDEN, keys) { k -> bindLong(1, pid); bindText(2, k); bindLong(3, if (write.hidden) 1 else 0); bindLong(4, now) }
                val skipped = if (write.hidden) 0 else countGroups(this, pid, keys, "g.rule_hidden = 1")
                WriteResult.Done(keys.size, skippedByRule = skipped)
            }
            is EditorWrite.LockChannels -> {
                if (!write.locked && controls.refusesLowering()) return REFUSED
                val n = db.read { EditorQueries.resolveKeys(this, pid, write.target, access).size }
                if (n == 0) return GONE
                controls.setChannelsLocked(pid, write.target, access, write.locked)
                WriteResult.Done(n)
            }
            is EditorWrite.LockGroups -> {
                if (!write.locked && controls.refusesLowering()) return REFUSED
                val keys = db.read { groupTargetKeys(this, pid, write.target, rules) }
                if (keys.isEmpty()) return GONE
                controls.setGroupsLocked(pid, keys, write.locked)
                WriteResult.Done(keys.size)
            }
            is EditorWrite.MoveChannels -> moveChannels(pid, write.target, write.toGroupKey, rules, now)
            is EditorWrite.ReorderChannels -> db.writeTransaction {
                val visible = visibleKeys(this, pid, write.groupKey, access)
                val visibleSet = visible.toHashSet()
                val block = write.block.filter { it in visibleSet }
                if (block.isEmpty()) return@writeTransaction GONE
                reorderVisible(this, pid, write.groupKey, visible, block, write.toIndex, now)
                WriteResult.Done(block.size)
            }
            is EditorWrite.ReorderGroups -> db.writeTransaction {
                // The pane's coordinates: every non-missing group in the user's order (the Groups pane with hidden
                // groups shown, the default), the key set the Groups page and the guide rewrite too.
                val all = EditorQueries.groupKeys(this, pid)
                val full = all.map { it.first }
                val present = full.toHashSet()
                val block = write.block.filter { it in present }
                if (block.isEmpty()) return@writeTransaction GONE
                // With "Hidden groups: Not shown" the pane's index counts shown groups only: the drop lands before the
                // same shown neighbour in the full order (hidden groups keep their slots between).
                val toIndex = if (write.showHidden) write.toIndex else {
                    val inBlock = block.toHashSet()
                    val shownRest = all.filter { !it.second && it.first !in inBlock }.map { it.first }
                    val anchor = shownRest.getOrNull(write.toIndex.coerceIn(0, shownRest.size))
                    val fullRest = full.filter { it !in inBlock }
                    if (anchor == null) fullRest.size else fullRest.indexOf(anchor)
                }
                rewriteGroupOrder(this, pid, EditorMoves.splice(full, block, toIndex), now)
                WriteResult.Done(block.size)
            }
            is EditorWrite.SortChannels -> db.writeTransaction {
                if (!groupExists(this, pid, write.groupKey)) return@writeTransaction GONE
                val members = EditorQueries.members(this, pid, write.groupKey)
                when (write.sort) {
                    ChannelSort.PROVIDER -> {
                        exec(EditorDao.CLEAR_CHANNEL_ORDER) { bindLong(1, now); bindLong(2, pid); bindText(3, write.groupKey) }
                        WriteResult.Done(members.size)
                    }
                    ChannelSort.NAME_AZ, ChannelSort.NAME_ZA -> {
                        val collator = collator()
                        val byName = compareBy<EditorQueries.Member, String>(collator) { it.name }
                        val sorted = members.sortedWith(if (write.sort == ChannelSort.NAME_AZ) byName else byName.reversed())
                        rewriteChannelOrder(this, pid, sorted.map { it.key }, now)
                        WriteResult.Done(members.size)
                    }
                    ChannelSort.NUMBER -> {
                        val mode = EditorQueries.numberingMode(this, pid) ?: return@writeTransaction GONE
                        val sorted = members.sortedBy { it.customNumber ?: ChannelRepository.number(mode, it.number, it.position) }
                        rewriteChannelOrder(this, pid, sorted.map { it.key }, now)
                        WriteResult.Done(members.size)
                    }
                }
            }
            is EditorWrite.SortGroups -> db.writeTransaction {
                when (write.sort) {
                    GroupSort.PROVIDER -> {
                        exec(EditorDao.CLEAR_GROUP_ORDER) { bindLong(1, now); bindLong(2, pid) }
                        WriteResult.Done(EditorQueries.groupKeys(this, pid).size)
                    }
                    GroupSort.NAME_AZ -> {
                        val named = usePrepared(
                            "SELECT g.group_key, COALESCE(gp.custom_name, g.name) ${EditorQueries.GROUPS_FROM}" +
                                "WHERE g.playlist_id = ? AND g.kind = 0 AND g.missing_since IS NULL ORDER BY ${EditorQueries.GROUP_ORDER}",
                        ) { st -> st.bindLong(1, pid); buildList { while (st.step()) add(st.getText(0) to st.getText(1)) } }
                        if (named.isEmpty()) return@writeTransaction GONE
                        val collator = collator()
                        rewriteGroupOrder(this, pid, named.sortedWith(compareBy(collator) { it.second }).map { it.first }, now)
                        WriteResult.Done(named.size)
                    }
                }
            }
            is EditorWrite.RenameChannel -> db.writeTransaction {
                if (!channelExists(this, pid, write.stableKey)) return@writeTransaction GONE
                if (rules.phone && rules.keys(this, pid, ChannelTarget.Keys(setOf(write.stableKey))).isEmpty()) return@writeTransaction GONE
                exec(ChannelPrefsDao.UPSERT_CUSTOM_NAME) {
                    bindLong(1, pid); bindText(2, write.stableKey); bindLong(3, now)
                    val name = write.name?.trim()?.ifEmpty { null }
                    if (name == null) bindNull(4) else bindText(4, name)
                }
                WriteResult.Done(1)
            }
            is EditorWrite.RenameGroup -> db.writeTransaction {
                if (!groupExists(this, pid, write.groupKey) || rules.groupLockedOut(this, pid, write.groupKey)) return@writeTransaction GONE
                if (isCustomGroup(this, pid, write.groupKey)) return@writeTransaction renameCustomGroup(this, pid, write.groupKey, write.name, now)
                exec(GroupDao.UPSERT_GROUP_CUSTOM_NAME) {
                    bindLong(1, pid); bindLong(2, 0); bindText(3, write.groupKey)
                    val name = if (rules.phone) GroupNames.clean(write.name) else write.name?.trim()?.ifEmpty { null }
                    if (name == null) bindNull(4) else bindText(4, name)
                    bindLong(5, now)
                }
                WriteResult.Done(1)
            }
            is EditorWrite.SetNumber -> db.writeTransaction {
                if (!channelExists(this, pid, write.stableKey)) return@writeTransaction GONE
                exec(ChannelPrefsDao.UPSERT_CUSTOM_NUMBER) {
                    bindLong(1, pid); bindText(2, write.stableKey); bindLong(3, now)
                    if (write.number == null) bindNull(4) else bindLong(4, write.number!!.toLong())
                }
                val clash = write.number?.let { n ->
                    val mode = EditorQueries.numberingMode(this, pid) ?: return@let null
                    usePrepared(
                        "SELECT COALESCE(cp.custom_name, c.display_name, c.name) FROM channel c " +
                            "LEFT JOIN channel_prefs cp ON cp.playlist_id = c.playlist_id AND cp.stable_key = c.stable_key " +
                            "WHERE c.playlist_id = ? AND c.stable_key != ? AND c.missing_since IS NULL AND c.kind IN (0, 1) " +
                            "AND ${EditorQueries.shownNumberSql(mode)} = ? ORDER BY c.sort_index LIMIT 1",
                    ) { st ->
                        st.bindLong(1, pid); st.bindText(2, write.stableKey); st.bindLong(3, n.toLong())
                        if (st.step()) st.getText(0) else null
                    }
                }
                WriteResult.Done(1, numberClash = clash)
            }
            is EditorWrite.Favorite -> favorite(pid, write.target, write.on, access, now)
            is EditorWrite.ResetChannels -> db.writeTransaction {
                val keys = EditorQueries.resolveKeys(this, pid, write.target, access)
                if (keys.isEmpty()) return@writeTransaction GONE
                if (controls.refusesLowering()) {
                    // A Reset clears locks and returns moved channels home (possibly out of a locked group).
                    val info = EditorQueries.targetInfo(this, pid, keys)
                    if (info.values.any { it.explicitLock || (it.moved && it.groupLock) }) return@writeTransaction REFUSED
                }
                forEachBound(EditorDao.RESET_CHANNEL, keys) { k -> bindLong(1, now); bindLong(2, pid); bindText(3, k) }
                WriteResult.Done(keys.size)
            }
            is EditorWrite.CreateGroup -> createGroup(write, rules, now)
            is EditorWrite.DeleteGroups -> deleteGroups(write, rules, now)
            is EditorWrite.PlaceChannels -> db.writeTransaction {
                // §3.4: a locked-out (or unknown) group → GONE; the coordinates are the group's visible members (the
                // editor's list under [access]: missing and locked-out members keep their slots, as in ReorderChannels).
                if (!groupExists(this, pid, write.groupKey) || EditorQueries.groupLockedOut(this, pid, write.groupKey, access)) return@writeTransaction GONE
                val visible = visibleKeys(this, pid, write.groupKey, access)
                val visibleSet = visible.toHashSet()
                val block = write.block.distinct().filter { it in visibleSet }
                if (block.isEmpty()) return@writeTransaction GONE
                val inBlock = block.toHashSet()
                val rest = visible.filter { it !in inBlock }
                val i = EditorMoves.anchorIndex(rest, write.afterKey, write.beforeKey) ?: return@writeTransaction GONE
                reorderVisible(this, pid, write.groupKey, visible, block, i, now)
                WriteResult.Done(block.size)
            }
            is EditorWrite.PlaceGroups -> db.writeTransaction {
                // §3.4: every non-missing group (hidden and locked-out ones keep their slots); a locked-out block key is
                // dropped and a locked-out anchor counts as absent (GONE when no named anchor is left, never REFUSED).
                val full = EditorQueries.groupKeys(this, pid).map { it.first }
                val present = full.toHashSet()
                val lockedOut = rules.lockedOutGroups(this, pid)
                val block = write.block.distinct().filter { it in present && it !in lockedOut }
                if (block.isEmpty()) return@writeTransaction GONE
                val inBlock = block.toHashSet()
                val rest = full.filter { it !in inBlock }
                val i = EditorMoves.anchorIndex(rest, write.afterKey?.absentIf(lockedOut), write.beforeKey?.absentIf(lockedOut))
                    ?: return@writeTransaction GONE
                rewriteGroupOrder(this, pid, EditorMoves.splice(full, block, i), now)
                WriteResult.Done(block.size)
            }
            is EditorWrite.ResetGroups -> db.writeTransaction {
                val keys = groupTargetKeys(this, pid, write.target, rules)
                if (keys.isEmpty()) return@writeTransaction GONE
                if (controls.refusesLowering() && countGroups(this, pid, keys, "gp.locked = 1") > 0) return@writeTransaction REFUSED
                // GroupDao.deletePrefs: hidden, lock, order and name. Moves into or out of the group stay (§3.5).
                forEachBound("DELETE FROM group_prefs WHERE playlist_id = ? AND kind = 0 AND group_key = ?", keys) { k -> bindLong(1, pid); bindText(2, k) }
                WriteResult.Done(keys.size)
            }
        }
    }

    private suspend fun hideChannels(pid: Long, target: ChannelTarget, hidden: Boolean, rules: Rules, now: Long): WriteResult = db.writeTransaction {
        val access = rules.access
        if (target is ChannelTarget.AllOf && target.except.isEmpty()) {
            // One aggregate over the same list statement (no key list held), then the one upsert (data review 2026-10-18).
            val c = EditorQueries.listSql(pid, target.list, access, listOf(EditorQueries.COL_KEY, EditorQueries.COL_HIDDEN, EditorQueries.COL_LOCKED_OUT, EditorQueries.COL_RULE))
            val (n, rule) = usePrepared("SELECT COUNT(*), TOTAL(x_rh) FROM (${c.sql}) WHERE x_l = 0${EditorQueries.filterSql(target.filter)}") { st ->
                c.bind(st); st.step(); st.getLong(0).toInt() to st.getDouble(1).toInt()
            }
            if (n == 0) return@writeTransaction GONE
            val s = EditorQueries.hideAllSql(pid, target, access)
            usePrepared(s.sql) { st ->
                s.bind(st); st.bindLong(s.next - 2, if (hidden) 1 else 0); st.bindLong(s.next - 1, now)
                st.step()
            }
            return@writeTransaction WriteResult.Done(n, skippedByRule = if (hidden) 0 else rule)
        }
        val keys = rules.keys(this, pid, target)
        if (keys.isEmpty()) return@writeTransaction GONE
        forEachBound(ChannelPrefsDao.UPSERT_HIDDEN, keys) { k -> bindLong(1, pid); bindText(2, k); bindLong(3, if (hidden) 1 else 0); bindLong(4, now) }
        WriteResult.Done(keys.size, skippedByRule = if (hidden) 0 else countRuleHidden(this, pid, keys))
    }

    /**
     * Move to group (§3.5 rules a, b; §3.6). Into a custom-ordered target: `max + 1 …` in list order. Into one without a
     * custom order: its provider order is materialised densely first (which freezes it; Sort › Provider order undoes it),
     * then the moved channels follow. A move to a channel's own provider group writes NULL group and NULL order.
     */
    private suspend fun moveChannels(pid: Long, target: ChannelTarget, toKey: String, rules: Rules, now: Long): WriteResult = db.writeTransaction {
        // (Phone editor §3.4, B3) A locked-out destination behaves as absent: GONE.
        if (!groupExists(this, pid, toKey) || rules.groupLockedOut(this, pid, toKey)) return@writeTransaction GONE
        val keys = rules.keys(this, pid, target)
        if (keys.isEmpty()) return@writeTransaction GONE
        val info = EditorQueries.targetInfo(this, pid, keys)
        // C-B2 (data review 2026-10-18): a move that would leave a locked channel unlocked lowers protection (out of a
        // locked group, or an adult channel into a group whose lock was turned off). Locked to locked is fine.
        if (rules.refusesLowering()) {
            val target = EditorQueries.groupLockFacts(this, pid, toKey) ?: return@writeTransaction GONE
            if (info.values.any { it.lockedNow && !it.lockedIn(target.first, target.second) }) return@writeTransaction REFUSED
        }
        val movers = keys.filter { k -> info[k]?.let { it.effectiveKey != toKey || (it.moved && it.providerKey == toKey) } ?: false }
        val (back, into) = movers.partition { info[it]?.providerKey == toKey }
        if (into.isNotEmpty()) {
            val members = EditorQueries.members(this, pid, toKey)
            val custom = members.any { it.sortIndex != null }
            val base = if (custom) {
                members.maxOf { it.sortIndex ?: -1 } + 1
            } else {
                rewriteChannelOrder(this, pid, members.map { it.key }, now)
                members.size
            }
            forEachBound(ChannelPrefsDao.UPSERT_CUSTOM_GROUP, into.withIndex()) { (i, k) ->
                bindLong(1, pid); bindText(2, k); bindLong(3, now); bindText(4, toKey); bindLong(5, (base + i).toLong())
            }
        }
        forEachBound(ChannelPrefsDao.UPSERT_CUSTOM_GROUP, back) { k ->
            bindLong(1, pid); bindText(2, k); bindLong(3, now); bindNull(4); bindNull(5)
        }
        WriteResult.Done(movers.size)
    }

    /** Favorites in the default list (§3.5): created inside the transaction when none exists; adds keep list order. */
    private suspend fun favorite(pid: Long, target: ChannelTarget, on: Boolean, access: ParentalAccess, now: Long): WriteResult = db.writeTransaction {
        val keys = EditorQueries.resolveKeys(this, pid, target, access)
        if (keys.isEmpty()) return@writeTransaction GONE
        var list = EditorQueries.defaultListId(this)
        if (!on) {
            val id = list ?: return@writeTransaction WriteResult.Done(0)
            forEachBound("DELETE FROM favourite WHERE list_id = ? AND playlist_id = ? AND stable_key = ?", keys) { k -> bindLong(1, id); bindLong(2, pid); bindText(3, k) }
            return@writeTransaction WriteResult.Done(keys.size)
        }
        if (list == null) {
            exec("INSERT INTO favourite_list(name, sort_index, created_at) VALUES (?, 0, ?)") { bindText(1, FavouritesRepository.DEFAULT_NAME); bindLong(2, now) }
            list = queryLong("SELECT last_insert_rowid()")
        }
        val present = HashSet<String>()
        for (chunk in keys.chunked(EditorQueries.CHUNK)) {
            usePrepared("SELECT stable_key FROM favourite WHERE list_id = ?1 AND playlist_id = ?2 AND stable_key IN (${marks(chunk.size, 3)})") { st ->
                st.bindLong(1, list); st.bindLong(2, pid); chunk.forEachIndexed { i, k -> st.bindText(i + 3, k) }
                while (st.step()) present += st.getText(0)
            }
        }
        val add = keys.filter { it !in present }
        val base = queryLong("SELECT COALESCE(MAX(sort_index), -1) FROM favourite WHERE list_id = ?") { bindLong(1, list) } + 1
        forEachBound("INSERT OR IGNORE INTO favourite(list_id, playlist_id, stable_key, sort_index, added_at) VALUES (?, ?, ?, ?, ?)", add.withIndex()) { (i, k) ->
            bindLong(1, list); bindLong(2, pid); bindText(3, k); bindLong(4, base + i); bindLong(5, now)
        }
        WriteResult.Done(add.size)
    }

    /** (Phone editor §3.4) The ops a phone may never run (the phone reorders with Place*; it never locks, resets, sorts, favourites or numbers). */
    private fun phoneRefuses(write: EditorWrite): Boolean = when (write) {
        is EditorWrite.LockChannels, is EditorWrite.LockGroups, is EditorWrite.ResetChannels, is EditorWrite.ResetGroups,
        is EditorWrite.Favorite, is EditorWrite.SetNumber, is EditorWrite.SortChannels, is EditorWrite.SortGroups,
        is EditorWrite.ReorderChannels, is EditorWrite.ReorderGroups -> true
        is EditorWrite.HideChannels, is EditorWrite.HideGroups, is EditorWrite.MoveChannels, is EditorWrite.RenameChannel,
        is EditorWrite.RenameGroup, is EditorWrite.CreateGroup, is EditorWrite.DeleteGroups, is EditorWrite.PlaceChannels,
        is EditorWrite.PlaceGroups -> false
    }

    /**
     * (Phone editor §3.1, §3.4, S7, S14) A custom group: inserted with a `sort_index` below every LIVE group of the playlist
     * (distinct and decreasing, so under provider order the newest leads with no tie). The group order is rewritten only
     * when [EditorWrite.CreateGroup.beforeKey] is set or the playlist already has a custom group order (otherwise the
     * provider order stays unfrozen). A group-name hide rule that matches the name hides it at once ([WriteResult.Done.ruleHidden]).
     * A unique-key conflict throws (→ STORAGE; the API retries with a new key).
     */
    private suspend fun createGroup(write: EditorWrite.CreateGroup, rules: Rules, now: Long): WriteResult {
        val pid = write.playlistId
        val name = GroupNames.clean(write.name)
        if (!GroupKeys.isCustom(write.groupKey) || name == null) return REFUSED
        return db.writeTransaction {
            if (queryLong("SELECT COUNT(*) FROM playlist WHERE id = ?") { bindLong(1, pid) } == 0L) return@writeTransaction GONE
            exec(
                "INSERT INTO channel_group(playlist_id, kind, group_key, name, sort_index, is_adult, missing_since, rule_hidden, custom) " +
                    "VALUES (?1, 0, ?2, ?3, (SELECT COALESCE(MIN(sort_index), 0) FROM channel_group WHERE playlist_id = ?1 AND kind = 0) - 1, 0, NULL, 0, 1)",
            ) { bindLong(1, pid); bindText(2, write.groupKey); bindText(3, name) }
            val customOrder = queryLong("SELECT COUNT(*) FROM group_prefs WHERE playlist_id = ? AND kind = 0 AND custom_sort_index IS NOT NULL") { bindLong(1, pid) } > 0
            if (write.beforeKey != null || customOrder) {
                val full = EditorQueries.groupKeys(this, pid).map { it.first }
                val rest = full.filter { it != write.groupKey }
                // beforeKey null = first (the contract); an absent or locked-out anchor also puts it first.
                val before = write.beforeKey?.absentIf(rules.lockedOutGroups(this, pid))
                val i = if (before == null) 0 else EditorMoves.anchorIndex(rest, null, before) ?: 0
                rewriteGroupOrder(this, pid, EditorMoves.splice(full, listOf(write.groupKey), i), now)
            }
            WriteResult.Done(1, ruleHidden = applyGroupRule(this, pid, write.groupKey, name))
        }
    }

    /**
     * (Phone editor §3.4, S9) Deletes custom groups; their members go back to their provider groups (`custom_group_key` and
     * the custom group's `custom_sort_index` cleared), the groups' prefs and rows go. Non-custom and locked-out keys are
     * ignored (none left → GONE). While lowering is refused, a member that is locked now and would not be locked in its
     * provider group (ungrouped when that group was purged: its own lock only) refuses the whole delete.
     */
    private suspend fun deleteGroups(write: EditorWrite.DeleteGroups, rules: Rules, now: Long): WriteResult {
        val pid = write.playlistId
        if (write.keys.isEmpty()) return GONE
        return db.writeTransaction {
            val lockedOut = rules.lockedOutGroups(this, pid)
            val keys = ArrayList<String>()
            for (chunk in write.keys.toList().chunked(EditorQueries.CHUNK)) {
                usePrepared("SELECT group_key FROM channel_group WHERE playlist_id = ?1 AND kind = 0 AND custom = 1 AND group_key IN (${marks(chunk.size, 2)}) ORDER BY id") { st ->
                    st.bindLong(1, pid); chunk.forEachIndexed { i, k -> st.bindText(i + 2, k) }
                    while (st.step()) st.getText(0).let { if (it !in lockedOut) keys += it }
                }
            }
            if (keys.isEmpty()) return@writeTransaction GONE
            if (rules.refusesLowering()) {
                val members = ArrayList<String>()
                for (chunk in keys.chunked(EditorQueries.CHUNK)) {
                    usePrepared("SELECT stable_key FROM channel_prefs WHERE playlist_id = ?1 AND custom_group_key IN (${marks(chunk.size, 2)})") { st ->
                        st.bindLong(1, pid); chunk.forEachIndexed { i, k -> st.bindText(i + 2, k) }
                        while (st.step()) members += st.getText(0)
                    }
                }
                val info = EditorQueries.targetInfo(this, pid, members)
                val facts = HashMap<String, Pair<Boolean?, Boolean>?>()
                for (t in info.values) {
                    if (!t.lockedNow) continue
                    val home = t.providerKey?.let { k -> facts.getOrPut(k) { EditorQueries.groupLockFacts(this, pid, k) } }
                    val lockedAtHome = if (home == null) t.lockedIn(null, false) else t.lockedIn(home.first, home.second)
                    if (!lockedAtHome) return@writeTransaction REFUSED
                }
            }
            for (chunk in keys.chunked(EditorQueries.CHUNK)) {
                exec("UPDATE channel_prefs SET custom_group_key = NULL, custom_sort_index = NULL, updated_at = ?2 WHERE playlist_id = ?1 AND custom_group_key IN (${marks(chunk.size, 3)})") {
                    bindLong(1, pid); bindLong(2, now); chunk.forEachIndexed { i, k -> bindText(i + 3, k) }
                }
                exec("DELETE FROM group_prefs WHERE playlist_id = ?1 AND kind = 0 AND group_key IN (${marks(chunk.size, 2)})") {
                    bindLong(1, pid); chunk.forEachIndexed { i, k -> bindText(i + 2, k) }
                }
                exec("DELETE FROM channel_group WHERE playlist_id = ?1 AND kind = 0 AND custom = 1 AND group_key IN (${marks(chunk.size, 2)})") {
                    bindLong(1, pid); chunk.forEachIndexed { i, k -> bindText(i + 2, k) }
                }
            }
            WriteResult.Done(keys.size)
        }
    }

    /** (Phone editor §3.4) RenameGroup on a custom key renames the row itself; a name that cleans to nothing changes nothing. */
    private suspend fun renameCustomGroup(conn: PooledConnection, pid: Long, key: String, raw: String?, now: Long): WriteResult {
        val name = GroupNames.clean(raw) ?: return WriteResult.Done(0)
        conn.exec("UPDATE channel_group SET name = ? WHERE playlist_id = ? AND kind = 0 AND group_key = ? AND custom = 1") { bindText(1, name); bindLong(2, pid); bindText(3, key) }
        conn.exec("UPDATE group_prefs SET custom_name = NULL, updated_at = ? WHERE playlist_id = ? AND kind = 0 AND group_key = ? AND custom_name IS NOT NULL") {
            bindLong(1, now); bindLong(2, pid); bindText(3, key)
        }
        return WriteResult.Done(1, ruleHidden = applyGroupRule(conn, pid, key, name))
    }

    /**
     * (Phone editor §3.4, S14) The group half of the hide-rule pass for one custom row: `rule_hidden` = whether a
     * group-name rule matches [name] (only group-name rules set a group's flag, so this is what the next pass computes).
     * Returns the matching pattern.
     */
    private suspend fun applyGroupRule(conn: PooledConnection, pid: Long, key: String, name: String): String? {
        val pattern = RuleHiddenPass.groupRule(conn, pid, name)
        conn.exec("UPDATE channel_group SET rule_hidden = ? WHERE playlist_id = ? AND kind = 0 AND group_key = ? AND rule_hidden != ?") {
            val v = if (pattern != null) 1L else 0L
            bindLong(1, v); bindLong(2, pid); bindText(3, key); bindLong(4, v)
        }
        return pattern
    }

    private suspend fun isCustomGroup(conn: PooledConnection, pid: Long, key: String): Boolean =
        GroupKeys.isCustom(key) &&
            conn.queryLong("SELECT COUNT(*) FROM channel_group WHERE playlist_id = ? AND kind = 0 AND group_key = ? AND custom = 1") { bindLong(1, pid); bindText(2, key) } > 0

    /** A locked-out anchor is treated as absent: a key no group has. */
    private fun String.absentIf(lockedOut: Set<String>): String = if (this in lockedOut) ABSENT_KEY else this

    // ------------------------------------------------------------------------------------------------ helpers

    /**
     * The ReorderChannels body (§3.5), shared with PlaceChannels: [block] goes to [toIndex] of [visible] (the list's
     * coordinates); members not in [visible] (missing, or locked out) keep their slots and the visible ones take the new
     * order in the remaining slots; then the dense rewrite.
     */
    private suspend fun reorderVisible(conn: PooledConnection, pid: Long, groupKey: String, visible: List<String>, block: List<String>, toIndex: Int, now: Long) {
        val full = EditorQueries.members(conn, pid, groupKey).map { it.key }
        val visibleSet = visible.toHashSet()
        val spliced = EditorMoves.splice(visible, block, toIndex)
        var vi = 0
        val order = full.map { if (it in visibleSet) spliced[vi++] else it }
        rewriteChannelOrder(conn, pid, order, now)
    }

    /** The dense rewrite of a group's channel order (`custom_sort_index` 0 … n − 1), one batch in the transaction. */
    private suspend fun rewriteChannelOrder(conn: PooledConnection, pid: Long, orderedKeys: List<String>, now: Long) {
        conn.forEachBound(EditorDao.UPSERT_SORT_INDEX, orderedKeys.withIndex()) { (i, k) ->
            bindLong(1, pid); bindText(2, k); bindLong(3, now); bindLong(4, i.toLong())
        }
    }

    /** `GroupDao.setGroupOrder` over the full ordered key list, batched in the transaction. */
    private suspend fun rewriteGroupOrder(conn: PooledConnection, pid: Long, orderedKeys: List<String>, now: Long) {
        conn.forEachBound(EditorQueries.UPSERT_GROUP_SORT_INDEX, orderedKeys.withIndex()) { (i, k) ->
            bindLong(1, pid); bindText(2, k); bindLong(3, i.toLong()); bindLong(4, now)
        }
    }

    /** The group's channels as the editor lists them (filter All, [access]): the coordinates of a channel Reorder. */
    private suspend fun visibleKeys(conn: PooledConnection, pid: Long, groupKey: String, access: ParentalAccess): List<String> {
        val s = EditorQueries.listSql(pid, EditorList.Group(groupKey), access, listOf(EditorQueries.COL_KEY, EditorQueries.COL_LOCKED_OUT))
        return conn.usePrepared(s.sql) { st ->
            s.bind(st)
            buildList { while (st.step()) if (st.getLong(1) == 0L) add(st.getText(0)) }
        }
    }

    /** A group target's keys in the user's order; PHONE drops keys locked out under its access (§3.4). */
    private suspend fun groupTargetKeys(conn: PooledConnection, pid: Long, target: GroupTarget, rules: Rules): List<String> {
        val all = EditorQueries.groupKeys(conn, pid)
        val lockedOut = rules.lockedOutGroups(conn, pid)
        return when (target) {
            is GroupTarget.Keys -> all.map { it.first }.filter { it in target.keys }
            is GroupTarget.AllOf -> all.filter { (k, hidden) -> (target.showHidden || !hidden) && k !in target.except }.map { it.first }
        }.filter { it !in lockedOut }
    }

    private suspend fun countGroups(conn: PooledConnection, pid: Long, keys: List<String>, predicate: String): Int {
        var n = 0
        for (chunk in keys.chunked(EditorQueries.CHUNK)) {
            n += conn.queryLong(
                "SELECT COUNT(*) ${EditorQueries.GROUPS_FROM}WHERE g.playlist_id = ?1 AND g.kind = 0 AND g.group_key IN (${marks(chunk.size, 2)}) AND $predicate",
            ) { bindLong(1, pid); chunk.forEachIndexed { i, k -> bindText(i + 2, k) } }.toInt()
        }
        return n
    }

    private suspend fun countRuleHidden(conn: PooledConnection, pid: Long, keys: List<String>): Int {
        var n = 0
        for (chunk in keys.chunked(EditorQueries.CHUNK)) {
            n += conn.queryLong("SELECT COUNT(*) FROM channel WHERE playlist_id = ?1 AND rule_hidden = 1 AND stable_key IN (${marks(chunk.size, 2)})") {
                bindLong(1, pid); chunk.forEachIndexed { i, k -> bindText(i + 2, k) }
            }.toInt()
        }
        return n
    }

    private suspend fun groupExists(conn: PooledConnection, pid: Long, key: String): Boolean =
        conn.queryLong("SELECT COUNT(*) FROM channel_group WHERE playlist_id = ? AND kind = 0 AND group_key = ?") { bindLong(1, pid); bindText(2, key) } > 0

    private suspend fun channelExists(conn: PooledConnection, pid: Long, key: String): Boolean =
        conn.queryLong("SELECT COUNT(*) FROM channel WHERE playlist_id = ? AND stable_key = ?") { bindLong(1, pid); bindText(2, key) } > 0

    /** Enabled channel-name rules per playlist, compiled (for a rule-hidden row's detail, §2.6). */
    private suspend fun channelRules(conn: PooledConnection, playlists: Set<Long>): Map<Long, List<Pair<RuleMatcher, String>>> {
        val out = HashMap<Long, MutableList<Pair<RuleMatcher, String>>>()
        for (pid in playlists) {
            conn.usePrepared("SELECT id, pattern, is_regex FROM hide_rule WHERE playlist_id = ? AND enabled = 1 AND target = ? ORDER BY id") { st ->
                st.bindLong(1, pid); st.bindLong(2, RuleTarget.CHANNEL_NAME.ordinal.toLong())
                while (st.step()) {
                    val pattern = st.getText(1)
                    val r = RuleMatcher.compile(st.getLong(0), RuleDraft(RuleTarget.CHANNEL_NAME, pattern, st.getLong(2) != 0L))
                    if (r is RuleMatcher.Result.Ok) out.getOrPut(pid) { ArrayList() } += r.matcher to pattern
                }
            }
        }
        return out
    }

    private fun safeMatch(m: RuleMatcher, text: String): Boolean = try {
        m.matches(text, System.nanoTime() + RULE_MATCH_BUDGET_NS)
    } catch (e: RegexBudgetExceeded) {
        false
    }

    private fun collator(): Collator = Collator.getInstance(Locale.getDefault()).apply { strength = Collator.SECONDARY }

    internal fun busy(e: Throwable): Boolean {
        var t: Throwable? = e
        while (t != null) {
            val m = t.message ?: ""
            if ("SQLITE_BUSY" in m || "database is locked" in m) return true
            t = t.cause
        }
        return false
    }

    private class Sums(val total: Long = 0, val hidden: Long = 0, val ruleHidden: Long = 0, val locked: Long = 0, val lockedByGroup: Long = 0, val favorite: Long = 0) {
        operator fun plus(o: Sums) = Sums(total + o.total, hidden + o.hidden, ruleHidden + o.ruleHidden, locked + o.locked, lockedByGroup + o.lockedByGroup, favorite + o.favorite)
        operator fun minus(o: Sums) = Sums(total - o.total, hidden - o.hidden, ruleHidden - o.ruleHidden, locked - o.locked, lockedByGroup - o.lockedByGroup, favorite - o.favorite)
        fun toSummary() = SelectionSummary(
            total = total.toInt(), hidden = hidden.toInt(), ruleHidden = ruleHidden.toInt(), locked = locked.toInt(),
            lockedByGroup = lockedByGroup.toInt(), favorite = favorite.toInt(), fromLockedGroup = lockedByGroup.toInt(),
        )
    }

    private suspend fun PooledConnection.sums(sql: String, bind: (androidx.sqlite.SQLiteStatement) -> Unit): Sums = usePrepared(sql) { st ->
        bind(st)
        if (!st.step()) Sums() else Sums(st.getLong(0), st.getDouble(1).toLong(), st.getDouble(2).toLong(), st.getDouble(3).toLong(), st.getDouble(4).toLong(), st.getDouble(5).toLong())
    }

    private class RawRow(st: androidx.sqlite.SQLiteStatement) {
        val id = st.getLong(0)
        val playlistId = st.getLong(1)
        val stableKey: String = st.getText(2)
        val name: String = st.getText(3)
        val providerName: String = st.getText(4)
        val customNumber: Int? = if (st.isNull(5)) null else st.getLong(5).toInt()
        val number: Int? = if (st.isNull(6)) null else st.getLong(6).toInt()
        val sortIndex = st.getLong(7).toInt()
        val logo: String? = if (st.isNull(8)) null else st.getText(8)
        val hidden = st.getLong(9) != 0L
        val ruleHidden = st.getLong(10) != 0L
        val ownLock = st.getLong(11) != 0L
        val groupLock = st.getLong(12) != 0L
        val groupName: String? = if (st.isNull(13)) null else st.getText(13)
        val favorite = st.getLong(14) != 0L
        var movedFrom: String? = if (st.isNull(15)) null else st.getText(15)
        val renamed = st.getLong(16) != 0L
        val mode: String = st.getText(17)
        val rawName: String = st.getText(18)
        /** (Code review 2026-11-25, data m1) The provider group's name. */
        val providerGroup: String? = if (st.isNull(19)) null else st.getText(19)
        /** (K2) The provider group's key (null when it is gone). */
        val movedFromKey: String? = if (st.isNull(20)) null else st.getText(20)
        var rulePattern: String? = null
        var noEvent = false

        fun toRow() = EditorChannelRow(
            stableKey = stableKey, name = name, providerName = providerName,
            number = customNumber ?: ChannelRepository.number(mode, number, sortIndex), customNumber = customNumber, logoUrl = logo,
            hidden = hidden, ruleHidden = ruleHidden, rulePattern = rulePattern,
            locked = ownLock, lockedByGroup = if (groupLock) groupName ?: "" else null,
            favorite = favorite, movedFrom = movedFrom, renamed = renamed, noEvent = noEvent,
            // (Phone editor, WP-A's additive field) the effective group's shown name (column 13).
            groupName = groupName,
        )
    }

    companion object {
        private const val TAG = "ChannelEditor"
        const val CHANGES_DEBOUNCE_MS = 300L
        /** A short pause before the one retry after SQLITE_BUSY, so the other writer can finish. */
        const val BUSY_RETRY_DELAY_MS = 75L
        private const val RULE_MATCH_BUDGET_NS = 50_000_000L
        private val GONE = WriteResult.Failed(WriteFailure.GONE)
        private val REFUSED = WriteResult.Failed(WriteFailure.REFUSED)
        /** `groupFacts` cap (`LanLimits.EDITOR_GROUPS_MAX`, §3.4). */
        const val GROUP_FACTS_MAX = 5_000
        /** Never a group key (provider keys start `xcat:` / `g:`, custom ones `u:`). */
        private const val ABSENT_KEY = "\u0000"

        /** §3.7: every table but `channel_prefs`, which is watched through the prefs signature. */
        val CHANGE_TABLES = arrayOf("channel", "channel_group", "group_prefs", "favourite", "hide_rule", "playlist")

        /** A page of rows (§4 item 1): the guide's block shape plus prefs, the effective group and the favorite flag. */
        private const val ROW_SELECT =
            "SELECT c.id, c.playlist_id, c.stable_key, COALESCE(cp.custom_name, c.display_name, c.name), COALESCE(c.display_name, c.name), " +
                "cp.custom_number, c.number, c.sort_index, COALESCE(cp.custom_logo, c.logo_url), COALESCE(cp.hidden, 0), c.rule_hidden, " +
                "${EditorQueries.OWN_LOCK}, ${EditorQueries.GROUP_LOCK}, COALESCE(gp.custom_name, g.name), ${EditorQueries.FAVORITE}, " +
                "CASE WHEN gt.id IS NOT NULL AND (g0.id IS NULL OR gt.id != g0.id) THEN COALESCE(gp0.custom_name, g0.name, '') END, " +
                "cp.custom_name IS NOT NULL, p.numbering_mode, c.name, g0.name, g0.group_key " +
                EditorQueries.ALL_FROM +
                "LEFT JOIN group_prefs gp0 ON gp0.playlist_id = c.playlist_id AND gp0.kind = g0.kind AND gp0.group_key = g0.group_key "

        private fun summaryCols(defaultListId: Long?) = listOf(
            EditorQueries.COL_KEY,
            EditorQueries.COL_HIDDEN,
            EditorQueries.COL_LOCKED_OUT,
            Col("COALESCE(cp.hidden, 0) != 0", "x_uh"),
            Col("(c.rule_hidden = 1 AND COALESCE(cp.hidden, 0) = 0)", "x_rh"),
            Col("(${EditorQueries.OWN_LOCK} OR ${EditorQueries.GROUP_LOCK})", "x_lk"),
            Col(EditorQueries.GROUP_LOCK, "x_gl"),
            Col(EditorQueries.favoriteSql(defaultListId), "x_fav"),
        )
        private const val SUMMARY_SUMS = "COUNT(*), TOTAL(x_uh), TOTAL(x_rh), TOTAL(x_lk), TOTAL(x_gl), TOTAL(x_fav)"
    }
}
