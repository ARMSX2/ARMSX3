package com.armsx2.config

import androidx.core.content.edit
import com.armsx2.runtime.MainActivityRuntime
import com.armsx3.core.ARMSX3
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * RPCS3's per-title recommended settings, fetched from its config database.
 *
 * This is the same database the desktop build offers under "Download Config Database": a
 * curated set of settings that make specific titles work, maintained by the RPCS3 project.
 * The core already knows how to use it. Emulator::Load asks for a title's config through
 * the get_database_config callback and passes it to BootGame as db_config, which layers it
 * under the user's own settings.
 *
 * Desktop does the download and the JSON parsing in Qt, which is not part of this build, so
 * that half lives here. The response is
 *
 *     { "return_code": 0, "games": { "BLUS30443": { "config": "<yaml>" }, ... } }
 *
 * and is split into one file per title under config/config_db/, which is all the native
 * callback then has to read.
 *
 * Splitting rather than keeping the blob whole is deliberate: the callback runs on the boot
 * path, and re-parsing a database of every PS3 game to find one entry would be wasteful.
 */
object ConfigDatabase {
    private const val URL_V1 = "https://api.rpcs3.net/config/?api=v1"
    private const val KEY_UPDATED = "configDb.updatedAt"
    private const val KEY_COUNT = "configDb.titleCount"
    private const val KEY_FORMAT = "configDb.formatVersion"
    private const val KEY_ENABLED = "configDb.enabled"

    /** Bump to discard already-split configs, e.g. after changing [UNSAFE_ON_ANDROID]. */
    private const val FORMAT_VERSION = 3

    /**
     * Settings from the database that must not be applied on this port.
     *
     * The database is maintained against desktop RPCS3. A setting that is merely a tuning
     * choice there can be broken or unimplemented here, and the entries are per-title, so a
     * bad one silently breaks exactly the game it was supposed to help.
     *
     * Matched on the setting name, which is the part before the colon in the YAML. The rest
     * of the entry is kept: these files are mostly LLE library lists and buffer settings,
     * which are the reason the database is worth having.
     *
     * Keep this to settings with EVIDENCE, not suspicion. Every entry should name what broke.
     */
    private val UNSAFE_ON_ANDROID = setOf(
        // Max SPURS Threads: a workaround for LOW-CORE-COUNT DESKTOPS, which no Android device is.
        //
        // Its own tooltip says it "may improve performance ... especially on systems with limited
        // number of hardware threads". Every ARMSX3 device has 8 cores -- armv8.1-a is the compile
        // floor, so nothing weaker can run this at all -- and capping SPURS below that starves the
        // job chain instead of helping it.
        //
        // Measured on Sonic Unleashed (BLUS30244), Snapdragon 8 Elite: the database forces 3, and
        // uncapping to 6 took the problem hub area from 11.1 to 19.1 fps, with useful SPU work
        // rising 27% -> 37%. Nothing else in the entry mattered; this one value was serialising
        // the primary SPURS chain.
        //
        // 19 of the database's 2194 titles set this (12 at 3, 7 at 4), so the blast radius is
        // small and it is wrong for all of them on this platform for the same structural reason.
        // Only Unleashed was measured, and the tooltip does warn the cap is sometimes load-bearing
        // against crashes -- if a title in that list regresses, this is the entry to revisit.
        "Max SPURS Threads",

        // "Multithreaded RSX" was listed here on the belief that it froze
        // Minecraft. It did not: the freeze was Accurate SPU DMA plus Accurate Cache Line
        // Stores turning every SPU DMA into an atomic reservation store, and it reproduced
        // with Multithreaded RSX off and an empty database. Multithreaded RSX is a real
        // upstream feature backed by the RSXOffload thread, not a desktop-only path, so
        // there was never evidence against it. Use the enable toggle to A/B the database
        // rather than denying a setting on suspicion.
    )

    /**
     * Settings that are fine in general but have specific VALUES that are wrong on a handheld.
     *
     * Separate from UNSAFE_ON_ANDROID because denying the whole setting would throw away the
     * useful values with the harmful one. Matched on name AND value; anything not listed is kept.
     */
    private val UNSAFE_VALUES_ON_ANDROID = mapOf(
        // Frame limit "Off" and "Infinite" both uncap the presented frame rate entirely.
        //
        // RSXThread.cpp resolves both to limit = 0., which skips the pacing block outright:
        // "Off" via `case frame_limit_type::none` (only when Max CPU Preempt Count is 0, which is
        // the default and the shipped value), and "Infinite" via `case frame_limit_type::infinite`.
        //
        // Measured on Minecraft: PlayStation(R)3 Edition (BLUS31426), Snapdragon 8 Elite: the
        // database sets "Off" and the game ran at roughly 1000 fps. On a desktop that is a
        // reasonable thing to recommend. On a handheld it is a hot SoC, a flat battery, and the
        // "games running too fast" reports.
        //
        // 11 of the database's 2195 titles are affected (5 "Off", 6 "Infinite"). Dropping the line
        // falls back to the global Frame limit, which is Auto -> vblank_rate -> 60.
        //
        // "PS3 Native" also resolves to limit = 0. but is NOT listed: it has its own pacing path
        // further down the same function and is the only mode that honours the game's own
        // cellGcmSetFlipMode(VSYNC) request, which titles that pace themselves to 30 fps need.
        "Frame limit" to setOf("Off", "Infinite"),
    )

