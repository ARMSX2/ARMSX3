package com.armsx2.ui.home

import android.widget.Toast
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.runtime.rememberCoroutineScope
import com.armsx2.i18n.I18n
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import com.armsx2.ui.common.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import com.armsx2.EnglishTitles
import com.armsx2.GridLabels
import com.armsx2.R
import com.armsx2.ui.theme.ToolbarPositionPreferences
import com.armsx2.ui.theme.LibraryChromePreferences
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import coil.compose.SubcomposeAsyncImage
import coil.request.ImageRequest
import coil.size.Precision
import com.armsx2.CustomCovers
import com.armsx2.GameInfo
import com.armsx2.i18n.str
import com.armsx2.EmuState
import com.armsx2.runtime.MainActivityRuntime
import com.armsx2.ui.common.ArmsBackdrop
import com.armsx2.ui.common.CoverFallbackChain
import com.armsx2.ui.common.ArmsTopBar
import com.armsx2.ui.common.EmptyState
import com.armsx2.ui.common.FileBrowserDialog
import com.armsx2.ui.common.RoundAction
import com.armsx2.ui.common.SearchField
import com.armsx2.ui.common.SectionTitle
import com.armsx2.ui.common.StatusChip
import com.armsx2.ui.settings.controllerFocusable
import kotlin.math.abs
import com.armsx2.input.SonyPadKeysHere

/** How far the bottom toolbar (and the search pinned above it) stands off the bottom edge. */
private val BottomBarLift = 12.dp

