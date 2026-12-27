package com.armsx3

import android.content.Context
import com.armsx3.core.ARMSX3
import java.io.File

/**
 * Sailor Zombie is a 30 fps game that leaves half of its waiting to the PS3's flip. Frame Limit Auto does not
 * wait there, so the game ran at double speed; one changed word makes it do all the waiting itself. With PS3
 * Native the flip does wait, and the same word would slow the game to 20 fps. So the word follows the player's
 * Frame Limit at each start. Newer romset 3.0 programs have it inside: for those it is put back for PS3 Native.
 *
 * The patches are made by tools/arcade/gen_szakb_patches.py, matched to the game's programs by hash.
 *
 * From cAmSX3 by Psy3d (https://github.com/Psy3d/cAmSX3).
 */
object SailorZombiePace {
    const val ID = "SZAKB0000"
    const val QUEUES = "Arcade: idle SPUs sleep (job queues without busy waiting)"
    const val PACE = "Arcade: the game's own 30 fps with Frame Limit Auto"
    const val NATIVE = "Arcade: the game's own 30 fps with PS3 Native"

    /** Programs as the game shipped: 2.0, and 3.0 before 2026-12-25. */
    val old = listOf(
        "PPU-c96ab67147fe37d736bc1c08b11f2a5cdd37bb5a",
        "PPU-e580c9109fa424baba6c92c2fcba0d364ee1fcde",
        "PPU-6430e85aa719a293fdac47a8fbcb38ed878d961b",
        "PPU-af53d92c66b78a7819a5c67d664be5fa6deb3cc7",
        "PPU-b0754e4d6eb34d3b09504e1e90355e7dd0859e9c",
        "PPU-739736da6156a7f702795ab860fc782f06b4bfae",
        "PPU-f408ade54655854ea1da7ccc78708543bfcfa139",
    )

    /** 3.0 programs from 2026-12-25 on, with both changes inside. */
    val new = listOf(
        "PPU-9c9c39c7393fc42af35ab2b6a5aa0952da00d327",
        "PPU-1f40d543cdd3257dfd537f828646c0a850259aea",
        "PPU-3a06abcc6f4cf99f1c9b63007daa6e04325152a1",
        "PPU-e11a0f4455f926e95ab3efc69d2facdd84471f6b",
        "PPU-c7e731bc7f9ff9562d50dafab318f5f87b1242b5",
    )

    private const val KEY = "arcade.szakb.pace"

    private val LIMIT = Regex("(?m)^\\s+Frame limit:\\s*\"?([^\"\\r\\n]*?)\"?\\s*$")

    /**
     * Whether the game will start with PS3 Native. Read from the files the core loads at boot, the game's own
     * over the global one: the core's live value can still be the last game's.
     */
    fun isNative(config: File): Boolean =
        listOf("custom_configs/config_$ID.yml", "config.yml").firstNotNullOfOrNull { name ->
            runCatching { LIMIT.find(File(config, name).readText())?.groupValues?.get(1) }.getOrNull()
        } == "PS3 Native"

    /** (hash, patch, on) for a Frame Limit. */
    fun wanted(native: Boolean): List<Triple<String, String, Boolean>> =
        old.map { Triple(it, PACE, !native) } + new.map { Triple(it, NATIVE, native) }

    /**
     * Before the core reads the patches, after Ps3PatchRepo.ensureBundledPatches and the settings push.
     * Writes only when the Frame Limit changed to or from PS3 Native, so a patch the player switched
     * off by hand stays off until then.
     */
    fun beforeBoot(context: Context, config: File, target: String) {
        if (ArcadeGames.idInPath(target) != ID) return
        val native = isNative(config)
        val state = if (native) "native" else "auto"
        val prefs = context.getSharedPreferences("ARMSX2", Context.MODE_PRIVATE)
        if (prefs.getString(KEY, null) == state) return
        val ok = wanted(native).map { (hash, name, on) ->
            runCatching { ARMSX3.instance.patchSetEnabled(hash, name, ID, "All", on) }.getOrDefault(false)
        }.all { it }
        android.util.Log.i("ARMSX3", "Sailor Zombie pace: $state, ok=$ok")
        if (ok) prefs.edit().putString(KEY, state).apply()
    }
}
