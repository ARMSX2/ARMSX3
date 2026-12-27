package com.armsx3

import android.content.Context
import android.util.Log
import java.io.File
import java.io.RandomAccessFile

/**
 * Installs the Namco System 357/369 arcade settings into the core's config folder
 * (`<data root>/config/`, which is RPCS3's $(EmulatorDir) on Android):
 *
 *  - `usio.yml`                         arcade I/O board buttons (players 3/4 = light guns)
 *  - `usio_RZST00000.yml`, `usio_TAIKOGRN0.yml`   those games' own I/O layouts
 *  - `custom_configs/config_<ID>.yml`   per-game USIO mode / Console PSID / precompilation / network
 *  - `dev_hdd1/caches/` .bin files      I/O board operator settings
 *
 * The USB keys are not in vfs.yml: the core plugs them in only when an arcade game boots
 * (Emulator::Init), so every other game keeps its own USB folders.
 *
 * Config files are refreshed whenever the pack version changes (the previous file is kept once
 * as `<name>.bak-before-arcade`). The `.bin` files hold settings the games write back (coin
 * options, gun calibration, ...), so they are only written when missing or on the first install.
 *
 * No USB key data ships with the app. `usb_keys/<ID>/` is filled from the player's own game
 * folders (`<ID>/DONGLE/`) when one is found, and a key folder can also be copied there by hand
 * (TTT2 Unlimited needs TTT2's key `TTT2A0000`, Gundam borrows one of the others).
 *
 * Arcade support ported from cAmSX3 by Psy3d (https://github.com/Psy3d/cAmSX3).
 */
object ArcadePack {
    private const val TAG = "ARMSX3-Arcade"
    private const val ASSET_ROOT = "arcade/config"
    private const val VERSION = "2026-12-05.1"
    private const val KEY_DIR = "usb_keys"
    private const val MARKER = ".arcade_pack_version"
    private const val SPARSE_BLOCK = 64 * 1024

    /** Games that read a USB key, in the order the core plugs them in (/dev_usb000 .. /dev_usb007). */
    val KEY_GAMES = listOf(
        "DE4D00000", "T6AR00000", "T6BR00000", "RZST00000",
        "SZAKB0000", "DBZBR0000", "TTT2A0000", "TAIKOGRN0",
    )

