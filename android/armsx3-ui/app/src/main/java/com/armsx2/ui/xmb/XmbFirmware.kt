package com.armsx2.ui.xmb

import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.media.AudioAttributes
import android.media.SoundPool
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.armsx2.MenuSfx
import com.armsx2.Ps3Sfo
import java.io.File

/**
 * The XMB's own look and sound, taken from the firmware the user installed: its icons, its Rodin
 * font and its system sounds. Nothing of the console's is bundled with the app; without firmware
 * the XMB falls back to the app's own icons, font and menu sounds.
 *
 * Where things are in dev_flash/vsh/resource (all found by reading the files, see [Rco]):
 *  - xmb_ingame.rco: the category icons, tex_user, tex_sysconf, tex_photo, tex_music, tex_video,
 *    tex_tv, tex_game, tex_network, tex_psn and tex_friend, 128px.
 *  - explore_category_<category>.rco: that category's item icons (tex_power_off, tex_update,
 *    tex_premo, item_tex_trophy, item_tex_ps3util and the rest).
 *  - system_plugin.rco: snd_cursor, snd_decide, snd_cancel, snd_category_decide, snd_option and
 *    others, stereo VAG at 48 kHz.
 *  - Every one of these also holds the words it shows, in each of the console's languages: the
 *    category names in xmb_ingame.rco (msg_user, msg_setting ... msg_friend), each column's items
 *    in its explore_category_<category>.rco (msg_update, msg_game_setting, msg_gamedata_utility,
 *    msg_power_off_console2), and the shared ones in explore_plugin_full.rco (msg_info, msg_del).
 * The fonts are dev_flash/data/font/SCE-PS3-*.TTF.
 *
 * Everything here reads files, so call it off the main thread; results are cached for the run.
 */
object XmbFirmware {
    /** dev_flash of the installed firmware, or null when there is none. */
    fun devFlash(): File? = Ps3Sfo.storageRoot()
        ?.let { File(it, "config/dev_flash") }
        ?.takeIf { File(it, "vsh/resource").isDirectory }

    private val rcos = HashMap<String, Rco?>()
    private val images = HashMap<String, ImageBitmap?>()

    // Nothing is remembered as missing while the firmware cannot be found at all: that is the case
    // for a moment after launch, until the core has its data folder, and a miss remembered then
    // kept the XMB on the app's own icons, font and sounds for the whole run.

    @Synchronized
    private fun rco(name: String): Rco? {
        if (rcos.containsKey(name)) return rcos[name]
        val dir = devFlash() ?: return null
        return Rco.open(File(dir, "vsh/resource/$name.rco")).also { rcos[name] = it }
    }

    /**
     * The image [name] from the firmware's [rco] (no extension), decoded, or null; over a soft dark
     * shadow of itself with [shadow], as the XMB sets its icons off from the colour behind them
     * (the firmware keeps such shadows for some, tex_game_shadow and the like, and makes the rest).
     */
    @Synchronized
    fun image(rco: String, name: String, shadow: Boolean = false): ImageBitmap? {
        val key = "$rco/$name" + if (shadow) "#shadow" else ""
        if (images.containsKey(key)) return images[key]
        val container = rco(rco) ?: return null
        val base = name.substringBefore('#')
        val decoded = container.image(base)?.let(Gim::decode)
            ?.let { if (name.endsWith("#restart")) restartFrom(it) else it }
            ?.let { if (shadow) withShadow(it) else it }
        return decoded?.asImageBitmap().also { images[key] = it }
    }

