package com.armsx2

import com.armsx2.runtime.MainActivityRuntime

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import java.io.File

/**
 * Where PS3 covers are downloaded from, as ARMSX2's Cover Source (its issue #1086). Empty:
 * aldostools' Resources, as always. Else a GitHub repository laid out as aldostools' is
 * (COV/<title id>.JPG), named "owner/repo" or "owner/repo@branch" (main when no branch is given),
 * or a full http(s) address with {serial} in it.
 */
object CoverSource {
    private const val KEY = "library.coverSource"
    private val REPO = Regex("^([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)(?:@([A-Za-z0-9_./-]+))?$")

    val custom = mutableStateOf("")

    /** The library's sheet for it is open. */
    val editing = mutableStateOf(false)

    fun load() {
        custom.value = runCatching { MainActivityRuntime.prefs.getString(KEY, "") }.getOrNull().orEmpty()
    }

    fun set(value: String) {
        custom.value = value.trim()
        MainActivityRuntime.prefs.edit().putString(KEY, custom.value).apply()
    }

    private fun template(v: String) = v.contains("{serial}") && (v.startsWith("https://") || v.startsWith("http://"))

    /** Whether [value] is a source this understands (empty is the default). */
    fun valid(value: String): Boolean = value.trim().let { it.isEmpty() || REPO.matches(it) || template(it) }

    /** A PS3 cover's address in the source chosen, or null for the default's. */
    fun url(serial: String): String? {
        val v = custom.value.trim()
        if (v.isEmpty()) return null
        REPO.matchEntire(v)?.let { m ->
            val branch = m.groupValues[2].ifEmpty { "main" }
            return "https://raw.githubusercontent.com/${m.groupValues[1]}/$branch/COV/$serial.JPG"
        }
        if (template(v)) return v.replace("{serial}", serial)
        return null
    }

    /**
     * A PS3 cover's address: the source chosen, else aldostools/Resources, which is flat:
     * COV/<TITLE_ID>.JPG, keyed by exactly the id PARAM.SFO gives us. The extension is UPPER-case
     * there; the lower-case URL 404s.
     */
    fun ps3Url(serial: String): String = url(serial)
        ?: "https://raw.githubusercontent.com/aldostools/Resources/main/COV/$serial.JPG"
}

/**
 * Show the romanised title for games whose real title isn't English (issue #338).
 *
 * Default OFF = show each game under its own name, which for a Japanese release is the
 * Japanese one. That's the GameDB's curated title and it matches desktop, whose
 * `GetTitle(force_en = false)` does the same. On, the library reads the `name-en` the
 * database carries for exactly these games.
 *
 * Only affects titles the DATABASE provides — a game that isn't in the DB keeps its
 * filename-derived name either way, because there's nothing to translate it to.
 */
object EnglishTitles {
    private const val KEY = "library.englishTitles"
    val enabled = mutableStateOf(false)
    fun load() { enabled.value = MainActivityRuntime.prefs.getBoolean(KEY, false) }
    fun set(value: Boolean) {
        enabled.value = value
        MainActivityRuntime.prefs.edit().putBoolean(KEY, value).apply()
    }
}

/**
 * Per-game display-name overrides. Modded discs routinely report a garbage internal title —
 * "UN6 A35" for a Naruto Ultimate Ninja 5 mod, "5" for a Tekken 6 one — and the GameDB can't
 * correct them, because the serial still belongs to the base game it was built from. The user
 * pins a readable name here and the library shows it wherever the parsed title would appear.
 *
 * Keyed by [GameInfo.settingsKey], the same identity per-game settings use, so a renamed game
 * keeps its name across a re-scan. [enabled] gates the whole feature, so the real titles can be
 * brought back for a look without discarding any overrides.
 */
object CustomNames {
    private const val KEY_ENABLED = "library.customNames"
    private const val KEY_PREFIX = "library.customName."

    val enabled = mutableStateOf(true)

    /** Bumped on every edit. Read inside [nameFor] so a rename recomposes the library:
     *  the names themselves live in prefs, which Compose cannot observe on its own. */
    val version = mutableIntStateOf(0)

    fun load() { enabled.value = MainActivityRuntime.prefs.getBoolean(KEY_ENABLED, true) }

    fun set(value: Boolean) {
        enabled.value = value
        MainActivityRuntime.prefs.edit().putBoolean(KEY_ENABLED, value).apply()
        version.intValue++
    }

    /** The override to DISPLAY for [key] — null when unset, blank, or the feature is off. */
    fun nameFor(key: String?): String? {
        version.intValue // subscribe: see [version]
        if (!enabled.value || key.isNullOrBlank()) return null
        return stored(key)
    }

    /** The stored override regardless of [enabled] — the editor must show what's saved even
     *  while the feature is toggled off, or turning it off would look like data loss. */
    fun stored(key: String?): String? {
        if (key.isNullOrBlank()) return null
        return MainActivityRuntime.prefs.getString(KEY_PREFIX + key, null)?.takeIf { it.isNotBlank() }
    }

