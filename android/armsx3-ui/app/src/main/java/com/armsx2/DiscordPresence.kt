package com.armsx2

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshotFlow
import com.armsx2.runtime.MainActivityRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.armsx2.discord.DiscordIpc

/**
 * Discord rich presence, and which friends are in ARMSX2 right now.
 *
 * Discord carries the entire social graph — the friendships, the online status, and the "is this
 * person in the same game" grouping are all theirs. That is the whole point of doing it this way:
 * no account system, no friend database, no server, and nothing of the user's kept anywhere by us
 * except an OAuth token in this app's own prefs.
 *
 * Foreground only, by construction. The SDK stops when the app does, so friend changes are seen
 * while ARMSX2 is open and not otherwise. Background delivery would mean push infrastructure, which
 * is exactly the cost this design exists to avoid.
 *
 * Opt-in and off by default: it is an account link, so nothing happens until the user asks.
 */
/**
 * A Discord friend who has ARMSX2 open.
 *
 * [game] and [serial] come from the rich presence they are publishing — which this same object
 * wrote on their device — so "what are they playing" needs no lookup service. A friend sitting in
 * the library publishes neither, which is what [inLibrary] keys off.
 */
data class DiscordFriend(
    val name: String,
    val game: String,
    val serial: String,
    val avatarUrl: String,
) {
    /** In ARMSX2 but not in a game. Distinct from being in a game we could not name. */
    val inLibrary: Boolean get() = game.isBlank() && serial.isBlank()

    /**
     * Cover art for what they are playing, resolved the same way the library resolves its own.
     *
     * Derived from the serial here rather than read out of their presence assets: Discord may hand
     * back a proxied form of an image URL, and re-deriving keeps a friend's row looking exactly like
     * the same game does on the home screen.
     *
     * Same source the library uses (the Cover Source, aldostools/Resources by default). This
     * pointed at xlenore's ps2-covers, which has no PS3 art in it at all, so every friend's cover
     * here was a 404.
     */
    val coverUrl: String? get() = serial.takeIf { it.isNotBlank() }?.let { s -> DiscordPresence.pictureFor(s) }
}

object DiscordPresence {
    private const val TAG = "DiscordPresence"

    /** Homebrew the cover collections do not have, with a square picture of its own online. */
    private val HOMEBREW_PICTURES = mapOf(
        // sm64coopdx for PlayStation 3
        "COOPDX001" to "https://raw.githubusercontent.com/jpolo1224/coopdx-ps3/main/art/discord.png",
        // Super Mario Sunshine for PlayStation 3
        "SMSPS3001" to "https://raw.githubusercontent.com/jpolo1224/sunshine-ps3/main/art/discord.png",
        // New Super Mario Bros. Wii for PlayStation 3
        "NSMBPS301" to "https://raw.githubusercontent.com/jpolo1224/nsmbw-ps3/main/art/discord.png",
        // Super Mario 3D Land, the PS3 port
        "SM3LPS301" to "https://raw.githubusercontent.com/jpolo1224/3dland-ps3/main/art/discord.png",
        // Super Mario Galaxy 2, the PS3 port
        "SMG2PS301" to "https://raw.githubusercontent.com/jpolo1224/smg2-ps3/main/art/discord.png",
        // Sonic and the Black Knight, the PS3 port
        "SBKPS3001" to "https://raw.githubusercontent.com/jpolo1224/sbk-ps3/main/art/discord.png",
        // Super Smash Bros. Brawl, the PS3 port
        "BTSTPS301" to "https://raw.githubusercontent.com/jpolo1224/brawl-ps3/main/art/discord.png",
        "BTSTPS401" to "https://raw.githubusercontent.com/jpolo1224/mkwii-ps3/main/art/discord.png",
    )

    /** Pictures for a second version inside the same package, by title ID and the "pack" its presence.txt names. */
    private val PACK_PICTURES = mapOf(
        ("BTSTPS301" to 1) to "https://raw.githubusercontent.com/jpolo1224/brawl-ps3/main/art/discord-pack1.png",
        ("BTSTPS401" to 1) to "https://raw.githubusercontent.com/jpolo1224/mkwii-ps3/main/art/discord-pack1.png",
    )

    /** The picture for a game on Discord and in the friends list: its own, or the Cover Source's. */
    fun pictureFor(serial: String): String = HOMEBREW_PICTURES[serial] ?: CoverSource.ps3Url(serial)
    private const val PREF_ENABLED = "discord.enabled"
    private const val PREF_TOKEN = "discord.token"
    private const val PREF_NOTIFY = "discord.notifyInGame"
    private const val PREF_SHOW_GAME = "discord.showGameInStatus"

    /** Seconds between RA rich-presence re-checks. Discord rate-limits presence updates, so this
     *  stays well clear of it while still following the game within a few seconds. */
    private const val RA_REPUSH_SECONDS = 15