    /**
     * Restart, which the firmware has no icon for, made from its Quit icon (a ring crossed out): the
     * ring alone, opened at the top right with an arrowhead going round, in the ring's own shades.
     * Asked for as "tex_quit#restart".
     */
    private fun restartFrom(quit: android.graphics.Bitmap): android.graphics.Bitmap {
        val w = quit.width
        val h = quit.height
        val px = IntArray(w * h)
        quit.getPixels(px, 0, w, 0, 0, w, h)
        val cx = w / 2f
        val cy = h / 2f
        // The ring's edges, along the middle row in from the left.
        val mid = (h / 2) * w
        val outer = (0 until w / 2).firstOrNull { (px[mid + it] ushr 24) > 96 } ?: return quit
        var inner = outer
        while (inner < w / 2 && (px[mid + inner] ushr 24) > 96) inner++
        val rOut = cx - outer
        val rIn = cx - inner
        val thick = rOut - rIn
        if (thick < 2f) return quit
        fun at(r: Float, deg: Float): Int {
            val a = Math.toRadians(deg.toDouble())
            val x = (cx + r * kotlin.math.cos(a)).toInt().coerceIn(0, w - 1)
            val y = (cy + r * kotlin.math.sin(a)).toInt().coerceIn(0, h - 1)
            return px[y * w + x]
        }
        // Where the cross-bars meet the ring (opaque just inside it), so as to fill those with ring.
        val joints = BooleanArray(360) { d -> (at(rIn - 2f, d.toFloat()) ushr 24) > 96 }
        fun nearJoint(deg: Float): Boolean {
            val d = ((deg.toInt() % 360) + 360) % 360
            return (-14..14).any { joints[(d + it + 360) % 360] }
        }
        val out = IntArray(w * h)
        val gapFrom = -80f
        val gapTo = -22f
        for (y in 0 until h) for (x in 0 until w) {
            val dx = x + 0.5f - cx
            val dy = y + 0.5f - cy
            val r = kotlin.math.sqrt(dx * dx + dy * dy)
            if (r < rIn - 1.5f || r > rOut + 1.5f) continue
            val deg = Math.toDegrees(kotlin.math.atan2(dy, dx).toDouble()).toFloat()
            if (deg in gapFrom..gapTo) continue
            out[y * w + x] = if (nearJoint(deg)) {
                var d = deg + 40f
                while (nearJoint(d)) d += 20f
                at(r, d)
            } else px[y * w + x]
        }
        val bmp = android.graphics.Bitmap.createBitmap(out, w, h, android.graphics.Bitmap.Config.ARGB_8888)
            .copy(android.graphics.Bitmap.Config.ARGB_8888, true)
        // The arrowhead at the ring's end by the gap, going round clockwise.
        val t0 = Math.toRadians(gapFrom.toDouble())
        val rm = (rIn + rOut) / 2f
        val bx = cx + rm * kotlin.math.cos(t0).toFloat()
        val by = cy + rm * kotlin.math.sin(t0).toFloat()
        val radX = kotlin.math.cos(t0).toFloat()
        val radY = kotlin.math.sin(t0).toFloat()
        val tanX = -radY
        val tanY = radX
        val half = thick * 1.25f
        val len = thick * 1.9f
        val path = android.graphics.Path().apply {
            moveTo(bx + radX * half, by + radY * half)
            lineTo(bx - radX * half, by - radY * half)
            lineTo(bx + tanX * len, by + tanY * len)
            close()
        }
        val light = at(rm + thick * 0.3f, -110f) or (0xff shl 24)
        val dark = at(rm - thick * 0.3f, -110f) or (0xff shl 24)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            shader = android.graphics.LinearGradient(
                bx + radX * half, by + radY * half, bx - radX * half, by - radY * half,
                light, dark, android.graphics.Shader.TileMode.CLAMP,
            )
        }
        android.graphics.Canvas(bmp).drawPath(path, paint)
        return bmp
    }

    private fun withShadow(icon: android.graphics.Bitmap): android.graphics.Bitmap {
        val offset = IntArray(2)
        val blur = android.graphics.Paint().apply {
            maskFilter = android.graphics.BlurMaskFilter((icon.width * 0.05f).coerceAtLeast(2f), android.graphics.BlurMaskFilter.Blur.NORMAL)
        }
        val alpha = icon.extractAlpha(blur, offset)
        val out = android.graphics.Bitmap.createBitmap(icon.width, icon.height, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(out)
        canvas.drawBitmap(
            alpha,
            offset[0].toFloat(),
            offset[1] + icon.height * 0.02f,
            android.graphics.Paint().apply {
                color = android.graphics.Color.BLACK
                this.alpha = 100
            },
        )
        canvas.drawBitmap(icon, 0f, 0f, null)
        alpha.recycle()
        icon.recycle()
        return out
    }

    /** The sound [name] from system_plugin.rco as channels of PCM, or null. */
    fun sound(name: String): List<Vag.Pcm>? {
        val channels = rco("system_plugin")?.sound(name) ?: return null
        return channels.map { Vag.decode(it) ?: return null }
    }

    /**
     * The PlayStation Store's opening jingle as channels of PCM, or null. The Store keeps it in
     * vsh/resource/newstore/sound as a VAG per channel (StoreBoot-L.vag, StoreBoot-R.vag);
     * eula_net_plugin.rco carries the same clip as "Boot" (sample for sample), read when the Store's
     * folder is missing. The container is not kept: it is 0.8 MB for this one sound.
     */
    fun storeBoot(): List<Vag.Pcm>? {
        fun vag(side: String): Vag.Pcm? = file("vsh/resource/newstore/sound/StoreBoot-$side.vag")
            ?.takeIf { it.length() in 48L..(4L shl 20) }
            ?.let { runCatching { Vag.decode(it.readBytes()) }.getOrNull() }
        val left = vag("L")
        val right = vag("R")
        if (left != null && right != null) return listOf(left, right)
        val dir = devFlash() ?: return null
        val channels = Rco.open(File(dir, "vsh/resource/eula_net_plugin.rco"))?.sound("Boot") ?: return null
        return channels.map { Vag.decode(it) ?: return null }
    }

    private val texts = HashMap<String, Map<String, String>>()

    /**
     * Every string in [rco] in the console's [language] (see [Rco]), or empty. A container opened
     * only for its words is not kept: explore_plugin_full.rco alone is 2.4 MB.
     */
    @Synchronized
    fun strings(rco: String, language: Int): Map<String, String> {
        val key = "$rco/$language"
        texts[key]?.let { return it }
        val dir = devFlash() ?: return emptyMap()
        val container = rcos[rco] ?: Rco.open(File(dir, "vsh/resource/$rco.rco"))
        return (container?.strings(language) ?: emptyMap()).also { texts[key] = it }
    }

    /** The console's number for the app's language [code], or null for one the console never had. */
    fun consoleLanguage(code: String): Int? = when (code) {
        "ja" -> 0
        "en" -> 1
        "fr" -> 2
        "es" -> 3
        "de" -> 4
        "it" -> 5
        "ru" -> 8
        "ko" -> 9
        "zh-TW" -> 10
        "zh-CN" -> 11
        "pl" -> 16
        "pt-BR" -> 17
        "tr" -> 19
        else -> null
    }

    /** A file under dev_flash, or null. */
    fun file(relative: String): File? = devFlash()?.let { File(it, relative) }?.takeIf { it.isFile }

    /** The phone's regular Arabic font (Noto Naskh or Noto Sans Arabic on most phones), or null. */
    private fun systemArabic(): FontFamily? = runCatching {
        val fonts = android.graphics.fonts.SystemFonts.getAvailableFonts()
            .filter { f -> f.file?.name?.contains("Arabic", ignoreCase = true) == true }
        val pick = fonts.firstOrNull { it.style.weight == 400 && it.style.slant == android.graphics.fonts.FontStyle.FONT_SLANT_UPRIGHT && it.file!!.name.contains("UI", ignoreCase = true) }
            ?: fonts.firstOrNull { it.style.weight == 400 && it.style.slant == android.graphics.fonts.FontStyle.FONT_SLANT_UPRIGHT }
            ?: fonts.firstOrNull()
        pick?.let { FontFamily.Builder(it).build() }
    }.getOrNull()

    @Volatile private var typefaceLoaded = false
    @Volatile private var cachedTypeface: Typeface? = null

    /**
     * The XMB's typeface: Rodin (SCE-PS3-RD-R-LATIN) with the firmware's Japanese and Korean fonts
     * behind it for titles in those scripts, then the system's own for anything else. Null without
     * firmware.
     */
    fun typeface(): Typeface? {
        if (typefaceLoaded) return cachedTypeface
        // Not remembered as missing until the firmware can be found (see rco above).
        val fontDir = devFlash()?.let { File(it, "data/font") } ?: return null
        val made = runCatching {
            fun family(name: String): FontFamily? = File(fontDir, name).takeIf { it.isFile }
                ?.let { runCatching { FontFamily.Builder(Font.Builder(it).build()).build() }.getOrNull() }
            val latin = family("SCE-PS3-RD-R-LATIN.TTF") ?: return@runCatching null
            val builder = Typeface.CustomFallbackBuilder(latin)
            // The phone's Arabic font ahead of the firmware's Chinese one: SCE-PS3-DH-R-CGB has 208
            // Arabic letters but none of the joining rules, so Arabic, Persian and Kurdish text took
            // its letters and showed every one in its standalone form (GitHub #415).
            systemArabic()?.let(builder::addCustomFallback)
            listOf("SCE-PS3-RD-R-LATIN2.TTF", "SCE-PS3-NR-R-JPN.TTF", "SCE-PS3-YG-R-KOR.TTF", "SCE-PS3-DH-R-CGB.TTF")
                .forEach { family(it)?.let(builder::addCustomFallback) }
            builder.setSystemFallback("sans-serif").build()
        }.getOrNull()
        cachedTypeface = made
        typefaceLoaded = true
        return made
    }
}