    /**
     * ARMSX3's own per-title settings, layered on top of whatever the RPCS3 database says.
     *
     * The upstream database is maintained against desktop, where some of our problems do not
     * exist, so there is nowhere upstream to put a fix that is specific to this port. These are
     * applied whether or not the database was ever downloaded, and re-applied after every
     * refresh -- refresh() clears the directory first, so anything written once would not
     * survive it.
     *
     * Keep this SMALL and evidenced. Every entry names the issue it answers.
     */
    private val LOCAL_OVERRIDES: Map<String, String> = mapOf(
        // Tales of Symphonia Chronicles: reported running at 60fps when the game targets 30,
        // with battles playing at double speed (issue #77).
        //
        // PS3 Native is the only Frame limit mode that honours the game's own
        // cellGcmSetFlipMode(CELL_GCM_DISPLAY_VSYNC); every other mode flips immediately, so a
        // title that paces itself by flipping on alternate vblanks free-runs to the 60 cap.
        //
        // The risk if this is ever wrong for a title: PS3 Native applies NO limit when the game
        // does not request vsync, so it would run unbounded instead of capped. Only add a serial
        // here once someone has confirmed the mode helps on that game.
        // US, EU and the two Asian discs. RPCS3's database covers only the first two.
        "BLUS31172" to "Video:\n  Frame limit: PS3 Native\n",
        "BLES01864" to "Video:\n  Frame limit: PS3 Native\n",
        "BLAS50687" to "Video:\n  Frame limit: PS3 Native\n",
        "BLAS50653" to "Video:\n  Frame limit: PS3 Native\n",

        // Daytona USA (GitHub #410): the road and cars flicker with the vertex cache on. RPCS3's
        // forum fix for the US and EU releases, at default resolution and any scale: Disable
        // Vertex Cache, and Frame limit PS3 Native. Resolution pinned to that default: a tester's
        // 720x576 kept the flicker (and put the EU release in its 25 fps PAL mode in races), and
        // 1280x720 fixed it.
        "NPUB30493" to "Video:\n  Resolution: 1280x720\n  Frame limit: PS3 Native\n  Disable Vertex Cache: true\n",
        "NPEB00630" to "Video:\n  Resolution: 1280x720\n  Frame limit: PS3 Native\n  Disable Vertex Cache: true\n",

        // Tales of Graces f (issue #210): the database's PS3 Native holds the field at 30 but lets battle
        // drop to 30 to 50 fps, where the PS3 holds 60, since a frame that misses its vblank by a little
        // waits a whole extra one. At 60 battle holds 60, and the bundled "Field at 30 fps with a 60 fps
        // limit" patch keeps the field at 30 and normal speed. Tied to the patch: without it the field
        // runs at 60 and double speed here.
        "BLUS30903" to "Video:\n  Frame limit: 60\n",

        // J-Stars Victory VS+: Shader Precision High. On the Android default, Low, a battle draws
        // nothing: the game keeps presenting at 50 fps with its music playing, but every frame is
        // black, while the menus draw fine. Half-precision math in the battle's shaders is the
        // difference; High draws the battle (BLUS31519, Odin 3, Turnip, 2026-10-24). EU (BLES02136)
        // and JP (BLJS10257) run the same game, and High is the accurate setting, so it cannot hurt
        // them. A Shader Precision set for the game itself still wins.
        "BLUS31519" to "Video:\n  Shader Precision: High\n",
        "BLES02136" to "Video:\n  Shader Precision: High\n",
        "BLJS10257" to "Video:\n  Shader Precision: High\n",

        // Helldivers: the database forces the PPU interpreter because the recompiler hung it on a
        // black screen (RPCS3 issue #5831). The hang was LuaJIT's integer arithmetic on
        // mullwo./subfo. and bso, whose overflow flag the recompiler never set correctly; fixed in
        // the translator, after which the game goes in-game on the recompiler at 60 fps against
        // 36 on the interpreter (Odin 3, 2026-09-17).
        "NPUA80930" to "Core:\n  PPU Decoder: Recompiler (LLVM)\n",

        // Don't Starve: Giant Edition, forced to the interpreter for the same reason and fixed by
        // the same overflow flag work. Goes in-game on the recompiler at its 30 fps cap
        // (Odin 3, 2026-09-17).
        "NPUB31590" to "Core:\n  PPU Decoder: Recompiler (LLVM)\n",

        // Killzone 3: the database turns Write Color Buffers on so RPCS3's SPU MLAA pass can read
        // each frame back from memory. The "Disable MLAA (Post-processing on SPU)" patch, bundled
        // on for this title since 4009bb5551, removes that pass, and the RPCS3 wiki says the
        // setting is only needed without the patch. Off skips the readback of every color buffer.
        // Tied to the patch: anyone who turns the patch off needs this back on.
        //
        // Preferred SPU Threads pinned to 0 (Auto), issue #151. A tester running it at 3 froze at
        // the same spot every time, as the prologue streams in the factory approach: SPU jobs read
        // a structure the game had already freed and overwrote SPURS kernel code at LS 0x28e0.
        // Capping how many SPU threads run at once makes jobs run late, which is what exposes that
        // race. Back on 0 he got through, and the crash never appeared in 38 of our own runs at 0.
        // Pinned here, per title, so a global 3 cannot bring it back.
        //
        // Fence Poll Completion Markers (Video/Vulkan; off elsewhere). On the Turnip build measured
        // (Mesa 26.3.0-devel; Mesa main now polls) a zero-timeout fence poll waits for the fence
        // instead of answering. With frame generation on, the RSX thread slept in the poll it makes
        // after every flip until the GPU had finished the frame, while the game's next commands were
        // already queued. With the markers, a poll of a command buffer the GPU has not reached
        // answers "not yet" without asking the driver. Campaign, frame generation x2, off -> on:
        // [to be measured on current master, alternated runs].
        //
        // SPU Inline Interrupt Idioms on (Core; off elsewhere). The game's SPU code wraps its DMA
        // sequences in bid/bie, and without the setting the code after each one runs as a function
        // of its own, reached through the dispatcher: in one of its SPU function lists, 4,206 of
        // 10,264 functions begin right after one. Campaign, steady state, off -> on: [to be
        // measured on current master, alternated runs]. The bie half needs SPU Block Size Mega,
        // which RPCS3's database entry for the game sets. Both contributed by k1r4ct (issue #281).
        "BCUS98234" to "Video:\n  Write Color Buffers: false\n  Vulkan:\n    Fence Poll Completion Markers: true\nCore:\n  Preferred SPU Threads: 0\n  SPU Inline Interrupt Idioms: true\n",
        "BCES01007" to "Video:\n  Write Color Buffers: false\n  Vulkan:\n    Fence Poll Completion Markers: true\nCore:\n  Preferred SPU Threads: 0\n  SPU Inline Interrupt Idioms: true\n",

        // Spider-Man: Web of Shadows: Accurate SPU Reservations off.
        //
        // With it on, the SPURS kernel's own atomics on its control block (swap, compare-and-swap
        // and decrement helpers at LS 0x0221c / 0x01e68 / 0x01f28, each changing one quadword)
        // take vm::writer_lock about 550,000 times a second, and each one stops every PPU thread.
        // Off, they take the SPURS shortcut and the one-quadword path from RPCS3 PR #19568: about
        // 1,400 barriers a second, long writer_lock stalls down from 50-75 ms to 1.6 ms per second
        // of play, and the game runs clearly smoother swinging through the city (Odin 3, 09-29).
        //
        // Off is off-spec and has broken other titles (see ConfigStore KEY_PERGAME_RSV_CLEARED), so
        // it is this title only, and the per-game database toggle takes it back.
        "BLUS30218" to "Core:\n  Accurate SPU Reservations: false\n",

        // The Elder Scrolls V: Skyrim: Accurate SPU Reservations off, for the same reason as Web of
        // Shadows.
        //
        // With it on, the SPURS kernel's stores to its control block (LS 0x011e4, 0x00660, 0x01238,
        // 0x00c24) take vm::writer_lock about 380,000 times a second in busy scenes: 48 ms of PPU
        // waits a second, single waits up to 36 ms. Off, about 21,000 a second, 18 ms, longest 7 ms,
        // and the game plays normally from the title screen through a loaded save (Odin 3, 10-27).
        // Measured on the US Legendary Edition. The original release (patched to 1.09) is the same
        // engine build, so every release gets it.
        "BLUS31202" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES01885" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES01886" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLUS30778" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES01329" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES01330" to "Core:\n  Accurate SPU Reservations: false\n",

        // Blades of Time: SPU Cache off.
        //
        // When the game's saved SPU list is built at startup, its JobMgr#1 thread reads a null
        // pointer 0.1 s after it starts (guest pc 0x002af630) and the emulator freezes. That is
        // every boot after the first, since the first one writes the list. A boot that compiles
        // SPU code as the game runs gets past it, with the PPU cache warm too (Odin 3, Turnip,
        // 10-02). Off keeps every boot on that path; the cost is SPU compile stutter early in each
        // session. The EU disc is the same game and was not tested on its own.
        "BLUS30833" to "Core:\n  SPU Cache: false\n",
        "BLES01395" to "Core:\n  SPU Cache: false\n",

        // Grand Theft Auto IV: SPU XFloat Accuracy on Approximate instead of the database's Accurate.
        //
        // The database pins Accurate because Niko falls through the world on Approximate: the
        // collision job seeds its searches with the SPU's largest float, which Approximate reads as
        // a NaN. The bundled "ARMSX3 Approximate collision fix" (Ps3PatchRepo.BUNDLED, on by default
        // for these three serials) seeds them with FLT_MAX instead, and with it the game stays on
        // the ground on Approximate (Odin 3, 10-12). Accurate costs SPU time the game is short of.
        //
        // The patch finds the job by hash, taken from BLUS30682 v01.02, which is the same executable
        // as BLUS30127 / NPUB30702 v01.08. A version without the update may carry a different job,
        // and there Approximate drops Niko through the world again; the per-game database toggle
        // takes this back. Tied to the patch: anyone who turns the patch off needs Accurate back.
        "BLUS30682" to "Core:\n  SPU XFloat Accuracy: Approximate\n",
        "BLUS30127" to "Core:\n  SPU XFloat Accuracy: Approximate\n",
        "NPUB30702" to "Core:\n  SPU XFloat Accuracy: Approximate\n",

        // 3D Dot Game Heroes: PPU Event Wake-Up Delay 35 us (upstream yahfz #19824, RPCS3 issue #4433).
        //
        // An SPU signals the PPU through an event queue when a SPURS task is done, and the PPU can
        // wake and free the task's context before the SPU has finished saving it; the late save
        // corrupts the heap and the next malloc crashes. The delay holds the woken PPU back for this
        // long. yahfz found 25 us on his PC; a tester (nassau-tk, Retroid Pocket 6) plays at 35 with
        // no freeze, 10-25, so ARMSX3 uses 35. Off (0) for every other game. Installs that cached 25
        // get this appended after it at the next start (applyLocalOverrides), and the last one wins.
        "BLUS30490" to "Core:\n  PPU Event Wake-Up Delay: 35\n",
        "BLES00875" to "Core:\n  PPU Event Wake-Up Delay: 35\n",
        "BLJM60180" to "Core:\n  PPU Event Wake-Up Delay: 35\n",
        "BLUD80019" to "Core:\n  PPU Event Wake-Up Delay: 35\n",
        // Metal Gear Rising: Revengeance: Accurate SPU DMA on, so an SPU reads each 128-byte line of the
        // game's SPURS job data whole, never half of an update another core is writing. Set for the
        // random mid-game freeze one tester hit on an 8 Gen 2 (BLJM60554, 12-08: the job chains stop and
        // every SPU goes idle); not confirmed to fix it. US and JP discs, EU disc and EU PSN. And (US, JP)
        // a 10 ms audio buffer, as RPCS3's wiki recommends for this game. It stops the stutter in the
        // pre-rendered cutscenes; longer buffers bring it back.
        "BLUS31045" to "Core:\n  Accurate SPU DMA: true\nAudio:\n  Desired Audio Buffer Duration: 10\n",
        "BLJM60554" to "Core:\n  Accurate SPU DMA: true\nAudio:\n  Desired Audio Buffer Duration: 10\n",
        "BLES01750" to "Core:\n  Accurate SPU DMA: true\n",
        "NPEB01228" to "Core:\n  Accurate SPU DMA: true\n",

        // Blitz: The League II: SPU MMIO Delay on at 300 us (upstream elad335 #19851, RPCS3 issue
        // #11529), Pause Game During SPU Compilation, and a 3072 MB VRAM allocation limit.
        //
        // The game runs its jobs on three raw SPUs, which park themselves after a set number of idle
        // passes; that is what stalled the data install and froze matches, and the bundled "ARMSX3
        // raw SPU park fix" patch (canary_patches.yml) keeps them running. The delay holds the PPU
        // back after every mailbox write, as RPCS3 needs for this game; Elad's 100 us is enough on his
        // PC, 300 is what a ROG Ally X player needed and what the Odin 3 runs. The pause hides
        // on-demand SPU compiles from the game; with it a cold install went through on the first try
        // (10-19), before the park fix existed, so it may no longer be needed.
        //
        // A match load peaks at about 2.2 GB of video memory here (ring buffers ~1.1 GB, texture cache
        // ~0.9 GB; Odin 3, 10-19), past the 2048 MB cap phones get, and the RSX thread died on it;
        // 3072 MB holds it with about 870 MB to spare. This title only: the cap exists because video
        // memory is the phone's RAM. All of this is off for every other game: in Sonic '06 the delay
        // alone halves the frame rate (Odin 3, 10-14). The EU disc is the same game and was not tested.
        "BLUS30203" to "Core:\n  SPU MMIO Delay Enabled: true\n  SPU MMIO Delay: 300\n  Pause Game During SPU Compilation: true\nVideo:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "BLES00397" to "Core:\n  SPU MMIO Delay Enabled: true\n  SPU MMIO Delay: 300\n  Pause Game During SPU Compilation: true\nVideo:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        // LEGO Batman 2: DC Super Heroes: a 3072 MB VRAM allocation limit. A player on a Galaxy A56
        // (Exynos 1580, Xclipse 540) got a video memory error at the 2048 MB cap phones get, raised
        // the limit to 3072 MB and played on (12-03). The same engine's LEGO Harry Potter grows its
        // upload rings in bursts that reach the cap (Odin 3, 10-10). This title only, as with Blitz:
        // the cap exists because video memory is the phone's RAM. Retail US/EU, the US/EU PSN
        // releases and the two demos.
        "BLUS30837" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "BLES01613" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "NPUB30807" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "NPEB01032" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "NPUB90789" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "NPEB90434" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        // God of War Collection: a 3072 MB VRAM allocation limit. A player had problems at the 2048 MB
        // cap phones get, raised it to 4096 and everything ran perfectly, then confirmed 3072 is enough
        // (12-05). This title only, as with Blitz: the cap exists because video memory is the phone's
        // RAM. The collection discs (US, EU, EU alt, JP) and its JP PSN release, plus the separate PSN
        // releases of God of War HD and God of War II HD, which are the same ports.
        "BCUS98229" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "BCES00791" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "BCES00800" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "BLJM60200" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "NPJA00066" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "NPUA80490" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "NPEA00255" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "NPHA80104" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "NPJA00061" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "NPUA80491" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "NPEA00256" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "NPJA00062" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "NPHA80105" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        // Naruto Shippuden: Ultimate Ninja Storm 3: a 3072 MB VRAM allocation limit. A player on a Dimensity
        // 9400+ tablet crashed at the Naruto vs Yamato fight at the 2048 MB phone cap and played through it
        // at 3072 MB (issue #405, 12-16). The US, EU and JP discs, and Full Burst (US, EU), the same game.
        // Storms 1 and 2 (same engine; the report also named a Storm 2 crash at Kakashi vs Pain) get the same,
        // as do Storm Generations and Storm Revolution, later and heavier games on that engine.
        "BLUS31066" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "BLES01764" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "BLJS10200" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "BLUS31350" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "BLES01951" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "BLUS30200" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "BLES00371" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "BLUS30495" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "BLES00952" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "BLJS10084" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "BLJS10043" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "BLUS30792" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "BLES01481" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "BLJS10156" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "BLUS31421" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "BLES02014" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "BLJS10267" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        "NPEB01986" to "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n",
        // Sonic Generations: MFC command shuffling at 1, upstream's "Delay Each Odd MFC Command"
        // (elad335, RPCS3 #19873 + #19891: "stable and graphics are good with the MFC option").
        // Without it the RSDX job system stops an SPU with STOP 0 after a while (RPCS3 issue #13072).
        // Retail US/EU, the EU PSN release and the six demos. Off for every other game.
        "BLUS30612" to "Core:\n  MFC Commands Shuffling Limit: 1\n",
        "BLES01236" to "Core:\n  MFC Commands Shuffling Limit: 1\n",
        "NPEB00813" to "Core:\n  MFC Commands Shuffling Limit: 1\n",
        "NPEB90337" to "Core:\n  MFC Commands Shuffling Limit: 1\n",
        "NPEB90343" to "Core:\n  MFC Commands Shuffling Limit: 1\n",
        "NPHB00369" to "Core:\n  MFC Commands Shuffling Limit: 1\n",
        "NPHB00446" to "Core:\n  MFC Commands Shuffling Limit: 1\n",
        "NPUB90567" to "Core:\n  MFC Commands Shuffling Limit: 1\n",
        "NPUB90604" to "Core:\n  MFC Commands Shuffling Limit: 1\n",

        // Naughty Bear: Panic in Paradise: SPU Block Size Mega.
        //
        // The game draws through one raw SPU that interprets a command stream of about 1 MB a frame,
        // tens of thousands of commands, each a few calls into the program's reader, a handler and
        // its DMA helper. On Safe every call site ends a compiled function, so each call and return
        // goes back through the dispatcher; Mega assumes calls return and keeps the code after them
        // in the caller. On Safe that SPU sat at 100% of a core in play and the game dipped to 18-20
        // fps with the RSX at 28% and the CPU at about 40% overall (Odin 3, 11-04).
        "NPUB30828" to "Core:\n  SPU Block Size: Mega\n",
        "NPEB01054" to "Core:\n  SPU Block Size: Mega\n",

        // Uncharted 3, the US PSN release: RPCS3's database has an entry for every other release of
        // the game and none for this one. The same settings as theirs.
        "NPUA80858" to "Core:\n  Accurate RSX reservation access: true\nVideo:\n  Handle RSX Memory Tiling: true\n  Read Color Buffers: true\n  Write Color Buffers: true\n  Write Depth Buffer: true\n  Accurate ZCULL stats: true\n  Relaxed ZCULL Sync: false\n",

        // Final Fantasy XIII: SPU Block Size Mega and Stub PPU Traps 20.
        //
        // Mega: see Naughty Bear above. Stub PPU Traps N makes a PPU trap skip N instructions and
        // carry on instead of stopping the game with "PPU Trap!" (ppu_trap in PPUThread.cpp). It
        // sits here with the block size rather than in GameDefaults: this layer is applied over
        // config.yml, so it beats the stock 0 GameDefaults writes there on every boot.
        //
        // MRTC00003 is the title ID the US disc reports, and the only one RPCS3's patch file knows
        // the game by. The others are the serials RPCS3's compatibility list gives it (US, EU, JP,
        // Asia).
        "MRTC00003" to "Core:\n  SPU Block Size: Mega\n  Stub PPU Traps: 20\n",
        "BLUS30416" to "Core:\n  SPU Block Size: Mega\n  Stub PPU Traps: 20\n",
        "BLES00783" to "Core:\n  SPU Block Size: Mega\n  Stub PPU Traps: 20\n",
        "BLJM67005" to "Core:\n  SPU Block Size: Mega\n  Stub PPU Traps: 20\n",
        "BCAS25005" to "Core:\n  SPU Block Size: Mega\n  Stub PPU Traps: 20\n",

        // Ratchet & Clank: Full Frontal Assault / QForce: Relaxed ZCULL Sync. The RSX stopped about 13
        // times a frame to wait for every occlusion result (16 ms a frame on the Odin 3), so it dipped
        // to 26-29 fps; relaxed, it holds its 30 with nothing drawn wrong (user, Odin 3, 12-20). Strict
        // Rendering Mode from RPCS3's database stays on for the HUD meters.
        "BCUS98380" to "Video:\n  Relaxed ZCULL Sync: true\n",
        "BCES01594" to "Video:\n  Relaxed ZCULL Sync: true\n",
        "NPUA80642" to "Video:\n  Relaxed ZCULL Sync: true\n",
        "NPEA00378" to "Video:\n  Relaxed ZCULL Sync: true\n",
        "BCES01626" to "Video:\n  Relaxed ZCULL Sync: true\n",
        "BCAS01594" to "Video:\n  Relaxed ZCULL Sync: true\n",
        "NPJA00089" to "Video:\n  Relaxed ZCULL Sync: true\n",
        "XCUS00001" to "Video:\n  Relaxed ZCULL Sync: true\n",
        "XCES00001" to "Video:\n  Relaxed ZCULL Sync: true\n",

        // Super Mario Galaxy (Nebulega homebrew port): the star pointer reads the depth under it by copying
        // depth pixels out of video memory, so the depth buffer has to be written back for it to see
        // anything; without it the pointer could not grab blue stars or collect star bits.
        "SMGP00001" to "Video:\n  Write Depth Buffer: true\n",

        // sm64coopdx (PS3 port): an online game, so it starts with the network on. The app keeps the
        // network off otherwise, and the lobby list would stay empty. A per-game choice still wins.
        "COOPDX001" to "Net:\n  Internet enabled: Connected\n",
        // Super Smash Bros. Brawl (PS3 port): online too, so the network is on for it as well.
        "BTSTPS301" to "Net:\n  Internet enabled: Connected\n",

        // Super Mario Sunshine (PS3 port): it has an MSAA setting of its own. Auto only follows what
        // the game asks for, so nothing changes until it is turned on in the game's menu. Its online
        // games need the network on.
        "SMSPS3001" to "Video:\n  MSAA: Auto\nNet:\n  Internet enabled: Connected\n",
        // Super Mario 3D Land homebrew: its own anti-aliasing setting needs real MSAA.
        "SM3LPS301" to "Video:\n  MSAA: Auto\n",

        // God of War III: SPU XFloat Accuracy Relaxed. At the default (Approximate) its cutscenes
        // render with graphical errors, and Relaxed clears them (user, Odin 3, 11-06). Relaxed keeps
        // the approximate path only for FCGT, FNMS, FREST and FRSQEST (system_config_types.h).
        //
        // Here rather than in GameDefaults for the reason given at Final Fantasy XIII, and one more:
        // XFloat is also on the Fixes and Performance tabs, and GameDefaults writes its stock value
        // after that push on every boot, which would reset a player's own XFloat choice in every
        // other game. Every serial RPCS3 lists for the game: the discs (US, EU twice, Asia, Korea,
        // Japan) and the E3 demo.
        "BCUS98111" to "Core:\n  SPU XFloat Accuracy: Relaxed\n",
        "BCES00510" to "Core:\n  SPU XFloat Accuracy: Relaxed\n",
        "BCES00799" to "Core:\n  SPU XFloat Accuracy: Relaxed\n",
        "BCAS25003" to "Core:\n  SPU XFloat Accuracy: Relaxed\n",
        "BCKS15003" to "Core:\n  SPU XFloat Accuracy: Relaxed\n",
        "BCJS37001" to "Core:\n  SPU XFloat Accuracy: Relaxed\n",
        "NPUA70080" to "Core:\n  SPU XFloat Accuracy: Relaxed\n",

        // Ratchet & Clank Future: Tools of Destruction and Quest for Booty, and Ratchet & Clank:
        // Into the Nexus: Thread Scheduler Mode RPCS3 Scheduler and SPU GETLLAR Busy Waiting
        // Percentage 0.
        //
        // In combat the main PPU thread is the limit; in ToD the RSX thread waits 16-20 ms a frame
        // on an empty FIFO. The scheduler's big.LITTLE mask puts the SPU threads on the middle
        // cores and leaves the prime core to RSX, and GETLLAR 0 lets an SPU polling an unchanged
        // reservation wait in the OS instead of spinning on a core the PPU needs. Frames over 50 ms
        // in 20 s of combat, two runs each, stock -> these (Retroid Pocket 6, Turnip, 11-04): ToD
        // 109/69 -> 23/14, QfB 52/53 -> 22/27, Nexus 67/41 -> 7/10.
        //
        // This is the mask KEY_AFFINITY_OS took off the global default, where six busy SPU threads
        // share four cores; these games measured better with it, so it is per title. Tested on the
        // EU discs (BCES00052, BCES00301, BCES01908); the other serials are the same games.
        // NPEA00106 and NPJA00033 are listed as Quest for Booty only in RPCS3's patch file.
        // Contributed by k1r4ct (PR #226).
        //
        // Tools of Destruction (the next five) also gets Vertex Fetch Specialization (Video/Vulkan; off
        // elsewhere): its heavy scenes draw about 7,000 times a frame, and the generic vertex shader
        // decodes every attribute at run time in each draw. Specialized, the robots fight went from
        // 12.6 to 21.9 FPS (Retroid Pocket 6, Turnip, 11-06).
        //
        // ToD also gets Early Submit Draw Threshold 1024 (Video/Vulkan; 0, off, elsewhere): its
        // frames record thousands of draws, which the GPU otherwise gets only at the next flush.
        // With vertex fetch specialization on, it took the robots fight from 21.9 to 25.7 FPS
        // (Retroid Pocket 6, Turnip, 11-06); alone it gains nothing there.
        // Contributed by k1r4ct (PR #232, PR #233).
        //
        // ToD also gets Fence Poll Completion Markers (Video/Vulkan; off elsewhere), for the reason
        // given at Killzone 3 above. On that Turnip build the poll of early submit waited for the
        // previous submit as well, instead of telling whether the GPU had finished it. Robots fight,
        // off -> on: [to be measured on current master, alternated runs]. Contributed by k1r4ct (issue #281).
        "BCES00052" to "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\nVideo:\n  Vulkan:\n    Vertex Fetch Specialization: true\n    Early Submit Draw Threshold: 1024\n    Fence Poll Completion Markers: true\n",
        "BCUS98127" to "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\nVideo:\n  Vulkan:\n    Vertex Fetch Specialization: true\n    Early Submit Draw Threshold: 1024\n    Fence Poll Completion Markers: true\n",
        "BCJS30014" to "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\nVideo:\n  Vulkan:\n    Vertex Fetch Specialization: true\n    Early Submit Draw Threshold: 1024\n    Fence Poll Completion Markers: true\n",
        "NPEA00452" to "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\nVideo:\n  Vulkan:\n    Vertex Fetch Specialization: true\n    Early Submit Draw Threshold: 1024\n    Fence Poll Completion Markers: true\n",
        "NPUA80965" to "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\nVideo:\n  Vulkan:\n    Vertex Fetch Specialization: true\n    Early Submit Draw Threshold: 1024\n    Fence Poll Completion Markers: true\n",
        "BCES00301" to "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\n",
        "BCAS20052" to "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\n",
        "NPEA00088" to "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\n",
        "NPUA80145" to "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\n",
        "NPEA00106" to "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\n",
        "NPJA00033" to "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\n",
        "BCES01908" to "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\n",
        "BCES01949" to "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\n",
        "BCUS99245" to "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\n",
        // NHL 12: EA's job manager hands out work through one shared line, 280,000 atomic writes a
        // second, and every one took the memory lock with accurate reservations on (2.6 million in
        // 10 s). Off, the game felt a lot smoother on the Odin 3 (12-15). Its six job threads then
        // spent ~95% of their time polling each other for tiny jobs (real job work ~1/3 of a core in
        // all); the core now lets only two of them poll at once for every EA job-manager game (SPUThread.cpp).
        // Sleeping GETLLAR polls (busy waiting 0) changed nothing, so it is not set.
        // SSX (2012, every disc and digital release): the same EA job manager, but it mixes its audio in
        // jobs, and even the kernel-only job manager limit left it "a bit messed up" (12-15). Preferred
        // SPU Threads 6 turns the limit off (clean audio, more CPU); reservations off is fine with it.
        // Waking waiters at once instead fixed nothing: the 1 ms sleeps ARE the saving (618% CPU).
        // Network off: an RPCN profile lookup hands it an https avatar address and its file thread
        // crashes on it (twice at the same spot). It filled the 2 GB video memory cap in three minutes
        // and ran out while stopping, so 3 GB.
        "BLUS30849" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\nVideo:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\nNet:\n  PSN status: Disconnected\n",
        "BLES01437" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\nVideo:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\nNet:\n  PSN status: Disconnected\n",
        "BLAS50445" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\nVideo:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\nNet:\n  PSN status: Disconnected\n",
        "BLJM60440" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\nVideo:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\nNet:\n  PSN status: Disconnected\n",
        "BLJM60552" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\nVideo:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\nNet:\n  PSN status: Disconnected\n",
        "NPUB30892" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\nVideo:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\nNet:\n  PSN status: Disconnected\n",
        "NPEB01121" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\nVideo:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\nNet:\n  PSN status: Disconnected\n",
        "NPJB00240" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\nVideo:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\nNet:\n  PSN status: Disconnected\n",
        // FIFA 19 (Legacy Edition, every release): FIFA 18 with updated rosters on the same game, so the
        // same reservations off (inferred, not run itself).
        "BLUS31617" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES02258" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLAS57004" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPEB02461" to "Core:\n  Accurate SPU Reservations: false\n",
        // FIFA 18 (Legacy Edition, every disc release): the same EA job manager. Reservations off played well
        // at 60 fps for a tester (12-15).
        "BLUS31610" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLUS31611" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES02250" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLAS57003" to "Core:\n  Accurate SPU Reservations: false\n",
        // NHL 10 (every disc release): the same EA job manager, Accurate SPU Reservations off; played really well on the Odin 3 at ~60 fps (12-15).
        "BLUS30345" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES00567" to "Core:\n  Accurate SPU Reservations: false\n",
        // NHL 11 (every disc release): the same EA job manager, Accurate SPU Reservations off; inferred: between NHL 10 and NHL 12, both good (not run itself).
        "BLUS30568" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES00984" to "Core:\n  Accurate SPU Reservations: false\n",
        // NHL 15 and NHL Legacy Edition (every release): NHL 14 updated on the same game, so the same
        // reservations off (inferred, not run themselves).
        "BLUS31436" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLUS31485" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES02037" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPUB31501" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPEB02030" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLUS31540" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES02153" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPEB02237" to "Core:\n  Accurate SPU Reservations: false\n",
        // NHL 13 (every release): the same EA job manager, Accurate SPU Reservations off; inferred: between NHL 12 and NHL 14, both good (not run itself).
        "BLUS31003" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLUS31060" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES01691" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPUB30792" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPEB01029" to "Core:\n  Accurate SPU Reservations: false\n",
        // NHL 14 (every release): the same EA job manager, Accurate SPU Reservations off; played well for a tester (12-15).
        "BLUS31179" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES01853" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPUB31207" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPEB01340" to "Core:\n  Accurate SPU Reservations: false\n",
        // FIFA 14 (every release): the same EA job manager, Accurate SPU Reservations off; inferred: between FIFA 13 and FIFA 18, both good (not run itself).
        "BLUS31189" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLUS31190" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLUS31323" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES01876" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES01877" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLAS50637" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLJM61069" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLJM61087" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLJM61132" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPUB31223" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPUB31328" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPEB01384" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPEB01820" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPJB00428" to "Core:\n  Accurate SPU Reservations: false\n",
        // FIFA 15 (every release): the same EA job manager, Accurate SPU Reservations off; inferred: between FIFA 13 and FIFA 18 (not run itself).
        "BLUS31443" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLUS31457" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES02048" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES02049" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLAS50742" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLJM61202" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLJM61213" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLJM61285" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPUB31517" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPUB31534" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPEB02045" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPEB02046" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPJB00638" to "Core:\n  Accurate SPU Reservations: false\n",
        // FIFA 16 (every release): the same EA job manager, Accurate SPU Reservations off; inferred: between FIFA 13 and FIFA 18 (not run itself).
        "BLUS31543" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLUS31553" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES02161" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLAS50808" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLJM61281" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLJM61306" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPEB02258" to "Core:\n  Accurate SPU Reservations: false\n",
        // FIFA 17 (every release): the same EA job manager, Accurate SPU Reservations off; inferred: between FIFA 13 and FIFA 18 (not run itself).
        "BLUS31593" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES02233" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLAS50825" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLJM61340" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLJM61348" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPEB02408" to "Core:\n  Accurate SPU Reservations: false\n",
        // NBA JAM (2010) (every disc release): EA, Accurate SPU Reservations off played well with clean audio for a tester (12-15).
        "BLUS30696" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLUS30969" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES01162" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLAS50295" to "Core:\n  Accurate SPU Reservations: false\n",
        // NBA Live 08 (every disc release): EA, Accurate SPU Reservations off played well with clean audio for a tester (12-15).
        "BLUS30060" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES00119" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLAS50022" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLKS20033" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLJM60045" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLJM60135" to "Core:\n  Accurate SPU Reservations: false\n",
        // NBA Live 09 (every disc release): EA, Accurate SPU Reservations off played well with clean audio for a tester (12-15).
        "BLUS30173" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES00302" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLAS50070" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLKS20083" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLJM60096" to "Core:\n  Accurate SPU Reservations: false\n",
        // NBA Live 10 (every disc release): inferred from NBA Live 08 and 09, both good (not run itself; the last
        // NBA Live on PS3, so nothing newer brackets it).
        "BLUS30393" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES00637" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLAS50147" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLJM60171" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLJM60261" to "Core:\n  Accurate SPU Reservations: false\n",
        // Sonic Unleashed (every release): the PS3 game runs uncapped and swings between 30 and 60, which
        // judders on Android; a 30 fps limit (as on Xbox 360) plays much more evenly (tester, 12-15).
        // SPU Block Size Giga (Mega helped 21 -> 22.5), so SPURS kernel 0 (the hub's pace) runs as larger compiled blocks.
        "BLUS30244" to "Video:\n  Frame limit: 30\nCore:\n  SPU Block Size: Giga\n",
        "BLES00425" to "Video:\n  Frame limit: 30\nCore:\n  SPU Block Size: Giga\n",
        "BLAS50082" to "Video:\n  Frame limit: 30\nCore:\n  SPU Block Size: Giga\n",
        "NPUB31204" to "Video:\n  Frame limit: 30\nCore:\n  SPU Block Size: Giga\n",
        "NPEB01347" to "Video:\n  Frame limit: 30\nCore:\n  SPU Block Size: Giga\n",
        // Fight Night Champion (every disc and digital release): the same EA job manager (threads "Thread 0"
        // to "Thread 5"). Reservations off worked nicely on the Odin 3 (12-15).
        "BLUS30608" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES01039" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLAS50313" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLJM60267" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLJM60445" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPUB30595" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPEB00730" to "Core:\n  Accurate SPU Reservations: false\n",
        // FIFA 09 (every disc release): the same EA job manager, Accurate SPU Reservations off; played well on the Odin 3; the job manager limit made its audio stutter, Preferred SPU Threads 6 cleared it (12-15).
        "BLUS30176" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "BLES00314" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "BLES00315" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "BLED00339" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "BLAS50071" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "BLJM60103" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "BLKS20101" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "NPEL00095" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        // FIFA 10 (every disc release): the same EA job manager, Accurate SPU Reservations off; inferred from FIFA 09 and FIFA 13 (not run itself); limit off like FIFA 09 for its audio.
        "BLUS30385" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "BLES00615" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "BLED00702" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "BLAS50145" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "BLKS20153" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "BLJM60175" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "BLJM60260" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        // FIFA 11 (every disc release): the same EA job manager, Accurate SPU Reservations off; inferred from FIFA 09 and FIFA 13 (not run itself); limit off like FIFA 09 for its audio.
        "BLUS30630" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "BLES01059" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "BLED01075" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "BLAS50229" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "BLAS50339" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "BLJM60274" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "BLJM61011" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        // FIFA 12 (every disc release): the same EA job manager, Accurate SPU Reservations off; inferred from FIFA 09 and FIFA 13 (not run itself); limit off like FIFA 09 for its audio.
        "BLUS30809" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "BLES01382" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "BLED01438" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "BLAS50370" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "BLAS50469" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "BLJM60996" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "BLJM60472" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "NPUB30570" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        "NPEB00688" to "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n",
        // FIFA 13 (every disc and digital release): the same EA job manager (threads named "Shared").
        // Reservations off played great on the Odin 3 (12-15).
        "BLUS30998" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLUS31050" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES01676" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES01677" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLAS50514" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLJM60514" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLJM61058" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPUB30835" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPEB01030" to "Core:\n  Accurate SPU Reservations: false\n",
        // Madden NFL 13 (every disc and digital release): the same EA job manager, reservations off
        // played well (tester, 12-15). Not Madden NFL 12: with them off its field drew black with
        // garbage and the sideline players lost their textures; with them on it is fixed and smooth.
        "BLAS50503" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPUB30731" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES01603" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLUS30973" to "Core:\n  Accurate SPU Reservations: false\n",
        // Gran Turismo 5 (US, EU, Japan; the XL Edition has the same IDs): in a race its SPUs took the full memory
        // lock about 250,000 times a second. Accurate SPU Reservations off took that to about 5,000 on the Odin 3 (12-27).
        "BCUS98114" to "Core:\n  Accurate SPU Reservations: false\n",
        "BCES00569" to "Core:\n  Accurate SPU Reservations: false\n",
        "BCJS30001" to "Core:\n  Accurate SPU Reservations: false\n",
        // Skate 3 (US, EU, Japan): the same EA job manager. Accurate SPU Reservations off took its memory
        // locks from 690,000 to 270,000 per 10 s and it played "really smooth" on the Odin 3 (12-15).
        "BLUS30464" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLJM60437" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLJM60296" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES00760" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPUB30761" to "Core:\n  Accurate SPU Reservations: false\n",
        "NPEB00961" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLES01357" to "Core:\n  Accurate SPU Reservations: false\n",
        "BLUS30791" to "Core:\n  Accurate SPU Reservations: false\n",

        "NPEA00457" to "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\n",
        "NPUA80908" to "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\n",

        // The Last of Us: Stub PPU Traps at 1 and SPU Cache on; Pause Game During SPU Compilation off.
        //
        // Its loading screen reaches thousands of SPU functions the first time. When each one compiled
        // on the spot, its SPU stalled while the game kept waiting on it, and both failures on the Odin 3
        // (11-09) came in such a burst. First boot, about 1,650 compiled in the 25 s before: a SPURS
        // job wrote to address 0 and the main and sound threads crashed on overwritten pointers. Next
        // boot, about 2,600 in 20 s: the main thread's countdown at 0x990abc (01.11) ran out and hit
        // the game's assert trap. Pause Game During SPU Compilation held the whole game for every
        // compile (11-09 to 11-10), which stopped both but froze the picture for seconds at a time.
        // Since 11-10 new SPU code compiles in the background and runs in the interpreter meanwhile,
        // which only works with the pause off, so it is written off here: "false" also outvotes the
        // "true" an earlier build appended to this title's file, as the last occurrence wins. Stub
        // Traps 1 is RPCS3's own answer to that assert on ARM (its wiki, for macOS): if a wait runs out
        // anyway the game carries on, and the log says "PPU Trap: Stubbing".
        //
        // SPU Cache on. It was off from 11-10 (boots that built the saved SPU list stalled on a loading
        // screen) and on again from 12-13 after the job-list restart (a49305aec). On 12-15 the menu fell
        // to 10 fps with it on, but those runs also had host GPU labels on, which slowed everything on
        // the Odin 3 and is gone now. New key order: the title's file has held all three earlier blocks.
        "BCUS98174" to "Core:\n  Pause Game During SPU Compilation: false\n  SPU Cache: true\n  Stub PPU Traps: 1\n",
        "BCES01584" to "Core:\n  Pause Game During SPU Compilation: false\n  SPU Cache: true\n  Stub PPU Traps: 1\n",
        "BCES01585" to "Core:\n  Pause Game During SPU Compilation: false\n  SPU Cache: true\n  Stub PPU Traps: 1\n",
        "BCJS37010" to "Core:\n  Pause Game During SPU Compilation: false\n  SPU Cache: true\n  Stub PPU Traps: 1\n",
        "BCAS20270" to "Core:\n  Pause Game During SPU Compilation: false\n  SPU Cache: true\n  Stub PPU Traps: 1\n",
        "NPUA80960" to "Core:\n  Pause Game During SPU Compilation: false\n  SPU Cache: true\n  Stub PPU Traps: 1\n",
        "NPEA00435" to "Core:\n  Pause Game During SPU Compilation: false\n  SPU Cache: true\n  Stub PPU Traps: 1\n",
        "NPHA80243" to "Core:\n  Pause Game During SPU Compilation: false\n  SPU Cache: true\n  Stub PPU Traps: 1\n",
        "NPJA00096" to "Core:\n  Pause Game During SPU Compilation: false\n  SPU Cache: true\n  Stub PPU Traps: 1\n",

        // Blur: background SPU compiling, like every other title. Its splash video went black with it
        // on (11-10) and played with the pause on instead (a test build), which pointed at the
        // interpreter that runs new code meanwhile: it ignored SPU XFloat Accuracy (Blur runs Accurate)
        // and its FI was off by a factor of two below 1.0. Both now match the compiled code. "false"
        // outvotes the "true" that test build appended to this title's file, as the last occurrence wins.
        "BLUS30295" to "Core:\n  Pause Game During SPU Compilation: false\n",

        // Hatsune Miku: Project DIVA F 2nd: Accurate SPU DMA on. Off, the yellow cubes on the stage
        // in the opening song draw with blue patches cut out of their texture, on MaliSX2 and on
        // Arm's own driver alike; on, they draw whole, with no frame rate cost seen (G720, 12-07,
        // found by slimpuggamer). Every disc and PSN release, and the demo.
        "BLES02029" to "Core:\n  Accurate SPU DMA: true\n",
        "BLUS31431" to "Core:\n  Accurate SPU DMA: true\n",
        "BLJM61079" to "Core:\n  Accurate SPU DMA: true\n",
        "BLAS50723" to "Core:\n  Accurate SPU DMA: true\n",
        "NPEB02013" to "Core:\n  Accurate SPU DMA: true\n",
        "NPUB31488" to "Core:\n  Accurate SPU DMA: true\n",
        "NPJB00435" to "Core:\n  Accurate SPU DMA: true\n",
        "NPHB00706" to "Core:\n  Accurate SPU DMA: true\n",
        "NPJB90705" to "Core:\n  Accurate SPU DMA: true\n",
    )

