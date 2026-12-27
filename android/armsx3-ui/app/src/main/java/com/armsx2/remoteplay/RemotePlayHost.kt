package com.armsx2.remoteplay

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import com.armsx2.i18n.I18n
import com.armsx2.input.PadRouter
import com.armsx2.runtime.MainActivityRuntime
import com.armsx3.Rpcs3Bridge
import com.armsx3.core.ARMSX3
import org.json.JSONObject
import org.webrtc.CapturerObserver
import org.webrtc.DataChannel
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.RtpParameters
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.io.IOException
import java.net.Socket
import java.nio.ByteBuffer
import kotlin.concurrent.thread

private const val TAG = "RemotePlay"

/** After the friend's answer arrives, how long the connection gets to come up. */
private const val CONNECT_TIMEOUT_MS = 60_000L

/**
 * Online, how long an offer may wait for the host's router (UPnP), counted from when the search
 * began. Without the port the router opens, a friend whose network lets nothing in never connects;
 * the first search after the app starts takes about four seconds.
 */
private const val ROUTER_SEARCH_MS = 6_000L

/** On the same Wi-Fi, how long a viewer that connected gets to answer the offer. */
private const val WIFI_ANSWER_TIMEOUT_MS = 30_000L

/**
 * How long the host gets to let a friend in, from when the question is on their screen, before the
 * friend is told there was no answer. The host may be in a chat app, still sending the invite.
 */
private const val ASK_TIMEOUT_MS = 2 * 60_000L

/** A round trip this short stays in the house: measured 5 to 9 ms over Wi-Fi. */
private const val HOME_RTT_MS = 9.0

/** While the host decides, how often the friend's screen is told it is waiting for them. */
private const val ASK_TELL_MS = 500L

/**
 * The hosting side. Streams the running game to up to three friends and feeds each one's pad in as
 * a player of their own. A friend arrives one of two ways: on the same Wi-Fi they find this device
 * by themselves ([startWifi]); online, they join with an invite ([createInvite]): a six-character
 * code through the lobby service, the same one for every friend, or, when the service cannot be
 * reached, a pasted code with a pasted reply ([acceptReply]).
 *
 * Process-wide rather than tied to a screen, so closing the in-game menu, or leaving for a chat
 * app to send an invite, does not end anything. Hosting ends when it is stopped or the game
 * closes. Main thread unless a comment says otherwise.
 */
object RemotePlayHost {
    sealed interface Status {
        data object Off : Status
        /** Hosting on this Wi-Fi. [address] is what a viewer can type if this device is not listed. */
        data class Waiting(val address: String?) : Status
        /**
         * An online invite: [lobbyCode] is the short code to give friends; [code] is the long
         * pasted one used when the lobby service cannot be reached. Both null while preparing.
         */
        data class Inviting(val code: String? = null, val lobbyCode: String? = null) : Status
        data class Connecting(val viewer: String) : Status
        /**
         * [viewer] is connected and waits for the host to let them in ([accept]) as player [player]
         * or not ([decline]). Nothing streams to them and their pad does nothing until then. [id]
         * tells one request from the next, which may come from a device of the same name.
         */
        data class Asking(val viewer: String, val player: Int, val id: Int) : Status
        /** Friends are in ([players]) and nobody else can join until the host invites again. */
        data object Playing : Status
        data class Failed(val message: String) : Status
    }

    private val _status = mutableStateOf<Status>(Status.Off)
    val status: State<Status> get() = _status

    /** A friend who is in. [number] is the player they are, 2 to 4. */
    data class Player(val name: String, val number: Int)

    private val _players = mutableStateOf<List<Player>>(emptyList())

    /** The friends playing now, by player number, whatever [status] says besides. */
    val players: State<List<Player>> get() = _players

    private val _problem = mutableStateOf<String?>(null)

    /** Why the last friend could not join or was lost, while hosting carries on for the others. */
    val problem: State<String?> get() = _problem

    /** Whether there is a seat for another friend. */
    fun hasRoom(): Boolean = sessions.size - (if (pending != null) 1 else 0) < RemotePlayProtocol.MAX_FRIENDS

    /**
     * A friend joining or leaving as player [player], for the banner over the game
     * (RemotePlayNoticeBanner): the host is playing, with the in-game menu's hosting status out of
     * sight. A new object each time, so the same friend joining again still shows.
     */
    class Notice(val name: String, val player: Int, val joined: Boolean)

    private val _notice = mutableStateOf<Notice?>(null)
    val notice: State<Notice?> get() = _notice

    /** The banner is done with [shown]; a newer notice stays. */
    fun clearNotice(shown: Notice) {
        if (_notice.value === shown) _notice.value = null
    }

    private val main = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    private var server: SignalingServer? = null
    private var advertiser: HostAdvertiser? = null

    // Everyone connecting, asking or playing, and the session whose offer is up with the invite.
    private val sessions = ArrayList<HostSession>()
    private var pending: HostSession? = null

    // The online invite, with what the host gives out for it.
    private var invite: LobbyInvite? = null
    private var inviteStatus = Status.Inviting()
    private var inviteFull = false
    private var inviteUsed = false