private val LocalCustomCoverMap = staticCompositionLocalOf<Map<String, java.io.File>> { emptyMap() }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onOpenMenu: () -> Unit,
    onOpenGameSettings: (GameInfo) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: HomeViewModel = viewModel(),
) {
    val state = viewModel.state.value
    val directories = MainActivityRuntime.romsDirs.value
    val nativeReady = MainActivityRuntime.nativeReady.value
    val context = LocalContext.current
    val coverVersion = CustomCovers.version.value
    val customCoverMap = remember(coverVersion) { CustomCovers.loadAll(context) }
    var overflowMenu by remember { mutableStateOf(false) }
    var showExitConfirm by remember { mutableStateOf(false) }
    var menuGame by remember { mutableStateOf<GameInfo?>(null) }
    // The menu was opened with the controller (Triangle), so its first row takes focus.
    var menuFromPad by remember { mutableStateOf(false) }
    // Set by the context menu's "Install licence" entry; drives the .rap file browser.
    var licenceGame by remember { mutableStateOf<GameInfo?>(null) }
    // The game whose categories are being edited. Its own sheet rather than a submenu, because
    // filing a game usually means ticking more than one box.
    var categoriesGame by remember { mutableStateOf<GameInfo?>(null) }
    // The game whose own XMB icon, background and music are being chosen (GameArt).
    var artGame by remember { mutableStateOf<GameInfo?>(null) }
    // The game whose caches the long-press menu is about to clear, while the user confirms.
    var clearCacheGame by remember { mutableStateOf<GameInfo?>(null) }
    var categoryPicker by remember { mutableStateOf(false) }
    // The category being renamed, if any. Long-press a row in the picker.
    var renameCategory by remember { mutableStateOf<String?>(null) }
    var deleteCategory by remember { mutableStateOf<String?>(null) }
    var showClearRecentsConfirm by remember { mutableStateOf(false) }
    // The background shown on its own, full screen (BackgroundViewer).
    var viewingBackground by remember { mutableStateOf(false) }
    // The saved backgrounds to pick from (BackgroundSheet), and the one a long press asked to remove.
    var backgroundSheet by remember { mutableStateOf(false) }
    var removingBackground by remember { mutableStateOf<LibraryBackground.Saved?>(null) }
    var themeInfo by remember { mutableStateOf(false) }
    var screensaverDelay by remember { mutableStateOf(false) }
    // #9 custom library background — inert until the user picks an image.
    LaunchedEffect(Unit) {
        LibraryBackground.ensureLoaded()
        // The saved backgrounds, and what an older version left as the background, kept now.
        withContext(Dispatchers.IO) { LibraryBackground.loadSaved(context) }?.let(LibraryBackground::select)
        // Themes kept before their XMB icons and sounds were read get them from their .p3t now, and
        // XMB mode shows them straight away when it is using one.
        withContext(Dispatchers.IO) {
            val restored = LibraryBackground.restoreXmbAssets(context)
            if (restored.any { it.folder.name == com.armsx2.ui.xmb.XmbTheme.selected.value }) {
                com.armsx2.ui.xmb.XmbTheme.reapply(context)
            }
        }
    }
    // The animated background switched itself off because the last run died with it on screen
    // (LibraryBackground.armSaver). Say so -- silently reverting a setting the user chose reads
    // as the setting being broken, and the name tells them which one to avoid.
    LaunchedEffect(LibraryBackground.crashedSaver.value) {
        LibraryBackground.crashedSaver.value?.let { kind ->
            LibraryBackground.crashedSaver.value = null
            Toast.makeText(
                context,
                "Animated background turned off: ${LibraryBackground.saverName(kind)} crashed last time.",
                Toast.LENGTH_LONG,
            ).show()
        }
    }
    val backgroundScope = rememberCoroutineScope()
    val backgroundPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picked ->
        if (picked == null) return@rememberLauncherForActivityResult
        backgroundScope.launch {
            // A PS3 theme goes through the importer, which takes a picture out of it. Anything else
            // is used as picked, as before, provided it is a picture: .p3t files have no image type,
            // so the picker now lists other files too.
            // Either way it is kept (LibraryBackground.saved), so the menu can bring it back later.
            var theme = false
            val kept = withContext(Dispatchers.IO) {
                val name = LibraryBackground.displayName(context, picked)
                when {
                    LibraryBackground.isTheme(context, picked) -> LibraryBackground.importTheme(context, picked).let { outcome ->
                        theme = true
                        outcome.messageKey to outcome.file?.let {
                            LibraryBackground.keep(context, outcome, outcome.name ?: name ?: "PS3 theme")
                        }
                    }
                    isPicture(context, picked) -> LibraryBackground.keepPicture(context, picked, name ?: "Picture").let { saved ->
                        (if (saved == null) "library.bg.readFailed" else null) to saved
                    }
                    else -> "library.bg.notPicture" to null
                }
            }
            kept.second?.let(LibraryBackground::select)
            // The same theme imported again replaces the copy that was there.
            if (theme) kept.second?.let { entry ->
                val gone = LibraryBackground.replaceOlder(entry)
                withContext(Dispatchers.IO) { gone.forEach { runCatching { it.deleteRecursively() } } }
            }
            kept.first?.let { Toast.makeText(context, I18n.get(it), Toast.LENGTH_LONG).show() }
        }
    }
    // Search: both the controller (A on the Search zone) AND a touch tap open the app's own D-pad +
    // touch keyboard (LibraryKeyboard). The search bar is no longer an editable TextField, so the
    // Android system IME never appears. (Registered once the library has loaded.)
    val showSearch = LibraryChromePreferences.showSearch.value
    val showRecents = LibraryChromePreferences.showRecents.value
    val searchPlaceholder = str("games.search.placeholder")
    LaunchedEffect(state.initialized, showSearch) {
        if (!showSearch && viewModel.state.value.query.isNotEmpty()) viewModel.setQuery("")
        HomeInputController.setSearchAction(state.initialized && showSearch) {
            LibraryKeyboard.open(viewModel.state.value.query, viewModel::setQuery, searchPlaceholder)
        }
    }
    LaunchedEffect(directories, nativeReady) { viewModel.load(directories, nativeReady) }
    // Back from another app, say one that turned an .iso into a .chd: rescan if the library's
    // folders changed meanwhile. load() asks the same on the first start.
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        viewModel.checkForChanges()
    }
    DisposableEffect(viewModel, onOpenMenu) {
        HomeInputController.bind(viewModel, onOpenMenu) { game ->
            menuFromPad = true
            menuGame = game
        }
        onDispose { HomeInputController.unbind(viewModel) }
    }

    if (viewingBackground) BackgroundViewer(onClose = { viewingBackground = false })

    CompositionLocalProvider(LocalCustomCoverMap provides customCoverMap) {
    ArmsBackdrop(
        ignoreIme = com.armsx2.ui.xmb.XmbMode.active.value,
        // Full-bleed wallpaper: the library image + readability scrim, drawn edge-to-edge
        // (behind the gesture bar) so it never leaves an exposed strip at the bottom —
        // that strip was the "blue bar" in landscape.
        backgroundLayer = {
            val libraryBg = LibraryBackground.uri.value
            // Nothing live here while the full-screen viewer or the screensaver is up: each draws
            // the same background itself, and two copies of a live theme would each keep the GPU
            // busy.
            if (viewingBackground || LibraryScreensaver.showing.value) Box(Modifier.fillMaxSize().background(Color.Black)) else LibraryBackdrop()
            // Scrim so covers and text stay readable over the backdrop, as strong as Background
            // Dimming (App Settings) asks: none by default, since at full strength it took most of
            // a bright theme's colour. At full strength a user-picked image, which can be any
            // brightness, gets a dark scrim; the XMB is our own controlled backdrop (dark at the
            // top where the content sits) and a heavy scrim just muddied its blue into navy, so
            // it gets only a whisper of dimming.
            // None in XMB mode: the console's XMB sits on its wave with no scrim.
            val dimming = if (com.armsx2.ui.xmb.XmbMode.active.value) 0f else LibraryChromePreferences.backgroundDimming.value / 100f
            val scrimTop = (if (libraryBg == null) 0.06f else 0.55f) * dimming
            val scrimBottom = (if (libraryBg == null) 0.20f else 0.80f) * dimming
            Box(
                Modifier.fillMaxSize().background(
                    Brush.verticalGradient(
                        listOf(
                            MaterialTheme.colorScheme.background.copy(alpha = scrimTop),
                            MaterialTheme.colorScheme.background.copy(alpha = scrimBottom),
                        ),
                    ),
                ),
            )
        },
    ) {
        BoxWithConstraints(modifier.fillMaxSize()) {
            // XMB mode: the XMB in place of the library. This screen's menus and dialogs stay, so a
            // game's Triangle menu there is the same one the library opens.
            if (com.armsx2.ui.xmb.XmbMode.active.value) {
                // The console's own layout: left to right in any language, as the XMB draws its
                // columns and text at the console's places.
                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Ltr,
                ) {
                    com.armsx2.ui.xmb.XmbHome(
                        state = state,
                        viewModel = viewModel,
                        onGameMenu = { game ->
                            menuFromPad = com.armsx2.ui.common.PadInput.active.value
                            menuGame = game
                        },
                    )
                }
                return@BoxWithConstraints
            }
            val compact = maxWidth < 600.dp
            // Adaptive cells alone give a tablet MORE columns rather than BIGGER art, so scale the
            // cell width. Bigger cells mean bigger covers and fewer, better-spaced columns. Opt-in:
            // 1.0 everywhere until the user moves the Cover size slider.
            val coverScale = com.armsx2.ui.UiScale.coverScale.value
            val gridCellDp = (if (compact) 104f else 118f) * coverScale
            val columns = if (state.layout == LibraryLayout.Grid) {
                GridCells.Adaptive(gridCellDp.dp)
            } else {
                // List and Shelf are full-width rows.
                GridCells.Fixed(1)
            }
            // Column count feeds HomeInputController's Up/Down step. Shelf view lays
            // covers out in rows of `perShelf`, so it must report that count (not 1) —
            // otherwise Up/Down move one cover at a time (feeling like Left/Right) and
            // only the very first cover can step up into the Recents row.
            val estimatedColumns = when (state.layout) {
                // MUST track gridCellDp — this feeds HomeInputController's Up/Down step, so if the
                // estimate and the real column count diverge, controller navigation skips rows.
                LibraryLayout.Grid ->
                    (maxWidth.value / ((if (compact) 112f else 128f) * coverScale)).toInt().coerceAtLeast(1)
                LibraryLayout.Shelf ->
                    (maxWidth.value / (((if (compact) 84f else 100f) * coverScale) + 20f)).toInt().coerceIn(3, 8)
                LibraryLayout.List -> 1
            }
            LaunchedEffect(estimatedColumns) { HomeInputController.setColumnCount(estimatedColumns) }

            val gridState = rememberLazyGridState()
            val density = LocalDensity.current
            LaunchedEffect(gridState) {
                var lastFrame = withFrameNanos { it }
                while (true) {
                    val frame = withFrameNanos { it }
                    val dt = ((frame - lastFrame).coerceAtMost(50_000_000L)).toFloat() / 1_000_000_000f
                    lastFrame = frame
                    val velocity = HomeInputController.scrollVelocity.floatValue
                    if (abs(velocity) > 0.08f) {
                        val pxPerSecond = with(density) { 1500.dp.toPx() }
                        gridState.scrollBy(velocity * pxPerSecond * dt)
                    }
                }
            }
            // The Recently-Played games shown above the grid (empty while searching);
            // register them so the controller's Recents zone can launch them.
            val shownRecents = if (showRecents && state.recentGames.isNotEmpty() && state.query.isBlank()) {
                state.recentGames.take(10)
            } else {
                emptyList()
            }
            LaunchedEffect(shownRecents) {
                HomeInputController.setRecents(shownRecents.size, game = { shownRecents.getOrNull(it) }) { i ->
                    shownRecents.getOrNull(i)?.let(viewModel::launch)
                }
            }
            // Camera-follow: while browsing with a controller (Grid zone), keep the
            // selected cover on screen. The grid has leading full-span items (toolbar,
            // search, recents section, All-Games header) before the game cells, so the
            // selected game's lazy-grid index = leading + its row (shelf) / flat index
            // (grid, list). Only scroll when it's actually off-screen so paging through a
            // visible screenful doesn't jitter. (Previously this only ran while searching,
            // so normal browsing never followed the selector.)
            val allGamesHeaderShown = shownRecents.isNotEmpty() &&
                state.initialized && state.visibleGames.isNotEmpty()
            // The cover the pad is on, or none under touch: the index is 0 from the start, so the
            // first cover wore the highlight whether or not a controller was ever used.
            // Only while the selector is in the grid: with it up in Recently Played (or the toolbar,
            // or search) the grid's remembered game drew a second outline, so two games looked
            // selected at once.
            val gridSelected = if (com.armsx2.ui.common.PadInput.active.value && HomeInputController.zone.value == HomeZone.Grid) {
                state.selectedIndex
            } else -1
            LaunchedEffect(state.selectedIndex, state.visibleGames.size, state.layout, HomeInputController.zone.value) {
                if (HomeInputController.zone.value != HomeZone.Grid) return@LaunchedEffect
                // Don't follow (and thus don't scroll away from the top) until the user
                // has actually navigated — otherwise a cold open snaps the grid to the
                // initially-selected cover and hides the toolbar/search/recents header.
                if (!HomeInputController.userNavigated) return@LaunchedEffect
                val sel = state.selectedIndex
                if (sel < 0 || state.visibleGames.isEmpty()) return@LaunchedEffect
                val leading = 1 + // toolbar
                    (if (state.initialized && showSearch) 1 else 0) + // search field
                    (if (shownRecents.isNotEmpty()) 1 else 0) + // recents section
                    (if (allGamesHeaderShown) 1 else 0) // All Games header
                val cols = estimatedColumns.coerceAtLeast(1)
                val target = leading + if (state.layout == LibraryLayout.Shelf) sel / cols else sel
                val vis = gridState.layoutInfo.visibleItemsInfo
                val first = vis.firstOrNull()?.index
                val last = vis.lastOrNull()?.index
                if (first == null || last == null || target < first || target > last) {
                    gridState.animateScrollToItem(target.coerceAtLeast(0))
                }
            }
            // Entering a chrome zone (Toolbar / Search / Recents) scrolls the grid to the
            // very top so those rows are on-screen when focused.
            LaunchedEffect(HomeInputController.zone.value) {
                if (HomeInputController.zone.value != HomeZone.Grid) gridState.animateScrollToItem(0)
            }

            // Keep covers/text out of the display's unsafe edge (cutout / rounded
            // corner) — add the cutout inset to the side padding. The full-bleed
            // shelf/recent rows only negate the base 8dp, so they stop at the safe
            // edge rather than bleeding under the cutout.
            val cutout = WindowInsets.displayCutout.asPaddingValues()
            val ld = LocalLayoutDirection.current

            // Toolbar position is an App setting. At the top it's the first grid item;
            // at the bottom it's a pinned bar (identical rounded-pill shape). The grid
            // reserves the matching inset so nothing hides behind whichever edge it's on.
            val toolbarBottom = ToolbarPositionPreferences.atBottom.value
            LaunchedEffect(toolbarBottom) { HomeInputController.setToolbarAtBottom(toolbarBottom) }
            val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
            val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            val libraryToolbar: @Composable (Boolean) -> Unit = { bottomEdge ->
                // Register the toolbar button actions (left→right order) so the
                // controller's toolbar zone can fire them, and read the highlight
                // state so the focused button lights up.
                HomeInputController.setToolbarActions(
                    listOf(
                        onOpenMenu,
                        { viewModel.refresh() },
                        { viewModel.toggleLayout() },
                        { overflowMenu = true },
                    ),
                )
                // Highlights only while the pad drives the library: under touch the zones and the
                // grid's index still exist (0 from the start), but nobody chose them.
                val tb = HomeInputController.zone.value == HomeZone.Toolbar && com.armsx2.ui.common.PadInput.active.value
                val tbi = HomeInputController.toolbarIndex.intValue
                ArmsTopBar(
                    title = str("games.section.library"),
                    // The firmware compile after setup first: until it ends the core reads no disc,
                    // so titles and covers wait on it, and a scan says nothing about why.
                    subtitle = com.armsx2.FirmwareCompile.progress.value?.let(com.armsx2.FirmwareCompile::headerLine) ?: if (state.scanning) {
                        str("games.scanningRoms")
                    } else {
                        "${str("games.library.totalGames")}: ${state.allGames.size}"
                    },
                    leading = {
                        RoundAction(
                            "☰",
                            str("games.overflow.openNavigation"),
                            onOpenMenu,
                            selected = tb && tbi == 0,
                            framed = true,
                            buttonSize = 44.dp,
                            buttonShape = RoundedCornerShape(14.dp),
                            subtleFrame = true,
                        )
                    },
                    actions = {
                        // Clock + battery, ahead of the buttons so it reads as status rather than
                        // as another control. Deliberately NOT controllerFocusable — it isn't
                        // interactive, and registering it would put a dead stop in the pad's path
                        // through the toolbar.
                        com.armsx2.ui.common.LibraryStatusCluster(
                            // align(): the title block makes the bar taller than this two-line
                            // cluster, so without it the pair sits high relative to the buttons.
                            Modifier.align(Alignment.CenterVertically).padding(end = 6.dp),
                            // Portrait: single compact row so the narrow bar doesn't cram it.
                            compact = LocalConfiguration.current.orientation ==
                                android.content.res.Configuration.ORIENTATION_PORTRAIT,
                        )
                        RoundAction(
                            "↻",
                            str("games.card.refresh"),
                            viewModel::refresh,
                            selected = tb && tbi == 1,
                            framed = false,
                        )
                        RoundAction(
                            when (state.layout) {
                                LibraryLayout.Grid -> "☷"
                                LibraryLayout.List -> "▦"
                                LibraryLayout.Shelf -> "▤"
                            },
                            str("games.toolbar.rows"),
                            viewModel::toggleLayout,
                            selected = tb && tbi == 2,
                            framed = false,
                        )
                        Box {
                            RoundAction(
                                "⋮",
                                str("games.toolbar.more"),
                                { overflowMenu = true },
                                selected = overflowMenu || tb && tbi == 3,
                                framed = false,
                            )
                            LibraryOverflowMenu(
                                expanded = overflowMenu,
                                selectedSort = state.sort,
                                selectedSource = state.sourceFilter,
                                showGridNames = GridLabels.show.value,
                                customNames = com.armsx2.CustomNames.enabled.value,
                                englishTitles = EnglishTitles.enabled.value,
                                showHidden = com.armsx2.HiddenGames.showHidden.value,
                                onOpenCategories = { categoryPicker = true },
                                hasCustomBackground = LibraryBackground.uri.value != null,
                                savedBackgrounds = LibraryBackground.saved.value.size,
                                currentBackground = LibraryBackground.current(),
                                onDismiss = { overflowMenu = false },
                                onOpenNavigation = onOpenMenu,
                                onSort = viewModel::setSort,
                                onSource = viewModel::setSourceFilter,
                                onToggleGridNames = { GridLabels.set(!GridLabels.show.value) },
                                onToggleCustomNames = { com.armsx2.CustomNames.set(!com.armsx2.CustomNames.enabled.value) },
                                onToggleEnglishTitles = { EnglishTitles.set(!EnglishTitles.enabled.value) },
                                onToggleShowHidden = { viewModel.setShowHidden(!com.armsx2.HiddenGames.showHidden.value) },
                                onChangeBackground = { backgroundSheet = true },
                                onViewBackground = { viewingBackground = true },
                                onRemoveBackground = {
                                    // A picture an older version used in place, not copied in, is not ours to delete.
                                    LibraryBackground.current()?.let(LibraryBackground::remove) ?: LibraryBackground.useDefault()
                                },
                                onThemeInfo = { themeInfo = true },
                                onScreensaverDelay = { screensaverDelay = true },
                                onExitApp = { showExitConfirm = true },
                            )
                        }
                    },
                    horizontalPadding = 0.dp,
                    bottomEdge = bottomEdge,
                )
            }
            // Category shelves, resolved once per change rather than per recomposition.
            //
            // The version read has to happen HERE: the grid's item lambdas are not composable
            // scopes, so a snapshot read inside them never subscribes and a newly created or
            // renamed category would not appear until the library was left and re-entered.
            //
            // Hidden while SEARCHING, exactly like Recently Played -- a search should show
            // matches, not matches re-sorted into shelves. List layout is excluded too: it keeps
            // the filter picker, because stacking rows in a one-column list just makes a longer
            // list.
            val categoryVersion = com.armsx2.GameCategories.version.intValue
            val categorySections: List<Pair<String, List<GameInfo>>> = remember(
                categoryVersion, state.visibleGames, state.layout, state.query, state.initialized,
            ) {
                if (state.layout == LibraryLayout.List || state.query.isNotBlank() || !state.initialized) {
                    emptyList()
                } else {
                    com.armsx2.GameCategories.names().mapNotNull { name ->
                        val members = com.armsx2.GameCategories.membersOf(name)
                        // Resolved against the games actually in the library, so a category still
                        // holding something since deleted reads as fewer games rather than an
                        // empty shelf with a title over it.
                        val games = state.visibleGames.filter { g ->
                            g.settingsKey?.let { it in members } == true
                        }
                        if (games.isEmpty()) null else name to games
                    }
                }
            }
            val librarySearch: @Composable (Modifier) -> Unit = { modifier ->
                SearchField(
                    value = state.query,
                    onClick = { LibraryKeyboard.open(viewModel.state.value.query, viewModel::setQuery, searchPlaceholder) },
                    placeholder = searchPlaceholder,
                    modifier = modifier,
                    selected = HomeInputController.zone.value == HomeZone.Search && com.armsx2.ui.common.PadInput.active.value,
                    onClear = if (state.query.isNotEmpty()) { { viewModel.setQuery("") } } else null,
                )
            }
            // With the toolbar at the bottom, the search field sits just above it instead of
            // scrolling away with the top of the grid, and the pair stands a little off the
            // bottom edge, nearer the thumb.
            val searchPinned = toolbarBottom && state.initialized && showSearch
            LazyVerticalGrid(
                columns = columns,
                state = gridState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = 8.dp + cutout.calculateStartPadding(ld),
                    end = 8.dp + cutout.calculateEndPadding(ld),
                    top = if (toolbarBottom) statusBarTop + 8.dp else 0.dp,
                    bottom = if (toolbarBottom) {
                        navBarBottom + 72.dp + BottomBarLift + if (searchPinned) 64.dp else 0.dp
                    } else 16.dp,
                ),
                horizontalArrangement = Arrangement.spacedBy(9.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (!toolbarBottom) {
                    item(span = { GridItemSpan(maxLineSpan) }) { libraryToolbar(false) }
                }
                if (state.initialized && showSearch && !toolbarBottom) {
                    item(span = { GridItemSpan(maxLineSpan) }) { librarySearch(Modifier.fillMaxWidth()) }
                }

                if (shownRecents.isNotEmpty()) {
                    val recentsSelected = HomeInputController.zone.value == HomeZone.Recents && com.armsx2.ui.common.PadInput.active.value
                    val recentSel = if (recentsSelected) HomeInputController.recentIndex.intValue else -1
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                // In shelf view nudge the header right so it lines up with
                                // the first cover's left edge (the shelf's 12dp inset).
                                SectionTitle(
                                    str("games.section.recentlyPlayed"),
                                    modifier = Modifier.padding(
                                        start = if (state.layout == LibraryLayout.Shelf) 4.dp else 0.dp,
                                    ),
                                )
                                Spacer(Modifier.width(10.dp))
                                val clearAll = { showClearRecentsConfirm = true }
                                LaunchedEffect(Unit) { HomeInputController.setClearAll(clearAll) }
                                // Its outline is the library selector's (Up from the Recently
                                // Played row), not Compose focus's: Compose put focus on this, the
                                // library's first focusable control, by itself, and its ring then
                                // stayed on while the selector was somewhere else.
                                val clearAllSelected = recentsSelected && HomeInputController.clearAllSelected.value
                                Surface(
                                    onClick = clearAll,
                                    modifier = Modifier
                                        .controllerFocusable(
                                            controllerId = "home.recents.clearAll",
                                            shape = RoundedCornerShape(12.dp),
                                            onConfirm = clearAll,
                                            ring = false,
                                        )
                                        .then(
                                            if (clearAllSelected) Modifier
                                                .border(3.dp, Color(0xFF3DA5FF).copy(alpha = 0.30f), RoundedCornerShape(12.dp))
                                                .border(1.5.dp, Color(0xFF3DA5FF), RoundedCornerShape(12.dp))
                                            else Modifier,
                                        ),
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                                ) {
                                    Text(
                                        str("games.recent.clearAll"),
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            Spacer(Modifier.height(9.dp))
                            if (state.layout == LibraryLayout.Shelf) {
                                // Same frosted-glass plank as All Games (bagas: one
                                // shelf design everywhere).
                                GameShelf(
                                    games = shownRecents,
                                    shelfRes = R.drawable.shelf_frosted,
                                    coverWidth = ((if (compact) 84f else 100f) * coverScale).dp,
                                    scroll = true,
                                    selectedIndex = recentSel,
                                    onLaunch = { viewModel.launch(it) },
                                    onDetails = { menuGame = it },
                                    modifier = Modifier.layout { measurable, constraints ->
                                        val edge = 8.dp.roundToPx()
                                        val placeable = measurable.measure(
                                            constraints.copy(
                                                minWidth = constraints.maxWidth + edge * 2,
                                                maxWidth = constraints.maxWidth + edge * 2,
                                            ),
                                        )
                                        layout(constraints.maxWidth, placeable.height) { placeable.placeRelative(-edge, 0) }
                                    },
                                )
                            } else {
                                val recentsRowState = rememberLazyListState()
                                LaunchedEffect(recentSel) {
                                    if (recentSel >= 0) recentsRowState.animateScrollToItem(recentSel)
                                }
                                LazyRow(
                                    state = recentsRowState,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .layout { measurable, constraints ->
                                            val edge = 8.dp.roundToPx()
                                            val placeable = measurable.measure(
                                                constraints.copy(
                                                    minWidth = constraints.minWidth + edge * 2,
                                                    maxWidth = constraints.maxWidth + edge * 2,
                                                ),
                                            )
                                            layout(constraints.maxWidth, placeable.height) {
                                                placeable.placeRelative(-edge, 0)
                                            }
                                        },
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp),
                                ) {
                                    itemsIndexed(shownRecents, key = { _, g -> g.uri.toString() }) { index, game ->
                                        RecentGameCard(
                                            game = game,
                                            selected = index == recentSel,
                                            onClick = { viewModel.launch(game) },
                                            onDetails = { menuGame = game },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // One shelf per category, above the full library. Creating a category changed
                // nothing visible here before -- it only ever showed up inside the filter picker,
                // which read as the category not having been created at all.
                categorySections.forEach { (categoryName, categoryGames) ->
                    item(span = { GridItemSpan(maxLineSpan) }, key = "category-$categoryName") {
                        Column {
                            SectionTitle(
                                categoryName,
                                detail = categoryGames.size.toString(),
                                modifier = Modifier
                                    // In shelf view nudge the header right so it lines up with
                                    // the first cover's left edge (the shelf's inset).
                                    .padding(start = if (state.layout == LibraryLayout.Shelf) 4.dp else 0.dp)
                                    .combinedClickable(
                                        onClick = {},
                                        // The same affordance the picker's rows have: rename,
                                        // with delete behind it.
                                        onLongClick = { renameCategory = categoryName },
                                    ),
                            )
                            Spacer(Modifier.height(9.dp))
                            if (state.layout == LibraryLayout.Shelf) {
                                GameShelf(
                                    games = categoryGames,
                                    shelfRes = R.drawable.shelf_frosted,
                                    coverWidth = ((if (compact) 84f else 100f) * coverScale).dp,
                                    scroll = true,
                                    onLaunch = { viewModel.launch(it) },
                                    onDetails = { menuGame = it },
                                    // Bleed past the grid's 8dp side padding so the glass shelf
                                    // reaches both screen edges instead of floating inset.
                                    modifier = Modifier.layout { measurable, constraints ->
                                        val edge = 8.dp.roundToPx()
                                        val placeable = measurable.measure(
                                            constraints.copy(
                                                minWidth = constraints.maxWidth + edge * 2,
                                                maxWidth = constraints.maxWidth + edge * 2,
                                            ),
                                        )
                                        layout(constraints.maxWidth, placeable.height) {
                                            placeable.placeRelative(-edge, 0)
                                        }
                                    },
                                )
                            } else {
                                LazyRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp),
                                ) {
                                    itemsIndexed(categoryGames, key = { _, g -> g.uri.toString() }) { _, game ->
                                        RecentGameCard(
                                            game = game,
                                            selected = false,
                                            onClick = { viewModel.launch(game) },
                                            onDetails = { menuGame = game },
                                        )
                                    }
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                        }
                    }
                }

                // Separate the Recently Played shelf from the full library with an
                // "All Games" header so the two rows don't run together.
                if (shownRecents.isNotEmpty() && state.initialized && state.visibleGames.isNotEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 8.dp),
                            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.34f),
                        )
                    }
                }

                if (!state.initialized) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Box(Modifier.fillMaxWidth().height(240.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    }
                } else if (state.visibleGames.isEmpty()) {
                    emptyLibrary(state.query.isBlank())
                } else if (state.layout == LibraryLayout.Shelf) {
                    // Fill each plank: chunk by how many covers fit the shelf width.
                    val shelfCoverW = ((if (compact) 84f else 100f) * coverScale).dp
                    val perShelf = (maxWidth.value / (shelfCoverW.value + 20f)).toInt().coerceIn(3, 8)
                    val shelfRows = state.visibleGames.chunked(perShelf)
                    items(
                        shelfRows.size,
                        span = { GridItemSpan(maxLineSpan) },
                        key = { "shelf_$it" },
                    ) { rowIndex ->
                        GameShelf(
                            games = shelfRows[rowIndex],
                            shelfRes = R.drawable.shelf_frosted,
                            coverWidth = shelfCoverW,
                            scroll = false,
                            // Every row lays out on the same perShelf-slot grid, so a
                            // short last row keeps its covers packed left in sequence.
                            slotsPerRow = perShelf,
                            selectedIndex = gridSelected,
                            startIndex = rowIndex * perShelf,
                            onLaunch = { viewModel.launch(it) },
                            onDetails = { menuGame = it },
                            // Bleed past the grid's 8dp side padding so the glass shelf
                            // reaches both screen edges instead of floating inset.
                            modifier = Modifier.layout { measurable, constraints ->
                                val edge = 8.dp.roundToPx()
                                val placeable = measurable.measure(
                                    constraints.copy(
                                        minWidth = constraints.maxWidth + edge * 2,
                                        maxWidth = constraints.maxWidth + edge * 2,
                                    ),
                                )
                                layout(constraints.maxWidth, placeable.height) { placeable.placeRelative(-edge, 0) }
                            },
                        )
                    }
                } else {
                    itemsIndexed(
                        state.visibleGames,
                        key = { _, game -> game.uri.toString() },
                        contentType = { _, _ -> state.layout.name },
                    ) { index, game ->
                        if (state.layout == LibraryLayout.Grid) {
                            GameGridCard(
                                game = game,
                                selected = index == gridSelected,
                                onSelect = { viewModel.setSelection(index) },
                                onLaunch = { viewModel.launch(game) },
                                onDetails = { menuGame = game },
                            )
                        } else {
                            GameListCard(
                                game = game,
                                selected = index == gridSelected,
                                onClick = { viewModel.setSelection(index); viewModel.launch(game) },
                                onDetails = { menuGame = game },
                            )
                        }
                    }
                }
            }

            // Pinned bottom toolbar (App setting) — same rounded-pill component as the
            // top placement. Match the top's width by applying the SAME side inset the
            // grid's contentPadding gives the top bar (8dp + display cutout); otherwise
            // the bottom bar spans edge-to-edge and reads wider than the top.
            if (toolbarBottom) {
                Column(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(
                            start = 8.dp + cutout.calculateStartPadding(ld),
                            end = 8.dp + cutout.calculateEndPadding(ld),
                            bottom = BottomBarLift,
                        ),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (searchPinned) librarySearch(Modifier.fillMaxWidth())
                    libraryToolbar(true)
                }
            }
        }
        // The keyboard is hosted once in WindowImpl, above every surface — hosting it here as
        // well would draw it twice, and a per-screen host is what made it invisible from
        // Settings (a nav destination that unmounts this screen).
    }
    }

    // Exit ARMSX3?, from the library's menu. An overlay for the reason below: as an AlertDialog a
    // controller could not reach Cancel or Exit.
    if (showExitConfirm) {
        com.armsx2.ui.common.ConfirmOverlay(
            title = str("games.exit.title"),
            message = str("games.exit.message"),
            confirmLabel = str("games.toolbar.exit"),
            destructive = true,
            idPrefix = "exit-app",
            onConfirm = {
                showExitConfirm = false
                MainActivityRuntime.exitApp()
            },
            onDismiss = { showExitConfirm = false },
        )
    }

    // Sits outside the grid so it draws over the whole library. Not an AlertDialog — a Compose
    // dialog is its own window and would swallow the D-pad, and this has to be pad-navigable.
    if (showClearRecentsConfirm) {
        com.armsx2.ui.common.ConfirmOverlay(
            title = str("games.recent.clearAll.title"),
            message = str("games.recent.clearAll.message"),
            confirmLabel = str("games.recent.clearAll"),
            destructive = true,
            idPrefix = "clear-recents",
            onConfirm = {
                viewModel.clearRecent()
                showClearRecentsConfirm = false
            },
            onDismiss = { showClearRecentsConfirm = false },
        )
    }

    // Tapping a licence-locked game asks for the key instead of booting into a failure.
    // ConfirmOverlay rather than a Compose Dialog for the reason given above: this has to stay
    // reachable from a controller, and a dialog window swallows the D-pad.
    com.armsx2.LicencePrompt.game.value?.let { game ->
        com.armsx2.ui.common.ConfirmOverlay(
            title = str("games.locked.title"),
            message = str("games.locked.message").format(game.displayTitle(EnglishTitles.enabled.value)),
            confirmLabel = str("games.installLicence"),
            idPrefix = "install-licence",
            onConfirm = {
                // Same picker the context menu opens, so both routes share one flow.
                licenceGame = game
                com.armsx2.LicencePrompt.clear()
            },
            onDismiss = { com.armsx2.LicencePrompt.clear() },
        )
    }

    // A package tile was tapped. Installing is not undoable without a manual uninstall, and a
    // library tap is an easy thing to do by accident, so it asks. ConfirmOverlay rather than a
    // Compose Dialog for the same reason as the licence prompt: a dialog window eats the D-pad.
    viewModel.pendingInstall.value?.let { game ->
        var deleteSource by remember(game.uri) { mutableStateOf(false) }
        val running = viewModel.installing.value

        com.armsx2.ui.common.ConfirmOverlay(
            title = str("library.install.title"),
            message = viewModel.installMessage.value
                ?: if (running) str("library.install.running")
                else str("library.install.message")
                    .format(game.displayTitle(EnglishTitles.enabled.value)),
            confirmLabel = if (running) str("library.install.running.short")
            else str("packages.updates.installThis"),
            idPrefix = "install-package",
            confirmEnabled = !running,
            extra = { layer ->
                // Offered, never assumed: the .pkg is the user's file and it is the only copy
                // they have if the install ever needs repeating.
                val toggle = { if (!running) deleteSource = !deleteSource }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .controllerFocusable(
                            controllerId = "$layer.deleteSource",
                            layer = layer,
                            onConfirm = toggle,
                        )
                        .clickable(enabled = !running, onClick = toggle)
                        .padding(vertical = 4.dp),
                ) {
                    Checkbox(checked = deleteSource, onCheckedChange = { toggle() }, enabled = !running)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        str("library.install.deleteSource"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            onConfirm = { viewModel.confirmInstall(game, deleteSource) },
            onDismiss = { viewModel.dismissInstall() },
        )
    }

    menuGame?.let { game ->
        // Tri-state on purpose: null while identifying, blank when the image cannot be identified.
        // produceState alone cannot tell those apart — both are null — so an unidentifiable game
        // would sit on "…" forever, reading as still-loading when it is actually unknown.
        val menuCRC by androidx.compose.runtime.produceState<String?>(initialValue = null, game.uri) {
            value = com.armsx2.DiscIdentity.resolve(game.uri, game.serial) ?: ""
        }
        ModalBottomSheet(onDismissRequest = { menuGame = null }) {
            SonyPadKeysHere()
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 8.dp, end = 8.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    game.displayTitle(EnglishTitles.enabled.value),
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                )
                // Serial and CRC — the two halves of a <SERIAL>_<CRC>.pnach filename.
                val identity = buildList {
                    game.serial?.takeIf { it.isNotBlank() }?.let(::add)
                    add("CRC " + when (menuCRC) {
                        null -> "…"   // still identifying
                        "" -> "—"     // identified as unknown
                        else -> menuCRC
                    })
                }.joinToString("  ·  ")
                Text(
                    identity,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
                // Opened with the controller: focus the first row, so the D-pad starts here
                // instead of spending its first press finding the menu.
                val playFocus = remember { FocusRequester() }
                LaunchedEffect(game.uri) {
                    if (menuFromPad) {
                        menuFromPad = false
                        withFrameNanos { }
                        runCatching { playFocus.requestFocus() }
                    }
                }
                GameMenuAction("▶", str("action.play"), Modifier.focusRequester(playFocus)) {
                    menuGame = null
                    viewModel.launch(game)
                }
                // Straight into a save state. Loading one in game reboots from the state file, so
                // starting the game first and loading over it compiled everything twice; the list
                // this opens boots the state itself. Offered only when the game has one, since a
                // row that opens onto nothing is worse than no row.
                val hasStates by androidx.compose.runtime.produceState(false, game.serial) {
                    value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        com.armsx2.ui.saves.slotStatesFor(context, game.serial).isNotEmpty()
                    }
                }
                if (hasStates && !game.extension.equals("pkg", ignoreCase = true)) {
                    GameMenuAction("💾", str("games.loadState")) {
                        menuGame = null
                        com.armsx2.navigation.UiNavigator.navigate(com.armsx2.navigation.AppRoute.SaveManager(game))
                    }
                }
                GameMenuAction("⚙", str("action.settings")) {
                    menuGame = null
                    onOpenGameSettings(game)
                }
                if (com.armsx2.GameArt.allowed(game.serial)) {
                    GameMenuAction("🖼", str("games.art")) {
                        artGame = game
                        menuGame = null
                    }
                }
                // Pin to the launcher (issue #242). The action was lost when this menu was
                // rebuilt, leaving HomeShortcuts with no call site at all (issue #335).
                // pin() returns false only when the launcher can't pin — surface that.
                // Only for a game with a serial: categories are keyed on it, so a disc we could
                // not identify has nothing stable to file under.
                if (!game.settingsKey.isNullOrBlank()) {
                    GameMenuAction("🏷", str("games.categories")) {
                        categoriesGame = game
                        menuGame = null
                    }
                }
                // Per-game cache clear, the quick way to reset one misbehaving title without
                // touching another that has an hour of PPU compilation banked.
                //
                // One action, because for a single title the three caches are one thing on disk:
                // shaders_cache/ and the SPU caches live INSIDE ppu-<hash>-EBOOT.BIN, so clearing
                // this game's PPU necessarily takes its SPU and shaders with it. Splitting them
                // here would offer two buttons that cannot do what their names imply. The settings
                // screen keeps its separate PPU/SPU rows, where SPU alone can still be cleared.
                val cacheStopFirst = str("perf.clearCache.stopFirst")
                GameMenuAction("\uD83E\uDDF9", str("games.clearCache")) {
                    menuGame = null
                    // Refuse while anything is running, before asking: the live VM holds these
                    // files open and is still writing to them.
                    if (MainActivityRuntime.eState.value != EmuState.STOPPED) {
                        Toast.makeText(context, cacheStopFirst, Toast.LENGTH_SHORT).show()
                    } else {
                        clearCacheGame = game
                    }
                }
                val addToHomeFailed = str("games.addToHome.unsupported")
                GameMenuAction("📌", str("games.addToHome")) {
                    menuGame = null
                    // pin() fetches the cover first, normally from the library's image cache.
                    backgroundScope.launch {
                        if (!com.armsx2.HomeShortcuts.pin(context, game))
                            Toast.makeText(context, addToHomeFailed, Toast.LENGTH_LONG).show()
                    }
                }
                // Only offered when the game is actually in Recently Played — this drops
                // just this one entry, unlike the library-wide "Show Recently Played" toggle.
                if (state.recentGames.any { it.uri == game.uri }) {
                    GameMenuAction("🕐", str("games.removeRecent")) {
                        viewModel.removeFromRecent(game)
                        menuGame = null
                    }
                }
                // Only for a game the core said it cannot decrypt. Offering it on every game
                // would invite installing a licence against a title it does not belong to.
                if (game.locked) {
                    GameMenuAction("🔑", str("games.installLicence")) {
                        licenceGame = game
                        menuGame = null
                    }
                }
                val hidden = com.armsx2.HiddenGames.isHidden(game)
                GameMenuAction(if (hidden) "◍" else "🚫", str(if (hidden) "games.unhide" else "games.hide")) {
                    viewModel.setHidden(game, !hidden)
                    menuGame = null
                }
            }
        }
    }

    // The long-press menu's cache clear asks first, like the settings rows: the game's next boot
    // recompiles everything, which can take a long while.
    clearCacheGame?.let { game ->
        val cacheStopFirst = str("perf.clearCache.stopFirst")
        val cacheNoSerial = str("games.clearCache.noSerial")
        val cacheEmpty = str("games.clearCache.empty")
        val cacheDone = str("perf.clearCache.done")
        AlertDialog(
            onDismissRequest = { clearCacheGame = null },
            title = { Text(game.displayTitle(EnglishTitles.enabled.value)) },
            text = { Text(str("perf.clearPpuCache.confirmGame")) },
            confirmButton = {
                TextButton(onClick = {
                    clearCacheGame = null
                    val dir = com.armsx2.cache.titleCacheDir(context, game.serial)
                    val message = when {
                        // Again here, in case a game started while the dialog was open.
                        MainActivityRuntime.eState.value != EmuState.STOPPED -> cacheStopFirst
                        dir == null -> cacheNoSerial
                        !dir.isDirectory -> cacheEmpty
                        else -> {
                            val (count, bytes) = com.armsx2.cache.clearRecompilerCache(dir, spuOnly = false)
                            if (count > 0) cacheDone.format(count, com.armsx2.cache.formatBytes(bytes))
                            else cacheEmpty
                        }
                    }
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }) { Text(str("action.delete")) }
            },
            dismissButton = {
                TextButton(onClick = { clearCacheGame = null }) { Text(str("action.cancel")) }
            },
        )
    }

    // The game IS needed, when we have it. A RAP's filename is only conventionally the content
    // id it unlocks: one saved as "license(1).rap" or renamed on the way over installs under a
    // name nothing looks for, so the install reports success and the game stays locked. Asking
    // the game's own EBOOT for the id gets it right whatever the file is called.
    // Assign categories. Stays OPEN as boxes are ticked, because filing a game usually means
    // more than one, and typing a name both creates the category and files this game into it --
    // which is invariably why someone types one while looking at a game.
    // A game's own XMB icon, background and music: picked through the system's picker and kept in
    // the app's files (GameArt), never in the game's folder or image. Stays open so all three can be
    // set in one go; each "use the game's own" row shows once something has been chosen.
    artGame?.let { game ->
        val serial = game.serial
        var pickKind by remember(game.uri) { mutableStateOf<com.armsx2.GameArt.Kind?>(null) }
        val artFailed = str("games.art.failed")
        val artPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val kind = pickKind ?: return@rememberLauncherForActivityResult
            pickKind = null
            if (uri != null) backgroundScope.launch {
                val done = withContext(Dispatchers.IO) {
                    runCatching { com.armsx2.ui.xmb.readPickedArt(context, uri) }.getOrNull()
                        ?.let { (bytes, ext) -> com.armsx2.GameArt.set(serial, kind, bytes, ext) } == true
                }
                if (!done) Toast.makeText(context, artFailed, Toast.LENGTH_SHORT).show()
            }
        }
        fun pick(kind: com.armsx2.GameArt.Kind) {
            pickKind = kind
            val types = if (kind == com.armsx2.GameArt.Kind.MUSIC) arrayOf("audio/*") else arrayOf("image/*")
            com.armsx2.ui.common.SystemPickers.launchWithFallback(artPicker, types) { pickKind = null }
        }
        com.armsx2.GameArt.version.intValue // redraw as each is set or reset
        ModalBottomSheet(onDismissRequest = { artGame = null }) {
            SonyPadKeysHere()
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(start = 8.dp, end = 8.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    str("games.art"),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                )
                Text(
                    game.displayTitle(EnglishTitles.enabled.value),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
                Text(
                    str("games.art.desc"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
                GameMenuAction("🖼", str("games.art.cover")) { pick(com.armsx2.GameArt.Kind.COVER) }
                GameMenuAction("🌄", str("games.art.background")) { pick(com.armsx2.GameArt.Kind.BACKGROUND) }
                GameMenuAction("🎵", str("games.art.music")) { pick(com.armsx2.GameArt.Kind.MUSIC) }
                for ((kind, label) in listOf(
                    com.armsx2.GameArt.Kind.COVER to str("games.art.cover.reset"),
                    com.armsx2.GameArt.Kind.BACKGROUND to str("games.art.background.reset"),
                    com.armsx2.GameArt.Kind.MUSIC to str("games.art.music.reset"),
                )) {
                    if (com.armsx2.GameArt.has(serial, kind)) {
                        GameMenuAction("↩", label) {
                            backgroundScope.launch { withContext(Dispatchers.IO) { com.armsx2.GameArt.clear(serial, kind) } }
                        }
                    }
                }
            }
        }
    }

    categoriesGame?.let { game ->
        val key = game.settingsKey
        var newName by remember(game.uri) { mutableStateOf("") }
        com.armsx2.GameCategories.version.intValue // recompose as boxes are ticked
        ModalBottomSheet(onDismissRequest = { categoriesGame = null }) {
            SonyPadKeysHere()
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(start = 8.dp, end = 8.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    str("games.categories"),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                )
                Text(
                    game.displayTitle(EnglishTitles.enabled.value),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
                val mine = com.armsx2.GameCategories.categoriesFor(key)
                for (name in com.armsx2.GameCategories.names()) {
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .clickable { com.armsx2.GameCategories.setMembership(key, name, name !in mine) }
                            .padding(horizontal = 8.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = name in mine,
                            onCheckedChange = { com.armsx2.GameCategories.setMembership(key, name, it) },
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(name, style = MaterialTheme.typography.bodyLarge)
                    }
                }
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text(str("games.categories.new")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
                )
                TextButton(
                    onClick = {
                        val trimmed = newName.trim()
                        if (trimmed.isNotEmpty()) {
                            com.armsx2.GameCategories.setMembership(key, trimmed, true)
                            newName = ""
                            viewModel.refreshCategories()
                        }
                    },
                    enabled = newName.isNotBlank(),
                    modifier = Modifier.padding(horizontal = 8.dp),
                ) { Text(str("games.categories.add")) }
            }
        }
    }

    if (backgroundSheet) {
        BackgroundSheet(
            saved = LibraryBackground.saved.value,
            current = LibraryBackground.current(),
            customShown = LibraryBackground.uri.value != null,
            onSelect = { LibraryBackground.select(it); backgroundSheet = false },
            onAdd = {
                backgroundSheet = false
                backgroundPicker.launch(arrayOf("image/*", "application/octet-stream"))
            },
            onRemove = { removingBackground = it },
            onDismiss = { backgroundSheet = false },
        )
    }
    removingBackground?.let { entry ->
        AlertDialog(
            onDismissRequest = { removingBackground = null },
            title = { Text(entry.name) },
            confirmButton = {
                TextButton(onClick = {
                    LibraryBackground.remove(entry)
                    removingBackground = null
                }) { Text(str("games.background.remove")) }
            },
            dismissButton = {
                TextButton(onClick = { removingBackground = null }) { Text(str("action.cancel")) }
            },
        )
    }
    if (themeInfo) {
        AlertDialog(
            onDismissRequest = { themeInfo = false },
            title = { Text(str("games.background.themeInfo.title")) },
            text = { Text(str("games.background.themeInfo.body")) },
            confirmButton = {
                TextButton(onClick = { themeInfo = false }) { Text(str("action.ok")) }
            },
        )
    }
    com.armsx2.FirmwareCompile.progress.value?.let { FirmwareCompileDialog(it) }
    if (screensaverDelay) {
        val minutesText = str("app.screensaver.minutes")
        AlertDialog(
            onDismissRequest = { screensaverDelay = false },
            text = {
                com.armsx2.ui.settings.IntSliderRow(
                    label = str("app.screensaver.delay"),
                    value = LibraryScreensaver.minutes.value,
                    min = LibraryScreensaver.MIN_MINUTES,
                    max = LibraryScreensaver.MAX_MINUTES,
                    description = str("app.screensaver.delay.desc"),
                    valueFormatter = { minutesText.format(it) },
                    onChange = LibraryScreensaver::setMinutes,
                )
            },
            confirmButton = {
                TextButton(onClick = { screensaverDelay = false }) { Text(str("action.ok")) }
            },
        )
    }
    if (com.armsx2.CoverSource.editing.value) {
        CoverSourceSheet(onDismiss = { com.armsx2.CoverSource.editing.value = false })
    }

    // Pick the active category. A sheet, not a DropdownMenu, so it stays controller-navigable.
    // Long-press a row to rename or delete it -- there is no separate management screen.
    if (categoryPicker) {
        com.armsx2.GameCategories.version.intValue
        ModalBottomSheet(onDismissRequest = { categoryPicker = false }) {
            SonyPadKeysHere()
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(start = 8.dp, end = 8.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    str("games.categories"),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                )
                // "All games" is not a category: it clears the filter, and long-pressing it does
                // nothing because there is nothing to rename or delete.
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .clickable { viewModel.setCategoryFilter(null); categoryPicker = false }
                        .padding(horizontal = 8.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        str("games.categories.all"),
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (state.categoryFilter == null) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurface,
                    )
                }
                for (name in com.armsx2.GameCategories.names()) {
                    val count = state.allGames.count { g ->
                        g.settingsKey?.let { it in com.armsx2.GameCategories.membersOf(name) } == true
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .combinedClickable(
                                onClick = { viewModel.setCategoryFilter(name); categoryPicker = false },
                                onLongClick = { renameCategory = name },
                            )
                            .padding(horizontal = 8.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            name,
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (state.categoryFilter == name) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        // Counted against the games actually present, so a category still holding
                        // something since deleted reads as fewer rather than showing an empty list.
                        Text(
                            "$count",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }

    renameCategory?.let { name ->
        var draft by remember(name) { mutableStateOf(name) }
        AlertDialog(
            onDismissRequest = { renameCategory = null },
            title = { Text(str("games.categories.rename")) },
            text = {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val to = draft.trim()
                    if (to.isNotEmpty() && to != name) {
                        com.armsx2.GameCategories.rename(name, to)
                        // Rename FOLLOWS the filter: otherwise the user is silently dumped back to
                        // All Games because the name they were looking at stopped existing.
                        if (state.categoryFilter == name) viewModel.setCategoryFilter(to)
                        viewModel.refreshCategories()
                    }
                    renameCategory = null
                }) { Text(str("action.ok")) }
            },
            dismissButton = {
                TextButton(onClick = { deleteCategory = name; renameCategory = null }) {
                    Text(str("games.categories.delete"))
                }
            },
        )
    }

    deleteCategory?.let { name ->
        AlertDialog(
            onDismissRequest = { deleteCategory = null },
            title = { Text(str("games.categories.delete")) },
            // Says what it does NOT do. Without that line "Delete category" reads like it might
            // remove the games, which is the one outcome that cannot be undone from here.
            text = { Text(name + "\n\n" + str("games.categories.deleteNote")) },
            confirmButton = {
                TextButton(onClick = {
                    com.armsx2.GameCategories.delete(name)
                    if (state.categoryFilter == name) viewModel.setCategoryFilter(null)
                    viewModel.refreshCategories()
                    deleteCategory = null
                }) { Text(str("action.ok")) }
            },
            dismissButton = {
                TextButton(onClick = { deleteCategory = null }) { Text(str("action.cancel")) }
            },
        )
    }

    if (licenceGame != null) {
        // Resolved during composition: str() is @Composable and cannot be called from the
        // pick callback, the same reason games.addToHome.unsupported is hoisted above.
        val installedMsg = str("games.installLicence.done")
        val failedMsg = str("games.installLicence.failed")
        FileBrowserDialog(
            title = str("games.installLicence.title"),
            // .rap only. An EDAT is a licence too, but it carries its own content id and
            // installs through the package screen's native path; this button exists for the
            // key that belongs to THIS game.
            extensions = setOf("rap"),
            onPick = { file ->
                val gamePath = licenceGame?.uri?.path
                licenceGame = null
                val ok = com.armsx2.data.library.Licences
                    .installRapForGame(context, file, gamePath)
                Toast.makeText(context, if (ok) installedMsg else failedMsg, Toast.LENGTH_LONG).show()
                // The folder set is unchanged, so only the lock state is stale — nothing else
                // would prompt a rescan.
                if (ok) viewModel.refreshAfterLicenceInstall()
            },
            onDismiss = { licenceGame = null },
        )
    }
}

@Composable
private fun GameMenuAction(glyph: String, label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    // A controller moves focus through these rows (Triangle opens the menu); the focused one
    // takes the accent outline, since the default focus tint is too faint to follow.
    var focused by remember { mutableStateOf(false) }
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = if (focused) BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
        else BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(glyph, color = MaterialTheme.colorScheme.primary, fontSize = 20.sp)
            Text(label, style = MaterialTheme.typography.titleMedium)
        }
    }
}

/**
 * The library's background as the library draws it, under its scrim: by default the XMB wave, or
 * one solid colour, or Flurry or another saver; otherwise the user's picture, a PS3 theme's
 * slideshow, or a theme's scene played live over its still.
 */
@Composable
internal fun LibraryBackdrop() {
    val context = LocalContext.current
    // XMB mode has a background of its own: the XMB theme's, or the console's wave in its colour.
    if (com.armsx2.ui.xmb.XmbMode.active.value) {
        // The boot animation is the console's own, on its wave, whatever the theme.
        val theme = com.armsx2.ui.xmb.XmbTheme.entry()?.takeUnless { com.armsx2.ui.xmb.XmbMode.booting.value }
        if (theme == null) {
            // The boot animation is the console's, on its wave, whatever the background. One call
            // for the wave, booting or not: two had the boot's wave view thrown away as the boot
            // ended and a new one started, which showed the still behind it (a blue flash) and
            // began the wave again.
            val booting = com.armsx2.ui.xmb.XmbMode.booting.value
            when {
                // The XMB's colour with no wave over it.
                !booting && LibraryBackground.solid.value -> LibrarySolidBackground(Modifier.fillMaxSize())
                !booting && LibraryBackground.flurry.value -> SaverBackdrop()
                !booting && LibraryBackground.animated2D.value -> LibraryWaveBackground(Modifier.fillMaxSize())
                else -> XmbWave()
            }
        } else {
            SavedBackdrop(Uri.fromFile(theme.picture).toString(), theme.slideshow, theme.scene)
        }
        return
    }
    val libraryBg = LibraryBackground.uri.value
    if (libraryBg == null) {
        // Default: the live PS3-XMB wave (XmbGlView — a GLES3 port of linkev's
        // grid-displacement mesh, matching iOS). When GL can't init — older Mali without
        // float-texture filtering, or any EGL failure — we fall back to LibraryWaveBackground,
        // a procedural PPSSPP-style animated background drawn on the hardware 2D Canvas (no
        // GLES3, runs anywhere) that reads the SAME colour prefs as the GL wave, so Mali users
        // finally get an animated, recolourable backdrop instead of the old fixed GIF. The
        // bundled still is the cheap floor shown during GL startup (and, once the wave is up,
        // sits hidden behind it). Custom backgrounds below override all of this.
        if (LibraryBackground.solid.value) {
            // One plain colour, nothing moving (ARMSX2 issue #1094).
            LibrarySolidBackground(Modifier.fillMaxSize())
        } else if (LibraryBackground.flurry.value) {
            SaverBackdrop()
        } else if (LibraryBackground.animated2D.value) {
            // User opted into the lightweight 2D animated wave everywhere (#Luminz) — the same
            // backdrop GL-fail devices get; skip the GLES3 XmbGlView entirely.
            LibraryWaveBackground(Modifier.fillMaxSize())
        } else {
            XmbWave()
        }
    } else {
        SavedBackdrop(libraryBg, LibraryBackground.slideshow.value, LibraryBackground.scene.value)
    }
}

/**
 * The chosen screensaver (Flurry and the rest), in the same shell as the XMB wave: if GL cannot
 * come up we get the 2D backdrop rather than a hole, exactly as XmbGlView does. Keyed on the
 * selection: an AndroidView factory runs once, so without this switching saver or preset would
 * leave the old one running.
 */
@Composable
private fun SaverBackdrop() {
    val kind = LibraryBackground.saverKind.value
    val preset = if (kind == 0) LibraryBackground.flurryPreset.value else LibraryBackground.rssPreset.value
    androidx.compose.runtime.key(kind, preset) {
        var saverGl by remember { mutableStateOf<Boolean?>(null) }
        if (saverGl == false) {
            LibraryWaveBackground(Modifier.fillMaxSize())
        } else {
            AndroidView(
                factory = {
                    SaverGlView(it, LibraryBackground.currentSpec()).apply {
                        onGlStatus = { ok -> saverGl = ok }
                    }
                },
                modifier = Modifier.fillMaxSize(),
                onRelease = { it.stop() },
            )
        }
    }
}

/** The live XMB wave, over the colours of its first frame while GL starts, or the 2D wave when GL cannot. */
@Composable
private fun XmbWave() {
    var xmbGlState by remember { mutableStateOf<Boolean?>(null) } // null=starting, true=up, false=failed
    val floor = waveFloor()
    if (xmbGlState == false) {
        LibraryWaveBackground(Modifier.fillMaxSize())
    } else if (floor != null) {
        // The bundled still is the built-in blue wave, and under a wave in other colours it flashed
        // up each time a wave view started again: XMB mode back from a game, the screensaver coming
        // and going. A CSS angle, 0 up and clockwise, over the screen's projection onto it, as
        // XmbOriginalColors.shaderDirection gives the wave.
        Canvas(Modifier.fillMaxSize()) {
            val a = Math.toRadians(floor.angleDeg.toDouble())
            val dx = kotlin.math.sin(a).toFloat()
            val dy = -kotlin.math.cos(a).toFloat()
            val half = (kotlin.math.abs(size.width * dx) + kotlin.math.abs(size.height * dy)) / 2f
            drawRect(
                Brush.linearGradient(
                    listOf(floor.top, floor.bottom),
                    start = androidx.compose.ui.geometry.Offset(center.x - dx * half, center.y - dy * half),
                    end = androidx.compose.ui.geometry.Offset(center.x + dx * half, center.y + dy * half),
                ),
            )
        }
    } else {
        Image(
            painter = painterResource(R.drawable.library_bg_xmb),
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop,
        )
    }
    AndroidView(
        factory = { XmbGlView(it).apply { onGlStatus = { ok -> xmbGlState = ok } } },
        modifier = Modifier.fillMaxSize(),
    )
}

private class WaveFloor(val top: Color, val bottom: Color, val angleDeg: Float)

/**
 * What XmbGlView's background draws in its first frame, chosen as it chooses: the month's gradient
 * at its angle (XMB mode or the Monthly setting; from black while XMB mode's boot brings the colour
 * up), the RGB cycle at its first hue (each view's clock starts at 0), or the picked colour straight
 * down. Null for the built-in colours, which the bundled still shows.
 */
private fun waveFloor(): WaveFloor? {
    val colors = com.armsx2.ui.theme.LibraryBackgroundColorPreferences
    fun rgb(c: FloatArray, scale: Float = 1f) =
        Color((c[0] * scale).coerceIn(0f, 1f), (c[1] * scale).coerceIn(0f, 1f), (c[2] * scale).coerceIn(0f, 1f))
    return when {
        colors.monthly.value || com.armsx2.ui.xmb.XmbMode.active.value -> {
            val month = com.armsx2.ui.xmb.XmbOriginalColors.now()
            val level = com.armsx2.ui.xmb.XmbOriginalColors.bootColor
            WaveFloor(rgb(month.start, level), rgb(month.end, level), month.angleDeg)
        }
        colors.rgbCycle.value -> {
            val bottom = Color.hsv(0f, 0.92f, 0.98f)
            WaveFloor(Color(bottom.red * 0.2f, bottom.green * 0.2f, bottom.blue * 0.2f), bottom, 180f)
        }
        colors.color.value != 0 -> {
            val top = colors.glTop ?: return null
            val bottom = colors.glBottom ?: return null
            WaveFloor(rgb(top), rgb(bottom), 180f)
        }
        else -> null
    }
}

/**
 * A saved background: a still picture or GIF (Coil handles both), a dynamic PS3 theme's [slides],
 * or its scene played [live] over the still.
 */
@Composable
private fun SavedBackdrop(picture: String, slides: LibraryBackground.Slideshow?, live: java.io.File?) {
    val context = LocalContext.current
    if (slides != null) {
        ThemeSlideshow(slides, Modifier.fillMaxSize())
        return
    }
    AsyncImage(
        model = ImageRequest.Builder(context).data(picture).crossfade(true).build(),
        contentDescription = null,
        modifier = Modifier.fillMaxSize(),
        contentScale = ContentScale.Crop,
    )
    // A dynamic theme played live, over its still: the still shows until the scene draws, and
    // stays if it cannot. Keyed so a new theme gets a new view.
    live?.let { scene ->
        androidx.compose.runtime.key(scene) {
            var sceneGl by remember { mutableStateOf<Boolean?>(null) }
            if (sceneGl != false) {
                AndroidView(
                    factory = { ThemeSceneView(it, scene).apply { onGlStatus = { ok -> sceneGl = ok } } },
                    modifier = Modifier.fillMaxSize(),
                    onRelease = { it.stop() },
                )
            }
        }
    }
}

/**
 * The background alone, filling the screen with the system bars hidden and nothing of the library
 * over it: for looking at a theme, or recording it to use elsewhere. A tap or Back closes it.
 */
@Composable
private fun BackgroundViewer(onClose: () -> Unit) {
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onClose,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        SonyPadKeysHere()
        val window = (androidx.compose.ui.platform.LocalView.current.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
        DisposableEffect(window) {
            window?.apply {
                setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
                setDimAmount(0f)
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    attributes = attributes.apply {
                        layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
                }
                androidx.core.view.WindowInsetsControllerCompat(this, decorView).apply {
                    hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                    systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            }
            onDispose {}
        }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            LibraryBackdrop()
            // Over the background rather than on it: a live theme is an Android view, which would
            // take the tap itself.
            Box(
                Modifier.fillMaxSize().clickable(
                    interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                    indication = null,
                    onClick = onClose,
                ),
            )
        }
    }
}

@Composable
private fun LibraryOverflowMenu(
    expanded: Boolean,
    selectedSort: HomeSort,
    selectedSource: GameSource?,
    showGridNames: Boolean,
    customNames: Boolean,
    englishTitles: Boolean,
    showHidden: Boolean,
    hasCustomBackground: Boolean,
    savedBackgrounds: Int,
    currentBackground: LibraryBackground.Saved?,
    onDismiss: () -> Unit,
    onOpenNavigation: () -> Unit,
    onSort: (HomeSort) -> Unit,
    onSource: (GameSource?) -> Unit,
    onToggleGridNames: () -> Unit,
    onToggleCustomNames: () -> Unit,
    onToggleEnglishTitles: () -> Unit,
    onToggleShowHidden: () -> Unit,
    onOpenCategories: () -> Unit,
    onChangeBackground: () -> Unit,
    onViewBackground: () -> Unit,
    onRemoveBackground: () -> Unit,
    onThemeInfo: () -> Unit,
    onScreensaverDelay: () -> Unit,
    onExitApp: () -> Unit,
) {
    fun closeThen(action: () -> Unit) {
        onDismiss()
        action()
    }

    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = Modifier.widthIn(min = 320.dp, max = 380.dp),
        shape = RoundedCornerShape(22.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        tonalElevation = 8.dp,
        shadowElevation = 14.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.42f)),
    ) {
        SonyPadKeysHere()
        // The background first. Picking one is a sheet of them all (BackgroundSheet): a row each here
        // made the menu longer with every background added.
        OverflowHeader(str("games.background.section"))
        LibraryOverflowItem(
            glyph = "▧",
            label = str("games.background.change"),
            trailing = if (savedBackgrounds > 0) "$savedBackgrounds" else null,
            thumbnail = currentBackground?.picture,
        ) {
            closeThen(onChangeBackground)
        }
        LibraryOverflowItem("▣", str("games.background.view")) {
            closeThen(onViewBackground)
        }
        if (hasCustomBackground) {
            LibraryOverflowItem("×", str("games.background.remove")) {
                closeThen(onRemoveBackground)
            }
        }
        // Always shown: nothing else in the app says a .p3t can be picked here, and the answer
        // matters most before anyone has added one.
        LibraryOverflowItem("ⓘ", str("games.background.themeInfo")) {
            closeThen(onThemeInfo)
        }
        // The screensaver is this background full screen, so it lives with it. The delay opens a
        // dialog rather than a slider in here, for the same reason as the categories sheet below.
        LibraryOverflowItem(
            glyph = "☾",
            label = str("app.screensaver"),
            trailing = if (LibraryScreensaver.enabled.value) str("common.on") else str("common.off"),
        ) {
            closeThen { LibraryScreensaver.setEnabled(!LibraryScreensaver.enabled.value) }
        }
        if (LibraryScreensaver.enabled.value) {
            LibraryOverflowItem(
                glyph = "⏱",
                label = str("app.screensaver.delay"),
                trailing = str("app.screensaver.minutes").format(LibraryScreensaver.minutes.value),
            ) {
                closeThen(onScreensaverDelay)
            }
        }
        OverflowSeparator()
        OverflowHeader(str("games.section.library"))
        LibraryOverflowItem(
            glyph = "A–Z",
            label = str("games.overflow.sortTitle"),
            selected = selectedSort == HomeSort.Title,
        ) {
            closeThen { onSort(HomeSort.Title) }
        }
        LibraryOverflowItem(
            glyph = "⇅",
            label = str("games.overflow.sortRecent"),
            selected = selectedSort == HomeSort.RecentlyPlayed,
        ) {
            closeThen { onSort(HomeSort.RecentlyPlayed) }
        }
        OverflowSeparator()
        // Disc or PSN. Three rows rather than one that cycles: a cycling row closes the menu on
        // every tap, so reaching the third option took two trips into it.
        for ((source, glyph, key) in listOf(
            Triple(null, "◎", "games.overflow.showAll"),
            Triple(GameSource.Disc, "\uD83D\uDCBF", "games.overflow.showDisc"),
            Triple(GameSource.Psn, "\u2B07", "games.overflow.showPsn"),
        )) {
            LibraryOverflowItem(glyph = glyph, label = str(key), selected = selectedSource == source) {
                closeThen { onSource(source) }
            }
        }
        OverflowSeparator()
        LibraryOverflowItem(
            glyph = "Aa",
            label = str("games.overflow.customNames"),
            trailing = if (customNames) str("common.on") else str("common.off"),
        ) {
            closeThen(onToggleCustomNames)
        }
        // Where covers come from (ARMSX2 issue #1086): aldostools', or another repository or address.
        run {
            val source = com.armsx2.CoverSource.custom.value
            LibraryOverflowItem(
                glyph = "↓",
                label = str("covers.source"),
                trailing = source.ifEmpty { str("covers.source.default") }.let { if (it.length > 20) it.take(19) + "…" else it },
            ) {
                closeThen { com.armsx2.CoverSource.editing.value = true }
            }
        }
        LibraryOverflowItem(
            glyph = "A/あ",
            label = str("games.overflow.englishTitles"),
            trailing = if (englishTitles) str("common.on") else str("common.off"),
        ) {
            closeThen(onToggleEnglishTitles)
        }
        LibraryOverflowItem(
            glyph = "◍",
            label = str("games.overflow.showHidden"),
            trailing = if (showHidden) str("common.on") else str("common.off"),
        ) {
            closeThen(onToggleShowHidden)
        }
        OverflowSeparator()
        // Opens a sheet rather than nesting a submenu here: a DropdownMenu is its own focused
        // window and swallows pad keys, so a picker built inside one is unusable on a handheld.
        LibraryOverflowItem("\uD83C\uDFF7", str("games.categories")) {
            closeThen(onOpenCategories)
        }
        OverflowSeparator()
        // Exit, back where it used to live. It moved to the drawer, which put it below every other
        // destination -- so quitting, one of the most frequent things anyone does here, meant
        // opening the drawer and scrolling to the bottom every time (issue #460, and shinobumaehara
        // is right that frequency should decide placement). It stays in the drawer too; this is the
        // short path, not a replacement.
        //
        // The confirmation is the point of the row and travels with it: quitting mid-session
        // without one loses whatever is not saved.
        // onExitApp was still a parameter and its confirmation dialog was still wired up — only
        // the row that reached them had been removed. So this restores the item, not the feature.
        LibraryOverflowItem(
            glyph = "⏻",
            label = str("games.toolbar.exit"),
            iconRes = com.armsx2.R.drawable.ic_power,
            iconTint = Color(0xFFE60012),
        ) {
            closeThen(onExitApp)
        }
    }
}

