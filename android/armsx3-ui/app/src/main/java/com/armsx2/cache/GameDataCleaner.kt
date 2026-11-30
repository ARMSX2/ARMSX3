package com.armsx2.cache

import android.content.Context
import com.armsx2.ControllerSkinStore
import com.armsx2.Ps3Sfo
import com.armsx2.config.ConfigDatabase
import com.armsx2.config.ConfigStore
import com.armsx2.config.CoreSettingOverrides
import com.armsx2.config.SettingsScope
import com.armsx2.i18n.I18n
import com.armsx2.input.ControllerMappings
import com.armsx2.input.PadRouter
import com.armsx2.ui.saves.savestateRoots
import com.armsx2.ui.touch.TouchControls
import java.io.File

/**
 * The three deletes on a game's Info tab: what the game installed to the PS3 hard drive, its
 * saves, and what ARMSX3 keeps for it.
 *
 * Asked for by a player with the same game in the library twice, a disc and an installed copy,
 * who had no way to remove the hard drive copy or the data it left behind short of a file
 * manager. Each delete runs in two steps, [plan] and then [delete], so the question can show
 * exactly what will go and how big it is before anything is touched. Both read the disk, so
 * callers run them off the main thread.
 */
internal object GameDataCleaner {
    enum class Kind { Install, Saves, Armsx3 }

    /** One line of the question: a folder, or for ARMSX3's data a kind of thing. */
    class Item(val label: String, val bytes: Long?)

    class Plan(
        val kind: Kind,
        val serial: String,
        val items: List<Item>,
        val bytes: Long,
        /** Install only: the hard drive copy is the game itself, so this uninstalls it. */
        val uninstallsGame: Boolean,
        /** Armsx3 only: the game has settings or controls of its own to forget. */
        val settings: Boolean,
        internal val paths: List<File>,
    ) {
        val isEmpty: Boolean get() = paths.isEmpty() && !settings
    }

    class Result(val freed: Long, val failed: Int)

    fun plan(context: Context, serial: String, kind: Kind): Plan = when (kind) {
        Kind.Install -> installPlan(serial)
        Kind.Saves -> savesPlan(serial)
        Kind.Armsx3 -> armsx3Plan(context, serial)
    }

    /** Delete what [plan] lists. Settings are left to [forgetSettings], which runs on the main thread. */
    fun delete(context: Context, plan: Plan): Result {
        var freed = 0L
        var failed = 0
        for (file in plan.paths) {
            val before = file.sizeOrLength()
            val gone = runCatching { if (file.isDirectory) file.deleteRecursively() else file.delete() }
                .getOrDefault(false)
            freed += before - if (file.exists()) file.sizeOrLength() else 0L
            if (!gone) failed++
        }
        // The compiled SPU objects are not under the title's cache folder: the core keeps them in
        // the app's private cache (see clearPrivateSpuObjects), and the folder delete above cannot
        // reach them. Left behind, the game's next boot would get its old SPU code straight back.
        if (plan.kind == Kind.Armsx3) {
            titleCacheDir(context, plan.serial)?.let { freed += clearPrivateSpuObjects(it).second }
        }
        return Result(freed, failed)
    }

    /**
     * Forget the settings and controls [serial] has of its own, so it follows the global ones
     * again: the per-game settings, All Core Settings edits, the database keys switched off in
     * game, and the pad, skin and touch layout chosen for it. Play time, the custom name, cover
     * and categories stay; they describe the library entry, not how the game runs.
     */
    fun forgetSettings(context: Context, serial: String) {
        ConfigStore.clearOverrides(serial)
        CoreSettingOverrides.clear(SettingsScope.Game, serial)
        ConfigDatabase.forgetTitle(serial)
        for (player in 0 until PadRouter.MAX_PADS) ControllerMappings.clearGameOverrides(serial, player)
        ControllerSkinStore.clearGameOverride(context, serial)
        TouchControls.forgetGame(serial)
    }

    private fun hasSettings(serial: String): Boolean =
        (ConfigStore.loadOverrides(serial)?.length() ?: 0) > 0 ||
            CoreSettingOverrides.load(SettingsScope.Game, serial).isNotEmpty() ||
            ConfigDatabase.ignoredFor(serial).isNotEmpty() ||
            (0 until PadRouter.MAX_PADS).any { ControllerMappings.hasGameOverrides(serial, it) } ||
            ControllerSkinStore.hasGameOverride(serial) ||
            TouchControls.hasGameSettings(serial)

