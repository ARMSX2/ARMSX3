package com.armsx2.runtime

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Process
import com.armsx2.input.SessionPins
import java.io.File

/**
 * Restarts ARMSX3 and boots a game in the fresh process.
 *
 * Used when the previous game will not finish stopping. Seen with SSX (12-15): the graphics
 * thread ran out of video memory while the game was being stopped and died, and the stop then
 * hung clearing the renderer's objects, so the emulator never reached "stopped". Booting over a
 * half-stopped emulator cannot work, and before this the player got "Game failed to start" and
 * had to close the app by hand. A new process starts clean whatever the stop left behind.
 *
 * Runs in its own process (":restart" in the manifest), so it outlives the app process it was
 * started from. It waits for that process to be gone, then opens the main activity with the
 * game to boot and finishes.
 */
class RestartActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val oldPid = intent.getIntExtra(EXTRA_PID, 0)
        val game = intent.getStringExtra(EXTRA_BOOT)
        Thread {
            // The app process kills itself right after starting this; give it up to 5 s.
            var waited = 0
            while (oldPid > 0 && File("/proc/$oldPid").exists() && waited < 5000) {
                Thread.sleep(50)
                waited += 50
            }
            runOnUiThread {
                val main = Intent(this, com.armsx2.Main::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                if (game != null) main.putExtra(EXTRA_BOOT, game)
                    .putExtra(SessionPins.EXTRA_PLAYERS, intent.getStringArrayExtra(SessionPins.EXTRA_PLAYERS))
                startActivity(main)
                finish()
                Process.killProcess(Process.myPid())
            }
        }.start()
    }

    companion object {
        /** The game the restarted app boots: the same string the core was asked to boot. */
        const val EXTRA_BOOT = "com.armsx3.RESTART_BOOT"
        private const val EXTRA_PID = "com.armsx3.RESTART_OLD_PID"

        /** Restart the app and boot [game] in the new process. Does not return. */
        fun restartAndBoot(context: Context, game: String?) {
            android.util.Log.w("ARMSX3", "restarting the app to boot $game: the last game did not stop")
            context.startActivity(
                Intent(context, RestartActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(EXTRA_PID, Process.myPid())
                    .putExtra(EXTRA_BOOT, game)
                    .putExtra(SessionPins.EXTRA_PLAYERS, MainActivityRuntime.launchPlayers.toTypedArray()),
            )
            Process.killProcess(Process.myPid())
        }
    }
}
