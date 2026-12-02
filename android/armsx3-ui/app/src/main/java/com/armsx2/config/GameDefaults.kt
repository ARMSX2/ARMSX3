package com.armsx2.config

import com.armsx3.core.ARMSX3

/**
 * Per-title core settings that a game needs to run, keyed by serial.
 *
 * These are workarounds for emulation bugs, not preferences: a title that will not get past
 * its own boot without one is not something a user should have to find out about on Discord
 * and then hand-edit config.yml for. RPCS3 desktop carries the same idea in its per-game
 * configs.
 *
 * Applied at boot BEFORE [CoreSettingOverrides], so anything the user set on the All Core
 * Settings screen still wins. They are a floor, not a ceiling.
 *
 * Values are JSON-encoded exactly as settingsSet expects: bare for numbers and bools,
 * quoted for enums and strings.
 */
object GameDefaults {

    private val BY_SERIAL: Map<String, Map<String, String>> = mapOf(
        // Uncharted 3. Dies on its own "PS3 application has crashed" path; skipping the
        // trap gets it past that. Confirmed on device by a tester, who found it by setting
        // the node by hand. Every serial RPCS3's patch file lists for the game: the discs,
        // the Game of the Year editions and the PSN releases.
        "BCUS98233" to mapOf("Core@@Stub PPU Traps" to "1"),
        "BCES01175" to mapOf("Core@@Stub PPU Traps" to "1"),
        "BCES01176" to mapOf("Core@@Stub PPU Traps" to "1"),
        "BCJS37004" to mapOf("Core@@Stub PPU Traps" to "1"),
        "BCAS25009" to mapOf("Core@@Stub PPU Traps" to "1"),
        "BCUS99086" to mapOf("Core@@Stub PPU Traps" to "1"),
        "BCES01670" to mapOf("Core@@Stub PPU Traps" to "1"),
        "BCES01692" to mapOf("Core@@Stub PPU Traps" to "1"),
        "BCAS25014" to mapOf("Core@@Stub PPU Traps" to "1"),
        "NPUA80858" to mapOf("Core@@Stub PPU Traps" to "1"),
        "NPEA00422" to mapOf("Core@@Stub PPU Traps" to "1"),

        // God of War: Ascension: Stub PPU Traps 1, as for Uncharted 3. At 0 a PPU trap stops
        // the game ("PPU Trap!"); at 1 the trapping instruction is skipped and the game carries
        // on (ppu_trap in PPUThread.cpp). Every serial RPCS3's patch file lists for the game:
        // the discs (US, EU, Asia, JP) and the PSN releases (US, EU, Asia).
        "BCUS98232" to mapOf("Core@@Stub PPU Traps" to "1"),
        "BCES01741" to mapOf("Core@@Stub PPU Traps" to "1"),
        "BCES01742" to mapOf("Core@@Stub PPU Traps" to "1"),
        "BCAS25016" to mapOf("Core@@Stub PPU Traps" to "1"),
        "BCJS37008" to mapOf("Core@@Stub PPU Traps" to "1"),
        "NPUA80918" to mapOf("Core@@Stub PPU Traps" to "1"),
        "NPEA00445" to mapOf("Core@@Stub PPU Traps" to "1"),
        "NPHA80258" to mapOf("Core@@Stub PPU Traps" to "1"),

        // Yakuza: Dead Souls. Runs at 1fps with FIFO reordering on -- not slowly, but in
        // one-second steps: the RSX blocks on nv406e::semaphore_acquire until the wait times
        // out, draws, and does it again. 145 timeouts in one session, all on semaphore
        // 0x50300FE0, while the GPU itself was doing 3.06 ms of work per frame. The acquire
        // consistently outruns the release that should satisfy it -- awaited 0x68 against a
        // last_observed of 0x60 -- from the very first frame onward.
        //
        // Turning the flattener off clears it completely and the game boots and plays.
        //
        // Cause not established. The obvious candidate does not hold: flattening_helper only
        // drops registers marked always_ignore, and that set is four INVALIDATE methods with
        // no semaphore among them -- a semaphore release hits the default branch and flushes
        // the batch, which is the safe path. So this is an empirical per-title workaround
        // rather than a fix, and the real mechanism is still open.
        //
        // The other two are for a SECOND failure, further in: the FIFO desyncs and reads a RET
        // with an empty call stack -- 19 of them in one session, last cmd 0x20000 every time --
        // recover_fifo() resets it each time, and eventually gives up and kills the RSX thread
        // outright ("Dead FIFO commands queue state"). The game then sits at 0 fps with audio
        // still playing perfectly, because everything except the renderer is still alive. The
        // stray semaphore acquires that time out alongside it are downstream of the same thing:
        // a desynced FIFO never runs the release that would satisfy them.
        //
        // These two are what the fatal message itself recommends, and they work. Which of the
        // two is doing the work is not established -- both were changed at once and the game
        // has not been A/B'd since -- so both are kept. Ordered & Atomic is the likelier of the
        // pair given the symptom, and both cost performance, which is why they are scoped to
        // this title rather than turned on globally.
        "BLUS30826" to mapOf(
            "Video@@Disable FIFO Reordering" to "true",
            "Core@@RSX FIFO Fetch Accuracy" to "\"Ordered & Atomic\"",
            "Video@@Driver Wake-Up Delay" to "20",
        ),
        "NPUB31509" to mapOf(
            "Video@@Disable FIFO Reordering" to "true",
            "Core@@RSX FIFO Fetch Accuracy" to "\"Ordered & Atomic\"",
            "Video@@Driver Wake-Up Delay" to "20",
        ),

        // Ridge Racer 7: the second Yakuza failure above, so the two settings that cleared it.
        // A 1.7.4 log from a Dimensity 9500 (12-01) ends a race, starts the next load and
        // within 42 ms logs 20 "FIFO error: possible desync event", then "Dead FIFO commands
        // queue state". The GET it gave up at is one word into a command, on the argument of a
        // SET_TEXTURE_FILTER, reached through a jump and a semaphore acquire that are no longer
        // in memory there: the RSX ran command buffer contents the game had already rewritten.
        // The same tester's other runs freeze on a loading screen with the audio going on,
        // which is how the renderer dying looks. No semaphore timeouts in that log, so the
        // FIFO reordering switch Yakuza needed for its first failure is left alone.
        //
        // Not yet confirmed on RR7. The discs (EU, US, JP) and the PSN 3D release, the four
        // serials RPCS3's config database gives the same entry.
        "BCES00009" to mapOf(
            "Core@@RSX FIFO Fetch Accuracy" to "\"Ordered & Atomic\"",
            "Video@@Driver Wake-Up Delay" to "20",
        ),
        "BLUS30001" to mapOf(
            "Core@@RSX FIFO Fetch Accuracy" to "\"Ordered & Atomic\"",
            "Video@@Driver Wake-Up Delay" to "20",
        ),
        "BLJS10001" to mapOf(
            "Core@@RSX FIFO Fetch Accuracy" to "\"Ordered & Atomic\"",
            "Video@@Driver Wake-Up Delay" to "20",
        ),
        "NPUB30457" to mapOf(
            "Core@@RSX FIFO Fetch Accuracy" to "\"Ordered & Atomic\"",
            "Video@@Driver Wake-Up Delay" to "20",
        ),
    )