/**
 * Every background to pick from as a picture: the default first, the saved ones, and Add last. A
 * sheet, as categories are, rather than rows in the library menu: it stays usable with a
 * controller, and the menu no longer grows with every background. Long-press one to remove it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BackgroundSheet(
    saved: List<LibraryBackground.Saved>,
    current: LibraryBackground.Saved?,
    customShown: Boolean,
    onSelect: (LibraryBackground.Saved?) -> Unit,
    onAdd: () -> Unit,
    onRemove: (LibraryBackground.Saved) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        SonyPadKeysHere()
        Text(
            str("games.background.section"),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )
        LazyVerticalGrid(
            columns = GridCells.Adaptive(150.dp),
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                BackgroundTile(str("games.background.default"), selected = !customShown, onClick = { onSelect(null) }) {
                    Image(
                        painter = painterResource(R.drawable.library_bg_xmb),
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                    )
                }
            }
            items(saved, key = { it.folder.path }) { entry ->
                BackgroundTile(
                    entry.name,
                    selected = entry.folder == current?.folder,
                    onClick = { onSelect(entry) },
                    onLongClick = { onRemove(entry) },
                ) {
                    AsyncImage(
                        model = entry.picture,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                    )
                }
            }
            item {
                BackgroundTile(str("games.background.addShort"), selected = false, onClick = onAdd) {
                    Text("+", fontSize = 34.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/**
 * Where covers are downloaded from (ARMSX2's Cover Source, its issue #1086): a GitHub repository
 * laid out like aldostools' Resources (owner/repo), or an address with {serial} in it; Default goes
 * back to aldostools'. A sheet, as the categories and backgrounds are, so it works with a controller.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CoverSourceSheet(onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(com.armsx2.CoverSource.custom.value) }
    val ok = com.armsx2.CoverSource.valid(text)
    ModalBottomSheet(onDismissRequest = onDismiss) {
        SonyPadKeysHere()
        Column(
            Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SectionTitle(str("covers.source"))
            Text(
                str("covers.source.desc"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                isError = !ok,
                placeholder = { Text("aldostools/Resources") },
                supportingText = if (ok) null else ({ Text(str("covers.source.invalid")) }),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = {
                    com.armsx2.CoverSource.set("")
                    onDismiss()
                }) { Text(str("covers.source.default")) }
                TextButton(
                    enabled = ok,
                    onClick = {
                        com.armsx2.CoverSource.set(text)
                        onDismiss()
                    },
                ) { Text(str("action.save")) }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BackgroundTile(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    picture: @Composable () -> Unit,
) {
    Column(
        Modifier.clip(RoundedCornerShape(14.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .border(
                    if (selected) 3.dp else 1.dp,
                    if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f),
                    RoundedCornerShape(10.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            picture()
        }
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun OverflowHeader(text: String) {
    Text(
        text = text,
        modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.Bold,
    )
}

@Composable
private fun OverflowSeparator() {
    androidx.compose.material3.HorizontalDivider(
        modifier = Modifier.padding(horizontal = 18.dp, vertical = 6.dp),
        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.30f),
    )
}

@Composable
private fun LibraryOverflowItem(
    glyph: String,
    label: String,
    selected: Boolean = false,
    trailing: String? = null,
    // A real drawable instead of a text glyph. Exit needs this: the power symbol (U+23FB) is not
    // in the bundled font and rendered as a tofu box. Null keeps the glyph path for every other row.
    iconRes: Int? = null,
    iconTint: Color? = null,
    // A picture in place of the glyph: a saved background's.
    thumbnail: java.io.File? = null,
    onClick: () -> Unit,
) {
    DropdownMenuItem(
        text = {
            Text(
                text = label,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                maxLines = 2,
                lineHeight = 20.sp,
                overflow = TextOverflow.Ellipsis,
            )
        },
        onClick = onClick,
        leadingIcon = {
            Surface(
                modifier = Modifier.size(34.dp),
                shape = RoundedCornerShape(11.dp),
                color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (thumbnail != null) {
                        AsyncImage(
                            model = thumbnail,
                            contentDescription = null,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop,
                        )
                    } else if (iconRes != null) {
                        androidx.compose.material3.Icon(
                            painter = androidx.compose.ui.res.painterResource(iconRes),
                            contentDescription = null,
                            tint = iconTint ?: MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(19.dp),
                        )
                    } else {
                        Text(
                            text = glyph,
                            fontSize = if (glyph.length > 2) 11.sp else 17.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        },
        trailingIcon = {
            when {
                selected -> Text("✓", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                trailing != null -> Text(trailing, color = MaterialTheme.colorScheme.onSurfaceVariant, fontWeight = FontWeight.Bold)
            }
        },
        modifier = Modifier.padding(horizontal = 6.dp),
    )
}

private fun LazyGridScope.emptyLibrary(noFolders: Boolean) {
    item(span = { GridItemSpan(maxLineSpan) }) {
        EmptyState(
            title = if (noFolders) str("games.empty.noFolders.title") else str("games.search.placeholder"),
            message = if (noFolders) str("games.empty.noFolders.body") else str("games.search.hint"),
            actionLabel = if (noFolders) str("games.toolbar.setup") else null,
            onAction = if (noFolders) MainActivityRuntime::reopenSetup else null,
            modifier = Modifier.fillMaxWidth().height(260.dp),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GameGridCard(
    game: GameInfo,
    selected: Boolean,
    onSelect: () -> Unit,
    onLaunch: () -> Unit,
    onDetails: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = { onSelect(); onLaunch() }, onLongClick = onDetails),
    ) {
        GameCover(
            game,
            Modifier
                .fillMaxWidth()
                .aspectRatio(coverAspectRatio())
                .coverFrame(selected, 2.dp, MaterialTheme.colorScheme.primary),
        )
        if (GridLabels.show.value) {
            Spacer(Modifier.height(4.dp))
            Text(
                game.displayTitle(EnglishTitles.enabled.value),
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 2.dp),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GameListCard(game: GameInfo, selected: Boolean, onClick: () -> Unit, onDetails: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = onDetails),
        shape = RoundedCornerShape(15.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = LibraryChromePreferences.libraryOpacity.value / 100f),
        border = BorderStroke(
            if (selected) 2.dp else 1.dp,
            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.42f),
        ),
    ) {
        Row(Modifier.padding(7.dp), verticalAlignment = Alignment.CenterVertically) {
            // No overlay badge on a 54.dp cover, it would swamp it; GameMetadata below
            // carries the lock as a chip alongside the other per-game marks.
            GameCover(game, Modifier.width(54.dp).aspectRatio(coverAspectRatio()), showBadges = false)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(game.displayTitle(EnglishTitles.enabled.value), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(5.dp))
                GameMetadata(game)
            }
            Text("▶", color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(10.dp))
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RecentGameCard(game: GameInfo, selected: Boolean = false, onClick: () -> Unit, onDetails: () -> Unit) {
    Column(
        modifier = Modifier
            .width(102.dp)
            .combinedClickable(onClick = onClick, onLongClick = onDetails),
    ) {
        GameCover(
            game,
            Modifier.fillMaxWidth().aspectRatio(coverAspectRatio())
                .coverFrame(selected, 2.5.dp, Color(0xFF3DA5FF)),
        )
        Spacer(Modifier.height(5.dp))
        Text(game.displayTitle(EnglishTitles.enabled.value), style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun GameMetadata(game: GameInfo) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        StatusChip(game.extension.ifBlank { game.platform.key.uppercase() })
        if (game.locked) StatusChip(str("games.locked.chip"), Color(0xFFFFC857))
        if (game.trial) StatusChip(str("games.trial.chip"), TrialColor)
        if (game.licenceState() == GameInfo.Licence.Installed) StatusChip(str("games.licence.chip"), Color(0xFF6FCF97))
        game.regionFlag?.let { Text(it, fontSize = 13.sp) }
        if (game.compatibility > 0) {
            Text("★".repeat(game.compatibility), color = Color(0xFFFFC857), fontSize = 9.sp, maxLines = 1)
        }
        // Playtime and last-known achievement progress, shown only when there is something to show
        // so an untouched library looks exactly as before. Playtime is app-side per serial; the
        // achievement counts are whatever the game last reported while running (the core cannot be
        // asked about a game it has not loaded).
        val rev = com.armsx2.PlayTime.revision.value
        val played = remember(game.serial, rev) {
            com.armsx2.PlayTime.formatPlayed(com.armsx2.PlayTime.playedSeconds(game.serial))
        }
        if (played.isNotEmpty()) {
            Text("⏳ $played", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp, maxLines = 1)
        }
        val ach = remember(game.serial, rev) { com.armsx2.PlayTime.achievements(game.serial) }
        ach?.let { p ->
            // Hardcore and softcore are different accomplishments on RetroAchievements — hardcore
            // forbids save states, cheats and slow motion — so they get different treatment rather
            // than being merged into one number. Lead with hardcore when any exists (it is the
            // stricter figure), and only mention softcore separately when it is actually ahead.
            val leadHardcore = p.hardcore > 0
            val shown = if (leadHardcore) p.hardcore else p.softcore
            val mastered = if (leadHardcore) p.masteredHardcore else p.masteredSoftcore
            Text(
                "🏆 $shown/${p.total}",
                color = when {
                    mastered && leadHardcore -> Color(0xFFFFC857)  // gold: mastered in hardcore
                    mastered -> Color(0xFFB9C2CC)                  // silver: completed in softcore
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                fontSize = 11.sp,
                maxLines = 1,
            )
            if (leadHardcore) {
                Text(
                    "HC",
                    color = Color(0xFFFFC857),
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                )
            }
            // Softcore ahead of hardcore: show what is still only earned in casual mode, so the gap
            // is visible instead of the row silently under-reporting the collection.
            if (leadHardcore && p.softcore > p.hardcore) {
                Text(
                    "+${p.softcore - p.hardcore} SC",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 9.sp,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * Aspect ratio of a cover slot, matched to the artwork actually served.
 *
 * xlenore's 3D case renders are 567x878 (0.646) while the flat 2D scans are 512x736 (0.696). The
 * slot was hardcoded to 0.72 for both, so with ContentScale.Fit the 3D art — being narrower than
 * its slot — sat with transparent margins down each side: the "poorly filled square" that 2D does
 * not show, because 0.696 all but fills 0.72. Reported by Isshin.
 */
