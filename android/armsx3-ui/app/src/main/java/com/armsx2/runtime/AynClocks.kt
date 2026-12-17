package com.armsx2.runtime

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Parcel
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.runtime.mutableIntStateOf
import java.io.File

/**
 * Underclocking on AYN and Retroid handhelds: Off, Light, Medium, Strong, or Auto, with its own
 * choice for TV mode (Auto by default there).
 *
 * Why TV mode needs it: Android switches the TV off once the device reports critical heat, and on
 * the Odin that is the "skin" sensor at 60 C, which a long session reaches. Clocks a few steps below
 * the top cost little speed and a good share of the heat (power grows faster than clock speed).
 *
 * Clocks are system files, and these handhelds' firmware has a system service for exactly this
 * (PServerBinder): an app hands it a shell command and it runs it with the rights to write them.
 * No root and no setup. Devices without it are left alone. The protocol (transaction 0, an int32
 * count and that many strings, no interface token, the last string "0" for no output, commands up
 * to 255 bytes) is as documented by ClusterTune (github.com/AurelioB/ClusterTune, MIT), whose
 * underclocking is where the idea for this comes from.
 *
 * A level is how many clock steps below the top each domain (every CPU cluster, and the GPU) is
 * held. Rules, so it lives alongside ClusterTune or anything else that sets clocks:
 *  - A limit already below the hardware top when ARMSX3 starts capping is someone else's: left
 *    alone, never raised.
 *  - Only a limit still at exactly the value ARMSX3 set is put back; a later change is kept.
 *  - The cap holds only while ARMSX3 is in front. Leaving lifts it, coming back applies it again,
 *    and for a kill (no callback runs) each write starts a small watcher through the same service
 *    that puts the limit back as soon as the ARMSX3 process is gone. A record in prefs covers what
 *    is left after that.
 *
 * Auto: every [AUTO_PERIOD_MS] it reads two numbers, both cheap (one frame counter, one thermal
 * forecast), and only writes when the level changes. Frames on target with time to spare: one
 * step down. Frames late: one step back up, and it stays there a while. Heat close to Android's
 * limit: a step down. On a TV, heat wins over frames, as the TV being cut is worse than a few
 * frames. The level that held each game's speed is remembered for its next session.
 */
object AynClocks {
    private const val TAG = "ARMSX3"
    private const val PREF_SAVED = "tv.clocks.saved"
    private const val PREF_MODE = "clocks.mode"
    private const val PREF_TV_MODE = "clocks.tvMode"
    private const val PREF_GAME = "clocks.auto."
    private const val GPU_MAX = "/sys/class/kgsl/kgsl-3d0/max_gpuclk"
    private const val GPU_STEPS = "/sys/class/kgsl/kgsl-3d0/gpu_available_frequencies"
    private const val CPUFREQ = "/sys/devices/system/cpu/cpufreq"

    const val OFF = 0
    const val LIGHT = 1
    const val MEDIUM = 2
    const val STRONG = 3
    const val AUTO = 4

    /** Steps below the top for each preset, and the range Auto moves in. */
    private val PRESET_STEPS = intArrayOf(0, 2, 4, 6)
    private const val AUTO_MAX = 7
    private const val AUTO_PERIOD_MS = 4_000L
    /** How often a cap the system put back to the top is set again (the Odin does every 10 s). */
    private const val TICK_MS = 1_000L
    private const val TICKS_PER_AUTO = (AUTO_PERIOD_MS / TICK_MS).toInt()

    /** The setting for the handheld screen, and the one used while ARMSX3 is on a TV. */
    val mode = mutableIntStateOf(OFF)
    val tvMode = mutableIntStateOf(AUTO)

    /** A short notice each time Auto changes the clock level (the XMB shows it as its own notice). */
    val notices = androidx.compose.runtime.mutableStateOf(true)
    private const val PREF_NOTICES = "clocks.notices"

    private val thread = HandlerThread("armsx3-clocks").apply { start() }
    private val handler = Handler(thread.looper)

    private var context: Context? = null
    @Volatile private var foreground = false
    @Volatile private var gameRunning = false
    private var loaded = false

    // ----- settings -----

    fun load() {
        if (loaded) return
        loaded = true
        runCatching {
            mode.intValue = MainActivityRuntime.prefs.getInt(PREF_MODE, OFF).coerceIn(OFF, AUTO)
            tvMode.intValue = MainActivityRuntime.prefs.getInt(PREF_TV_MODE, AUTO).coerceIn(OFF, AUTO)
            notices.value = MainActivityRuntime.prefs.getBoolean(PREF_NOTICES, true)
        }
    }

    fun setMode(value: Int) {
        mode.intValue = value.coerceIn(OFF, AUTO)
        runCatching { MainActivityRuntime.prefs.edit().putInt(PREF_MODE, mode.intValue).apply() }
        refresh()
    }