    /**
     * Stock value for every path any title here can set.
     *
     * Required, not decorative. The Android port keeps ONE global config.yml, and settingsSet
     * saves every value it is given into it. So a value written for one game stays written for
     * the next one.
     *
     * [apply] used to return early for a title with no entry, writing nothing. Booting
     * Uncharted 3 therefore set Core@@Stub PPU Traps to 1 and left it there, and every game
     * launched afterwards ran with a PPU that silently skips an instruction on any trap
     * instead of stopping. Nothing on screen said so, and nothing else writes that node: it
     * is not in the curated push, and CoreSettingOverrides only replays paths a user
     * explicitly recorded.
     *
     * Anything added to [BY_SERIAL] must gain its upstream default here.
     */
    private val STOCK: Map<String, String> = mapOf(
        // system_config.h: cfg::_int<-64, 64> stub_ppu_traps{ this, "Stub PPU Traps", 0, true }
        "Core@@Stub PPU Traps" to "0",
        // system_config.h: cfg::_bool disable_FIFO_reordering{ this, "Disable FIFO Reordering", false }
        "Video@@Disable FIFO Reordering" to "false",
        // system_config.h: fifo_setting rsx_fifo_accuracy{ this, "RSX FIFO Fetch Accuracy", rsx_fifo_mode::atomic }
        "Core@@RSX FIFO Fetch Accuracy" to "\"Atomic\"",
        // system_config.h: cfg::uint<0, 16667> driver_wakeup_delay{ this, "Driver Wake-Up Delay", 0, true }
        "Video@@Driver Wake-Up Delay" to "0",
    )