/**
 * Loading what the XMB takes from the firmware once the firmware can be found. That is a moment
 * after launch, once the core has its data folder, so the XMB waits for it a while rather than
 * settling for the app's own words, icons and sounds.
 */
object XmbFirmwareReady {
    private const val WAIT_MS = 20_000L
    private const val STEP_MS = 250L

    /** The firmware's words for [language], and [theme]'s icons and sounds (or the firmware's). */
    suspend fun load(context: Context, language: String, theme: com.armsx2.ui.home.LibraryBackground.Saved?) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            awaitFirmware()
            XmbText.load(language)
            XmbTheme.apply(context, theme)
        }
    }

    /** Wait for the firmware, up to [WAIT_MS]: true once it is there, false without it. */
    suspend fun awaitFirmware(limit: Long = WAIT_MS): Boolean {
        var waited = 0L
        while (XmbFirmware.devFlash() == null) {
            if (waited >= limit) return false
            kotlinx.coroutines.delay(STEP_MS)
            waited += STEP_MS
        }
        return true
    }
}

/**
 * The XMB's words: the firmware's own, in the app's language, wherever the console said the same
 * thing (the category names, Turn Off System, Game Data Utility, Information and the rest). In a
 * language the console never had, without firmware, or before [load] has read it, the app's own
 * string stands in. ARMSX3's own items (RPCN, Exit XMB Mode) are always the app's.
 */