@Composable
private fun coverAspectRatio(): Float = PS3_COVER_ASPECT

/**
 * aldostools' covers are 260x300 (0.866), multiMAN-style -- not the ~0.72 of a
 * real retail sleeve. Drawing them in a PS2-shaped slot letterboxes every one.
 *
 * The 3D/2D toggle is not consulted because the PS3 set has no 3D or spine
 * variant to switch to; there is only one shape.
 */
private const val PS3_COVER_ASPECT = 260f / 300f

/**
 * Frame around a cover slot.
 *
 * The idle 1dp frame only makes sense for the flat 2D scans, which fill their slot as a rectangle
 * so the frame hugs the artwork. A 3D case render is transparent around the angled case, so the
 * same frame draws a rounded rectangle through empty space beside it — the stray outline and edge
 * lines reported in grid view. The shelf never showed them because it frames only the selected
 * cover; do the same here, so 3D gets a selection frame and nothing else.
 */
@Composable
private fun Modifier.coverFrame(selected: Boolean, selectedWidth: Dp, selectedColor: Color): Modifier {
    return if (selected) {
        this.border(selectedWidth, selectedColor, RoundedCornerShape(12.dp))
    } else {
        this.border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.42f), RoundedCornerShape(12.dp))
    }
}

@Composable
private fun GameCover(
    game: GameInfo,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 12.dp,
    // Fit (not Crop) everywhere so the whole box art shows — Crop trims the top of
    // covers whose source art is a touch taller than the 0.7 slot.
    contentScale: ContentScale = ContentScale.Fit,
    placeholderText: Boolean = true,
    /** Off for the shelf's mirrored reflection, which would otherwise render the badge
     *  upside down, and for the list card, whose 54.dp cover shows it as a chip instead. */
    showBadges: Boolean = true,
) {
    val context = LocalContext.current
    val customCoverMap = LocalCustomCoverMap.current
    val custom = remember(game.uri, customCoverMap) { CustomCovers.matchIn(customCoverMap, game) }
    // coverModel, not coverUrl: a PS3 game's art is the ICON0.PNG extracted from
    // its own disc, so the model is a File rather than a URL.
    val model = custom ?: game.coverModel
    // A game's own icon can be replaced under the same name.
    val iconVersion = if (model is java.io.File) com.armsx2.DiscIcons.version.intValue else 0
    val request = remember(model, iconVersion) {
        ImageRequest.Builder(context)
            .data(model)
            .setParameter("icon", iconVersion)
            .size(360, 500)
            .precision(Precision.INEXACT)
            .allowHardware(true)
            .crossfade(false)
            .build()
    }
    Box(modifier.clip(RoundedCornerShape(cornerRadius))) {
        if (model == null) {
            CoverPlaceholder(game.displayTitle(EnglishTitles.enabled.value), game.serial, showText = placeholderText)
        } else {
            // No fill behind the art: 3D box-art PNGs are transparent around the
            // angled case, and any backing shows as a dark/coloured "notch" at the
            // top. Keeping it transparent lets the case sit directly on the shelf.
            SubcomposeAsyncImage(
                model = request,
                contentDescription = game.displayTitle(EnglishTitles.enabled.value),
                modifier = Modifier.fillMaxSize(),
                contentScale = contentScale,
                loading = { CoverPlaceholder(game.displayTitle(EnglishTitles.enabled.value), game.serial, showText = placeholderText) },
                error = {
                    // Fall back to the game's own ICON0.PNG rather than a text placeholder. This
                    // chain used to stop at the URL, which is why a European PSN title showed a
                    // placeholder here while the in-game menu showed its artwork: the art repo's
                    // COV set is keyed by USA title IDs and does not have every release.
                    CoverFallbackChain(
                        models = if (custom != null) emptyList() else listOfNotNull(
                            game.discIconFile,
                        ),
                        contentDescription = game.displayTitle(EnglishTitles.enabled.value),
                        contentScale = contentScale,
                        placeholder = { CoverPlaceholder(game.displayTitle(EnglishTitles.enabled.value), game.serial, showText = placeholderText) },
                    )
                },
            )
        }
        // A licence-locked game looks exactly like any other until it refuses to boot, so
        // the cover is where it has to be said.
        if (showBadges && game.locked) {
            LockedBadge(Modifier.align(Alignment.TopEnd).padding(5.dp))
        }
        // A package whose licence is already in exdata will boot once installed. Only the positive
        // is shown: a missing .rap may be a free package that needs none, and the package alone
        // cannot always say which (see GameInfo.licenceState).
        if (showBadges && game.licenceState() == GameInfo.Licence.Installed) {
            LicenceBadge(Modifier.align(Alignment.TopEnd).padding(5.dp))
        }
        // A trial boots and plays like the full game until it stops short, so nothing else
        // on the tile says so. Top start, clear of the lock and licence badges at top end.
        if (showBadges && game.trial) {
            TrialBadge(Modifier.align(Alignment.TopStart).padding(5.dp))
        }
        // A package is a game the user has and cannot play yet, and its tile is otherwise
        // indistinguishable from one that boots. Bottom start, so it does not collide with
        // the locked badge on a title that is both.
        if (showBadges && game.extension.equals("PKG", ignoreCase = true)) {
            PackageBadge(Modifier.align(Alignment.BottomStart).padding(5.dp))
        }
        // A Namco arcade game (System 357/369): it plays with the arcade controls, not the PS3
        // pad setup, so the tile says what it is. Bottom end, clear of every other badge.
        if (showBadges && com.armsx3.ArcadeGames.isArcade(game)) {
            ArcadeBadge(Modifier.align(Alignment.BottomEnd).padding(5.dp))
        }
    }
}

