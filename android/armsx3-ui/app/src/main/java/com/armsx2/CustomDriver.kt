package com.armsx2

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import com.armsx2.runtime.MainActivityRuntime

import android.content.Context
import android.net.Uri
import android.util.Log
import com.armsx3.HttpClient
import com.armsx3.NativeApp
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Custom Vulkan driver management for Android. Lets a user replace the
 * stock OEM Vulkan ICD with a Mesa Turnip build for the GS Vulkan
 * renderer.
 *
 * Wraps three concerns:
 *  1. [listInstalled] — enumerate drivers extracted under
 *     `<externalFilesDir>/drivers/<id>/`. Each has a meta.json + the
 *     .so file.
 *  2. [fetchRemote] / [download] — pull the list of available drivers
 *     from K11MCH1/AdrenoToolsDrivers GitHub releases and install a
 *     pick by downloading + extracting its zip asset into the drivers
 *     dir.
 *  3. [applyToNative] — push the active selection to the JNI side via
 *     `NativeApp.setCustomVulkanDriver`. Read by VKLoader on the next
 *     MTGS::Open. Pass null to revert to the system loader.
 *
 * Storage layout matches the AdrenoToolsDrivers zip schema (the same
 * one Yuzu/Strato/Vita3K consume) so any driver pack from that ecosystem
 * drops in.
 */
object CustomDriver {

    private const val TAG = "CustomDriver"

    /** Source repos for the remote driver list. Each ships GitHub releases
     *  whose .zip assets are adrenotools driver packs (`meta.json` +
     *  `libvulkan_freedreno.so` at the root; meta.json is synthesized when a
     *  pack omits it). Listed in display order.
     *
     *  `idPrefix` is folded into each driver's id so two repos can't collide
     *  (and so a re-listed driver still matches its install). It is EMPTY for
     *  K11MCH1 so its ids stay byte-identical to older builds — existing
     *  installs keep matching; only new sources get a prefix. */
    private data class DriverSource(
        val label: String,
        val releasesUrl: String,
        val idPrefix: String,
        /** Whether to list this source for the device's GL_RENDERER (null when unknown).
         *  Sources that only build for one GPU family say so here; the rest list everywhere. */
        val supports: (renderer: String?) -> Boolean = { true },
        /** Which .zip assets are Android driver packs. For repos that also publish packages for
         *  other hosts in the same release; the rest list every .zip. */
        val acceptsAsset: (assetName: String) -> Boolean = { true },
    )
    /** The GPUs MaliSX2 drives, from its README as of 0.6.2: every Mali of arch 7 (Bifrost G31, G51,
     *  G52, G76), arch 9 (Valhall G57, G68, G77, G78, G78AE included), arch 10 (G310, G510, G610,
     *  G710), arch 11 (G615, G715, Immortalis-G715 included) and arch 12 (G620, G720; the Dimensity
     *  8400's G720 MC7 among them). Not the arch 6 Bifrost parts (G71, G72), not Midgard (T-series),
     *  not arch 13 on (G625, G725, G925, the G1 parts of the Dimensity 9500). The renderer reads like "Mali-G57 MC2" or "Mali-G715-Immortalis MC11". No \b
     *  after the number so "G78AE" matches; (?!\d) keeps G31 from matching G310 and G51 from G510.
     *  An unknown renderer matches nothing, so only a Mali it drives ever sees it. */
    private val MALISX2_SUPPORTED_MALI =
        Regex("""\bG(?:31|51|52|57|68|76|77|78|310|510|610|615|620|710|715|720)(?!\d)""", RegexOption.IGNORE_CASE)
    internal fun isMaliSX2Supported(renderer: String?): Boolean =
        renderer != null &&
            (renderer.contains("Mali", ignoreCase = true) || renderer.contains("Immortalis", ignoreCase = true)) &&
            MALISX2_SUPPORTED_MALI.containsMatchIn(renderer)

    // The driver offer after an app update ([DriverUpdateOffer]), ported from ARMSX2 (bmdhacks,
    // 9068051d4d, with its Adreno 8xx table from 48f7ba84e3 and 93f543fa71). ARMSX3 offers
    // bmd's Turnip to every Adreno it drives, and MaliSX2 only to players already on it: for others
    // it stays a suggestion in the driver list, since Arm's own recent drivers are faster on some
    // Mali parts.

    /** Qualcomm's "A" marketing names, which some GL drivers report in GL_RENDERER instead of the
     *  model number, and the model each one is. The Anbernic RG 55G1's "Adreno (TM) A12" is an
     *  Adreno 613. */
    private val ADRENO_MARKETING_MODELS = mapOf(12 to 613)
    private val ADRENO_MARKETING_NAME = Regex("""Adreno[^A-Za-z0-9]*(?:TM[^A-Za-z0-9]*)?A(\d{1,2})(?!\d)""", RegexOption.IGNORE_CASE)

