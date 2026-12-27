package com.armsx3

import android.content.Context
import android.net.Uri
import com.armsx2.GameInfo
import com.armsx2.i18n.I18n
import java.io.File
import java.security.MessageDigest
import java.text.Normalizer
import org.json.JSONArray
import org.json.JSONObject

/**
 * The name on the built-in IC card of Dragon Ball Zenkai Battle Royale and Gundam Extreme Vs. Full
 * Boost. The game files are never written: the name becomes a patch that the core applies in
 * memory when the game loads.
 *
 * The name sits inside the card-server build of the game file (DBZ USRDIR/26.01/game.self, Gundam
 * USRDIR/GEF/patch_21_02/GAME.SELF). A different name length moves the data after it, and the
 * sizes and offsets that point past it. `assets/arcade/card_names.json` says, for every name
 * length, how to rebuild that region from the player's own file: which bytes move where, which
 * numbers change by how much, where the name copies go and the CRC-32C fixups. It holds no game
 * data; tools/arcade/make_card_name_recipes.py makes it and checks every length byte for byte.
 *
 * Saving rebuilds the region in memory, takes the bytes that differ from the shipped file, maps
 * them to addresses, and writes them as a `byte` patch ("Card name", keyed by the PPU hash) into
 * filesDir/card_names/<ID>.yml. The cAm romsets 2.0 and 3.0 hold different builds of both game
 * files, so each has its own recipe, picked by the file's MD5, and its own patch file (3.0:
 * <ID>-3.0.yml). Ps3PatchRepo.ensureBundledPatches puts those beside the bundled
 * patches in patches/armsx3_patch.yml and switches them on. PLAYER (the shipped name) is no patch.
 *
 * The card name editor comes from cAmSX3 by Psy3d (https://github.com/Psy3d/cAmSX3), whose recipe
 * carried the game's bytes; ARMSX3 rebuilds them from the player's file instead.
 */
object PlayerName {
    private const val ASSET = "arcade/card_names.json"
    const val DEFAULT = "PLAYER"
    const val PATCH_NAME = "Card name"
    private const val PREFS = "arcade_card_names"
    private const val DIR = "card_names"

    private class Layout(val ops: List<IntArray>, val names: IntArray, val crcs: List<IntArray>)
    private class Recipe(
        val romset: String,
        val file: String, val size: Long, val md5: String, val ppuHash: String,
        val fullwidth: Boolean, val runs: List<IntArray>, val layouts: Map<Int, Layout>,
        /** LOAD segments: file offset, size, address. */
        val segs: List<LongArray>,
    )

    @Volatile private var recipes: Map<String, List<Recipe>>? = null

    private fun ints(a: JSONArray) = IntArray(a.length()) { a.getInt(it) }

    /** Each game's recipes, one per romset. */
    private fun load(context: Context): Map<String, List<Recipe>> = recipes ?: synchronized(this) {
        recipes ?: run {
            val root = JSONObject(context.assets.open(ASSET).use { it.readBytes().decodeToString() })
            val games = root.getJSONObject("games")
            games.keys().asSequence().associateWith { id -> games.getJSONArray(id).let { sets -> (0 until sets.length()).map { n ->
                val g = sets.getJSONObject(n)
                val runsJ = g.getJSONArray("runs")
                val laysJ = g.getJSONObject("layouts")
                val layouts = laysJ.keys().asSequence().associate { k ->
                    val l = laysJ.getJSONObject(k)
                    val ops = l.getJSONArray("ops")
                    val cr = l.getJSONArray("crc32c")
                    k.toInt() to Layout(
                        ops = (0 until ops.length()).map { ints(ops.getJSONArray(it)) },
                        names = ints(l.getJSONArray("names")),
                        crcs = (0 until cr.length()).map { ints(cr.getJSONArray(it)) },
                    )
                }
                val segsJ = g.getJSONArray("segs")
                val segs = (0 until segsJ.length()).map { i ->
                    val s = segsJ.getJSONArray(i); longArrayOf(s.getLong(0), s.getLong(1), s.getLong(2))
                }
                Recipe(
                    g.getString("romset"), g.getString("file"), g.getLong("size"), g.getString("md5"), g.getString("ppuHash"),
                    g.getBoolean("fullwidth"), (0 until runsJ.length()).map { ints(runsJ.getJSONArray(it)) },
                    layouts, segs,
                )
            } } }.also { recipes = it }
        }
    }

    /** The title the patch is filed under (the patch list shows it). */
    private val TITLES = mapOf(
        "DBZBR0000" to "Dragon Ball Zenkai Battle Royale",
        "EXVSFB000" to "Mobile Suit Gundam Extreme Vs. Full Boost",
    )