    /** Blank or null clears the override and restores the parsed title. */
    fun setName(key: String?, name: String?) {
        if (key.isNullOrBlank()) return
        val trimmed = name?.trim()
        MainActivityRuntime.prefs.edit().apply {
            if (trimmed.isNullOrEmpty()) remove(KEY_PREFIX + key) else putString(KEY_PREFIX + key, trimmed)
        }.apply()
        version.intValue++
    }

    /** What was typed as [game]'s name. Its own title is no custom name: stored, it would stay when the title changes. */
    fun rename(game: GameInfo, typed: String) = setName(game.settingsKey, typed.takeIf { it.trim() != game.title.trim() })
}

/**
 * User-made library categories, the way NetherSX2's playlists work.
 *
 * TAGS, not folders: a game can be in any number at once. Exclusive grouping would force a
 * "which one does it go in" decision on every game that plausibly belongs to two, and allowing
 * several costs nothing.
 *
 * Keyed by [GameInfo.settingsKey] -- the serial -- which is the same identity per-game settings,
 * [CustomNames] and custom covers already use. NOT the file path or URI: a SAF URI changes when
 * the user re-picks their ROM folder, so path-keyed categories would silently empty themselves on
 * the next rescan, and the old keys would be unrecoverable by the time anyone noticed.
 *
 * The known consequence, accepted deliberately: the serial is shared by two copies of one game (a
 * retail dump and a modded build), so they cannot be filed apart. That is already true of their
 * settings, name and cover; making categories the lone exception would confuse more than the
 * limit does.
 *
 * Stored as one JSON object in prefs, name -> [serial], and cached because it is read while
 * building every library frame.
 */
object GameCategories {
    private const val KEY = "library.categories"

    /** Bumped on every edit and read inside each accessor, so the library recomposes: prefs are
     *  not observable by Compose. Same reason [CustomNames.version] exists. */
    val version = mutableIntStateOf(0)

    private var cache: MutableMap<String, MutableSet<String>>? = null

    private fun load(): MutableMap<String, MutableSet<String>> {
        cache?.let { return it }
        val out = linkedMapOf<String, MutableSet<String>>()
        runCatching {
            val raw = MainActivityRuntime.prefs.getString(KEY, null)
            if (!raw.isNullOrBlank()) {
                val obj = org.json.JSONObject(raw)
                for (name in obj.keys()) {
                    val arr = obj.optJSONArray(name) ?: continue
                    val members = linkedSetOf<String>()
                    for (i in 0 until arr.length()) arr.optString(i)?.takeIf { it.isNotBlank() }?.let(members::add)
                    out[name] = members
                }
            }
        }
        cache = out
        return out
    }

    private fun persist(map: Map<String, Set<String>>) {
        val obj = org.json.JSONObject()
        for ((name, members) in map) obj.put(name, org.json.JSONArray(members.toList()))
        MainActivityRuntime.prefs.edit().putString(KEY, obj.toString()).apply()
        version.intValue++
    }

    /** Every category name, in the order they were created. */
    fun names(): List<String> {
        version.intValue // subscribe: see [version]
        return load().keys.toList()
    }

    /** Categories [key] belongs to. */
    fun categoriesFor(key: String?): Set<String> {
        version.intValue
        if (key.isNullOrBlank()) return emptySet()
        return load().filterValues { key in it }.keys.toSet()
    }

    /** Serials filed under [name]. */
    fun membersOf(name: String): Set<String> {
        version.intValue
        return load()[name]?.toSet().orEmpty()
    }

    /** Creates the category if it does not exist. Blank names are ignored. */
    fun create(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        val map = load()
        if (map.containsKey(trimmed)) return
        map[trimmed] = linkedSetOf()
        persist(map)
    }

    /** File [key] into [name], or remove it. Creates the category when filing into a new one. */
    fun setMembership(key: String?, name: String, member: Boolean) {
        if (key.isNullOrBlank()) return
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        val map = load()
        val members = map.getOrPut(trimmed) { linkedSetOf() }
        if (member) members.add(key) else members.remove(key)
        persist(map)
    }

    /** Rename in place, keeping the members. A collision merges into the existing category. */
    fun rename(from: String, to: String) {
        val target = to.trim()
        if (target.isEmpty() || target == from) return
        val map = load()
        val members = map.remove(from) ?: return
        map.getOrPut(target) { linkedSetOf() }.addAll(members)
        persist(map)
    }

    /** Removes the category. The games stay in the library -- this only forgets the grouping. */
    fun delete(name: String) {
        val map = load()
        if (map.remove(name) == null) return
        persist(map)
    }
}

/** Show the game title under every cover in the main library grid (the old-UI behaviour),
 *  not only where a name is otherwise shown. Toggled from the library 3-dot overflow menu. */
