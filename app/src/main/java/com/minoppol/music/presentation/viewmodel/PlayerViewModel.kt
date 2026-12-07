package com.minoppol.music.presentation.viewmodel

import android.annotation.SuppressLint
import android.app.Activity
import android.net.Uri
import android.os.Trace
import android.media.MediaMetadataRetriever
import kotlinx.coroutines.withContext
import androidx.compose.animation.core.Animatable
import androidx.core.content.ContextCompat
import com.minoppol.music.data.model.LibraryTabId
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import android.content.Context
import android.os.Bundle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.media3.common.Timeline
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.minoppol.music.R
import com.minoppol.music.data.EotStateHolder
import com.minoppol.music.data.database.AlbumArtThemeDao
import com.minoppol.music.data.media.CoverArtUpdate
import com.minoppol.music.data.media.CustomMetadataChanges
import com.minoppol.music.data.model.Album
import com.minoppol.music.data.model.Artist
import com.minoppol.music.data.model.FolderSource
import com.minoppol.music.data.model.Genre
import com.minoppol.music.data.model.Lyrics
import com.minoppol.music.data.model.LyricsSourcePreference
import com.minoppol.music.data.model.SearchFilterType
import com.minoppol.music.data.model.Song
import com.minoppol.music.data.model.SortOption
import com.minoppol.music.data.model.cjkSortKey
import com.minoppol.music.data.model.toLibraryTabIdOrNull
import com.minoppol.music.data.provider.SharedArtworkContentProvider
import com.minoppol.music.data.preferences.CarouselStyle
import com.minoppol.music.data.preferences.SwipeToQueueAction
import com.minoppol.music.data.preferences.LibraryNavigationMode
import com.minoppol.music.data.preferences.FloatingPlayButtonPosition
import com.minoppol.music.data.preferences.NavBarStyle
import com.minoppol.music.data.preferences.FullPlayerLoadingTweaks
import com.minoppol.music.data.preferences.AlbumArtPaletteStyle
import com.minoppol.music.data.preferences.ThemePreferencesRepository
import com.minoppol.music.data.preferences.UserPreferencesRepository
import com.minoppol.music.data.preferences.AlbumArtQuality
import com.minoppol.music.data.preferences.ThemePreference
import com.minoppol.music.data.repository.LyricsSearchEntry
import com.minoppol.music.data.repository.LyricsSearchResult
import com.minoppol.music.data.repository.MusicRepository
import com.minoppol.music.data.repository.PlatformLyricsSearchEntry
import com.minoppol.music.data.service.MusicNotificationProvider
import com.minoppol.music.data.service.player.DualPlayerEngine
import com.minoppol.music.data.worker.SyncManager
import com.minoppol.music.utils.AppShortcutManager
import com.minoppol.music.utils.ValidatedLyricsImport
import com.minoppol.music.utils.QueueUtils
import com.minoppol.music.utils.MediaItemBuilder
import com.minoppol.music.utils.LocalArtworkUri
import com.minoppol.music.utils.LyricsUtils
import com.minoppol.music.utils.StorageType
import com.minoppol.music.utils.StorageUtils
import com.minoppol.music.utils.traceSection
import com.minoppol.music.utils.ZipShareHelper
import com.minoppol.music.presentation.selection.flattenDistinctGroups
import com.minoppol.music.presentation.selection.effectiveLibraryStorageFilter
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.util.Locale
import javax.inject.Inject
import androidx.paging.PagingData
import androidx.paging.cachedIn
import com.minoppol.music.data.diagnostics.AdvancedPerformanceDiagnostics

private const val ENABLE_FOLDERS_SOURCE_SWITCHING = true
private const val MAX_ALBUM_BATCH_SELECTION = 6
private const val SONG_ID_QUERY_CHUNK_SIZE = 900
private const val HOME_MIX_PREVIEW_LIMIT = 48
private const val EXTERNAL_SONG_ID_PREFIX = "external:"
private val LOCAL_PLAYBACK_SCHEMES = setOf("content", "file", "android.resource")

private fun List<Song>.toPlaybackQueue(): ImmutableList<Song> = when (this) {
    is PersistentList<Song> -> this
    is ImmutableList<Song> -> this
    else -> this.toPersistentList()
}

private fun ImmutableList<Song>.asPersistentPlaybackQueue(): PersistentList<Song> =
    this as? PersistentList<Song> ?: this.toPersistentList()

private fun ImmutableList<Song>.replaceSong(updatedSong: Song): ImmutableList<Song> {
    val index = indexOfFirst { it.id == updatedSong.id }
    if (index == -1) return this
    return asPersistentPlaybackQueue().replacingAt(index, updatedSong)
}

private fun ImmutableList<Song>.removeSongById(songId: String): ImmutableList<Song> {
    val index = indexOfFirst { it.id == songId }
    if (index == -1) return this
    return asPersistentPlaybackQueue().removingAt(index)
}

private fun ImmutableList<Song>.removeSongsByIds(songIds: Set<String>): ImmutableList<Song> {
    if (songIds.isEmpty()) return this
    return asPersistentPlaybackQueue().removeAll { it.id in songIds }
}

private fun ImmutableList<Song>.moveSong(fromIndex: Int, toIndex: Int): ImmutableList<Song> {
    if (fromIndex == toIndex || fromIndex !in indices || toIndex !in indices) return this
    val movedSong = this[fromIndex]
    return asPersistentPlaybackQueue()
        .removingAt(fromIndex)
        .addingAt(toIndex, movedSong)
}

private fun moveQueueIndex(index: Int, fromIndex: Int, toIndex: Int): Int {
    if (index == C.INDEX_UNSET || fromIndex == toIndex) return index
    return when {
        index == fromIndex -> toIndex
        fromIndex < toIndex && index in (fromIndex + 1)..toIndex -> index - 1
        toIndex < fromIndex && index in toIndex until fromIndex -> index + 1
        else -> index
    }
}

private data class QueueTimelineSignature(
    val count: Int,
    val orderHash: Long,
    val firstMediaId: String?,
    val lastMediaId: String?
)

data class PlaybackAudioMetadata(
    val mediaId: String? = null,
    val mimeType: String? = null,
    val bitrate: Int? = null,
    val sampleRate: Int? = null,
    val channelCount: Int? = null,
    val bitDepth: Int? = null
)

private fun reconcileScriptQuality(raw: String, meta: PlaybackAudioMetadata?): String {
    if (meta == null || meta.mimeType.isNullOrBlank()) return raw
    val mime = meta.mimeType.lowercase()
    val atmosLike = mime.contains("ec-3") || mime.contains("eac3") ||
        mime.contains("ac-4") || mime.contains("ac4") || (meta.channelCount ?: 0) >= 6
    if ((raw == com.minoppol.music.data.lxmusic.LxQualities.ATMOS ||
            raw == com.minoppol.music.data.lxmusic.LxQualities.ATMOS_PLUS) && atmosLike
    ) return raw
    return when {
        mime.contains("mpeg") || mime.contains("mp4a") || mime.contains("aac") ||
            mime.contains("opus") || mime.contains("vorbis") || mime.contains("amr") ->
            when (raw) {
                com.minoppol.music.data.lxmusic.LxQualities.Q128,
                com.minoppol.music.data.lxmusic.LxQualities.Q320 -> raw
                else ->
                    if ((meta.bitrate ?: 0) >= 256_000) com.minoppol.music.data.lxmusic.LxQualities.Q320
                    else com.minoppol.music.data.lxmusic.LxQualities.Q128
            }
        mime.contains("flac") ->
            when (raw) {
                com.minoppol.music.data.lxmusic.LxQualities.FLAC -> raw
                else -> {
                    val hiRes = (meta.sampleRate ?: 0) > 48_000 || meta.bitDepth == 24
                    if (hiRes) raw else com.minoppol.music.data.lxmusic.LxQualities.FLAC
                }
            }
        else -> raw
    }
}

private data class SortOptionsSnapshot(
    val songSort: SortOption,
    val albumSort: SortOption,
    val artistSort: SortOption,
    val folderSort: SortOption,
    val favoriteSort: SortOption,
)

private data class PreparedPlaybackQueueSegments(
    val beforeCurrent: List<MediaItem>,
    val afterCurrent: List<MediaItem>,
    val currentIndex: Int
)

private data class PendingMetadataEdit(
    val song: Song,
    val title: String,
    val artist: String,
    val album: String,
    val albumArtist: String,
    val composer: String,
    val genre: String,
    val lyrics: String,
    val trackNumber: Int,
    val discNumber: Int?,
    val replayGainTrackGainDb: String?,
    val replayGainAlbumGainDb: String?,
    val coverArtUpdate: CoverArtUpdate?,
    val customMetadataChanges: CustomMetadataChanges
)

private data class PendingBatchMetadataEdit(
    val songs: List<Song>,
    val title: String?,
    val artist: String?,
    val album: String?,
    val albumArtist: String?,
    val composer: String?,
    val genre: String?,
    val lyrics: String?,
    val trackNumber: Int?,
    val discNumber: Int?,
    val replayGainTrackGainDb: String?,
    val replayGainAlbumGainDb: String?,
    val coverArtUpdate: CoverArtUpdate?
)

private data class PendingLyricsSave(
    val song: Song,
    val lyrics: Lyrics,
    val preferSynced: Boolean
)

private data class ResolvedAlbumSelection(
    val albums: List<Album>,
    val songs: List<Song>,
    val wasTrimmed: Boolean
)

enum class PlayerFavoriteKind { LOCAL, NETEASE, TENCENT, KUGOU, KUWO, DISABLED }

enum class PlaybackOrigin { LOCAL, ONLINE }

