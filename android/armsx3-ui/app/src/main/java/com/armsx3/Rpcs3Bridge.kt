package com.armsx3

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.Surface
import com.armsx3.core.BootResult
import com.armsx3.core.Digital1Flags
import com.armsx3.core.Digital2Flags
import android.view.KeyEvent
import com.armsx3.core.EmulatorState
import com.armsx3.core.ARMSX3
import java.io.File
import com.armsx2.input.PadRouter

/**
 * Translation layer between ARMSX2's [NativeApp] surface and RPCS3.
 *
 * NativeApp exists to keep ARMSX2's 129-file UI compiling unchanged. This is
 * where the two models are actually reconciled, and they differ in ways that
 * matter:
 *
 *  - PAD INPUT. ARMSX2 sends per-button edges (setPadButton(index, range,
 *    pressed)). RPCS3 takes the WHOLE pad state every call
 *    (overlayPadData(digital1, digital2, lx, ly, rx, ry)). So we hold the
 *    state here and push a full snapshot on every change - forwarding one
 *    button in isolation would clear every other button that was held.
 *
 *  - SETTINGS. ARMSX2 addresses a PCSX2 INI by (section, key). RPCS3 has a
 *    typed config tree addressed by a "@@"-joined path, and its setter takes a
 *    JSON-encoded value.
 */
object Rpcs3Bridge {

    private var appContext: Context? = null

    /**
     * Set when the CPU cannot run this build, so the UI can say so rather than looking broken.
     * Null on every device that is fine.
     */
    @JvmStatic
    @Volatile
    var unsupportedCpuMessage: String? = null
        private set

    /**
     * Why this CPU cannot run ARMSX3, or null if it can.
     *
     * The core is built for armv8.1-a and that is a floor, not a preference: util/simd.hpp emits
     * SQRDMLAH and util/asm.hpp contains inline LSE atomics, both ARMv8.1. On ARMv8.0 silicon --
     * Cortex-A53/A57/A73, so Exynos 9610, Snapdragon 660 and similar -- those are illegal
     * opcodes. The failure is a SIGILL inside a static constructor while the linker is still
     * running libarmsx3-core.so's initialisers, which means it happens before any of our code can
     * report anything, and the crash names a log-channel registration rather than a CPU problem.
     * Reported as issue #15, where it looked like a firmware installer bug because the core is
     * dlopen'd lazily and installing firmware was the first thing that needed it.
     *
     * It asks the kernel: the AT_HWCAP bits in this process's auxiliary vector, which is what
     * getauxval(AT_HWCAP) returns. It used to read the text of /proc/cpuinfo instead, and that
     * told a Nothing Phone (2a) (Dimensity 7200 Pro, ARMv9 cores) that it lacked both extensions
     * (issue #284): the feature list a process sees there is not the 64-bit one on every kernel,
     * and the kernel's own comment on that file says to read the hwcaps instead. The kernel sets a
     * hwcap bit only when every core has the feature, so one check covers all of them.
     *
     * Fails OPEN. An unreadable auxiliary vector returns null, because refusing to start a device
     * that would have worked is worse than the crash this avoids.
     */
    private fun unsupportedCpuReason(): String? {
        val missing = missingCpuFeatures
        if (missing.isEmpty()) return null

        val names = missing.joinToString(separator = " and ")
        return "This device's CPU is ARMv8.0 and ARMSX3 requires ARMv8.1 " +
            "(missing " + names + "). No ARMSX3 build can run on it."
    }

    /**
     * The ARMv8.1 features this CPU lacks, by name; empty when it can run games (or when the
     * hwcaps cannot be read, see above). Read once. The UI asks this before setup, so an ARMv8.0
     * phone is offered remote play only instead of a setup it can never finish.
     */
    @JvmStatic
    val missingCpuFeatures: List<String> by lazy {
        val caps = kernelHwcap()
        if (caps == null) {
            android.util.Log.w("ARMSX3", "CPU check: AT_HWCAP could not be read, not checking")
            return@lazy emptyList()
        }
        android.util.Log.i("ARMSX3", "CPU check: AT_HWCAP=0x" + java.lang.Long.toHexString(caps))
        // LSE atomics decide it. RDMA is a required part of ARMv8.1 Advanced SIMD, so a CPU with
        // LSE has it, but older kernels never set its hwcap bit: a Snapdragon 845 (Cortex-A75/A55,
        // ARMv8.2) on Android 10 was told it was ARMv8.0, "missing RDMA" (12-11). A missing RDMA
        // bit is named only alongside missing atomics, where the CPU really is ARMv8.0.
        val hasAtomics = (caps and HWCAP_ATOMICS) != 0L
        val hasRdmBit = (caps and HWCAP_ASIMDRDM) != 0L
        if (hasAtomics && !hasRdmBit) {
            android.util.Log.i("ARMSX3", "CPU check: LSE present, RDMA bit not reported by this kernel; treating as ARMv8.1+")
        }
        buildList {
            if (!hasAtomics) {
                add("LSE atomics")
                if (!hasRdmBit) add("RDMA")
            }
        }
    }

    /**
     * This APK is one of the ARMv8.2 builds (a11/a13/a15) and this CPU lacks the dot product
     * instructions they are compiled with, so the first game to reach one dies with SIGILL. The
     * legacy build is the right one for it, and the app says so instead of crashing mid-game.
     *
     * ARMv8.2 leaves dot product optional and some 8.2 cores left it out: a Snapdragon 845
     * (Kryo 385) on Android 10 crashed in Sonic 4 on a UDOT the compiler made from a bitset count
     * (12-12). The in-app updater already sends such phones the legacy APK; this catches a manual
     * install of the wrong one.
     *
     * The kernel's answer settles it when it says yes. When it says no, the core models decide,
     * because kernels before 4.15 never report dot product even on cores that have it: only a
     * core known to lack it counts, so an old kernel on a newer chip is never told it is wrong.
     */
    @JvmStatic
    val needsLegacyBuild: Boolean by lazy {
        if (!com.armsx2.BuildConfig.NEEDS_DOTPROD) return@lazy false
        // An ARMv8.0 CPU gets remote play only, which is the better answer for it.
        if (missingCpuFeatures.isNotEmpty()) return@lazy false
        val caps = kernelHwcap()
        if (caps != null && (caps and HWCAP_ASIMDDP) != 0L && (caps and HWCAP_ASIMDHP) != 0L) {
            return@lazy false
        }
        val lacking = coreModels().filter { it in CORES_WITHOUT_DOTPROD }
        if (lacking.isNotEmpty()) {
            android.util.Log.w("ARMSX3", "CPU check: cores without dot product " +
                lacking.distinct().joinToString { "0x" + java.lang.Long.toHexString(it) } +
                ", this build needs it: pointing at the legacy build")
        }
        lacking.isNotEmpty()
    }

    /** (implementer shl 12) or part, as /proc/cpuinfo lists them per core. */
    private val CORES_WITHOUT_DOTPROD = setOf(
        // Arm: Cortex-A34, A35, A53, A57, A72, A73
        0x41d02L, 0x41d04L, 0x41d03L, 0x41d07L, 0x41d08L, 0x41d09L,
        // Qualcomm: Kryo (820), Kryo 2xx (835/660), Kryo 3xx (845/710/670)
        0x51201L, 0x51205L, 0x51211L, 0x51800L, 0x51801L, 0x51802L, 0x51803L,
        // Samsung: Exynos M1, M2, M3
        0x53001L, 0x53002L, 0x53003L,
    )

    /** Every listed core's implementer and part from /proc/cpuinfo; empty if it cannot be read. */
    private fun coreModels(): List<Long> = runCatching {
        val out = mutableListOf<Long>()
        var implementer: Long? = null
        File("/proc/cpuinfo").forEachLine { line ->
            val value = line.substringAfter(':', "").trim()
            when {
                line.startsWith("CPU implementer") -> implementer = java.lang.Long.decode(value)
                line.startsWith("CPU part") -> implementer?.let { out += (it shl 12) or java.lang.Long.decode(value) }
            }
        }
        out.toList()
    }.getOrDefault(emptyList())

    // arm64 <linux/auxvec.h> and <asm/hwcap.h>
    private const val AT_NULL = 0L
    private const val AT_HWCAP = 16L
    private const val HWCAP_ATOMICS = 1L shl 8
    private const val HWCAP_ASIMDHP = 1L shl 10
    private const val HWCAP_ASIMDRDM = 1L shl 12
    private const val HWCAP_ASIMDDP = 1L shl 20

    /**
     * AT_HWCAP from /proc/self/auxv, or null if it cannot be read. The file is pairs of
     * native-endian 64-bit words (type, value) ending with AT_NULL, in a 64-bit process.
     */
    private fun kernelHwcap(): Long? = runCatching {
        if (!android.os.Process.is64Bit()) return@runCatching null
        val auxv = File("/proc/self/auxv").inputStream().use { it.readBytes() }
        val words = java.nio.ByteBuffer.wrap(auxv).order(java.nio.ByteOrder.nativeOrder())
        var hwcap: Long? = null
        while (words.remaining() >= 16) {
            val type = words.long
            val value = words.long
            if (type == AT_NULL) break
            if (type == AT_HWCAP) {
                hwcap = value
                break
            }
        }
        hwcap
    }.getOrNull()

    // ---------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------

    @JvmStatic
    fun initializeOnce(context: Context) {
        appContext = context.applicationContext

        // Bring up the emulator core. System.loadLibrary in ARMSX3's companion
        // only loads the JNI GLUE; the core is a separate .so that the glue
        // dlopen()s by absolute path. Until this runs, every _armsx3_* forwarder
        // is a null pointer and the glue answers false to everything -- which
        // looks like "the emulator does nothing" rather than "it was not loaded".
        if (ARMSX3.activeLibrary.value == null) {
            val libDir = context.applicationInfo.nativeLibraryDir
            ARMSX3.nativeLibDirectory = libDir
            // Before the dlopen, which is where an unsupported CPU dies with no explanation.
            // No toast: the app opens on a screen that says this and offers remote play only.
            unsupportedCpuReason()?.let { reason ->
                unsupportedCpuMessage = reason
                android.util.Log.e("ARMSX3", reason)
                return
            }

            val core = File(libDir, "libarmsx3-core.so")
            if (!core.exists()) {
                android.util.Log.e("ARMSX3", "core missing at ${'$'}{core.absolutePath}")
                return
            }
            if (!ARMSX3.openLibrary(core.absolutePath)) {
                android.util.Log.e("ARMSX3", "core failed to load: ${'$'}{core.absolutePath}")
                return
            }
        }

        // Initialise the emulator against the user's data root.
        //
        // This lives here, not in initialize(path, ..), because NOTHING calls
        // that: ARMSX2's UI has no PS2-style "hand the core a BIOS folder" step,
        // so the core would otherwise never be initialised and every boot would
        // fail with no diagnostic. The root is resolved by the app's own
        // assetCopyRoot so it matches the path kickoffEmucoreInit records as the
        // pinned data root -- two different answers here means the library scans
        // one tree while the emulator uses another.
        val root = runCatching {
            com.armsx2.runtime.MainActivityRuntime.assetCopyRoot(context)
        }.getOrElse { context.dataDir.absolutePath }

        initialize(root)

        // After initialize(), which brings up the filesystem layer the device registers into,
        // and from here rather than from core startup: the bridge looks up a Kotlin class, and
        // that only resolves on a thread Java started.
        com.armsx2.storage.ContentUri.attach(context)
        runCatching { ARMSX3.instance.installStorageBridge() }
        runCatching { ARMSX3.instance.installSoundBridge() }

        // Restore firmware state from <root>/fw.json. Without this the version
        // and status start at None on every launch, so setup would demand a PUP
        // again even though dev_flash is already populated.
        //
        // Must run AFTER initialize(), which is what sets ARMSX3.rootDirectory --
        // load() reads that path, so calling it earlier silently reads "/fw.json".
        runCatching { com.armsx3.core.FirmwareRepository.load() }
    }

    @Volatile
    private var pumpsStarted = false

    /**
     * Keep the emulator's data out of the user's gallery.
     *
     * The data root holds hundreds of real PNGs that are not the user's pictures: trophy
     * icons under dev_hdd0/home, the whole dev_flash VSH resource set, and an ICON0.PNG for
     * every installed game. On a device where the data root is on shared storage the media
     * scanner indexes all of it, and they turn up in the camera roll. Reported with 216
     * images already indexed.
     *
     * An empty ".nomedia" at the root excludes the entire subtree. Writing it before the
     * core initialises matters, because that is what unpacks the firmware and creates most
     * of those files -- once they are indexed, getting them back out is the hard part.
     *
     * Cheap and idempotent, so it runs on every startup rather than being gated on a pref:
     * a user who wipes their data folder gets it back automatically.
     */
    private fun shieldFromMediaScanner(root: String) {
        runCatching {
            val marker = java.io.File(root, ".nomedia")
            if (!marker.exists()) {
                marker.parentFile?.mkdirs()
                marker.createNewFile()
            }
        }
    }

    @JvmStatic
    fun initialize(rootPath: String) {
        if (ARMSX3.initialized) return

        ARMSX3.rootDirectory = if (rootPath.endsWith("/")) rootPath else "$rootPath/"
        shieldFromMediaScanner(ARMSX3.rootDirectory)
        // Discard database configs split by an older build, so a setting later found to
        // break a game is not left applying forever on machines that already downloaded.
        runCatching { com.armsx2.config.ConfigDatabase.purgeIfStale() }
        // Applies whether or not the database was ever downloaded.
        runCatching { com.armsx2.config.ConfigDatabase.ensureLocalOverrides() }
        // The SPU object cache goes in the app's own cache folder on internal storage: thousands of
        // small files, slow and wasteful on the data folder (an exFAT card gives each a 128 KB
        // cluster), and Android empties this folder itself when the phone runs low on space.
        appContext?.cacheDir?.absolutePath?.let { dir -> runCatching { ARMSX3.instance.setPrivateCacheDir(dir) } }
        // The Namco arcade settings (I/O board layouts, per-game configs); see ArcadePack.
        appContext?.let { ctx -> ArcadePack.install(ctx, File(ARMSX3.rootDirectory, "config")) }
        ARMSX3.instance.initialize(ARMSX3.rootDirectory, "00000001", com.armsx2.DeviceTier.socIdentity())
        ARMSX3.initialized = true

        // Into the log that initialize() just opened, so every log a tester sends says how the
        // run before it ended.
        runCatching { logPreviousExit() }

        // Two blocking service loops the core needs someone to run for it.
        //
        // startMainThreadProcessor drains Emu.CallFromMainThread. Without it,
        // anything posted there is QUEUED AND NEVER RUN -- which is not a crash,
        // it is silence: save state and load state both post through it, so they
        // would return true and simply never happen.
        //
        // processCompilationQueue drains PPU/SPU compilation work.
        //
        // Each blocks for the process lifetime, so both need their own plain
        // thread -- a coroutine scope would tie up a dispatcher permanently.
        if (!pumpsStarted) {
            pumpsStarted = true
            Thread({ runCatching { ARMSX3.instance.startMainThreadProcessor() } },
                "armsx3-main-thread-processor").apply { isDaemon = true }.start()
            Thread({ runCatching { ARMSX3.instance.processCompilationQueue() } },
                "armsx3-compilation-queue").apply { isDaemon = true }.start()
        }
    }

