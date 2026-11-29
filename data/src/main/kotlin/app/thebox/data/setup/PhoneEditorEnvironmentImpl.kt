package app.thebox.data.setup

import app.thebox.core.editor.ChannelEditorRepository
import app.thebox.core.parental.ParentalSession
import app.thebox.core.parental.ParentalState
import app.thebox.core.phoneeditor.PhoneEditorEnvironment
import app.thebox.core.phoneeditor.PhonePlaylist
import app.thebox.data.db.dao.PlaylistDao
import app.thebox.data.di.IoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What a CHANNEL_EDITOR phone session reads from the app (docs/design/m6-phone-editor.md §5.1): the editor repository,
 * the playlists by id, name and live count only (never a URL, a login or a credential ref), and the parental state.
 */
@Singleton
class PhoneEditorEnvironmentImpl @Inject constructor(
    override val repo: ChannelEditorRepository,
    private val playlistDao: PlaylistDao,
    private val parental: ParentalSession,
    @IoDispatcher private val io: CoroutineDispatcher,
) : PhoneEditorEnvironment {
    /** In the TV's playlist order (`sort_index`, then id); disabled playlists included, as the TV editor edits them. */
    override suspend fun playlists(): List<PhonePlaylist> = withContext(io) {
        playlistDao.all().map { PhonePlaylist(it.id, it.name, it.liveCount) }
    }

    override fun parental(): ParentalState = parental.state.value

    /** Only changes of `queryKey` (access or locked-in-guide mode), not the subscription's own value. */
    override fun parentalChanges(): Flow<Unit> = parental.state.map { it.queryKey }.distinctUntilChanged().drop(1).map { }
}
