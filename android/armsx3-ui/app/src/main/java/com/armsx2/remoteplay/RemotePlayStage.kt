package com.armsx2.remoteplay

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.armsx3.core.ARMSX3
import org.webrtc.ArmsxVideoEncoderFactory
import org.webrtc.CapturerObserver
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

private const val TAG = "RemotePlay"

/** One friend's end of the running game's picture and sound ([RemotePlayStage]). */
internal interface StageViewer {
    val videoObserver: CapturerObserver

    /** The friend plays Opus; otherwise they get plain samples. */
    val wantsOpus: Boolean

    /** rp-audio thread. */
    fun sendPcm(pcm: ByteBuffer, frames: Int)

    /** rp-audio thread. [previous] is the packet before, which rides along. */
    fun sendOpus(packet: ByteArray, previous: ByteArray?)

    /** Main thread, once a second: the capture's and encoder's side of the stream. */
    fun onStageStats(stats: RemotePlayProtocol.HostStats)
}

/**
 * The running game's picture and sound, captured once and handed to every friend who is in. The
 * core has one capture, so its frames and samples are taken here, on two threads, and each friend's
 * session gets them: the frame goes to each one's encoder as the same GPU texture, and the sound is
 * compressed once for all of them.
 *
 * Runs from the first friend in to the last one out. Main thread unless a comment says otherwise.
 */
internal class RemotePlayStage(private val context: Context, private val textureInput: Boolean) {
    private val main = Handler(Looper.getMainLooper())
    private val viewers = CopyOnWriteArrayList<StageViewer>()

    // Held by a thread while it hands something to the viewers, so a session that has left can wait
    // until nothing uses its video source and channels any more.
    private val videoPass = Any()
    private val audioPass = Any()

    // Sessions whose encoders may still draw the frame textures: the pipeline goes after the last.
    private val holders = AtomicInteger()

    @Volatile
    var running = false
        private set
    private var videoThread: Thread? = null
    private var audioThread: Thread? = null

    // Built and used on the video thread; released once that has ended.
    @Volatile
    private var frames: RemotePlayFrames? = null

    /** Takes [viewer] in, starting the capture for the first one. False when it does not start. */
    fun attach(viewer: StageViewer): Boolean {
        if (!running) {
            if (!ARMSX3.instance.remotePlayStart(RemotePlayProtocol.MAX_WIDTH, RemotePlayProtocol.MAX_HEIGHT)) return false
            running = true
            // The pipeline is built on the video thread: it sets up a GL context and waits for it,
            // for up to a second, which on the main thread held the host's game.
            videoThread = thread(name = "rp-video") {
                val pipeline = RemotePlayFrames(textureInput)
                frames = pipeline
                videoLoop(pipeline)
            }
            audioThread = thread(name = "rp-audio") { audioLoop() }
            main.postDelayed(statsTick, 1_000)
        }
        holders.incrementAndGet()
        viewer.videoObserver.onCapturerStarted(true)
        viewers += viewer
        return true
    }

    /** [viewer] is leaving: it gets nothing new. The capture stops with the last one. */
    fun detach(viewer: StageViewer) {
        viewers -= viewer
        viewer.videoObserver.onCapturerStopped()
        if (viewers.isNotEmpty() || !running) return
        running = false
        main.removeCallbacks(statsTick)
        // Unblocks both loops at once: their polls return -1.
        ARMSX3.instance.remotePlayStop()
    }

    /** Any thread but the stream's: returns once nothing here uses a detached viewer any more. */
    fun awaitQuiet() {
        synchronized(videoPass) {}
        synchronized(audioPass) {}
    }

    /** Off the main thread, once a detached viewer's peer, and with it its encoder, is gone. */
    fun letGo() {
        if (holders.decrementAndGet() > 0 || running) return
        videoThread?.join()
        audioThread?.join()
        // Nothing draws the frame textures any more. Taken only now: the video thread builds the
        // pipeline, and it has ended.
        frames?.release()
        frames = null
    }

    // The host's side of the stream, for each friend's stats: what the game drew, what was captured
    // and encoded, and what was dropped on the way.
    private var lastCore: IntArray? = null
    private var lastEncoder: IntArray? = null
    private var lastHanded = -1

    // Frames handed to WebRTC, one for each friend (rp-video thread). Those that never reach an
    // encoder were skipped inside WebRTC, which the stats show.
    private val framesHanded = AtomicInteger()

    // The longest wait between two frames handed to WebRTC since the stats last took it (ms): a
    // stall that starts here is the game's or the capture's, not the network's.
    private val peakHandGapMs = AtomicInteger()

    private val statsTick = object : Runnable {
        override fun run() {
            if (!running) return
            tellStats()
            main.postDelayed(this, 1_000)
        }
    }