    fun setTvMode(value: Int) {
        tvMode.intValue = value.coerceIn(OFF, AUTO)
        runCatching { MainActivityRuntime.prefs.edit().putInt(PREF_TV_MODE, tvMode.intValue).apply() }
        refresh()
    }

    fun setNotices(on: Boolean) {
        notices.value = on
        runCatching { MainActivityRuntime.prefs.edit().putBoolean(PREF_NOTICES, on).apply() }
    }

    /** What Auto's level is called: the preset it is at or nearest below. */
    private fun levelName(steps: Int): String = com.armsx2.i18n.I18n.get(
        when {
            steps <= 0 -> "underclock.full"
            steps <= PRESET_STEPS[LIGHT] -> "underclock.light"
            steps <= PRESET_STEPS[MEDIUM] -> "underclock.medium"
            else -> "underclock.strong"
        },
    )

    private fun notice(steps: Int) {
        if (!notices.value) return
        val text = com.armsx2.i18n.I18n.get("underclock.notice").replace("%s", levelName(steps))
        android.os.Handler(android.os.Looper.getMainLooper()).post { com.armsx2.ui.WelcomeBanner.show(text) }
    }

    private fun effectiveMode(): Int = if (TvMode.appOnTv) tvMode.intValue else mode.intValue

    /** Underclocking will cap the clocks here and now (for the notes beside GPU Turbo and
     *  Sustained Performance). */
    fun capping(): Boolean = supported && effectiveMode() != OFF

    /** GPU Turbo for the running game, or the global setting outside one. */
    fun turboOn(): Boolean = runCatching {
        if (gameRunning) com.armsx2.ui.InGameOverlay.settingsState.value.ps3.gpuTurbo
        else com.armsx2.config.ConfigStore.resolveForGame(null).ps3.gpuTurbo
    }.getOrDefault(false)

    /** The Underclocking description, with a note when GPU Turbo is on as well. */
    fun modeDescription(): String {
        val base = com.armsx2.i18n.I18n.get("underclock.mode.desc")
        return if (supported && turboOn()) base + "\n\n" + com.armsx2.i18n.I18n.get("underclock.turboOnNote") else base
    }

    // ----- what the app tells it -----

    fun onForeground(ctx: Context, inFront: Boolean) {
        context = ctx.applicationContext
        foreground = inFront
        refresh()
    }

    fun onGameRunning(running: Boolean) {
        if (gameRunning == running) return
        gameRunning = running
        handler.post { autoReset() }
        refresh()
    }

    /** Re-reads every input and applies the level they call for. Cheap; safe to call often. */
    fun refresh() {
        handler.post { applyNow() }
    }

    // ----- the firmware service -----

    private fun binder(): IBinder? = runCatching {
        val sm = Class.forName("android.os.ServiceManager")
        sm.getMethod("checkService", String::class.java).invoke(null, "PServerBinder") as? IBinder
    }.getOrNull()?.takeIf { it.isBinderAlive }

    /** True on a handheld whose firmware has the clock service (most AYN and Retroid ones). */
    fun available(): Boolean = binder() != null

    /** [available], looked up once: what the menus show. */
    val supported: Boolean by lazy { available() }

