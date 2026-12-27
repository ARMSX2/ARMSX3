package com.armsx3

import android.content.Context
import androidx.compose.runtime.mutableIntStateOf
import androidx.core.content.edit
import com.armsx2.i18n.I18n
import com.armsx2.runtime.MainActivityRuntime
import java.io.File

/**
 * Arcade Controls: the player's own button choices for the Namco arcade games, laid over the
 * layouts ARMSX3 ships (`assets/arcade/config/usio*.yml`).
 *
 * The core reads `config/usio_<TITLE_ID>.yml` instead of `usio.yml` when that file exists
 * (sys_usbd.cpp). The choices live in the app's prefs; before each boot [apply] writes the game's
 * file from the shipped layout plus those choices. With no choices the shipped layout is used as
 * is, so an update to it still reaches every game the player hasn't touched, and Reset always goes
 * back to it.
 *
 * Android feeds the pad 1:1 into PS3 pad slot 1, so the yml names are PS3 names.
 *
 * Arcade support ported from cAmSX3 by Psy3d (https://github.com/Psy3d/cAmSX3).
 */
object ArcadeControls {
    private const val ASSET_DIR = "arcade/config"
    private const val PREF_PREFIX = "arcade.controls."

    /** "Mouse Button 8" is the unbound placeholder the shipped files use; it never fires on Android. */
    const val NONE = "Mouse Button 8"

    /** Pad buttons a function can go on: yml name to the label shown (the PS3 pad's own marks). */
    val BUTTONS: List<Pair<String, String>> = listOf(
        "Cross" to "\u2715", "Circle" to "\u25CB", "Square" to "\u25A1", "Triangle" to "\u25B3",
        "L1" to "L1", "R1" to "R1", "L2" to "L2", "R2" to "R2",
        "L3" to "L3", "R3" to "R3", "Start" to "START", "Select" to "SELECT",
        "D-Pad Up" to "\u2191", "D-Pad Down" to "\u2193", "D-Pad Left" to "\u2190", "D-Pad Right" to "\u2192",
        NONE to "",
    )

    fun label(button: String): String =
        if (button == NONE) I18n.get("arcade.button.none")
        else BUTTONS.firstOrNull { it.first == button }?.second ?: button

    /** One USIO function of one player (1-4), named as in the yml ("Tekken Button 1"). */
    data class Target(val player: Int, val function: String)

    /** A control as the player knows it ("Fire", "Button 3"); every target takes the same button.
     *  [textKey] is its name's string key; a "%d" in it takes [number]. */
    data class Action(val key: String, val textKey: String, val targets: List<Target>, val number: Int? = null) {
        val label: String get() = I18n.get(textKey).let { if (number != null) it.format(number) else it }
    }

    /** [twoPlayer]: player 2 is the second controller and gets controls of its own ([player2]). */
    data class Game(val id: String, val name: String, val actions: List<Action>, val twoPlayer: Boolean = false)

    // Bumped on every change so the settings screen redraws.
    val revision = mutableIntStateOf(0)

    private fun both(fn: String) = listOf(Target(1, fn), Target(2, fn))
    private fun p1(fn: String) = listOf(Target(1, fn))
    private fun gunCab(fn: String) = listOf(Target(1, fn), Target(3, fn))

    private fun cabinet(players: (String) -> List<Target>) = listOf(
        Action("coin", "arcade.coin", players("Coin")),
        Action("test", "arcade.test", players("Test")),
        Action("service", "arcade.service", players("Service")),
    )

    /** A two-player cabinet: each player has a coin slot; Test and Service are the operator's. */
    private fun twoPlayerCabinet() = listOf(
        Action("coin", "arcade.coin", p1("Coin")),
        Action("test", "arcade.test", both("Test")),
        Action("service", "arcade.service", both("Service")),
    )

    /** [kind] is "stick", "lever" or "menu": arcade.stick.up and so on. */
    private fun dirs(kind: String) = listOf(
        Action("up", "arcade.$kind.up", p1("Up")),
        Action("down", "arcade.$kind.down", p1("Down")),
        Action("left", "arcade.$kind.left", p1("Left")),
        Action("right", "arcade.$kind.right", p1("Right")),
    )

    private val fighter: List<Action> =
        listOf(Action("start", "arcade.start", p1("Enter/Start"))) + dirs("stick") +
            (1..5).map { Action("b$it", "arcade.button", p1("Tekken Button $it"), number = it) } + twoPlayerCabinet()