    /**
     * Overrides that named the wrong title. Installs that ran them still have the block in that
     * title's file, so it is taken out again: BlazBlue: Chrono Phantasma and PES 2014 were given
     * the Frame limit meant for Tales of Symphonia Chronicles.
     */
    private val RETIRED_OVERRIDES: Map<String, String> = mapOf(
        "BLUS31213" to "Video:\n  Frame limit: PS3 Native\n",
        "BLES01935" to "Video:\n  Frame limit: PS3 Native\n",
    )

    /**
     * Write the local overrides, merging under any database entry for the same title.
     *
     * Ours go LAST in the file so they win: the core parses the YAML in order and a later key
     * of the same name replaces an earlier one.
     */
    fun ensureLocalOverrides() = applyLocalOverrides()

    /** Held while the overrides are written: the app's start and a database refresh can both run it. */
    private val overridesLock = Any()

    private fun applyLocalOverrides(): Unit = synchronized(overridesLock) {
        val dir = liveDir().apply { mkdirs() }

        for ((serial, yaml) in RETIRED_OVERRIDES) {
            runCatching {
                val file = File(dir, "$serial.yml")
                if (!file.isFile) return@runCatching
                val existing = file.readText()
                val kept = withoutBlock(existing, yaml)
                if (kept == existing) return@runCatching
                if (kept.isBlank()) file.delete() else file.writeText(kept)
            }
        }

        for ((serial, yaml) in LOCAL_OVERRIDES) {
            runCatching {
                val file = File(dir, "$serial.yml")
                val existing = if (file.isFile) file.readText() else ""
                // Copies of this block from earlier starts come out first (issue #362). A start that
                // found its values out of effect, after the file was edited by hand, appended it once
                // more, so such a file gained a copy at every edit. Whole blocks only: a database
                // section that begins with the same lines is left as it is.
                val base = withoutBlock(existing, yaml)
                // Already applied when every setting it makes is the one in effect, i.e. the last
                // occurrence of its key, which is how the core reads the file. Looking for the
                // override's own text instead missed a value switched BACK: The Last of Us went
                // pause off, then a test build appended pause on, then pause off again, and the
                // third block was already in the file above the second, so it was never appended
                // and the test build's value stayed in effect. Per-game choices are not in this
                // file (see writeUserKeys), so writing a value again overrides nothing of the user's.
                val effective = parseEntries(base.lineSequence())
                val applied = parseEntries(yaml.lineSequence()).all { (key, value) -> effective[key] == value }
                val wanted = when {
                    applied -> base
                    base.isBlank() -> yaml
                    else -> base.trimEnd() + "\n" + yaml
                }
                if (wanted != existing) file.writeText(wanted)
            }
        }
    }