object GridLabels {
    private const val KEY = "library.showGridNames"
    val show = mutableStateOf(false)
    fun load() { show.value = MainActivityRuntime.prefs.getBoolean(KEY, false) }
    fun set(value: Boolean) {
        show.value = value
        MainActivityRuntime.prefs.edit().putBoolean(KEY, value).apply()
    }
}

/**
 * Games the user has marked hidden from the library (long-press → Hide). Persisted by game URI so
 * it survives rescans. Also the intended way to get rid of stray non-game files that show up in the
 * list (e.g. BIOS dumps kept in a scanned subfolder). "Show hidden" reveals them so they can be
 * unhidden again.
 */
/**
 * Whether the library writes playlists by itself for sets that plainly belong together (see
 * GameLibraryRepository.addAutoPlaylists). On by default, as requested. The files go in the
 * emulator's own playlists folder, never into a games folder the user owns.
 */
object AutoPlaylists {
    private const val KEY = "library.autoPlaylists"
    val enabled = mutableStateOf(true)
    fun load() { enabled.value = MainActivityRuntime.prefs.getBoolean(KEY, true) }
    fun set(value: Boolean) {
        enabled.value = value
        MainActivityRuntime.prefs.edit().putBoolean(KEY, value).apply()
    }
}

object HiddenGames {
    private const val KEY = "library.hiddenGames"
    private const val SHOW_KEY = "library.showHidden"
    val hidden = mutableStateOf<Set<String>>(emptySet())
    val showHidden = mutableStateOf(false)
    private fun keyOf(game: GameInfo) = game.uri.toString()
    fun load() {
        hidden.value = MainActivityRuntime.prefs.getStringSet(KEY, emptySet())?.toSet() ?: emptySet()
        showHidden.value = MainActivityRuntime.prefs.getBoolean(SHOW_KEY, false)
    }
    fun isHidden(game: GameInfo) = hidden.value.contains(keyOf(game))
    fun setHidden(game: GameInfo, value: Boolean) {
        val next = hidden.value.toMutableSet().apply { if (value) add(keyOf(game)) else remove(keyOf(game)) }
        hidden.value = next
        MainActivityRuntime.prefs.edit().putStringSet(KEY, next).apply()
    }
    fun setShowHidden(value: Boolean) {
        showHidden.value = value
        MainActivityRuntime.prefs.edit().putBoolean(SHOW_KEY, value).apply()
    }
}

/**
 * Library toggle: show the game title under each cover on the shelves. Off by
 * default — the cover already carries the title and a label under every card
 * crowds the shelf UI — but exposed as a quick toggle on the library's left
 * rail for users who keep multiple versions of a game or browse by name.
 */
object LibraryTitles {
    private const val KEY = "library.showTitles"
    val show = mutableStateOf(false)
    fun load() { show.value = MainActivityRuntime.prefs.getBoolean(KEY, false) }
    fun set(value: Boolean) {
        show.value = value
        MainActivityRuntime.prefs.edit().putBoolean(KEY, value).apply()
    }
}

/** Whether the "Recently Played" shelf shows above the library (#263). Off =
 *  a single unified library with no recent shelf. Default on. */
object LibraryRecentShelf {
    private const val KEY = "library.showRecentlyPlayed"
    val show = mutableStateOf(true)
    fun load() { show.value = MainActivityRuntime.prefs.getBoolean(KEY, true) }
    fun set(value: Boolean) {
        show.value = value
        MainActivityRuntime.prefs.edit().putBoolean(KEY, value).apply()
    }
}

/**
 * Library view options: switch between the cover SHELF view and a compact LIST
 * view (game names only) for fast finding on small screens, plus a manual grid
 * size (columns + rows) that drives cover size in shelf view. 0 = Auto.
 * Persisted in MainActivityRuntime.prefs and observed by the library so changes recompose the grid.
 */
object LibraryView {
    private const val KEY_LIST = "library.listMode"
    private const val KEY_COLS = "library.gridColumns"
    private const val KEY_ROWS = "library.gridRows"
    const val MAX_COLS = 6
    const val MAX_ROWS = 5
    /** true = compact name list; false = cover shelves. */
    val listMode = mutableStateOf(false)
    /** Covers per row in shelf view; 0 = auto-fit to screen width. */
    val columns = mutableStateOf(0)
    /** Target visible rows in shelf view (caps cover height); 0 = auto. */
    val rows = mutableStateOf(0)
    fun load() {
        listMode.value = MainActivityRuntime.prefs.getBoolean(KEY_LIST, false)
        columns.value = MainActivityRuntime.prefs.getInt(KEY_COLS, 0).coerceIn(0, MAX_COLS)
        rows.value = MainActivityRuntime.prefs.getInt(KEY_ROWS, 0).coerceIn(0, MAX_ROWS)
    }
    fun setListMode(v: Boolean) {
        listMode.value = v
        MainActivityRuntime.prefs.edit().putBoolean(KEY_LIST, v).apply()
    }
    fun toggleListMode() = setListMode(!listMode.value)
    /** Cycle columns Auto→2→3→…→MAX→Auto (shelf view cover size). */
    fun cycleColumns() {
        val next = when {
            columns.value <= 0 -> 2
            columns.value >= MAX_COLS -> 0
            else -> columns.value + 1
        }
        columns.value = next
        MainActivityRuntime.prefs.edit().putInt(KEY_COLS, next).apply()
    }
    /** Cycle rows Auto→2→3→…→MAX→Auto (caps cover height). */
    fun cycleRows() {
        val next = when {
            rows.value <= 0 -> 2
            rows.value >= MAX_ROWS -> 0
            else -> rows.value + 1
        }
        rows.value = next
        MainActivityRuntime.prefs.edit().putInt(KEY_ROWS, next).apply()
    }
}