    /** DBZ and Gundam: the two games with the built-in card. */
    fun supports(id: String?): Boolean = id != null && id.uppercase() in TITLES

    /** Longest name, for the text field. */
    fun maxChars(id: String): Int = if (id.equals("DBZBR0000", true)) 8 else 16

    fun rules(id: String): String =
        I18n.get(if (id.equals("DBZBR0000", true)) "arcade.cardName.rules.dbz" else "arcade.cardName.rules.gundam")

    sealed class Status {
        data class Ready(val name: String) : Status()
        data class Unavailable(val why: String) : Status()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The name the player chose (PLAYER until they choose one). */
    fun savedName(context: Context, id: String): String =
        prefs(context).getString(id.uppercase(), null) ?: DEFAULT

    // --- where the game file is ---

    private fun gameDirs(game: GameInfo): List<File> = buildList {
        val uri: Uri = game.uri
        when (uri.scheme) {
            "file", null -> uri.path?.let { add(File(it)) }
            "content" -> com.armsx2.storage.ContentUri.sharedStoragePath(uri)?.let { add(File(it)) }
        }
        val id = ArcadeGames.id(game)
        if (id != null) runCatching { com.armsx2.Ps3Sfo.installDir(id) }.getOrNull()?.let { add(it) }
    }.flatMap { dir ->
        // The library entry can be the game folder, its USRDIR or the EBOOT.BIN in it.
        generateSequence(dir) { it.parentFile }.take(3).toList()
    }.distinctBy { it.absolutePath }

    private fun target(game: GameInfo, r: Recipe): File? =
        gameDirs(game).map { File(it, r.file) }.firstOrNull { it.isFile }

    private fun md5(data: ByteArray) =
        MessageDigest.getInstance("MD5").digest(data).joinToString("") { "%02x".format(it) }

    /** The game file's bytes and the recipe for exactly that file, or an error for the player. */
    private fun shipped(sets: List<Recipe>, game: GameInfo): Pair<Recipe, ByteArray> {
        val f = sets.firstNotNullOfOrNull { target(game, it) }
            ?: error(I18n.get("arcade.cardName.noFile").format(sets.first().file))
        if (sets.any { it.size == f.length() }) {
            val data = f.readBytes()
            val sum = md5(data)
            sets.firstOrNull { it.md5 == sum }?.let { return it to data }
        }
        error(I18n.get("arcade.cardName.changed").format(f.name, sets.first().file))
    }

    /** The card name, or why it can't be set. Reads the whole file (~16 MB): call off the main thread. */
    fun inspect(context: Context, game: GameInfo): Status {
        val id = ArcadeGames.id(game)?.takeIf(::supports) ?: return Status.Unavailable(I18n.get("arcade.cardName.notCard"))
        val sets = load(context)[id] ?: return Status.Unavailable(I18n.get("arcade.cardName.notCard"))
        runCatching { shipped(sets, game) }.onFailure { return Status.Unavailable(it.message ?: id) }
        return Status.Ready(savedName(context, id))
    }

    // --- names ---

    /** DBZ shows full-width letters; editing uses the plain ones. */
    private fun display(r: Recipe, stored: String): String =
        if (!r.fullwidth) stored
        else stored.map { c ->
            when (c.code) {
                0x3000 -> ' '
                in 0xFF01..0xFF5E -> (c.code - 0xFEE0).toChar()
                else -> c
            }
        }.joinToString("")

    private fun badChar(c: Char): Boolean {
        val t = Character.getType(c).toByte()
        return c.isSurrogate() || c.code < 0x20 || c.code == 0x7f ||
            t == Character.CONTROL || t == Character.FORMAT || t == Character.PRIVATE_USE ||
            t == Character.UNASSIGNED || t == Character.SURROGATE
    }

