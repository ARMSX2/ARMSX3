package com.armsx2.config

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Element

/**
 * Everything the games have of their own in one file, to carry it into another install.
 *
 * ARMSX3 keeps a game's choices in several places, and each is a part of its set here:
 *  - settings: the sparse overrides of the normal settings screens ([ConfigStore]);
 *  - core: the All Core Settings edits ([CoreSettingOverrides]), by path;
 *  - databaseOff: the RPCS3 config database's settings switched off for the game ([ConfigDatabase]);
 *  - controls: the pad mapping, sticks and gyro set for the game (ControllerMappings);
 *  - touch: its on-screen controls layout, for each way the screen is held (TouchControls);
 *  - patches: which of its patches are on, and which of the app's own are off (Ps3PatchRepo).
 *
 * A part the file has replaces that part of the game here, an empty one clearing it. A part the file
 * says nothing about stays as it is. Every value is checked before anything is stored: a setting this
 * build does not have, and a value of the wrong type, are left out and listed, since the stores read
 * with strict getters and one bad value would stop the game at every launch.
 *
 * Read are this file ([FORMAT]), a backup zip (its copy of the preferences, which holds all of it but
 * the patches), the data folder's `armsx3-settings.json`, and one game's settings as its Info page
 * used to export them.
 */
object GameSettingsTransfer {
    const val FORMAT = "armsx3-game-settings"
    const val FORMAT_VERSION = 1

    private const val MAX_TEXT_BYTES = 32 shl 20
    private const val BACKUP_MANIFEST = "armsx3-backup.json"
    private const val BACKUP_PREFS = "ARMSX2.xml"
    private const val SETTINGS_MIRROR = "armsx3-settings.json"

    /** How many names a prompt lists before it only counts the rest. */
    private const val LIST_MAX = 6

    /** A name [Settings.merge] still reads, by the name that replaced it. */
    private val LEGACY_KEYS = mapOf("hwAat" to "hwAccurateAlphaTest")

    private val types: Map<String, Any> by lazy {
        val defaults = Settings().toJson()
        buildMap { for (key in defaults.keys()) put(key, defaults.get(key)) }
    }

    /** One patch's switch in a game: [on] false is one of the app's own the player turned off. */
    data class PatchSwitch(val hash: String, val name: String, val on: Boolean)

    /** What a game has of its own. A null part is one the source says nothing about. */
    data class GameSet(
        val title: String? = null,
        val settings: JSONObject? = null,
        val core: Map<String, String>? = null,
        val databaseOff: Set<String>? = null,
        val controls: Map<String, Any>? = null,
        val touch: Map<String, JSONObject>? = null,
        val patches: List<PatchSwitch>? = null,
    ) {
        val isEmpty: Boolean
            get() = (settings?.length() ?: 0) == 0 && core.isNullOrEmpty() && databaseOff.isNullOrEmpty() &&
                controls.isNullOrEmpty() && touch.isNullOrEmpty() && patches.isNullOrEmpty()
    }

    /** The version that wrote a file, when it says. [games] by key; "" for a set that names no game. */
    class Contents(val version: String?, val games: Map<String, GameSet>, val global: GameSet?)

    // ---- the stores, as preferences

    private const val SETTINGS = "config.game."
    private const val CORE = "config.coreOverrides"
    private const val DATABASE_OFF = "configDb.ignore."
    private const val TOUCH = "touch.layout.game."
    private const val TOUCH_PROFILE = "touch.active.game."
    const val PORTRAIT = "portrait"
    const val LANDSCAPE = "landscape"

    private val CONTROL = Regex("""^game\.(.+?)\.((?:p[2-7]\.)?pad\..+|touch\.directions)$""")
    private val PLAYER = Regex("""^p[2-7]\.""")

    enum class Type { INT, FLOAT, BOOLEAN, STRING }

    /** What a per-game control key holds, by its name after "game.<id>." Null for no such key. */
    fun controlType(key: String): Type? {
        val k = key.replaceFirst(PLAYER, "")
        return when {
            k.startsWith("pad.map.") -> Type.INT
            Regex("""pad\.[lr]stick\.mode""").matches(k) -> Type.STRING
            Regex("""pad\.[lr]stick\.(invertX|invertY|swapXY)""").matches(k) -> Type.BOOLEAN
            Regex("""pad\.[lr]stick\.\w+\.code""").matches(k) -> Type.INT
            k == "pad.dpadAsLeftStick" -> Type.BOOLEAN
            k == "touch.directions" -> Type.INT
            Regex("""pad\.stick\.(sensitivity|acceleration|responseCurve|deadzone|outerDeadzone|antiDeadzone)\.[lr]""").matches(k) -> Type.FLOAT
            Regex("""pad\.gyro\.(invertX|invertY|splitAxes)""").matches(k) -> Type.BOOLEAN
            Regex("""pad\.gyro\.(mode|sensitivity|smoothing|aimStick|steerStick|sensitivityX|sensitivityY)""").matches(k) -> Type.INT
            else -> null
        }
    }