    /**
     * Runs [command] through the service. [wait] = false sends it one-way, for the watchers: the
     * service waits for a command's output to close, and a watcher runs until ARMSX3 is gone, so a
     * call that waited for it would hold this thread, and every later change, for good.
     */
    private fun run(command: String, wait: Boolean = true): Boolean {
        if (command.toByteArray().size > 255) {
            android.util.Log.w(TAG, "Clocks: command too long (${command.toByteArray().size} bytes)")
            return false
        }
        val b = binder() ?: return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInt(2)
            data.writeString(command)
            data.writeString("0")
            b.transact(0, data, if (wait) reply else null, if (wait) 0 else IBinder.FLAG_ONEWAY)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Clocks: the system service refused: ${e.message}")
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    /** Puts [d] back once ARMSX3 (pid) is gone, unless it changed meanwhile; ends by itself as soon
     *  as the limit is no longer [cap]. Its output is closed so the service doesn't wait on it. */
    private fun watch(d: Domain, cap: Long, pid: Int) {
        run("f=${d.path};(while [ -d /proc/$pid ]&&[ \"$(cat ${'$'}f)\" = $cap ];do sleep 3;done;" +
            "[ \"$(cat ${'$'}f)\" = $cap ]&&echo ${d.original} >${'$'}f)</dev/null >/dev/null 2>&1 &", wait = false)
    }

    // ----- clock domains -----

    private fun read(path: String): String? = runCatching { File(path).readText().trim() }.getOrNull()

    private fun steps(text: String?): List<Long> =
        text?.split(' ')?.mapNotNull { it.trim().toLongOrNull() }?.distinct()?.sortedDescending() ?: emptyList()

    /** One limit file: what it held before ARMSX3, and its steps from the top down. */
    private class Domain(val path: String, val original: Long, val steps: List<Long>) {
        fun at(level: Int): Long = steps[level.coerceIn(0, steps.size - 1)]
    }

    /** The domains ARMSX3 may cap now: those still at their hardware top. */
    private fun freeDomains(): List<Domain> {
        val out = mutableListOf<Domain>()
        File(CPUFREQ).listFiles { f -> f.name.startsWith("policy") }?.sortedBy { it.name }?.forEach { p ->
            val path = "${p.path}/scaling_max_freq"
            val now = read(path)?.toLongOrNull() ?: return@forEach
            val top = read("${p.path}/cpuinfo_max_freq")?.toLongOrNull() ?: return@forEach
            val st = steps(read("${p.path}/scaling_available_frequencies")).filter { it <= top }
            if (now >= top && st.size > 1) out += Domain(path, now, st)
        }
        val gpuSteps = steps(read(GPU_STEPS))
        val gpuNow = read(GPU_MAX)?.toLongOrNull()
        if (gpuNow != null && gpuSteps.size > 1 && gpuNow >= gpuSteps.first()) out += Domain(GPU_MAX, gpuNow, gpuSteps)
        return out
    }

    // ----- applying a level (handler thread only) -----

    private var domains: List<Domain>? = null
    private var level = 0

    private fun applyNow() {
        val m = effectiveMode()
        val want = when {
            !foreground -> 0
            m == OFF -> 0
            m == AUTO -> if (gameRunning) autoLevel else PRESET_STEPS[LIGHT]
            else -> PRESET_STEPS[m]
        }
        setLevel(want)
        // The tick: Auto's check during a game, and any cap the system resets, put back.
        if (foreground && (level > 0 || (m == AUTO && gameRunning))) scheduleAuto() else handler.removeCallbacks(autoTick)
    }

    private fun setLevel(want: Int) {
        if (want == level && (want == 0 || domains != null)) return
        if (want > 0 && domains == null) {
            if (!available()) return
            val free = freeDomains()
            if (free.isEmpty()) {
                android.util.Log.w(TAG, "Clocks: nothing to cap (capped by something else already, or no clock files)")
                return
            }
            domains = free
            level = 0
        }
        val ds = domains ?: return
        if (want == 0) {
            var put = 0
            for (d in ds) {
                if (read(d.path)?.toLongOrNull() == d.at(level) && run("echo ${d.original} > ${d.path}")) put++
            }
            android.util.Log.w(TAG, "Clocks: back to normal, $put of ${ds.size} limits put back")
            runCatching { MainActivityRuntime.prefs.edit().remove(PREF_SAVED).apply() }
            domains = null
            level = 0
            return
        }
        val pid = android.os.Process.myPid()
        val prev = level
        var set = 0
        for (d in ds) {
            // Still ours? A limit back at the hardware top was reset by the system (the Odin's
            // performance service does that as a game starts) and is set again; one changed to
            // anything else is someone else's now.
            val now = read(d.path)?.toLongOrNull()
            if (now != d.at(prev) && now != d.original) continue
            val cap = d.at(want)
            if (run("echo $cap > ${d.path}")) set++
            // Puts this limit back once ARMSX3 is gone, unless it changed meanwhile; ends by
            // itself as soon as the limit is no longer this value.
            watch(d, cap, pid)
        }
        level = want
        runCatching {
            MainActivityRuntime.prefs.edit()
                .putString(PREF_SAVED, ds.joinToString(";") { "${it.path}=${it.original}=${it.at(want)}" }).apply()
        }
        android.util.Log.w(TAG, "Clocks: level $want, $set of ${ds.size} limits set: " +
            ds.joinToString { "${it.path.substringAfterLast("cpufreq/").substringAfterLast("kgsl-3d0/")} ${it.at(want)}" })
    }

    // ----- Auto (handler thread only) -----

    private var autoLevel = 0
    private var lastFrames = -1L
    private var lastAt = 0L
    private var best = 0f
    private var calm = 0
    private var holdUntil = 0L
    private var gameKey: String? = null

    private val autoTick = Runnable { autoStep() }

    private var ticks = 0

    private fun scheduleAuto() {
        handler.removeCallbacks(autoTick)
        handler.postDelayed(autoTick, TICK_MS)
    }

    private fun autoReset() {
        lastFrames = -1L
        best = 0f
        calm = 0
        holdUntil = 0L
        val key = runCatching { com.armsx3.Rpcs3Bridge.getTitleId() }.getOrDefault("").ifEmpty { null }
        gameKey = key
        autoLevel = if (key != null) runCatching { MainActivityRuntime.prefs.getInt(PREF_GAME + key, PRESET_STEPS[LIGHT]) }
            .getOrDefault(PRESET_STEPS[LIGHT]).coerceIn(0, AUTO_MAX) else PRESET_STEPS[LIGHT]
    }

    /** The frame rate a game aims for: the common locks, or what it reaches if under them. */
    private fun target(): Float {
        for (lock in floatArrayOf(60f, 50f, 30f, 25f, 20f)) if (best >= lock * 0.97f) return lock
        return best
    }

    /** A limit the system put back to the top since: set again, with its watcher (the old one
     *  ended when the value changed). Two small file reads per limit. */
    private fun reassert() {
        val ds = domains ?: return
        if (level <= 0) return
        val pid = android.os.Process.myPid()
        var set = 0
        for (d in ds) {
            val cap = d.at(level)
            if (cap == d.original || read(d.path)?.toLongOrNull() != d.original) continue
            if (run("echo $cap > ${d.path}")) set++
            watch(d, cap, pid)
        }
        if (set > 0) android.util.Log.w(TAG, "Clocks: $set limits were reset by the system, set again to level $level")
    }

    private fun autoStep() {
        if (!foreground) return
        reassert()
        if (!(gameRunning && effectiveMode() == AUTO)) { if (level > 0) scheduleAuto(); return }
        // Auto judges every few ticks; the ticks between only keep the cap in place.
        if (++ticks % TICKS_PER_AUTO != 0) { scheduleAuto(); return }
        val now = SystemClock.elapsedRealtime()
        val frames = com.armsx3.Rpcs3Bridge.presentedFrames()
        val prevFrames = lastFrames
        val prevAt = lastAt
        lastFrames = frames
        lastAt = now
        if (frames < 0 || prevFrames < 0 || frames < prevFrames || now <= prevAt) { scheduleAuto(); return }
        val fps = (frames - prevFrames) * 1000f / (now - prevAt)
        // Paused or loading: nothing to judge.
        if (fps < 1f) { scheduleAuto(); return }
        best = maxOf(best * 0.995f, fps)
        val target = target()
        val heat = headroom()
        val onTv = TvMode.appOnTv
        val late = fps < target * 0.95f
        var next = autoLevel
        when {
            // Close to Android's heat limit: cooler, and on a TV even at the cost of frames.
            heat >= 0.92f && (onTv || !late) -> next = autoLevel + 1
            late -> {
                next = autoLevel - 1
                holdUntil = now + 30_000L
                calm = 0
            }
            heat >= 0.85f -> calm = 0 // warm: hold where it is
            now >= holdUntil && ++calm >= 2 -> {
                next = autoLevel + 1
                calm = 0
            }
        }
        next = next.coerceIn(0, AUTO_MAX)
        if (next != autoLevel) {
            // The level that held full speed is the one remembered: after a step back up, this one.
            if (late) gameKey?.let { k -> runCatching { MainActivityRuntime.prefs.edit().putInt(PREF_GAME + k, next).apply() } }
            val shown = levelName(autoLevel)
            autoLevel = next
            setLevel(next)
            // Named only when it crosses into another preset's range, so it isn't a notice every few seconds.
            if (levelName(next) != shown) notice(next)
        }
        scheduleAuto()
    }

    /** Android's forecast of how close the device will be to throttling in 10 s (1.0 = there). */
    private fun headroom(): Float {
        val ctx = context ?: return 0f
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return 0f
        return runCatching {
            (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).getThermalHeadroom(10)
        }.getOrDefault(0f).takeIf { !it.isNaN() } ?: 0f
    }

    // ----- crash leftovers -----

    @Volatile private var checkedAtStart = false

    /** Once per process: limits a crash or a kill left capped are put back. */
    fun restoreLeftover() {
        if (checkedAtStart) return
        checkedAtStart = true
        handler.post {
            val saved = runCatching { MainActivityRuntime.prefs.getString(PREF_SAVED, null) }.getOrNull()
            if (saved.isNullOrEmpty() || domains != null) return@post
            if (available()) {
                var put = 0
                for (e in saved.split(';')) {
                    val p = e.split('=')
                    if (p.size != 3) continue
                    if (read(p[0]) == p[2] && run("echo ${p[1]} > ${p[0]}")) put++
                }
                android.util.Log.w(TAG, "Clocks: put back $put limits left from the last run")
            }
            runCatching { MainActivityRuntime.prefs.edit().remove(PREF_SAVED).apply() }
        }
    }

    /** The app is closing for good: everything back as it was. */
    fun restore() {
        foreground = false
        handler.post { setLevel(0) }
    }
}