/**
 * One row in the games-list screen. Today the title/serial come from
 * filename parsing — game titles like "Final Fantasy X (USA) [SLUS-20312]"
 * are common dump conventions. compatibility is left at 0 (no stars filled)
 * until we add a gamedb JNI bridge.
 *
 * `platform` distinguishes PS1 ("ps1") from PS2 ("ps2") so we hit the
 * right cover repo: xlenore/ps2-covers vs xlenore/psx-covers. Native
 * (getGameSerialFromFd) tags its return with the platform when SYSTEM.CNF
 * is parseable; filename-only fallback defaults to "ps2".
 */
enum class GamePlatform(val key: String) {
    PS2("ps2"),
    PS1("ps1"),
    PS3("ps3");

    companion object {
        fun fromKey(s: String?): GamePlatform = when (s) {
            "ps1" -> PS1
            "ps2" -> PS2
            else -> PS3
        }
    }
}

/**
 * The licence-locked game whose launch was intercepted, or null.
 *
 * A top-level object rather than HomeViewModel state because the interception has to happen in
 * [MainActivityRuntime.launchGame] — the choke point EVERY launch funnels through, including the
 * settings screen's Play action and the Save Manager's post-exit re-launch — and that has no
 * HomeViewModel to write to. HomeScreen observes this and raises the "Licence required" prompt,
 * which reaches the settings path too because its Play action navigates Home before launching.
 *
 * The library's own taps are caught one level earlier, in HomeViewModel.launch, so that a refused
 * launch never reaches markPlayed. Both routes set this same object, so there is one prompt.
 */
object LicencePrompt {
    val game = mutableStateOf<GameInfo?>(null)
    fun ask(target: GameInfo) { game.value = target }
    fun clear() { game.value = null }
}