    /**
     * [text] without every top-level block that is [block] line for line (trailing spaces and line
     * endings aside). A block is a line at column 0 and the indented or blank lines under it. The
     * text comes back untouched when there is no such block.
     */
    private fun withoutBlock(text: String, block: String): String {
        val want = block.lines().map { it.trimEnd() }.filter { it.isNotEmpty() }
        if (want.isEmpty() || text.isEmpty()) return text

        val lines = text.lines()
        val kept = ArrayList<String>(lines.size)
        var removed = false
        var i = 0
        while (i < lines.size) {
            var j = i + 1
            if (lines[i].isNotBlank() && !lines[i][0].isWhitespace()) {
                while (j < lines.size && (lines[j].isBlank() || lines[j][0].isWhitespace())) j++
            }
            val run = lines.subList(i, j)
            if (run.map { it.trimEnd() }.filter { it.isNotEmpty() } == want) {
                removed = true
            } else {
                kept.addAll(run)
            }
            i = j
        }
        return if (removed) kept.joinToString("\n") else text
    }

    /** Drop denied settings from one title's YAML, keeping everything else intact. */
    private fun sanitise(config: String): String =
        config.lineSequence()
            .filterNot { line ->
                val name = line.substringBefore(':').trim().removePrefix("- ")
                if (name in UNSAFE_ON_ANDROID) return@filterNot true

                // Value-based entries: only drop the line when the value is one of the bad ones,
                // so a title that legitimately asks for "30" keeps it.
                val bad = UNSAFE_VALUES_ON_ANDROID[name] ?: return@filterNot false
                line.contains(':') && line.substringAfter(':').trim() in bad
            }
            .joinToString("\n")