    // The running game's picture and sound, shared by everyone who is in.
    private var stage: RemotePlayStage? = null

    // Hosting stopped on a problem with nobody left: said until hosting starts again.
    private var failure: String? = null

    // Sent to every friend with the offer, so all devices' Discord status carry the same party and
    // Discord shows them as one remote play session.
    private var partyId = ""

    // Same Wi-Fi: the addresses the host turned away while hosting, which are turned away again at
    // once instead of asking each time.
    private val declined = HashSet<String>()

    // The in-game menu was opened to ask the host, so it closes again once they have answered.
    private var openedToAsk = false

    // Hosting belongs to the running game: a closed game ends it, whichever path closed it.
    private val gameWatch = object : Runnable {
        override fun run() {
            if (MainActivityRuntime.currentGame.value == null) {
                stop()
                return
            }
            main.postDelayed(this, 1_000)
        }
    }

    /** Host on this Wi-Fi: listen, and announce this device so viewers list it. */
    fun startWifi(context: Context) {
        if (server != null) return
        val game = runningGame() ?: return
        val app = context.applicationContext
        appContext = app

        val listener = SignalingServer { socket -> main.post { onWifiViewer(socket) } }
        if (!listener.start()) {
            failed(I18n.get("remoteplay.host.noNetwork"))
            return
        }
        server = listener
        advertiser = HostAdvertiser(app).also { it.register(Build.MODEL, listener.port, game) }
        begin()
        refresh()
    }

    /** Online: prepare an offer and put it up under a short code for friends to type. */
    fun createInvite(context: Context) {
        if (invite != null || pending != null || !hasRoom()) return
        runningGame() ?: return
        appContext = context.applicationContext

        lateinit var created: LobbyInvite
        fun current(block: () -> Unit) {
            main.post { if (invite === created) block() }
        }
        created = LobbyInvite(
            onCode = { code ->
                current {
                    inviteStatus = Status.Inviting(lobbyCode = code)
                    refresh()
                }
            },
            onFallback = { pasted ->
                current {
                    inviteStatus = Status.Inviting(code = pasted)
                    refresh()
                }
            },
            onAnswer = { answer -> current { pending?.let { acceptAnswer(it, answer) } } },
            onExpired = {
                current {
                    closeInvite()
                    // Once friends have used it, or while others are hosted, a code simply runs out.
                    if (!inviteUsed && sessions.isEmpty() && server == null) failed(I18n.get("remoteplay.invite.expired")) else refresh()
                }
            },
        )
        invite = created
        inviteStatus = Status.Inviting()
        inviteFull = false
        inviteUsed = false
        begin()
        nextOffer()
        refresh()
    }

    // The next friend's session, whose offer goes up under the invite's code.
    private fun nextOffer() {
        val open = invite ?: return
        val app = appContext ?: return
        val game = MainActivityRuntime.currentGame.value?.title ?: return
        if (pending != null) return
        if (!hasRoom()) {
            if (!inviteFull) open.full()
            inviteFull = true
            return
        }
        // A pasted code is for one friend only: another needs an invite of their own.
        if (inviteStatus.code != null) {
            closeInvite()
            return
        }
        inviteFull = false
        val created = newSession(app, open.link(), game, online = true, address = null)
        pending = created
        created.offer()
    }

    private fun newSession(app: Context, link: SignalLink, game: String, online: Boolean, address: String?): HostSession {
        val created = HostSession(
            app, link, game, partyId, online, address,
            onFinished = { ended, message -> main.post { if (ended in sessions) sessionEnded(ended, message) } },
        )
        sessions += created
        return created
    }

    /**
     * The friend's reply to an invite, as pasted (the whole chat message is fine). False when it
     * holds no reply code; the invite stays open so the player can try again.
     */
    fun acceptReply(text: String): Boolean {
        val waiting = pending ?: return false
        val message = RemotePlayProtocol.decodeCode(text) ?: return false
        if (message.optString("t") != "answer") return false
        acceptAnswer(waiting, message)
        return true
    }

    private fun acceptAnswer(waiting: HostSession, message: JSONObject) {
        // Taken: the code's next offer is another friend's.
        pending = null
        inviteUsed = true
        if (message.optInt("v") != RemotePlayProtocol.VERSION) {
            sessionEnded(waiting, I18n.get("remoteplay.bye.version"))
            return
        }
        waiting.onSignal(message)
        nextOffer()
        refresh()
    }

    /** Hosting on this Wi-Fi was asked for, and the local network permission refused (Android 17). */
    fun refuseLocalNetwork() {
        if (server != null || sessions.isNotEmpty()) return
        failed(I18n.get("remoteplay.permission.host"))
    }

    fun stop() {
        main.removeCallbacks(gameWatch)
        val leaving = sessions.toList()
        sessions.clear()
        pending = null
        invite?.close()
        invite = null
        leaving.forEach { it.end("stopped") }
        openedToAsk = false
        failure = null
        _problem.value = null
        stopWifi()
        refresh()
    }

    private fun stopWifi() {
        advertiser?.unregister()
        advertiser = null
        server?.stop()
        server = null
        declined.clear()
    }