    private val dbz: List<Action> =
        listOf(Action("start", "arcade.start", p1("Enter/Start"))) + dirs("stick") +
            (1..5).map { Action("b$it", "arcade.button", p1("Tekken Button $it"), number = it) } +
            Action("card", "arcade.cardTap", p1("Card Tapping")) + twoPlayerCabinet()

    private val gundam: List<Action> = listOf(
        Action("start", "arcade.start", p1("Enter/Start")),
    ) + dirs("lever") + listOf(
        Action("shoot", "arcade.shoot", p1("Tekken Button 1")),
        Action("melee", "arcade.melee", p1("Tekken Button 2")),
        Action("search", "arcade.search", p1("Tekken Button 3")),
        Action("costume", "arcade.costume", p1("Tekken Button 4")),
        Action("jump", "arcade.jump", p1("Tekken Button 5")),
        Action("card", "arcade.cardTap", p1("Card Tapping")),
    ) + twoPlayerCabinet()

    private val taiko: List<Action> = listOf(
        Action("donL", "arcade.donLeft", p1("Taiko Hit Center Left")),
        Action("donR", "arcade.donRight", p1("Taiko Hit Center Right")),
        Action("kaL", "arcade.kaLeft", p1("Taiko Hit Side Left")),
        Action("kaR", "arcade.kaRight", p1("Taiko Hit Side Right")),
        Action("start", "arcade.start", p1("Enter/Start")),
    ) + dirs("menu") + twoPlayerCabinet()

    // Gun games read the guns as USIO players 3 (1P) and 4 (2P); see usio.yml.
    private fun gun(extra: List<Action> = emptyList()): List<Action> = listOf(
        Action("p1fire", "arcade.p1Fire", listOf(Target(3, "Left"))),
        Action("p1start", "arcade.p1Start", listOf(Target(3, "Tekken Button 2"))),
        Action("p1alt", "arcade.p1Alt", listOf(Target(3, "Right"))),
        Action("p2fire", "arcade.p2Fire", listOf(Target(4, "Left"))),
        Action("p2start", "arcade.p2Start", listOf(Target(4, "Tekken Button 2"))),
    ) + extra + listOf(
        Action("opEnter", "arcade.opSelect", listOf(Target(3, "Enter/Start"))),
        Action("opUp", "arcade.opUp", listOf(Target(3, "Up"))),
        Action("opDown", "arcade.opDown", listOf(Target(3, "Down"))),
    ) + cabinet(::gunCab)

    private val razing: List<Action> = listOf(
        Action("fire", "arcade.fire", listOf(Target(3, "Tekken Button 2"))),
        Action("pedal", "arcade.pedal", listOf(Target(4, "Right"))),
        Action("p1start", "arcade.p1Start", listOf(Target(3, "Left"))),
        Action("opEnter", "arcade.opSelect", listOf(Target(3, "Enter/Start"))),
        Action("opUp", "arcade.opUp", listOf(Target(3, "Up"))),
        Action("opDown", "arcade.opDown", listOf(Target(3, "Down"))),
    ) + cabinet(::gunCab)

    val games: List<Game> = listOf(
        Game("T6AR00000", ArcadeGames.names.getValue("T6AR00000"), fighter, twoPlayer = true),
        Game("T6BR00000", ArcadeGames.names.getValue("T6BR00000"), fighter, twoPlayer = true),
        Game("TTT2A0000", ArcadeGames.names.getValue("TTT2A0000"), fighter, twoPlayer = true),
        Game("TTT2U0000", ArcadeGames.names.getValue("TTT2U0000"), fighter, twoPlayer = true),
        Game("DBZBR0000", ArcadeGames.names.getValue("DBZBR0000"), dbz, twoPlayer = true),
        Game("EXVSFB000", ArcadeGames.names.getValue("EXVSFB000"), gundam, twoPlayer = true),
        Game("TAIKOGRN0", ArcadeGames.names.getValue("TAIKOGRN0"), taiko, twoPlayer = true),
        Game("DE4D00000", ArcadeGames.names.getValue("DE4D00000"), gun(listOf(Action("mode3d", "arcade.mode3d", listOf(Target(3, "Tekken Button 1")))))),
        Game("DPSE00000", ArcadeGames.names.getValue("DPSE00000"), gun()),
        Game("SZAKB0000", ArcadeGames.names.getValue("SZAKB0000"), gun()),
        Game("RZST00000", ArcadeGames.names.getValue("RZST00000"), razing),
    )