    /** Every game's set in [prefs], and the global settings with their All Core Settings edits. */
    fun gather(prefs: Map<String, *>): Contents {
        val settings = HashMap<String, JSONObject>()
        val core = HashMap<String, Map<String, String>>()
        val databaseOff = HashMap<String, Set<String>>()
        val controls = HashMap<String, MutableMap<String, Any>>()
        val touch = HashMap<String, MutableMap<String, JSONObject>>()
        val profiles = profiles(prefs["touch.profiles"] as? String)
        for ((key, value) in prefs) {
            val text = value as? String
            when {
                value == null -> Unit
                key.startsWith(SETTINGS) -> text?.let(::json)?.let { settings[key.removePrefix(SETTINGS)] = it }
                key.startsWith("$CORE.game.") -> text?.let(::json)?.let { core[key.removePrefix("$CORE.game.")] = strings(it) }
                key.startsWith(DATABASE_OFF) -> text?.let { runCatching { JSONArray(it) }.getOrNull() }
                    ?.let { databaseOff[key.removePrefix(DATABASE_OFF)] = strings(it) }
                // A disc known only by its checksum has no game a file could name.
                key.startsWith(TOUCH + "crc.") -> Unit
                key.startsWith(TOUCH) -> text?.let(::json)?.let {
                    val portrait = key.endsWith(".$PORTRAIT")
                    val game = key.removePrefix(TOUCH).removeSuffix(".$PORTRAIT")
                    touch.getOrPut(game, ::HashMap)[if (portrait) PORTRAIT else LANDSCAPE] = it
                }
                else -> CONTROL.matchEntire(key)?.destructured?.let { (game, name) ->
                    if (controlType(name) != null) controls.getOrPut(game, ::HashMap)[name] = value
                }
            }
        }
        // A game pointed at a saved touch profile takes the profile's layout along, as the profile
        // itself may not be on the other install. A layout of its own comes first, as in a game.
        for ((key, value) in prefs) {
            if (!key.startsWith(TOUCH_PROFILE)) continue
            val game = key.removePrefix(TOUCH_PROFILE)
            if (game !in touch) profiles[value]?.let { touch[game] = it.toMutableMap() }
        }
        val games = (settings.keys + core.keys + databaseOff.keys + controls.keys + touch.keys).associateWith {
            GameSet(
                settings = settings[it] ?: JSONObject(),
                core = core[it].orEmpty(),
                databaseOff = databaseOff[it].orEmpty(),
                controls = controls[it].orEmpty(),
                touch = touch[it].orEmpty(),
            )
        }.filterValues { !it.isEmpty }
        val global = (prefs["config.global"] as? String)?.let(::json)?.let {
            GameSet(settings = it, core = (prefs[CORE] as? String)?.let(::json)?.let(::strings).orEmpty())
        }
        return Contents(null, games, global)
    }

    private fun profiles(raw: String?): Map<String, Map<String, JSONObject>> {
        val list = raw?.let { runCatching { JSONArray(it) }.getOrNull() } ?: return emptyMap()
        val out = HashMap<String, Map<String, JSONObject>>()
        for (i in 0 until list.length()) {
            val p = list.optJSONObject(i) ?: continue
            out[p.optString("name")] = buildMap {
                p.optJSONObject("layout")?.let { put(LANDSCAPE, it) }
                p.optJSONObject("portraitLayout")?.let { put(PORTRAIT, it) }
            }
        }
        return out
    }

    private fun json(text: String): JSONObject? = runCatching { JSONObject(text) }.getOrNull()

    private fun strings(o: JSONObject): Map<String, String> =
        buildMap { for (k in o.keys()) (o.opt(k) as? String)?.let { put(k, it) } }

    private fun strings(a: JSONArray): Set<String> =
        buildSet { for (i in 0 until a.length()) (a.opt(i) as? String)?.takeIf(String::isNotEmpty)?.let(::add) }

    // ---- writing