data class GameInfo(
    val uri: Uri,
    val title: String,
    val serial: String?,
    val compatibility: Int = 0,    // 0..5 (TODO: pull from gamedb)
    val extension: String = "",    // upper-case container ext, e.g. "ISO", "CHD"
    val platform: GamePlatform = GamePlatform.PS2,
    /** GameDB `name-sort` — the title's sort key. For a Japanese game this is the kana
     *  reading, which is the only way the list sorts the way a Japanese reader expects:
     *  sorting the kanji sorts by codepoint, which is meaningless. Empty when the DB has
     *  no separate key (most non-JP games), or when the title came from the filename. */
    val titleSort: String = "",
    /** GameDB `name-en` — the romanised title, present only where the original isn't
     *  English. Its presence is exactly how we know [title] is non-English. */
    val titleEn: String = "",
    /** The core could not decrypt this title's EBOOT, so it needs a .rap licence before it
     *  will boot. Only ever set for games in the emulator's own storage, since that is where
     *  a PKG install puts them and the only place the core is asked about. */
    val locked: Boolean = false,
    /** A trial that has not been upgraded: a C00 trial, or one whose free EBOOT carries the
     *  trial's own content id while PARAM.SFO names the full game's (Bomberman ULTRA). The core
     *  decides it the way RPCS3 unlocks one, by the upgrade EDAT in exdata. Same scope as
     *  [locked]. */
    val trial: Boolean = false,
    /** For a package tile, the content id its licence is filed under in exdata
     *  (UP0001-NPUB30910_00-...). Empty for everything else. See [licenceState]. */
    val contentId: String = "",
    /** The package declares itself DRM-free, so no licence is needed. Only the package says
     *  this; "Local" DRM is used by free and paid content alike, so its absence proves nothing. */
    val drmFree: Boolean = false,
) {
    enum class Licence { Installed, NotNeeded, NotInstalled }

    /** Whether the licence this package needs is in exdata, for package tiles only. Checked live
     *  against the file, so installing a .rap shows up without a rescan. */
    fun licenceState(): Licence? {
        if (!extension.equals("PKG", ignoreCase = true) || contentId.isBlank()) return null
        val exdata = com.armsx2.data.library.Licences.exdataDir()
        val installed = listOf("rap", "edat").any { File(exdata, "$contentId.$it").isFile }
        return when {
            installed -> Licence.Installed
            drmFree -> Licence.NotNeeded
            else -> Licence.NotInstalled
        }
    }

    /** PS3_GM01 and on for a second game on a multi-game disc image, else null. */
    val discGameDir: String? get() = DiscGames.gameDirOf(uri)

    /** The string the core is handed to boot this entry. See [DiscGames.launchPath]. */
    val launchPath: String get() = DiscGames.launchPath(uri)

    /** Bought on PSN rather than off a disc. PSN title ids are the N-series (NPUB, NPEB, NPJB and
     *  the rest, demos and PSone classics included) and discs are B-series; a package tile is PSN
     *  content by definition. Everything with no id at all, homebrew mostly, counts as disc. */
    val isPsn: Boolean get() =
        serial?.firstOrNull()?.uppercaseChar() == 'N' || extension.equals("PKG", ignoreCase = true)

    /** The title to show. Mirrors GameList.h's `GetTitle(force_en)`: the original unless
     *  English is asked for AND a separate English title exists. */
    /** A user override wins over both the parsed and the English title — it exists precisely
     *  because those are wrong for this disc (see [CustomNames]). */
    fun displayTitle(forceEn: Boolean): String =
        CustomNames.nameFor(settingsKey)
            ?: if (forceEn && titleEn.isNotEmpty()) titleEn else title

    /** The key to sort by. Mirrors GameList.h's `GetTitleSort(force_en)`, including the
     *  subtlety it documents: when a separate English title exists, [titleSort] is in the
     *  WRONG language for an English list, so the English title has to sort itself. */
    fun sortKey(forceEn: Boolean): String = when {
        // A renamed game sorts under the name the user actually sees; otherwise it files
        // itself under the garbage title they renamed it to get away from ("UN6 A35" landing
        // under U instead of N for Naruto).
        !CustomNames.nameFor(settingsKey).isNullOrBlank() -> CustomNames.nameFor(settingsKey)!!
        forceEn && titleEn.isNotEmpty() -> titleEn
        titleSort.isNotEmpty() -> titleSort
        else -> title
    }
    /**
     * What the UI hands Coil. A local disc icon when we extracted one, otherwise
     * the remote cover URL.
     *
     * Kept separate from [coverUrl] rather than widening its type: Discord rich
     * presence needs a real URL it can fetch, and a File would silently become a
     * useless path string there.
     */
    val coverModel: Any? get() {
        // A picture the player chose for this game comes first (GameArt); reading the version
        // here redraws what shows it when that changes.
        GameArt.version.intValue
        return GameArt.file(serial, GameArt.Kind.COVER) ?: coverUrl ?: discIconFile
    }

    val coverUrl: String? get() = serial?.let { coverUrlFor(it) }

    /**
     * PS3 cover art comes off the DISC, not a repo.
     *
     * Every PS3 disc carries PS3_GAME/ICON0.PNG -- the artwork the console
     * itself shows on the XMB, and what desktop RPCS3 shows in its game grid.
     * The scanner extracts it once per game, so covers need no network, never
     * 404, and always match the disc. There is no PS3 equivalent of xlenore's
     * ps2-covers to point at anyway.
     */
    // Length rather than isFile, for the same reason as DiscIcons.has: an empty file passes
    // isFile, hands Coil something undecodable, and costs the card its placeholder-vs-cover
    // decision. Nothing is a better answer than zero bytes.
    val discIconFile: java.io.File? get() = serial?.let { DiscIcons.fileFor(it) }?.takeIf { it.length() > 0L }

    private fun coverUrlFor(s: String): String {
        // PS3 art comes from the Cover Source the player chose, aldostools/Resources by default.
        if (platform == GamePlatform.PS3) return CoverSource.ps3Url(s)
        val repo = when (platform) {
            GamePlatform.PS2 -> "ps2-covers"
            GamePlatform.PS1 -> "psx-covers"
            GamePlatform.PS3 -> "ps2-covers"  // handled above
        }
        return "https://raw.githubusercontent.com/xlenore/$repo/main/covers/default/$s.jpg"
    }

    /** Human-readable region (USA / Europe / Japan / India / China / …). Prefers the
     *  curated GameDB region (so India/China/Korea/HK releases that share a serial PREFIX
     *  with Europe/Japan are labelled correctly — matching PCSX2), falling back to the
     *  serial-prefix heuristic when the serial isn't in the database. Shown under the
     *  cover so users can tell apart multiple regional versions of the same game. */
    val region: String? get() = serial?.let { gameDbRegion(it) ?: regionForSerial(it) }

    /** Region as a flag emoji (🇺🇸 / 🇪🇺 / 🇯🇵 / …) for the cover label, or null.
     *  Rendered ahead of the title so the region is always visible even when a
     *  long name wraps/ellipsizes. */
    val regionFlag: String? get() = region?.let { regionFlagFor(it) }

    /** A short version/edition tag shown under the title so two copies of the
     *  same game can be told apart: a disc-version token parsed from the dump
     *  filename (e.g. "v3.00") when present, otherwise the serial. */
    val versionTag: String? get() {
        val name = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')
        return name?.let { FilenameParser.versionTokenOf(it) } ?: serial
    }

    /** Stable per-game identity used to key per-game SETTINGS (config.game.<key>).
     *  Disc games use their serial (byte-identical to before). Serial-less
     *  ELF/homebrew fall back to a normalized filename stem so their per-game
     *  settings persist across a reboot — a serial-keyed store silently dropped
     *  them to global at boot, which is issue #253. Derived purely from the ROM
     *  path so the boot path and the in-game overlay resolve the SAME key (the
     *  bug was the overlay saving under one key while boot read another). Stem
     *  keys can collide if two ELFs share a filename; acceptable for homebrew. */
    val settingsKey: String? get() = serial?.takeIf { it.isNotBlank() } ?: fileStemKey

    /** The key this title WOULD have had with no serial, which for a long time was the key it
     *  actually had. A game in a picked folder had no serial until the scan learned to read a
     *  package's PARAM.SFO, so anything configured before that is filed under this. Used by
     *  ConfigStore.adoptLegacyOverrides to bring those settings forward. */
    val fileStemKey: String? get() = uri.lastPathSegment
        ?.substringAfterLast('/')?.substringAfterLast(':')
        ?.substringBeforeLast('.')?.trim()?.takeIf { it.isNotEmpty() }
}