@Composable
private fun ArcadeBadge(modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        modifier = modifier,
    ) {
        Text(
            str("tab.arcade"),
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
            fontSize = 9.sp,
            fontWeight = FontWeight.Black,
            letterSpacing = 0.5.sp,
            lineHeight = 10.sp,
        )
    }
}

/** Says "this installs, it does not boot". Deliberately not the gold of the locked badge:
 *  that one is a warning, and this is just a state the title is passing through. */
@Composable
private fun PackageBadge(modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        modifier = modifier,
    ) {
        Text(
            "📦",
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
            fontSize = 11.sp,
        )
    }
}

/** Green where the locked badge is gold: the same place and shape, the opposite news. */
@Composable
private fun LicenceBadge(modifier: Modifier = Modifier) {
    Surface(shape = RoundedCornerShape(6.dp), color = Color(0xFF6FCF97), modifier = modifier) {
        Text(
            "\uD83D\uDD11",
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
            fontSize = 11.sp,
        )
    }
}

/** Gold to match the library's other "worth noticing" marks (compat stars, the HC pill),
 *  and shaped like HardcoreBadge so it reads as the same family of badge. */
@Composable
private fun LockedBadge(modifier: Modifier = Modifier) {
    Surface(shape = RoundedCornerShape(6.dp), color = Color(0xFFFFC857), modifier = modifier) {
        Text(
            "🔒",
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
            fontSize = 11.sp,
        )
    }
}