    fun write(contents: Contents): JSONObject = JSONObject().apply {
        put("format", FORMAT)
        put("formatVersion", FORMAT_VERSION)
        contents.version?.let { put("version", it) }
        put("games", JSONObject().apply {
            for (key in contents.games.keys.sorted()) put(key, write(contents.games.getValue(key)))
        })
        contents.global?.let { put("global", write(it)) }
    }

    private fun write(set: GameSet): JSONObject = JSONObject().apply {
        set.title?.let { put("title", it) }
        set.settings?.let { put("settings", it) }
        set.core?.let { put("core", JSONObject(it)) }
        set.databaseOff?.let { put("databaseOff", JSONArray(it)) }
        set.controls?.let { put("controls", JSONObject(it.mapValues { (_, v) -> if (v is Float) v.toString().toDouble() else v })) }
        set.touch?.let { put("touch", JSONObject(it)) }
        set.patches?.let { list ->
            put("patches", JSONArray().apply {
                for (p in list) put(JSONObject().put("hash", p.hash).put("name", p.name).put("on", p.on))
            })
        }
    }

    // ---- reading

    /** [input] as any of the files above, or null when it is none of them. */
    fun read(input: InputStream): Contents? {
        val stream = BufferedInputStream(input)
        stream.mark(4)
        val zip = stream.read() == 'P'.code && stream.read() == 'K'.code
        stream.reset()
        return if (zip) readBackup(stream) else readBytes(stream)?.let { parse(String(it, Charsets.UTF_8)) }
    }