    fun install(context: Context, configDir: File) {
        configDir.mkdirs()
        try {
            val marker = File(configDir, MARKER)
            val installed = marker.takeIf(File::isFile)?.readText()?.trim()

            if (installed != VERSION) {
                val firstInstall = installed == null
                copyTree(context, ASSET_ROOT, configDir, firstInstall)
                marker.writeText(VERSION)
                Log.i(TAG, "Arcade pack $VERSION installed into ${configDir.absolutePath} (first=$firstInstall)")
                log(configDir, "Arcade pack $VERSION installed into ${configDir.absolutePath} (previous: ${installed ?: "none"})")
            } else {
                log(configDir, "App start - arcade pack $VERSION already installed in ${configDir.absolutePath}")
            }

            listOf("usio.yml", "usio_RZST00000.yml", "usio_TAIKOGRN0.yml", "custom_configs", "dev_hdd1/caches/usiobackup.bin")
                .forEach { name ->
                    log(configDir, "  $name: ${if (File(configDir, name).exists()) "present" else "MISSING"}")
                }

            ensureGameFolders(configDir)
            // A first copy of a big key image (Dark Escape's is 1.6 GB, nearly all zeros) takes a
            // while, so it runs beside app start rather than holding it up.
            Thread({ runCatching { collectUsbKeys(configDir) } }, "arcade-usb-keys").apply {
                isDaemon = true
                start()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Arcade pack install failed", t)
            log(configDir, "Arcade pack install FAILED: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * Give each game its own I/O board backup memory.
     *
     * `dev_hdd1/caches/usiobackup.bin` is the board's battery-backed memory, where the service-menu
     * settings live (coin options, Dark Escape's 3D switch, ...). All games share that one file,
     * and its header names the game that wrote it, so starting a different game re-formats it and
     * the previous game's settings are lost (and a game can report a board error).
     *
     * Before every boot: park the live file as `usiobackup/<last game>.bin`, then put this game's
     * own copy in place. A game with no copy yet gets its bundled default when there is one
     * (`assets/arcade/backups/<ID>.bin`: Dark Escape ships with 3D turned off), otherwise the live
     * file is left as it is and the game sets itself up as before.
     */
    fun prepareBoardBackup(context: Context, configDir: File, bootPath: String) {
        val id = ArcadeGames.idInPath(bootPath) ?: return
        runCatching {
            val caches = File(configDir, "dev_hdd1/caches").apply { mkdirs() }
            val live = File(caches, "usiobackup.bin")
            val store = File(caches, "usiobackup").apply { mkdirs() }
            val lastFile = File(store, "last_game.txt")
            val last = lastFile.takeIf(File::isFile)?.readText()?.trim()?.takeIf { ArcadeGames.isArcade(it) }
            if (last == id) return
            if (last != null && live.isFile) live.copyTo(File(store, "$last.bin"), overwrite = true)
            val own = File(store, "$id.bin")
            val source = when {
                own.isFile -> "its own copy".also { own.copyTo(live, overwrite = true) }
                else -> runCatching {
                    context.assets.open("arcade/backups/$id.bin").use { input ->
                        live.outputStream().use { input.copyTo(it) }
                    }
                    "the bundled default"
                }.getOrNull() ?: "the shared file (no copy yet)"
            }
            lastFile.writeText(id)
            log(configDir, "Board backup: $id uses $source (previous game: ${last ?: "unknown"})")
        }.onFailure { log(configDir, "Board backup swap FAILED for $id: ${it.message}") }
    }

    /** One line in the app log ([configDir] is where it happened; kept for the callers). */
    @Suppress("UNUSED_PARAMETER")
    fun log(configDir: File, message: String) {
        Log.i(TAG, message)
    }

    private fun copyTree(context: Context, assetPath: String, destination: File, firstInstall: Boolean) {
        val children = context.assets.list(assetPath).orEmpty()
        if (children.isNotEmpty()) {
            destination.mkdirs()
            children.forEach { child ->
                copyTree(context, "$assetPath/$child", File(destination, child), firstInstall)
            }
            return
        }

        val bytes = context.assets.open(assetPath).use { it.readBytes() }
        val isGameWrittenData = destination.extension.equals("bin", ignoreCase = true)

        if (destination.isFile) {
            if (isGameWrittenData && !firstInstall) return
            if (destination.readBytes().contentEquals(bytes)) return
            val backup = File(destination.parentFile, destination.name + ".bak-before-arcade")
            if (!backup.exists()) destination.copyTo(backup)
        }

        destination.parentFile?.mkdirs()
        destination.writeBytes(bytes)
    }

    /**
     * Fills `usb_keys/<ID>/` from the user's own game folder `<ID>/DONGLE/` when the key folder is
     * still empty, so a game never depends on another game being started first (TTT2 Unlimited uses
     * TTT2's key, Gundam borrows one). Key images are mostly zeros, so they are copied as sparse
     * files. A key folder that already has files is left alone (games write to their keys).
     */
    @Synchronized
    private fun collectUsbKeys(configDir: File) {
        val keyRoot = File(configDir, KEY_DIR)
        val gameRoot = File(configDir, "dev_hdd0/game")
        val ready = mutableListOf<String>()
        val missing = mutableListOf<String>()
        val library = libraryFolders

        KEY_GAMES.forEach { id ->
            val target = File(keyRoot, id)
            target.mkdirs()
            if (!hasFiles(target)) {
                // The installed copy, else the game's folder in the library (a ROM folder).
                val source = listOfNotNull(File(gameRoot, "$id/DONGLE"), library[id]?.let { File(it, "DONGLE") })
                    .firstOrNull { runCatching { hasFiles(it) }.getOrDefault(false) }
                if (source != null) {
                    runCatching { copySparseTree(source, target) }
                        .onSuccess { log(configDir, "  usb_keys/$id: copied from ${source.absolutePath}") }
                        .onFailure { log(configDir, "  usb_keys/$id: copy from ${source.absolutePath} FAILED: ${it.message}") }
                }
            }
            if (hasFiles(target)) ready += id else missing += id
        }

        log(
            configDir,
            "  usb_keys: ${ready.size}/${KEY_GAMES.size} key folders have data in ${keyRoot.absolutePath}" +
                (if (missing.isNotEmpty()) " (empty: ${missing.joinToString()}; a booted game's own DONGLE folder is used instead)" else ""),
        )
    }

    /** Arcade title ID to its game folder, from the last library scan. */
    @Volatile private var libraryFolders: Map<String, File> = emptyMap()

    /**
     * After every library scan: note where the arcade games are and fill any empty `usb_keys/<ID>/`
     * from their DONGLE folders, so a game that reads another game's key (TTT2 Unlimited, Gundam)
     * finds it wherever the games are kept. Off the main thread.
     */
    fun onLibraryLoaded(games: List<com.armsx2.GameInfo>) {
        val found = games.mapNotNull { g ->
            val id = ArcadeGames.id(g) ?: return@mapNotNull null
            gameFolder(g, id)?.let { id to it }
        }.toMap()
        if (found.isEmpty()) return
        libraryFolders = found
        val folders = games.mapNotNull { g -> ArcadeGames.id(g)?.let { id -> gameFolder(g, id)?.let { id to it } } }
        val configDir = File(com.armsx3.core.ARMSX3.rootDirectory, "config")
        Thread({
            folders.forEach { (id, folder) -> runCatching { makeEmptyFolders(id, folder) } }
            runCatching { collectUsbKeys(configDir) }
            // Which romset each game is from, and the saved card name for it if it was swapped.
            runCatching { Romset.read(games) }
            runCatching { PlayerName.refresh(com.armsx2.Pasx2Application.appContext, games) }
        }, "arcade-usb-keys").apply {
            isDaemon = true
            start()
        }
    }

    /** Folders the games ship empty. Copying tools often leave those out: Gundam then stops with a USB
     *  memory error, and Tekken 6 (romset 3.0) has part of its built-in key missing. */
    private val EMPTY_FOLDERS = mapOf(
        "EXVSFB000" to listOf("USRDIR/GEF/patch_21_02/USB", "USRDIR/GEF/MUCHA"),
        "T6AR00000" to (0..9).map { "USRDIR/K/$it" },
        "DBZBR0000" to listOf("USRDIR/SAVDIR"),
        "TAIKOGRN0" to listOf("USRDIR/install", "USRDIR/mucha/arcdir", "USRDIR/mucha/savedir"),
    )

    /** Makes the missing ones, where the folder they belong in is there. */
    internal fun makeEmptyFolders(id: String, game: File) {
        EMPTY_FOLDERS[id].orEmpty().map { File(game, it) }
            .filter { !it.exists() && it.parentFile?.isDirectory == true }
            .forEach { Log.i(TAG, "  $id: empty folder ${it.name} ${if (it.mkdir()) "was missing - created" else "MISSING (could not create)"}") }
    }

    /** The folder named [id] that [game]'s library entry is in or is. */
    internal fun gameFolder(game: com.armsx2.GameInfo, id: String): File? {
        val path = when (game.uri.scheme) {
            "file", null -> game.uri.path
            "content" -> com.armsx2.storage.ContentUri.sharedStoragePath(game.uri)
            else -> null
        } ?: return null
        return generateSequence(File(path)) { it.parentFile }.take(4)
            .firstOrNull { it.name.equals(id, ignoreCase = true) && it.isDirectory }
    }

    private fun hasFiles(dir: File): Boolean =
        dir.isDirectory && dir.walkTopDown().any { it.isFile }

    private fun copySparseTree(source: File, target: File) {
        source.walkTopDown().forEach { file ->
            val relative = file.relativeTo(source)
            val out = File(target, relative.path)
            if (file.isDirectory) {
                out.mkdirs()
            } else {
                copySparse(file, out)
            }
        }
    }

    /** Copies [source] to [target], skipping all-zero blocks so they stay holes on disk. */
    private fun copySparse(source: File, target: File) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, target.name + ".tmp")
        temp.delete()
        val buffer = ByteArray(SPARSE_BLOCK)
        source.inputStream().buffered(SPARSE_BLOCK).use { input ->
            RandomAccessFile(temp, "rw").use { out ->
                out.setLength(source.length())
                var offset = 0L
                while (true) {
                    var read = 0
                    while (read < buffer.size) {
                        val n = input.read(buffer, read, buffer.size - read)
                        if (n < 0) break
                        read += n
                    }
                    if (read == 0) break
                    if (buffer.anyNonZero(read)) {
                        out.seek(offset)
                        out.write(buffer, 0, read)
                    }
                    offset += read
                    if (read < buffer.size) break
                }
            }
        }
        target.delete()
        check(temp.renameTo(target)) { "could not write ${target.absolutePath}" }
    }

    private fun ByteArray.anyNonZero(length: Int): Boolean {
        for (i in 0 until length) if (this[i] != 0.toByte()) return true
        return false
    }

    /**
     * An empty `DONGLE` folder still counts as a plugged-in key, but file managers and USB copy
     * tools often skip empty folders. Recreate them for installed games, plus Gundam's USB
     * memory folder, and log what is installed.
     */
    private fun ensureGameFolders(configDir: File) {
        val gameRoot = File(configDir, "dev_hdd0/game")
        val installedGames = gameRoot.listFiles()?.filter { it.isDirectory }?.map { it.name }?.sorted().orEmpty()
        log(configDir, "  games in ${gameRoot.absolutePath}: ${installedGames.joinToString().ifEmpty { "(none)" }}")

        KEY_GAMES.forEach { id ->
            val game = File(gameRoot, id)
            // A cAm romset 3.0 game has its key inside and no DONGLE folder: none is made for it.
            if (game.isDirectory && Romset.of(id, game) != Romset.V3) {
                val dongle = File(game, "DONGLE")
                val existed = dongle.isDirectory
                dongle.mkdirs()
                val state = when {
                    existed -> "present"
                    dongle.isDirectory -> "was missing - created"
                    else -> "MISSING (could not create)"
                }
                val eboot = if (File(game, "USRDIR/EBOOT.BIN").isFile) "present" else "MISSING"
                log(configDir, "  $id: DONGLE $state, USRDIR/EBOOT.BIN $eboot")
            }
        }

        EMPTY_FOLDERS.keys.forEach { makeEmptyFolders(it, File(gameRoot, it)) }
    }
}