// The trial tag: a yellow price tag with a darker rim, its string hole ringed in blue, and
// the word in a pink-red that still reads on the yellow at badge size.
private val TrialColor = Color(0xFFFFD43B)
private val TrialEdge = Color(0xFFF2A900)
private val TrialRing = Color(0xFF5AAAF0)
private val TrialInk = Color(0xFFE23D63)

// A price tag pointing left; its height sets how far in the point reaches.
private val TrialTagShape = GenericShape { size, _ ->
    val tip = size.height / 2f
    moveTo(0f, size.height / 2f)
    lineTo(tip, 0f)
    lineTo(size.width, 0f)
    lineTo(size.width, size.height)
    lineTo(tip, size.height)
    close()
}

/** Marks a trial, whose tile would otherwise pass for the full game. The core only flags a
 *  trial while its upgrade EDAT is missing from exdata, which is the test RPCS3 unlocks the
 *  game by, so installing the unlock package takes the tag off on the next library refresh. */
@Composable
private fun TrialBadge(modifier: Modifier = Modifier) {
    Row(
        modifier
            .background(TrialColor, TrialTagShape)
            .border(1.dp, TrialEdge, TrialTagShape)
            .padding(start = 5.dp, end = 5.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(5.dp).border(1.5.dp, TrialRing, CircleShape))
        Spacer(Modifier.width(3.dp))
        Text(
            str("games.trial.badge"),
            color = TrialInk,
            fontSize = 9.sp,
            fontWeight = FontWeight.Black,
            letterSpacing = 0.5.sp,
            lineHeight = 10.sp,
        )
    }
}