object XmbText {
    /**
     * The containers the XMB takes words from: the category names and button hints, nearly every
     * item and question, the Settings column, and the in-game menu's.
     */
    private val SOURCES = listOf("xmb_ingame", "explore_plugin_full", "explore_category_sysconf", "impose_plugin")

    private val table = androidx.compose.runtime.mutableStateOf<Map<String, Map<String, String>>>(emptyMap())
    @Volatile private var loadedFor: String? = null

    /** Read the firmware's words for the app's language [code]. Off the main thread. */
    fun load(code: String) {
        if (loadedFor == code) return
        val language = XmbFirmware.consoleLanguage(code)
        if (language != null && XmbFirmware.devFlash() == null) return
        table.value = if (language == null) emptyMap() else SOURCES.associateWith { XmbFirmware.strings(it, language) }
        loadedFor = code
    }

    /** The firmware's [id] from [rco], or [fallback]. Reading it in composition follows [load]. */
    fun get(rco: String, id: String, fallback: String): String = find(rco, id) ?: fallback

    /**
     * The firmware's [id] from [rco], or null. The console's button marks (private-use characters
     * its own font draws as the Triangle or Circle) are left out: the XMB draws its own beside the
     * words, and any other font draws them as empty boxes.
     */
    fun find(rco: String, id: String): String? =
        table.value[rco]?.get(id)?.filterNot { it in '\uE000'..'\uF8FF' }?.trim()?.takeIf { it.isNotBlank() }
}

