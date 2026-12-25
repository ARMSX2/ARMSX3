package com.armsx2.ui.xmb

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.util.Log
import android.view.TextureView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Deep Space and Solar System: ARMSX3 visualizers of its own (not the console's, so kept apart from
 * Gaia, which is).
 *
 * Every scene is drawn by the GPU from physics, real data and noise: a black hole bending the light
 * round it, a spiral galaxy, two galaxies meeting, a nebula, a pulsar, a supernova, stars, a
 * wormhole, a flight through the real stars round the Sun and a zoom out to the edge of the
 * observable universe; and in Solar System the planets where they are today, each world up close,
 * and the northern lights. What each scene is lives in assets/deepspace: scenes.json lists them,
 * shaders/ holds their GLSL, and the data and maps sit beside it.
 *
 * Collision, a visualizer of its own on the same engine: two Earths meet, crumble and are gone, seen
 * from space, from the ground, from the Moon and more: a flick there changes the view, not the moment.
 *
 * A scene plays for its own length, then fades to the next (Deep Space shuffled, Solar System in
 * order out from the Sun); the right stick or a swipe moves on at once. The music drives each scene
 * a little, never its speed, and nothing flashes.
 *
 * The scene is drawn at a share of the screen's pixels that drops when the phone cannot keep up,
 * lit with a glow (bloom), and put over the real sky, which is drawn at full resolution so its stars
 * never flicker. Where each show was is kept, so leaving Now Playing and coming back picks the scene
 * up where it was. `adb shell setprop debug.armsx3.space "<scene>[@seconds]"` shows one scene (by
 * name, or part of it) and holds it, logging the frame time, for looking at it on a phone.
 */
internal object XmbDeepSpacePresets {
    /** A flick to take: 1 the next scene, -1 back to the one before. */
    val flicks = AtomicInteger(0)
    fun flick(dir: Int = 1) { flicks.set(if (dir < 0) -1 else 1) }

    /** The showing scene's name (or its variant's, or the stage it has reached) and whose data it is. */
    val caption = androidx.compose.runtime.mutableStateOf<Pair<String, String>?>(null)

    /** Where a show was, so a new view (Now Playing left and opened again) carries on from there. */
    class Saved(val order: IntArray, val orderPos: Int, val scene: Int, val time: Float, val seed: Float, val variant: Int)
    val saved = java.util.concurrent.ConcurrentHashMap<String, Saved>()
}