    fun game(id: String?): Game? = games.firstOrNull { it.id.equals(id, ignoreCase = true) }

    private const val P2 = "p2."

    /** Player 2's own copies of [g]'s player 1 controls (key "p2.<key>"); empty for a one-player game.
     *  Each follows player 1's choice until player 2 has one of its own. */
    fun player2(g: Game): List<Action> =
        if (!g.twoPlayer) emptyList()
        else g.actions.filter { a -> a.targets.all { it.player == 1 } }
            .map { a -> a.copy(key = P2 + a.key, targets = a.targets.map { it.copy(player = 2) }) }

    private fun allActions(g: Game) = g.actions + player2(g)

    /** The player 1 control a player 2 copy follows, or null. */
    private fun followed(g: Game, actionKey: String): Action? =
        if (!actionKey.startsWith(P2)) null else g.actions.firstOrNull { it.key == actionKey.removePrefix(P2) }

    // --- the player's choices (prefs) ---

    private fun prefKey(gameId: String, actionKey: String) = "$PREF_PREFIX$gameId.$actionKey"

    fun override(gameId: String, actionKey: String): String? =
        MainActivityRuntime.prefs.getString(prefKey(gameId, actionKey), null)

    fun hasOverrides(gameId: String): Boolean =
        game(gameId)?.let { g -> allActions(g).any { override(gameId, it.key) != null } } == true

    fun set(gameId: String, actionKey: String, button: String?) {
        MainActivityRuntime.prefs.edit {
            if (button == null) remove(prefKey(gameId, actionKey)) else putString(prefKey(gameId, actionKey), button)
        }
        revision.intValue++
    }

    fun reset(gameId: String) {
        val g = game(gameId) ?: return
        MainActivityRuntime.prefs.edit { allActions(g).forEach { remove(prefKey(gameId, it.key)) } }
        revision.intValue++
    }

    // --- the shipped layout ---

    private val shipped = HashMap<String, List<Pair<String, LinkedHashMap<String, String>>>>()

    /** The game's own shipped file when it has one, otherwise the shared usio.yml. */
    private fun shippedAsset(context: Context, gameId: String): String {
        val own = "usio_$gameId.yml"
        val names = context.assets.list(ASSET_DIR).orEmpty()
        return if (own in names) own else "usio.yml"
    }

    private fun parse(text: String): List<Pair<String, LinkedHashMap<String, String>>> {
        val out = mutableListOf<Pair<String, LinkedHashMap<String, String>>>()
        text.lines().forEach { line ->
            if (line.isBlank()) return@forEach
            if (!line.startsWith(" ")) {
                out += line.trim().removeSuffix(":") to LinkedHashMap()
            } else {
                val i = line.indexOf(": ")
                if (i > 0 && out.isNotEmpty()) out.last().second[line.substring(0, i).trim()] = line.substring(i + 2).trim()
            }
        }
        return out
    }

    private fun shippedLayout(context: Context, gameId: String): List<Pair<String, LinkedHashMap<String, String>>> =
        shipped.getOrPut(gameId) {
            val text = context.assets.open("$ASSET_DIR/${shippedAsset(context, gameId)}").use { String(it.readBytes()) }
            parse(text)
        }

    /** What an action is on by default, e.g. "LT / X / A": the shipped layout, or for a player 2
     *  control, player 1's choice when there is one. */
    fun shippedLabel(context: Context, gameId: String, action: Action): String {
        game(gameId)?.let { g -> followed(g, action.key) }?.let { p1 -> override(gameId, p1.key)?.let { return label(it) } }
        val t = action.targets.first()
        val player = shippedLayout(context, gameId).firstOrNull { it.first == "Player ${t.player}" }?.second ?: return "?"
        val bound = listOfNotNull(player[t.function], player["${t.function} 2"], player["${t.function} 3"])
            .filter { it != NONE }
            .ifEmpty { listOf(player[t.function] ?: NONE) }
        return bound.joinToString(" / ") { label(it) }
    }

    /** The pad button (yml name) an action is on now: the player's choice, else the shipped one. Null when unbound. */
    fun boundButton(context: Context, gameId: String, actionKey: String): String? {
        val g = game(gameId) ?: return null
        val action = allActions(g).firstOrNull { it.key == actionKey } ?: return null
        override(gameId, actionKey)?.let { return it.takeIf { b -> b != NONE } }
        followed(g, actionKey)?.let { p1 -> override(gameId, p1.key)?.let { return it.takeIf { b -> b != NONE } } }
        val t = action.targets.first()
        val player = runCatching { shippedLayout(context, gameId) }.getOrNull()
            ?.firstOrNull { it.first == "Player ${t.player}" }?.second ?: return null
        return player[t.function]?.takeIf { it != NONE }
    }

