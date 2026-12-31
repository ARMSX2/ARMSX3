package com.armsx2.runtime

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import com.armsx2.data.library.GameLibraryRepository
import android.content.SharedPreferences
import android.content.res.Configuration
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.ViewCompat
import androidx.lifecycle.lifecycleScope
import com.armsx2.BuildConfig
import com.armsx2.EmuState
import com.armsx2.FilenameParser
import com.armsx2.GameInfo
import com.armsx2.PlayTime
import com.armsx2.input.ControllerMappings
import com.armsx2.input.SoftKeyboard
import com.armsx2.runtime.MainActivityRuntime.Companion.internalBiosDir
import com.armsx2.runtime.MainActivityRuntime.Companion.romsDirs
import com.armsx2.ui.Colors
import com.armsx2.ui.InGameOverlay
import com.armsx2.ui.WindowImpl
import compose.icons.LineAwesomeIcons
import compose.icons.lineawesomeicons.Android
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import com.armsx3.AssetUtil
import com.armsx3.NativeApp
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import androidx.core.net.toUri
import androidx.core.content.edit

private const val LIGHT_NAVIGATION_BAR_SCRIM = 0x04000000
private const val DARK_NAVIGATION_BAR_SCRIM = 0x0A000000

private const val STICK_DEAD = 0.15f
// Trigger (L2/R2) dead-low: much smaller than the stick deadzone — triggers want fine
// control and full range. Just enough to swallow resting-axis noise on cheaper / non-Xbox
// pads; the value is re-normalized past it (see sendTrigger) so pressure ramps smoothly
// from 0 instead of flickering on/off at a hard threshold — the jitter those pads showed.
private const val TRIGGER_DEAD = 0.06f
// Threshold past which a stick remapped to D-pad / face buttons registers as a
// digital press. Higher than STICK_DEAD so a resting/wobbling stick doesn't fire.
private const val STICK_DIGITAL_THRESHOLD = 0.5f
// How far a trigger has to travel before Auto mode takes it as someone using the controller (see
// isDeliberateControllerMotion). Halfway, like a stick: well past resting noise. The pad itself
// still reads a trigger from TRIGGER_DEAD up; this only decides when the touch controls hide.
private const val TRIGGER_DIGITAL_THRESHOLD = 0.5f
private const val UI_NAV_DEAD = 0.20f
private const val UI_NAV_RELEASE_DEAD = 0.06f
private const val UI_HAT_DEAD = 0.50f
private const val UI_NAV_DOMINANCE = 1.35f
private const val UI_OVERLAY_RELEASE_MS = 80L
private const val UI_KEY_AXIS_SUPPRESS_MS = 220L
// Hold-to-repeat cadence for controller menu navigation: first auto-repeat
// after the initial hold, then steady repeats while the stick/dpad is held.
private const val NAV_REPEAT_INITIAL_MS = 340L
private const val NAV_REPEAT_INTERVAL_MS = 110L

// During a hotkey capture, a 2nd keycode arriving within this window of the
// first DOWN is treated as part of the SAME physical press (some controllers
// emit two codes per button) rather than a deliberate modifier+key combo.
// A real combo is a held first button + a later second press, well past this.
private const val COMBO_MIN_GAP_MS = 40L

open class MainActivityRuntime : ComponentActivity() {
    private var lastUiNavCode = 0
    private var lastUiNavAt = 0L
    private var lastUiNavWasAxis = false
    private var overlayAxisX = 0
    private var overlayAxisY = 0
    private var overlayHorizontalReleaseAt = 0L
    private var libraryAxisX = 0
    private var libraryAxisY = 0

    companion object {
        var instance: MainActivityRuntime? = null
        lateinit var prefs: SharedPreferences
        val setupComplete = mutableStateOf(false)
        // Set at launch when a restored-but-unusable setup is detected (Auto Backup
        // brought back prefs incl. setupComplete, but the ROMs folder permission
        // didn't survive the reinstall). Drives a one-time explanatory toast; the
        // wizard is re-shown so the user can re-grant folder access.
        val setupRecoveryNeeded = mutableStateOf(false)
        val setupEditorVisible = mutableStateOf(false)
        val nativeReady = mutableStateOf(false)
        // Tree URI of the user-picked PCSX2 system folder (where bios/,
        // memcards/, etc. should live). Persisted as `systemDir` pref.
        // When unset, emucore falls back to getExternalFilesDir(null)
        // (Android/data/<package>/files).
        val systemDir = mutableStateOf<String?>(null)
        val bios = mutableStateOf<String?>(null)
        // Tree URI of the folder the user picked their BIOS from. Persisted
        // separately from `bios` (the path of the copied private file) so
        // re-entering setup can re-scan the original folder without
        // forcing the user to re-pick.
        val biosDir = mutableStateOf<String?>(null)

        /** Persisted list of ROM-folder tree URIs. Replaces the legacy
         *  single-folder `romsDir` pref (kept readable as a one-element
         *  list at load time). The setup wizard's ROMs page lets the user
         *  add/remove entries; the library scans every entry and merges
         *  results de-duplicated by URI. Empty list = no library. */
        val romsDirs = mutableStateOf<List<String>>(emptyList())

        /** Update [romsDirs] state and persist as JSON. Drops the legacy
         *  single-string pref so we don't keep two views in sync forever. */
        fun setRomsDirs(dirs: List<String>) {
            romsDirs.value = dirs
            val arr = org.json.JSONArray()
            for (d in dirs) arr.put(d)
            // commit = true: this is a rare, user-initiated write whose loss costs
            // the user a repeat of setup. edit{} defaults to apply(), which is
            // asynchronous -- if the process dies before it flushes, the folder
            // silently vanishes and the library shows "No ROMs folders configured"
            // for a folder that was definitely added. The synchronous cost here is
            // irrelevant; the durability is not.
            prefs.edit(commit = true) {
                putString("romsDirs", arr.toString())
                    .remove("roms")
            }
        }

        // Default backend is "auto" — emucore's GSUtil::GetPreferredRenderer
        // picks at runtime per device. The setup wizard no longer asks; the
        // in-game overlay's Renderer tab is where users override (OpenGL /
        // Software cycle, plus Mali/Adreno-specific paths once those land).
        // `upscale` (1.0..5.0) still persists; it's exposed in the in-game
        // overlay's Renderer tab.
        val renderer = mutableStateOf("auto")
        val upscale = androidx.compose.runtime.mutableFloatStateOf(1.0f)

        /** Active custom Vulkan driver id (matches `CustomDriver.InstalledDriver.id`).
         *  Null = system Vulkan loader. Set from the setup wizard's driver
         *  chip. Applied to native via CustomDriver.applyToNative inside
         *  applyRendererPrefs BEFORE runVMThread enters MTGS::Open, which
         *  is when Vulkan::LoadVulkanLibrary reads the pinned path. */
        val customDriverId = mutableStateOf<String?>(null)

        private val eDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        private val eScope = CoroutineScope(eDispatcher)

        /**
         * Scope for boot-time synthetic input that must run WHILE the VM is booting.
         *
         * It cannot be [eScope]: [eDispatcher] is a single thread, and start()'s `invoke { }` block
         * occupies it with the BLOCKING `NativeApp.runVMThread()` for the entire game session.
         * Coroutine dispatch is cooperative, so a job launched on [eScope] during boot is starved
         * until the game EXITS and the thread frees — which is exactly why the Auto-Progressive-Scan
         * Triangle+Cross hold never fired for anyone (it "released" 15 s after a long-dead VM). Run it
         * on an independent pool instead — the same shape EmuCoreX uses (`Dispatchers.Default`). Every
         * JNI it touches (setPadButton/hasActiveVM/getGameCRC) is already thread-safe.
         */
        private val auxScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)

        /**
         * Resolve the user-chosen system folder (a SAF tree URI persisted
         * as `systemDir`) to a POSIX path emucore can use as
         * `EmuFolders::DataRoot`. Memcards / savestates / configs land
         * under it.
         *
         * Tree URIs from OpenDocumentTree look like
         *   content://com.android.externalstorage.documents/tree/primary%3APCSX2
         * The "primary:" prefix means the volume is the primary external
         * storage (`/storage/emulated/0`); other prefixes are SD-card or
         * removable volume IDs which mount under `/storage/<volumeId>`.
         *
         * Returns null when systemDir is unset, malformed, or this
         * Android build can't translate the tree URI (rare). Caller
         * falls back to the app's externalFilesDir in that case.
         *
         * Caveat: emucore's POSIX FileSystem APIs require the resolved path to
         * be writable without broad shared-storage privileges. On modern
         * Android, that generally means app-private storage.
         */
        fun systemDirPosix(): String? {
            val v = systemDir.value ?: return null
            // Volume-choice model stores an absolute app-specific path directly
            // (e.g. the SD card's Android/data/<pkg>/files). Legacy installs may
            // still hold a SAF tree-URI string; resolve those the old way.
            return if (v.startsWith("content://")) resolveTreeUriToPosix(v) else v
        }

        /**
         * [systemDirPosix], read from the saved choice instead of [systemDir]. For code that can
         * run with ARMSX3 closed.
         *
         * [systemDir] is loaded by onCreate. A provider queried by another app (the Files app
         * browsing ARMSX3's storage, a library manager asking what is installed) can start the
         * process on its own, and then [systemDir] is still null, which reads as the internal
         * default: with the data folder on an SD card, the Files app showed the internal folder,
         * and games dropped there never reached the emulator. Setup writes the preference and
         * [systemDir] together, so in a running app the two agree.
         */
        fun savedSystemDirPosix(context: Context): String? {
            val v = context.getSharedPreferences("ARMSX2", Context.MODE_PRIVATE)
                .getString("systemDir", null) ?: return null
            return if (v.startsWith("content://")) resolveTreeUriToPosix(v) else v
        }

        /** `<DataRoot>/inputprofiles/` — the portable folder both touch-layout and
         *  controller-mapping profiles mirror themselves into, so they survive a
         *  data-folder move and can be shared or hand-dropped. Null when no system
         *  dir is configured yet; created on demand.
         *
         *  Lives here rather than in either profile store because BOTH need it and
         *  the fallback below is the subtle part: systemDirPosix() is null for the
         *  DEFAULT (private app folder), so it falls back to getExternalFilesDir,
         *  which is exactly where the native core puts EmuFolders::InputProfiles.
         *  Two copies of that reasoning would be one copy too many. */
        fun inputProfilesDir(): File? {
            val root = systemDirPosix()
                ?: instance?.applicationContext?.getExternalFilesDir(null)?.absolutePath
                ?: return null
            val dir = File(root, "inputprofiles")
            if (!dir.exists()) runCatching { dir.mkdirs() }
            return if (dir.isDirectory) dir else null
        }

        /** App-specific data dir on a removable/secondary volume (SD card),
         *  e.g. /storage/<volId>/Android/data/<pkg>/files. Always raw-writable
         *  by the native core with NO permission under scoped storage, which is
         *  why it works on the Play build where arbitrary folders cannot.
         *  getExternalFilesDirs()[0] is primary/internal; [1..] are removable
         *  volumes (entries may be null while a card is unmounting). Returns the
         *  first usable secondary path, or null when no SD card is present. */
        fun sdCardDataDir(context: Context): String? {
            val dirs = context.getExternalFilesDirs(null)
            for (i in 1 until dirs.size) {
                val d = dirs[i] ?: continue
                return d.absolutePath
            }
            return null
        }

        /** Directory holding the configured BIOS file, used by
         *  NativeApp.initializeOnce to point EmuFolders::Bios at the real
         *  BIOS location. Null when no BIOS is configured yet —
         *  initializeOnce then falls back to [internalBiosDir]. */
        fun biosFolderPosix(): String? =
            bios.value?.takeIf { it.isNotEmpty() }?.let { File(it).parent }

        /** App-private BIOS folder, ALWAYS readable by the native core regardless
         *  of the chosen data root. The BIOS must live here (NOT under a custom /
         *  SD systemDir): on Android 11+ the native FileSystem APIs can't reliably
         *  open a BIOS that sits on a removable volume or a SAF-picked folder, so a
         *  game booted with the data root on SD failed VM init (BIOS load) and
         *  bounced back to the library. This mirrors the design documented in
         *  native-lib initialize() ("p_szbiosfolder is always externalFilesDir/bios").
         *  Memcards / saves / configs still follow the chosen data root. */
        fun internalBiosDir(context: Context): File =
            File(context.getExternalFilesDir(null) ?: context.dataDir, "bios")

        /** URI-string-independent POSIX resolver. Pulled out of
         *  systemDirPosix so the setup wizard can probe a freshly-picked
         *  URI for writability before persisting it. Returns null if the
         *  URI is malformed or its volume ID isn't translatable. */
        fun resolveTreeUriToPosix(uriString: String?): String? {
            val raw = uriString ?: return null
            val uri = try {
                raw.toUri() } catch (_: Exception) { return null }
            val docId = try {
                android.provider.DocumentsContract.getTreeDocumentId(uri)
            } catch (_: Exception) { null } ?: return null
            val parts = docId.split(":", limit = 2)
            if (parts.size != 2) return null
            val (volumeId, relPath) = parts
            return when (volumeId) {
                "primary" -> "/storage/emulated/0/$relPath"
                else -> "/storage/$volumeId/$relPath"
            }
        }

        /**
         * Probe the resolved POSIX path for emucore-compatible write
         * access. Creates a `.armsx3-write-probe` file, deletes it,
         * returns true on success.
         *
         * Catches the scoped-storage trap: Android lets the SAF tree-URI
         * permission survive the picker, so reads work, but raw `fopen`/`mkdir`
         * from emucore can still fail with EACCES during memcard / savestate /
         * config generation. We probe up-front so the wizard can refuse to
         * advance and keep writable emulator data in app-private storage.
         */
        fun validateSystemDirWritable(posixPath: String): Boolean {
            val dir = File(posixPath)
            // A few tries before calling a folder unwritable: shared storage can refuse a write for
            // a moment while the app starts, and the answer decides which folder this whole launch
            // uses (see assetCopyRoot).
            repeat(3) { attempt ->
                if (probeWritable(dir)) return true
                if (attempt < 2) runCatching { Thread.sleep(100) }
            }
            return false
        }

        private fun probeWritable(dir: File): Boolean = try {
            if (!dir.exists() && !dir.mkdirs()) {
                false
            } else if (!dir.isDirectory) {
                false
            } else {
                // A probe name of its own each time. With one fixed name, a probe left behind by a
                // process that died between create and delete made createNewFile() return false,
                // "not writable", on every launch after that, and two threads probing at once failed
                // one of them. Either way the app quietly ran from its own folder instead of the
                // user's, and their saves looked gone. The old fixed name is cleared if it was left.
                File(dir, ".armsx3-write-probe").takeIf { it.exists() }?.delete()
                val probe = File(
                    dir,
                    ".armsx3-write-probe-${android.os.Process.myPid()}-${Thread.currentThread().id}-${System.nanoTime()}",
                )
                val ok = probe.createNewFile()
                if (ok) probe.delete()
                ok
            }
        } catch (_: Exception) {
            false
        }

        val surface = mutableStateOf<EmulationSurface?>(null)

        @JvmField
        val eState = mutableStateOf(EmuState.STOPPED)

        // Active quick save/load slot (0-9), cycled by the "Cycle Save Slot"
        // hotkey. Quick Save/Load State hotkeys read this so users aren't pinned
        // to slot 0.
        val currentSaveSlot = androidx.compose.runtime.mutableIntStateOf(0)

        // Limiter mode fast-forward engages. Unlimited (3), NOT Turbo (1): Turbo caps at
        // EmulationSpeed.TurboScalar (2.0x) and reporters consistently saw no speed-up from
        // it, while "frame limit off" — which is this same mode 3 — visibly fast-forwarded.
        // Use the path that demonstrably works instead of shipping a second one that doesn't.
        const val FF_LIMITER_MODE = 3

        // Fast-forward SPEED slider (in-game pause menu, under Frame Limit). Stored as an integer
        // multiplier 2..10 (×); FF_SPEED_UNLIMITED = no cap, which reuses the mode-3 uncapped path
        // above and is the default (unchanged behaviour). Below the top, ffLimiterMode() pushes the
        // Turbo scalar to native and engages Turbo (mode 1) so fast-forward runs at the chosen speed.
        const val FF_SPEED_UNLIMITED = 11
        private const val KEY_FF_SPEED = "ff.speed"
        fun fastForwardSpeed(): Int =
            runCatching { prefs.getInt(KEY_FF_SPEED, FF_SPEED_UNLIMITED) }
                .getOrDefault(FF_SPEED_UNLIMITED).coerceIn(2, FF_SPEED_UNLIMITED)

        fun setFastForwardSpeed(v: Int) {
            runCatching { prefs.edit().putInt(KEY_FF_SPEED, v.coerceIn(2, FF_SPEED_UNLIMITED)).apply() }
        }

        /** Limiter mode for engaging fast-forward, honouring the FF-speed slider. Unlimited at the
         *  top (mode 3); otherwise push the Turbo scalar and return Turbo (mode 1). Call only when
         *  actually engaging FF — it has the side effect of setting the scalar. */
        fun ffLimiterMode(): Int {
            val s = fastForwardSpeed()
            if (s >= FF_SPEED_UNLIMITED) return FF_LIMITER_MODE
            runCatching { NativeApp.setTurboScalar(s.toFloat()) }
            return 1 // Turbo, at the scalar just pushed
        }

        // Latched state for the "Fast Forward (toggle)" hotkey: each press flips between
        // fast-forward and the base limiter mode (vs. the hold variant which is momentary).
        // Reset to false whenever a game starts.
        @Volatile var fastForwardToggleActive = false

        /** Read-only view of the fast-forward latch, for UI that only needs to DISPLAY it (the
         *  second-display panel shows a ▶▶ marker while carrying the OSD). */
        fun isFastForwardActive(): Boolean = fastForwardToggleActive

        // Latched state for the "Slow Down (toggle)" hotkey (LimiterModeType::Slomo).
        // Mutually exclusive with the fast-forward latch; blocked in RA hardcore.
        @Volatile var slowDownToggleActive = false

        // Runtime gyro enable (issue #337), driven by the GYRO_TOGGLE / GYRO_HOLD hotkeys.
        // Session-only by design — a mid-game silence, not a persisted preference, so it
        // never contradicts the Gyro Mode setting the user chose. Compose state:
        // TouchControlsOverlay's DisposableEffect keys on it and starts/stops the sensor.
        // Stopping emits (0,0), which releases the gyro's contribution to the merged
        // stick, so the physical stick is left driving on its own.
        val gyroActive = mutableStateOf(true)

        // Bridge to the live AndroidGyroscopeInput's recenter(). The sensor instance is
        // remembered inside TouchControlsOverlay, so the runtime (which owns hotkey
        // dispatch) has no other handle on it. Set while a gyro session is registered and
        // nulled on dispose, so GYRO_RECENTER can tell "no motion running" from a real
        // recenter instead of silently doing nothing.
        @Volatile var gyroRecenterHook: (() -> Unit)? = null

        // #254: whether the emulated USB keyboard is attached for the running
        // game (resolved Settings.usbKeyboard, cached at launch in
        // applyRendererPrefs). Read hot in dispatchKeyEvent to decide whether a
        // physical keyboard's key events should be forwarded to the USB device
        // instead of driving the pad / frontend. Cheap flag so the per-event
        // path doesn't touch ConfigStore.
        @Volatile var usbKeyboardActive = false

        /** TOGGLE_KEYBOARD hotkey: raise or drop the Android IME that feeds the emulated USB
         *  keyboard. Bound to a spare pad button so chat can be opened mid-game without
         *  pausing — which is the whole point, and why this isn't a settings toggle.
         *
         *  Reports instead of silently doing nothing when the USB keyboard isn't attached:
         *  the keystrokes would go nowhere and the user would have no way to tell why. */
        fun toggleSoftKeyboard() {
            val act = instance ?: return
            if (eState.value == EmuState.STOPPED) return
            if (!usbKeyboardActive) {
                act.runOnUiThread {
                    android.widget.Toast.makeText(
                        act,
                        "Turn on Emulate USB Keyboard (Network settings) first",
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                }
                return
            }
            act.runOnUiThread { SoftKeyboard.toggle(act) }
        }

        // Cached metadata for the currently-running game. Populated when
        // The library opens a card (so we have title, serial, compatibility,
        // extension and the cover URL ready), cleared when the user
        // launches via paths that don't have a GameInfo handy (Swap/Boot Disc
        // file picker, BIOS-only boot). InGameOverlay reads this for its
        // top-left game info block — falls back to NativeApp.getPause* +
        // a runtime compat lookup when it's null.
        val currentGame = mutableStateOf<GameInfo?>(null)

        val focusRequester = FocusRequester()

        private var m_szGamefile = ""
        /** The controllers the current game's launch gave each player, or empty ([SessionPins]). */
        @Volatile internal var launchPlayers: List<String> = emptyList()
            private set
        private val pendingExternalLaunch = mutableStateOf<String?>(null)
        private var pendingExternalPlayers: List<String> = emptyList()
        // The queued launch is ARMSX3's own restart (RestartActivity), not another app's: the
        // player picked it in ARMSX3, so stopping it returns to the library like any other game.
        @Volatile private var pendingLaunchIsRestart = false
        // A library game tapped before native init finished — deferred and fired once
        // nativeReady. Fixes the first-cold-launch / DeX crash: applyRendererPrefs
        // pushed GS settings before the base settings layer existed → native SIGSEGV.
        private val pendingLaunch = mutableStateOf<Pair<String, GameInfo?>?>(null)

        fun invoke(task: suspend () -> Unit) {
            eScope.launch {
                task()
            }
        }

        private val vmLifecycleLock = Any()
        @Volatile private var vmStopInProgress = false
        @Volatile private var vmRestartAfterStop = false
        @Volatile private var vmRunLoopActive = false
        // A run loop took vmRestartAfterStop and queued start(), which has not begun yet. stop()'s
        // shutdown task finishes after the run loop on a Restart, finds the flag already taken, and
        // must not then treat the stop as a return to the library: that cleared currentGame, so the
        // restarted game booted on global settings, without everything set for it in-game.
        @Volatile private var vmRestartQueued = false

        // Quit-after-the-VM-stops latch — set by the "Close Game & Quit" hotkey, or by
        // a frontend-launched game's Close Game. One-shot: read+cleared by
        // finishToLauncherIfRequested in whichever terminal STOPPED branch fires first.
        @Volatile var quitAfterStop = false
        // True while the CURRENT game was launched from an external frontend intent.
        @Volatile var launchedExternally = false

        /** Terminal (non-restart) STOPPED branches call this: if a quit was requested,
         *  finish the Activity back to the launcher/frontend AFTER the VM has fully
         *  unwound and flushed (memcards/savestate). Marshalled to the UI thread. */
        private fun finishToLauncherIfRequested() {
            if (quitAfterStop) {
                quitAfterStop = false
                instance?.runOnUiThread { instance?.finishAndRemoveTask() }
            }
        }

        /** Close the running game the way the user asked for. When the game came from an
         *  external frontend (ES-DE / Cocoon / Daijishō) and the opt-in is on, finish the
         *  app so the frontend regains focus instead of dropping the user into the ARMSX2
         *  library.
         *
         *  EVERY close route must come through here. The hotkeys used to inline this check
         *  while the in-game menu's Close action called stop() directly, so the menu
         *  silently ignored "Exit to launcher on close" and users had to bind a hotkey to
         *  work around it. One chokepoint means the two can't drift apart again. */
        @JvmStatic
        fun closeGame(saveAutosave: Boolean = false) {
            if (launchedExternally && prefs.getBoolean("ui.exitToLauncherExternal", true))
                quitAfterStop = true
            stop(saveAutosave = saveAutosave)
        }

        /** What a hotkey that ends the game asks before doing it. */
        enum class HotkeyQuestion { CLOSE, QUIT, RESTART }

        /**
         * The Close Game, Close Game & Quit and Reset Game hotkeys ask first: a hotkey is easy to
         * press by mistake, and all three lose whatever the game has not saved. The game holds
         * paused while the question is up; Cancel is selected, and Cancel, B or Back goes back to
         * the game. The question has the pad to itself, so pressing the hotkey twice answers nothing.
         */
        fun askHotkey(question: HotkeyQuestion) {
            if (com.armsx2.ui.common.GlobalConfirm.pending.value != null || vmStopInProgress) return
            val i18n = com.armsx2.i18n.I18n
            val title = i18n.get(
                when (question) {
                    HotkeyQuestion.CLOSE -> "hotkeys.confirmClose.title"
                    HotkeyQuestion.QUIT -> "hotkeys.confirmQuit.title"
                    HotkeyQuestion.RESTART -> "xmb.restart.ask"
                },
            )
            val message = i18n.get("hotkeys.confirmClose.message")
            val act = {
                when (question) {
                    HotkeyQuestion.CLOSE -> closeGame()
                    HotkeyQuestion.QUIT -> exitApp()
                    HotkeyQuestion.RESTART -> restart()
                }
            }
            com.armsx3.Rpcs3Bridge.releaseAllButtons()
            if (com.armsx2.ui.xmb.XmbMode.active.value) {
                // As the console asks: the XMB over the paused game, with the question on it.
                InGameOverlay.open()
                val xmb = com.armsx2.ui.xmb.XmbInGame.controllerFor(currentGame.value?.uri?.toString())
                xmb.closeAll()
                com.armsx2.ui.xmb.XmbDialogs.ask(
                    xmb, title, message, i18n.get("xmb.yes"), i18n.get("xmb.no"),
                    onConfirm = act,
                    onDismiss = { if (WindowImpl.overlayVisible.value) InGameOverlay.toggle() },
                )
                return
            }
            pauseForOverlay()
            com.armsx2.ui.common.GlobalConfirm.ask(
                title = title,
                message = message,
                confirmLabel = i18n.get(
                    when (question) {
                        HotkeyQuestion.CLOSE -> "action.close"
                        HotkeyQuestion.QUIT -> "games.toolbar.exit"
                        HotkeyQuestion.RESTART -> "memcard.restart"
                    },
                ),
                destructive = true,
                onDismiss = ::resume,
                overGame = true,
                onConfirm = act,
            )
        }

        /** Fully exit the app (the library Exit button and hold-back gesture route
         *  here). VM-safe: if a game is running, flush it first (quitAfterStop +
         *  async stop(), which finishes once the VM unwinds via the STOPPED branch);
         *  if already stopped, finish immediately. Never finish inline on a running
         *  VM — stop() is async and inline finish would skip the memcard/savestate
         *  flush (the same reason QUIT_APP uses the latch). */
        @JvmStatic
        fun exitApp() {
            if (eState.value == EmuState.STOPPED && !vmStopInProgress && !vmRunLoopActive) {
                instance?.runOnUiThread { instance?.finishAndRemoveTask() }
            } else {
                quitAfterStop = true
                stop()
            }
        }

        @JvmStatic
        fun isVmStopInProgress(): Boolean = vmStopInProgress

        /** Nothing booted, booting or shutting down. The library scans only then: a scan mounts disc
         *  images, and eState alone reads STOPPED while the core is still tearing down. */
        @JvmStatic
        fun isVmIdle(): Boolean = eState.value == EmuState.STOPPED && !vmStopInProgress && !vmRunLoopActive

        /** True from game/BIOS boot until we are back in the library. This — not currentGame —
         *  decides which rotation tier applyEmulationOrientation() uses: a BIOS boot has no
         *  GameInfo yet is still emulation, so keying on currentGame made the BIOS follow the
         *  LAUNCHER rotation (reported as "BIOS ignores the Renderer rotation and goes portrait"). */
        private var emulationOwnsOrientation = false

        /** The single "we're back in the library" cleanup: drop the current-game pointer (so
         *  Settings reverts to Global scope) and hand the Activity's rotation back to the
         *  launcher preference.
         *
         *  This MUST run on every terminal path out of the VM. It used to live only inside
         *  stop()'s post-shutdown branch, which is guarded on `!vmRunLoopActive` — a flag the
         *  VM thread clears from its own finally. stop() usually evaluates that guard first, so
         *  the block was skipped and the surviving path never reverted anything: the launcher
         *  stayed locked in the game's landscape until the process was killed. Idempotent. */
        private fun onReturnedToLibrary() {
            currentGame.value = null
            com.armsx2.input.PadRouter.endSession()
            emulationOwnsOrientation = false
            // Never leave the device pinned once the game is gone (#425).
            com.armsx2.ui.ScreenPinning.stop()
            stopAutoProgressiveScanHold()
            // Drop pressure-modifier bookkeeping: a button still held when the game exits would
            // otherwise stay in the set and be re-emitted into the NEXT session.
            com.armsx2.ui.touch.TouchControls.clearHeldPressureKeys()
            com.armsx2.BatteryWatcher.resetForNewSession()
            instance?.runOnUiThread { instance?.applyEmulationOrientation() }
        }

        // ---- Auto Progressive Scan -------------------------------------------------------
        // Some PS2 titles (Tekken 4, a number of Criterion games) offer 480p progressive output
        // only if Triangle+Cross are held while the game boots — on real hardware you hold them
        // from power-on. We reproduce that as a synthetic pad hold; games without the prompt
        // simply ignore it. Codes match applyPadButton()'s switch in native-lib.cpp.
        private const val PAD_CODE_TRIANGLE = 100
        private const val PAD_CODE_CROSS = 96

        /** How long to keep the combo held. Titles probe it at very different points — some well
         *  after the PS2 logo — so this deliberately spans the whole boot sequence. */
        private const val AUTO_PROGRESSIVE_HOLD_MS = 30_000L
        /// How often the synthetic Triangle+Cross hold is re-pressed. Must be well under a frame
        /// budget's worth of pad polling so the game never samples a gap, and short enough that a
        /// pad re-init can't swallow the whole hold.
        // Achievement-progress capture cadence. The first wait lets RetroAchievements resolve the
        // set over the network after boot; the poll only exists so a process killed mid-session
        // still leaves a recent figure in the library. Neither is latency-sensitive.
        private const val ACHIEVEMENT_SNAPSHOT_FIRST_MS = 15_000L
        private const val ACHIEVEMENT_SNAPSHOT_POLL_MS = 120_000L

        private const val AUTO_PROGRESSIVE_REASSERT_MS = 200L
        /// Keep holding this long after the game's ELF starts, then let go — the 480p prompt is
        /// checked at game start, and holding into the menus would fight the player. 8 s (up from 4)
        /// gives margin for titles that probe a few seconds into the ELF, once past the intro logos;
        /// a continuously-held button presents no fresh press edge, so it won't drive early menus.
        private const val AUTO_PROGRESSIVE_POST_ELF_MS = 8_000L

        /** Pad writes are dropped while no VM exists (applyPadButton bails on !HasValidVM), so
         *  wait for boot rather than pressing into the void. Bounded so a failed boot can't spin. */
        private const val AUTO_PROGRESSIVE_VM_WAIT_MS = 15_000L

        private var autoProgressiveScanJob: Job? = null

        private fun startAutoProgressiveScanHold() {
            stopAutoProgressiveScanHold()
            // ★ auxScope, NOT eScope. The old eScope.launch was the whole bug: eScope's single thread
            // is held by the blocking runVMThread() for the entire session, so this coroutine never
            // got to run during boot — it did nothing for anyone (the "fix" that added re-assertion
            // couldn't run either). On the independent auxScope it runs alongside the booting VM.
            autoProgressiveScanJob = auxScope.launch {
                var held = false
                try {
                    var waited = 0L
                    while (!NativeApp.hasActiveVM() && waited < AUTO_PROGRESSIVE_VM_WAIT_MS) {
                        delay(100)
                        waited += 100
                    }
                    if (!NativeApp.hasActiveVM())
                        return@launch
                    held = true
                    // Re-assert on a short interval rather than pressing once. The state itself
                    // persists (Pad::SetControllerState), so a single press would mostly work — but
                    // re-pressing cheaply survives the pad (re)init during boot ("Pad: DS2 Config
                    // Finished" lands after the VM goes active) with no gap for the game to sample.
                    //
                    // Release shortly after the game's own ELF starts rather than blocking for the
                    // full timeout: the 480p prompt is checked at game start, and continuing to jam
                    // Triangle+Cross into a booted game would fight the player in the menus. CRC
                    // goes non-zero exactly when the ELF is running, so it is the right edge to
                    // watch. AUTO_PROGRESSIVE_HOLD_MS remains the hard ceiling.
                    var elapsed = 0L
                    var sinceElf = -1L
                    while (elapsed < AUTO_PROGRESSIVE_HOLD_MS) {
                        if (!NativeApp.hasActiveVM())
                            return@launch
                        NativeApp.setPadButton(PAD_CODE_TRIANGLE, 0, true)
                        NativeApp.setPadButton(PAD_CODE_CROSS, 0, true)
                        delay(AUTO_PROGRESSIVE_REASSERT_MS)
                        elapsed += AUTO_PROGRESSIVE_REASSERT_MS
                        val elfRunning = runCatching { NativeApp.getGameCRC() }.getOrNull()
                            ?.let { it.length == 8 && it != "00000000" } ?: false
                        if (elfRunning) {
                            if (sinceElf < 0) sinceElf = 0
                            else sinceElf += AUTO_PROGRESSIVE_REASSERT_MS
                            if (sinceElf >= AUTO_PROGRESSIVE_POST_ELF_MS)
                                break
                        }
                    }
                } finally {
                    // Release on every exit path, cancellation included — a stuck Triangle+Cross
                    // would make the game unplayable. These are plain JNI calls, not suspends, so
                    // they still run in a cancelled coroutine.
                    if (held && NativeApp.hasActiveVM()) {
                        NativeApp.setPadButton(PAD_CODE_TRIANGLE, 0, false)
                        NativeApp.setPadButton(PAD_CODE_CROSS, 0, false)
                    }
                }
            }
        }

        private fun stopAutoProgressiveScanHold() {
            autoProgressiveScanJob?.cancel()
            autoProgressiveScanJob = null
        }

        fun start() {
            synchronized(vmLifecycleLock) {
                if (vmStopInProgress || vmRunLoopActive || eState.value != EmuState.STOPPED) {
                    vmRestartAfterStop = true
                    return
                }
                vmRunLoopActive = true
                vmRestartQueued = false
            }

            invoke {
                try {
                    com.armsx3.Rpcs3Bridge.clearPause()
                    eState.value = EmuState.RUNNING
                    println("@@ANDROID_START_VM@@ kind=game path=${m_szGamefile.take(240)}")
                    // Nothing in this core ever called onVmRunning, so a game launched without a
                    // library entry never got one. Start looking now; it waits for the boot.
                    adoptExternalGameIdentity()

                    // Push the curated settings before the VM reads them.
                    //
                    // applyTo() was only ever called from UI actions -- a settings screen, the
                    // in-game overlay, the texture manager. Nothing pushed at LAUNCH, so
                    // config.yml was authoritative at boot and, once it diverged from the store,
                    // stayed diverged forever: nothing rewrites a node the user is not actively
                    // changing.
                    //
                    // That is not theoretical. A stale "PPU Decoder: Interpreter (static)" sat in
                    // config.yml while the settings screen and the store both read Recompiler
                    // (LLVM), so every game ran interpreted -- black screen, OSD fine, one PPU
                    // thread pegged, no PPU compile, and identical behaviour on a build with none
                    // of our commits. A day went into bisecting code for it.
                    //
                    // Cheap: applyTo batches its ~165 keys, and this runs once per launch.
                    try {
                        // A title that gained a serial changed key, leaving everything the user
                        // set for it under the old one. Bring it forward before anything reads,
                        // or the first thing this launch does is apply global over it.
                        currentGame.value?.let { game ->
                            com.armsx2.config.ConfigStore.adoptLegacyOverrides(
                                game.settingsKey, game.fileStemKey,
                            )
                        }
                        val launchKey = currentGame.value?.settingsKey
                        val launchSettings = com.armsx2.config.ConfigStore.resolveForGame(launchKey)
                        android.util.Log.i(
                            "ARMSX3-Config",
                            "launch $launchKey: Accurate SPU Reservations ${launchSettings.ps3.accurateSpuRsv}, " +
                                "per-game ${launchKey?.let { com.armsx2.config.ConfigStore.loadOverrides(it) }}",
                        )
                        launchSettings.applyTo()
                    } catch (t: Throwable) {
                        android.util.Log.w("ARMSX2", "launch: failed to apply settings", t)
                    }
                    // This game's Device Class (a standard pad unless it has one), in the core
                    // before its pads are built. Per game so an instrument set for one title does
                    // not follow the player into the next (see PadDeviceClass).
                    com.armsx2.PadDeviceClass.forGame(currentGame.value?.settingsKey)
                    // Local co-op: re-pair controllers each session (first pad = P1,
                    // next = P2) so player slots are deterministic per boot.
                    com.armsx2.input.PadRouter.startSession(launchPlayers)
                    WindowImpl.showLibrary.value = false
                    WindowImpl.overlayVisible.value = false
                    WindowImpl.toolbarVisible.value = false
                    emulationOwnsOrientation = true
                    // Opt-in only: blocks a controller's Home button from minimising the game,
                    // which the app cannot do any other way — HOME never reaches us (#425).
                    instance?.let { com.armsx2.ui.ScreenPinning.start(it) }
                    applyRendererPrefs()
                    // Learn this title's real serial for next time.
                    //
                    // The library only gets a serial by regex over the filename, so a disc that
                    // does not spell out its title id resolves per-game settings under its
                    // filename while the core boots it as the serial and reads there. The core
                    // reports the serial about a second into boot, which is too late for the
                    // settings just pushed above -- but recording it means every later boot
                    // resolves under the right key. See ConfigStore.rememberSerial.
                    //
                    // Only once the core has read THIS disc. Asked here, before runVMThread, it
                    // still answered with the last game's serial (Emulator::Kill keeps the title
                    // id), so playing Batman: Arkham City and then The Idolm@ster 2 filed the
                    // second under the first: it booted with Arkham's settings and saved into them.
                    // And only for an entry without a serial, the one case the alias is for.
                    currentGame.value?.takeIf { it.serial.isNullOrBlank() }?.settingsKey
                        ?.let { rememberSerialAfterBoot(it) }
                    // Both of these are consumed by native when the VM boots, so they must be
                    // pushed BEFORE runVMThread (which blocks until the VM exits). One resolve,
                    // per-game ∘ global.
                    // The plain key: resolveForGame follows the serial alias itself, the way the
                    // settings were saved. Passing effectiveKey() here followed it twice, the same
                    // walk past the saved settings that kept a per-game Display Resolution off.
                    val bootCfg = com.armsx2.config.ConfigStore
                        .resolveForGame(currentGame.value?.settingsKey)
                    // Read by VMManager::SetEmuThreadAffinities during boot.
                    runCatching { NativeApp.setAffinityMode(bootCfg.affinityMode) }
                    // The hold itself waits for the VM to come up. BIOS boots skip it.
                    if (bootCfg.autoProgressiveScan)
                        startAutoProgressiveScanHold()
                    val bootTarget = takeBootTarget(m_szGamefile)
                    if (bootTarget != m_szGamefile)
                        println("@@ANDROID_START_VM@@ from state=${bootTarget.take(240)}")
                    // The microphones as they are now, by name, for a game that opens one (MicDevices)
                    runCatching { com.armsx2.input.MicDevices.push(com.armsx2.Pasx2Application.appContext) }
                    // Real toy portals the user allowed, for the game's USB scan (UsbPassthrough)
                    runCatching { com.armsx2.input.UsbPassthrough.openForGame(com.armsx2.Pasx2Application.appContext) }
                    val booted = NativeApp.runVMThread(bootTarget)
                    // A failed boot used to be indistinguishable from an instant game exit:
                    // runVMThread's result was dropped, so the app bounced back to the
                    // library with no message and no log. Surface the BootResult the bridge
                    // now keeps — DecryptionError in particular means "no licence for this
                    // PKG game", which the user can actually fix.
                    if (!booted) {
                        val reason = com.armsx3.Rpcs3Bridge.lastBootError ?: "unknown"
                        println("@@ANDROID_BOOT_FAILED@@ reason=$reason path=${m_szGamefile.take(240)}")
                        // The library normally intercepts a locked game before it ever boots
                        // (HomeViewModel.launch), so reaching here means the lock state was
                        // stale — a licence deleted outside the app, say. Point at the per-game
                        // action that fixes it, which a rescan will also surface as a badge.
                        // Name the fix, not just the fault. A bare enum name reads as a crash
                        // for a failure the user can act on in one step.
                        // From a disc image a DecryptionError is the disc key, never a licence: an
                        // encrypted (Redump) image whose .dkey is missing, misnamed or another disc's.
                        // Said on its own rather than after "Game failed to start: <reason>",
                        // because Android 12 and later cut a text toast at two lines, which lost
                        // the instruction; the log says which of the three it was.
                        val discKeyMessage =
                            if (reason == "DecryptionError" && m_szGamefile.substringBefore('?').lowercase().let { it.endsWith(".iso") || it.endsWith(".chd") || it.endsWith(".m3u") })
                                "This disc is encrypted and needs its own .dkey, named like the ISO."
                            else null
                        val hint = when (reason) {
                            "DecryptionError" ->
                                ". It needs a .rap licence. Long-press the game and choose Install licence."
                            // The savestate format changed with the emulator, and an old save
                            // cannot be read. Nothing is broken and nothing else was lost, so say
                            // that rather than leaving an enum name to be interpreted.
                            "SavestateVersionUnsupported" ->
                                ". That save state was made by an older version of ARMSX3 and can no longer be loaded. Start the game normally and make a new one."
                            else -> ""
                        }
                        instance?.let { act ->
                            act.runOnUiThread {
                                android.widget.Toast.makeText(
                                    act,
                                    discKeyMessage ?: "Game failed to start: $reason$hint",
                                    android.widget.Toast.LENGTH_LONG,
                                ).show()
                            }
                        }
                    }
                } finally {
                    // runVMThread blocks until the VM exits (Stopping/Shutdown
                    // observed). Drop back to STOPPED only after native has
                    // actually unwound, so users can't launch the next game
                    // while the previous VM is still tearing down.
                    eState.value = EmuState.STOPPED
                    // A hotkey's question about a game that ended by itself.
                    com.armsx2.ui.common.GlobalConfirm.dropOverGame()
                    // The game's RPCN session goes with it (see onStart).
                    com.armsx2.online.OnlineSession.release(com.armsx2.Pasx2Application.appContext)
                    val restartNow = synchronized(vmLifecycleLock) {
                        vmRunLoopActive = false
                        vmStopInProgress = false
                        if (vmRestartAfterStop) {
                            vmRestartAfterStop = false
                            vmRestartQueued = true
                            true
                        } else {
                            false
                        }
                    }
                    if (restartNow) {
                        // Queued on vmStopControl rather than called here, because "the run loop has
                        // exited" is NOT "the stop has finished". stop() enqueues NativeApp.shutdown()
                        // on that same single-thread executor, and shutdown() sets stopRequested and
                        // calls kill(). This finally block runs as soon as boot() returns -- which
                        // stopRequested is exactly what causes -- so calling start() straight from
                        // here raced ahead of the shutdown that released it, and the kill then landed
                        // on the VM that had just started, killing it too. Traced on a Restart press:
                        // START_VM 6ms after the stop began, then a SECOND START_VM 15s later once
                        // the freshly-killed VM unwound, which is the "Restart kicks you back to the
                        // library" report.
                        //
                        // vmStopControl is single-threaded, so this cannot begin until the pending
                        // shutdown has returned. execute() and not submit().get(): waiting here would
                        // block the run-loop thread that kill() may itself be waiting on.
                        vmStopControl.execute { start() }
                    } else {
                        WindowImpl.toolbarVisible.value = true
                        WindowImpl.showLibrary.value = false
                        WindowImpl.overlayVisible.value = false
                        // This is the branch that actually fires on a normal game exit (stop()'s
                        // equivalent block loses the vmRunLoopActive race), so the return-to-library
                        // cleanup has to happen here or the launcher keeps the game's rotation.
                        onReturnedToLibrary()
                        finishToLauncherIfRequested()
                    }
                }
            }
        }

        /** Push setup-wizard renderer/upscale choices into emucore's
         *  EmuConfig before runVMThread. ApplySettings inside Initialize
         *  picks them up; if a VM is already up, the JNI helpers also
         *  call MTGS::ApplySettings inline.
         *
         *  Also resolves and applies the per-game / global Settings from
         *  ConfigStore (MTVU and friends) — currentGame.serial picks the
         *  right override tier; null falls back to global. Resolution
         *  order: per-game JSON overlay → global → hardcoded defaults. */
        /** Number of distinct physical gamepads/joysticks connected right now
         *  (excludes virtual devices). Drives the boot-time PS2-port-2 enable for
         *  local co-op — 2+ pads → connect Player 2's controller at VM init. */
        private fun connectedGamepadCount(): Int {
            var n = 0
            var sawJoyCon = false
            for (id in InputDevice.getDeviceIds()) {
                val dev = InputDevice.getDevice(id) ?: continue
                if (dev.isVirtual) continue
                val s = dev.sources
                val isPad = (s and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                    (s and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
                if (!isPad) continue
                // Joy-Cons enumerate as two InputDevices per pair but are combined onto ONE
                // port (see PadRouter.portForDevice), so count them as a SINGLE logical
                // controller — a lone pair must not auto-enable port 2. Every other
                // controller is counted per device.
                if (com.armsx2.input.PadRouter.isJoyConHalf(dev.vendorId, dev.productId)) { sawJoyCon = true; continue }
                n++
            }
            return n + (if (sawJoyCon) 1 else 0)
        }

        private fun applyRendererPrefs() {
            // Resolve per-game (∘ global) settings up front so the renderer backend
            // and internal resolution come from THIS title's tier, not a stale
            // global value. Sync the session state the Renderer UI reads, too.
            // Resolve via settingsKey (serial for discs, filename stem for
            // serial-less ELF/homebrew) so ELF per-game settings survive a reboot
            // instead of falling back to global (issue #253).
            //
            // The plain key, as the launch path uses: resolveForGame follows the serial alias
            // once itself (keyForGame), which is how settings are saved. An effectiveKey() here
            // made it two hops, and for a title whose alias chains on, the renderer read another
            // key's settings: Sonic '06 resolved hwScaler 0 with 720 saved for it.
            var resolved = com.armsx2.config.ConfigStore.resolveForGame(currentGame.value?.settingsKey)
            // Build immutable input maps before the VM starts so the first ABXY
            // edge never pays SharedPreferences parsing on the UI thread.
            ControllerMappings.warmRuntimeCaches()
            // Per-game memory cards (NetherSX2-style): when the global toggle is
            // on, point Slot 1 at a serial-named card (the core auto-creates +
            // formats it at boot) — but ONLY for games still on the factory-default
            // card. A user who assigned a real card (imported/created, globally OR
            // per-game) has a non-default filename, so we must NOT clobber it with a
            // blank serial card. (Bug: the old guard compared against the current
            // global, which a global assignment always equals, so it wiped it.)
            currentGame.value?.serial?.takeIf { it.isNotBlank() }?.let { serial ->
                if (prefs.getBoolean("memcard.perGame", false) &&
                    resolved.memoryCardSlot1Filename.equals("mcd001.ps2", ignoreCase = true)) {
                    resolved = resolved.copy(
                        memoryCardSlot1Filename = "$serial.ps2",
                        memoryCardSlot1Enabled = true,
                    )
                }
            }
            // Per-game BIOS: boot with the game's chosen BIOS if it set one, else fall
            // back to the global BIOS — so a previous game's per-game pick never sticks.
            // The file is in the same app-private BIOS dir as the global one, so only the
            // Filenames/BIOS *filename* changes; commit before the VM's LoadBIOS runs.
            run {
                val effectiveBios = resolved.biosFilename.takeIf { it.isNotBlank() }
                    ?: bios.value?.takeIf { it.isNotEmpty() }?.let { File(it).name }
                if (!effectiveBios.isNullOrBlank()) {
                    NativeApp.setSetting("Filenames", "BIOS", "string", effectiveBios)
                    NativeApp.commitSettings()
                }
            }
            upscale.value = resolved.upscaleFloat
            renderer.value = resolved.renderer

            // GPU turbo, resolved per game like the driver below it. Applied here rather than
            // through the config tree because it is not an emulator setting at all -- it is a KGSL
            // ioctl straight to the Adreno kernel driver, so nothing in g_cfg would carry it.
            //
            // Safe unconditionally: adrenotools no-ops on non-Adreno hardware and if /dev/kgsl-3d0
            // cannot be opened. Re-applied on every start so turning it off actually releases the
            // clocks on the next boot rather than persisting until reboot.
            runCatching { com.armsx3.core.ARMSX3.instance.setGpuTurbo(resolved.ps3.gpuTurbo) }

            NativeApp.renderUpscalemultiplier(upscale.value)
            // Pin custom Vulkan driver (if any) BEFORE the renderer write —
            // the renderer JNI may trigger MTGS::ApplySettings which can
            // re-open the GS device and run Vulkan::LoadVulkanLibrary. The
            // VK loader reads the pinned path lazily so the order matters.
            val ctx = instance?.applicationContext
            // Per-game GPU driver: pin THIS title's resolved driver (blank = system). Keep the
            // session mirror in sync so the picker UI + delete/reselect logic stay correct.
            val pickedId = resolved.customDriverId.takeIf { it.isNotBlank() }
            customDriverId.value = pickedId
            val picked: com.armsx2.CustomDriver.InstalledDriver? =
                if (ctx != null) pickedId?.let { id ->
                    com.armsx2.CustomDriver.listInstalled(ctx).firstOrNull { it.id == id }
                } else null
            // Turnip options go into the environment before the device is created.
            com.armsx2.CustomDriver.applyDriverEnv()
            if (ctx != null && !com.armsx2.CustomDriver.applyToNative(ctx, picked) && picked != null) {
                // The pack could not be loaded and the system driver runs in its place. Said here
                // because nothing else would: the game starts and plays, on a driver the player
                // did not pick, and a pack that never loaded gets reported as working.
                val notice = com.armsx2.i18n.I18n.get("backend.driver.notLoaded")
                instance?.runOnUiThread {
                    android.widget.Toast.makeText(ctx, notice, android.widget.Toast.LENGTH_LONG).show()
                }
            } else if (ctx != null && renderer.value != "opengl" && renderer.value != "software") {
                driverNotice(ctx, resolved.customDriverId, picked)?.let { notice ->
                    instance?.runOnUiThread {
                        android.widget.Toast.makeText(ctx, notice, android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            }
            // ANGLE or the system GLES driver, from this title's own settings. The launch path set it
            // from the global ones, and a per-game OpenGL + ANGLE pick has to win before the boot.
            ctx?.let { applyAngleEnv(it, resolved) }
            when (renderer.value) {
                "vulkan" -> NativeApp.renderVulkan()
                "opengl" -> NativeApp.renderOpenGL()
                "software" -> NativeApp.renderSoftware()
                else -> NativeApp.renderAuto()
            }
            resolved.applyTo()
            // applyTo() pushed the per-stat OSD flags (= "Custom"); re-assert the stored OSD
            // mode on top so a Full / Min / Off choice from the menu or hotkey survives a
            // relaunch instead of snapping back to the per-stat selection every boot.
            InGameOverlay.applyStoredOsdMode()
            // Per-game screen orientation: apply THIS title's rotation now that currentGame is
            // set. requestedOrientation is an Activity property → hop to the UI thread (we're on
            // the VM launch thread here). Reverts to global on exit-to-library (see stop()).
            instance?.runOnUiThread { instance?.applyEmulationOrientation() }
            // #254: cache whether this title runs with the emulated USB keyboard so
            // dispatchKeyEvent can forward physical-keyboard keys to it. applyTo()
            // already pushed [USB1] Type + the live attach (usbSetKeyboardEnabled).
            usbKeyboardActive = resolved.usbKeyboard
            // A pressure modifier toggled on in the previous game must not soften this one's
            // first press.
            com.armsx2.ui.touch.TouchControls.pressureModifierHeld.value = false

            // A PS2 pad block used to sit here: Pad1/Pad2 Deadzone, Pad2 Type =
            // DualShock2 when a second controller was present, and the multitap
            // arming (MultitapPort1/2 plus Pad3..Pad8). All of it configured PCSX2's
            // pad plugin -- RPCS3 has none of those keys, so every call landed in
            // Unsupported.note() and did nothing.
            //
            // Nothing replaces it. RPCS3 opens all seven pad ports itself, so there
            // is no per-port enable to arm before boot and no accessory to switch on;
            // connecting a controller is all it takes. Stick shaping stays app-side
            // (ControllerMappings.stickDeadzone, re-normalized in shapeStickMag).

            // Settings.applyTo() above writes the persisted FrameLimitEnable
            // into the BASE settings layer; override it here with the
            // in-session overlay toggle so the user's runtime choice sticks
            // across game launches within one app run. Both writes are
            // needed: native-lib's runVMThread re-reads FrameLimitEnable
            // from the BASE layer right after VMManager::Initialize and
            // calls SetLimiterMode based on that, so a bare
            // speedhackLimitermode() here gets clobbered by VM init.
            // Mode 0 = Nominal (60fps cap), 3 = Unlimited.
            val limit = InGameOverlay.frameLimitOn.value
            NativeApp.setSetting("EmuCore/GS", "FrameLimitEnable", "bool", limit.toString())
            // Preserve an active fast-forward / slow-down latch across a settings apply.
            // Otherwise this re-application of the limiter clobbers mode 1/2 back to the base
            // limit while the toggle state stays ON — so fast-forward is "forgotten" and the
            // user has to toggle off then on again to resync. Re-assert the latched mode.
            NativeApp.speedhackLimitermode(
                when {
                    fastForwardToggleActive -> ffLimiterMode()
                    slowDownToggleActive -> 2
                    else -> if (limit) 0 else 3
                }
            )
            // The output size (Display Resolution and the screen resolution override), resolved
            // for this game. The surface sized itself once, when it was laid out at app start with
            // no game chosen, and nothing re-applied it at boot: a game's own Display Resolution
            // took effect only when changed in-game, and every relaunch came back at Screen. A
            // tester saw 14 fps at Screen and 30 at 1080p on 1.0.9, set in-game, gone on reopen.
            // Posted: it resizes the SurfaceView, and boot runs off the main thread.
            android.util.Log.i(
                "ARMSX3-Scaler",
                "boot: re-applying output scale for ${currentGame.value?.settingsKey}, surface ${if (surface.value == null) "MISSING" else "present"}",
            )
            surface.value?.let { s -> s.post { s.applyOutputScale() } }
        }

        /**
         * Set the active game path/URI and restart the VM. Used by
         * Library card taps — the URI comes from the user's persisted
         * ROMs tree (already has read perm) so emucore's FileSystem
         * routines can open it via the content:// JNI bridge.
         *
         * `info` is the GameInfo from the library scan when available;
         * stored on MainActivityRuntime.currentGame so the in-game overlay can show
         * cover art / extension badge / pre-resolved compat stars
         * without re-querying gamedb. Pass null when launching from a
         * path that doesn't have a GameInfo (Swap/Boot Disc file picker).
         */
        fun launchGame(uri: String, info: GameInfo? = null, external: Boolean = false, players: List<String> = emptyList()) {
            if (uri.isBlank()) {
                println("@@ANDROID_LAUNCH_REJECT@@ reason=blank_uri title=${info?.title ?: ""}")
                return
            }
            // A licence-locked title cannot boot — BootGame fails with DecryptionError — so ask
            // for the key instead of spending a whole VM start-up to say so. The library catches
            // this a level earlier (HomeViewModel.launch, before markPlayed); this is what covers
            // the paths that bypass the ViewModel, the settings screen's Play action above all.
            //
            // Only titles carrying a scanned GameInfo are caught: externalGameInfo() builds a
            // fresh one for intents and shortcuts, where locked defaults to false, and those
            // still fall through to the boot-failure toast.
            if (info?.locked == true) {
                println("@@ANDROID_LAUNCH_REJECT@@ reason=locked title=${info.title}")
                com.armsx2.LicencePrompt.ask(info)
                return
            }
            // Remember the game for a post-exit re-launch from the Save Manager (#374).
            if (info != null) contextGame.value = info
            println(
                "@@ANDROID_LAUNCH_GAME@@ title=${info?.title ?: "<direct>"} " +
                    "uri=${uri.take(240)} state=${eState.value} runLoop=$vmRunLoopActive " +
                    "stopping=$vmStopInProgress nativeReady=${nativeReady.value}"
            )
            // Refresh the ANGLE EGL env before the GS thread opens the GL context, so a
            // just-changed AndroidUseAngleOpenGL / renderer choice takes effect on this boot.
            instance?.applicationContext?.let { applyAngleEnv(it) }
            // Native GS/settings calls in start()→applyRendererPrefs null-deref if the
            // base settings layer isn't installed yet (initialize() not finished). On a
            // cold first launch — reliably on Samsung DeX — a fast game tap races init
            // and crashes with no error. Defer until nativeReady; the LaunchedEffect
            // watching pendingLaunch fires it once init completes.
            if (!nativeReady.value) {
                println("@@ANDROID_LAUNCH_DEFER@@ nativeReady=false — queuing '${info?.title ?: uri.take(80)}'")
                pendingLaunch.value = uri to info
                return
            }
            currentGame.value = info
            launchedExternally = external
            launchPlayers = players
            m_szGamefile = uri
            synchronized(vmLifecycleLock) {
                if (eState.value != EmuState.STOPPED || vmStopInProgress || vmRunLoopActive) {
                    vmRestartAfterStop = true
                }
            }
            if (eState.value == EmuState.STOPPED && !vmStopInProgress && !vmRunLoopActive)
                start()
            else
                stop(restartAfterStop = true)
        }

        private fun launchPendingExternalGameIfReady() {
            if (!setupComplete.value || !nativeReady.value) return
            // A deferred library launch (nativeReady-gated) fires first, keeping its
            // GameInfo so per-game settings / title still apply.
            pendingLaunch.value?.let { (u, i) ->
                pendingLaunch.value = null
                launchGame(u, i)
                return
            }
            val queued = pendingExternalLaunch.value
            if (queued.isNullOrEmpty()) return
            pendingExternalLaunch.value = null
            val restart = pendingLaunchIsRestart
            pendingLaunchIsRestart = false
            // Launching from a frontend (Cocoon/Daijisho/ES-DE) used to pass a null GameInfo,
            // so settingsKey was null and launchGame resolved GLOBAL settings — per-game
            // settings, per-game memory cards and per-game orientation all silently ignored,
            // while the same title launched from our own library applied them correctly.
            // Build a GameInfo for the incoming URI so the external path keys off the same
            // settingsKey the library path does (serial for discs, filename stem otherwise).
            launchGame(queued, externalGameInfo(queued), external = !restart, players = pendingExternalPlayers)
        }

        /**
         * The library's own entry for an incoming launch, matched by path.
         *
         * This is what makes a shortcut launch the SAME game as a library launch rather than a
         * lookalike. The library entry carries the serial read from PARAM.SFO, and the serial is
         * what per-game settings are keyed by, so without it a frontend or a home-screen
         * shortcut resolved its config under the FILENAME and quietly ran the title with a
         * second, empty configuration. Reported as ARMSX3 #130, where settings edited during a
         * shortcut launch were remembered for that launch method and no other.
         *
         * It brings the title, cover, compatibility rating and licence state across too, all of
         * which the synthesised entry below has to do without.
         *
         * Matched on the canonical path because the launcher hands us whatever it was given: a
         * bare path, a file:// URI, or a content:// document. Reads the cached scan rather than
         * rescanning, so this costs one small file read on the launch path. Launch Game and
         * Swap Disc's reboot use it too, for the same reason.
         */
        private fun libraryGameFor(uriString: String): GameInfo? = runCatching {
            val ctx = instance?.applicationContext ?: return null
            fun canonical(value: String?): String? = value
                ?.let { runCatching { java.io.File(it).canonicalPath }.getOrDefault(it) }

            val incoming = runCatching { uriString.toUri() }.getOrNull()
            val incomingPath = canonical(incoming?.path ?: uriString)
            // Where it boots from, too. A document picked on its own (Launch Game, Swap Disc) and
            // the library's copy of the same file are different URIs and neither has a usable
            // path, but they resolve to one boot path.
            val incomingBoot = com.armsx2.storage.ContentUri.bootPathFor(uriString)
            fun bootPathOf(game: GameInfo) = com.armsx2.storage.ContentUri.bootPathFor(game.launchPath)

            com.armsx2.data.library.GameLibraryRepository(ctx).loadCached().games.firstOrNull { game ->
                if (game.discGameDir != null) {
                    // A second game on a disc image shares the image's path, so only its exact boot
                    // path counts: the image's own launch must not come back as this game.
                    bootPathOf(game) == incomingBoot
                } else {
                    game.uri.toString() == uriString ||
                        (incomingPath != null && canonical(game.uri.path) == incomingPath) ||
                        bootPathOf(game) == incomingBoot
                }
            }
        }.getOrNull()

        /**
         * The [GameInfo] for a URI arriving from outside the app.
         *
         * The library's entry when the path matches one ([libraryGameFor]). Otherwise the title id
         * comes from the disc's own PARAM.SFO, and the library's entry with that id stands in for
         * it. This used to ask getGameSerialFromFd, ARMSX2's PS2 probe, which the PS3 core never
         * implemented, so a launch the library could not match by path had no serial at all:
         * per-game settings resolved under the filename, and the in-game patch list was empty, so
         * a patch turned on from it was filed under no game. Frontends such as Beacon hand over
         * their own form of a path, so for them that was most launches. With no title id, ELF and
         * homebrew still key off the filename stem, as issue #253 has it.
         */
        private fun externalGameInfo(uriString: String): GameInfo? = runCatching {
            // The library first: a game we already know is not worth re-deriving badly.
            libraryGameFor(uriString)?.let { return@runCatching it }

            val uri = uriString.toUri()
            val name = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':').orEmpty()
            val stem = name.substringBeforeLast('.').ifBlank { name }
            val disc = probeExternalDisc(uriString)
            val serial = disc?.first

            // The same game the library scanned under another address.
            libraryGameForSerial(serial)?.let {
                android.util.Log.i("ARMSX3-Launch", "external launch: '$name' is $serial, the library's entry")
                return@runCatching it
            }
            android.util.Log.i("ARMSX3-Launch", "external launch: '$name' is ${serial ?: "a title with no id"}")
            GameInfo(
                uri = uri,
                title = disc?.second?.takeIf { it.isNotBlank() } ?: stem,
                serial = serial,
                extension = name.substringAfterLast('.', "").uppercase(),
            )
        }.getOrNull()

        /**
         * Title id and title from the PARAM.SFO of the disc an external launch names, or null.
         *
         * The library scan's own probe, on the path the boot will use. An EBOOT.BIN is read through
         * the folder two levels up (PS3_GAME, or an installed game's folder), where its PARAM.SFO
         * is. Skipped unless the VM is idle: the probe mounts the image under the lock a boot holds.
         * The disc's icon is kept as the title's cover if the library has none for it yet.
         */
        private fun probeExternalDisc(uriString: String): Pair<String, String>? = runCatching {
            if (!isVmIdle()) return null
            val path = com.armsx2.storage.ContentUri.bootPathFor(uriString)
            if (path.startsWith("content://")) return null
            val target = if (path.substringAfterLast('/').equals("EBOOT.BIN", ignoreCase = true)) {
                java.io.File(path).parentFile?.parentFile?.path ?: return null
            } else {
                path
            }
            // Its own staging name: the library scan may be probing at the same time.
            val staged = com.armsx2.DiscIcons.fileFor("__external")
            val info = org.json.JSONObject(com.armsx3.core.ARMSX3.instance.probeDiscInfo(target, staged.absolutePath))
            val id = info.optString("titleId").takeIf { it.isNotBlank() }
            if (id != null && info.optBoolean("icon") && staged.length() > 0L && !com.armsx2.DiscIcons.has(id)) {
                staged.renameTo(com.armsx2.DiscIcons.fileFor(id))
            }
            staged.delete()
            id?.let { it to info.optString("title") }
        }.getOrNull()

        /**
         * Boot to BIOS (no game disc). Unlike `start()` this does NOT
         * hide the toolbar — the BIOS action in the library wants the
         * library/toolbar to remain visible so the user can pick a game
         * once BIOS finishes booting.
         */
        fun startBios() {
            currentGame.value = null
            m_szGamefile = ""
            launchPlayers = emptyList()
            // The system menu is not a game: a standard pad, whatever the last game used.
            com.armsx2.PadDeviceClass.forGame(null)
            val shouldStart = synchronized(vmLifecycleLock) {
                if (vmStopInProgress || vmRunLoopActive || eState.value != EmuState.STOPPED) {
                    vmRestartAfterStop = true
                    false
                } else {
                    vmRunLoopActive = true
                    true
                }
            }
            if (!shouldStart) {
                stop(restartAfterStop = true)
                return
            }
            invoke {
                try {
                    com.armsx3.Rpcs3Bridge.clearPause()
                    eState.value = EmuState.RUNNING
                    println("@@ANDROID_START_VM@@ kind=bios path=<empty>")
                    com.armsx2.input.PadRouter.startSession(launchPlayers)
                    // The BIOS is emulation too: claim the renderer rotation tier so it honours the
                    // Renderer page (global, since there is no game) instead of the launcher's.
                    emulationOwnsOrientation = true
                    applyRendererPrefs()
                    NativeApp.runVMThread(m_szGamefile)
                } finally {
                    eState.value = EmuState.STOPPED
                    com.armsx2.online.OnlineSession.release(com.armsx2.Pasx2Application.appContext)
                    val restartNow = synchronized(vmLifecycleLock) {
                        vmRunLoopActive = false
                        vmStopInProgress = false
                        if (vmRestartAfterStop) {
                            vmRestartAfterStop = false
                            vmRestartQueued = true
                            true
                        } else {
                            false
                        }
                    }
                    if (restartNow) {
                        // Same ordering as the game path above: queued behind any pending shutdown.
                        vmStopControl.execute { start() }
                    } else {
                        // BIOS exit had no cleanup at all — it relied entirely on stop()'s racy
                        // branch, so quitting the BIOS also left the launcher stuck in its rotation.
                        onReturnedToLibrary()
                    }
                }
            }
        }

        // pause/resume run on a dedicated serialized executor, NOT the UI
        // thread. The native side queues the real pause/resume onto the CPU
        // thread, so a fast open→close still lands in the right order without
        // making the Android UI wait for MTVU/MTGS to park.
        // eState is updated by Host::OnVMPaused/Resumed → vmSetPaused, so the
        // UI never claims PAUSED before the VM actually parked.
        private val vmControl = Executors.newSingleThreadExecutor { r ->
            Thread(r, "VMControl")
        }
        private val vmStopControl = Executors.newSingleThreadExecutor { r ->
            Thread(r, "VMStop")
        }

        fun pause() {
            if (vmStopInProgress)
                return
            vmControl.execute {
                if (!vmStopInProgress)
                    NativeApp.pause()
            }
        }

        fun pauseForOverlay() {
            if (vmStopInProgress)
                return
            // Routed through vmControl exactly like resume(), NOT inline. The comment above the
            // executor claims pause and resume are serialised against each other; while this
            // bypassed it they were enqueued from two different Java threads, so a pause raised
            // while a resume was still in flight could be evaluated first and swallowed (native
            // pause() only acts when the VM is exactly Running, and never retries) — which leaves
            // the VM RUNNING in the background after the app is gone.
            vmControl.execute {
                if (vmStopInProgress)
                    return@execute
                pauseForOverlayOnVmThread()
            }
        }

        private fun pauseForOverlayOnVmThread() {
            // ★ Keep the audio device OPEN across an overlay pause. Otherwise SPU2::SetOutputPaused
            // pauses the Oboe stream, Android reclaims an idle low-latency stream after a few
            // seconds (#333), and then the RESUME has to Close/Open/Start it again — inline on the
            // CPU thread, inside the resume task, AHEAD of Host::OnVMResumed(). That is why coming
            // back from another app can sit "stuck on pause" for seconds before the game moves.
            // Suppressed, the stream underruns to silence instead: nothing to reclaim, nothing to
            // rebuild. native-lib.cpp has always documented pauseForOverlay as the caller that sets
            // this — it simply never called it.
            runCatching { NativeApp.setOutputPauseSuppressed(true) }
            NativeApp.pause()
        }

        /** Rpcs3Bridge.boot() calls this when a game it was asked to pause as it started now runs. */
        fun applyPendingPause() {
            vmControl.execute {
                if (!vmStopInProgress)
                    com.armsx3.Rpcs3Bridge.applyPendingPause()
            }
        }

        fun resume() {
            if (vmStopInProgress)
                return
            vmControl.execute {
                if (!vmStopInProgress) {
                    NativeApp.resume()
                    // Cleared only after the resume lands, so a later non-overlay pause (VM stop,
                    // shutdown) still releases the device normally.
                    runCatching { NativeApp.setOutputPauseSuppressed(false) }
                }
            }
        }

        fun stop(saveAutosave: Boolean = false, restartAfterStop: Boolean = false) {
            // Drop any latched fast-forward / slow-down toggle; the next game boots
            // at normal speed. Same for the gyro hotkey latch — a game left with gyro
            // toggled off must not silently start the next one with gyro dead.
            fastForwardToggleActive = false
            slowDownToggleActive = false
            gyroActive.value = true
            val nativeActive = runCatching { NativeApp.hasActiveVM() }.getOrDefault(false)
            val shouldStop = synchronized(vmLifecycleLock) {
                if (restartAfterStop)
                    vmRestartAfterStop = true
                else
                    vmRestartAfterStop = false

                if (vmStopInProgress) {
                    nativeActive
                } else if (eState.value == EmuState.STOPPED && !vmRunLoopActive && !nativeActive) {
                    false
                } else {
                    vmStopInProgress = true
                    true
                }
            }
            if (!shouldStop) {
                // Nothing left to stop (the VM self-terminated). Still reconcile the library
                // state — this early return also used to leak a stale per-game rotation.
                onReturnedToLibrary()
                return
            }

            WindowImpl.overlayVisible.value = false
            WindowImpl.showLibrary.value = false
            com.armsx2.ui.common.GlobalConfirm.dropOverGame()
            // ONLY an explicit Save State & Exit writes a state on the way out.
            //
            // The automatic variants (on-exit, on-boot, and an every-N-minutes interval) are
            // gone. Writing a savestate is not a background operation here: RPCS3 has to stop
            // the emulator to serialise it, so the app then reboots the state to carry on.
            // Players read that as the game freezing and recompiling itself at random, and
            // when the stop missed its timeout the app booted on top of a core that was still
            // running -- which dropped them back in the library with the old game still
            // making sound. A save the user did not ask for is not worth that.
            val doAutosave = saveAutosave
            vmStopControl.execute {
                println("@@ANDROID_STOP_JAVA@@ begin saveAutosave=$doAutosave forced=$saveAutosave restart=$restartAfterStop")
                if (doAutosave)
                    NativeApp.saveAutosaveState()
                NativeApp.shutdown()
                println("@@ANDROID_STOP_JAVA@@ shutdown_return active=${NativeApp.hasActiveVM()} runLoop=$vmRunLoopActive state=${eState.value}")
                if (!vmRunLoopActive && (eState.value == EmuState.STOPPED || !NativeApp.hasActiveVM())) {
                    eState.value = EmuState.STOPPED
                    var restartQueued = false
                    val restartNow = synchronized(vmLifecycleLock) {
                        vmStopInProgress = false
                        restartQueued = vmRestartQueued
                        if (vmRestartAfterStop) {
                            vmRestartAfterStop = false
                            true
                        } else {
                            false
                        }
                    }
                    if (restartNow) {
                        start()
                    } else if (!restartQueued) {
                        synchronized(vmLifecycleLock) {
                            WindowImpl.toolbarVisible.value = true
                            WindowImpl.showLibrary.value = false
                            WindowImpl.overlayVisible.value = false
                        }
                        // Clear the current-game pointer (so Settings reverts to Global scope) and
                        // hand rotation back to the launcher. Shared with the other terminal paths.
                        onReturnedToLibrary()
                        finishToLauncherIfRequested()
                    }
                }
            }
        }

        fun restart() {
            synchronized(vmLifecycleLock) {
                vmRestartAfterStop = true
            }
            if (eState.value == EmuState.STOPPED && !vmStopInProgress && !vmRunLoopActive)
                start()
            else
                stop(restartAfterStop = true)
        }

        /** Open a file picker to swap the mounted disc WITHOUT rebooting the VM.
         *  The picked URI is handed to NativeApp.changeDisc (see swapDiscAction),
         *  which parks the CPU thread and cycles the CDVD tray so the running game
         *  detects the new disc — needed for multi-disc titles and cheat discs
         *  (CodeBreaker/GameShark) that hand off to a game disc. Bridges Compose
         *  (the in-game menu) to the Activity-scoped ActivityResult launcher; the
         *  picker + native swap were intact but had no trigger after the monorepo
         *  UI migration, so Swap Disc silently did nothing. */
        /**
         * Put [path] in the running game's drive, on a worker thread: the game has to let go of
         * the old disc on its own callback first, which takes as long as it takes (see
         * Rpcs3Bridge.changeDisc). The outcome is a toast, since the menu is gone by then.
         *
         * The caller closes the menu and resumes the game. This does neither: the menu's own close
         * resumes through InGameOverlay.toggle() after its exit animation, and closing it here as
         * well would have that late toggle open it again.
         */
        fun swapDiscTo(path: String) {
            println("@@ANDROID_SWAP_DISC@@ path=${path.take(240)}")
            kotlin.concurrent.thread(name = "DiscSwap") {
                val key = when (com.armsx3.Rpcs3Bridge.changeDisc(path)) {
                    0 -> "disc.swap.done"
                    1 -> "disc.swap.unsupported.short"
                    3 -> "disc.swap.timeout"
                    4 -> "disc.swap.refused"
                    else -> "disc.swap.notDisc"
                }
                instance?.runOnUiThread {
                    val context = instance ?: return@runOnUiThread
                    android.widget.Toast.makeText(context, com.armsx2.i18n.I18n.get(key), android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }

        /**
         * Open a file picker and boot whatever is chosen, without adding it to the library: the
         * drawer's Launch Game, ported from ARMSX2. bootDiscAction, the result handler, came across
         * in the port with nothing left to open it.
         */
        fun promptLaunchGame() {
            val activity = instance ?: return
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching { activity.bootDiscAction.launch(intent) }
        }

        /**
         * Close the running game and boot [path] in its place: Swap Disc for a game that does not
         * take a disc swap while it runs, which is nearly all of them. launchGame already stops
         * the running VM and starts the next one when handed a game mid-session.
         */
        fun bootInstead(path: String) {
            println("@@ANDROID_SWAP_DISC@@ restart path=${path.take(240)}")
            launchGame(path, libraryGameFor(path))
        }

        /** A picked document's file name, for deciding what it is. */
        private fun pickedName(uri: String): String {
            val activity = instance ?: return ""
            val parsed = runCatching { android.net.Uri.parse(uri) }.getOrNull() ?: return ""
            return runCatching {
                androidx.documentfile.provider.DocumentFile.fromSingleUri(activity, parsed)?.name
            }.getOrNull() ?: parsed.lastPathSegment.orEmpty().substringAfterLast('/')
        }

        /**
         * What a file picked for Launch Game or Swap Disc boots as, or null when it is not something
         * that starts on its own. Decided before anything closes, so a wrong pick in Swap Disc never
         * costs the game that was running.
         *
         * A .pkg is refused rather than installed. Installing belongs to the PKG/Data Manager, which
         * knows what is already installed and asks for the licence a package needs; done from here
         * it reinstalled the package on every pick, could lay an old base package over an installed
         * update, and booted licence-locked games straight into a decryption failure.
         */
        private fun bootTargetFor(uri: String, name: String): String? {
            val lower = name.lowercase()
            return when {
                listOf(".iso", ".chd", ".m3u", ".bin", ".elf", ".self").any(lower::endsWith) -> uri
                // A folder dump is picked by a file inside it, and PS3_DISC.SFB is the one every
                // disc root has. The folder itself is what boots.
                lower == "ps3_disc.sfb" -> com.armsx2.storage.ContentUri.bootPathFor(uri)
                    .takeIf { !it.startsWith("content://") }
                    ?.substringBeforeLast('/')
                else -> null
            }
        }

        private fun refusePick(name: String) {
            val activity = instance ?: return
            val key = if (name.endsWith(".pkg", ignoreCase = true)) "launch.pkg" else "launch.notBootable"
            android.widget.Toast.makeText(activity, com.armsx2.i18n.I18n.get(key), android.widget.Toast.LENGTH_LONG).show()
        }

        /** Launch Game's result: boot the pick as it is, or say why it cannot be. */
        fun launchPicked(uri: String) {
            val name = pickedName(uri)
            val target = bootTargetFor(uri, name) ?: return refusePick(name)
            launchGame(target, libraryGameFor(target))
        }

        /** Which of the two the disc picker was opened for; read back by swapDiscAction. */
        @Volatile private var pickingForSwap = false

        /** The disc file picker for Change Disc ([swap] false) or Swap Disc ([swap] true). */
        fun promptDiscFile(swap: Boolean) {
            pickingForSwap = swap
            promptSwapDisc()
        }

        fun promptSwapDisc() {
            val activity = instance ?: return
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching { activity.swapDiscAction.launch(intent) }
        }

        /** ANGLE (GLES-on-Vulkan) for the OpenGL renderer. Ported from sashkinbro/EmuCoreX:
         *  when the AndroidUseAngleOpenGL setting is on AND the renderer is OpenGL, point the
         *  ARMSX3_ANGLE_EGL_LIBRARY / _GLES_LIBRARY env vars at the bundled ANGLE .so in the
         *  native-lib dir; gl::es::egl_initialize (OpenGL_ES.cpp) then loads ANGLE's EGL instead
         *  of the system GLES driver — useful where the native GLES stack is broken (e.g. some
         *  MediaTek Mali). Cleared otherwise. Env vars are read by native getenv in this same
         *  process, so this Kotlin call is the whole hook. MUST run before the RSX thread opens the
         *  GL context: at emucore init, before each game launch, and from applyRendererPrefs with
         *  the title's own [settings], which is the call that decides. A changed pick takes over
         *  at the next boot, Apply & Restart included, once the previous GL renderer is gone.
         *
         *  These were set as ARMSX2_ANGLE_*, ARMSX2's names, while the native side reads
         *  ARMSX3_ANGLE_*, so ANGLE could not have loaded even with OpenGL picked. */
        fun applyAngleEnv(context: Context, gameSettings: com.armsx2.config.Settings? = null) {
            val settings = gameSettings
                ?: runCatching { com.armsx2.config.ConfigStore.loadGlobal() }.getOrNull()
            val eligible = settings?.useAngleOpenGL == true && settings.renderer == "opengl"
            val libDir = context.applicationInfo.nativeLibraryDir
            val egl = File(libDir, "libEGL_angle.so")
            val gles = File(libDir, "libGLESv2_angle.so")
            // gsBackThread rides on every line: GV7's back thread is the OTHER ANGLE suspect
            // (ANGLE binds an EGL context to a single thread far more strictly than the native
            // GLES drivers do), so the log has to say whether it was engaged.
            val ctx = "renderer=${settings?.renderer} useAngle=${settings?.useAngleOpenGL} gsBackThread=${settings?.gsBackThreadMode}"
            try {
                if (eligible && egl.exists() && gles.exists()) {
                    android.system.Os.setenv("ARMSX3_ANGLE_EGL_LIBRARY", egl.absolutePath, true)
                    android.system.Os.setenv("ARMSX3_ANGLE_GLES_LIBRARY", gles.absolutePath, true)
                    android.util.Log.i("ARMSX2", "ANGLE OpenGL enabled: ${egl.absolutePath}")
                    angleEmit("enabled $ctx egl=${egl.absolutePath}")
                } else {
                    runCatching { android.system.Os.unsetenv("ARMSX3_ANGLE_EGL_LIBRARY") }
                    runCatching { android.system.Os.unsetenv("ARMSX3_ANGLE_GLES_LIBRARY") }
                    // Distinguish "user never picked ANGLE" from "user picked ANGLE but the
                    // bundled .so isn't in the APK". The latter silently fell back to the system
                    // GLES driver, which reads to the user as "ANGLE is broken" — that silence
                    // is exactly why the 2.6.3 ANGLE report couldn't be diagnosed from a log.
                    if (eligible) {
                        android.util.Log.e("ARMSX2", "ANGLE selected but libs missing in $libDir")
                        angleEmit("MISSING_LIBS $ctx dir=$libDir egl=${egl.exists()} gles=${gles.exists()} -> fell back to system GLES")
                    } else {
                        angleEmit("off $ctx")
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("ARMSX2", "applyAngleEnv failed: ${e.message}")
                angleEmit("error $ctx ${e.javaClass.simpleName}: ${e.message}")
            }
        }

        /** Logcat AND the core log, so a tester's ARMSX3.log alone answers "did ANGLE actually
         *  load?". NativeApp.emulog only reaches logcat, which on some devices holds under a
         *  minute of history; the core reports what it then loaded right after this line. */
        private fun angleEmit(msg: String) {
            android.util.Log.i("ARMSX2", "@@ANGLE@@ $msg")
            runCatching { com.armsx3.core.ARMSX3.instance.logAndroid("@@ANGLE@@ $msg") }
        }

        /** A state to boot in place of the game at this launch path, once. See [launchGameFromState]. */
        @Volatile
        private var pendingStateBoot: Pair<String, String>? = null

        // The last game we booted, retained across exit-to-library. Kept SEPARATE from
        // currentGame (which stop() nulls for settings-scope) so it can't resurrect per-game
        // scope in the library. GitHub #374.
        val contextGame = mutableStateOf<GameInfo?>(null)

        /**
         * Boot [game] straight into the save state [state].
         *
         * Loading a state in RPCS3 is a full reboot from the state file, so booting the game and
         * then loading the state over it, which is what the Save Manager used to do with nothing
         * running, paid for the boot twice: every module compiled for the first boot, then again
         * for the second. Handing the state to the core as the boot target does it once. It is the
         * same BootGame call the in-game load makes, minus the boot it throws away.
         *
         * The game's own path stays the launch path, so Restart starts the game from the
         * beginning, exactly as it does after an in-game load. A null [game] boots with global
         * settings: the state records which game it belongs to even when the library does not.
         */
        fun launchGameFromState(game: GameInfo?, state: java.io.File): Boolean {
            if (!state.isFile) return false
            // Asked here, not left to launchGame, which would refuse after the state was queued
            // and leave it to hijack this game's next ordinary launch.
            if (game?.locked == true) {
                com.armsx2.LicencePrompt.ask(game)
                return false
            }
            val launchPath = game?.launchPath?.takeIf { it.isNotBlank() } ?: state.absolutePath
            // A second game on a disc image boots from the same image as the first, and the core
            // picks between them by the game folder it is told, so carry that along as usual.
            pendingStateBoot = launchPath to com.armsx2.DiscGames.join(state.absolutePath, game?.discGameDir)
            instance?.applicationContext?.let { ctx ->
                game?.let { com.armsx2.data.library.GameLibraryRepository(ctx).markPlayed(it) }
            }
            launchGame(launchPath, game)
            return true
        }

        /** The boot target for [launchPath]: a queued state when there is one for it, else the path. */
        private fun takeBootTarget(launchPath: String): String {
            val queued = pendingStateBoot
            pendingStateBoot = null
            return queued?.takeIf { it.first == launchPath }?.second ?: launchPath
        }

        /**
         * The library's entry for a title id, from the cached scan, so a state booted from the
         * Save Manager gets its game's settings. Packages are skipped because a PKG tile's path is
         * the installer, not the game, and a playlist only when a real disc has the same id.
         */
        fun libraryGameForSerial(serial: String?): GameInfo? = runCatching {
            if (serial.isNullOrBlank()) return null
            val ctx = instance?.applicationContext ?: return null
            com.armsx2.data.library.GameLibraryRepository(ctx).loadCached().games
                .filter { it.serial.equals(serial, ignoreCase = true) && !it.extension.equals("pkg", ignoreCase = true) }
                .minByOrNull { if (it.extension.equals("m3u", ignoreCase = true)) 1 else 0 }
        }.getOrNull()

        /**
         * Give a game launched without a library entry the same identity a library-launched one has.
         *
         * A front-end (Daijisho / Lisi / Cocoon) hands us a bare content:// with no
         * GameInfo, so [handleExternalLaunchIntent] leaves [currentGame] null. So does Launch Game
         * or Change Disc for a file the library has no entry for: one outside its folders, or one
         * picked before the rescan that finds it has finished, and the pause menu then showed
         * "PlayStation 3" instead of the game. That split
         * the game's identity in two: the settings hub keys its Global/Game switch off
         * currentGame, so the switch VANISHED — while the save path resolves the serial
         * from the running core and happily wrote per-game. Hence the report of settings
         * "showing as Global but saving as Per Game" only when launched from a front-end.
         *
         * The core knows the serial once the disc is read, which is the same key the save
         * path uses — so build the missing GameInfo from it and the two agree again. The title
         * is the disc's own, as the library would have read it.
         */

        private fun adoptExternalGameIdentity() {
            if (currentGame.value != null) return
            val path = m_szGamefile.takeIf { it.isNotEmpty() } ?: return
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            handler.post(object : Runnable {
                var attempts = 0
                override fun run() {
                    // A library launch that lands mid-poll wins: it has the real entry.
                    if (vmStopInProgress || eState.value == EmuState.STOPPED) return
                    if (currentGame.value != null) return
                    // The core keeps the last game's serial and title until the next boot reads
                    // its disc, which happens while it is loading. Past that, they are this game's.
                    val booted = when (runCatching { com.armsx3.core.ARMSX3.getState() }.getOrNull()) {
                        com.armsx3.core.EmulatorState.Ready, com.armsx3.core.EmulatorState.Starting,
                        com.armsx3.core.EmulatorState.Running, com.armsx3.core.EmulatorState.Paused,
                        com.armsx3.core.EmulatorState.Frozen -> true
                        else -> false
                    }
                    // "00000000" is the placeholder the core reports before the disc is
                    // read — the same value TouchControls.coreSerial() rejects.
                    val serial = if (!booted) null else runCatching { NativeApp.getGameSerial() }.getOrNull()
                        ?.trim()?.uppercase()?.takeIf { it.isNotEmpty() && it != "00000000" }
                    if (serial == null) {
                        // A minute of looking, for a slow load. A serial-less boot (ELF/homebrew)
                        // just never adopts one, and settingsKey's filename fallback still applies.
                        if (++attempts < 240) handler.postDelayed(this, 250)
                        return
                    }
                    val uri = runCatching { Uri.parse(path) }.getOrNull() ?: return
                    val name = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')
                        ?: path.substringAfterLast('/')
                    // The file name only for a boot whose disc has no title, an ELF say.
                    val title = com.armsx3.Rpcs3Bridge.getTitle().trim().ifEmpty { FilenameParser.parse(name).first }
                    val folder = runCatching {
                        java.io.File(com.armsx2.storage.ContentUri.bootPathFor(path)).isDirectory
                    }.getOrDefault(false)
                    currentGame.value = GameInfo(
                        uri = uri,
                        title = title,
                        serial = serial,
                        extension = if (folder) "FOLDER" else name.substringAfterLast('.', "").uppercase(),
                        platform = com.armsx2.GamePlatform.PS3,
                    )
                }
            })
        }

        /**
         * Alias [stem], a library entry's filename key, to the serial the core boots it as.
         *
         * Polled like [adoptExternalGameIdentity]: until the core is past loading, its title id is
         * still the last game's, and recording that is what linked one game to another's settings.
         */
        private fun rememberSerialAfterBoot(stem: String) {
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            handler.post(object : Runnable {
                var attempts = 0
                override fun run() {
                    if (vmStopInProgress || eState.value == EmuState.STOPPED) return
                    val booted = when (runCatching { com.armsx3.core.ARMSX3.getState() }.getOrNull()) {
                        com.armsx3.core.EmulatorState.Ready, com.armsx3.core.EmulatorState.Starting,
                        com.armsx3.core.EmulatorState.Running, com.armsx3.core.EmulatorState.Paused,
                        com.armsx3.core.EmulatorState.Frozen -> true
                        else -> false
                    }
                    val serial = if (!booted) null else runCatching { NativeApp.getGameSerial() }.getOrNull()
                        ?.trim()?.uppercase()?.takeIf { it.isNotEmpty() && it != "00000000" }
                    if (serial == null) {
                        if (++attempts < 240) handler.postDelayed(this, 250)
                        return
                    }
                    runCatching { com.armsx2.config.ConfigStore.rememberSerial(stem, serial) }
                }
            })
        }

        /** From ARMSX2, where the VM reaching RUNNING calls it (NativeApp.vmSetPaused). Nothing in this
         *  core does: start() looks for the identity itself. A state chosen from the library is not
         *  loaded here any more: it is the boot target itself, see launchGameFromState. */
        @JvmStatic
        fun onVmRunning() {
            adoptExternalGameIdentity()
        }

        /**
         * Treat an install that is ALREADY set up as set up, without making anyone walk the
         * wizard to say so.
         *
         * Two cases, and they are the same case. A launcher that installs ARMSX3, unpacks
         * firmware and places games has done everything setup asks for, and then setup asks
         * again (ARMSX3 #114). And a user who reinstalls and points at their existing data
         * folder gets the wizard for a folder that already has everything in it.
         *
         * Checked against the filesystem rather than against any flag a caller could set, so
         * there is nothing to misuse: if the firmware and the games are genuinely there, the
         * wizard has nothing left to collect. If placement failed, setup runs and the user can
         * fix it, which is the failure a skip flag would have hidden.
         *
         * Persisted once decided, matching finishSetup, so this is not re-derived on every
         * launch and a later change to the folder does not put a working install back into
         * setup.
         */
        private fun adoptPreparedSetup(context: Context) {
            if (setupComplete.value) return

            // Resolved the way kickoffEmucoreInit pins it. The pinned root is only recorded by that
            // init, which waits for setupComplete, so on the fresh install this exists for it was
            // still null and the check gave up before looking (ARMSX3 #205, traced by carter-lilley).
            val root = currentInitDataRoot()?.takeIf { it.isNotBlank() } ?: assetCopyRoot(context)
            val config = File(root, "config")

            // The same file boot checks before starting the XMB, so "firmware is installed"
            // means the same thing here as it does there.
            if (!File(config, "dev_flash/vsh/module/vsh.self").isFile) return

            // A game anywhere the library would find one: a folder the user (or a launcher)
            // configured, the drop-in games directory, or an installed title in dev_hdd0.
            val hasGames = romsDirs.value.isNotEmpty() ||
                (File(config, "games").listFiles()?.any { it.isDirectory || it.isFile } == true) ||
                (File(config, "dev_hdd0/game").listFiles()?.any { it.isDirectory } == true)

            if (!hasGames) return

            android.util.Log.i(
                "ARMSX3",
                "setup: firmware and games are already in place, skipping the wizard",
            )
            prefs.edit(commit = true) { putBoolean("setupComplete", true) }
            setupComplete.value = true
        }

        fun finishSetup() {
            // commit = true for the same reason as setRomsDirs: losing this means
            // the wizard runs again from scratch.
            prefs.edit(commit = true) { putBoolean("setupComplete", true) }
            setupComplete.value = true
            setupEditorVisible.value = false
        }

        fun reopenSetup() {
            setupEditorVisible.value = true
        }

        /** The data root that NativeApp.initialize() was actually handed
         *  (captured in kickoffEmucoreInit). EmuFolders::DataRoot is pinned
         *  ONCE per process, so the setup wizard compares against this to know
         *  whether a storage-location change actually needs a process restart
         *  to take effect (it can't be hot-swapped while the process lives). */
        private var lastInitDataRoot: String? = null
        fun currentInitDataRoot(): String? = lastInitDataRoot

        /**
         * Factory-reset every app SETTING and cold-restart.
         *
         * Wipes all preferences (settings, controls, hotkeys, touch layouts, per-game overrides,
         * library cache, recents, onboarding state) plus the on-disk settings layers that would
         * otherwise re-seed them — see [ConfigStore.purgeAllSettingsFiles], which is what stops
         * the reset being silently undone on the next launch.
         *
         * Deliberately does NOT delete content: games, BIOS, saves, memory cards, save states,
         * covers, texture packs and shaders all survive. Setup runs again afterwards because the
         * chosen data root is a preference; pointing it at the same folder restores everything.
         */
        fun resetAppToDefaults(context: Context) {
            // Files first — clearing prefs drops the data-root pref that locates them.
            runCatching { com.armsx2.config.ConfigStore.purgeAllSettingsFiles() }
            runCatching { prefs.edit { clear() } }
            restartApp(context)
        }

        /** Cold-restart the app so native re-runs initialize() with the newly
         *  chosen data root. Used after the user moves app data between Internal
         *  and SD in the setup wizard. */
        fun restartApp(context: Context) {
            val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                context.startActivity(intent)
            }
            Runtime.getRuntime().exit(0)
        }

        fun renderOpenGL() {
            NativeApp.renderOpenGL()
        }

        fun renderVulkan() {
            NativeApp.renderVulkan()
        }

        fun renderSoftware() {
            NativeApp.renderSoftware()
        }

        /** Resolved root that bundled APK assets (resources/, bios/) are
         *  copied to. This prefers a custom systemDir only when it resolves to
         *  a writable POSIX path; otherwise it falls back to app-private
         *  storage. Game folders are separate and accessed through SAF. */
        /** True if at least one configured ROMs folder is actually reachable right
         *  now. content:// folders need a live persisted SAF read permission;
         *  file:// (all-files build) needs the path readable. Android Auto Backup
         *  restores the folder URIs but NOT their permissions, so after a reinstall
         *  or device-restore the saved folders can be present yet unreadable — this
         *  is how launch detects that and re-runs setup instead of stranding the
         *  user in an empty, perpetually-scanning library. */
        fun romsAccessible(context: Context, romsDirs: List<String>): Boolean {
            if (romsDirs.isEmpty()) return false
            // content://: still hold the EXACT persisted SAF read grant (string-prefix
            // matching is unsafe — "…ROMs" prefixes "…ROMs2"). The all-files build can
            // ALSO reach a content:// folder by resolving it to a POSIX path under
            // MANAGE_EXTERNAL_STORAGE, so honor that too (checking the grant itself, not
            // raw canRead, so a temporarily-unmounted SD isn't misread as lost access).
            val persisted = runCatching { context.contentResolver.persistedUriPermissions }
                .getOrDefault(emptyList())
                .filter { it.isReadPermission }
                .map { it.uri.toString() }
                .toHashSet()
            val allFiles = com.armsx2.ui.common.AllFilesAccess.granted(context)
            // R+ scoped storage: a /storage path is only TRULY readable with all-files.
            // File.canRead() FALSE-POSITIVES there — it returns true for a path whose
            // contents scoped storage then refuses to list — which silently defeated this
            // whole check after an Auto Backup restore (folder URI restored, permission not,
            // yet canRead said "fine" → no recovery → empty library). So on R+ trust the
            // all-files grant and never canRead; canRead is only meaningful on pre-R legacy.
            fun posixReadable(path: String?): Boolean {
                if (path == null) return false
                if (allFiles) return true
                return Build.VERSION.SDK_INT < Build.VERSION_CODES.R &&
                    runCatching { File(path).canRead() }.getOrDefault(false)
            }
            return romsDirs.any { raw ->
                when {
                    raw.startsWith("content:") ->
                        raw in persisted || (allFiles && resolveTreeUriToPosix(raw) != null)
                    raw.startsWith("file:") -> posixReadable(raw.toUri().path)
                    else -> posixReadable(raw)
                }
            }
        }

        /** The data root this process settled on, and the configured folder it was decided for. */
        @Volatile private var resolvedDataRoot: Pair<String?, String>? = null

        fun assetCopyRoot(context: Context): String {
            val custom = systemDirPosix()
            // Decided once per configured folder, not on every call. The core pins its root at
            // startup from this same function, and a later call answering differently (one probe
            // failing mid-session) sent whatever asked it next to another folder than the emulator.
            resolvedDataRoot?.let { (decidedFor, root) -> if (decidedFor == custom) return root }

            if (custom != null && validateSystemDirWritable(custom)) {
                resolvedDataRoot = custom to custom
                return custom
            }

            val fallback = context.getExternalFilesDir(null)?.absolutePath ?: context.dataDir.absolutePath
            if (custom == null) {
                // The Internal choice: nothing was probed, so the answer cannot change.
                resolvedDataRoot = null to fallback
            } else {
                // Not remembered, so the next call tries the user's folder again: once setup has
                // them grant access, it must be used, not this. And not silent: onCreate routes this
                // case to setup before the core starts, so reaching it means something changed
                // mid-launch. Say where data is going.
                android.util.Log.e("ARMSX3", "data folder $custom is not writable; using $fallback")
                println("@@ANDROID_DATA_ROOT@@ fallback custom=$custom using=$fallback")
            }
            return fallback
        }

        fun copyAssetAll(p_context: Context, srcPath: String) {
            copyAssetAll(p_context, srcPath, assetCopyRoot(p_context))
        }

        private fun copyAssetAll(p_context: Context, srcPath: String, rootDir: String) {
            val assetMgr = p_context.assets
            try {
                val destPath = rootDir + File.separator + srcPath
                assetMgr.list(srcPath)?.let {
                    if (it.isEmpty()) {
                        AssetUtil.copyFile(p_context, srcPath, destPath)
                    } else {
                        val dir = File(destPath)
                        if (!dir.exists()) dir.mkdirs()
                        for (element in it) {
                            copyAssetAll(p_context, srcPath + File.separator + element, rootDir)
                        }
                    }
                }
            } catch (e: IOException) {
                android.util.Log.e("ARMSX2", "copyAssetAll failed: $srcPath -> $rootDir: ${e.message}")
            }
        }

        private fun sameFilePath(a: File, b: File): Boolean {
            val ca = runCatching { a.canonicalFile }.getOrDefault(a.absoluteFile)
            val cb = runCatching { b.canonicalFile }.getOrDefault(b.absoluteFile)
            return ca == cb
        }

        private fun copyFileViaTemp(src: File, target: File): Boolean {
            if (sameFilePath(src, target))
                return target.exists() && target.length() > 0L
            if (!src.exists() || src.length() <= 0L)
                return false

            val parent = target.parentFile ?: return false
            if (!parent.exists() && !parent.mkdirs())
                return false

            val tmp = File(parent, ".${target.name}.migrate.tmp")
            if (tmp.exists())
                tmp.delete()

            return runCatching {
                src.copyTo(tmp, overwrite = true)
                if (tmp.length() <= 0L)
                    return@runCatching false
                if (target.exists() && !target.delete())
                    return@runCatching false
                val installed = tmp.renameTo(target) || runCatching {
                    tmp.copyTo(target, overwrite = true)
                    true
                }.getOrDefault(false)
                installed && target.exists() && target.length() > 0L
            }.getOrDefault(false).also {
                tmp.delete()
            }
        }

        fun getSupportedGLESVersion(context: Context): Double {
            val am = context.getSystemService(ACTIVITY_SERVICE) as ActivityManager
            val info = am.deviceConfigurationInfo
            return info.glEsVersion.toDouble()
        }

        fun isAndroidEmulator(): Boolean {
            return Build.MODEL.startsWith("sdk_")
        }
    }

    val swapDiscAction = registerForActivityResult(
        StartActivityForResult()
    ) { result: ActivityResult ->
        if (result.resultCode == RESULT_OK) {
            try {
                val intent = result.data
                val uri = intent?.dataString ?: ""
                if (uri.isNotEmpty()) {
                    // Swap Disc: the game keeps running and gets the new disc, and the core checks
                    // the disc before ejecting anything. Change Disc: the game closes and the disc
                    // boots in its place, so the pick is checked here first; a file that cannot
                    // start is refused with the game still running.
                    val hotSwap = pickingForSwap && com.armsx3.Rpcs3Bridge.discSwapState() != 0
                    val name = pickedName(uri)
                    val target = if (hotSwap) uri else bootTargetFor(uri, name)
                    if (target == null) {
                        refusePick(name)
                        return@registerForActivityResult
                    }
                    // The menu is still up behind the picker, and the game has to run for a swap to
                    // finish, so close it first. A plain toggle is right here: the menu's animated
                    // close is not in flight, so nothing will toggle it back.
                    if (com.armsx2.ui.WindowImpl.overlayVisible.value) {
                        com.armsx2.ui.InGameOverlay.toggle()
                    } else {
                        resume()
                    }
                    if (hotSwap) swapDiscTo(target) else bootInstead(target)
                }
            } catch (_: Exception) { }
        }
    }

    val bootDiscAction = registerForActivityResult(
        StartActivityForResult()
    ) { result: ActivityResult ->
        if (result.resultCode == RESULT_OK) {
            try {
                val uri = result.data?.dataString ?: ""
                if (uri.isNotEmpty()) {
                    println("@@ANDROID_BOOT_DISC@@ uri=${uri.take(240)}")
                    launchPicked(uri)
                }
            } catch (_: Exception) { }
        }
    }

    init {
        instance = this
    }

    /** Latched on first kickoffEmucoreInit so a second call (e.g. after
     *  the user re-enters setup via the cog) is a no-op. Heavy init —
     *  asset copy, EmuFolders setup, JIT test prelude — must run once
     *  per process. */
    private var emucoreInitDone = false
    // Square's press opened a setting's description, so its release is swallowed too.
    private var squareOpenedInfo = false

    /** Latch for the debug-build auto-boot-to-BIOS path. Fires once per
     *  process from kickoffEmucoreInit's tail so JIT tests finish first,
     *  then runs startBios() with no game disc. Used for perfape baseline
     *  captures without manually tapping the BIOS card. */
    private var autoBootBiosFired = false

    /** Build-config flag for the auto-boot-to-BIOS path above. Flip to
     *  true (here, or move to BuildConfig via app/build.gradle.kts if a
     *  variant-level toggle is wanted) to drop straight into the BIOS
     *  shell on app launch — useful for perfape captures. */
    private val AUTO_BOOT_BIOS = false

    /**
     * Run the heavy one-shot emucore init (asset copy + EmuFolders +
     * SDL/HID setup + EE/VIF JIT-test prelude). MUST be called only
     * AFTER the user has finished the setup wizard so `MainActivityRuntime.systemDir`
     * resolves to the chosen path before `NativeApp.initializeOnce`
     * locks `EmuFolders::AppRoot` in for the rest of the process.
     *
     * Idempotent — guarded by emucoreInitDone. Safe to call from both
     * onCreate (returning user, setupComplete already true) and the
     * setContent LaunchedEffect (first-time user, setupComplete just
     * flipped).
     */
    private fun kickoffEmucoreInit() {
        if (emucoreInitDone) return
        emucoreInitDone = true
        // Record the root native is about to pin (same resolution as
        // NativeApp.initializeOnce's dataPath) so a later storage change can be
        // detected and trigger a restart instead of silently not taking effect.
        lastInitDataRoot = assetCopyRoot(applicationContext)


        // #9: one-time recovery for a fresh install that reuses an old data folder — restore
        // settings from the in-folder mirror, or seed from the folder's old PCSX2-Android.ini,
        // BEFORE the core loads/rewrites it. No-op (guarded) for anyone already on the new UI.
        runCatching { com.armsx2.config.ConfigStore.reconcileReusedFolder() }
        // A genuinely empty install gets capability-aware frame-queue defaults only
        // after reused-folder recovery had its chance. Capable handhelds start in
        // low-latency mode (queue 0); low-end devices retain the smoother queue 2.
        runCatching { com.armsx2.config.ConfigStore.seedFreshInstallDefaults(applicationContext) }
        // One-time: existing capable devices also get the Low Latency default (matches fresh installs).
        runCatching { com.armsx2.config.ConfigStore.migrateLowLatencyOff(applicationContext) }
        runCatching { com.armsx2.config.ConfigStore.moveCoreFieldsToAllCore() }
        // Built-in ARMSX2 Turnip: unpacked and made the global driver on Adreno (see adoptBundled).
        runCatching { com.armsx2.CustomDriver.adoptBundled(applicationContext) }
        // Steer the renderer's Auto resolution to Vulkan HW on Adreno (tile-memory framebuffer-fetch
        // fast path); Mali/others stay on OpenGL. Sets a native flag GSUtil::GetPreferredRenderer reads
        // before the GS starts, so an explicit GL/SW pick still wins. Re-asserted each launch.
        runCatching {
            com.armsx3.NativeApp.setPreferVulkan(
                com.armsx2.GpuInfo.rendererName()?.contains("Adreno", ignoreCase = true) == true
            )
        }

        // Default resources — shaders, GameIndex, fonts, fullscreenui,
        // patches.zip, controller DB. assetCopyRoot resolves to the
        // user's chosen systemDir (now valid post-setup) so emucore
        // finds them at <systemDir>/resources/...
        copyAssetAll(applicationContext, "bios")
        copyAssetAll(applicationContext, "resources")

        // No shader cache sweep on update. ARMSX2 deletes its GPU caches whenever the versionCode
        // changes, because a PCSX2 GS cache built by another version can render corrupt (#376/#385),
        // and that sweep came over with the app code. It protected nothing here: RPCS3's shaders_cache
        // holds the games' own shader programs and pipeline state, the host shaders are rebuilt from
        // them at every boot by the running build, and RPCS3 versions its pipeline folder itself
        // (pipelines/vulkan/v1.96-eds). All the sweep did was make every game rebuild its GPU
        // programs during play after each update, which is a stutter users notice.

        // Point the ANGLE EGL env vars at the bundled libs (or clear them) before the
        // GS thread ever opens a GL context. Re-applied per launch below too.
        applyAngleEnv(applicationContext)

        // Keep the configured BIOS in app-private internal storage (NOT under a
        // custom/SD data root). The native core can't reliably open a BIOS off a
        // removable/SAF volume on Android 11+, so a data-root-on-SD setup failed VM
        // init and bounced back to the library. This also MIGRATES any BIOS an older
        // build moved onto the SD data root back to internal. No-op when no BIOS is
        // set or it's already internal; on copy failure we leave the pref untouched
        // so biosFolderPosix still points emucore at the old (working) location.
        bios.value?.takeIf { it.isNotEmpty() }?.let { current ->
            val src = File(current)
            val target = File(internalBiosDir(applicationContext).apply { mkdirs() }, src.name)
            if (!sameFilePath(target, src)) {
                val present = (target.exists() && target.length() > 0L) ||
                    copyFileViaTemp(src, target)
                if (present) {
                    bios.value = target.absolutePath
                    prefs.edit { putString("bios", target.absolutePath) }
                }
            } else if (target.exists() && target.length() > 0L) {
                bios.value = target.absolutePath
                prefs.edit { putString("bios", target.absolutePath) }
            }
        }

        // (BIOS data-root mirror runs in the background invoke{} block below — it's
        // cosmetic and must not block first paint / risk an ANR on slow SD cards.)

        invoke {
            NativeApp.initializeOnce(applicationContext)
            logPreviousExit()

            // Re-assert the pad device classes, AFTER the core is open and not before.
            //
            // The core saves g_cfg_input during init, before anything has loaded it, so a class
            // written to Default.yml last run is overwritten with the default and the app's copy
            // is the one that survives. That part was right. What was wrong is where it ran: this
            // used to sit at the top of kickoffEmucoreInit, 125 lines before initializeOnce, and
            // the JNI bridge resolves every _armsx3_ entry point from a library that openLibrary
            // has not dlopen()ed yet. Every wrapper in native-lib.cpp null checks its function
            // pointer and returns quietly, so the call succeeded at doing nothing, with no
            // throw for runCatching to catch and no log line anywhere.
            //
            // The symptom was Guitar Hero 5 asking for a microphone with the port set to guitar:
            // choosing an instrument mid-session worked, because the core was up by then, and
            // every relaunch silently reverted to STANDARD.
            runCatching { com.armsx2.PadDeviceClass.push() }
            nativeReady.value = true

            // One-time repair of globally-armed patches. Older builds filled the global
            // [Patches]/[Cheats] Enable lists just by opening the Patch Manager, and since
            // patches are matched BY NAME those entries armed the same-named group in the
            // bundled archive for every game — the "60fps/16:9 with every patch setting off,
            // and it won't turn off" reports. The auto-sync is gone, but existing installs
            // still carry the poisoned lists, so clear them once. Must run after
            // initializeOnce (the base settings layer has to exist).
            // Key is versioned: v1 cleared only the base layer, which a stale PER-GAME list then
            // shadowed (GOW2 still reported "1 game patch active" with everything off). Bumping it
            // re-runs the now-complete purge for anyone who already took v1.
            // Lightgun: read the pref and re-assert the USB device type. The ini is
            // authoritative, but this covers a first run that has no USB section yet.
            runCatching {
                com.armsx2.input.UsbDevices.load()
                com.armsx2.input.Lightgun.load()
                com.armsx2.input.UsbDevices.applyAtBoot()
            }

            if (!prefs.getBoolean("patchEnableListsPurged.v2", false)) {
                runCatching { NativeApp.purgeGlobalPatchEnableLists() }
                    .onSuccess { prefs.edit { putBoolean("patchEnableListsPurged.v2", true) } }
            }

            // Pin Filenames/BIOS to the file the setup wizard copied —
            // deferred to here because Host::SetBaseStringSettingValue
            // null-derefs when called before initializeOnce installs the
            // base settings layer. The onboarding flow only
            // persists to MainActivityRuntime.bios + Java prefs; the actual setSetting
            // happens here, AFTER the layer is installed AND
            // SetDefaultSettings has run (so default-empty doesn't
            // overwrite our pin).
            //
            // Without this pin emucore's LoadBIOS falls back to
            // FindBiosImage()'s alphabetical scan, ignoring the wizard's
            // selection — see armsx2_bios_filename_pin memo.
            bios.value?.let { biosPath ->
                val name = File(biosPath).name
                if (name.isNotEmpty()) {
                    NativeApp.setSetting("Filenames", "BIOS", "string", name)
                    NativeApp.commitSettings()
                }
            }

            // Mirror the canonical (app-private) BIOS into the user's data root at
            // <dataRoot>/bios so it's visible/backup-able next to cache/covers/etc.
            // COPY-ONLY (the emulator reads the app-private copy pinned above), so
            // it can never break boot. Runs here on the background init thread so it
            // never blocks first paint / risks an ANR on slow SD cards. The migration
            // block above (inline) has already populated internalBios. Skips dotfiles
            // and ".migrate.tmp" scratch leftovers so junk never lands in the mirror.
            runCatching {
                val rootPosix = systemDirPosix()
                if (!rootPosix.isNullOrEmpty()) {
                    val internalBios = internalBiosDir(applicationContext)
                    val mirrorDir = File(rootPosix, "bios")
                    if (mirrorDir.absolutePath != internalBios.absolutePath) {
                        mirrorDir.mkdirs()
                        internalBios.listFiles { f ->
                            f.isFile && !f.name.startsWith(".") && !f.name.endsWith(".migrate.tmp")
                        }?.forEach { f ->
                            val dst = File(mirrorDir, f.name)
                            if (!dst.exists() || dst.length() != f.length()) copyFileViaTemp(f, dst)
                        }
                    }
                }
            }

            // ARMSX3: no SDL. Our core is built USE_SDL=off and RPCS3 brings its
            // own DS3/DS4/DualSense HID handlers plus the virtual pad, so SDL's
            // Java glue would only bind to native symbols that do not exist.

            // Goes into the session log users attach to bug reports, so it says which
            // emulator they are running. Nothing parses it -- it was ARMSX2's marker and
            // read as a PS2 emulator on every PS3 report.
            println("ARMSX3_INIT")

            // Debug-build auto-boot to BIOS. Lets us drop straight into the
            // BIOS shell on app launch for perfape baseline captures —
            // skips tapping through the library. One-shot via latch so
            // re-entering Setup and back doesn't relaunch. Currently
            // gated off via AUTO_BOOT_BIOS — flip to true to re-enable.
            @Suppress("KotlinConstantConditions")
            if (AUTO_BOOT_BIOS && BuildConfig.DEBUG && !autoBootBiosFired &&
                eState.value == EmuState.STOPPED) {
                autoBootBiosFired = true
                startBios()
            }
        }
    }

    // ---- Turbo / rapid-fire ------------------------------------------------
    // While a turbo-flagged physical button is held, alternately press/release its
    // PS2 target at ~15 Hz on the main thread. Keyed by (port, physical keycode) so
    // multiple turbo buttons (and both players) autofire independently.
    private val turboHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val turboRunnables = HashMap<Long, Runnable>()
    private val turboPressed = HashMap<Long, Boolean>()
    private fun turboMapKey(physicalCode: Int, port: Int) =
        (port.toLong() shl 32) or (physicalCode.toLong() and 0xffffffffL)

    private fun handleTurbo(physicalCode: Int, type: KeyEventType, target: Int, port: Int) {
        val key = turboMapKey(physicalCode, port)
        val fromController = !isVolumeKey(physicalCode)
        if (type == KeyEventType.KeyDown) {
            if (turboRunnables.containsKey(key)) return // already firing (auto-repeat DOWNs)
            turboPressed[key] = false
            val r = object : Runnable {
                override fun run() {
                    val pressed = !(turboPressed[key] ?: false)
                    turboPressed[key] = pressed
                    sendKeyAction(if (pressed) KeyEventType.KeyDown else KeyEventType.KeyUp, target, port, fromController)
                    turboHandler.postDelayed(this, 33L) // ~15 presses/sec (33ms on, 33ms off)
                }
            }
            turboRunnables[key] = r
            turboHandler.post(r)
        } else {
            turboRunnables.remove(key)?.let { turboHandler.removeCallbacks(it) }
            turboPressed.remove(key)
            sendKeyAction(KeyEventType.KeyUp, target, port, fromController) // guarantee released on let-go
        }
    }

    fun sendKeyAction(p_action: KeyEventType, p_keycode_in: Int, port: Int = 0, fromController: Boolean = true, pressure: Int? = null) {
        // Any physical gamepad key event implies the user is on a
        // controller — latch the on-screen touch controls hidden until a
        // screen press flips them back on. Idempotent. Not for the phone's own volume keys
        // ([fromController] false): they are how people add triggers to touch-only play, and
        // hiding the touch controls on every press left them nothing else to play with.
        if (fromController) com.armsx2.ui.touch.TouchControls.onControllerInputDetected()
        // A button mapped to a motion action moves the SIXAXIS sensors; it is not a pad button.
        if (p_keycode_in in com.armsx2.input.MotionButtons.CODES) {
            com.armsx2.input.MotionButtons.onKey(port, p_keycode_in, p_action == KeyEventType.KeyDown)
            return
        }
        // D-pad as left analog stick: a physical d-pad press (arriving as a key,
        // not a HAT) drives the left stick instead of the digital d-pad. The
        // remapped code is a stick direction, handled just below. HAT-style
        // d-pads are folded into the stick in dispatchStick instead.
        // 19=Up 20=Down 21=Left 22=Right -> 110=L_Up 112=L_Down 113=L_Left 111=L_Right.
        val p_keycode = if (ControllerMappings.dpadAsLeftStick()) {
            when (p_keycode_in) {
                19 -> 110; 20 -> 112; 21 -> 113; 22 -> 111; else -> p_keycode_in
            }
        } else p_keycode_in
        // A KEY bound to a stick direction (d-pad-as-left-stick, or a button bound to a "(send)"
        // stick row) deflects that direction fully, and only through the merge layer. It used to
        // write the code itself, at 90% (a leftover "Joystic test value"), and on release wrote
        // 0 outright: a stick still pushing that direction then read as centred, because
        // flushAnalogAxes only resends a code whose value changed, and a stick held at its
        // stop sends no further motion events (ARMSX3 #198: full up / full left walked).
        if (p_keycode in 110..123 && port in analogKeyHeld.indices &&
            (p_action == KeyEventType.KeyDown || p_action == KeyEventType.KeyUp || p_action == KeyEventType.Unknown)) {
            val down = p_action == KeyEventType.KeyDown
            if (down) analogKeyHeld[port][p_keycode] = 1f else analogKeyHeld[port].remove(p_keycode)
            com.armsx2.ui.touch.TouchControls.notePressureKeyState(port, p_keycode, down)
            writeMergedAnalog(port, p_keycode)
            return
        }
        if (p_action == KeyEventType.KeyDown) {
            var pad_force = 0
            if (p_keycode >= 110) {
                var _abs = 90f // Joystic test value
                _abs = min(_abs, 100f)
                pad_force = (_abs * 32766.0f / 100).toInt()
            } else {
                // Pressure modifier: soft (~50%) press for pressure-capable
                // buttons while the modifier is held; 0 (full press) otherwise.
                pad_force = com.armsx2.ui.touch.TouchControls.pressureRangeFor(p_keycode)
            }
            // A DualShock 3 driven over USB says how hard each button is pressed (UsbPadInput).
            if (pressure != null) pad_force = com.armsx2.input.UsbPadInput.pressureRange(pressure)
            // Track for the LIVE pressure modifier (see TouchControls.notePressureKeyState).
            com.armsx2.ui.touch.TouchControls.notePressureKeyState(port, p_keycode, true)
            NativeApp.setPadButtonForPort(port, p_keycode, pad_force, true)
        } else if (p_action == KeyEventType.KeyUp || p_action == KeyEventType.Unknown) {
            com.armsx2.ui.touch.TouchControls.notePressureKeyState(port, p_keycode, false)
            NativeApp.setPadButtonForPort(port, p_keycode, 0, false)
        }
    }

    /** Apply the user's Emulation Screen Orientation choice, resolved per-game (∘ global).
     *  0=Use Device Setting, 1=Landscape, 2=Portrait, 3=Auto-Rotate. SENSOR_* variants let
     *  the device still flip 180° within the locked axis. Called on launch, on change, at
     *  game boot (applyRendererPrefs) and on exit-to-library — emulationOwnsOrientation decides
     *  the tier: emulation gets the renderer rotation, the library/menus get the launcher one. */
    fun applyEmulationOrientation() {
        // Emulation (game OR BIOS) uses the renderer rotation, resolved per-game when there is a
        // game and global otherwise; the launcher/library uses its own app-level rotation
        // (AetherSX2-style split). Both share the 0/1/2/3 mapping below.
        val orientation = if (emulationOwnsOrientation)
            com.armsx2.config.ConfigStore.resolveForGame(currentGame.value?.settingsKey).orientation
        else
            com.armsx2.ui.theme.LauncherOrientationPreferences.mode.value
        val requested = when (orientation) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            3 -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        // ★ Only ASSIGN when it actually changes. Writing requestedOrientation makes Android
        // re-evaluate orientation even when the value is identical, and with the default
        // SCREEN_ORIENTATION_UNSPECIFIED there is no lock to hold it — so a handheld device can
        // resolve portrait for one frame and snap back to landscape, producing TWO configuration
        // changes. Each one destroys and recreates the Vulkan swapchain and re-uploads every ImGui
        // resource, which freezes the PICTURE for seconds while the EE keeps running untouched.
        // Confirmed on a Retroid Pocket 6: two "finishDrawing of orientation change" from
        // WindowManager landing exactly on two "Creating a swap chain" (1080x1920 then 1920x1080).
        // This function is called from several paths (boot, settings edits, and a LaunchedEffect
        // keyed on the resolved settings tier), so redundant calls are normal and must be free.
        if (requestedOrientation != requested)
            requestedOrientation = requested
    }

    private fun applyEdgeToEdge() {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT,
            ),
            navigationBarStyle = SystemBarStyle.auto(
                LIGHT_NAVIGATION_BAR_SCRIM,
                DARK_NAVIGATION_BAR_SCRIM,
            ),
        )
    }

    private fun applySystemBarTheme(darkTheme: Boolean, showSystemBars: Boolean) {
        // Re-apply edge-to-edge along with icon appearance. Some Android versions
        // reset one half of this state when the app switches theme at runtime.
        applyEdgeToEdge()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            val useDarkIcons = !darkTheme
            isAppearanceLightStatusBars = useDarkIcons
            isAppearanceLightNavigationBars = useDarkIcons
            if (showSystemBars) show(WindowInsetsCompat.Type.systemBars())
            else hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    // Every launcher in the app ends up here, the system document pickers included. On a device
    // with nothing that handles one (HarmonyOS without Google services, issue #186) the platform
    // throws ActivityNotFoundException straight out of the click that launched it and the app
    // closes. Caught here once for all of them: SystemPickers either hands over to a caller's
    // fallback or tells the user, and the launcher is answered as a cancel so its callback and
    // the result registry's bookkeeping still complete.
    @Deprecated("Deprecated in Java")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        try {
            super.startActivityForResult(intent, requestCode, options)
        } catch (_: android.content.ActivityNotFoundException) {
            com.armsx2.ui.common.SystemPickers.onLaunchFailed(this, intent)
            window.decorView.post {
                activityResultRegistry.dispatchResult(requestCode, RESULT_CANCELED, null)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyEdgeToEdge()
        super.onCreate(savedInstanceState)
        com.armsx2.navigation.UiNavigator.drawerOpen.value = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        // Local co-op: PS2 port 2 is enabled at GAME BOOT (applyRendererPrefs) when a
        // 2nd controller is already connected — NOT hot-plugged mid-game, which crashed
        // by rebuilding the live pad list. So PadRouter only ROUTES P2 input; it must
        // not trigger a runtime Pad::LoadConfig. (onPlayer2Joined left unset = no-op.)
        // Swallow back presses unconditionally. Compose BackHandlers (the
        // in-game overlay's submenu drill-down, the library's eventual
        // back-to-game escape, etc.) register at higher priority and
        // consume the event when they're appropriate; this low-priority
        // no-op catches anything they don't, so the system never falls
        // through to finish() on the activity. Same callback also stops
        // controller "B"/"Circle" buttons that the OS maps to KEYCODE_BACK
        // (Xbox/DualShock default) from killing the app.
        onBackPressedDispatcher.addCallback(this) {
            // #384: the system Back button / gesture opens the in-game menu (Nether/Eden-style) when
            // a game is running and neither the overlay nor the library is already up. Controller
            // B/Circle never reach here — dispatchKeyEvent maps + consumes them as the PS2 Circle
            // button first — so this fires only for the actual system back. Toggle in Hotkeys
            // (input.backOpensMenu, default on). When off / on the library / with the overlay already
            // up, it stays a pure stay-alive no-op so the system never falls through to finish().
            val inGame = eState.value == EmuState.RUNNING || eState.value == EmuState.PAUSED
            if (inGame &&
                !WindowImpl.overlayVisible.value &&
                !WindowImpl.showLibrary.value &&
                prefs.getBoolean("input.backOpensMenu", true)
            ) {
                com.armsx2.ui.InGameOverlay.open()
            }
        }
        prefs = applicationContext.getSharedPreferences("ARMSX2", MODE_PRIVATE)
        ControllerMappings.installRuntimeCacheInvalidation()
        com.armsx2.i18n.I18n.init(applicationContext)
        applyEmulationOrientation()
        com.armsx2.GridLabels.load()
        com.armsx2.EnglishTitles.load()
        com.armsx2.CoverSource.load()
        com.armsx2.CustomNames.load()
        com.armsx2.HiddenGames.load()
        com.armsx2.AutoPlaylists.load()
        com.armsx2.LibraryTitles.load()
        com.armsx2.LibraryRecentShelf.load()
        // Player-slot pins, so a controller the user assigned by hand is on its slot
        // before the first button press rather than after it.
        com.armsx2.input.PadRouter.loadPins()
        // Direct USB rumble for a PlayStation pad. Asks for USB permission only when one is
        // actually attached, so nobody sees a prompt for a controller they do not own.
        com.armsx2.input.UsbRumble.loadTakeover()
        com.armsx2.input.UsbRumble.start(this)
        // Discord needs an Activity to launch its sign-in browser and has no other way to obtain
        // one. Handing it over costs nothing when the user has not opted in — start() returns
        // immediately unless the feature is enabled AND a token is stored.
        com.armsx2.DiscordPresence.attachActivity(this)
        com.armsx2.DiscordPresence.start()
        com.armsx2.LibraryView.load()
        com.armsx2.ui.UiScale.load()
        com.armsx2.ui.theme.ThemePreferences.load()
        com.armsx2.ui.theme.BootLogoPreferences.load()
        com.armsx2.BootIntro.load(applicationContext)
        com.armsx2.ui.ScreenPinning.load()
        AynClocks.load()
        TvMode.load()
        AynClocks.restoreLeftover()
        com.armsx2.ui.theme.ToolbarPositionPreferences.load()
        com.armsx2.ui.theme.LibraryChromePreferences.load()
        com.armsx2.ui.home.LibraryScreensaver.load()
        com.armsx2.ui.theme.LauncherOrientationPreferences.load()
        com.armsx2.ui.theme.LibraryBackgroundColorPreferences.load()
        // After the colours: XMB mode forces the monthly ones while it is up.
        com.armsx2.ui.xmb.XmbMode.load()
        com.armsx2.LibraryMusic.load()
        com.armsx2.PauseMusic.load()
        com.armsx2.MenuSfx.load(applicationContext)
        com.armsx2.PadDeviceClass.load()
        com.armsx2.ControllerSkinStore.load(applicationContext)
        // Low-battery / high-temperature banners. Registers for the sticky battery broadcast, so
        // there is no polling; the toggle lives in App settings.
        com.armsx2.OverlayRepo.load()
        // Second-display utility panel (Ayn Thor / Retroid dual screen). No-op with one display.
        com.armsx2.SecondScreen.load()
        com.armsx2.SecondScreen.attach(applicationContext)
        com.armsx2.BatteryWatcher.load()
        com.armsx2.BatteryWatcher.start(applicationContext)
        com.armsx2.packages.ShareInstalled.load()
        // Restore the saved rumble master toggle into the native gate (NativeApp.onPadRumble).
        NativeApp.sRumbleEnabled = ControllerMappings.rumbleEnabled()
        NativeApp.sPhoneRumbleEnabled = ControllerMappings.phoneRumbleEnabled()
        // Starts the temperature poll if the overlay wants it. Costs one file read every couple
        // of seconds and stops entirely when the option is off.
        runCatching { com.armsx2.Thermals.load(this) }
        // Push the saved haptic strength + achievement-sound volume into their native gates before
        // any rumble or unlock sound can fire (both default to 1.0 = as authored until set here).
        ControllerMappings.syncHapticIntensity()
        com.armsx2.ui.achievements.AchievementsViewModel.syncSoundVolume()
        // #394: watch for controller unplug / re-enumeration so a departed pad frees its slot (see
        // inputDeviceListener). Registered until onDestroy so a sleep/wake remove is caught even
        // while the activity is paused.
        getSystemService(android.hardware.input.InputManager::class.java)
            ?.registerInputDeviceListener(inputDeviceListener, null)
        setupComplete.value = prefs.getBoolean("setupComplete", false)
        systemDir.value = prefs.getString("systemDir", null)
        bios.value = prefs.getString("bios", null)
        biosDir.value = prefs.getString("biosDir", null)
        // Load roms folders. New format: JSON array under "romsDirs" pref.
        // Legacy format: single string under "roms" pref (pre-multi-dir).
        // Migration path: read legacy if present, hoist into the list, keep
        // both keys in sync until the user re-confirms in setup. Once the
        // user adds/removes via the new picker the legacy key is dropped.
        romsDirs.value = run {
            val newJson = prefs.getString("romsDirs", null)
            if (newJson != null) {
                runCatching {
                    val arr = org.json.JSONArray(newJson)
                    List(arr.length()) { arr.getString(it) }
                }.getOrDefault(emptyList())
            } else {
                val legacy = prefs.getString("roms", null)
                if (legacy != null) listOf(legacy) else emptyList()
            }
        }
        adoptPreparedSetup(applicationContext)
        runCatching { com.armsx2.TrophySound.load() }
        // Setup recovery. Auto Backup can restore our prefs (incl. setupComplete + the
        // ROMs URIs) on reinstall, but SAF/all-files PERMISSIONS are never backed up — so
        // a restored setup can point at a folder we can no longer read, which would strand
        // the user in an empty library with the wizard skipped. If no configured ROMs
        // folder is actually reachable, drop setupComplete for this session so the wizard
        // re-runs (and re-requests the permission); finishSetup re-arms it.
        // Only when there IS a ROMs folder to lose. An install with none keeps its games in the data
        // folder (a launcher's, see adoptPreparedSetup), and romsAccessible counts an empty list as
        // lost, which put the wizard straight back after the skip.
        if (setupComplete.value && romsDirs.value.isNotEmpty() && !romsAccessible(this, romsDirs.value)) {
            setupComplete.value = false
            setupRecoveryNeeded.value = true
        }
        // The same for a custom data folder (saves, firmware, caches). If it cannot be written,
        // the app used to fall back to its own folder without a word, and the user's saves and
        // firmware looked gone (issue #180). Re-run setup instead, before the core starts, so they
        // can grant access again or pick the folder; nothing is moved or deleted.
        if (setupComplete.value && systemDirPosix()?.let { !validateSystemDirWritable(it) } == true) {
            println("@@ANDROID_DATA_ROOT@@ unwritable at launch: ${systemDirPosix()}, setup re-shown")
            setupComplete.value = false
            setupRecoveryNeeded.value = true
        }
        // Renderer + upscale now live in the Settings tier (global ∘ per-game);
        // ConfigStore.loadGlobal() also one-time-seeds them from the legacy
        // "renderer"/"upscaleFloat" prefs. Read the global baseline for the
        // pre-launch UI; applyRendererPrefs re-resolves per-game at boot.
        com.armsx2.config.ConfigStore.loadGlobal().let { g0 ->
            renderer.value = g0.renderer
            upscale.value = g0.upscaleFloat
            // customDriverId/orientation now live in the Settings tier too (ConfigStore
            // one-time-seeds them from the legacy "customDriverId"/"ui.orientation" prefs).
            // Seed the pre-launch driver mirror from the global baseline; applyRendererPrefs
            // re-resolves per-game at boot.
            customDriverId.value = g0.customDriverId.takeIf { it.isNotBlank() }
        }
        surface.value = EmulationSurface(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        // Light is the only light theme; System follows the OS and every colour theme is dark.
        // Written as an else rather than one branch per mode so adding a hue can't silently
        // give it the wrong system-bar contrast.
        val startupTheme = com.armsx2.ui.theme.ThemePreferences.mode.value
        val initialLightSystemBars = when {
            // System AND Material You both defer light/dark to the OS, so the bars follow it too.
            startupTheme.followsSystemDarkMode ->
                resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK !=
                    Configuration.UI_MODE_NIGHT_YES
            startupTheme == com.armsx2.ui.theme.ThemeMode.Light -> true
            else -> false
        }
        WindowInsetsControllerCompat(window, window.decorView).let { controller ->
            controller.show(WindowInsetsCompat.Type.systemBars())
            controller.isAppearanceLightStatusBars = initialLightSystemBars
            controller.isAppearanceLightNavigationBars = initialLightSystemBars
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        ViewCompat.requestApplyInsets(window.decorView)

        // Sustained Performance Mode (API 24+): holds a steady, thermally-
        // sustainable clock instead of boost-then-throttle. GOOD for long sessions
        // on thermally-limited devices, but it CAPS the peak clock — which hurts
        // peak-hungry games (e.g. GoW2's VU1) that need max MHz in the moment. So
        // it's OPT-IN, default OFF (pref "ui.sustainedPerf"); most users want peak.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N &&
            prefs.getBoolean("ui.sustainedPerf", false)) {
            runCatching { window.setSustainedPerformanceMode(true) }
        }

        // ADPF CPU clock hint (experimental, default OFF): re-assert the saved state to native
        // before any game runs. Referencing NativeApp also loads the native lib (static init).
        runCatching { com.armsx3.NativeApp.setAdpfEnabled(prefs.getBoolean("ui.adpf", false)) }

        // Defer asset copy + emucore init until setup is complete. On the
        // first-ever run, `systemDir` isn't picked yet at onCreate time —
        // so initializeOnce would resolve to the app-private fallback and
        // wedge `EmuFolders::AppRoot` there for the rest of the process,
        // even after the user finishes the wizard. Memcards then read
        // from the wrong dir on first boot ("scary empty cards"); next
        // app launch picks up the correct path from prefs and saves
        // re-appear. Gating on setupComplete avoids the misroute.
        //
        // Idempotent guard: kickoffEmucoreInit checks emucoreInitDone so
        // setupComplete flipping multiple times (re-entry via cog button
        // doesn't toggle it back to false, but be defensive) only fires
        // the heavy init once.
        if (setupComplete.value) {
            kickoffEmucoreInit()
        }
        // else: setContent's LaunchedEffect(setupComplete.value) below
        // calls kickoffEmucoreInit when the wizard finishes.

        val glVersion = getSupportedGLESVersion(this)

        if (glVersion < 3.1) {
            eState.value = EmuState.RENDER_UNSUPPORTED
            println("RENDER_UNSUPPORTED")
        }

        if (isAndroidEmulator()) {
            eState.value = EmuState.EMULATOR_UNSUPPORTED
            println("DEVICE_UNSUPPORTED")
        }
        handleExternalLaunchIntent(intent)
        com.armsx2.remoteplay.RemotePlayOnly.load(this)
        setContent {
            com.armsx2.ui.theme.Armsx2Theme {
            val themedWindowBackground = androidx.compose.material3.MaterialTheme.colorScheme.background
            androidx.compose.runtime.SideEffect {
                window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(themedWindowBackground.toArgb()))
            }
            // Keep the library/menu immersive (nav bar hidden, swipe-transient) just like
            // in-game, so it doesn't sit on top of the toolbar. Bars stay visible only where
            // reliable system UI is genuinely needed: the setup wizard, the touch-layout
            // editor, and the unsupported-hardware error screens. (Previously `showLibrary`
            // and plain STOPPED forced the bar on for the whole library.)
            val showSystemBars = !setupComplete.value ||
                setupEditorVisible.value ||
                eState.value == EmuState.RENDER_UNSUPPORTED ||
                eState.value == EmuState.EMULATOR_UNSUPPORTED
            val themeMode = com.armsx2.ui.theme.ThemePreferences.mode.value
            val darkTheme = when {
                themeMode.followsSystemDarkMode -> androidx.compose.foundation.isSystemInDarkTheme()
                themeMode == com.armsx2.ui.theme.ThemeMode.Light -> false
                else -> true // every colour theme is a dark theme
            }
            androidx.compose.runtime.SideEffect {
                applySystemBarTheme(darkTheme = darkTheme, showSystemBars = showSystemBars)
            }
            // Auto-update-on-launch (github sideload flavor only, opt-in via the App-tab toggle,
            // default off). Renders nothing unless a newer GitHub release is found on boot, then
            // pops the update prompt. Play flavor's AutoUpdateGate is a no-op stub.
            if (com.armsx2.BuildConfig.IN_APP_UPDATER) {
                com.armsx2.update.AutoUpdateGate()
            }
            // First-time setup deferral: when the wizard finishes and
            // setupComplete flips to true, kick off the heavy emucore
            // init now that `MainActivityRuntime.systemDir` reflects the user's pick.
            // The kickoff helper is idempotent (emucoreInitDone latch),
            // so this firing AFTER an onCreate-time call (returning user
            // with setupComplete already true) is a no-op.
            androidx.compose.runtime.LaunchedEffect(setupComplete.value) {
                if (setupComplete.value && !com.armsx2.remoteplay.RemotePlayOnly.cpuCannotRunGames) {
                    kickoffEmucoreInit()
                }
            }

            // One-time notice when setup was re-shown because a restored config
            // pointed at a folder we can no longer read (see the recovery check in
            // onCreate). Explains why the wizard reappeared.
            androidx.compose.runtime.LaunchedEffect(setupRecoveryNeeded.value) {
                if (setupRecoveryNeeded.value) {
                    android.widget.Toast.makeText(
                        applicationContext,
                        "Couldn't open your saved game folder. This can happen after reinstalling or restoring a backup. Please re-select it.",
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                    setupRecoveryNeeded.value = false
                }
            }

            androidx.compose.runtime.LaunchedEffect(
                setupComplete.value,
                nativeReady.value,
                pendingExternalLaunch.value,
                pendingLaunch.value,
            ) {
                launchPendingExternalGameIfReady()
            }

            // The driver offer after an app update (DriverUpdateOffer), looked for once the library
            // is up: not during setup, and not on a launch straight into a game.
            androidx.compose.runtime.LaunchedEffect(
                setupComplete.value,
                setupEditorVisible.value,
                nativeReady.value,
                eState.value,
                pendingExternalLaunch.value,
            ) {
                if (setupComplete.value && !setupEditorVisible.value && nativeReady.value &&
                    eState.value == EmuState.STOPPED && pendingExternalLaunch.value == null
                ) {
                    com.armsx2.DriverUpdateOffer.lookOnce(applicationContext)
                }
            }

            // Setup wizard runs once. After it persists prefs and flips
            // setupComplete the main emulator UI takes over. Re-entering
            // setup requires clearing app data (or wiping the prefs key).
            // A CPU the core cannot run on (ARMv8.0) never finishes setup, because firmware needs the
            // core. It gets an explanation and remote play only instead (RemotePlayOnly).
            if (com.armsx2.remoteplay.RemotePlayOnly.cpuCannotRunGames) {
                if (com.armsx2.remoteplay.RemotePlayOnly.chosen.value) {
                    com.armsx2.remoteplay.RemotePlayScreen(onBack = { moveTaskToBack(true) })
                } else {
                    com.armsx2.remoteplay.UnsupportedCpuScreen(
                        onRemotePlay = { com.armsx2.remoteplay.RemotePlayOnly.choose(this@MainActivityRuntime) },
                    )
                }
            } else if (com.armsx2.remoteplay.LegacyBuildNotice.showing) {
                // An ARMv8.2 build on a CPU without dot product: games would die on the first such
                // instruction, so point at the legacy build first (Rpcs3Bridge.needsLegacyBuild).
                com.armsx2.remoteplay.NeedsLegacyBuildScreen(
                    onOpenReleases = {
                        runCatching {
                            startActivity(
                                android.content.Intent(
                                    android.content.Intent.ACTION_VIEW,
                                    android.net.Uri.parse(com.armsx2.remoteplay.LegacyBuildNotice.RELEASES_URL),
                                ),
                            )
                        }
                    },
                )
            } else if (!setupComplete.value || setupEditorVisible.value) {
                com.armsx2.ui.onboarding.OnboardingScreen()
            } else if (setupComplete.value) {
                // Per-game play-time tracking: count while RUNNING, accumulate on
                // pause / stop / background. Keyed on the serial too so the session
                // re-arms once currentGame resolves shortly after launch.
                androidx.compose.runtime.LaunchedEffect(eState.value, currentGame.value?.serial) {
                    if (eState.value == EmuState.RUNNING)
                        PlayTime.startSession(currentGame.value?.serial)
                    else
                        PlayTime.endSession()
                }
                // Capture achievement progress while the game is loaded. Only the achievements panel
                // used to do this, so the library showed nothing for anyone who never opened it. The
                // core cannot be asked about a game it has not loaded, so the numbers have to be
                // taken now: once shortly after the set resolves, then on a slow poll so a killed
                // process still leaves a recent figure behind, and once more on the way out of
                // RUNNING (pausing or quitting) to bank whatever was earned since.
                androidx.compose.runtime.LaunchedEffect(eState.value, currentGame.value?.serial) {
                    val serial = currentGame.value?.serial
                    if (eState.value != EmuState.RUNNING) {
                        // Still paused here, not yet shut down, so the set is still queryable.
                        withContext(Dispatchers.Default) { com.armsx2.AchievementsProgress.snapshot(serial) }
                        return@LaunchedEffect
                    }
                    // The set is not loaded at the instant the VM starts running; RA resolves it
                    // over the network a moment later. snapshot() no-ops until it is there.
                    delay(ACHIEVEMENT_SNAPSHOT_FIRST_MS)
                    while (true) {
                        withContext(Dispatchers.Default) { com.armsx2.AchievementsProgress.snapshot(serial) }
                        delay(ACHIEVEMENT_SNAPSHOT_POLL_MS)
                    }
                }
                // Drop the emulated-keyboard IME when the VM stops. Reactive off eState for the
                // same reason as the orientation effect below: three separate paths set STOPPED,
                // and a sink view left holding focus would keep the keyboard over the library.
                androidx.compose.runtime.LaunchedEffect(eState.value) {
                    if (eState.value == EmuState.STOPPED) {
                        SoftKeyboard.release(this@MainActivityRuntime)
                    }
                }
                // Library music follows the same signal from the other side: it plays only
                // with no VM up, and a booting game silences it. Driven off eState rather
                // than from the launch/stop call sites for the same reason as the effects
                // around it — several paths reach each state and one of them always gets
                // forgotten.
                androidx.compose.runtime.LaunchedEffect(eState.value, com.armsx2.LibraryMusic.enabled.value) {
                    if (eState.value == EmuState.STOPPED) {
                        // RETRY, don't fire once. LibraryMusic defers to whatever is already
                        // playing, and on a cold boot that is OUR OWN splash: boot_intro.mp4
                        // carries an audio track and MainActivity is launched from the video's
                        // completion callback, so the stream is still tearing down when this
                        // first runs. A single attempt loses that race and never retries —
                        // eState stays STOPPED — which made music work only after a game had
                        // been launched and exited. Retrying rides out the handover while
                        // still leaving a genuinely-playing app (Spotify, a podcast) alone
                        // once the attempts run out.
                        // Poll for up to ~12s. On game EXIT the emulator's OWN Oboe/SPU2 stream can
                        // take several seconds to fully release; start() politely defers while
                        // AudioManager still reports audio active (so it never stomps Spotify/a
                        // podcast), so 6×700ms (~4.2s) wasn't long enough for that teardown and the
                        // music stayed silent until the user toggled it off/on. A longer, finer poll
                        // rides out the handover; a genuinely-playing third-party app just runs the
                        // poll out and is left alone.
                        // start() no longer waits on game streams, ours included (see
                        // LibraryMusic.otherMediaPlaying), so a game exit no longer holds it back;
                        // the poll now covers the splash video and the pause-menu track letting go.
                        repeat(24) {
                            com.armsx2.LibraryMusic.start(this@MainActivityRuntime)
                            if (com.armsx2.LibraryMusic.isPlaying()) return@LaunchedEffect
                            kotlinx.coroutines.delay(500)
                        }
                    } else {
                        com.armsx2.LibraryMusic.stop(this@MainActivityRuntime)
                    }
                }
                // In-game pause music: the mirror image of the above — it plays only while a
                // frontend surface covers a running game, and goes quiet the moment the game
                // resumes. Both the pause menu AND the in-game manager screens count, because
                // openInGameScreen() closes the menu as it opens Settings/Achievements/etc., and
                // sitting in those is exactly the long silence this exists to fill.
                //
                // Driven off the same states the overlay itself is drawn from rather than from
                // InGameOverlay.open()/close(), for the reason the comment above gives: many paths
                // reach each state (back button, menu button, hotkey, dismissInGameScreen, a boot
                // that force-closes the overlay) and hooking them individually always misses one.
                val pauseMenuUp = WindowImpl.overlayVisible.value || WindowImpl.inGameScreen.value != null
                androidx.compose.runtime.LaunchedEffect(pauseMenuUp, com.armsx2.PauseMusic.enabled.value) {
                    if (pauseMenuUp) {
                        // start() plays immediately now (no active-audio deference — the game's own
                        // stream stays open-but-silent behind the overlay). A couple of light
                        // retries only cover a transient MediaPlayer prepare hiccup.
                        repeat(3) {
                            com.armsx2.PauseMusic.start(this@MainActivityRuntime)
                            if (com.armsx2.PauseMusic.isPlaying()) return@LaunchedEffect
                            kotlinx.coroutines.delay(250)
                        }
                    } else {
                        com.armsx2.PauseMusic.stop()
                    }
                }
                // Screen orientation follows whichever tier is live: a running game's per-game
                // rotation, the library's global one. Driven reactively off currentGame rather
                // than from each site that mutates it — THREE paths clear it (stop-to-library,
                // startBios, external-launch intent) and only stop-to-library re-applied, so a
                // per-game landscape lock leaked into the library and left the global setting
                // looking dead until the app was killed. Keyed on the same settingsKey
                // applyEmulationOrientation resolves with, so it re-fires exactly when the
                // resolved tier changes. The explicit calls elsewhere are kept: they fire on
                // the non-Compose paths (boot, settings edit) without waiting for recomposition.
                androidx.compose.runtime.LaunchedEffect(currentGame.value?.settingsKey) {
                    instance?.applyEmulationOrientation()
                }
                // Keep Android's high-refresh vote scoped to an active VM. PAUSED
                // remains active because the in-game overlay is also where users
                // toggle Low Latency Mode; clearing/re-requesting on every overlay
                // open would cause needless display-mode churn.
                androidx.compose.runtime.LaunchedEffect(
                    eState.value, currentGame.value?.settingsKey, surface.value
                ) {
                    val gameActive =
                        eState.value == EmuState.RUNNING || eState.value == EmuState.PAUSED
                    surface.value?.setGameActive(gameActive)
                }
                WindowImpl.Window {
                    if (surface.value != null) {
                        // Keep focus on the SurfaceView while gameplay is active.
                        // Activity-level key dispatch no longer depends on Compose
                        // focus, but the surface still needs focus for IME/pointer
                        // interoperability and to keep frontend focus transitions
                        // deterministic.
                        //
                        // Keying only on surface.value (which is created once at
                        // onCreate and never reassigned) meant focus was grabbed
                        // a single time at startup and never again — so launching
                        // a game from the library left the surface un-focused on
                        // the STOPPED->RUNNING transition. Android's focus
                        // traversal then ate the first few physical face-button
                        // presses (A->confirm, B->back move focus in) before the
                        // surface finally took focus, which is why users had to
                        // mash Cross/Triangle a few times to "wake" the pad and
                        // Square (no traversal fallback) appeared totally dead.
                        // Re-key on eState + showLibrary so focus follows the
                        // launch transition; skip while an overlay is open (the
                        // effect below owns focus in that case).
                        androidx.compose.runtime.LaunchedEffect(
                            surface.value, eState.value, WindowImpl.showLibrary.value
                        ) {
                            if (eState.value == EmuState.RUNNING &&
                                !WindowImpl.showLibrary.value &&
                                !WindowImpl.overlayVisible.value
                            ) {
                                surface.value?.isFocusable = true
                                surface.value?.isFocusableInTouchMode = true
                                runCatching { focusRequester.requestFocus() }
                            }
                        }
                        // Controller menu nav: the embedded game SurfaceView holds
                        // Android-level focus, and while an embedded View has focus
                        // the D-pad bypasses Compose's focus system entirely (so the
                        // pause overlay can never receive it). When the overlay opens,
                        // drop the SurfaceView's View-level focusability + clear its
                        // focus so Android focus moves into the Compose tree and the
                        // overlay's requestFocus can take it. Restore it (and re-grab
                        // game input) when the overlay closes.
                        // The surface must release Android focus whenever the pad
                        // drives the frontend — either a Compose surface covers a
                        // running game (frontendCovers) OR no game is running at all
                        // (the root library + every manager/settings sub-screen). If
                        // the focusable surface kept focus at rest it would swallow
                        // the synthetic D-pad meant for those Compose screens.
                        val frontendOwnsFocus = WindowImpl.frontendCovers ||
                            eState.value != EmuState.RUNNING
                        androidx.compose.runtime.LaunchedEffect(frontendOwnsFocus) {
                            val sv = surface.value
                            if (frontendOwnsFocus) {
                                sv?.isFocusableInTouchMode = false
                                sv?.isFocusable = false
                                sv?.clearFocus()
                            } else {
                                sv?.isFocusable = true
                                sv?.isFocusableInTouchMode = true
                                if (eState.value == EmuState.RUNNING)
                                    runCatching { focusRequester.requestFocus() }
                                // Invariant: the pause overlay is the only thing
                                // that keeps the game paused from the UI. When it
                                // closes, make sure the VM is running again —
                                // several close paths (applying a controller/
                                // settings profile, swap disc) left it PAUSED with
                                // NO overlay shown, so the game looked "frozen"
                                // until the user re-opened the menu and hit Resume.
                                // Library manages its own run state; touch-layout
                                // edit mode is intentionally kept paused for a
                                // stable editing screen (it resumes on exit, see
                                // TouchControls.exitEditMode). No-op if running.
                                if (eState.value == EmuState.PAUSED &&
                                    !WindowImpl.showLibrary.value &&
                                    !com.armsx2.ui.touch.TouchControls.editMode.value
                                ) {
                                    resume()
                                }
                            }
                        }
                        // ★ The REAL stuck-resume backstop. The block above cannot serve as one:
                        // it sits in the `else` of LaunchedEffect(frontendOwnsFocus), and reaching
                        // that `else` requires frontendOwnsFocus == false, i.e. eState was already
                        // RUNNING — so its `if (eState == PAUSED)` can only fire in the sliver
                        // between composition and coroutine start, never in the state it was
                        // written for. Keyed on the actual stuck condition instead, and it RETRIES:
                        // the native resume() only acts when the VM is exactly Paused and there is
                        // no retry anywhere, so a resume issued a moment too early is simply lost.
                        val stuckPaused = !WindowImpl.frontendCovers &&
                            eState.value == EmuState.PAUSED &&
                            !WindowImpl.showLibrary.value &&
                            !com.armsx2.ui.touch.TouchControls.editMode.value
                        androidx.compose.runtime.LaunchedEffect(stuckPaused) {
                            if (!stuckPaused) return@LaunchedEffect
                            // The normal close path posts its resume after a 220 ms dismiss
                            // animation, so let that win first; only then start nudging.
                            repeat(4) {
                                kotlinx.coroutines.delay(700)
                                if (eState.value != EmuState.PAUSED || WindowImpl.frontendCovers ||
                                    WindowImpl.showLibrary.value ||
                                    com.armsx2.ui.touch.TouchControls.editMode.value
                                ) return@LaunchedEffect
                                println("@@ANDROID_RESUME_RETRY@@ attempt=$it eState=${eState.value}")
                                resume()
                            }
                        }
                        AndroidView(factory = { surface.value!! }, modifier = Modifier
                            // Drop the surface from the focus system while ANY
                            // Compose frontend surface (pause overlay, in-game
                            // manager/Save-Load screen, memcard dialog, library) is
                            // open, or while no game is running, so it can't hold or
                            // steal focus away from that surface's controller nav.
                            .focusable(!frontendOwnsFocus)
                            .focusRequester(focusRequester)
                            .fillMaxSize()
                            .pointerInput(Unit) {
                                // In-game pausing moved OFF the surface-wide
                                // long-press: it fired on accidental presses in
                                // empty screen space. The pause overlay now opens
                                // via long-press on the invisible PAUSE hotspot
                                // widget between the DPad and face buttons (see
                                // TouchControlsOverlay.PauseWidget). Long-press
                                // here only toggles the toolbar when no game is
                                // up (games-list screen).
                                //
                                // onPress fires on every initial pointer down on
                                // the surface (events that don't land on a touch
                                // button — the buttons consume their own touches).
                                // Any such tap means the user is using the screen,
                                // so unlatch any controller-mode hide so the touch
                                // controls reappear. onPress doesn't consume the
                                // gesture; long-press detection continues to run.
                                detectTapGestures(
                                    onPress = {
                                        com.armsx2.ui.touch.TouchControls.onSurfaceTouched()
                                    },
                                    onLongPress = {
                                        if (eState.value != EmuState.RUNNING &&
                                            eState.value != EmuState.PAUSED) {
                                            WindowImpl.toolbarVisible.value = !WindowImpl.toolbarVisible.value
                                        }
                                    },
                                )
                            })
                    }

                    // TV mode: the game is drawn on the TV, so the handheld shows black behind its
                    // controls and menus instead of the last frame it drew.
                    // It says where the game went, as the remote screen does when the whole app is on the TV.
                    if (com.armsx2.runtime.TvMode.active.value) {
                        Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black)) {
                            Column(
                                Modifier.align(Alignment.Center).padding(horizontal = 48.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text("ARMSX3 is on your TV", fontSize = 22.sp, color = androidx.compose.ui.graphics.Color.White,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                                Text("Your controllers play there. Unplug the TV to bring ARMSX3 back.", fontSize = 15.sp,
                                    color = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.67f),
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                    modifier = Modifier.padding(top = 12.dp))
                            }
                        }
                    }

                    if (eState.value == EmuState.STOPPED || eState.value == EmuState.RENDER_UNSUPPORTED || eState.value == EmuState.EMULATOR_UNSUPPORTED) {
                        Box(Modifier
                            .fillMaxSize()
                            .background(Colors.surface.value)) {
                            if (eState.value == EmuState.EMULATOR_UNSUPPORTED) {
                                Box(Modifier.align(Alignment.Center)) {
                                    Column {
                                        Image(LineAwesomeIcons.Android, "",
                                            colorFilter = ColorFilter.tint(Colors.pasx2_blue),
                                            modifier = Modifier
                                                .size(150.dp)
                                                .align(Alignment.CenterHorizontally)
                                        )
                                        Text(
                                            "Android Emulator is not supported", fontSize = 22.sp, color = Colors.pasx2_blue,
                                            modifier = Modifier.align(Alignment.CenterHorizontally)
                                        )
                                        Text(
                                            "Please use a physical device", fontSize = 22.sp, color = Colors.pasx2_blue,
                                            modifier = Modifier.align(Alignment.CenterHorizontally)
                                        )
                                    }
                                }
                            } else {
                                // Games list — replaces the old runtime-test panel.
                                // The tests still run automatically on first composition
                                // (above); their results are now available via the bug
                                // toolbar button instead of taking up the main screen.
                                com.armsx2.navigation.AppNavigation()
                            }
                        }
                    }
                }
            }

            // The screensaver, over every library screen: never in a game or the setup wizard.
            com.armsx2.ui.home.LibraryScreensaver.Host(
                active = setupComplete.value && !setupEditorVisible.value && eState.value == EmuState.STOPPED,
            )

            // "<friend> is now online", over whatever is on screen.
            //
            // At the Compose root rather than inside the library's nav host, because in a game
            // the library is not composed at all — the same banner has to serve both. This
            // replaces the emulator OSD message that used to handle the in-game case: the OSD is
            // text only, so it could never show an avatar, and it looked nothing like the
            // library's version of the same event.
            androidx.compose.foundation.layout.Box(
                Modifier.fillMaxSize(),
                contentAlignment = Alignment.TopCenter,
            ) {
                androidx.compose.foundation.layout.Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    // Why the game stopped, when a thread of it died (watched in onStart)
                    com.armsx2.ui.emulation.GameErrorBanner()
                    com.armsx2.ui.friends.FriendOnlineBanner()
                    // An RPCN invite for the running game (watched in onStart).
                    com.armsx2.ui.friends.RpcnInviteBanner()
                    // Remote play: a friend joining or leaving as player 2, for the host.
                    com.armsx2.remoteplay.RemotePlayNoticeBanner()
                }
            }
            }
        }
    }

    // Physical buttons currently held down. Drives two-button hotkey combos
    // (e.g. Select + R1) — kept current at the top of dispatchKeyEvent so a
    // combo's modifier can be checked the instant its main key is pressed.
    private val heldKeys = HashSet<Int>()

    // Hold-BACK-to-exit (Dolphin-style) timer. Instance-scoped because
    // dispatchKeyEvent is an Activity method; the posted runnable is cancelled on
    // BACK release so it only fires on a genuine hold.
    private val backHoldHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var backHoldRunnable: Runnable? = null

    // Nintendo Joy-Cons report EVERY button (d-pad, face, SL/SR) as KEYCODE_UNKNOWN —
    // Android ships no key layout for vendor 0x057E, so the keyCode is always 0 and the
    // buttons differ ONLY by their raw scanCode (emulog-150 confirmed: 20+ distinct presses,
    // all code=0). Synthesise a stable, distinct keycode from the scanCode so each Joy-Con
    // button flows through the normal keyCode capture/dispatch path — bind it once in the
    // remap menu and it sticks. Gated to 0x057E so no other controller is affected; the
    // 0x10000 base sits far above any real Android keycode so it can never collide.
    private fun effectiveKeyCode(event: KeyEvent): Int {
        if (event.keyCode == KeyEvent.KEYCODE_UNKNOWN && event.scanCode != 0 &&
            InputDevice.getDevice(event.deviceId)?.vendorId == 0x057E) {
            return 0x10000 + event.scanCode
        }
        return event.keyCode
    }

    /**
     * Keys while the search keyboard is the system's ("Use system keyboard"). The key grid is not on
     * screen then, a real text field is, but the grid's handler still took every key: Enter and the
     * pad's A typed the hidden grid's highlighted key, and a keyboard's letters, Backspace and arrows
     * never reached the field (issue #229). A keyboard's keys are now the field's, the pad keeps close
     * and backspace, and the focus-moving keys are held so focus stays in the field.
     *
     * Ported from ARMSX2, contributed there by ygordreyer (ARMSX2 PR #873).
     */
    private fun dispatchSystemImeKeyEvent(event: KeyEvent): Boolean {
        val kc = event.keyCode
        val isController = event.isFromSource(InputDevice.SOURCE_GAMEPAD) ||
            event.isFromSource(InputDevice.SOURCE_JOYSTICK)
        if (kc != KeyEvent.KEYCODE_BACK && !isController) {
            return when (kc) {
                KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_NAVIGATE_NEXT, KeyEvent.KEYCODE_NAVIGATE_PREVIOUS -> true
                // Alt+Up/Down are the field's Home/End; plain Up/Down would only move focus.
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN ->
                    if (event.isAltPressed) super.dispatchKeyEvent(event) else true
                else -> super.dispatchKeyEvent(event)
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            when (kc) {
                KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK ->
                    com.armsx2.ui.home.LibraryKeyboard.close()
                KeyEvent.KEYCODE_BUTTON_X -> com.armsx2.ui.home.LibraryKeyboard.backspace()
            }
        }
        return true
    }

    /** The corrected copy [SonyPadLayout] made of the event being dispatched, so its own
     *  re-dispatch below is not corrected a second time. */
    private var sonyKeyInFlight: KeyEvent? = null
    private var sonyMotionInFlight: MotionEvent? = null

    private var psPassthrough = false
    private var psDownAt = 0L
    private val PS_HOLD_MS = 500L

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // A DualSense or DualShock 4 that Android delivers out of the standard layout (Bluetooth on
        // phones whose kernel lacks the PlayStation driver: Circle and R1 as Button C / Z, every
        // other face and shoulder button one place off) is put back first, so menus, binding,
        // hotkeys and the game all see Cross as Cross. No-op for every other controller.
        if (event !== sonyKeyInFlight) {
            val fixed = com.armsx2.input.SonyPadLayout.fixKey(event)
            if (fixed !== event) {
                sonyKeyInFlight = fixed
                try {
                    return com.armsx2.input.SonyPadLayout.dispatchFixed(fixed) { dispatchKeyEvent(it) }
                } finally { sonyKeyInFlight = null }
            }
        }
        // Before anything can consume it: whether the pad is driving the menus decides whether
        // selection highlights show at all.
        com.armsx2.ui.common.PadInput.onKey(event)
        // The screensaver sees every key first: one that wakes it goes no further.
        if (com.armsx2.ui.home.LibraryScreensaver.onKey(event)) return true
        // Joy-Con buttons all arrive as KEYCODE_UNKNOWN (no Android key layout for 0x057E,
        // so keyCode is always 0 — emulog-150). Rewrite to a stable scanCode-derived keycode
        // ONCE here and re-dispatch, so EVERY downstream path — bind-capture, nav, AND the
        // in-game Compose binding lookup reached via super.dispatchKeyEvent — sees the same
        // real, matchable key. One seam beats patching each path; gated to 0x057E inside
        // effectiveKeyCode() so no other controller is touched. Re-entry is single (the
        // synthetic keycode is no longer UNKNOWN, so it doesn't rewrite again).
        val effKc = effectiveKeyCode(event)
        if (effKc != event.keyCode) {
            return dispatchKeyEvent(
                KeyEvent(
                    event.downTime, event.eventTime, event.action, effKc, event.repeatCount,
                    event.metaState, event.deviceId, event.scanCode, event.flags, event.source,
                ),
            )
        }
        val kc = event.keyCode
        if (kc != KeyEvent.KEYCODE_UNKNOWN) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> heldKeys.add(kc)
                KeyEvent.ACTION_UP -> heldKeys.remove(kc)
            }
        }
        // Controller Preview has the pad to itself, the PS button too: nothing pressed there may
        // move a menu, act as a hotkey or reach the game.
        if (com.armsx2.input.PadPreview.onKey(event, kc)) return true
        // So does a question over the game (Close Game's hotkey), whose menus and hotkeys must not
        // act behind it. The phone's volume keys stay the system's.
        if (com.armsx2.ui.common.GlobalConfirm.overGame) {
            if (isVolumeKey(kc)) return false
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val nav = com.armsx2.ui.settings.SettingsControllerNav
                when (kc) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> nav.moveSpatial(-1, 0)
                    KeyEvent.KEYCODE_DPAD_RIGHT -> nav.moveSpatial(1, 0)
                    KeyEvent.KEYCODE_DPAD_UP -> nav.moveSpatial(0, -1)
                    KeyEvent.KEYCODE_DPAD_DOWN -> nav.moveSpatial(0, 1)
                    KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> nav.confirm()
                    KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK -> com.armsx2.ui.common.GlobalConfirm.decline()
                }
            }
            return true
        }
        // The PS (or guide) button in a game: a tap opens the quick menu, so a player on the couch
        // never needs the handheld; a hold sends the PS3's own PS button. Unless the player bound the
        // PS button itself to a hotkey, which then keeps doing what they chose.
        if (kc == KeyEvent.KEYCODE_BUTTON_MODE && !psPassthrough && event.repeatCount == 0) {
            android.util.Log.i("ARMSX3", "PS button ${if (event.action == KeyEvent.ACTION_DOWN) "down" else "up"}: game ${eState.value}, " +
                "bound to ${ControllerMappings.hotkeyFor(kc)}, on the TV ${TvMode.appOnTv}")
        }
        if (kc == KeyEvent.KEYCODE_BUTTON_MODE && !psPassthrough &&
            (eState.value == EmuState.RUNNING || eState.value == EmuState.PAUSED) &&
            ControllerMappings.hotkeyFor(kc) == null
        ) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) psDownAt = event.eventTime
                KeyEvent.ACTION_UP -> {
                    if (event.eventTime - psDownAt < PS_HOLD_MS) {
                        InGameOverlay.toggle()
                    } else {
                        val press = KeyEvent(
                            event.downTime, event.eventTime, KeyEvent.ACTION_DOWN, kc, 0,
                            event.metaState, event.deviceId, event.scanCode, event.flags, event.source,
                        )
                        psPassthrough = true
                        try { dispatchKeyEvent(press) } finally { psPassthrough = false }
                        window.decorView.postDelayed({
                            psPassthrough = true
                            try { dispatchKeyEvent(KeyEvent.changeAction(press, KeyEvent.ACTION_UP)) } finally { psPassthrough = false }
                        }, 120)
                    }
                }
            }
            return true
        }
        // On the TV, an unused PS press would fall back to Android's Home and leave ARMSX3 (the TV
        // still showing it). Kept inside the app.
        if (kc == KeyEvent.KEYCODE_BUTTON_MODE && !psPassthrough && TvMode.appOnTv) return true
        // The pad does nothing while XMB mode powers down: XMB mode is already off behind the black
        // and the intro, and the library there would take the presses (Cross would start the
        // highlighted game). After the held-key bookkeeping above, so the release of the Cross that
        // chose Exit still clears it. The phone's volume keys stay the system's.
        if (com.armsx2.ui.xmb.XmbShutdown.running.value) {
            if (isVolumeKey(kc)) return false
            return true
        }
        // Track the active gamepad so PS2 rumble routes to its vibrator.
        if (event.isFromSource(InputDevice.SOURCE_GAMEPAD) ||
            event.isFromSource(InputDevice.SOURCE_JOYSTICK)) {
            NativeApp.sRumbleDeviceId = event.deviceId
        }
        // Controller-input diagnostic (ARMSX2_JOYCON): dump the device once + this key.
        logControllerDeviceOnce(event.deviceId)
        logControllerKey(event)
        // #254 Emulated USB keyboard. When a game runs with the USB HID keyboard
        // attached (Settings.usbKeyboard, e.g. EQOA / Konami-keyboard titles),
        // forward physical/Bluetooth keyboard key events to it. Gated so it only
        // fires for real keyboard-source keys while the game is front-and-centre —
        // NOT while (re)binding, and NOT while any menu/overlay is up (those need
        // normal D-pad/confirm nav). Only a mappable keyboard key is consumed;
        // everything else (and all gamepad buttons) falls through to the pad /
        // hotkey / nav handling below unchanged.
        if (forwardKeyToUsbKeyboard(event, kc)) {
            return true
        }
        // System-hotkey capture (from the Hotkeys tab). Handled here, not in
        // Compose, so it can capture KEYCODE_BACK and back-paddle keys (the back
        // dispatcher swallows those before they'd reach onPreviewKeyEvent).
        // Press one button to bind it; press a second while holding the first to
        // bind a combo (first = modifier, second = main key).
        val capturing = ControllerMappings.captureHotkey.value
        if (capturing != null) {
            if (kc != KeyEvent.KEYCODE_UNKNOWN) {
                val buf = ControllerMappings.captureKeys
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    if (buf.isEmpty()) {
                        // First button of this capture.
                        buf.add(kc)
                        ControllerMappings.captureFirstDownMs = event.eventTime
                    } else if (!buf.contains(kc) &&
                        event.eventTime - ControllerMappings.captureFirstDownMs >= COMBO_MIN_GAP_MS
                    ) {
                        // A distinct 2nd button pressed deliberately (held the first,
                        // then pressed this) → modifier combo. The time gate rejects a
                        // 2nd keycode fired ~instantly by one physical press (some pads
                        // emit two codes per button), which would otherwise block
                        // single-button binds entirely.
                        buf.add(kc)
                        ControllerMappings.bindHotkeyCombo(capturing, buf[0], buf[1])
                        ControllerMappings.endHotkeyCapture()
                    }
                } else if (event.action == KeyEvent.ACTION_UP) {
                    // Released before a second button arrived → single-button bind.
                    if (buf.size == 1 && buf.contains(kc)) {
                        ControllerMappings.bindHotkey(capturing, buf[0])
                        ControllerMappings.endHotkeyCapture()
                    }
                }
            }
            return true // swallow down + up while capturing
        }
        // Pad-button capture (Controls screen): bind here — like the hotkey capture above —
        // instead of via Compose's onPreviewKeyEvent, because the bind prompt is no longer a
        // focus-stealing dialog (a Dialog window would swallow controller keys before Compose or
        // this handler saw them — the 2.6.0 "can't remap buttons" bug). Bind the first real key
        // press; swallow down+up so nav (B = exit, A = confirm) can't fire mid-capture.
        val padCapture = ControllerMappings.capturePadAction.value
        if (padCapture != null) {
            if (kc != KeyEvent.KEYCODE_UNKNOWN && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                padCapture(kc)
            }
            return true
        }
        // Pad-button capture (Pad tab): let every key fall through to Compose's
        // onPreviewKeyEvent so ANY button binds — without this the overlay nav
        // below eats B (exit), A (confirm), Y, D-pad and L1/R1 before they reach
        // the binder. Normal nav resumes the moment capture ends.
        if (ControllerMappings.padCapturing.value) {
            // The event is already scanCode-rewritten at the top (Joy-Con code=0 → synthetic),
            // so Compose's binder and the in-game lookup both see the same real key.
            return super.dispatchKeyEvent(event)
        }
        // Square on a highlighted setting opens its full description: the "i" beside a setting is
        // touch only, and the row itself shows three lines at most. Only when a setting row is
        // highlighted and has one, so Square keeps every other job (the library's game settings,
        // the pad in a game). Ported from ARMSX2.
        if (kc == KeyEvent.KEYCODE_BUTTON_X && !com.armsx2.ui.settingshub.SettingsSearch.visible.value) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (event.repeatCount > 0 && squareOpenedInfo) return true
                squareOpenedInfo = event.repeatCount == 0 && com.armsx2.ui.settings.SettingsControllerNav.openInfo()
                if (squareOpenedInfo) return true
            } else if (event.action == KeyEvent.ACTION_UP && squareOpenedInfo) {
                squareOpenedInfo = false
                return true
            }
        }
        // L1/R1 flick between settings tabs (as the old Refresh UI did). Handled here, not in
        // Compose, because a shoulder button never reaches a Composable — the overlay nav
        // further down consumes gamepad keys first (same reason the capture handlers above
        // live here). The hook is non-null ONLY while the settings screen is composed, so
        // in-game L1/R1 still goes to the pad untouched. Placed after the capture blocks so
        // binding a shoulder button still works.
        if (kc == KeyEvent.KEYCODE_BUTTON_L1 || kc == KeyEvent.KEYCODE_BUTTON_R1) {
            val cycleTab = com.armsx2.ui.settingshub.SettingsCategoryNav.overlayCycle
                ?: com.armsx2.ui.settingshub.SettingsCategoryNav.cycle
            if (cycleTab != null) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
                    cycleTab(if (kc == KeyEvent.KEYCODE_BUTTON_L1) -1 else 1)
                // Swallow the UP too, so a stray shoulder release can't leak to the pad.
                return true
            }
        }
        // Hold the hardware/software BACK button to exit the app (Dolphin-style).
        // Scoped to IN-GAME with no overlay/menu up — where a short BACK press does
        // nothing today (it's swallowed) — so it can't disturb library/menu back
        // navigation. Behind a default-on pref. Handles BACK from ANY source
        // (handheld back buttons are often gamepad-sourced). Diagnostic log so a
        // device where it "does nothing" reveals whether BACK even arrives + the gate.
        if (kc == KeyEvent.KEYCODE_BACK) {
            // If the user bound BACK to a hotkey (e.g. Menu), that binding WINS — do
            // not hijack it for hold-to-exit. (Regression fix: hold-back consumed
            // BACK before the hotkey dispatch below, killing a BACK-bound Menu key.)
            val backBoundToHotkey =
                ControllerMappings.isHotkeyKeyOrModifier(KeyEvent.KEYCODE_BACK)
            val inGame = eState.value == EmuState.RUNNING &&
                !WindowImpl.overlayVisible.value && !WindowImpl.showLibrary.value
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
                println("@@ANDROID_HOLDBACK@@ back_down source=0x${Integer.toHexString(event.source)} inGame=$inGame backBound=$backBoundToHotkey pref=${prefs.getBoolean("ui.holdBackToExit", true)}")
            if (!backBoundToHotkey && inGame && prefs.getBoolean("ui.holdBackToExit", true)) {
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                        backHoldRunnable?.let { backHoldHandler.removeCallbacks(it) }
                        val r = Runnable {
                            // Re-check state at fire time — the game may have been
                            // paused or an overlay opened during the hold.
                            if (eState.value == EmuState.RUNNING &&
                                !WindowImpl.overlayVisible.value &&
                                !WindowImpl.showLibrary.value
                            ) {
                                println("@@ANDROID_HOLDBACK@@ firing exitApp")
                                exitApp()
                            }
                            backHoldRunnable = null
                        }
                        backHoldRunnable = r
                        backHoldHandler.postDelayed(r, 700)
                    }
                    KeyEvent.ACTION_UP -> {
                        val shortPress = backHoldRunnable != null
                        backHoldRunnable?.let { backHoldHandler.removeCallbacks(it) }
                        backHoldRunnable = null
                        if (shortPress) {
                            com.armsx2.ui.emulation.EmulationMenuInputController.open()
                        }
                    }
                }
                return true
            }
        }
        // In a Namco gun game, the right stick click flips Always fire while playing (stage selects in
        // Dark Escape and Deadstorm Pirates need it off). Swallowed both ways so it never reaches the
        // pad. (From cAmSX3 by Psy3d.)
        if (com.armsx3.AutoFire.isInGameToggle(kc) && eState.value == EmuState.RUNNING &&
            !WindowImpl.overlayVisible.value && !WindowImpl.showLibrary.value
        ) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                com.armsx3.AutoFire.toggleInGame()?.let { on ->
                    hotkeyToast(com.armsx2.i18n.I18n.get(if (on) "arcade.autoFire.on" else "arcade.autoFire.off"))
                }
            }
            return true
        }
        // Pressure modifier (hold): while the bound button is down, pressure-capable
        // PS2 buttons report a soft press (see sendKeyAction / TouchControls). Consume
        // it so it's neither forwarded to the PS2 nor fired as a one-shot hotkey.
        // Single-button binding only (combos keep their normal hotkey behaviour).
        run {
            val pm = ControllerMappings.SysHotkey.PRESSURE_MOD
            if (ControllerMappings.matchesSingleHotkey(pm, kc)) {
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> com.armsx2.ui.touch.TouchControls.pressureModifierHeld.value = true
                    KeyEvent.ACTION_UP -> com.armsx2.ui.touch.TouchControls.pressureModifierHeld.value = false
                }
                // Apply the change to buttons ALREADY held, so easing on/off works mid-hold
                // instead of only for presses started after the modifier (the MGS2 case).
                com.armsx2.ui.touch.TouchControls.reapplyPressureToHeldButtons()
                return true
            }
        }
        // Controller search keyboard (library). While it's up it owns the pad —
        // directional input arrives via the motion path (fireNavMove, so the RP6 HAT
        // and the stick both work); here we take the face buttons: A presses the
        // highlighted key, X backspaces, B/Back closes. D-pad keys are handled too for
        // pads that report the D-pad as KEYCODE_DPAD_*. Placed before every other
        // frontend handler so nothing leaks to the grid behind it.
        if (com.armsx2.ui.home.LibraryKeyboard.visible.value) {
            // The phone's volume keys stay the system's, as they are with any modal up.
            if (isVolumeKey(kc)) return false
            // "Use system keyboard": a text field instead of the grid, in XMB mode too.
            if (com.armsx2.ui.home.LibraryKeyboard.useSystemIme.value) {
                return dispatchSystemImeKeyEvent(event)
            }
            // Typing in XMB mode's field, on the phone's keyboard (after a touch on the field) or a
            // real one: those keys are the field's. The pad keeps the key grid, and Back still closes.
            val keyboard = com.armsx2.ui.home.LibraryKeyboard
            if (keyboard.fieldShown.value && kc != KeyEvent.KEYCODE_BACK &&
                !event.isFromSource(InputDevice.SOURCE_GAMEPAD) &&
                !event.isFromSource(InputDevice.SOURCE_JOYSTICK) &&
                (keyboard.typing.value ||
                    (event.isPrintingKey && event.device?.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC))
            ) {
                keyboard.typing.value = true
                return super.dispatchKeyEvent(event)
            }
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (kc) {
                    KeyEvent.KEYCODE_DPAD_UP -> com.armsx2.ui.home.LibraryKeyboard.move(0, -1)
                    KeyEvent.KEYCODE_DPAD_DOWN -> com.armsx2.ui.home.LibraryKeyboard.move(0, 1)
                    KeyEvent.KEYCODE_DPAD_LEFT -> com.armsx2.ui.home.LibraryKeyboard.move(-1, 0)
                    KeyEvent.KEYCODE_DPAD_RIGHT -> com.armsx2.ui.home.LibraryKeyboard.move(1, 0)
                    KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER ->
                        if (event.repeatCount == 0) com.armsx2.ui.home.LibraryKeyboard.press()
                    KeyEvent.KEYCODE_BUTTON_X ->
                        if (event.repeatCount == 0) com.armsx2.ui.home.LibraryKeyboard.backspace()
                    KeyEvent.KEYCODE_BUTTON_Y ->
                        if (event.repeatCount == 0) com.armsx2.ui.home.LibraryKeyboard.pressKey(com.armsx2.ui.home.LibraryKeyboard.SPACE)
                    KeyEvent.KEYCODE_BUTTON_START ->
                        if (event.repeatCount == 0) com.armsx2.ui.home.LibraryKeyboard.pressKey(com.armsx2.ui.home.LibraryKeyboard.DONE)
                    KeyEvent.KEYCODE_BUTTON_SELECT ->
                        if (event.repeatCount == 0) com.armsx2.ui.home.LibraryKeyboard.pressKey(com.armsx2.ui.home.LibraryKeyboard.PASTE)
                    KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK ->
                        if (event.repeatCount == 0) com.armsx2.ui.home.LibraryKeyboard.close()
                }
            }
            return true
        }
        // Settings search, result-browse mode (reached once the on-screen keyboard is dismissed
        // with Done — the keyboard block above owns input while it's up). D-pad moves the result
        // selection, A jumps to the setting, Y re-opens the keyboard, B closes. Owns the pad so
        // nothing leaks to the settings screen behind.
        if (com.armsx2.ui.settingshub.SettingsSearch.visible.value) {
            if (isVolumeKey(kc)) return false // the system's, as with any modal up
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                when (kc) {
                    KeyEvent.KEYCODE_DPAD_UP -> com.armsx2.ui.settingshub.SettingsSearch.move(-1)
                    KeyEvent.KEYCODE_DPAD_DOWN -> com.armsx2.ui.settingshub.SettingsSearch.move(1)
                    KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER ->
                        com.armsx2.ui.settingshub.SettingsSearch.activate()
                    KeyEvent.KEYCODE_BUTTON_Y ->
                        com.armsx2.ui.settingshub.SettingsSearch.reopenKeyboard()
                    KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK ->
                        com.armsx2.ui.settingshub.SettingsSearch.close()
                }
            }
            return true
        }
        // Shader-parameter editor. Owns the pad while it's up, ahead of the pause menu it
        // was opened from — otherwise the menu behind keeps the input and the editor is
        // read-only (which is exactly what shipped in vc1150). Placed AFTER the keyboard
        // block above on purpose: naming a preset hands input to LibraryKeyboard, and it
        // must keep it until it closes.
        if (com.armsx2.ui.common.ShaderParamsEditor.visible) {
            // Except the phone's own volume keys, which are the system's with the editor up or
            // not: the swallow-everything below left the volume stuck while it was open.
            if (isVolumeKey(kc)) return false
            val editor = com.armsx2.ui.common.ShaderParamsEditor
            val down = event.action == KeyEvent.ACTION_DOWN
            when (kc) {
                // Repeats allowed on the adjust/move axes: holding a direction should walk
                // a 900-row list and sweep a 2000-step range, not step once per press.
                KeyEvent.KEYCODE_DPAD_UP -> { if (down) editor.move(0, -1); return true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { if (down) editor.move(0, 1); return true }
                KeyEvent.KEYCODE_DPAD_LEFT -> { if (down) editor.move(-1, 0); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { if (down) editor.move(1, 0); return true }
                KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (down && event.repeatCount == 0) editor.confirm()
                    return true
                }
                KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK -> {
                    if (down && event.repeatCount == 0) editor.back()
                    return true
                }
                // Swallow the rest: nothing behind this screen may act on a stray button.
                else -> return true
            }
        }
        // Memory-card dialog (opened from the library). Touch mode blocks Compose
        // D-pad focus, so it's driven by the manual nav model (same as the
        // settings tabs). Any direction steps the control list; A activates; B closes.
        if (com.armsx2.ui.MemoryCardManager.visible.value) {
            val nav = com.armsx2.ui.settings.SettingsControllerNav
            if (event.action == KeyEvent.ACTION_DOWN)
                android.util.Log.d("ARMSX2_MCNAV", "key kc=$kc (${KeyEvent.keyCodeToString(kc)}) repeat=${event.repeatCount}")
            when (kc) {
                KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK -> {
                    if (event.action == KeyEvent.ACTION_DOWN)
                        com.armsx2.ui.MemoryCardManager.visible.value = false
                    return true
                }
                KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
                        nav.confirm()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
                        nav.moveSpatial(0, -1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
                        nav.moveSpatial(0, 1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
                        nav.moveSpatial(-1, 0)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
                        nav.moveSpatial(1, 0)
                    return true
                }
                else -> return super.dispatchKeyEvent(event)
            }
        }
        if (WindowImpl.overlayVisible.value) {
            // Pause menu two-zone nav (EmulationMenuInputController): the left tab
            // column is walked with Up/Down (Right steps into the content pane); the
            // content pane's controls are SettingsControllerNav registry items that
            // move()/confirm() drive. L1/R1 cycle tabs from anywhere; Y jumps to the
            // Options tab; B backs out (content → tabs → resume). Edge-triggered.
            val emu = com.armsx2.ui.emulation.EmulationMenuInputController
            val down = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
            val handled = when (kc) {
                KeyEvent.KEYCODE_DPAD_LEFT -> { if (down) emu.move(-1, 0); true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { if (down) emu.move(1, 0); true }
                KeyEvent.KEYCODE_DPAD_UP -> { if (down) emu.move(0, -1); true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { if (down) emu.move(0, 1); true }
                KeyEvent.KEYCODE_BUTTON_L1 -> { if (down) emu.tab(-1); true }
                KeyEvent.KEYCODE_BUTTON_R1 -> { if (down) emu.tab(1); true }
                KeyEvent.KEYCODE_BUTTON_Y -> { if (down) emu.open(com.armsx2.ui.emulation.EmulationMenuTab.Options); true }
                KeyEvent.KEYCODE_BUTTON_A,
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> { if (down) emu.confirm(); true }
                KeyEvent.KEYCODE_BUTTON_B,
                KeyEvent.KEYCODE_BACK -> { if (down) emu.back(); true }
                else -> false
            }
            if (handled) return true
        }
        if (controllerDrivesFrontend()) {
            // Library COVER grid/list/shelf gets the dedicated data-driven spatial
            // model (HomeInputController). It must yield when something is layered
            // ON TOP of the library — the nav drawer, an in-game manager screen, or
            // the pause overlay — so those own the pad instead of the grid behind.
            // Likewise a modal that claims its own nav layer (ConfirmOverlay, the
            // install another app asked for): without this the grid kept the pad
            // behind the question, B opened the drawer and A started the game under it.
            if (!WindowImpl.overlayVisible.value &&
                WindowImpl.inGameScreen.value == null &&
                !com.armsx2.navigation.UiNavigator.drawerOpen.value &&
                com.armsx2.ui.settings.SettingsControllerNav.activeLayer.value == null &&
                com.armsx2.ui.home.HomeInputController.active()
            ) {
                // Square button (or the Menu hotkey) opens settings for the
                // highlighted cover.
                if (ControllerMappings.hotkeyFor(kc) == ControllerMappings.SysHotkey.MENU ||
                    kc == KeyEvent.KEYCODE_BUTTON_X
                ) {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
                        com.armsx2.ui.home.HomeInputController.openSelectedSettings()
                    return true
                }
                // Y (Triangle) opens the highlighted game's long-press menu, the controller
                // equivalent of long-press. It used to be swallowed here and do nothing: the
                // library search it once opened (#267) is reached from the Search row instead.
                if (kc == KeyEvent.KEYCODE_BUTTON_Y) {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
                        com.armsx2.ui.home.HomeInputController.openSelectedMenu()
                    return true
                }
                // Shoulder buttons drive the touch-only toolbar toggles so the
                // whole library is controller-reachable: R1 cycles the view mode
                // (Grid → List → Shelf — "all 3 modes"), L1 cycles the sort order.
                if (kc == KeyEvent.KEYCODE_BUTTON_R1) {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
                        com.armsx2.ui.home.HomeInputController.cycleLayout()
                    return true
                }
                if (kc == KeyEvent.KEYCODE_BUTTON_L1) {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
                        com.armsx2.ui.home.HomeInputController.cycleSort()
                    return true
                }
                val handled = when (kc) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> event.action != KeyEvent.ACTION_DOWN || run {
                        if (event.repeatCount == 0) {
                            val now = SystemClock.uptimeMillis()
                            if (!shouldSuppressUiNav(kc, fromAxis = false, now)) {
                                recordUiNav(kc, fromAxis = false)
                                com.armsx2.ui.home.HomeInputController.move(-1, 0)
                            }
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> event.action != KeyEvent.ACTION_DOWN || run {
                        if (event.repeatCount == 0) {
                            val now = SystemClock.uptimeMillis()
                            if (!shouldSuppressUiNav(kc, fromAxis = false, now)) {
                                recordUiNav(kc, fromAxis = false)
                                com.armsx2.ui.home.HomeInputController.move(1, 0)
                            }
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> event.action != KeyEvent.ACTION_DOWN || run {
                        if (event.repeatCount == 0) {
                            val now = SystemClock.uptimeMillis()
                            if (!shouldSuppressUiNav(kc, fromAxis = false, now)) {
                                recordUiNav(kc, fromAxis = false)
                                com.armsx2.ui.home.HomeInputController.move(0, -1)
                            }
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> event.action != KeyEvent.ACTION_DOWN || run {
                        if (event.repeatCount == 0) {
                            val now = SystemClock.uptimeMillis()
                            if (!shouldSuppressUiNav(kc, fromAxis = false, now)) {
                                recordUiNav(kc, fromAxis = false)
                                com.armsx2.ui.home.HomeInputController.move(0, 1)
                            }
                        }
                        true
                    }
                    KeyEvent.KEYCODE_BUTTON_A,
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER -> event.action != KeyEvent.ACTION_DOWN ||
                        com.armsx2.ui.home.HomeInputController.confirm()
                    KeyEvent.KEYCODE_BUTTON_B,
                    KeyEvent.KEYCODE_BACK -> event.action != KeyEvent.ACTION_DOWN ||
                        com.armsx2.ui.home.HomeInputController.back()
                    else -> false
                }
                if (handled) return true
            }
            // Everything else layered over/instead of the game — the nav drawer,
            // an in-game manager/Save-Load/settings screen, a library sub-screen,
            // and every root manager/settings screen — is driven through the manual
            // SettingsControllerNav REGISTRY, the exact model the memory-card dialog
            // and the settings rows already use. Compose's own focus system is NOT
            // usable here: the game view is an embedded SurfaceView, so the Compose
            // tree never reliably holds Android focus and synthetic D-pad keys go
            // nowhere. Instead every navigable control on these screens registers
            // itself via Modifier.controllerFocusable(id, onConfirm, onLeft, onRight)
            // (position tracked by onGloballyPositioned), and here we step the
            // registry directly: Up/Down move between rows, Left/Right adjust the
            // focused control's value (falling back to horizontal move when it has
            // no adjust action, e.g. the memcard's Slot 1 / Slot 2), A confirms, B
            // dismisses the topmost surface.
            val nav = com.armsx2.ui.settings.SettingsControllerNav
            when (kc) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) nav.moveSpatial(0, -1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) nav.moveSpatial(0, 1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        if (!nav.adjust(-1)) nav.moveSpatial(-1, 0)
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        if (!nav.adjust(1)) nav.moveSpatial(1, 0)
                    }
                    return true
                }
                KeyEvent.KEYCODE_BUTTON_A,
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) nav.confirm()
                    return true
                }
                KeyEvent.KEYCODE_BUTTON_B,
                KeyEvent.KEYCODE_BACK -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) handleFrontendBack()
                    return true
                }
                // Triangle: the selected control's second action, where it has one
                KeyEvent.KEYCODE_BUTTON_Y -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && nav.secondary()) return true
                }
                // L1, R1 and Square, for an XMB panel with a use for them (the music and video players)
                KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_BUTTON_X -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
                        com.armsx2.ui.xmb.XmbPanelKeys.press(kc)
                    ) return true
                }
            }
        }
        // Runtime: bound system hotkeys. Caught here so back-button bindings work
        // (and aren't eaten by the back handler).
        if (eState.value == EmuState.RUNNING && !controllerDrivesFrontend()) {
            val down = event.action == KeyEvent.ACTION_DOWN
            // Combo-aware: on key-up the main key is already out of heldKeys, so
            // re-add it for the match (FAST_FORWARD needs to recognise its own
            // release). heldKeys still carries the modifier either way.
            val matchKeys = if (down) heldKeys else heldKeys + kc
            val hotkey = ControllerMappings.matchHotkey(kc, matchKeys)
            // One press, one action. Android repeats a held button's press many times a second, and
            // Screenshot, the save slot, the resolution and others acted on every repeat.
            if (hotkey != null && hotkey != ControllerMappings.SysHotkey.PRESSURE_MOD &&
                down && event.repeatCount > 0
            ) return true
            when (hotkey) {
                // Pressure modifier is a hold, handled (and consumed) earlier in
                // dispatchKeyEvent; it never reaches this one-shot action switch.
                ControllerMappings.SysHotkey.PRESSURE_MOD -> {}
                ControllerMappings.SysHotkey.MENU -> {
                    if (down) InGameOverlay.toggle()
                    return true
                }
                ControllerMappings.SysHotkey.SCREENSHOT -> {
                    if (down) com.armsx2.Screenshots.capture(applicationContext)
                    return true
                }
                ControllerMappings.SysHotkey.SAVE_STATE -> {
                    if (down) {
                        val slot = currentSaveSlot.value
                        kotlin.concurrent.thread { runCatching { NativeApp.saveStateToSlot(slot) } }
                    }
                    return true
                }
                ControllerMappings.SysHotkey.LOAD_STATE -> {
                    if (down) {
                        val slot = currentSaveSlot.value
                        kotlin.concurrent.thread {
                            if (!runCatching { NativeApp.loadStateFromSlot(slot) }.getOrDefault(false)) {
                                reportUnreadableState(slot)
                            }
                        }
                    }
                    return true
                }
                ControllerMappings.SysHotkey.CYCLE_SLOT -> {
                    if (down) cycleSaveSlot()
                    return true
                }
                // TEXTURE_DUMP hotkey removed: PCSX2 texture dumping.
                ControllerMappings.SysHotkey.TOGGLE_OSD -> {
                    if (down && event.repeatCount == 0) hotkeyToast(InGameOverlay.cycleOsd())
                    return true
                }
                ControllerMappings.SysHotkey.GYRO_TOGGLE -> {
                    if (down && event.repeatCount == 0) toggleGyro()
                    return true
                }
                ControllerMappings.SysHotkey.PRESSURE_MOD_TOGGLE -> {
                    if (down && event.repeatCount == 0) togglePressureModifier()
                    return true
                }
                ControllerMappings.SysHotkey.TURBO_TOGGLE -> {
                    if (down && event.repeatCount == 0) toggleTurbo()
                    return true
                }
                ControllerMappings.SysHotkey.GYRO_RECENTER -> {
                    if (down && event.repeatCount == 0) recenterGyro()
                    return true
                }
                ControllerMappings.SysHotkey.TOGGLE_KEYBOARD -> {
                    if (down && event.repeatCount == 0) toggleSoftKeyboard()
                    return true
                }
                ControllerMappings.SysHotkey.GYRO_HOLD -> {
                    // "Only while aiming": gyro is live only while the button is held.
                    // Same shape as the FAST_FORWARD hold — act on both edges, ignore
                    // auto-repeat. No toast: it would fire on every aim.
                    if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) {
                        if (event.repeatCount == 0) gyroActive.value = down
                    }
                    return true
                }
                ControllerMappings.SysHotkey.FAST_FORWARD,
                ControllerMappings.SysHotkey.FAST_FORWARD_TOGGLE,
                ControllerMappings.SysHotkey.SLOW_DOWN -> {
                    // Unsupported on this core (SysHotkey.supported = false), so these do
                    // nothing at all. Still swallowed rather than passed along: a binding left
                    // over from an older build must not reach the game as a stray button press.
                    return true
                }
                ControllerMappings.SysHotkey.RES_UP -> {
                    if (down) stepResolution(1)
                    return true
                }
                ControllerMappings.SysHotkey.RES_DOWN -> {
                    if (down) stepResolution(-1)
                    return true
                }
                // ACHIEVEMENTS hotkey removed: no PS3 RetroAchievements.
                ControllerMappings.SysHotkey.CLOSE_GAME -> {
                    if (down) askHotkey(HotkeyQuestion.CLOSE)
                    return true
                }
                ControllerMappings.SysHotkey.QUIT_APP -> {
                    if (down) askHotkey(HotkeyQuestion.QUIT)
                    return true
                }
                ControllerMappings.SysHotkey.CLOSE_GAME_NOW -> {
                    if (down) closeGame()
                    return true
                }
                ControllerMappings.SysHotkey.QUIT_APP_NOW -> {
                    if (down) exitApp()
                    return true
                }
                ControllerMappings.SysHotkey.SAVE_AND_EXIT -> {
                    // Write an autosave state, THEN close the game — the frontend "exit"
                    // case (Cocoon/ES-DE) that returns to the launcher without losing
                    // progress. closeGame() applies the exit-to-launcher opt-in.
                    if (down) closeGame(saveAutosave = true)
                    return true
                }
                ControllerMappings.SysHotkey.RESET_GAME -> {
                    if (down) askHotkey(HotkeyQuestion.RESTART)
                    return true
                }
                null -> {}
            }
        }
        // Gameplay buttons take the shortest path after every higher-priority
        // frontend/capture/hotkey owner has declined them. This avoids routing
        // ABXY through View -> Compose -> onKeyEvent before the JNI pad write.
        if (dispatchGameplayKey(event)) return true
        return super.dispatchKeyEvent(event)
    }

    /** Buttons of a pad delivered over USB whose press reached the pad with a pressure, keyed
     *  (deviceId << 32 | keyCode), and the (port, target) it went to: a pressure change while the
     *  button stays held is sent as the same press again (updateUsbButtonPressure). Main thread. */
    private val usbPressureTargets = HashMap<Long, Pair<Int, Int>>()

    /**
     * A DualShock 3 button's pressure changed while it stays held: the press is sent again with the
     * new pressure. Continuous pressure has no key edge, so it never fires a hotkey, macro, turbo or
     * menu action, only a plain gameplay press that is still mapped where it went.
     */
    fun updateUsbButtonPressure(deviceId: Int, keyCode: Int) {
        if (eState.value != EmuState.RUNNING || controllerDrivesFrontend()) return
        val key = (deviceId.toLong() shl 32) or (keyCode.toLong() and 0xffffffffL)
        val (port, target) = usbPressureTargets[key] ?: return
        if (com.armsx2.input.PadRouter.portForDevice(deviceId) != port ||
            ControllerMappings.targetForPhysical(keyCode, port) != target ||
            ControllerMappings.isTurboTarget(target, port) ||
            com.armsx2.ui.touch.TouchControls.macroForPhysicalCode(keyCode) != null
        ) return
        val pressure = com.armsx2.input.UsbPadInput.pressureFor(deviceId, keyCode) ?: return
        sendKeyAction(KeyEventType.KeyDown, target, port, pressure = pressure)
    }

    /** A pad delivered over USB went away: let go of the stick and D-pad state on its port too, as
     *  its key releases may have come while a menu had the controller. */
    fun releaseUsbPadInput(deviceId: Int) {
        val port = com.armsx2.input.PadRouter.portForDevice(deviceId)
        usbPressureTargets.keys.removeAll { (it shr 32).toInt() == deviceId }
        if (port !in analogPrevSent.indices) return
        analogPrevSent[port].keys.toList().forEach { NativeApp.setPadButtonForPort(port, it, 0, false) }
        analogPrevSent[port].clear()
        dpadOwnHeld[port].forEach { NativeApp.setPadButtonForPort(port, it, 0, false) }
        dpadOwnHeld[port].clear()
    }

    /** Route one gameplay key edge directly from Activity dispatch to the native pad. */
    private fun dispatchGameplayKey(event: KeyEvent): Boolean {
        if (eState.value != EmuState.RUNNING || controllerDrivesFrontend()) return false
        val type = when (event.action) {
            KeyEvent.ACTION_DOWN -> KeyEventType.KeyDown
            KeyEvent.ACTION_UP -> KeyEventType.KeyUp
            else -> return false
        }
        val physicalCode = event.keyCode
        // Every edge ends the pressure updates of the press before it (updateUsbButtonPressure).
        val usbKey = (event.deviceId.toLong() shl 32) or (physicalCode.toLong() and 0xffffffffL)
        usbPressureTargets.remove(usbKey)
        if (physicalCode == KeyEvent.KEYCODE_UNKNOWN) return false

        // A trigger that reports BOTH ways gets written by both paths, and they fight.
        //
        // Retroid pads have an L2/R2 mode called "both": the trigger sends KEYCODE_BUTTON_L2/R2
        // AND an analog axis. sendTrigger already writes the button from the axis, so letting
        // the key through as well gives one physical squeeze two independent writers on the
        // same pad button -- which lands as a delayed or doubled press, and made long jumps in
        // the Ratchet games (hold R2) unreliable.
        //
        // sendTrigger has the opposite guard already: a pad with no trigger axis at all leaves
        // "the key path in sole charge". This is that guard's mirror, and the two together mean
        // exactly one writer owns a trigger on every pad -- axis where there is an axis, key
        // where there is not.
        //
        // Deliberately keyed on the PHYSICAL code before remapping: what decides ownership is
        // how the hardware reports the trigger, not what the user bound it to.
        //
        // "Where there is an axis" means an axis that has moved, not one the pad merely lists: see
        // liveTriggerAxes. A listed axis that never moves leaves these keys in charge.
        if (physicalCode == KeyEvent.KEYCODE_BUTTON_L2 || physicalCode == KeyEvent.KEYCODE_BUTTON_R2)
        {
            if (triggerAxisLive(event.deviceId, physicalCode == KeyEvent.KEYCODE_BUTTON_L2))
            {
                return true
            }
        }

        // Local co-op routing and macro precedence exactly match the old Compose
        // onKeyEvent path; only the dispatch layer has changed.
        val port = com.armsx2.input.PadRouter.portForDevice(event.deviceId)
        val fromController = !isVolumeKey(physicalCode)
        com.armsx2.ui.touch.TouchControls.macroForPhysicalCode(physicalCode)?.let { macro ->
            com.armsx2.ui.touch.TouchControls.fireMacro(
                macro, "pad$port", type == KeyEventType.KeyDown,
            ) { code, pressed ->
                sendKeyAction(
                    if (pressed) KeyEventType.KeyDown else KeyEventType.KeyUp,
                    code, port, fromController,
                )
            }
            return true
        }

        val target = ControllerMappings.targetForPhysical(physicalCode, port) ?: return false
        if (ControllerMappings.isTurboTarget(target, port)) {
            handleTurbo(physicalCode, type, target, port)
        } else {
            // A DualShock 3 on USB: the press carries how hard the button is pressed.
            val pressure = com.armsx2.input.UsbPadInput.pressureFor(event.deviceId, physicalCode)
            if (pressure != null && type == KeyEventType.KeyDown) usbPressureTargets[usbKey] = port to target
            sendKeyAction(type, target, port, fromController, pressure)
        }
        return true
    }

    /** The phone's own volume keys. Bindable as buttons, but not a controller. */
    private fun isVolumeKey(code: Int): Boolean =
        code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN ||
            code == KeyEvent.KEYCODE_VOLUME_MUTE

    /** #254: forward a hardware keyboard KeyEvent to the emulated USB keyboard.
     *  Returns true (event consumed) only when the game runs with the USB
     *  keyboard attached, the event comes from a real keyboard, no menu/overlay
     *  or binding capture is active, and the native side accepted the key (i.e.
     *  it mapped to a HID usage). Otherwise returns false so the event keeps
     *  flowing to the normal pad / hotkey / nav handling. */
    private fun forwardKeyToUsbKeyboard(event: KeyEvent, kc: Int): Boolean {
        if (!usbKeyboardActive) return false
        if (eState.value != EmuState.RUNNING) return false
        // Don't steal keys the frontend/menus need for navigation, or while
        // (re)binding a pad button / hotkey.
        if (controllerDrivesFrontend()) return false
        if (com.armsx2.ui.MemoryCardManager.visible.value) return false
        if (ControllerMappings.padCapturing.value ||
            ControllerMappings.captureHotkey.value != null) return false
        // Must be a real keyboard key. SOURCE_KEYBOARD is set for hardware/BT
        // keyboards; gamepad buttons (SOURCE_GAMEPAD) share some keyCodes (the
        // D-pad arrows) so require the keyboard source and reject anything that
        // also claims to be a gamepad/joystick, keeping pad input on its own path.
        if (!event.isFromSource(InputDevice.SOURCE_KEYBOARD)) return false
        if (event.isFromSource(InputDevice.SOURCE_GAMEPAD) ||
            event.isFromSource(InputDevice.SOURCE_JOYSTICK)) return false
        if (kc == KeyEvent.KEYCODE_UNKNOWN) return false
        // Never divert the system Back/Home keys into the emulated keyboard —
        // the user still needs Back to open the overlay / leave the game.
        if (kc == KeyEvent.KEYCODE_BACK || kc == KeyEvent.KEYCODE_HOME) return false
        val pressed = when (event.action) {
            KeyEvent.ACTION_DOWN -> true
            KeyEvent.ACTION_UP -> false
            else -> return false // MULTIPLE etc. — ignore
        }
        return runCatching {
            NativeApp.usbKeyboardKey(0, kc, event.unicodeChar, pressed)
        }.getOrDefault(false)
    }

    /** Cycle the active quick save/load slot 0→9→0 with a brief on-screen note. */
    /** The limiter mode that fast-forward should fall back to when it ends:
     *  Nominal (0) when the frame limiter is on, Unlimited (3) when the user has
     *  turned it off. Mirrors the frame-limit toggle so the two stay in sync. */
    private fun baseLimiterMode(): Int =
        if (InGameOverlay.frameLimitOn.value) 0 else 3

    /** Toggle locked fast-forward (Turbo) on/off — shared by the FAST_FORWARD_TOGGLE
     *  hotkey and the on-screen fast-forward touch button (FastForwardWidget). Restores
     *  the user's base limiter mode when turning off so it stays in sync with the
     *  frame-limit toggle. */
    /** Flip the runtime gyro enable (issue #337). Shared by the GYRO_TOGGLE hotkey and the
     *  edge-triggered (stick/combo) path. Only silences the sensor for this session — the
     *  user's Gyro Mode setting is untouched, so re-enabling restores their configured mode. */
    private fun toggleGyro() {
        val on = !gyroActive.value
        gyroActive.value = on
        hotkeyToast(if (on) "Gyro ON" else "Gyro OFF")
    }

    /** The PRESSURE_MOD_TOGGLE hotkey (ARMSX2 #304): flips the soft-press modifier and leaves it,
     *  applied to buttons already held just as the hold binding does. */
    private fun togglePressureModifier() {
        val on = !com.armsx2.ui.touch.TouchControls.pressureModifierHeld.value
        com.armsx2.ui.touch.TouchControls.pressureModifierHeld.value = on
        com.armsx2.ui.touch.TouchControls.reapplyPressureToHeldButtons()
        hotkeyToast(if (on) "Pressure modifier ON" else "Pressure modifier OFF")
    }

    /** The TURBO_TOGGLE hotkey: Turbo off or on for every button marked with it. */
    private fun toggleTurbo() {
        if (!ControllerMappings.hasTurboButtons()) {
            hotkeyToast(com.armsx2.i18n.I18n.get("hotkeys.turbo.none"))
            return
        }
        val on = !ControllerMappings.turboEnabled
        ControllerMappings.turboEnabled = on
        if (!on) {
            // Buttons firing right now become plain held presses until they are let go.
            turboRunnables.keys.toList().forEach { key ->
                turboRunnables.remove(key)?.let { turboHandler.removeCallbacks(it) }
                turboPressed.remove(key)
                val port = (key shr 32).toInt()
                val physicalCode = key.toInt()
                ControllerMappings.targetForPhysical(physicalCode, port)?.let { target ->
                    sendKeyAction(KeyEventType.KeyDown, target, port, !isVolumeKey(physicalCode))
                }
            }
        }
        hotkeyToast(com.armsx2.i18n.I18n.get(if (on) "hotkeys.turbo.on" else "hotkeys.turbo.off"))
    }

    /** Re-zero the motion neutral. Routed through [gyroRecenterHook] because the sensor
     *  instance is owned by the touch overlay composable, not the runtime. No-op (with a
     *  toast either way) when no gyro session is live, so the binding never feels dead. */
    private fun recenterGyro() {
        val hook = gyroRecenterHook
        if (hook == null) {
            hotkeyToast("Motion not active")
            return
        }
        hook()
        hotkeyToast("Motion recentered")
    }

    /** No-op. Speed control is a PCSX2 feature: NativeApp.speedhackLimitermode is an
     *  Unsupported shim on this core, so every one of these only ever flipped a flag and
     *  showed a toast that lied. Worse, it latched -- a tester reported fast-forward
     *  "turning on and never turning off", which is exactly a toggle whose ON state nothing
     *  can act on and nothing clears. Left as an empty function rather than deleted because
     *  the touch overlay, the second screen and the pause menu all call it. */
    fun toggleFastForward() = Unit

    /** Toggle slow motion (native LimiterModeType::Slomo, ~50% speed). BLOCKED in
     *  RetroAchievements hardcore — slow-mo is a banned advantage there (matching
     *  desktop PCSX2's hardcore restrictions); shows a notice instead of engaging. */
    /** No-op, for the same reason as [toggleFastForward]. */
    fun toggleSlowDown() = Unit

    // Hotkey pop-up toasts (Fast-Forward, etc.). Android Toasts QUEUE, so toggling a
    // hotkey rapidly stacks a long backlog that blocks the screen — cancel the previous
    // one before showing the next so only the latest shows. Honors "ui.hotkeyToasts"
    // (default on) so they can be silenced entirely.
    private var lastHotkeyToast: android.widget.Toast? = null
    private fun hotkeyToast(text: String) {
        if (!prefs.getBoolean("ui.hotkeyToasts", true)) return
        lastHotkeyToast?.cancel()
        lastHotkeyToast = android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_SHORT)
            .also { it.show() }
    }

    /** Quick save / load to the active slot — shared by the SAVE_STATE/LOAD_STATE
     *  hotkeys and the on-screen Save/Load State touch buttons. Runs off the UI thread. */
    /**
     * RetroAchievements hardcore forbids save states — enforced HERE so every entry point is
     * covered at once.
     *
     * The slot picker checked it, but these direct quick-save/load helpers did not, so anything
     * bypassing the picker (the second-display panel, the on-screen state buttons, the hotkeys)
     * could still load a state in hardcore — precisely the cheat the mode exists to prevent.
     */
    private fun blockedByHardcore(): Boolean {
        val hardcore = runCatching { NativeApp.isHardcoreMode() }.getOrDefault(false)
        if (hardcore) {
            runOnUiThread {
                com.armsx2.ui.WelcomeBanner.show(com.armsx2.i18n.I18n.get("savestate.error.hardcore"))
            }
        }
        return hardcore
    }

    fun saveState() {
        if (blockedByHardcore()) return
        val slot = currentSaveSlot.value
        kotlin.concurrent.thread { runCatching { NativeApp.saveStateToSlot(slot) } }
    }

    // A refused load says nothing on the hotkey and quick-load paths. When the slot holds a
    // state in a format this build cannot read, which after a savestate format change is every
    // state made before it, say so rather than leave the press looking ignored.
    private fun reportUnreadableState(slot: Int) {
        if (NativeApp.hasStateInSlot(slot) && !NativeApp.isStateSlotReadable(slot)) {
            runOnUiThread {
                android.widget.Toast.makeText(
                    this,
                    com.armsx2.i18n.I18n.get("savestate.error.incompatible"),
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    fun loadState(onLoaded: (() -> Unit)? = null) {
        if (blockedByHardcore()) return
        val slot = currentSaveSlot.value
        kotlin.concurrent.thread {
            if (!runCatching { NativeApp.loadStateFromSlot(slot) }.getOrDefault(false)) {
                reportUnreadableState(slot)
            }
            // Resume/dismiss only AFTER the load lands. The caller used to resume
            // immediately, which raced the async load (the menu resumed the VM before
            // the state was restored) — that's why "Load" appeared to do nothing.
            onLoaded?.let { cb -> android.os.Handler(android.os.Looper.getMainLooper()).post(cb) }
        }
    }

    private fun cycleSaveSlot() {
        val next = (currentSaveSlot.value + 1) % 10
        currentSaveSlot.value = next
        android.widget.Toast.makeText(this, "Save slot $next", android.widget.Toast.LENGTH_SHORT).show()
    }

    /** Step the internal resolution up/down ([com.armsx2.config.ResolutionSteps]), apply live, and
     *  persist to the running game's tier — per-game when it has a serial — so it
     *  survives a reboot without bleeding into other titles. */
    private fun stepResolution(dir: Int) {
        val nf = com.armsx2.config.ResolutionSteps.next(upscale.value, dir)
        upscale.value = nf
        runCatching { NativeApp.renderUpscalemultiplier(nf) }
        runCatching {
            val serial = currentGame.value?.serial?.takeIf { it.isNotBlank() }
            val resolved = com.armsx2.config.ConfigStore.resolveForGame(serial)
            com.armsx2.config.ConfigStore.save(
                if (serial != null) com.armsx2.config.SettingsScope.Game
                else com.armsx2.config.SettingsScope.Global,
                serial,
                resolved.copy(upscaleFloat = nf),
            )
        }
        android.widget.Toast.makeText(
            this,
            com.armsx2.i18n.I18n.get("renderer.upscale.label") + ": " + com.armsx2.config.ResolutionSteps.label(nf),
            android.widget.Toast.LENGTH_SHORT,
        ).show()
    }

    // Corrects the Samsung QHD on-screen-touch offset before the event is dispatched (a strict no-op
    // on every other device — see maybeCorrectTouchScale). ALWAYS returns super, so it can never
    // block or consume a tap.
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        com.armsx2.ui.common.PadInput.onTouch(ev)
        if (com.armsx2.ui.home.LibraryScreensaver.onTouch(ev)) return true
        maybeCorrectTouchScale(ev)
        return com.armsx2.input.FingerSpacing.dispatch(ev) { super.dispatchTouchEvent(it) }
    }

    // Empirically-learned touch-coordinate extent (largest x/y ever delivered), plus the last window
    // size so a stale extent is dropped on resize. Drives maybeCorrectTouchScale — see there.
    private var touchPeakX = 0f
    private var touchPeakY = 0f
    private var lastDecorW = 0
    private var lastDecorH = 0

    // How far touches had reached when one first left the window, per window size (-1 = not
    // yet). The one question a tester's log could not answer is what opened the gate.
    private var escapePeakX = -1
    private var escapePeakY = -1

    // What logTouchScaleOnce last reported. It runs on every touch event, so it compares these
    // before building anything: formatting the line to find it unchanged cost a string on every
    // event of every session.
    private var loggedDecorW = -1
    private var loggedDecorH = -1
    private var loggedReported: Pair<Float, Float>? = null
    private var loggedEscaped = false
    private var loggedSx = Float.NaN
    private var loggedSy = Float.NaN

    /** So a tester can settle this in one log line instead of describing what they feel.
     *
     *  [sx]/[sy] are what is ACTUALLY applied, so a pasted log line says whether the correction
     *  engaged rather than only what it would be worth. Those differ by design: the scale is
     *  known from the digitizer immediately, but nothing is applied until a touch proves the OS
     *  is not already mapping input into the window. [reported] is the digitizer as the device
     *  published it and [digitizer] as it was used, turned to the display when they differ. */
    private fun logTouchScaleOnce(
        decorW: Int,
        decorH: Int,
        reported: Pair<Float, Float>?,
        digitizer: Pair<Float, Float>?,
        escaped: Boolean,
        sx: Float,
        sy: Float,
    ) {
        if (decorW == loggedDecorW && decorH == loggedDecorH && reported == loggedReported &&
            escaped == loggedEscaped && sx == loggedSx && sy == loggedSy) return
        loggedDecorW = decorW; loggedDecorH = decorH; loggedReported = reported
        loggedEscaped = escaped; loggedSx = sx; loggedSy = sy

        fun size(p: Pair<Float, Float>) = "${p.first.toInt()}x${p.second.toInt()}"
        val line = buildString {
            append("window=${decorW}x$decorH digitizer=")
            append(reported?.let(::size) ?: "unavailable")
            if (digitizer != null && digitizer != reported) append(" (turned to ${size(digitizer)})")
            append(" escaped=$escaped")
            if (escaped) append(" reaching $escapePeakX,$escapePeakY")
            append(" applied=%.4f,%.4f".format(sx, sy))
        }
        android.util.Log.i("ARMSX3-Touch", line)
        // And into the emulator's log, which is the file testers send. logcat alone is why
        // this diagnostic has never appeared in a single report about #132.
        runCatching { com.armsx3.core.ARMSX3.instance.logAndroid("touch scale: $line") }
    }

    /** Un-scaled physical display size in the current rotation. Only a SEED for the touch-space
     *  estimate below, never trusted alone: Samsung's QHD game-downscale reports this DOWNSCALED too
     *  (observed 1080 at QHD+), so the observed touch extent is the ground truth. */
    @Suppress("DEPRECATION")
    private fun realPanelMetrics(): android.util.DisplayMetrics? = runCatching {
        val dm = android.util.DisplayMetrics()
        val disp = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R)
            display else windowManager.defaultDisplay
        disp?.getRealMetrics(dm)
        dm.takeIf { it.widthPixels > 0 && it.heightPixels > 0 }
    }.getOrNull()

    /**
     * The digitizer's own extent, straight off the input device, or null.
     *
     * This is the one size in Android that is not derived from the window. A vendor "high
     * resolution mode" downscales the DISPLAY the app is laid out in; the touchscreen keeps
     * reporting in its physical space, and its InputDevice motion ranges describe that space.
     * Every display API (decorView, maximumWindowMetrics, getRealMetrics) reports the
     * downscaled size and so cannot see the discrepancy at all.
     *
     * Null when the device does not publish ranges, or publishes ones that are not a plausible
     * screen, in which case the learned fallback below takes over.
     */
    private fun digitizerExtent(ev: MotionEvent): Pair<Float, Float>? = runCatching {
        val device = ev.device ?: return null
        val rx = device.getMotionRange(MotionEvent.AXIS_X, ev.source) ?: return null
        val ry = device.getMotionRange(MotionEvent.AXIS_Y, ev.source) ?: return null
        // Inclusive range: a 1920-wide digitizer reports 0..1919, so the count is max-min+1.
        // Without this the Odin read 1919x1079 against a 1920x1080 window and computed a scale
        // of 1.0005, which is harmless here only because it clamps, and would be quietly wrong
        // by a pixel on a device that does need correcting.
        val w = rx.max - rx.min + 1f
        val h = ry.max - ry.min + 1f
        if (w < 1f || h < 1f) return null
        w to h
    }.getOrNull()

    /**
     * [digitizer] turned to the display's current orientation.
     *
     * Android 13 publishes a touchscreen's motion ranges in the panel's own unrotated space
     * ("InputReader works in the un-rotated display coordinate space", TouchInputMapper), while
     * Android 14 onwards publishes them rotated to the display. A handheld built around a
     * portrait panel and held in landscape therefore reads 1080x1920 on 13 against a 1920x1080
     * window. The Odin 3 is on 15 and reads 1920x1080, which is why it could never show this.
     *
     * Taken as it came, that pairs the window's height with the panel's LONG side: a vertical
     * scale of 0.5625, and the horizontal 1.78 hidden by the clamp. Once the gate opened, every
     * touch landed at 56% of its height, so menus picked the row a couple above the finger and
     * the bottom 44% of the screen could not be touched at all (Odin 2 Mini on Android 13,
     * reported on ARMSX3 #132).
     *
     * A touchscreen covers the display it belongs to, so when one is landscape and the other
     * portrait the ranges are the unrotated ones, and turning them is the whole fix. Checked
     * against the display rather than the window, since a split-screen window can be portrait
     * on a landscape display; the display is only asked when the window already disagrees.
     */
    private fun orientedToDisplay(digitizer: Pair<Float, Float>, decorW: Int, decorH: Int): Pair<Float, Float> {
        if (digitizer.first == digitizer.second) return digitizer
        val digitizerLandscape = digitizer.first > digitizer.second
        if (digitizerLandscape == decorW > decorH) return digitizer
        val real = realPanelMetrics() ?: return digitizer.second to digitizer.first
        if (real.widthPixels == real.heightPixels) return digitizer
        return if (digitizerLandscape != real.widthPixels > real.heightPixels) digitizer.second to digitizer.first
        else digitizer
    }

    /**
     * Correct the touch offset on devices whose "high resolution mode" downscales the app.
     *
     * Reported on Samsung QHD+ (S24 Ultra, ≈1.33 scale) and on Honor's 1.5K mode (Magic6,
     * 2800x1264 vs a 2450x1106 window, ≈1.14). The window is laid out in the downscaled space
     * while the digitizer still delivers touch in the physical one, so on-screen controls sit
     * up-and-left of where the finger must press, the error growing with distance from the
     * origin. Standard resolution is a consistent single space and is unaffected.
     *
     * The digitizer's own extent is the ground truth, so the scale is exact from the first
     * event and needs no learning. Where the device publishes no usable ranges, fall back to
     * the old behaviour of learning the extent from where fingers actually reach.
     *
     * ## Why the learned version was not enough
     *
     * It engaged only once a touch had escaped the WINDOW, with the two axes gated
     * independently. At 33% that happens readily. At 14% almost nothing escapes: a control at
     * 80% across a 2450-wide window reports about 2200, which is offset by 275px and still
     * inside. So the gate never fired on that axis.
     *
     * That is why multi-touch failed while single touch looked fine, which is ARMSX3 #132.
     * Holding the left stick keeps x small and drives y large, so the y gate fires and the x
     * gate does not; the second finger then taps a face button whose x is never corrected. A
     * lone tap appears to work because it updates the peak on its own event before the scale
     * is computed, which a held finger prevents.
     *
     * Self-gating either way: on a device with no downscale the digitizer and the window
     * describe the same space, the scale is 1 and nothing is touched. That holds only once the
     * digitizer is turned to the display (see [orientedToDisplay]); Android 13 publishes it
     * unrotated, and on a portrait panel held in landscape the two spaces did not match.
     */
    private fun maybeCorrectTouchScale(ev: MotionEvent) {
        runCatching {
            val decorW = window.decorView.width
            val decorH = window.decorView.height
            if (decorW <= 0 || decorH <= 0) return
            val slop = 8f
            // Drop the learned extent when the window size changes (rotation, or Samsung's game-mode
            // resolution switch), so a stale peak from a previous mode can't mis-scale the new one.
            if (decorW != lastDecorW || decorH != lastDecorH) {
                touchPeakX = 0f; touchPeakY = 0f
                lastDecorW = decorW; lastDecorH = decorH
                escapePeakX = -1; escapePeakY = -1
            }
            // Grow the observed extent from THIS event's pointers (raw, before any correction),
            // capped at 2x the window so one spurious out-of-range sample can't over-shrink touch.
            val capX = decorW * 2f
            val capY = decorH * 2f
            for (i in 0 until ev.pointerCount) {
                if (ev.getX(i) > touchPeakX) touchPeakX = minOf(ev.getX(i), capX)
                if (ev.getY(i) > touchPeakY) touchPeakY = minOf(ev.getY(i), capY)
            }
            val reported = digitizerExtent(ev)
            val digitizer = reported?.let { orientedToDisplay(it, decorW, decorH) }

            // THE GATE: has a touch ever landed outside the window?
            //
            // A digitizer larger than the window is NOT on its own a reason to rescale. Android
            // normally maps touch into the window for you, and it does so in split screen, in
            // freeform, and under an `adb shell wm size` override. In all of those the digitizer
            // is legitimately bigger and the coordinates are already correct, so scaling them
            // again lands every touch short. Measured: a 720x1280 override on a 1080x1920 panel
            // reported scale 0.667 and would have moved every touch a third of the way to the
            // origin.
            //
            // A coordinate BEYOND the window is the one thing that cannot happen when the OS is
            // mapping touch for you, so it is the proof that it is not. Either axis is enough:
            // the downscale is a property of the display, not of one direction, which is what
            // the old per-axis gating got wrong. Holding the left stick pinned x low and drove y
            // high, so only y ever engaged and the second finger's x was left uncorrected, which
            // is the multi-touch half of ARMSX3 #132.
            val escaped = touchPeakX > decorW + slop || touchPeakY > decorH + slop
            if (escaped && escapePeakX < 0) {
                escapePeakX = touchPeakX.toInt(); escapePeakY = touchPeakY.toInt()
            }

            var sx = 1f
            var sy = 1f

            if (escaped) {
                if (digitizer != null) {
                    // Exact, and known in full from the first escaping touch rather than
                    // converged towards over several.
                    val rx = decorW / digitizer.first
                    val ry = decorH / digitizer.second
                    // And only when it IS a downscale. A vendor resolution mode shrinks both
                    // axes by one factor (Samsung 0.75, Honor 0.875), and a window stopping short
                    // of a cutout skews that by a few percent. Axes further apart than that are
                    // two unrelated sizes, and scaling by them moves touch instead of correcting
                    // it: the Odin 2 Mini's unturned ranges gave 1.78 against 0.5625.
                    if (kotlin.math.abs(rx - ry) <= 0.05f) {
                        sx = rx.coerceIn(0.5f, 1f)
                        sy = ry.coerceIn(0.5f, 1f)
                    }
                } else {
                    // No usable ranges: fall back to the extent learned from the touches.
                    val real = realPanelMetrics()
                    val spaceW = maxOf(touchPeakX, (real?.widthPixels ?: 0).let { if (it > decorW) it.toFloat() else 0f })
                    val spaceH = maxOf(touchPeakY, (real?.heightPixels ?: 0).let { if (it > decorH) it.toFloat() else 0f })
                    sx = (decorW / maxOf(spaceW, decorW.toFloat())).coerceIn(0.5f, 1f)
                    sy = (decorH / maxOf(spaceH, decorH.toFloat())).coerceIn(0.5f, 1f)
                }
            }

            logTouchScaleOnce(decorW, decorH, reported, digitizer, escaped, sx, sy)

            if (sx != 1f || sy != 1f) {
                ev.transform(android.graphics.Matrix().apply { setScale(sx, sy) })
            }
        }
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        // The same pads' sticks and triggers, moved back to where a standard pad has them (their
        // analog triggers otherwise arrive on axes nothing reads as triggers). See dispatchKeyEvent.
        if (ev !== sonyMotionInFlight) {
            val fixed = com.armsx2.input.SonyPadLayout.fixMotion(ev)
            if (fixed !== ev) {
                sonyMotionInFlight = fixed
                try { return dispatchGenericMotionEvent(fixed) } finally { sonyMotionInFlight = null; fixed.recycle() }
            }
        }
        com.armsx2.ui.common.PadInput.onMotion(ev)
        if (com.armsx2.ui.home.LibraryScreensaver.onMotion(ev)) return true
        // Controller-input diagnostic (ARMSX2_JOYCON): logged before ANY gate so it
        // captures the raw axes even mid-(re)bind and for SOURCE_DPAD-only events the
        // gameplay path would drop. Pure logging — no behaviour change.
        logControllerDeviceOnce(ev.deviceId)
        logControllerMotion(ev)
        // Controller Preview has the sticks and triggers too. Only a pad's: a mouse or a stylus would
        // otherwise become the controller shown.
        if (com.armsx2.input.PadPreview.active &&
            (ev.isFromSource(InputDevice.SOURCE_JOYSTICK) || ev.isFromSource(InputDevice.SOURCE_GAMEPAD))
        ) {
            // A direction held as the preview opened would go on moving the menu under it.
            stopNavRepeat()
            libraryAxisX = 0
            libraryAxisY = 0
            overlayAxisX = 0
            overlayAxisY = 0
            val (rightX, rightY) = rightStickAxes(ev.deviceId)
            com.armsx2.input.PadPreview.onMotion(
                ev, isDeliberateControllerMotion(ev), rightX, rightY, triggerTravel(ev, left = true), triggerTravel(ev, left = false),
            )
            return true
        }
        // While (re)binding a pad button or a hotkey, the physical D-pad on many
        // handhelds (AYN Odin 3, RP6, etc.) arrives HERE as a HAT *axis*, never as
        // a key in dispatchKeyEvent — so the capture (which only listens for key
        // events) never saw it, and the HAT instead navigated the settings UI. When
        // a capture is armed, translate the HAT direction into a synthetic D-pad
        // KeyEvent and route it through dispatchKeyEvent (which reaches both the pad
        // capture in Compose and the hotkey capture in dispatchKeyEvent), and
        // consume the motion so nothing navigates.
        if (ControllerMappings.padCapturing.value || ControllerMappings.captureHotkey.value != null) {
            return handleCaptureMotion(ev)
        }
        captureHatX = 0
        captureHatY = 0
        if (captureHeldSynth.isNotEmpty()) {
            // Capture ended while a synthetic direction was still "held": no UP was
            // ever dispatched for it, so also purge it from heldKeys or a stale
            // direction would satisfy combo-modifier checks forever after.
            heldKeys.removeAll(captureHeldSynth)
            captureHeldSynth.clear()
        }
        if (com.armsx2.ui.MemoryCardManager.visible.value) {
            handleMemcardControllerMotion(ev)
            return true
        }
        // A visualizer that reads the right stick (Valley's presets) gets it as well.
        com.armsx2.ui.xmb.XmbVisualizerStick.handler?.let { stick ->
            if (ev.isFromSource(InputDevice.SOURCE_JOYSTICK) || ev.isFromSource(InputDevice.SOURCE_GAMEPAD)) {
                val (rx, ry) = rightStickAxes(ev.deviceId)
                stick(ev.getAxisValue(rx), ev.getAxisValue(ry))
            }
        }
        if (controllerDrivesFrontend() && handleControllerUiMotion(ev)) {
            return true
        }
        if (eState.value == EmuState.RUNNING) {
            // Only true gamepad/joystick motion drives the PS2 pads. A DualSense's
            // touchpad/mouse node also emits generic motion (pointer AXIS_X/Y); reading
            // it as stick input injects garbage AND (via PadRouter) lets a non-pad node
            // grab a player slot — which pushed the real 2nd pad onto Player 1.
            if (!ev.isFromSource(InputDevice.SOURCE_JOYSTICK) &&
                !ev.isFromSource(InputDevice.SOURCE_GAMEPAD)) {
                return super.dispatchGenericMotionEvent(ev)
            }
            // SOURCE_TOUCHSCREEN motion events go through dispatchTouchEvent,
            // not here — generic motion is gamepad / mouse / stylus. A controller
            // that is actually being used latches the touch controls off; its
            // resting noise does not (see isDeliberateControllerMotion).
            if (isDeliberateControllerMotion(ev)) com.armsx2.ui.touch.TouchControls.onControllerInputDetected()
            // Local co-op: which PS2 port this physical device drives (P1=0 / P2=1).
            // Stick mode + CUSTOM binds are read per-player; emits route to `port`.
            val port = com.armsx2.input.PadRouter.portForDevice(ev.deviceId)
            // Analog sticks → analog (default) OR remapped to the D-pad / face
            // buttons (per ControllerMappings.{left,right}StickMode) — useful for
            // fighting games on analog-centric pads (e.g. left stick = D-pad).
            dispatchStick(ev, ControllerMappings.leftStickMode(port),
                MotionEvent.AXIS_X, MotionEvent.AXIS_Y,
                aXPos = 111, aXNeg = 113, aYPos = 112, aYNeg = 110, // L right/left, down/up
                leftStick = true, port = port)
            // Right-stick axes resolved per-device (Joy-Con RX/RY; RZ-as-trigger pads → RX/RY) — was
            // hard-coded Z/RZ, which read an RZ trigger as stick-Y on AYANEO Xbox-mode pads (#394).
            val rsAxes = rightStickAxes(ev.deviceId)
            dispatchStick(ev, ControllerMappings.rightStickMode(port),
                rsAxes.first, rsAxes.second,
                aXPos = 121, aXNeg = 123, aYPos = 122, aYNeg = 120, // R right/left, down/up
                leftStick = false, port = port)
            // Fire any ARMSX2 hotkey bound (Hotkeys tab) to a stick DIRECTION — lets an
            // unused stick trigger Quick Save/Load etc. The stick still drives the pad.
            fireStickHotkeys(ev, port)
            // D-pad: the physical HAT *and* any stick remapped to D-pad drive the
            // same four PAD buttons. Combine every source and write each direction
            // once — otherwise the centered HAT released the stick-as-D-pad press
            // on the very same motion event (last write wins), so a stick set to
            // D-pad never registered while face-button mapping (different codes)
            // worked fine.
            dispatchDpadCombined(ev, port)
            // Analog triggers (L2/R2). Xbox / DualShock / most modern pads
            // report these as 0..1 motion-axis values, not Key.ButtonL2/R2
            // key events, so the direct key path never sees them.
            // AXIS_LTRIGGER/RTRIGGER is the modern path; some controllers
            // (older Moga, certain BT mappings) report via AXIS_BRAKE/GAS
            // instead — take the max so we handle whichever the device
            // actually emits without double-driving when both are present.
            sendTrigger(ev, MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_BRAKE,
                KeyEvent.KEYCODE_BUTTON_L2, port, axisC = leftTriggerExtraAxis(ev.deviceId))
            sendTrigger(ev, MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_GAS,
                KeyEvent.KEYCODE_BUTTON_R2, port, axisC = rightTriggerExtraAxis(ev.deviceId))
            // Physical STICK DIRECTIONS bound to a PS2 control via the "(send)"
            // rows — e.g. R-Stick Down bound to send Square. The analog "(send)"
            // targets contribute to the merge layer like every other writer. A bound
            // direction no longer drives its own stick direction too (dispatchStick).
            dispatchStickDirBindings(ev, port)
            // Single write per analog code per event, merged across ALL writers.
            flushAnalogAxes(port)
            debugStickProbe(ev)
            return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    // ---- Physical stick-direction → bound PS2 control ("(send)" rows) ------
    // The Pad tab's stick-target rows may be bound to ANY physical input; when the
    // physical side is a stick direction (reserved keycodes 1000-1007), keys never
    // fire for it in gameplay — this pass reads the axes each motion event and
    // drives the bound PS2 target: proportionally for an analog target (via the
    // merge layer), thresholded for a digital one (change-tracked per code so we
    // only write edges, like dispatchDpadCombined).
    private val stickDirDigitalHeld = Array(8) { HashSet<Int>() } // per unified pad slot (multitap)

    /** Whether this physical stick direction is bound to a pad control in Button mapping. */
    private fun stickDirBound(left: Boolean, dir: ControllerMappings.StickDir, port: Int): Boolean =
        ControllerMappings.targetForPhysical(ControllerMappings.stickHotkeyKeyCode(left, dir), port) != null

    private fun dispatchStickDirBindings(ev: MotionEvent, port: Int) {
        for (left in booleanArrayOf(true, false)) {
            // Same axis correction the main dispatch applies (swap, then inverts).
            val (rightX, rightY) = rightStickAxes(ev.deviceId)
            var vx = ev.getAxisValue(if (left) MotionEvent.AXIS_X else rightX)
            var vy = ev.getAxisValue(if (left) MotionEvent.AXIS_Y else rightY)
            if (ControllerMappings.stickSwapXY(left)) { val t = vx; vx = vy; vy = t }
            if (ControllerMappings.stickInvertX(left)) vx = -vx
            if (ControllerMappings.stickInvertY(left)) vy = -vy
            for (dir in ControllerMappings.StickDir.values()) {
                val physCode = ControllerMappings.stickHotkeyKeyCode(left, dir)
                val target = ControllerMappings.targetForPhysical(physCode, port) ?: continue
                val mag = when (dir) {
                    ControllerMappings.StickDir.UP -> -vy
                    ControllerMappings.StickDir.DOWN -> vy
                    ControllerMappings.StickDir.LEFT -> -vx
                    ControllerMappings.StickDir.RIGHT -> vx
                }.coerceAtLeast(0f)
                if (target in 110..123) {
                    accumAnalog(target, shapeStickMag(mag, left))
                } else {
                    val held = stickDirDigitalHeld[port]
                    val on = mag > STICK_DIGITAL_THRESHOLD
                    val was = held.contains(target)
                    if (on != was) {
                        if (target in com.armsx2.input.MotionButtons.CODES) {
                            com.armsx2.input.MotionButtons.onKey(port, target, on)
                        } else {
                            NativeApp.setPadButtonForPort(port, target, if (on) 32767 else 0, on)
                        }
                        if (on) held.add(target) else held.remove(target)
                    }
                }
            }
        }
    }

    // Rate-limited raw-axis probe for the right-stick diagonals report (Area 51:
    // camera moves only in a cross pattern on Android). OFF unless the tester sets
    // prefs boolean "debug.stickLog" true. Shows the raw axes, the corrected pair
    // and the shaped radial output in logcat + the exportable emulog.
    // Right-stick axis pair, resolved per device and cached.
    //
    // Standard Android pads put the right stick on AXIS_Z/AXIS_RZ, but some controllers —
    // Nintendo Joy-Cons notably — report it on AXIS_RX/AXIS_RY. Every right-stick path here
    // read Z/RZ unconditionally, so on those pads the right stick's DIRECTIONS were simply
    // invisible: they couldn't be bound, folded onto the D-pad, or fire a stick hotkey — while
    // R3 bound fine, because R3 is a KEYCODE and not an axis. That asymmetry is exactly what
    // was reported. InputDevice.getDevice() is a binder call and motion events arrive far too
    // often to query per event, hence the cache.
    private val rightStickAxisCache = HashMap<Int, Pair<Int, Int>>()
    private fun rightStickAxes(deviceId: Int): Pair<Int, Int> = rightStickAxisCache.getOrPut(deviceId) {
        val dev = runCatching { InputDevice.getDevice(deviceId) }.getOrNull()
        fun has(axis: Int) = dev?.getMotionRange(axis) != null
        val hasRxRy = has(MotionEvent.AXIS_RX) || has(MotionEvent.AXIS_RY)
        // AXIS_RZ that idles at 0 (range min >= 0) is a TRIGGER, not a stick — some pads (AYANEO
        // handhelds in Xbox mode) put the right trigger on RZ. A real right-stick-Y spans -1..1, so
        // this never reclassifies a standard pad's stick.
        val rz = dev?.getMotionRange(MotionEvent.AXIS_RZ)
        val rzIsTrigger = rz != null && rz.min >= 0f
        when {
            // Joy-Cons expose RX/RY for the right stick; prefer it even if Z/RZ also exist.
            dev?.vendorId == 0x057E && hasRxRy -> MotionEvent.AXIS_RX to MotionEvent.AXIS_RY
            // RZ is really a trigger — the right stick can't live on it; use RX/RY when present.
            rzIsTrigger && hasRxRy -> MotionEvent.AXIS_RX to MotionEvent.AXIS_RY
            // Any pad with no Z/RZ at all but with RX/RY: that IS its right stick.
            !has(MotionEvent.AXIS_Z) && !has(MotionEvent.AXIS_RZ) && hasRxRy ->
                MotionEvent.AXIS_RX to MotionEvent.AXIS_RY
            else -> MotionEvent.AXIS_Z to MotionEvent.AXIS_RZ
        }
    }

    // Extra RT axis for pads that report the right trigger on AXIS_RZ (AYANEO Xbox mode) instead of
    // RTRIGGER/GAS. Only when RZ is a 0..1 range (a real stick-Y is -1..1), so standard pads are
    // untouched. -1 = no such axis. Cached — InputDevice.getDevice is a binder call.
    private val rightTriggerAxisCache = HashMap<Int, Int>()
    private fun rightTriggerExtraAxis(deviceId: Int): Int = rightTriggerAxisCache.getOrPut(deviceId) {
        val rz = runCatching { InputDevice.getDevice(deviceId)?.getMotionRange(MotionEvent.AXIS_RZ) }.getOrNull()
        if (rz != null && rz.min >= 0f) MotionEvent.AXIS_RZ else -1
    }
    // The left-hand twin: the same pads put the left trigger on AXIS_Z. Again only when Z is a 0..1
    // range, because a real right-stick-X spans -1..1. -1 = no such axis.
    private val leftTriggerAxisCache = HashMap<Int, Int>()
    private fun leftTriggerExtraAxis(deviceId: Int): Int = leftTriggerAxisCache.getOrPut(deviceId) {
        val z = runCatching { InputDevice.getDevice(deviceId)?.getMotionRange(MotionEvent.AXIS_Z) }.getOrNull()
        if (z != null && z.min >= 0f) MotionEvent.AXIS_Z else -1
    }

    // Trigger axes that have actually moved past the dead zone, per controller and side. A pad can
    // list analog trigger axes and still deliver its triggers only as L2/R2 key events (an AYANEO
    // Pocket DS, ARMSX3 #206): trusting the axes because they were listed dropped the keys and read
    // an axis that never moves, so L2/R2 were dead in every game. Until a side's axis moves, that
    // side's keys drive the trigger and sendTrigger writes nothing. Main thread only, like the caches
    // above; device ids are new on every reconnect, so a re-paired pad starts over.
    private val liveTriggerAxes = HashSet<Long>()
    private fun liveTriggerKey(deviceId: Int, left: Boolean): Long = (deviceId.toLong() shl 1) or (if (left) 1L else 0L)
    private fun triggerAxisLive(deviceId: Int, left: Boolean): Boolean = liveTriggerKey(deviceId, left) in liveTriggerAxes

    private var lastStickProbeMs = 0L
    private fun debugStickProbe(ev: MotionEvent) {
        if (!prefs.getBoolean("debug.stickLog", false)) return
        val now = SystemClock.uptimeMillis()
        if (now - lastStickProbeMs < 250) return
        lastStickProbeMs = now
        val z = ev.getAxisValue(MotionEvent.AXIS_Z)
        val rz = ev.getAxisValue(MotionEvent.AXIS_RZ)
        val rx = ev.getAxisValue(MotionEvent.AXIS_RX)
        val ry = ev.getAxisValue(MotionEvent.AXIS_RY)
        val mag = kotlin.math.hypot(z, rz)
        println("@@STICKPROBE@@ dev=${ev.deviceId} Z=%.3f RZ=%.3f RX=%.3f RY=%.3f mag=%.3f shaped=%.3f".format(
            z, rz, rx, ry, mag, shapeStickMag(mag.coerceAtMost(1f), false)))
    }

    // ---- Joy-Con / controller input diagnostic (tag: ARMSX2_JOYCON) --------
    // Dumps EXACTLY what a physical controller emits so a reporter can capture
    // (adb logcat -s ARMSX2_JOYCON) what e.g. a Nintendo Joy-Con d-pad actually
    // sends on their Android build — the unknown that blocks the real remap fix.
    // Pure logging, zero behaviour change. Release builds never enable this path.
    // Debug builds default OFF and can opt in with prefs "debug.joyconLog"=true.
    // Full device info
    // is logged once per deviceId; the per-event axis dump is throttled + non-zero.
    private val joyconLoggedDevices = HashSet<Int>()
    private var lastJoyconMotionLogMs = 0L
    private fun joyconLogEnabled(): Boolean =
        // Pref-gated, NOT BuildConfig.DEBUG-gated. The old `BuildConfig.DEBUG && pref` form
        // made this permanently unreachable in a release build — i.e. unreachable for exactly
        // the testers whose controllers we need to identify. It cost a round trip on the
        // 8BitDo/Switch-Pro trigger report. Default off; costs one boolean read per event.
        prefs.getBoolean("debug.joyconLog", false)

    /** Emit a diagnostic line to BOTH logcat (adb `-s ARMSX2_JOYCON`) AND the emulog (in-app
     *  Save Log — so a handheld tester with no PC can capture it). NativeApp.emulog no-ops
     *  safely when the native console isn't open yet (e.g. pre-boot). */
    private fun joyconEmit(msg: String) {
        android.util.Log.d("ARMSX2_JOYCON", msg)
        runCatching { NativeApp.emulog("@@JOYCON@@ $msg") }
    }

    /** One-time full dump of a controller: ids, name, sources, and every motion axis
     *  (id + name + range/flat/fuzz). Fires the first time a gamepad deviceId is seen. */
    private fun logControllerDeviceOnce(deviceId: Int) {
        if (!joyconLogEnabled() || deviceId < 0) return
        if (!joyconLoggedDevices.add(deviceId)) return
        val dev = InputDevice.getDevice(deviceId) ?: return
        val src = dev.sources
        val isPad = (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        if (!isPad) return
        joyconEmit(
            "DEVICE id=%d vendor=0x%04x product=0x%04x sources=0x%08x name=\"%s\"".format(
                deviceId, dev.vendorId, dev.productId, src, dev.name ?: "?"))
        for (r in dev.motionRanges) {
            joyconEmit(
                "  axis=%d (%s) src=0x%08x min=%.3f max=%.3f flat=%.3f fuzz=%.3f".format(
                    r.axis, MotionEvent.axisToString(r.axis), r.source, r.min, r.max, r.flat, r.fuzz))
        }
        com.armsx2.input.SonyPadLayout.layoutOf(deviceId)?.let { joyconEmit("  corrected from $it") }
    }

    /** Throttled dump of every NON-ZERO axis on a controller motion event, so a reporter
     *  can see which axis (HAT? stick? something else?) the Joy-Con d-pad actually drives.
     *  Accepts DPAD-sourced events too — those are exactly the ones we're hunting. */
    private fun logControllerMotion(ev: MotionEvent) {
        if (!joyconLogEnabled()) return
        if (!ev.isFromSource(InputDevice.SOURCE_JOYSTICK) &&
            !ev.isFromSource(InputDevice.SOURCE_GAMEPAD) &&
            !ev.isFromSource(InputDevice.SOURCE_DPAD)) return
        val now = SystemClock.uptimeMillis()
        if (now - lastJoyconMotionLogMs < 80) return
        val ranges = ev.device?.motionRanges ?: return
        val axes = LinkedHashSet<Int>()
        for (r in ranges) axes.add(r.axis)
        // A corrected PlayStation pad's triggers are on axes its raw device may not list.
        if (com.armsx2.input.SonyPadLayout.layoutOf(ev.deviceId) != null) {
            axes.add(MotionEvent.AXIS_LTRIGGER); axes.add(MotionEvent.AXIS_RTRIGGER)
        }
        val sb = StringBuilder()
        for (axis in axes) {
            val v = ev.getAxisValue(axis)
            if (kotlin.math.abs(v) > 0.001f) sb.append(" %s=%.3f".format(MotionEvent.axisToString(axis), v))
        }
        if (sb.isEmpty()) return
        lastJoyconMotionLogMs = now
        joyconEmit(
            "MOTION id=%d vendor=0x%04x src=0x%08x%s".format(
                ev.deviceId, ev.device?.vendorId ?: -1, ev.source, sb))
    }

    /** Log a controller key event (code + name + action). Low frequency, so no throttle. */
    private fun logControllerKey(event: KeyEvent) {
        if (!joyconLogEnabled()) return
        if (!event.isFromSource(InputDevice.SOURCE_GAMEPAD) &&
            !event.isFromSource(InputDevice.SOURCE_JOYSTICK)) return
        val a = when (event.action) {
            KeyEvent.ACTION_DOWN -> "DOWN"; KeyEvent.ACTION_UP -> "UP"; else -> "?"
        }
        joyconEmit(
            "KEY id=%d vendor=0x%04x code=%d (%s) scan=%d %s repeat=%d".format(
                event.deviceId, InputDevice.getDevice(event.deviceId)?.vendorId ?: -1,
                event.keyCode, KeyEvent.keyCodeToString(event.keyCode), event.scanCode, a, event.repeatCount))
    }

    // True whenever a Compose frontend surface is drawn over (or instead of) the
    // game and should own the gamepad. Every navigable surface must be listed
    // here or its D-pad/A/B never reach Compose. The four explicit surfaces cover
    // the in-game overlays (pause menu, Save/Load & manager screens, memcard
    // dialog, the library shown over a running game); when NO game is RUNNING the
    // whole app IS the frontend (root library + every manager/settings sub-screen
    // reached from the drawer), so the pad drives it unconditionally.
    private fun controllerDrivesFrontend(): Boolean =
        WindowImpl.overlayVisible.value ||
            com.armsx2.ui.common.GlobalConfirm.overGame ||
            WindowImpl.inGameScreen.value != null ||
            WindowImpl.showLibrary.value ||
            com.armsx2.ui.MemoryCardManager.visible.value ||
            eState.value != EmuState.RUNNING

    // B / BACK from any frontend surface EXCEPT the pause overlay, the memcard
    // dialog and the library cover grid (each consumes its own B earlier). Peels
    // the topmost layer: modal dialog > nav drawer > in-game manager screen >
    // library sub-route (Settings/Bios/... reached inside the in-game library) >
    // the library overlay itself > a root sub-route > (root Home) open the drawer.
    private fun handleFrontendBack() {
        com.armsx2.MenuSfx.play(com.armsx2.MenuSfx.Event.BACK)
        val nav = com.armsx2.navigation.UiNavigator
        val onHome = nav.route.value == com.armsx2.navigation.AppRoute.Home
        when {
            // An install another app asked for (issue #188) sits over every screen, so its
            // question is what B answers, not the screen behind it.
            com.armsx2.packages.ExternalInstall.showing.value != null -> com.armsx2.packages.ExternalInstall.cancel()
            // The avatar picker covers the settings screen it was opened from, so B closes it first.
            com.armsx2.ui.settings.RpcnAvatarPicker.open.value -> com.armsx2.ui.settings.RpcnAvatarPicker.open.value = false
            nav.drawerOpen.value -> nav.drawerOpen.value = false
            WindowImpl.inGameScreen.value != null -> WindowImpl.dismissInGameScreen()
            // An app screen open in an XMB panel: B closes the panel, back to the XMB behind it.
            com.armsx2.ui.xmb.XmbInput.controller?.panel != null -> com.armsx2.ui.xmb.XmbInput.controller?.back()
            WindowImpl.showLibrary.value && !onHome -> nav.back()
            WindowImpl.showLibrary.value -> WindowImpl.showLibrary.value = false
            !onHome -> nav.back()
            // Root library home with nothing above it: B opens the nav drawer
            // (mirrors the cover-grid B handled in HomeInputController.back()).
            else -> nav.drawerOpen.value = true
        }
    }

    // --- Controller menu nav hold-to-repeat ---------------------------------
    // The per-frame stick handlers below are edge-triggered (one move per push),
    // which makes holding a direction feel dead/clunky. While a direction is
    // held we run a repeat loop so the selection keeps travelling, matching
    // normal D-pad-menu behaviour.
    private var navRepeatJob: kotlinx.coroutines.Job? = null
    private var navRepeatDx = 0
    private var navRepeatDy = 0

    private fun directionKeyCode(dx: Int, dy: Int): Int = when {
        dx < 0 -> KeyEvent.KEYCODE_DPAD_LEFT
        dx > 0 -> KeyEvent.KEYCODE_DPAD_RIGHT
        dy < 0 -> KeyEvent.KEYCODE_DPAD_UP
        dy > 0 -> KeyEvent.KEYCODE_DPAD_DOWN
        else -> 0
    }

    private fun fireNavMove(dx: Int, dy: Int) {
        // Mirror the key-event routing priority so the analog stick drives every
        // surface the D-pad does.
        when {
            // Leaving XMB mode: nothing moves in the library behind the black and the intro (the
            // key path holds the pad the same way). The held direction's repeat stops as usual on
            // release, since the motion itself is still read.
            com.armsx2.ui.xmb.XmbShutdown.running.value -> {}
            // A question over the game, before any menu.
            com.armsx2.ui.common.GlobalConfirm.overGame ->
                com.armsx2.ui.settings.SettingsControllerNav.moveSpatial(dx, dy)
            com.armsx2.ui.home.LibraryKeyboard.visible.value -> {
                // Controller search keyboard owns the stick/HAT/D-pad while it's up
                // (this is the RP6 path — its D-pad arrives here as a HAT axis).
                com.armsx2.ui.home.LibraryKeyboard.move(dx, dy)
            }
            com.armsx2.ui.settingshub.SettingsSearch.visible.value -> {
                // Settings-search result browse (keyboard dismissed): vertical list nav.
                if (dy != 0) com.armsx2.ui.settingshub.SettingsSearch.move(if (dy < 0) -1 else 1)
            }
            com.armsx2.ui.common.ShaderParamsEditor.visible -> {
                // THE path that matters for this editor: on this hardware the D-pad is a
                // HAT axis, so it arrives here and never as KEYCODE_DPAD_*. Missing this
                // is why vc1150's editor did nothing while the pause menu behind it moved.
                // Rides the shared hold-repeat, so a held direction walks the list and
                // sweeps a value.
                com.armsx2.ui.common.ShaderParamsEditor.move(dx, dy)
            }
            com.armsx2.ui.MemoryCardManager.visible.value -> {
                // Memcard dialog: 2D spatial nav (Slot 1 / Slot 2 / Delete across,
                // cards down). Driven by the hold-repeat job so a held direction
                // keeps moving.
                com.armsx2.ui.settings.SettingsControllerNav.moveSpatial(dx, dy)
            }
            WindowImpl.overlayVisible.value -> {
                // Pause menu — two-zone controller handles both the tab column and
                // the registry-driven content pane.
                com.armsx2.ui.emulation.EmulationMenuInputController.move(dx, dy)
            }
            // Library cover grid — only when it actually owns input (same gate as
            // the key path: not behind the drawer / an in-game screen / a modal).
            WindowImpl.inGameScreen.value == null &&
                !com.armsx2.navigation.UiNavigator.drawerOpen.value &&
                com.armsx2.ui.settings.SettingsControllerNav.activeLayer.value == null &&
                com.armsx2.ui.home.HomeInputController.active() -> {
                com.armsx2.ui.home.HomeInputController.move(dx, dy)
            }
            // Drawer, in-game manager/Save-Load screens, library sub-routes and
            // every root manager/settings screen: the manual registry (same as the
            // D-pad path). Left/Right adjust the focused control, else move.
            controllerDrivesFrontend() -> {
                val nav = com.armsx2.ui.settings.SettingsControllerNav
                if (dx != 0 && dy == 0) { if (!nav.adjust(dx)) nav.moveSpatial(dx, 0) }
                else nav.moveSpatial(dx, dy)
            }
            else -> {
                // Menu closed while a direction was held — stop repeating.
                stopNavRepeat()
            }
        }
    }

    private fun startNavRepeat(dx: Int, dy: Int) {
        if (dx == 0 && dy == 0) {
            stopNavRepeat()
            return
        }
        if (navRepeatJob?.isActive == true && navRepeatDx == dx && navRepeatDy == dy) return
        stopNavRepeat()
        navRepeatDx = dx
        navRepeatDy = dy
        fireNavMove(dx, dy)
        navRepeatJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(NAV_REPEAT_INITIAL_MS)
            while (true) {
                fireNavMove(navRepeatDx, navRepeatDy)
                kotlinx.coroutines.delay(NAV_REPEAT_INTERVAL_MS)
            }
        }
    }

    private fun stopNavRepeat() {
        navRepeatJob?.cancel()
        navRepeatJob = null
        navRepeatDx = 0
        navRepeatDy = 0
    }

    private fun handleControllerUiMotion(ev: MotionEvent): Boolean {
        if (!ev.isFromSource(InputDevice.SOURCE_JOYSTICK) &&
            !ev.isFromSource(InputDevice.SOURCE_GAMEPAD)
        ) {
            return false
        }
        NativeApp.sRumbleDeviceId = ev.deviceId  // track active gamepad for rumble

        // Gated like the in-game path: the hidden state carries into the next game, so noise
        // in the library would start it with the touch controls already gone.
        if (isDeliberateControllerMotion(ev)) com.armsx2.ui.touch.TouchControls.onControllerInputDetected()
        return if (WindowImpl.overlayVisible.value) {
            handleOverlayControllerMotion(ev)
        } else {
            handleLibraryControllerMotion(ev)
        }
    }

    private fun handleLibraryControllerMotion(ev: MotionEvent): Boolean {
        val scrollY = uiScrollValue(ev.getAxisValue(MotionEvent.AXIS_RZ))
        handleControllerUiScroll(scrollY)

        // Accept BOTH the left stick and the D-pad (HAT axis on this hardware) so
        // handhelds with or without a stick can browse the library.
        val (stickDx, stickDy) = uiDominantStickDirection(
            ev.getAxisValue(MotionEvent.AXIS_X),
            ev.getAxisValue(MotionEvent.AXIS_Y),
        )
        val dx = uiHatDirection(ev.getAxisValue(MotionEvent.AXIS_HAT_X))
            .let { if (it != 0) it else stickDx }
        val dy = uiHatDirection(ev.getAxisValue(MotionEvent.AXIS_HAT_Y))
            .let { if (it != 0) it else stickDy }
        if (dx == 0 && dy == 0) {
            if (libraryAxisX != 0 || libraryAxisY != 0) stopNavRepeat()
            libraryAxisX = 0
            libraryAxisY = 0
            return true
        }

        if (dx != libraryAxisX || dy != libraryAxisY) {
            libraryAxisX = dx
            libraryAxisY = dy
            startNavRepeat(dx, dy)
        }
        return true
    }

    private fun handleOverlayControllerMotion(ev: MotionEvent): Boolean {
        // The overlay accepts BOTH the D-pad and the left analog stick, so
        // handhelds with or without a stick work. On this hardware the D-pad is a
        // HAT axis (not KEYCODE_DPAD_*); the stick is AXIS_X/Y. The adjust
        // skip/stuck bug was in the settings registry (now fixed), not the input
        // layer, so the stick is safe to use again. Right stick scrolls lists.
        handleControllerUiScroll(uiScrollValue(ev.getAxisValue(MotionEvent.AXIS_RZ)))

        val (stickDx, stickDy) = uiDominantStickDirection(
            ev.getAxisValue(MotionEvent.AXIS_X),
            ev.getAxisValue(MotionEvent.AXIS_Y),
        )
        val dirX = uiHatDirection(ev.getAxisValue(MotionEvent.AXIS_HAT_X))
            .let { if (it != 0) it else stickDx }
        val dirY = uiHatDirection(ev.getAxisValue(MotionEvent.AXIS_HAT_Y))
            .let { if (it != 0) it else stickDy }

        // Vertical = move between settings; horizontal = adjust the focused setting
        // (slider / segment). BOTH hold-to-repeat now — slider tweaks were previously
        // one-step-per-press, painful on long sliders (deadzone/sensitivity/etc.).
        // One repeat job at a time, so pick the dominant axis (vertical wins a tie);
        // returning to centre stops it. Toggle onLeft/onRight are idempotent (set
        // once then no-op), so repeating a held direction on a toggle is safe.
        when {
            dirY != 0 -> {
                if (dirY != overlayAxisY || overlayAxisX != 0) startNavRepeat(0, dirY)
                overlayAxisY = dirY
                overlayAxisX = 0
            }
            dirX != 0 -> {
                if (dirX != overlayAxisX || overlayAxisY != 0) startNavRepeat(dirX, 0)
                overlayAxisX = dirX
                overlayAxisY = 0
            }
            else -> {
                if (overlayAxisX != 0 || overlayAxisY != 0) stopNavRepeat()
                overlayAxisX = 0
                overlayAxisY = 0
            }
        }
        return true
    }

    private var memcardAxisX = 0
    private var memcardAxisY = 0

    /** Routes the controller stick / D-pad (HAT) to the memory-card dialog's
     *  manual nav (SettingsControllerNav). Touch mode kills Compose D-pad focus,
     *  so the dialog uses the same state-driven model as the settings tabs. Any
     *  direction steps the flat control list; edge-triggered (one move per push). */
    private fun handleMemcardControllerMotion(ev: MotionEvent) {
        val (stickDx, stickDy) = uiDominantStickDirection(
            ev.getAxisValue(MotionEvent.AXIS_X),
            ev.getAxisValue(MotionEvent.AXIS_Y),
        )
        val dirX = uiHatDirection(ev.getAxisValue(MotionEvent.AXIS_HAT_X))
            .let { if (it != 0) it else stickDx }
        val dirY = uiHatDirection(ev.getAxisValue(MotionEvent.AXIS_HAT_Y))
            .let { if (it != 0) it else stickDy }
        android.util.Log.d("ARMSX2_MCNAV",
            "motion hatX=${ev.getAxisValue(MotionEvent.AXIS_HAT_X)} hatY=${ev.getAxisValue(MotionEvent.AXIS_HAT_Y)} " +
                "stickX=${ev.getAxisValue(MotionEvent.AXIS_X)} stickY=${ev.getAxisValue(MotionEvent.AXIS_Y)} -> dirX=$dirX dirY=$dirY")
        // Hold-to-repeat 2D nav (one repeat job; vertical wins a diagonal tie),
        // mirroring the overlay so the card grid navigates freely in every direction.
        when {
            dirY != 0 -> {
                if (dirY != memcardAxisY || memcardAxisX != 0) startNavRepeat(0, dirY)
                memcardAxisY = dirY
                memcardAxisX = 0
            }
            dirX != 0 -> {
                if (dirX != memcardAxisX || memcardAxisY != 0) startNavRepeat(dirX, 0)
                memcardAxisX = dirX
                memcardAxisY = 0
            }
            else -> {
                if (memcardAxisX != 0 || memcardAxisY != 0) stopNavRepeat()
                memcardAxisX = 0
                memcardAxisY = 0
            }
        }
    }

    private fun handleControllerUiScroll(velocityY: Float) {
        // Nor does the right stick scroll it while XMB mode powers down (see fireNavMove).
        if (com.armsx2.ui.xmb.XmbShutdown.running.value) return
        if (WindowImpl.overlayVisible.value) {
            com.armsx2.ui.settings.SettingsControllerNav.setScrollVelocity(velocityY)
        } else if (com.armsx2.ui.home.HomeInputController.active()) {
            com.armsx2.ui.home.HomeInputController.scroll(velocityY)
        }
    }

    // Last HAT direction seen during an active capture, so a held D-pad binds once
    // (on the neutral→direction transition) instead of repeating. Reset to 0 on any
    // non-capture motion event so each capture session starts fresh.
    private var captureHatX = 0
    private var captureHatY = 0

    /** During a pad/hotkey (re)bind, turn HAT-axis D-pad presses and firm stick
     *  pushes into synthetic KeyEvents routed through the normal capture path.
     *  Always consumes the motion so the D-pad/stick can't navigate the UI while
     *  capturing.
     *
     *  HELD-STATE MODEL (stick/D-pad + button combos): each engaged direction
     *  dispatches a synthetic DOWN when it engages and a synthetic UP only when it
     *  RELEASES — mirroring a real button. The old code fired DOWN+UP instantly,
     *  which (a) finalized every capture as a single-key bind the moment a stick
     *  moved ("the moment you hold the stick it registers just the stick"), and
     *  (b) made a direction unusable as a combo member (the zero eventTime of the
     *  bare KeyEvent constructor failed the combo anti-ghost gap check). Synthetic
     *  events now carry real uptimeMillis timestamps, so hold-direction-then-press-
     *  button and hold-button-then-push-direction both bind combos, and a push
     *  released with nothing else still binds the plain single direction. */
    private val captureHeldSynth = HashSet<Int>()
    /** Trigger pull that counts as a press while binding. Half, so resting drift cannot bind. */
    private val CAPTURE_TRIGGER_ON = 0.5f

    private fun handleCaptureMotion(ev: MotionEvent): Boolean {
        // Desired engaged-direction set for this event: at most one per HAT axis
        // pair and one per stick (dominant direction), so sweeping through a
        // diagonal can't spuriously bind a two-direction combo.
        val want = HashSet<Int>()
        val dx = uiHatDirection(ev.getAxisValue(MotionEvent.AXIS_HAT_X))
        val dy = uiHatDirection(ev.getAxisValue(MotionEvent.AXIS_HAT_Y))
        if (dx != 0) want.add(if (dx > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT)
        if (dy != 0) want.add(if (dy > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP)
        captureStickCode(ev, MotionEvent.AXIS_X, MotionEvent.AXIS_Y, true).takeIf { it != 0 }?.let { want.add(it) }
        // Right stick via the per-device pair — on a Joy-Con this is RX/RY, and reading Z/RZ
        // here is why its directions could never be bound.
        val (capRightX, capRightY) = rightStickAxes(ev.deviceId)
        captureStickCode(ev, capRightX, capRightY, false).takeIf { it != 0 }?.let { want.add(it) }
        // Analog triggers. On a pad that reports L2/R2 as AXES rather than buttons they arrive
        // here and never as a key, so the binder -- which lives in Compose's onPreviewKeyEvent --
        // could not see them and L2/R2 simply would not bind. Everything else on the same pad
        // binds, which is what makes it look player-specific rather than trigger-specific: it
        // depends on the controller model, so a second pad of a different make fails where the
        // first one worked. Reported on Player 2.
        //
        // Same axis pairs the gameplay path uses (sendTrigger), including the per-device third
        // axis some pads put the right trigger on, so a trigger that works in game can be bound.
        // Threshold is a deliberate half-pull: resting drift on a worn trigger must not self-bind.
        var capLt = maxOf(ev.getAxisValue(MotionEvent.AXIS_LTRIGGER), ev.getAxisValue(MotionEvent.AXIS_BRAKE))
        leftTriggerExtraAxis(ev.deviceId).takeIf { it >= 0 }?.let { extra ->
            capLt = maxOf(capLt, ev.getAxisValue(extra))
        }
        var capRt = maxOf(ev.getAxisValue(MotionEvent.AXIS_RTRIGGER), ev.getAxisValue(MotionEvent.AXIS_GAS))
        rightTriggerExtraAxis(ev.deviceId).takeIf { it != 0 }?.let { extra ->
            capRt = maxOf(capRt, ev.getAxisValue(extra))
        }
        if (capLt >= CAPTURE_TRIGGER_ON) want.add(KeyEvent.KEYCODE_BUTTON_L2)
        if (capRt >= CAPTURE_TRIGGER_ON) want.add(KeyEvent.KEYCODE_BUTTON_R2)
        captureHatX = dx
        captureHatY = dy
        val now = SystemClock.uptimeMillis()
        // Releases first (a direction that flipped is an UP then a DOWN).
        val released = captureHeldSynth.filter { it !in want }
        for (code in released) {
            captureHeldSynth.remove(code)
            // Re-enter dispatchKeyEvent (not super) so it reaches the hotkey
            // capture AND, while padCapturing, falls through to Compose's
            // onPreviewKeyEvent which records the pad bind.
            dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
        }
        for (code in want) {
            if (captureHeldSynth.add(code))
                dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
        }
        // Binding may have completed mid-loop (endHotkeyCapture); drop any held
        // state so the next capture session starts clean (incl. heldKeys, since no
        // UP will ever arrive for these synthetic codes).
        if (ControllerMappings.captureHotkey.value == null && !ControllerMappings.padCapturing.value) {
            heldKeys.removeAll(captureHeldSynth)
            captureHeldSynth.clear()
        }
        return true
    }

    /** The reserved hotkey keycode for whichever direction of the [left]/right stick is
     *  pushed past a firm threshold during capture, or 0 if centered. */
    private fun captureStickCode(ev: MotionEvent, axisX: Int, axisY: Int, left: Boolean): Int {
        val x = ev.getAxisValue(axisX)
        val y = ev.getAxisValue(axisY)
        val t = 0.7f
        return when {
            y <= -t -> ControllerMappings.stickHotkeyKeyCode(left, ControllerMappings.StickDir.UP)
            y >= t -> ControllerMappings.stickHotkeyKeyCode(left, ControllerMappings.StickDir.DOWN)
            x <= -t -> ControllerMappings.stickHotkeyKeyCode(left, ControllerMappings.StickDir.LEFT)
            x >= t -> ControllerMappings.stickHotkeyKeyCode(left, ControllerMappings.StickDir.RIGHT)
            else -> 0
        }
    }

    private fun uiHatDirection(value: Float): Int = when {
        value > UI_HAT_DEAD -> 1
        value < -UI_HAT_DEAD -> -1
        else -> 0
    }

    private fun uiDominantStickDirection(x: Float, y: Float): Pair<Int, Int> {
        val absX = abs(x)
        val absY = abs(y)
        if (absX < UI_NAV_DEAD && absY < UI_NAV_DEAD)
            return 0 to 0
        return if (absX >= absY)
            (if (x > 0f) 1 else -1) to 0
        else
            0 to (if (y > 0f) 1 else -1)
    }

    private fun uiAxisDirection(value: Float): Int = when {
        value > UI_NAV_DEAD -> 1
        value < -UI_NAV_DEAD -> -1
        else -> 0
    }

    private fun uiScrollValue(value: Float): Float {
        val dead = 0.18f
        return when {
            value > dead -> ((value - dead) / (1f - dead)).coerceIn(0f, 1f)
            value < -dead -> ((value + dead) / (1f - dead)).coerceIn(-1f, 0f)
            else -> 0f
        }
    }

    private fun recordUiNav(keyCode: Int, fromAxis: Boolean) {
        lastUiNavCode = keyCode
        lastUiNavAt = SystemClock.uptimeMillis()
        lastUiNavWasAxis = fromAxis
    }

    private fun shouldSuppressUiNav(keyCode: Int, fromAxis: Boolean, now: Long): Boolean {
        if (lastUiNavCode != keyCode) return false
        val age = now - lastUiNavAt
        return lastUiNavWasAxis != fromAxis && age <= UI_KEY_AXIS_SUPPRESS_MS
    }

    private fun dispatchSyntheticUiKey(keyCode: Int): Boolean {
        val now = SystemClock.uptimeMillis()
        val flags = KeyEvent.FLAG_FROM_SYSTEM or KeyEvent.FLAG_VIRTUAL_HARD_KEY
        val source = InputDevice.SOURCE_KEYBOARD or InputDevice.SOURCE_DPAD
        val down = KeyEvent(
            now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, source
        )
        val up = KeyEvent(
            now, now, KeyEvent.ACTION_UP, keyCode, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, source
        )
        val downHandled = super.dispatchKeyEvent(down)
        val upHandled = super.dispatchKeyEvent(up)
        return downHandled || upHandled
    }

    /** Apply the user's stick sensitivity (linear output scale) + acceleration
     *  (exponential response curve) to a post-deadzone magnitude in [0,1]. accel 0
     *  = linear; higher = finer control near center, faster toward full tilt. Only
     *  shapes real analog output (native passthrough + CUSTOM analog targets). */
    // The shaping lives in ControllerMappings so the on-screen sticks share it exactly.
    private fun shapeStickMag(m: Float, left: Boolean): Float =
        ControllerMappings.shapeStickMagnitude(m, left)

    // ---- Analog-code merge layer (native codes 110-123) --------------------
    // Several writers can drive the SAME PS2 stick direction in one motion event:
    // the physical stick (ANALOG mode), a CUSTOM direction defaulting to analog,
    // the D-pad HAT fold, a trigger bound to a stick direction, and a stick
    // direction of the OTHER stick bound via the "(send)" rows. Before this layer
    // each writer set the code directly, so whichever wrote LAST (usually the
    // resting real stick, at 0) released everyone else's deflection — the same
    // clobber class as the old dispatchDpadCombined bug. Now every motion-event
    // writer CONTRIBUTES (max per code) and flushAnalogAxes writes each code once.
    // Button-held deflections (sendKeyAction: a KEY bound to an analog code, incl.
    // d-pad-as-left-stick key path) are tracked in [analogKeyHeld] and folded into
    // every flush so stick motion can no longer release a held button-deflection.
    private val analogAccum = HashMap<Int, Float>()
    private val analogPrevSent = Array(8) { HashMap<Int, Float>() } // per unified pad slot (multitap)
    val analogKeyHeld = Array(8) { HashMap<Int, Float>() } // written by sendKeyAction; per unified pad slot
    private val analogMotionLast = Array(8) { HashMap<Int, Float>() } // last flush's motion-only contributions

    /** Write ONE stick direction as the merge of the last motion event's contribution and any key
     *  holding it, and record it as sent, so flushAnalogAxes' "changed?" test keeps matching what
     *  the core holds. Used when a key changes between motion events (see sendKeyAction). */
    private fun writeMergedAnalog(port: Int, code: Int) {
        val v = maxOf(analogMotionLast[port][code] ?: 0f, analogKeyHeld[port][code] ?: 0f)
        val prev = analogPrevSent[port]
        if (v > 0f) {
            NativeApp.setPadButtonForPort(port, code, (v * 32767).toInt(), true)
            prev[code] = v
        } else {
            NativeApp.setPadButtonForPort(port, code, 0, false)
            prev.remove(code)
        }
    }

    // ---- Gyro <-> physical-stick ADDITIVE combine (P1 / port 0) -----------
    // The aim/steer gyro drives a PS2 analog stick; so does the physical stick.
    // They used to clobber (raw setPadButton, last-writer-wins), so moving one
    // killed the other. Instead the gyro is folded in as a SIGNED addend on top
    // of the physical stick that shares its axis, then clamped to the unit circle
    // by accumStickRadial — coarse stick aim + fine gyro adjust AT ONCE. Both the
    // MotionEvent path and the sensor callback run on the main looper, so these
    // are read/written without extra locking (volatile documents the sharing).
    @Volatile private var gyroCombineActive = false   // gyro currently deflected
    @Volatile private var gyroCombineLeft = false     // gyro drives left(true)/right(false) stick
    @Volatile private var gyroVecX = 0f               // signed gyro contribution, [-1,1]
    @Volatile private var gyroVecY = 0f
    private val lastPhysStickX = floatArrayOf(0f, 0f) // [0]=left [1]=right, P1 physical analog
    private val lastPhysStickY = floatArrayOf(0f, 0f)

    private fun accumAnalog(code: Int, v: Float) {
        if (v <= 0f) return
        val cur = analogAccum[code] ?: 0f
        if (v > cur) analogAccum[code] = v
    }

    /** Write the merged analog codes for this motion event: union of the fresh
     *  contributions, the key-held deflections, and everything sent last event
     *  (so stale codes release exactly once). */
    private fun flushAnalogAxes(port: Int) {
        val prev = analogPrevSent[port]
        // What this event's motion contributed, before the key-held deflections are folded in,
        // for writeMergedAnalog to merge a key change against without waiting for motion.
        analogMotionLast[port].clear()
        analogMotionLast[port].putAll(analogAccum)
        for ((code, held) in analogKeyHeld[port]) accumAnalog(code, held)
        // Release pass: codes we sent before but that have no contribution now.
        for (code in prev.keys) {
            if (!analogAccum.containsKey(code)) {
                NativeApp.setPadButtonForPort(port, code, 0, false)
            }
        }
        for ((code, v) in analogAccum) {
            if (prev[code] != v)
                NativeApp.setPadButtonForPort(port, code, (v * 32767).toInt(), true)
        }
        prev.clear()
        prev.putAll(analogAccum)
        analogAccum.clear()
    }

    /** RADIAL analog-stick shaping: deadzone/curve/sensitivity applied to the
     *  stick's radial magnitude (not per-axis), so diagonals shape identically to
     *  cardinals — a per-axis deadzone was a "square" zone that ate diagonals.
     *  Direction is preserved exactly; only the magnitude is reshaped. */
    private val stickShapeOut = FloatArray(2)

    private fun accumStickRadial(vx: Float, vy: Float, left: Boolean,
                                 aXPos: Int, aXNeg: Int, aYPos: Int, aYNeg: Int) {
        // Bleed gate, radial shaping and Full Diagonal Range, shared with the on-screen sticks
        // (ControllerMappings.shapeStickVector). Main looper only: motion events and the gyro
        // callback both run there, so one scratch array is enough.
        ControllerMappings.shapeStickVector(vx, vy, left, stickShapeOut)
        val ox = stickShapeOut[0]
        val oy = stickShapeOut[1]
        if (ox > 0f) accumAnalog(aXPos, ox) else if (ox < 0f) accumAnalog(aXNeg, -ox)
        if (oy > 0f) accumAnalog(aYPos, oy) else if (oy < 0f) accumAnalog(aYNeg, -oy)
    }

    /** Gyro (aim mode 1 / steer mode 2) as an ADDITIVE stick contributor. Called
     *  from the sensor callback on the main looper. [gx],[gy] are the signed,
     *  smoothed gyro vector in [-1,1]; (0,0) on settle/stop releases it. The gyro
     *  sums with whichever physical stick shares its axis (aim -> right, or the
     *  user-chosen left for RE4-style games; steer -> its own choice, left by
     *  default) so coarse stick aim and fine gyro adjustment work together
     *  instead of clobbering each other. */
    fun onGyroAnalog(mode: Int, gx: Float, gy: Float) {
        gyroCombineLeft =
            (mode == 2 && ControllerMappings.gyroSteerStick() == ControllerMappings.GYRO_STICK_LEFT) ||
            (mode == 1 && ControllerMappings.gyroAimStick() == ControllerMappings.GYRO_STICK_LEFT)
        gyroVecX = gx; gyroVecY = gy
        gyroCombineActive = gx != 0f || gy != 0f
        emitCombinedSticks()
    }

    /** Re-drive BOTH P1 sticks from their last physical vector plus the gyro addend
     *  on the target side, then flush once. Re-contributing the NON-target stick is
     *  what stops flushAnalogAxes' release pass from dropping it when only the gyro
     *  moved (single owner of the analog codes = the shared merge layer). flush only
     *  writes codes whose value changed, so an unchanged stick costs nothing. */
    private fun emitCombinedSticks() {
        val gxL = if (gyroCombineLeft) gyroVecX else 0f
        val gyL = if (gyroCombineLeft) gyroVecY else 0f
        val gxR = if (gyroCombineLeft) 0f else gyroVecX
        val gyR = if (gyroCombineLeft) 0f else gyroVecY
        accumStickRadial(lastPhysStickX[0] + gxL, lastPhysStickY[0] + gyL, true,  111, 113, 112, 110)
        accumStickRadial(lastPhysStickX[1] + gxR, lastPhysStickY[1] + gyR, false, 121, 123, 122, 120)
        flushAnalogAxes(0)
    }

    /** Route one physical stick's two axes to the PS2 pad per [mode]: native analog
     *  stick (default), thresholded digital D-pad / face presses, or per-direction
     *  CUSTOM binds. [leftStick] selects which stick's CUSTOM binds to read. */
    private fun dispatchStick(
        event: MotionEvent, mode: ControllerMappings.StickMode,
        axisX: Int, axisY: Int,
        aXPos: Int, aXNeg: Int, aYPos: Int, aYNeg: Int,
        leftStick: Boolean, port: Int,
    ) {
        // Read the raw axis values once, then apply the per-stick axis correction
        // (swap X/Y first, then invert each) BEFORE any mode dispatch — so it fixes
        // pads that read rotated/mirrored ("down is up, left is right") in Analog,
        // Face and Custom modes alike.
        var vx = event.getAxisValue(axisX)
        var vy = event.getAxisValue(axisY)
        if (ControllerMappings.stickSwapXY(leftStick)) { val t = vx; vx = vy; vy = t }
        if (ControllerMappings.stickInvertX(leftStick)) vx = -vx
        if (ControllerMappings.stickInvertY(leftStick)) vy = -vy
        // A direction bound in Button mapping (a "(send)" row) drives only that binding, in
        // dispatchStickDirBindings. Driving the stick's own direction as well sent both at once:
        // swapping the right stick's left and right that way put R-Left and R-Right on the same
        // axis together, and they cancelled out (ARMSX2 #604).
        if (vx < 0f && stickDirBound(leftStick, ControllerMappings.StickDir.LEFT, port)) vx = 0f
        if (vx > 0f && stickDirBound(leftStick, ControllerMappings.StickDir.RIGHT, port)) vx = 0f
        if (vy < 0f && stickDirBound(leftStick, ControllerMappings.StickDir.UP, port)) vy = 0f
        if (vy > 0f && stickDirBound(leftStick, ControllerMappings.StickDir.DOWN, port)) vy = 0f
        when (mode) {
            ControllerMappings.StickMode.ANALOG -> {
                // Radial shaping into the merge layer (flushAnalogAxes writes once
                // per event, after every contributor has been folded in).
                // P1 (port 0): remember this stick's PHYSICAL vector and, when the
                // gyro is driving THIS stick, sum the gyro's signed addend on top so
                // coarse stick aim + fine gyro adjust simultaneously (onGyroAnalog).
                // Stored value is pre-gyro so the sensor path can add gyro cleanly.
                var sx = vx; var sy = vy
                if (port == 0) {
                    val si = if (leftStick) 0 else 1
                    lastPhysStickX[si] = vx; lastPhysStickY[si] = vy
                    if (gyroCombineActive && gyroCombineLeft == leftStick) { sx += gyroVecX; sy += gyroVecY }
                }
                accumStickRadial(sx, sy, leftStick, aXPos, aXNeg, aYPos, aYNeg)
                if (leftStick && ControllerMappings.dpadAsLeftStick()) {
                    // Fold the physical D-pad (HAT) into the left stick so the
                    // D-pad drives analog movement — full deflection, unshaped
                    // (a d-pad press is digital). The HAT is gated out of
                    // dispatchDpadCombined while this is on.
                    val hx = event.getAxisValue(MotionEvent.AXIS_HAT_X)
                    val hy = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
                    if (hx > STICK_DEAD) accumAnalog(aXPos, hx) else if (hx < -STICK_DEAD) accumAnalog(aXNeg, -hx)
                    if (hy > STICK_DEAD) accumAnalog(aYPos, hy) else if (hy < -STICK_DEAD) accumAnalog(aYNeg, -hy)
                }
            }
            ControllerMappings.StickMode.FACE -> {
                sendAxisDigital(vx, posCode = 97, negCode = 99, port = port)  // Circle / Square (right/left)
                sendAxisDigital(vy, posCode = 96, negCode = 100, port = port) // Cross / Triangle (down/up)
            }
            ControllerMappings.StickMode.DPAD -> {
                // "Stick as D-pad" preset (opt-in; the nightly's default for Joy-Cons).
                // The bit-writes happen in dispatchDpadCombined — the single, change-
                // tracked d-pad owner, keyed off stickModeFor(...)==DPAD — so a DPAD
                // stick and the physical HAT can never release each other. The swap/
                // invert correction above still applied; dispatchDpadCombined re-reads
                // the raw axes for the fold. Nothing to emit here by design.
            }
            ControllerMappings.StickMode.CUSTOM -> {
                // Each direction is bound to any PS2 button (per-player). D-pad targets
                // (19-22) are owned by dispatchDpadCombined() (avoids the release race);
                // emitCustom keeps analog targets proportional, others thresholded.
                emitCustom(ControllerMappings.customStickCode(leftStick, ControllerMappings.StickDir.RIGHT, port),
                    if (vx > 0f) vx else 0f, port, leftStick)
                emitCustom(ControllerMappings.customStickCode(leftStick, ControllerMappings.StickDir.LEFT, port),
                    if (vx < 0f) -vx else 0f, port, leftStick)
                emitCustom(ControllerMappings.customStickCode(leftStick, ControllerMappings.StickDir.DOWN, port),
                    if (vy > 0f) vy else 0f, port, leftStick)
                emitCustom(ControllerMappings.customStickCode(leftStick, ControllerMappings.StickDir.UP, port),
                    if (vy < 0f) -vy else 0f, port, leftStick)
            }
        }
    }

    // CUSTOM stick directions bound to an ARMSX2 hotkey are edge-triggered: this tracks
    // which hotkey codes are currently held past the threshold, per port, so each
    // crossing fires exactly once (re-armed on release).
    private val stickHotkeyHeld = Array(8) { HashSet<Int>() } // per unified pad slot (multitap)

    /** Fire any SysHotkey bound (Hotkeys tab) to a stick DIRECTION, edge-triggered. The
     *  stick still drives the pad, so this is meant for sticks/directions a game doesn't
     *  use. Reuses [stickHotkeyHeld] — the reserved 1000+ stick-hotkey keycodes don't
     *  collide with the Custom-mode 300+ codes also tracked there. */
    private fun fireStickHotkeys(ev: MotionEvent, port: Int) {
        fireStickHotkeyAxis(ev, MotionEvent.AXIS_X, MotionEvent.AXIS_Y, true, port)
        val (hkRightX, hkRightY) = rightStickAxes(ev.deviceId)
        fireStickHotkeyAxis(ev, hkRightX, hkRightY, false, port)
    }
    private fun fireStickHotkeyAxis(ev: MotionEvent, axisX: Int, axisY: Int, left: Boolean, port: Int) {
        val x = ev.getAxisValue(axisX)
        val y = ev.getAxisValue(axisY)
        val held = stickHotkeyHeld[port]
        val dirs = arrayOf(
            ControllerMappings.StickDir.UP to -y, ControllerMappings.StickDir.DOWN to y,
            ControllerMappings.StickDir.LEFT to -x, ControllerMappings.StickDir.RIGHT to x,
        )
        for ((dir, value) in dirs) {
            val code = ControllerMappings.stickHotkeyKeyCode(left, dir)
            if (value > STICK_DIGITAL_THRESHOLD) {
                // Mirror the held direction into heldKeys so it can serve as the
                // MODIFIER of a stick+button combo hotkey (dispatchKeyEvent's
                // matchHotkey consults heldKeys when the button arrives).
                heldKeys.add(code)
                if (held.add(code)) {
                    // Edge: fire a hotkey with this direction as its MAIN key —
                    // combo-aware (e.g. "hold Select + push R-Stick Up"), falling
                    // back to a plain single-direction binding.
                    ControllerMappings.matchHotkey(code, heldKeys)?.let { runStickHotkey(it) }
                }
            } else {
                heldKeys.remove(code)
                held.remove(code)
            }
        }
    }

    /** Fire an ARMSX2 hotkey from a non-key source (a CUSTOM stick direction crossing
     *  its threshold — edge-triggered, treated as a single press). Hold-type hotkeys
     *  (FAST_FORWARD hold, PRESSURE_MOD) are no-ops here — a stick edge has no hold
     *  semantics; the rest mirror the one-shot actions in dispatchKeyEvent. */
    private fun runStickHotkey(h: ControllerMappings.SysHotkey) {
        when (h) {
            ControllerMappings.SysHotkey.MENU -> InGameOverlay.toggle()
            ControllerMappings.SysHotkey.SCREENSHOT -> com.armsx2.Screenshots.capture(applicationContext)
            ControllerMappings.SysHotkey.SAVE_STATE -> {
                val slot = currentSaveSlot.value
                kotlin.concurrent.thread { runCatching { NativeApp.saveStateToSlot(slot) } }
            }
            ControllerMappings.SysHotkey.LOAD_STATE -> {
                val slot = currentSaveSlot.value
                kotlin.concurrent.thread { runCatching { NativeApp.loadStateFromSlot(slot) } }
            }
            ControllerMappings.SysHotkey.CYCLE_SLOT -> cycleSaveSlot()
                // TEXTURE_DUMP hotkey removed: PCSX2 texture dumping.
            ControllerMappings.SysHotkey.GYRO_TOGGLE -> toggleGyro()
            ControllerMappings.SysHotkey.PRESSURE_MOD_TOGGLE -> togglePressureModifier()
            ControllerMappings.SysHotkey.TURBO_TOGGLE -> toggleTurbo()
            // GYRO_HOLD needs key up/down edges, which this edge-triggered path (stick
            // directions / combos) doesn't provide — behave as a toggle here rather than
            // latching gyro on with no release.
            ControllerMappings.SysHotkey.GYRO_HOLD -> toggleGyro()
            ControllerMappings.SysHotkey.GYRO_RECENTER -> recenterGyro()
            ControllerMappings.SysHotkey.RES_UP -> stepResolution(1)
            ControllerMappings.SysHotkey.RES_DOWN -> stepResolution(-1)
                // ACHIEVEMENTS hotkey removed: no PS3 RetroAchievements.
            ControllerMappings.SysHotkey.CLOSE_GAME -> askHotkey(HotkeyQuestion.CLOSE)
            ControllerMappings.SysHotkey.QUIT_APP -> askHotkey(HotkeyQuestion.QUIT)
            ControllerMappings.SysHotkey.CLOSE_GAME_NOW -> closeGame()
            ControllerMappings.SysHotkey.QUIT_APP_NOW -> exitApp()
            ControllerMappings.SysHotkey.SAVE_AND_EXIT -> closeGame(saveAutosave = true)
            ControllerMappings.SysHotkey.RESET_GAME -> askHotkey(HotkeyQuestion.RESTART)
            ControllerMappings.SysHotkey.TOGGLE_OSD -> hotkeyToast(InGameOverlay.cycleOsd())
            ControllerMappings.SysHotkey.TOGGLE_KEYBOARD -> toggleSoftKeyboard()
            // Hold-type hotkeys have no one-shot stick-edge meaning, and the speed actions
            // are unsupported on this core (SysHotkey.supported = false).
            ControllerMappings.SysHotkey.FAST_FORWARD,
            ControllerMappings.SysHotkey.FAST_FORWARD_TOGGLE,
            ControllerMappings.SysHotkey.SLOW_DOWN,
            ControllerMappings.SysHotkey.PRESSURE_MOD -> {}
        }
    }

    /** Emit one CUSTOM stick-direction binding given its 0..1 deflection [mag]
     *  toward that direction. D-pad codes (19-22) are skipped — dispatchDpadCombined
     *  owns them; analog codes (110-123) stay proportional; others are thresholded. */
    private fun emitCustom(code: Int, mag: Float, port: Int, srcLeft: Boolean) {
        // Bound to an ARMSX2 hotkey? Edge-trigger it (fire once on threshold crossing,
        // re-arm on release) instead of sending a PS2 button.
        ControllerMappings.hotkeyForStickCode(code)?.let { hk ->
            val held = stickHotkeyHeld[port]
            if (mag > STICK_DIGITAL_THRESHOLD) {
                if (held.add(code)) runStickHotkey(hk)
            } else {
                held.remove(code)
            }
            return
        }
        if (code in 19..22) return
        if (code in 110..123) {
            // Analog target: shape with the SOURCE stick's feel settings (the stick
            // being physically moved), and contribute to the merge layer instead of
            // writing directly, so a CUSTOM direction can't fight the other stick's
            // ANALOG writer (or a trigger/button bound to the same direction).
            val m = shapeStickMag(mag, srcLeft)
            accumAnalog(code, m)
        } else {
            NativeApp.setPadButtonForPort(port, code, 32767, mag > STICK_DIGITAL_THRESHOLD)
        }
    }

    /** Stick-as-button: press [posCode] / [negCode] once the axis passes the digital
     *  threshold. setPadButton is a state set, so re-sending the same state is a no-op. */
    // [v] is the already-corrected axis value (swap/invert applied by dispatchStick).
    private fun sendAxisDigital(v: Float, posCode: Int, negCode: Int, port: Int) {
        NativeApp.setPadButtonForPort(port, posCode, 32767, v > STICK_DIGITAL_THRESHOLD)
        NativeApp.setPadButtonForPort(port, negCode, 32767, v < -STICK_DIGITAL_THRESHOLD)
    }

    // D-pad codes (19-22) THIS function last pressed, so it releases only its own
    // presses. Owns the D-pad from ALL non-KeyEvent sources: the physical HAT, a
    // stick in DPAD mode, and any CUSTOM stick direction bound to a D-pad code.
    // PER-PORT (index = player) so P1 and P2 D-pad presses can't release each other.
    private val dpadOwnHeld = Array(8) { HashSet<Int>() } // per unified pad slot (multitap)

    /** True when any CUSTOM-mode stick has a direction bound to a D-pad code, for
     *  the given player. */
    private fun customTargetsDpad(port: Int): Boolean {
        for (isLeft in booleanArrayOf(true, false)) {
            if (ControllerMappings.stickModeFor(isLeft, port) != ControllerMappings.StickMode.CUSTOM) continue
            for (dir in ControllerMappings.StickDir.values())
                if (ControllerMappings.customStickCode(isLeft, dir, port) in 19..22) return true
        }
        return false
    }

    /** Drive the PS2 D-pad from every non-KeyEvent source that can map to it — the
     *  physical HAT, a stick in DPAD mode, and CUSTOM directions bound to a D-pad
     *  code — through ONE change-tracked owner. Writing all four codes every event
     *  (the old approach) released a held direction whenever the stick re-centered
     *  or another stick emitted an event; tracking our own presses avoids that and
     *  never clobbers a physical D-pad arriving as KeyEvents. */
    private fun dispatchDpadCombined(ev: MotionEvent, port: Int) {
        val held = dpadOwnHeld[port]
        // When the D-pad drives the left stick, the HAT is folded into the stick
        // in dispatchStick — ignore it here so it doesn't ALSO press the d-pad.
        val dpadAsStick = ControllerMappings.dpadAsLeftStick()
        val hatX = if (dpadAsStick) 0f else ev.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hatY = if (dpadAsStick) 0f else ev.getAxisValue(MotionEvent.AXIS_HAT_Y)
        val hatActive = hatX != 0f || hatY != 0f
        // "Stick as D-pad" preset (StickMode.DPAD, opt-in): a stick in DPAD mode drives
        // the PS2 d-pad through THIS single change-tracked owner (folded via foldStick
        // below) so it can never release — or be released by — the physical HAT. Left
        // stick = AXIS_X/Y, right = AXIS_Z/RZ. dispatchStick's DPAD branch is a no-op by
        // design so there is exactly one writer. The combined owner also still handles
        // the physical HAT and CUSTOM directions bound to a d-pad code.
        val leftDpad = ControllerMappings.stickModeFor(true, port) == ControllerMappings.StickMode.DPAD
        val rightDpad = ControllerMappings.stickModeFor(false, port) == ControllerMappings.StickMode.DPAD
        // Nothing we own could be active → release what we hold and bail, so we
        // never touch the D-pad bits a KeyEvent-style physical D-pad drives.
        if (!hatActive && !leftDpad && !rightDpad && !customTargetsDpad(port)) {
            if (held.isNotEmpty()) {
                held.forEach { NativeApp.setPadButtonForPort(port, it, 0, false) }
                held.clear()
            }
            return
        }
        // HAT → D-pad only when that direction is still bound. The physical HAT never
        // flows through the keycode binding path (it arrives as a motion axis), so
        // clearing/reassigning a D-pad direction in the Pad tab was previously ignored
        // here. The custom-stick→D-pad fold below is a SEPARATE binding and stays
        // active even when the physical D-pad is cleared.
        val dpRightBound = ControllerMappings.targetForPhysical(KeyEvent.KEYCODE_DPAD_RIGHT, port) != null
        val dpLeftBound = ControllerMappings.targetForPhysical(KeyEvent.KEYCODE_DPAD_LEFT, port) != null
        val dpDownBound = ControllerMappings.targetForPhysical(KeyEvent.KEYCODE_DPAD_DOWN, port) != null
        val dpUpBound = ControllerMappings.targetForPhysical(KeyEvent.KEYCODE_DPAD_UP, port) != null
        var right = hatX > 0.5f && dpRightBound
        var left = hatX < -0.5f && dpLeftBound
        var down = hatY > 0.5f && dpDownBound
        var up = hatY < -0.5f && dpUpBound

        fun foldStick(axisX: Int, axisY: Int) {
            val x = ev.getAxisValue(axisX)
            val y = ev.getAxisValue(axisY)
            right = right || x > STICK_DIGITAL_THRESHOLD
            left = left || x < -STICK_DIGITAL_THRESHOLD
            down = down || y > STICK_DIGITAL_THRESHOLD
            up = up || y < -STICK_DIGITAL_THRESHOLD
        }
        val (foldRightX, foldRightY) = rightStickAxes(ev.deviceId)
        if (leftDpad) foldStick(MotionEvent.AXIS_X, MotionEvent.AXIS_Y)
        if (rightDpad) foldStick(foldRightX, foldRightY)

        // Fold CUSTOM directions that target a D-pad code so they share this owner.
        fun foldCustom(isLeft: Boolean, axisX: Int, axisY: Int) {
            if (ControllerMappings.stickModeFor(isLeft, port) != ControllerMappings.StickMode.CUSTOM) return
            val x = ev.getAxisValue(axisX)
            val y = ev.getAxisValue(axisY)
            fun mark(dir: ControllerMappings.StickDir, active: Boolean) {
                if (!active) return
                when (ControllerMappings.customStickCode(isLeft, dir, port)) {
                    22 -> right = true
                    21 -> left = true
                    20 -> down = true
                    19 -> up = true
                }
            }
            mark(ControllerMappings.StickDir.RIGHT, x > STICK_DIGITAL_THRESHOLD)
            mark(ControllerMappings.StickDir.LEFT, x < -STICK_DIGITAL_THRESHOLD)
            mark(ControllerMappings.StickDir.DOWN, y > STICK_DIGITAL_THRESHOLD)
            mark(ControllerMappings.StickDir.UP, y < -STICK_DIGITAL_THRESHOLD)
        }
        foldCustom(true, MotionEvent.AXIS_X, MotionEvent.AXIS_Y)
        foldCustom(false, foldRightX, foldRightY)

        // Write only on change so a resting stick's motion stream can't re-release
        // a direction the physical D-pad is also holding.
        fun apply(code: Int, on: Boolean) {
            val was = held.contains(code)
            if (on == was) return
            NativeApp.setPadButtonForPort(port, code, if (on) 32767 else 0, on)
            if (on) held.add(code) else held.remove(code)
        }
        apply(22, right) // D-pad right
        apply(21, left)  // D-pad left
        apply(20, down)  // D-pad down
        apply(19, up)    // D-pad up
    }

    /** Does this device actually report the given motion axis? InputDevice.getDevice is a
     *  binder call and motion events arrive far too often to query per event, hence the cache. */
    private val axisPresenceCache = HashMap<Long, Boolean>()
    private fun deviceHasAxis(deviceId: Int, axis: Int): Boolean {
        // A pad delivered over USB has no InputDevice to ask: it says which axes it sends.
        com.armsx2.input.UsbPadInput.hasAxis(deviceId, axis)?.let { return it }
        com.armsx2.input.SonyPadLayout.hasAxis(deviceId, axis)?.let { return it }
        if (axis < 0) return false
        return axisPresenceCache.getOrPut((deviceId.toLong() shl 32) or (axis.toLong() and 0xffffffffL)) {
            runCatching { InputDevice.getDevice(deviceId)?.getMotionRange(axis) }.getOrNull() != null
        }
    }

    private fun sendTrigger(event: MotionEvent, axisA: Int, axisB: Int, code: Int, port: Int, axisC: Int = -1) {
        // A pad with NO analog trigger axis at all — a Nintendo Switch Pro Controller, or an
        // 8BitDo Pro in Switch mode, which enumerates as one (vendor 0x057e) — delivers L2/R2
        // ONLY as KEYCODE_BUTTON_L2/R2 key events. Its axis list is just X/Y, Z/RZ and the HAT.
        //
        // Reading the absent trigger axes yields 0.0, so the lines below wrote "trigger
        // released" on EVERY motion event. Hold R2 and move the stick and the stick's own
        // motion event cancelled the held trigger — "R2 and the stick can't be used at the
        // same time", which kills racing games. Buttons were unaffected because nothing on the
        // motion path writes them; only L2/R2 have a motion-side writer. Same shape as the
        // D-pad "last write wins" bug handled in dispatchDpadCombined.
        //
        // When the device has none of these axes, leave the key path in sole charge.
        if (!deviceHasAxis(event.deviceId, axisA) && !deviceHasAxis(event.deviceId, axisB) &&
            !deviceHasAxis(event.deviceId, axisC))
            return

        // Pads report L2/R2 on AXIS_*TRIGGER or on AXIS_BRAKE/GAS — take the higher of
        // the two, clamping negatives (some non-Xbox pads idle an unused trigger axis at
        // -1). Then apply the SMALL trigger deadzone and re-normalize the remaining range
        // to 0..1, so pressure ramps smoothly from zero to full instead of flicking on/off
        // around the old hard 15% stick-deadzone boundary (the jitter non-Xbox pads showed)
        // — and the low 15% of travel is no longer wasted.
        // Honor the L2/R2 binding: triggers arrive as motion axes, never through the
        // keycode binding path, so clearing/remapping them in the Pad tab was ignored.
        // Resolve the physical trigger keycode to its mapped PS2 target — null = cleared,
        // so the trigger is disabled; otherwise drive the resolved (possibly remapped) code.
        val raw = maxOf(
            maxOf(event.getAxisValue(axisA), event.getAxisValue(axisB)),
            if (axisC >= 0) event.getAxisValue(axisC) else 0f,
        ).coerceIn(0f, 1f)
        // Until this side's axis has moved on this controller, its L2/R2 keys are in charge
        // (liveTriggerAxes), and writing "released" here on every stick event would cancel a held
        // key press, the same shape as the no-axis case above.
        val left = code == KeyEvent.KEYCODE_BUTTON_L2
        if (!triggerAxisLive(event.deviceId, left)) {
            if (raw <= TRIGGER_DEAD) return
            liveTriggerAxes.add(liveTriggerKey(event.deviceId, left))
        }
        val target = ControllerMappings.targetForPhysical(code, port) ?: return
        val out = if (raw <= TRIGGER_DEAD) 0f else (raw - TRIGGER_DEAD) / (1f - TRIGGER_DEAD)
        if (target in 110..123) {
            // Trigger bound to a PS2 STICK direction ("(send)" rows): contribute the
            // proportional pressure to the merge layer so it can't be released by
            // the target stick's own (resting) ANALOG writer in the same event.
            accumAnalog(target, out)
        } else if (target in com.armsx2.input.MotionButtons.CODES) {
            // A trigger mapped to a motion action: held past the dead zone, released below it.
            com.armsx2.input.MotionButtons.onKey(port, target, out > 0f)
        } else {
            // coerceAtLeast(1) because range 0 is the input layer's "full press"
            // convention: the lightest real squeeze floors to 0 here, which would
            // otherwise be delivered as a FULL press -- the exact opposite of the
            // half-press these games want.
            val range = if (out > 0f) (out * 32767).toInt().coerceAtLeast(1) else 0
            NativeApp.setPadButtonForPort(port, target, range, out > 0f)
        }
    }

    /** 0..1 travel on the [left]/right trigger, read from the axes gameplay reads (the ones
     *  dispatchGenericMotionEvent hands sendTrigger): the highest of them, negatives clamped (some
     *  pads idle an unused trigger axis at -1). Returns **-1 when the pad has no trigger axis on
     *  that side**, which is not the same as one resting at zero: a Switch Pro Controller sends
     *  L2/R2 as key events only, and its absent axes read 0.0. */
    private fun triggerTravel(ev: MotionEvent, left: Boolean): Float {
        val a = if (left) MotionEvent.AXIS_LTRIGGER else MotionEvent.AXIS_RTRIGGER
        val b = if (left) MotionEvent.AXIS_BRAKE else MotionEvent.AXIS_GAS
        val c = if (left) leftTriggerExtraAxis(ev.deviceId) else rightTriggerExtraAxis(ev.deviceId)
        if (!deviceHasAxis(ev.deviceId, a) && !deviceHasAxis(ev.deviceId, b) &&
            !deviceHasAxis(ev.deviceId, c))
            return -1f
        return maxOf(
            maxOf(ev.getAxisValue(a), ev.getAxisValue(b)),
            if (c >= 0) ev.getAxisValue(c) else 0f,
        ).coerceIn(0f, 1f)
    }

    /**
     * Whether this joystick event is someone actually using the controller: a stick pushed past
     * halfway, a trigger past halfway, or a HAT (d-pad) direction.
     *
     * Auto mode hides the touch controls when a controller is used, and it took ANY joystick event
     * as use. Pads send those at rest too, from a stick that drifts or a controller clipped to the
     * phone reporting its resting noise, so the controls kept disappearing on someone who was only
     * touching the screen. Reads the same axes the pad does (rightStickAxes, triggerTravel), so a
     * pad that idles a trigger axis at -1 does not read as held.
     */
    private fun isDeliberateControllerMotion(ev: MotionEvent): Boolean {
        if (ev.getAxisValue(MotionEvent.AXIS_HAT_X) != 0f || ev.getAxisValue(MotionEvent.AXIS_HAT_Y) != 0f) return true
        val (rightX, rightY) = rightStickAxes(ev.deviceId)
        if (hypot(ev.getAxisValue(MotionEvent.AXIS_X), ev.getAxisValue(MotionEvent.AXIS_Y)) >= STICK_DIGITAL_THRESHOLD) return true
        if (hypot(ev.getAxisValue(rightX), ev.getAxisValue(rightY)) >= STICK_DIGITAL_THRESHOLD) return true
        return triggerTravel(ev, left = true) > TRIGGER_DIGITAL_THRESHOLD ||
            triggerTravel(ev, left = false) > TRIGGER_DIGITAL_THRESHOLD
    }

    /** Set in onPause when the screen goes off (a real sleep), consumed in onResume so the sleep
     *  chime is paired with a wake chime + a brief "Welcome Back!" — never on a plain background. */
    private var wasAsleep = false

    /** Frees a pad's slot in PadRouter when its controller is unplugged / power-cycled, so a
     *  re-enumerated device (a NEW deviceId after AYANEO sleep/wake) re-claims Player 1 instead of
     *  the stale dead id owning it and shunting gameplay to an un-armed pad (#394). Registered in
     *  onCreate and kept alive across pause so the wake-time remove/add is caught. */
    private val inputDeviceListener = object : android.hardware.input.InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) {
            com.armsx2.input.SonyPadLayout.forget(deviceId)
        }
        override fun onInputDeviceChanged(deviceId: Int) {
            com.armsx2.input.SonyPadLayout.forget(deviceId)
        }
        override fun onInputDeviceRemoved(deviceId: Int) {
            com.armsx2.input.SonyPadLayout.forget(deviceId, removed = true)
            com.armsx2.input.PadRouter.forgetDevice(deviceId)
            com.armsx2.input.PadPreview.onRemoved(deviceId)
        }
    }

    // The app's side of its own lifecycle, written to ARMSX3.log. A tester's game kept closing to
    // the home screen, and the log showed only Android removing the surface and our shutdown after
    // it, so it could not say why. Now it records whether Android paused, stopped or finished the
    // activity, Home or Recents, a system window taking focus, Android's memory warnings, who
    // called finish(), and at the next start how Android says the previous run ended. Before the
    // core is loaded a line is dropped.
    private fun logLifecycle(event: String) {
        runCatching { com.armsx3.core.ARMSX3.instance.logAndroid("app: $event") }
    }

    /** Where a finish came from: the first frames past this class's own finish overrides. */
    private fun finishCaller(): String =
        Throwable().stackTrace.drop(2).take(3)
            .joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }

    override fun finish() {
        logLifecycle("finish() called from ${finishCaller()}")
        super.finish()
    }

    override fun finishAndRemoveTask() {
        logLifecycle("finishAndRemoveTask() called from ${finishCaller()}")
        super.finishAndRemoveTask()
    }

    override fun onUserLeaveHint() {
        // Android's own hint, before onPause, that the user pressed Home or Recents
        logLifecycle("the user is leaving the app (Home or Recents)")
        super.onUserLeaveHint()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        logLifecycle(
            if (hasFocus) "window has focus again"
            else "window lost focus (a dialog, the notification shade or another window is on top)",
        )
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // ComponentCallbacks2.TRIM_MEMORY_* by value: several are deprecated, all are still sent
        val name = when (level) {
            5 -> "running moderate"
            10 -> "running low"
            15 -> "running critical"
            20 -> "UI hidden"
            40 -> "background"
            60 -> "moderate"
            80 -> "complete"
            else -> "level"
        }
        logLifecycle("Android memory warning: $name ($level)")
    }

    override fun onLowMemory() {
        super.onLowMemory()
        logLifecycle("Android says memory is low (onLowMemory)")
    }

    /** Once per process: an activity recreated by a configuration change starts the core again. */
    private object PreviousExit {
        @Volatile var logged = false
    }

    /** How the previous run of the app ended, as Android recorded it. Once the core is up. */
    private fun logPreviousExit() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || PreviousExit.logged) return
        PreviousExit.logged = true
        runCatching {
            val info = getSystemService(android.app.ActivityManager::class.java)
                ?.getHistoricalProcessExitReasons(packageName, 0, 1)?.firstOrNull() ?: return
            // ApplicationExitInfo.REASON_* by value: the last three need a newer SDK than the floor
            val reason = when (info.reason) {
                1 -> "the app exited by itself"
                2 -> "killed by signal ${info.status}"
                3 -> "killed by Android for low memory"
                4 -> "crashed (Java)"
                5 -> "crashed (native)"
                6 -> "not responding (ANR)"
                7 -> "failed to start"
                8 -> "a permission changed"
                9 -> "excessive resource use"
                10 -> "the user removed it (Recents or force stop)"
                11 -> "the user stopped it"
                12 -> "a process it depends on died"
                13 -> "other"
                14 -> "frozen by Android"
                15 -> "its package state changed"
                16 -> "it was updated"
                else -> "unknown"
            }
            val at = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date(info.timestamp))
            logLifecycle(
                "the previous run ended $at: $reason (reason ${info.reason}, status ${info.status}, " +
                    "importance ${info.importance}, pss ${info.pss / 1024} MB, rss ${info.rss / 1024} MB)" +
                    (info.description?.let { ", Android says \"$it\"" } ?: ""),
            )
        }
    }

    override fun onPause() {
        logLifecycle(
            "paused, finishing=$isFinishing, screen on=" +
                (getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager)?.isInteractive,
        )
        // A window TV mode replaced: it pauses after the new one on the TV has resumed, so the app
        // is not leaving and the music, menus and game must carry on.
        if (instance !== this || TvMode.isReplaced(this)) { super.onPause(); return }
        // Take the second-display panel down with the app. A Presentation is not torn down by the
        // activity stopping, so it otherwise stayed on the external screen while the user was off
        // doing something else (reported).
        runCatching { com.armsx2.SecondScreen.setForeground(applicationContext, false) }
        // DS-lid-style chime when the SCREEN is going off (device sleeping) — gated on isInteractive
        // so a plain background (home / recents, screen still on) stays silent. Fires before we pause
        // audio below so the blip is heard as the device sleeps.
        if ((getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager)?.isInteractive == false) {
            wasAsleep = true
            com.armsx2.MenuSfx.play(com.armsx2.MenuSfx.Event.SLEEP)
        }
        com.armsx2.navigation.UiNavigator.drawerOpen.value = false
        // Mark backgrounded BEFORE opening the overlay below. open() sets overlayVisible = true,
        // which re-fires the pause-music LaunchedEffect — and without this flag already false, that
        // effect would call start() and play the track on the OS home screen. setForeground(false)
        // also pauses whatever is currently playing.
        com.armsx2.PauseMusic.setForeground(false)
        // The avatar picker's track too, before LibraryMusic.pause() below: it hands that one its
        // share back when the picker is already closing, and the pause then holds it
        com.armsx2.AvatarMusic.setForeground(false)
        // Leaving the app (home / recents / slide-out) while a game is running:
        // open the pause OVERLAY instead of a silent pause. A bare pause left
        // users staring at a frozen game with no obvious way back — they had to
        // know to open the menu and tap Resume. open() pauses the VM AND shows
        // the pause menu, so returning lands straight on the Resume button.
        // No-op if the overlay is already up (it already paused the game).
        if (eState.value == EmuState.RUNNING)
            InGameOverlay.open()
        // Persist Vulkan pipeline cache before Android can reap the process.
        // ~VKShaderCache only fires on a clean device teardown, but swipe-kill
        // / OOM-kill skip that path — every cold launch would otherwise
        // re-compile every TFX pipeline from scratch. No-op on OpenGL.
        NativeApp.flushShaderCache()
        // PGO instrument build: flush profile counters so a profiling run survives
        // an Android process kill. No-op in normal builds.
        runCatching { NativeApp.dumpPgoProfile() }
        // Library music must not keep playing out of a backgrounded app — it would sound
        // like the emulator ignoring the home button. Paused, not stopped, so returning
        // to the library picks it back up, and held paused until onResume: XMB mode's music
        // hands the track back as it stops, which is exactly when the app is leaving.
        com.armsx2.LibraryMusic.setForeground(false)
        // The XMB's boot sound plays its ten seconds out past the animation; leaving fades it.
        com.armsx2.ui.xmb.XmbBootMusic.skip()
        // Pause-menu track was already paused by setForeground(false) at the top of onPause.
        super.onPause()
    }

    // Stopped, not paused: a split-screen or picture-in-picture app is paused but still in sight.
    // Out of sight a locked device can sit for hours with the app on top, which Android never
    // freezes, so everything that polls slows down until onStart (#196).
    // While the app is in sight, a game whose RPCN session is signed in gets that session kept
    // reachable in the background (OnlineSession). Watched from here because Android lets a
    // foreground service start only from the foreground; the game stopping releases it. The same
    // watch puts up the banner for an RPCN invite to that game (RpcnInviteNotice), and the one for
    // a game that stopped because a thread of it died (GameErrorNotice).
    private var onlineSessionWatch: Job? = null

    override fun onStart() {
        super.onStart()
        logLifecycle("started")
        // Underclocking holds only while ARMSX3 is in front (AynClocks).
        AynClocks.onForeground(this, true)
        runCatching { NativeApp.setAppBackgrounded(false) }
        com.armsx2.DiscordPresence.setForeground(true)
        com.armsx2.input.MicDevices.watch(applicationContext)
        com.armsx2.input.UsbPassthrough.watch(applicationContext)
        onlineSessionWatch?.cancel()
        onlineSessionWatch = lifecycleScope.launch {
            while (true) {
                // A reason left from a game already stopped is that game's, and goes with it
                val gameError = withContext(Dispatchers.IO) { com.armsx3.Rpcs3Bridge.takeGameError() }
                if (eState.value != EmuState.STOPPED) {
                    if (gameError.isNotBlank()) com.armsx2.ui.emulation.GameErrorNotice.show(gameError)

                    // Some of the game's graphics failed on Qualcomm's own driver: suggest Turnip
                    if (withContext(Dispatchers.IO) { com.armsx3.Rpcs3Bridge.takeDriverHint() }) {
                        com.armsx2.ui.emulation.GameErrorNotice.showDriverHint()
                    }

                    // Off the main thread: peek_instance waits out a client being torn down
                    val invites = withContext(Dispatchers.IO) {
                        if (com.armsx3.Rpcs3Bridge.rpcnSignedIn()) com.armsx3.Rpcs3Bridge.rpcnGetInvites() else null
                    }

                    if (invites != null) {
                        com.armsx2.online.OnlineSession.keepAlive(applicationContext)
                        val parsed = com.armsx2.ui.settings.parseRpcnInvites(invites)
                        com.armsx2.ui.friends.RpcnInviteNotice.update(parsed)
                        com.armsx2.ui.xmb.XmbRpcn.invites.value = parsed

                        // A friend request, told in XMB mode as the console tells it (XmbNotices)
                        if (com.armsx2.ui.xmb.XmbMode.active.value) {
                            val friends = com.armsx2.ui.settings.parseRpcnFriends(
                                withContext(Dispatchers.IO) { com.armsx3.Rpcs3Bridge.rpcnGetFriends() },
                            )
                            if (friends.signedIn) com.armsx2.ui.friends.RpcnRequestNotice.update(friends.received)
                        }
                    }
                } else {
                    com.armsx2.ui.friends.RpcnInviteNotice.reset()
                    com.armsx2.ui.emulation.GameErrorNotice.clear()
                }
                delay(2_000)
            }
        }
    }

    override fun onStop() {
        logLifecycle("stopped, finishing=$isFinishing")
        // A window TV mode replaced (the app now runs in a new one on the TV): the app is not
        // going to the background, so nothing here applies.
        if (instance !== this || TvMode.isReplaced(this)) { super.onStop(); return }
        // Out of sight, so any underclock is lifted; onStart applies it again.
        AynClocks.onForeground(this, false)
        onlineSessionWatch?.cancel()
        onlineSessionWatch = null
        runCatching { NativeApp.setAppBackgrounded(true) }
        com.armsx2.DiscordPresence.setForeground(false)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        logLifecycle("resumed")
        runCatching { com.armsx2.SecondScreen.setForeground(applicationContext, true) }
        TvMode.refresh(this)
        // Woke from a real sleep (paired with the onPause sleep chime): play the wake chime + a brief
        // top-left "Welcome Back!". A plain background return never set wasAsleep, so this only fires
        // after an actual screen-off sleep.
        if (wasAsleep) {
            wasAsleep = false
            com.armsx2.MenuSfx.play(com.armsx2.MenuSfx.Event.WAKE)
            if (prefs.getBoolean("ui.hotkeyToasts", true))
                com.armsx2.ui.WelcomeBanner.show(com.armsx2.i18n.I18n.get("app.welcomeBack"), welcome = true)
        }
        // #394 backstop: a controller that slept and woke returns with a NEW deviceId, so drop any
        // pad slot whose device is no longer connected — the re-enumerated pad then re-claims Player 1
        // rather than the dead id silently owning it. (inputDeviceListener catches the live remove;
        // this covers a remove that landed while we were paused / was never delivered.)
        com.armsx2.input.PadRouter.pruneStale(android.view.InputDevice.getDeviceIds())
        // Returning to the foreground: call start(), not resume(). A PERMANENT audio-focus
        // loss (another media app took over — YouTube, iiSU) releases our player entirely,
        // and resume() only un-pauses an existing player, so the music stayed dead until a
        // full app restart (#398-adjacent report). start() rebuilds a released player — and
        // still just un-pauses a merely-paused one — while its own guards keep it a no-op
        // when the setting is off, a VM is running, or that other app is still playing.
        com.armsx2.LibraryMusic.setForeground(true)
        com.armsx2.LibraryMusic.start(this)
        // Back in the foreground: clear the background guard first, THEN restart the pause track if a
        // menu is still up. The LaunchedEffect won't do it — the overlay states didn't change while
        // we were away, so it never re-runs — and start() no-ops until foreground is true again.
        com.armsx2.PauseMusic.setForeground(true)
        if (WindowImpl.overlayVisible.value || WindowImpl.inGameScreen.value != null) {
            com.armsx2.PauseMusic.start(this)
        }
        // And the avatar picker's, if it is still up (the two above stay quiet under it)
        com.armsx2.AvatarMusic.setForeground(true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // TV mode moving the app to the TV: nothing to launch.
        if (intent.getBooleanExtra(TvMode.EXTRA_TV_MOVE, false)) return
        setIntent(intent)
        handleExternalLaunchIntent(intent)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // Moving between the handheld and a TV arrives as a configuration change.
        TvMode.refresh(this)
    }

    override fun onDestroy() {
        logLifecycle("destroyed, finishing=$isFinishing, changing configuration=${isChangingConfigurations()}")
        getSystemService(android.hardware.input.InputManager::class.java)
            ?.unregisterInputDeviceListener(inputDeviceListener)
        // On a CONFIGURATION-driven recreate (e.g. Samsung DeX moving the activity to
        // an external display, density/uiMode change) Android destroys+recreates us.
        // Do NOT tear down the native VM or hard-kill the process then — that races the
        // recreate and crashes ("this app has a bug"). Only shut down on a real finish.
        if (isChangingConfigurations()) {
            super.onDestroy()
            return
        }
        // The window TV mode replaced: the app lives on in the new one, so no shutdown.
        if (instance !== this || TvMode.isReplaced(this)) {
            super.onDestroy()
            return
        }
        // Any underclock ends with the app.
        runCatching { AynClocks.restore() }
        // Real finish only — a configuration recreate must NOT tear the second-display panel
        // down (it would flicker away and rebuild on every rotation/density change).
        runCatching { com.armsx2.SecondScreen.release(applicationContext) }
        NativeApp.shutdown()
        super.onDestroy()

        val appPid = Process.myPid()
        Process.killProcess(appPid)
    }

    private fun handleExternalLaunchIntent(intent: Intent?) {
        // A restart RestartActivity made because the last game would not stop: boot the game the
        // player picked, exactly as the core was asked to boot it before the restart.
        intent?.getStringExtra(RestartActivity.EXTRA_BOOT)?.let { game ->
            intent.removeExtra(RestartActivity.EXTRA_BOOT)
            currentGame.value = null
            pendingLaunchIsRestart = true
            pendingExternalPlayers = playersFrom(intent)
            pendingExternalLaunch.value = game
            return
        }
        // An install another app asked for (issue #188), which carries no game. Taken first so
        // nothing below can read it as a launch.
        if (com.armsx2.packages.ExternalInstall.accept(intent)) return
        val launched = extractLaunchUri(intent) ?: return
        persistReadGrant(intent, launched)
        // A .ps3 shortcut handed over as a file stands for the installed game its title id names.
        // Frontend Export writes one per installed game (issue #157). ES-DE reads the file itself
        // and passes the id on as title_id, but iiSU hands over the file, the way it hands over an
        // ISO, and the shortcut was booted as if it were the game: "Game failed to start". The
        // shortcuts aPS3e wrote failed the same way.
        val shortcutId = shortcutTitleId(launched)
        val raw = if (shortcutId == null) {
            launched
        } else {
            gameForTitleId(shortcutId) ?: run {
                android.widget.Toast.makeText(
                    this,
                    "$shortcutId is not installed, so its shortcut can't start.",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
                return
            }
        }
        // Frontends (Cocoon/Daijisho/ES-DE) list the .cue, since that's the canonical disc
        // descriptor for a cue+bin rip — but the core has no cue parser and .cue isn't in its
        // disc whitelist (VMManager::IsDiscFileName), so booting one fails outright. Resolve
        // the cue's first FILE "<name>" BINARY entry to its sibling track and launch that.
        // Falls back to the original URI whenever anything fails, so a launch that already
        // worked (.iso/.bin/.chd) can never be made worse by this.
        val uri = resolveCueToTrack(raw) ?: raw
        currentGame.value = null
        // A file:// URI has to be reduced to its path before the core sees it. Handed the string
        // form, the core takes "file:///sdcard/x/y.elf" as a filesystem path: it mounts /app_home
        // at "/file:/sdcard/x/" and then reports "Failed to open executable". content:// is passed
        // through untouched, since the core opens those by fd. This is the same conversion a
        // library launch already does, and it was simply missing on the external
        // path -- so anything launching us with file:// (a file manager, a front-end, adb) failed.
        // DiscGames.launchPath also keeps a second game on a disc image (a "#PS3_GM01" fragment,
        // as recent_games.json exports it) from booting the first.
        pendingExternalPlayers = playersFrom(intent)
        pendingExternalLaunch.value = com.armsx2.DiscGames.launchPath(uri)
        launchPendingExternalGameIfReady()
    }

    /** The controller order a launch asks for (issue #447). Android answers a wrong type with null. */
    private fun playersFrom(intent: Intent?): List<String> = com.armsx2.input.SessionPins.clean(
        runCatching { intent?.getStringArrayExtra(com.armsx2.input.SessionPins.EXTRA_PLAYERS) }.getOrNull(),
    )

    /** Maps a `.cue` sheet to the track file it points at. Returns null for anything that
     *  isn't a resolvable cue, so the caller keeps the original URI. */
    private fun resolveCueToTrack(cue: Uri): Uri? = runCatching {
        val label = (cue.lastPathSegment ?: cue.path).orEmpty()
        if (!label.endsWith(".cue", ignoreCase = true)) return null
        val text = readBounded(cue) ?: return null
        // FILE "Game.bin" BINARY  — the name may also be unquoted. Strip any directory part;
        // a cue always references tracks sitting beside it.
        val m = Regex("""(?im)^\s*FILE\s+(?:"([^"]+)"|(\S+))""").find(text) ?: return null
        val track = (m.groupValues[1].takeIf(String::isNotBlank) ?: m.groupValues[2])
            .trim().substringAfterLast('/').substringAfterLast('\\')
        if (track.isBlank()) return null
        siblingOf(cue, track)
    }.getOrNull()

    /**
     * The title id a `.ps3` shortcut holds, or null when [uri] is not one.
     *
     * Only a file named .ps3 is read, and only its first few KB: an ISO carries its own title id
     * near the start, so the name is what keeps a disc image from being taken for a shortcut. A
     * line holding the id (bare or "[title_id] "-tagged, the two forms Frontend Export writes) is
     * taken first; otherwise the first id-shaped token anywhere in the file, which covers a
     * shortcut that holds a path to the game's folder.
     */
    private fun shortcutTitleId(uri: Uri): String? = runCatching {
        if (!displayName(uri).endsWith(".ps3", ignoreCase = true)) return null
        val text = readBounded(uri, 4096) ?: return null
        text.lineSequence().firstNotNullOfOrNull { com.armsx2.packages.FrontendExport.titleIdIn(it) }
            ?: Regex("[A-Z]{4}-?[0-9]{5}").find(text.uppercase())?.value?.replace("-", "")
    }.getOrNull()

    /** A file's name as the user sees it: a content:// uri's last segment can be an opaque id. */
    private fun displayName(uri: Uri): String = runCatching {
        if (uri.scheme == "content") {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } else {
            null
        }
    }.getOrNull() ?: (uri.lastPathSegment ?: uri.path).orEmpty().substringAfterLast('/')

    /** Bounded read — cue sheets are a few hundred bytes, so never slurp an arbitrary file. */
    private fun readBounded(uri: Uri, limit: Int = 65536): String? = runCatching {
        val stream = if (uri.scheme == "content") contentResolver.openInputStream(uri)
        else uri.path?.let { java.io.File(it).takeIf(java.io.File::isFile)?.inputStream() }
        stream?.use { s ->
            val buf = ByteArray(limit)
            var n = 0
            while (n < limit) {
                val r = s.read(buf, n, limit - n)
                if (r <= 0) break
                n += r
            }
            String(buf, 0, n)
        }
    }.getOrNull()

    /** Sibling file alongside [origin]. Raw/file paths resolve directly (we hold all-files
     *  access on the sideload build); a content:// URI only resolves when it carries a parent
     *  — a single-document grant from a frontend does not, so we return null and fall back. */
    private fun siblingOf(origin: Uri, fileName: String): Uri? = runCatching {
        if (origin.scheme == null || origin.scheme == "file") {
            val parent = origin.path?.let { java.io.File(it).parentFile } ?: return null
            java.io.File(parent, fileName).takeIf { it.isFile }?.absolutePath?.toUri()
        } else {
            androidx.documentfile.provider.DocumentFile.fromSingleUri(this, origin)
                ?.parentFile?.findFile(fileName)?.takeIf { it.isFile }?.uri
        }
    }.getOrNull()

    private fun extractLaunchUri(intent: Intent?): Uri? {
        if (intent == null)
            return null

        intent.data?.let { return it }

        val stream: Uri? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
        }
        stream?.let { return it }

        intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri?.let { return it }

        for (key in listOf("path", "game", "rom", "uri", "android.intent.extra.STREAM")) {
            val value = intent.getStringExtra(key)?.takeIf { it.isNotBlank() } ?: continue
            return value.toUri()
        }

        // Launch by title id, for external frontends (issue #13).
        //
        // Every key above names something the frontend already holds a path to. A game installed
        // from a .pkg has no path the frontend can know: it lives inside our own storage under a
        // name derived from the package, so ES-DE and friends can see that the game exists and
        // still have nothing to pass us. The title id is the one identifier they do have.
        //
        // Resolved against the library CACHE rather than a scan: this runs on the launch path,
        // and a scan can take seconds on a large folder. The one title a frontend can know about
        // that the cache has not listed yet is a package installed since the last scan, because
        // the frontend export (issue #157) writes its file straight after the install; that one
        // is looked up in dev_hdd0 directly. Unknown ids return null and fall through to the
        // library exactly as a bad path does.
        for (key in listOf("title_id", "titleId", "serial")) {
            val raw = intent.getStringExtra(key)?.takeIf { it.isNotBlank() }?.trim() ?: continue
            // Either form an exported file holds ("BLUS12345" or "[title_id] BLUS12345"), so a
            // frontend that passes a file's content on as it is starts the game either way.
            val id = com.armsx2.packages.FrontendExport.titleIdIn(raw) ?: raw
            return gameForTitleId(id)
        }

        return null
    }

    /**
     * The game a title id names: the library's entry for it, or a package installed since the
     * last scan. Null when neither has it, so the caller falls through to the library.
     */
    private fun gameForTitleId(id: String): Uri? {
        val match = runCatching {
            GameLibraryRepository(this).loadCached().games
                .firstOrNull { it.serial?.equals(id, ignoreCase = true) == true }
        }.getOrNull()

        if (match == null) {
            val installed = runCatching {
                com.armsx2.packages.FrontendExport.installedDir(this, id)
            }.getOrNull()
            if (installed != null) {
                android.util.Log.i("ARMSX2", "launch by title id: '$id' -> $installed (installed, not scanned yet)")
                return Uri.fromFile(installed)
            }
            android.util.Log.w("ARMSX2", "launch by title id: '$id' is not in the library cache")
            return null
        }

        android.util.Log.i("ARMSX2", "launch by title id: '$id' -> ${match.uri}")
        return match.uri
    }

    private fun persistReadGrant(intent: Intent?, uri: Uri) {
        if (uri.scheme != "content" || intent == null)
            return

        val flags = intent.flags
        if ((flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0 ||
            (flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) == 0)
            return

        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
    }
}

/**
 * What to tell the player about the driver a game is starting on, or null for nothing.
 *
 * A game's own driver pick wins over the global one and nothing on screen said so: a tester
 * had the system driver set for one game, picked Turnip globally, and that game kept running
 * (and crashing) on the system driver. And on an Adreno the built-in ARMSX2 Turnip drives, the
 * system driver is never the recommendation, so starting a game on it gets a reminder.
 */
private fun driverNotice(
    context: android.content.Context,
    gameDriverId: String,
    picked: com.armsx2.CustomDriver.InstalledDriver?,
): String? {
    val i18n = com.armsx2.i18n.I18n
    val systemName = i18n.get("backend.driver.systemVulkan")
    val adreno = com.armsx2.CustomDriver.bundledApplies()
    val onSystem = gameDriverId.isBlank() || picked == null
    val globalId = runCatching { com.armsx2.config.ConfigStore.loadGlobal().customDriverId }.getOrNull() ?: return null
    if (globalId != gameDriverId) {
        val globalName = if (globalId.isBlank()) systemName
        else com.armsx2.CustomDriver.listInstalled(context).firstOrNull { it.id == globalId }?.name ?: globalId
        val own = i18n.get("backend.driver.perGameNotice").format(picked?.name ?: systemName, globalName)
        return if (onSystem && adreno) own + " " + i18n.get("backend.driver.turnipRecommended") else own
    }
    return if (onSystem && adreno) i18n.get("backend.driver.systemWarning") else null
}