internal class XmbDeepSpaceView(context: Context, private val show: String, private val drive: () -> Float) :
    TextureView(context), TextureView.SurfaceTextureListener {
    private var thread: RenderThread? = null

    init {
        surfaceTextureListener = this
        isOpaque = true
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
        thread = RenderThread(context.applicationContext, show, st, w, h, drive).also {
            it.paused = windowVisibility != VISIBLE
            it.start()
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        thread?.paused = visibility != VISIBLE
    }

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) { thread?.resize(w, h) }

    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        thread?.finish()
        thread = null
        return true
    }

    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}

    /** A scene as scenes.json gives it. */
    class Scene(
        val name: String,
        val credit: String,
        val fs: String,
        val libs: List<String>,
        val scale: Float,
        val seconds: Float,
        val bloom: Float,
        val sky: String?,
        val skyGain: Float,
        val pointsVs: String?,
        val pointsFile: String?,
        val pointsCount: Int,
        /** Vertices of a second pass drawn as lines by the same shader with LINE_PASS defined (pairs) */
        val pointsLines: Int,
        val pointsSim: Boolean,
        val pointsInScene: Boolean,
        /** Solid shapes made from the vertex number, drawn first with depth; the scene reads both (uMesh, uMeshDepth) */
        val meshVs: String?,
        val meshFs: String?,
        val meshCount: Int,
        /** Quick movement: 60 frames a second instead of 30 on a GPU with plenty of room for it */
        val fast: Boolean,
        val textures: Map<String, String>,
        val floats: Map<String, Float>,
        val vec4s: Map<String, FloatArray>,
        val solar: Boolean,
        val variants: List<String>,
        /** The variants are views of the same thing: a flick changes the view and keeps the moment, and each showing starts from the next */
        val angles: Boolean,
        /** Views with nothing of their own to show after a time (seconds), passed over from then on */
        val until: Map<Int, Float>,
        val stages: List<Pair<Float, String>>,
        /** The caption is the stage's name from the start too, not the scene's (the Sun from Earth, then from space) */
        val stageTitles: Boolean,
        /** A stretch of another scene's course, played on its own (Laniakea out of the universe's zoom) */
        val span: Pair<Float, Float>?,
    )

    /** A program and what it needs set each frame. */
    class Prog(val id: Int, val blankSamplers: List<String>) {
        private val locations = HashMap<String, Int>()
        fun u(name: String): Int = locations.getOrPut(name) { GLES30.glGetUniformLocation(id, name) }
    }

    class Target(val tex: Int, val fbo: Int, val w: Int, val h: Int)

    /** Points: a vertex array, how many, and the buffers behind it. */
    class Points(val vao: Int, val n: Int, val buffers: IntArray)

    class RenderThread(
        private val context: Context,
        private val show: String,
        private val surfaceTexture: SurfaceTexture,
        @Volatile private var width: Int,
        @Volatile private var height: Int,
        private val drive: () -> Float,
    ) : Thread("xmb-deepspace") {
        @Volatile private var running = true
        @Volatile var paused = false
            set(value) { field = value; LockSupport.unpark(this) }

        private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

        private var scenes: List<Scene> = emptyList()
        private var ordered = false
        private val broken = HashSet<Int>()
        private var common = ""
        private var fsPre = ""
        private var quadVs = ""
        private var pointsFs = ""

        private var outProg: Prog? = null
        private var downProg: Prog? = null
        private var upProg: Prog? = null
        private var quadVao = 0
        private var noiseTex = 0
        private var blankTex = 0
        private var target: Target? = null
        private val levels = ArrayList<Target>()

        // This visit's scene and what it loaded
        private var sceneProg: Prog? = null
        private var skyProg: Prog? = null
        private var ptsProg: Prog? = null
        private var linesProg: Prog? = null
        private var meshProg: Prog? = null
        private var meshTarget: Target? = null
        private var meshDepth = 0
        private var linesVao = 0
        private var sky: Points? = null
        private var pts: Points? = null
        private var sim: Collision? = null
        private val textures = LinkedHashMap<String, Int>()
        private val vec4s = HashMap<String, FloatArray>()

        private var order = IntArray(0)
        private var orderPos = -1
        private var current = -1
        private var variant = 0
        private var stage = -1
        private var sceneTime = 0f
        private var totalTime = 0f
        private var seed = 0f
        private var fade = 0f
        private var leaving = false
        private var leaveReason = ""
        private var level = 0f
        /** When the last four strong beats came, in the scene's seconds, for the scenes that throw things on them */
        private val beats = FloatArray(4) { -100f }
        private var beatAt = 0
        private var lastBeat = -100f
        private var hold = false
        private var lastSave = 0f

        // Dynamic resolution: the share of the scene's own scale drawn at, eased down while frames run long
        private var dyn = 1f
        private val learnedDyn = HashMap<String, Float>()
        private var frameMs = 0f
        private var lastDynChange = 0f
        private var fpsFrames = 0
        private var fpsSince = 0f
        private var debug = false
        private var fast = false
        /** Scenes that ran too long at 60 on this GPU: 30 from then on */
        private val slow = HashSet<String>()
        private var justLoaded = false
        // what was shown, for flicking back, and what a flick back left, for flicking forward again
        private data class Shown(val scene: Int, val variant: Int, val seed: Float)
        private val past = ArrayDeque<Shown>()
        private val future = ArrayDeque<Shown>()
        private var flickBack = false
        // coming in from a change of view: as quickly as it went
        private var quickIn = false

        fun resize(w: Int, h: Int) { width = w; height = h }
        fun finish() { running = false; LockSupport.unpark(this); runCatching { join(500) } }

        override fun run() {
            if (!initEgl()) { teardown(); return }
            val ok = runCatching { initGl() }.onFailure { Log.w(TAG, "GL init failed", it) }.isSuccess
            if (!ok) { teardown(); return }
            var last = System.nanoTime()
            while (running) {
                if (paused) {
                    LockSupport.park(this)
                    last = System.nanoTime()
                    continue
                }
                val start = System.nanoTime()
                // after a scene loads, one ordinary step: the load's time is not the fade's
                val dt = if (justLoaded) { justLoaded = false; 1f / 30f } else ((start - last) / 1e9f).coerceIn(0f, 0.1f)
                last = start
                runCatching {
                    tick(dt)
                    gpuBegin()
                    draw()
                    opaque()
                    gpuEnd()
                }.onFailure { Log.w(TAG, "frame failed", it) }
                if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) running = false
                pace((System.nanoTime() - start) / 1e6f, gpuRead())
                // 30 frames a second: these are slow skies, and the heavy scenes keep the phone cool.
                // A scene of quick movement runs at 60 where the GPU can do it with time to spare.
                val left = (if (fast) 16L else 33L) - (System.nanoTime() - start) / 1_000_000L
                if (left > 1) runCatching { sleep(left) }
            }
            save()
            releaseScene()
            teardown()
        }

        // The GPU's own time for each frame, read back a few frames later (EXT_disjoint_timer_query):
        // the CPU only queues the work, so its clock says nothing about how heavy a scene is.
        private var timer = false
        private val queries = IntArray(4)
        private var qHead = 0
        private var qPending = 0
        private var gpuMax = 0f
        private var gpuSum = 0f
        private var gpuCount = 0

        private fun gpuBegin() { if (timer && qPending < queries.size) GLES30.glBeginQuery(TIME_ELAPSED, queries[(qHead + qPending) % queries.size]) }
        private fun gpuEnd() { if (timer && qPending < queries.size) { GLES30.glEndQuery(TIME_ELAPSED); qPending++ } }

        /** The oldest finished frame's GPU time in ms, or -1 when none has finished. */
        private fun gpuRead(): Float {
            if (!timer || qPending == 0) return -1f
            val r = IntArray(1)
            val q = queries[qHead]
            GLES30.glGetQueryObjectuiv(q, GLES30.GL_QUERY_RESULT_AVAILABLE, r, 0)
            if (r[0] == 0) return -1f
            GLES30.glGetQueryObjectuiv(q, GLES30.GL_QUERY_RESULT, r, 0)
            qHead = (qHead + 1) % queries.size
            qPending--
            val d = IntArray(1)
            GLES30.glGetIntegerv(GPU_DISJOINT, d, 0)
            if (d[0] != 0) return -1f
            return (r[0].toLong() and 0xffffffffL) / 1e6f
        }

        /** Draw at fewer pixels while the GPU runs past the 30 fps budget; back up when there is room. */
        private fun pace(cpuMs: Float, gpuMs: Float) {
            val ms = if (timer) gpuMs else cpuMs
            if (ms < 0f) return
            frameMs = if (frameMs <= 0f) ms else frameMs + (ms - frameMs) * 0.2f
            if (debug) {
                fpsFrames++
                gpuSum += ms; gpuCount++; gpuMax = max(gpuMax, ms)
                if (totalTime - fpsSince > 3f) {
                    Log.i(TAG, "%s %.1f s (phase %.2f): %s avg %.1f ms, max %.1f ms, %.1f fps, resolution x%.2f".format(
                        scenes.getOrNull(current)?.name, sceneTime, phase(), if (timer) "gpu" else "cpu",
                        gpuSum / gpuCount, gpuMax, fpsFrames / (totalTime - fpsSince), dyn))
                    fpsFrames = 0; gpuSum = 0f; gpuCount = 0; gpuMax = 0f
                    fpsSince = totalTime
                }
            }
            // down fast and in proportion (pixels cost by area), so a heavy opening never stutters;
            // back up slowly. What a scene settled at is where it starts next time
            if (sceneTime < 0.3f) return
            val s = scenes.getOrNull(current)
            if (s != null && s.fast && timer) {
                // held at 60 by drawing its heavy moments at fewer pixels; 30 only when that is not enough
                if (fast && frameMs > 9.5f && dyn > 0.7f && totalTime - lastDynChange > 0.15f) {
                    dyn = max(0.7f, dyn * max(0.8f, min(0.94f, sqrt(8f / frameMs)))); lastDynChange = totalTime
                } else if (fast && frameMs > 13f && dyn <= 0.7f && totalTime - lastDynChange > 0.5f) { fast = false; slow += s.name }
                else if (!fast && frameMs < 6f && dyn >= 1f && s.name !in slow) fast = true
            } else fast = false
            // budget: under half the 33 ms frame, so the GPU idles between frames, its clock can drop
            // and the fan stays quiet; the heavy scenes are soft glows that lose little drawn smaller
            if (frameMs > 16f && dyn > 0.5f && totalTime - lastDynChange > 0.4f) {
                dyn = max(0.5f, dyn * min(0.92f, sqrt(13f / frameMs))); lastDynChange = totalTime; frameMs = 0f
            } else if (frameMs < (if (fast) 5.5f else 9f) && dyn < 1f && totalTime - lastDynChange > 2f) {
                dyn = min(1f, dyn * 1.1f); lastDynChange = totalTime
            }
            scenes.getOrNull(current)?.let { learnedDyn[it.name] = dyn }
        }

        private fun tick(dt: Float) {
            totalTime += dt
            val now = drive().coerceIn(0f, 1f)
            if (now - level > 0.16f && totalTime - lastBeat > 0.35f) {
                lastBeat = totalTime
                beats[beatAt] = sceneTime
                beatAt = (beatAt + 1) and 3
            }
            level += (now - level) * min(1f, dt * 6f)
            if (current < 0) { firstScene(); return }
            sceneTime += dt
            val s = scenes[current]
            val f = XmbDeepSpacePresets.flicks.getAndSet(0)
            if (f != 0) { leaving = true; leaveReason = "flick"; flickBack = f < 0 }
            if (!leaving && !hold && sceneTime > s.seconds) { leaving = true; leaveReason = "timer" }
            // a flick goes at once, as Gaia's does; a scene that has run its course fades out slowly
            val out = if (leaveReason == "flick") FLICK_FADE_SECONDS else FADE_SECONDS
            fade = if (leaving) fade - dt / out else min(1f, fade + dt / (if (quickIn) FLICK_FADE_SECONDS else FADE_SECONDS))
            if (leaving && fade <= 0f) {
                val back = flickBack && leaveReason == "flick"
                flickBack = false
                if (s.angles && leaveReason == "flick" && s.variants.size > 1) {
                    // another view of the same moment
                    val n = s.variants.size
                    do variant = (variant + (if (back) n - 1 else 1)) % n while (sceneTime > (s.until[variant] ?: Float.MAX_VALUE))
                    fade = 0f
                    leaving = false
                    quickIn = true
                    XmbDeepSpacePresets.caption.value = s.variants[variant] to s.credit
                    Log.i(TAG, "$show: ${s.variants[variant]} at %.1f s".format(sceneTime))
                    save()
                    return
                }
                val here = Shown(current, variant, seed)
                if (back) {
                    // back to the scene before, and forward again from there to where we were
                    val prev = past.removeLastOrNull()
                    if (prev != null) { future.addLast(here); enter(prev.scene, 0f, prev.seed, prev.variant, "back"); return }
                    // nothing before it: start it over
                    enter(current, 0f, seed, variant, "back")
                    return
                }
                past.addLast(here)
                if (past.size > 40) past.removeFirst()
                val next = if (leaveReason == "flick") future.removeLastOrNull() else null
                if (next != null) enter(next.scene, 0f, next.seed, next.variant, "flick") else { future.clear(); nextScene(leaveReason) }
                return
            }
            // a stage of the scene reached: its name in the caption
            val p = phase()
            val st = s.stages.indexOfLast { p >= it.first }
            if (st != stage) {
                if (stage >= 0 && st > 0) XmbDeepSpacePresets.caption.value = s.stages[st].second to s.credit
                stage = st
            }
            if (totalTime - lastSave > 2f) save()
        }

        private fun phase(): Float {
            val s = scenes.getOrNull(current) ?: return 0f
            val f = (sceneTime / s.seconds).coerceIn(0f, 1f)
            return s.span?.let { it.first + (it.second - it.first) * f } ?: f
        }

        private fun save() {
            if (current < 0) return
            lastSave = totalTime
            XmbDeepSpacePresets.saved[show] = XmbDeepSpacePresets.Saved(order, orderPos, current, sceneTime, seed, variant)
        }

        /** The first scene: the debug prop's, else where this show was, else the next in order. */
        private fun firstScene() {
            if (scenes.isEmpty()) return
            val prop = systemProp("debug.armsx3.space").trim()
            if (prop.isNotEmpty()) {
                debug = true
                val name = prop.substringBefore('@').lowercase()
                val at = prop.substringAfter('@', "0").toFloatOrNull() ?: 0f
                val i = scenes.indexOfFirst { it.name.lowercase() == name }.takeIf { it >= 0 }
                    ?: scenes.indexOfFirst { it.name.lowercase().contains(name) || it.variants.any { v -> v.lowercase().contains(name) } }
                if (i >= 0) {
                    hold = true
                    order = IntArray(scenes.size) { it }
                    orderPos = i
                    val v = scenes[i].variants.indexOfFirst { it.lowercase().contains(name) }
                    enter(i, at, (Math.random() * 100.0).toFloat(), max(v, 0), "debug.armsx3.space")
                    return
                }
                Log.w(TAG, "debug.armsx3.space: no scene '$prop' in $show")
            }
            val saved = XmbDeepSpacePresets.saved[show]
            if (saved != null && saved.scene in scenes.indices && saved.order.size == scenes.size) {
                order = saved.order
                orderPos = saved.orderPos
                enter(saved.scene, saved.time, saved.seed, saved.variant, "resumed")
                return
            }
            nextScene("first")
        }

        private fun nextScene(reason: String) {
            if (scenes.isEmpty()) return
            val last = current
            var tries = 0
            do {
                orderPos++
                if (orderPos >= order.size || order.isEmpty()) {
                    order = if (ordered) IntArray(scenes.size) { it } else {
                        // a fresh shuffle each round, never starting on the scene just shown
                        val list = scenes.indices.shuffled().toMutableList()
                        if (list.size > 1 && list.first() == last) list.add(list.removeAt(0))
                        list.toIntArray()
                    }
                    orderPos = 0
                }
            } while (order[orderPos] in broken && ++tries < scenes.size * 2)
            val i = order[orderPos]
            if (i in broken) { releaseScene(); current = -1; return }
            val s = scenes[i]
            // a variant other than the one shown last time, when there are several
            val before = if (i == last) variant else -1
            var v = 0
            if (s.variants.size > 1) {
                v = if (s.angles) (before + 1) % s.variants.size else (Math.random() * s.variants.size).toInt()
                if (v == before) v = (v + 1) % s.variants.size
            }
            enter(i, 0f, (Math.random() * 100.0).toFloat(), v, reason)
        }

        private fun enter(i: Int, time: Float, seed: Float, variant: Int, reason: String) {
            val s = scenes[i]
            // a show of one scene, starting over: all it needs is already loaded
            val again = i == current && s.angles && sceneProg != null
            if (!again) releaseScene()
            current = i
            sceneTime = time
            this.seed = seed
            this.variant = variant
            fade = 0f
            leaving = false
            quickIn = false
            beats.fill(-100f)
            stage = -1
            dyn = learnedDyn[s.name] ?: 1f
            frameMs = 0f
            val t0 = System.nanoTime()
            val ok = again || runCatching { load(s) }.onFailure { Log.w(TAG, "scene ${s.name} failed to load", it) }.isSuccess
            if (!ok) {
                broken += i
                releaseScene()
                nextScene("${s.name} failed")
                return
            }
            // a program kept from an earlier scene keeps that scene's values: back to zero first,
            // or what one scene sets (the Sun's glow, say) carries into the next to use it
            listOfNotNull(sceneProg, skyProg, ptsProg, linesProg, meshProg).forEach { clearUniforms(it) }
            warm(s)
            justLoaded = true
            val title = s.variants.getOrNull(variant)
                ?: (if (s.stageTitles) phase().let { p -> s.stages.lastOrNull { p >= it.first }?.second } else null)
                ?: s.name
            XmbDeepSpacePresets.caption.value = title to s.credit
            Log.i(TAG, "$show: ${s.name}${if (s.variants.isNotEmpty()) " ($title)" else ""} from %.1f s, $reason (loaded in %d ms)".format(time, (System.nanoTime() - t0) / 1_000_000))
            save()
        }

        /**
         * The new scene drawn once into a tiny target while the screen is still black: drivers
         * finish preparing a program on its first draw, which otherwise lands on the fade in.
         */
        private fun clearUniforms(p: Prog) {
            GLES30.glUseProgram(p.id)
            val count = IntArray(1)
            GLES30.glGetProgramiv(p.id, GLES30.GL_ACTIVE_UNIFORMS, count, 0)
            val size = IntArray(1)
            val type = IntArray(1)
            for (i in 0 until count[0]) {
                val name = GLES30.glGetActiveUniform(p.id, i, size, 0, type, 0)
                val loc = GLES30.glGetUniformLocation(p.id, name)
                if (loc < 0) continue
                when (type[0]) {
                    GLES30.GL_FLOAT -> GLES30.glUniform1fv(loc, size[0], FloatArray(size[0]), 0)
                    GLES30.GL_FLOAT_VEC2 -> GLES30.glUniform2fv(loc, size[0], FloatArray(size[0] * 2), 0)
                    GLES30.GL_FLOAT_VEC3 -> GLES30.glUniform3fv(loc, size[0], FloatArray(size[0] * 3), 0)
                    GLES30.GL_FLOAT_VEC4 -> GLES30.glUniform4fv(loc, size[0], FloatArray(size[0] * 4), 0)
                }
            }
        }

        private var warmTg: Target? = null
        private fun warm(s: Scene) {
            val prog = sceneProg ?: return
            val t = warmTg ?: newTarget(8, 8).also { warmTg = it }
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, t.fbo)
            GLES30.glViewport(0, 0, t.w, t.h)
            GLES30.glDisable(GLES30.GL_BLEND)
            meshProg?.let { set(it, s, t.w, t.h); GLES30.glBindVertexArray(quadVao); GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 18) }
            set(prog, s, t.w, t.h)
            GLES30.glBindVertexArray(quadVao)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            val sp = skyProg; val sk = sky
            if (sp != null && sk != null) drawPoints(sp, sk, s, t.w, t.h, 0f)
            val pp = ptsProg; val pt = pts
            if (pp != null && pt != null) drawPoints(pp, pt, s, t.w, t.h, 0f)
            GLES30.glFinish()
        }

        private fun load(s: Scene) {
            val src = text("shaders/${s.fs}")
            val cut = src.indexOf("//--main--")
            val camPart = if (cut >= 0) src.substring(0, cut) else ""
            val mainPart = if (cut >= 0) src.substring(cut) else src
            val libs = s.libs.joinToString("\n") { text("shaders/$it") } + "\n"
            sceneProg = link(quadVs, V + common + fsPre + camPart + libs + mainPart)
            if (s.sky != null) {
                skyProg = link(V + common + camPart + text("shaders/sky.vert"), pointsFs)
                sky = pointsFromFile(s.sky, true)
            }
            if (s.meshVs != null && s.meshFs != null) {
                meshProg = link(V + common + camPart + text("shaders/${s.meshVs}"), V + common + camPart + text("shaders/${s.meshFs}"))
            }
            if (s.pointsVs != null) {
                ptsProg = link(V + common + camPart + text("shaders/${s.pointsVs}"), pointsFs)
                if (s.pointsLines > 0) {
                    linesProg = link(V + "#define LINE_PASS\n" + common + camPart + text("shaders/${s.pointsVs}"),
                        V + common + STUB + text("shaders/lines.frag"))
                    if (linesVao == 0) { val lv = IntArray(1); GLES30.glGenVertexArrays(1, lv, 0); linesVao = lv[0] }
                }
                pts = when {
                    s.pointsFile != null -> pointsFromFile(s.pointsFile, false)
                    s.pointsSim -> Collision(seed).also { sim = it }.points
                    else -> {
                        val v = IntArray(1)
                        GLES30.glGenVertexArrays(1, v, 0)
                        Points(v[0], s.pointsCount, IntArray(0))
                    }
                }
            }
            for ((name, path) in s.textures) {
                // the solar system shows all nine maps at once, each small: half their size is plenty
                val t = loadTexture(path, repeat = !path.contains("ring"), sample = if (s.solar || (littleRam && path.contains("_near"))) 2 else 1)
                if (t != 0) textures[name] = t else Log.w(TAG, "no texture $path")
            }
            vec4s.clear()
            vec4s.putAll(s.vec4s)
            if (s.solar) solarUniforms(vec4s)
        }

        private fun releaseScene() {
            // (the programs stay, in progCache)
            sceneProg = null; skyProg = null; ptsProg = null; linesProg = null; meshProg = null
            for (p in listOfNotNull(sky, pts)) {
                GLES30.glDeleteVertexArrays(1, intArrayOf(p.vao), 0)
                if (p.buffers.isNotEmpty()) GLES30.glDeleteBuffers(p.buffers.size, p.buffers, 0)
            }
            sky = null; pts = null; sim = null
            textures.values.forEach { GLES30.glDeleteTextures(1, intArrayOf(it), 0) }
            textures.clear()
        }

        /** The uniforms every pass shares; and every 2D sampler the scene does not fill reads black. */
        private fun set(p: Prog, s: Scene, w: Int, h: Int) {
            GLES30.glUseProgram(p.id)
            GLES30.glUniform2f(p.u("uRes"), w.toFloat(), h.toFloat())
            GLES30.glUniform2f(p.u("uScreen"), width.toFloat(), height.toFloat())
            GLES30.glUniform1f(p.u("uTime"), sceneTime)
            GLES30.glUniform1f(p.u("uPhase"), phase())
            GLES30.glUniform1f(p.u("uSeed"), seed)
            GLES30.glUniform1f(p.u("uVariant"), variant.toFloat())
            GLES30.glUniform1f(p.u("uLevel"), level)
            GLES30.glUniform4fv(p.u("uBeats"), 1, beats, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, noiseTex)
            GLES30.glUniform1i(p.u("uNoise"), 0)
            for ((n, v) in s.floats) GLES30.glUniform1f(p.u(n), v)
            for ((n, v) in vec4s) GLES30.glUniform4fv(p.u(n), v.size / 4, v, 0)
            // the solid shapes' picture and depth, for the passes drawn after them
            val mesh = meshTarget
            for ((n, unit, t) in listOf(Triple("uMesh", 13, mesh?.tex ?: blankTex), Triple("uMeshDepth", 14, if (mesh != null) meshDepth else blankTex))) {
                val loc = p.u(n)
                if (loc < 0) continue
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t)
                GLES30.glUniform1i(loc, unit)
            }
            var unit = 1
            for ((n, t) in textures) {
                val loc = p.u(n)
                if (loc >= 0) {
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t)
                    GLES30.glUniform1i(loc, unit)
                }
                unit++
            }
            for (n in p.blankSamplers) {
                if (n in textures) continue
                GLES30.glActiveTexture(GLES30.GL_TEXTURE15)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, blankTex)
                GLES30.glUniform1i(p.u(n), 15)
            }
        }

        private fun drawPoints(p: Prog, src: Points, s: Scene, w: Int, h: Int, gain: Float) {
            drawPrims(p, src.vao, src.n, GLES30.GL_POINTS, s, w, h, gain)
            // the scene's line pass, drawn with the points
            val lp = linesProg
            if (p === ptsProg && lp != null && s.pointsLines > 0) drawPrims(lp, linesVao, s.pointsLines, GLES30.GL_LINES, s, w, h, gain)
        }

        private fun drawPrims(p: Prog, vao: Int, n: Int, mode: Int, s: Scene, w: Int, h: Int, gain: Float) {
            set(p, s, w, h)
            GLES30.glUniform1f(p.u("uFade"), smooth(fade))
            GLES30.glUniform1f(p.u("uGain"), gain)
            sim?.let {
                GLES30.glUniform4f(p.u("uCore0"), it.cx[0].toFloat(), it.cy[0].toFloat(), it.cz[0].toFloat(), it.cm[0].toFloat())
                GLES30.glUniform4f(p.u("uCore1"), it.cx[1].toFloat(), it.cy[1].toFloat(), it.cz[1].toFloat(), it.cm[1].toFloat())
            }
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE)
            GLES30.glBindVertexArray(vao)
            GLES30.glDrawArrays(mode, 0, n)
            GLES30.glDisable(GLES30.GL_BLEND)
        }

        /**
         * Alpha to 1 across the screen: the view is opaque on screen, but screenshots and screen
         * recordings take the buffer's alpha, and the composite leaves it below 1 (black there).
         */
        private fun opaque() {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glColorMask(false, false, false, true)
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            GLES30.glColorMask(true, true, true, true)
        }

        private fun draw() {
            val w = width
            val h = height
            val s = scenes.getOrNull(current)
            val prog = sceneProg
            if (s == null || prog == null || w <= 0 || h <= 0) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                GLES30.glClearColor(0f, 0f, 0f, 1f)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                return
            }
            sim?.advance(0.5f * sceneTime)
            // the scene at a share of the screen's pixels, the long side at most MAX_SIDE
            val cap = MAX_SIDE.toFloat() / max(w, h)
            val k = (min(s.scale, cap) * dyn).coerceAtLeast(0.15f)
            val tg = targets((w * k).roundToInt().coerceAtLeast(16), (h * k).roundToInt().coerceAtLeast(16))

            val mp = meshProg
            if (mp != null) {
                val mt = meshTargets(tg.w, tg.h)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, mt.fbo)
                GLES30.glViewport(0, 0, mt.w, mt.h)
                GLES30.glDisable(GLES30.GL_BLEND)
                GLES30.glClearColor(0f, 0f, 0f, 0f)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
                GLES30.glEnable(GLES30.GL_DEPTH_TEST)
                set(mp, s, mt.w, mt.h)
                GLES30.glBindVertexArray(quadVao)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, s.meshCount)
                GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            }

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, tg.fbo)
            GLES30.glViewport(0, 0, tg.w, tg.h)
            GLES30.glDisable(GLES30.GL_BLEND)
            set(prog, s, tg.w, tg.h)
            GLES30.glBindVertexArray(quadVao)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            val pp = ptsProg
            val pt = pts
            if (pp != null && pt != null && s.pointsInScene) drawPoints(pp, pt, s, tg.w, tg.h, 1f)

            // the glow: halved five times, the first step keeping only what is bright, then spread back up
            if (s.bloom > 0f) {
                val down = downProg!!
                val up = upProg!!
                var src = tg
                GLES30.glUseProgram(down.id)
                GLES30.glBindVertexArray(quadVao)
                for ((li, d) in levels.withIndex()) {
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, d.fbo)
                    GLES30.glViewport(0, 0, d.w, d.h)
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, src.tex)
                    GLES30.glUniform1i(down.u("uSrc"), 0)
                    GLES30.glUniform2f(down.u("uTexel"), 1f / src.w, 1f / src.h)
                    GLES30.glUniform1f(down.u("uThreshold"), if (li == 0) 0.55f else 0f)
                    GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
                    src = d
                }
                GLES30.glEnable(GLES30.GL_BLEND)
                GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE)
                GLES30.glUseProgram(up.id)
                for (li in levels.size - 1 downTo 1) {
                    val a = levels[li]
                    val d = levels[li - 1]
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, d.fbo)
                    GLES30.glViewport(0, 0, d.w, d.h)
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, a.tex)
                    GLES30.glUniform1i(up.u("uSrc"), 0)
                    GLES30.glUniform2f(up.u("uTexel"), 1f / a.w, 1f / a.h)
                    GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
                }
                GLES30.glDisable(GLES30.GL_BLEND)
            }

            // the screen: the real sky and any far points at full resolution, the scene over them
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, w, h)
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            val sp = skyProg
            val sk = sky
            if (sp != null && sk != null) drawPoints(sp, sk, s, w, h, s.skyGain)
            if (pp != null && pt != null && !s.pointsInScene) drawPoints(pp, pt, s, w, h, 1f)
            val out = outProg!!
            set(out, s, w, h)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tg.tex)
            GLES30.glUniform1i(out.u("uScene"), 1)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, levels[0].tex)
            GLES30.glUniform1i(out.u("uBloom"), 2)
            GLES30.glUniform1f(out.u("uBloomGain"), s.bloom)
            GLES30.glUniform1f(out.u("uFade"), smooth(fade))
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_SRC_ALPHA)
            GLES30.glBindVertexArray(quadVao)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glDisable(GLES30.GL_BLEND)
        }

        private fun smooth(x: Float): Float { val c = x.coerceIn(0f, 1f); return c * c * (3f - 2f * c) }

        /** The scene's target and the glow's five smaller levels, remade when the size changes. */
        private fun targets(w: Int, h: Int): Target {
            target?.let { if (it.w == w && it.h == h) return it }
            (listOfNotNull(target) + levels).forEach {
                GLES30.glDeleteFramebuffers(1, intArrayOf(it.fbo), 0)
                GLES30.glDeleteTextures(1, intArrayOf(it.tex), 0)
            }
            levels.clear()
            val t = newTarget(w, h)
            target = t
            var lw = w
            var lh = h
            repeat(5) {
                lw = max(1, lw shr 1); lh = max(1, lh shr 1)
                levels += newTarget(lw, lh)
            }
            return t
        }

        /** Where the solid shapes are drawn: their colour, and a depth the later passes read. */
        private fun meshTargets(w: Int, h: Int): Target {
            meshTarget?.let { if (it.w == w && it.h == h) return it }
            meshTarget?.let {
                GLES30.glDeleteFramebuffers(1, intArrayOf(it.fbo), 0)
                GLES30.glDeleteTextures(2, intArrayOf(it.tex, meshDepth), 0)
            }
            val t = newTarget(w, h)
            val d = IntArray(1)
            GLES30.glGenTextures(1, d, 0)
            meshDepth = d[0]
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, meshDepth)
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_DEPTH_COMPONENT24, w, h, 0, GLES30.GL_DEPTH_COMPONENT, GLES30.GL_UNSIGNED_INT, null)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_DEPTH_ATTACHMENT, GLES30.GL_TEXTURE_2D, meshDepth, 0)
            meshTarget = t
            return t
        }

        private fun newTarget(w: Int, h: Int): Target {
            val t = IntArray(1)
            GLES30.glGenTextures(1, t, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0])
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            val f = IntArray(1)
            GLES30.glGenFramebuffers(1, f, 0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, f[0])
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, t[0], 0)
            return Target(t[0], f[0], w, h)
        }

        private fun initGl() {
            timer = GLES30.glGetString(GLES30.GL_EXTENSIONS)?.contains("GL_EXT_disjoint_timer_query") == true
            if (timer) GLES30.glGenQueries(queries.size, queries, 0)
            scenes = parseScenes(text("scenes.json"))
            common = text("shaders/common.glsl")
            fsPre = text("shaders/fs.glsl")
            quadVs = V + text("shaders/quad.vert")
            pointsFs = V + common + STUB + text("shaders/points.frag")
            fun pipe(f: String) = link(quadVs, V + common + STUB + text("shaders/$f"))
            outProg = pipe("output.frag")
            downProg = pipe("down.frag")
            upProg = pipe("up.frag")
            val v = IntArray(1)
            GLES30.glGenVertexArrays(1, v, 0)
            quadVao = v[0]
            makeNoise(pipe("noise_gen.frag"))
            val b = IntArray(1)
            GLES30.glGenTextures(1, b, 0)
            blankTex = b[0]
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, blankTex)
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, 1, 1, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, ByteBuffer.allocateDirect(4))
            Log.i(TAG, "$show: ${scenes.size} scenes")
        }

        /** The smooth noise every scene reads, 64 texels a side, made once on the GPU a slice at a time. */
        private fun makeNoise(gen: Prog) {
            val t = IntArray(1)
            GLES30.glGenTextures(1, t, 0)
            noiseTex = t[0]
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, noiseTex)
            GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8, 64, 64, 64, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
            val f = IntArray(1)
            GLES30.glGenFramebuffers(1, f, 0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, f[0])
            GLES30.glViewport(0, 0, 64, 64)
            GLES30.glUseProgram(gen.id)
            GLES30.glBindVertexArray(quadVao)
            for (z in 0 until 64) {
                GLES30.glFramebufferTextureLayer(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, noiseTex, 0, z)
                GLES30.glUniform1f(gen.u("uSlice"), (z + 0.5f) / 64f)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            }
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glDeleteFramebuffers(1, f, 0)
            GLES30.glDeleteProgram(gen.id)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, noiseTex)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_REPEAT)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_REPEAT)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_REPEAT)
        }

        private fun parseScenes(json: String): List<Scene> {
            val root = org.json.JSONObject(json).getJSONObject(show)
            ordered = root.optString("order") == "sequence"
            val arr = root.getJSONArray("scenes")
            val out = ArrayList<Scene>()
            fun strings(a: org.json.JSONArray?) = (0 until (a?.length() ?: 0)).map { a!!.getString(it) }
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val pts = o.optJSONObject("points")
                val mesh = o.optJSONObject("mesh")
                val tex = o.optJSONObject("textures")
                val fl = o.optJSONObject("floats")
                val v4 = o.optJSONObject("vec4s")
                val st = o.optJSONArray("stages")
                out += Scene(
                    name = o.getString("name"),
                    credit = o.optString("credit"),
                    fs = o.getString("fs"),
                    libs = strings(o.optJSONArray("lib")),
                    scale = o.optDouble("scale", 0.7).toFloat(),
                    seconds = o.optDouble("seconds", 60.0).toFloat(),
                    bloom = o.optDouble("bloom", 0.0).toFloat(),
                    sky = o.optString("sky").ifEmpty { null },
                    skyGain = o.optDouble("skyGain", 1.0).toFloat(),
                    pointsVs = pts?.optString("vs")?.ifEmpty { null },
                    pointsFile = pts?.optString("file")?.ifEmpty { null },
                    pointsCount = pts?.optInt("count", 0) ?: 0,
                    pointsLines = pts?.optInt("lines", 0) ?: 0,
                    pointsSim = pts?.has("sim") == true,
                    pointsInScene = pts?.optString("target") == "scene",
                    meshVs = mesh?.optString("vs")?.ifEmpty { null },
                    meshFs = mesh?.optString("fs")?.ifEmpty { null },
                    meshCount = mesh?.optInt("count", 0) ?: 0,
                    fast = o.optBoolean("fast"),
                    textures = tex?.keys()?.asSequence()?.associateWith { tex.getString(it) } ?: emptyMap(),
                    floats = fl?.keys()?.asSequence()?.associateWith { fl.getDouble(it).toFloat() } ?: emptyMap(),
                    vec4s = v4?.keys()?.asSequence()?.associateWith { k -> v4.getJSONArray(k).let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } } } ?: emptyMap(),
                    solar = o.optBoolean("solar"),
                    variants = strings(o.optJSONArray("variants")),
                    angles = o.optBoolean("angles"),
                    until = o.optJSONObject("until")?.let { u -> u.keys().asSequence().associate { it.toInt() to u.getDouble(it).toFloat() } } ?: emptyMap(),
                    stages = (0 until (st?.length() ?: 0)).map { st!!.getJSONObject(it).let { s -> s.getDouble("at").toFloat() to s.getString("name") } },
                    stageTitles = o.optBoolean("stageTitles"),
                    span = o.optJSONArray("span")?.let { it.getDouble(0).toFloat() to it.getDouble(1).toFloat() },
                )
            }
            return out
        }

        /** Stars from a file: a count, then for each three shorts of position and two bytes (brightness, colour). */
        private fun pointsFromFile(path: String, normalized: Boolean): Points {
            val raw = context.assets.open("deepspace/$path").use { it.readBytes() }
            val n = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).getInt(4)
            val data = ByteBuffer.allocateDirect(n * 8).order(ByteOrder.nativeOrder())
            data.put(raw, 8, n * 8).flip()
            val v = IntArray(1)
            GLES30.glGenVertexArrays(1, v, 0)
            GLES30.glBindVertexArray(v[0])
            val b = IntArray(1)
            GLES30.glGenBuffers(1, b, 0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, b[0])
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, n * 8, data, GLES30.GL_STATIC_DRAW)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 3, GLES30.GL_SHORT, normalized, 8, 0)
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(1, 2, GLES30.GL_UNSIGNED_BYTE, false, 8, 6)
            GLES30.glBindVertexArray(0)
            return Points(v[0], n, b)
        }

        /** An image from the assets as a mipmapped texture, its alpha left as it is; 0 when it cannot be read. */
        /** Under about 6 GB of memory the close-up pictures are loaded at half their size. */
        private val littleRam by lazy {
            val m = android.app.ActivityManager.MemoryInfo()
            (context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager)?.getMemoryInfo(m)
            m.totalMem in 1..6_500_000_000L
        }
        private val aniso by lazy { GLES30.glGetString(GLES30.GL_EXTENSIONS)?.contains("GL_EXT_texture_filter_anisotropic") == true }

        private fun loadTexture(path: String, repeat: Boolean, sample: Int): Int {
            val opts = BitmapFactory.Options().apply {
                inPremultiplied = false
                inSampleSize = sample
                inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
            }
            val bmp = runCatching { context.assets.open("deepspace/$path").use { BitmapFactory.decodeStream(it, null, opts) } }.getOrNull() ?: return 0
            // the big pictures go straight up: a second copy of one would be 50 MB
            val direct = path.contains("_near")
            val w = bmp.width
            val h = bmp.height
            val buf = if (direct) null else ByteBuffer.allocateDirect(bmp.byteCount).order(ByteOrder.nativeOrder()).also {
                bmp.copyPixelsToBuffer(it)
                it.flip()
                bmp.recycle()
            }
            val t = IntArray(1)
            GLES30.glGenTextures(1, t, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0])
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
            if (buf != null) GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
            else {
                android.opengl.GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
                bmp.recycle()
                // seen at a slant to the horizon: sharp along it as well as across
                if (aniso) GLES30.glTexParameterf(GLES30.GL_TEXTURE_2D, 0x84FE, 8f)
            }
            GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, if (repeat) GLES30.GL_REPEAT else GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            return t[0]
        }

        private fun text(path: String): String = context.assets.open("deepspace/$path").use { it.readBytes().toString(Charsets.UTF_8) }

        private fun compile(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) {
                val log = GLES30.glGetShaderInfoLog(s)
                GLES30.glDeleteShader(s)
                throw IllegalStateException("shader: $log")
            }
            return s
        }

        // Every program linked, kept for the view's life: a scene shown again switches in at once
        // (linking is what holds a switch up, 16 to 50 ms a scene)
        private val progCache = HashMap<String, Prog>()

        private fun link(vs: String, fs: String): Prog {
            val key = vs + "\u0001" + fs
            progCache[key]?.let { return it }
            return linkNew(vs, fs).also { progCache[key] = it }
        }

        private fun linkNew(vs: String, fs: String): Prog {
            val a = compile(GLES30.GL_VERTEX_SHADER, vs)
            val b = runCatching { compile(GLES30.GL_FRAGMENT_SHADER, fs) }.getOrElse { GLES30.glDeleteShader(a); throw it }
            val p = GLES30.glCreateProgram()
            GLES30.glAttachShader(p, a)
            GLES30.glAttachShader(p, b)
            GLES30.glLinkProgram(p)
            GLES30.glDeleteShader(a)
            GLES30.glDeleteShader(b)
            val ok = IntArray(1)
            GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
            if (ok[0] == 0) {
                val log = GLES30.glGetProgramInfoLog(p)
                GLES30.glDeleteProgram(p)
                throw IllegalStateException("link: $log")
            }
            // its 2D samplers, so those a scene leaves empty can be pointed at a black texel
            val count = IntArray(1)
            GLES30.glGetProgramiv(p, GLES30.GL_ACTIVE_UNIFORMS, count, 0)
            val samplers = ArrayList<String>()
            val size = IntArray(1)
            val type = IntArray(1)
            for (i in 0 until count[0]) {
                val name = GLES30.glGetActiveUniform(p, i, size, 0, type, 0)
                if (type[0] == GLES30.GL_SAMPLER_2D && name !in OWN_SAMPLERS) samplers += name.substringBefore('[')
            }
            return Prog(p, samplers)
        }

        private fun initEgl(): Boolean {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) return false
            val ver = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) return false
            val attribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, 0x40,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_NONE,
            )
            val cfg = arrayOfNulls<EGLConfig>(1); val num = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, attribs, 0, cfg, 0, 1, num, 0) || num[0] == 0) return false
            eglContext = EGL14.eglCreateContext(eglDisplay, cfg[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
            if (eglContext == EGL14.EGL_NO_CONTEXT) return false
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, cfg[0], surfaceTexture, intArrayOf(EGL14.EGL_NONE), 0)
            if (eglSurface == EGL14.EGL_NO_SURFACE) return false
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return false
            // black at once, before the scene loads: an opaque view with nothing queued yet shows
            // whatever its buffer held (a green flash when switching visualizers quickly)
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
            return true
        }

        private fun teardown() {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY; eglContext = EGL14.EGL_NO_CONTEXT; eglSurface = EGL14.EGL_NO_SURFACE
        }
    }

    /**
     * Two galaxies meeting, as Toomre and Toomre first showed it: two cores pulling on each other and
     * eighty thousand stars that feel only the cores. Their discs turn the same way as the orbit, so
     * the close pass pulls out long tidal tails and a bridge, as in the Antennae and the Mice.
     */
    class Collision(seed: Float) {
        private val n = 80000
        private val pos = FloatArray(n * 3)
        private val vel = FloatArray(n * 3)
        val cx = DoubleArray(2)
        val cy = DoubleArray(2)
        val cz = DoubleArray(2)
        val cm = doubleArrayOf(1.0, 0.75)
        private val vx = DoubleArray(2)
        private val vy = DoubleArray(2)
        private val vz = DoubleArray(2)
        private var simT = 0f
        private var uploaded = false
        private val upload: java.nio.FloatBuffer = ByteBuffer.allocateDirect(n * 12).order(ByteOrder.nativeOrder()).asFloatBuffer()
        private val posBuf: Int
        val points: Points

        init {
            var s = (seed * 1000f).toInt() + 1
            // mulberry32
            fun rnd(): Double {
                s += 0x6D2B79F5
                var z = s
                z = (z xor (z ushr 15)) * (z or 1)
                z = z xor (z + (z xor (z ushr 7)) * (z or 61))
                return ((z xor (z ushr 14)).toLong() and 0xffffffffL) / 4294967296.0
            }
            val d = doubleArrayOf(6.0, 1.0, 2.4)
            val m = cm[0] + cm[1]
            cx[0] = -d[0] * cm[1] / m; cy[0] = -d[1] * cm[1] / m; cz[0] = -d[2] * cm[1] / m
            cx[1] = d[0] * cm[0] / m; cy[1] = d[1] * cm[0] / m; cz[1] = d[2] * cm[0] / m
            // a close pass, about one disc across, a third of the way in
            vx[0] = 0.11; vy[0] = 0.012; vz[0] = -0.08
            vx[1] = -vx[0] * cm[0] / cm[1]; vy[1] = -vy[0] * cm[0] / cm[1]; vz[1] = -vz[0] * cm[0] / cm[1]
            val tilts = arrayOf(doubleArrayOf(0.35, 0.2), doubleArrayOf(0.75, -0.5))
            val info = ByteBuffer.allocateDirect(n * 8).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val p = DoubleArray(3)
            val q = DoubleArray(3)
            for (i in 0 until n) {
                val g = if (i < n * 0.58) 0 else 1
                val bulge = rnd() < 0.18
                val r = if (bulge) 0.04 + 0.18 * rnd().pow(1.5) else 0.15 + 1.05 * sqrt(rnd()) * (if (g == 1) 0.85 else 1.0)
                // discs: most stars along two logarithmic spiral arms, held close to them, the rest
                // spread between (a spiral's light is mostly in its arms)
                var a = rnd() * PI * 2
                val onArm = !bulge && rnd() < 0.72
                if (onArm) {
                    val g1 = (rnd() + rnd() + rnd() - 1.5) * 0.32
                    a = (if (rnd() < 0.5) 0.0 else PI) + kotlin.math.ln(r / 0.15) / kotlin.math.tan(0.62) + g1
                }
                val x = r * cos(a)
                val y = (rnd() - 0.5) * (if (bulge) 0.12 else 0.05)
                val z = r * sin(a)
                val vc = sqrt(cm[g] / sqrt(r * r + 0.01))
                // turning the same way as the orbit; a little random motion on top, as real stars
                // have, so the tails come out as soft streams and not sharp shells
                val sd = 0.1 * vc
                var ux = sin(a) * vc + (rnd() + rnd() - 1) * sd
                var uy = (rnd() + rnd() - 1) * sd * 0.5
                var uz = -cos(a) * vc + (rnd() + rnd() - 1) * sd
                if (bulge) { ux *= 0.6; uz *= 0.6; uy = (rnd() - 0.5) * 0.3 }
                rotate(x, y, z, tilts[g], p)
                rotate(ux, uy, uz, tilts[g], q)
                pos[i * 3] = (p[0] + cx[g]).toFloat(); pos[i * 3 + 1] = (p[1] + cy[g]).toFloat(); pos[i * 3 + 2] = (p[2] + cz[g]).toFloat()
                vel[i * 3] = (q[0] + vx[g]).toFloat(); vel[i * 3 + 1] = (q[1] + vy[g]).toFloat(); vel[i * 3 + 2] = (q[2] + vz[g]).toFloat()
                // kind: 0 bulge, 1 between the arms, 2 a star-forming knot, 3 an arm; and how far out
                info.put(if (bulge) 0f else if (!onArm) 1f else if (rnd() < 0.12) 2f else 3f)
                info.put((r / 1.2).toFloat())
            }
            info.flip()
            val v = IntArray(1)
            GLES30.glGenVertexArrays(1, v, 0)
            GLES30.glBindVertexArray(v[0])
            val b = IntArray(2)
            GLES30.glGenBuffers(2, b, 0)
            posBuf = b[0]
            upload.put(pos).flip()
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, b[0])
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, n * 12, upload, GLES30.GL_DYNAMIC_DRAW)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 12, 0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, b[1])
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, n * 8, info, GLES30.GL_STATIC_DRAW)
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 8, 0)
            GLES30.glBindVertexArray(0)
            points = Points(v[0], n, b)
        }

        /** A disc's tilt: about x by t[0], then about y by t[1]. */
        private fun rotate(x: Double, y: Double, z: Double, t: DoubleArray, o: DoubleArray) {
            val y1 = y * cos(t[0]) - z * sin(t[0])
            val z1 = y * sin(t[0]) + z * cos(t[0])
            o[0] = x * cos(t[1]) + z1 * sin(t[1]); o[1] = y1; o[2] = -x * sin(t[1]) + z1 * cos(t[1])
        }

        private fun step(dt: Double) {
            for (k in 0..1) {
                val o = 1 - k
                val dx = cx[o] - cx[k]; val dy = cy[o] - cy[k]; val dz = cz[o] - cz[k]
                val r2 = dx * dx + dy * dy + dz * dz + 0.05
                val f = cm[o] / (r2 * sqrt(r2))
                vx[k] += dx * f * dt; vy[k] += dy * f * dt; vz[k] += dz * f * dt
            }
            for (k in 0..1) { cx[k] += vx[k] * dt; cy[k] += vy[k] * dt; cz[k] += vz[k] * dt }
            val c0x = cx[0].toFloat(); val c0y = cy[0].toFloat(); val c0z = cz[0].toFloat(); val m0 = cm[0].toFloat()
            val c1x = cx[1].toFloat(); val c1y = cy[1].toFloat(); val c1z = cz[1].toFloat(); val m1 = cm[1].toFloat()
            val t = dt.toFloat()
            for (i in 0 until n) {
                val j = i * 3
                val px = pos[j]; val py = pos[j + 1]; val pz = pos[j + 2]
                var dx = c0x - px; var dy = c0y - py; var dz = c0z - pz
                var r2 = dx * dx + dy * dy + dz * dz + 0.01f
                var f = m0 / (r2 * sqrt(r2))
                var ax = dx * f; var ay = dy * f; var az = dz * f
                dx = c1x - px; dy = c1y - py; dz = c1z - pz
                r2 = dx * dx + dy * dy + dz * dz + 0.01f
                f = m1 / (r2 * sqrt(r2))
                ax += dx * f; ay += dy * f; az += dz * f
                vel[j] += ax * t; vel[j + 1] += ay * t; vel[j + 2] += az * t
                pos[j] = px + vel[j] * t; pos[j + 1] = py + vel[j + 1] * t; pos[j + 2] = pz + vel[j + 2] * t
            }
        }

        /** On to the given time (catching up a few hundred steps a frame at most), then to the GPU. */
        fun advance(target: Float) {
            if (simT >= target && uploaded) return
            var steps = 0
            while (simT < target && steps++ < 300) { step(0.02); simT += 0.02f }
            upload.clear()
            upload.put(pos).flip()
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, posBuf)
            GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0, n * 12, upload)
            uploaded = true
        }
    }

    companion object {
        private const val TAG = "XmbDeepSpace"
        private const val FADE_SECONDS = 1.6f
        private const val FLICK_FADE_SECONDS = 0.2f
        private const val MAX_SIDE = 1600
        private const val V = "#version 300 es\n"
        private const val TIME_ELAPSED = 0x88BF // GL_TIME_ELAPSED_EXT
        private const val GPU_DISJOINT = 0x8FBB // GL_GPU_DISJOINT_EXT
        private val OWN_SAMPLERS = setOf("uScene", "uBloom", "uSrc", "uMesh", "uMeshDepth")
        /** The camera the passes without one of their own are given. */
        private const val STUB = "void camera(out vec3 e, out vec3 t, out vec3 u, out float f) { e = vec3(0.0); t = vec3(0.0, 0.0, 1.0); u = vec3(0.0, 1.0, 0.0); f = 60.0; }\n"

        private fun systemProp(key: String): String = runCatching {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, key) as String
        }.getOrDefault("")

        // ---- the planets today, from JPL's Keplerian elements (good from 1800 to 2050) ----
        private val EL = arrayOf(
            doubleArrayOf(0.38709927, 0.20563593, 7.00497902, 252.25032350, 77.45779628, 48.33076593, 0.00000037, 0.00001906, -0.00594749, 149472.67411175, 0.16047689, -0.12534081),
            doubleArrayOf(0.72333566, 0.00677672, 3.39467605, 181.97909950, 131.60246718, 76.67984255, 0.00000390, -0.00004107, -0.00078890, 58517.81538729, 0.00268329, -0.27769418),
            doubleArrayOf(1.00000261, 0.01671123, -0.00001531, 100.46457166, 102.93768193, 0.0, 0.00000562, -0.00004392, -0.01294668, 35999.37244981, 0.32327364, 0.0),
            doubleArrayOf(1.52371034, 0.09339410, 1.84969142, -4.55343205, -23.94362959, 49.55953891, 0.00001847, 0.00007882, -0.00813131, 19140.30268499, 0.44441088, -0.29257343),
            doubleArrayOf(5.20288700, 0.04838624, 1.30439695, 34.39644051, 14.72847983, 100.47390909, -0.00011607, -0.00013253, -0.00183714, 3034.74612775, 0.21252668, 0.20469106),
            doubleArrayOf(9.53667594, 0.05386179, 2.48599187, 49.95424423, 92.59887831, 113.66242448, -0.00125060, -0.00050991, 0.00193609, 1222.49362201, -0.41897216, -0.28867794),
            doubleArrayOf(19.18916464, 0.04725744, 0.77263783, 313.23810451, 170.95427630, 74.01692503, -0.00196176, -0.00004397, -0.00242939, 428.48202785, 0.40805281, 0.04240589),
            doubleArrayOf(30.06992276, 0.00859048, 1.77004347, -55.12002969, 44.96476227, 131.78422574, 0.00026291, 0.00005105, 0.00035372, 218.45945325, -0.32241464, -0.00508664),
        )
        /** Each planet's size in the scene: not to scale (they would be invisible), but in the right order. */
        private val SIZE = floatArrayOf(0.09f, 0.14f, 0.15f, 0.11f, 0.42f, 0.36f, 0.24f, 0.23f)

        /** Where planet [i] is on Julian day [jd], in AU, in the ecliptic's frame. */
        private fun planetPos(i: Int, jd: Double): DoubleArray {
            val k = EL[i]
            val t = (jd - 2451545.0) / 36525.0
            val rad = PI / 180.0
            val a = k[0] + k[6] * t
            val e = k[1] + k[7] * t
            val inc = (k[2] + k[8] * t) * rad
            val l = k[3] + k[9] * t
            val peri = k[4] + k[10] * t
            val node = k[5] + k[11] * t
            val w = (peri - node) * rad
            val m = ((((l - peri) % 360.0) + 540.0) % 360.0 - 180.0) * rad
            var ea = m + e * sin(m)
            repeat(8) { ea -= (ea - e * sin(ea) - m) / (1 - e * cos(ea)) }
            val xp = a * (cos(ea) - e)
            val yp = a * sqrt(1 - e * e) * sin(ea)
            val o = node * rad
            val x = (cos(w) * cos(o) - sin(w) * sin(o) * cos(inc)) * xp + (-sin(w) * cos(o) - cos(w) * sin(o) * cos(inc)) * yp
            val y = (cos(w) * sin(o) + sin(w) * cos(o) * cos(inc)) * xp + (-sin(w) * sin(o) + cos(w) * cos(o) * cos(inc)) * yp
            val z = (sin(w) * sin(inc)) * xp + (cos(w) * sin(inc)) * yp
            return doubleArrayOf(x, y, z)
        }

        /**
         * The solar scene's planets as they are today: where each is (its distance squeezed by a
         * square root so all eight fit), its size, and its orbit's radius, speed and angle now.
         */
        private fun solarUniforms(vec4s: MutableMap<String, FloatArray>) {
            val jd = System.currentTimeMillis() / 86400000.0 + 2440587.5
            val pos = FloatArray(32)
            val orb = FloatArray(32)
            for (i in 0 until 8) {
                val p = planetPos(i, jd)
                val r = hypot(p[0], p[1])
                val s = 2.4 * sqrt(r)
                pos[i * 4] = (p[0] / r * s).toFloat(); pos[i * 4 + 1] = (p[2] / r * s).toFloat(); pos[i * 4 + 2] = (p[1] / r * s).toFloat(); pos[i * 4 + 3] = SIZE[i]
                orb[i * 4] = (2.4 * sqrt(EL[i][0])).toFloat()
                orb[i * 4 + 1] = (2 * PI / (36525.0 * 360.0 / EL[i][9])).toFloat()
                orb[i * 4 + 2] = atan2(p[1], p[0]).toFloat()
            }
            vec4s["uPlanet"] = pos
            vec4s["uOrbit"] = orb
        }
    }
}