/**
 * User-supplied cover overrides for games the online repo can't match — homebrew,
 * ELF ports, obscure dumps with no serial. Stored as image files under
 * `<dataRoot>/covers/custom/`. A cover is matched case-insensitively (png / jpg /
 * jpeg / webp) by the game's serial, its ROM filename, OR its displayed title — so
 * dropping in a file named after the game just works, and the in-app picker writes
 * to the same folder. A custom cover always wins over the online repo cover.
 */
object CustomCovers {
    /** Bumped on set/remove so cover tiles re-resolve. */
    val version = mutableStateOf(0)

    // MainActivityRuntime.assetCopyRoot() can flip between the chosen system dir and the
    // app-private fallback depending on a transient write-probe — so covers got
    // stored under one root and looked up under another ("sometimes there,
    // sometimes not"). Cache the covers root on first resolve so set + load always
    // agree, and share this exact cache with the library cover loader.
    @Volatile
    private var cachedCoversRoot: File? = null
    fun coversRoot(context: Context): File =
        cachedCoversRoot ?: File(MainActivityRuntime.assetCopyRoot(context), "covers").also { cachedCoversRoot = it }

    private fun dir(context: Context): File = File(coversRoot(context), "custom")

    /**
     * The entry's own name: its file name without the extension, or its folder's name.
     *
     * It is the first key (see [keys]), so it must not be one that other games share, and a few
     * PS3 entries would otherwise share one:
     *  - Every game on a multi-game image is the same file, told apart only by the URI fragment,
     *    and every folder disc names its extra games PS3_GM01, PS3_GM02 and so on. Both get the
     *    disc's name in front, as "Collection_PS3_GM01"; a PS3_GAME listed on its own likewise.
     *  - A folder has no extension to drop: "F.E.A.R." and "F.E.A.R. 2" must not both become
     *    "F.E.A.R".
     *  - EBOOT.BIN names nothing, so it is no key at all.
     * The path is split whole rather than taking its last segment, since a picked folder's
     * document URI keeps its parents in that one segment ("primary:PS3/Collection/PS3_GM01").
     */
    private fun filenameStem(game: GameInfo): String? {
        val parts = game.uri.path?.split('/')
            ?.map { it.substringAfterLast(':').trim() }?.filter { it.isNotEmpty() } ?: return null
        val leaf = parts.lastOrNull() ?: return null
        val stem = (if (game.extension.equals("FOLDER", ignoreCase = true)) leaf else leaf.substringBeforeLast('.'))
            .trim().takeIf { it.isNotEmpty() && !it.equals("EBOOT", ignoreCase = true) } ?: return null
        game.discGameDir?.let { return "${stem}_$it" }
        val parent = parts.getOrNull(parts.size - 2)
        return if (parent != null && (leaf == "PS3_GAME" || DiscGames.isGameDir(leaf))) "${parent}_$leaf" else stem
    }

    /** Names the user might give the cover file, highest priority first. The entry's own name
     *  comes first: it is the one key two versions of a game don't share. Keyed by serial, a
     *  retail dump and a modded copy of one game showed the same cover, and setting one changed
     *  both (ARMSX2 #517). A cover named by serial still applies to every version that has none
     *  of its own. A package is the exception: its cover is the game's, by serial, so it is still
     *  there once the package is installed and gone. */
    private fun keys(game: GameInfo): List<String> {
        val serial = game.serial?.takeIf { it.isNotBlank() }
        val stem = filenameStem(game)
        val title = game.title.takeIf { it.isNotBlank() }
        return if (game.extension.equals("PKG", ignoreCase = true)) listOfNotNull(serial, stem, title)
        else listOfNotNull(stem, serial, title)
    }