    // ---- What the database sets for one title, and what the user took back ----

    /**
     * The settings a title's database entry applies, as "Section@@Key" to value, in file order.
     *
     * The last occurrence of a key wins, matching how the core applies them, so a
     * [LOCAL_OVERRIDES] entry appended to the end reads back as the effective value here too.
     * Two spaces per level, which is what the database ships and what RPCS3 writes.
     */
    fun entriesFor(serial: String?): List<Pair<String, String>> {
        val title = serial?.trim().orEmpty()
        if (title.isEmpty()) return emptyList()
        val file = File(directory(), "$title.yml")
        if (!file.isFile) return emptyList()

        return runCatching { parseEntries(file.readLines().asSequence()).toList() }.getOrDefault(emptyList())
    }

    /**
     * "Section@@Key" to value for YAML in this file's shape, in file order, the last
     * occurrence of a key winning as it does in the core. Two spaces per level.
     */
    private fun parseEntries(lines: Sequence<String>): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        val path = ArrayList<String>()

        for (raw in lines) {
            val line = raw.trimEnd()
            val first = line.indexOfFirst { it != ' ' }
            if (first < 0 || line[first] == '#') continue
            val colon = line.indexOf(':', first)
            if (colon < 0) continue

            val indent = first / 2
            while (path.size > indent) path.removeAt(path.size - 1)
            path.add(line.substring(first, colon).trim())

            val value = line.substring(colon + 1).trim()
            // A header opens a section instead of setting anything.
            if (value.isNotEmpty()) out[path.joinToString("@@")] = value
        }

