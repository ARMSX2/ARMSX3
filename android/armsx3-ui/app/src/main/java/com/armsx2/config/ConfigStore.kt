package com.armsx2.config

import com.armsx2.runtime.MainActivityRuntime
import org.json.JSONObject
import androidx.core.content.edit
import java.io.File

/**
 * Persistence + resolution for emu [Settings].
 *
 * Two storage tiers, both in `MainActivityRuntime.prefs`:
 *   - **Global** under `config.global` — the user's baseline. Stored as a
 *     full Settings JSON.
 *   - **Per-game** under `config.game.<serial>` — sparse JSON containing
 *     ONLY the fields the user explicitly overrode for that title. Sparse
 *     storage means future global tweaks still flow through fields the
 *     user hasn't touched per-game.
 *
 * [resolveForGame] is the only method anyone outside the settings UI
 * should call. It returns the merged Settings to push at VM launch.
 *
 * No caching — load on demand. Writes are rare (user clicked Save) and
 * reads happen at game launch (once per launch). Both well within
 * SharedPreferences' overhead.
 */
/**
 * Where overlay setting changes land. The overlay header picks one at
 * runtime via a switch; default is [Game] when a game is loaded,
 * [Global] otherwise.
 *
 *   - [Global] writes the full Settings to `config.global`. Affects every
 *     future game launch that doesn't have its own per-game override.
 *   - [Game] writes the SPARSE diff (only fields differing from current
 *     global) to `config.game.<serial>`. Global stays untouched; only
 *     this title sees the change.
 */
enum class SettingsScope { Global, Game }

object ConfigStore {
    private const val KEY_GLOBAL = "config.global"
    private const val KEY_BLEND_BASIC_MIGRATED = "config.migrated.blendBasic"
    // One-time seed of the (now per-game) renderer/upscale fields from the legacy
    // global prefs, so updating doesn't reset everyone's backend/resolution.
    private const val KEY_RENDERER_MIGRATED = "config.migrated.rendererUpscale"
    // One-time seed of the (now per-game) screen orientation + custom Vulkan driver from
    // their legacy global prefs, so updating doesn't reset a user's rotation lock or GPU driver.
    private const val KEY_ORIENTATION_DRIVER_MIGRATED = "config.migrated.orientationDriver"
    // One-time flip of existing saves to the new Adreno framebuffer-fetch default-on.
    // One-time seed of the (now per-game) output-scaler fields from their legacy
    // global-only prefs, so updating doesn't reset a user's display resolution.
    private const val KEY_OUTPUT_SCALE_MIGRATED = "config.migrated.outputScale"
    private const val KEY_ADRENO_FBFETCH_MIGRATED = "config.migrated.adrenoFbFetchOn"
    // One-time flip of existing all-on OSD saves to the new default-off.
    private const val KEY_OSD_OFF_MIGRATED = "config.migrated.osdDefaultOff"
    /** One-time removal of the Frame limit core override that made the FPS cap inert. */
    private const val KEY_FRAME_LIMIT_UNPINNED = "config.migrated.frameLimitUnpinned"
    // One-time reconcile for the fresh-install + reused-data-folder case (people who
    // can't update in place and re-point setup at their old folder). See reconcileReusedFolder.
    private const val KEY_FOLDER_RECONCILE = "config.migrated.folderReconcile"
    private const val KEY_SHADER_INTERP_MIGRATED = "config.migrated.shaderInterpOff"
    private const val KEY_SPU_DECODER_RESTORE = "config.migrated.spuDecoderRestoreLlvm"
    // Supersedes config.migrated.xfloatAccurate and config.migrated.xfloatBackToApprox,
    // which forced this field in opposite directions; see loadGlobal.
    private const val KEY_XFLOAT_SETTLED_APPROX = "config.migrated.xfloatSettledApprox"
    private const val KEY_PRECISE_SPU_OFF = "config.migrated.preciseSpuVerifyOff"
    // Oboe became the Android default in 0.7.2; move anyone still on the old Cubeb default.
    private const val KEY_AUDIO_OBOE = "config.migrated.audioOboeDefault"
    // Max LLVM Compile Threads became Auto once the core could read free memory.
    private const val KEY_LLVM_THREADS_AUTO = "config.migrated.llvmThreadsAuto"
    private const val KEY_ATOMIC_DMA_OFF = "config.migrated.atomicDmaStoresOff"
    // Bumped: the first pass recorded only Vblank Rate, which did not hold on its own.
    private const val KEY_VBLANK_60 = "config.migrated.frameCap60"
    // Clears core overrides left behind by the profiling work.
    private const val KEY_DIAG_OVERRIDES_PURGED = "config.migrated.diagOverridesPurged"
    // Bumped: the profiler was recorded again during the 0.5 debugging work, after the first
    // purge had already marked itself done.
    private const val KEY_DIAG_OVERRIDES_PURGED_2 = "config.migrated.diagOverridesPurged2"
    private const val KEY_SHADOWING_OVERRIDES_PURGED = "config.migrated.shadowingOverridesPurged"
    // Core settings left pinned as raw overrides by the 0.5 debugging sessions.
    private const val KEY_TUNING_OVERRIDES_PURGED = "config.migrated.tuningOverridesPurged"
    // Per-title Accurate SPU Reservations values left behind by the same debugging.
    private const val KEY_PERGAME_RSV_CLEARED = "config.migrated.perGameRsvCleared"
    // The GLOBAL Accurate SPU Reservations value left off by the same debugging. The per-title
    // clear above never touched it, so installs carried an off-spec global for releases.
    private const val KEY_GLOBAL_RSV_ON = "config.migrated.globalSpuRsvOn"
    private const val KEY_SLEEP_USLEEP = "config.migrated.sleepTimersUsleep"
    private const val KEY_SLEEP_AS_HOST = "config.migrated.sleepTimersAsHost"
    private const val KEY_SPU_LOOPDET_OFF = "config.migrated.spuLoopDetectionOff"
    // "Save LLVM logs", left on while chasing the Saint Seiya register scavenger. Bumped: the
    // first pass only un-pinned the override, which does nothing for a key no code writes -- the
    // value already in config.yml is reloaded and saved again on every boot.
    private const val KEY_LLVM_LOGS_OFF_2 = "config.migrated.llvmLogsOff2"
    private const val KEY_RELAXED_ZCULL_ON = "config.migrated.relaxedZcullOn"
    private const val KEY_RELAXED_ZCULL_OFF = "config.migrated.relaxedZcullOff"
    // The relaxed-ZCULL default was recorded as a raw core override as well, and the OFF
    // migration above only ever corrected the curated field.
    private const val KEY_RELAXED_ZCULL_OVERRIDE_PURGED = "config.migrated.relaxedZcullOverridePurged"
    // Takes back the one per-title seed there was: Accurate SPU Reservations off for Spider-Man:
    // Web of Shadows (BLUS30218), seeded once in August because it cut vm::writer_lock time from
    // 8.06% to 0.96% then. The seed sat in the title's own settings, where All Core Settings
    // could neither show where it came from nor take it back, and it was blamed for black screens
    // on 09-29 that were really a broken build (a cpu_thread layout change against the PPU cache).
    // Off is still right for this title; it lives in ConfigDatabase.LOCAL_OVERRIDES now, as a
    // database entry with its own per-game toggle. This only cleans up installs that got the seed.
    private const val KEY_WOS_RSV_SEED_UNDONE = "config.migrated.wosRsvSeedUndone"
    // The VRAM limit is a hard heap cap, not an eviction threshold; too low fails allocations.
    private const val KEY_VRAM_LIMIT_1024 = "config.migrated.vramCap2048b"
    private const val KEY_AFFINITY_ON = "config.migrated.affinityScheduler"
    // ...and back off it: the mask it enables confines six SPU threads to four cores.
    private const val KEY_AFFINITY_OS = "config.migrated.affinitySchedulerOff"
    private const val KEY_TIMESTRETCH_OFF = "config.migrated.audioTimeStretchOff"
    private const val KEY_SHADER_PRECISION_LOW = "config.migrated.shaderPrecisionLow"
    // Scaling Mode row changed meaning; a stored 0 used to resolve to Bilinear, now Nearest.
    private const val KEY_CAS_MODE_BILINEAR = "config.migrated.casModeBilinear"
    // Mirror of the settings, written INTO the data folder so a later fresh install that
    // reuses the same folder can restore them (SharedPreferences don't survive uninstall).
    private const val BACKUP_FILENAME = "armsx3-settings.json"

    // What the mirror was called when this app was still branded ARMSX2 (issue #82). Anyone
    // upgrading has one of these in their data folder and nothing else, so it stays readable
    // forever -- it is the only copy of their settings after a reinstall.
    private const val LEGACY_BACKUP_FILENAME = "armsx2-settings.json"
    /**
     * Where a title's overrides live.
     *
     * Normalised through [effectiveKey], so every reader and writer lands on the same entry
     * without each call site having to remember to ask. That was the shape of the bug this
     * store keeps having: the launch path resolved one key while the settings screen wrote
     * another, and a per-game setting that had plainly been saved simply never applied.
     */
    private fun keyForGame(serial: String) = "config.game.${effectiveKey(serial) ?: serial}"