    /**
     * How the previous process ended, as Android recorded it.
     *
     * A session log that simply stops, with no error in it, could be the low-memory killer, a
     * native crash whose last lines never reached the file, or the user closing a game that had
     * frozen. Only Android knows which, and it keeps the answer (ApplicationExitInfo, API 30).
     * The main process only: the Discord helper runs in its own process and exits on its own.
     */
    private fun logPreviousExit() {
        val context = appContext ?: return
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return
        val am = context.getSystemService(android.app.ActivityManager::class.java) ?: return
        val info = am.getHistoricalProcessExitReasons(context.packageName, 0, 8)
            .firstOrNull { it.processName == context.packageName } ?: return

        val reason = when (info.reason) {
            1 -> "exited by itself"
            2 -> "killed by signal ${info.status}"
            3 -> "killed by Android for low memory"
            4 -> "crashed (Java)"
            5 -> "crashed (native, signal ${info.status})"
            6 -> "not responding (ANR)"
            7 -> "failed to start"
            9 -> "killed for excessive resource use"
            10 -> "closed by the user"
            11 -> "stopped by the user"
            12 -> "a process it depended on died"
            14 -> "frozen by Android, then killed"
            16 -> "replaced by an app update"
            else -> "reason ${info.reason}"
        }
        val time = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date(info.timestamp))
        val detail = info.description?.takeIf { it.isNotBlank() }?.let { ", $it" } ?: ""