        return out
    }

    /**
     * The database keys this title's own configuration owns: the core edits made for it in All
     * Core Settings and, while a Display FPS Cap is set, the two frame-limit nodes that row writes.
     *
     * A cap is the user's choice like any core edit, so the database must not land a different
     * limit over it at boot. Sly Cooper: Thieves in Time's entry sets Frame limit 60, and a 30 cap
     * read 60 on every launch until the row was touched in game (issue #278). "Off" sets no cap of
     * ARMSX3's own, so there the database's limit still applies.
     *
     * [fpsLimit] is the cap being applied when the caller has it (the boot push); otherwise this
     * title's resolved settings are read.
     */
    fun ownedKeys(settingsKey: String?, fpsLimit: Int? = null): Set<String> {
        val title = settingsKey?.trim().orEmpty()
        if (title.isEmpty()) return emptySet()
        val edits = runCatching { CoreSettingOverrides.load(SettingsScope.Game, title).keys }.getOrDefault(emptySet())
        val cap = fpsLimit ?: runCatching { ConfigStore.resolveForGame(title).fpsLimit }.getOrDefault(0)
        return if (cap != 0) edits + FRAME_LIMIT_KEYS else edits
    }

    private val FRAME_LIMIT_KEYS = setOf("Video@@Frame limit", "Video@@Second Frame Limit")

    /** Keys of a title's database entry the user switched off. */
    fun ignoredFor(serial: String?): Set<String> {
        val title = serial?.trim().orEmpty()
        if (title.isEmpty()) return emptySet()
        val raw = MainActivityRuntime.prefs.getString(ignoreKey(title), null) ?: return emptySet()
        return runCatching {
            val arr = org.json.JSONArray(raw)
            buildSet { for (i in 0 until arr.length()) add(arr.getString(i)) }
        }.getOrDefault(emptySet())
    }

    fun setIgnored(serial: String, path: String, ignored: Boolean) {
        val current = ignoredFor(serial).toMutableSet()
        if (ignored) current.add(path) else current.remove(path)
        val arr = org.json.JSONArray()
        current.forEach { arr.put(it) }
        MainActivityRuntime.prefs.edit { putString(ignoreKey(serial), arr.toString()) }
    }

    /** [paths] switched off for [serial], in place of the ones that were. */
    fun replaceIgnored(serial: String, paths: Set<String>) {
        if (paths.isEmpty()) return forgetTitle(serial)
        MainActivityRuntime.prefs.edit { putString(ignoreKey(serial), org.json.JSONArray(paths).toString()) }
    }

    private fun ignoreKey(serial: String) = "configDb.ignore.$serial"

    /** Forget the database keys switched off for [serial], for the Info tab's Delete ARMSX3 data.
     *  The withheld-keys file needs nothing: writeUserKeys rewrites it before every boot. */
    fun forgetTitle(serial: String) {
        val title = serial.trim()
        if (title.isEmpty()) return
        MainActivityRuntime.prefs.edit { remove(ignoreKey(title)) }
    }

    /**
     * Tell the core which keys of this title's database entry not to apply.
     *
     * The core layers the database over the user's config, so a per-game choice loses to a
     * database entry for the same key unless the key is withheld here. Written before boot and
     * read by get_database_config; the file is removed when nothing is withheld, so a title
     * that never needed one does not accumulate an empty file.
     */
    fun writeUserKeys(serial: String?, ownedPaths: Set<String>) {
        val title = serial?.trim().orEmpty()
        if (title.isEmpty()) return

        val dir = File(ARMSX3.rootDirectory, "config/config_db_user")
        val file = File(dir, "$title.keys")
        // Only keys this title's entry actually sets: withholding a key it never had would be a
        // line of noise in the file and in the log.
        val settable = entriesFor(title).map { it.first }.toSet()
        val keys = (ownedPaths + ignoredFor(title)).filter { it in settable }.sorted()

        runCatching {
            if (keys.isEmpty()) {
                file.delete()
                return
            }
            dir.mkdirs()
            file.writeText(keys.joinToString("\n", postfix = "\n"))
        }
    }

    /**
     * Where the native side looks. get_database_config reads config/config_db/<TITLE>.yml
     * on the boot path, so this exact name is what makes the database live.
     */
    private fun liveDir(): File = File(ARMSX3.rootDirectory, "config/config_db")

    /**
     * Where the split files sit while the database is switched off.
     *
     * Disabling moves them aside rather than deleting them, so a tester can flip the
     * database on and off across boots to compare without re-downloading 2000-odd titles
     * each time, which is the whole point of having the switch.
     */
    private fun parkedDir(): File = File(ARMSX3.rootDirectory, "config/config_db_off")

    private fun directory(): File =
        (if (isEnabled()) liveDir() else parkedDir()).apply { mkdirs() }

    /** Whether downloaded configs are being applied at boot. */
    fun isEnabled(): Boolean = MainActivityRuntime.prefs.getBoolean(KEY_ENABLED, true)

    /**
     * Turn the database on or off, keeping whatever was downloaded.
     *
     * A single rename either exposes the files under the name the native callback reads or
     * hides them from it, so nothing has to be re-parsed and the core needs no flag of its
     * own. Takes effect on the next boot, since the config is read during Emulator::Load.
     */
    fun setEnabled(enabled: Boolean) {
        if (enabled == isEnabled()) return
        val from = if (enabled) parkedDir() else liveDir()
        val to = if (enabled) liveDir() else parkedDir()
        runCatching {
            if (from.isDirectory) {
                if (to.exists()) to.deleteRecursively()
                from.renameTo(to)
            }
        }
        MainActivityRuntime.prefs.edit { putBoolean(KEY_ENABLED, enabled) }

        // Ours are ARMSX3 fixes, not part of the downloaded database, so they stay live
        // either way -- the toggle above just moved them into the parked directory.
        applyLocalOverrides()
    }

    /**
     * Delete everything downloaded and go back to stock settings.
     *
     * Both directories go, so this is a true revert rather than a disable: the row returns
     * to offering a download and no title carries a database setting any more.
     */
    fun remove() {
        runCatching { liveDir().deleteRecursively() }
        runCatching { parkedDir().deleteRecursively() }
        MainActivityRuntime.prefs.edit {
            putInt(KEY_COUNT, 0)
            remove(KEY_UPDATED)
            putBoolean(KEY_ENABLED, true)
        }
    }

    /**
     * Throw away configs split by an older build.
     *
     * The files on disk are the output of [sanitise], so when the deny list changes they are
     * stale in a way that matters: a user who downloaded before a setting was found to be
     * broken would keep applying it forever, since nothing re-downloads on its own.
     *
     * Discarding rather than re-fetching, because this runs at startup and must not make a
     * network call. The row goes back to offering a download.
     */
    fun purgeIfStale() {
        if (MainActivityRuntime.prefs.getInt(KEY_FORMAT, 0) == FORMAT_VERSION) return
        if (titleCount() == 0) return

        // Both, since the parked copy is restored verbatim by the enable toggle and would
        // otherwise carry stale sanitising back in the moment someone switched it on.
        runCatching { liveDir().listFiles()?.forEach { it.delete() } }
        runCatching { parkedDir().listFiles()?.forEach { it.delete() } }
        MainActivityRuntime.prefs.edit {
            putInt(KEY_COUNT, 0)
            remove(KEY_UPDATED)
            putInt(KEY_FORMAT, FORMAT_VERSION)
        }
    }

    /** Titles currently stored, 0 when the database has never been fetched. */
    fun titleCount(): Int = MainActivityRuntime.prefs.getInt(KEY_COUNT, 0)

    /** Epoch millis of the last successful fetch, or 0. */
    fun updatedAt(): Long = MainActivityRuntime.prefs.getLong(KEY_UPDATED, 0L)

    fun hasConfigFor(serial: String?): Boolean {
        val id = serial?.takeIf { it.isNotBlank() } ?: return false
        return File(directory(), "${id.uppercase()}.yml").isFile
    }

    /**
     * Fetch and split the database. Blocking, so call it off the main thread.
     *
     * Returns the number of titles written, or -1 on failure. Existing files are replaced
     * wholesale rather than merged: the database is authoritative and a stale entry for a
     * title that has since been fixed would otherwise persist forever.
     */
    fun refresh(): Int {
        val body = runCatching {
            val connection = (URL(URL_V1).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                requestMethod = "GET"
                // The API rejects requests without one.
                setRequestProperty("User-Agent", "ARMSX3")
            }
            try {
                if (connection.responseCode !in 200..299) return -1
                connection.inputStream.bufferedReader().readText()
            } finally {
                connection.disconnect()
            }
        }.getOrNull() ?: return -1

        return runCatching {
            val json = JSONObject(body)
            // Negative codes are the server reporting an error rather than data:
            // -1 internal, -2 maintenance. Treat them as a failed fetch and keep
            // whatever is already on disk.
            if (json.optInt("return_code", -255) < 0) return -1

            val games = json.optJSONObject("games") ?: return -1
            val dir = directory()
            dir.listFiles()?.forEach { it.delete() }

            var written = 0
            for (serial in games.keys()) {
                val config = games.optJSONObject(serial)?.optString("config").orEmpty()
                if (config.isBlank()) continue
                val safe = sanitise(config)
                if (safe.isBlank()) continue
                runCatching {
                    File(dir, "${serial.uppercase()}.yml").writeText(safe)
                    written++
                }
            }

            // After the split, not before: refresh() clears the directory above.
            applyLocalOverrides()

            MainActivityRuntime.prefs.edit {
                putInt(KEY_COUNT, written)
                putLong(KEY_UPDATED, System.currentTimeMillis())
                putInt(KEY_FORMAT, FORMAT_VERSION)
            }
            written
        }.getOrDefault(-1)
    }
}