    /** [renderer] with a listed marketing name replaced by its model number ("Adreno (TM) A12" ->
     *  "Adreno (TM) 613"). Anything else comes back unchanged. */
    internal fun withAdrenoModelNumber(renderer: String?): String? {
        if (renderer == null) return null
        val number = ADRENO_MARKETING_NAME.find(renderer)?.groups?.get(1) ?: return renderer
        val model = ADRENO_MARKETING_MODELS[number.value.toInt()] ?: return renderer
        return renderer.replaceRange(number.range.first - 1, number.range.last + 1, model.toString())
    }

    /** Adreno 6xx and 7xx, and the 8xx parts bmd's Turnip lists in its device table: 810, 812, 825,
     *  829, 830, 831, 840, 845 and 850. On any other 8xx number the pack finds no device it knows, so
     *  those parts are not offered it. GL_RENDERER reads like "Adreno (TM) 740". */
    private val ADRENO_ARMSX2_TURNIP = Regex("""Adreno\D*([67]\d\d|8(?:10|12|25|29|30|31|40|45|50))(?!\d)""", RegexOption.IGNORE_CASE)
    internal fun isArmsx2TurnipPart(renderer: String?): Boolean {
        val r = withAdrenoModelNumber(renderer) ?: return false
        return ADRENO_ARMSX2_TURNIP.containsMatchIn(r)
    }

    private const val ARMSX2_TURNIP_PREFIX = "armsx2turnip"
    private const val MALISX2_PREFIX = "malisx2"

    /** The source the offer is for on [renderer]: bmd's Turnip where it is built for this GPU, MaliSX2
     *  where the global driver [globalId] is already one of its releases, or null for neither (the
     *  driver in use stays). */
    private fun offerSource(renderer: String?, globalId: String): DriverSource? {
        val prefix = when {
            isArmsx2TurnipPart(renderer) -> ARMSX2_TURNIP_PREFIX
            isMaliSX2Supported(renderer) && globalId.startsWith("$MALISX2_PREFIX-") -> MALISX2_PREFIX
            else -> return null
        }
        return DRIVER_SOURCES.firstOrNull { it.idPrefix == prefix }
    }

    /** Name of the source offered for [renderer] to a player on [globalId], or null when nothing is.
     *  Cheap and offline. */
    fun offerLabel(renderer: String?, globalId: String): String? = offerSource(renderer, globalId)?.label

    /** What the offer calls the driver from [sourceLabel]: "ARMSX2 Turnip", "MaliSX2". */
    internal fun offerName(sourceLabel: String): String = sourceLabel.substringAfter(" · ")

    /** Whether the pack [id] is a later release than [than], going by the numbers of the release tag
     *  each id starts with after its source ("axfl3-012", "v0.7.3"). True when they cannot be compared:
     *  packs of different sources, or a tag without numbers. A release taken down again leaves an
     *  older one at the head of the list, which is not an update. */
    internal fun isLaterRelease(id: String, than: String): Boolean {
        val prefix = listOf(ARMSX2_TURNIP_PREFIX, MALISX2_PREFIX)
            .firstOrNull { id.startsWith("$it-") && than.startsWith("$it-") } ?: return true
        fun release(of: String): List<Int>? =
            Regex(if (prefix == MALISX2_PREFIX) """v?(\d+)\.(\d+)(?:\.(\d+))?""" else """axfl(\d+)-(\d+)""")
                .matchAt(of, prefix.length + 1)?.groupValues?.drop(1)?.map { it.toIntOrNull() ?: 0 }
        val a = release(id) ?: return true
        val b = release(than) ?: return true
        val differ = a.indices.firstOrNull { a[it] != b[it] } ?: return id != than
        return a[differ] > b[differ]
    }

    /** The newest pack of the offered source, or null when there is none or the release list can't
     *  be read. Blocks on the network: call it from Dispatchers.IO. GitHub lists releases newest first. */
    fun fetchOffer(renderer: String?, globalId: String): RemoteDriver? {
        val src = offerSource(renderer, globalId) ?: return null
        return fetchSource(src, "ARMSX2/" + runCatching { NativeApp.getBuildVersion() }.getOrNull().orEmpty().ifEmpty { "dev" })
            .firstOrNull()
    }

    // ---- Built-in ARMSX2 Turnip ------------------------------------------------------------
    // bmd's Turnip ships inside the APK (assets/drivers) and is the default on every Adreno it is
    // built for. It used to arrive only through the offer after an update, so a fresh install ran
    // Qualcomm's system driver until the player took the offer, and anyone who declined stayed
    // there. Installed under the id a download of the same release gets, so the offer sees it as
    // the driver already in use and the driver list shows it once.