    /** The bytes that go into the game, or an error for the player. */
    private fun encode(r: Recipe, input: String): Result<ByteArray> {
        fun fail(key: String, vararg args: Any) = Result.failure<ByteArray>(IllegalArgumentException(I18n.get(key).format(*args)))
        val s = Normalizer.normalize(input.trim(), Normalizer.Form.NFC)
        if (s.isEmpty()) return fail("arcade.cardName.empty")
        // Named whole: an emoji is two chars, and half of one would show as "?".
        s.indexOfFirst(::badChar).takeIf { it >= 0 }?.let { return fail("arcade.cardName.badChar", String(Character.toChars(s.codePointAt(it)))) }
        val out = if (r.fullwidth) {
            // DBZ needs full-width forms: plain letters make it say the player name is not set.
            val fw = s.map { c ->
                when {
                    c == ' ' -> '　'
                    c.code in 0x21..0x7e -> (c.code + 0xFEE0).toChar()
                    else -> c
                }
            }.joinToString("")
            if (fw.length > 8) return fail("arcade.cardName.tooLong.dbz")
            if (fw.any { it.code < 0x800 }) return fail("arcade.cardName.noAccents")
            fw
        } else {
            val width = s.sumOf { c -> if (c.code < 0x80 || c.code in 0xFF61..0xFF9F) 1 else 2 }
            if (width > 16) return fail("arcade.cardName.tooLong.gundam")
            s
        }
        val b = out.encodeToByteArray()
        if (b.size !in r.layouts) return fail("arcade.cardName.noFit")
        return Result.success(b)
    }

    // --- the patch ---

    /** Where file offset [o] is in memory, or null. Memory runs to the next 64 KiB past a segment
     *  (ppu_module::get_ptr), so DBZ's longest names, which grow the text segment by 4, still fit. */
    private fun address(r: Recipe, o: Long): Long? {
        for (s in r.segs) if (o >= s[0] && o < s[0] + s[1]) return s[2] + o - s[0]
        for (s in r.segs) {
            val end = (s[2] + s[1] + 0xffff) and 0xffff.inv().toLong()
            if (o >= s[0] + s[1] && o < s[0] + s[1] + 0x10 && s[2] + o - s[0] < end) return s[2] + o - s[0]
        }
        return null
    }

    /** The file as it is with [name] on the card, built in memory from the shipped [data]. */
    private fun build(lay: Layout, data: ByteArray, name: ByteArray): ByteArray {
        val out = data.copyOf()
        for (op in lay.ops) {
            if (op.size == 3) {
                // [dst, src, len]: data that moved with the name
                System.arraycopy(data, op[1], out, op[0], op[2])
            } else {
                // [dst, src, n, delta]: an n-byte big-endian number that moved and changed by delta
                val (dst, src, n, delta) = op
                var v = 0L
                for (k in 0 until n) v = (v shl 8) or (data[src + k].toLong() and 0xff)
                v += delta
                for (k in n - 1 downTo 0) { out[dst + k] = v.toByte(); v = v shr 8 }
            }
        }
        for (o in lay.names) name.copyInto(out, o)
        for (c in lay.crcs) {
            // [crc offset, data start, stored length, frame length]: frames are stored without their zero tail.
            val v = Crc32c.of(out, c[1], c[2], zeroTail = c[3] - c[2])
            out[c[0]] = (v ushr 24).toByte(); out[c[0] + 1] = (v ushr 16).toByte()
            out[c[0] + 2] = (v ushr 8).toByte(); out[c[0] + 3] = v.toByte()
        }
        return out
    }

    private fun patchFile(context: Context, id: String, romset: String) =
        File(File(context.filesDir, DIR), if (romset == Romset.V2) "$id.yml" else "$id-$romset.yml")

    private val ROMSETS = listOf(Romset.V2, Romset.V3)

    /**
     * The names as patches, for armsx3_patch.yml: every saved name's YAML, or "" when every card
     * says PLAYER. Also the patches to switch on.
     */
    fun patches(context: Context): Pair<String, List<Triple<String, String, String>>> {
        val yaml = StringBuilder()
        val enable = mutableListOf<Triple<String, String, String>>()
        val r = runCatching { load(context) }.getOrNull() ?: return "" to emptyList()
        for (id in TITLES.keys) {
            if (savedName(context, id) == DEFAULT) continue
            for (set in r[id].orEmpty()) {
                val f = patchFile(context, id, set.romset)
                val text = (if (f.isFile) runCatching { f.readText() }.getOrNull() else null) ?: continue
                // Gundam has two programs in each romset (the second leaves TEST properly) but one patch file
                if ("${set.ppuHash}:" !in text) continue
                yaml.append('\n').append(text)
                enable += Triple(set.ppuHash, id, PATCH_NAME)
            }
        }
        return yaml.toString() to enable
    }

    /** Changes each time a name is saved, so the patch file is rewritten only when it has to be. */
    fun signature(context: Context): String =
        TITLES.keys.joinToString("|") { id ->
            "$id=${savedName(context, id)}:" + ROMSETS.joinToString(":") { set ->
                val f = patchFile(context, id, set)
                "${if (f.isFile) f.length() else -1}"
            }
        }