    // Serial aliases, so per-game settings land under the key the core actually uses.
    //
    // GameInfo.settingsKey is the serial when the library found one and the filename stem
    // otherwise -- and the library's only source is a regex over the filename, because
    // NativeApp.getGameSerialFromFd is a PCSX2-era stub that returns "" on every call. A PS3
    // disc whose filename does not spell out its title id therefore gets every per-game
    // setting stored under its filename, while the core boots it as e.g. BLUS30732 and looks
    // there. Caught on Portal 2: a per-title seed written to config.game.BLUS30732 was never
    // read, and the core kept loading global values.
    //
    // The core knows the serial a second into boot (NativeApp.getGameSerial). Remember it
    // against the stem the first time, and every later boot resolves under the real serial.
    // Fixing the probe itself means parsing PARAM.SFO out of the image, which is the proper
    // fix and a bigger one; this makes per-game settings work in the meantime.
    private fun aliasKey(stem: String) = "config.serialalias.$stem"

    // A PS3 title id, BLUS30538 or NPJB00337. A key shaped like one is the library's own serial,
    // never a filename stem, so it never needs an alias.
    private val TITLE_ID = Regex("^[A-Z]{4}-?[0-9]{5}$")

    /** Record the core-reported serial for a title whose library entry had none. */
    fun rememberSerial(settingsKey: String?, serial: String?) {
        val stem = settingsKey?.takeIf { it.isNotBlank() } ?: return
        val real = serial?.takeIf { it.isNotBlank() } ?: return
        if (stem == real) return
        if (TITLE_ID.matches(stem)) return
        if (MainActivityRuntime.prefs.getString(aliasKey(stem), null) == real) return
        MainActivityRuntime.prefs.edit { putString(aliasKey(stem), real) }
    }

    /**
     * Take over settings saved under a key this title no longer answers to.
     *
     * [GameInfo.settingsKey] is the serial when the library has one and the filename stem
     * when it does not, so a title that gains a serial changes key, and everything the user
     * set for it stays behind under the old one. That is not hypothetical: games in a picked
     * folder had no serial at all until the scan learned to read a package's PARAM.SFO, so
     * every per-game setting made before that is filed under a filename.
     *
     * Only ever moves settings INTO a key that has none of its own, so a title that has been
     * configured under its serial cannot be overwritten by something older.
     */
    fun adoptLegacyOverrides(current: String?, legacy: String?) {
        val to = current?.takeIf { it.isNotBlank() } ?: return
        val from = legacy?.takeIf { it.isNotBlank() } ?: return
        // Compare NORMALISED keys. Every load and save below resolves through the alias
        // table, so once an alias from -> to exists both names already address the same
        // entry: not bailing out here would read that entry, write it back, and then delete
        // it as if it were the old one.
        if (effectiveKey(from) == effectiveKey(to)) return
        if (loadOverrides(to) != null) return

        val moved = loadOverrides(from) ?: return
        saveOverrides(to, moved)
        // Before the alias is recorded, while `from` still addresses its own entry.
        clearOverrides(from)
        // So anything still holding the old key resolves here rather than to global.
        rememberSerial(from, to)
        android.util.Log.i("ARMSX3-Config", "adopted per-game settings from '$from' to '$to'")
    }

    /** The key per-game settings should actually be stored and resolved under. */
    fun effectiveKey(settingsKey: String?): String? {
        val stem = settingsKey?.takeIf { it.isNotBlank() } ?: return settingsKey
        // Every alias whose stem is a title id was recorded by the launch reading the PREVIOUS
        // game's serial (MainActivityRuntime.start, fixed), so it points at another game: The
        // Idolm@ster 2 read and saved Batman: Arkham City's settings. Ignored, every title linked
        // that way is back on its own settings; the stale entries are just never read.
        if (TITLE_ID.matches(stem)) return stem
        return runCatching { MainActivityRuntime.prefs.getString(aliasKey(stem), null) }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: stem
    }

    // Memoized result of loadGlobal(). The function below is a JSON parse plus every
    // migration block in this file -- 24,555 dex instructions by ART's count, over its
    // JIT ceiling, so it runs interpreted every single call. That would be fine if it
    // were called rarely, but EmulationSurface's frame-rate monitor re-resolves the
    // config every 5 seconds of gameplay (measured: one ART bailout log line per 5.00s
    // for entire sessions), all to read one boolean. The migrations are one-shot by
    // their own prefs flags, so caching the parsed result is behavior-identical; the
    // cache is refreshed by saveGlobal (the only writer of KEY_GLOBAL after boot) and
    // dropped by reconcileReusedFolder, whose restore writes the pref directly.
    @Volatile
    private var cachedGlobal: Settings? = null

    fun loadGlobal(): Settings {
        cachedGlobal?.let { return it }
        val raw = MainActivityRuntime.prefs.getString(KEY_GLOBAL, null)
        var parsed = if (raw != null) {
            try { Settings.fromJson(JSONObject(raw)) } catch (_: Exception) { Settings() }
        } else {
            Settings()
        }
        var dirty = false

        // Legacy: the HW scaler + screen-resolution override were global-only prefs
        // before they became per-game scoped. Adopt whatever the user had set.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_OUTPUT_SCALE_MIGRATED, false))
        {
            val legacyScaler = MainActivityRuntime.prefs.getInt("ui.hwScaler", 0)
            val legacyRes = MainActivityRuntime.prefs.getString("ui.screenResOverride", "auto") ?: "auto"
            if (legacyScaler != 0 || legacyRes != "auto")
            {
                parsed = parsed.copy(hwScaler = legacyScaler, screenResOverride = legacyRes)
                dirty = true
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_OUTPUT_SCALE_MIGRATED, true) }
        }