    /** Load all custom covers as lowercased-stem -> File, in ONE directory
     *  listing. The library preloads this once (and refreshes on [version]) so
     *  cover tiles can resolve synchronously instead of each doing its own I/O
     *  during a scroll — which raced and mis-assigned covers across games. */
    fun loadAll(context: Context): Map<String, File> {
        val files = dir(context).listFiles()?.filter { it.isFile && it.length() > 0L } ?: return emptyMap()
        if (files.isEmpty()) return emptyMap()
        val byStem = HashMap<String, File>(files.size)
        for (f in files) byStem.putIfAbsent(f.nameWithoutExtension.lowercase(), f)
        return byStem
    }

    /** Resolve [game]'s cover against a preloaded [loadAll] map. No I/O.
     *  Look-up keys are run through the same [sanitize] the writer uses, so a
     *  title containing : / \ etc. (which [targetFor] wrote as '_') still
     *  resolves; sanitize is a no-op for clean keys. */
    fun matchIn(map: Map<String, File>, game: GameInfo): File? {
        if (map.isEmpty()) return null
        for (k in keys(game)) map[sanitize(k).lowercase()]?.let { return it }
        return null
    }

    /** An existing custom cover for [game], or null. Single-game convenience
     *  (does its own listing) — used off the scroll path. */
    fun fileFor(context: Context, game: GameInfo): File? = matchIn(loadAll(context), game)

    /** Path the in-app picker writes to: the first of [keys], so the cover belongs to this entry
     *  alone (a package's to its game). */
    private fun targetFor(context: Context, game: GameInfo): File =
        File(dir(context), sanitize(keys(game).firstOrNull() ?: "cover") + ".png")

    /** Copy [source] in as [game]'s cover, replacing its own prior one in any format. Only its
     *  own: the cover showing may be a serial-named one that other versions of the game use. */
    fun set(context: Context, game: GameInfo, source: Uri): Boolean = runCatching {
        val target = targetFor(context, game)
        dir(context).listFiles()
            ?.filter { it.isFile && it.nameWithoutExtension.equals(target.nameWithoutExtension, ignoreCase = true) }
            ?.forEach { it.delete() }
        target.parentFile?.mkdirs()
        context.contentResolver.openInputStream(source)?.use { ins ->
            target.outputStream().use { outs -> ins.copyTo(outs) }
        }
        (target.isFile && target.length() > 0L).also { if (it) version.value++ }
    }.getOrDefault(false)

    /**
     * Follow a game's custom cover across an identity correction.
     *
     * The file is named after the serial, so a game whose id is corrected stops matching its
     * own cover -- and because [remove] resolves through the same name, the orphan cannot be
     * deleted from the app either. Skips when a cover already exists under the new id, so a
     * deliberate choice is never overwritten by a stale one.
     */
    fun renameSerial(context: Context, old: String, new: String): Boolean = runCatching {
        val from = File(dir(context), sanitize(old) + ".png")
        val to = File(dir(context), sanitize(new) + ".png")
        if (!from.isFile || to.exists()) return@runCatching false
        from.renameTo(to).also { if (it) version.value++ }
    }.getOrDefault(false)

    fun remove(context: Context, game: GameInfo): Boolean {
        val f = fileFor(context, game) ?: return false
        return f.delete().also { if (it) version.value++ }
    }

    private fun sanitize(s: String): String =
        s.replace(Regex("""[/\\:*?"<>|\n\r\t]"""), "_").trim().ifEmpty { "cover" }
}

/** Map a PS1/PS2 serial prefix to a region label. */
// GameDB region cache (serial -> mapped label, or "" = looked up & not in DB / no JNI).
// One native lookup per serial, then memoized so the cover/flag render path stays cheap
// during scroll. The GameDatabase is loaded by the time the library shows (the compat
// stars use it too), so this resolves for listed games.
private val gameDbRegionCache = java.util.concurrent.ConcurrentHashMap<String, String>()

/** The mapped region label from PCSX2's GameDB (India / China / Korea / Hong Kong / …),
 *  or null when the serial isn't in the database — the caller then falls back to the
 *  serial-prefix heuristic. Matches PCSX2, which a serial PREFIX can't (SCES = both
 *  Europe AND India, etc.). */
fun gameDbRegion(serial: String): String? {
    val cached = gameDbRegionCache.getOrPut(serial) {
        val raw = runCatching { com.armsx3.NativeApp.getRegionForSerial(serial) }
            .getOrNull().orEmpty()
        mapGameDbRegion(raw) ?: ""
    }
    return cached.takeIf { it.isNotEmpty() }
}

/** Map a PCSX2 GameDB region string ("NTSC-U", "PAL-E", "PAL-IN", "NTSC-C", "NTSC-HK", …)
 *  to our display label. */