    private const val BUNDLED_TAG = "axfl3-012"
    private const val BUNDLED_ASSET_NAME = "turnip-axfl3-012-android.zip"
    private const val BUNDLED_ASSET = "drivers/$BUNDLED_ASSET_NAME"
    private const val KEY_BUNDLED_ADOPTED = "driver.bundled.adopted"
    private const val KEY_BUNDLED_LAST = "driver.bundled.lastId"

    /** Id of the built-in pack. */
    val bundledId: String = makeId("$ARMSX2_TURNIP_PREFIX-$BUNDLED_TAG", BUNDLED_ASSET_NAME)

    /** Whether this GPU should run the built-in Turnip: an Adreno part bmd's build lists. */
    fun bundledApplies(renderer: String? = GpuInfo.rendererName()): Boolean =
        isArmsx2TurnipPart(renderer) && runCatching { NativeApp.supportsCustomVulkanDriver() }.getOrDefault(true)

    /**
     * At startup: unpack the built-in Turnip if it is not installed, and make it the global driver
     *  - once, for everyone on the system driver or an older ARMSX2 Turnip (nothing on record can
     *    tell "never changed it" from "chose the system driver", and Turnip is the driver ARMSX3 is
     *    built and tested against on Adreno; anyone who wants the system driver back can pick it);
     *  - and whenever a new app version brings a newer one, for anyone still on an older ARMSX2
     *    Turnip.
     * Another pack the player picked, and every game's own pick, are left alone. Adreno only.
     */
    fun adoptBundled(context: Context) {
        if (!bundledApplies()) return
        val ready = listInstalled(context).any { it.id == bundledId } ||
            runCatching {
                context.assets.open(BUNDLED_ASSET).use { installFromStream(context, bundledId, it) }
            }.getOrNull() != null
        if (!ready) {
            Log.w(TAG, "built-in Turnip could not be unpacked")
            return
        }
        val prefs = MainActivityRuntime.prefs
        val global = com.armsx2.config.ConfigStore.loadGlobal()
        val current = global.customDriverId
        val olderTurnip = current != bundledId && current.startsWith("$ARMSX2_TURNIP_PREFIX-") &&
            isLaterRelease(bundledId, current)
        val adopt = if (!prefs.getBoolean(KEY_BUNDLED_ADOPTED, false)) current.isBlank() || olderTurnip
        else prefs.getString(KEY_BUNDLED_LAST, null) != bundledId && olderTurnip
        if (adopt) {
            com.armsx2.config.ConfigStore.saveGlobal(global.copy(customDriverId = bundledId))
            Log.i(TAG, "global driver: '${current.ifBlank { "system" }}' -> built-in $bundledId")
        }
        prefs.edit().putBoolean(KEY_BUNDLED_ADOPTED, true).putString(KEY_BUNDLED_LAST, bundledId).apply()
    }

    /** Whether the installed pack [id] came from the source labelled [sourceLabel]. False for
     *  K11MCH1, whose ids carry no prefix, and for local imports. */
    internal fun isFromSource(id: String, sourceLabel: String): Boolean {
        val prefix = DRIVER_SOURCES.firstOrNull { it.label == sourceLabel }?.idPrefix
        return !prefix.isNullOrEmpty() && id.startsWith("$prefix-")
    }