@androidx.annotation.OptIn(UnstableApi::class)
@SuppressLint("LogNotTimber")
@OptIn(coil.annotation.ExperimentalCoilApi::class, ExperimentalCoroutinesApi::class)
@HiltViewModel
class PlayerViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val musicRepository: MusicRepository,
    private val userPreferencesRepository: UserPreferencesRepository,
    private val themePreferencesRepository: ThemePreferencesRepository,
    private val albumArtThemeDao: AlbumArtThemeDao,
    val syncManager: SyncManager,

    private val dualPlayerEngine: DualPlayerEngine,
    private val appShortcutManager: AppShortcutManager,
    private val listeningStatsTracker: ListeningStatsTracker,
    private val dailyMixStateHolder: DailyMixStateHolder,
    private val lyricsStateHolder: LyricsStateHolder,
    private val queueStateHolder: QueueStateHolder,
    private val queueUndoStateHolder: QueueUndoStateHolder,
    private val playlistDismissUndoStateHolder: PlaylistDismissUndoStateHolder,
    private val playbackStateHolder: PlaybackStateHolder,
    private val connectivityStateHolder: ConnectivityStateHolder,
    private val sleepTimerStateHolder: SleepTimerStateHolder,
    private val searchStateHolder: SearchStateHolder,
    private val libraryStateHolder: LibraryStateHolder,
    private val folderNavigationStateHolder: FolderNavigationStateHolder,
    private val libraryTabsStateHolder: LibraryTabsStateHolder,
    private val metadataEditStateHolder: MetadataEditStateHolder,
    private val songRemovalStateHolder: SongRemovalStateHolder,
    private val externalMediaStateHolder: ExternalMediaStateHolder,
    val themeStateHolder: ThemeStateHolder,
    val multiSelectionStateHolder: MultiSelectionStateHolder,
    val playlistSelectionStateHolder: PlaylistSelectionStateHolder,
    private val sessionToken: SessionToken,
    private val mediaControllerFactory: com.minoppol.music.data.media.MediaControllerFactory,
    private val lxPlaybackQualityTracker: com.minoppol.music.data.lxmusic.LxPlaybackQualityTracker,
    private val neteaseCookieStore: com.minoppol.music.data.lxmusic.netease.NeteaseCookieStore,
    private val tencentCookieStore: com.minoppol.music.data.lxmusic.tencent.TencentCookieStore,
    private val kugouCookieStore: com.minoppol.music.data.lxmusic.kugou.KugouCookieStore,
    private val kuwoCookieStore: com.minoppol.music.data.lxmusic.kuwo.KuwoCookieStore,
    private val lxMusicRepository: com.minoppol.music.data.lxmusic.LxMusicRepository,
    private val lxStreamProxy: com.minoppol.music.data.lxmusic.LxMusicStreamProxy,
    private val cloudOfflineRepository: com.minoppol.music.data.offline.CloudOfflineRepository,
) : ViewModel() {

    private val _playerUiState = MutableStateFlow(PlayerUiState())
    val playerUiState: StateFlow<PlayerUiState> = _playerUiState.asStateFlow()

    val queueFlow: StateFlow<ImmutableList<Song>> = _playerUiState
        .map { it.currentPlaybackQueue }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = persistentListOf()
        )

    val stablePlayerState: StateFlow<StablePlayerState> = playbackStateHolder.stablePlayerState
    val albumArtPaletteStyle: StateFlow<AlbumArtPaletteStyle> = themePreferencesRepository
        .albumArtPaletteStyleFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = AlbumArtPaletteStyle.default
        )
    /**
     * High-frequency playback position should not force global UI recomposition.
     * Keep a dedicated position flow for real-time UI elements (seek bars, lyrics timing).
     */
    val currentPlaybackPosition: StateFlow<Long> = playbackStateHolder.currentPosition
    val playbackHistory = listeningStatsTracker.playbackHistory

    private val _playbackAudioMetadata = MutableStateFlow(PlaybackAudioMetadata())
    val playbackAudioMetadata: StateFlow<PlaybackAudioMetadata> = _playbackAudioMetadata.asStateFlow()

    val currentLxQuality: StateFlow<String?> =
        combine(
            stablePlayerState.map { state ->
                state.currentSong?.let { Triple(it.id, it.lxMusicSource, it.lxMusicSongMid) }
            }.distinctUntilChanged(),
            lxPlaybackQualityTracker.qualities,
            _playbackAudioMetadata,
        ) { key, qualities, audioMeta ->
            val songId = key?.first
            val source = key?.second
            val mid = key?.third
            if (source.isNullOrBlank() || mid.isNullOrBlank()) return@combine null
            val tracked = qualities[com.minoppol.music.data.lxmusic.LxPlaybackQualityTracker.key(source, mid)]
                ?: return@combine null
            if (tracked.trusted) {
                tracked.quality
            } else {
                reconcileScriptQuality(tracked.quality, audioMeta.takeIf { it.mediaId == songId })
            }
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = null,
        )

    private val lyricsLoadCallback = object : LyricsLoadCallback {
        override fun onLoadingStarted(songId: String) {
            playbackStateHolder.updateStablePlayerState { state ->
                if (state.currentSong?.id != songId) state
                else state.copy(isLoadingLyrics = true, lyrics = null)
            }
        }

        override fun onLyricsLoaded(songId: String, lyrics: Lyrics?) {
            playbackStateHolder.updateStablePlayerState { state ->
                if (state.currentSong?.id != songId) state
                else state.copy(isLoadingLyrics = false, lyrics = lyrics)
            }
        }
    }



    private val _playlistPickerStorageFilter = MutableStateFlow(com.minoppol.music.data.model.StorageFilter.OFFLINE)
    val playlistPickerStorageFilter: StateFlow<com.minoppol.music.data.model.StorageFilter> = _playlistPickerStorageFilter.asStateFlow()

    /**
     * Paginated songs for efficient display in LibraryScreen.
     * Uses Paging 3 for memory-efficient loading of large libraries.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val paginatedSongs: Flow<PagingData<Song>> = libraryStateHolder.songsPagingFlow
        .cachedIn(viewModelScope)

    @OptIn(ExperimentalCoroutinesApi::class)
    val playlistPickerFavoriteSongs: Flow<PagingData<Song>> = combine(
        libraryStateHolder.currentSongSortOption,
        _playlistPickerStorageFilter
    ) { sortOption, storageFilter ->
        sortOption to storageFilter
    }
        .flatMapLatest { (sortOption, storageFilter) ->
            musicRepository.getPaginatedFavoriteSongs(
                sortOption = sortOption,
                storageFilter = storageFilter
            )
        }
        .cachedIn(viewModelScope)

    @OptIn(ExperimentalCoroutinesApi::class)
    val playlistPickerSongs: Flow<PagingData<Song>> = combine(
        libraryStateHolder.currentSongSortOption,
        _playlistPickerStorageFilter
    ) { sortOption, storageFilter ->
        sortOption to storageFilter
    }
        .flatMapLatest { (sortOption, storageFilter) ->
            musicRepository.getPaginatedSongs(
                sortOption = sortOption,
                storageFilter = storageFilter
            )
        }
        .cachedIn(viewModelScope)

    @OptIn(ExperimentalCoroutinesApi::class)
    val currentSongArtists: StateFlow<ImmutableList<Artist>> = stablePlayerState
        .map { it.currentSong?.id }
        .distinctUntilChanged()
        .flatMapLatest { songId ->
            val idLong = songId?.toLongOrNull()
            if (idLong == null) flowOf<ImmutableList<Artist>>(persistentListOf())
            else musicRepository.getArtistsForSong(idLong).map { it.toImmutableList() }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), persistentListOf())

    private val _sheetState = MutableStateFlow(PlayerSheetState.COLLAPSED)
    val sheetState: StateFlow<PlayerSheetState> = _sheetState.asStateFlow()
    private val _isSheetVisible = MutableStateFlow(false)
    private val _bottomBarHeight = MutableStateFlow(0)
    val bottomBarHeight: StateFlow<Int> = _bottomBarHeight.asStateFlow()
    private val _predictiveBackCollapseFraction = MutableStateFlow(0f)
    val predictiveBackCollapseFraction: StateFlow<Float> = _predictiveBackCollapseFraction.asStateFlow()
    private val _predictiveBackSwipeEdge = MutableStateFlow<Int?>(null)
    val predictiveBackSwipeEdge: StateFlow<Int?> = _predictiveBackSwipeEdge.asStateFlow()
    private val _isQueueSheetVisible = MutableStateFlow(false)
    val isQueueSheetVisible: StateFlow<Boolean> = _isQueueSheetVisible.asStateFlow()

    val playerContentExpansionFraction = Animatable(0f)

    private val _isMiniPlayerDismissing = MutableStateFlow(false)
    val isMiniPlayerDismissing: StateFlow<Boolean> = _isMiniPlayerDismissing.asStateFlow()

    private val _dockExitDirectionSign = MutableStateFlow(0f)
    val dockExitDirectionSign: StateFlow<Float> = _dockExitDirectionSign.asStateFlow()

    fun setMiniPlayerDismissing(dismissing: Boolean) {
        _isMiniPlayerDismissing.value = dismissing
    }

    fun setDockExitDirectionSign(sign: Float) {
        _dockExitDirectionSign.value = sign
    }

    private val _selectedSongForInfo = MutableStateFlow<Song?>(null)
    val selectedSongForInfo: StateFlow<Song?> = _selectedSongForInfo.asStateFlow()

    val currentAlbumArtColorSchemePair: StateFlow<ColorSchemePair?> = themeStateHolder.currentAlbumArtColorSchemePair
    val activePlayerColorSchemePair: StateFlow<ColorSchemePair?> = themeStateHolder.activePlayerColorSchemePair
    val currentThemedAlbumArtUri: StateFlow<String?> = themeStateHolder.currentAlbumArtUri

    val playerThemePreference: StateFlow<String> = themePreferencesRepository.playerThemePreferenceFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = ThemePreference.ALBUM_ART
        )

    val navBarCornerRadius: StateFlow<Int> = userPreferencesRepository.navBarCornerRadiusFlow.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 32)

    val navBarStyle: StateFlow<String> = userPreferencesRepository.navBarStyleFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = NavBarStyle.DEFAULT
        )

    val floatingPlayButtonPosition: StateFlow<String> =
        userPreferencesRepository.floatingPlayButtonPositionFlow
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue = FloatingPlayButtonPosition.DOCK
            )

    val navBarCompactMode: StateFlow<Boolean> = userPreferencesRepository.navBarCompactModeFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = false
        )

    val showSearchTab: StateFlow<Boolean> = userPreferencesRepository.showSearchTabFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = true
        )

    val showRecentTab: StateFlow<Boolean> = userPreferencesRepository.showRecentTabFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = true
        )

    val showLxMusicTab: StateFlow<Boolean> = userPreferencesRepository.showLxMusicTabFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = true
        )

    val lxBoardIncludeQueue: StateFlow<Boolean> = userPreferencesRepository.lxBoardIncludeQueueFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = true
        )

    val swipeToQueueAction: StateFlow<SwipeToQueueAction> = userPreferencesRepository.swipeToQueueActionFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = SwipeToQueueAction.DEFAULT
        )

    val lxBoardShowShuffleFab: StateFlow<Boolean> = userPreferencesRepository.lxBoardShowShuffleFabFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = true
        )

    val lxBoardShowPlayAllFab: StateFlow<Boolean> = userPreferencesRepository.lxBoardShowPlayAllFabFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = true
        )

    val lxDiscoverShowSortFab: StateFlow<Boolean> = userPreferencesRepository.lxDiscoverShowSortFabFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = false
        )

    val lxResolvePhase: StateFlow<String?> = lxMusicRepository.resolvePhase

    val libraryNavigationMode: StateFlow<String> = userPreferencesRepository.libraryNavigationModeFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = LibraryNavigationMode.TAB_ROW
        )

    val carouselStyle: StateFlow<String> = userPreferencesRepository.carouselStyleFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = CarouselStyle.NO_PEEK
        )

    val fullPlayerLoadingTweaks: StateFlow<FullPlayerLoadingTweaks> = userPreferencesRepository.fullPlayerLoadingTweaksFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = FullPlayerLoadingTweaks()
        )

    val showPlayerFileInfo: StateFlow<Boolean> = userPreferencesRepository.showPlayerFileInfoFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = true
        )

    val miniPlayerLyricsEnabled: StateFlow<Boolean> = userPreferencesRepository.miniPlayerLyricsEnabledFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = true
        )

    val inPlayerLyricsEnabled: StateFlow<Boolean> = userPreferencesRepository.inPlayerLyricsEnabledFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = true
        )

    val inPlayerLyricsFontSize: StateFlow<Int> = userPreferencesRepository.inPlayerLyricsFontSizeFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = 16
        )

    /**
     * Whether tapping the background of the player sheet toggles its state.
     * When disabled, users must use gestures or buttons to expand/collapse.
     */
    val tapBackgroundClosesPlayer: StateFlow<Boolean> = userPreferencesRepository.tapBackgroundClosesPlayerFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = false
        )

    val hapticsEnabled: StateFlow<Boolean> = userPreferencesRepository.hapticsEnabledFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = true
        )

    val miniPlayerSwipeToSkip: StateFlow<Boolean> = userPreferencesRepository.miniPlayerSwipeToSkipFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = true
        )

    val currentSongLyricsSyncOffset: StateFlow<Int> = lyricsStateHolder.currentSongSyncOffset

    val lyricsSourcePreference: StateFlow<LyricsSourcePreference> = userPreferencesRepository.lyricsSourcePreferenceFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = LyricsSourcePreference.EMBEDDED_FIRST
        )

    val immersiveLyricsEnabled: StateFlow<Boolean> = userPreferencesRepository.immersiveLyricsEnabledFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = false
        )

    val immersiveLyricsTimeout: StateFlow<Long> = userPreferencesRepository.immersiveLyricsTimeoutFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = 4000L
        )

    private val _isImmersiveTemporarilyDisabled = MutableStateFlow(false)
    val isImmersiveTemporarilyDisabled: StateFlow<Boolean> = _isImmersiveTemporarilyDisabled.asStateFlow()

    fun setImmersiveTemporarilyDisabled(disabled: Boolean) {
        _isImmersiveTemporarilyDisabled.value = disabled
    }

    val albumArtQuality: StateFlow<AlbumArtQuality> = userPreferencesRepository.albumArtQualityFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AlbumArtQuality.MEDIUM)

    fun setLyricsSyncOffset(songId: String, offsetMs: Int) {
        lyricsStateHolder.setSyncOffset(songId, offsetMs)
    }

    val useSmoothCorners: StateFlow<Boolean> = userPreferencesRepository.useSmoothCornersFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = true
        )



    private val _isInitialThemePreloadComplete = MutableStateFlow(false)

    val isEndOfTrackTimerActive: StateFlow<Boolean> = sleepTimerStateHolder.isEndOfTrackTimerActive
    val activeTimerValueDisplay: StateFlow<String?> = sleepTimerStateHolder.activeTimerValueDisplay
    val activeTimerDurationMinutes: StateFlow<Int?> = sleepTimerStateHolder.activeTimerDurationMinutes

    val sleepTimerEndTimeMillis: StateFlow<Long?> = sleepTimerStateHolder.sleepTimerEndTimeMillis
    val playCount: StateFlow<Float> = sleepTimerStateHolder.playCount

    val lyricsSearchUiState: StateFlow<LyricsSearchUiState> = lyricsStateHolder.searchUiState

    private var bufferingDebounceJob: Job? = null



    private val _toastEvents = MutableSharedFlow<String>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val toastEvents = _toastEvents.asSharedFlow()

    private val _writePermissionRequest = MutableSharedFlow<android.content.IntentSender>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val writePermissionRequest: SharedFlow<android.content.IntentSender> = _writePermissionRequest.asSharedFlow()

    private val _deletePermissionRequest = MutableSharedFlow<android.content.IntentSender>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val deletePermissionRequest: SharedFlow<android.content.IntentSender> = _deletePermissionRequest.asSharedFlow()

    private var pendingMetadataEdit: PendingMetadataEdit? = null
    private var pendingBatchMetadataEdit: PendingBatchMetadataEdit? = null
    private var pendingLyricsSave: PendingLyricsSave? = null
    private var pendingDeleteSong: Song? = null
    private var pendingDeleteCallback: ((Boolean) -> Unit)? = null

    private val _albumNavigationRequests = MutableSharedFlow<Long>(extraBufferCapacity = 1)
    val albumNavigationRequests = _albumNavigationRequests.asSharedFlow()
    private val _artistNavigationRequests = MutableSharedFlow<Long>(extraBufferCapacity = 1)
    val artistNavigationRequests = _artistNavigationRequests.asSharedFlow()

    private val _lxTabNavRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val lxTabNavRequests = _lxTabNavRequests.asSharedFlow()
    fun requestLxMusicTabNavigation() {
        _lxTabNavRequests.tryEmit(Unit)
    }

    private val _searchNavDoubleTapEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val searchNavDoubleTapEvents = _searchNavDoubleTapEvents.asSharedFlow()
    
    private val _scrollToIndexEvent = MutableSharedFlow<Int>(extraBufferCapacity = 1)
    val scrollToIndexEvent = _scrollToIndexEvent.asSharedFlow()
    
    private var albumNavigationJob: Job? = null
    private var artistNavigationJob: Job? = null
    private var fullQueuePlaybackJob: Job? = null
    private var fullQueuePlaybackToken: Long = 0L
    private var directPlaybackJob: Job? = null
    private var directPlaybackToken: Long = 0L
    private var pendingQueueSegmentsJob: Job? = null

    fun requestLocateCurrentSong() {
        val currentSong = stablePlayerState.value.currentSong ?: return

        viewModelScope.launch {
            try {
                val sortOption = playerUiState.value.currentSongSortOption
                
                val storageFilter = currentEffectiveLibraryStorageFilter()

                val sortedIds = musicRepository.getSongIdsSorted(sortOption, storageFilter)

                val unifiedId = currentSong.id.toLongOrNull()
                    ?: currentSong.contentUriString
                        .takeIf { it.isNotBlank() }
                        ?.let { musicRepository.getSongIdByContentUri(it) }

                val index = unifiedId?.let { sortedIds.indexOf(it) } ?: -1

                if (index != -1) {
                    _scrollToIndexEvent.emit(index)
                } else {
                    sendToast(context.getString(R.string.player_song_not_found_in_list))
                }
            } catch (e: Exception) {
                Timber.e(e, "Failed to locate current song")
                sendToast(context.getString(R.string.player_could_not_locate_song))
            }
        }
    }

    fun showAndPlaySongFromLibrary(
        song: Song,
        queueName: String = "Library",
        isVoluntaryPlay: Boolean = true
    ) {
        launchLatestFullQueuePlayback(
            song = song,
            queueName = queueName,
            isVoluntaryPlay = isVoluntaryPlay,
            failureMessage = "Failed to build full library queue for songId=%s"
        ) {
            val sortOption = playerUiState.value.currentSongSortOption
            val storageFilter = currentEffectiveLibraryStorageFilter()
            musicRepository.getSongIdsSorted(sortOption, storageFilter)
        }
    }

    fun showAndPlaySongFromFavorites(
        song: Song,
        queueName: String = "Liked Songs",
        isVoluntaryPlay: Boolean = true
    ) {
        launchLatestFullQueuePlayback(
            song = song,
            queueName = queueName,
            isVoluntaryPlay = isVoluntaryPlay,
            failureMessage = "Failed to build favorites queue for songId=%s"
        ) {
            val sortOption = playerUiState.value.currentFavoriteSortOption
            val storageFilter = currentEffectiveLibraryStorageFilter()
            musicRepository.getFavoriteSongIdsSorted(sortOption, storageFilter)
        }
    }

    suspend fun getSongsForCurrentLibrarySelection(): List<Song> {
        val state = playerUiState.value
        val sortedIds = musicRepository.getSongIdsSorted(
            state.currentSongSortOption,
            currentEffectiveLibraryStorageFilter(state),
        )
        return resolvePlaybackQueueFromSortedIds(sortedIds)
    }

    private fun currentEffectiveLibraryStorageFilter(
        state: PlayerUiState = playerUiState.value,
    ): com.minoppol.music.data.model.StorageFilter {
        return effectiveLibraryStorageFilter(
            selected = state.currentStorageFilter,
            hideLocalMedia = state.hideLocalMedia,
        )
    }

    private fun launchLatestFullQueuePlayback(
        song: Song,
        queueName: String,
        isVoluntaryPlay: Boolean,
        failureMessage: String,
        sortedIdsProvider: suspend () -> List<Long>
    ) {
        cancelPendingFullQueuePlayback()
        cancelPendingDirectPlayback()
        val requestToken = fullQueuePlaybackToken

        fullQueuePlaybackJob = viewModelScope.launch {
            try {
                val sortedIds = sortedIdsProvider()
                throwIfFullQueuePlaybackRequestIsStale(requestToken)

                val fullQueue = resolvePlaybackQueueFromSortedIds(sortedIds)
                throwIfFullQueuePlaybackRequestIsStale(requestToken)

                showAndPlaySong(
                    song = song,
                    contextSongs = fullQueue.ifEmpty { listOf(song) },
                    queueName = queueName,
                    isVoluntaryPlay = isVoluntaryPlay,
                    cancelPendingQueueBuild = false
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (requestToken != fullQueuePlaybackToken) {
                    return@launch
                }

                Timber.e(error, failureMessage, song.id)
                val fallbackQueue = libraryStateHolder.allSongs.value.takeIf { songs ->
                    songs.isNotEmpty() && songs.any { it.id == song.id }
                } ?: listOf(song)
                showAndPlaySong(
                    song = song,
                    contextSongs = fallbackQueue,
                    queueName = queueName,
                    isVoluntaryPlay = isVoluntaryPlay,
                    cancelPendingQueueBuild = false
                )
            }
        }
    }

    private fun cancelPendingFullQueuePlayback() {
        fullQueuePlaybackToken += 1L
        fullQueuePlaybackJob?.cancel()
        fullQueuePlaybackJob = null
    }

    private fun throwIfFullQueuePlaybackRequestIsStale(requestToken: Long) {
        if (requestToken != fullQueuePlaybackToken) {
            throw CancellationException("Stale full-queue playback request")
        }
    }

    private fun beginDirectPlaybackRequest(): Long {
        directPlaybackToken += 1L
        directPlaybackJob?.cancel()
        directPlaybackJob = null
        pendingQueueSegmentsJob?.cancel()
        pendingQueueSegmentsJob = null
        return directPlaybackToken
    }

    private fun cancelPendingDirectPlayback() {
        cancelPendingDirectPlaybackBuild()
        pendingQueueSegmentsJob?.cancel()
        pendingQueueSegmentsJob = null
    }

    private fun cancelPendingDirectPlaybackBuild() {
        directPlaybackToken += 1L
        directPlaybackJob?.cancel()
        directPlaybackJob = null
    }

    private fun throwIfDirectPlaybackRequestIsStale(requestToken: Long) {
        if (requestToken != directPlaybackToken) {
            throw CancellationException("Stale direct playback request")
        }
    }

    private suspend fun resolvePlaybackQueueFromSortedIds(sortedIds: List<Long>): List<Song> {
        if (sortedIds.isEmpty()) return emptyList()

        val orderedIds = sortedIds.map(Long::toString)
        val cachedSongsById = libraryStateHolder.allSongsById.value
        val missingIds = ArrayList<String>()
        val cachedQueue = ArrayList<Song>(orderedIds.size)

        withContext(Dispatchers.Default) {
            orderedIds.forEach { songId ->
                val cachedSong = cachedSongsById[songId]
                if (cachedSong != null) {
                    cachedQueue.add(cachedSong)
                } else {
                    missingIds.add(songId)
                }
            }
        }

        if (missingIds.isEmpty()) {
            return cachedQueue
        }

        val missingSongsById = getSongsByIdsChunked(missingIds).associateBy { it.id }
        return withContext(Dispatchers.Default) {
            val finalQueue = ArrayList<Song>(orderedIds.size)
            orderedIds.forEach { songId ->
                val resolvedSong = cachedSongsById[songId] ?: missingSongsById[songId]
                if (resolvedSong != null) {
                    finalQueue.add(resolvedSong)
                }
            }
            finalQueue
        }
    }

    private suspend fun getSongsByIdsChunked(songIds: List<String>): List<Song> {
        if (songIds.isEmpty()) return emptyList()
        if (songIds.size <= SONG_ID_QUERY_CHUNK_SIZE) {
            return musicRepository.getSongsByIds(songIds).first()
        }

        return withContext(Dispatchers.IO) {
            buildList(songIds.size) {
                songIds.chunked(SONG_ID_QUERY_CHUNK_SIZE).forEach { chunk ->
                    addAll(musicRepository.getSongsByIds(chunk).first())
                }
            }
        }
    }

    val isWifiEnabled: StateFlow<Boolean> = connectivityStateHolder.isWifiEnabled
    val isWifiRadioOn: StateFlow<Boolean> = connectivityStateHolder.isWifiRadioOn
    val wifiName: StateFlow<String?> = connectivityStateHolder.wifiName
    val isBluetoothEnabled: StateFlow<Boolean> = connectivityStateHolder.isBluetoothEnabled
    val bluetoothName: StateFlow<String?> = connectivityStateHolder.bluetoothName
    val bluetoothAudioDeviceStates: StateFlow<List<BluetoothAudioDeviceState>> = connectivityStateHolder.bluetoothAudioDeviceStates
    val bluetoothAudioDevices: StateFlow<List<String>> = connectivityStateHolder.bluetoothAudioDevices



    @Inject
    lateinit var mediaMapper: com.minoppol.music.data.media.MediaMapper

    @Inject
    lateinit var imageCacheManager: com.minoppol.music.data.media.ImageCacheManager

    private val _playbackOrigin = MutableStateFlow(loadPlaybackOrigin())
    val playbackOriginFlow: StateFlow<PlaybackOrigin> = _playbackOrigin.asStateFlow()

    init {
        listeningStatsTracker.initialize(viewModelScope)
        dailyMixStateHolder.initialize(viewModelScope)
        lyricsStateHolder.initialize(viewModelScope, lyricsLoadCallback, playbackStateHolder.stablePlayerState)
        playbackStateHolder.initialize(coroutineScope = viewModelScope)
        themeStateHolder.initialize(viewModelScope)

        viewModelScope.launch {
            combine(
                _playbackOrigin,
                stablePlayerState.map { it.currentSong?.lxMusicSource }.distinctUntilChanged(),
                neteaseCookieStore.cookieValidFlow,
            ) { origin, source, cookieValid ->
                origin == PlaybackOrigin.ONLINE && source == "wy" && cookieValid
            }
                .distinctUntilChanged()
                .collect { needLikedIds ->
                    if (needLikedIds) {
                        runCatching { lxMusicRepository.ensureNeteaseLikedListLoaded() }
                            .onFailure { Timber.w(it, "lazy refresh netease liked ids failed") }
                    }
                }
        }

        viewModelScope.launch {
            stablePlayerState
                .map { state ->
                    val song = state.currentSong
                    song?.lxMusicSource?.let { src -> song.lxMusicSongMid?.let { mid -> src to mid } }
                }
                .distinctUntilChanged()
                .collect { activeKey ->
                    val overrideKey = qualityOverrideKey
                    if (overrideKey != null && overrideKey != activeKey) {
                        qualityOverrideKey = null
                        lxMusicRepository.clearSongQualityOverride(overrideKey.first, overrideKey.second)
                    }
                }
        }

        viewModelScope.launch {
            combine(
                _playbackOrigin,
                stablePlayerState.map { it.currentSong?.lxMusicSource }.distinctUntilChanged(),
                kugouCookieStore.loggedInFlow,
            ) { origin, source, loggedIn ->
                origin == PlaybackOrigin.ONLINE && source == "kg" && loggedIn
            }
                .distinctUntilChanged()
                .collect { needLikedIds ->
                    if (needLikedIds && lxMusicRepository.kgLikedSongIds.value.isEmpty()) {
                        runCatching {
                            lxMusicRepository.setKgLikedSongIds(lxMusicRepository.fetchKgLikedSongIds())
                        }.onFailure { Timber.w(it, "lazy refresh kugou liked ids failed") }
                    }
                }
        }

        viewModelScope.launch {
            val snapshot = runCatching {
                userPreferencesRepository.getPlaybackQueueSnapshotOnce()
            }.getOrNull() ?: return@launch

            val currentItem = if (snapshot.currentMediaId != null) {
                snapshot.items.find { it.mediaId == snapshot.currentMediaId }
            } else {
                snapshot.items.getOrNull(snapshot.currentIndex)
            } ?: return@launch

            val artworkUri = currentItem.artworkUri?.takeIf { it.isNotBlank() } ?: return@launch

            themeStateHolder.extractAndGenerateColorScheme(
                albumArtUriAsUri = artworkUri.toUri(),
                currentSongUriString = artworkUri,
                isPreload = false
            )
        }

        stablePlayerState
            .map { it.currentSong?.albumArtUriString?.takeIf { uri -> uri.isNotBlank() } }
            .distinctUntilChanged()
            .onEach { artworkUri ->
                themeStateHolder.extractAndGenerateColorScheme(
                    albumArtUriAsUri = artworkUri?.toUri(),
                    currentSongUriString = artworkUri,
                    isPreload = false
                )
            }
            .launchIn(viewModelScope)

        viewModelScope.launch {
            lyricsStateHolder.songUpdates.collect { update: Pair<com.minoppol.music.data.model.Song, com.minoppol.music.data.model.Lyrics?> ->
                val song = update.first
                val lyrics = update.second
                if (playbackStateHolder.stablePlayerState.value.currentSong?.id == song.id) {
                    val currentSong = playbackStateHolder.stablePlayerState.value.currentSong
                    val safeSong = if (song.title.isEmpty() && currentSong != null) {
                        currentSong.copy(lyrics = "")
                    } else {
                        song
                    }
                    updateSongInStates(safeSong, lyrics)
                }
                if (_selectedSongForInfo.value?.id == song.id) {
                    val currentSelected = _selectedSongForInfo.value
                    if (song.title.isEmpty() && currentSelected != null) {
                        _selectedSongForInfo.value = currentSelected.copy(lyrics = "")
                    } else {
                        _selectedSongForInfo.value = song
                    }
                }
            }
        }

        lyricsStateHolder.messageEvents
            .onEach { msg: String -> _toastEvents.emit(msg) }
            .launchIn(viewModelScope)

        viewModelScope.launch {
            stablePlayerState
                .map { it.currentSong?.id }
                .distinctUntilChanged()
                .flatMapLatest { songId ->
                    if (songId.isNullOrBlank()) flowOf(null)
                    else musicRepository.getSong(songId)
                }
                .collect { repositorySong ->
                    val currentState = playbackStateHolder.stablePlayerState.value
                    val currentSong = currentState.currentSong ?: return@collect
                    if (repositorySong == null || repositorySong.id != currentSong.id) {
                        return@collect
                    }

                    val hydratedSong = currentSong.withRepositoryHydration(repositorySong)
                    val persistedLyrics = parsePersistedLyrics(hydratedSong.lyrics)
                    val shouldApplyPersistedLyrics = currentState.lyrics == null && persistedLyrics != null
                    val shouldRefreshSong = hydratedSong != currentSong
                    val shouldReloadLyrics =
                        !shouldApplyPersistedLyrics &&
                            currentState.lyrics == null &&
                            hydratedSong.improvesLyricsLookupComparedTo(currentSong)

                    if (shouldApplyPersistedLyrics || shouldReloadLyrics) {
                        lyricsStateHolder.cancelLoading()
                    }

                    if (shouldRefreshSong || shouldApplyPersistedLyrics) {
                        updateSongInStates(
                            updatedSong = hydratedSong,
                            newLyrics = if (shouldApplyPersistedLyrics) persistedLyrics else null,
                            isLoadingLyrics = if (shouldApplyPersistedLyrics) false else null
                        )

                        if (_selectedSongForInfo.value?.id == hydratedSong.id) {
                            _selectedSongForInfo.value = hydratedSong
                        }
                    }

                    if (shouldReloadLyrics) {
                        lyricsStateHolder.loadLyricsForSong(hydratedSong, lyricsSourcePreference.value)
                    }
                }
        }
    }

    fun sendToast(message: String) {
        viewModelScope.launch {
            _toastEvents.emit(message)
        }
    }

    fun onSearchNavIconDoubleTapped() {
        _searchNavDoubleTapEvents.tryEmit(Unit)
    }


    val lastLibraryTabIndexFlow: StateFlow<Int> =
        userPreferencesRepository.lastLibraryTabIndexFlow.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = 0
        )

    val libraryTabsFlow: StateFlow<ImmutableList<String>> = userPreferencesRepository.libraryTabsOrderFlow
        .map { orderJson ->
            if (orderJson != null) {
                try {
                    Json.decodeFromString<List<String>>(orderJson).toImmutableList()
                } catch (e: Exception) {
                    persistentListOf("SONGS", "ALBUMS", "ARTIST", "PLAYLISTS", "FOLDERS", "LIKED")
                }
            } else {
                persistentListOf("SONGS", "ALBUMS", "ARTIST", "PLAYLISTS", "FOLDERS", "LIKED")
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), persistentListOf("SONGS", "ALBUMS", "ARTIST", "PLAYLISTS", "FOLDERS", "LIKED"))

    private val _loadedTabs = MutableStateFlow(emptySet<String>())
    private var lastBlockedDirectories: Set<String>? = null

    private val _currentLibraryTabId = MutableStateFlow(LibraryTabId.SONGS)
    val currentLibraryTabId: StateFlow<LibraryTabId> = _currentLibraryTabId.asStateFlow()

    private val _isSortingSheetVisible = MutableStateFlow(false)
    val isSortingSheetVisible: StateFlow<Boolean> = _isSortingSheetVisible.asStateFlow()

    val availableSortOptions: StateFlow<List<SortOption>> =
        currentLibraryTabId.map { tabId ->
            Trace.beginSection("PlayerViewModel.availableSortOptionsMapping")
            try {
                when (tabId) {
                    LibraryTabId.SONGS -> SortOption.SONGS
                    LibraryTabId.ALBUMS -> SortOption.ALBUMS
                    LibraryTabId.ARTISTS -> SortOption.ARTISTS
                    LibraryTabId.PLAYLISTS -> SortOption.PLAYLISTS
                    LibraryTabId.FOLDERS -> SortOption.FOLDERS
                    LibraryTabId.LIKED -> SortOption.LIKED
                }
            } finally {
                Trace.endSection()
            }
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = SortOption.SONGS
        )

    val isSyncingStateFlow: StateFlow<Boolean> = syncManager.isSyncing
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = true
        )

    private val _isInitialDataLoaded = MutableStateFlow(false)

    val allSongsFlow: StateFlow<ImmutableList<Song>> = libraryStateHolder.allSongs

    val genres: StateFlow<ImmutableList<Genre>> = libraryStateHolder.genres
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = persistentListOf()
        )

    val paletteRegenerationTargets: StateFlow<List<Song>> = musicRepository.getDistinctAlbumArtSongs()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    val homeMixPreviewSongs: StateFlow<ImmutableList<Song>> = musicRepository.getHomeMixPreviewSongs(
        limit = HOME_MIX_PREVIEW_LIMIT
    ).map { it.toImmutableList() }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = persistentListOf()
        )

    val songCountFlow: StateFlow<Int> = musicRepository.getSongCountFlow()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = 0
        )

    val hasCloudSongsFlow: StateFlow<Boolean?> = musicRepository.getCloudSongCountFlow()
        .map<Int, Boolean?> { it > 0 }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = null
        )

    val albumsFlow: StateFlow<ImmutableList<Album>> = libraryStateHolder.albums
    val artistsFlow: StateFlow<ImmutableList<Artist>> = libraryStateHolder.artists

    var searchQuery by mutableStateOf("")
        private set

    fun updateSearchQuery(query: String) {
        searchQuery = query
    }

    private var mediaController: MediaController? = null
    private var mediaControllerPlaybackListener: Player.Listener? = null
    private val _isMediaControllerReady = MutableStateFlow(false)
    val isMediaControllerReady: StateFlow<Boolean> = _isMediaControllerReady.asStateFlow()
    private val mediaControllerListener = object : MediaController.Listener {
        override fun onCustomCommand(
            controller: MediaController,
            command: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            if (command.customAction == MusicNotificationProvider.CUSTOM_COMMAND_SET_SHUFFLE_STATE) {
                val enabled = args.getBoolean(
                    MusicNotificationProvider.EXTRA_SHUFFLE_ENABLED,
                    false
                )
                viewModelScope.launch {
                    if (enabled != playbackStateHolder.stablePlayerState.value.isShuffleEnabled) {
                        toggleShuffle()
                    }
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
        }
    }
    private val mediaControllerFuture: ListenableFuture<MediaController> =
        mediaControllerFactory.create(context, sessionToken, mediaControllerListener)
    private var pendingRepeatMode: Int? = null

    private var pendingPlaybackAction: (() -> Unit)? = null
    private var metadataProbeJob: Job? = null
    private var metadataProbeMediaId: String? = null

    val favoriteSongIds: StateFlow<Set<String>> = musicRepository
        .getFavoriteSongIdsFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    private val isCurrentSongFavoriteLocal: Flow<Boolean> = combine(
        stablePlayerState
            .map { it.currentSong }
            .distinctUntilChanged { old, new ->
                old?.id == new?.id &&
                    old?.contentUriString == new?.contentUriString &&
                    old?.path == new?.path
            }
            .flatMapLatest { song ->
                kotlinx.coroutines.flow.flow {
                    emit(resolveFavoriteSongId(song))
                }
            },
        favoriteSongIds
    ) { favoriteSongId, ids ->
        favoriteSongId?.let { ids.contains(it) } ?: false
    }

    private val platformCookieValid: Flow<Map<String, Boolean>> = combine(
        neteaseCookieStore.cookieValidFlow,
        tencentCookieStore.cookieValidFlow,
        kugouCookieStore.appTokenFlow.map { !it.isNullOrBlank() },
        kuwoCookieStore.cookieValidFlow,
    ) { wy, tx, kg, kw ->
        mapOf("wy" to wy, "tx" to tx, "kg" to kg, "kw" to kw)
    }

    val playerFavoriteKind: StateFlow<PlayerFavoriteKind> = combine(
        _playbackOrigin,
        stablePlayerState.map { it.currentSong?.lxMusicSource }.distinctUntilChanged(),
        platformCookieValid,
    ) { origin, source, validMap ->
        val valid = validMap[source] == true
        val writesEnabled = lxMusicRepository.accountWritesEnabled
        when {
            origin == PlaybackOrigin.LOCAL -> PlayerFavoriteKind.LOCAL
            source == "wy" && valid -> PlayerFavoriteKind.NETEASE
            source == "tx" && valid && writesEnabled -> PlayerFavoriteKind.TENCENT
            source == "kg" && valid && writesEnabled -> PlayerFavoriteKind.KUGOU
            source == "kw" && valid && writesEnabled -> PlayerFavoriteKind.KUWO
            else -> PlayerFavoriteKind.DISABLED
        }
    }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PlayerFavoriteKind.LOCAL)

    private val platformLikedSongIds: Flow<Map<String, Set<String>>> = combine(
        lxMusicRepository.neteaseLikedSongIds,
        lxMusicRepository.txLikedSongIds,
        lxMusicRepository.kgLikedSongIds,
        lxMusicRepository.kwLikedSongIds,
    ) { wy, tx, kg, kw ->
        mapOf("wy" to wy, "tx" to tx, "kg" to kg, "kw" to kw)
    }

    val isCurrentSongFavorite: StateFlow<Boolean> = combine(
        isCurrentSongFavoriteLocal,
        stablePlayerState.map { it.currentSong }
            .map { Triple(it?.lxMusicSource, it?.lxMusicSongMid, it?.lxMusicHash) }
            .distinctUntilChanged(),
        platformLikedSongIds,
        playerFavoriteKind,
    ) { localFavorite, songKey, likedMap, kind ->
        when (kind) {
            PlayerFavoriteKind.KUGOU -> {
                val byHash = songKey.third?.let { likedMap["kg"]?.contains(it) } ?: false
                val byMid = songKey.second?.let { likedMap["kg"]?.contains(it) } ?: false
                byHash || byMid
            }
            PlayerFavoriteKind.NETEASE, PlayerFavoriteKind.TENCENT,
            PlayerFavoriteKind.KUWO ->
                songKey.second?.let { likedMap[songKey.first]?.contains(it) } ?: false
            PlayerFavoriteKind.LOCAL -> localFavorite
            PlayerFavoriteKind.DISABLED -> false
        }
    }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val neteaseLikedSongIds: StateFlow<Set<String>> = lxMusicRepository.neteaseLikedSongIds

    val neteaseLikeValid: StateFlow<Boolean> = neteaseCookieStore.cookieValidFlow

    val platformLikeSnapshot: StateFlow<PlatformLikeSnapshot> = combine(
        platformLikedSongIds,
        neteaseCookieStore.cookieFlow,
        tencentCookieStore.cookieFlow,
        kugouCookieStore.appTokenFlow,
        kuwoCookieStore.cookieFlow,
    ) { idsMap, wyCookie, txCookie, kgToken, kwCookie ->
        val writesEnabled = lxMusicRepository.accountWritesEnabled
        PlatformLikeSnapshot(
            idsBySource = idsMap,
            enabledBySource = mapOf(
                "wy" to !wyCookie.isNullOrBlank(),
                "tx" to (!txCookie.isNullOrBlank() && writesEnabled),
                "kg" to (!kgToken.isNullOrBlank() && writesEnabled),
                "kw" to (!kwCookie.isNullOrBlank() && writesEnabled),
            ),
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        PlatformLikeSnapshot(emptyMap(), emptyMap())
    )

    fun platformLikeStateOf(song: Song): Pair<Boolean, Boolean> {
        val source = song.lxMusicSource
        if (source != "wy" && source != "tx" && source != "kg" && source != "kw") return false to false
        val snapshot = platformLikeSnapshot.value
        val enabled = snapshot.enabledBySource[source] == true
        val ids = snapshot.idsBySource[source].orEmpty()
        val liked = when (source) {
            "kg" -> (song.lxMusicHash?.let { it in ids } == true) ||
                (song.lxMusicSongMid?.let { it in ids } == true)
            else -> song.lxMusicSongMid?.let { it in ids } == true
        }
        return liked to enabled
    }

    data class PlatformLikeSnapshot(
        val idsBySource: Map<String, Set<String>>,
        val enabledBySource: Map<String, Boolean>,
    )

    private val lxSingerNameSplitRegex = Regex("[/、，,;；]")

    private val lxKwSingerNameSplitRegex = Regex("[/、，,;；&]")

    private val lxArtistResolveCache = LinkedHashMap<String, com.minoppol.music.data.lxmusic.LxArtist?>(64)

    private val kgArtistPicCache = LinkedHashMap<String, String?>(64)

    suspend fun resolveLxSongArtists(song: Song): List<com.minoppol.music.data.lxmusic.LxArtist> {
        val source = song.lxMusicSource ?: return emptyList()
        if (source != "wy" && source != "kw" && source != "tx" && source != "kg") return emptyList()
        val names = song.artist
            .split(if (source == "kw") lxKwSingerNameSplitRegex else lxSingerNameSplitRegex)
            .map { it.trim() }
            .filter { it.isNotBlank() }
        if (names.isEmpty()) return emptyList()
        val ids = song.lxMusicExtraFields["artistIds"]?.split(",")?.map { it.trim() } ?: emptyList()
        return coroutineScope {
            names.mapIndexed { index, name ->
                async {
                    val explicitId = ids.getOrNull(index)?.takeIf { it.isNotBlank() }
                    val searched = searchLxArtistByName(source, name)
                    val id = explicitId ?: searched?.id ?: return@async null
                    var resolved = com.minoppol.music.data.lxmusic.LxArtist(
                        id = id,
                        name = name,
                        pic = searched?.pic,
                        albumSize = searched?.albumSize ?: 0,
                        briefDesc = searched?.briefDesc,
                    )
                    if (source == "kg" && resolved.pic.isNullOrBlank()) {
                        fetchKgArtistPicCached(id)?.takeIf { it.isNotBlank() }?.let { pic ->
                            resolved = resolved.copy(pic = pic)
                        }
                    }
                    resolved
                }
            }.awaitAll().filterNotNull()
        }
    }

    suspend fun resolveLxAlbumArtists(
        album: com.minoppol.music.data.lxmusic.LxAlbum,
        source: String?,
    ): List<com.minoppol.music.data.lxmusic.LxArtist> {
        if (source != "wy" && source != "kw" && source != "tx" && source != "kg") return emptyList()
        val raw = album.artistName?.takeIf { it.isNotBlank() } ?: return emptyList()
        val names = raw
            .split(if (source == "kw") lxKwSingerNameSplitRegex else lxSingerNameSplitRegex)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
        if (names.isEmpty()) return emptyList()
        if (names.size == 1 && !album.artistId.isNullOrBlank()) {
            return listOf(
                com.minoppol.music.data.lxmusic.LxArtist(
                    id = album.artistId,
                    name = names.first(),
                    pic = album.artistPic,
                )
            )
        }
        return coroutineScope {
            names.map { name ->
                async {
                    val searched = searchLxArtistByName(source, name)
                    val id = searched?.id ?: return@async null
                    var resolved = com.minoppol.music.data.lxmusic.LxArtist(
                        id = id,
                        name = name,
                        pic = searched.pic,
                        albumSize = searched.albumSize,
                        briefDesc = searched.briefDesc,
                    )
                    if (source == "kg" && resolved.pic.isNullOrBlank()) {
                        fetchKgArtistPicCached(id)?.takeIf { it.isNotBlank() }?.let { pic ->
                            resolved = resolved.copy(pic = pic)
                        }
                    }
                    resolved
                }
            }.awaitAll().filterNotNull()
        }
    }

    suspend fun resolveLxSongAlbum(song: Song): com.minoppol.music.data.lxmusic.LxAlbum? {
        val source = song.lxMusicSource ?: return null
        if (source != "wy" && source != "kw" && source != "tx" && source != "kg") return null
        val albumName = song.album?.takeIf { it.isNotBlank() } ?: return null
        val explicitId = when (source) {
            "tx" -> song.lxMusicExtraFields["albumMid"]
            else -> song.lxMusicExtraFields["albumId"]
        }?.takeIf { it.isNotBlank() }
        if (explicitId != null) {
            return com.minoppol.music.data.lxmusic.LxAlbum(id = explicitId, name = albumName)
        }
        val searched = runCatching {
            when (source) {
                "wy" -> lxMusicRepository.searchNeteaseAlbums(albumName).first
                "kw" -> lxMusicRepository.searchKwAlbums(albumName).first
                "tx" -> lxMusicRepository.searchTxAlbums(albumName).first
                else -> lxMusicRepository.searchKgAlbums(albumName).first
            }
        }.getOrNull()
        return searched?.firstOrNull { it.name.equals(albumName, ignoreCase = true) }
            ?: searched?.firstOrNull()
    }

    private suspend fun fetchKgArtistPicCached(artistId: String): String? {
        if (kgArtistPicCache.containsKey(artistId)) return kgArtistPicCache[artistId]
        val pic = runCatching { lxMusicRepository.fetchKgArtistPic(artistId) }.getOrNull()
        if (kgArtistPicCache.size >= 256) kgArtistPicCache.clear()
        kgArtistPicCache[artistId] = pic
        return pic
    }

    private suspend fun searchLxArtistByName(
        source: String,
        name: String,
    ): com.minoppol.music.data.lxmusic.LxArtist? {
        val cacheKey = "$source|${name.lowercase()}"
        if (lxArtistResolveCache.containsKey(cacheKey)) return lxArtistResolveCache[cacheKey]
        val resolved = runCatching {
            val (artists, _) = when (source) {
                "wy" -> lxMusicRepository.searchNeteaseArtists(name)
                "kw" -> lxMusicRepository.searchKwArtists(name)
                "tx" -> lxMusicRepository.searchTxArtists(name)
                else -> lxMusicRepository.searchKgArtists(name)
            }
            artists.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: artists.firstOrNull()
        }.getOrNull()
        if (lxArtistResolveCache.size >= 256) lxArtistResolveCache.clear()
        lxArtistResolveCache[cacheKey] = resolved
        return resolved
    }

    data class FullPlayerSlice(
        val currentSongArtists: ImmutableList<Artist> = persistentListOf(),
        val lyricsSyncOffset: Int = 0,
        val albumArtQuality: AlbumArtQuality = AlbumArtQuality.MEDIUM,
        val audioMetadata: PlaybackAudioMetadata = PlaybackAudioMetadata(),
        val showPlayerFileInfo: Boolean = true,
        val immersiveLyricsEnabled: Boolean = false,
        val immersiveLyricsTimeout: Long = 4000L,
        val isImmersiveTemporarilyDisabled: Boolean = false,
        val isBluetoothEnabled: Boolean = false,
        val bluetoothName: String? = null
    )

    private val fullPlayerSlicePart1 = combine(
        currentSongArtists,
        currentSongLyricsSyncOffset,
        albumArtQuality,
        playbackAudioMetadata,
        showPlayerFileInfo
    ) { artists: ImmutableList<Artist>, syncOffset: Int, artQuality: AlbumArtQuality,
        audioMeta: PlaybackAudioMetadata, showFileInfo: Boolean ->
        FullPlayerSlicePart1(artists, syncOffset, artQuality, audioMeta, showFileInfo)
    }

    private data class BluetoothSlice(val enabled: Boolean, val name: String?)

    private val bluetoothSlice = combine(isBluetoothEnabled, bluetoothName) { bt, btName ->
        BluetoothSlice(bt, btName)
    }

    private val fullPlayerSlicePart2 = combine(
        immersiveLyricsEnabled,
        immersiveLyricsTimeout,
        isImmersiveTemporarilyDisabled,
        bluetoothSlice
    ) { immersive: Boolean, immersiveTimeout: Long, immersiveDisabled: Boolean, bt: BluetoothSlice ->
        FullPlayerSlicePart2(immersive, immersiveTimeout, immersiveDisabled, bt.enabled, bt.name)
    }

    private data class FullPlayerSlicePart1(
        val currentSongArtists: ImmutableList<Artist>,
        val lyricsSyncOffset: Int,
        val albumArtQuality: AlbumArtQuality,
        val audioMetadata: PlaybackAudioMetadata,
        val showPlayerFileInfo: Boolean
    )

    private data class FullPlayerSlicePart2(
        val immersiveLyricsEnabled: Boolean,
        val immersiveLyricsTimeout: Long,
        val isImmersiveTemporarilyDisabled: Boolean,
        val isBluetoothEnabled: Boolean,
        val bluetoothName: String?
    )

    val fullPlayerSlice: StateFlow<FullPlayerSlice> = combine(
        fullPlayerSlicePart1,
        fullPlayerSlicePart2
    ) { p1, p2 ->
        FullPlayerSlice(
            currentSongArtists = p1.currentSongArtists,
            lyricsSyncOffset = p1.lyricsSyncOffset,
            albumArtQuality = p1.albumArtQuality,
            audioMetadata = p1.audioMetadata,
            showPlayerFileInfo = p1.showPlayerFileInfo,
            immersiveLyricsEnabled = p2.immersiveLyricsEnabled,
            immersiveLyricsTimeout = p2.immersiveLyricsTimeout,
            isImmersiveTemporarilyDisabled = p2.isImmersiveTemporarilyDisabled,
            isBluetoothEnabled = p2.isBluetoothEnabled,
            bluetoothName = p2.bluetoothName
        )
    }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), FullPlayerSlice())

    data class PlayerConfigSlice(
        val navBarCornerRadius: Int = 32,
        val navBarStyle: String = NavBarStyle.DEFAULT,
        val carouselStyle: String = CarouselStyle.NO_PEEK,
        val fullPlayerLoadingTweaks: FullPlayerLoadingTweaks = FullPlayerLoadingTweaks(),
        val tapBackgroundClosesPlayer: Boolean = false,
        val useSmoothCorners: Boolean = true,
        val playerThemePreference: String = ThemePreference.ALBUM_ART
    )

    private val playerConfigSlicePart1 = combine(
        navBarCornerRadius,
        navBarStyle,
        carouselStyle,
        fullPlayerLoadingTweaks,
        tapBackgroundClosesPlayer
    ) { radius, style, carousel, tweaks, tapClose ->
        PlayerConfigSlicePart1(radius, style, carousel, tweaks, tapClose)
    }

    private data class PlayerConfigSlicePart1(
        val navBarCornerRadius: Int,
        val navBarStyle: String,
        val carouselStyle: String,
        val fullPlayerLoadingTweaks: FullPlayerLoadingTweaks,
        val tapBackgroundClosesPlayer: Boolean
    )

    val playerConfigSlice: StateFlow<PlayerConfigSlice> = combine(
        playerConfigSlicePart1,
        useSmoothCorners,
        playerThemePreference
    ) { p1, smoothCorners, themePref ->
        PlayerConfigSlice(
            navBarCornerRadius = p1.navBarCornerRadius,
            navBarStyle = p1.navBarStyle,
            carouselStyle = p1.carouselStyle,
            fullPlayerLoadingTweaks = p1.fullPlayerLoadingTweaks,
            tapBackgroundClosesPlayer = p1.tapBackgroundClosesPlayer,
            useSmoothCorners = smoothCorners,
            playerThemePreference = themePref
        )
    }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PlayerConfigSlice())

    val favoritesPagingFlow = libraryStateHolder.favoritesPagingFlow

    val dailyMixSongs: StateFlow<ImmutableList<Song>> = dailyMixStateHolder.dailyMixSongs
    val yourMixSongs: StateFlow<ImmutableList<Song>> = dailyMixStateHolder.yourMixSongs

    fun removeFromDailyMix(songId: String) {
        dailyMixStateHolder.removeFromDailyMix(songId)
    }

    /**
     * Observes a song by ID from Room DB, combined with the latest favorite status.
     * Uses direct Room query instead of scanning the full in-memory list.
     */
    fun observeSong(songId: String?): Flow<Song?> {
        if (songId == null) return flowOf(null)
        return combine(
            musicRepository.getSong(songId),
            favoriteSongIds
        ) { song, favorites ->
            song?.copy(isFavorite = favorites.contains(songId))
        }.distinctUntilChanged()
    }



    private fun updateDailyMix() {
        dailyMixStateHolder.updateDailyMix(
            favoriteSongIdsFlow = favoriteSongIds
        )
    }

    fun shuffleAllSongs(queueName: String = "All Songs (Shuffled)") {
        Timber.tag("ShuffleDebug").d("shuffleAllSongs called.")

        viewModelScope.launch {
            val storageFilter = currentEffectiveLibraryStorageFilter()
            val randomSongs = musicRepository.getRandomSongs(limit = 500, storageFilter = storageFilter)
            if (randomSongs.isNotEmpty()) {
                playSongsShuffled(randomSongs, queueName, startAtZero = true)
            }
        }
    }

    /**
     * Called from Quick Settings tile. Unlike shuffleAllSongs(), this always starts
     * fresh playback regardless of current state, and correctly handles the case
     * where the MediaController isn't ready yet (cold start from tile).
     *
     * Queries a bounded random sample directly from the repository so the tile does
     * not depend on the eager in-memory song cache being populated first.
     */
    fun triggerShuffleAllFromTile() {
        Timber.d("[TileDebug] triggerShuffleAllFromTile called. mediaController=${mediaController != null}")
        val action: () -> Unit = {
            Timber.d("[TileDebug] action() invoked")
            viewModelScope.launch {
                var songs = musicRepository.getRandomSongs(limit = 500)
                Timber.d("[TileDebug] Repository returned ${songs.size} random songs immediately")

                if (songs.isEmpty()) {
                    Timber.d("[TileDebug] No songs available yet, triggering sync and retrying repository sample")
                    syncManager.sync()
                    songs = withTimeoutOrNull(30_000L) {
                        var refreshedSongs = emptyList<Song>()
                        while (refreshedSongs.isEmpty()) {
                            refreshedSongs = musicRepository.getRandomSongs(limit = 500)
                            if (refreshedSongs.isEmpty()) {
                                delay(500L)
                            }
                        }
                        refreshedSongs
                    }
                        ?: emptyList()
                    Timber.d("[TileDebug] After retry, repository returned ${songs.size} songs")
                }

                if (songs.isNotEmpty()) {
                    Timber.d("[TileDebug] Calling playSongsShuffled with ${songs.size} songs")
                    playSongsShuffled(songs, "All Songs (Shuffled)", startAtZero = true)
                } else {
                    Timber.w("[TileDebug] No songs found even after sync - library may be empty")
                    sendToast(context.getString(R.string.player_no_songs_in_library_toast))
                }
            }
        }

        if (mediaController == null) {
            Timber.d("[TileDebug] mediaController null, queuing as pendingPlaybackAction")
            pendingPlaybackAction = action
        } else {
            Timber.d("[TileDebug] mediaController ready, calling action immediately")
            action()
        }
    }

    fun playRandomSong() {
        viewModelScope.launch {
            val randomSongs = musicRepository.getRandomSongs(limit = 500)
            if (randomSongs.isNotEmpty()) {
                playSongsShuffled(randomSongs, "All Songs (Shuffled)", startAtZero = true)
            }
        }
    }

    fun shuffleFavoriteSongs() {
        Timber.tag("ShuffleDebug").d("shuffleFavoriteSongs called.")

        viewModelScope.launch {
            val favSongs = musicRepository.getFavoriteSongsOnce(playerUiState.value.currentStorageFilter)
            if (favSongs.isNotEmpty()) {
                playSongsShuffled(favSongs, "Liked Songs (Shuffled)", startAtZero = true)
            }
        }
    }

    fun shuffleRandomAlbum() {
        viewModelScope.launch {
            val allAlbums = libraryStateHolder.albums.value
            if (allAlbums.isNotEmpty()) {
                val randomAlbum = allAlbums.random()
                val albumSongs = musicRepository.getSongsForAlbum(randomAlbum.id).first()
                if (albumSongs.isNotEmpty()) {
                    playSongsShuffled(albumSongs, randomAlbum.title, startAtZero = true)
                }
            }
        }
    }

    fun shuffleRandomArtist() {
        viewModelScope.launch {
            val allArtists = libraryStateHolder.artists.value
            if (allArtists.isNotEmpty()) {
                val randomArtist = allArtists.random()
                val artistSongs = musicRepository.getSongsForArtist(randomArtist.id).first()
                if (artistSongs.isNotEmpty()) {
                    playSongsShuffled(artistSongs, randomArtist.name, startAtZero = true)
                }
            }
        }
    }


    private fun loadPersistedDailyMix() {
        dailyMixStateHolder.loadPersistedDailyMix()
    }

    fun forceUpdateDailyMix() {
        dailyMixStateHolder.forceUpdate(
            favoriteSongIdsFlow = favoriteSongIds
        )
    }

    private var transitionSchedulerJob: Job? = null

    private fun incrementSongScore(song: Song) {
        listeningStatsTracker.onVoluntarySelection(song.id)
    }

    fun updatePredictiveBackCollapseFraction(fraction: Float) {
        _predictiveBackCollapseFraction.value = fraction.coerceIn(0f, 1f)
    }

    fun updatePredictiveBackSwipeEdge(edge: Int?) {
        _predictiveBackSwipeEdge.value = edge
    }

    fun resetPredictiveBackState() {
        _predictiveBackCollapseFraction.value = 0f
        _predictiveBackSwipeEdge.value = null
    }

    fun updateQueueSheetVisibility(visible: Boolean) {
        _isQueueSheetVisible.value = visible
    }

    private fun resolveSortOption(
        optionKey: String?,
        allowed: Collection<SortOption>,
        fallback: SortOption
    ): SortOption {
        return SortOption.fromStorageKey(optionKey, allowed, fallback)
    }

    private data class FolderSourceState(
        val source: FolderSource,
        val rootPath: String,
        val isSdCardAvailable: Boolean
    )

    private fun resolveFolderSourceState(preferredSource: FolderSource): FolderSourceState {
        val storages = StorageUtils.getAvailableStorages(context)
        val internalPath = storages
            .firstOrNull { it.storageType == StorageType.INTERNAL }
            ?.path
            ?.path
            ?: android.os.Environment.getExternalStorageDirectory().path
        val sdPath = StorageUtils.getSdCardStorage(context)
            ?.path
            ?.path

        val effectiveSource = if (!ENABLE_FOLDERS_SOURCE_SWITCHING) {
            FolderSource.INTERNAL
        } else if (preferredSource == FolderSource.SD_CARD && sdPath == null) {
            FolderSource.INTERNAL
        } else {
            preferredSource
        }

        val resolvedRootPath = if (effectiveSource == FolderSource.SD_CARD) sdPath!! else internalPath
        return FolderSourceState(
            source = effectiveSource,
            rootPath = resolvedRootPath,
            isSdCardAvailable = sdPath != null
        )
    }

    init {
        traceSection("PlayerViewModel.init") {
            Timber.tag("PlayerViewModel").i("init started.")


            viewModelScope.launch {
                userPreferencesRepository.migrateTabOrder()
            }

            viewModelScope.launch {
                userPreferencesRepository.ensureLibrarySortDefaults()
            }

            viewModelScope.launch {
                userPreferencesRepository.ensureNavBarStyleFloatingDefault()
            }

            viewModelScope.launch {
                val legacyFavoriteIds = userPreferencesRepository.favoriteSongIdsFlow.first()
                if (legacyFavoriteIds.isNotEmpty()) {
                    val roomFavoriteIds = musicRepository.getFavoriteSongIdsOnce()
                    if (roomFavoriteIds.isEmpty()) {
                        legacyFavoriteIds.forEach { songId ->
                            musicRepository.setFavoriteStatus(songId, true)
                        }
                    }
                    userPreferencesRepository.clearFavoriteSongIds()
                }
            }

            viewModelScope.launch {
                userPreferencesRepository.isFoldersPlaylistViewFlow.collect { isPlaylistView ->
                    folderNavigationStateHolder.setFoldersPlaylistViewState(
                        isPlaylistView = isPlaylistView,
                        updateUiState = { mutation -> _playerUiState.update(mutation) }
                    )
                }
            }

            viewModelScope.launch {
                userPreferencesRepository.foldersSourceFlow.collect { preferredSource ->
                    val resolved = resolveFolderSourceState(preferredSource)
                    if (resolved.source != preferredSource) {
                        userPreferencesRepository.setFoldersSource(resolved.source)
                    }

                    _playerUiState.update { currentState ->
                        val sourceChanged = currentState.folderSource != resolved.source ||
                                currentState.folderSourceRootPath != resolved.rootPath
                        currentState.copy(
                            folderSource = resolved.source,
                            folderSourceRootPath = resolved.rootPath,
                            isSdCardAvailable = resolved.isSdCardAvailable,
                            currentFolderPath = if (sourceChanged) null else currentState.currentFolderPath,
                            currentFolder = if (sourceChanged) null else currentState.currentFolder
                        )
                    }
                }
            }

            viewModelScope.launch {
                combine(
                    userPreferencesRepository.folderBackGestureNavigationFlow,
                    userPreferencesRepository.isAlbumsListViewFlow,
                ) { gestureNav, albumsList ->
                    Pair(gestureNav, albumsList)
                }.collect { (gestureNav, albumsList) ->
                    _playerUiState.update {
                        it.copy(
                            folderBackGestureNavigationEnabled = gestureNav,
                            isAlbumsListView = albumsList,
                        )
                    }
                }
            }

            viewModelScope.launch {
                userPreferencesRepository.blockedDirectoriesFlow
                    .distinctUntilChanged()
                    .collect { blocked ->
                        if (lastBlockedDirectories == null) {
                            lastBlockedDirectories = blocked
                            return@collect
                        }

                        if (blocked != lastBlockedDirectories) {
                            lastBlockedDirectories = blocked
                            onBlockedDirectoriesChanged()
                        }
                    }
            }

            viewModelScope.launch {
                combine(libraryTabsFlow, lastLibraryTabIndexFlow) { tabs, index ->
                    tabs.getOrNull(index)?.toLibraryTabIdOrNull() ?: LibraryTabId.SONGS
                }.collect { tabId ->
                    _currentLibraryTabId.value = tabId
                }
            }

            viewModelScope.launch {
                val initialSongSort = resolveSortOption(
                    userPreferencesRepository.songsSortOptionFlow.first(),
                    SortOption.SONGS,
                    SortOption.SongTitleAZ
                )
                val initialAlbumSort = resolveSortOption(
                    userPreferencesRepository.albumsSortOptionFlow.first(),
                    SortOption.ALBUMS,
                    SortOption.AlbumTitleAZ
                )
                val initialArtistSort = resolveSortOption(
                    userPreferencesRepository.artistsSortOptionFlow.first(),
                    SortOption.ARTISTS,
                    SortOption.ArtistNameAZ
                )
                val initialFolderSort = resolveSortOption(
                    userPreferencesRepository.foldersSortOptionFlow.first(),
                    SortOption.FOLDERS,
                    SortOption.FolderNameAZ
                )
                val initialLikedSort = resolveSortOption(
                    userPreferencesRepository.likedSongsSortOptionFlow.first(),
                    SortOption.LIKED,
                    SortOption.LikedSongDateLiked
                )

                _playerUiState.update {
                    it.copy(
                        currentSongSortOption = initialSongSort,
                        currentAlbumSortOption = initialAlbumSort,
                        currentArtistSortOption = initialArtistSort,
                        currentFolderSortOption = initialFolderSort,
                        currentFavoriteSortOption = initialLikedSort
                    )
                }

                sortSongs(initialSongSort, persist = false)
                sortAlbums(initialAlbumSort, persist = false)
                sortArtists(initialArtistSort, persist = false)
                sortFolders(initialFolderSort, persist = false)
                sortFavoriteSongs(initialLikedSort, persist = false)
            }

            viewModelScope.launch {
                val isPersistent = userPreferencesRepository.persistentShuffleEnabledFlow.first()
                if (isPersistent) {
                    val savedShuffle = userPreferencesRepository.isShuffleOnFlow.first()
                    playbackStateHolder.updateStablePlayerState { it.copy(isShuffleEnabled = savedShuffle) }
                }
            }

            loadPersistedDailyMix()
            loadSearchHistory()

            viewModelScope.launch {
                isSyncingStateFlow.collect { isSyncing ->
                    val oldSyncingLibraryState = _playerUiState.value.isSyncingLibrary
                    _playerUiState.update { it.copy(isSyncingLibrary = isSyncing) }

                    if (oldSyncingLibraryState && !isSyncing) {
                        Timber.tag("PlayerViewModel").i("Sync completed. Calling resetAndLoadInitialData from isSyncingStateFlow observer.")
                        resetAndLoadInitialData("isSyncingStateFlow observer")
                    }
                }
            }

            viewModelScope.launch {
                if (!isSyncingStateFlow.value && !_isInitialDataLoaded.value && libraryStateHolder.allSongs.value.isEmpty()) {
                    Timber.tag("PlayerViewModel").i("Initial check: Sync not active and initial data not loaded. Calling resetAndLoadInitialData.")
                    resetAndLoadInitialData("Initial Check")
                }
            }

            mediaControllerFuture.addListener({
                try {
                    mediaController = mediaControllerFuture.get()
                    playbackStateHolder.setMediaController(mediaController)
                    _isMediaControllerReady.value = true


                    setupMediaControllerListeners()
                    flushPendingRepeatMode()
                    syncShuffleStateWithSession(playbackStateHolder.stablePlayerState.value.isShuffleEnabled)
                    pendingPlaybackAction?.invoke()
                    pendingPlaybackAction = null
                } catch (e: Exception) {
                    _playerUiState.update { it.copy(isLoadingInitialSongs = false, isLoadingLibraryCategories = false) }
                    Timber.tag("PlayerViewModel").e(e, "Error setting up MediaController")
                }
            }, ContextCompat.getMainExecutor(context))


            connectivityStateHolder.initialize()

            val currentSongIdFlow = stablePlayerState.map { it.currentSong?.id }
                .stateIn(viewModelScope, SharingStarted.Eagerly, null)
            sleepTimerStateHolder.initialize(
                scope = viewModelScope,
                toastEmitter = { msg -> _toastEvents.emit(msg) },
                mediaControllerProvider = { mediaController },
                currentSongIdProvider = { currentSongIdFlow },
                songTitleResolver = { songId -> libraryStateHolder.allSongsById.value[songId]?.title ?: "Unknown" }
            )

            searchStateHolder.initialize(viewModelScope)

            viewModelScope.launch {
                combine(
                    searchStateHolder.searchResults,
                    searchStateHolder.selectedSearchFilter,
                    searchStateHolder.searchHistory,
                ) { results, filter, history ->
                    Triple(results, filter, history)
                }.collect { (results, filter, history) ->
                    _playerUiState.update {
                        it.copy(
                            searchResults = results,
                            selectedSearchFilter = filter,
                            searchHistory = history,
                        )
                    }
                }
            }

            libraryStateHolder.initialize(viewModelScope)

            viewModelScope.launch {
                combine(
                    libraryStateHolder.musicFolders,
                    libraryStateHolder.isLoadingLibrary,
                    libraryStateHolder.isLoadingCategories,
                ) { folders, loadingLibrary, loadingCategories ->
                    Triple(folders, loadingLibrary, loadingCategories)
                }.collect { (folders, loadingLibrary, loadingCategories) ->
                    _playerUiState.update {
                        it.copy(
                            musicFolders = folders,
                            isLoadingInitialSongs = loadingLibrary,
                            isLoadingLibraryCategories = loadingCategories,
                        )
                    }
                }
            }

            viewModelScope.launch {
                combine(
                    libraryStateHolder.currentSongSortOption,
                    libraryStateHolder.currentAlbumSortOption,
                    libraryStateHolder.currentArtistSortOption,
                    libraryStateHolder.currentFolderSortOption,
                    libraryStateHolder.currentFavoriteSortOption,
                ) { songSort, albumSort, artistSort, folderSort, favoriteSort ->
                    SortOptionsSnapshot(songSort, albumSort, artistSort, folderSort, favoriteSort)
                }.collect { snapshot ->
                    _playerUiState.update {
                        it.copy(
                            currentSongSortOption = snapshot.songSort,
                            currentAlbumSortOption = snapshot.albumSort,
                            currentArtistSortOption = snapshot.artistSort,
                            currentFolderSortOption = snapshot.folderSort,
                            currentFavoriteSortOption = snapshot.favoriteSort,
                        )
                    }
                }
            }
            viewModelScope.launch {
                libraryStateHolder.currentStorageFilter.collect { filter ->
                    _playerUiState.update { it.copy(currentStorageFilter = filter) }
                }
            }
            viewModelScope.launch {
                userPreferencesRepository.hideLocalMediaFlow.collect { hide ->
                    _playerUiState.update { it.copy(hideLocalMedia = hide) }
                }
            }


            viewModelScope.launch {
                val savedRepeatMode = userPreferencesRepository.repeatModeFlow.first()
                applyPreferredRepeatMode(savedRepeatMode)
            }

            viewModelScope.launch {
                stablePlayerState
                    .map { it.isShuffleEnabled }
                    .distinctUntilChanged()
                    .collect { enabled ->
                        syncShuffleStateWithSession(enabled)
                    }
            }

            playlistDismissUndoStateHolder.observeUndoStateAgainstPlayback(
                scope = viewModelScope,
                currentSongIdFlow = stablePlayerState.map { it.currentSong?.id },
                getUiState = { _playerUiState.value },
                onHideDismissUndoBar = { hideDismissUndoBar() }
            )
        }
    }

    fun onMainActivityStart() {
        Trace.beginSection("PlayerViewModel.onMainActivityStart")
        try {
            preloadThemesAndInitialData()
            checkAndUpdateDailyMixIfNeeded()
        } finally {
            Trace.endSection()
        }
    }


    private fun checkAndUpdateDailyMixIfNeeded() {
        dailyMixStateHolder.checkAndUpdateIfNeeded(
            favoriteSongIdsFlow = favoriteSongIds
        )
    }

    private fun preloadThemesAndInitialData() {
        Trace.beginSection("PlayerViewModel.preloadThemesAndInitialData")
        try {
            viewModelScope.launch {
                _isInitialThemePreloadComplete.value = false
                if (isSyncingStateFlow.value && !_isInitialDataLoaded.value) {
                } else if (!_isInitialDataLoaded.value && libraryStateHolder.allSongs.value.isEmpty()) {
                    resetAndLoadInitialData("preloadThemesAndInitialData")
                }
                _isInitialThemePreloadComplete.value = true
            }
        } finally {
            Trace.endSection()
        }
    }

    private fun loadInitialLibraryDataParallel() {
        libraryStateHolder.loadSongsFromRepository()
        libraryStateHolder.loadAlbumsFromRepository()
        libraryStateHolder.loadArtistsFromRepository()
        libraryStateHolder.loadFoldersFromRepository()
    }

    private fun resetAndLoadInitialData(caller: String = "Unknown") {
        Trace.beginSection("PlayerViewModel.resetAndLoadInitialData")
        try {
            Timber.tag("PlayerViewModel").d("resetAndLoadInitialData called by $caller")
            loadInitialLibraryDataParallel()
            updateDailyMix()
        } finally {
            Trace.endSection()
        }
    }

    fun loadSongsIfNeeded() = libraryStateHolder.loadSongsIfNeeded()
    fun loadAlbumsIfNeeded() = libraryStateHolder.loadAlbumsIfNeeded()
    fun loadArtistsIfNeeded() = libraryStateHolder.loadArtistsIfNeeded()
    fun loadFoldersFromRepository() = libraryStateHolder.loadFoldersFromRepository()

    fun setStorageFilter(filter: com.minoppol.music.data.model.StorageFilter) {
        libraryStateHolder.setStorageFilter(filter)
    }

    fun setPlaylistPickerStorageFilter(filter: com.minoppol.music.data.model.StorageFilter) {
        _playlistPickerStorageFilter.value = filter
    }

    fun setHideLocalMedia(hide: Boolean) {
        viewModelScope.launch {
            userPreferencesRepository.setHideLocalMedia(hide)
        }
    }

    fun toggleStorageFilter() {
        val current = _playerUiState.value.currentStorageFilter
        val next = when (current) {
            com.minoppol.music.data.model.StorageFilter.ALL -> com.minoppol.music.data.model.StorageFilter.ONLINE
            com.minoppol.music.data.model.StorageFilter.ONLINE -> com.minoppol.music.data.model.StorageFilter.OFFLINE
            com.minoppol.music.data.model.StorageFilter.OFFLINE -> com.minoppol.music.data.model.StorageFilter.ALL
        }
        setStorageFilter(next)
    }

    fun showAndPlaySong(
        song: Song,
        contextSongs: List<Song>,
        queueName: String = "Current Context",
        isVoluntaryPlay: Boolean = true,
        cancelPendingQueueBuild: Boolean = true,
        playlistId: String? = null,
        indexInQueue: Int? = null
    ) {
        _playbackOrigin.value = PlaybackOrigin.LOCAL
        savePlaybackOrigin(PlaybackOrigin.LOCAL)
        if (cancelPendingQueueBuild) {
            cancelPendingFullQueuePlayback()
        }
        val playbackContext =
            if (contextSongs.any { it.id == song.id }) contextSongs else listOf(song)
        val controller = mediaController
        val currentQueue = _playerUiState.value.currentPlaybackQueue
        val songIndexInQueue = indexInQueue ?: currentQueue.indexOfFirst { it.id == song.id }
        val queueMatchesContext = currentQueue.matchesSongOrder(playbackContext)
        val reusableTargetIndex = if (
            controller != null &&
            controller.isConnected &&
            !dualPlayerEngine.isTransitionRunning() &&
            songIndexInQueue != -1 &&
            queueMatchesContext
        ) {
            controller.resolveReusablePlaybackTargetIndex(
                songIndexInQueue = songIndexInQueue,
                songId = song.id,
                isExplicitQueueTarget = indexInQueue != null
            )
        } else {
            null
        }

        if (controller != null && reusableTargetIndex != null) {
            cancelPendingDirectPlaybackBuild()
            beginPreparingSong(song)
            playbackStateHolder.resetCurrentPosition(0L)
            playLoadedControllerItem(controller, reusableTargetIndex)
            if (isVoluntaryPlay) {
                incrementSongScore(song)
                if (playlistId != null && queueName != "None") {
                    appShortcutManager.updateLastPlaylistShortcut(playlistId, queueName)
                }
            }
        } else {
            if (isVoluntaryPlay) incrementSongScore(song)
            playSongs(playbackContext, song, queueName, playlistId)
        }
        resetPredictiveBackState()
    }

    fun showAndPlaySong(song: Song) {
        Timber.tag("ShuffleDebug").d("showAndPlaySong (single song overload) called for '${song.title}'")
        showAndPlaySong(song, listOf(song), "Library")
    }

    fun playSongAtPosition(song: Song, startPositionMs: Long) {
        viewModelScope.launch {
            val controller = mediaController ?: return@launch
            val bookmarkStartPositionMs = startPositionMs.coerceAtLeast(0L)
            if (controller.currentMediaItem?.mediaId == song.id) {
                controller.seekTo(bookmarkStartPositionMs)
                controller.play()
            } else {
                val requestToken = directPlaybackToken
                val mediaItem = buildResolvedPlaybackMediaItem(song)
                throwIfDirectPlaybackRequestIsStale(requestToken)
                controller.setMediaItem(mediaItem, bookmarkStartPositionMs)
                controller.prepare()
                controller.play()
            }
            _isSheetVisible.value = true
            _sheetState.value = PlayerSheetState.EXPANDED
        }
    }

    private fun List<Song>.matchesSongOrder(contextSongs: List<Song>): Boolean {
        if (size != contextSongs.size) return false
        return indices.all { this[it].id == contextSongs[it].id }
    }

    private fun MediaController.resolveReusablePlaybackTargetIndex(
        songIndexInQueue: Int,
        songId: String,
        isExplicitQueueTarget: Boolean = false
    ): Int? {
        if (!isExplicitQueueTarget) {
            currentMediaItem?.takeIf { it.mediaId == songId }?.let {
                return currentMediaItemIndex.takeIf { index -> index != C.INDEX_UNSET } ?: 0
            }
        }

        if (songIndexInQueue !in 0 until mediaItemCount) return null

        val mediaIdAtTarget = runCatching { getMediaItemAt(songIndexInQueue).mediaId }.getOrNull()
        return songIndexInQueue.takeIf { mediaIdAtTarget == songId }
    }

    private fun playLoadedControllerItem(controller: MediaController, targetIndex: Int) {
        val shouldSeekToStart =
            controller.currentMediaItemIndex != targetIndex ||
                controller.playbackState == Player.STATE_ENDED

        if (shouldSeekToStart) {
            controller.seekTo(targetIndex, 0L)
        }
        if (controller.playbackState == Player.STATE_IDLE && controller.mediaItemCount > 0) {
            controller.prepare()
        }
        controller.play()
    }

    private fun Song.requiresHydration(): Boolean {
        return contentUriString.isBlank()
    }

    private suspend fun hydrateSongsIfNeeded(songs: List<Song>): List<Song> {
        if (songs.isEmpty() || songs.none { it.requiresHydration() }) return songs
        val hydratedSongs = getSongsByIdsChunked(songs.map { it.id })
        if (hydratedSongs.isEmpty()) return songs
        val hydratedById = hydratedSongs.associateBy { it.id }
        return songs.mapNotNull { original ->
            hydratedById[original.id] ?: original.takeIf { !original.requiresHydration() }
        }
    }

    fun playAlbum(album: Album) {
        Timber.tag("ShuffleDebug").d("playAlbum called for album: ${album.title}")
        viewModelScope.launch {
            try {
                val songsList: List<Song> = withContext(Dispatchers.IO) {
                    musicRepository.getSongsForAlbum(album.id).first()
                }

                if (songsList.isNotEmpty()) {
                    val sortedSongs = songsList.sortedWith(
                        compareBy<Song> { it.discNumber ?: 1 }
                            .thenBy { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE }
                            .thenBy { cjkSortKey(it.title) }
                    )

                    playSongs(sortedSongs, sortedSongs.first(), album.title, null)
                    _isSheetVisible.value = true
                } else {
                    Timber.tag("PlayerViewModel").w("Album '${album.title}' has no playable songs.")
                }
            } catch (e: Exception) {
                Timber.tag("PlayerViewModel").e(e, "Error playing album ${album.title}")
            }
        }
    }

    fun playArtist(artist: Artist) {
        Timber.tag("ShuffleDebug").d("playArtist called for artist: ${artist.name}")
        viewModelScope.launch {
            try {
                val songsList: List<Song> = withContext(Dispatchers.IO) {
                    musicRepository.getSongsForArtist(artist.id).first()
                }

                if (songsList.isNotEmpty()) {
                    playSongs(songsList, songsList.first(), artist.name, null)
                    _isSheetVisible.value = true
                } else {
                    Timber.tag("PlayerViewModel").w("Artist '${artist.name}' has no playable songs.")
                }
            } catch (e: Exception) {
                Timber.tag("PlayerViewModel").e(e, "Error playing artist ${artist.name}")
            }
        }
    }

    fun removeSongFromQueue(songId: String) {
        queueUndoStateHolder.removeSongFromQueue(
            scope = viewModelScope,
            mediaController = mediaController,
            songId = songId,
            getUiState = { _playerUiState.value },
            updateUiState = { mutation -> _playerUiState.update(mutation) }
        )
    }

    fun undoRemoveSongFromQueue() {
        queueUndoStateHolder.undoRemoveSongFromQueue(
            mediaController = mediaController,
            getUiState = { _playerUiState.value },
            updateUiState = { mutation -> _playerUiState.update(mutation) }
        )
    }

    fun hideQueueItemUndoBar() {
        queueUndoStateHolder.hideQueueItemUndoBar { mutation ->
            _playerUiState.update(mutation)
        }
    }

    fun reorderQueueItem(fromIndex: Int, toIndex: Int) {
        mediaController?.let { controller ->
            if (fromIndex >= 0 && fromIndex < controller.mediaItemCount &&
                toIndex >= 0 && toIndex < controller.mediaItemCount) {
                val currentIndexBeforeMove = controller.currentMediaItemIndex
                    .takeIf { it != C.INDEX_UNSET }
                    ?: playbackStateHolder.stablePlayerState.value.currentMediaItemIndex
                val updatedCurrentIndex = moveQueueIndex(currentIndexBeforeMove, fromIndex, toIndex)

                controller.moveMediaItem(fromIndex, toIndex)

                _playerUiState.update { state ->
                    val updatedQueue = state.currentPlaybackQueue.moveSong(fromIndex, toIndex)
                    if (updatedQueue === state.currentPlaybackQueue) {
                        state
                    } else {
                        state.copy(currentPlaybackQueue = updatedQueue)
                    }
                }

                playbackStateHolder.updateStablePlayerState { state ->
                    if (updatedCurrentIndex == C.INDEX_UNSET ||
                        state.currentMediaItemIndex == updatedCurrentIndex
                    ) {
                        state
                    } else {
                        state.copy(currentMediaItemIndex = updatedCurrentIndex)
                    }
                }
            }
        }
    }

    fun togglePlayerSheetState(resetPredictiveState: Boolean = true) {
        _sheetState.value = if (_sheetState.value == PlayerSheetState.COLLAPSED) {
            PlayerSheetState.EXPANDED
        } else {
            PlayerSheetState.COLLAPSED
        }
        if (resetPredictiveState) {
            resetPredictiveBackState()
        }
    }

    fun expandPlayerSheet(resetPredictiveState: Boolean = true) {
        _sheetState.value = PlayerSheetState.EXPANDED
        if (resetPredictiveState) {
            resetPredictiveBackState()
        }
    }

    fun collapsePlayerSheet(resetPredictiveState: Boolean = true) {
        _sheetState.value = PlayerSheetState.COLLAPSED
        if (resetPredictiveState) {
            resetPredictiveBackState()
        }
    }

    fun triggerAlbumNavigationFromPlayer(albumId: Long) {
        if (albumId == -1L) {
            Timber.tag("AlbumDebug").d("triggerAlbumNavigationFromPlayer ignored invalid albumId=$albumId")
            return
        }

        val existingJob = albumNavigationJob
        if (existingJob != null && existingJob.isActive) {
            Timber.tag("AlbumDebug").d("triggerAlbumNavigationFromPlayer ignored; navigation already in progress for albumId=$albumId")
            return
        }

        albumNavigationJob?.cancel()
        albumNavigationJob = viewModelScope.launch {
            val currentSong = playbackStateHolder.stablePlayerState.value.currentSong
            Timber.tag("AlbumDebug").d(
                "triggerAlbumNavigationFromPlayer: albumId=$albumId, songId=${currentSong?.id}, title=${currentSong?.title}"
            )
            collapsePlayerSheet()

            withTimeoutOrNull(900) {
                awaitSheetState(PlayerSheetState.COLLAPSED)
                awaitPlayerCollapse()
            }

            _albumNavigationRequests.emit(albumId)
        }
    }

    fun triggerArtistNavigationFromPlayer(artistId: Long) {
        if (artistId == 0L) {
            Timber.tag("ArtistDebug").d("triggerArtistNavigationFromPlayer ignored invalid artistId=$artistId")
            return
        }

        val existingJob = artistNavigationJob
        if (existingJob != null && existingJob.isActive) {
            Timber.tag("ArtistDebug").d("triggerArtistNavigationFromPlayer ignored; navigation already in progress for artistId=$artistId")
            return
        }

        artistNavigationJob?.cancel()
        artistNavigationJob = viewModelScope.launch {
            var resolvedId = artistId
            val currentSong = playbackStateHolder.stablePlayerState.value.currentSong
            
            if (resolvedId == -1L && currentSong != null) {
                val idFromName = musicRepository.getArtistIdByName(currentSong.artist)
                if (idFromName != null) {
                    resolvedId = idFromName
                }
            }

            if (resolvedId == 0L || resolvedId == -1L) {
                Timber.tag("ArtistDebug").d("triggerArtistNavigationFromPlayer: could not resolve artistId for name=${currentSong?.artist}")
                return@launch
            }

            Timber.tag("ArtistDebug").d(
                "triggerArtistNavigationFromPlayer: artistId=$resolvedId, songId=${currentSong?.id}, title=${currentSong?.title}"
            )
            collapsePlayerSheet()

            withTimeoutOrNull(900) {
                awaitSheetState(PlayerSheetState.COLLAPSED)
                awaitPlayerCollapse()
            }

            _artistNavigationRequests.emit(resolvedId)
        }
    }

    suspend fun awaitSheetState(target: PlayerSheetState) {
        sheetState.first { it == target }
    }

    suspend fun awaitPlayerCollapse(threshold: Float = 0.1f, timeoutMillis: Long = 800L) {
        withTimeoutOrNull(timeoutMillis) {
            snapshotFlow { playerContentExpansionFraction.value }
                .first { it <= threshold }
        }
    }

    private fun resolveSongFromMediaItem(
        mediaItem: MediaItem,
        allSongsById: Map<String, Song>? = null
    ): Song? {
        val existingQueueSong = _playerUiState.value.currentPlaybackQueue.find { it.id == mediaItem.mediaId }
        val resolvedSong =
            allSongsById?.get(mediaItem.mediaId)
                ?: libraryStateHolder.allSongsById.value[mediaItem.mediaId]
                ?: existingQueueSong
                ?: mediaMapper.resolveSongFromMediaItem(mediaItem)

        val extraFieldsSource = existingQueueSong?.lxMusicExtraFields?.takeIf { it.isNotEmpty() }
            ?: mediaMapper.resolveSongFromMediaItem(mediaItem)?.lxMusicExtraFields?.takeIf { it.isNotEmpty() }
            ?: loadLxExtraFields(mediaItem.mediaId).takeIf { it.isNotEmpty() }
        val mergedSong = if (resolvedSong != null &&
            resolvedSong.lxMusicExtraFields.isEmpty() &&
            extraFieldsSource != null
        ) {
            resolvedSong.copy(lxMusicExtraFields = extraFieldsSource)
        } else {
            resolvedSong
        }

        return mergedSong?.let { normalizeArtworkForResolvedSong(it, mediaItem) }
    }

    private fun normalizeArtworkForResolvedSong(song: Song, mediaItem: MediaItem): Song {
        val metadataArtwork =
            mediaItem.mediaMetadata.artworkUri?.toString()?.takeIf { it.isNotBlank() }
                ?: mediaItem.mediaMetadata.extras
                    ?.getString(MediaItemBuilder.EXTERNAL_EXTRA_ALBUM_ART)
                    ?.takeIf { it.isNotBlank() }

        return when {
            metadataArtwork == null && song.lxMusicSource == null && song.albumArtUriString != null ->
                song.copy(albumArtUriString = null)
            metadataArtwork != null && song.albumArtUriString != metadataArtwork ->
                song.copy(albumArtUriString = metadataArtwork)
            else -> song
        }
    }

    private fun maybeRestoreMissingArtwork(song: Song?) {
        if (song == null) return
        if (song.albumArtUriString.isNullOrBlank() && !song.lxMusicSource.isNullOrBlank()) {
            viewModelScope.launch { restoreMissingOnlineArtwork(song) }
        }
    }

    private suspend fun restoreMissingOnlineArtwork(song: Song) {
        if (!missingArtworkAttemptedIds.add(song.id)) return
        val lxSong = com.minoppol.music.data.lxmusic.LxSongMapper.toLxSong(song) ?: return
        val pic = runCatching { lxMusicRepository.fetchPic(lxSong) }.getOrNull()
        if (pic.isNullOrBlank()) return
        runCatching { lxMusicRepository.persistLxSong(lxSong.copy(pic = pic)) }
        playbackStateHolder.updateStablePlayerState { state ->
            val current = state.currentSong?.takeIf { it.id == song.id }
                ?: return@updateStablePlayerState state
            state.copy(currentSong = current.copy(albumArtUriString = pic))
        }
    }

    private var lastQueueUpdateRequestId = 0L
    private var lastQueueSignature: QueueTimelineSignature? = null
    private var lastQueueUpdateJob: Job? = null
    private val missingArtworkAttemptedIds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private fun updateCurrentPlaybackQueueFromPlayer(playerCtrl: MediaController?) {
        val currentMediaController = playerCtrl ?: mediaController ?: return
        val requestId = ++lastQueueUpdateRequestId
        lastQueueUpdateJob?.cancel()
        lastQueueUpdateJob = viewModelScope.launch {
            delay(100)

            val isWindowed = dualPlayerEngine.isUsingWindowedQueue()
            val mediaItems = if (isWindowed) {
                dualPlayerEngine.getFullQueue()
            } else {
                val timeline = currentMediaController.currentTimeline
                val windowCount = timeline.windowCount
                val list = ArrayList<MediaItem>(windowCount)
                val window = Timeline.Window()
                for (i in 0 until windowCount) {
                    list.add(timeline.getWindow(i, window).mediaItem)
                    if (i % 500 == 0) yield()
                }
                list
            }

            val count = mediaItems.size
            if (count == 0) {
                if (requestId != lastQueueUpdateRequestId) return@launch
                val emptySignature = QueueTimelineSignature(
                    count = 0,
                    orderHash = 0L,
                    firstMediaId = null,
                    lastMediaId = null
                )
                if (lastQueueSignature != emptySignature) {
                    lastQueueSignature = emptySignature
                    _playerUiState.update { it.copy(currentPlaybackQueue = persistentListOf()) }
                }
                return@launch
            }

            var orderHash = 1125899906842597L
            var firstMediaId: String? = null
            var lastMediaId: String? = null

            for (i in 0 until count) {
                val mediaItem = mediaItems[i]
                val mediaId = mediaItem.mediaId
                if (i == 0) firstMediaId = mediaId
                if (i == count - 1) lastMediaId = mediaId
                orderHash = (orderHash * 31) + mediaId.hashCode()
                if (i % 500 == 0) yield()
            }

            val signature = QueueTimelineSignature(
                count = count,
                orderHash = orderHash,
                firstMediaId = firstMediaId,
                lastMediaId = lastMediaId
            )
            if (requestId != lastQueueUpdateRequestId) return@launch
            if (signature == lastQueueSignature) return@launch

            val allSongsById = libraryStateHolder.allSongsById.value
            
            val queue = withContext(Dispatchers.Default) {
                mediaItems.mapNotNull { mediaItem ->
                    resolveSongFromMediaItem(mediaItem, allSongsById)
                }
            }

            if (requestId != lastQueueUpdateRequestId) return@launch

            lastQueueSignature = signature
            _playerUiState.update { it.copy(currentPlaybackQueue = queue.toPlaybackQueue()) }
            if (queue.isNotEmpty()) {
                _isSheetVisible.value = true
            }
        }
    }

    private fun applyPreferredRepeatMode(@Player.RepeatMode mode: Int) {
        playbackStateHolder.updateStablePlayerState { it.copy(repeatMode = mode) }

        val controller = mediaController
        if (controller == null) {
            pendingRepeatMode = mode
            return
        }

        if (controller.repeatMode != mode) {
            controller.repeatMode = mode
        }
        pendingRepeatMode = null
    }

    private fun flushPendingRepeatMode() {
        pendingRepeatMode?.let { applyPreferredRepeatMode(it) }
    }

    private fun resetPlaybackAudioMetadata() {
        metadataProbeJob?.cancel()
        metadataProbeJob = null
        metadataProbeMediaId = null
        _playbackAudioMetadata.value = PlaybackAudioMetadata()
    }

    private fun preparePlaybackAudioMetadataForMedia(mediaId: String?) {
        metadataProbeJob?.cancel()
        metadataProbeJob = null
        metadataProbeMediaId = null
        _playbackAudioMetadata.value = PlaybackAudioMetadata(mediaId = mediaId)
    }

    private fun extractBitDepthFromPcmEncoding(pcmEncoding: Int): Int? {
        return when (pcmEncoding) {
            C.ENCODING_PCM_8BIT -> 8
            C.ENCODING_PCM_16BIT -> 16
            C.ENCODING_PCM_24BIT -> 24
            C.ENCODING_PCM_32BIT -> 32
            C.ENCODING_PCM_FLOAT -> 32
            else -> null
        }
    }

    private fun refreshPlaybackAudioMetadata(player: Player, tracks: Tracks = player.currentTracks) {
        runCatching {
            val mediaId = player.currentMediaItem?.mediaId
            if (mediaId == null) {
                resetPlaybackAudioMetadata()
                return@runCatching
            }

            val selectedAudioFormat = tracks.groups
                .asSequence()
                .filter { it.type == C.TRACK_TYPE_AUDIO }
                .flatMap { group ->
                    (0 until group.length)
                        .asSequence()
                        .filter { index -> group.isTrackSelected(index) }
                        .map { index -> group.getTrackFormat(index) }
                }
                .firstOrNull()

            val current = _playbackAudioMetadata.value.takeIf { it.mediaId == mediaId }
            val metadata = PlaybackAudioMetadata(
                mediaId = mediaId,
                mimeType = selectedAudioFormat?.sampleMimeType
                    ?: selectedAudioFormat?.containerMimeType
                    ?: current?.mimeType,
                bitrate = selectedAudioFormat?.bitrate?.takeIf { it > 0 }
                    ?: current?.bitrate,
                sampleRate = selectedAudioFormat?.sampleRate?.takeIf { it > 0 }
                    ?: current?.sampleRate,
                channelCount = selectedAudioFormat?.channelCount?.takeIf { it > 0 } ?: current?.channelCount,
                bitDepth = selectedAudioFormat?.pcmEncoding?.let(::extractBitDepthFromPcmEncoding) ?: current?.bitDepth
            )

            _playbackAudioMetadata.value = metadata
            maybeProbeMissingPlaybackAudioMetadata(player, metadata)
        }.onFailure { throwable ->
            Timber.w(throwable, "Failed to refresh playback audio metadata")
        }
    }

    private fun maybeProbeMissingPlaybackAudioMetadata(
        player: Player,
        metadata: PlaybackAudioMetadata
    ) {
        val shouldProbe = metadata.mimeType.isNullOrBlank() || metadata.bitrate == null || metadata.sampleRate == null
        if (!shouldProbe) return

        val mediaItem = player.currentMediaItem ?: return
        val mediaId = mediaItem.mediaId
        val uri = mediaItem.localConfiguration?.uri ?: return

        if (metadataProbeMediaId == mediaId && metadataProbeJob?.isActive == true) return

        metadataProbeJob?.cancel()
        metadataProbeMediaId = mediaId
        metadataProbeJob = viewModelScope.launch(Dispatchers.IO) {
            val probedMetadata = runCatching {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(context, uri)
                    val mimeType = retriever
                        .extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)
                        ?.takeIf { it.isNotBlank() }
                        ?: context.contentResolver.getType(uri)
                    val bitrate = retriever
                        .extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)
                        ?.toIntOrNull()
                        ?.takeIf { it > 0 }
                    val sampleRate = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)
                            ?.toIntOrNull()
                            ?.takeIf { it > 0 }
                    } else null
                    PlaybackAudioMetadata(
                        mediaId = mediaId,
                        mimeType = mimeType,
                        bitrate = bitrate,
                        sampleRate = sampleRate
                    )
                } finally {
                    retriever.release()
                }
            }.getOrNull() ?: return@launch

            _playbackAudioMetadata.update { current ->
                val isSameMediaItem = current.mediaId == mediaId
                if (!isSameMediaItem) return@update current
                current.copy(
                    mimeType = current.mimeType ?: probedMetadata.mimeType,
                    bitrate = current.bitrate ?: probedMetadata.bitrate,
                    sampleRate = current.sampleRate ?: probedMetadata.sampleRate
                )
            }
        }
    }

    private fun syncPlaybackPositionFromPlayer(
        mediaId: String?,
        reportedPositionMs: Long
    ): Long {
        playbackStateHolder.syncCurrentPositionFromPlayer(mediaId, reportedPositionMs)
        return playbackStateHolder.currentPosition.value
    }

    private fun syncDisplayedMediaItemIfChanged(player: Player) {

        val mediaItem = player.currentMediaItem ?: return
        val currentSongId = playbackStateHolder.stablePlayerState.value.currentSong?.id
        val currentIndex = playbackStateHolder.stablePlayerState.value.currentMediaItemIndex
        val expectedIndex = if (dualPlayerEngine.isUsingWindowedQueue()) {
            dualPlayerEngine.getCurrentAbsoluteIndex()
        } else {
            player.currentMediaItemIndex
        }
        if (currentSongId == mediaItem.mediaId && currentIndex == expectedIndex) return

        playbackStateHolder.onPlaybackOccurrenceTransition(mediaItem.mediaId)
        preparePlaybackAudioMetadataForMedia(mediaItem.mediaId)
        transitionSchedulerJob?.cancel()
        lyricsStateHolder.cancelLoading()
        resetLyricsSearchState()

        val song = resolveSongFromMediaItem(mediaItem)
        val currentPosition = player.currentPosition.coerceAtLeast(0L)
        val resolvedDuration = if (song != null) {
            playbackStateHolder.resolveDurationForPlaybackState(
                reportedDurationMs = player.duration,
                songDurationHintMs = song.duration.coerceAtLeast(0L),
                currentPositionMs = currentPosition
            )
        } else {
            0L
        }

        playbackStateHolder.updateStablePlayerState {
            it.copy(
                currentSong = song,
                currentMediaItemIndex = expectedIndex,
                totalDuration = resolvedDuration,
                lyrics = null,
                isLoadingLyrics = song != null,
                isPlaying = player.isPlaying,
                playWhenReady = player.playWhenReady
            )
        }
        syncPlaybackPositionFromPlayer(mediaItem.mediaId, currentPosition)

        song?.let { currentSongValue ->
            viewModelScope.launch {
                val uri = currentSongValue.albumArtUriString?.toUri()
                val currentUri = playbackStateHolder.stablePlayerState.value.currentSong?.albumArtUriString
                themeStateHolder.extractAndGenerateColorScheme(uri, currentUri)
            }
            loadLyricsForCurrentSong()
        }
    }

    private fun setupMediaControllerListeners(): Unit = traceSection("PlayerViewModel.setupMediaControllerListeners") {
        val playerCtrl = mediaController ?: return
        playbackStateHolder.updateStablePlayerState {
            it.copy(
                isShuffleEnabled = it.isShuffleEnabled,
                repeatMode = playerCtrl.repeatMode,
                isPlaying = playerCtrl.isPlaying,
                playWhenReady = playerCtrl.playWhenReady
            )
        }
        preparePlaybackAudioMetadataForMedia(playerCtrl.currentMediaItem?.mediaId)
        refreshPlaybackAudioMetadata(playerCtrl)

        updateCurrentPlaybackQueueFromPlayer(playerCtrl)

        playerCtrl.currentMediaItem?.let { mediaItem ->
            playbackStateHolder.ensureCurrentPlaybackOccurrence(mediaItem.mediaId)
            val song = resolveSongFromMediaItem(mediaItem)

            if (song != null) {
                val initialPosition = playerCtrl.currentPosition.coerceAtLeast(0L)
                val resolvedDuration = playbackStateHolder.resolveDurationForPlaybackState(
                    reportedDurationMs = playerCtrl.duration,
                    songDurationHintMs = song.duration.coerceAtLeast(0L),
                    currentPositionMs = initialPosition
                )
                playbackStateHolder.updateStablePlayerState {
                    it.copy(
                        currentSong = song,
                        totalDuration = resolvedDuration
                    )
                }
                syncPlaybackPositionFromPlayer(mediaItem.mediaId, initialPosition)
                viewModelScope.launch {
                    val uri = song.albumArtUriString?.toUri()
                    val currentUri = playbackStateHolder.stablePlayerState.value.currentSong?.albumArtUriString
                    themeStateHolder.extractAndGenerateColorScheme(uri, currentUri)
                }
                loadLyricsForCurrentSong()
                if (playerCtrl.isPlaying) {
                    _isSheetVisible.value = true
                    startProgressUpdates()
                }
            } else {
                playbackStateHolder.updateStablePlayerState {
                    it.copy(
                        currentSong = null,
                        isPlaying = false,
                        playWhenReady = false
                    )
                }
                playbackStateHolder.clearCurrentPositionHints()
                playbackStateHolder.setCurrentPosition(0L)
                resetPlaybackAudioMetadata()
            }
        }

        mediaControllerPlaybackListener?.let(playerCtrl::removeListener)
        mediaControllerPlaybackListener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                clearPreparingSongIfMatching()
                stopProgressUpdates()
                playbackStateHolder.updateStablePlayerState {
                    it.copy(isPlaying = false, isBuffering = false)
                }
                viewModelScope.launch {
                    val currentSong = playbackStateHolder.stablePlayerState.value.currentSong
                    val playerItemId = runCatching { playerCtrl.currentMediaItem?.mediaId }.getOrNull()
                    val isStaleError = playerItemId != null && currentSong?.id != null && playerItemId != currentSong.id
                    if (isStaleError) {
                        Timber.w(
                            "onPlayerError: stale error for item %s while current is %s, skip dead-link retry only",
                            playerItemId,
                            currentSong.id
                        )
                    }
                    val isLxSource = currentSong
                        ?.contentUriString?.startsWith("lxmusic://") == true
                    if (!isStaleError && isLxSource && !connectivityStateHolder.isOnline.value) {
                        _toastEvents.emit(context.getString(R.string.player_error_network_unavailable))
                        Timber.w(
                            "onPlayerError: network offline, skip dead-link retry and auto-advance (item %s)",
                            playerItemId
                        )
                        playerCtrl.playWhenReady = false
                        return@launch
                    }
                    if (!isStaleError && isLxSource && currentSong != null &&
                        (deadLinkRetryCounts[currentSong.id] ?: 0) < 2 &&
                        isDeadLinkError(error) &&
                        lxMusicRepository.hasActiveScript()
                    ) {
                        val parsed = com.minoppol.music.data.lxmusic.LxSongMapper
                            .parseContentUri(currentSong.contentUriString)
                        if (parsed != null) {
                            deadLinkRetryCounts[currentSong.id] =
                                (deadLinkRetryCounts[currentSong.id] ?: 0) + 1
                            lxMusicRepository.markScriptUrlDead(parsed.first, parsed.second)
                            lxMusicRepository.invalidateCrossSourceMatch(parsed.first, parsed.second)
                            lxStreamProxy.invalidateUrlCacheForId(
                                com.minoppol.music.data.lxmusic.LxStreamId(parsed.first, parsed.second)
                            )
                            sendToast(context.getString(R.string.player_error_script_dead_retry))
                            Timber.w("onPlayerError: script dead link ${parsed.first}/${parsed.second}, retry via cross-source")
                            delay(300)
                            replayCurrentSongPreservingQueue(currentSong)
                            return@launch
                        }
                    }
                    val msg = if (isLxSource && currentSong != null) {
                        val extras = currentSong.lxMusicExtraFields
                        val fee = extras["fee"]?.toIntOrNull()
                        val noCopyright = extras["noCopyright"] == "1"
                        val hasVip = fee == 1 || fee == 4
                        val hasScript = lxMusicRepository.hasActiveScript()
                        val parsedKey = com.minoppol.music.data.lxmusic.LxSongMapper
                            .parseContentUri(currentSong.contentUriString)
                        val platformDenied = parsedKey
                            ?.let { (source, songmid) ->
                                lxMusicRepository.isOfficialUnavailable(source, songmid)
                            } == true
                        val officialLayerTried = parsedKey
                            ?.let { (source, songmid) ->
                                lxMusicRepository.isOfficialLayerTried(source, songmid)
                            } == true
                        val baseMsg = context.getString(
                            when {
                                !connectivityStateHolder.isOnline.value ->
                                    R.string.player_error_network_unavailable
                                noCopyright -> R.string.player_error_lx_no_copyright
                                platformDenied -> R.string.player_error_lx_vip_need_vip
                                officialLayerTried -> R.string.player_error_lx_vip_need_vip
                                hasVip -> R.string.player_error_lx_vip_need_vip
                                hasScript -> R.string.player_error_lx_playback_failed
                                neteaseCookieStore.hasCookie() -> R.string.player_error_lx_load_failed_logged_in
                                else -> R.string.player_error_lx_load_failed
                            }
                        )
                        val scriptReason = parsedKey
                            ?.let { (source, songmid) ->
                                lxMusicRepository.lastScriptRejectReason(source, songmid)
                            }
                            ?.takeIf { it.isNotBlank() }
                        if (scriptReason != null) "$baseMsg：$scriptReason" else baseMsg
                    } else {
                        context.getString(R.string.player_error_skipping)
                    }
                    Timber.w(
                        "onPlayerError: generic failure code=%d item=%s msg=%s",
                        error.errorCode,
                        playerItemId,
                        msg
                    )
                    _toastEvents.emit(msg)
                    if (!isStaleError) {
                        delay(700)
                        val stillFailing = playerItemId != null &&
                            playerCtrl.currentMediaItem?.mediaId == playerItemId
                        if (stillFailing) {
                            if (playerCtrl.hasNextMediaItem()) {
                                playerCtrl.seekToNextMediaItem()
                                playerCtrl.prepare()
                            } else {
                                playerCtrl.playWhenReady = false
                            }
                        }
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    deadLinkRetryCounts.clear()
                }
                playbackStateHolder.updateStablePlayerState {
                    it.copy(
                        isPlaying = isPlaying,
                        playWhenReady = playerCtrl.playWhenReady
                    )
                }
                val shouldKeepSampling = playerCtrl.playWhenReady &&
                    playerCtrl.playbackState != Player.STATE_IDLE &&
                    playerCtrl.playbackState != Player.STATE_ENDED
                if (isPlaying || shouldKeepSampling) {
                    _isSheetVisible.value = true
                    if (isPlaying) {
                        clearPreparingSongIfMatching()
                    }
                    startProgressUpdates()
                } else {
                    stopProgressUpdates()
                    val pausedPosition = playerCtrl.currentPosition.coerceAtLeast(0L)
                    syncPlaybackPositionFromPlayer(playerCtrl.currentMediaItem?.mediaId, pausedPosition)
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                playbackStateHolder.updateStablePlayerState { it.copy(playWhenReady = playWhenReady) }
                if (
                    playWhenReady &&
                    playerCtrl.playbackState != Player.STATE_IDLE &&
                    playerCtrl.playbackState != Player.STATE_ENDED
                ) {
                    startProgressUpdates()
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val stableStateAtTransition = playbackStateHolder.stablePlayerState.value
                val keepCurrentLyrics = mediaItem?.mediaId != null &&
                    mediaItem.mediaId == stableStateAtTransition.currentSong?.id &&
                    stableStateAtTransition.lyrics != null
                lxItemReachedReady = false
                playbackStateHolder.onPlaybackOccurrenceTransition(mediaItem?.mediaId)
                preparePlaybackAudioMetadataForMedia(mediaItem?.mediaId)
                transitionSchedulerJob?.cancel()
                if (!keepCurrentLyrics) {
                    lyricsStateHolder.cancelLoading()
                }
                transitionSchedulerJob = viewModelScope.launch {
                    if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                        val activeEotSongId = EotStateHolder.eotTargetSongId.value
                        val previousSongId = playerCtrl.run { if (previousMediaItemIndex != C.INDEX_UNSET) getMediaItemAt(previousMediaItemIndex).mediaId else null }

                        if (isEndOfTrackTimerActive.value && activeEotSongId != null && previousSongId != null && previousSongId == activeEotSongId) {
                            playerCtrl.seekTo(0L)
                            playerCtrl.pause()

                            val finishedSongTitle = libraryStateHolder.allSongsById.value[previousSongId]?.title
                                ?: context.getString(R.string.player_default_track_title)

                            viewModelScope.launch {
                                _toastEvents.emit(
                                    context.getString(R.string.player_playback_stopped_eot, finishedSongTitle),
                                )
                            }
                            cancelSleepTimer(suppressDefaultToast = true)
                        }
                    }

                    mediaItem?.let { transitionedItem ->
                        val song = resolveSongFromMediaItem(transitionedItem)
                        
                        val resolvedDuration = if (song != null) {
                            playbackStateHolder.resolveDurationForPlaybackState(
                                reportedDurationMs = playerCtrl.duration,
                                songDurationHintMs = song.duration.coerceAtLeast(0L),
                                currentPositionMs = playerCtrl.currentPosition.coerceAtLeast(0L)
                            )
                        } else {
                            0L
                        }
                        if (!keepCurrentLyrics) {
                            resetLyricsSearchState()
                        }
                        playbackStateHolder.updateStablePlayerState {
                            it.copy(
                                currentSong = song,
                                currentMediaItemIndex = if (dualPlayerEngine.isUsingWindowedQueue()) {
                                    dualPlayerEngine.getCurrentAbsoluteIndex()
                                } else {
                                    playerCtrl.currentMediaItemIndex
                                },
                                totalDuration = resolvedDuration,
                                lyrics = if (keepCurrentLyrics) it.lyrics else null,
                                isLoadingLyrics = if (keepCurrentLyrics) false else song != null,
                                playWhenReady = playerCtrl.playWhenReady
                            )
                        }
                        val transitionPosition = syncPlaybackPositionFromPlayer(
                            transitionedItem.mediaId,
                            playerCtrl.currentPosition.coerceAtLeast(0L)
                        )

                        song?.let { currentSongValue ->
                            maybeRestoreMissingArtwork(currentSongValue)
                            launch {
                                val uri = currentSongValue.albumArtUriString?.toUri()
                                val currentUri = playbackStateHolder.stablePlayerState.value.currentSong?.albumArtUriString
                                themeStateHolder.extractAndGenerateColorScheme(uri, currentUri)
                            }
                            if (!keepCurrentLyrics) {
                                loadLyricsForCurrentSong()
                            }
                        }
                    } ?: run {
                        lyricsStateHolder.cancelLoading()
                        playbackStateHolder.updateStablePlayerState {
                            it.copy(
                                currentSong = null,
                                isPlaying = false,
                                playWhenReady = false,
                                lyrics = null,
                                isLoadingLyrics = false,
                                totalDuration = 0L
                            )
                        }
                        playbackStateHolder.clearCurrentPositionHints()
                        resetPlaybackAudioMetadata()
                    }
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                refreshPlaybackAudioMetadata(playerCtrl)
                syncDisplayedMediaItemIfChanged(playerCtrl)

                bufferingDebounceJob?.cancel()
                if (playbackState == Player.STATE_BUFFERING) {
                    bufferingDebounceJob = viewModelScope.launch {
                        delay(500)
                        playbackStateHolder.updateStablePlayerState { state ->
                            state.copy(isBuffering = true)
                        }
                    }
                } else {
                    playbackStateHolder.updateStablePlayerState { state ->
                        state.copy(isBuffering = false)
                    }
                }

                if (playbackState == Player.STATE_READY) {
                    lxItemReachedReady = true
                    clearPreparingSongIfMatching()
                    val readyPosition = playerCtrl.currentPosition.coerceAtLeast(0L)
                    val songDurationHint = playbackStateHolder.stablePlayerState.value.currentSong?.duration ?: 0L
                    val resolvedDuration = playbackStateHolder.resolveDurationForPlaybackState(
                        reportedDurationMs = playerCtrl.duration,
                        songDurationHintMs = songDurationHint,
                        currentPositionMs = readyPosition
                    )
                    syncPlaybackPositionFromPlayer(playerCtrl.currentMediaItem?.mediaId, readyPosition)
                    playbackStateHolder.updateStablePlayerState { it.copy(totalDuration = resolvedDuration) }
                    startProgressUpdates()
                }
                if (playbackState == Player.STATE_IDLE && playerCtrl.mediaItemCount == 0) {
                    clearPreparingSongIfMatching()
                    lyricsStateHolder.cancelLoading()
                    playbackStateHolder.updateStablePlayerState {
                        it.copy(
                            currentSong = null,
                            isPlaying = false,
                            playWhenReady = false,
                            lyrics = null,
                            isLoadingLyrics = false,
                            totalDuration = 0L
                        )
                    }
                    playbackStateHolder.clearCurrentPositionHints()
                    playbackStateHolder.setCurrentPosition(0L)
                    resetPlaybackAudioMetadata()
                }
            }
            override fun onTracksChanged(tracks: Tracks) {
                refreshPlaybackAudioMetadata(playerCtrl, tracks)
            }
            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                syncDisplayedMediaItemIfChanged(playerCtrl)
            }
            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                if (shuffleModeEnabled) {
                    playerCtrl.shuffleModeEnabled = false
                    if (!playbackStateHolder.stablePlayerState.value.isShuffleEnabled) {
                        toggleShuffle()
                    }
                }
            }
            override fun onRepeatModeChanged(repeatMode: Int) {
                playbackStateHolder.updateStablePlayerState { it.copy(repeatMode = repeatMode) }
                viewModelScope.launch { userPreferencesRepository.setRepeatMode(repeatMode) }
            }
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                syncDisplayedMediaItemIfChanged(playerCtrl)
                if (dualPlayerEngine.isTransitionRunning()) return

                transitionSchedulerJob?.cancel()
                
                if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED ||
                    reason == Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE) {
                    updateCurrentPlaybackQueueFromPlayer(mediaController)
                    dualPlayerEngine.triggerAdjacentPreResolution()
                }
            }
        }
        playerCtrl.addListener(checkNotNull(mediaControllerPlaybackListener))
    }


    fun playSongs(
        songsToPlay: List<Song>,
        startSong: Song,
        queueName: String = "None",
        playlistId: String? = null,
        origin: PlaybackOrigin = PlaybackOrigin.LOCAL,
    ) {
        _playbackOrigin.value = origin
        savePlaybackOrigin(origin)
        cancelPendingFullQueuePlayback()
        val requestToken = beginDirectPlaybackRequest()
        directPlaybackJob = viewModelScope.launch {
            transitionSchedulerJob?.cancel()

            val validSongs = hydrateSongsIfNeeded(songsToPlay)
            throwIfDirectPlaybackRequestIsStale(requestToken)

            if (validSongs.isEmpty()) {
                _toastEvents.emit(context.getString(R.string.no_valid_songs))
                return@launch
            }

            val validStartSong =
                validSongs.firstOrNull { it.id == startSong.id } ?: validSongs.first()

            queueStateHolder.setOriginalQueueOrder(validSongs)

            val isPersistent = userPreferencesRepository.persistentShuffleEnabledFlow.first()
            throwIfDirectPlaybackRequestIsStale(requestToken)
            val isShuffleOn = playbackStateHolder.stablePlayerState.value.isShuffleEnabled

            if (!isPersistent) {
                playbackStateHolder.updateStablePlayerState { it.copy(isShuffleEnabled = false) }
            }

            val finalSongsToPlay = if (isPersistent && isShuffleOn) {
                withContext(Dispatchers.Default) {
                    QueueUtils.buildAnchoredShuffleQueueSuspending(
                        validSongs,
                        validSongs.indexOfFirst { it.id == validStartSong.id }.coerceAtLeast(0)
                    )
                }
            } else {
                validSongs
            }
            throwIfDirectPlaybackRequestIsStale(requestToken)

            internalPlaySongs(requestToken, finalSongsToPlay, validStartSong, queueName, playlistId)
            if (requestToken == directPlaybackToken) {
                directPlaybackJob = null
            }
        }
    }

    fun playSongsShuffled(
        songsToPlay: List<Song>,
        queueName: String = "None",
        playlistId: String? = null,
        startAtZero: Boolean = false,
        onStartSongResolved: ((Song) -> Unit)? = null,
        origin: PlaybackOrigin = PlaybackOrigin.LOCAL,
    ) {
        _playbackOrigin.value = origin
        savePlaybackOrigin(origin)
        cancelPendingFullQueuePlayback()
        val requestToken = beginDirectPlaybackRequest()
        directPlaybackJob = viewModelScope.launch {
            val result = queueStateHolder.prepareShuffledQueueSuspending(songsToPlay, startAtZero)
            throwIfDirectPlaybackRequestIsStale(requestToken)
            if (result == null) {
                sendToast(context.getString(R.string.player_no_songs_to_shuffle))
                return@launch
            }

            val (shuffledQueue, startSong) = result
            onStartSongResolved?.invoke(startSong)
            transitionSchedulerJob?.cancel()

            playbackStateHolder.updateStablePlayerState { it.copy(isShuffleEnabled = true) }
            launch { userPreferencesRepository.setShuffleOn(true) }

            internalPlaySongs(requestToken, shuffledQueue, startSong, queueName, playlistId)
            if (requestToken == directPlaybackToken) {
                directPlaybackJob = null
            }
        }
    }

    fun playExternalUri(uri: Uri) {
        viewModelScope.launch {
            val requestToken = beginDirectPlaybackRequest()
            val externalResult = externalMediaStateHolder.buildExternalSongFromUri(uri)
            if (externalResult == null) {
                sendToast(context.getString(R.string.external_playback_error))
                return@launch
            }

            transitionSchedulerJob?.cancel()

            val queueSongs = externalMediaStateHolder.buildExternalQueue(externalResult, uri)
            val immutableQueue = queueSongs.toPlaybackQueue()

            _playerUiState.update { state ->
                state.copy(
                    currentPlaybackQueue = immutableQueue,
                    currentQueueSourceName = context.getString(R.string.external_queue_label),
                    showDismissUndoBar = false,
                    dismissedSong = null,
                    dismissedQueue = persistentListOf(),
                    dismissedQueueName = "",
                    dismissedPosition = 0L
                )
            }
            playbackStateHolder.setCurrentPosition(0L)

            playbackStateHolder.updateStablePlayerState { state ->
                state.copy(
                    currentSong = externalResult.song,
                    isPlaying = true,
                    playWhenReady = true,
                    totalDuration = externalResult.song.duration,
                    lyrics = null,
                    isLoadingLyrics = false
                )
            }

            _sheetState.value = PlayerSheetState.COLLAPSED
            _isSheetVisible.value = true

            internalPlaySongs(requestToken, queueSongs, externalResult.song, context.getString(R.string.external_queue_label), null)
            showPlayer()
        }
    }

    fun showPlayer() {
        if (stablePlayerState.value.currentSong != null) {
            _isSheetVisible.value = true
        }
    }

    private fun setPreparingSong(songId: String?) {
        _playerUiState.update { state ->
            if (state.preparingSongId == songId) state else state.copy(preparingSongId = songId)
        }
    }

    private fun beginPreparingSong(song: Song) {
        if (!isLocalPlaybackSong(song)) {
            setPreparingSong(song.id)
        } else {
            setPreparingSong(null)
        }
        viewModelScope.launch(Dispatchers.IO) {
            val albumArtUri = song.albumArtUriString
            if (albumArtUri.isNullOrBlank()) {
                themeStateHolder.extractAndGenerateColorScheme(
                    albumArtUriAsUri = null,
                    currentSongUriString = null,
                    isPreload = false
                )
            } else {
                themeStateHolder.extractAndGenerateColorScheme(
                    albumArtUriAsUri = albumArtUri.toUri(),
                    currentSongUriString = albumArtUri,
                    isPreload = false
                )
            }
        }
    }

    private fun isLocalPlaybackSong(song: Song): Boolean {
        val scheme = MediaItemBuilder.playbackUri(song).scheme?.lowercase()
        return scheme == null || scheme in LOCAL_PLAYBACK_SCHEMES
    }

    private val deadLinkRetryCounts = mutableMapOf<String, Int>()
    @Volatile private var lxItemReachedReady = false

    private fun isDeadLinkError(error: PlaybackException): Boolean {
        var cause: Throwable? = error.cause
        repeat(6) {
            val c = cause ?: return false
            if (c is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                return c.responseCode == 403 || c.responseCode == 404 ||
                    c.responseCode == 410 || c.responseCode == 502
            }
            if (c is androidx.media3.exoplayer.source.UnrecognizedInputFormatException) {
                return !lxItemReachedReady
            }
            cause = c.cause
        }
        return false
    }

    private fun replayCurrentSongPreservingQueue(
        song: Song,
        startPositionMs: Long = androidx.media3.common.C.TIME_UNSET,
        lxQualityTag: String? = null,
    ) {
        val controller = mediaController
        if (controller == null) {
            loadAndPlaySong(song)
            return
        }
        viewModelScope.launch {
            val requestToken = directPlaybackToken
            val mediaItem = withLxQualityFragment(buildResolvedPlaybackMediaItem(song), lxQualityTag)
            throwIfDirectPlaybackRequestIsStale(requestToken)
            runCatching {
                if (controller.currentMediaItem?.mediaId == song.id && controller.mediaItemCount > 0) {
                    controller.replaceMediaItem(controller.currentMediaItemIndex, mediaItem)
                    if (startPositionMs != androidx.media3.common.C.TIME_UNSET) {
                        controller.seekTo(controller.currentMediaItemIndex, startPositionMs)
                    }
                } else {
                    controller.setMediaItem(mediaItem, startPositionMs)
                }
                controller.prepare()
                controller.play()
            }.onFailure { t ->
                Timber.w(t, "dead-link retry replay failed for ${song.id}")
            }
            beginPreparingSong(song)
            _isSheetVisible.value = true
        }
    }

    private fun withLxQualityFragment(mediaItem: MediaItem, lxQualityTag: String?): MediaItem {
        if (lxQualityTag == null) return mediaItem
        val uri = mediaItem.localConfiguration?.uri ?: return mediaItem
        if (uri.scheme != "lxmusic" || uri.fragment != null) return mediaItem
        val tagged = uri.buildUpon().fragment("q=$lxQualityTag").build()
        return mediaItem.buildUpon().setUri(tagged).build()
    }

    private fun clearPreparingSongIfMatching(mediaId: String? = null) {
        val preparingSongId = _playerUiState.value.preparingSongId ?: return
        if (mediaId == null || preparingSongId == mediaId) {
            setPreparingSong(null)
        }
    }

    private suspend fun preparePlaybackQueueSegments(
        songsToPlay: List<Song>,
        startSongId: String,
        playlistId: String?
    ): PreparedPlaybackQueueSegments = withContext(Dispatchers.Default) {
        val currentIndex = songsToPlay
            .indexOfFirst { it.id == startSongId }
            .takeIf { it >= 0 }
            ?: 0

        val beforeCurrent = List(currentIndex) { index ->
            buildPlaybackMediaItem(songsToPlay[index], playlistId)
        }
        val afterStartIndex = currentIndex + 1
        val afterCurrent = List((songsToPlay.size - afterStartIndex).coerceAtLeast(0)) { offset ->
            buildPlaybackMediaItem(songsToPlay[afterStartIndex + offset], playlistId)
        }

        PreparedPlaybackQueueSegments(
            beforeCurrent = beforeCurrent,
            afterCurrent = afterCurrent,
            currentIndex = currentIndex
        )
    }

    private suspend fun attachPreparedQueueSegmentsIfCurrent(
        player: Player,
        startSongId: String,
        preparedSegments: PreparedPlaybackQueueSegments
    ) {
        if (player.currentMediaItem?.mediaId != startSongId) return
        if (player.mediaItemCount != 1) return
        if (player.getMediaItemAt(0).mediaId != startSongId) return

        val batchSize = 200

        if (preparedSegments.beforeCurrent.isNotEmpty()) {
            var insertedCount = 0
            while (insertedCount < preparedSegments.beforeCurrent.size) {
                val end = (insertedCount + batchSize).coerceAtMost(preparedSegments.beforeCurrent.size)
                val batch = preparedSegments.beforeCurrent.subList(insertedCount, end)
                player.addMediaItems(insertedCount, batch)
                insertedCount = end
                yield()
            }
        }

        if (preparedSegments.afterCurrent.isNotEmpty()) {
            var insertedCount = 0
            while (insertedCount < preparedSegments.afterCurrent.size) {
                val end = (insertedCount + batchSize).coerceAtMost(preparedSegments.afterCurrent.size)
                val batch = preparedSegments.afterCurrent.subList(insertedCount, end)
                player.addMediaItems(preparedSegments.beforeCurrent.size + 1 + insertedCount, batch)
                insertedCount = end
                yield()
            }
        }

        playbackStateHolder.updateStablePlayerState {
            it.copy(currentMediaItemIndex = preparedSegments.currentIndex)
        }
    }



    private suspend fun internalPlaySongs(requestToken: Long, songsToPlay: List<Song>, startSong: Song, queueName: String = "None", playlistId: String? = null) {
        if (songsToPlay.isEmpty()) {
            clearPreparingSongIfMatching()
            return
        }
        val effectiveStartSong = songsToPlay.firstOrNull { it.id == startSong.id } ?: songsToPlay.first()

        if (playlistId != null && queueName != "None") {
            appShortcutManager.updateLastPlaylistShortcut(playlistId, queueName)
        }

        beginPreparingSong(effectiveStartSong)
        playbackStateHolder.resetCurrentPosition(0L)
        _playerUiState.update {
            it.copy(
                currentPlaybackQueue = songsToPlay.toPlaybackQueue(),
                currentQueueSourceName = queueName
            )
        }
        playbackStateHolder.updateStablePlayerState {
            if (it.currentSong?.id == effectiveStartSong.id) {
                it.copy(
                    currentSong = effectiveStartSong,
                    currentMediaItemIndex = 0,
                    totalDuration = 0L,
                    isPlaying = true,
                    playWhenReady = true,
                )
            } else {
                it.copy(
                    currentSong = effectiveStartSong,
                    currentMediaItemIndex = 0,
                    totalDuration = 0L,
                    isPlaying = true,
                    playWhenReady = true,
                    lyrics = null,
                    isLoadingLyrics = true
                )
            }
        }
        maybeRestoreMissingArtwork(effectiveStartSong)
        _isSheetVisible.value = true

        val startMediaItem = buildResolvedPlaybackMediaItem(effectiveStartSong, playlistId)
        throwIfDirectPlaybackRequestIsStale(requestToken)

        val playSongsAction = {
            dualPlayerEngine.cancelNext()
            val enginePlayer = dualPlayerEngine.masterPlayer

            enginePlayer.setMediaItem(startMediaItem, 0L)
            enginePlayer.prepare()
            enginePlayer.play()
            _playerUiState.update { it.copy(isLoadingInitialSongs = false) }

            if (songsToPlay.size > 1) {
                pendingQueueSegmentsJob?.cancel()
                pendingQueueSegmentsJob = viewModelScope.launch {
                    val preparedSegments = preparePlaybackQueueSegments(
                        songsToPlay = songsToPlay,
                        startSongId = effectiveStartSong.id,
                        playlistId = playlistId
                    )
                    withContext(Dispatchers.Main.immediate) {
                        attachPreparedQueueSegmentsIfCurrent(
                            player = dualPlayerEngine.masterPlayer,
                            startSongId = effectiveStartSong.id,
                            preparedSegments = preparedSegments
                        )
                    }
                }
            }
        }

        if (mediaController == null) {
            Timber.w("MediaController not available. Queuing playback action.")
            pendingPlaybackAction = playSongsAction
        } else {
            playSongsAction()
        }
    }

    private suspend fun buildResolvedPlaybackMediaItem(
        song: Song,
        playlistId: String? = null,
    ): MediaItem {
        val mediaItem = buildPlaybackMediaItem(song, playlistId)
        return dualPlayerEngine.resolveMediaItem(mediaItem)
    }


    private fun loadAndPlaySong(song: Song) {
        cancelPendingFullQueuePlayback()
        beginPreparingSong(song)
        playbackStateHolder.updateStablePlayerState {
            if (it.currentSong?.id == song.id) {
                it.copy(
                    currentSong = song,
                    isPlaying = true,
                    playWhenReady = true
                )
            } else {
                it.copy(
                    currentSong = song,
                    isPlaying = true,
                    playWhenReady = true,
                    lyrics = null,
                    isLoadingLyrics = true
                )
            }
        }
        maybeRestoreMissingArtwork(song)
        _isSheetVisible.value = true

        val controller = mediaController
        if (controller == null) {
            pendingPlaybackAction = {
                loadAndPlaySong(song)
            }
            return
        }

        viewModelScope.launch {
            val requestToken = directPlaybackToken
            val mediaItem = buildResolvedPlaybackMediaItem(song)
            throwIfDirectPlaybackRequestIsStale(requestToken)
            if (controller.currentMediaItem?.mediaId == song.id) {
                if (!controller.isPlaying) controller.play()
            } else {
                controller.setMediaItem(mediaItem)
                controller.prepare()
                controller.play()
            }
        }
    }

    private fun syncShuffleStateWithSession(enabled: Boolean) {
        val controller = mediaController ?: return
        val args = Bundle().apply {
            putBoolean(MusicNotificationProvider.EXTRA_SHUFFLE_ENABLED, enabled)
        }
        controller.sendCustomCommand(
            SessionCommand(MusicNotificationProvider.CUSTOM_COMMAND_SET_SHUFFLE_STATE, Bundle()),
            args
        )
    }

    fun toggleShuffle(currentSongOverride: Song? = null) {
        cancelPendingFullQueuePlayback()
        val currentQueue = _playerUiState.value.currentPlaybackQueue.toList()
        val currentSong = currentSongOverride
            ?: playbackStateHolder.stablePlayerState.value.currentSong
            ?: mediaController?.currentMediaItem?.let { resolveSongFromMediaItem(it) }
            ?: currentQueue.firstOrNull()

        playbackStateHolder.toggleShuffle(
            currentSongs = currentQueue,
            currentSong = currentSong,
            updateQueueCallback = { newQueue ->
                _playerUiState.update { it.copy(currentPlaybackQueue = newQueue.toPlaybackQueue()) }
            }
        )
    }

    fun cycleRepeatMode() {
        playbackStateHolder.cycleRepeatMode()
    }

    private suspend fun setFavoriteStatusEverywhere(songId: String, isFavorite: Boolean) {
        musicRepository.setFavoriteStatus(songId, isFavorite)
    }

    private val _neteaseLikeBusyIds = MutableStateFlow<Set<String>>(emptySet())
    val neteaseLikeBusyIds: StateFlow<Set<String>> = _neteaseLikeBusyIds.asStateFlow()

    private fun showFavoriteToast(message: String) {
        android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_SHORT).show()
    }

    private suspend fun setNeteaseSongLike(trackId: String, like: Boolean): Boolean {
        if (trackId in _neteaseLikeBusyIds.value) return false
        _neteaseLikeBusyIds.value = _neteaseLikeBusyIds.value + trackId
        try {
            return lxMusicRepository.neteaseSetSongLike(trackId, like).also { ok ->
                if (!ok) {
                    showFavoriteToast(if (like) "喜欢失败，请稍后重试" else "取消喜欢失败，请稍后重试")
                }
            }
        } finally {
            _neteaseLikeBusyIds.value = _neteaseLikeBusyIds.value - trackId
        }
    }

    private suspend fun setPlatformSongLike(song: Song, like: Boolean): Boolean {
        if (!lxMusicRepository.accountWritesEnabled) return false
        val trackId = song.lxMusicSongMid ?: return false
        if (trackId in _neteaseLikeBusyIds.value) return true
        _neteaseLikeBusyIds.value = _neteaseLikeBusyIds.value + trackId
        try {
            val ok = when (song.lxMusicSource) {
                "tx" -> lxMusicRepository.txSetSongLike(trackId, like)
                "kg" -> lxMusicRepository.kgSetSongLike(
                    songmid = trackId,
                    hash = song.lxMusicHash,
                    name = song.title,
                    singer = song.artist,
                    albumId = song.lxMusicExtraFields["albumId"],
                    mixSongId = song.lxMusicExtraFields["mixSongId"],
                    like = like,
                )
                "kw" -> lxMusicRepository.kwSetSongLike(trackId, like)
                else -> false
            }
            if (!ok) {
                showFavoriteToast(if (like) "喜欢失败，请稍后重试" else "取消喜欢失败，请稍后重试")
            }
            return ok
        } finally {
            _neteaseLikeBusyIds.value = _neteaseLikeBusyIds.value - trackId
        }
    }

    fun toggleFavorite() {
        val currentSong = playbackStateHolder.stablePlayerState.value.currentSong ?: return
        toggleFavoriteByOrigin(currentSong)
    }

    fun toggleFavoriteForQueue(song: Song, removing: Boolean = false) {
        toggleFavoriteByOrigin(song, removing)
    }

    private fun toggleFavoriteByOrigin(song: Song, removing: Boolean = false) {
        val origin = _playbackOrigin.value
        when {
            origin == PlaybackOrigin.LOCAL -> viewModelScope.launch {
                val favoriteSongId = resolveFavoriteSongId(song) ?: return@launch
                val currentlyFavorite = favoriteSongIds.value.contains(favoriteSongId)
                val targetFavoriteState = if (removing) false else !currentlyFavorite
                setFavoriteStatusEverywhere(favoriteSongId, targetFavoriteState)
            }
            else -> toggleOnlineSongFavorite(song, removing)
        }
    }

    fun togglePlatformFavorite(song: Song) {
        toggleOnlineSongFavorite(song, removing = false)
    }

    private fun toggleOnlineSongFavorite(song: Song, removing: Boolean) {
        when {
            song.lxMusicSource == "wy" -> {
                if (!neteaseCookieStore.hasCookie()) {
                    showFavoriteToast("登录网易云后可同步喜欢")
                    return
                }
                val trackId = song.lxMusicSongMid ?: return
                viewModelScope.launch {
                    val liked = lxMusicRepository.neteaseLikedSongIds.value.contains(trackId)
                    setNeteaseSongLike(trackId, if (removing) false else !liked)
                }
            }
            song.lxMusicSource == "tx" -> {
                if (!tencentCookieStore.hasCookie()) {
                    showFavoriteToast("登录 QQ 音乐后可同步喜欢")
                    return
                }
                showFavoriteToast("QQ音乐暂不支持喜欢，敬请期待")
            }
            song.lxMusicSource == "kg" -> {
                if (!kugouCookieStore.hasAppLogin()) {
                    showFavoriteToast("登录酷狗音乐后可同步喜欢")
                    return
                }
                viewModelScope.launch {
                    val set = lxMusicRepository.kgLikedSongIds.value
                    val liked = (song.lxMusicHash?.let { set.contains(it) } ?: false) ||
                        (song.lxMusicSongMid?.let { set.contains(it) } ?: false)
                    setPlatformSongLike(song, if (removing) false else !liked)
                }
            }
            song.lxMusicSource == "kw" -> {
                if (!kuwoCookieStore.hasCookie()) {
                    showFavoriteToast("登录酷我音乐后可同步喜欢")
                    return
                }
                val trackId = song.lxMusicSongMid ?: return
                viewModelScope.launch {
                    val liked = lxMusicRepository.kwLikedSongIds.value.contains(trackId)
                    setPlatformSongLike(song, if (removing) false else !liked)
                }
            }
            else -> showFavoriteToast("该平台暂不支持喜欢，敬请期待")
        }
    }

    fun toggleFavoriteSpecificSong(song: Song, removing: Boolean = false) {
        viewModelScope.launch {
            val favoriteSongId = resolveFavoriteSongId(song) ?: return@launch
            val currentlyFavorite = favoriteSongIds.value.contains(favoriteSongId)
            val targetFavoriteState = if (removing) false else !currentlyFavorite
            setFavoriteStatusEverywhere(favoriteSongId, targetFavoriteState)
        }
    }

    private suspend fun resolveFavoriteSongId(song: Song?): String? {
        song ?: return null
        if (song.id.toLongOrNull() != null) {
            return song.id
        }

        val contentUriCandidates = buildList {
            if (song.id.startsWith(EXTERNAL_SONG_ID_PREFIX)) {
                add(song.id.removePrefix(EXTERNAL_SONG_ID_PREFIX))
            }
            add(song.contentUriString)
        }.filter { it.isNotBlank() }.distinct()

        for (candidate in contentUriCandidates) {
            musicRepository.getSongIdByContentUri(candidate)?.let { return it.toString() }
            parseMediaStoreAudioId(candidate)?.let { return it.toString() }
        }

        val pathCandidates = buildList {
            add(song.path)
            contentUriCandidates.forEach { candidate ->
                parseFileUriPath(candidate)?.let(::add)
            }
        }.filter { it.isNotBlank() }.distinct()

        for (candidate in pathCandidates) {
            musicRepository.getSongByPath(candidate)?.id?.takeIf { it.toLongOrNull() != null }?.let {
                return it
            }
        }

        return null
    }

    private fun parseMediaStoreAudioId(uriString: String): Long? {
        val normalizedUri = uriString.substringBefore('?').substringBefore('#')
        if (
            !normalizedUri.startsWith("content://media/", ignoreCase = true) ||
            !normalizedUri.contains("/audio/media/", ignoreCase = true)
        ) {
            return null
        }

        return normalizedUri.substringAfterLast('/').toLongOrNull()?.takeIf { it > 0L }
    }

    private fun parseFileUriPath(uriString: String): String? {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return null
        return uri.takeIf { it.scheme == "file" }?.path?.takeIf { it.isNotBlank() }
    }

    fun queueSongFromSwipe(song: Song) {
        when (swipeToQueueAction.value) {
            SwipeToQueueAction.OFF -> return
            SwipeToQueueAction.ADD_TO_QUEUE -> {
                addSongToQueue(song)
                sendToast(context.getString(R.string.toast_added_to_queue))
            }
            SwipeToQueueAction.PLAY_NEXT -> {
                addSongNextToQueue(song)
                sendToast(context.getString(R.string.toast_playing_next))
            }
        }
    }

    fun addSongToQueue(song: Song) {
        mediaController?.let { controller ->
            val mediaItem = buildPlaybackMediaItem(song)
            controller.addMediaItem(mediaItem)
        }
    }

    fun addSongNextToQueue(song: Song) {
        mediaController?.let { controller ->
            val mediaItem = buildPlaybackMediaItem(song)

            val insertionIndex = if (controller.currentMediaItemIndex != C.INDEX_UNSET) {
                (controller.currentMediaItemIndex + 1).coerceAtMost(controller.mediaItemCount)
            } else {
                controller.mediaItemCount
            }

            controller.addMediaItem(insertionIndex, mediaItem)
        }
    }

    private fun buildPlaybackMediaItem(song: Song, playlistId: String? = null): MediaItem {
        saveLxExtraFields(song)
        val baseItem = MediaItemBuilder.build(song)
        if (playlistId == null) {
            return baseItem
        }

        val mergedExtras = Bundle(baseItem.mediaMetadata.extras ?: Bundle()).apply {
            putString("playlistId", playlistId)
        }

        return baseItem.buildUpon()
            .setMediaMetadata(
                baseItem.mediaMetadata.buildUpon()
                    .setExtras(mergedExtras)
                    .build()
            )
            .build()
    }

    private val lxExtraFieldsPrefs by lazy {
        context.getSharedPreferences("lx_extra_fields_store", Context.MODE_PRIVATE)
    }

    private fun loadPlaybackOrigin(): PlaybackOrigin {
        val name = context.getSharedPreferences("player_state", Context.MODE_PRIVATE)
            .getString("playback_origin", PlaybackOrigin.LOCAL.name)
        return runCatching { PlaybackOrigin.valueOf(name ?: PlaybackOrigin.LOCAL.name) }
            .getOrDefault(PlaybackOrigin.LOCAL)
    }

    private fun savePlaybackOrigin(origin: PlaybackOrigin) {
        context.getSharedPreferences("player_state", Context.MODE_PRIVATE)
            .edit().putString("playback_origin", origin.name).apply()
    }

    private fun saveLxExtraFields(song: Song) {
        if (song.lxMusicSource == null || song.lxMusicExtraFields.isEmpty()) return
        runCatching {
            lxExtraFieldsPrefs.edit()
                .putString(song.id, org.json.JSONObject(song.lxMusicExtraFields as Map<*, *>).toString())
                .apply()
        }
    }

    private fun loadLxExtraFields(songId: String): Map<String, String> {
        val json = lxExtraFieldsPrefs.getString(songId, null) ?: return emptyMap()
        return runCatching {
            val obj = org.json.JSONObject(json)
            obj.keys().asSequence().associateWith { key -> obj.optString(key, "") }
        }.getOrDefault(emptyMap())
    }

    /**
     * Plays all selected songs, preserving their selection order.
     * Clears selection after starting playback.
     */
    fun playSelectedSongs(songs: List<Song>) {
        if (songs.isEmpty()) return
        playSongs(songs, songs.first(), "Selected Songs")
        multiSelectionStateHolder.clearSelection()
    }

    /**
     * Adds all selected songs to the end of the queue.
     * Clears selection after adding.
     */
    fun addSelectedToQueue(songs: List<Song>) {
        songs.forEach { addSongToQueue(it) }
        viewModelScope.launch {
            val n = songs.size
            _toastEvents.emit(
                context.resources.getQuantityString(R.plurals.n_songs_added_to_queue, n, n),
            )
        }
        multiSelectionStateHolder.clearSelection()
    }

    /**
     * Adds all selected songs to play next, preserving selection order.
     * Songs are inserted in reverse order so they play in the correct sequence.
     * Clears selection after adding.
     */
    fun addSelectedAsNext(songs: List<Song>) {
        songs.reversed().forEach { addSongNextToQueue(it) }
        viewModelScope.launch {
            val n = songs.size
            _toastEvents.emit(
                context.resources.getQuantityString(R.plurals.n_songs_will_play_next, n, n),
            )
        }
        multiSelectionStateHolder.clearSelection()
    }

    fun playSelectedAlbums(albums: List<Album>) {
        if (albums.isEmpty()) return
        viewModelScope.launch {
            try {
                val resolvedSelection = resolveSelectedAlbumSongs(albums)
                if (resolvedSelection.songs.isEmpty()) {
                    _toastEvents.emit(context.getString(R.string.player_no_playable_songs_in_albums))
                    return@launch
                }

                val queueName = if (resolvedSelection.albums.size == 1) {
                    resolvedSelection.albums.first().title
                } else {
                    context.getString(R.string.player_queue_name_selected_albums)
                }

                playSongs(resolvedSelection.songs, resolvedSelection.songs.first(), queueName, null)
                _isSheetVisible.value = true

                if (resolvedSelection.wasTrimmed) {
                    _toastEvents.emit(
                        context.getString(R.string.player_only_first_n_albums_queued, MAX_ALBUM_BATCH_SELECTION),
                    )
                } else {
                    _toastEvents.emit(
                        context.getString(
                            R.string.player_albums_queued_format,
                            resolvedSelection.albums.size,
                            resolvedSelection.songs.size,
                        ),
                    )
                }
            } catch (e: Exception) {
                Timber.tag("PlayerViewModel").e(e, "Error playing selected albums")
                _toastEvents.emit(context.getString(R.string.player_could_not_queue_albums))
            }
        }
    }

    fun addSelectedAlbumsAsNext(albums: List<Album>) {
        if (albums.isEmpty()) return

        viewModelScope.launch {
            try {
                val resolvedSelection = resolveSelectedAlbumSongs(albums)
                if (resolvedSelection.songs.isEmpty()) {
                    _toastEvents.emit(context.getString(R.string.player_no_playable_songs_in_albums))
                    return@launch
                }

                resolvedSelection.songs
                    .asReversed()
                    .forEach(::addSongNextToQueue)

                if (resolvedSelection.wasTrimmed) {
                    _toastEvents.emit(context.getString(R.string.player_only_first_n_albums_next, MAX_ALBUM_BATCH_SELECTION))
                } else {
                    _toastEvents.emit(context.getString(R.string.player_albums_will_play_next_format, resolvedSelection.albums.size))
                }
            } catch (e: Exception) {
                Timber.tag("PlayerViewModel").e(e, "Error adding selected albums as next")
                _toastEvents.emit(context.getString(R.string.player_could_not_add_albums_next))
            }
        }
    }

    fun addSelectedAlbumsToQueue(albums: List<Album>) {
        if (albums.isEmpty()) return

        viewModelScope.launch {
            try {
                val resolvedSelection = resolveSelectedAlbumSongs(albums)
                if (resolvedSelection.songs.isEmpty()) {
                    _toastEvents.emit(context.getString(R.string.player_no_playable_songs_in_albums))
                    return@launch
                }

                resolvedSelection.songs.forEach(::addSongToQueue)

                if (resolvedSelection.wasTrimmed) {
                    _toastEvents.emit(context.getString(R.string.player_only_first_n_albums_added_queue, MAX_ALBUM_BATCH_SELECTION))
                } else {
                    _toastEvents.emit(context.getString(R.string.player_albums_added_to_queue_format, resolvedSelection.albums.size))
                }
            } catch (e: Exception) {
                Timber.tag("PlayerViewModel").e(e, "Error adding selected albums to queue")
                _toastEvents.emit(context.getString(R.string.player_could_not_add_albums_queue))
            }
        }
    }

    /**
     * Adds all selected songs to favorites.
     * Clears selection after liking.
     */
    fun likeSelectedSongs(songs: List<Song>) {
        viewModelScope.launch {
            val favIds = favoriteSongIds.value.toMutableSet()
            var likedCount = 0
            songs.forEach { song ->
                if (!favIds.contains(song.id)) {
                    setFavoriteStatusEverywhere(song.id, true)
                    favIds.add(song.id)
                    likedCount++
                }
            }
            if (likedCount > 0) {
                _toastEvents.emit(
                    context.resources.getQuantityString(R.plurals.n_songs_added_to_favorites, likedCount, likedCount),
                )
            } else {
                _toastEvents.emit(context.getString(R.string.player_all_songs_already_in_favorites))
            }
            multiSelectionStateHolder.clearSelection()
        }
    }

    /**
     * Removes all selected songs from favorites.
     * Clears selection after unliking.
     */
    fun unlikeSelectedSongs(songs: List<Song>) {
        viewModelScope.launch {
            val favIds = favoriteSongIds.value.toMutableSet()
            var unlikedCount = 0
            songs.forEach { song ->
                if (favIds.contains(song.id)) {
                    setFavoriteStatusEverywhere(song.id, false)
                    favIds.remove(song.id)
                    unlikedCount++
                }
            }
            if (unlikedCount > 0) {
                _toastEvents.emit(
                    context.resources.getQuantityString(
                        R.plurals.n_songs_removed_from_favorites,
                        unlikedCount,
                        unlikedCount,
                    ),
                )
            } else {
                _toastEvents.emit(context.getString(R.string.player_no_songs_were_in_favorites))
            }
            multiSelectionStateHolder.clearSelection()
        }
    }

    fun shareSelectedSongs(songs: List<Song>) {
        val links = songs.mapNotNull {
            com.minoppol.music.data.lxmusic.LxSongMapper.webSongUrl(it)
        }
        if (links.isNotEmpty()) {
            val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
            clipboard?.setPrimaryClip(
                android.content.ClipData.newPlainText("lx_song_links", links.joinToString(",")),
            )
            val skipped = songs.size - links.size
            viewModelScope.launch {
                _toastEvents.emit(
                    if (skipped == 0) "已复制 ${links.size} 首歌曲的分享链接"
                    else "已复制 ${links.size} 首云端歌曲链接（$skipped 首本地歌曲无链接，未包含）",
                )
            }
            multiSelectionStateHolder.clearSelection()
            return
        }
        viewModelScope.launch {
            _toastEvents.emit(context.getString(R.string.player_creating_zip))

            val result = ZipShareHelper.createAndShareZip(context, songs)

            result.onSuccess {
                multiSelectionStateHolder.clearSelection()
            }.onFailure { error ->
                _toastEvents.emit(
                    context.getString(R.string.player_share_zip_failed_format, error.localizedMessage ?: ""),
                )
                Timber.tag("PlayerViewModel").e(error, "Failed to share selection as zip")
            }
        }
    }

    private suspend fun resolveSelectedAlbumSongs(albums: List<Album>): ResolvedAlbumSelection {
        val albumsToProcess = albums.take(MAX_ALBUM_BATCH_SELECTION)
        val wasTrimmed = albums.size > albumsToProcess.size

        val songs = withContext(Dispatchers.IO) {
            buildList {
                albumsToProcess.forEach { album ->
                    val albumSongs = musicRepository.getSongsForAlbum(album.id).first()
                    if (albumSongs.isNotEmpty()) {
                        addAll(sortSongsForAlbumSelection(albumSongs))
                    }
                }
            }
        }

        return ResolvedAlbumSelection(
            albums = albumsToProcess,
            songs = songs,
            wasTrimmed = wasTrimmed
        )
    }

    /** Resolves whole albums to the currently visible songs consumed by the batch-action sheet. */
    suspend fun resolveAlbumSongsForBatchActions(albums: List<Album>): List<Song> {
        if (albums.isEmpty()) return emptyList()
        val visibleSongIds = currentLibrarySelectionSongIds()
        return withContext(Dispatchers.IO) {
            flattenDistinctGroups(
                groups = albums.map { album ->
                    sortSongsForAlbumSelection(musicRepository.getSongsForAlbum(album.id).first())
                        .filter { it.id in visibleSongIds }
                },
                keyOf = Song::id
            )
        }
    }

    /**
     * Resolves whole artists to songs and removes overlaps from multi-artist tracks so delete,
     * edit, queue and playlist actions are each applied once per file.
     */
    suspend fun resolveArtistSongsForBatchActions(artists: List<Artist>): List<Song> {
        if (artists.isEmpty()) return emptyList()
        val visibleSongIds = currentLibrarySelectionSongIds()
        return withContext(Dispatchers.IO) {
            flattenDistinctGroups(
                groups = artists.map { artist ->
                    musicRepository.getSongsForArtist(artist.id).first()
                        .filter { it.id in visibleSongIds }
                },
                keyOf = Song::id
            )
        }
    }

    private suspend fun currentLibrarySelectionSongIds(): Set<String> {
        val state = playerUiState.value
        return musicRepository.getSongIdsSorted(
            sortOption = state.currentSongSortOption,
            storageFilter = currentEffectiveLibraryStorageFilter(state),
        ).mapTo(hashSetOf()) { it.toString() }
    }

    private fun sortSongsForAlbumSelection(songs: List<Song>): List<Song> {
        return songs.sortedWith(
            compareBy<Song> { it.discNumber ?: 1 }
                .thenBy { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE }
                .thenBy { cjkSortKey(it.title) }
        )
    }

    /**
     * Deletes all selected songs from device with confirmation.
     * Shows a single confirmation dialog for all songs.
     */
    private var pendingBatchDeleteSongs: List<Song>? = null
    private var pendingBatchDeleteSkippedCount: Int = 0
    private var pendingBatchDeleteOnComplete: (() -> Unit)? = null

    fun deleteSelectedFromDevice(activity: Activity, songs: List<Song>, onComplete: () -> Unit) {
        viewModelScope.launch {
            val currentSongId = playbackStateHolder.stablePlayerState.value.currentSong?.id
            val deletableSongs = songs.filter { it.id != currentSongId }

            if (deletableSongs.isEmpty()) {
                _toastEvents.emit(context.getString(R.string.player_cannot_delete_currently_playing))
                return@launch
            }

            val skippedCount = songs.size - deletableSongs.size

            val lxSongs = deletableSongs.filter { it.contentUriString.startsWith("lxmusic://") }
            val fileSongs = deletableSongs.filter { !it.contentUriString.startsWith("lxmusic://") }
            var lxRemoved = 0
            var lxConverted = 0
            val convertedSongIds = mutableSetOf<String>()
            val songsToRemove = mutableListOf<Song>()

            lxSongs.forEach { song ->
                val localUri = cloudOfflineRepository.resolveLocalUri(song.contentUriString)
                if (localUri != null) {
                    val converted = musicRepository.convertLxSongToLocal(
                        song.id.toLong(), localUri.toString()
                    )
                    if (converted) {
                        convertedSongIds.add(song.id)
                        lxConverted++
                        return@forEach
                    }
                }
                songsToRemove.add(song)
            }

            if (songsToRemove.isNotEmpty()) {
                val removeIds = songsToRemove.map { it.id }.toSet()
                songsToRemove.forEach { toggleFavoriteSpecificSong(it, true) }
                songRemovalStateHolder.removeSongsFromLibrary(songsToRemove)
                removeFromMediaControllerQueue(removeIds + convertedSongIds)
                _playerUiState.update { currentState ->
                    currentState.copy(
                        currentPlaybackQueue = currentState.currentPlaybackQueue.removeSongsByIds(removeIds),
                        currentQueueSourceName = ""
                    )
                }
                _isSheetVisible.value = false
                songsToRemove.forEach { song ->
                    com.minoppol.music.data.lxmusic.LxSongMapper.parseContentUri(song.contentUriString)?.let { (source, songmid) ->
                        viewModelScope.launch { userPreferencesRepository.removeFromLxMusicPlayHistory(source, songmid) }
                    }
                }
                lxRemoved = songsToRemove.size
            } else if (convertedSongIds.isNotEmpty()) {
                removeFromMediaControllerQueue(convertedSongIds)
            }
            if (lxSongs.isNotEmpty()) {
                multiSelectionStateHolder.removeSongs(lxSongs.map { it.id }.toSet())
            }

            if (fileSongs.isEmpty()) {
                when {
                    lxConverted > 0 ->
                        _toastEvents.emit(context.getString(R.string.lx_msg_online_removed_local_restored))
                    lxRemoved > 0 ->
                        _toastEvents.emit(
                            context.resources.getQuantityString(R.plurals.n_files_deleted, lxRemoved, lxRemoved),
                        )
                }
                onComplete()
                return@launch
            }

            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                val deleteRequests = withContext(Dispatchers.IO) {
                    fileSongs.mapNotNull { song ->
                        com.minoppol.music.utils.MediaStorePermissionHelper
                            .resolveDeleteRequestUri(
                                context = activity,
                                songId = song.id.toLongOrNull(),
                                contentUriString = song.contentUriString,
                                filePath = song.path,
                            )?.let { uri -> song to uri }
                    }
                }
                if (deleteRequests.size == fileSongs.size) {
                    val uris = deleteRequests.map { it.second }.distinctBy { it.toString() }
                    val deleteRequest = com.minoppol.music.utils.MediaStorePermissionHelper
                        .createDeleteRequest(activity, uris)
                    if (deleteRequest != null) {
                        val acceptedUriStrings = deleteRequest.acceptedUris
                            .mapTo(mutableSetOf()) { it.toString() }
                        val acceptedSongs = deleteRequests
                            .filter { (_, uri) -> uri.toString() in acceptedUriStrings }
                            .map { it.first }
                        val invalidRequestCount = deletableSongs.size - acceptedSongs.size

                        pendingBatchDeleteSongs = acceptedSongs
                        pendingBatchDeleteSkippedCount = skippedCount + invalidRequestCount
                        pendingBatchDeleteOnComplete = onComplete
                        _deletePermissionRequest.emit(deleteRequest.intentSender)
                        return@launch
                    }
                }
            }

            val confirmed = showMultiDeleteConfirmation(activity, fileSongs.size)
            if (!confirmed) {
                onComplete()
                return@launch
            }

            var successCount = lxRemoved
            fileSongs.forEach { song ->
                val success = metadataEditStateHolder.deleteSong(song)
                if (success) {
                    removeFromMediaControllerQueue(song.id)
                    removeSong(song)
                    successCount++
                }
            }

            when {
                successCount == deletableSongs.size && skippedCount == 0 ->
                    _toastEvents.emit(
                        context.resources.getQuantityString(R.plurals.n_files_deleted, successCount, successCount),
                    )
                successCount == deletableSongs.size && skippedCount > 0 ->
                    _toastEvents.emit(
                        context.getString(
                            R.string.player_batch_delete_files_deleted_skipped_format,
                            successCount,
                            skippedCount,
                        ),
                    )
                successCount > 0 ->
                    _toastEvents.emit(
                        context.getString(
                            R.string.player_batch_delete_partial_format,
                            successCount,
                            deletableSongs.size,
                        ),
                    )
                else ->
                    _toastEvents.emit(context.getString(R.string.player_delete_files_failed))
            }

            multiSelectionStateHolder.clearSelection()
            onComplete()
        }
    }

    private suspend fun showMultiDeleteConfirmation(activity: Activity, count: Int): Boolean {
        return withContext(Dispatchers.Main) {
            try {
                if (activity.isFinishing || activity.isDestroyed) {
                    return@withContext false
                }

                val userChoice = CompletableDeferred<Boolean>()

                val dialog = MaterialAlertDialogBuilder(activity)
                    .setTitle(
                        context.resources.getQuantityString(
                            R.plurals.delete_songs_confirmation_title,
                            count,
                            count,
                        ),
                    )
                    .setMessage(context.getString(R.string.delete_songs_permanent_message))
                    .setPositiveButton(context.getString(R.string.delete_action)) { _, _ ->
                        userChoice.complete(true)
                    }
                    .setNegativeButton(context.getString(R.string.cancel)) { _, _ ->
                        userChoice.complete(false)
                    }
                    .setOnCancelListener {
                        userChoice.complete(false)
                    }
                    .setCancelable(true)
                    .create()

                dialog.show()
                userChoice.await()
            } catch (e: Exception) {
                false
            }
        }
    }

    fun deleteFromDevice(activity: Activity, song: Song, onResult: (Boolean) -> Unit = {}){
        viewModelScope.launch {
            if (playbackStateHolder.stablePlayerState.value.currentSong?.id == song.id) {
                _toastEvents.emit(context.getString(R.string.player_cannot_delete_currently_playing))
                onResult(false)
                return@launch
            }

            if (song.contentUriString.startsWith("lxmusic://")) {
                val localUri = cloudOfflineRepository.resolveLocalUri(song.contentUriString)
                if (localUri != null) {
                    val converted = musicRepository.convertLxSongToLocal(
                        song.id.toLong(), localUri.toString()
                    )
                    if (converted) {
                        removeFromMediaControllerQueue(song.id)
                        _toastEvents.emit(context.getString(R.string.lx_msg_online_removed_local_restored))
                        onResult(true)
                        return@launch
                    }
                }
                songRemovalStateHolder.removeSongFromLibrary(song)
                removeFromMediaControllerQueue(song.id)
                removeSong(song)
                multiSelectionStateHolder.removeSongs(setOf(song.id))
                _toastEvents.emit(context.getString(R.string.player_file_deleted))
                onResult(true)
                return@launch
            }

            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                val intentSender = withContext(Dispatchers.IO) {
                    com.minoppol.music.utils.MediaStorePermissionHelper
                        .resolveDeleteRequestUri(
                            context = activity,
                            songId = song.id.toLongOrNull(),
                            contentUriString = song.contentUriString,
                            filePath = song.path,
                        )?.let { uri ->
                            com.minoppol.music.utils.MediaStorePermissionHelper
                                .createDeleteRequestIntentSender(activity, listOf(uri))
                        }
                }
                if (intentSender != null) {
                    pendingDeleteSong = song
                    pendingDeleteCallback = onResult
                    _deletePermissionRequest.emit(intentSender)
                    return@launch
                }
            }

            val userConfirmed = songRemovalStateHolder.showDeleteConfirmation(activity, song)
            if (!userConfirmed) {
                onResult(false)
                return@launch
            }

            val success = songRemovalStateHolder.deleteSongFile(song)
            if (success) {
                _toastEvents.emit(context.getString(R.string.player_file_deleted))
                removeFromMediaControllerQueue(song.id)
                removeSong(song)
                multiSelectionStateHolder.removeSongs(setOf(song.id))
                onResult(true)
            } else {
                _toastEvents.emit(context.getString(R.string.player_delete_file_not_found))
                onResult(false)
            }
        }
    }

    /** Called from the UI after the user approves or denies the MediaStore delete request. */
    fun onDeletePermissionResult(granted: Boolean) {
        val batchSongs = pendingBatchDeleteSongs
        if (batchSongs != null) {
            val skippedCount = pendingBatchDeleteSkippedCount
            val onComplete = pendingBatchDeleteOnComplete
            pendingBatchDeleteSongs = null
            pendingBatchDeleteSkippedCount = 0
            pendingBatchDeleteOnComplete = null
            viewModelScope.launch {
                if (granted) {
                    batchSongs.forEach { song ->
                        removeFromMediaControllerQueue(song.id)
                        removeSong(song)
                    }
                    val count = batchSongs.size
                    if (skippedCount > 0) {
                        _toastEvents.emit(
                            context.getString(
                                R.string.player_batch_delete_files_deleted_skipped_format,
                                count,
                                skippedCount,
                            ),
                        )
                    } else {
                        _toastEvents.emit(
                            context.resources.getQuantityString(R.plurals.n_files_deleted, count, count),
                        )
                    }
                } else {
                    _toastEvents.emit(context.getString(R.string.player_deletion_cancelled))
                }
                multiSelectionStateHolder.clearSelection()
                onComplete?.invoke()
            }
            return
        }

        val song = pendingDeleteSong ?: return
        val callback = pendingDeleteCallback
        pendingDeleteSong = null
        pendingDeleteCallback = null
        viewModelScope.launch {
            if (granted) {
                _toastEvents.emit(context.getString(R.string.player_file_deleted))
                removeFromMediaControllerQueue(song.id)
                removeSong(song)
                multiSelectionStateHolder.removeSongs(setOf(song.id))
                callback?.invoke(true)
            } else {
                callback?.invoke(false)
            }
        }
    }

    suspend fun removeSong(song: Song) {
        toggleFavoriteSpecificSong(song, true)
        playbackStateHolder.setCurrentPosition(0L)
        _playerUiState.update { currentState ->
            currentState.copy(
                currentPlaybackQueue = currentState.currentPlaybackQueue.removeSongById(song.id),
                currentQueueSourceName = ""
            )
        }
        _isSheetVisible.value = false
        songRemovalStateHolder.removeSongFromLibrary(song)
    }

    private fun removeFromMediaControllerQueue(songId: String) {
        removeFromMediaControllerQueue(setOf(songId))
    }

    private fun removeFromMediaControllerQueue(songIds: Set<String>) {
        if (songIds.isEmpty()) return
        val controller = mediaController ?: return

        try {
            val timeline = controller.currentTimeline
            val mediaItemCount = timeline.windowCount
            val indicesToRemove = mutableListOf<Int>()

            for (i in 0 until mediaItemCount) {
                val window = timeline.getWindow(i, Timeline.Window())
                if (window.mediaItem.mediaId in songIds) {
                    indicesToRemove.add(i)
                }
            }
            indicesToRemove.sortDescending()
            indicesToRemove.forEach { controller.removeMediaItem(it) }
        } catch (e: Exception) {
            Timber.tag("MediaController").e("Error removing from queue: ${e.message}")
        }
    }

    /**
     * Signal from the player sheet whether the slider-bearing UI is currently
     * rendered. Drives the position-ticker's resolution (250 ms vs 1 s).
     */
    fun setSliderUiMounted(mounted: Boolean) {
        playbackStateHolder.setSliderUiMounted(mounted)
    }

    fun playPause() {
        val controller = mediaController
        if (controller == null || !controller.isConnected) {
            playbackStateHolder.playPause()
            return
        }

        if (controller.isPlaying) {
            controller.pause()
        } else {
            if (controller.currentMediaItem == null) {
                val currentQueue = _playerUiState.value.currentPlaybackQueue
                val currentSong = playbackStateHolder.stablePlayerState.value.currentSong
                when {
                    currentQueue.isNotEmpty() && currentSong != null -> {
                        viewModelScope.launch {
                            val requestToken = beginDirectPlaybackRequest()
                            transitionSchedulerJob?.cancel()
                            internalPlaySongs(
                                requestToken,
                                currentQueue.toList(),
                                currentSong,
                                _playerUiState.value.currentQueueSourceName
                            )
                        }
                    }
                    currentSong != null -> loadAndPlaySong(currentSong)
                    else -> {
                        viewModelScope.launch {
                            val fallbackSong = musicRepository.getFirstPlayableSong()
                            if (fallbackSong != null) {
                                loadAndPlaySong(fallbackSong)
                            } else {
                                controller.play()
                            }
                        }
                    }
                }
            } else {
                if (controller.playbackState == Player.STATE_IDLE && controller.mediaItemCount > 0) {
                    playbackStateHolder.stablePlayerState.value.currentSong
                        ?.takeIf { !isLocalPlaybackSong(it) }
                        ?.let { beginPreparingSong(it) }
                    viewModelScope.launch {
                        controller.currentMediaItem?.let { dualPlayerEngine.resolveMediaItem(it) }
                        controller.prepare()
                        controller.play()
                    }
                } else {
                    controller.play()
                }
            }
        }
    }

    fun seekTo(position: Long) {
        playbackStateHolder.seekTo(position)
    }

    private val _qualitySwitchInFlight = MutableStateFlow(false)
    val qualitySwitchInFlight: StateFlow<Boolean> = _qualitySwitchInFlight.asStateFlow()

    private var qualityOverrideKey: Pair<String, String>? = null

    fun switchLxQuality(quality: String) {
        if (_qualitySwitchInFlight.value) return
        val song = playbackStateHolder.stablePlayerState.value.currentSong ?: return
        val source = song.lxMusicSource ?: return
        val songmid = song.lxMusicSongMid ?: return
        viewModelScope.launch {
            _qualitySwitchInFlight.value = true
            try {
                val positionMs = playbackStateHolder.currentPosition.value
                val currentQuality = currentLxQuality.value
                val lxSong = com.minoppol.music.data.lxmusic.LxSongMapper.toLxSong(song)
                val probe = if (lxSong == null) null else withContext(Dispatchers.IO) {
                    runCatching {
                        lxMusicRepository.probeBestUpgradableQuality(lxSong, quality, currentQuality)
                    }.getOrNull()
                }
                val probeQuality = probe?.quality
                if (probe == null) {
                    currentQuality?.let {
                        lxPlaybackQualityTracker.report(source, songmid, it, true)
                    }
                    sendToast(context.getString(R.string.player_quality_switch_unavailable))
                    return@launch
                }
                lxMusicRepository.applySongQualitySwitch(source, songmid, probeQuality ?: quality, probe)
                qualityOverrideKey = source to songmid
                replayCurrentSongPreservingQueue(
                    song,
                    if (positionMs > 1000L) positionMs else androidx.media3.common.C.TIME_UNSET,
                    probeQuality ?: quality,
                )
            } finally {
                _qualitySwitchInFlight.value = false
            }
        }
    }

    fun nextSong() {
        AdvancedPerformanceDiagnostics.recordEventIfEnabled(
            type = AdvancedPerformanceDiagnostics.EventTypes.PLAYBACK,
            name = "next_requested",
        )
        playbackStateHolder.nextSong()
    }

    fun previousSong() {
        AdvancedPerformanceDiagnostics.recordEventIfEnabled(
            type = AdvancedPerformanceDiagnostics.EventTypes.PLAYBACK,
            name = "previous_requested",
        )
        playbackStateHolder.previousSong()
    }

    fun forcePreviousSong() {
        playbackStateHolder.forcePreviousSong()
    }

    private fun startProgressUpdates() {
        playbackStateHolder.startProgressUpdates()
    }

    private fun stopProgressUpdates() {
        playbackStateHolder.stopProgressUpdates()
    }

    fun observeSongs(songIds: List<String>): Flow<List<Song>> {
        val dbFlow = musicRepository.getSongsByIds(songIds)
        val queueFlow = _playerUiState.map { it.currentPlaybackQueue }
        return combine(dbFlow, queueFlow) { dbSongs, queue ->
            val queueById = queue.associateBy { it.id }
            songIds.mapNotNull { id -> dbSongs.find { it.id == id } ?: queueById[id] }
        }
    }

    fun searchSongs(query: String): Flow<List<Song>> {
        return musicRepository.searchSongs(query)
    }

    suspend fun getSongs(songIds: List<String>) : List<Song>{
        return musicRepository.getSongsByIds(songIds).first()
    }

    fun sortSongs(sortOption: SortOption, persist: Boolean = true) {
        libraryStateHolder.sortSongs(sortOption, persist)
    }

    fun sortAlbums(sortOption: SortOption, persist: Boolean = true) {
        libraryStateHolder.sortAlbums(sortOption, persist)
    }

    fun sortArtists(sortOption: SortOption, persist: Boolean = true) {
        libraryStateHolder.sortArtists(sortOption, persist)
    }

    fun sortFavoriteSongs(sortOption: SortOption, persist: Boolean = true) {
        libraryStateHolder.sortFavoriteSongs(sortOption, persist)
    }

    fun sortFolders(sortOption: SortOption, persist: Boolean = true) {
        libraryStateHolder.sortFolders(sortOption, persist)
    }

    fun setFoldersPlaylistView(isPlaylistView: Boolean) {
        viewModelScope.launch {
            userPreferencesRepository.setFoldersPlaylistView(isPlaylistView)
            folderNavigationStateHolder.setFoldersPlaylistViewState(
                isPlaylistView = isPlaylistView,
                updateUiState = { mutation -> _playerUiState.update(mutation) }
            )
        }
    }

    fun setFoldersSource(source: FolderSource) {
        if (!ENABLE_FOLDERS_SOURCE_SWITCHING) return
        viewModelScope.launch {
            userPreferencesRepository.setFoldersSource(source)
        }
    }

    fun navigateToFolder(path: String) {
        folderNavigationStateHolder.navigateToFolder(
            path = path,
            getUiState = { _playerUiState.value },
            updateUiState = { mutation -> _playerUiState.update(mutation) },
            cachedSongsById = { libraryStateHolder.allSongsById.value },
            onFolderChanged = { folderPath ->
                folderNavigationStateHolder.hydrateCurrentFolderSongsIfNeeded(
                    scope = viewModelScope,
                    folderPath = folderPath,
                    getUiState = { _playerUiState.value },
                    updateUiState = { mutation -> _playerUiState.update(mutation) },
                    requiresHydration = { song -> song.requiresHydration() },
                    hydrateSongs = { songs -> hydrateSongsIfNeeded(songs) }
                )
            }
        )
    }

    fun navigateBackFolder() {
        folderNavigationStateHolder.navigateBackFolder(
            getUiState = { _playerUiState.value },
            updateUiState = { mutation -> _playerUiState.update(mutation) },
            cachedSongsById = { libraryStateHolder.allSongsById.value },
            onFolderChanged = { folderPath ->
                folderNavigationStateHolder.hydrateCurrentFolderSongsIfNeeded(
                    scope = viewModelScope,
                    folderPath = folderPath,
                    getUiState = { _playerUiState.value },
                    updateUiState = { mutation -> _playerUiState.update(mutation) },
                    requiresHydration = { song -> song.requiresHydration() },
                    hydrateSongs = { songs -> hydrateSongsIfNeeded(songs) }
                )
            }
        )
    }

    fun setAlbumsListView(isList: Boolean) {
        viewModelScope.launch {
            userPreferencesRepository.setAlbumsListView(isList)
        }
    }

    fun updateSearchFilter(filterType: SearchFilterType) {
        searchStateHolder.updateSearchFilter(filterType)
    }

    fun loadSearchHistory(limit: Int = 15) {
        searchStateHolder.loadSearchHistory(limit)
    }

    fun onSearchQuerySubmitted(query: String) {
        searchStateHolder.onSearchQuerySubmitted(query)
    }

    fun performSearch(query: String) {
        searchStateHolder.performSearch(query)
    }

    fun deleteSearchHistoryItem(query: String) {
        searchStateHolder.deleteSearchHistoryItem(query)
    }

    fun clearSearchHistory() {
        searchStateHolder.clearSearchHistory()
    }

    val onlineSearchMode = searchStateHolder.onlineSearchMode

    fun setOnlineSearchMode(enabled: Boolean) {
        searchStateHolder.setOnlineSearchMode(enabled)
    }

    fun clearQueueExceptCurrent() {
        mediaController?.let { controller ->
            val currentSongIndex = controller.currentMediaItemIndex
            if (currentSongIndex == C.INDEX_UNSET) return@let
            val indicesToRemove = (0 until controller.mediaItemCount)
                .filter { it != currentSongIndex }
                .sortedDescending()

            for (index in indicesToRemove) {
                controller.removeMediaItem(index)
            }
        }
    }


    override fun onCleared() {
        val controllerToRelease = mediaController
        mediaControllerPlaybackListener?.let { listener ->
            controllerToRelease?.removeListener(listener)
            mediaControllerPlaybackListener = null
        }
        playbackStateHolder.clearMediaController(controllerToRelease)
        controllerToRelease?.release()
        mediaController = null
        mediaControllerFuture.cancel(true)
        super.onCleared()
        stopProgressUpdates()
        playbackStateHolder.onCleared()
        listeningStatsTracker.onCleared()
        dailyMixStateHolder.onCleared()
        lyricsStateHolder.onCleared()
        themeStateHolder.onCleared()
        searchStateHolder.onCleared()
        libraryStateHolder.onCleared()
        sleepTimerStateHolder.onCleared()
        connectivityStateHolder.onCleared()
        queueUndoStateHolder.onCleared()
        playlistDismissUndoStateHolder.onCleared()
    }

    fun setSleepTimer(durationMinutes: Int) {
        sleepTimerStateHolder.setSleepTimer(durationMinutes)
    }

    fun playCounted(count: Int) {
        sleepTimerStateHolder.playCounted(count)
    }

    fun cancelCountedPlay() {
        sleepTimerStateHolder.cancelCountedPlay()
    }

    fun setEndOfTrackTimer(enable: Boolean) {
        val currentSongId = stablePlayerState.value.currentSong?.id
        sleepTimerStateHolder.setEndOfTrackTimer(enable, currentSongId)
    }

    fun cancelSleepTimer(overrideToastMessage: String? = null, suppressDefaultToast: Boolean = false) {
        sleepTimerStateHolder.cancelSleepTimer(overrideToastMessage, suppressDefaultToast)
    }

    fun dismissPlaylistAndShowUndo() {
        beginDirectPlaybackRequest()
        setMiniPlayerDismissing(false)
        playlistDismissUndoStateHolder.dismissPlaylistAndShowUndo(
            scope = viewModelScope,
            currentSong = playbackStateHolder.stablePlayerState.value.currentSong,
            queue = _playerUiState.value.currentPlaybackQueue,
            queueName = _playerUiState.value.currentQueueSourceName,
            position = playbackStateHolder.currentPosition.value,
            getUiState = { _playerUiState.value },
            updateUiState = { mutation -> _playerUiState.update(mutation) },
            disconnectRemoteIfNeeded = {},
            clearPlayback = {
                mediaController?.stop()
                mediaController?.clearMediaItems()
            },
            clearStablePlaybackState = {
                playbackStateHolder.updateStablePlayerState {
                    it.copy(
                        currentSong = null,
                        isPlaying = false,
                        playWhenReady = false,
                        totalDuration = 0L
                    )
                }
            },
            setCurrentPosition = { playbackStateHolder.setCurrentPosition(it) },
            setSheetVisible = { _isSheetVisible.value = it }
        )
    }

    fun hideDismissUndoBar() {
        playlistDismissUndoStateHolder.hideDismissUndoBar { mutation ->
            _playerUiState.update(mutation)
        }
    }

    fun undoDismissPlaylist() {
        setMiniPlayerDismissing(false)
        playlistDismissUndoStateHolder.undoDismissPlaylist(
            scope = viewModelScope,
            getUiState = { _playerUiState.value },
            updateUiState = { mutation -> _playerUiState.update(mutation) },
            playSongs = { songs, startSong, queueName ->
                playSongs(songs, startSong, queueName)
            },
            seekTo = { position -> mediaController?.seekTo(position) },
            setSheetVisible = { _isSheetVisible.value = it },
            setSheetCollapsed = { _sheetState.value = PlayerSheetState.COLLAPSED },
            emitToast = { message -> _toastEvents.emit(message) }
        )
    }

    fun getSongUrisForGenre(genreId: String): Flow<List<String>> {
        return musicRepository.getMusicByGenre(genreId).map { songs ->
            songs.take(4).mapNotNull { it.albumArtUriString?.takeIf { uri -> uri.isNotBlank() } }
        }
    }

    fun showSortingSheet() {
        libraryTabsStateHolder.showSortingSheet(_isSortingSheetVisible)
    }

    fun hideSortingSheet() {
        libraryTabsStateHolder.hideSortingSheet(_isSortingSheetVisible)
    }

    fun onLibraryTabSelected(tabIndex: Int) {
        libraryTabsStateHolder.onLibraryTabSelected(
            tabIndex = tabIndex,
            libraryTabs = libraryTabsFlow.value,
            loadedTabs = _loadedTabs,
            currentLibraryTabId = _currentLibraryTabId,
            saveLastTabIndex = { index -> userPreferencesRepository.saveLastLibraryTabIndex(index) },
            scope = viewModelScope,
            loadSongs = { loadSongsIfNeeded() },
            loadAlbums = { loadAlbumsIfNeeded() },
            loadArtists = { loadArtistsIfNeeded() },
            loadFolders = { loadFoldersFromRepository() }
        )
    }

    fun saveLibraryTabsOrder(tabs: List<String>) {
        viewModelScope.launch {
            val orderJson = Json.encodeToString(tabs)
            userPreferencesRepository.saveLibraryTabsOrder(orderJson)
        }
    }

    fun resetLibraryTabsOrder() {
        viewModelScope.launch {
            userPreferencesRepository.resetLibraryTabsOrder()
        }
    }

    fun selectSongForInfo(song: Song) {
        _selectedSongForInfo.value = song
        viewModelScope.launch {
            val hydrated = withContext(Dispatchers.IO) {
                musicRepository.getSong(song.id).first()
            } ?: return@launch
            if (_selectedSongForInfo.value?.id == song.id) {
                _selectedSongForInfo.value = hydrated
            }
        }
    }

    private fun loadLyricsForCurrentSong() {
        val currentSong = playbackStateHolder.stablePlayerState.value.currentSong ?: return
        lyricsStateHolder.loadLyricsForSong(currentSong, lyricsSourcePreference.value)
    }

    fun saveBatchMetadata(
        songs: List<Song>,
        title: String?,
        artist: String?,
        album: String?,
        albumArtist: String?,
        composer: String?,
        genre: String?,
        lyrics: String?,
        trackNumber: Int?,
        discNumber: Int?,
        replayGainTrackGainDb: String?,
        replayGainAlbumGainDb: String?,
        coverArtUpdate: CoverArtUpdate?
    ) {
        viewModelScope.launch {
            val localSongsNeedingPermission = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                songs.mapNotNull { song ->
                    song.id.toLongOrNull()?.takeIf { it > 0 }?.let { song to it }
                }
            } else {
                emptyList()
            }

            if (localSongsNeedingPermission.isNotEmpty()) {
                val uris = localSongsNeedingPermission.mapNotNull { (_, songId) ->
                    android.provider.MediaStore.Audio.Media.getContentUri(
                        android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY,
                        songId
                    )
                }

                if (uris.isNotEmpty()) {
                    val intentSender = com.minoppol.music.utils.MediaStorePermissionHelper
                        .createWriteRequestIntentSender(context, uris)

                    if (intentSender != null) {
                        pendingBatchMetadataEdit = PendingBatchMetadataEdit(
                            songs = songs,
                            title = title,
                            artist = artist,
                            album = album,
                            albumArtist = albumArtist,
                            composer = composer,
                            genre = genre,
                            lyrics = lyrics,
                            trackNumber = trackNumber,
                            discNumber = discNumber,
                            replayGainTrackGainDb = replayGainTrackGainDb,
                            replayGainAlbumGainDb = replayGainAlbumGainDb,
                            coverArtUpdate = coverArtUpdate
                        )
                        _writePermissionRequest.emit(intentSender)
                        return@launch
                    }
                }
            }

            performBatchMetadataEdit(
                songs, title, artist, album, albumArtist, composer, genre, lyrics,
                trackNumber, discNumber, replayGainTrackGainDb, replayGainAlbumGainDb, coverArtUpdate
            )
        }
    }

    private suspend fun performBatchMetadataEdit(
        songs: List<Song>,
        title: String?,
        artist: String?,
        album: String?,
        albumArtist: String?,
        composer: String?,
        genre: String?,
        lyrics: String?,
        trackNumber: Int?,
        discNumber: Int?,
        replayGainTrackGainDb: String?,
        replayGainAlbumGainDb: String?,
        coverArtUpdate: CoverArtUpdate?
    ) {
        var successCount = 0
        var failureCount = 0
        val previousAlbumArts = mutableSetOf<String?>()

        songs.forEach { song ->
            previousAlbumArts.add(song.albumArtUriString)

            val result = metadataEditStateHolder.saveMetadata(
                song = song,
                newTitle = title ?: song.title,
                newArtist = artist ?: song.displayArtist,
                newAlbum = album ?: song.album,
                newAlbumArtist = albumArtist ?: (song.albumArtist ?: ""),
                newComposer = composer ?: "",
                newGenre = genre ?: (song.genre ?: ""),
                newLyrics = lyrics ?: (song.lyrics ?: ""),
                newTrackNumber = trackNumber ?: song.trackNumber,
                newDiscNumber = discNumber ?: song.discNumber,
                newReplayGainTrackGainDb = replayGainTrackGainDb,
                newReplayGainAlbumGainDb = replayGainAlbumGainDb,
                coverArtUpdate = coverArtUpdate
            )

            if (result.success && result.updatedSong != null) {
                successCount++
                val updatedSong = result.updatedSong
                val refreshedAlbumArtUri = result.updatedAlbumArtUri

                invalidateCoverArtCaches(song.albumArtUriString, refreshedAlbumArtUri)

                _playerUiState.update { state ->
                    val updatedQueue = state.currentPlaybackQueue.replaceSong(updatedSong)
                    if (updatedQueue === state.currentPlaybackQueue) {
                        state
                    } else {
                        state.copy(currentPlaybackQueue = updatedQueue)
                    }
                }

                libraryStateHolder.updateSong(updatedSong)

                if (playbackStateHolder.stablePlayerState.value.currentSong?.id == song.id) {
                    playbackStateHolder.updateStablePlayerState {
                        it.copy(
                            currentSong = updatedSong,
                            lyrics = result.parsedLyrics
                        )
                    }

                    val controller = playbackStateHolder.mediaController
                    if (controller != null) {
                        val currentIndex = controller.currentMediaItemIndex
                        if (currentIndex >= 0 && currentIndex < controller.mediaItemCount) {
                            val currentPosition = controller.currentPosition
                            val newMediaItem = MediaItemBuilder.build(updatedSong)
                            controller.replaceMediaItem(currentIndex, newMediaItem)
                            controller.seekTo(currentIndex, currentPosition)
                        }
                    }
                }

                if (_selectedSongForInfo.value?.id == song.id) {
                    _selectedSongForInfo.value = updatedSong
                }
            } else {
                failureCount++
            }
        }

        if (coverArtUpdate != null) {
            previousAlbumArts.forEach { previousArt ->
                purgeAlbumArtThemes(previousArt, null)
            }

            val currentSongId = playbackStateHolder.stablePlayerState.value.currentSong?.id
            if (currentSongId != null && songs.any { it.id == currentSongId }) {
                val currentSong = playbackStateHolder.stablePlayerState.value.currentSong
                val paletteTargetUri = currentSong?.albumArtUriString
                if (paletteTargetUri != null) {
                    themeStateHolder.getAlbumColorSchemeFlow(paletteTargetUri)
                    themeStateHolder.extractAndGenerateColorScheme(
                        paletteTargetUri.toUri(),
                        paletteTargetUri,
                        isPreload = false
                    )
                } else {
                    themeStateHolder.extractAndGenerateColorScheme(null, null, isPreload = false)
                }
            }
        }

        multiSelectionStateHolder.clearSelection()

        val message = when {
            failureCount == 0 -> context.getString(R.string.batch_edit_success, successCount)
            successCount == 0 -> context.getString(R.string.batch_edit_failed)
            else -> context.getString(R.string.batch_edit_partial_success, successCount, songs.size)
        }
        _toastEvents.emit(message)
    }

    fun editSongMetadata(
        song: Song,
        newTitle: String,
        newArtist: String,
        newAlbum: String,
        newAlbumArtist: String,
        newComposer: String,
        newGenre: String,
        newLyrics: String,
        newTrackNumber: Int,
        newDiscNumber: Int?,
        newReplayGainTrackGainDb: String? = null,
        newReplayGainAlbumGainDb: String? = null,
        coverArtUpdate: CoverArtUpdate?,
        customMetadataChanges: CustomMetadataChanges = CustomMetadataChanges(),
    ) {
        viewModelScope.launch {
            Timber.tag("PlayerViewModel").e("METADATA_EDIT_VM: Starting editSongMetadata via Holder")

            val songId = song.id.toLongOrNull()
            if (songId != null && songId > 0 && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                val intentSender = com.minoppol.music.utils.MediaStorePermissionHelper
                    .createWriteRequestForSong(context, songId)
                if (intentSender != null) {
                    pendingMetadataEdit = PendingMetadataEdit(
                        song = song,
                        title = newTitle,
                        artist = newArtist,
                        album = newAlbum,
                        albumArtist = newAlbumArtist,
                        composer = newComposer,
                        genre = newGenre,
                        lyrics = newLyrics,
                        trackNumber = newTrackNumber,
                        discNumber = newDiscNumber,
                        replayGainTrackGainDb = newReplayGainTrackGainDb,
                        replayGainAlbumGainDb = newReplayGainAlbumGainDb,
                        coverArtUpdate = coverArtUpdate,
                        customMetadataChanges = customMetadataChanges
                    )
                    _writePermissionRequest.emit(intentSender)
                    return@launch
                }
            }

            performMetadataEdit(song, newTitle, newArtist, newAlbum, newAlbumArtist, newComposer, newGenre, newLyrics,
                newTrackNumber, newDiscNumber, newReplayGainTrackGainDb, newReplayGainAlbumGainDb, coverArtUpdate,
                customMetadataChanges)
        }
    }

    /** Called from the UI after the user approves or denies the MediaStore write permission. */
    fun onWritePermissionResult(granted: Boolean) {
        val batchMetadata = pendingBatchMetadataEdit
        if (batchMetadata != null) {
            pendingBatchMetadataEdit = null
            if (!granted) {
                viewModelScope.launch {
                    _toastEvents.emit(context.getString(R.string.player_permission_denied_edit_files))
                }
                return
            }
            viewModelScope.launch {
                performBatchMetadataEdit(
                    batchMetadata.songs,
                    batchMetadata.title,
                    batchMetadata.artist,
                    batchMetadata.album,
                    batchMetadata.albumArtist,
                    batchMetadata.composer,
                    batchMetadata.genre,
                    batchMetadata.lyrics,
                    batchMetadata.trackNumber,
                    batchMetadata.discNumber,
                    batchMetadata.replayGainTrackGainDb,
                    batchMetadata.replayGainAlbumGainDb,
                    batchMetadata.coverArtUpdate
                )
            }
            return
        }

        val batchGenre = pendingBatchGenreEdit
        if (batchGenre != null) {
            pendingBatchGenreEdit = null
            if (!granted) {
                viewModelScope.launch {
                    _toastEvents.emit(context.getString(R.string.player_permission_denied_edit_files))
                }
                return
            }
            viewModelScope.launch { performBatchEditGenre(batchGenre.first, batchGenre.second) }
            return
        }

        val pendingLyrics = pendingLyricsSave
        if (pendingLyrics != null) {
            pendingLyricsSave = null
            if (!granted) {
                viewModelScope.launch {
                    _toastEvents.emit(context.getString(R.string.player_permission_denied_save_lyrics))
                }
                return
            }
            performLyricsSave(pendingLyrics.song, pendingLyrics.lyrics, pendingLyrics.preferSynced)
            return
        }

        val pending = pendingMetadataEdit ?: return
        pendingMetadataEdit = null
        if (!granted) {
            viewModelScope.launch {
                _toastEvents.emit(context.getString(R.string.player_permission_denied_edit_this_file))
            }
            return
        }
        viewModelScope.launch {
            performMetadataEdit(
                pending.song, pending.title, pending.artist, pending.album,
                pending.albumArtist, pending.composer, pending.genre, pending.lyrics,
                pending.trackNumber, pending.discNumber,
                pending.replayGainTrackGainDb, pending.replayGainAlbumGainDb, pending.coverArtUpdate,
                pending.customMetadataChanges
            )
        }
    }

    fun saveLyricsToFile(song: Song, lyrics: Lyrics, preferSynced: Boolean) {
        val lrcContent = LyricsUtils.toLrcString(lyrics, preferSynced)
        if (lrcContent.isEmpty()) {
            viewModelScope.launch { _toastEvents.emit(context.getString(R.string.no_lyrics_to_save)) }
            return
        }

        val songFile = java.io.File(song.path)
        val lrcFile = java.io.File(songFile.parentFile, "${songFile.nameWithoutExtension}.lrc")

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R && lrcFile.exists() && !lrcFile.canWrite()) {
            val uri = com.minoppol.music.utils.MediaStorePermissionHelper.getMediaStoreUri(context, lrcFile.absolutePath)
            if (uri != null) {
                val intentSender = com.minoppol.music.utils.MediaStorePermissionHelper.createWriteRequestIntentSender(context, listOf(uri))
                if (intentSender != null) {
                    pendingLyricsSave = PendingLyricsSave(song, lyrics, preferSynced)
                    viewModelScope.launch { _writePermissionRequest.emit(intentSender) }
                    return
                }
            }
        }

        performLyricsSave(song, lyrics, preferSynced)
    }

    private fun performLyricsSave(song: Song, lyrics: Lyrics, preferSynced: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val songFile = java.io.File(song.path)
                val lrcFile = java.io.File(songFile.parentFile, "${songFile.nameWithoutExtension}.lrc")
                val lrcContent = LyricsUtils.toLrcString(lyrics, preferSynced)

                lrcFile.writeText(lrcContent, Charsets.UTF_8)
                _toastEvents.emit(context.getString(R.string.lyrics_saved_successfully))
                
                if (playbackStateHolder.stablePlayerState.value.currentSong?.id == song.id) {
                    loadLyricsForCurrentSong()
                }
            } catch (e: Exception) {
                Timber.e(e, "Failed to save lyrics to file")
                _toastEvents.emit(context.getString(R.string.lyrics_save_failed))
            }
        }
    }

    private suspend fun performMetadataEdit(
        song: Song,
        newTitle: String,
        newArtist: String,
        newAlbum: String,
        newAlbumArtist: String,
        newComposer: String,
        newGenre: String,
        newLyrics: String,
        newTrackNumber: Int,
        newDiscNumber: Int?,
        newReplayGainTrackGainDb: String?,
        newReplayGainAlbumGainDb: String?,
        coverArtUpdate: CoverArtUpdate?,
        customMetadataChanges: CustomMetadataChanges = CustomMetadataChanges(),
    ) {
        val previousAlbumArt = song.albumArtUriString

        val result = metadataEditStateHolder.saveMetadata(
            song = song,
            newTitle = newTitle,
            newArtist = newArtist,
            newAlbum = newAlbum,
            newAlbumArtist = newAlbumArtist,
            newComposer = newComposer,
            newGenre = newGenre,
            newLyrics = newLyrics,
            newTrackNumber = newTrackNumber,
            newDiscNumber = newDiscNumber,
            newReplayGainTrackGainDb = newReplayGainTrackGainDb,
            newReplayGainAlbumGainDb = newReplayGainAlbumGainDb,
            coverArtUpdate = coverArtUpdate,
            customMetadataChanges = customMetadataChanges
        )

        Timber.tag("PlayerViewModel").e("METADATA_EDIT_VM: Result success=${result.success}")

        if (result.success && result.updatedSong != null) {
            val updatedSong = result.updatedSong
            val refreshedAlbumArtUri = result.updatedAlbumArtUri

            invalidateCoverArtCaches(previousAlbumArt, refreshedAlbumArtUri)

            _playerUiState.update { state ->
                val updatedQueue = state.currentPlaybackQueue.replaceSong(updatedSong)
                if (updatedQueue === state.currentPlaybackQueue) {
                    state
                } else {
                    state.copy(currentPlaybackQueue = updatedQueue)
                }
            }

            libraryStateHolder.updateSong(updatedSong)

            if (playbackStateHolder.stablePlayerState.value.currentSong?.id == song.id) {
                playbackStateHolder.updateStablePlayerState {
                    it.copy(
                        currentSong = updatedSong,
                        lyrics = result.parsedLyrics
                    )
                }

                val controller = playbackStateHolder.mediaController
                if (controller != null) {
                    val currentIndex = controller.currentMediaItemIndex
                    if (currentIndex >= 0 && currentIndex < controller.mediaItemCount) {
                        val currentPosition = controller.currentPosition
                        val newMediaItem = MediaItemBuilder.build(updatedSong)
                        controller.replaceMediaItem(currentIndex, newMediaItem)
                        controller.seekTo(currentIndex, currentPosition)
                    }
                }
            }

            if (_selectedSongForInfo.value?.id == song.id) {
                _selectedSongForInfo.value = updatedSong
            }

            if (coverArtUpdate != null) {
                purgeAlbumArtThemes(previousAlbumArt, updatedSong.albumArtUriString)
                val paletteTargetUri = updatedSong.albumArtUriString
                if (paletteTargetUri != null) {
                    themeStateHolder.getAlbumColorSchemeFlow(paletteTargetUri)
                    val currentUri = playbackStateHolder.stablePlayerState.value.currentSong?.albumArtUriString
                    themeStateHolder.extractAndGenerateColorScheme(paletteTargetUri.toUri(), currentUri, isPreload = false)
                } else {
                    val currentUri = playbackStateHolder.stablePlayerState.value.currentSong?.albumArtUriString
                    themeStateHolder.extractAndGenerateColorScheme(null, currentUri, isPreload = false)
                }
            }

            _toastEvents.emit(context.getString(R.string.metadata_updated_successfully))
        } else {
            val errorMessage = result.getUserFriendlyErrorMessage()
            Timber.tag("PlayerViewModel").e("METADATA_EDIT_VM: Failed - ${result.error}: $errorMessage")
            _toastEvents.emit(errorMessage)
        }
    }

    private fun invalidateCoverArtCaches(vararg uriStrings: String?) {
        imageCacheManager.invalidateCoverArtCaches(*uriStrings)
    }

    private suspend fun purgeAlbumArtThemes(vararg uriStrings: String?) {
        val uris = uriStrings.mapNotNull { it?.takeIf(String::isNotBlank) }.distinct()
        if (uris.isEmpty()) return

        withContext(Dispatchers.IO) {
            albumArtThemeDao.deleteThemesByUris(uris)
        }
    }

    suspend fun forceRegenerateAlbumPaletteForSong(song: Song): Boolean {
        val albumArtUri = song.albumArtUriString?.takeIf { it.isNotBlank() } ?: return false
        return runCatching {
            themeStateHolder.forceRegenerateColorScheme(
                uriString = albumArtUri,
                regenerateAllStyles = true
            )
            true
        }.getOrDefault(false)
    }



    private fun updateSongInStates(
        updatedSong: Song,
        newLyrics: Lyrics? = null,
        isLoadingLyrics: Boolean? = null
    ) {
        val currentQueue = _playerUiState.value.currentPlaybackQueue
        val updatedQueue = currentQueue.replaceSong(updatedSong)

        if (updatedQueue !== currentQueue) {
            _playerUiState.update { it.copy(currentPlaybackQueue = updatedQueue) }
        }

        playbackStateHolder.updateStablePlayerState { state ->
            val finalLyrics = newLyrics ?: state.lyrics
            state.copy(
                currentSong = updatedSong,
                lyrics = if (state.currentSong?.id == updatedSong.id) finalLyrics else state.lyrics,
                isLoadingLyrics = isLoadingLyrics ?: state.isLoadingLyrics
            )
        }
    }

    /**
     * Fetches the lyrics for the current song from the remote service.
     */
    /**
     * Fetches the lyrics for the current song from the remote service.
     */
    fun fetchLyricsForCurrentSong(forcePickResults: Boolean = false, forceOnlineSearch: Boolean = false) {
        val currentSong = stablePlayerState.value.currentSong ?: return
        lyricsStateHolder.fetchLyricsForSong(currentSong, forcePickResults, lyricsSourcePreference.value, { resId ->
            context.getString(resId)
        }, forceOnlineSearch)
    }

    /**
     * Manual search lyrics using query provided by user (title and artist)
     */
    fun searchLyricsManually(title: String, artist: String? = null) {
        lyricsStateHolder.searchLyricsManually(title, artist)
    }

    fun acceptLyricsSearchResultForCurrentSong(entry: LyricsSearchEntry) {
        val currentSong = stablePlayerState.value.currentSong ?: return
        when (entry) {
            is LyricsSearchResult -> lyricsStateHolder.acceptLyricsSearchResult(entry, currentSong)
            is PlatformLyricsSearchEntry -> lyricsStateHolder.acceptPlatformLyricsSearchResult(entry, currentSong)
        }
    }

    fun resetLyricsForCurrentSong() {
        val songId = stablePlayerState.value.currentSong?.id?.toLongOrNull() ?: return
        lyricsStateHolder.resetLyrics(songId)
        playbackStateHolder.updateStablePlayerState { state -> state.copy(lyrics = null) }
    }

    fun resetAllLyrics() {
        lyricsStateHolder.resetAllLyrics()
        playbackStateHolder.updateStablePlayerState { state -> state.copy(lyrics = null) }
    }

    /**
     * Processes the lyrics imported from a file, saves them, and updates the UI.
     * @param songId The ID of the song the lyrics are being imported for.
     * @param lyricsContent The lyrics content as a String.
     */
    fun importLyricsFromFile(songId: Long, validatedImport: ValidatedLyricsImport) {
        val currentSong = stablePlayerState.value.currentSong
        lyricsStateHolder.importLyricsFromFile(songId, validatedImport, currentSong)
    }



    /**
     * Resets the lyrics search state to Idle.
     */
    fun resetLyricsSearchState() {
        lyricsStateHolder.resetSearchState()
    }

    fun markLyricsSearchNoMatch() {
        lyricsStateHolder.markNoMatch()
    }

    private fun onBlockedDirectoriesChanged() {
        viewModelScope.launch {
            musicRepository.invalidateCachesDependentOnAllowedDirectories()
            resetAndLoadInitialData("Blocked directories changed")
        }
    }

    fun playSong(song: Song) {
        viewModelScope.launch {
            val controller = mediaController ?: return@launch
            val requestToken = directPlaybackToken
            val mediaItem = buildResolvedPlaybackMediaItem(song)
            throwIfDirectPlaybackRequestIsStale(requestToken)

            controller.setMediaItem(mediaItem)
            controller.prepare()
            controller.play()

            _isSheetVisible.value = true
            _sheetState.value = PlayerSheetState.EXPANDED
        }
    }

    fun prepareBenchmarkPlayerFromLibrary() {
        viewModelScope.launch {
            repeat(90) { attempt ->
                val controllerReady = mediaController != null
                val songs = withContext(Dispatchers.IO) {
                    musicRepository.getAllSongsOnce()
                }
                Timber.tag("PixelPlayerBenchmark").i(
                    "prepare player attempt=$attempt controllerReady=$controllerReady songs=${songs.size}"
                )
                if (controllerReady && songs.isNotEmpty()) {
                    playSongs(songs, songs.first(), "Benchmark Player")
                    delay(700L)
                    collapsePlayerSheet()
                    Timber.tag("PixelPlayerBenchmark").i("Benchmark player prepared with ${songs.first().title}")
                    return@launch
                }
                delay(500L)
            }
            Timber.tag("PixelPlayerBenchmark").w("Unable to prepare benchmark player from library")
        }
    }

    private var pendingBatchGenreEdit: Pair<List<Song>, String>? = null

    fun batchEditGenre(songs: List<Song>, newGenre: String) {
        if (songs.isEmpty()) return

        viewModelScope.launch {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                val uris = songs.mapNotNull { song ->
                    song.id.toLongOrNull()?.takeIf { it > 0 }?.let { id ->
                        com.minoppol.music.utils.MediaStorePermissionHelper.getMediaStoreUri(context, id)
                    }
                }
                if (uris.isNotEmpty()) {
                    val intentSender = com.minoppol.music.utils.MediaStorePermissionHelper
                        .createWriteRequestIntentSender(context, uris)
                    if (intentSender != null) {
                        pendingBatchGenreEdit = songs to newGenre
                        _writePermissionRequest.emit(intentSender)
                        return@launch
                    }
                }
            }

            performBatchEditGenre(songs, newGenre)
        }
    }

    private suspend fun performBatchEditGenre(songs: List<Song>, newGenre: String) {
            Timber.tag("PlayerViewModel").d("Starting batch genre update for ${songs.size} songs to '$newGenre'")
            _toastEvents.emit(context.getString(R.string.player_updating_n_songs, songs.size))

            var successCount = 0
            var failCount = 0

            songs.forEach { song ->
                val sourceSong = if (song.lyrics != null) {
                    song
                } else {
                    withContext(Dispatchers.IO) {
                        musicRepository.getSong(song.id).first()
                    } ?: song
                }

                val result = metadataEditStateHolder.saveMetadata(
                    song = sourceSong,
                    newTitle = sourceSong.title,
                    newArtist = sourceSong.artist,
                    newAlbum = sourceSong.album,
                    newAlbumArtist = sourceSong.albumArtist ?: "",
                    newComposer = "",
                    newGenre = newGenre,
                    newLyrics = sourceSong.lyrics ?: "",
                    newTrackNumber = sourceSong.trackNumber,
                    newDiscNumber =  sourceSong.discNumber,
                    coverArtUpdate = null
                )

                if (result.success && result.updatedSong != null) {
                    successCount++
                    val updatedSong = result.updatedSong

                    libraryStateHolder.updateSong(updatedSong)

                    if (playbackStateHolder.stablePlayerState.value.currentSong?.id == song.id) {
                        playbackStateHolder.updateStablePlayerState { it.copy(currentSong = updatedSong) }
                        val controller = playbackStateHolder.mediaController
                        if (controller != null) {
                            val idx = controller.currentMediaItemIndex
                            if (idx != C.INDEX_UNSET) {
                                controller.replaceMediaItem(idx, MediaItemBuilder.build(updatedSong))
                            }
                        }
                    }
                } else {
                    failCount++
                }
            }

            if (failCount == 0) {
                _toastEvents.emit(context.getString(R.string.player_batch_genre_updated_all, successCount))
            } else {
                _toastEvents.emit(
                    context.getString(R.string.player_batch_genre_updated_partial, successCount, failCount),
                )
            }
    }

    val customGenres: StateFlow<Set<String>> = userPreferencesRepository.customGenresFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptySet()
        )

    val customGenreIcons: StateFlow<Map<String, Int>> = userPreferencesRepository.customGenreIconsFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyMap()
        )

    val isGenreGridView: StateFlow<Boolean> = userPreferencesRepository.isGenreGridViewFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = true
        )

    fun toggleGenreViewMode() {
        viewModelScope.launch {
            userPreferencesRepository.setGenreGridView(!isGenreGridView.value)
        }
    }

    fun addCustomGenre(genre: String, iconResId: Int? = null) {
        viewModelScope.launch {
            userPreferencesRepository.addCustomGenre(genre, iconResId)
        }
    }
}