private fun mapGameDbRegion(raw: String): String? {
    val u = raw.trim().uppercase()
    if (u.isEmpty()) return null
    return when {
        u == "PAL-IN" || u.contains("INDIA") -> "India"
        u.startsWith("NTSC-U") -> "USA"
        u.startsWith("NTSC-J") -> "Japan"
        u.startsWith("NTSC-K") -> "Korea"
        u.startsWith("NTSC-HK") -> "Hong Kong"
        u.startsWith("NTSC-C") -> "China"          // NTSC-C, NTSC-C-E, NTSC-C-J
        u.startsWith("NTSC-A") || u == "NTSC" -> "Asia"
        u.startsWith("PAL") -> "Europe"            // PAL, PAL-E, PAL-A, … (PAL-IN handled above)
        else -> null
    }
}

fun regionForSerial(serial: String): String? = when (serial.take(4).uppercase()) {
    "SLUS", "SCUS", "PBPX", "LSP0" -> "USA"
    "SLES", "SCES", "SLED", "SCED", "SLPN" -> "Europe"
    "SLPS", "SLPM", "SCPS", "SCAJ", "ALCH", "PAPX", "ROSE", "TCPS", "KOEI", "PCPX", "CPCS" -> "Japan"
    "SLKA", "SCKA" -> "Korea"
    "SLAJ" -> "Asia"
    else -> null
}

/** Map a region label to a flag emoji. Asia falls back to a globe. */
fun regionFlagFor(region: String): String? = when (region) {
    "USA" -> "🇺🇸"
    "Europe" -> "🇪🇺"
    "Japan" -> "🇯🇵"
    "Korea" -> "🇰🇷"
    "India" -> "🇮🇳"
    "China" -> "🇨🇳"
    "Hong Kong" -> "🇭🇰"
    "Asia" -> "🌏"
    else -> null
}

/**
 * Best-effort serial extractor. Recognized dump conventions:
 *   "Game (USA) [SLUS-20312].iso"      → SLUS-20312
 *   "Game (USA) [SLUS_203.12].iso"     → SLUS-20312
 *   "SCUS_972.28 - Game.iso"           → SCUS-97228
 *   "slus_203.12.iso"                  → SLUS-20312
 *
 * The pattern matches 4 letters + optional separator + 3 digits + optional
 * dot + 2 digits, normalized to "AAAA-NNNNN" upper-case.
 */
object FilenameParser {
    private val serialRegex = Regex("""([A-Za-z]{4})[\s_-]?(\d{3})\.?(\d{2})""")
    private val tagsRegex = Regex("""[\[(].*?[\])]""")
    // Disc-version token (e.g. "v3.00", "v 1.0"). The 'v' prefix is required so
    // release years ("(2004)") and unrelated x.y numbers aren't mistaken for it.
    private val versionRegex = Regex("""(?i)\bv\.?\s?(\d{1,2}(?:\.\d{1,2}){1,2})\b""")

    /** A disc-version token like "v3.00" parsed from a filename, or null. Lets
     *  two copies of the same game (same serial, different disc revision) be told
     *  apart when the dump filename carries the version. */
    fun versionTokenOf(filename: String): String? =
        versionRegex.find(filename)?.let { "v" + it.groupValues[1] }
    private val whitespaceRegex = Regex("""\s+""")
    private val nonWordRegex = Regex("""[^a-z0-9]+""")

    private data class FilenameAlias(val title: String, val serial: String)

    private fun aliasFor(filenameWithoutExt: String): FilenameAlias? {
        val normalized = filenameWithoutExt
            .lowercase()
            .replace(nonWordRegex, " ")
            .trim()

        // Some PAL DMC2 CHDs are named by disc character rather than serial,
        // and their raw-CD layout can be awkward to probe. Keep this narrow so
        // broader filename-only games still rely on explicit serial tokens.
        if (!normalized.contains("devil may cry 2"))
            return null

        return when {
            normalized.contains("dante") ->
                FilenameAlias("Devil May Cry 2 [Dante Disc]", "SLES-82011")
            normalized.contains("lucia") ->
                FilenameAlias("Devil May Cry 2 [Lucia Disc]", "SLES-82012")
            else -> null
        }
    }

    fun parse(filename: String): Pair<String, String?> {
        val withoutExt = filename.substringBeforeLast('.')
        val match = serialRegex.find(withoutExt)
        val serial = match?.let {
            "${it.groupValues[1].uppercase()}-${it.groupValues[2]}${it.groupValues[3]}"
        }
        if (serial == null) {
            aliasFor(withoutExt)?.let { return it.title to it.serial }
        }
        // Strip the matched serial token + any [region] / (lang) tags so the
        // displayed title is the game name rather than the full filename.
        var title = withoutExt
        if (match != null) title = title.replace(match.value, "")
        title = title.replace(tagsRegex, "")
            .replace(whitespaceRegex, " ")
            .trim(' ', '-', '_', '.')
        if (title.isEmpty()) title = withoutExt
        return title to serial
    }
}