    /** The buttons an action is on in the shipped layout; the first is the one built into romset 3.0. */
    private fun shippedButtons(context: Context, gameId: String, action: Action): List<String> {
        val t = action.targets.first()
        val player = shippedLayout(context, gameId).firstOrNull { it.first == "Player ${t.player}" }?.second ?: return emptyList()
        return listOfNotNull(player[t.function], player["${t.function} 2"], player["${t.function} 3"]).filter { it != NONE }
    }

    /**
     * Romset 3.0 ([PadRemap]): button pressed on pad [port] to the buttons the game should get, or empty
     * when they are all the same. A built-in button whose control was moved elsewhere gives nothing.
     */
    fun padMap(context: Context, gameId: String, port: Int): Map<String, Set<String>> {
        val g = game(gameId) ?: return emptyMap()
        val actions = when {
            port == 0 -> g.actions
            port == 1 && g.twoPlayer -> player2(g) + g.actions.filter { a -> a.targets.any { it.player == 2 } }
            else -> return emptyMap()
        }
        val out = LinkedHashMap<String, MutableSet<String>>()
        val builtIn = LinkedHashSet<String>()
        actions.forEach { action ->
            val shipped = shippedButtons(context, g.id, action)
            val target = shipped.firstOrNull() ?: return@forEach
            builtIn += target
            val choice = override(g.id, action.key) ?: followed(g, action.key)?.let { override(g.id, it.key) }
            val pressed = if (choice == null) shipped else listOf(choice).filter { it != NONE }
            pressed.forEach { out.getOrPut(it) { LinkedHashSet() } += target }
        }
        builtIn.forEach { out.getOrPut(it) { LinkedHashSet() } }
        return if (out.all { (from, to) -> to == setOf(from) }) emptyMap() else out
    }

    /**
     * Before a boot (and after each change): write `usio_<ID>.yml` for the game in [bootPath].
     * Without choices a game that ships its own file gets that file back, and any other game's
     * file is removed so the core falls back to the shipped usio.yml. The same for romset 3.0, whose
     * choices go through [PadRemap].
     */
    fun apply(context: Context, configDir: File, bootPath: String, romset: String? = null) {
        val g = game(ArcadeGames.idInPath(bootPath)) ?: return
        runCatching {
            val file = File(configDir, "usio_${g.id}.yml")
            val asset = shippedAsset(context, g.id)
            if (romset == Romset.V3 || !hasOverrides(g.id)) {
                if (asset == "usio.yml") {
                    if (file.isFile) file.delete()
                } else {
                    context.assets.open("$ASSET_DIR/$asset").use { input -> file.outputStream().use { input.copyTo(it) } }
                }
                return
            }
            val layout = shippedLayout(context, g.id).map { (name, keys) -> name to LinkedHashMap(keys) }
            val changed = mutableListOf<String>()
            // Player 1's choices first; player 2's own copies then replace what they follow.
            allActions(g).forEach { action ->
                val button = override(g.id, action.key) ?: return@forEach
                changed += "${if (action.key.startsWith(P2)) "P2 " else ""}${action.label}=${label(button)}"
                // A player 1 choice is player 2's too until player 2 picks its own.
                val follower = player2(g).firstOrNull { it.key == P2 + action.key }?.takeIf { override(g.id, it.key) == null }
                (action.targets + follower?.targets.orEmpty()).forEach { t ->
                    val player = layout.firstOrNull { it.first == "Player ${t.player}" }?.second ?: return@forEach
                    player[t.function] = button
                    player["${t.function} 2"] = NONE
                    player["${t.function} 3"] = NONE
                }
            }
            file.writeText(buildString {
                layout.forEach { (name, keys) ->
                    append(name).append(":\n")
                    keys.forEach { (k, v) -> append("  ").append(k).append(": ").append(v).append('\n') }
                }
            })
            ArcadePack.log(configDir, "Arcade Controls: ${g.id} uses the player's buttons (${changed.joinToString()})")
        }.onFailure { ArcadePack.log(configDir, "Arcade Controls: writing usio_${g.id}.yml FAILED: ${it.message}") }
    }
}
