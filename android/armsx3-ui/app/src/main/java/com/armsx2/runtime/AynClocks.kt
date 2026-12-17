package com.armsx2.runtime

import android.content.Context
import android.os.IBinder
import android.os.Parcel
import java.io.File

/**
 * A small CPU and GPU underclock while ARMSX3 plays on a TV, on AYN and Retroid handhelds.
 *
 * Android switches the TV off once the device reports critical heat, and on the Odin that is the
 * "skin" sensor at 60 C, which a long session reaches. Clocks a step or two below the top cost
 * little speed and a good share of the heat (power grows faster than clock speed), so the TV keeps
 * running.
 *
 * Clocks are system files, and these handhelds' firmware has a system service for exactly this
 * (PServerBinder): an app hands it a shell command and it runs it with the rights to write them.
 * No root and no setup. Devices without it are left alone. The protocol (transaction 0, an int32
 * count and that many strings, no interface token, the last string "0" for no output, commands up
 * to 255 bytes) is as documented by ClusterTune (github.com/AurelioB/ClusterTune, MIT), whose
 * underclocking is where the idea for this comes from.
 *
 * Rules, so it lives alongside ClusterTune or anything else that sets clocks:
 *  - A limit already below the hardware top is someone else's: left alone, never raised.
 *  - Only a limit still at exactly the value ARMSX3 set is put back; a later change is kept.
 *  - The cap holds only while ARMSX3 runs. Leaving it lifts the cap, and for a kill (no callback
 *    runs) each cap starts a small watcher through the same service, which puts the limit back as
 *    soon as the ARMSX3 process is gone. A record in prefs covers what is left after that.
 */
object AynClocks {
    private const val TAG = "ARMSX3"
    private const val PREF_SAVED = "tv.clocks.saved"
    private const val GPU_MAX = "/sys/class/kgsl/kgsl-3d0/max_gpuclk"
    private const val GPU_STEPS = "/sys/class/kgsl/kgsl-3d0/gpu_available_frequencies"
    private const val CPUFREQ = "/sys/devices/system/cpu/cpufreq"

    /** How far below the top: about 12%, the nearest clock step at or under it. */
    private const val CAP = 0.88

    @Volatile private var capped = false

    private fun binder(): IBinder? = runCatching {
        val sm = Class.forName("android.os.ServiceManager")
        sm.getMethod("checkService", String::class.java).invoke(null, "PServerBinder") as? IBinder
    }.getOrNull()?.takeIf { it.isBinderAlive }

    fun available(): Boolean = binder() != null

    private fun run(command: String): Boolean {
        val b = binder() ?: return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        if (command.toByteArray().size > 255) return false
        return try {
            data.writeInt(2)
            data.writeString(command)
            data.writeString("0")
            b.transact(0, data, reply, 0)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "TV clocks: the system service refused: ${e.message}")
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun read(path: String): String? = runCatching { File(path).readText().trim() }.getOrNull()

    private fun steps(text: String?): List<Long> = text?.split(' ')?.mapNotNull { it.trim().toLongOrNull() } ?: emptyList()

    private fun policies(): List<File> =
        File(CPUFREQ).listFiles { f -> f.name.startsWith("policy") }?.sortedBy { it.name } ?: emptyList()

    /** The highest step at or below [CAP] of the top one. */
    private fun capStep(steps: List<Long>): Long? {
        val top = steps.maxOrNull() ?: return null
        return steps.filter { it <= top * CAP }.maxOrNull()
    }

    /** One limit: the file, what it held, what ARMSX3 set. */
    private data class Limit(val path: String, val original: Long, val cap: Long) {
        fun encode() = "$path=$original=$cap"
        companion object {
            fun decode(s: String): Limit? = s.split('=').takeIf { it.size == 3 }?.let { p ->
                val o = p[1].toLongOrNull() ?: return null
                val c = p[2].toLongOrNull() ?: return null
                Limit(p[0], o, c)
            }
        }
    }

    private fun targets(): List<Limit> {
        val out = mutableListOf<Limit>()
        for (p in policies()) {
            val path = "${p.path}/scaling_max_freq"
            val now = read(path)?.toLongOrNull() ?: continue
            val top = read("${p.path}/cpuinfo_max_freq")?.toLongOrNull() ?: continue
            if (now < top) continue // capped by someone else: theirs
            val cap = capStep(steps(read("${p.path}/scaling_available_frequencies"))) ?: continue
            if (cap < now) out += Limit(path, now, cap)
        }
        val gpuSteps = steps(read(GPU_STEPS))
        val gpuNow = read(GPU_MAX)?.toLongOrNull()
        val gpuTop = gpuSteps.maxOrNull()
        if (gpuNow != null && gpuTop != null && gpuNow >= gpuTop) {
            capStep(gpuSteps)?.takeIf { it < gpuNow }?.let { out += Limit(GPU_MAX, gpuNow, it) }
        }
        return out
    }

    private fun saved(): List<Limit> =
        runCatching { MainActivityRuntime.prefs.getString(PREF_SAVED, null) }.getOrNull()
            ?.split(';')?.mapNotNull { Limit.decode(it) } ?: emptyList()

    fun capForTv(context: Context) {
        if (capped || !available()) return
        val limits = targets()
        if (limits.isEmpty()) {
            android.util.Log.i(TAG, "TV clocks: nothing to cap (already capped by something else, or no clock files)")
            return
        }
        MainActivityRuntime.prefs.edit().putString(PREF_SAVED, limits.joinToString(";") { it.encode() }).apply()
        capped = true
        val pid = android.os.Process.myPid()
        var set = 0
        for (l in limits) {
            if (run("echo ${l.cap} > ${l.path}")) set++
            // Puts this limit back once ARMSX3 is gone, unless it was changed meanwhile; and ends
            // by itself as soon as the limit is no longer ARMSX3's.
            val watcher = "f=${l.path};(while [ -d /proc/$pid ]&&[ \"$(cat ${'$'}f)\" = ${l.cap} ];do sleep 3;done;" +
                "[ \"$(cat ${'$'}f)\" = ${l.cap} ]&&echo ${l.original} >${'$'}f)&"
            if (!run(watcher)) android.util.Log.w(TAG, "TV clocks: no watcher for ${l.path} (${watcher.length} bytes)")
        }
        android.util.Log.i(TAG, "TV clocks: capped $set of ${limits.size} limits for the TV: " +
            limits.joinToString { "${it.path.substringAfterLast("cpufreq/")} ${it.original} -> ${it.cap}" })
    }

    @Volatile private var checkedAtStart = false

    /** Once per process: limits a crash or a kill left capped are put back. */
    fun restoreLeftover() {
        if (checkedAtStart) return
        checkedAtStart = true
        if (saved().isNotEmpty()) restore()
    }

    /** Puts back the limits [capForTv] set, each only if it still holds ARMSX3's value. */
    fun restore() {
        val limits = saved()
        if (limits.isNotEmpty() && available()) {
            var put = 0
            for (l in limits) {
                if (read(l.path)?.toLongOrNull() == l.cap && run("echo ${l.original} > ${l.path}")) put++
            }
            android.util.Log.i(TAG, "TV clocks: put back $put of ${limits.size} limits")
        }
        MainActivityRuntime.prefs.edit().remove(PREF_SAVED).apply()
        capped = false
    }
}