        // A diagnostic build pinned the SPU decoder to the interpreter to prove the
        // ARM64 SPU LLVM recompiler was miscompiling. That value persists in the
        // settings store, so put anyone carrying it back on the recompiler once --
        // the interpreter is a debugging tool, not something to ship someone.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_SPU_DECODER_RESTORE, false)) {
            if (raw != null && parsed.ps3.spuDecoder == 0) {
                parsed = parsed.copy(ps3 = parsed.ps3.copy(spuDecoder = 3))
                dirty = true
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_SPU_DECODER_RESTORE, true) }
        }

        // Audio time-stretching costs real CPU for no benefit on a handheld: a
        // profile of Skate 3 put soundtouch's FIRFilter::evaluateFilterMulti and
        // TDStretch::calcCrossCorrAccumulate together at ~8% of all emulator C++
        // time. Upstream defaults it off; a stale stored value had it on.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_TIMESTRETCH_OFF, false)) {
            if (raw != null && parsed.ps3.audioTimeStretch) {
                parsed = parsed.copy(ps3 = parsed.ps3.copy(audioTimeStretch = false))
                dirty = true
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_TIMESTRETCH_OFF, true) }
        }

        // The Scaling Mode row changed meaning, so a stored 0 has to move with it.
        //
        // casMode used to be read as PCSX2's CAS mode, where 0 meant "CAS off" and the mode
        // then fell through to what IntegerScaling wrote, which was Bilinear. It is now the
        // row's own index, where 0 means Nearest. Every existing save holds 0, so leaving it
        // alone would silently move everyone from Bilinear to Nearest -- a visibly harder,
        // more aliased image that nobody asked for.
        //
        // Safe to move all of them: until this change the row could not express Nearest at
        // all (picking it asked for nothing), so a stored 0 never meant a deliberate choice.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_CAS_MODE_BILINEAR, false)) {
            if (raw != null && parsed.casMode == 0) {
                parsed = parsed.copy(casMode = 1)
                dirty = true
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_CAS_MODE_BILINEAR, true) }
        }

        // Turn the scheduler on so the new big.LITTLE affinity mask applies.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_AFFINITY_ON, false)) {
            if (raw != null && parsed.affinityMode == 0) {
                parsed = parsed.copy(affinityMode = 2)
                dirty = true
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_AFFINITY_ON, true) }
        }

        // ...and undo it. The migration above turned the scheduler on so the big.LITTLE mask
        // would apply, keeping SPU and RSX off the A510s. That is right for one thread per core
        // and wrong at six: the mask hands the six SPU threads four cores between them, so each
        // gets about two thirds of one, which is worse than a thread owning an A510 outright.
        //
        // Measured in game on a Snapdragon 8 Gen 2, from the masks the threads actually carry:
        // Android grants the app cores 0-7, we confine SPU to 3-6, and the device sits at 60%
        // with cores 0-2 idle while frames are slow. Web of Shadows is visibly better at OS.
        //
        // Same reason these devices are reported to do better under native Linux, which applies
        // no such policy. The other modes stay selectable.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_AFFINITY_OS, false)) {
            if (raw != null && parsed.affinityMode == 2) {
                parsed = parsed.copy(affinityMode = 0)
                dirty = true
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_AFFINITY_OS, true) }
        }

        // Undo the relaxed-ZCULL default: it stopped Skate 3 rendering.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_RELAXED_ZCULL_OFF, false)) {
            if (raw != null && parsed.ps3.relaxedZcull) {
                parsed = parsed.copy(ps3 = parsed.ps3.copy(relaxedZcull = false))
                dirty = true
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_RELAXED_ZCULL_OFF, true) }
        }

        // Web of Shadows' seeded Accurate SPU Reservations off, taken back out of its per-game
        // settings so it follows global (on). Only an off value goes; on is left alone.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_WOS_RSV_SEED_UNDONE, false)) {
            runCatching {
                val serial = "BLUS30218"
                val stored = loadOverrides(serial)
                android.util.Log.i("ARMSX3-Config", "Web of Shadows reservations cleanup: per-game settings $stored")
                if (stored != null && stored.has("ps3AccurateSpuRsv") && !stored.optBoolean("ps3AccurateSpuRsv", true)) {
                    stored.remove("ps3AccurateSpuRsv")
                    if (stored.length() == 0) clearOverrides(serial) else saveOverrides(serial, stored)
                }
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_WOS_RSV_SEED_UNDONE, true) }
        }

        // Bring stored VRAM caps up to 3072.
        //
        // This value is VMA's pHeapSizeLimit, a hard ceiling rather than an eviction threshold, so
        // a low value does not make the cache release earlier -- it makes allocation fail earlier.
        // The God of War 3 demo was measured failing a routine 24MB request at 1024 while holding
        // 1.6GB resident and 280MB in that pool, and failing at 2048 one screen later. A
        // deliberate choice of some other value is left alone.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_VRAM_LIMIT_1024, false)) {
            if (raw != null && (parsed.ps3.vramLimitMb == 1024 || parsed.ps3.vramLimitMb == 3072)) {
                parsed = parsed.copy(ps3 = parsed.ps3.copy(vramLimitMb = 2048))
                dirty = true
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_VRAM_LIMIT_1024, true) }
        }

        // Clear the core settings left pinned while debugging 0.5.
        //
        // These were set to test things and never unset, and a raw override beats the UI silently:
        // the settings screen read SPU Block Size = Safe while config.yml read Mega for hours.
        // Mega is the one that mattered -- it produces very large compilation units, and those are
        // what fail AArch64 register allocation with "Cannot scavenge register without an
        // emergency spill slot", which is what put threads on the interpreter fallback in the
        // first place. Every "cannot be compiled" in those sessions traces back to it.
        //
        // Cleared in every scope, since a title can pin a key the global also pins: Arkham City
        // carried Accurate SPU Reservations true per-title against false globally, so clearing one
        // did nothing. Whatever the settings screens show becomes what actually runs.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_TUNING_OVERRIDES_PURGED, false)) {
            runCatching {
                CoreSettingOverrides.forgetEverywhere(
                    "Core@@SPU Block Size",
                    "Core@@SPU Decoder",
                    "Core@@Accurate SPU Reservations",
                    "Core@@Accurate SPU DMA",
                )
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_TUNING_OVERRIDES_PURGED, true) }
        }

        // Drop per-title Accurate SPU Reservations values.
        //
        // Turning it off was tried per-title as well as globally while debugging 0.5, and off is
        // off-spec: it forces the SPURS scheduler to HLE and bypasses the reservation lock, so a
        // title left that way desyncs and its SPU threads end up executing whatever they land on.
        // Batman: Arkham City carried it off this way and died with "Unknown STOP code: 0x0".
        //
        // Web of Shadows was exempt here once; KEY_WOS_RSV_SEED_UNDONE above takes its value out.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_PERGAME_RSV_CLEARED, false)) {
            runCatching {
                for (key in MainActivityRuntime.prefs.all.keys.toList()) {
                    if (!key.startsWith("config.game.")) continue

                    val serial = key.removePrefix("config.game.")
                    val stored = loadOverrides(serial) ?: continue
                    if (!stored.has("ps3AccurateSpuRsv")) continue

                    stored.remove("ps3AccurateSpuRsv")
                    saveOverrides(serial, stored)
                }
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_PERGAME_RSV_CLEARED, true) }
        }

        // ...and take the raw override with it. The ON migration recorded the same setting a
        // second time as a core override, and the OFF migration above only corrected the
        // curated field, so the two stores disagreed: relaxedZcull was false everywhere the UI
        // could show it while the override still held "true".
        //
        // The override wins, because overrides re-push at the tail of applyTo, after the curated
        // store has written the setting. So the toggle read OFF, config.yml read
        // "Relaxed ZCULL Sync: true" every boot, and nothing in the UI could change that.
        //
        // Not cosmetic: relaxed sync is what lets queries be read while still pending, which is
        // the "Dubious query data pushed to cond render" path, and it also selects emulated
        // predication in the VK backend.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_RELAXED_ZCULL_OVERRIDE_PURGED, false)) {
            runCatching {
                CoreSettingOverrides.forget(
                    SettingsScope.Global, null,
                    "Video@@Relaxed ZCULL Sync",
                )
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_RELAXED_ZCULL_OVERRIDE_PURGED, true) }
        }


        // Oboe is the Android default now. Only move people sitting on the previous default
        // (Cubeb, index 2) -- anyone who deliberately picked Null or another backend keeps it.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_AUDIO_OBOE, false)) {
            if (raw != null && parsed.ps3.audioRenderer == 2) {
                parsed = parsed.copy(ps3 = parsed.ps3.copy(audioRenderer = 4))
                dirty = true
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_AUDIO_OBOE, true) }
        }

        // Max LLVM Compile Threads is Auto now. Move installs sitting on the old default of 2;
        // any other value was picked by hand and stays.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_LLVM_THREADS_AUTO, false)) {
            if (raw != null && parsed.ps3.llvmThreads == 2) {
                parsed = parsed.copy(ps3 = parsed.ps3.copy(llvmThreads = 0))
                dirty = true
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_LLVM_THREADS_AUTO, true) }
        }

        // The ARM64 block checksum is fixed, so the full-compare workaround can go.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_PRECISE_SPU_OFF, false)) {
            if (raw != null && parsed.ps3.preciseSpuVerification) {
                parsed = parsed.copy(ps3 = parsed.ps3.copy(preciseSpuVerification = false))
                dirty = true
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_PRECISE_SPU_OFF, true) }
        }

        // XFloat was forced in BOTH directions by two one-shot migrations that each
        // guarded on their own key and marked themselves done. An older pass moved
        // everyone Approximate -> Accurate on a DMA-corruption theory; a later pass moved
        // them back, Accurate having been a wrong guess at the SPU freeze (the real cause
        // was the block-verification checksum).
        //
        // The corrective pass ran FIRST in loadGlobal, so an install meeting both in a
        // single load took the no-op branch of the corrective one, consumed its key, and
        // was then pushed onto Accurate by the superseded one with nothing left to bring
        // it back. Installs that met them under separate builds landed the other way, so
        // the same build shipped two cohorts running different SPU float semantics,
        // decided by install date. Confirmed against ps3autotests: Approximate and
        // Accurate are different enough to be worth 14532 lines of output.
        //
        // One migration, one key, applied once to everyone: settle on upstream's
        // Approximate. A deliberate Relaxed/Inaccurate (2/3) is still left alone, and
        // raw == null (a fresh install) already defaults to Approximate untouched.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_XFLOAT_SETTLED_APPROX, false)) {
            if (raw != null && parsed.ps3.spuXFloat == 0) {
                parsed = parsed.copy(ps3 = parsed.ps3.copy(spuXFloat = 1))
                dirty = true
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_XFLOAT_SETTLED_APPROX, true) }
        }

        // Return the two reservation settings to upstream's defaults, both off.
        //
        // Accurate SPU DMA + Accurate Cache Line Stores together route every 128-byte
        // SPU DMA store through do_cell_atomic_128_store, so bulk DMA turns into one
        // atomic reservation store per cache line. Contention then outruns the rate the
        // reservations can drain and an SPU spins in do_putllc indefinitely, taking the
        // PPU down with it. Minecraft froze on world chunk load, which is bulk SPU DMA
        // and nothing else. Load-dependent, hence the intermittency.
        //
        // Both are stored true on existing installs, so the default change alone would
        // not reach anyone who has already run the app.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_ATOMIC_DMA_OFF, false)) {
            if (raw != null && (parsed.ps3.accurateCacheLine || parsed.ps3.accurateSpuDma)) {
                parsed = parsed.copy(
                    ps3 = parsed.ps3.copy(accurateCacheLine = false, accurateSpuDma = false),
                )
                dirty = true
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_ATOMIC_DMA_OFF, true) }
        }

        // Put the GLOBAL Accurate SPU Reservations back on, which is upstream's default and this
        // app's default too.
        //
        // Off is not a slower-but-correct trade, it is off-spec: it forces the SPURS scheduler to
        // HLE and bypasses the reservation lock, so SPU threads desync and end up executing
        // whatever they land on. See KEY_PERGAME_RSV_CLEARED below, which cleared the PER-TITLE
        // values this same debugging left behind -- but never the global, so an install kept
        // running off-spec no matter what any title said.
        //
        // Found via Borderlands 2 hanging after its logo with one SPURS SPU and the RSX pinned
        // while every PPU sat in a legitimate wait. The same desync is the likeliest source of the
        // wild guest register values that were crashing the process before that.
        // Undo an earlier migration of mine that set "Accurate RSX reservation access" false.
        //
        // It was true on device and differs from upstream's default, so I corrected it on that
        // basis alone. That was wrong: the value was load-bearing here. With true, Portal 2 ran
        // about five minutes before deadlocking; with false it livelocked inside a minute, with
        // rsx::thread, all six SPURS kernels and _gcm_intr_thread spinning at wchan=0.
        //
        // A defaults diff is a lead, not a verdict. Restore what the device had, for anyone the
        // bad migration already reached.
        // Move Sleep Timers Accuracy off As Host.
        //
        // The stored value is 0 (As Host) on every install, because that was the default. It takes
        // lv2.cpp's plain wait_for() branch, which assumes precise host timers -- measured on a
        // Snapdragon 8 Gen 2, a 30us sleep takes 50-161us and a 60us sleep 69-135us. Guest poll
        // loops therefore run at a fraction of their intended rate.
        //
        // Portal 2 is the case that found it: _gcm_intr_thread polls sys_mutex_trylock on a 30us
        // timer for a mutex main_thread holds, while main_thread waits on a semaphore only
        // _gcm_intr_thread posts. Polling three times slower than intended makes the interrupt
        // thread that much less likely to win a race it wins on hardware, and the game only
        // escapes when main_thread's wait times out -- the minutes-long stall.
        //
        // Only touches installs still on the old default, so a deliberate choice is preserved.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_SLEEP_USLEEP, false)) {
            if (raw != null && parsed.ps3.sleepTimers == 0) {
                parsed = parsed.copy(ps3 = parsed.ps3.copy(sleepTimers = 1))
                dirty = true
            }

            runCatching {
                CoreSettingOverrides.forget(SettingsScope.Global, null, "Core@@Sleep Timers Accuracy")
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_SLEEP_USLEEP, true) }
        }

        // Turn SPU loop detection off, which is what this app and upstream both default it to.
        //
        // It is stored true on installs that predate the default, and on ARM64 it costs twice.
        // exec_read_dec (SPULLVMRecompiler.cpp) yields the thread whenever the decrementer reads
        // above 1500 -- about 19us at 79.8MHz, so effectively the entire countdown, meaning an SPU
        // polling the decrementer yields on every poll rather than on a detected wait loop. And
        // enabling it disables the inline cntvct_el0 decrementer read, turning every rdch RdDec
        // into an out-of-line call.
        //
        // Both penalties land on the SPURS kernels, which is exactly where a PPU spinning in
        // cellSyncMutexTryLock is waiting. Only touches installs still carrying true, so a
        // deliberate choice made after this ships is preserved.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_SPU_LOOPDET_OFF, false)) {
            if (raw != null && parsed.ps3.spuLoopDetection) {
                parsed = parsed.copy(ps3 = parsed.ps3.copy(spuLoopDetection = false))
                dirty = true
            }

            runCatching {
                CoreSettingOverrides.forget(SettingsScope.Global, null, "Core@@SPU loop detection")
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_SPU_LOOPDET_OFF, true) }
        }

        // ...and put it back. The migration above moved Android off As Host because Android's
        // default 50us timer slack makes lv2.cpp's plain wait_for() branch imprecise -- but the
        // commit that shipped alongside it sets PR_SET_TIMERSLACK to 1ns at startup
        // (armsx3-core.cpp), which is the exact precondition that branch documents: "With
        // timerslack set low, Linux is precise for all values above". The workaround and the fix
        // for the same problem landed together, so the workaround was redundant on arrival.
        //
        // As Host is what upstream uses for Linux and macOS, and what this app defaulted to
        // before any of it. Diverging from both, for one title, on a premise another commit had
        // already removed, is not a default worth keeping.
        //
        // Only touches installs the migration above actually moved, so a deliberate Usleep Only
        // is preserved.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_SLEEP_AS_HOST, false)) {
            if (raw != null && parsed.ps3.sleepTimers == 1) {
                parsed = parsed.copy(ps3 = parsed.ps3.copy(sleepTimers = 0))
                dirty = true
            }

            runCatching {
                CoreSettingOverrides.forget(SettingsScope.Global, null, "Core@@Sleep Timers Accuracy")
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_SLEEP_AS_HOST, true) }
        }

        if (!MainActivityRuntime.prefs.getBoolean(KEY_GLOBAL_RSV_ON, false)) {
            if (raw != null && !parsed.ps3.accurateSpuRsv) {
                parsed = parsed.copy(ps3 = parsed.ps3.copy(accurateSpuRsv = true))
                dirty = true
            }

            // Both stores, because either alone is not enough: a raw core override is re-pushed
            // after the settings themselves, so one left recorded would put false straight back
            // over the line above. KEY_TUNING_OVERRIDES_PURGED cleared these once already, but it
            // marks itself done, so anything recorded afterwards survived it.
            //
            // Global scope ONLY, deliberately. This is correcting the baseline everyone inherited,
            // not overruling a per-title decision.
            runCatching {
                CoreSettingOverrides.forget(SettingsScope.Global, null, "Core@@Accurate SPU Reservations")
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_GLOBAL_RSV_ON, true) }
        }

        // Drop "Save LLVM logs", left pinned as a raw override while chasing the Saint Seiya
        // register-scavenger failure.
        //
        // Upstream defaults it off and this app has no field or UI for it, so nothing would ever
        // turn it back off again -- it writes the IR for every compiled module to disk on every
        // boot, which costs compile time and a lot of storage for output nobody is reading.
        // Recorded as false rather than merely un-pinned, and that distinction is the whole fix:
        // forgetting an override only stops us re-pushing a value, and nothing in this app writes
        // this key at all, so whatever is already in config.yml is simply reloaded and saved again
        // forever. It has to be actively written off, the way the Vblank migration writes 60.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_LLVM_LOGS_OFF_2, false)) {
            runCatching {
                CoreSettingOverrides.record(SettingsScope.Global, null, "Core@@Save LLVM logs", "false")
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_LLVM_LOGS_OFF_2, true) }
        }

        // Move everyone to Shader Precision Low, once.
        //
        // Low is the Android default since 1.0.8: phone GPUs run fp16 at up to twice the fp32 rate,
        // and Low is what lets the PS3's half-precision shader math use it. It used to also run
        // math the RSX does at full precision in half (Metal Gear Solid V drew a flat sky); the
        // fragment decompiler now keeps that in fp32, so Low is correct where it counts.
        //
        // A new default alone reaches nobody who already has a config.yml, since every setting
        // is written out, High included. There is no telling a deliberate High from the old
        // default, so everyone moves once and the core settings screen takes it back.
        //
        // Global tier only. A title someone set to High on purpose keeps it.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_SHADER_PRECISION_LOW, false)) {
            runCatching {
                CoreSettingOverrides.record(SettingsScope.Global, null, "Video@@Shader Precision", JSONObject.quote("Low"))
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_SHADER_PRECISION_LOW, true) }
        }

        // Put Vblank Rate back to 60, which is both upstream's default and what a PS3
        // actually runs at.
        //
        // It was sitting at 120. Nothing in this app sets that, so it came from the core
        // settings screen, and it makes the emulator aim for 120fps: twice the frames, twice
        // the RSX command volume, twice the GPU work, on a handheld. Chasing a 120Hz panel
        // in PS3 emulation costs battery and heat for frames the games were never designed
        // to produce.
        //
        // Recorded as a core override rather than written to config.yml directly, so it
        // survives the settings push on every boot and stays changeable afterwards.
        //
        // Global tier, like every migration in this method: it is correcting the baseline
        // everyone inherited, not a choice made for one title.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_VBLANK_60, false)) {
            runCatching {
                CoreSettingOverrides.record(SettingsScope.Global, null, "Video@@Vblank Rate", "60")
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_VBLANK_60, true) }
        }

        // The migration above used to pin Video@@Frame limit to 60 as well, as a second way to
        // reach a 60Hz cap in case the Vblank Rate override did not hold.
        //
        // Frame limit is not a spare knob: it is the node the Display FPS Cap row writes. Pinned as
        // a core override it replayed AFTER every settings push, so the cap silently did nothing for
        // every value that uses the enum -- 30, 50, 60, 120 -- while 20 and 45 appeared to work
        // because those are not presets and go to the free-form Second Frame Limit instead.
        // Measured: the UI wrote '30', settingsSet accepted it, and the core still reported
        // frame_limit=_60 on every flip.
        //
        // Nothing is lost by dropping it. Frame limit Auto resolves to the vblank rate
        // (RSXThread.cpp, the _auto case), and the Vblank Rate override above is already 60, so the
        // 60Hz default this was protecting still holds.
        //
        // forgetEverywhere, not a scoped forget: overrides live in two stores across two scopes, and
        // an install that ran the old migration has the Global one recorded already. Anyone who
        // deliberately set a Frame limit in All Core Settings loses that override here, which is the
        // right trade against a cap control that cannot work.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_FRAME_LIMIT_UNPINNED, false)) {
            runCatching { CoreSettingOverrides.forgetEverywhere("Video@@Frame limit") }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_FRAME_LIMIT_UNPINNED, true) }
        }

        // Diagnostic settings that got recorded as core overrides during the profiling work
        // and would otherwise follow people into a release build.
        //
        // RSX Profiler defaults to false and belongs that way: it is instrumentation, kept
        // for the next investigation rather than for playing. Eager Surface Readback names a
        // node this build no longer has at all, so replaying it only produces a failed set
        // and a log line.
        //
        // An override is a record of a deliberate choice, so these are removed by path
        // rather than by clearing the store, which would take the user's real edits with it.
        //
        // Global tier only: the per-game sets did not exist while the profiling build was
        // out, so there is nowhere else these can have been recorded.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_DIAG_OVERRIDES_PURGED, false)) {
            runCatching {
                CoreSettingOverrides.forget(
                    SettingsScope.Global, null,
                    "Video@@RSX Profiler", "Video@@Eager Surface Readback",
                )
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_DIAG_OVERRIDES_PURGED, true) }
        }

        // Again, for the profiling done to fix Web of Shadows, Sonic Unleashed and God of War 3.
        //
        // The RSX profiler writes a bucket report every 300 frames and keeps per-scope timers on
        // the RSX thread, so it is not something to leave switched on for a release. It was found
        // still recorded as a raw core override -- config.yml read "RSX Profiler: true" while
        // nothing in the UI said so, the same divergence as the relaxed-ZCULL one, because
        // overrides re-push at the tail of applyTo.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_DIAG_OVERRIDES_PURGED_2, false)) {
            runCatching {
                CoreSettingOverrides.forget(
                    SettingsScope.Global, null,
                    "Video@@RSX Profiler", "Video@@Eager Surface Readback", "Video@@GPU Profiler",
                )
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_DIAG_OVERRIDES_PURGED_2, true) }
        }

        // Drop raw overrides on nodes a curated settings screen also writes.
        //
        // These two cannot coexist. Overrides replay at the tail of applyTo, after the curated
        // store has written the same node, so the recorded value wins every time and the normal
        // screen becomes decorative: it shows the choice, saves the choice, and the choice is
        // overwritten a moment later with nothing on screen to say so. A test device carried
        // Core@@PPU Decoder = "Recompiler (LLVM)" this way, which silently defeated every
        // attempt to boot a game on the interpreter -- including one run specifically to find
        // out whether a hang was a codegen bug.
        //
        // Named rather than derived: the curated set is spread across applyToInner and the
        // Rpcs3Bridge routing table, and a wrong automatic answer here would delete real user
        // edits. Every path in the first group is reachable from Settings, so nothing is lost --
        // the value still applies, it just comes from the screen that shows it.
        //
        // Video@@Accurate ZCULL stats is deliberately NOT purged: it has no curated writer and
        // no debugging history, so a recorded value there is most likely a deliberate per-game
        // performance choice. It is visible and clearable in All Core Settings now instead.
        //
        // The two migrations above purged diagnostics by name and both had already run on the
        // device that still had RSX Profiler recorded, which is why All Core Settings now shows
        // and clears overrides directly instead of waiting for the next migration.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_SHADOWING_OVERRIDES_PURGED, false)) {
            runCatching {
                CoreSettingOverrides.forgetEverywhere(
                    "Core@@PPU Decoder",
                    "Core@@SPU Decoder",
                    "Core@@SPU XFloat Accuracy",
                    "Core@@Max SPURS Threads",
                    "Core@@Precise SPU Verification",
                    "Core@@PPU Vector NaN Handling",
                    "Video@@Shader Mode",
                    "Video@@Multithreaded RSX",
                )

                // These three have no curated writer, so forgetting alone would leave the
                // recorded value sitting in config.yml with nothing to overwrite it -- the
                // record would be gone and the effect would remain, which is worse than
                // leaving it. Write the core's own default off instead, the way the Vblank
                // migration writes 60 rather than deleting.
                //
                // All three are instrumentation or debug levers, off by default upstream:
                // the RSX profiler keeps per-scope timers on the RSX thread and reports every
                // 300 frames, PPU calling history records every call, and the GETLLAR spin
                // optimization being disabled changes how an SPU waiting on a reservation
                // behaves -- which is not something to ship switched off by accident.
                CoreSettingOverrides.record(SettingsScope.Global, null, "Video@@RSX Profiler", "false")
                CoreSettingOverrides.record(SettingsScope.Global, null, "Core@@PPU Calling History", "false")
                CoreSettingOverrides.record(
                    SettingsScope.Global, null, "Core@@Disable SPU GETLLAR Spin Optimization", "false",
                )
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_SHADOWING_OVERRIDES_PURGED, true) }
        }

        // The shader interpreter cannot compile on Adreno -- vkCreateGraphicsPipelines
        // returns VK_ERROR_UNKNOWN and the link ensure() kills the process during
        // boot, before any game renders. Anyone carrying the old default (2, the
        // upstream one) has a config that cannot boot, so move it to plain Async
        // Recompiler once. Interpreter-only (3) is left alone: that is a deliberate
        // choice, not an inherited default.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_SHADER_INTERP_MIGRATED, false)) {
            if (raw != null && parsed.ps3.shaderMode == 2) {
                parsed = parsed.copy(ps3 = parsed.ps3.copy(shaderMode = 1))
                dirty = true
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_SHADER_INTERP_MIGRATED, true) }
        }

        // Legacy: "Basic" blending migration.
        if (raw != null && !MainActivityRuntime.prefs.getBoolean(KEY_BLEND_BASIC_MIGRATED, false) &&
            parsed.accurateBlendingUnit == 4) {
            parsed = parsed.copy(accurateBlendingUnit = 1)
            dirty = true
        }
        if (!MainActivityRuntime.prefs.getBoolean(KEY_BLEND_BASIC_MIGRATED, false)) {
            MainActivityRuntime.prefs.edit { putBoolean(KEY_BLEND_BASIC_MIGRATED, true) }
        }

        // Seed renderer/upscale from the legacy global prefs (where they used to
        // live) into the Settings tier, once. After this they're scope-aware like
        // every other setting; the old prefs become vestigial.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_RENDERER_MIGRATED, false)) {
            MainActivityRuntime.prefs.getString("renderer", null)?.takeIf { it.isNotBlank() }?.let {
                parsed = parsed.copy(renderer = it)
                dirty = true
            }
            legacyUpscalePref()?.let {
                parsed = parsed.copy(upscaleFloat = it)
                dirty = true
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_RENDERER_MIGRATED, true) }
        }

        // Same one-time seed for screen orientation + the custom Vulkan driver, which used
        // to be global-only prefs ("ui.orientation" / "customDriverId"). After this they're
        // scope-aware (global ∘ per-game) like renderer; the old prefs become vestigial.
        if (!MainActivityRuntime.prefs.getBoolean(KEY_ORIENTATION_DRIVER_MIGRATED, false)) {
            val legacyOrient = MainActivityRuntime.prefs.getInt("ui.orientation", 0)
            if (legacyOrient != parsed.orientation) {
                parsed = parsed.copy(orientation = legacyOrient)
                dirty = true
            }
            MainActivityRuntime.prefs.getString("customDriverId", null)?.takeIf { it.isNotBlank() }?.let {
                parsed = parsed.copy(customDriverId = it)
                dirty = true
            }
            MainActivityRuntime.prefs.edit { putBoolean(KEY_ORIENTATION_DRIVER_MIGRATED, true) }
        }

        // Adreno framebuffer-fetch is now default-on. Flip existing global saves that
        // still carry the old default-off ONCE, so updating users get the fast
        // accurate-blending path too (they can turn it back off in the Renderer tab).
        if (raw != null && !MainActivityRuntime.prefs.getBoolean(KEY_ADRENO_FBFETCH_MIGRATED, false) &&
            !parsed.adrenoFbFetch) {
            parsed = parsed.copy(adrenoFbFetch = true)
            dirty = true
        }
        if (!MainActivityRuntime.prefs.getBoolean(KEY_ADRENO_FBFETCH_MIGRATED, false)) {
            MainActivityRuntime.prefs.edit { putBoolean(KEY_ADRENO_FBFETCH_MIGRATED, true) }
        }

        // The perf OSD (FPS/stats counters) now defaults OFF — it read as clutter.
        // Flip existing saves that still sit at the old all-on default ONCE; a user
        // who'd already turned any element off is left untouched, and the in-game
        // "OSD" toggle re-enables everything. (The bottom-left/right summaries are
        // handled by their own absent-key default for pre-2.6 saves.)
        if (raw != null && !MainActivityRuntime.prefs.getBoolean(KEY_OSD_OFF_MIGRATED, false) &&
            parsed.osdShowFps && parsed.osdShowVps && parsed.osdShowSpeed &&
            parsed.osdShowCpu && parsed.osdShowGpu && parsed.osdShowResolution &&
            parsed.osdShowGsStats && parsed.osdShowFrameTimes &&
            parsed.osdShowHardwareInfo && parsed.osdShowVersion) {
            parsed = parsed.copy(
                osdShowFps = false, osdShowVps = false, osdShowSpeed = false,
                osdShowCpu = false, osdShowGpu = false, osdShowResolution = false,
                osdShowGsStats = false, osdShowFrameTimes = false,
                osdShowHardwareInfo = false, osdShowVersion = false,
            )
            dirty = true
        }
        if (!MainActivityRuntime.prefs.getBoolean(KEY_OSD_OFF_MIGRATED, false)) {
            MainActivityRuntime.prefs.edit { putBoolean(KEY_OSD_OFF_MIGRATED, true) }
        }

        if (dirty) saveGlobal(parsed)
        cachedGlobal = parsed
        return parsed
    }

    /** Read the legacy global upscale pref (float, or older int/string), or null. */
    private fun legacyUpscalePref(): Float? {
        val all = MainActivityRuntime.prefs.all
        fun coerce(raw: Any?): Float? = when (raw) {
            is Float -> raw
            is Double -> raw.toFloat()
            is Int -> raw.toFloat()
            is Long -> raw.toFloat()
            is String -> raw.toFloatOrNull()
            else -> null
        }?.coerceIn(0.25f, 8.0f)
        return coerce(all["upscaleFloat"]) ?: coerce(all["upscale"])
    }

    fun saveGlobal(s: Settings) {
        MainActivityRuntime.prefs.edit { putString(KEY_GLOBAL, s.toJson().toString()) }
        cachedGlobal = s
        writeBackupMirror()
    }

    /**
     * Persist capability-aware defaults only when this is genuinely a fresh install.
     *
     * Call after [reconcileReusedFolder]: a reused data directory gets first chance to
     * restore its prior global settings, while an empty install starts with the
     * zero-frame GS queue on capable devices. Low-end devices retain the smoother
     * two-frame queue. Once persisted, this never changes an existing user's choice.
     */
    fun seedFreshInstallDefaults(context: android.content.Context) {
        if (MainActivityRuntime.prefs.getString(KEY_GLOBAL, null) != null) return
        // Low Latency (zero-frame GS queue) is NOT the default any more — it was briefly seeded on
        // capable devices, but a zero-frame queue gives the GS thread no slack and cost smoothness
        // on too many setups. Everyone starts on PCSX2's two-frame queue and can opt in from the
        // Performance tab. Settings.vsyncQueueSize already defaults to 2, so this just materialises
        // the global save that the rest of the config layer keys "is this a fresh install?" off.
        saveGlobal(Settings())
    }

    // Migration 1 (config.migrated.lowLatencyDefault) flipped existing capable devices ON. It is
    // retired rather than deleted: the key must never be reused, or an install that already ran it
    // would skip the correction below.
    private const val KEY_LOWLATENCY_OFF_MIGRATED = "config.migrated.lowLatencyOff"
    /**
     * One-time correction that undoes migration 1: puts existing installs back on the two-frame GS
     * queue. Keyed separately so it runs exactly once even on devices that already took the earlier
     * flip, and after it runs the user's own choice sticks.
     *
     * Caveat, deliberately accepted: this cannot distinguish "queue 0 because migration 1 set it"
     * from "queue 0 because the user chose it", so anyone who opted in during the short window that
     * shipped the ON default gets reset once and has to re-enable it.
     */
    fun migrateLowLatencyOff(context: android.content.Context) {
        if (MainActivityRuntime.prefs.getBoolean(KEY_LOWLATENCY_OFF_MIGRATED, false)) return
        MainActivityRuntime.prefs.edit().putBoolean(KEY_LOWLATENCY_OFF_MIGRATED, true).apply()
        // Fresh installs are handled by seedFreshInstallDefaults; only touch an existing global save.
        if (MainActivityRuntime.prefs.getString(KEY_GLOBAL, null) == null) return
        val g = loadGlobal()
        if (g.vsyncQueueSize == 0) saveGlobal(g.copy(vsyncQueueSize = 2))
    }

    private const val KEY_CORE_FIELDS_TO_ALL_CORE = "config.migrated.coreFieldsToAllCore"

    /**
     * [s] with every core setting that left the normal settings screens and the in-game menu put
     * back to stock. Those are All Core Settings' alone now: the PS3 CPU and SPU tuning rows,
     * RSX accuracy, CPU accuracy, floating point, system, and the in-game menu's core switches.
     */
    private fun withCoreFieldsStock(s: Settings): Settings {
        val stock = Ps3Settings()
        return s.copy(ps3 = s.ps3.copy(
            accurateSpuDma = stock.accurateSpuDma,
            clocksScale = stock.clocksScale,
            llvmPrecompile = stock.llvmPrecompile,
            llvmThreads = stock.llvmThreads,
            maxSpursThreads = stock.maxSpursThreads,
            ppuDecoder = stock.ppuDecoder,
            preferredSpuThreads = stock.preferredSpuThreads,
            savestateCompatibleMode = stock.savestateCompatibleMode,
            spuBlockSize = stock.spuBlockSize,
            spuCache = stock.spuCache,
            spuDecoder = stock.spuDecoder,
            spuLoopDetection = stock.spuLoopDetection,
            accurateCacheLine = stock.accurateCacheLine,
            accurateDfma = stock.accurateDfma,
            accurateRsxRsv = stock.accurateRsxRsv,
            accurateSpuRsv = stock.accurateSpuRsv,
            debugConsoleMode = stock.debugConsoleMode,
            hleLwmutex = stock.hleLwmutex,
            ppuNanHandling = stock.ppuNanHandling,
            ppuRsvPriority = stock.ppuRsvPriority,
            preciseSpuVerification = stock.preciseSpuVerification,
            setDazFtz = stock.setDazFtz,
            sleepTimers = stock.sleepTimers,
            spuVerification = stock.spuVerification,
            spuXFloat = stock.spuXFloat,
            asyncTexStream = stock.asyncTexStream,
            blendingMode = stock.blendingMode,
            disableZcull = stock.disableZcull,
            msaaMode = stock.msaaMode,
            multithreadedRsx = stock.multithreadedRsx,
            readColorBuffers = stock.readColorBuffers,
            readDepthBuffer = stock.readDepthBuffer,
            relaxedZcull = stock.relaxedZcull,
            shaderMode = stock.shaderMode,
            strictRendering = stock.strictRendering,
            vramLimitMb = stock.vramLimitMb,
            writeColorBuffers = stock.writeColorBuffers,
            writeDepthBuffer = stock.writeDepthBuffer,
            forceCpuBlit = stock.forceCpuBlit,
        ))
    }

    /**
     * The stored keys ([Settings.toJson]) of the fields [withCoreFieldsStock] resets: each stock
     * key nudged off its value on its own, kept when the reset undoes the nudge. Read off the
     * persistence format itself, so no list of key names can drift from the field list.
     */
    private fun movedJsonKeys(): Set<String> {
        val stock = Settings()
        val stockJson = stock.toJson()
        val out = LinkedHashSet<String>()
        for (key in stockJson.keys()) {
            val nudges: List<Any> = when (val v = stockJson.get(key)) {
                is Boolean -> listOf(!v)
                is Int -> listOf(v + 1, v - 1)
                is Long -> listOf(v + 1, v - 1)
                is Double -> listOf(v + 0.5, v - 0.5)
                is Float -> listOf(v + 0.5f, v - 0.5f)
                else -> emptyList()
            }
            for (nudge in nudges) {
                val moved = runCatching { Settings.merge(stock, JSONObject().put(key, nudge)) }.getOrNull() ?: continue
                if (moved == stock) continue
                if (withCoreFieldsStock(moved) == stock) out += key
                break
            }
        }
        return out
    }

    /**
     * Once, when those settings left the normal screens: move every value set on them into All
     * Core Settings' own store, as if it had been set there, so it keeps applying and shows up
     * there marked as changed, with Forget to undo it. Then the hidden copy goes back to stock.
     *
     * Simply hiding them would have left each one still applied at every boot with no screen
     * showing it, and Forget on All Core would have dropped only that screen's edit while the
     * hidden value came straight back: the very "a dozen settings changed and no way to find
     * them" this is meant to end.
     *
     * Which core nodes a field writes comes from the curated push run dry ([Settings.coreWrites]),
     * never a table. Per title first, against the global settings as they were, then global.
     * An edit already on record in All Core for a node wins, as it did at replay before.
     */
    fun moveCoreFieldsToAllCore() {
        val prefs = MainActivityRuntime.prefs
        if (prefs.getBoolean(KEY_CORE_FIELDS_TO_ALL_CORE, false)) return
        if (prefs.getString(KEY_GLOBAL, null) == null) {
            prefs.edit { putBoolean(KEY_CORE_FIELDS_TO_ALL_CORE, true) }
            return
        }
        val global = loadGlobal()
        val globalStock = withCoreFieldsStock(global)
        val movedKeys = movedJsonKeys()
        android.util.Log.i("ARMSX3-Config", "core settings leaving the normal screens: ${movedKeys.size} stored keys")
        val aliasesTo = HashMap<String, MutableList<String>>()
        for ((key, value) in prefs.all) {
            if (!key.startsWith("config.serialalias.") || value !is String || value.isBlank()) continue
            aliasesTo.getOrPut(value) { mutableListOf() } += key.removePrefix("config.serialalias.")
        }

        for ((key, raw) in prefs.all.toList()) {
            if (!key.startsWith("config.game.") || raw !is String) continue
            val title = key.removePrefix("config.game.")
            runCatching {
                val overrides = JSONObject(raw)
                val before = Settings.merge(global, overrides)
                val ownMoved = overrides.keys().asSequence().filter { it in movedKeys }.toList()
                if (ownMoved.isEmpty()) return@runCatching
                val kept = JSONObject(overrides.toString()).apply { ownMoved.forEach { remove(it) } }
                val writes = before.coreWrites()
                val inherited = Settings.merge(global, kept).coreWrites()
                val changed = writes.filter { (path, value) -> inherited[path] != value }
                for (serial in listOf(title) + aliasesTo[title].orEmpty()) {
                    val recorded = CoreSettingOverrides.load(SettingsScope.Game, serial)
                    changed.forEach { (path, value) ->
                        if (path !in recorded) CoreSettingOverrides.record(SettingsScope.Game, serial, path, value)
                    }
                }
                if (kept.length() == 0) clearOverrides(title) else saveOverrides(title, kept)
                android.util.Log.i("ARMSX3-Config", "moved ${changed.size} core settings of '$title' to All Core")
            }
        }

        if (globalStock != global) {
            val writes = global.coreWrites()
            val stockWrites = globalStock.coreWrites()
            val recorded = CoreSettingOverrides.load(SettingsScope.Global, null)
            val changed = writes.filter { (path, value) -> stockWrites[path] != value }
            changed.forEach { (path, value) ->
                if (path !in recorded) CoreSettingOverrides.record(SettingsScope.Global, null, path, value)
            }
            saveGlobal(globalStock)
            android.util.Log.i("ARMSX3-Config", "moved ${changed.size} global core settings to All Core")
        }
        prefs.edit { putBoolean(KEY_CORE_FIELDS_TO_ALL_CORE, true) }
    }

    /** A game's [overrides] without the settings that are All Core Settings' alone now, and those as
     *  the edits they are there, as [moveCoreFieldsToAllCore] moves them. For an imported file. */
    fun splitGameCore(overrides: JSONObject): Pair<JSONObject, Map<String, String>> {
        val moved = movedJsonKeys()
        val own = overrides.keys().asSequence().filter { it in moved }.toList()
        if (own.isEmpty()) return overrides to emptyMap()
        val kept = JSONObject(overrides.toString()).apply { own.forEach { remove(it) } }
        val global = loadGlobal()
        val inherited = Settings.merge(global, kept).coreWrites()
        return kept to Settings.merge(global, overrides).coreWrites().filter { (path, value) -> inherited[path] != value }
    }

    /** [splitGameCore] for global settings. */
    fun splitGlobalCore(settings: Settings): Pair<Settings, Map<String, String>> {
        val stock = withCoreFieldsStock(settings)
        if (stock == settings) return settings to emptyMap()
        val stockWrites = stock.coreWrites()
        return stock to settings.coreWrites().filter { (path, value) -> stockWrites[path] != value }
    }

    /** Load the sparse per-game override blob, or null if there are none. */
    fun loadOverrides(serial: String): JSONObject? {
        val raw = MainActivityRuntime.prefs.getString(keyForGame(serial), null) ?: return null
        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            null
        }
    }

    fun saveOverrides(serial: String, overrides: JSONObject) {
        MainActivityRuntime.prefs.edit { putString(keyForGame(serial), overrides.toString()) }
        writeBackupMirror()
    }

    /**
     * Take the PPU and SPU decoder out of every title's own settings, so each one follows the
     * global choice again. For "Reset all settings", which otherwise keeps per-game settings.
     *
     * The decoders are the exception because a per-game interpreter looks like a broken emulator
     * rather than a setting: the game compiles nothing and crawls, while the global screen, the
     * one people check first, still says LLVM. A tester reset everything and still booted Killzone
     * 3 on the PPU interpreter, so a reset that leaves this in place is not the fix it is sold as.
     */
    fun forgetPerGameDecoders() {
        val prefs = MainActivityRuntime.prefs
        var changed = false
        for ((key, raw) in prefs.all) {
            if (!key.startsWith("config.game.") || raw !is String) continue
            val stored = runCatching { JSONObject(raw) }.getOrNull() ?: continue
            if (!stored.has("ps3PpuDecoder") && !stored.has("ps3SpuDecoder")) continue
            stored.remove("ps3PpuDecoder")
            stored.remove("ps3SpuDecoder")
            prefs.edit { if (stored.length() == 0) remove(key) else putString(key, stored.toString()) }
            changed = true
        }
        if (changed) writeBackupMirror()
    }

    /** How many titles pin a GPU driver of their own that is not the global one. */
    fun gamesWithOwnDriver(): Int {
        val globalId = loadGlobal().customDriverId
        return MainActivityRuntime.prefs.all.count { (key, raw) ->
            if (!key.startsWith("config.game.") || raw !is String) return@count false
            val stored = runCatching { JSONObject(raw) }.getOrNull() ?: return@count false
            stored.has("customDriverId") && stored.optString("customDriverId") != globalId
        }
    }

    /**
     * Take the GPU driver out of every title's own settings, so they all follow the global one.
     * A per-game driver wins silently: a tester on the system driver for one game picked Turnip
     * globally and that game kept crashing on the system driver, with nothing to say why.
     */
    fun forgetPerGameDrivers() {
        val prefs = MainActivityRuntime.prefs
        var changed = false
        for ((key, raw) in prefs.all) {
            if (!key.startsWith("config.game.") || raw !is String) continue
            val stored = runCatching { JSONObject(raw) }.getOrNull() ?: continue
            if (!stored.has("customDriverId")) continue
            stored.remove("customDriverId")
            prefs.edit { if (stored.length() == 0) remove(key) else putString(key, stored.toString()) }
            changed = true
        }
        if (changed) writeBackupMirror()
    }

    fun clearOverrides(serial: String) {
        MainActivityRuntime.prefs.edit { remove(keyForGame(serial)) }
        writeBackupMirror()
    }

    /**
     * Reset whichever curated fields in this tier hold any of the core nodes [paths] off the value
     * the tier would otherwise give them: taken out of the title's overrides in Game scope, so they
     * follow global again, or put back to stock in Global scope. Returns the keys it reset.
     *
     * For Forget on All Core Settings. A node can be held by two stores at once, a core edit
     * recorded on that screen and the curated field one of the normal screens writes, and Forget
     * only ever dropped the first. Web of Shadows had Accurate SPU Reservations off both ways:
     * Forget dropped the core edit, the re-push after it wrote the title's own false straight back,
     * and the switch stayed off.
     */
    fun resetFieldsWriting(scope: SettingsScope, serial: String?, paths: Collection<String>): Set<String> {
        val (base, changes) = tierLayers(scope, serial) ?: return emptySet()
        val keys = fieldsWriting(paths, base, changes)
        if (keys.isEmpty()) return emptySet()
        val title = serial?.trim().orEmpty()
        if (scope == SettingsScope.Game && title.isNotEmpty()) {
            keys.forEach { changes.remove(it) }
            if (changes.length() == 0) clearOverrides(title) else saveOverrides(title, changes)
        } else {
            val stockJson = base.toJson()
            val reset = JSONObject()
            keys.forEach { if (stockJson.has(it)) reset.put(it, stockJson.get(it)) }
            saveGlobal(Settings.merge(loadGlobal(), reset))
        }
        return keys
    }

    /**
     * The core nodes this tier's curated fields hold off the value the tier would otherwise give
     * them, i.e. the nodes [resetFieldsWriting] has something to reset for. All Core Settings
     * offers Reset on these, since a value set on a normal screen has no Forget of its own there.
     */
    fun nodesHeldBy(scope: SettingsScope, serial: String?): Set<String> {
        val (base, changes) = tierLayers(scope, serial) ?: return emptySet()
        if (changes.length() == 0) return emptySet()
        val baseline = base.coreWrites()
        return Settings.merge(base, changes).coreWrites().filter { (path, value) -> baseline[path] != value }.keys
    }

    /** A tier as the curated fields it changes and what they sit on: the title's overrides over
     *  global in Game scope, global's differences from stock over stock otherwise. */
    private fun tierLayers(scope: SettingsScope, serial: String?): Pair<Settings, JSONObject>? {
        val title = serial?.trim().orEmpty()
        if (scope == SettingsScope.Game && title.isNotEmpty()) {
            val overrides = loadOverrides(title) ?: return null
            return loadGlobal() to overrides
        }
        val stock = Settings()
        return stock to Settings.diff(stock, loadGlobal())
    }

    /**
     * The keys of [changes] that decide any of [paths] when layered over [base], found by running
     * the curated push dry ([Settings.coreWrites]) rather than from a field to node table.
     *
     * A key counts if taking it out moves the node, or if it alone moves the node off [base]'s
     * value. The second is for a key another one masks: two fields that write one node, the later
     * winning, show nothing when the masked one is taken out on its own, and leaving it in would
     * bring its value back the moment the other goes.
     */
    private fun fieldsWriting(paths: Collection<String>, base: Settings, changes: JSONObject): Set<String> {
        val keys = changes.keys().asSequence().toList()
        if (keys.isEmpty()) return emptySet()
        val baseline = base.coreWrites()
        val current = Settings.merge(base, changes).coreWrites()
        // Only the nodes this tier actually moves. Usually none, which costs two dry runs.
        val moved = paths.filter { current[it] != baseline[it] }
        if (moved.isEmpty()) return emptySet()
        return keys.filterTo(LinkedHashSet()) { key ->
            val without = Settings.merge(base, JSONObject(changes.toString()).apply { remove(key) }).coreWrites()
            val alone = Settings.merge(base, JSONObject().put(key, changes.get(key))).coreWrites()
            moved.any { without[it] != current[it] || alone[it] != baseline[it] }
        }
    }

    /**
     * Resolve effective Settings for a VM launch:
     *   per-game override (if present) ∘ global ∘ defaults.
     *
     * Pass null serial to skip the per-game tier (BIOS boots, anonymous
     * launches via Swap/Boot Disc when no GameInfo was carried through).
     */
    fun resolveForGame(serial: String?): Settings {
        val global = loadGlobal()
        if (serial == null) return global
        val overrides = loadOverrides(serial) ?: return global
        return Settings.merge(global, overrides)
    }

    /**
     * Single entry point for overlay tabs to persist a settings change.
     * Scope picks the storage tier; serial may be null (Global is the
     * only valid scope in that case).
     *
     * Game scope stores a SPARSE override: a field the user never touched for this title
     * is absent, so a later global tweak still reaches it. That inheritance is the point
     * and is unchanged.
     *
     * What IS new: an override is STICKY once it exists. The old rule — store exactly the
     * fields that differ from global right now — could not tell "the user set this for
     * this game, and it happens to match global" from "the user never touched it", so it
     * stored nothing in both cases. Set Cheats on for a game while global also had them
     * on, later turn global off, and the game silently lost its setting; that's the
     * reported "global overwrites per-game and vice versa". Now a field is pinned to the
     * game once it's overridden — by differing from global, by the user changing it here
     * ([previous]), or by already being pinned — and only [clearOverrides] unpins it.
     */
    fun save(scope: SettingsScope, serial: String?, updated: Settings, previous: Settings? = null) {
        if (scope == SettingsScope.Game && serial != null && previous != null) {
            // The caller says what it changed: store that, and keep the overrides already there.
            //
            // `updated` is the caller's whole copy of the settings, and the in-game menu takes its
            // copy when it opens. Anything changed in global Settings after that (UPnP, turned on
            // while Arkham Origins was running) still has its old value in the copy, so comparing
            // the copy with global, as below, stored that old value as the game's own, and it beat
            // global from then on. Only what this save changed belongs to the game.
            val overrides = loadOverrides(serial)?.let { JSONObject(it.toString()) } ?: JSONObject()
            val changed = Settings.diff(previous, updated)
            changed.keys().forEach { key -> overrides.put(key, changed.get(key)) }
            saveOverrides(serial, overrides)
        } else if (scope == SettingsScope.Game && serial != null) {
            val global = loadGlobal()
            val overrides = Settings.diff(global, updated)
            // Every field, so a pinned key can be given its CURRENT value even when that
            // value equals global's (the diff above necessarily omits it).
            val full = updated.toJson()
            val existing = loadOverrides(serial)
            val pinned = LinkedHashSet<String>()
            existing?.keys()?.forEach { pinned.add(it) }
            // What the user just changed, pinned even if it landed on global's value —
            // otherwise editing a field in Game scope could silently un-pin it.
            val changedNow = LinkedHashSet<String>()
            previous?.let { Settings.diff(it, updated).keys().forEach { k -> changedNow.add(k); pinned.add(k) } }
            pinned.forEach { key ->
                if (overrides.has(key))
                    return@forEach
                // ★ For a pinned key the caller did NOT touch in this save, keep the value ALREADY
                // STORED rather than re-pinning whatever `updated` happens to hold. Every screen
                // writes the whole Settings object, so `updated` can be a stale snapshot; the old
                // unconditional `full.get(key)` then wrote that stale value straight back over a
                // good override. That is how a per-game FPS cap of 30 came back as 0 and STAYED 0 —
                // the pin made the wrong value sticky, so it survived even after the writers were
                // fixed. Only trust `updated` for keys `previous` proves the caller just changed.
                //
                // When `previous` is absent the caller cannot tell us what it changed, so fall back
                // to the original behaviour rather than silently altering semantics for those paths.
                val trustUpdated = changedNow.contains(key) || previous == null
                when {
                    trustUpdated && full.has(key) -> overrides.put(key, full.get(key))
                    existing != null && existing.has(key) -> overrides.put(key, existing.get(key))
                    full.has(key) -> overrides.put(key, full.get(key))
                }
            }
            saveOverrides(serial, overrides)
        } else {
            saveGlobal(updated)
        }
    }

    // ---- Fresh-install + reused-data-folder recovery (#9) ----
    //
    // SharedPreferences (where config.global lives) are WIPED when the app is
    // uninstalled. People who can't update in place — different signing key between the
    // old-UI and new-UI builds — must uninstall+reinstall, then re-point setup at their
    // existing data folder to keep their games/BIOS/saves. That folder still holds their
    // old native config (PCSX2-Android.ini) + per-game gamesettings/*.ini, so the core
    // applies old settings while the new UI shows defaults and then clobbers them.
    //
    // Fix: mirror settings INTO the folder on every save, and on first run — when there
    // is NO config.global in prefs — restore from that mirror (lossless) or, failing that,
    // seed from the old PCSX2-Android.ini (best-effort). The `config.global == null` guard
    // means anyone ALREADY on the new UI is never touched: with settings present there is
    // nothing to recover, so this can only ADD when there are none, never overwrite.

    private fun backupFile(): File? {
        val root = MainActivityRuntime.currentInitDataRoot()?.takeIf { it.isNotBlank() } ?: return null
        return File(root, BACKUP_FILENAME)
    }

    /** The mirror to READ: the current name, or the ARMSX2-era one if that is all there is. */
    private fun backupFileForRead(): File? {
        val current = backupFile() ?: return null
        if (current.exists()) return current
        val legacy = File(current.parentFile, LEGACY_BACKUP_FILENAME)
        return if (legacy.exists()) legacy else current
    }

    /** Write the in-folder settings mirror (global + every per-game blob). Cheap; called
     *  on each save. Silently no-ops until the data root is known. */
    private fun writeBackupMirror() {
        val file = backupFile() ?: return
        runCatching {
            val root = JSONObject()
            MainActivityRuntime.prefs.getString(KEY_GLOBAL, null)?.let { root.put("global", JSONObject(it)) }
            val games = JSONObject()
            for ((k, v) in MainActivityRuntime.prefs.all) {
                if (k.startsWith("config.game.") && v is String) {
                    runCatching { games.put(k.removePrefix("config.game."), JSONObject(v)) }
                }
            }
            if (games.length() > 0) root.put("games", games)
            file.parentFile?.mkdirs()
            file.writeText(root.toString())
        }
    }

    /** One-time, guarded recovery for the fresh-install + reused-folder case. Call once at
     *  app init (after the data root is resolved). Ordered: (1) restore losslessly from the
     *  in-folder mirror a prior new-UI install left; (2) else seed config.global from the
     *  folder's PCSX2-Android.ini. NEVER runs when config.global already exists. */
    fun reconcileReusedFolder() {
        if (MainActivityRuntime.prefs.getBoolean(KEY_FOLDER_RECONCILE, false)) return
        MainActivityRuntime.prefs.edit { putBoolean(KEY_FOLDER_RECONCILE, true) }
        // Hard guard: an existing new-UI user (has config.global) is off-limits.
        if (MainActivityRuntime.prefs.getString(KEY_GLOBAL, null) != null) return

        // The restore below writes KEY_GLOBAL behind loadGlobal's back; drop any
        // default Settings() a pre-restore call may have pinned in the cache.
        cachedGlobal = null

        // (1) Lossless restore from the in-folder mirror (written by a prior new-UI install).
        // Reads the ARMSX2-era name too: for anyone upgrading it is the only copy there is.
        val mirror = backupFileForRead()
        if (mirror != null && mirror.exists() && mirror.length() > 0L) {
            val restored = runCatching {
                val root = JSONObject(mirror.readText())
                root.optJSONObject("global")?.let { g ->
                    MainActivityRuntime.prefs.edit { putString(KEY_GLOBAL, g.toString()) }
                }
                root.optJSONObject("games")?.let { games ->
                    val it = games.keys()
                    while (it.hasNext()) {
                        val serial = it.next()
                        games.optJSONObject(serial)?.let { g ->
                            MainActivityRuntime.prefs.edit { putString(keyForGame(serial), g.toString()) }
                        }
                    }
                }
                MainActivityRuntime.prefs.getString(KEY_GLOBAL, null) != null
            }.getOrDefault(false)
            if (restored) return
        }

        // The old native PCSX2-Android.ini seed is gone with the PS2 app: it is written by
        // that emulator under its own package, so nothing under com.armsx3 can ever have one.
    }

    /**
     * Delete every settings layer that lives OUTSIDE SharedPreferences. Part of the full app
     * reset, and it is not optional: prefs are only one of four stores, and clearing them alone
     * leaves the reset silently undone.
     *
     *  - the in-folder mirror ([BACKUP_FILENAME]): [reconcileReusedFolder] re-seeds prefs from
     *    it precisely BECAUSE config.global is missing, which is exactly the state a reset
     *    creates — so the next launch would restore everything just wiped.
     *  - the `gamesettings` directory of per-game INIs. The core reads those directly and they
     *    SHADOW the global tier, so leaving them behind means per-game tweaks survive a reset
     *    and then look like settings that "do nothing".
     *
     * Games, firmware, save data, save states and covers are untouched.
     */
    fun purgeAllSettingsFiles() {
        // Both names -- leaving the old one behind would silently re-seed the settings this
        // just deleted, the next time reconcileReusedFolder runs.
        runCatching { backupFile()?.delete() }
        runCatching {
            backupFile()?.parentFile?.let { File(it, LEGACY_BACKUP_FILENAME).delete() }
        }
        val root = MainActivityRuntime.currentInitDataRoot()?.takeIf { it.isNotBlank() } ?: return
        runCatching { File(root, "gamesettings").deleteRecursively() }
    }

    /** Minimal INI reader: "[Section]" + "Key = Value" -> map keyed "Section/Key". Comments
     *  (# / ;) and blank lines ignored. Section text is taken verbatim (it can itself contain
     *  slashes, e.g. "EmuCore/GS"), matching the (section,key) applyTo/readFromIni use. */
    private fun parseIni(text: String): Map<String, String> {
        val map = HashMap<String, String>()
        var section = ""
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue
            if (line.startsWith("[") && line.endsWith("]")) {
                section = line.substring(1, line.length - 1).trim()
                continue
            }
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val key = line.substring(0, eq).trim()
            val value = line.substring(eq + 1).trim()
            if (key.isNotEmpty()) map["$section/$key"] = value
        }
        return map
    }
}