/**
 * Deep Space or Solar System ([show], as scenes.json names them) on screen, the song driving it as
 * it drives Waves; the right stick or a swipe moves on to the next scene.
 */
@androidx.compose.runtime.Composable
internal fun XmbDeepSpaceVisualizer(
    show: String,
    levels: XmbVisualizer.Levels?,
    positionMs: () -> Long,
    playing: () -> Boolean,
    modifier: androidx.compose.ui.Modifier = androidx.compose.ui.Modifier,
) {
    val current = androidx.compose.runtime.rememberUpdatedState(levels)
    val position = androidx.compose.runtime.rememberUpdatedState(positionMs)
    val on = androidx.compose.runtime.rememberUpdatedState(playing)
    val drive = androidx.compose.runtime.remember { MusicDrive() }
    androidx.compose.runtime.DisposableEffect(Unit) {
        var held = false
        val h: (Float, Float) -> Unit = { x, y ->
            val v = maxOf(kotlin.math.abs(x), kotlin.math.abs(y)) * 128f
            if (!held && v > 70f) {
                held = true
                // right or down: the next scene; left or up: back to the one before
                val dir = if (kotlin.math.abs(x) >= kotlin.math.abs(y)) x else y
                XmbDeepSpacePresets.flick(if (dir < 0) -1 else 1)
            } else if (held && v < 66f) {
                held = false
            }
        }
        XmbVisualizerStick.handler = h
        onDispose { if (XmbVisualizerStick.handler === h) XmbVisualizerStick.handler = null }
    }
    androidx.compose.runtime.key(show) {
        androidx.compose.ui.viewinterop.AndroidView(
            factory = { ctx -> XmbDeepSpaceView(ctx, show) { drive.next(current.value, position.value(), on.value()) } },
            modifier = modifier,
        )
    }
}

/**
 * The scene's name for a few seconds as it comes in (or its variant's, or the stage of the scene it
 * has reached), and with it whose data or maps it shows, as their licences ask.
 */
@androidx.compose.runtime.Composable
internal fun XmbDeepSpaceCaption(font: androidx.compose.ui.text.font.FontFamily, u: Float, modifier: androidx.compose.ui.Modifier) {
    val caption = XmbDeepSpacePresets.caption.value
    var shown by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(caption) {
        shown = caption != null
        kotlinx.coroutines.delay(7_000)
        shown = false
    }
    androidx.compose.animation.AnimatedVisibility(
        shown && caption != null,
        enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(900)),
        exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(1200)),
        modifier = modifier,
    ) {
        androidx.compose.foundation.layout.Column {
            androidx.compose.material3.Text(caption?.first.orEmpty(), style = xmbText(font, 24f * u, 0.95f))
            if (!caption?.second.isNullOrEmpty()) {
                androidx.compose.material3.Text(caption?.second.orEmpty(), style = xmbText(font, 14f * u, 0.7f))
            }
        }
    }
}