    private fun closeInvite() {
        invite?.close()
        invite = null
        val unused = pending ?: return
        pending = null
        sessions -= unused
        unused.end("ended")
    }

    // The session the host is being asked about, when it is still the one the question named.
    private fun asked(): HostSession? {
        val asking = _status.value as? Status.Asking ?: return null
        return sessions.firstOrNull { it.id == asking.id && it.phase == HostSession.Phase.ASKING }
    }

    /** Lets in the friend the host is being asked about ([Status.Asking]). */
    fun accept() {
        val session = asked() ?: return
        session.approve(freeSeat())
        refresh()
        closeAskMenu()
    }

    /**
     * Turns away the friend the host is being asked about. On the same Wi-Fi their device is then
     * turned away at once for as long as this hosting lasts, so it cannot keep asking.
     */
    fun decline() {
        val session = asked() ?: return
        session.address?.let(declined::add)
        session.decline()
        refresh()
        closeAskMenu()
    }

    // A viewer is connected and waits to be let in. The host answers in the in-game menu, which is
    // opened for it (pausing the game) unless it is open already.
    internal fun ask() {
        refresh()
        if (!com.armsx2.ui.WindowImpl.overlayVisible.value) {
            com.armsx2.ui.InGameOverlay.open()
            openedToAsk = true
        }
    }

    // Back to the game once the host has answered, if the menu was opened only to ask them and
    // nobody else is asking.
    private fun closeAskMenu() {
        if (!openedToAsk || _status.value is Status.Asking) return
        openedToAsk = false
        if (com.armsx2.ui.WindowImpl.overlayVisible.value) com.armsx2.ui.InGameOverlay.toggle()
    }

    /**
     * The pad port for the next friend in: the first of players 2 to 4 that no friend has and no
     * controller connected here plays on, so somebody on the same sofa keeps their place. With all
     * of them taken by controllers, the first no friend has.
     */
    private fun freeSeat(): Int {
        val taken = sessions.mapNotNull { it.port }
        val open = (1..RemotePlayProtocol.MAX_FRIENDS).filter { it !in taken }
        return open.firstOrNull { !PadRouter.hasDirectUsbPad(it) && PadRouter.deviceIdForPort(it) < 0 } ?: open.first()
    }

    private fun runningGame(): String? {
        val game = MainActivityRuntime.currentGame.value
        if (game == null) {
            failed(I18n.get("remoteplay.host.noGame"))
            return null
        }
        // Only the Vulkan renderer captures frames: on OpenGL the friend would hear the game and
        // never see it.
        if (!runCatching { ARMSX3.instance.remotePlayCanCapture() }.getOrDefault(true)) {
            failed(I18n.get("remoteplay.host.needsVulkan"))
            return null
        }
        return game.title
    }

    // Hosting is on, one way or the other.
    private fun begin() {
        if (sessions.isEmpty()) partyId = "rp-" + java.util.UUID.randomUUID()
        failure = null
        _problem.value = null
        main.removeCallbacks(gameWatch)
        main.postDelayed(gameWatch, 1_000)
    }

    // Said in place of the hosting status, or beside it while others are still being hosted.
    private fun failed(message: String) {
        if (sessions.isEmpty() && server == null && invite == null) failure = message else _problem.value = message
        refresh()
    }

    private fun address(context: Context, port: Int): String? {
        val ip = localIpv4(context) ?: return null
        return if (port == RemotePlayProtocol.PORT) ip else "$ip:$port"
    }

    private fun onWifiViewer(socket: Socket) {
        val app = appContext
        val game = MainActivityRuntime.currentGame.value?.title
        val address = socket.inetAddress?.hostAddress
        // A peer that connected and reset at once has no streams left to talk on. The IOException
        // that says so, uncaught here on the main thread, took the app down with the host's game in
        // it, so every SignalingConnection made here is guarded.
        val turnedAway = address != null && address in declined
        // One device takes one seat while it is still joining, so nothing on the Wi-Fi can hold
        // them all by connecting and saying nothing.
        val joining = address != null && sessions.any { it.address == address && it.port == null }
        if (!hasRoom() || server == null || app == null || game == null || turnedAway || joining) {
            val reason = if (turnedAway) "denied" else "busy"
            runCatching { SignalingConnection(socket, {}, {}).also { it.start() }.sendAndClose(RemotePlayRtc.bye(reason)) }
                .onFailure { runCatching { socket.close() } }
            return
        }

        lateinit var created: HostSession
        val connection = try {
            SignalingConnection(
                socket,
                onMessage = { message -> main.post { if (created in sessions) created.onSignal(message) } },
                onClosed = { main.post { if (created in sessions) created.linkClosed() } },
            )
        } catch (_: IOException) {
            runCatching { socket.close() }
            return
        }
        created = newSession(app, TcpLink(connection), game, online = false, address = address)
        created.expectAnswerWithin(WIFI_ANSWER_TIMEOUT_MS)
        connection.start()
        // The last seat went to someone here: the online code has nothing left to offer.
        if (!hasRoom()) closeInvite()
        refresh()
    }

