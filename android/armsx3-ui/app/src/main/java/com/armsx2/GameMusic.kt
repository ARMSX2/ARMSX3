package com.armsx2

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.annotation.Keep
import androidx.compose.runtime.snapshotFlow
import com.armsx2.runtime.MainActivityRuntime
import com.armsx2.storage.ContentUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * A game's own music player (cellMusic): the songs a game plays from the player's music in
 * dev_hdd0/music, as custom soundtracks. The core's music handler calls in here from the
 * emulator's threads; desktop does the same through Qt's media player.
 *
 * Follows the game: holds while the game is paused or the app is left, and goes on after.
 * Reached by name from the core, so every entry point keeps its name (@Keep).
 */
@Keep
object GameMusic {
    private const val TAG = "GameMusic"
    private val lock = Any()
    private var player: MediaPlayer? = null
    private var path: String? = null
    private var volume = 1f
    // Playing as far as the game knows: a hold for a pause in the emulator keeps this set, so the
    // song goes on when the game does.
    private var playing = false
    private var held = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watch: Job? = null

    @Keep
    @JvmStatic
    fun play(file: String, rate: Float) = synchronized(lock) {
        val p = player ?: MediaPlayer().also { mp ->
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            mp.setOnCompletionListener { ended() }
            mp.setOnErrorListener { _, what, extra -> Log.w(TAG, "error $what/$extra on $path"); true }
            player = mp
            follow()
        }
        runCatching {
            if (path != file) {
                p.reset()
                open(p, file)
                p.prepare()
                path = file
            }
            p.setVolume(volume, volume)
            // Fast reverse plays forward at normal speed, as on desktop.
            runCatching { p.playbackParams = p.playbackParams.setSpeed(rate.coerceIn(0.5f, 2f)) }
            playing = true
            if (!held) p.start()
        }.onFailure {
            Log.w(TAG, "cannot play $file: ${it.message}")
            path = null
            playing = false
        }
        Unit
    }

    @Keep
    @JvmStatic
    fun pause() = synchronized(lock) {
        playing = false
        runCatching { player?.takeIf { it.isPlaying }?.pause() }
        Unit
    }

    @Keep
    @JvmStatic
    fun stop() = synchronized(lock) {
        playing = false
        runCatching { player?.takeIf { it.isPlaying }?.pause(); player?.seekTo(0) }
        Unit
    }

    @Keep
    @JvmStatic
    fun setVolume(value: Float) = synchronized(lock) {
        volume = value.coerceIn(0f, 1f)
        runCatching { player?.setVolume(volume, volume) }
        Unit
    }

    /** The game has closed its music player: let the song and the player go. */
    @Keep
    @JvmStatic
    fun release() = synchronized(lock) {
        watch?.cancel()
        watch = null
        runCatching { player?.release() }
        player = null
        path = null
        playing = false
        held = false
    }

    private fun open(p: MediaPlayer, file: String) {
        if (ContentUri.isDevicePath(file)) {
            val fd = ContentUri.openFd(file, "r", false)
            require(fd >= 0) { "no such file" }
            ParcelFileDescriptor.adoptFd(fd).use { p.setDataSource(it.fileDescriptor) }
        } else {
            require(File(file).isFile) { "no such file" }
            p.setDataSource(file)
        }
    }

    private fun ended() {
        synchronized(lock) { playing = false }
        // The game picks the next song (cellMusic's own thread, woken by this).
        runCatching { com.armsx3.core.ARMSX3.instance.gameMusicEnded() }
    }

    // Hold the song while the emulator is not running (paused, in the menu, or the app left,
    // which pauses it) and go on when it runs again.
    private fun follow() {
        if (watch != null) return
        watch = scope.launch {
            snapshotFlow { MainActivityRuntime.eState.value }.collect { state ->
                synchronized(lock) {
                    val p = player ?: return@synchronized
                    held = state != EmuState.RUNNING
                    runCatching {
                        if (held && p.isPlaying) p.pause()
                        else if (!held && playing && !p.isPlaying) p.start()
                    }
                }
            }
        }
    }
}