    /** Polls (about a second each) connecting before the client is started again, and the most
     *  that grows to while it keeps failing (a slow network still gets its chance). */
    private const val STUCK_POLLS = 20
    private const val STUCK_POLLS_MAX = 80

    /** How long a sign-in (Connect, then the Discord app or the browser) has to land before the
     *  client may be started again under it. */
    private const val SIGN_IN_GRACE_MS = 5 * 60_000L

    /** Discord truncates a long state line; stay under it rather than being cut mid-word. */
    private const val RA_STATE_MAX = 126

    // Mirrors BridgeStatus in cpp/discord_bridge.cpp.
    const val DISABLED = 0
    const val DISCONNECTED = 1
    const val AUTHORIZING = 2
    const val CONNECTING = 3
    const val CONNECTED = 4
    const val FAILED = 5

    val status = mutableStateOf(DISABLED)
    val friends = mutableStateOf<List<DiscordFriend>>(emptyList())
    val error = mutableStateOf<String?>(null)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var pollJob: Job? = null
    private var presenceJob: Job? = null
    private var started = false

    // Whether the app is on screen. Out of sight nothing shows the status or the friends list, and
    // the device may be locked for hours: the helper drains the SDK once a second instead of twenty
    // times, and the poll below waits for the app to come back.
    private val foreground = MutableStateFlow(true)

    /** From the activity's onStart (true) and onStop (false). */
    fun setForeground(fg: Boolean) {
        if (foreground.value == fg) return
        foreground.value = fg
        // Back in sight: the poll below checks the connection straight away (see [backInSight]).
        if (fg) backInSight = true
        sendIdle()
    }

    /**
     * Set when ARMSX3 comes back on screen. Out of sight, Android freezes the app and the helper
     * and (Android 15 on the Odin 3) cuts their network a few seconds in, so Discord drops the
     * connection and the status with it. The SDK then reconnects on its own schedule, or sits on a
     * socket it has not noticed is dead, so the first poll back checks and repairs it at once.
     */
    @Volatile private var backInSight = false

    /** Until when a sign-in started by [authorize] may still land (uptime ms); 0 when none is. */
    private var signingInUntil = 0L

    private fun sendIdle() =
        send(DiscordIpc.MSG_IDLE, Bundle().apply { putBoolean(DiscordIpc.DATA_IDLE, !foreground.value) })

    // ---- helper-process link -------------------------------------------------------------
    //
    // The Discord SDK runs in :discord, not here. That is a licensing boundary: ARMSX2 is GPL-3.0+
    // and the SDK is proprietary, so they are two programs exchanging messages rather than one
    // linked binary. Nothing in this file may reference a com.discord class or DiscordNative —
    // both would fail to resolve in this process, which is exactly the intended guarantee.

    private var helper: Messenger? = null
    private var bound = false

    /** Last snapshot the helper sent. Read by the poll loop; written on the main thread. */
    private var lastState: Bundle? = null