    /** [message] is shown to the player when the session ended on a problem, not by choice. */
    private fun sessionEnded(ended: HostSession, message: String?) {
        // That player is gone, whether they left or their connection did. Stopping hosting does not
        // come through here: the host knows they did that.
        ended.port?.let { _notice.value = Notice(ended.playerName, it + 1, joined = false) }
        val wasPending = ended === pending
        if (wasPending) pending = null
        sessions -= ended
        ended.end("ended")
        // The invite's own session failing (no peer connection) would fail again: the invite goes.
        if (wasPending) closeInvite() else nextOffer()
        if (message != null) failed(message)
        shareUpload()
        refresh()
        // A menu opened to ask about this viewer stays: the host may be using it by now.
        if (sessions.none { it.phase == HostSession.Phase.ASKING }) openedToAsk = false
        if (sessions.isEmpty() && server == null && invite == null) main.removeCallbacks(gameWatch)
    }

    /**
     * A friend the host let in is ready for the game: into the capture they go, starting it if they
     * are the first. False when it does not start.
     */
    internal fun join(session: HostSession, textureInput: Boolean): RemotePlayStage? {
        val shared = stage?.takeIf { it.running } ?: RemotePlayStage(appContext ?: return null, textureInput).also { stage = it }
        if (!shared.attach(session)) return null
        _problem.value = null
        _notice.value = Notice(session.playerName, (session.port ?: 1) + 1, joined = true)
        shareUpload()
        refresh()
        return shared
    }

    // Friends online share this device's upload, and those on the Wi-Fi share its air.
    private fun shareUpload() {
        val streaming = sessions.filter { it.phase == HostSession.Phase.PLAYING }
        streaming.forEach { it.share(streaming.size) }
    }

    /** Works out [status] and [players] again. Any session that moves on asks for it. */
    internal fun refresh() {
        val playing = sessions.filter { it.phase == HostSession.Phase.PLAYING }
        val names = playing.map { Player(it.playerName, (it.port ?: 1) + 1) }.sortedBy { it.number }
        if (names != _players.value) {
            _players.value = names
            if (names.isEmpty()) {
                com.armsx2.DiscordPresence.leaveRemotePlay(partyId)
            } else {
                com.armsx2.DiscordPresence.joinRemotePlay(
                    com.armsx2.DiscordPresence.RemotePlayParty(partyId, players = names.size + 1, most = RemotePlayProtocol.MAX_PLAYERS),
                )
            }
            playing.forEach { it.tellSeat(names.size + 1) }
        }

        val asking = sessions.firstOrNull { it.phase == HostSession.Phase.ASKING }
        val connecting = sessions.firstOrNull { it.phase == HostSession.Phase.CONNECTING }
        val listener = server
        val stopped = failure
        _status.value = when {
            asking != null -> Status.Asking(asking.playerName, freeSeat() + 1, asking.id)
            connecting != null -> Status.Connecting(connecting.playerName)
            invite != null && hasRoom() -> inviteStatus
            listener != null && hasRoom() -> Status.Waiting(appContext?.let { address(it, listener.port) })
            names.isNotEmpty() -> Status.Playing
            stopped != null -> Status.Failed(stopped)
            else -> Status.Off
        }
        asking?.questionShown()
    }
}

/**
 * One viewer, from the offer to the bye. [online]: the viewer came with an invite rather than over
 * this Wi-Fi, which sets the video bitrate and compresses the audio. Main thread unless a comment
 * says otherwise.
 *
 * [partyId]: this hosting's Discord party, the same for every friend. [address]: same Wi-Fi, the
 * address the viewer connected from.
 */