internal fun Song.withRepositoryHydration(repositorySong: Song): Song {
    if (id != repositorySong.id) return this

    val hydratedArtworkUri = when {
        repositorySong.albumArtUriString.isNullOrBlank() -> albumArtUriString
        albumArtUriString.isNullOrBlank() -> repositorySong.albumArtUriString
        areEquivalentArtworkUrisForSong(id, albumArtUriString, repositorySong.albumArtUriString) ->
            albumArtUriString
        else -> repositorySong.albumArtUriString
    }

    return repositorySong.copy(
        contentUriString = repositorySong.contentUriString.ifBlank { contentUriString },
        albumArtUriString = hydratedArtworkUri,
        duration = repositorySong.duration.takeIf { it > 0L } ?: duration,
        lyrics = repositorySong.lyrics ?: lyrics,
        lxMusicExtraFields = lxMusicExtraFields,
    )
}

internal fun areEquivalentArtworkUrisForSong(
    songId: String,
    firstUri: String?,
    secondUri: String?
): Boolean {
    if (firstUri == secondUri) return true
    if (firstUri.isNullOrBlank() || secondUri.isNullOrBlank()) return false

    val targetSongId = songId.toLongOrNull() ?: return false

    fun resolveUriSongId(uri: String): Long? {
        return LocalArtworkUri.parseSongId(uri)
            ?: SharedArtworkContentProvider.parseSongId(uri)
    }

    val firstSongId = resolveUriSongId(firstUri)
    val secondSongId = resolveUriSongId(secondUri)
    return firstSongId == targetSongId && secondSongId == targetSongId
}

internal fun Song.improvesLyricsLookupComparedTo(previousSong: Song): Boolean {
    return (previousSong.lyrics.isNullOrBlank() && !lyrics.isNullOrBlank()) ||
        (previousSong.path.isBlank() && path.isNotBlank()) ||
        (previousSong.contentUriString.isBlank() && contentUriString.isNotBlank())
}

internal fun parsePersistedLyrics(rawLyrics: String?): Lyrics? {
    val normalizedLyrics = rawLyrics?.trim()?.takeIf { it.isNotBlank() } ?: return null
    val parsedLyrics = LyricsUtils.parseLyrics(normalizedLyrics)
    return parsedLyrics.takeIf {
        !it.synced.isNullOrEmpty() || !it.plain.isNullOrEmpty()
    }
}