    private val incoming = Messenger(Handler(Looper.getMainLooper()) { msg ->
        if (msg.what == DiscordIpc.MSG_STATE) lastState = msg.data
        true
    })

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            helper = service?.let { Messenger(it) }
            Log.i(TAG, "helper process connected")
            // Re-issue whatever the helper needs to know: a reconnect means a fresh process that
            // remembers nothing, so anything set before the bind has to be replayed.
            send(DiscordIpc.MSG_START, Bundle().apply { putString(DiscordIpc.DATA_TOKEN, savedToken) })
            pushPresence()
            sendIdle()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            // The helper died — a crash in the SDK, or the system reclaiming it. Nothing here is
            // lost: rebinding replays the token and the presence.
            Log.w(TAG, "helper process disconnected")
            helper = null
        }
    }

    private fun bindHelper() {
        if (bound) return
        val ctx = MainActivityRuntime.instance?.applicationContext ?: return
        val intent = Intent(ctx, com.armsx2.discord.DiscordService::class.java)
        bound = runCatching {
            ctx.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (!bound) Log.w(TAG, "could not bind the Discord helper")
    }

    /**
     * Drop the binding, which is what actually ends the helper.
     *
     * The service is bound-only and never started, so the last unbind destroys the process — and
     * with it every trace of the Discord SDK. That is the property worth preserving: with the
     * feature off, the proprietary library is not merely idle, it is not loaded at all.
     */
    private fun unbindHelper() {
        val ctx = MainActivityRuntime.instance?.applicationContext
        if (bound && ctx != null) runCatching { ctx.unbindService(connection) }
        bound = false
        helper = null
        lastState = null
    }

    private fun send(what: Int, data: Bundle? = null) {
        val target = helper ?: return
        runCatching {
            target.send(Message.obtain(null, what).apply {
                if (data != null) this.data = data
                replyTo = incoming
            })
        }.onFailure { Log.w(TAG, "ipc send($what) failed: ${it.message}") }
    }

    /** What a running game says about itself: a short line, a longer one, and how many of how many players. */
    private data class GameStatus(
        val text: String, val details: String, val players: Int, val max: Int, val pack: Int, val title: String,
    )

    private var lastGameStatus: GameStatus? = null

    /** Discord shows a player count only for a party, and a party needs an id. It says nothing. */
    private val gameParty = "game-" + java.util.UUID.randomUUID()

    /**
     * The status a game wrote for itself, or null. Any game can: it writes presence.txt next to its
     * EBOOT.BIN, as UTF-8 lines, whenever something changes, and once when it starts:
     *
     *     text=Playing!
     *     details=v1.5.1 - Character Select, Day Night Cycle
     *     players=3
     *     max=16
     *     pack=1
     *     title=The second version's name
     *
     * Discord gives text one row, with "(3 of 16)" behind it, and lets details run over several.
     * pack says which version of the game is running when one package holds several under one title
     * ID, and picks its picture from [PACK_PICTURES]; the regular game leaves it out. title is shown
     * in place of the package's own name. Any line may be left out, but one of text, title and pack
     * has to be there. A file from before this app was started is a leftover.
     */
    private fun gameStatus(): GameStatus? {
        val serial = MainActivityRuntime.currentGame.value?.serial?.takeIf { GAME_ID.matches(it) } ?: return null
        return runCatching {
            val file = java.io.File(com.armsx3.core.ARMSX3.rootDirectory, "config/dev_hdd0/game/$serial/USRDIR/presence.txt")
            val started = System.currentTimeMillis() -
                (android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime())
            // Cards keep times in steps of two seconds.
            if (!file.isFile || file.length() !in 1..4096 || file.lastModified() < started - 2000) return null
            val lines = file.readLines().associate { it.substringBefore('=').trim() to it.substringAfter('=', "").trim() }
            fun line(key: String) = lines[key].orEmpty().filter { !it.isISOControl() }.take(RA_STATE_MAX)
            // Discord turns down the whole status for a line of one character.
            val text = line("text").takeIf { it.length >= 2 }.orEmpty()
            val title = line("title").takeIf { it.length >= 2 }.orEmpty()
            val details = line("details").takeIf { it.length >= 2 }.orEmpty()
            val players = lines["players"]?.toIntOrNull() ?: 0
            val max = lines["max"]?.toIntOrNull() ?: 0
            val pack = lines["pack"]?.toIntOrNull() ?: 0
            if (text.isEmpty() && title.isEmpty() && pack == 0) return null
            // A count without a line of the game's own would read as remote play.
            if (text.isNotEmpty() && players in 1..max && max <= 1000) GameStatus(text, details, players, max, pack, title)
            else GameStatus(text, details, 0, 0, pack, title)
        }.getOrNull()
    }

    private val GAME_ID = Regex("[A-Z0-9]{9}")

    // Last RA line published, so the poll below only re-pushes when it actually changes.
    private var lastRaPresence = ""

    /**
     * The RetroAchievements line for Discord: the game's own rich presence, plus how many
     * achievements are unlocked and whether this is a Hardcore or Softcore run.
     *
     *     Exploring Ivalice, Lv 34 · 12/45 · Hardcore
     *
     * Empty when RA is off or the game has no set, in which case the bridge falls back to the
     * serial so the in-a-game marker still holds.
     *
     * The count follows the MODE: in hardcore it reports hardcore unlocks, otherwise any unlock.
     * Reporting softcore progress next to a "Hardcore" label would be actively misleading, which
     * is the whole reason the label is there.
     */
    private fun raPresence(): String {
        if (MainActivityRuntime.currentGame.value == null) return ""
        val presence = runCatching { com.armsx3.NativeApp.getRichPresence().orEmpty() }
            .getOrDefault("").trim()

        val badge = runCatching {
            val items = com.armsx2.ui.achievements.parseAchievementItems(
                com.armsx3.NativeApp.getAchievementsJSON().orEmpty(),
            )
            if (items.isEmpty()) return@runCatching ""
            val hardcore = com.armsx3.NativeApp.isHardcoreMode()
            val unlocked = if (hardcore) {
                // Guard the unknown case: -1 has every bit set, so a bare mask test would report
                // an unearned hardcore unlock on any build that omits the field.
                items.count { it.unlockedMask > 0 && (it.unlockedMask and 2) != 0 }
            } else {
                // Mask when present, boolean otherwise; a hardcore unlock counts as softcore too.
                items.count { if (it.unlockedMask >= 0) it.unlockedMask != 0 else it.unlocked }
            }
            // Emoji rather than plain words: this is one short line on someone else's screen, and
            // a trophy plus a colour reads at a glance where "12/45 Hardcore" needs parsing.
            // "Casual" not "Softcore" -- that is what our own hardcore toggle calls it, and the
            // two names for one mode in one app would be worse than either name alone.
            "\uD83C\uDFC6 $unlocked/${items.size}  ·  " +
                if (hardcore) "\uD83D\uDD34 Hardcore" else "\uD83D\uDD35 Casual"
        }.getOrDefault("")

        val line = listOf(presence, badge).filter { it.isNotBlank() }.joinToString("  ·  ")
        // Discord truncates a long state; trim the free-text presence rather than the badge, since
        // the counts are the part that cannot be inferred from anywhere else.
        return if (line.length <= RA_STATE_MAX) line
        else if (badge.isNotBlank()) badge
        else line.take(RA_STATE_MAX)
    }

    /**
     * A remote play session with a friend in it, on any of the devices. [players] of [most] are in. While there is one, Discord
     * reads "Playing remote play (2 of 4)" under the game, and all devices publish the same [id]
     * so Discord knows they are together. [hostGame] and [hostSerial] are the host's game, for the
     * friend's device, which runs no game of its own; on the host they stay null and it publishes
     * its own game as usual. Nobody's name or device goes into it.
     */
    data class RemotePlayParty(
        val id: String,
        val hostGame: String? = null,
        val hostSerial: String = "",
        val players: Int = 2,
        val most: Int = 2,
    )

    val remotePlay = mutableStateOf<RemotePlayParty?>(null)

    /** Both players are in: the host has started streaming, or the friend shows its first frame. */
    fun joinRemotePlay(party: RemotePlayParty) {
        remotePlay.value = party
    }

    /** That session is over. A newer one is left alone. */
    fun leaveRemotePlay(id: String) {
        if (remotePlay.value?.id == id) remotePlay.value = null
    }

    // What the bridge (discord_bridge.cpp) publishes outside a game; a friend's status is read
    // back with it, so the two must match.
    private const val LIBRARY_DETAILS = "In the library"

    // A PS3 title id, the only thing taken from a friend's cover caption as a serial. The
    // filename form (BLUS-30443) counts too; the cover repository names it without the dash.
    private val TITLE_ID = Regex("([A-Z]{4})-?([0-9]{5})")

    // Whether each cover address has a picture. Discord downloads the cover itself and shows a
    // question mark when it is missing, and keeps showing it even after a later update replaces it,
    // so an address is only ever sent once it is known to work. Until then the ARMSX3 logo shows,
    // and the cover follows a moment later. What each check found is remembered across launches;
    // a missing one is asked again once a launch in the background, for art added since.
    private const val KEY_COVERS_FOUND = "discord.covers.found"
    private const val KEY_COVERS_MISSING = "discord.covers.missing"
    private val coverExists = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val coverChecking = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val coverRechecked = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var coversLoaded = false

    private fun loadCovers() {
        if (coversLoaded) return
        coversLoaded = true
        runCatching {
            val prefs = MainActivityRuntime.prefs
            prefs.getStringSet(KEY_COVERS_FOUND, emptySet())?.forEach { coverExists[it] = true }
            prefs.getStringSet(KEY_COVERS_MISSING, emptySet())?.forEach { coverExists[it] = false }
        }
    }

    private fun rememberCover(url: String, found: Boolean) {
        coverExists[url] = found
        runCatching {
            val prefs = MainActivityRuntime.prefs
            val add = if (found) KEY_COVERS_FOUND else KEY_COVERS_MISSING
            val drop = if (found) KEY_COVERS_MISSING else KEY_COVERS_FOUND
            prefs.edit()
                .putStringSet(add, (prefs.getStringSet(add, emptySet()).orEmpty() + url).toSet())
                .putStringSet(drop, (prefs.getStringSet(drop, emptySet()).orEmpty() - url).toSet())
                .apply()
        }
    }

    /**
     * [url] when it is known to have a picture, otherwise "" (the logo). An address not checked
     * yet is checked in the background, and a found one re-publishes with the cover.
     */
    private fun coverOrLogo(url: String?): String {
        if (url.isNullOrBlank()) return ""
        loadCovers()
        val known = coverExists[url]
        if (known == true) return url
        if (known == false && !coverRechecked.add(url)) return ""
        if (coverChecking.add(url)) {
            scope.launch {
                val found = withContext(Dispatchers.IO) { coverFound(url) }
                coverChecking.remove(url)
                if (found != null) {
                    val was = coverExists[url]
                    rememberCover(url, found)
                    if (found && was != true) pushPresence()
                }
            }
        }
        return ""
    }

    /** True for a picture, false for a missing one, null when it could not be asked (no network):
     *  then nothing is remembered and it is asked again next time. */
    private fun coverFound(url: String): Boolean? = runCatching {
        val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        try {
            // One byte, not HEAD: some cover sources refuse HEAD, and a refusal would keep
            // their covers off the card for good.
            c.setRequestProperty("Range", "bytes=0-0")
            c.connectTimeout = 5000
            c.readTimeout = 5000
            when (c.responseCode) {
                in 200..299 -> true
                404, 410 -> false
                else -> null
            }
        } finally {
            c.disconnect()
        }
    }.getOrNull()

    /** Re-publish the current game; used on (re)connect and whenever the running game changes. */
    private fun pushPresence() {
        val game = MainActivityRuntime.currentGame.value
        lastRaPresence = raPresence()
        val own = gameStatus()
        lastGameStatus = own
        val party = remotePlay.value
        val hostGame = party?.hostGame
        if (party != null && hostGame != null) {
            // The friend's side of remote play: the host's game, with the cover this device would
            // show for it, derived from the serial the way a friend's row is.
            send(DiscordIpc.MSG_SET_PLAYING, Bundle().apply {
                putString(DiscordIpc.DATA_SERIAL, party.hostSerial)
                putString(DiscordIpc.DATA_TITLE, hostGame)
                putString(DiscordIpc.DATA_COVER, coverOrLogo(DiscordFriend("", hostGame, party.hostSerial, "").coverUrl))
                putString(DiscordIpc.DATA_RA, "")
                putString(DiscordIpc.DATA_PARTY, party.id)
                putInt(DiscordIpc.DATA_PLAYERS, party.players)
                putInt(DiscordIpc.DATA_MOST_PLAYERS, party.most)
                putBoolean(DiscordIpc.DATA_SHOW_GAME, showGameInStatus)
            })
            return
        }
        send(DiscordIpc.MSG_SET_PLAYING, Bundle().apply {
            putString(DiscordIpc.DATA_SERIAL, game?.serial.orEmpty())
            putString(DiscordIpc.DATA_TITLE, own?.title?.ifEmpty { null } ?: game?.displayTitle(false).orEmpty())
            putString(DiscordIpc.DATA_COVER, coverOrLogo(game?.let { g ->
                g.serial?.let { PACK_PICTURES[it to (own?.pack ?: 0)] ?: HOMEBREW_PICTURES[it] } ?: g.coverUrl
            }))
            // The game's own line where it leaves one, else the RetroAchievements one.
            // Remote play's line takes its place while friends are in.
            putString(DiscordIpc.DATA_RA, if (party != null) "" else own?.text?.ifEmpty { null } ?: lastRaPresence)
            putString(DiscordIpc.DATA_PARTY, party?.id ?: own?.takeIf { it.max > 0 }?.let { gameParty }.orEmpty())
            if (party != null) {
                putInt(DiscordIpc.DATA_PLAYERS, party.players)
                putInt(DiscordIpc.DATA_MOST_PLAYERS, party.most)
            } else if (own != null) {
                putString(DiscordIpc.DATA_DETAILS, own.details)
                putInt(DiscordIpc.DATA_PLAYERS, own.players)
                putInt(DiscordIpc.DATA_MOST_PLAYERS, own.max)
            }
            putBoolean(DiscordIpc.DATA_SHOW_GAME, showGameInStatus)
        })
    }

    /**
     * False when the SDK was not staged at build time — the UI hides the whole section.
     *
     * Answered by the helper process, so it is unknown until the first snapshot lands. Defaults to
     * true meanwhile: hiding the feature and then revealing it a second later looks broken, while
     * the reverse is invisible on a build that has the SDK.
     */
    private var helperAvailable = true

    fun available(): Boolean = helperAvailable

    var enabled: Boolean
        get() = available() && runCatching {
            MainActivityRuntime.prefs.getBoolean(PREF_ENABLED, false)
        }.getOrDefault(false)
        set(value) {
            runCatching { MainActivityRuntime.prefs.edit().putBoolean(PREF_ENABLED, value).apply() }
            if (value) start() else signOut()
        }

    private var savedToken: String
        get() = runCatching { MainActivityRuntime.prefs.getString(PREF_TOKEN, "") ?: "" }.getOrDefault("")
        set(value) {
            runCatching { MainActivityRuntime.prefs.edit().putString(PREF_TOKEN, value).apply() }
        }

    /** Announce on the in-game OSD when a friend joins. Default on: it is the point of the feature. */
    var notifyInGame: Boolean
        get() = runCatching { MainActivityRuntime.prefs.getBoolean(PREF_NOTIFY, true) }.getOrDefault(true)
        set(value) {
            runCatching { MainActivityRuntime.prefs.edit().putBoolean(PREF_NOTIFY, value).apply() }
            notifyState.value = value
        }

    /** Mirror of [notifyInGame] for Compose, which cannot observe SharedPreferences. */
    val notifyState = mutableStateOf(true)

    /** Name the game in the "Playing" status rather than ARMSX3. Default on. */
    var showGameInStatus: Boolean
        get() = runCatching { MainActivityRuntime.prefs.getBoolean(PREF_SHOW_GAME, true) }.getOrDefault(true)
        set(value) {
            runCatching { MainActivityRuntime.prefs.edit().putBoolean(PREF_SHOW_GAME, value).apply() }
            showGameState.value = value
            pushPresence()
        }

    /** Mirror of [showGameInStatus] for Compose. */
    val showGameState = mutableStateOf(true)

    // Who we had last poll, so a friend appearing can be told apart from a friend still being here.
    private var knownFriends: Set<String> = emptySet()

    /** Serial last published, so a game change re-publishes and a poll does not. */
    private var lastPresenceSerial: String? = null

    // Whether the first poll after connecting has been absorbed.
    //
    // An explicit flag, NOT "is the previous set empty". Inferring it was a real bug: connect with
    // nobody online and the very next arrival looks identical to the seed poll — empty before,
    // non-empty now — so the one notification most worth showing was the one always swallowed.
    private var seededFriends = false

    /** Friend who just came online, for the library banner to show. Cleared once it has been seen. */
    val justOnline = mutableStateOf<DiscordFriend?>(null)

    /** The signed-in Discord account: name and avatar. Null until connected. */
    val self = mutableStateOf<DiscordFriend?>(null)

    private const val FIELD_SEP = DiscordIpc.FIELD_SEP
    private const val RECORD_SEP = DiscordIpc.RECORD_SEP

    /**
     * Kept for call-site compatibility; there is nothing to bind any more.
     *
     * The SDK used to need ARMSX2's Activity to launch sign-in. It now lives in :discord and uses
     * DiscordAuthActivity over there, so handing it an Activity from this process would be handing
     * it a reference from the wrong process. Deliberately a no-op rather than deleted: the callers
     * are lifecycle hooks, and a missing one would be silent.
     */
    fun attachActivity(activity: Activity) {
        // Binding early means the helper is warm before anyone opens the Friends screen.
        if (enabled) bindHelper()
    }

    /** Bring the client up, reusing a stored token when there is one so sign-in is once, not daily. */
    fun start() {
        if (!available() || !enabled || started) return
        started = true
        notifyState.value = notifyInGame
        showGameState.value = showGameInStatus
        bindHelper()
        // Send it here TOO, not only from onServiceConnected.
        //
        // onServiceConnected fires once per binding. After a Disconnect the binding is still up, so
        // signing back in never produced a second callback — the helper kept the torn-down client
        // from MSG_STOP, Connect sent an authorize into it, and nothing happened until the app was
        // restarted and the bind was fresh. MSG_START is idempotent in the bridge (it only creates
        // a client when there isn't one), so sending it on both paths is free.
        //
        // A no-op when the bind is still in flight: send() drops it, and onServiceConnected covers
        // that case a moment later.
        send(DiscordIpc.MSG_START, Bundle().apply { putString(DiscordIpc.DATA_TOKEN, savedToken) })
        startPolling()
        startPresenceWatch()
    }

    fun authorize() {
        if (!available()) return
        // Authorizing implies enabling: someone pressing Connect has opted in, and requiring the
        // toggle first would just be a second thing to press.
        if (!enabled) {
            runCatching { MainActivityRuntime.prefs.edit().putBoolean(PREF_ENABLED, true).apply() }
        }
        if (!started) start()
        bindHelper()
        error.value = null
        signingInUntil = android.os.SystemClock.uptimeMillis() + SIGN_IN_GRACE_MS
        Log.i(TAG, "authorize() requested (started=$started, enabled=$enabled)")
        send(DiscordIpc.MSG_AUTHORIZE)
    }

    /**
     * A new Discord client with the saved sign-in. The bridge's start() does nothing while a client
     * exists (it only creates one), so a client that dropped or stalled is stopped first. The poll
     * sends the status again on the CONNECTED edge.
     */
    private fun restartClient() {
        send(DiscordIpc.MSG_STOP)
        send(DiscordIpc.MSG_START, Bundle().apply { putString(DiscordIpc.DATA_TOKEN, savedToken) })
    }

    fun signOut() {
        pollJob?.cancel(); pollJob = null
        presenceJob?.cancel(); presenceJob = null
        started = false
        savedToken = ""
        signingInUntil = 0L
        knownFriends = emptySet()
        seededFriends = false
        justOnline.value = null
        self.value = null
        send(DiscordIpc.MSG_STOP)
        // Then let go of the helper entirely, so the next Connect starts from a clean process
        // rather than reusing one whose client has just been destroyed.
        unbindHelper()
        status.value = if (available()) DISCONNECTED else DISABLED
        friends.value = emptyList()
        error.value = null
    }

    /**
     * Poll the bridge for status and friends.
     *
     * Polling rather than callbacks: the SDK fires on its own threads, so pushing into Kotlin would
     * need AttachCurrentThread and a global ref outliving the Activity. A one-second poll of two
     * cheap accessors costs nothing next to that, and this only runs while signed in.
     */
    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            var sinceRetry = 0
            var retryAfter = 5
            // Polls spent connecting (or with a signed-in client that never started) without
            // getting through, and how many to allow before building a fresh client.
            var stuckFor = 0
            var stuckLimit = STUCK_POLLS
            // RA rich presence changes AS YOU PLAY, unlike the game title -- so it cannot ride the
            // currentGame snapshotFlow alone. Re-checked here, but pushed only when the line really
            // changed and at most every RA_REPUSH_SECONDS: Discord rate-limits presence updates,
            // and some games update their RA line every few seconds.
            var sinceRaCheck = 0
            while (true) {
                // Nothing to show while out of sight, so wait here instead of asking every second.
                foreground.first { it }
                // No pump here any more: the SDK's callback queue is drained inside the helper, on
                // the thread that created the client. This loop only asks for a snapshot.
                bindHelper()
                send(DiscordIpc.MSG_QUERY)
                delay(1000)

                val snap = lastState
                if (snap == null) {
                    // Helper not answering yet. Say "connecting" rather than "failed" — a bind
                    // takes a moment and the SDK is not the thing that is slow.
                    if (enabled && status.value == DISABLED) status.value = CONNECTING
                    continue
                }

                helperAvailable = snap.getBoolean(DiscordIpc.DATA_AVAILABLE, true)
                val s = snap.getInt(DiscordIpc.DATA_STATUS, DISABLED)
                val wasConnected = status.value == CONNECTED
                status.value = s
                val back = backInSight
                backInSight = false

                // Publish presence on the CONNECTED edge, and whenever the running
                // game changes. pushPresence() had no callers at all, so rich
                // presence was never sent -- the client connected and then sat
                // there advertising nothing.
                //
                // And on the first poll back on screen: Discord may have dropped the status
                // while ARMSX3 was away, through a reconnect no poll saw, and a dead socket the
                // SDK still trusts shows itself on this write (it then reconnects, and the edge
                // sends the status again).
                val nowGame = MainActivityRuntime.currentGame.value?.serial.orEmpty()
                if (s == CONNECTED && (back || !wasConnected || nowGame != lastPresenceSerial)) {
                    lastPresenceSerial = nowGame
                    pushPresence()
                }

                snap.getString(DiscordIpc.DATA_FRESH_TOKEN)?.takeIf { it.isNotBlank() }?.let { fresh ->
                    savedToken = fresh
                    signingInUntil = 0L
                    Log.i(TAG, "authorization stored")
                }

                // A sign-in under way reads as disconnected here (the bridge has no status for
                // it), and a new client would throw it away: nothing below restarts the client
                // until it has landed or had its time.
                val signingIn = android.os.SystemClock.uptimeMillis() < signingInUntil
                val signedIn = enabled && savedToken.isNotBlank() && !signingIn

                if (back && signedIn) {
                    Log.i(TAG, "back in sight: status $s")
                    // Reconnect now rather than after the usual wait.
                    if (s == DISCONNECTED) { retryAfter = 5; sinceRetry = retryAfter - 1 }
                }

                // Connecting that never gets there (the SDK waiting out its own retry timer after
                // the network came back), or a helper that never started its client: start over
                // with a fresh client.
                val stuck = signedIn && (s == CONNECTING || s == DISABLED && helperAvailable)
                if (stuck && ++stuckFor >= stuckLimit) {
                    stuckFor = 0
                    stuckLimit = (stuckLimit * 2).coerceAtMost(STUCK_POLLS_MAX)
                    Log.i(TAG, "stuck at status $s: starting the Discord client again")
                    restartClient()
                } else if (!stuck) {
                    stuckFor = 0
                    if (s == CONNECTED) stuckLimit = STUCK_POLLS
                }

                // Reconnect after a drop. The SDK does not retry, and its connection does not
                // survive the app being backgrounded for long — swapping apps, or a device
                // sleeping. With a new client: MSG_START alone never reconnected a dropped one.
                if (s == DISCONNECTED && signedIn) {
                    if (++sinceRetry >= retryAfter) {
                        sinceRetry = 0
                        retryAfter = (retryAfter * 2).coerceAtMost(60)
                        Log.i(TAG, "connection dropped — reconnecting (next retry in $retryAfter s)")
                        restartClient()
                    }
                } else if (s == CONNECTED) {
                    sinceRetry = 0
                    retryAfter = 5
                }

                // Only touch the friends list while actually connected. A drop reports nobody
                // online, and letting that through would clear the known set — so reconnecting
                // would then announce every friend as a fresh arrival.
                if (s == CONNECTED) {
                    val current = parseFriends(snap.getString(DiscordIpc.DATA_FRIENDS).orEmpty())
                    announceArrivals(current)
                    friends.value = current

                    if (self.value == null) {
                        val f = snap.getString(DiscordIpc.DATA_SELF).orEmpty().split(FIELD_SEP)
                        val name = f.getOrNull(0).orEmpty()
                        if (name.isNotBlank()) {
                            self.value = DiscordFriend(
                                name = name,
                                game = "",
                                serial = "",
                                avatarUrl = f.getOrNull(1).orEmpty(),
                            )
                        }
                    }
                }

                if (s == CONNECTED && ++sinceRaCheck >= RA_REPUSH_SECONDS) {
                    sinceRaCheck = 0
                    if (raPresence() != lastRaPresence || gameStatus() != lastGameStatus) pushPresence()
                }

                error.value = if (s == FAILED) snap.getString(DiscordIpc.DATA_ERROR) else null
            }
        }
    }

    /**
     * Tell the player when somebody joins, on the emulator's own OSD so it lands over the game
     * rather than requiring them to be looking at the Friends screen.
     *
     * Only ARRIVALS: diffing against the previous set means a friend who is simply still online
     * does not re-announce every second. Departures are deliberately silent — someone quitting is
     * not news worth covering the game for.
     *
     * The first poll after connecting seeds the set without announcing. Otherwise signing in would
     * dump one notification per friend already playing, which is a wall, not an alert.
     */
    private fun parseFriends(raw: String): List<DiscordFriend> {
        if (raw.isBlank()) return emptyList()
        return raw.split(RECORD_SEP).mapNotNull { record ->
            val f = record.split(FIELD_SEP)
            val name = f.getOrNull(0).orEmpty()
            if (name.isBlank()) return@mapNotNull null
            val details = f.getOrNull(1).orEmpty()
            val state = f.getOrNull(2).orEmpty()
            // In the library a friend publishes LIBRARY_DETAILS and no second line.
            val inLibrary = details == LIBRARY_DETAILS && state.isBlank()
            // The serial is their cover's caption, as on ARMSX2. The second line is never one: it
            // is the RetroAchievements line or remote play's, and reading it as a serial was why
            // no friend ever had a cover here. Only a title id counts, so an older ARMSX3, which
            // captions the cover with the game's name, shows no cover rather than a broken one.
            val caption = f.getOrNull(4).orEmpty()
            DiscordFriend(
                name = name,
                game = if (inLibrary) "" else details,
                serial = TITLE_ID.matchEntire(caption)?.takeIf { !inLibrary }
                    ?.let { it.groupValues[1] + it.groupValues[2] }.orEmpty(),
                avatarUrl = f.getOrNull(3).orEmpty(),
            )
        }
    }

    private fun announceArrivals(current: List<DiscordFriend>) {
        val currentSet = current.map { it.name }.toSet()
        val previous = knownFriends
        knownFriends = currentSet

        // Absorb the first poll after connecting without announcing: signing in should not dump one
        // notification per friend already playing.
        if (!seededFriends) {
            seededFriends = true
            return
        }
        if (!notifyInGame) return

        val arrivals = current.filterNot { it.name in previous }
        if (arrivals.isEmpty()) return

        // One surface for both cases. This used to branch: emulator OSD in a game, Compose banner
        // in the library. The OSD is text-only, so it could not show an avatar and looked nothing
        // like the library's version of the same event. The banner is composed at the Activity
        // root, so it draws over the game too and there is no reason to keep a second path.
        //
        // Last arrival wins if several land at once; a stack of banners over a game would be worse
        // than the one that is actually current.
        arrivals.forEach { friend -> justOnline.value = friend }
    }

    /**
     * Publish whatever is running.
     *
     * Watches [MainActivityRuntime.currentGame] instead of being called from the launch paths —
     * there are five places that assign it, and a snapshot flow catches every one of them, plus any
     * added later. A missed call site here would be invisible: presence would simply be stale.
     */
    private fun startPresenceWatch() {
        presenceJob?.cancel()
        presenceJob = scope.launch {
            // pushPresence reads currentGame itself, so this only needs to know it changed. The
            // cover it sends is the same URL the library renders — Discord takes a URL, so there
            // is nothing to upload per game and a title with no published cover falls back.
            snapshotFlow { MainActivityRuntime.currentGame.value to remotePlay.value }.collect { pushPresence() }
        }
    }
}