/** The firmware's words for [id] in [rco], or the app's string [key]. */
@androidx.compose.runtime.Composable
fun fw(rco: String, id: String, key: String): String = XmbText.get(rco, id, com.armsx2.i18n.str(key))

/**
 * The XMB's system sounds, from the firmware when it has them, else the app's own menu sounds.
 * While XMB mode is up the app's own sounds come here too ([playFor]), as ARMSX2's PS2 mode plays
 * the BIOS's, so nothing in it sounds like the regular app.
 */
object XmbSounds {
    /**
     * [firmwareName] is the clip's name in system_plugin.rco (and in a theme, which can replace it),
     * [fallback] the app's own sound that stands in without firmware, and [boostDb] how much louder
     * than the firmware has it the clip plays (a theme's own plays as the theme has it).
     */
    enum class Sfx(val firmwareName: String, val fallback: MenuSfx.Event, val boostDb: Int = 0) {
        CURSOR("snd_cursor", MenuSfx.Event.NAV),
        DECIDE("snd_decide", MenuSfx.Event.SELECT),
        CANCEL("snd_cancel", MenuSfx.Event.BACK),
        CATEGORY("snd_category_decide", MenuSfx.Event.NAV),
        OPTION("snd_option", MenuSfx.Event.POPUP_OPEN),
        ERROR("snd_error", MenuSfx.Event.BACK),
        SYSTEM_OK("snd_system_ok", MenuSfx.Event.SELECT),

        // The three below are the app's chimes in XMB mode, made about as loud as its own are at
        // the same menu volume (the firmware has them 11 to 20 dB quieter).

        // Coming into XMB mode from the app ([XmbMode.enter]): SYSTEM_OK's ping, louder again than
        // the app's chimes, being over in 0.3 s.
        ENTER("snd_system_ok", MenuSfx.Event.SELECT, boostDb = 26),
        // The device going to sleep.
        SLEEP("snd_system_ng", MenuSfx.Event.SLEEP, boostDb = 15),
        // Waking back up: the PlayStation Store's opening jingle ([XmbFirmware.storeBoot]).
        WAKE("StoreBoot", MenuSfx.Event.WAKE, boostDb = 11),
        ;

        /** The decoded clip's file in the cache, a louder copy kept apart from the clip as it is. */
        val cacheName: String get() = if (boostDb == 0) "$firmwareName.wav" else "$firmwareName+${boostDb}dB.wav"
    }

    private var pool: SoundPool? = null
    private val ids = HashMap<Sfx, Int>()
    private val ready = HashSet<Int>()
    /** How long each clip from the firmware runs: [Sfx.WAKE]'s holds the app's music that long. */
    private val millis = java.util.concurrent.ConcurrentHashMap<Sfx, Long>()
    /** When each sound last played, so one asked for twice at once (by the XMB and by a widget of
     *  the app's it shows) plays once. */
    private val lastAt = HashMap<Sfx, Long>()
    @Volatile private var loading = false

    /**
     * Decode the firmware's sounds into the cache and load them, the XMB theme's in place of any it
     * has ([XmbTheme.sound]). Off the main thread.
     */
    @Synchronized
    fun load(context: Context) {
        if (pool != null || loading) return
        loading = true
        val dir = File(context.cacheDir, "xmb-sounds")
        val sp = SoundPool.Builder()
            .setMaxStreams(4)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            .build()
        sp.setOnLoadCompleteListener { _, id, status -> if (status == 0) synchronized(ready) { ready.add(id) } }
        for (sfx in Sfx.entries) {
            val file = XmbTheme.sound(sfx.firmwareName) ?: runCatching { decoded(dir, sfx) }.getOrNull() ?: continue
            ids[sfx] = sp.load(file.absolutePath, 1)
        }
        pool = sp
        loading = false
    }