        ARMSX3.instance.logPreviousExit(
            "$reason at $time (memory ${info.pss / 1024} MB PSS, ${info.rss / 1024} MB RSS$detail)"
        )
    }

    /**
     * Boot a game, or the XMB when handed an empty path.
     *
     * ARMSX2 signals "boot the BIOS" by passing an empty path (PCSX2 boots to the
     * PS2 browser that way). RPCS3's equivalent is the VSH -- the actual PS3
     * dashboard -- which lives in dev_flash and is a normal SELF, so it has to be
     * named explicitly. An empty path would just fail to boot.
     *
     * dev_flash only exists once firmware is installed, hence the existence check:
     * booting a missing vsh.self otherwise fails deep in the loader with a much
     * less obvious message than "install firmware first".
     */
    /**
     * Why the last boot() attempt failed — a [BootResult] name, or a short reason for
     * pre-boot failures. Null after a successful boot. MainActivityRuntime reads this to
     * tell the user WHY a launch bounced back to the library, because boot()'s Boolean
     * cannot: BootGame's return code names the exact cause (DecryptionError = missing
     * licence, FirmwareMissing, ...) and it used to be discarded right here.
     */
    @Volatile
    var lastBootError: String? = null

    @JvmStatic
    fun boot(path: String): Boolean {
        // A game in a folder the user picked is recorded by document URI, because that is what
        // the library can read its cover and its SFO through. The core opens paths, so this is
        // where the two meet: the URI becomes a path under the SAF device, which resolves back
        // through the same grant. Anything already a path is returned unchanged.
        val requested = com.armsx2.storage.ContentUri.bootPathFor(path)
        val target = if (requested.isNotEmpty()) requested else {
            val vsh = File(ARMSX3.rootDirectory + "config/dev_flash/vsh/module/vsh.self")
            if (!vsh.isFile) {
                lastBootError = "firmware not installed"
                android.util.Log.e("ARMSX3", "XMB requested but ${'$'}{vsh.absolutePath} is missing - install firmware first")
                return false
            }
            vsh.absolutePath
        }
        // Canary patches must be in their file (patches/armsx3_patch.yml) BEFORE the core
        // reads the patches, which happens inside boot. Doing it here rather than at app start
        // also means it runs after the config directory exists: patchesWrite writes into it,
        // and on a first-ever run that directory only appears once setup has picked a storage
        // location.
        //
        // Cheap after the first success -- it is a single preference read once the
        // bundled revision matches.
        appContext?.let { com.armsx2.Ps3PatchRepo.ensureBundledPatches(it) }

        // A Namco arcade game: its own I/O board backup, the player's Arcade Controls, and Always
        // fire for the gun games. Each does nothing for any other game. (From cAmSX3 by Psy3d.)
        PadRemap.disarm()
        if (ArcadeGames.idInPath(target) != null) {
            appContext?.let { ctx ->
                val config = File(ARMSX3.rootDirectory, "config")
                ArcadePack.prepareBoardBackup(ctx, config, target)
                // Romset 3.0 games read the pad themselves, so their choices go on the pad instead.
                val romset = Romset.ofBoot(path, target)
                ArcadeControls.apply(ctx, config, target, romset)
                PadRemap.arm(ctx, config, target, romset)
                SailorZombiePace.beforeBoot(ctx, config, target)
                AutoFire.arm(ctx, config, target)
            }
        }

        // Before the core can draw a native overlay. cellSaveData's list is one, and it draws
        // its rows with save.png/new.png -- absent, the load menu a game opens never appeared.
        // Same reasoning as the patches above for doing it here: the config directory exists by
        // now, and it is a preference read once staged.
        appContext?.let { com.armsx2.OverlayIcons.ensureBundled(it) }

        val result = ARMSX3.boot(target)
        // AlreadyAdded is not a failure: it says the title was already in games.yml, which is
        // the normal case for anything booted before. RPCS3's own front-end passes it through
        // for that reason. Treating it as an error turned a re-boot into "Game failed to
        // start: AlreadyAdded" and sent the user back to the library.
        // StillRunning: the last game would not finish stopping (SSX, 12-15: its graphics thread
        // ran out of video memory while stopping and the stop hung). Nothing can boot over that,
        // so restart the app and boot this game in the fresh process instead of failing.
        if (result == BootResult.StillRunning) {
            appContext?.let { com.armsx2.runtime.RestartActivity.restartAndBoot(it, target) }
        }
        if (result != BootResult.NoErrors && result != BootResult.AlreadyAdded) {
            lastBootError = result.name
            android.util.Log.e("ARMSX3", "boot failed: ${result.name} path=$target")
            return false
        }
        lastBootError = null

        // BLOCK until the emulator actually stops.
        //
        // This is the contract MainActivityRuntime.start() is built around: it
        // treats runVMThread() as owning the VM's whole lifetime and, in its
        // finally block, drops eState back to STOPPED once it returns.
        //
        // RPCS3's BootGame does not work that way -- it loads the executable,
        // starts the emulator threads and returns, in about two seconds. So the
        // app decided the game had already exited while it was still compiling
        // PPU modules. Everything keyed off eState went wrong from there, and the
        // visible symptom was fatal: with state back at STOPPED, the next launch
        // took the "not running, just start it" branch and called BootGame into a
        // live emulator, which trips ensure(IsStopped()) in Emulator::BootGame and
        // takes the process down. That is the "starts to precompile, then crashes"
        // report.
        //
        // Polling rather than a callback because the core exposes no
        // stopped-notification to the JNI layer; at 100 ms it costs nothing next
        // to a running PS3 emulator.
        stopRequested = false

        var settleMs = 0L
        while (!stopRequested && ARMSX3.getState() == EmulatorState.Stopped &&
            settleMs < BOOT_SETTLE_TIMEOUT_MS
        ) {
            Thread.sleep(POLL_INTERVAL_MS)
            settleMs += POLL_INTERVAL_MS
        }

        // stopRequested is the escape hatch, and it is not optional.
        //
        // Waiting purely on "state == Stopped" assumes the core always gets back
        // there. It does not: when a game's threads die abnormally (an SPU job
        // thread hitting a bad STOP, say) the emulator can tear the session down
        // -- VFS unmounted, everything gone -- while getState() never reports
        // Stopped. This loop then spun forever, runVMThread never returned, and
        // MainActivityRuntime went on believing state=RUNNING, so Close and
        // Restart both became silent no-ops with no way out but force-stop.
        // The pump is what makes rumble happen at all: the core has no way to notify the JNI
        // layer that the guest wrote the motors, so something has to poll getPadRumble. It was
        // written and never started, which is why vibration did nothing in any game.
        startRumblePump()
        startSixaxis()

        try {
            while (!stopRequested) {
                val state = ARMSX3.getState()
                if (state != EmulatorState.Stopped) {
                    // The pause asked for while the game was starting, now that it runs. On the
                    // app's own pause thread, so it cannot cross a resume on its way.
                    if (pausePending && state == EmulatorState.Running) {
                        com.armsx2.runtime.MainActivityRuntime.applyPendingPause()
                    }
                    // Once a second out of sight: ten checks a second ran on in a locked device.
                    Thread.sleep(if (appBackgrounded && !pausePending) 1000L else POLL_INTERVAL_MS)
                    continue
                }

                // Stopped is not always the end. Saving a state kills the VM and restarts it
                // from the state just written, so returning here dropped the user to the
                // library mid-save: the core came back up behind the UI, audio kept playing,
                // and the next tap booted a second VM on top of a live one. The core says so
                // itself through the continuous-mode flag it arms alongside the restart.
                if (!restartPending()) break

                // Bounded, because a restart that never arrives must not wedge the caller the
                // way waiting purely on state once did. Generous, because this covers a full
                // teardown and reload of a PS3 title and a savestate cycle has been measured
                // at over a minute on a large game.
                var waited = 0L
                while (!stopRequested && ARMSX3.getState() == EmulatorState.Stopped &&
                    waited < RESTART_SETTLE_TIMEOUT_MS
                ) {
                    Thread.sleep(POLL_INTERVAL_MS)
                    waited += POLL_INTERVAL_MS
                }

                if (ARMSX3.getState() == EmulatorState.Stopped) {
                    android.util.Log.w(
                        "ARMSX3",
                        "restart was armed but the core is still stopped after ${waited}ms",
                    )
                    break
                }
            }
        } finally {
            // finally, not after the loop: the abnormal-teardown path above leaves via
            // stopRequested, and a pump left running would keep the motor buzzing on whatever
            // value the dead guest last wrote.
            stopRumblePump()
            stopSixaxis()
        }

        return true
    }

    private fun restartPending(): Boolean =
        runCatching { ARMSX3.instance.isRestartPending() }.getOrDefault(false)

    /**
     * How long to wait for a save-state restart to bring the emulator back up. A savestate
     * cycle is a full teardown and reload, measured at over a minute on a large title, so this
     * is far longer than the boot settle above rather than a tidier round number.
     */
    private const val RESTART_SETTLE_TIMEOUT_MS = 180_000L

    /**
     * How long to wait for the emulator to leave Stopped after a successful boot.
     * Load() should have moved it already, so this only exists so a core that
     * fails to start can never wedge the caller.
     */
    private const val BOOT_SETTLE_TIMEOUT_MS = 10_000L
    private const val POLL_INTERVAL_MS = 100L

    @JvmStatic
    fun hasActiveVm(): Boolean = ARMSX3.getState() != EmulatorState.Stopped

    /** What Swap Disc may do right now: 0 the game takes no disc swaps, 1 a disc is in and can
     *  be swapped, 2 the tray is empty and the game is waiting for one. */
    @JvmStatic
    fun discSwapState(): Int = runCatching { ARMSX3.instance.discSwapState() }.getOrDefault(0)

    /** The discs of the playlist the running game was booted from, and the one in the drive.
     *  Empty for a game that was not booted from an .m3u. */
    data class DiscPlaylist(val discs: List<String>, val current: String)

    @JvmStatic
    fun discPlaylist(): DiscPlaylist = runCatching {
        val o = org.json.JSONObject(ARMSX3.instance.getDiscPlaylist())
        val array = o.optJSONArray("discs")
        DiscPlaylist(
            List(array?.length() ?: 0) { array!!.getString(it) },
            o.optString("current"),
        )
    }.getOrDefault(DiscPlaylist(emptyList(), ""))

    /**
     * Swap the running game's disc. Blocks for as long as the game takes to let go of the old
     * one, so call it off the UI thread, with the game RESUMED: the eject completes on the
     * game's own callback, which does not run while it is paused. See _armsx3_changeDisc for
     * the result codes; -1 means [path] could not be turned into anything the core can open.
     *
     * [path] may be a document from the system file picker. One inside a picked games folder
     * resolves through the SAF device like a boot path; a plain document on shared storage
     * resolves to its real path, which the core can read with All files access.
     */
    @JvmStatic
    fun changeDisc(path: String): Int {
        val target = com.armsx2.storage.ContentUri.bootPathFor(path)
        if (target.startsWith("content://")) return -1
        return runCatching { ARMSX3.instance.changeDisc(target) }.getOrDefault(-1)
    }

    @JvmStatic
    fun pause() {
        // This used to set `paused` and stop there, on the belief that RPCS3 has no explicit pause
        // entry point. It does -- Emu.Pause() -- and the core has always called it on surface loss,
        // which is why BACKGROUNDING the app was the only thing that actually paused while the
        // in-game pause menu left the game running underneath it. resume() reached the core and
        // pause() did not, so the pair was asymmetric and "Pause" was decorative.
        paused = true
        // The core pauses only a running game. One still starting (compiling, loading) keeps the
        // request, and boot() applies it once the game runs; it used to be lost, and the game
        // started playing behind the menu or with the app in the background.
        pausePending = true
        ARMSX3.instance.pause()
        val state = ARMSX3.getState()
        pausePending = state != EmulatorState.Paused && state != EmulatorState.Frozen
        // Motion goes off with the game. A paused game reads none, and the phone's accelerometer
        // and gyro otherwise kept streaming fifty samples a second each into an app that had been
        // put in the background or locked (#196).
        sixaxis?.stop()
    }

    /** The pause still owed to a game that was starting when it was asked for, if one is. */
    fun applyPendingPause() {
        if (pausePending) pause()
    }

    /**
     * A new game is never paused. Quitting from the pause menu goes through shutdown() without
     * resume(), which left this set and kept rumble off for every game booted after it in the same
     * app session (found in cAmSX3 by Psy3d). Called before the boot begins, so a pause asked for
     * during it is kept.
     */
    fun clearPause() {
        paused = false
        pausePending = false
    }

    @JvmStatic
    fun resume() {
        paused = false
        pausePending = false
        ARMSX3.instance.resume()
        sixaxis?.start()
    }

    @Volatile
    private var appBackgrounded = false

    /**
     * The app left the screen (true) or came back (false), from the activity's onStop/onStart.
     * While out of sight the core's paused-game threads poll less, and so does boot()'s wait for
     * the session to end (#196).
     */
    @JvmStatic
    fun setAppBackgrounded(backgrounded: Boolean) {
        appBackgrounded = backgrounded
        runCatching { ARMSX3.instance.setAppBackgrounded(backgrounded) }
    }

    /** Set by shutdown() to release boot()'s wait; see the loop there. */
    @Volatile
    private var stopRequested = false

    @JvmStatic
    fun shutdown() {
        // Release the waiter FIRST. kill() can block, or leave the core in a state
        // it never reports as Stopped, and the app's stop path is synchronous --
        // if boot() is still parked when this returns, Close does nothing.
        stopRequested = true
        AutoFire.disarm()
        runCatching { ARMSX3.instance.kill() }
        PadRemap.disarm()
        resetPadState()

        // Then WAIT for the core to actually be stopped, because kill() does not guarantee it.
        //
        // Restart is where that mattered: stop() ran this, it returned with the emulator still
        // reporting a live VM (logged as "shutdown_return active=true runLoop=true state=RUNNING"),
        // the run loop's finally then started the replacement VM -- and the teardown this kill()
        // had set in motion finished afterwards and took the NEW VM down with it. The log showed
        // two BootGame calls and then "Unloading ISO / Quit with main_window::closeEvent", after
        // which the restart flag was already spent, so the app fell through to the return-to-library
        // branch. That is the "Restart kicks you back to the library" report.
        //
        // Bounded, and deliberately so: a core that never returns to Stopped is a real state (see
        // the second loop in boot() for the same hazard), and a stop that gives up after a few
        // seconds is far better than one that hangs the app forever.
        var waited = 0L
        while (ARMSX3.getState() != EmulatorState.Stopped && waited < SHUTDOWN_SETTLE_TIMEOUT_MS) {
            Thread.sleep(POLL_INTERVAL_MS)
            waited += POLL_INTERVAL_MS
        }

        if (ARMSX3.getState() != EmulatorState.Stopped) {
            android.util.Log.w(
                "ARMSX3-VM",
                "shutdown: core still ${ARMSX3.getState()} after ${waited}ms; proceeding anyway",
            )
        }
    }

    /** How long shutdown() waits for the core to report Stopped before giving up. */
    private const val SHUTDOWN_SETTLE_TIMEOUT_MS = 8_000L

    @Volatile
    private var paused = false

    /** A pause was asked for that the core has not taken yet (see [pause]). */
    @Volatile
    private var pausePending = false

    // ---------------------------------------------------------------
    // Surface
    // ---------------------------------------------------------------

    // Event codes match the core's surfaceEvent contract.
    private const val SURFACE_CREATED = 0
    private const val SURFACE_CHANGED = 1
    private const val SURFACE_DESTROYED = 2

    private var currentSurface: Surface? = null

    @JvmStatic
    fun surfaceCreated() { /* the Surface arrives with surfaceChanged */ }

    @JvmStatic
    fun surfaceChanged(surface: Surface, width: Int, height: Int) {
        // BEFORE the event. The core reads the size off the renderer thread as soon as it
        // has a live window, and a window whose size it has not been told yet is the case
        // this whole path exists to avoid.
        runCatching { ARMSX3.instance.surfaceSizeChanged(width, height) }

        // Read the previous surface first. This assigned currentSurface and THEN tested it
        // for null, so the test could never be true and the event was always CHANGED --
        // which the core does not treat as a reason to resume, leaving the emulator paused
        // after a surface came back.
        val event = if (currentSurface == null) SURFACE_CREATED else SURFACE_CHANGED
        currentSurface = surface
        ARMSX3.instance.surfaceEvent(surface, event)
    }

    @JvmStatic
    fun surfaceDestroyed() {
        currentSurface?.let { ARMSX3.instance.surfaceEvent(it, SURFACE_DESTROYED) }
        currentSurface = null
    }

    // ---------------------------------------------------------------
    // Settings
    // ---------------------------------------------------------------

    /**
     * ARMSX2's generic (section, key) setter -- THE settings entry point.
     *
     * Settings.applyTo() pushes EVERY field through here (209 distinct PCSX2
     * (section, key) pairs), so this function is the difference between the
     * settings UI working and the settings UI being decorative. It is not the
     * minor path the name suggests.
     *
     * Translation is explicit and per-key. It cannot be a naive
     * "Section@@Key" join: find_cfg_node splits on "@@" and compares node names
     * with ==, so a wrong path returns null, settingsSet returns false, and the
     * UI shows the new value while the core keeps the old one -- a setting that
     * "does nothing" with no error anywhere.
     *
     * Most of the 209 are PS2 silicon (EE/VU clamping, speedhacks, GS user
     * hacks, DEV9, memory cards) and have no PS3 counterpart. Those are NOT
     * silently dropped: each logs once to ARMSX3-Unsupported, so a control that
     * does nothing is visible in logcat instead of being a mystery.
     */
    @JvmStatic
    fun setSetting(section: String, key: String, type: String, value: String) {
        if (handle(section, key, value)) return
        Unsupported.note("$section/$key")
    }

    private fun asBool(v: String) = v.equals("true", ignoreCase = true) || v == "1"
    private fun asInt(v: String) = v.toFloatOrNull()?.toInt() ?: 0
    private fun asFloat(v: String) = v.toFloatOrNull() ?: 0f

    /** Returns true when the key was translated and applied. */
    private fun handle(section: String, key: String, value: String): Boolean {
        when (section) {
            "EmuCore/GS" -> when (key) {
                // Written as a NAME ("Stretch"/"4:3"/"16:9"/...), not an ordinal.
                // RPCS3's video_aspect only has 4:3 and 16:9; the PS2-era ultrawide
                // ratios have no counterpart, so they take the nearest wide option
                // and "Stretch" additionally turns off aspect preservation.
                "AspectRatio" -> {
                    Rpcs3Settings.setStretchToDisplay(value == "Stretch")
                    Rpcs3Settings.setAspectRatio(value != "4:3")
                }
                // Defers to the explicit FPS cap rather than forcing "Auto" over it; see
                // Rpcs3Settings.setFrameLimitEnabled for why that mattered.
                "FrameLimitEnable" -> Rpcs3Settings.setFrameLimitEnabled(asBool(value))
                "VsyncEnable" -> Rpcs3Settings.setVsync(asBool(value))
                // PCSX2's "skip duplicate frames" means "do not present a frame identical to
                // the last one". It is harmless there and on by default, which is why Settings
                // defaults it to true. RPCS3 has no equivalent, and this used to map onto
                // Enable Frame Skip, which means something else entirely: drop one frame in
                // every two, unconditionally. Every title therefore presented at half the rate
                // the guest asked for, out of the box, on a fresh install.
                //
                // It also made the frameskip row inert, since applyToInner pushes the explicit
                // frameskip first and this key afterwards, so this one always won. Measured on
                // Mirror's Edge: the guest asks for 30 flips/s, SurfaceFlinger presented 15.0.
                //
                // Dropped rather than remapped. Frameskip belongs to the explicit control,
                // which is the one the user actually set.
                "SkipDuplicateFrames" -> return true
                "DisableShaderCache" -> Rpcs3Settings.setDisableShaderCache(asBool(value))
                // Four keys used to write Output Scaling Mode, and the two with no UI behind
                // them were winning. IntegerScaling and linear_present_mode are PCSX2 keys that
                // no screen in this app exposes, and both wrote the node unconditionally, with
                // IntegerScaling emitted last. So whatever the visible Scaling Mode row asked
                // for was overwritten a moment later.
                //
                // They own nothing the user can see, so they no longer write it at all.
                "IntegerScaling" -> return true
                "linear_present_mode" -> return true
                // This is the visible Scaling Mode row in RendererTab: Nearest, Bilinear, FSR.
                // It used to be read as PCSX2's CAS mode, where anything above zero meant "CAS
                // on", so picking Bilinear asked for FSR and picking Nearest asked for nothing.
                // Map the row's own indices instead.
                //
                // Writes unconditionally, so it has to be emitted before ShaderChainEnabled for
                // the chain to keep the last word, which is what applyToInner now does.
                "CASMode" -> Rpcs3Settings.setOutputScaling(
                    when (asInt(value)) {
                        0 -> "Nearest"
                        2 -> "FidelityFX Super Resolution"
                        // 3 skips the librashader chain, which is ordinal 3 in the native enum
                        // but is driven by its own toggle rather than this picker.
                        3 -> "Snapdragon Game Super Resolution"
                        4 -> "Snapdragon Game Super Resolution (Edge Direction)"
                        else -> "Bilinear"
                    },
                )
                "CASSharpness" -> Rpcs3Settings.setCasSharpening(asInt(value))
                "SGSRSharpness" -> Rpcs3Settings.setSgsrSharpening(asInt(value))
                "ShaderChainEnabled" ->
                    if (asBool(value)) Rpcs3Settings.setOutputScaling("Shader chain (librashader)")
                "ShaderChainPreset" -> Rpcs3Settings.setShaderPresetPath(value)
                "ShaderChainScale" -> Rpcs3Settings.setShaderPresetScale(asInt(value))
                // The 12 OsdShow* flags are aggregated by NativeApp.osdApplyFlags,
                // which maps them onto RPCS3's single Enabled + detail_level pair.
                // Handling them one at a time here would fight that, since each
                // would recompute the detail level from one flag.
                else -> return key.startsWith("Osd")
            }

            // NominalScalar used to drive Core@@Clocks scale from here. It is now unhandled,
            // for the reason described above the PS3 pseudo-sections below: PS3/Core writes
            // the same node from ps3.clocksScale, which is what the Performance tab and the
            // in-game menu are bound to, and this ran afterwards and overwrote it. The live
            // turbo path does not come through here at all (NativeApp.setTurboScalar calls
            // Rpcs3Settings directly), so it is unaffected.
            "Framerate" -> return false

            // SyncMode, OutputLatencyMS and BufferMS: all unhandled now, same reason. Each
            // had a PS3/Audio counterpart writing the same RPCS3 node, and being emitted
            // later, these won every time. BufferMS was wrong on its own terms besides: it
            // turned a buffer size in milliseconds into the boolean "buffering enabled".
            "SPU2/Output" -> return false

            // Settings.applyTo emits these with a "PS3/<section>" pseudo-section so
            // they are unambiguous against the PCSX2 keys sharing this function.
            //
            // Being unambiguous HERE was never enough, though. Six PCSX2 keys used to reach
            // the same RPCS3 nodes these do, from a leftover mapping written before the
            // pseudo-sections existed:
            //
            //   Enable Time Stretching        <- SPU2/Output/SyncMode
            //   Desired Audio Buffer Duration <- SPU2/Output/OutputLatencyMS
            //   Enable Buffering              <- SPU2/Output/BufferMS
            //   Anisotropic Filter Override   <- EmuCore/GS/MaxAnisotropy
            //   Clocks scale                  <- Framerate/NominalScalar
            //   Frame limit                   <- EmuCore/GS/SyncToHostRefreshRate
            //
            // put() calls setSetting immediately rather than collecting into a map, so the
            // order in applyTo IS the call order, and every one of these PS3 writes happens
            // first (L939-994) with the PCSX2 write later (L1044-1765). The leftover won
            // every single time, and the field the UI is bound to is the PS3 one. That is
            // why the Audio tab's Time Stretching toggle did nothing: it wrote false, and
            // SyncMode wrote true ninety lines later.
            //
            // SyncToHostRefreshRate was the worst of them. It mapped to Frame limit
            // "Display", which resolves to the host panel's refresh, so on a 120Hz handheld
            // it asked for a 120fps cap. It was also guarded by `if (asBool(value))`, so it
            // could only ever set the mode and never clear it: turning the setting off left
            // the cap where it was.
            //
            // Anything added here in future needs the same check. A PCSX2 key and a PS3 key
            // reaching one node is not a merge, it is a race that the source order decides.
            "PS3/Core" -> when (key) {
                "PPU Decoder" -> Rpcs3Settings.setPpuDecoder(asInt(value))
                "SPU Decoder" -> Rpcs3Settings.setSpuDecoder(asInt(value))
                "SPU Block Size" -> Rpcs3Settings.setSpuBlockSize(asInt(value))
                "PPU Threads" -> Rpcs3Settings.setPpuThreads(asInt(value))
                "Max LLVM Compile Threads" -> Rpcs3Settings.setLlvmThreads(asInt(value))
                "Precise SPU Verification" -> Rpcs3Settings.setPreciseSpuVerification(asBool(value))
                "Preferred SPU Threads" -> Rpcs3Settings.setPreferredSpuThreads(asInt(value))
                "Max SPURS Threads" -> Rpcs3Settings.setMaxSpursThreads(asInt(value))
                "SPU loop detection" -> Rpcs3Settings.setSpuLoopDetection(asBool(value))
                "SPU Cache" -> Rpcs3Settings.setSpuCache(asBool(value))
                "LLVM Precompilation" -> Rpcs3Settings.setLlvmPrecompilation(asBool(value))
                "Accurate SPU DMA" -> Rpcs3Settings.setAccurateSpuDma(asBool(value))
                "Clocks scale" -> Rpcs3Settings.setClocksScale(asInt(value))
                "Thread Scheduler Mode" -> Rpcs3Settings.setThreadScheduler(
                    when (asInt(value)) {
                        1 -> "RPCS3 Scheduler"
                        2 -> "RPCS3 Alternative Scheduler"
                        else -> "Operating System"
                    },
                )
                "SPU XFloat Accuracy" -> Rpcs3Settings.setSpuXFloat(asInt(value))
                "Accurate SPU Reservations" -> Rpcs3Settings.setAccurateSpuReservations(asBool(value))
                "Accurate Cache Line Stores" -> Rpcs3Settings.setAccurateCacheLineStores(asBool(value))
                "Accurate RSX reservation access" -> Rpcs3Settings.setAccurateRsxReservation(asBool(value))
                "PPU Reservation Priority Over SPUs" -> Rpcs3Settings.setPpuReservationPriority(asBool(value))
                "SPU Verification" -> Rpcs3Settings.setSpuVerification(asBool(value))
                "PPU Vector NaN Handling" -> Rpcs3Settings.setPpuNanHandling(asBool(value))
                "Use Accurate DFMA" -> Rpcs3Settings.setAccurateDfma(asBool(value))
                "Set DAZ and FTZ" -> Rpcs3Settings.setDazFtz(asBool(value))
                "HLE lwmutex" -> Rpcs3Settings.setHleLwmutex(asBool(value))
                "Sleep Timers Accuracy" -> Rpcs3Settings.setSleepTimersIndex(asInt(value))
                "Debug Console Mode" -> Rpcs3Settings.setDebugConsoleMode(asBool(value))
                else -> return false
            }

            "PS3/Video" -> when (key) {
                "Resolution Scale" -> Rpcs3Settings.setResolutionScalePercent(asInt(value))
                "MSAA" -> Rpcs3Settings.setMsaa(asInt(value))
                "Shader Mode" -> Rpcs3Settings.setShaderMode(asInt(value))
                "Frame Generation" -> Rpcs3Settings.setFrameGeneration(asInt(value))
                "ZeroFG Frame Generation" -> Rpcs3Settings.setZeroFg(asInt(value))
                "Frame Generation Performance Mode" -> Rpcs3Settings.setFrameGenPerformance(asBool(value))
                "Frame Generation Flow Scale" -> Rpcs3Settings.setFrameGenFlowScale(asInt(value))
                "Frame Generation Model" -> Rpcs3Settings.setFrameGenModel(asInt(value))
                "Frame Generation Target Rate" -> Rpcs3Settings.setFrameGenTargetRate(asInt(value))
                "Write Color Buffers" -> Rpcs3Settings.setWriteColorBuffers(asBool(value))
                "Write Depth Buffer" -> Rpcs3Settings.setWriteDepthBuffer(asBool(value))
                "Read Color Buffers" -> Rpcs3Settings.setReadColorBuffers(asBool(value))
                "Read Depth Buffer" -> Rpcs3Settings.setReadDepthBuffer(asBool(value))
                "Strict Rendering Mode" -> Rpcs3Settings.setStrictRendering(asBool(value))
                "Multithreaded RSX" -> Rpcs3Settings.setMultithreadedRsx(asBool(value))
                "Disable ZCull Occlusion Queries" -> Rpcs3Settings.setDisableZcull(asBool(value))
                "Relaxed ZCULL Sync" -> Rpcs3Settings.setRelaxedZcull(asBool(value))
                "Use GPU texture scaling" -> Rpcs3Settings.setGpuTextureScaling(asBool(value))
                "Force CPU Blit" -> Rpcs3Settings.setForceCpuBlit(asBool(value))
                "Shader Compiler Threads" -> Rpcs3Settings.setShaderCompilerThreads(asInt(value))
                "Texture LOD Bias Addend" -> Rpcs3Settings.setTextureLodBias(asInt(value))
                "VRAM allocation limit (MB)" -> Rpcs3Settings.setVramLimitMb(asInt(value))
                "Asynchronous Texture Streaming" -> Rpcs3Settings.setAsyncTextureStreaming(asBool(value))
                "Resolution" -> Rpcs3Settings.setResolution(asInt(value))
                "Anisotropic Filter Override" -> Rpcs3Settings.setAnisotropicFilter(asInt(value))
                // Both of these were written by applyTo() but had no case here, so they hit
                // `else -> return false` and vanished into Unsupported.note(). Stretch only
                // ever reached the core through the legacy EmuCore/GS AspectRatio key above,
                // which is why the Display Mode row looked inert and the new Screen Aspect
                // Ratio row did nothing at all.
                "Stretch To Display Area" -> Rpcs3Settings.setStretchToDisplay(asBool(value))
                "Display Aspect Override" -> Rpcs3Settings.setDisplayAspectPermille(asInt(value))
                else -> return false
            }

            "PS3/Audio" -> when (key) {
                "Audio Format" -> Rpcs3Settings.setAudioFormat(asInt(value))
                "Audio Channel Layout" -> Rpcs3Settings.setAudioChannelLayout(asInt(value))
                "Enable Time Stretching" -> Rpcs3Settings.setTimeStretching(asBool(value))
                "Recording Compatible" -> Rpcs3Settings.setRecordingCompatible(asBool(value))
                "Enable Buffering" -> Rpcs3Settings.setAudioBuffering(asBool(value))
                "Desired Audio Buffer Duration" -> Rpcs3Settings.setAudioBufferDuration(asInt(value))
                "Renderer" -> Rpcs3Settings.setAudioRenderer(asInt(value))
                "Cubeb Backend" -> Rpcs3Settings.setCubebBackend(asInt(value))
                "Microphone Type" -> Rpcs3Settings.setMicrophoneType(asInt(value))
                "Microphone Devices" -> Rpcs3Settings.setMicrophoneDevices(value)
                "Voice Chat Microphone Volume" -> Rpcs3Settings.setVoiceChatMicVolume(asInt(value))
                else -> return false
            }

            "PS3/Overlay" -> when (key) {
                "Enabled" -> Rpcs3Settings.setOverlayEnabled(asBool(value))
                "Detail level" -> Rpcs3Settings.setOverlayDetailIndex(asInt(value))
                "Enable Framerate Graph" -> Rpcs3Settings.setOverlayFramerateGraph(asBool(value))
                "Enable Frametime Graph" -> Rpcs3Settings.setOverlayFrametimeGraph(asBool(value))
                "Font size (px)" -> Rpcs3Settings.setOverlayFontSize(asInt(value))
                "Opacity (%)" -> Rpcs3Settings.setOverlayOpacity(asInt(value))
                "Position" -> Rpcs3Settings.setOverlayPosition(asInt(value))
                "Body Color (hex)" -> Rpcs3Settings.setOverlayBodyColor(value)
                "Body Background (hex)" -> Rpcs3Settings.setOverlayBodyBackground(value)
                "Title Color (hex)" -> Rpcs3Settings.setOverlayTitleColor(value)
                "Title Background (hex)" -> Rpcs3Settings.setOverlayTitleBackground(value)
                else -> return false
            }

            "PS3/Misc" -> when (key) {
                "Silence All Logs" -> Rpcs3Settings.setSilenceAllLogs(asBool(value))
                "Show shader compilation hint" -> Rpcs3Settings.setShaderCompilationHint(asBool(value))
                "Show SPU compilation hint" -> Rpcs3Settings.setSpuCompilationHint(asBool(value))
                else -> return false
            }

            "PS3/Net" -> when (key) {
                "Internet enabled" -> Rpcs3Settings.setInternetEnabled(asBool(value))
                "PSN status" -> Rpcs3Settings.setPsnStatus(asInt(value))
                "UPNP Enabled" -> Rpcs3Settings.setUpnp(asBool(value))
                "IP address" -> Rpcs3Settings.setIpAddress(value)
                "Bind address" -> Rpcs3Settings.setBindAddress(value)
                "DNS address" -> Rpcs3Settings.setDnsAddress(value)
                "IP swap list" -> Rpcs3Settings.setIpSwapList(value)
                "Derive MAC from PSID" -> Rpcs3Settings.setDeriveMacFromPsid(asBool(value))
                "PSN Country" -> Rpcs3Settings.setPsnCountry(value)
                "Clans Enabled" -> Rpcs3Settings.setClansEnabled(asBool(value))
                "Voice Chat Enabled" -> Rpcs3Settings.setVoiceChatEnabled(asBool(value))
                else -> return false
            }

            // The console's own identity, as cellSysutil reports it to games.
            //
            // This whole section was missing, which made "Enter button assignment" inert: it had
            // a field, a UI row and an applyTo write, and then fell through to Unsupported.note()
            // and never reached the core. Everything Settings.applyTo emits has to appear here or
            // it is silently dropped -- there is no build error for a forgotten key.
            //
            // Values cross as indices and Rpcs3Settings turns them into the core's enum NAMES;
            // see the tables there for why an index cannot be mapped arithmetically.
            "PS3/System" -> when (key) {
                "Language" -> Rpcs3Settings.setConsoleLanguage(asInt(value))
                "License Area" -> Rpcs3Settings.setConsoleRegion(asInt(value))
                "Keyboard Type" -> Rpcs3Settings.setKeyboardType(asInt(value))
                "Date Format" -> Rpcs3Settings.setDateFormat(asInt(value))
                "Time Format" -> Rpcs3Settings.setTimeFormat(asInt(value))
                "Enter button assignment" -> Rpcs3Settings.setEnterButtonAssign(asInt(value))
                else -> return false
            }

            // Named for the config node it writes, unlike the PS3/* pseudo-sections above.
            // Without this case the key fell through to the else and was dropped, so the
            // setting never reached the core: savestates failed to lock the SPUs and told
            // the user to enable an option that had no effect however they set it.
            "Savestate" -> when (key) {
                "Compatible Savestate Mode" ->
                    Rpcs3Settings.setCompatibleSavestateMode(asBool(value))
                else -> return false
            }

            else -> return false
        }
        return true
    }

    @JvmStatic
    fun commitSettings() { /* RPCS3 persists on each set */ }

    @JvmStatic
    fun setRenderer(name: String) = Rpcs3Settings.setRenderer(name)

    @JvmStatic
    fun setResolutionScale(percent: Int) =
        Rpcs3Settings.setUpscaleMultiplier(percent / 100f)

    @JvmStatic
    fun setFrameLimit(fps: Int) = Rpcs3Settings.setFrameLimit(fps)

    // ---------------------------------------------------------------
    // Save states
    // ---------------------------------------------------------------

    /**
     * Addressable slots: save to 3, load 3, get that state back.
     *
     * RPCS3 natively offers only a rolling HISTORY -- writing a state pushes it to the front,
     * so index 1 is the newest, 2 the one before it (depth is Savestate@@"Maximum SaveState
     * Files") -- and nothing can be pinned to a chosen number. These used to hand that model
     * straight through, dropping the slot on save and reading it as an age on load, so "save
     * to slot 3" pushed a new newest state and "load slot 3" fetched the fourth-newest. The
     * numbers on screen meant nothing and states appeared to wander between slots.
     *
     * The history is still RPCS3's to manage. The core now also parks a COPY of each save
     * under its slot number, so a slot holds what was put in it until it is overwritten.
     * See _armsx3_saveStateToSlot in armsx3-core.cpp. Slot numbers are 0-based on both
     * sides now, with no index arithmetic in between.
     */
    @JvmStatic
    fun saveState(slot: Int): Boolean =
        if (ArcadeGames.running()) false
        else runCatching { ARMSX3.instance.saveStateToSlot(slot) }.getOrDefault(false)

    // A Namco arcade game is refused on every path (menus, hotkeys, touch buttons): its I/O board
    // is not in a save state, and loading one ends in an I/O error. (From cAmSX3 by Psy3d.)
    @JvmStatic
    fun loadState(slot: Int): Boolean =
        if (ArcadeGames.running()) false
        else runCatching { ARMSX3.instance.loadStateFromSlot(slot) }.getOrDefault(false)

    /** Whether this slot holds a state. */
    @JvmStatic
    fun hasState(slot: Int): Boolean =
        runCatching { ARMSX3.instance.hasStateInSlot(slot) }.getOrDefault(false)

    /** Whether this slot's state is in a format this build can load. */
    @JvmStatic
    fun isStateReadable(slot: Int): Boolean =
        runCatching { ARMSX3.instance.isStateSlotReadable(slot) }.getOrDefault(true)

    /**
     * Delete a slot's state and its thumbnail.
     *
     * The core resolves the filename itself: the extension depends on which build wrote the
     * state (.zst today, .gz and bare historically), and the picker used to build a path by
     * hand -- from getGamePathSlot, which answers occupancy rather than a path, so the delete
     * always failed (issue #80).
     */
    @JvmStatic
    fun deleteState(slot: Int): Boolean =
        runCatching { ARMSX3.instance.deleteStateFromSlot(slot) }.getOrDefault(false)

    /**
     * The auto-save lives one slot above the ten the picker shows.
     *
     * Auto-save-on-exit, auto-load-on-boot and the interval auto-save were ARMSX2 shims that
     * returned false and were never ported, so all three toggles persisted, read back, and
     * did nothing -- the interval job woke on schedule for a function that always failed.
     * Nothing bounds a slot number on either side of the JNI, so they reuse the numbered-slot
     * path that works rather than growing a second mechanism, and the user's ten stay theirs.
     */
    const val AUTOSAVE_SLOT = 10

    @JvmStatic
    fun hasAutosaveState(): Boolean = hasState(AUTOSAVE_SLOT)

    @JvmStatic
    fun saveAutosaveState(): Boolean = saveState(AUTOSAVE_SLOT)

    @JvmStatic
    fun loadAutosaveState(): Boolean = loadState(AUTOSAVE_SLOT)

    /**
     * Absolute path a slot's state file would occupy, whether or not one is there.
     *
     * gamePathForSlot answers with the TITLE ID -- the picker wants it as a subtitle -- so
     * anything treating it as a path gets a relative name that resolves against the process
     * working directory. Import did exactly that. This is the real location, built the way
     * armsx3_slot_dir builds it natively.
     */
    @JvmStatic
    fun slotFilePath(slot: Int): String? = runCatching {
        val title = ARMSX3.instance.getTitleId().takeIf { it.isNotEmpty() } ?: return null
        val root = com.armsx2.runtime.MainActivityRuntime.systemDirPosix()
            ?: com.armsx2.runtime.MainActivityRuntime.instance
                ?.applicationContext?.getExternalFilesDir(null)?.absolutePath
            ?: return null
        java.io.File(root, "config/savestates/$title/armsx3_slots/slot$slot.SAVESTAT.zst").absolutePath
    }.getOrNull()

    /**
     * Occupancy for the slot picker, which treats a non-empty string as "this slot has
     * something in it" and shows the last path segment as the tile's subtitle.
     *
     * This was a stub returning "", so every tile read as empty and Load was disabled on all
     * ten of them no matter what was on disk. Saving had been working the whole time and
     * there was no way to see it. hasState was written for exactly this and had no callers.
     *
     * The title id is the subtitle rather than a file path: the picker strips to the last
     * segment and drops the extension, which would turn the real path into "slot0.SAVESTAT".
     * Empty when no game is running, since slots are per title and the core cannot resolve
     * which title's slots to answer for.
     */
    /**
     * When this slot was written, as epoch millis, or 0 when it holds nothing.
     *
     * The state file's own timestamp rather than anything recorded inside it: the core stamps
     * a creation time into the savestate, but reading it back means decompressing a header
     * for every one of ten tiles each time the picker opens.
     */
    @JvmStatic
    fun slotSavedAt(slot: Int): Long = runCatching {
        val path = slotFilePath(slot) ?: return 0L
        java.io.File(path).takeIf { it.isFile }?.lastModified() ?: 0L
    }.getOrDefault(0L)

    /**
     * Slot preview as PNG bytes, or null.
     *
     * The core writes "AX3T" + u32 width + u32 height + RGBA8 beside the state when it saves.
     * Read here rather than through JNI because the file sits under a path this side already
     * knows, and re-encoded to PNG because the picker decodes with BitmapFactory. Encoding on
     * this side keeps a compressor out of the emulator core for what is only ever a tile.
     */
    @JvmStatic
    fun thumbnailForSlot(slot: Int): ByteArray? = runCatching {
        val title = ARMSX3.instance.getTitleId().takeIf { it.isNotEmpty() } ?: return null
        // systemDirPosix() is null on the DEFAULT install, where no folder was ever picked,
        // so this returned no thumbnail at all for most setups -- the tiles read as empty
        // while the files sat on disk beside the states they belong to. Same fallback
        // inputProfilesDir() uses, and getExternalFilesDir is where the native core roots
        // fs::get_config_dir(), which is where it wrote these.
        val root = com.armsx2.runtime.MainActivityRuntime.systemDirPosix()
            ?: com.armsx2.runtime.MainActivityRuntime.instance
                ?.applicationContext?.getExternalFilesDir(null)?.absolutePath
            ?: return null
        val bitmap = thumbnailBitmap(java.io.File(root, "config/savestates/$title/armsx3_slots/slot$slot.thumb"))
            ?: return null

        java.io.ByteArrayOutputStream().use { out ->
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
            bitmap.recycle()
            out.toByteArray()
        }
    }.getOrNull()

    /**
     * A slot preview file ("AX3T" + u32 width + u32 height + RGBA8) as a bitmap, or null.
     *
     * By file rather than by slot so the Save Manager can show one for a game that is not
     * running: [thumbnailForSlot] resolves the slot against the running title.
     */
    @JvmStatic
    fun thumbnailBitmap(file: java.io.File): android.graphics.Bitmap? = runCatching {
        if (!file.isFile) return null

        val raw = file.readBytes()
        val header = 12
        if (raw.size < header || raw[0] != 'A'.code.toByte() || raw[1] != 'X'.code.toByte() ||
            raw[2] != '3'.code.toByte() || raw[3] != 'T'.code.toByte()
        ) return null

        val buf = java.nio.ByteBuffer.wrap(raw).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val width = buf.getInt(4)
        val height = buf.getInt(8)
        // Trust nothing about a file on shared storage: a bad size here is an allocation, not
        // a parse error.
        if (width !in 1..4096 || height !in 1..4096) return null
        if (raw.size < header + width * height * 4) return null

        android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888).apply {
            copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(raw, header, width * height * 4))
        }
    }.getOrNull()

    @JvmStatic
    fun gamePathForSlot(slot: Int): String {
        if (!hasState(slot)) return ""
        return runCatching { ARMSX3.instance.getTitleId() }.getOrDefault("").ifEmpty { "SAVESTATE" }
    }

    // ---------------------------------------------------------------
    // Identity / stats
    // ---------------------------------------------------------------

    @JvmStatic
    fun getTitleId(): String = runCatching { ARMSX3.instance.getTitleId() }.getOrDefault("")

    @JvmStatic
    fun getTitle(): String = runCatching { ARMSX3.instance.getTitle() }.getOrNull().orEmpty()

    @JvmStatic
    fun getVersion(): String = runCatching { ARMSX3.instance.getVersion() }.getOrDefault("")

    /**
     * The FPS RPCS3's performance overlay shows: the frames the game presented between two readings,
     * over the time between them. A reading comes no sooner than 400 ms after the last, so callers
     * asking more often share it; one after more than two seconds starts over (0) rather than
     * averaging the gap, which could reach back into another game.
     */
    @JvmStatic
    fun getFps(): Float = synchronized(fpsLock) {
        val now = android.os.SystemClock.elapsedRealtimeNanos()
        val frames = runCatching { ARMSX3.instance.getPresentedFrames() }.getOrDefault(0L)
        val gap = now - fpsAtNs
        if (fpsFrames < 0 || frames < fpsFrames || gap > 2_000_000_000L) {
            fpsFrames = frames
            fpsAtNs = now
            fps = 0f
        } else if (gap >= 400_000_000L) {
            fps = (frames - fpsFrames) * 1e9f / gap
            fpsFrames = frames
            fpsAtNs = now
        }
        fps
    }

    /** Frames the game has presented so far: one cheap counter read, for callers keeping their own
     *  window (the underclock's Auto mode) without disturbing [getFps]'s shared one. */
    @JvmStatic
    fun presentedFrames(): Long = runCatching { ARMSX3.instance.getPresentedFrames() }.getOrDefault(-1L)

    private val fpsLock = Any()
    private var fpsFrames = -1L
    private var fpsAtNs = 0L
    private var fps = 0f

    // ---------------------------------------------------------------
    // Pad input
    // ---------------------------------------------------------------

    /** PS3 pad ports. CELL_PAD_MAX_PORT_NUM -- no multitap, these are all real. */
    const val MAX_PORTS = 7

    /**
     * Live pad state, per port.
     *
     * RPCS3 wants a full snapshot each call, so a per-button event has to be
     * merged into the port's state and the whole thing re-sent. This was a
     * single set of fields, which is why every player shared one pad.
     *
     * Stick DIRECTIONS are held separately rather than collapsed into an axis
     * byte on arrival. The app sends one direction at a time (code 110-123 with
     * a magnitude), so folding them together immediately loses the information
     * needed to release one direction without recentring the axis while its
     * opposite is still held -- the diagonal would snap back to centre.
     */
    private class PadState {
        var digital1 = 0
        var digital2 = 0
        /** [lsUp, lsRight, lsDown, lsLeft, rsUp, rsRight, rsDown, rsLeft], 0f..1f. */
        val dir = FloatArray(8)

        /** Analog pressure per pressure-capable button, in CELL_PAD press-offset
         *  order, 1..255, or 0 for "leave this one digital". See [PRESSURE_SLOT]. */
        val pressure = IntArray(PRESSURE_SLOTS)

        /** Last array actually pushed, so an all-digital pad does not send one
         *  JNI call per input event for values that never change. */
        val pressureSent = IntArray(PRESSURE_SLOTS)

        /** Opposing directions cancel; 128 is centre, matching CELL_PAD. Each side scales to its
         *  own end, so a full push reads 0 up/left and 255 down/right, as a real DualShock 3 sends
         *  and RPCS3's ConvertAxis gives. One 127 scale for both sides stopped full up and full
         *  left at 1, one step short (ARMSX3 #198: full up / full left walked, the rest ran).
         *  Rounded, so a push within half a step of either end reaches it. */
        private fun axis(pos: Int, neg: Int): Int {
            val v = dir[pos] - dir[neg]
            return (128.5f + v * (if (v < 0f) 128f else 127f)).toInt().coerceIn(0, 255)
        }

        fun leftX() = axis(1, 3)
        fun leftY() = axis(2, 0)
        fun rightX() = axis(5, 7)
        fun rightY() = axis(6, 4)

        fun reset() {
            digital1 = 0
            digital2 = 0
            dir.fill(0f)
            pressure.fill(0)
            // NOT pressureSent: it tracks what the core currently holds, and the
            // core is not reset here. Clearing it would skip the push that tells
            // the core to drop a pressure left applied from before the reset.
        }
    }

    private val pads = Array(MAX_PORTS) { PadState() }

    /**
     * ARMSX2 pad button indices -> PS3 CELL_PAD bits.
     *
     * ARMSX2's indices come from PCSX2's pad enum. The face buttons do NOT line
     * up positionally between the two consoles' enums, so this is an explicit
     * table rather than arithmetic - an off-by-one here swaps Cross and Circle,
     * which is the kind of bug that looks like "controls feel wrong" instead of
     * an obvious failure.
     */
    /**
     * ARMSX2 button codes -> PS3 CELL_PAD bits.
     *
     * The codes are ANDROID KEYCODES, not PCSX2 pad indices. Every button in
     * ControllerMappings.ACTIONS carries a KeyEvent.KEYCODE_BUTTON_* as its
     * native code, and both the touch overlay and the physical-pad dispatch send
     * that value straight through.
     *
     * This table was originally written against PCSX2's 0..16 pad enum, so every
     * real press (cross = 96, L2 = 104, ...) fell through to `else -> 0` and NO
     * button ever reached the emulator. It was invisible for a long time because
     * nothing had booted far enough to need input; the first thing to expose it
     * was a cellMsgDialog whose OK could not be pressed.
     *
     * Analog sticks do not come through here -- they arrive on the separate
     * 110-123 block, see dirSlot().
     */
    private fun applyButton(pad: PadState, index: Int, pressed: Boolean) {
        val d1 = when (index) {
            KeyEvent.KEYCODE_DPAD_UP -> Digital1Flags.CELL_PAD_CTRL_UP.bit
            KeyEvent.KEYCODE_DPAD_RIGHT -> Digital1Flags.CELL_PAD_CTRL_RIGHT.bit
            KeyEvent.KEYCODE_DPAD_DOWN -> Digital1Flags.CELL_PAD_CTRL_DOWN.bit
            KeyEvent.KEYCODE_DPAD_LEFT -> Digital1Flags.CELL_PAD_CTRL_LEFT.bit
            KeyEvent.KEYCODE_BUTTON_SELECT -> Digital1Flags.CELL_PAD_CTRL_SELECT.bit
            KeyEvent.KEYCODE_BUTTON_START -> Digital1Flags.CELL_PAD_CTRL_START.bit
            KeyEvent.KEYCODE_BUTTON_THUMBL -> Digital1Flags.CELL_PAD_CTRL_L3.bit
            KeyEvent.KEYCODE_BUTTON_THUMBR -> Digital1Flags.CELL_PAD_CTRL_R3.bit
            else -> 0
        }
        val d2 = when (index) {
            KeyEvent.KEYCODE_BUTTON_Y -> Digital2Flags.CELL_PAD_CTRL_TRIANGLE.bit
            KeyEvent.KEYCODE_BUTTON_B -> Digital2Flags.CELL_PAD_CTRL_CIRCLE.bit
            KeyEvent.KEYCODE_BUTTON_A -> Digital2Flags.CELL_PAD_CTRL_CROSS.bit
            KeyEvent.KEYCODE_BUTTON_X -> Digital2Flags.CELL_PAD_CTRL_SQUARE.bit
            KeyEvent.KEYCODE_BUTTON_L1 -> Digital2Flags.CELL_PAD_CTRL_L1.bit
            KeyEvent.KEYCODE_BUTTON_R1 -> Digital2Flags.CELL_PAD_CTRL_R1.bit
            KeyEvent.KEYCODE_BUTTON_L2 -> Digital2Flags.CELL_PAD_CTRL_L2.bit
            KeyEvent.KEYCODE_BUTTON_R2 -> Digital2Flags.CELL_PAD_CTRL_R2.bit
            else -> 0
        }

        if (d1 != 0) pad.digital1 = if (pressed) pad.digital1 or d1 else pad.digital1 and d1.inv()
        if (d2 != 0) pad.digital2 = if (pressed) pad.digital2 or d2 else pad.digital2 and d2.inv()
    }

    /**
     * Analog stick directions. The input layer sends these as pad "buttons" with
     * a 0..32767 magnitude, using PCSX2's analog code block:
     *
     *   110 L-up  111 L-right  112 L-down  113 L-left
     *   120 R-up  121 R-right  122 R-down  123 R-left
     *
     * applyButton had no case for them, so every one fell through to `else -> 0`
     * and both sticks read dead centre forever. Nothing reported it as a stick
     * bug because the d-pad still worked.
     */
    private fun dirSlot(index: Int) = when (index) {
        110 -> 0; 111 -> 1; 112 -> 2; 113 -> 3
        120 -> 4; 121 -> 5; 122 -> 6; 123 -> 7
        else -> -1
    }

    // ---- Digital transition pacing -----------------------------------------------------------
    //
    // The guest polls cellPad at ITS rate -- 33ms at 30fps -- and a press plus its release are two
    // separate snapshot pushes with nothing between them. A press shorter than one poll interval
    // therefore lands entirely between polls and the game never sees it. Steady presses always
    // span a poll, which is why a button works everywhere except during a rapid mash, and why a
    // held button (crouch) keeps working while everything tapped alongside it does not.
    //
    // GestureLayer already knew this and works around it locally with a 40ms hold in pulse();
    // ordinary touch taps and physical controller presses had no equivalent. Reported on Iron
    // Man's quick-time event, where circle has to be pressed repeatedly and does not register.
    //
    // Simply DELAYING a too-short release is not enough, and would look identical to the bug: in a
    // mash, press N's deferred release collides with press N+1 and the game sees one long press
    // instead of several, while a QTE is counting presses. So each transition is given its own
    // slot instead -- press visible for MIN_MS, then release visible for MIN_MS, then the next
    // press -- which is what makes a mash arrive as distinct presses rather than a hold.
    //
    // Each transition is held until the game has READ the pad once (cellPadGetData and friends,
    // counted in the core), then the next one may show. That is exactly one game frame, whatever
    // the game's frame rate: a tap at 30 fps still spans a poll, and a one-frame input at 60 fps
    // stays one frame. A fixed 40ms hold did the first and broke the second -- Virtua Fighter 5's
    // Snap Knee Lift (G released within one frame) could not be done from 0.9 on, because the
    // release was held back into the third frame.
    //
    // TRANSITION_MAX_HOLD_MS is the ceiling: a game that is not reading the pad (paused, loading)
    // or a core too old to count reads falls back to the old 40ms slot.
    private const val TRANSITION_MAX_HOLD_MS = 40L

    // How often a queued transition checks whether the game has read the one before it.
    private const val TRANSITION_POLL_MS = 1L

    // Queue depth guard: if the guest stops consuming (paused, load screen) a held-down mash must
    // not accumulate unboundedly.
    private const val TRANSITION_MAX_PENDING = 8

    private val transitionScheduler by lazy {
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "armsx3-pad-pacing").apply { isDaemon = true }
        }
    }

    // The last transition made visible per (port, button): the game's read count just after it
    // was pushed (-1 when the core cannot count), and when.
    private class Shown(val reads: Long, val at: Long)

    private val shownTransition = HashMap<Long, Shown>()

    // Transitions waiting for the game to read the one before them, oldest first. The head stays
    // in the queue while it is being applied, so a new edge arriving meanwhile queues behind it.
    private val pendingTransitions = HashMap<Long, ArrayDeque<Boolean>>()

    private var pacingPoller: java.util.concurrent.ScheduledFuture<*>? = null

    // The last state each button was asked for, so a REPEAT can be told from an EDGE.
    //
    // Analog triggers write through here on every motion event -- dozens a second while held,
    // every one of them "pressed" -- and pacing a repeat is meaningless: there is no
    // transition to hold open. Worse, the repeats consumed the queue, so the release that
    // followed was the entry that hit the cap and got dropped, leaving the button stuck down
    // until the next press. That is the "R2 double-presses, or sticks until I press it again"
    // report, and it is why only triggers showed it.
    private val lastRequested = HashMap<Long, Boolean>()

    private const val PACE_SKIP = 0    // queued or dropped: the caller does nothing
    private const val PACE_REPEAT = 1  // same state again: apply now, nothing to hold
    private const val PACE_EDGE = 2    // a transition: apply now, then markShown()

    private fun padReadCount(port: Int): Long =
        runCatching { ARMSX3.instance.padReadCount(port) }.getOrDefault(-1L)

    // Has the game read the pad since the last transition of this button was shown? Under the lock.
    private fun transitionSeen(key: Long, port: Int, now: Long): Boolean {
        val shown = shownTransition[key] ?: return true

        if (now - shown.at >= TRANSITION_MAX_HOLD_MS) {
            return true
        }

        if (shown.reads < 0) {
            return false
        }

        val reads = padReadCount(port)
        return reads >= 0 && reads > shown.reads
    }

    // Record a transition as visible. Called AFTER it has been pushed, so a read counted here can
    // only be one that saw it.
    private fun markShown(port: Int, index: Int) {
        val key = (port.toLong() shl 32) or (index.toLong() and 0xffffffffL)
        val shown = Shown(padReadCount(port), android.os.SystemClock.uptimeMillis())

        synchronized(pendingTransitions) {
            shownTransition[key] = shown
        }
    }

    /**
     * Apply a digital press/release, pacing it so the guest cannot miss it.
     *
     * PACE_REPEAT / PACE_EDGE: the caller applies and pushes now (and for an edge, then calls
     * markShown). PACE_SKIP: queued for later, or folded away; the caller does nothing.
     */
    private fun paceDigital(port: Int, index: Int, pressed: Boolean): Int {
        val key = (port.toLong() shl 32) or (index.toLong() and 0xffffffffL)
        val now = android.os.SystemClock.uptimeMillis()

        synchronized(pendingTransitions) {
            val queue = pendingTransitions.getOrPut(key) { ArrayDeque() }

            // Not an edge: the button is already being asked for the state it is in. Let it
            // straight through without touching the pacing, so an analog trigger's stream of
            // same-state updates keeps its pressure current. While transitions are queued the
            // last of them already ends in this state, so it waits for them instead.
            if (lastRequested[key] == pressed) {
                return if (queue.isEmpty()) PACE_REPEAT else PACE_SKIP
            }

            lastRequested[key] = pressed

            if (queue.isEmpty() && transitionSeen(key, port, now)) {
                return PACE_EDGE
            }

            if (queue.size >= TRANSITION_MAX_PENDING) {
                // Full: fold this edge away with the one before it rather than grow the backlog.
                // A press is dropped (the button stays as it was); a release removes the press
                // queued before it, so the button can never be left stuck down.
                if (!pressed && queue.size > 1 && queue.last()) {
                    queue.removeLast()
                } else if (pressed) {
                    lastRequested[key] = false
                } else {
                    queue.addLast(false)
                }

                return PACE_SKIP
            }

            queue.addLast(pressed)
            startPacingPoller()
            return PACE_SKIP
        }
    }

    // Under the lock.
    private fun startPacingPoller() {
        if (pacingPoller != null) {
            return
        }

        pacingPoller = transitionScheduler.scheduleWithFixedDelay(
            { drainTransitions() }, TRANSITION_POLL_MS, TRANSITION_POLL_MS,
            java.util.concurrent.TimeUnit.MILLISECONDS,
        )
    }

    // On the pacing thread: show each button's next queued transition once the game has read the
    // one before it.
    private fun drainTransitions() {
        val ready = ArrayList<Pair<Long, Boolean>>()
        val now = android.os.SystemClock.uptimeMillis()

        synchronized(pendingTransitions) {
            for ((key, queue) in pendingTransitions) {
                val next = queue.firstOrNull() ?: continue

                if (transitionSeen(key, (key shr 32).toInt(), now)) {
                    ready += key to next
                }
            }

            if (ready.isEmpty() && pendingTransitions.values.all { it.isEmpty() }) {
                pacingPoller?.cancel(false)
                pacingPoller = null
                return
            }
        }

        for ((key, pressed) in ready) {
            val port = (key shr 32).toInt()
            val index = key.toInt()

            runCatching {
                val pad = pads.getOrNull(port)

                if (pad != null) {
                    applyButton(pad, index, pressed)
                    push(port)
                }
            }

            val shown = Shown(padReadCount(port), android.os.SystemClock.uptimeMillis())

            synchronized(pendingTransitions) {
                shownTransition[key] = shown
                pendingTransitions[key]?.removeFirstOrNull()
            }
        }
    }

    /**
     * Attach or detach the emulated PS3 keyboard.
     *
     * RPCS3 decides this once, in Emulator::Load, from Input/Output@@Keyboard --
     * there is no live attach the way a USB device has one. So this writes the
     * setting and the next boot picks it up; a running game keeps whatever it
     * started with. Flipping it mid-game and expecting cellKb to notice is the one
     * thing this cannot do.
     */
    @JvmStatic
    fun setKeyboardEnabled(enabled: Boolean) {
        Rpcs3Settings.setKeyboardHandler(enabled)
    }

    // ---- RPCN ----
    //
    // Thin pass-throughs; every one blocks on the network and the callers run them off the
    // main thread. A failure comes back as a sentence from the core rather than a code, so
    // the two error enums are not duplicated here.

    @JvmStatic
    fun rpcnGetConfig(): String =
        runCatching { ARMSX3.instance.rpcnGetConfig() }.getOrDefault("")

    @JvmStatic
    fun rpcnSetConfig(host: String, npid: String, password: String, token: String) {
        runCatching { ARMSX3.instance.rpcnSetConfig(host, npid, password, token) }
    }

    @JvmStatic
    fun rpcnAddFriend(npid: String): String =
        runCatching { ARMSX3.instance.rpcnAddFriend(npid) }.getOrElse { it.message ?: "" }

    fun rpcnRemoveFriend(npid: String): String =
        runCatching { ARMSX3.instance.rpcnRemoveFriend(npid) }.getOrElse { it.message ?: "" }

    fun rpcnGetFriends(): String =
        runCatching { ARMSX3.instance.rpcnGetFriends() }.getOrElse { "{}" }

    /** In-game voice chat's other players: (npid, muted). Empty with no game or no voice chat. */
    fun voiceChatMembers(): List<Pair<String, Boolean>> = runCatching {
        val a = org.json.JSONArray(ARMSX3.instance.voiceChatMembers())
        (0 until a.length()).map { a.getJSONObject(it).let { o -> o.getString("npid") to o.optBoolean("muted") } }
    }.getOrElse { emptyList() }

    fun voiceChatSetMemberMuted(npid: String, muted: Boolean) {
        runCatching { ARMSX3.instance.voiceChatSetMemberMuted(npid, muted) }
    }

    fun voiceChatMicMuted(): Boolean = runCatching { ARMSX3.instance.voiceChatMicMuted() }.getOrElse { false }

    /** Mutes or unmutes our microphone in voice chat; the new state. */
    fun voiceChatToggleMic(): Boolean = runCatching { ARMSX3.instance.voiceChatToggleMic() }.getOrElse { false }

    fun rpcnFriendsSession(open: Boolean): String =
        runCatching { ARMSX3.instance.rpcnFriendsSession(open) }.getOrElse { it.message ?: "" }

    fun rpcnGetInvites(): String =
        runCatching { ARMSX3.instance.rpcnGetInvites() }.getOrElse { "[]" }

    fun rpcnAcceptInvite(id: Long): String =
        runCatching { ARMSX3.instance.rpcnAcceptInvite(id) }.getOrElse { it.message ?: "" }

    fun rpcnDeclineInvite(id: Long): String =
        runCatching { ARMSX3.instance.rpcnDeclineInvite(id) }.getOrElse { it.message ?: "" }

    fun rpcnCreateAccount(npid: String, password: String, onlineName: String, email: String): String =
        runCatching { ARMSX3.instance.rpcnCreateAccount(npid, password, onlineName, email) }
            .getOrElse { "Could not reach the emulator core." }

    @JvmStatic
    fun rpcnResendToken(npid: String, password: String): String =
        runCatching { ARMSX3.instance.rpcnResendToken(npid, password) }
            .getOrElse { "Could not reach the emulator core." }

    @JvmStatic
    fun rpcnSendResetToken(npid: String, email: String): String =
        runCatching { ARMSX3.instance.rpcnSendResetToken(npid, email) }
            .getOrElse { "Could not reach the emulator core." }

    @JvmStatic
    fun rpcnResetPassword(npid: String, token: String, password: String): String =
        runCatching { ARMSX3.instance.rpcnResetPassword(npid, token, password) }
            .getOrElse { "Could not reach the emulator core." }

    @JvmStatic
    fun rpcnSignIn(host: String, npid: String, password: String, token: String): String =
        runCatching { ARMSX3.instance.rpcnSignIn(host, npid, password, token) }
            .getOrElse { "Could not reach the emulator core." }

    @JvmStatic
    fun rpcnTestLogin(): String =
        runCatching { ARMSX3.instance.rpcnTestLogin() }
            .getOrElse { "Could not reach the emulator core." }

    /** Arm an RSX frame capture. The RSX thread acts on it at the next frame boundary, so
     *  nothing happens until a frame is actually rendered -- close the pause menu first. */
    @JvmStatic
    fun captureFrame() {
        runCatching { ARMSX3.instance.captureFrame() }
    }

    /** Arm a frame dump: the next frame with real drawing is saved as PNGs to config/captures/.
     *  Like a capture, it waits for a frame to be rendered, so close the pause menu first. False when
     *  the active renderer cannot do it. */
    @JvmStatic
    fun dumpFrame(mode: Int): Boolean =
        runCatching { ARMSX3.instance.dumpFrame(mode) }.getOrDefault(false)

    /** The game's frame at its own size, as raw pixels in [rawPath] (read with [thumbnailBitmap]).
     *  Waits up to a second for a running game's next frame. False without a frame to give. */
    @JvmStatic
    fun saveScreenshot(rawPath: String): Boolean =
        runCatching { ARMSX3.instance.saveScreenshot(rawPath) }.getOrDefault(false)

    @JvmStatic
    fun rpcnDeleteTrophies(): String =
        runCatching { ARMSX3.instance.rpcnDeleteTrophies() }
            .getOrElse { "Could not reach the emulator core." }

    @JvmStatic
    fun rpcnAddHost(desc: String, host: String): String =
        runCatching { ARMSX3.instance.rpcnAddHost(desc, host) }
            .getOrElse { "Could not reach the emulator core." }

    @JvmStatic
    fun rpcnDelHost(desc: String, host: String): String =
        runCatching { ARMSX3.instance.rpcnDelHost(desc, host) }
            .getOrElse { "Could not reach the emulator core." }

    @JvmStatic
    fun rpcnResetHosts() {
        runCatching { ARMSX3.instance.rpcnResetHosts() }
    }

    @JvmStatic
    fun rpcnSetIpv6(enabled: Boolean) {
        runCatching { ARMSX3.instance.rpcnSetIpv6(enabled) }
    }

    @JvmStatic
    fun rpcnStatus(): String =
        runCatching { ARMSX3.instance.rpcnStatus() }.getOrDefault("")

    @JvmStatic
    fun rpcnSignedIn(): Boolean =
        runCatching { ARMSX3.instance.rpcnSignedIn() }.getOrDefault(false)

    @JvmStatic
    fun setMicDevices(list: String) {
        runCatching { ARMSX3.instance.setMicDevices(list) }
    }

    @JvmStatic
    fun micTestStart(device: String): Boolean =
        runCatching { ARMSX3.instance.micTestStart(device) }.getOrDefault(false)

    @JvmStatic
    fun micTestLevel(): Float =
        runCatching { ARMSX3.instance.micTestLevel() }.getOrDefault(-1f)

    @JvmStatic
    fun micTestStop() {
        runCatching { ARMSX3.instance.micTestStop() }
    }

    @JvmStatic
    fun skylanderLoad(path: String): Int =
        runCatching { ARMSX3.instance.skylanderLoad(path) }.getOrDefault(-1)

    @JvmStatic
    fun skylanderRemove(slot: Int): Boolean =
        runCatching { ARMSX3.instance.skylanderRemove(slot) }.getOrDefault(false)

    /** The colour the game lit the Skylanders portal, 0xRRGGBB, or 0 before it sets one. */
    @JvmStatic
    fun skylanderLight(): Int =
        runCatching { ARMSX3.instance.skylanderLight() }.getOrDefault(0)

    @JvmStatic
    fun infinityLoad(path: String, position: Int): Boolean =
        runCatching { ARMSX3.instance.infinityLoad(path, position) }.getOrDefault(false)

    @JvmStatic
    fun infinityRemove(position: Int): Boolean =
        runCatching { ARMSX3.instance.infinityRemove(position) }.getOrDefault(false)

    @JvmStatic
    fun dimensionsLoad(path: String, index: Int): Boolean =
        runCatching { ARMSX3.instance.dimensionsLoad(path, index) }.getOrDefault(false)

    @JvmStatic
    fun dimensionsRemove(index: Int): Boolean =
        runCatching { ARMSX3.instance.dimensionsRemove(index) }.getOrDefault(false)

    @JvmStatic
    fun skylanderCreate(path: String, id: Int, variant: Int): Boolean =
        runCatching { ARMSX3.instance.skylanderCreate(path, id, variant) }.getOrDefault(false)

    @JvmStatic
    fun infinityCreate(path: String, figure: Int, series: Int): Boolean =
        runCatching { ARMSX3.instance.infinityCreate(path, figure, series) }.getOrDefault(false)

    @JvmStatic
    fun dimensionsCreate(path: String, id: Int): Boolean =
        runCatching { ARMSX3.instance.dimensionsCreate(path, id) }.getOrDefault(false)

    @JvmStatic
    fun avatarList(): String =
        runCatching { ARMSX3.instance.avatarList() }.getOrDefault("")

    @JvmStatic
    fun avatarCurrent(): String =
        runCatching { ARMSX3.instance.avatarCurrent() }.getOrDefault("")

    @JvmStatic
    fun avatarImage(path: String): ByteArray? =
        runCatching { ARMSX3.instance.avatarImage(path) }.getOrNull()

    @JvmStatic
    fun avatarSelect(path: String): Boolean =
        runCatching { ARMSX3.instance.avatarSelect(path) }.getOrDefault(false)

    @JvmStatic
    fun avatarUseImage(png: ByteArray): Boolean =
        runCatching { ARMSX3.instance.avatarUseImage(png) }.getOrDefault(false)

    @JvmStatic
    fun usbSetPassthrough(fds: String) {
        runCatching { ARMSX3.instance.usbSetPassthrough(fds) }
    }

    /** Which real portals the running game's USB scan took: bits 1 Skylanders, 2 Infinity, 4 Dimensions. */
    @JvmStatic
    fun usbPassedThrough(): Int =
        runCatching { ARMSX3.instance.usbPassedThrough() }.getOrDefault(0)

    /** Why a game thread died of a fatal error since the last call, or "" (GameErrorBanner). */
    @JvmStatic
    fun takeGameError(): String =
        runCatching { ARMSX3.instance.takeGameError() }.getOrDefault("")

    /** True once, when a game pipeline failed on Qualcomm's own driver (GameErrorNotice.showDriverHint). */
    @JvmStatic
    fun takeDriverHint(): Boolean =
        runCatching { ARMSX3.instance.takeDriverHint() }.getOrDefault(false)

    /** One key transition for cellKb. See ARMSX3.keyboardKey. */
    @JvmStatic
    fun keyboardKey(androidKeyCode: Int, unicode: Int, pressed: Boolean): Boolean =
        runCatching {
            ARMSX3.instance.keyboardKey(androidKeyCode, unicode, pressed, false)
        }.getOrDefault(false)

    @JvmStatic
    fun setPadButton(port: Int, index: Int, range: Int, pressed: Boolean) {
        // Arcade romset 3.0: the player's Arcade Controls, as the buttons built into the game.
        if (PadRemap.send(port, index, range, pressed) { i, r, p -> gamePadButton(port, i, r, p) }) return
        gamePadButton(port, index, range, pressed)
    }

    private fun gamePadButton(port: Int, index: Int, range: Int, pressed: Boolean) {
        val pad = pads.getOrNull(port) ?: return
        val slot = dirSlot(index)
        var edge = false
        if (slot >= 0) {
            // `range` is the deflection. A press with range 0 (the input layer's
            // "full press" convention for digital keys bound to a stick row)
            // still means fully deflected.
            pad.dir[slot] = when {
                !pressed -> 0f
                range <= 0 -> 1f
                else -> (range / 32767f).coerceIn(0f, 1f)
            }
        } else {
            // Paced: a press too short to span a guest poll would otherwise be dropped entirely.
            val pace = paceDigital(port, index, pressed)

            if (pace == PACE_SKIP) {
                return
            }

            edge = pace == PACE_EDGE

            applyButton(pad, index, pressed)

            // `range` was dropped here for every non-stick button, so a physical
            // trigger and the touch overlay's pressure modifier both arrived with
            // a magnitude that nothing ever read: the button was pressed or it was
            // not. Same "range 0 means a full press" convention as the stick rows
            // above, so a plain digital press still reads as 255.
            val pslot = PRESSURE_SLOT[index] ?: -1
            if (pslot >= 0) {
                pad.pressure[pslot] = when {
                    !pressed -> 0
                    range <= 0 -> 255
                    else -> ((range / 32767f) * 255f).toInt().coerceIn(1, 255)
                }
            }
        }
        push(port)

        if (edge) {
            markShown(port, index)
        }
    }

    @JvmStatic
    fun setStick(port: Int, left: Boolean, x: Int, y: Int) {
        val pad = pads.getOrNull(port) ?: return
        // Absolute axis -> the two opposing deflections it implies (inverse of axis()).
        fun split(v: Int): Pair<Float, Float> {
            val d = v.coerceIn(0, 255) - 128
            val n = if (d < 0) d / 128f else d / 127f
            return if (n >= 0f) n to 0f else 0f to -n
        }
        val (xPos, xNeg) = split(x)
        val (yPos, yNeg) = split(y)
        val base = if (left) 0 else 4
        pad.dir[base + 1] = xPos; pad.dir[base + 3] = xNeg  // right / left
        pad.dir[base + 2] = yPos; pad.dir[base + 0] = yNeg  // down / up
        push(port)
    }

    private fun push(port: Int) {
        val pad = pads.getOrNull(port) ?: return
        runCatching {
            // Pressure first: overlayPadData is what writes each button's value, so
            // it has to see the current pressure to apply it in the same push.
            if (!pad.pressure.contentEquals(pad.pressureSent)) {
                if (ARMSX3.instance.overlayPadPressure(port, pad.pressure)) {
                    pad.pressure.copyInto(pad.pressureSent)
                }
            }
            ARMSX3.instance.overlayPadData(
                port, pad.digital1, pad.digital2,
                pad.leftX(), pad.leftY(), pad.rightX(), pad.rightY(),
            )
        }
    }

    /**
     * Android keycode -> its slot in [PadState.pressure], which is CELL_PAD press
     * offset order (PRESS_RIGHT..PRESS_R2, contiguous in pad_types.h). Only the
     * twelve buttons a PS3 pad reports pressure for; Select, Start, L3 and R3 have
     * no press byte and are absent on purpose.
     */
    private val PRESSURE_SLOT: Map<Int, Int> = mapOf(
        KeyEvent.KEYCODE_DPAD_RIGHT to 0,
        KeyEvent.KEYCODE_DPAD_LEFT to 1,
        KeyEvent.KEYCODE_DPAD_UP to 2,
        KeyEvent.KEYCODE_DPAD_DOWN to 3,
        KeyEvent.KEYCODE_BUTTON_Y to 4,   // triangle
        KeyEvent.KEYCODE_BUTTON_B to 5,   // circle
        KeyEvent.KEYCODE_BUTTON_A to 6,   // cross
        KeyEvent.KEYCODE_BUTTON_X to 7,   // square
        KeyEvent.KEYCODE_BUTTON_L1 to 8,
        KeyEvent.KEYCODE_BUTTON_R1 to 9,
        KeyEvent.KEYCODE_BUTTON_L2 to 10,
        KeyEvent.KEYCODE_BUTTON_R2 to 11,
    )

    private const val PRESSURE_SLOTS = 12

    private fun resetPadState() {
        pads.forEach { it.reset() }
    }

    /** Let go of everything held in the game: a question over it takes the pad, releases included. */
    fun releaseAllButtons() {
        pads.forEachIndexed { port, pad ->
            val held = pad.digital1 != 0 || pad.digital2 != 0 || pad.dir.any { it != 0f } || pad.pressure.any { it != 0 }
            if (held) {
                pad.reset()
                push(port)
            }
        }
    }

    // ---------------------------------------------------------------
    // Android-side knobs (handled outside the core)
    // ---------------------------------------------------------------

    @JvmStatic
    /** Drive PerformanceHintManager from the core's own frame timing. Was a no-op stub
     *  inherited from the ARMSX2 UI port, so the settings toggle did nothing. */
    fun setAdpfEnabled(enabled: Boolean) {
        val ctx = com.armsx2.runtime.MainActivityRuntime.instance?.applicationContext ?: return
        AdpfHinter.setEnabled(ctx, enabled)
    }
    @JvmStatic
    fun setAffinityMode(mode: Int) { Unsupported.note("setAffinityMode") }

    @JvmStatic
    fun log(msg: String) { android.util.Log.i("ARMSX3", msg) }

    // ---------------------------------------------------------------
    // Java-side helpers ARMSX2's UI expects
    // ---------------------------------------------------------------

    @JvmStatic
    fun getContext(): Context? = appContext

    @JvmStatic
    fun createDirectoryPath(path: String): Boolean =
        runCatching { File(path).let { it.exists() || it.mkdirs() } }.getOrDefault(false)

    @JvmStatic
    fun createFilePath(path: String): Boolean = runCatching {
        val f = File(path)
        f.parentFile?.mkdirs()
        f.exists() || f.createNewFile()
    }.getOrDefault(false)

    @JvmStatic
    fun openContentUri(uriString: String): Int = runCatching {
        val ctx = appContext ?: return -1
        val uri = android.net.Uri.parse(uriString)
        ctx.contentResolver.openFileDescriptor(uri, "r")?.detachFd() ?: -1
    }.getOrDefault(-1)

    @JvmStatic
    fun playSound(path: String) { Unsupported.note("playSound") }

    // ---- Rumble -------------------------------------------------------
    //
    // The pad already advertises CELL_PAD_CAPABILITY_ACTUATOR, so games have always
    // believed rumble existed here and asked for it; nothing was listening. cellPad
    // gives no notification when the guest writes the motors, so this polls what the
    // core currently wants and drives the phone's vibrator to match.

    private var rumbleThread: Thread? = null
    /** Under the 5 s chunk after which the Odin 3's vibrator HAL stops a held rumble. */
    private const val RUMBLE_REFRESH_MS = 3000L
    @Volatile private var rumbleRunning = false

    // NativeApp.sRumbleEnabled is the flag, not a copy of it. There used to be a private
    // `rumbleEnabled` here as well: the settings toggle wrote sRumbleEnabled, which nothing
    // read, and the pump read the private copy, which only setPadVibration wrote and nothing
    // called. Two stores, neither connected to the other.
    private val rumbleEnabled: Boolean get() = NativeApp.sRumbleEnabled

    /** The phone's own motor. */
    private fun deviceVibrator(): Vibrator? {
        val ctx = appContext ?: return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    /**
     * Somewhere rumble can be sent: every motor of one controller, or a single motor.
     *
     * A pad is not one motor. A DualSense has two, and asking only for `defaultVibrator` drives
     * whatever the platform nominates as the default -- which on some devices is a vibrator that
     * exists but moves nothing, so the call succeeds and the pad stays still. Addressing the
     * manager with a parallel CombinedVibration drives them all, which is what a game asking for
     * rumble means.
     */
    private class RumbleTarget(
        val label: String,
        private val motors: List<Vibrator> = emptyList(),
        private val usb: com.armsx2.input.UsbRumble.Pad? = null,
        // The port whose DualShock 3s the USB takeover drives (UsbRumble.rumbleDualShock3), or -1.
        private val ds3Port: Int = -1,
        // What else plays as that player and rumbles with them ("All controllers play as Player 1").
        private val also: RumbleTarget? = null,
    ) {
        val motorCount get() = if (usb != null || ds3Port >= 0) 2 else motors.size

        /** Motor levels, 0..255, as the guest asked for them, scaled by the strength setting. */
        fun play(large: Int, small: Int) {
            // Vibration strength. NativeApp.sHapticScale was written by the settings slider and
            // read by NOTHING, so the control did nothing at all: 0%, 100% and 200% were
            // indistinguishable. Applied here because this is the single point every motor --
            // pad, phone and USB -- is driven from.
            val scale = NativeApp.sHapticScale.takeIf { it.isFinite() && it >= 0f } ?: 1f
            val l = (large * scale).toInt().coerceIn(0, 255)
            val s = (small * scale).toInt().coerceIn(0, 255)

            if (usb != null) {
                // A real pad with two real motors: pass both through rather than flattening them.
                usb.rumble(l, s)
                return
            }
            if (ds3Port >= 0) {
                com.armsx2.input.UsbRumble.rumbleDualShock3(ds3Port, l, s)
                also?.play(large, small)
                return
            }
            // One vibrator, two motors: take the stronger. The small motor is the high-frequency
            // one and reads as weaker for the same value, so it is scaled down rather than
            // competing with the large one on equal terms.
            // Scaled after that, so a rumble of the small motor alone can reach full strength too.
            val amplitude = (maxOf(large, small * 2 / 3) * scale).toInt().coerceIn(0, 255)
            if (amplitude <= 0) { cancel(); return }
            // Repeating rather than a fixed duration: the guest decides when rumble stops, and a
            // timed effect would either cut a long rumble short or outlive a brief one.
            val effect = VibrationEffect.createWaveform(
                longArrayOf(0, 1000), intArrayOf(0, amplitude.coerceIn(1, 255)), 1,
            )
            motors.forEach { runCatching { it.vibrate(effect) } }
        }

        fun cancel() {
            val port = usb
            if (port != null) { runCatching { port.stop() }; return }
            if (ds3Port >= 0) {
                runCatching { com.armsx2.input.UsbRumble.rumbleDualShock3(ds3Port, 0, 0) }
                also?.cancel()
                return
            }
            motors.forEach { runCatching { it.cancel() } }
        }

        fun sameAs(other: RumbleTarget?): Boolean =
            other != null && other.motors == motors && other.usb === usb && other.ds3Port == ds3Port &&
                (if (also == null) other.also == null else also.sameAs(other.also))
    }

    /** Low volume by design: only resolution changes and explicit tests are logged, never the
     *  per-change traffic of a rumbling game. */
    private fun logRumble(msg: String) = android.util.Log.i("ARMSX3Rumble", msg)

    /**
     * Every motor on a controller, addressed one at a time, or null when Android exposes none.
     *
     * Each motor is driven through its own Vibrator rather than handing the device's
     * VibratorManager a parallel CombinedVibration. The combined call is ACCEPTED on this class
     * of device -- no exception, no log -- and then does nothing at all, which is indistinguishable
     * from a pad with dead motors until you try the other API. The per-vibrator path is the one
     * that has always worked here.
     *
     * Gate on the vibrator ID list rather than defaultVibrator.hasVibrator(): the default can
     * report false on a device whose individual motors are perfectly addressable, and that reads
     * exactly like a pad with no rumble at all.
     */
    private fun targetOf(dev: android.view.InputDevice?): RumbleTarget? {
        if (dev == null) return null
        val label = "${dev.name}#${dev.id}"
        val motors = ArrayList<Vibrator>(2)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            dev.vibratorManager?.let { mgr ->
                // defaultVibrator first: it is the addressing mode that has actually driven
                // hardware here. Per-id vibrators are a fallback for pads whose default reports
                // nothing, NOT a replacement -- swapping the order silenced pads that worked.
                mgr.defaultVibrator.takeIf { it.hasVibrator() }?.let { motors.add(it) }
                if (motors.isEmpty()) {
                    for (id in mgr.vibratorIds) mgr.getVibrator(id)?.takeIf { it.hasVibrator() }?.let { motors.add(it) }
                }
            }
        }
        // Some pads -- certain DualShock/DualSense Bluetooth modes among them -- expose no
        // vibrators to VibratorManager while still driving fine through the legacy per-device API.
        if (motors.isEmpty()) {
            @Suppress("DEPRECATION")
            dev.vibrator?.takeIf { it.hasVibrator() }?.let { motors.add(it) }
        }
        return if (motors.isEmpty()) null else RumbleTarget(label, motors)
    }

    /** What Android says every connected pad can do, for the log. */
    private fun rumbleInventory(): String = runCatching {
        android.view.InputDevice.getDeviceIds().toList().mapNotNull { id ->
            val dev = android.view.InputDevice.getDevice(id) ?: return@mapNotNull null
            val src = dev.sources
            val isPad = (src and android.view.InputDevice.SOURCE_GAMEPAD) == android.view.InputDevice.SOURCE_GAMEPAD ||
                (src and android.view.InputDevice.SOURCE_JOYSTICK) == android.view.InputDevice.SOURCE_JOYSTICK
            if (!isPad) return@mapNotNull null
            val ids = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                dev.vibratorManager?.vibratorIds?.joinToString(",") ?: "none" else "n/a"
            @Suppress("DEPRECATION")
            "id=$id name=${dev.name} vendor=0x${Integer.toHexString(dev.vendorId)} " +
                "product=0x${Integer.toHexString(dev.productId)} vibratorIds=[$ids] " +
                "legacyHasVibrator=${dev.vibrator?.hasVibrator()}"
        }.joinToString(" | ")
    }.getOrDefault("inventory failed")

    /**
     * The motor belonging to the pad that owns [port].
     *
     * Resolved through PadRouter, which already knows which Android device claimed which PS3
     * port. Before, this scanned InputDevice ids and took the FIRST gamepad with a motor,
     * ignoring the port entirely -- so on a handheld with an external pad attached, the
     * built-in controller (lower device id) always won and the handheld buzzed instead of the
     * controller in the player's hands, for every player 1-7 alike.
     *
     * One physical controller can enumerate as several InputDevices (a DualSense over Bluetooth
     * adds a touchpad node), and the node that claimed the port is not always the node carrying
     * the motor -- so siblings sharing its descriptor are tried before giving up.
     */
    /**
     * The controller that owns [port].
     *
     * Ports are filled only from in-game input dispatch, so in the menus every slot reads
     * unclaimed and a pin (set in Settings) is the answer. Failing that, player 1 falls back to
     * the pad the user is demonstrably holding -- dispatchKeyEvent records the last gamepad to
     * send anything, menus included -- and only then to a scan. Players 2+ never guess: buzzing
     * another player's controller is worse than not buzzing.
     */
    private fun deviceForPort(port: Int): android.view.InputDevice? = runCatching {
        val claimed = PadRouter.deviceIdForPort(port)
        if (claimed >= 0) return@runCatching android.view.InputDevice.getDevice(claimed)

        // Neither pinned nor claimed. Deal the controllers nobody has spoken for out to the
        // players nobody has spoken for, in order.
        //
        // One pad must not be able to answer for every slot. Resolution used to guess with "the
        // pad you last touched" and then "the first pad with a motor", and both of those name the
        // SAME controller for every port -- so a single DualSense swallowed all seven players'
        // rumble and every other controller stayed silent no matter which slot it was in.
        //
        // Pinned pads and pinned ports are removed from both sides first, so an explicit
        // assignment is never part of the deal and never has a leftover handed to it.
        val pins = PadRouter.pins()
        val free = PadRouter.connectedPads().filter { pins[it.descriptor] == null }
        if (free.isNotEmpty()) {
            val pinnedPorts = pins.values.toSet()
            var rank = 0
            for (p in 0 until port) if (p !in pinnedPorts) rank++
            free.getOrNull(rank)?.let { pad ->
                android.view.InputDevice.getDevice(pad.deviceId)?.let { return@runCatching it }
            }
            // A leftover port past the end of the leftover pads genuinely has no controller.
            return@runCatching null
        }

        // Nothing enumerated as a pad at all. Player 1 alone may fall back to whatever last
        // sent input -- players 2+ stay silent, because buzzing someone else's controller is
        // worse than not buzzing.
        if (port != 0) return@runCatching null
        val lastActive = NativeApp.sRumbleDeviceId
        if (lastActive >= 0) {
            val dev = android.view.InputDevice.getDevice(lastActive)
            if (dev != null && !PadRouter.pinnedElsewhere(dev.descriptor, port)) return@runCatching dev
        }
        firstPadDevice(port)
    }.getOrNull()

    private fun controllerVibrator(port: Int): RumbleTarget? = targetOf(deviceForPort(port))

    /** Last resort for an unclaimed player 1: the first gamepad advertising a motor that is
     *  not already spoken for by another player. */
    private fun firstPadDevice(port: Int): android.view.InputDevice? = runCatching {
        for (id in android.view.InputDevice.getDeviceIds()) {
            val dev = android.view.InputDevice.getDevice(id) ?: continue

            val isPad = (dev.sources and android.view.InputDevice.SOURCE_GAMEPAD) ==
                android.view.InputDevice.SOURCE_GAMEPAD ||
                (dev.sources and android.view.InputDevice.SOURCE_JOYSTICK) ==
                android.view.InputDevice.SOURCE_JOYSTICK

            if (!isPad) continue
            if (PadRouter.pinnedElsewhere(dev.descriptor, port)) continue

            if (targetOf(dev) != null) return@runCatching dev
        }

        null
    }.getOrNull()

    /**
     * Where rumble goes: the controller if one can take it, otherwise the phone.
     *
     * Resolved on demand rather than cached, because a pad can be connected or disconnected
     * mid-session. Callers only ask when the motor state changes, so enumerating devices is not a
     * per-frame cost.
     */
    private fun vibrator(port: Int = 0): RumbleTarget? {
        // A DualShock 3 the USB takeover drives has no Android device to look up: it is found by
        // the port it plays as, and no other controller rumbles for that player, except under "All
        // controllers play as Player 1", where the player's other pads rumble with it.
        if (com.armsx2.input.UsbRumble.drivesDualShock3(port)) {
            val others = if (PadRouter.allToPlayer1) vibratorFor(deviceForPort(port), handheld = port == 0) else null
            return RumbleTarget(
                "DualShock 3 (USB)" + (others?.let { " and ${it.label}" } ?: ""),
                ds3Port = port,
                also = others,
            )
        }
        return vibratorFor(deviceForPort(port), handheld = port == 0)
    }

    /** [vibrator] for a given controller. [handheld]: this device's own motor may stand in. */
    private fun vibratorFor(dev: android.view.InputDevice?, handheld: Boolean): RumbleTarget? {
        val mode = PadRouter.rumbleMode(dev?.descriptor)
        if (mode == PadRouter.RumbleMode.OFF) return null

        // A pad that advertises motors it cannot drive looks identical to a working one, so
        // "send this player's rumble to the handheld instead" has to be sayable by hand.
        if (mode != PadRouter.RumbleMode.DEVICE) {
            // The pad addressed directly over USB wins. On a handheld that bridges the
            // controller, the motors the input API offers for it are fiction; this is the
            // hardware itself.
            com.armsx2.input.UsbRumble.padFor(dev)?.let { return RumbleTarget(it.label, usb = it) }
            targetOf(dev)?.let { return it }
        }

        // The handheld stands in for player 1 only. Buzzing it because player 3's pad has no
        // motor would just be the wrong device again.
        val wantDevice = mode == PadRouter.RumbleMode.DEVICE || NativeApp.sPhoneRumbleEnabled
        return deviceVibrator()
            .takeIf { handheld && wantDevice && it?.hasVibrator() == true }
            ?.let { RumbleTarget("this device", listOf(it)) }
    }

    // ---- Remote play -----------------------------------------------------
    //
    // A friend playing as player 2 through remote play feels player 2's rumble on their own
    // device: the host reads it here and sends it, and the friend's side plays it here.

    /**
     * Host: what the game has player [port]'s motors doing, packed (large << 8) | small, or 0 while
     * paused, as the local motors are. This device's own vibration settings do not apply: the
     * friend's side applies its own.
     */
    @JvmStatic
    fun remoteRumble(port: Int): Int =
        if (paused) 0 else runCatching { ARMSX3.instance.getPadRumble(port) }.getOrDefault(0)

    /** Host: whether the game is paused, for the friend's screen to say so. */
    @JvmStatic
    fun isPaused(): Boolean = paused

    private var remoteActive: RumbleTarget? = null
    private var remoteAnnounced: String? = null

    /**
     * Friend's side: runs this device's motors as the host asks, wherever local play would send
     * player 1's rumble, with this device's vibration settings: the controller in use ([deviceId],
     * -1 when none has been used yet) if it has motors, else the handheld's own. 0, 0 stops them.
     * Main thread.
     */
    @JvmStatic
    fun playRemoteRumble(deviceId: Int, large: Int, small: Int) {
        val vib = if (rumbleEnabled && (large > 0 || small > 0)) {
            runCatching {
                val dev = if (deviceId >= 0) android.view.InputDevice.getDevice(deviceId) else deviceForPort(0)
                vibratorFor(dev, handheld = true)
            }.getOrNull()
        } else {
            null
        }
        if (vib != null && remoteAnnounced != vib.label) {
            remoteAnnounced = vib.label
            logRumble("remote play -> ${vib.label}")
        }
        remoteActive?.takeIf { !it.sameAs(vib) }?.let { runCatching { it.cancel() } }
        remoteActive = null
        if (vib == null) return
        runCatching { vib.play(large, small) }
        remoteActive = vib
    }

    @JvmStatic
    fun setPadVibration(on: Boolean) {
        NativeApp.sRumbleEnabled = on
        // Every player's motor, not just player 1's -- switching vibration off with a second
        // pad mid-rumble used to leave that pad buzzing with nothing left to stop it.
        if (!on) cancelAllMotors()
    }

    /** Silence every port's motor. */
    private fun cancelAllMotors() {
        for (port in 0 until PadRouter.MAX_PADS) runCatching { vibrator(port)?.cancel() }
    }

    /** Start following the core's motor state. Idempotent. */
    @JvmStatic
    fun startRumblePump() {
        if (rumbleRunning) return

        rumbleRunning = true
        rumbleThread = Thread {
            // Per PORT, not global. Both the amplitude last written and the motor it was written
            // to have to be tracked per player: with one shared pair, whichever port was polled
            // last dictated the state and cancelled everyone else's rumble.
            val lastLarge = IntArray(PadRouter.MAX_PADS) { -1 }
            val lastSmall = IntArray(PadRouter.MAX_PADS) { -1 }
            // The motor we last started, so it can be stopped even if the target has since
            // changed underneath us -- otherwise unplugging a pad mid-rumble leaves it buzzing.
            val active = arrayOfNulls<RumbleTarget>(PadRouter.MAX_PADS)
            val playedAt = LongArray(PadRouter.MAX_PADS)
            val announced = arrayOfNulls<String>(PadRouter.MAX_PADS)
            while (rumbleRunning) {
                for (port in 0 until PadRouter.MAX_PADS) {
                    // Port 0 is always polled: touch controls and a pad yet to send its first
                    // event both play as player 1. Higher ports only once a pad has claimed
                    // them, so a single-player session does not poll seven ports for silence.
                    if (port != 0 && PadRouter.deviceIdForPort(port) < 0 &&
                        !com.armsx2.input.UsbRumble.drivesDualShock3(port)
                    ) continue

                    val packed = runCatching { ARMSX3.instance.getPadRumble(port) }.getOrDefault(0)
                    val large = (packed shr 8) and 0xFF
                    val small = packed and 0xFF

                    // `paused` too, not just the enable flag. Rumble started below runs until it
                    // is cancelled, and a pause taken mid-rumble left the motor going with nothing
                    // able to stop it -- stopRumblePump only runs when the VM loop exits, which a
                    // pause does not do. Folding pause in here makes it a normal transition: the
                    // motor stops on pause and resumes on unpause, through the existing path.
                    val gated = !rumbleEnabled || paused
                    val wantLarge = if (gated) 0 else large
                    val wantSmall = if (gated) 0 else small

                    // A held rumble is sent again every few seconds. Android plays a repeating
                    // effect as 5 s HAL on() chunks, and the Odin 3's vibrator HAL answers the
                    // second on() with "already active" after its own 5 s timer has stopped the
                    // motor, so any rumble held past 5 s went dead (Deadstorm Pirates' cannons).
                    // A fresh play() gets a clean off/on every time. (Found in cAmSX3 by Psy3d.)
                    val now = android.os.SystemClock.uptimeMillis()
                    val unchanged = wantLarge == lastLarge[port] && wantSmall == lastSmall[port]
                    val holding = wantLarge > 0 || wantSmall > 0
                    if (unchanged && !(holding && now - playedAt[port] >= RUMBLE_REFRESH_MS)) continue

                    runCatching {
                        // Resolved per change, not once at startup: a pad connected mid-session
                        // has to take over from the phone, and vice versa on disconnect.
                        val vib = vibrator(port)

                        // Only when the destination CHANGES -- a rumbling game changes amplitude
                        // many times a second and logging that would be its own performance bug.
                        val label = vib?.label ?: "nothing"
                        if (announced[port] != label) {
                            announced[port] = label
                            logRumble("player ${port + 1} -> $label")
                        }

                        active[port]?.takeIf { !it.sameAs(vib) }?.cancel()
                        active[port] = null

                        if (vib == null || (wantLarge <= 0 && wantSmall <= 0)) {
                            vib?.cancel()
                        } else {
                            vib.play(wantLarge, wantSmall)
                            active[port] = vib
                            playedAt[port] = now
                        }
                    }
                    lastLarge[port] = wantLarge
                    lastSmall[port] = wantSmall
                }

                // Slower while paused, when the motors are already off and the only news is the
                // resume: 33 polls a second otherwise ran on in a backgrounded or locked app.
                try { Thread.sleep(if (paused) 250 else 30) } catch (_: InterruptedException) { break }
            }
            runCatching { active.forEach { it?.cancel() } }
        }.apply { isDaemon = true; name = "rumble-pump"; start() }
    }

    @JvmStatic
    fun stopRumblePump() {
        rumbleRunning = false
        rumbleThread?.interrupt()
        rumbleThread = null
        cancelAllMotors()
    }

    /** Settings' test button: a short burst so the user can tell the motor works. */
    @JvmStatic
    fun testRumble(port: Int) {
        // The port argument was accepted and then ignored, so "test player 3" buzzed whatever
        // the global lookup happened to find -- usually the handheld.
        val vib = vibrator(port)
        val pins = runCatching { PadRouter.pins().entries.joinToString(",") { "${it.key.take(8)}=P${it.value + 1}" } }
            .getOrDefault("?")
        logRumble(
            "test player ${port + 1} -> ${vib?.label ?: "nothing"} " +
                "motors=${vib?.motorCount ?: 0} device=${deviceForPort(port)?.name ?: "none"} " +
                "pins=[$pins]; ${rumbleInventory()}",
        )
        if (vib == null) return
        runCatching { vib.play(200, 200) }
            .onFailure { logRumble("test player ${port + 1} failed: $it") }
        // play() runs until cancelled, so the test has to end itself.
        Thread {
            runCatching { Thread.sleep(400) }
            runCatching { vib.cancel() }
        }.apply { isDaemon = true; name = "rumble-test"; start() }
    }

    /** Text for the test toast. Returned "" before, which is why the popup had none. */
    @JvmStatic
    fun rumbleStatusForPort(port: Int): String {
        val vib = vibrator(port)
        val onPad = controllerVibrator(port) != null
        return when {
            !rumbleEnabled -> "Vibration is switched off in settings"
            com.armsx2.input.UsbRumble.drivesDualShock3(port) -> "Rumble sent to ${vib?.label ?: "DualShock 3 (USB)"}"
            vib == null ->
                if (PadRouter.deviceIdForPort(port) >= 0)
                    "Player ${port + 1}'s controller exposes no vibration motor to Android"
                else
                    "No controller assigned to player ${port + 1}: assign one above"
            // Naming the target is the whole point of the toast: it separates "rumble is
            // broken" from "rumble went somewhere other than the pad you are holding".
            // Naming the DEVICE, not just "your controller": on a handheld that bridges an
            // external pad through its own HID node, those are different things and the toast
            // is the only place the difference is visible.
            // Naming the DEVICE, not just "your controller": on a handheld that bridges an
            // external pad through its own HID node those are different things, and that is the
            // one fact the user cannot get from anywhere else. Kept to a line: a toast is not a
            // paragraph, and the longer version was truncated mid-sentence.
            onPad -> "Rumble sent to ${vib.label}"
            else -> "Vibration test sent to this device (no motor on player ${port + 1}'s controller)"
        }
    }

    // ---- SIXAXIS motion ------------------------------------------------

    @Volatile
    private var sixaxis: com.armsx2.input.Sixaxis? = null

    /**
     * Report motion for as long as a game is running.
     *
     * Not gated on the gyro-to-stick setting: that one is an aim preference, while this is the
     * controller telling the truth about itself. A real DualShock 3 reports motion whether or not
     * the player has configured anything, and the titles that need it (Killzone 3's valve, Ratchet
     * ToD's flight) have no button fallback -- so a switch would just reproduce the original
     * complaint, which was that nothing in the UI could make the gyro work.
     */
    @JvmStatic
    fun startSixaxis() {
        val ctx = appContext ?: return
        stopSixaxis()
        val feed = com.armsx2.input.Sixaxis(ctx)
        sixaxis = if (feed.start()) feed else null
    }

    @JvmStatic
    fun stopSixaxis() {
        sixaxis?.stop()
        sixaxis = null
    }

    /**
     * Write one motion sample to a pad's SIXAXIS registers.
     *
     * [ax]/[ay]/[az] are gravity-relative acceleration in g, [gyro] a yaw rate in
     * rad/s. The PS3 reports each axis 0..1023 with 512 at rest and roughly 113 units
     * per g, which is what a DualShock 3 produces lying flat.
     */
    @JvmStatic
    fun setPadMotion(port: Int, ax: Float, ay: Float, az: Float, gyro: Float) {
        val center = 512
        val perG = 113f
        fun axis(v: Float) = (center + (v * perG)).toInt().coerceIn(0, 1023)
        // Gyro is a rate, not a position, and the scale is fixed by the core rather than
        // chosen: PadHandler.cpp reads m_sensors[3] back as degrees/s via (value - 512) /
        // (123/90). So one rad/s is (180/PI) * (123/90) = 78.31 units, and picking a rounder
        // number just misreports the rate to the game.
        val perRadPerSec = 78.31f
        val g = (center + (gyro * perRadPerSec)).toInt().coerceIn(0, 1023)
        runCatching { ARMSX3.instance.setPadSensor(port, axis(ax), axis(ay), axis(az), g) }
    }

    @JvmStatic
    fun touchHaptic() {
        // The phone's motor deliberately, not vibrator(): this is feedback for a finger on the
        // phone's own screen, so it belongs there even when a controller is holding the rumble.
        val vibrator = deviceVibrator() ?: return
        // The strength setting covers this too. At 100% it is the device's own tick, as it was.
        val scale = NativeApp.sHapticScale.takeIf { it.isFinite() && it >= 0f } ?: 1f
        if (scale == 0f) return
        val amplitude = if (scale == 1f) VibrationEffect.DEFAULT_AMPLITUDE else (180 * scale).toInt().coerceIn(1, 255)

        runCatching {
            vibrator.vibrate(VibrationEffect.createOneShot(10, amplitude))
        }
    }
}
