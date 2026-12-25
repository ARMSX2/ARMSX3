package com.armsx2

import android.content.Context
import android.net.Uri
import androidx.core.content.edit
import com.armsx2.config.ConfigDatabase
import com.armsx2.config.ConfigStore
import com.armsx2.config.CoreSettingOverrides
import com.armsx2.config.GameSettingsTransfer
import com.armsx2.config.GameSettingsTransfer.PatchSwitch
import com.armsx2.config.Settings
import com.armsx2.config.SettingsScope
import com.armsx2.data.library.GameLibraryRepository
import com.armsx2.input.ControllerMappings
import com.armsx2.runtime.MainActivityRuntime
import com.armsx2.ui.InGameOverlay
import java.io.OutputStream

/** [GameSettingsTransfer] on this install: what the stores hold, and an import put into them. */
object GameSettingsFiles {
    /** Why a file gives nothing to import, as the string that says so. */
    enum class Problem(val messageKey: String) {
        NOTHING("app.gameSettings.empty"),
        ONE_GAME("app.gameSettings.single"),
        NO_MATCH("info.importSettings.noMatch"),
    }

    class Reading(val plan: GameSettingsTransfer.Plan?, val problem: Problem?)

    private val TITLE_ID = Regex("[A-Z]{4}-?[0-9]{5}")

    fun suggestedName(): String = "ARMSX3-game-settings-${BuildConfig.VERSION_NAME}.json"

    /**
     * Blocking. Writes every game's set to [out] with the global settings, or the set of [only] by
     * itself. Returns how many games it wrote; 0 writes nothing.
     */
    fun export(context: Context, only: String? = null, out: () -> OutputStream?): Int {
        val stored = GameSettingsTransfer.gather(MainActivityRuntime.prefs.all)
        val titles = libraryTitles(context)
        val keys = if (only != null) setOf(only) else stored.games.keys + titles.keys
        val games = buildMap {
            for (key in keys) {
                val stores = stored.games[ConfigStore.effectiveKey(key) ?: key] ?: stored.games[key]
                val patches = patches(key)
                if (stores == null && patches.isNullOrEmpty() && only == null) continue
                // One game's file says all of it, so an import of it also clears what this game has not.
                val set = stores ?: GameSettingsTransfer.GameSet(
                    settings = org.json.JSONObject(), core = emptyMap(), databaseOff = emptySet(), controls = emptyMap(), touch = emptyMap(),
                )
                put(key, set.copy(title = titles[key], patches = patches))
            }
        }
        if (games.isEmpty()) return 0
        val file = GameSettingsTransfer.write(
            GameSettingsTransfer.Contents(BuildConfig.VERSION_NAME, games, stored.global.takeIf { only == null }),
        )
        (out() ?: error("could not open the file")).use { it.write(file.toString(1).toByteArray(Charsets.UTF_8)) }
        return games.size
    }

    /** The patches the player chose in [key]: those on that the app does not turn on itself, those of
     *  its own that are off, and, once there is any such choice, its own that are on. Null when the
     *  list has none for the game. */
    private fun patches(key: String): List<PatchSwitch>? {
        if (!TITLE_ID.matches(key)) return null
        val bundled = Ps3PatchRepo.bundledFor(key)
        // The name on an arcade card is a patch made for this install's player.
        val list = Ps3PatchRepo.list(key).filter { it.name != com.armsx3.PlayerName.PATCH_NAME }
        if (list.isEmpty()) return null
        val own = { p: Ps3PatchRepo.Patch -> (p.hash to p.name) in bundled }
        if (list.all { it.enabled == own(it) }) return emptyList()
        return list.filter { it.enabled || own(it) }.map { PatchSwitch(it.hash, it.name, it.enabled) }
    }

    /** Blocking. Reads [uri] and works out what importing it would store. */
    fun read(context: Context, uri: Uri, only: String? = null): Reading {
        val contents = context.contentResolver.openInputStream(uri)?.use { GameSettingsTransfer.read(it) }
            ?: return Reading(null, Problem.NOTHING)
        if (only == null && "" in contents.games) return Reading(null, Problem.ONE_GAME)
        val titles = libraryTitles(context)
        val drivers = runCatching { CustomDriver.listInstalled(context).map { it.id }.toSet() }.getOrDefault(emptySet())
        val core = CoreSettingOverrides.knownPaths()
        val plan = GameSettingsTransfer.plan(
            contents,
            GameSettingsTransfer.Here(
                titleOf = { titles[it] },
                driverInstalled = { it in drivers },
                coreHas = { path -> if (core.isEmpty()) null else path in core },
                patchesOf = { key -> Ps3PatchRepo.list(key).map { it.hash to it.name }.toSet() },
            ),
            only,
        )
        if (only != null && plan.games.isEmpty()) return Reading(null, Problem.NO_MATCH)
        if (plan.games.isEmpty() && plan.global == null) return Reading(null, Problem.NOTHING)
        return Reading(plan, null)
    }