    /** [sfx] from the firmware as a WAV in [dir], decoded the first time; null when it has none. */
    private fun decoded(dir: File, sfx: Sfx): File? {
        val wav = File(dir, sfx.cacheName)
        if (!wav.isFile) {
            val pcm = (if (sfx == Sfx.WAKE) XmbFirmware.storeBoot() else XmbFirmware.sound(sfx.firmwareName)) ?: return null
            if (!Vag.writeWav(pcm, wav, sfx.boostDb)) return null
        }
        wavMillis(wav)?.let { millis[sfx] = it }
        return wav
    }

    /** How long a WAV [Vag.writeWav] wrote runs, from its header. */
    private fun wavMillis(wav: File): Long? = runCatching {
        val h = ByteArray(44)
        val n = java.io.FileInputStream(wav).use { it.read(h) }
        val b = java.nio.ByteBuffer.wrap(h).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val frameBytes = b.getShort(22) * 2L
        val rate = b.getInt(24)
        if (n < 44 || frameBytes <= 0L || rate <= 0) null
        else (b.getInt(40).toLong() and 0xFFFFFFFFL) * 1000L / (frameBytes * rate)
    }.getOrNull()

    /** True once [load] has made a sound pool. */
    fun loaded(): Boolean = pool != null

    /** Load again, for a change of theme. Off the main thread. */
    @Synchronized
    fun reload(context: Context) {
        val old = pool
        pool = null
        ids.clear()
        millis.clear()
        synchronized(ready) { ready.clear() }
        old?.release()
        loading = false
        load(context)
    }

    fun play(sfx: Sfx) {
        played(sfx, 18L)
    }

    /**
     * The XMB's sound for one of the app's own, which [MenuSfx.play] hands over in XMB mode: the
     * app's widgets, dialogs and banners shown in it, and the device sleeping and waking.
     */
    fun playFor(event: MenuSfx.Event) {
        when (event) {
            // 45 ms apart at the least, as MenuSfx paces these: a fast walk or drag ticks, not buzzes
            MenuSfx.Event.NAV, MenuSfx.Event.SLIDER -> played(Sfx.CURSOR, 45L)
            MenuSfx.Event.SELECT, MenuSfx.Event.SUBMENU, MenuSfx.Event.RESET,
            MenuSfx.Event.TOGGLE_ON, MenuSfx.Event.TOGGLE_OFF -> played(Sfx.DECIDE, 18L)
            MenuSfx.Event.BACK, MenuSfx.Event.POPUP_CLOSE -> played(Sfx.CANCEL, 18L)
            MenuSfx.Event.MENU_OPEN, MenuSfx.Event.POPUP_OPEN -> played(Sfx.OPTION, 18L)
            MenuSfx.Event.SLEEP -> played(Sfx.SLEEP, 18L)
            // The jingle is music: the app's waits for it to end, then comes in as after the boot
            MenuSfx.Event.WAKE -> if (played(Sfx.WAKE, 18L)) millis[Sfx.WAKE]?.let(XmbBootMusic::holdFor)
        }
    }

    /**
     * Play [sfx], unless it played less than [minGapMs] ago. True when it was the firmware's or the
     * theme's; false when the app's own stood in for it, or nothing played.
     */
    private fun played(sfx: Sfx, minGapMs: Long): Boolean {
        if (!MenuSfx.enabled.value) return false
        val now = android.os.SystemClock.uptimeMillis()
        synchronized(lastAt) {
            if (now - (lastAt[sfx] ?: 0L) < minGapMs) return false
            lastAt[sfx] = now
        }
        val p = pool
        val id = ids[sfx]
        if (p == null || id == null || synchronized(ready) { id !in ready }) {
            MenuSfx.playOwn(sfx.fallback)
            return false
        }
        // The firmware's clips are mastered quiet (around -20 dB), so they sit a little above the
        // app's own menu volume rather than at it.
        val gain = (MenuSfx.volumePercent.value.coerceIn(0, 100) / 100f * 2.2f).coerceAtMost(1f)
        if (runCatching { p.play(id, gain, gain, 1, 0, 1f) }.getOrDefault(0) == 0) return false
        // A pad's Confirm adds a click of its own after an action that played nothing (MenuSfx)
        MenuSfx.notePlayed()
        return true
    }
}