    /** Installs [pack], unless it is installed already, and makes it the global driver. It takes
     *  effect when a game next starts. Null when the download or the extraction failed. */
    suspend fun installAsGlobal(context: Context, pack: RemoteDriver): InstalledDriver? {
        val installed = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val pick = listInstalled(context).firstOrNull { it.id == pack.id } ?: download(context, pack)
            if (pick != null) {
                runCatching {
                    val global = com.armsx2.config.ConfigStore.loadGlobal()
                    com.armsx2.config.ConfigStore.saveGlobal(global.copy(customDriverId = pick.id))
                }
            }
            pick
        } ?: return null
        MainActivityRuntime.customDriverId.value = installed.id
        // The settings screens hold the global settings while no game is open; keep their copy in
        // step, or the next save from them would write the old driver back.
        val overlay = com.armsx2.ui.InGameOverlay
        if (overlay.settingsScope.value == com.armsx2.config.SettingsScope.Global) {
            overlay.settingsState.value = overlay.settingsState.value.copy(customDriverId = installed.id)
        }
        return installed
    }

    private val DRIVER_SOURCES = listOf(
        // bmdhacks/malisx2: a Vulkan driver for Mali on the stock kbase kernel driver, built for
        // ARMSX2. One adrenotools pack per release (meta.json + libvulkan_malisx2.so), loaded like
        // the Turnip packs. Listed first, and only on the Mali GPUs it drives.
        DriverSource(
            "bmdhacks · MaliSX2",
            "https://api.github.com/repos/bmdhacks/malisx2/releases",
            "malisx2",
            supports = ::isMaliSX2Supported,
        ),
        // bmdhacks/armsx2-turnip: Mesa Turnip with the ARMSX2 patches, the driver ARMSX2 installs
        // on Adreno (axfl3-007 added the Adreno 825/845/850). Each release also carries a Linux
        // tarball for ROCKNIX, so only the -android.zip pack is offered. Listed first on Adreno.
        DriverSource(
            "bmdhacks · ARMSX2 Turnip",
            "https://api.github.com/repos/bmdhacks/armsx2-turnip/releases",
            "armsx2turnip",
            supports = { renderer -> renderer == null || renderer.contains("Adreno", ignoreCase = true) },
            acceptsAsset = { name -> name.endsWith("-android.zip", ignoreCase = true) },
        ),
        DriverSource(
            "AdrenoToolsDrivers",
            "https://api.github.com/repos/K11MCH1/AdrenoToolsDrivers/releases",
            "",
        ),
        DriverSource(
            "MrPurple · purple-turnip",
            "https://api.github.com/repos/MrPurple666/purple-turnip/releases",
            "purpleturnip",
        ),
        // Scheduled biweekly freedreno/Turnip adrenotools builds (incl. Gen8 + a7xx
        // Qualcomm driver packages). Same GitHub-releases meta.json format as above.
        DriverSource(
            "StevenMXZ · Adreno-Tools",
            "https://api.github.com/repos/StevenMXZ/Adreno-Tools-Drivers/releases",
            "stevenmxz",
        ),
        // crueter's GameHub Turnip packs, tuned for Snapdragon 8 Elite / Adreno 8xx
        // (Gen 8). Same GitHub-releases adrenotools zip format as the sources above.
        DriverSource(
            "crueter · GameHub 8Elite",
            "https://api.github.com/repos/crueter/GameHub-8Elite-Drivers/releases",
            "gamehub8e",
        ),
        // PojavLauncherTeam/freedreno-builder — biweekly Mesa Turnip builds (archived at
        // Mesa ~Jan 2025). Each release ships a bare libvulkan_freedreno.so (no meta.json,
        // synthesized on install). A solid known-good Turnip for older Adreno 6xx /
        // Android 10 devices.
        DriverSource(
            "PojavLauncherTeam · freedreno (A10)",
            "https://api.github.com/repos/PojavLauncherTeam/freedreno-builder/releases",
            "freedrenobuilder",
        ),
        // WearyConcern1165/ExynosTools — driver packs for Samsung Xclipse (Exynos) GPUs.
        // Same GitHub-releases adrenotools .zip format as the sources above.
        DriverSource(
            "WearyConcern1165 · ExynosTools",
            "https://api.github.com/repos/WearyConcern1165/ExynosTools/releases",
            "exynostools",
        ),
        // avavo/MdiEx — the packs ExynosTools republishes, released here first and newer: one zip
        // per Exynos chip (2200, 2400, 2600, ...) plus a chip-neutral "Nativo" base. Same meta.json
        // zip format. Xclipse only, so it is listed only where GL_RENDERER names an Xclipse part.
        DriverSource(
            "avavo · MdiEx",
            "https://api.github.com/repos/avavo/MdiEx/releases",
            "mdiex",
            supports = { r -> r == null || r.contains("Xclipse", ignoreCase = true) },
        ),
        // JimVulkan/radv-xclipse: Mesa's RADV ported to every Xclipse GPU (920 to 960). Each release also
        // ships a Wayland package (for Bannerlator) and a glibc one (for Linux under Termux); only the
        // plain zip (meta.json + vulkan.radeon.so) is an Android driver pack. Xclipse only, as for MdiEx.
        DriverSource(
            "JimVulkan · RADV Xclipse",
            "https://api.github.com/repos/JimVulkan/radv-xclipse/releases",
            "radvxclipse",
            supports = { r -> r == null || r.contains("Xclipse", ignoreCase = true) },
            acceptsAsset = { a -> !a.contains("-wayland-", ignoreCase = true) && !a.contains("-glibc-", ignoreCase = true) },
        ),
    )

    /** Sane default for the driver's library soname when meta.json
     *  doesn't include one. Every Turnip release we care about uses
     *  this name, but the field is technically optional in the schema. */
    private const val DEFAULT_LIBRARY_NAME = "libvulkan_freedreno.so"

    /** A driver extracted under `<externalFilesDir>/drivers/<id>/`. */
    data class InstalledDriver(
        val id: String,
        val name: String,
        val description: String,
        val author: String,
        val vendor: String,
        val version: String,
        val libraryName: String,
        val driverDir: File,
    ) {
        val driverFile: File get() = File(driverDir, libraryName)
        /** Subdirectory the driver may write its shader cache into. The
         *  redirect hook captures the driver's file IO to this prefix
         *  so it doesn't try to write under `/system/`. */
        val redirectDir: File get() = File(driverDir, "cache")
    }

    /** A driver listed on the GitHub releases page (not yet installed). */
    data class RemoteDriver(
        val id: String,
        val releaseName: String,
        val assetName: String,
        val tagName: String,
        val publishedAt: String,
        val assetUrl: String,
        val sizeBytes: Long,
        val source: String = "",
        /** What a list shows for it: the release's name, or the zip's own name when the release
         *  ships one zip per device (MdiEx: 1480, 2200, 2400, ...), so each row says which one it is. */
        val title: String = releaseName,
    )

    // ---- Installed drivers --------------------------------------------------

    /** Drivers MUST live under internal app-private storage (`filesDir`,
     *  resolves to `/data/user/0/<pkg>/files/`). `getExternalFilesDir`
     *  returns the sdcard-style `/storage/emulated/0/...` mount which is
     *  hardened against dlopen — dlopen reports "Permission denied"
     *  trying to map shared-object segments from there. The adrenotools
     *  driver.h header explicitly calls this out:
     *  "This path MUST NOT be on sdcard/storage. ... Otherwise you will
     *   get permission denied because dlopen() can't be done on *.so
     *   libraries that any random user or application can manipulate
     *   (which would be a security risk)." */
    private fun driversRoot(context: Context): File =
        File(context.filesDir, "drivers").apply { mkdirs() }

    /** Enumerate installed drivers. Skips dirs that don't have a
     *  meta.json or whose .so file is missing — those are mid-install
     *  or corrupted and the user can re-download. */
    fun listInstalled(context: Context): List<InstalledDriver> {
        val root = driversRoot(context)
        val dirs = root.listFiles { f -> f.isDirectory } ?: return emptyList()
        return dirs.mapNotNull { dir ->
            val metaFile = File(dir, "meta.json")
            if (!metaFile.exists()) return@mapNotNull null
            val text = runCatching { metaFile.readText() }.getOrNull() ?: return@mapNotNull null
            val json = runCatching { JSONObject(text) }.getOrNull() ?: return@mapNotNull null
            val libName = json.optString("libraryName").ifEmpty { DEFAULT_LIBRARY_NAME }
            if (!File(dir, libName).exists()) return@mapNotNull null
            InstalledDriver(
                id = dir.name,
                name = json.optString("name").ifEmpty { dir.name },
                description = json.optString("description"),
                author = json.optString("author"),
                vendor = json.optString("vendor"),
                version = json.optString("driverVersion").ifEmpty { json.optString("packageVersion") },
                libraryName = libName,
                driverDir = dir,
            )
        }.sortedBy { it.name.lowercase() }
    }

    /** Recursively remove an installed driver. */
    fun delete(installed: InstalledDriver) {
        installed.driverDir.deleteRecursively()
    }

    // ---- GitHub release list ------------------------------------------------

    /** The release list, fetched once per process on an app-wide scope: a screen that starts the
     *  fetch may be gone before it ends (the XMB composes its lists out of sight and drops them),
     *  and the result must still land. null = not fetched yet. */
    // Compose state, so any list that reads them (the XMB keeps its first copy of a hosted list's
    // children lambda) recomposes when the fetch lands
    var remote by androidx.compose.runtime.mutableStateOf<List<RemoteDriver>?>(null)
        private set
    var remoteLoading by androidx.compose.runtime.mutableStateOf(false)
        private set
    private val fetchLock = Any()
    /** App-wide scope for work a screen starts but may not outlive (XMB lists are dropped). */
    val fetchScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    /** Start the fetch unless one is running or a list is already in (force: fetch again). */
    fun requestRemote(force: Boolean = false) {
        synchronized(fetchLock) {
            if (!force && remote != null) return
            if (remoteLoading) return
            remoteLoading = true
        }
        fetchScope.launch {
            val r = runCatching { fetchRemote() }.getOrElse { Log.w(TAG, "fetchRemote failed: ${it.message}"); emptyList() }
            Log.i(TAG, "fetchRemote: ${r.size} drivers")
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                remote = r
                remoteLoading = false
            }
        }
    }

    /** Fetch every source that supports [renderer] (the system GL_RENDERER, probed once and
     *  cached by GpuInfo) and flatten into one RemoteDriver per .zip asset. Suspending — caller
     *  must wrap in `withContext(Dispatchers.IO)` (the JNI call blocks the
     *  calling thread). Returns empty list on any network/parse error;
     *  callers can detect "I had drivers shown a moment ago, now
     *  nothing" by tracking the previous size. */
    fun fetchRemote(renderer: String? = GpuInfo.rendererName()): List<RemoteDriver> {
        val userAgent = "ARMSX2/" + runCatching {
            NativeApp.getBuildVersion()
        }.getOrNull().orEmpty().ifEmpty { "dev" }
        val out = mutableListOf<RemoteDriver>()
        val seen = HashSet<String>()
        // Sequential per source; one dead/rate-limited source returns empty and
        // never blanks the others. Dedup by id guards the LazyVerticalGrid key set.
        for (src in DRIVER_SOURCES) {
            if (!src.supports(renderer)) continue
            for (rd in fetchSource(src, userAgent)) {
                if (seen.add(rd.id)) out += rd
            }
        }
        return out
    }

    /** Fetch one source's releases and flatten into one RemoteDriver per .zip
     *  asset. Empty on any network/parse error so a single failing source can't
     *  blank the whole list. */
    private fun fetchSource(src: DriverSource, userAgent: String): List<RemoteDriver> {
        val resp = runCatching {
            HttpClient.doRequest(src.releasesUrl, "GET", null, userAgent, 15000)
        }.getOrNull() ?: return emptyList()
        if (resp.statusCode != 200 || resp.data.isEmpty()) {
            Log.w(TAG, "fetchRemote(${src.label}): status=${resp.statusCode}, size=${resp.data.size}")
            return emptyList()
        }

        val text = runCatching { String(resp.data, Charsets.UTF_8) }.getOrNull() ?: return emptyList()
        val arr = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()

        val out = mutableListOf<RemoteDriver>()
        for (i in 0 until arr.length()) {
            val release = arr.optJSONObject(i) ?: continue
            val tag = release.optString("tag_name").ifEmpty { release.optString("name") }
            val releaseName = release.optString("name").ifEmpty { tag }
            val publishedAt = release.optString("published_at")
            val assets = release.optJSONArray("assets") ?: continue
            val zips = (0 until assets.length()).count {
                assets.optJSONObject(it)?.optString("name")
                    ?.let { n -> n.endsWith(".zip", ignoreCase = true) && src.acceptsAsset(n) } == true
            }
            for (j in 0 until assets.length()) {
                val asset = assets.optJSONObject(j) ?: continue
                val assetName = asset.optString("name")
                if (!assetName.endsWith(".zip", ignoreCase = true) || !src.acceptsAsset(assetName)) continue
                val url = asset.optString("browser_download_url")
                if (url.isEmpty()) continue
                val size = asset.optLong("size", 0L)
                // ID scopes by tag (a repo can ship the same asset filename in
                // multiple releases) and by source prefix (so two repos can't
                // collide). idPrefix is "" for K11MCH1 → ids unchanged.
                val idTag = if (src.idPrefix.isEmpty()) tag else "${src.idPrefix}-$tag"
                out += RemoteDriver(
                    id = makeId(idTag, assetName),
                    releaseName = releaseName,
                    assetName = assetName,
                    tagName = tag,
                    publishedAt = publishedAt,
                    assetUrl = url,
                    sizeBytes = size,
                    source = src.label,
                    title = if (zips > 1) zipTitle(assetName) else releaseName,
                )
            }
        }
        return out
    }

    /** "MdiEx_1480_v3.6.zip" -> "MdiEx 1480 v3.6". */
    private fun zipTitle(assetName: String): String =
        assetName.substring(0, assetName.length - ".zip".length).replace('_', ' ').trim().ifEmpty { assetName }

    /** Stable id from `<tag>-<assetBase>`. Strips ".zip" + non-filename
     *  chars so the driver dir name is dlopen-safe (paths get fed straight
     *  to adrenotools, which feeds them to dlopen). The tag prefix
     *  disambiguates assets that share a filename across releases. */
    private fun makeId(tag: String, assetName: String): String {
        val base = assetName.removeSuffix(".zip").removeSuffix(".ZIP")
        val combined = if (tag.isNotEmpty()) "$tag-$base" else base
        return combined.replace(Regex("[^A-Za-z0-9._-]"), "_").lowercase()
    }

    // ---- Download + install -------------------------------------------------

    /** Download a remote driver and extract it into
     *  `<externalFilesDir>/drivers/<id>/`. Suspending — caller wraps in
     *  IO dispatcher. `onProgress` is called with bytesRead/total during
     *  the HTTP download phase (extraction is fast enough to not need
     *  progress). Returns the InstalledDriver on success, null on any
     *  failure (caller checks return). */
    fun download(
        context: Context,
        remote: RemoteDriver,
        onProgress: ((Long, Long) -> Unit)? = null,
    ): InstalledDriver? {
        val userAgent = "ARMSX2/" + runCatching {
            NativeApp.getBuildVersion()
        }.getOrNull().orEmpty().ifEmpty { "dev" }

        // HttpClient.doRequest returns the whole body as byte[]; for a
        // ~30MB driver zip this is fine. If we ever ship drivers >100MB
        // we'd want a streaming download API; not worth it today.
        val resp = runCatching {
            HttpClient.doRequest(remote.assetUrl, "GET", null, userAgent, 60_000)
        }.getOrNull() ?: return null
        if (resp.statusCode != 200 || resp.data.isEmpty()) {
            Log.w(TAG, "download: status=${resp.statusCode}, size=${resp.data.size}")
            return null
        }
        onProgress?.invoke(resp.data.size.toLong(), remote.sizeBytes.coerceAtLeast(resp.data.size.toLong()))

        return installFromStream(context, remote.id, resp.data.inputStream())
    }

    /** Install a driver from a user-picked local .zip URI (via SAF
     *  OpenDocument). Synchronous IO — call from a coroutine on
     *  Dispatchers.IO. Returns the InstalledDriver on success, null
     *  on any extract / validation failure. The id is derived from
     *  the URI's last segment so re-importing the same file is
     *  idempotent. */
    fun installFromUri(context: Context, uri: Uri): InstalledDriver? {
        val filename = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')
            ?: "imported_driver.zip"
        val id = makeId("local", filename)
        val stream = runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()
        if (stream == null) {
            Log.w(TAG, "installFromUri: couldn't open $uri")
            return null
        }
        return stream.use { installFromStream(context, id, it) }
    }

    /** Shared extract+commit path used by both [download] and
     *  [installFromUri]. Reads the entire zip into a tmp dir, validates
     *  meta.json + library .so, then renames into place under
     *  drivers/<id>/. */
    private fun installFromStream(context: Context, id: String, stream: InputStream): InstalledDriver? {
        val targetDir = File(driversRoot(context), id)
        val tmpDir = File(driversRoot(context), "$id.tmp").also {
            if (it.exists()) it.deleteRecursively()
            it.mkdirs()
        }

        try {
            ZipInputStream(stream).use { zin ->
                while (true) {
                    val entry = zin.nextEntry ?: break
                    val name = entry.name
                    if (name.contains("..") || name.startsWith("/")) {
                        Log.w(TAG, "install: skipping suspicious entry $name")
                        continue
                    }
                    // K11MCH1 zips put files at the root. If a zip ever
                    // nests, flatten to root for our adrenotools driverDir
                    // contract (driverName resolves directly inside driverDir).
                    val outName = name.substringAfterLast('/')
                    if (outName.isEmpty() || entry.isDirectory) continue
                    val outFile = File(tmpDir, outName)
                    FileOutputStream(outFile).use { fos ->
                        zin.copyTo(fos)
                    }
                    zin.closeEntry()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "install: extract failed: ${e.message}")
            tmpDir.deleteRecursively()
            return null
        }

        // Some sources ship a bare libvulkan_*.so with no meta.json (e.g.
        // PojavLauncherTeam/freedreno-builder). Synthesize a minimal manifest so those
        // still install as adrenotools packs — honoring the DRIVER_SOURCES contract above.
        val meta = File(tmpDir, "meta.json")
        if (!meta.exists()) {
            val soFile = tmpDir.listFiles { f -> f.isFile && f.name.endsWith(".so") }?.firstOrNull()
            if (soFile != null) {
                val synthLib = if (File(tmpDir, DEFAULT_LIBRARY_NAME).exists()) DEFAULT_LIBRARY_NAME else soFile.name
                runCatching {
                    meta.writeText(
                        JSONObject().apply {
                            put("schemaVersion", 1)
                            put("name", id)
                            put("description", "Turnip / freedreno (synthesized manifest)")
                            put("author", "freedreno-builder")
                            put("vendor", "Mesa")
                            put("driverVersion", "")
                            put("minApi", 24)
                            put("libraryName", synthLib)
                        }.toString()
                    )
                    Log.i(TAG, "install: synthesized meta.json ($synthLib)")
                }
            }
        }
        if (!meta.exists()) {
            Log.w(TAG, "install: zip missing meta.json")
            tmpDir.deleteRecursively()
            return null
        }
        val libName = runCatching {
            JSONObject(meta.readText()).optString("libraryName").ifEmpty { DEFAULT_LIBRARY_NAME }
        }.getOrDefault(DEFAULT_LIBRARY_NAME)
        if (!File(tmpDir, libName).exists()) {
            Log.w(TAG, "install: zip missing $libName")
            tmpDir.deleteRecursively()
            return null
        }

        if (targetDir.exists()) targetDir.deleteRecursively()
        if (!tmpDir.renameTo(targetDir)) {
            Log.w(TAG, "install: rename $tmpDir -> $targetDir failed")
            tmpDir.deleteRecursively()
            return null
        }
        File(targetDir, "cache").mkdirs()

        return listInstalled(context).firstOrNull { it.id == id }
    }

    // ---- Turnip options ------------------------------------------------------
    // Mesa drivers take their tuning from the process environment, the way Eden's Freedreno
    // settings page sets it: FD_DEV_FEATURES is read each time the Vulkan device is created, so
    // it follows the next game start; TU_DEBUG is read once, when the driver first loads. The
    // Qualcomm driver reads none of it, so these do nothing unless a Turnip build is in use.
    // Ported from ARMSX2 (8f81a59c57).

    private const val KEY_UBWC_HINT = "driver.turnip.ubwcFlagHint"
    private const val KEY_ENV = "driver.turnip.env"
    private const val UBWC_HINT = "enable_tp_ubwc_flag_hint"

    // Only the Mesa families. The same environment carries the app's own switches (the core's
    // ARMSX3_* levers, the Vulkan loader path), and a stray line must not be able to reach those.
    private val ENV_PREFIXES = listOf("FD_", "TU_", "IR3_", "MESA_")
    private val ENV_NAME = Regex("[A-Z][A-Z0-9_]*")

    /** What [applyDriverEnv] set last time, so a variable taken out is also taken back. */
    private val appliedEnv = HashSet<String>()

    /** FD_DEV_FEATURES enable_tp_ubwc_flag_hint=1: can fix glitches some recent Turnip builds
     *  show on certain Adreno GPUs. */
    fun ubwcFlagHint(): Boolean = MainActivityRuntime.prefs.getBoolean(KEY_UBWC_HINT, false)

    fun setUbwcFlagHint(on: Boolean) {
        MainActivityRuntime.prefs.edit().putBoolean(KEY_UBWC_HINT, on).apply()
    }

    /** The user's own variables, one NAME=value per line. */
    fun driverEnvText(): String = MainActivityRuntime.prefs.getString(KEY_ENV, "") ?: ""

    fun setDriverEnvText(text: String) {
        MainActivityRuntime.prefs.edit().putString(KEY_ENV, text).apply()
    }

    /** NAME=value lines, keeping only Mesa variables. Blank lines and # comments are skipped. */
    internal fun parseDriverEnv(text: String): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val name = line.substring(0, eq).trim()
            if (!ENV_NAME.matches(name) || ENV_PREFIXES.none { name.startsWith(it) }) continue
            out[name] = line.substring(eq + 1).trim()
        }
        return out
    }

    /** The variables to set: the user's lines, with the UBWC hint joined onto any
     *  FD_DEV_FEATURES they wrote (features are colon-separated). */
    internal fun driverEnv(text: String, ubwcHint: Boolean): LinkedHashMap<String, String> {
        val vars = parseDriverEnv(text)
        if (ubwcHint) {
            val features = vars["FD_DEV_FEATURES"].orEmpty()
            if (!features.split(':').any { it.substringBefore('=').trim() == UBWC_HINT })
                vars["FD_DEV_FEATURES"] =
                    if (features.isBlank()) "$UBWC_HINT=1" else "$features:$UBWC_HINT=1"
        }
        return vars
    }

    /** Put the Turnip options into the environment. Runs before each game start, ahead of the
     *  Vulkan device being created; a variable dropped since the last call is unset. */
    fun applyDriverEnv() {
        val vars = driverEnv(driverEnvText(), ubwcFlagHint())
        for (name in appliedEnv - vars.keys) runCatching { android.system.Os.unsetenv(name) }
        for ((name, value) in vars) runCatching { android.system.Os.setenv(name, value, true) }
        appliedEnv.clear()
        appliedEnv.addAll(vars.keys)
        if (vars.isNotEmpty())
            Log.i(TAG, "driver env: " + vars.entries.joinToString(" ") { "${it.key}=${it.value}" })
    }

    // ---- Native bridge ------------------------------------------------------

    /** Push the active selection to native. Pass null to revert to the
     *  system loader. The native side reads these on the next
     *  Vulkan::LoadVulkanLibrary call (first MTGS::Open), so this must
     *  be called BEFORE MainActivityRuntime.start()'s applyRendererPrefs runs the VM.
     *  Returns whether the driver asked for is the one in use: false when [installed] could
     *  not be loaded and the system driver runs in its place. */
    fun applyToNative(context: Context, installed: InstalledDriver?): Boolean {
        if (installed == null) {
            return NativeApp.setCustomVulkanDriver("", "", "", "")
        }
        // adrenotools' path resolution wants the driver dir to end with
        // a slash. The redirect dir doesn't strictly require it but we
        // pass it the same way for consistency.
        val driverDirPath = installed.driverDir.absolutePath + "/"
        val redirectDirPath = installed.redirectDir.apply { mkdirs() }.absolutePath + "/"
        val hookLibDir = context.applicationInfo.nativeLibraryDir
        return NativeApp.setCustomVulkanDriver(
            driverDirPath, installed.libraryName, redirectDirPath, hookLibDir)
    }
}
