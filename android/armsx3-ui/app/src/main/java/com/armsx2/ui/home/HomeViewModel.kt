package com.armsx2.ui.home

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.armsx2.GameInfo
import com.armsx2.data.library.GameLibraryRepository
import com.armsx2.data.library.LibraryInvalidations
import com.armsx2.runtime.MainActivityRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.core.content.edit
import androidx.compose.runtime.mutableStateOf
import com.armsx2.i18n.I18n
import com.armsx2.packages.QuickInstall

enum class HomeSort { Title, RecentlyPlayed, Compatibility }

enum class LibraryLayout { Grid, List, Shelf }

data class HomeUiState(
    val allGames: List<GameInfo> = emptyList(),
    val visibleGames: List<GameInfo> = emptyList(),
    val recentGames: List<GameInfo> = emptyList(),
    val query: String = "",
    val sort: HomeSort = HomeSort.Title,
    val layout: LibraryLayout = LibraryLayout.Grid,
    val scanning: Boolean = false,
    val error: String? = null,
    val selectedIndex: Int = 0,
    val initialized: Boolean = false,
    /** Active category filter, or null for the whole library. Only the List layout uses it;
     *  Grid and Shelf show categories as sections instead. */
    val categoryFilter: String? = null,
    /** Disc games or PSN games only, or null for both. Unlike [categoryFilter] this is a property
     *  of the game itself, so it applies to every layout, and it is remembered across launches. */
    val sourceFilter: GameSource? = null,
)

enum class GameSource { Disc, Psn }

class HomeViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = GameLibraryRepository(application)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var scanJob: Job? = null
    private var loaded = false
    private var pendingInitialScan = false
    private var nativeReadySeen = false
    private var changeCheck: Job? = null
    private var directories: List<String> = emptyList()

    var state = androidx.compose.runtime.mutableStateOf(HomeUiState())
        private set

    // An install that lands while a scan is already running: that scan may not have seen it, so
    // one more runs when it finishes.
    private var rescanQueued = false

    init {
        // This list reads the cache key on its first load only, so an install made from anywhere
        // else -- the package screen, QuickInstall, a licence -- used to leave it showing the old
        // library until a manual refresh. Every invalidateCache() bumps this counter; follow it.
        // Not before the first load, which decides for itself whether to scan.
        scope.launch {
            LibraryInvalidations.count.drop(1).collect {
                if (!loaded) return@collect
                if (scanJob?.isActive == true) rescanQueued = true else refresh()
            }
        }
    }

    fun load(romDirectories: List<String>, nativeReady: Boolean) {
        directories = romDirectories
        if (nativeReady) nativeReadySeen = true
        if (!loaded) {
            loaded = true
            val cached = repository.loadCached()
            val layout = runCatching {
                LibraryLayout.valueOf(
                    MainActivityRuntime.prefs.getString(LayoutPreference, LibraryLayout.Grid.name) ?: LibraryLayout.Grid.name,
                )
            }.getOrDefault(LibraryLayout.Grid)
            // Rescan when the folder set changed OR when the cache is empty.
            //
            // The key check alone treats "0 games for these folders" as a valid
            // cached answer, so one scan that came up empty -- a folder added
            // before its permission landed, a scan that raced app startup --
            // pins the library empty forever: the key still matches on every
            // later launch, so nothing ever rescans. An empty library is never
            // a useful cached result, so never trust one.
            // Installed (PKG) games live in the emulator's own storage, so a user with no
            // ROM folder at all can still have a library worth scanning.
            // A cache from a scan that met a busy core is missing titles and covers too, so it
            // is no answer either (see rescanWhenCoreIdle).
            pendingInitialScan = (romDirectories.isNotEmpty() || repository.hasInternalGames()) &&
                (cached.games.isEmpty() || cached.key != repository.cacheKey(romDirectories) ||
                    repository.probesOwed())
            android.util.Log.i("ARMSX3-Scan", "load(first): dirs=$romDirectories nativeReady=$nativeReady cachedKey=${cached.key} newKey=${repository.cacheKey(romDirectories)} cachedGames=${cached.games.size} pending=$pendingInitialScan")
            state.value = buildState(
                base = state.value.copy(
                    allGames = cached.games,
                    layout = layout,
                    initialized = cached.games.isNotEmpty() || !pendingInitialScan,
                    sourceFilter = MainActivityRuntime.prefs.getString(SourcePreference, null)
                        ?.let { saved -> GameSource.entries.firstOrNull { it.name == saved } },
                ),
            )
            // Library-wide RetroAchievements progress. Hooked here because this is where the game
            // list lives, and the sync needs paths to hash. No-op unless a web API key is set.
            if (nativeReady) com.armsx2.RaLibrary.onLibraryLoaded(state.value.allGames)
            if (nativeReady && pendingInitialScan) refresh()
            if (!pendingInitialScan) checkForChanges()
        } else {
            android.util.Log.i("ARMSX3-Scan", "load(again): dirs=${romDirectories.size} nativeReady=$nativeReady pending=$pendingInitialScan")
            if (nativeReady && pendingInitialScan) refresh()
        }
    }

    /**
     * Rescan when the folders the library came from changed on disk since the last scan, and
     * until that scan is done, drop the entries whose file is gone so no tile launches a deleted
     * disc. Asked when the library loads and on every return to it. Only with no game loaded:
     * a scan mounts disc images.
     */
    fun checkForChanges() {
        if (!loaded || scanJob?.isActive == true || changeCheck?.isActive == true) return
        if (!MainActivityRuntime.isVmIdle()) return
        // A scan that met a busy core still owes those discs a probe; see rescanWhenCoreIdle.
        if (nativeReadySeen && repository.probesOwed() && coreIdle()) {
            refresh()
            return
        }
        changeCheck = scope.launch {
            val games = state.value.allGames
            val missing = withContext(Dispatchers.IO) {
                if (repository.changedSinceScan() || repository.iconsChanged(games)) repository.missingGames(games)
                else null
            } ?: return@launch
            if (missing.isNotEmpty()) {
                android.util.Log.i("ARMSX3-Scan", "${missing.size} game(s) no longer on disk, hidden until the rescan")
                state.value = buildState(
                    state.value.copy(allGames = state.value.allGames.filterNot { it.uri.toString() in missing }),
                )
            }
            pendingInitialScan = true
            if (nativeReadySeen && MainActivityRuntime.isVmIdle()) refresh()
        }
    }

    fun refresh() {
        if ((directories.isEmpty() && !repository.hasInternalGames()) ||
            scanJob?.isActive == true
        ) return
        scanJob = scope.launch {
            val initialScan = pendingInitialScan && state.value.allGames.isEmpty()
            state.value = state.value.copy(
                scanning = true,
                initialized = if (initialScan) false else state.value.initialized,
                error = null,
            )
            val result = runCatching { repository.scan(directories) }
            if (com.armsx2.DiscIcons.replaced) {
                com.armsx2.DiscIcons.replaced = false
                com.armsx2.DiscIcons.version.intValue++
            }
            result.onSuccess { games ->
                pendingInitialScan = false
                state.value = buildState(
                    state.value.copy(allGames = games, scanning = false, initialized = true),
                )
                com.armsx2.RaLibrary.onLibraryLoaded(games)
                // Namco arcade games kept in a ROM folder: collect their USB keys (ArcadePack).
                com.armsx3.ArcadePack.onLibraryLoaded(games)
                // Catches what the install screens do not see: a title copied into
                // dev_hdd0/game by hand, or one installed before a folder was picked.
                com.armsx2.packages.FrontendExport.requestSync(getApplication())
                if (repository.probesOwed()) rescanWhenCoreIdle()
            }.onFailure { failure ->
                pendingInitialScan = false
                state.value = state.value.copy(
                    scanning = false,
                    initialized = true,
                    error = failure.message ?: "Unable to scan the selected folders.",
                )
            }
        }
        // An install that landed during this scan queued one more; run it once this one is done,
        // when refresh() will no longer see a scan in progress and skip.
        scanJob?.invokeOnCompletion {
            scope.launch {
                if (rescanQueued) {
                    rescanQueued = false
                    refresh()
                }
            }
        }
    }

    private var idleRescan: Job? = null

    /**
     * Scan again once the core is idle, after a scan that met it busy.
     *
     * The core mounts no disc image while it is booting, running or compiling, so that scan
     * listed those discs with no title ID, which means no title and no cover. A new user's first
     * scan always lands in the firmware compile that follows setup, and nothing else rescanned
     * until they pressed refresh. Polled because the compile announces nothing the library can
     * wait on. Bounded at half an hour; checkForChanges covers a core that stays busy longer,
     * such as a game left running.
     */
    private fun rescanWhenCoreIdle() {
        if (idleRescan?.isActive == true) return
        idleRescan = scope.launch {
            repeat(900) {
                kotlinx.coroutines.delay(2_000)
                if (coreIdle()) {
                    android.util.Log.i("ARMSX3-Scan", "core idle, scanning again for the discs it could not read")
                    if (scanJob?.isActive == true) rescanQueued = true else refresh()
                    return@launch
                }
            }
        }
    }

    /** No game loaded, and the core itself stopped: 0 is system_state::stopped. The firmware
     *  compile runs with no game, so isVmIdle() alone reads it as idle. */
    private fun coreIdle(): Boolean =
        MainActivityRuntime.isVmIdle() && runCatching { com.armsx3.core.ARMSX3.instance.getState() == 0 }.getOrDefault(false)

    /**
     * Re-read storage after a licence install.
     *
     * The folder set is unchanged, so nothing else would prompt a rescan — but the lock state
     * the scan stamps onto each game has just changed, and it is cached with the library.
     */
    fun refreshAfterLicenceInstall() {
        repository.invalidateCache()
        refresh()
    }

    fun setQuery(value: String) {
        state.value = buildState(state.value.copy(query = value, selectedIndex = 0))
    }

    fun setSort(value: HomeSort) {
        state.value = buildState(state.value.copy(sort = value, selectedIndex = 0))
    }

    fun toggleLayout() {
        val entries = LibraryLayout.entries
        val next = entries[(state.value.layout.ordinal + 1) % entries.size]
        MainActivityRuntime.prefs.edit { putString(LayoutPreference, next.name) }
        state.value = state.value.copy(layout = next)
    }

    fun moveSelection(delta: Int) {
        val count = state.value.visibleGames.size
        if (count == 0) return
        state.value = state.value.copy(selectedIndex = (state.value.selectedIndex + delta).coerceIn(0, count - 1))
    }

    fun setSelection(index: Int) {
        if (state.value.visibleGames.isEmpty()) return
        state.value = state.value.copy(selectedIndex = index.coerceIn(state.value.visibleGames.indices))
    }

    fun selectedGame(): GameInfo? = state.value.visibleGames.getOrNull(state.value.selectedIndex)

    /**
     * The package this library tile would install, waiting on the user to say yes.
     *
     * A .pkg in a games folder is listed as the game it will become, so tapping it is the
     * one library tap that does not start a game. It is also not undoable without a manual
     * uninstall, which is why it asks first.
     */
    val pendingInstall = mutableStateOf<GameInfo?>(null)

    /** Progress of that install, so the tile's dialog can say something while it runs. */
    val installing = mutableStateOf(false)
    val installMessage = mutableStateOf<String?>(null)

    fun dismissInstall() {
        if (installing.value) return
        pendingInstall.value = null
        installMessage.value = null
    }

    fun confirmInstall(game: GameInfo, deleteSource: Boolean) {
        if (installing.value) return
        installing.value = true
        installMessage.value = null

        scope.launch {
            val result = QuickInstall.install(
                getApplication(), game.uri, game.displayTitle(false),
            )
            installing.value = false

            when (result) {
                is QuickInstall.Result.Ok -> {
                    if (deleteSource) {
                        QuickInstall.deleteSource(getApplication(), game.uri)
                    }
                    pendingInstall.value = null
                    refresh()
                }
                is QuickInstall.Result.Failed -> {
                    installMessage.value = result.reason
                        ?: I18n.get("packages.install.failed")
                }
            }
        }
    }

    fun launch(game: GameInfo) {
        // A package is not a game yet. Tapping its tile installs it, which is a different
        // question from "start this", so it is asked rather than done.
        if (game.extension.equals("pkg", ignoreCase = true)) {
            pendingInstall.value = game
            installMessage.value = null
            return
        }

        // A licence-locked game cannot boot: BootGame fails with DecryptionError, the app hides
        // the library, spins up a VM, tears it back down and returns here. Ask for the key up
        // front rather than spending a whole boot to tell the user what the scan already knows.
        //
        // Not marked as played either — a launch that never happened does not belong in Recently
        // Played, which is what returning BEFORE markPlayed achieves.
        if (game.locked) {
            com.armsx2.LicencePrompt.ask(game)
            return
        }
        repository.markPlayed(game)
        state.value = buildState(state.value)
        MainActivityRuntime.launchGame(game.launchPath, game)
    }

    /** Mark a game hidden (or un-hidden) and refresh the visible list. */
    fun setHidden(game: GameInfo, value: Boolean) {
        com.armsx2.HiddenGames.setHidden(game, value)
        state.value = buildState(state.value)
    }

    /** Show only disc games or only PSN games, or both with null. */
    fun setSourceFilter(source: GameSource?) {
        MainActivityRuntime.prefs.edit { putString(SourcePreference, source?.name) }
        state.value = buildState(state.value.copy(sourceFilter = source))
    }

    /** Set (or clear, with null) the active category filter. */
    fun setCategoryFilter(name: String?) {
        state.value = buildState(state.value.copy(categoryFilter = name))
    }

    /** Re-run the filter after a category edit, so removing the active one does not leave the
     *  library filtered by a name that no longer exists. */
    fun refreshCategories() {
        val active = state.value.categoryFilter
        val stillExists = active == null || active in com.armsx2.GameCategories.names()
        state.value = buildState(state.value.copy(categoryFilter = if (stillExists) active else null))
    }

    /** Toggle whether hidden games are shown (so they can be un-hidden). */
    fun setShowHidden(value: Boolean) {
        com.armsx2.HiddenGames.setShowHidden(value)
        state.value = buildState(state.value)
    }

    /** Drop one game from Recently Played (it returns when next launched). */
    fun removeFromRecent(game: GameInfo) {
        repository.removeFromRecent(game)
        state.value = buildState(state.value)
    }

    /** Empty Recently Played. Games return as they're launched again; the library is untouched. */
    fun clearRecent() {
        repository.clearRecent()
        state.value = buildState(state.value)
    }

    private fun buildState(base: HomeUiState): HomeUiState {
        val recents = repository.recentGames(base.allGames)
        val recentOrder = recents.mapIndexed { index, game -> game.uri.toString() to index }.toMap()
        val forceEn = com.armsx2.EnglishTitles.enabled.value
        val filtered = base.allGames.filter { game ->
            val query = base.query.trim()
            // Exclude games the user marked hidden (long-press → Hide), unless "Show hidden" is on.
            // Category filter, when one is active. Resolved against the games actually present,
            // so a category still holding a game that has since been deleted shows fewer rather
            // than nothing.
            (base.categoryFilter == null ||
                game.settingsKey?.let { it in com.armsx2.GameCategories.membersOf(base.categoryFilter) } == true) &&
                (base.sourceFilter == null || (base.sourceFilter == GameSource.Psn) == game.isPsn) &&
                (com.armsx2.HiddenGames.showHidden.value || !com.armsx2.HiddenGames.isHidden(game)) &&
                (query.isBlank() ||
                    // Match BOTH names regardless of which is displayed: someone typing
                    // "Katakamuna" should find a game listed as 片神名, and vice versa.
                    game.title.contains(query, ignoreCase = true) ||
                    game.titleEn.contains(query, ignoreCase = true) ||
                    game.titleSort.contains(query, ignoreCase = true) ||
                    game.serial?.contains(query, ignoreCase = true) == true ||
                    game.extension.contains(query, ignoreCase = true))
        }
        // sortKey(), not the displayed title: a Japanese title sorts by its kana reading
        // (GameDB name-sort), because sorting the kanji sorts by codepoint — which is the
        // "sort by name-sort" half of issue #338.
        val sorted = when (base.sort) {
            HomeSort.Title -> filtered.sortedBy { it.sortKey(forceEn).lowercase() }
            HomeSort.RecentlyPlayed -> filtered.sortedWith(
                compareBy<GameInfo> { recentOrder[it.uri.toString()] ?: Int.MAX_VALUE }
                    .thenBy { it.sortKey(forceEn).lowercase() },
            )
            HomeSort.Compatibility -> filtered.sortedWith(
                compareByDescending<GameInfo> { it.compatibility }
                    .thenBy { it.sortKey(forceEn).lowercase() },
            )
        }
        return base.copy(
            visibleGames = sorted,
            recentGames = recents,
            selectedIndex = base.selectedIndex.coerceIn(0, (sorted.size - 1).coerceAtLeast(0)),
        )
    }

    override fun onCleared() {
        scope.cancel()
        super.onCleared()
    }

    private companion object {
        // String-valued now (Grid/List/Shelf). New key so the old boolean pref is
        // ignored and everyone starts at Grid rather than mis-parsing "true"/"false".
        const val LayoutPreference = "library.layout.mode"
        const val SourcePreference = "library.sourceFilter"
    }
}