/**
 * Over the library while the firmware compile that follows setup runs, with no way to close it.
 *
 * A game booted during the compile tore it down halfway: the compile thread never finished, its
 * progress stayed on screen, and the compiler stayed wedged until the app restarted. Until it
 * ends the core also reads no disc, so the library has no titles or covers to offer yet. It runs
 * once (a minute or more, longer on older devices) and closes itself when the compile reports done
 * or failed.
 */
@Composable
private fun FirmwareCompileDialog(progress: com.armsx2.FirmwareCompile.Progress) {
    AlertDialog(
        onDismissRequest = {},
        properties = androidx.compose.ui.window.DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
        ),
        title = { Text(str("games.compilingFirmware.title")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(str("games.compilingFirmware.body"))
                val fraction = progress.fraction
                if (fraction != null) {
                    androidx.compose.material3.LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    androidx.compose.material3.LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                progress.countText()?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {},
    )
}

@Composable
private fun CoverPlaceholder(title: String, serial: String?, showText: Boolean) {
    Box(
        Modifier.fillMaxSize().background(
            Brush.linearGradient(
                listOf(MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.surfaceVariant),
            ),
        ),
        contentAlignment = Alignment.Center,
    ) {
        if (showText) {
            Column(Modifier.padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    textAlign = TextAlign.Center,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!serial.isNullOrBlank()) {
                    Text(
                        text = serial,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.66f),
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** Vertical focus zones of the library screen, stacked top→bottom. */
enum class HomeZone { Toolbar, Search, Recents, Grid }

object HomeInputController {
    private var owner: HomeViewModel? = null
    private var openMenu: (() -> Unit)? = null
    // Opens a game's long-press menu (Triangle).
    private var gameMenu: ((GameInfo) -> Unit)? = null
    private var columns = 3
    val scrollVelocity = mutableFloatStateOf(0f)

    // Three vertical zones stacked above the cover grid. The grid itself is
    // data-driven (owner.selectedIndex); the Recently-Played row and the top toolbar
    // (refresh / sort / layout / 2D-3D / background + the leading menu button) sit
    // above it and can't share that index space, so each is its own zone. From the
    // grid's top row, Up steps into Recents (if shown), then Up again into the
    // Toolbar; Down walks back down. Left/Right move within the focused row. A fires
    // the highlighted item. HomeScreen reads `zone` + `toolbarIndex` / `recentIndex`
    // to draw the highlight and registers the toolbar actions + recents launcher.
    val zone = mutableStateOf(HomeZone.Grid)
    val toolbarIndex = mutableIntStateOf(0)
    val recentIndex = mutableIntStateOf(0)
    /** The selector is on Recently Played's Clear All (Up from its row) rather than a game. */
    val clearAllSelected = mutableStateOf(false)
    private var clearAllAction: (() -> Unit)? = null

    fun setClearAll(action: () -> Unit) { clearAllAction = action }
    private var toolbarActions: List<() -> Unit> = emptyList()
    private var recentCount = 0
    private var recentLauncher: ((Int) -> Unit)? = null
    private var recentGame: ((Int) -> GameInfo?)? = null
    private var searchAvailable = false
    private var searchConfirm: (() -> Unit)? = null
    private var toolbarAtBottom = false

    /** True once the user has actually moved the selector with the controller. The
     *  grid camera-follow is gated on this so a cold app-open rests at the TOP (toolbar
     *  / search / recently-played) instead of the follow snapping the grid to the
     *  initially-selected cover and hiding the whole header. Reset in bind() so each
     *  time the library (re)opens it starts at the top again. */
    var userNavigated = false

    fun bind(viewModel: HomeViewModel, onOpenMenu: () -> Unit, onGameMenu: (GameInfo) -> Unit) {
        owner = viewModel
        openMenu = onOpenMenu
        gameMenu = onGameMenu
        userNavigated = false
    }

    fun unbind(viewModel: HomeViewModel) {
        if (owner === viewModel) {
            owner = null
            openMenu = null
            gameMenu = null
            scrollVelocity.floatValue = 0f
            zone.value = HomeZone.Grid
        }
    }

    fun setColumnCount(value: Int) { columns = value.coerceAtLeast(1) }

    /** XMB mode: the XMB takes the pad, except while one of its panels shows an app screen, whose
     *  rows then move with the same registry as everywhere else. */
    private fun xmb(): Boolean = com.armsx2.ui.xmb.XmbMode.active.value && com.armsx2.ui.xmb.XmbInput.active()

    fun active(): Boolean = owner != null && com.armsx2.ui.xmb.XmbInput.controller?.panel == null &&
        // The avatar picker, opened from the XMB's RPCN column, takes the pad as settings does
        !com.armsx2.ui.settings.RpcnAvatarPicker.open.value

    /** HomeScreen registers the toolbar button actions here, in visual left→right
     *  order (leading menu button first). */
    fun setToolbarActions(actions: List<() -> Unit>) { toolbarActions = actions }

    /** HomeScreen registers the currently-shown Recently-Played games (0 when the
     *  shelf is hidden, e.g. while searching). */
    fun setRecents(count: Int, game: (Int) -> GameInfo?, launcher: (Int) -> Unit) {
        recentCount = count
        recentGame = game
        recentLauncher = launcher
        if (recentIndex.intValue >= count) recentIndex.intValue = (count - 1).coerceAtLeast(0)
        if (count == 0 && zone.value == HomeZone.Recents) zone.value = HomeZone.Grid
    }

    /** HomeScreen registers whether the search field is shown (only once the library
     *  has loaded) and how to focus it — A on the Search zone opens the keyboard. */
    fun setSearchAction(available: Boolean, action: () -> Unit) {
        searchAvailable = available
        searchConfirm = action
        if (!available && zone.value == HomeZone.Search) zone.value = HomeZone.Grid
    }

    /** HomeScreen registers where the view toolbar is drawn (App setting). At the
     *  bottom it's reached by pressing Down off the grid's last row instead of Up. */
    fun setToolbarAtBottom(value: Boolean) { toolbarAtBottom = value }

    /** The chrome zone directly above the grid, honoring which chrome is shown and
     *  whether the toolbar is at the top. Order top→bottom (toolbar-top): Toolbar,
     *  Search, Recents, Grid. When the toolbar is at the bottom it isn't above. */
    private fun zoneAboveGrid(): HomeZone = when {
        recentCount > 0 -> HomeZone.Recents
        searchAvailable && !toolbarAtBottom -> HomeZone.Search
        !toolbarAtBottom && toolbarActions.isNotEmpty() -> HomeZone.Toolbar
        else -> HomeZone.Grid
    }

    fun move(dx: Int, dy: Int): Boolean {
        if (xmb()) return com.armsx2.ui.xmb.XmbInput.move(dx, dy)
        val viewModel = owner ?: return false
        userNavigated = true
        // The press that switched from touch to the pad shows where the selection is: nothing was
        // highlighted until now, so moving it would start from a spot nobody could see.
        if (com.armsx2.ui.common.PadInput.justActivated) return true
        // Snapshot the highlight so we blip the nav sound only when it actually moves (not when a
        // press runs into an edge).
        val beforeZone = zone.value
        val beforeToolbar = toolbarIndex.intValue
        val beforeRecent = recentIndex.intValue
        val beforeClearAll = clearAllSelected.value
        val beforeSel = viewModel.state.value.selectedIndex
        when (zone.value) {
            HomeZone.Toolbar -> when {
                // Toolbar at top: Down descends into the chrome/grid. At bottom: Up
                // returns to the grid.
                !toolbarAtBottom && dy > 0 -> zone.value = when {
                    searchAvailable -> HomeZone.Search
                    recentCount > 0 -> HomeZone.Recents
                    else -> HomeZone.Grid
                }
                toolbarAtBottom && dy < 0 -> zone.value = if (searchAvailable) HomeZone.Search else HomeZone.Grid
                dx != 0 && toolbarActions.isNotEmpty() ->
                    toolbarIndex.intValue = (toolbarIndex.intValue + dx).coerceIn(0, toolbarActions.lastIndex)
            }
            // With the toolbar at the bottom the search sits above it, below the grid.
            HomeZone.Search -> if (toolbarAtBottom) when {
                dy < 0 -> zone.value = HomeZone.Grid
                dy > 0 -> if (toolbarActions.isNotEmpty()) zone.value = HomeZone.Toolbar
            } else when {
                dy < 0 -> if (toolbarActions.isNotEmpty()) zone.value = HomeZone.Toolbar
                dy > 0 -> zone.value = if (recentCount > 0) HomeZone.Recents else HomeZone.Grid
            }
            // Clear All sits above the row: Up from a game reaches it, Down goes back.
            HomeZone.Recents -> if (clearAllSelected.value) when {
                dy > 0 -> clearAllSelected.value = false
                dy < 0 -> {
                    val above = when {
                        searchAvailable && !toolbarAtBottom -> HomeZone.Search
                        !toolbarAtBottom && toolbarActions.isNotEmpty() -> HomeZone.Toolbar
                        else -> HomeZone.Recents
                    }
                    if (above != HomeZone.Recents) {
                        clearAllSelected.value = false
                        zone.value = above
                    }
                }
            } else when {
                dy < 0 && clearAllAction != null -> clearAllSelected.value = true
                dy < 0 -> zone.value = when {
                    searchAvailable && !toolbarAtBottom -> HomeZone.Search
                    !toolbarAtBottom && toolbarActions.isNotEmpty() -> HomeZone.Toolbar
                    else -> HomeZone.Recents
                }
                dy > 0 -> zone.value = HomeZone.Grid
                dx != 0 && recentCount > 0 ->
                    recentIndex.intValue = (recentIndex.intValue + dx).coerceIn(0, recentCount - 1)
            }
            HomeZone.Grid -> when {
                dx != 0 -> viewModel.moveSelection(dx)
                // Up: try to climb a row; if the selection didn't move we're on the top
                // row → step into the chrome above. This "move-then-check" is robust to
                // the exact per-row count (shelf/grid), unlike a selectedIndex<columns
                // guess — which is why Recently Played was being skipped in shelf view.
                // On the top row (any game in it, not only the first) Up goes to the chrome above.
                // It used to move first and only climb when nothing moved, but from the top row's
                // second game the move was clamped to the first game, so the selector slid left
                // instead of reaching Recently Played.
                dy < 0 -> {
                    if (viewModel.state.value.selectedIndex < columns) {
                        if (zoneAboveGrid() != HomeZone.Grid) zone.value = zoneAboveGrid()
                    } else {
                        viewModel.moveSelection(-columns)
                    }
                }
                // Down: climb a row; if it didn't move we're on the last row → step into
                // the bottom toolbar (only when the toolbar is drawn there).
                dy > 0 -> {
                    val before = viewModel.state.value.selectedIndex
                    viewModel.moveSelection(columns)
                    if (viewModel.state.value.selectedIndex == before && toolbarAtBottom) {
                        if (searchAvailable) zone.value = HomeZone.Search
                        else if (toolbarActions.isNotEmpty()) zone.value = HomeZone.Toolbar
                    }
                }
            }
        }
        // Coming into the Recently Played zone lands on its games, not on Clear All.
        if (zone.value != HomeZone.Recents || beforeZone != HomeZone.Recents) clearAllSelected.value = false
        if (zone.value != beforeZone || toolbarIndex.intValue != beforeToolbar ||
            recentIndex.intValue != beforeRecent || clearAllSelected.value != beforeClearAll ||
            viewModel.state.value.selectedIndex != beforeSel
        ) com.armsx2.MenuSfx.play(com.armsx2.MenuSfx.Event.NAV)
        return true
    }

    fun confirm(): Boolean {
        if (xmb()) return com.armsx2.ui.xmb.XmbInput.confirm()
        val viewModel = owner ?: return false
        // As in move(): a first press only shows the selection, so it cannot launch a game that
        // was never highlighted.
        if (com.armsx2.ui.common.PadInput.justActivated) return true
        com.armsx2.MenuSfx.play(com.armsx2.MenuSfx.Event.SELECT)
        when (zone.value) {
            HomeZone.Toolbar -> toolbarActions.getOrNull(toolbarIndex.intValue)?.invoke()
            HomeZone.Search -> searchConfirm?.invoke()
            HomeZone.Recents -> if (clearAllSelected.value) clearAllAction?.invoke() else recentLauncher?.invoke(recentIndex.intValue)
            HomeZone.Grid -> {
                val game = viewModel.selectedGame() ?: return false
                viewModel.launch(game)
            }
        }
        return true
    }

    fun openSelectedSettings(): Boolean {
        if (xmb()) return com.armsx2.ui.xmb.XmbInput.square()
        val game = owner?.selectedGame() ?: return false
        com.armsx2.navigation.UiNavigator.navigate(com.armsx2.navigation.AppRoute.Settings(game = game))
        return true
    }

    /** Triangle: the highlighted game's long-press menu (play, load state, settings, categories,
     *  clearing its caches...), which a controller had no way to open. The game is the one
     *  highlighted in the grid, or in the Recently Played row when that has the selector. */
    fun openSelectedMenu(): Boolean {
        if (xmb()) return com.armsx2.ui.xmb.XmbInput.options()
        val viewModel = owner ?: return false
        val game = when (zone.value) {
            HomeZone.Grid -> viewModel.selectedGame()
            HomeZone.Recents -> recentGame?.invoke(recentIndex.intValue)
            else -> null
        } ?: return false
        gameMenu?.invoke(game) ?: return false
        return true
    }

    fun scroll(velocity: Float): Boolean {
        if (xmb()) return true
        if (owner == null) return false
        scrollVelocity.floatValue = if (abs(velocity) > 0.08f) velocity.coerceIn(-1f, 1f) else 0f
        return true
    }

    fun back(): Boolean {
        if (xmb()) return com.armsx2.ui.xmb.XmbInput.back()
        com.armsx2.MenuSfx.play(com.armsx2.MenuSfx.Event.BACK)
        // B in the Recents / Toolbar zone drops back to the grid; on the grid it
        // opens the nav drawer.
        if (zone.value != HomeZone.Grid) {
            zone.value = HomeZone.Grid
            return true
        }
        openMenu?.invoke() ?: return false
        return true
    }

    /** Cycle the library layout Grid → List → Shelf (bound to R1). Gives the
     *  controller direct access to all three view modes without needing to reach
     *  the touch-only toolbar toggle. */
    fun cycleLayout(): Boolean {
        // The XMB has no layouts to cycle; R1 pages down, as on the console.
        if (xmb()) return com.armsx2.ui.xmb.XmbInput.page(1)
        val viewModel = owner ?: return false
        viewModel.toggleLayout()
        return true
    }

    /** Cycle the library sort order (bound to L1). */
    fun cycleSort(): Boolean {
        if (xmb()) return com.armsx2.ui.xmb.XmbInput.page(-1)
        val viewModel = owner ?: return false
        val entries = HomeSort.entries
        val next = entries[(viewModel.state.value.sort.ordinal + 1) % entries.size]
        viewModel.setSort(next)
        return true
    }
}

// -- vivi's shelf library layout — covers standing on vivi's plank PNGs (frosted
//    for All Games, navy for Now Playing). Each cover sits seated on the plank's
//    top face (back-of-centre, like a book on a shelf) with shelf surface visible
//    in front of it, and a faint mirror reflection on that surface. --

@Composable
private fun GameShelf(
    games: List<GameInfo>,
    shelfRes: Int,
    coverWidth: Dp,
    scroll: Boolean,
    onLaunch: (GameInfo) -> Unit,
    onDetails: (GameInfo) -> Unit = {},
    modifier: Modifier = Modifier,
    slotsPerRow: Int = games.size,
    // Controller selection highlight: the global visibleGames index that's selected,
    // and this shelf row's first global index. -1 = nothing selected on this shelf.
    selectedIndex: Int = -1,
    startIndex: Int = 0,
) {
    val coverHeight = coverWidth / 0.7f
    // Slimmer plank to match bagas's slimmer frosted-shelf PNG (2903×200).
    val plankHeight = 84.dp
    // How far below the plank's back (top) edge the cover base sits — small, so the
    // cover rests toward the BACK of the top face with plenty of shelf in front of
    // it (not perched on the front edge). Scaled with the slimmer plank.
    val surfaceInset = 16.dp
    val reflectionHeight = coverHeight * 0.18f
    // Covers + reflection are top-anchored; the box is tall enough that the cover
    // base lands on the top face and the reflection lays over the shelf in front.
    // "Name on grid" also labels shelf covers (previously only the flat grid honoured it) — reserve
    // a line under the reflection for the title so it isn't clipped by the plank.
    val nameHeight = if (GridLabels.show.value) 18.dp else 0.dp
    val rowHeight = coverHeight + reflectionHeight + nameHeight
    Box(modifier.fillMaxWidth().height(coverHeight + plankHeight - surfaceInset + nameHeight)) {
        Image(
            painter = painterResource(shelfRes),
            contentDescription = null,
            // The shelf PNG carries a ~1.1% transparent/faded margin on each side, so
            // when stretched full-width its *visible* plank edge sits ~11dp inset while
            // the first/last covers reach the screen edge — making them overhang the
            // shelf's faded end. Scale the plank out ~5% horizontally so its solid
            // surface bleeds to (past) the screen edges and the covers sit on it.
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(plankHeight)
                .graphicsLayer { scaleX = 1.05f },
            contentScale = ContentScale.FillBounds,
        )
        if (scroll) {
            // Controller selection must drive the same blue highlight the non-scroll
            // path draws, and keep the selected cover on-screen — without this the
            // Recently-Played shelf (scroll = true) showed NO highlight, so it looked
            // like the controller couldn't select it.
            val rowState = rememberLazyListState()
            LaunchedEffect(selectedIndex) {
                val local = selectedIndex - startIndex
                if (local in games.indices) rowState.animateScrollToItem(local)
            }
            LazyRow(
                state = rowState,
                modifier = Modifier.align(Alignment.TopStart).fillMaxWidth().height(rowHeight),
                // 12dp start so the first cover lines up with the section header.
                contentPadding = PaddingValues(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                itemsIndexed(games, key = { _, g -> "shelfcard_${shelfRes}_${g.uri}" }) { index, game ->
                    ShelfGameCard(
                        game, coverWidth, reflectionHeight,
                        selected = startIndex + index == selectedIndex,
                        onLaunch = onLaunch,
                        onDetails = onDetails,
                    )
                }
            }
        } else {
            // Covers laid left-to-right at their full-row positions. SpaceBetween
            // pins the first cover to the left padding (aligned with the section
            // header) and spreads the row across the shelf width. A short trailing
            // row is padded with invisible spacers so its covers stay packed on the
            // left in sequence instead of sprawling across the whole shelf.
            Row(
                modifier = Modifier.align(Alignment.TopStart).fillMaxWidth().height(rowHeight).padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                games.forEachIndexed { i, game ->
                    ShelfGameCard(game, coverWidth, reflectionHeight, selected = startIndex + i == selectedIndex, onLaunch = onLaunch, onDetails = onDetails)
                }
                repeat((slotsPerRow - games.size).coerceAtLeast(0)) {
                    Spacer(Modifier.width(coverWidth))
                }
            }
        }
    }
}

@Composable
private fun ShelfGameCard(game: GameInfo, width: Dp, reflectionHeight: Dp, selected: Boolean = false, onLaunch: (GameInfo) -> Unit, onDetails: (GameInfo) -> Unit = {}) {
    // Long-press opens the game context menu (per-game settings, hide, etc.) — same as the grid /
    // list / recents cards. Without this the shelf layout had no way to reach per-game settings.
    Column(modifier = Modifier.width(width).combinedClickable(onClick = { onLaunch(game) }, onLongClick = { onDetails(game) })) {
        // Square corners in shelf view — rounding fought the 3D box-art edges. The
        // grid/cover view keeps rounded corners (GameCover's 12.dp default).
        // ContentScale.Fit shows the WHOLE cover — Crop was trimming the top off the
        // large standing covers.
        GameCover(
            game,
            Modifier.fillMaxWidth().aspectRatio(0.7f)
                .then(
                    if (selected)
                        Modifier.border(2.5.dp, Color(0xFF3DA5FF), RoundedCornerShape(4.dp))
                    else Modifier,
                ),
            cornerRadius = 0.dp,
            contentScale = ContentScale.Fit,
        )
        // A faint mirror of the cover on the shelf surface just in front of it.
        // clipToBounds keeps it to reflectionHeight — without it the full flipped
        // cover renders and bleeds down onto the row below.
        Box(Modifier.fillMaxWidth().height(reflectionHeight).clipToBounds()) {
            GameCover(
                game,
                Modifier.fillMaxWidth().aspectRatio(0.7f)
                    .graphicsLayer { scaleY = -1f; alpha = 0.18f },
                cornerRadius = 0.dp,
                contentScale = ContentScale.Fit,
                placeholderText = false,
                showBadges = false,
            )
            // Fade the reflection out toward the front of the shelf.
            Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0x55000000)))))
        }
        // Title under the cover when "Name on grid" is on — shelf covers honour it too now.
        if (GridLabels.show.value) {
            Text(
                game.displayTitle(EnglishTitles.enabled.value),
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
            )
        }
    }
}

/** A picture Android can open: an image type, or failing that, dimensions it can read. */
private fun isPicture(context: Context, source: Uri): Boolean {
    if (context.contentResolver.getType(source)?.startsWith("image/") == true) return true
    return runCatching {
        context.contentResolver.openInputStream(source)?.use { input ->
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeStream(input, null, bounds)
            bounds.outWidth > 0 && bounds.outHeight > 0
        } ?: false
    }.getOrDefault(false)
}