    private fun installPlan(serial: String): Plan {
        val config = Ps3Sfo.storageRoot()?.let { File(it, "config") }
        val games = config?.let { File(it, "dev_hdd0/game") }
        val paths = buildList {
            games?.listFiles()?.filter { it.isDirectory && it.isFor(serial) }?.let(::addAll)
            // Add-ons and installed data in folders of their own, which only their PARAM.SFO ties
            // to this game. Licences stay: they are a few bytes and a reinstall needs them.
            Ps3Sfo.installedDlc(serial).filter { !it.isLicence }.forEach { add(it.file) }
            // RPCS3 escapes the "$" of $locks on the host, so the folder is "＄locks" on disk.
            for (locks in listOf("＄locks", "\$locks")) {
                games?.let { File(it, locks) }?.listFiles()?.filter { it.isFor(serial) }?.let(::addAll)
            }
            // What the game wrote to the system cache partition.
            config?.let { File(it, "dev_hdd1/caches") }?.listFiles()
                ?.filter { it.isDirectory && it.isFor(serial) }?.let(::addAll)
        }.distinctBy { it.absolutePath }
        val gameIsOnHdd = Ps3Sfo.installDir(serial) != null && !Ps3Sfo.installedIsUpdate(serial)
        return folderPlan(Kind.Install, serial, paths, config, uninstallsGame = gameIsOnHdd)
    }

    private fun savesPlan(serial: String): Plan {
        val home = Ps3Sfo.storageRoot()?.let { File(it, "config/dev_hdd0/home") }
        // A game's save folders are named by its title id with a suffix of the game's choosing
        // (BLUS30443-SAVE00, BLUS30443AUTO), in every user's savedata folder.
        val paths = home?.listFiles()
            ?.filter { it.isDirectory }
            ?.flatMap { user ->
                File(user, "savedata").listFiles()
                    ?.filter { it.isDirectory && it.name.startsWith(serial, ignoreCase = true) }
                    .orEmpty()
            }
            .orEmpty()
            .sortedBy { it.name.lowercase() }
        return folderPlan(Kind.Saves, serial, paths, null, uninstallsGame = false, nameOnly = true)
    }

    private fun armsx3Plan(context: Context, serial: String): Plan {
        val items = mutableListOf<Item>()
        val paths = mutableListOf<File>()
        var total = 0L

        // Compiled PPU and SPU code and the shader cache all sit under the title's cache folder.
        val cache = titleCacheDir(context, serial)
        val cacheBytes = (cache?.takeIf { it.isDirectory }?.sizeRecursive() ?: 0L) +
            (cache?.let { privateSpuObjBytes(it) } ?: 0L)
        if (cache != null && (cache.isDirectory || cacheBytes > 0)) {
            if (cache.isDirectory) paths += cache
            items += Item(I18n.get("info.delete.caches"), cacheBytes)
            total += cacheBytes
        }

        // Rolling and numbered save states: savestates/<TITLE>/ and its armsx3_slots/.
        val states = savestateRoots(context).flatMap { root ->
            root.listFiles()?.filter { it.isDirectory && it.name.equals(serial, ignoreCase = true) }.orEmpty()
        }
        if (states.isNotEmpty()) {
            val stateBytes = states.sumOf { it.sizeRecursive() }
            paths += states
            items += Item(I18n.get("info.delete.states"), stateBytes)
            total += stateBytes
        }

        val settings = hasSettings(serial)
        if (settings) items += Item(I18n.get("info.delete.settings"), null)

        return Plan(Kind.Armsx3, serial, items, total, uninstallsGame = false, settings = settings, paths = paths)
    }

    private fun folderPlan(
        kind: Kind,
        serial: String,
        paths: List<File>,
        labelRoot: File?,
        uninstallsGame: Boolean,
        nameOnly: Boolean = false,
    ): Plan {
        val sized = paths.map { it to it.sizeOrLength() }
        val items = sized.map { (file, bytes) ->
            val label = if (nameOnly || labelRoot == null) file.name
            else runCatching { file.relativeTo(labelRoot).path }.getOrDefault(file.name)
            Item(label, bytes)
        }
        return Plan(kind, serial, items, sized.sumOf { it.second }, uninstallsGame, settings = false, paths = paths)
    }

    /** RPCS3's rule for a title's folders (rpcs3::utils::get_dir_list): its title id, alone or
     *  followed by an underscore, as in BCES01118_BCES01118. */
    private fun File.isFor(serial: String): Boolean =
        name.equals(serial, ignoreCase = true) || name.startsWith(serial + "_", ignoreCase = true)

    private fun File.sizeOrLength(): Long = if (isDirectory) sizeRecursive() else length()
}