    /** Blocking, with no game loaded. Stores [plan]'s games, and its global settings laid over the
     *  ones in use when [withGlobal]: a global setting the file does not have keeps its value. */
    fun apply(plan: GameSettingsTransfer.Plan, withGlobal: Boolean) {
        plan.global?.takeIf { withGlobal }?.set?.let { global ->
            val merged = ConfigStore.loadGlobal().toJson()
            global.settings?.let { s -> for (key in s.keys()) merged.put(key, s.get(key)) }
            val (kept, moved) = ConfigStore.splitGlobalCore(Settings.fromJson(merged))
            ConfigStore.saveGlobal(kept)
            CoreSettingOverrides.replace(
                SettingsScope.Global, null,
                CoreSettingOverrides.load(SettingsScope.Global, null) + moved + global.core.orEmpty(),
            )
        }
        for (entry in plan.games) store(entry.key ?: continue, entry.set)
        ControllerMappings.onStoredElsewhere()
    }

    private fun store(key: String, set: GameSettingsTransfer.GameSet) {
        // A file from before some settings moved to All Core Settings holds them among the others.
        val (settings, moved) = set.settings?.let(ConfigStore::splitGameCore) ?: (null to emptyMap())
        if (settings != null) {
            if (settings.length() == 0) ConfigStore.clearOverrides(key) else ConfigStore.saveOverrides(key, settings)
        }
        val core = set.core?.let { moved + it }
            ?: moved.takeIf { it.isNotEmpty() }?.let { CoreSettingOverrides.load(SettingsScope.Game, key) + it }
        if (core != null) CoreSettingOverrides.replace(SettingsScope.Game, key, core)
        set.databaseOff?.let { ConfigDatabase.replaceIgnored(key, it) }

        MainActivityRuntime.prefs.edit {
            set.controls?.let { controls ->
                val prefix = "game.$key."
                MainActivityRuntime.prefs.all.keys
                    .filter { it.startsWith(prefix) && GameSettingsTransfer.controlType(it.removePrefix(prefix)) != null }
                    .forEach { remove(it) }
                for ((name, value) in controls) when (value) {
                    is Int -> putInt(prefix + name, value)
                    is Float -> putFloat(prefix + name, value)
                    is Boolean -> putBoolean(prefix + name, value)
                    is String -> putString(prefix + name, value)
                }
            }
            set.touch?.let { touch ->
                val base = "touch.layout.game.$key"
                remove(base).remove("$base.portrait").remove("touch.active.game.$key")
                touch[GameSettingsTransfer.LANDSCAPE]?.let { putString(base, it.toString()) }
                touch[GameSettingsTransfer.PORTRAIT]?.let { putString("$base.portrait", it.toString()) }
            }
        }

        set.patches?.let { wanted ->
            val bundled = Ps3PatchRepo.bundledFor(key)
            val switches = wanted.associate { (it.hash to it.name) to it.on }
            for (p in Ps3PatchRepo.list(key)) {
                if (p.name == com.armsx3.PlayerName.PATCH_NAME) continue
                val id = p.hash to p.name
                // One the file does not name is as the app sets it.
                val on = switches[id] ?: (id in bundled)
                if (p.enabled != on) Ps3PatchRepo.setEnabled(p, key, on)
            }
        }
    }

    /** The settings screens edit a copy of what is stored and save it back whole, so the copy is read
     *  again after an import. Main thread. */
    fun refreshShownSettings() {
        InGameOverlay.settingsState.value =
            if (InGameOverlay.settingsScope.value == SettingsScope.Global) ConfigStore.loadGlobal()
            else ConfigStore.resolveForGame(InGameOverlay.currentSerial.value)
    }

    /** The library's games by the key their settings are stored under. */
    private fun libraryTitles(context: Context): Map<String, String> = runCatching {
        val english = EnglishTitles.enabled.value
        GameLibraryRepository(context).loadCached().games
            .mapNotNull { g -> g.settingsKey?.let { it to g.displayTitle(english) } }
            .toMap()
    }.getOrDefault(emptyMap())
}
