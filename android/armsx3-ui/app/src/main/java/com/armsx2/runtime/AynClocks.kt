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
 * The original limits are kept in prefs until restored, so a crash or a kill while capped is undone
 * at the next start.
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

    private fun policies(): List<File> =
        File(CPUFREQ).listFiles { f -> f.name.startsWith("policy") }?.sortedBy { it.name } ?: emptyList()

    /** The highest step at or below [CAP] of the top one. */
    private fun capStep(steps: List<Long>): Long? {
        val top = steps.maxOrNull() ?: return null
        return steps.filter { it <= top * CAP }.maxOrNull()
    }

    fun capForTv(context: Context) {
        if (capped || !available()) return
        val saved = StringBuilder()
        val cmds = mutableListOf<String>()
        for (p in policies()) {
            val now = read("${p.path}/scaling_max_freq") ?: continue
            val steps = read("${p.path}/scaling_available_frequencies")?.split(' ')?.mapNotNull { it.toLongOrNull() }
                ?: continue
            val cap = capStep(steps) ?: continue
            saved.append("${p.path}/scaling_max_freq=$now;")
            cmds += "echo $cap > ${p.path}/scaling_max_freq"
        }
        read(GPU_MAX)?.let { now ->
            val steps = read(GPU_STEPS)?.split(' ')?.mapNotNull { it.toLongOrNull() }
            capStep(steps ?: emptyList())?.let { cap ->
                saved.append("$GPU_MAX=$now;")
                cmds += "echo $cap > $GPU_MAX"
            }
        }
        if (cmds.isEmpty()) return
        MainActivityRuntime.prefs.edit().putString(PREF_SAVED, saved.toString()).apply()
        capped = true
        val ok = cmds.count { run(it) }
        android.util.Log.i(TAG, "TV clocks: capped for the TV, $ok of ${cmds.size} limits set: $cmds")
    }

    @Volatile private var checkedAtStart = false

    /** Once per process: limits a crash or a kill left capped are put back. */
    fun restoreLeftover() {
        if (checkedAtStart) return
        checkedAtStart = true
        if (!runCatching { MainActivityRuntime.prefs.getString(PREF_SAVED, null) }.getOrNull().isNullOrEmpty()) restore()
    }

    /** Puts back the limits [capForTv] replaced; also undoes one left behind by a crash. */
    fun restore() {
        val saved = runCatching { MainActivityRuntime.prefs.getString(PREF_SAVED, null) }.getOrNull()
        if (saved.isNullOrEmpty()) { capped = false; return }
        val ok = saved.split(';').filter { '=' in it }.count {
            val (path, value) = it.split('=', limit = 2)
            run("echo $value > $path")
        }
        android.util.Log.i(TAG, "TV clocks: restored $ok limits")
        MainActivityRuntime.prefs.edit().remove(PREF_SAVED).apply()
        capped = false
    }
}