    private fun readBackup(input: InputStream): Contents? {
        var prefs: Contents? = null
        var mirror: Contents? = null
        var version: String? = null
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                when (entry.name.substringAfterLast('/')) {
                    BACKUP_PREFS -> prefs = readBytes(zip)?.let(::readPrefs)?.let(::gather)
                    SETTINGS_MIRROR -> mirror = readBytes(zip)?.let { parse(String(it, Charsets.UTF_8)) }
                    BACKUP_MANIFEST -> version = readBytes(zip)?.let { json(String(it, Charsets.UTF_8)) }
                        ?.optString("versionName")?.takeIf(String::isNotBlank)
                }
                if (prefs != null && version != null) break
            }
        }
        return (prefs ?: mirror)?.let { Contents(version, it.games, it.global) }
    }

    /** Android's own preferences file. */
    private fun readPrefs(bytes: ByteArray): Map<String, Any>? = runCatching {
        val factory = DocumentBuilderFactory.newInstance()
        // The file is only ever plain elements. Not every parser knows the switch.
        runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        factory.isExpandEntityReferences = false
        val nodes = factory.newDocumentBuilder().parse(ByteArrayInputStream(bytes)).documentElement.childNodes
        buildMap {
            for (i in 0 until nodes.length) {
                val e = nodes.item(i) as? Element ?: continue
                val value: Any? = when (e.tagName) {
                    "string" -> e.textContent
                    "int" -> e.getAttribute("value").toIntOrNull()
                    "float" -> e.getAttribute("value").toFloatOrNull()
                    "boolean" -> e.getAttribute("value").toBooleanStrictOrNull()
                    else -> null
                }
                if (value != null) put(e.getAttribute("name"), value)
            }
        }
    }.getOrNull()

    private fun readBytes(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return out.toByteArray()
            out.write(buffer, 0, n)
            if (out.size() > MAX_TEXT_BYTES) return null
        }
    }

    fun parse(text: String): Contents? {
        // A byte order mark, which some editors save, is not JSON.
        val root = json(text.removePrefix("\uFEFF")) ?: return null
        val ours = root.optString("format") == FORMAT
        val games = root.optJSONObject("games")
        val global = root.optJSONObject("global")
        // One game's settings, as its Info page used to export them.
        if (!ours && games == null && global == null) return Contents(null, mapOf("" to GameSet(settings = root)), null)
        val read: (JSONObject) -> GameSet = { if (ours) parseSet(it) else GameSet(settings = it) }
        return Contents(
            root.optString("version").takeIf { ours && it.isNotBlank() },
            buildMap {
                for (key in games?.keys() ?: emptyList<String>().iterator())
                    if (key.isNotBlank()) games!!.optJSONObject(key)?.let { put(key, read(it)) }
            },
            global?.let(read),
        )
    }

    private fun parseSet(o: JSONObject) = GameSet(
        title = o.optString("title").takeIf(String::isNotBlank),
        settings = o.optJSONObject("settings"),
        core = o.optJSONObject("core")?.let(::strings),
        databaseOff = o.optJSONArray("databaseOff")?.let(::strings),
        controls = o.optJSONObject("controls")?.let { c -> buildMap { for (k in c.keys()) c.opt(k)?.let { put(k, it) } } },
        touch = o.optJSONObject("touch")?.let { t ->
            buildMap { for (k in listOf(LANDSCAPE, PORTRAIT)) t.optJSONObject(k)?.let { put(k, it) } }
        },
        patches = o.optJSONArray("patches")?.let { list ->
            buildList {
                for (i in 0 until list.length()) {
                    val p = list.optJSONObject(i) ?: continue
                    val hash = p.optString("hash")
                    val name = p.optString("name")
                    if (hash.isNotEmpty() && name.isNotEmpty()) add(PatchSwitch(hash, name, p.optBoolean("on")))
                }
            }
        },
    )

    // ---- checking

    /** What this install has, for [plan]. */
    class Here(
        val titleOf: (String) -> String?,
        val driverInstalled: (String) -> Boolean,
        /** Whether the core has the setting at a path; null when it cannot be asked. */
        val coreHas: (String) -> Boolean?,
        /** The patches listed for a game, as hash to name. */
        val patchesOf: (String) -> Set<Pair<String, String>>,
    )

    /** A set as it would be stored ([key] null: the global one), and what was left out of it. */
    class Entry(
        val key: String?,
        val title: String,
        val set: GameSet,
        val unknown: List<String>,
        val unreadable: List<String>,
        val missingPatches: List<String>,
        val missingDriver: String?,
    )

    class Plan(val version: String?, val games: List<Entry>, val global: Entry?)

    /**
     * What importing [contents] would store. A part that had something in it, none of which could be
     * read, is left alone here rather than cleared.
     *
     * [only]: the game an Info page imports for. It takes the file's set for that game, else the
     * file's only set, which is how a set moves between two editions of a game.
     */
    fun plan(contents: Contents, here: Here, only: String? = null): Plan {
        val picked = if (only == null) contents.games.filterKeys { it.isNotEmpty() }
        else listOfNotNull(contents.games[only] ?: contents.games.values.singleOrNull()).associateBy { only }
        val games = picked.map { (key, set) -> check(key, set, here) }.filter { only != null || !it.set.isEmpty }
        val global = contents.global?.takeIf { only == null }?.let { check(null, it, here) }?.takeIf { !it.set.isEmpty }
        return Plan(contents.version, games, global)
    }

    private fun check(key: String?, set: GameSet, here: Here): Entry {
        val unknown = ArrayList<String>()
        val unreadable = ArrayList<String>()

        val settings = set.settings?.let { input ->
            val out = checkSettings(input, unknown, unreadable)
            out.takeIf { it.length() > 0 || input.length() == 0 }
        }
        val core = set.core?.let { input ->
            val (known, not) = input.entries.partition { here.coreHas(it.key) != false }
            not.mapTo(unknown) { it.key.substringAfterLast("@@") }
            known.associate { it.key to it.value }.takeIf { it.isNotEmpty() || input.isEmpty() }
        }
        val controls = set.controls?.let { input ->
            val out = LinkedHashMap<String, Any>()
            for ((name, value) in input) {
                val type = controlType(name)
                val read = type?.let { readAs(value, it) }
                when {
                    type == null -> unknown += name
                    read == null -> unreadable += name
                    else -> out[name] = read
                }
            }
            out.takeIf { it.isNotEmpty() || input.isEmpty() }
        }
        val touch = set.touch?.let { input ->
            input.filterValues { it.optJSONArray("buttons") != null }.takeIf { it.isNotEmpty() || input.isEmpty() }
        }
        // The patch list is a download of its own, and may be older here or not there at all.
        val listed = if (key != null && !set.patches.isNullOrEmpty()) here.patchesOf(key) else emptySet()
        val (found, missing) = set.patches.orEmpty().partition { (it.hash to it.name) in listed }
        val patches = set.patches?.let { found.takeIf { f -> f.isNotEmpty() || it.isEmpty() } }

        val driver = settings?.optString("customDriverId")?.takeIf { it.isNotBlank() && !here.driverInstalled(it) }
        return Entry(
            key,
            key?.let { here.titleOf(it) ?: set.title ?: it }.orEmpty(),
            GameSet(set.title, settings, core, set.databaseOff, controls, touch, patches),
            unknown,
            unreadable,
            missing.filter { it.on }.map { it.name }.distinct(),
            driver,
        )
    }

    private fun checkSettings(input: JSONObject, unknown: MutableList<String>, unreadable: MutableList<String>): JSONObject {
        val out = JSONObject()
        for (key in input.keys()) {
            val name = LEGACY_KEYS[key] ?: key
            // As in Settings.merge, the current name wins over the old one.
            if (name != key && input.has(name)) continue
            val like = types[name]
            val read = like?.let { readLike(input.opt(key), it) }
            when {
                like == null -> unknown += key
                read == null -> unreadable += key
                else -> out.put(name, read)
            }
        }
        // Tried as a launch reads it, and when that fails, key by key.
        if (runCatching { Settings.merge(Settings(), out) }.isFailure) {
            for (key in out.keys().asSequence().toList()) {
                if (runCatching { Settings.merge(Settings(), JSONObject().put(key, out.get(key))) }.isFailure) {
                    out.remove(key)
                    unreadable += key
                }
            }
        }
        return out
    }

    /** [value] as the type [like] has, or null when it is not one. */
    private fun readLike(value: Any?, like: Any): Any? = when (like) {
        is Boolean -> value as? Boolean
        is Int -> (value as? Number)?.let(::wholeInt)
        is Number -> (value as? Number)?.toDouble()?.takeIf { it.isFinite() }
        is String -> value as? String
        is JSONArray -> value as? JSONArray
        is JSONObject -> value as? JSONObject
        else -> null
    }

    private fun readAs(value: Any, type: Type): Any? = when (type) {
        Type.INT -> (value as? Number)?.let(::wholeInt)
        Type.FLOAT -> (value as? Number)?.toFloat()?.takeIf { it.isFinite() }
        Type.BOOLEAN -> value as? Boolean
        Type.STRING -> value as? String
    }

    private fun wholeInt(n: Number): Int? =
        n.toDouble().takeIf { it == Math.floor(it) && it >= Int.MIN_VALUE && it <= Int.MAX_VALUE }?.toInt()

    // ---- the question

    /** What [plan] stores, leaves out and cannot bring along. [text] gives a string by key. */
    fun describe(plan: Plan, text: (String) -> String, single: Boolean = false): String {
        fun count(key: String, n: Int) = text(key).replace("%d", n.toString())
        val sets = plan.games.map { it.set }
        val parts = ArrayList<String>()
        parts += buildList {
            plan.version?.let { add(text("app.gameSettings.from").replace("%s", "ARMSX3 $it")) }
            if (!single) add(count("app.gameSettings.games", plan.games.size))
            add(count("app.gameSettings.settings", sets.sumOf { (it.settings?.length() ?: 0) + (it.core?.size ?: 0) + (it.databaseOff?.size ?: 0) }))
            sets.sumOf { s -> s.patches.orEmpty().count { it.on } }.takeIf { it > 0 }?.let { add(count("app.gameSettings.patches", it)) }
            sets.count { !it.controls.isNullOrEmpty() || !it.touch.isNullOrEmpty() }.takeIf { it > 0 && !single }
                ?.let { add(count("app.gameSettings.controls", it)) }
        }.joinToString("\n")
        val all = plan.games + listOfNotNull(plan.global)
        fun note(key: String, items: List<String>, separator: String) {
            if (items.isNotEmpty()) parts += text(key) + "\n" + listed(items, separator)
        }
        note("app.gameSettings.unknown", all.flatMap { it.unknown }.distinct().sorted(), ", ")
        note("app.gameSettings.unreadable", all.flatMap { it.unreadable }.distinct().sorted(), ", ")
        note("app.gameSettings.patchesMissing", all.flatMap { it.missingPatches }.distinct().sorted(), "\n")
        note(
            "app.gameSettings.driver",
            all.filter { it.missingDriver != null }.map { "${if (it.key == null) text("scope.global") else it.title} (${it.missingDriver})" },
            "\n",
        )
        if (plan.games.isNotEmpty()) parts += text(if (single) "info.importSettings.note" else "app.gameSettings.replaceNote")
        if (plan.global != null && plan.games.isNotEmpty()) parts += text("app.gameSettings.globalNote")
        return parts.joinToString("\n\n")
    }

    private fun listed(items: List<String>, separator: String): String =
        if (items.size <= LIST_MAX) items.joinToString(separator)
        else items.take(LIST_MAX).joinToString(separator) + separator + "+" + (items.size - LIST_MAX)
}