internal class HostSession(
    private val context: Context,
    private val link: SignalLink,
    private val game: String,
    private val partyId: String,
    private val online: Boolean,
    val address: String?,
    private val onFinished: (HostSession, String?) -> Unit,
) : StageViewer {
    enum class Phase { NEW, CONNECTING, ASKING, PLAYING }

    val id = nextId++
    var phase = Phase.NEW
        private set

    /** The pad port this friend plays on, once the host let them in. Player 2 is port 1. */
    @Volatile
    var port: Int? = null
        private set

    private val main = Handler(Looper.getMainLooper())
    private var bitrate = if (online) RemotePlayProtocol.ONLINE_BITRATE else RemotePlayProtocol.WIFI_BITRATE

    // Online, the audio goes out as Opus when the viewer plays it. On the same Wi-Fi it stays plain
    // samples: there is bandwidth to spare, and the sound arrives sooner (Opus gathers 20 ms before
    // it encodes, and looks 6.5 ms ahead).
    @Volatile
    private var opusAudio = false
    private var viewer = "?"

    /** Who is playing, as their device introduced itself. */
    val playerName: String get() = viewer

    private var rtc: RemotePlayRtc.Factory? = null
    private var peer: PeerConnection? = null
    private var gather: GatherWait? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var inputChannel: DataChannel? = null

    @Volatile
    private var audioChannel: DataChannel? = null

    @Volatile
    private var streaming = false
    private var stage: RemotePlayStage? = null
    private var offered = false
    private var answered = false
    private var connectedOnce = false
    @Volatile
    private var ended = false

    // Same Wi-Fi: the viewer turned on QoS marking ("qos" in its hello).
    private var qos = false

    // The friend's pad packets are applied here, not on the main thread, which the game's own
    // screens also use: a press never waits behind them. Audio priority, since each packet is a
    // few microseconds of work and its delay is the delay of the press.
    private val inputThread = HandlerThread("rp-input", Process.THREAD_PRIORITY_AUDIO).apply { start() }
    private val input = Handler(inputThread.looper)

    private val wifi = RemotePlayWifi(context)

    // Online: the host's router asked to let the friend in (UPnP), for this session only.
    private val upnp = if (online) RemotePlayUpnp() else null

    // Input thread.
    private var appliedPad = RemotePlayProtocol.PadState()
    private var lastPadSeq = 0
    private var hasPadSeq = false
    private var lastPadAt = 0L

    // Input thread. Releases the friend's buttons when their packets stop arriving, so a dropped
    // connection does not leave a direction held until it recovers.
    private val padWatch = object : Runnable {
        override fun run() {
            if (ended) return
            if (SystemClock.uptimeMillis() - lastPadAt > 1_000) applyPad(RemotePlayProtocol.PadState())
            input.postDelayed(this, 250)
        }
    }

    private val connectTimeout = Runnable {
        if (!connectedOnce) finish(I18n.get("remoteplay.timeout.host"))
    }

    // Same Wi-Fi: a viewer that connected and then never answered (gone from the network, or
    // anything else that opened the port) must not hold hosting as "busy" for everyone else. The
    // session ends quietly and hosting goes back to waiting.
    private val answerTimeout = Runnable {
        if (!answered && !ended) finish(null)
    }

    /** Ends the session quietly unless the viewer answers within [ms]. */
    fun expectAnswerWithin(ms: Long) {
        main.removeCallbacks(answerTimeout)
        main.postDelayed(answerTimeout, ms)
    }

    // Nobody streams to a viewer, or takes their pad, until the host lets them in: connecting is
    // not joining. [asking] while the host is being asked; [approved] once they said yes.
    private var asking = false
    private var shown = false
    private var approved = false

    // Why the viewer is told the session ended, when it is not the reason end() is given: the host
    // turned them away ("denied") or never answered ("noanswer").
    private var byeReason: String? = null

    private val askTimeout = Runnable {
        if (asking && !ended) {
            byeReason = "noanswer"
            finish(null)
        }
    }

    // The viewer's screen says it is waiting for the host while it is. The channel drops what it
    // cannot deliver, so it is told again every half second instead of once.
    private val askTell = object : Runnable {
        override fun run() {
            if (!asking || ended) return
            audioChannel?.takeIf { it.state() == DataChannel.State.OPEN }
                ?.send(DataChannel.Buffer(RemotePlayProtocol.encodeWaiting(), true))
            main.postDelayed(this, ASK_TELL_MS)
        }
    }

    private fun ask() {
        if (asking || approved || ended) return
        asking = true
        phase = Phase.ASKING
        RemotePlayHost.ask()
        main.post(askTell)
    }

    /** The host is being asked about this viewer now, not about another one first. */
    fun questionShown() {
        if (shown || !asking) return
        shown = true
        main.postDelayed(askTimeout, ASK_TIMEOUT_MS)
    }

    /** The host let the viewer in, on pad port [seat]: the stream starts. */
    fun approve(seat: Int) {
        if (!asking || ended) return
        asking = false
        approved = true
        port = seat
        main.removeCallbacks(askTell)
        main.removeCallbacks(askTimeout)
        startStreaming()
    }

    /** The host turned the viewer away: the session ends and the viewer is told so. */
    fun decline() {
        if (ended) return
        asking = false
        phase = Phase.NEW
        byeReason = "denied"
        finish(null)
    }

    // What the stream is doing, in logcat (tag RemotePlay) every few seconds while it runs.
    private val stats = RemotePlayStats(sending = true)
    private val statsTick = object : Runnable {
        override fun run() {
            if (ended || !streaming) return
            val host = hostStats?.let(::describeHost)
            peer?.let { pc -> stats.sample(pc) { line -> Log.i(TAG, "host stream: $line" + (host?.let { " · $it" } ?: "")) } }
            main.postDelayed(this, 5_000)
        }
    }

    // The host's side of the stream, sent to the viewer once a second for its stats. A few bytes a second.
    private var hostStats: RemotePlayProtocol.HostStats? = null
    private val rtcSampler = HostRtcSampler()

    override fun onStageStats(stats: RemotePlayProtocol.HostStats) {
        if (ended || !streaming) return
        val rtc = rtcSampler.latest
        // Joined with a code from the same network, a friend on a computer at home say: it has the
        // room for the bitrate this Wi-Fi hosting uses, without WebRTC's caution about the internet.
        // A browser hides its home address, so there it is one public address for both and an answer
        // quicker than a provider's network gives.
        if (rtc != null && (rtc.local || (sameRouter && rtc.rttMs <= HOME_RTT_MS)) && bitrate !== RemotePlayProtocol.WIFI_BITRATE) {
            Log.i(TAG, "remote play: the friend is on this network, streaming at its bitrate")
            bitrate = RemotePlayProtocol.WIFI_BITRATE
            share(sharing)
        }
        // WebRTC answers in the background; its numbers go with the next second's stats.
        peer?.let(rtcSampler::sample)
        val current = if (rtc == null) stats else stats.copy(
            sentFps = rtc.sentFps, bweKbps = rtc.bweKbps, targetKbps = rtc.targetKbps,
            nacks = rtc.nacks, plis = rtc.plis, pacerMs = rtc.pacerMs,
        )
        hostStats = current
        sendSmall(RemotePlayProtocol.encodeHostStats(current))
        // The channel drops what it cannot deliver, so the seat is told again with the stats.
        seat?.let { sendSmall(RemotePlayProtocol.encodeSeat(it)) }
    }

    // Which player the friend is, for their screen, and how many are in, for their Discord status.
    private var seat: RemotePlayProtocol.Seat? = null

    fun tellSeat(players: Int) {
        val number = (port ?: return) + 1
        seat = RemotePlayProtocol.Seat(number, players).also { sendSmall(RemotePlayProtocol.encodeSeat(it)) }
    }

    private fun sendSmall(packet: ByteBuffer) {
        audioChannel?.takeIf { it.state() == DataChannel.State.OPEN }?.send(DataChannel.Buffer(packet, true))
    }

    private var sharing = 0

    // The friend's answer came from this home's public address.
    private var sameRouter = false

    /** [friends] streams leave this device now: each gets its part of the connection. */
    fun share(friends: Int) {
        val part = bitrate.sharedBy(friends)
        // While this friend waited to be let in nothing was sent and the estimate sagged: it starts over.
        val start = if (sharing == 0) part.start else null
        sharing = friends
        peer?.setBitrate(part.min, start, part.max)
    }

    // The friend's rumble, as the game drives it, for the viewer to feel, and whether the game is
    // paused, for the viewer to say so instead of showing a frozen picture: checked every 30 ms, as
    // the local motors are, and sent on every change and every 200 ms besides.
    private var rumbleSent = -1
    private var rumbleSentAt = 0L
    private var rumbleSeq = 0
    private val rumbleTick = object : Runnable {
        override fun run() {
            if (ended || !streaming) return
            val paused = Rpcs3Bridge.isPaused()
            val packed = Rpcs3Bridge.remoteRumble(port ?: return) or (if (paused) 1 shl 16 else 0)
            val now = SystemClock.uptimeMillis()
            val channel = audioChannel
            if ((packed != rumbleSent || now - rumbleSentAt >= 200) && channel?.state() == DataChannel.State.OPEN) {
                val packet = RemotePlayProtocol.encodeRumble(rumbleSeq++, (packed shr 8) and 0xff, packed and 0xff, paused)
                channel.send(DataChannel.Buffer(packet, true))
                rumbleSent = packed
                rumbleSentAt = now
            }
            main.postDelayed(this, 30)
        }
    }

    fun onSignal(message: JSONObject) {
        if (ended) return
        when (message.optString("t")) {
            "hello" -> {
                if (message.optInt("v") != RemotePlayProtocol.VERSION) {
                    link.close(RemotePlayRtc.bye("version"))
                    finish(null)
                    return
                }
                viewer = message.optString("name").ifBlank { "?" }.take(40)
                qos = message.optBoolean("qos")
                if (phase == Phase.NEW) phase = Phase.CONNECTING
                RemotePlayHost.refresh()
                offer()
            }
            "answer" -> {
                val pc = peer ?: return
                if (answered) return
                answered = true
                viewer = message.optString("name").ifBlank { viewer }.take(40)
                opusAudio = online && message.optString("audio") == "opus"
                if (phase == Phase.NEW) phase = Phase.CONNECTING
                RemotePlayHost.refresh()
                sameRouter = HostRtcSampler.samePublicAddress(pc.localDescription?.description.orEmpty(), message.optString("sdp"))
                pc.setRemoteDescription(
                    SdpAdapter { error -> fail("answer: $error") },
                    SessionDescription(SessionDescription.Type.ANSWER, message.optString("sdp")),
                )
                main.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS)
            }
            "bye" -> finish(null)
        }
    }

    /** The Wi-Fi link dropped. Before the stream is up that is the end; after, the stream carries on. */
    fun linkClosed() {
        if (!connectedOnce) finish(null)
    }

    /** Builds the peer and sends the offer once it is complete, candidates included. */
    fun offer() {
        if (offered || ended) return
        offered = true

        // Looks for the router while WebRTC gathers, so the offer seldom waits for it.
        upnp?.start()
        val created = RemotePlayRtc.createFactory(context).also { rtc = it }
        val factory = created.factory
        Log.i(TAG, "video encoder: ${created.h264Encoder ?: "no hardware H.264, stock factories"}")
        val wait = GatherWait(main, 4_000) {
            val description = peer?.localDescription ?: return@GatherWait
            val send = { sdp: String ->
                link.send(
                    RemotePlayRtc.sdpMessage("offer", sdp)
                        .put("v", RemotePlayProtocol.VERSION)
                        .put("game", game.take(80))
                        .put("serial", MainActivityRuntime.currentGame.value?.serial.orEmpty())
                        .put("party", partyId)
                        .put("host", Build.MODEL),
                )
            }
            val router = upnp
            if (router == null) {
                send(description.description)
            } else {
                thread(name = "rp-upnp-offer", isDaemon = true) {
                    val sdp = router.addCandidates(description.description, ROUTER_SEARCH_MS)
                    main.post { if (!ended) send(sdp) }
                }
            }
        }
        gather = wait

        val pc = factory.createPeerConnection(RemotePlayRtc.configuration(dscp = qos), object : PeerObserverAdapter() {
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) wait.gatheringComplete()
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                main.post { onConnectionState(newState) }
            }
        })
        if (pc == null) {
            fail("no peer connection")
            return
        }
        peer = pc
        // Start near where a game stream settles instead of ramping up from a few hundred kbps,
        // which left the first seconds blurry and stuttering.
        pc.setBitrate(bitrate.min, bitrate.start, bitrate.max)

        val source = factory.createVideoSource(false).also { videoSource = it }
        val track = factory.createVideoTrack("game", source).also { videoTrack = it }
        val transceiver = pc.addTransceiver(
            track,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf("armsx3")),
        )
        RemotePlayRtc.restrictCodecs(factory, transceiver)

        // Unordered and never retransmitted: a late pad state is worse than a missing one, since
        // the next packet carries the whole pad anyway, and late audio is just a delay.
        fun lossy() = DataChannel.Init().apply {
            ordered = false
            maxRetransmits = 0
        }
        inputChannel = pc.createDataChannel(RemotePlayProtocol.CHANNEL_INPUT, lossy())?.also { channel ->
            channel.registerObserver(MessageObserver { buffer -> onInputPacket(buffer.data) })
        }
        audioChannel = pc.createDataChannel(RemotePlayProtocol.CHANNEL_AUDIO, lossy())

        pc.createOffer(object : SdpAdapter({ error -> fail("offer: $error") }) {
            override fun onCreateSuccess(description: SessionDescription) {
                pc.setLocalDescription(object : SdpAdapter({ error -> fail("local: $error") }) {
                    override fun onSetSuccess() = wait.localDescriptionSet()
                }, description)
            }
        }, MediaConstraints())
    }

    private fun onConnectionState(state: PeerConnection.PeerConnectionState) {
        if (ended) return
        when (state) {
            PeerConnection.PeerConnectionState.CONNECTED -> {
                connectedOnce = true
                main.removeCallbacks(connectTimeout)
                // The first time, the host is asked; after a reconnect, streaming carries on.
                if (approved) startStreaming() else ask()
            }
            // Before the first connection, a failure can still recover once the friend's side
            // starts answering; the connect timeout decides. After it, failed means gone.
            PeerConnection.PeerConnectionState.FAILED -> if (connectedOnce) finish(null)
            PeerConnection.PeerConnectionState.CLOSED -> finish(null)
            else -> Unit
        }
    }

    private fun startStreaming() {
        if (streaming || ended) return
        val pc = peer ?: return
        videoSource ?: return
        streaming = true
        phase = Phase.PLAYING
        val shared = RemotePlayHost.join(this, rtc?.textureInput == true)
        if (shared == null) {
            streaming = false
            phase = Phase.NEW
            port = null
            fail("capture did not start")
            return
        }
        stage = shared

        // The frame rate and the resolution never change; a tight network only softens the picture.
        // Left to adapt, WebRTC lowered the resolution whenever the picture got busy (a scene
        // change, moving again after standing still) and raised it once things calmed down, and
        // every switch restarts the encoder here and the decoder on the viewer: a hitch each time.
        pc.senders.firstOrNull { it.track()?.kind() == "video" }?.let { sender ->
            val parameters = sender.parameters
            parameters.degradationPreference = RtpParameters.DegradationPreference.DISABLED
            parameters.encodings.forEach {
                it.maxBitrateBps = bitrate.max
                it.maxFramerate = 60
            }
            sender.setParameters(parameters)
        }

        wifi.hold()
        input.post { lastPadAt = SystemClock.uptimeMillis() }
        input.postDelayed(padWatch, 250)
        main.postDelayed(statsTick, 5_000)
        main.post(rumbleTick)
        RemotePlayRtc.prioritizeStreamThreads()
        main.postDelayed(prioritize, 1_000)
        main.postDelayed(prioritize, 3_000)
    }

    private val prioritize = Runnable { if (!ended) RemotePlayRtc.prioritizeStreamThreads() }

    override val videoObserver: CapturerObserver get() = videoSource!!.capturerObserver
    override val wantsOpus: Boolean get() = opusAudio

    // rp-audio thread.
    private var audioSeq = 0

    // Behind on the network: skip rather than build up delay.
    private fun audioReady(): DataChannel? =
        audioChannel?.takeIf { it.state() == DataChannel.State.OPEN && it.bufferedAmount() <= 64 * 1024 }

    // rp-audio thread.
    override fun sendPcm(pcm: ByteBuffer, frames: Int) {
        val channel = audioReady() ?: return
        channel.send(DataChannel.Buffer(RemotePlayProtocol.encodeAudio(audioSeq++, pcm, frames), true))
    }

    // rp-audio thread. A skipped packet still takes its number, so the viewer sees the gap and plays
    // the copy in the next one.
    override fun sendOpus(packet: ByteArray, previous: ByteArray?) {
        val seq = audioSeq++
        audioReady()?.send(DataChannel.Buffer(RemotePlayProtocol.encodeOpus(seq, packet, previous), true))
    }

    // WebRTC's thread.
    private fun onInputPacket(data: ByteBuffer) {
        if (RemotePlayProtocol.isBye(data)) {
            main.post { finish(null) }
            return
        }
        val (seq, pad) = RemotePlayProtocol.decodePad(data) ?: return
        input.post {
            if (ended || !streaming) return@post
            // The channel is unordered: a late packet must not undo a newer one.
            if (hasPadSeq && seq - lastPadSeq <= 0) return@post
            hasPadSeq = true
            lastPadSeq = seq
            lastPadAt = SystemClock.uptimeMillis()
            applyPad(pad)
        }
    }

    private fun applyPad(pad: RemotePlayProtocol.PadState) {
        val port = port ?: return
        val old = appliedPad
        if (pad == old) return
        val changed = pad.buttons xor old.buttons
        for (bit in RemotePlayProtocol.PAD_KEYCODES.indices) {
            val mask = 1 shl bit
            if (changed and mask != 0) {
                Rpcs3Bridge.setPadButton(port, RemotePlayProtocol.PAD_KEYCODES[bit], 0, pad.buttons and mask != 0)
            }
        }
        if (pad.l2 != old.l2) Rpcs3Bridge.setPadButton(port, KeyEvent.KEYCODE_BUTTON_L2, pad.l2 * 32767 / 255, pad.l2 > 0)
        if (pad.r2 != old.r2) Rpcs3Bridge.setPadButton(port, KeyEvent.KEYCODE_BUTTON_R2, pad.r2 * 32767 / 255, pad.r2 > 0)
        if (pad.lx != old.lx || pad.ly != old.ly) Rpcs3Bridge.setStick(port, true, pad.lx, pad.ly)
        if (pad.rx != old.rx || pad.ry != old.ry) Rpcs3Bridge.setStick(port, false, pad.rx, pad.ry)
        appliedPad = pad
    }

    private fun fail(reason: String) {
        Log.w(TAG, "host session failed: $reason")
        main.post { finish(I18n.get("remoteplay.host.failed")) }
    }

    /** Asks the host to end this session; [message] is shown when it ended on a problem. */
    private fun finish(message: String?) {
        if (ended) return
        onFinished(this, message)
    }

    /** Idempotent. */
    fun end(reason: String) {
        if (ended) return
        ended = true
        input.removeCallbacksAndMessages(null)
        main.removeCallbacks(connectTimeout)
        main.removeCallbacks(answerTimeout)
        main.removeCallbacks(statsTick)
        main.removeCallbacks(prioritize)
        main.removeCallbacks(rumbleTick)
        main.removeCallbacks(askTell)
        main.removeCallbacks(askTimeout)
        asking = false
        gather?.cancel()

        streaming = false
        val shared = stage
        stage = null
        shared?.detach(this)
        // Takes no more presses from here, so none lands after the release at the end.
        inputThread.quitSafely()
        wifi.release()
        upnp?.close()

        // A few times, since the channel drops what it cannot deliver.
        val why = byeReason ?: reason
        audioChannel?.takeIf { it.state() == DataChannel.State.OPEN }?.let { channel ->
            val bye = RemotePlayProtocol.byeCode(why)
            repeat(3) { channel.send(DataChannel.Buffer(RemotePlayProtocol.encodeBye(bye), true)) }
        }
        link.close(RemotePlayRtc.bye(why))

        val pc = peer
        val input = inputChannel
        val audio = audioChannel
        val track = videoTrack
        val source = videoSource
        val factory = rtc
        peer = null
        audioChannel = null
        inputChannel = null
        // Every wait is on a thread of its own. The host's game takes its input through the main
        // thread, and joining the stream's threads there held it for up to 1.2 s.
        //
        // The stage's threads would otherwise use what is disposed here (a freed video source, a
        // disposed channel): a crash. They take this session from their list before anything goes.
        thread(name = "rp-end", isDaemon = true) {
            shared?.awaitQuiet()
            runCatching { inputThread.join(200) }
            applyPad(RemotePlayProtocol.PadState())
            runCatching { pc?.close() }
            runCatching { input?.unregisterObserver() }
            runCatching { input?.dispose() }
            runCatching { audio?.dispose() }
            runCatching { pc?.dispose() }
            runCatching { track?.dispose() }
            runCatching { source?.dispose() }
            factory?.dispose()
            shared?.letGo()
        }
    }

    private companion object {
        var nextId = 1
    }
}