    /**
     * Makes the saved name's patch for [games] whose romset has none yet: the player swapped the
     * game folder from one romset to the other, or has both. Off the main thread.
     */
    fun refresh(context: Context, games: List<GameInfo>) {
        for (game in games) {
            val id = ArcadeGames.id(game)?.takeIf(::supports) ?: continue
            val romset = Romset.labels[game.uri.toString()] ?: continue
            val name = savedName(context, id)
            if (name == DEFAULT) continue
            val patch = patchFile(context, id, romset)
            // Two programs in one romset (Gundam): the patch must be for the one that is there now
            val sets = load(context)[id].orEmpty().filter { it.romset == romset }
            val fits = patch.isFile && (sets.size < 2 || runCatching { "${shipped(sets, game).first.ppuHash}:" in patch.readText() }.getOrDefault(true))
            if (!fits) save(context, game, name, keepOthers = true)
        }
    }

    /**
     * Sets [newName] as [game]'s card name. Off the main thread. The game file is only read.
     * Returns the name as it will show, or the error.
     */
    fun write(context: Context, game: GameInfo, newName: String): Result<String> = save(context, game, newName, keepOthers = false)

    /** [keepOthers]: the other romset's patch already has this name. */
    @Synchronized
    private fun save(context: Context, game: GameInfo, newName: String, keepOthers: Boolean): Result<String> = runCatching {
        val id = ArcadeGames.id(game)?.takeIf(::supports) ?: error(I18n.get("arcade.cardName.notCard"))
        val (r, data) = shipped(load(context)[id] ?: error(I18n.get("arcade.cardName.notCard")), game)
        val nb = encode(r, newName).getOrThrow()
        val out = build(r.layouts.getValue(nb.size), data, nb)

        // Bytes that differ from the shipped file, at their addresses. Below the first segment is
        // the SELF/ELF header (segment sizes): the core keeps the shipped sizes, which is fine.
        val lines = StringBuilder()
        var count = 0
        for (run in r.runs) for (o in run[0] until run[1]) {
            if (out[o] == data[o]) continue
            val a = address(r, o.toLong()) ?: continue
            lines.append("      - [ byte, 0x%08x, 0x%02x ]\n".format(a, out[o].toInt() and 0xff))
            count++
        }

        val shown = display(r, nb.decodeToString())
        val pf = patchFile(context, id, r.romset)
        if (!keepOthers) for (set in ROMSETS) if (set != r.romset) patchFile(context, id, set).delete()
        if (count == 0) {
            pf.delete()
        } else {
            pf.parentFile?.mkdirs()
            val yaml = buildString {
                append("# Card name for $id ($count bytes). Made by the app; the game file is not changed.\n")
                append("${r.ppuHash}:\n")
                append("  $PATCH_NAME:\n")
                append("    Games:\n")
                append("      \"${TITLES.getValue(id)}\":\n")
                append("        $id: [ All ]\n")
                append("    Author: \"ARMSX3\"\n")
                append("    Notes: \"The name on the built-in card. Set it in the game's Arcade settings.\"\n")
                append("    Patch Version: 1.0\n")
                append("    Patch:\n")
                append(lines)
            }
            val tmp = File(pf.path + ".tmp")
            tmp.writeText(yaml)
            if (!tmp.renameTo(pf)) { pf.delete(); check(tmp.renameTo(pf)) { I18n.get("arcade.cardName.saveFailed") } }
        }
        prefs(context).edit().putString(id, if (count == 0) DEFAULT else shown).commit()
        // Into patches/ now if the core is up; boot does it anyway.
        runCatching { com.armsx2.Ps3PatchRepo.ensureBundledPatches(context) }
        if (count == 0) DEFAULT else shown
    }
}

/**
 * CRC-32C (Castagnoli), the same value java.util.zip.CRC32C gives. That class is Android 14+ only,
 * and the card name has to work on every Android ARMSX3 installs on.
 */
internal object Crc32c {
    private val table = IntArray(256) { n ->
        var c = n
        repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0x82F63B78.toInt() else c ushr 1 }
        c
    }

    /** CRC of [len] bytes of [data] from [off], followed by [zeroTail] zero bytes. */
    fun of(data: ByteArray, off: Int, len: Int, zeroTail: Int = 0): Long {
        var c = -1
        for (i in off until off + len) c = table[(c xor data[i].toInt()) and 0xff] xor (c ushr 8)
        repeat(zeroTail) { c = table[c and 0xff] xor (c ushr 8) }
        return (c.inv().toLong()) and 0xffffffffL
    }
}