    /**
     * Hostnames a title can only reach through a community server, keyed by serial.
     *
     * Merged into the Hostname redirects setting by [withTitleRedirects] instead of written
     * like [BY_SERIAL]. That node is a curated setting the user edits on the RPCN tab, and
     * applyTo pushes it on every apply, so another title never inherits these and nothing needs
     * a [STOCK] value to undo them; a stock value would in fact wipe the user's own redirects.
     */
    private val REDIRECTS_BY_SERIAL: Map<String, Map<String, String>> = run {
        // Demon's Souls. Sony shut the official servers down in 2018 and the domains lapsed:
        // c.demons-souls.com now resolves to a parked page, and the game waits 30 seconds on
        // port 18000 there and gives up, with RPCN itself logged in fine. The community server
        // is The Archstones; these are the redirects its server page gives for RPCS3
        // (thearchstones.com/serverinfo.html). If the server moves, this address is the fix.
        val archstones = "206.189.232.242"
        val demonsSouls = listOf(
            "ds-eu-c.scej-online.jp", "ds-eu-g.scej-online.jp",
            "c.demons-souls.com", "g.demons-souls.com",
            "cmnap.scej-online.jp", "demons-souls.scej-online.jp",
        ).associateWith { archstones }
        // Discs (US, EU, JP, Asia), then PSN (US, EU, JP).
        listOf(
            "BLUS30443", "BLES00932", "BCJS30022", "BCAS20071",
            "NPUB30910", "NPEB01202", "NPJA00102",
        ).associateWith { demonsSouls }
    }

    /**
     * [userList] (host=address pairs joined by &&) with this title's community-server redirects
     * added for every host the user has not redirected themselves. Theirs wins per host.
     */
    fun withTitleRedirects(userList: String, serial: String?): String {
        val redirects = REDIRECTS_BY_SERIAL[serial?.uppercase()?.trim().orEmpty()] ?: return userList
        val entries = userList.split("&&").map { it.trim() }.filter { it.isNotEmpty() }
        val named = entries.map { it.substringBefore('=').trim().lowercase() }.toSet()
        val added = redirects.filterKeys { it.lowercase() !in named }.map { (host, address) -> "$host=$address" }
        if (added.isNotEmpty()) android.util.Log.i("ARMSX3", "game default for $serial: ${added.size} host redirects")
        return (entries + added).joinToString("&&")
    }

    fun forSerial(serial: String?): Map<String, String> =
        BY_SERIAL[serial?.uppercase()?.trim().orEmpty()].orEmpty()

    /** True when this title has known-required overrides, for surfacing in the UI. */
    fun has(serial: String?): Boolean = forSerial(serial).isNotEmpty()

    /**
     * Push this title's required settings. Batched, since each settingsSet otherwise
     * serialises the whole config and writes it out.
     */
    fun apply(serial: String?) {
        // Every managed path is written on every boot, this title's value where it has one
        // and the stock value where it does not. Returning early for a title with no entry
        // is what let Uncharted 3's Stub PPU Traps follow the user into every other game;
        // see [STOCK]. A workaround for one title must not become a setting for all of them.
        val settings = STOCK + forSerial(serial)

        runCatching { ARMSX3.instance.settingsBeginBatch() }
        try {
            settings.forEach { (path, value) ->
                runCatching { ARMSX3.instance.settingsSet(path, value) }
                val why = if (forSerial(serial).containsKey(path)) "game default for $serial" else "stock"
                android.util.Log.i("ARMSX3", "$why: $path = $value")
            }
        } finally {
            runCatching { ARMSX3.instance.settingsEndBatch() }
        }
    }
}