    private fun tellStats() {
        val core = IntArray(4)
        if (!ARMSX3.instance.remotePlayCounters(core)) return
        val encoder = ArmsxVideoEncoderFactory.encoderCounters()
        val peaks = ArmsxVideoEncoderFactory.takeEncoderPeaks()
        val handed = framesHanded.get()
        val previousCore = lastCore
        val previousEncoder = lastEncoder
        val previousHanded = lastHanded
        lastCore = core
        lastEncoder = encoder
        lastHanded = handed
        if (previousCore == null || previousEncoder == null || previousHanded < 0) return

        // Counters are running totals; the stats are the last second's share of them. The encoder's
        // count every friend's encoder together, so each friend is told an even share.
        val sharing = viewers.size.coerceAtLeast(1)
        fun coreDelta(index: Int) = core[index] - previousCore[index]
        fun encoderDelta(index: Int) = encoder[index] - previousEncoder[index]
        val link = WifiLink.read(context)
        val stats = RemotePlayProtocol.HostStats(
            gameFps = coreDelta(0),
            capturedFps = coreDelta(2),
            encodedFps = encoderDelta(1) / sharing,
            droppedGpu = coreDelta(1),
            droppedLate = coreDelta(3),
            droppedEncoder = encoderDelta(2) / sharing,
            droppedWebrtc = (handed - previousHanded - encoderDelta(0) - encoderDelta(2)).coerceAtLeast(0) / sharing,
            peakEncodeMs = peaks[0],
            peakFrameKb = (peaks[1] + 1023) / 1024,
            encoder = ArmsxVideoEncoderFactory.encoderName(),
            sentFps = 0,
            bweKbps = 0,
            targetKbps = 0,
            nacks = 0,
            plis = 0,
            wifiMhz = link?.frequencyMhz ?: 0,
            wifiTxMbps = link?.txMbps ?: 0,
            wifiRxMbps = link?.rxMbps ?: 0,
            wifiRssi = link?.rssiDbm ?: 0,
            captureGapMs = peakHandGapMs.getAndSet(0),
            pacerMs = 0,
        )
        viewers.forEach { it.onStageStats(stats) }
    }

    // rp-video thread. Pulls frames from the core and hands them to the encoders: as GPU textures
    // each encoder draws straight into its input where the device allows, otherwise as NV12 the GPU
    // drew and this thread copies out once (see RemotePlayFrames).
    private fun videoLoop(pipeline: RemotePlayFrames) {
        var lastHandedAt = 0L
        while (running) {
            when (val next = pipeline.poll(50)) {
                is RemotePlayFrames.Poll.Frame -> {
                    synchronized(videoPass) {
                        for (viewer in viewers) {
                            viewer.videoObserver.onFrameCaptured(next.frame)
                            framesHanded.incrementAndGet()
                        }
                    }
                    next.frame.release()
                    val now = SystemClock.elapsedRealtime()
                    if (lastHandedAt != 0L) peakHandGapMs.accumulateAndGet((now - lastHandedAt).toInt()) { a, b -> maxOf(a, b) }
                    lastHandedAt = now
                }
                RemotePlayFrames.Poll.Stopped -> break
                RemotePlayFrames.Poll.Timeout -> Unit
            }
        }
    }

    // rp-audio thread. Pulls 10 ms chunks from the core and sends them: as plain samples, a chunk to
    // a packet, or as Opus, 20 ms to a packet with the packet before riding along.
    private fun audioLoop() {
        val pcm = ByteBuffer.allocateDirect(RemotePlayProtocol.AUDIO_CHUNK_FRAMES * 4).order(ByteOrder.LITTLE_ENDIAN)
        var encoder: OpusEncoder? = null
        var opusFailed = false
        var previous: ByteArray? = null
        try {
            while (running) {
                val count = ARMSX3.instance.remotePlayPollAudio(pcm, RemotePlayProtocol.AUDIO_CHUNK_FRAMES, 50)
                if (count < 0) break
                if (count == 0) continue
                synchronized(audioPass) {
                    if (encoder == null && !opusFailed && viewers.any { it.wantsOpus }) {
                        encoder = OpusEncoder.create()
                        opusFailed = encoder == null
                        Log.i(TAG, "audio: " + (encoder?.let { "Opus ${RemotePlayProtocol.OPUS_BITRATE / 1000} kbps (${it.name})" } ?: "no Opus encoder, uncompressed"))
                    }
                    val opus = encoder
                    if (opus != null) {
                        try {
                            opus.encode(pcm, count) { packet ->
                                for (viewer in viewers) if (viewer.wantsOpus) viewer.sendOpus(packet, previous)
                                previous = packet
                            }
                        } catch (e: RuntimeException) {
                            Log.w(TAG, "Opus encoder failed, sending uncompressed audio", e)
                            opus.release()
                            encoder = null
                            opusFailed = true
                        }
                    }
                    for (viewer in viewers) if (encoder == null || !viewer.wantsOpus) viewer.sendPcm(pcm, count)
                }
            }
        } finally {
            encoder?.release()
        }
    }
}
