package com.armsx2.ui.xmb

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.util.Log
import android.view.TextureView
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

/**
 * Deep Space: an ARMSX3 visualizer of its own (not the console's, so kept apart from Gaia, which is).
 *
 * Each scene is drawn by the GPU from physics and noise, with nothing painted: a black hole bending
 * the light around it, auroras over a frozen lake, a spiral galaxy, a nebula, a pulsar, a supernova
 * and a star's surface. Scenes built on real data (planets, the solar system, the stars around us,
 * Hubble and Webb photographs, the observable universe) come from [XmbDeepSpaceData] and appear
 * when their files are in the APK.
 *
 * A scene plays for [SCENE_SECONDS], then fades to the next in a shuffled order; the right stick or
 * a swipe moves on at once. The music drives each scene a little (the disk's glow, the auroras'
 * brightness, the pulsar's beams), never its speed, and nothing flashes: the supernova's light rises
 * and falls over seconds.
 */
internal object XmbDeepSpacePresets {
    /** The scene showing, for the caption; -1 before the first. */
    @Volatile var scene = -1
    val flicks = AtomicInteger(0)
    fun flick() { flicks.set(1) }

    /** The showing scene's name and, for a photograph or data, whose it is. */
    val caption = androidx.compose.runtime.mutableStateOf<Pair<String, String>?>(null)
}

internal class XmbDeepSpaceView(context: Context, private val drive: () -> Float) :
    TextureView(context), TextureView.SurfaceTextureListener {
    private var thread: RenderThread? = null

    init {
        surfaceTextureListener = this
        isOpaque = true
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
        thread = RenderThread(context.applicationContext, st, w, h, drive).also {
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

    /**
     * A scene: its shader, the share of the screen's pixels it draws at, and what the caption says.
     * [setup] runs as it comes in (on the GL thread: textures and uniforms for this visit) and may
     * change the caption; a [custom] scene draws itself instead of the full-screen shader.
     */
    class Scene(
        val name: String,
        val credit: String,
        val fragment: String,
        val scale: Float,
        val setup: (RenderThread.() -> Unit)? = null,
        val custom: (() -> Custom)? = null,
    )

    /** A scene that draws itself (points, several passes) into the bound target. */
    interface Custom {
        fun draw(th: RenderThread, w: Int, h: Int, time: Float, phase: Float, level: Float, seed: Float)
        fun release()
    }

    class RenderThread(
        private val context: Context,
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
        private val programs = HashMap<Int, Int>()
        private var outProg = 0
        private var quadVao = 0
        private var fbo = 0
        private var fboTex = 0
        private var fboW = 0
        private var fboH = 0

        private var order = IntArray(0)
        private var orderPos = -1
        private var current = -1
        private var sceneTime = 0f
        private var totalTime = 0f
        private var seed = 0f
        private var fade = 0f
        private var leaving = false
        private var level = 0f

        /** Textures a data scene loaded, by sampler name, deleted when the scene changes. */
        val textures = LinkedHashMap<String, Int>()
        /** Uniforms a data scene sets for this visit: floats, and vec4 arrays. */
        val floats = HashMap<String, Float>()
        val vec4s = HashMap<String, FloatArray>()
        /** What the caption says for this visit, when [setup] picks something (a planet, a photo). */
        var captionName: String? = null
        var captionCredit: String? = null
        private var custom: Custom? = null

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
                val dt = ((start - last) / 1e9f).coerceIn(0f, 0.1f)
                last = start
                runCatching {
                    tick(dt)
                    draw()
                }.onFailure { Log.w(TAG, "frame failed", it) }
                if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) running = false
                // 30 frames a second: these are slow skies, and the heavy scenes keep the phone cool.
                val left = 33L - (System.nanoTime() - start) / 1_000_000L
                if (left > 1) runCatching { sleep(left) }
            }
            teardown()
        }

        private fun tick(dt: Float) {
            totalTime += dt
            level += (drive().coerceIn(0f, 1f) - level) * min(1f, dt * 6f)
            if (current < 0) { nextScene(); return }
            sceneTime += dt
            if (XmbDeepSpacePresets.flicks.getAndSet(0) != 0 && !leaving) leaving = true
            if (!leaving && sceneTime > SCENE_SECONDS) leaving = true
            fade = if (leaving) fade - dt / FADE_SECONDS else min(1f, fade + dt / FADE_SECONDS)
            if (leaving && fade <= 0f) nextScene()
        }

        private fun nextScene() {
            if (scenes.isEmpty()) return
            orderPos++
            if (orderPos >= order.size || order.isEmpty()) {
                // A fresh shuffle each round, never starting on the scene just shown.
                val list = scenes.indices.shuffled().toMutableList()
                if (list.size > 1 && list.first() == current) list.add(list.removeAt(0))
                order = list.toIntArray()
                orderPos = 0
            }
            current = order[orderPos]
            sceneTime = 0f
            fade = 0f
            leaving = false
            seed = (Math.random() * 1000.0).toFloat()
            textures.values.forEach { GLES30.glDeleteTextures(1, intArrayOf(it), 0) }
            textures.clear()
            floats.clear()
            vec4s.clear()
            custom?.release()
            custom = null
            captionName = null
            captionCredit = null
            val s = scenes[current]
            runCatching {
                s.setup?.invoke(this)
                custom = s.custom?.invoke()
            }.onFailure { Log.w(TAG, "scene ${s.name} setup failed", it) }
            XmbDeepSpacePresets.scene = current
            XmbDeepSpacePresets.caption.value = (captionName ?: s.name) to (captionCredit ?: s.credit)
            Log.i(TAG, "scene ${s.name}")
        }

        private fun program(i: Int): Int = programs.getOrPut(i) {
            runCatching { link(VERTEX, COMMON + scenes[i].fragment) }
                .onFailure { Log.w(TAG, "scene ${scenes[i].name} failed to build", it) }
                .getOrDefault(0)
        }

        private fun draw() {
            val w = width
            val h = height
            val i = current
            if (i < 0 || w <= 0 || h <= 0) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                GLES30.glClearColor(0f, 0f, 0f, 1f)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                return
            }
            val scene = scenes[i]
            // The scene at a share of the screen's pixels, the long side at most MAX_SIDE
            val cap = MAX_SIDE.toFloat() / max(w, h)
            val k = min(scene.scale, cap).coerceAtLeast(0.2f)
            val sw = (w * k).roundToInt().coerceAtLeast(16)
            val sh = (h * k).roundToInt().coerceAtLeast(16)
            target(sw, sh)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
            GLES30.glViewport(0, 0, sw, sh)
            GLES30.glDisable(GLES30.GL_BLEND)
            val own = custom
            val prog = if (own != null) 0 else program(i)
            if (own != null) {
                GLES30.glClearColor(0f, 0f, 0f, 1f)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                own.draw(this, sw, sh, sceneTime, (sceneTime / SCENE_SECONDS).coerceIn(0f, 1f), level, seed)
                GLES30.glDisable(GLES30.GL_BLEND)
            } else if (prog != 0) {
                GLES30.glBindVertexArray(quadVao)
                GLES30.glUseProgram(prog)
                GLES30.glUniform2f(u(prog, "uRes"), sw.toFloat(), sh.toFloat())
                GLES30.glUniform1f(u(prog, "uTime"), sceneTime)
                GLES30.glUniform1f(u(prog, "uPhase"), (sceneTime / SCENE_SECONDS).coerceIn(0f, 1f))
                GLES30.glUniform1f(u(prog, "uSeed"), seed)
                GLES30.glUniform1f(u(prog, "uLevel"), level)
                var unit = 0
                for ((name, tex) in textures) {
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
                    GLES30.glUniform1i(u(prog, name), unit)
                    unit++
                }
                for ((name, v) in floats) GLES30.glUniform1f(u(prog, name), v)
                for ((name, v) in vec4s) GLES30.glUniform4fv(u(prog, name), v.size / 4, v, 0)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            } else {
                GLES30.glClearColor(0f, 0f, 0f, 1f)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            }

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, w, h)
            GLES30.glBindVertexArray(quadVao)
            GLES30.glUseProgram(outProg)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboTex)
            GLES30.glUniform1i(u(outProg, "uTex"), 0)
            GLES30.glUniform1f(u(outProg, "uFade"), smooth(fade))
            GLES30.glUniform2f(u(outProg, "uRes"), w.toFloat(), h.toFloat())
            GLES30.glUniform1f(u(outProg, "uTime"), totalTime)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        }

        private fun smooth(x: Float): Float { val c = x.coerceIn(0f, 1f); return c * c * (3f - 2f * c) }

        private fun target(w: Int, h: Int) {
            if (fbo != 0 && fboW == w && fboH == h) return
            if (fbo != 0) {
                GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
                GLES30.glDeleteTextures(1, intArrayOf(fboTex), 0)
            }
            val t = IntArray(1)
            GLES30.glGenTextures(1, t, 0)
            fboTex = t[0]
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboTex)
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            val f = IntArray(1)
            GLES30.glGenFramebuffers(1, f, 0)
            fbo = f[0]
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, fboTex, 0)
            fboW = w
            fboH = h
        }

        private fun initGl() {
            scenes = XmbDeepSpaceScenes.shaderScenes + XmbDeepSpaceData.scenes(context)
            outProg = link(VERTEX, OUTPUT)
            val v = IntArray(1)
            GLES30.glGenVertexArrays(1, v, 0)
            quadVao = v[0]
        }

        fun u(prog: Int, name: String) = GLES30.glGetUniformLocation(prog, name)

        /** An image from the APK's assets as a texture, or 0 when it cannot be read. */
        fun loadTexture(path: String, repeat: Boolean): Int {
            val bmp = runCatching { context.assets.open(path).use { android.graphics.BitmapFactory.decodeStream(it) } }.getOrNull() ?: return 0
            val t = IntArray(1)
            GLES30.glGenTextures(1, t, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0])
            android.opengl.GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
            bmp.recycle()
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, if (repeat) GLES30.GL_REPEAT else GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            return t[0]
        }

        /** A whole file from the APK's assets, or null. */
        fun readAsset(path: String): ByteArray? = runCatching { context.assets.open(path).use { it.readBytes() } }.getOrNull()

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

        fun link(vs: String, fs: String): Int {
            val p = GLES30.glCreateProgram()
            val a = compile(GLES30.GL_VERTEX_SHADER, vs)
            val b = compile(GLES30.GL_FRAGMENT_SHADER, fs)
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
            return p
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
            return EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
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

    companion object {
        private const val TAG = "XmbDeepSpace"
        const val SCENE_SECONDS = 48f
        private const val FADE_SECONDS = 1.6f
        private const val MAX_SIDE = 1280

        private const val VERTEX = """#version 300 es
out vec2 vUv;
void main() {
    vec2 p = vec2(float((gl_VertexID & 1) * 2 - 1), float((gl_VertexID >> 1) * 2 - 1));
    vUv = p * 0.5 + 0.5;
    gl_Position = vec4(p, 0.0, 1.0);
}
"""

        /** The scene scaled up to the screen, faded, with a little noise so its gradients do not band. */
        private const val OUTPUT = """#version 300 es
precision highp float;
in vec2 vUv;
out vec4 frag;
uniform sampler2D uTex;
uniform float uFade;
uniform vec2 uRes;
uniform float uTime;
void main() {
    vec3 c = texture(uTex, vUv).rgb * uFade;
    float n = fract(sin(dot(gl_FragCoord.xy + fract(uTime) * 61.0, vec2(12.9898, 78.233))) * 43758.5453);
    c += (n - 0.5) / 255.0;
    frag = vec4(c, 1.0);
}
"""

        /** What every scene's shader starts with: its inputs, noise, a star field and the camera. */
        const val COMMON = """#version 300 es
precision highp float;
in vec2 vUv;
out vec4 frag;
uniform vec2 uRes;
uniform float uTime;
uniform float uPhase;
uniform float uSeed;
uniform float uLevel;

const float PI = 3.14159265;

float hash1(vec3 p) {
    p = fract(p * 0.3183099 + vec3(0.71, 0.113, 0.419));
    p *= 17.0;
    return fract(p.x * p.y * p.z * (p.x + p.y + p.z));
}
vec3 hash3(vec3 p) { return vec3(hash1(p), hash1(p + 19.19), hash1(p + 47.47)); }

float noise(vec3 x) {
    vec3 i = floor(x);
    vec3 f = fract(x);
    f = f * f * (3.0 - 2.0 * f);
    return mix(mix(mix(hash1(i), hash1(i + vec3(1.0, 0.0, 0.0)), f.x),
                   mix(hash1(i + vec3(0.0, 1.0, 0.0)), hash1(i + vec3(1.0, 1.0, 0.0)), f.x), f.y),
               mix(mix(hash1(i + vec3(0.0, 0.0, 1.0)), hash1(i + vec3(1.0, 0.0, 1.0)), f.x),
                   mix(hash1(i + vec3(0.0, 1.0, 1.0)), hash1(i + vec3(1.0, 1.0, 1.0)), f.x), f.y), f.z);
}

float fbm(vec3 p) {
    float a = 0.5;
    float s = 0.0;
    for (int i = 0; i < 5; i++) {
        s += a * noise(p);
        p = p * 2.03 + vec3(1.7, 9.2, 3.1);
        a *= 0.5;
    }
    return s;
}

float fbm3(vec3 p) {
    float a = 0.5;
    float s = 0.0;
    for (int i = 0; i < 3; i++) {
        s += a * noise(p);
        p = p * 2.07 + vec3(5.1, 1.3, 7.7);
        a *= 0.5;
    }
    return s / 0.875;
}

// A star's colour from 0 (cool, orange-red) to 1 (hot, blue-white), as black bodies run.
vec3 starTint(float t) {
    vec3 cool = vec3(1.0, 0.62, 0.38);
    vec3 sun = vec3(1.0, 0.93, 0.84);
    vec3 hot = vec3(0.68, 0.8, 1.0);
    return t < 0.5 ? mix(cool, sun, t * 2.0) : mix(sun, hot, t * 2.0 - 1.0);
}

// Stars in a direction: three layers of cells, a few of them holding a star.
vec3 stars(vec3 d) {
    vec3 col = vec3(0.0);
    for (int l = 0; l < 3; l++) {
        float sc = 70.0 + float(l) * 120.0;
        vec3 p = d * sc;
        vec3 c = floor(p);
        vec3 h = hash3(c + float(l) * 31.7);
        if (h.x > 0.8) {
            vec3 sp = c + 0.2 + 0.6 * h;
            float r = length(p - sp);
            float b = pow(max(0.0, 1.0 - r * 2.6), 7.0) * (0.25 + 3.0 * pow(h.y, 10.0));
            col += b * starTint(h.z);
        }
    }
    return col;
}

// The Milky Way as a faint band across the sky: a great circle of dust and light.
vec3 milkyWay(vec3 d, vec3 pole) {
    float lat = dot(d, pole);
    float band = exp(-lat * lat * 18.0);
    float n = fbm3(d * 4.0);
    float dust = smoothstep(0.45, 0.75, fbm3(d * 7.0 + 3.0)) * exp(-lat * lat * 60.0);
    return band * (0.035 + 0.06 * n) * vec3(0.9, 0.88, 1.0) * (1.0 - 0.8 * dust);
}

mat3 lookAt(vec3 eye, vec3 target, vec3 up) {
    vec3 f = normalize(target - eye);
    vec3 r = normalize(cross(f, up));
    vec3 u = cross(r, f);
    return mat3(r, u, f);
}

// The ray through this pixel: as wide across as a 16:9 screen at least, upright or not.
vec3 ray(mat3 cam, float zoom) {
    vec2 p = vUv * 2.0 - 1.0;
    float aspect = uRes.x / uRes.y;
    p.x *= aspect;
    if (aspect < 16.0 / 9.0) p *= (16.0 / 9.0) / aspect * 0.5 + 0.5;
    return normalize(cam * vec3(p, zoom));
}

// Light to the screen: a soft shoulder rather than a hard clip, then the screen's gamma.
vec4 present(vec3 c) {
    c = vec3(1.0) - exp(-c);
    return vec4(pow(c, vec3(1.0 / 2.2)), 1.0);
}
"""
    }
}

/** The scenes drawn from physics and noise alone: no files, so nothing added to the APK. */
internal object XmbDeepSpaceScenes {
    val shaderScenes: List<XmbDeepSpaceView.Scene> by lazy {
        listOf(
            XmbDeepSpaceView.Scene("Black Hole", "", BLACK_HOLE, 0.42f),
            XmbDeepSpaceView.Scene("Aurora", "", AURORA, 0.5f),
            XmbDeepSpaceView.Scene("Spiral Galaxy", "", GALAXY, 0.45f),
            XmbDeepSpaceView.Scene("Nebula", "", NEBULA, 0.42f),
            XmbDeepSpaceView.Scene("Pulsar", "", PULSAR, 0.45f),
            XmbDeepSpaceView.Scene("Supernova", "", SUPERNOVA, 0.42f),
            XmbDeepSpaceView.Scene("Star", "", STAR, 0.45f),
        )
    }

    /**
     * A black hole of one Schwarzschild radius, its light bent as general relativity bends it: each
     * ray is stepped through the hole's pull (the photon orbit equation, a = -1.5 h^2 r / |r|^5), so
     * the far side of the disk shows above and below the hole, and the photon ring hugs its shadow.
     * The disk runs from the innermost stable orbit (3) outward, hotter inward, the side coming
     * toward us brighter and bluer (Doppler beaming), each ring turning at its own Kepler speed.
     */
    private const val BLACK_HOLE = """
vec3 diskLight(float t) {
    return vec3(1.0, 0.55 + 0.35 * clamp(t, 0.0, 1.5), 0.2 + 0.6 * clamp(t * t, 0.0, 1.6));
}

vec4 disk(vec3 q, vec3 dir) {
    float r = length(q.xz);
    float phi = atan(q.z, q.x);
    float omega = 1.6 / pow(r, 1.5);
    float a = phi - uTime * omega;
    float n = fbm(vec3(r * 2.2, cos(a) * 1.4, sin(a) * 1.4) + uSeed);
    float streak = 0.6 + 0.8 * n * n;
    float temp = pow(3.0 / r, 0.75);
    vec3 orbit = normalize(vec3(-q.z, 0.0, q.x));
    float beta = clamp(sqrt(0.5 / max(r - 1.0, 0.3)), 0.0, 0.7);
    float gamma = 1.0 / sqrt(1.0 - beta * beta);
    float doppler = 1.0 / (gamma * (1.0 - beta * dot(orbit, -dir)));
    float edge = smoothstep(2.9, 3.4, r) * smoothstep(16.0, 7.0, r);
    float bright = pow(temp, 3.0) * pow(doppler, 3.0) * edge * streak * (1.0 + 0.25 * uLevel);
    vec3 c = diskLight(temp * doppler) * bright * 3.0;
    float alpha = clamp(edge * (0.55 + 0.4 * n), 0.0, 0.95);
    return vec4(c, alpha);
}

void main() {
    float a = uTime * 0.025 + uSeed;
    float dist = 19.0 + 3.0 * sin(uTime * 0.021 + uSeed * 2.0);
    float y = 1.4 + 1.2 * sin(uTime * 0.017 + uSeed);
    vec3 eye = vec3(dist * cos(a), y, dist * sin(a));
    mat3 cam = lookAt(eye, vec3(0.0), vec3(0.08, 1.0, 0.0));
    vec3 dir = ray(cam, 2.1);

    vec3 pos = eye;
    vec3 vel = dir;
    vec3 h = cross(pos, vel);
    float h2 = dot(h, h);
    vec3 col = vec3(0.0);
    float trans = 1.0;
    bool captured = false;
    for (int i = 0; i < 170; i++) {
        float r = length(pos);
        if (r < 1.0) { captured = true; break; }
        if (r > 45.0 && dot(pos, vel) > 0.0) break;
        float dt = clamp(0.09 * r - 0.04, 0.025, 1.4);
        vec3 acc = -1.5 * h2 * pos / pow(r, 5.0);
        vel += acc * dt;
        vec3 np = pos + vel * dt;
        if (pos.y * np.y < 0.0) {
            vec3 q = mix(pos, np, pos.y / (pos.y - np.y));
            vec4 d = disk(q, normalize(vel));
            col += trans * d.rgb * d.a;
            trans *= 1.0 - d.a;
            if (trans < 0.02) break;
        }
        pos = np;
    }
    if (!captured) {
        vec3 d = normalize(vel);
        col += trans * (stars(d) + milkyWay(d, normalize(vec3(0.3, 0.8, 0.5))));
    }
    frag = present(col);
}
"""

    /**
     * Auroras over a frozen lake under the mountains, at night: curtains of light that fold and
     * drift, green (oxygen, 557.7 nm) low down, fading to red (oxygen, 630 nm) high up, with a violet
     * lower edge (nitrogen), mirrored in the ice.
     */
    private const val AURORA = """
float curtain(vec2 p, float t) {
    float c = 0.0;
    for (int k = 0; k < 3; k++) {
        float fk = float(k);
        float wave = sin(p.x * (0.25 + 0.08 * fk) + t * (0.05 + 0.02 * fk) + fk * 2.1 + uSeed)
                   + 0.5 * sin(p.x * 0.61 - t * 0.07 + fk * 4.0);
        float warp = fbm3(vec3(p.x * 0.35, t * 0.04, fk * 3.3)) * 3.0;
        float zc = -2.5 + fk * 3.2 + wave * 1.4 + warp;
        float d = (p.y - zc) / (0.35 + 0.15 * fk);
        float ribbon = exp(-d * d);
        float rays = 0.45 + 0.55 * noise(vec3(p.x * 9.0 + wave * 3.0, t * 0.6, fk));
        c += ribbon * rays * (0.7 + 0.3 * sin(t * 0.3 + fk * 1.7));
    }
    return c;
}

vec3 auroraSky(vec3 d) {
    vec3 col = vec3(0.0);
    if (d.y <= 0.015) return col;
    for (int k = 0; k < 28; k++) {
        float h = 1.0 + float(k) * 0.09;
        float t = h / d.y;
        if (t > 60.0) break;
        vec2 p = d.xz * t * 0.35 + vec2(uTime * 0.01, 0.0);
        float c = curtain(p, uTime);
        float up = float(k) / 27.0;
        vec3 tint = mix(vec3(0.15, 1.0, 0.45), vec3(0.95, 0.25, 0.35), smoothstep(0.35, 1.0, up));
        tint = mix(vec3(0.65, 0.3, 1.0), tint, smoothstep(0.0, 0.12, up));
        col += c * tint * exp(-up * 1.6) * 0.06 / (1.0 + t * 0.03);
    }
    return col * (0.85 + 0.35 * uLevel);
}

float ridge(float az) {
    return 0.035 + 0.1 * fbm3(vec3(az * 2.2, 0.0, uSeed)) + 0.03 * fbm3(vec3(az * 9.0, 4.0, uSeed));
}

vec3 sky(vec3 d) {
    float up = max(d.y, 0.0);
    vec3 base = mix(vec3(0.012, 0.02, 0.045), vec3(0.002, 0.004, 0.012), sqrt(up));
    return base + stars(d) * 0.8 + milkyWay(d, normalize(vec3(0.6, 0.5, -0.4))) * 0.8 + auroraSky(d);
}

void main() {
    float yaw = uSeed + uTime * 0.012;
    vec3 eye = vec3(0.0, 0.02, 0.0);
    vec3 fwd = vec3(cos(yaw), 0.42 + 0.06 * sin(uTime * 0.03), sin(yaw));
    mat3 cam = lookAt(eye, eye + fwd, vec3(0.0, 1.0, 0.0));
    vec3 d = ray(cam, 1.25);
    float az = atan(d.z, d.x);
    float elev = asin(clamp(d.y, -1.0, 1.0));
    float hill = ridge(az);
    vec3 col;
    if (elev >= 0.0) {
        if (elev < hill) {
            float rim = smoothstep(hill - 0.012, hill, elev);
            col = vec3(0.004, 0.006, 0.01) + vec3(0.05, 0.12, 0.09) * rim * 0.4;
        } else {
            col = sky(d);
        }
    } else {
        // The lake: the sky and the mountains mirrored in ice, a little rough and darker.
        vec3 r = vec3(d.x, -d.y, d.z);
        float ripple = (fbm3(vec3(d.xz / max(-d.y, 0.02) * 0.8, 1.0)) - 0.5) * 0.02;
        r.y += ripple;
        float re = asin(clamp(r.y, -1.0, 1.0));
        vec3 m = re < hill ? vec3(0.003, 0.004, 0.008) : sky(normalize(r));
        float fres = 0.25 + 0.6 * pow(1.0 - abs(d.y), 4.0);
        col = m * fres + vec3(0.004, 0.006, 0.01);
    }
    frag = present(col * 1.6);
}
"""

    /**
     * A barred-less spiral galaxy seen from outside, turning slowly: two logarithmic arms of young
     * blue stars with pink star-forming knots, a yellow core of old stars, and dark dust lanes along
     * the arms' inner edges, stepped through as a thin glowing disk.
     */
    private const val GALAXY = """
float armWave(float r, float phi, float shift) {
    float pitch = 0.32;
    float a = phi - log(max(r, 0.02)) / tan(pitch) + shift;
    return pow(0.5 + 0.5 * cos(2.0 * a), 5.0);
}

void main() {
    float spin = -uTime * 0.012;
    float tilt = 0.75 + 0.35 * sin(uSeed + uTime * 0.01);
    float a = uSeed * 2.0 + uTime * 0.02;
    vec3 eye = vec3(cos(a) * 2.8, 2.8 * sin(tilt), sin(a) * 2.8 * cos(tilt));
    mat3 cam = lookAt(eye, vec3(0.0), vec3(0.0, 1.0, 0.0));
    vec3 d = ray(cam, 1.7);

    vec3 col = stars(d) * 0.7;
    // A few far galaxies as faint smudges behind it
    vec3 g = hash3(floor(d * 9.0));
    if (g.x > 0.93) col += vec3(0.9, 0.85, 0.8) * 0.02 * exp(-length(fract(d * 9.0) - 0.5) * 18.0);

    // Through the disk's slab |y| < 0.12, inside r < 1.4
    float th = 0.12;
    float t0, t1;
    if (abs(d.y) < 1e-4) { t0 = 0.0; t1 = 6.0; }
    else {
        float ta = (th - eye.y) / d.y;
        float tb = (-th - eye.y) / d.y;
        t0 = max(min(ta, tb), 0.0);
        t1 = max(ta, tb);
    }
    vec3 acc = vec3(0.0);
    float trans = 1.0;
    if (t1 > t0) {
        const int N = 56;
        float dt = (t1 - t0) / float(N);
        for (int i = 0; i < N; i++) {
            vec3 p = eye + d * (t0 + (float(i) + 0.5) * dt);
            float r = length(p.xz);
            if (r > 1.45) continue;
            float phi = atan(p.z, p.x) + spin;
            float h = exp(-abs(p.y) / (0.018 + 0.03 * r));
            float disk = exp(-r / 0.32) * h;
            float arm = armWave(r, phi, 0.0);
            float clump = fbm3(vec3(p.xz * 14.0, 1.0));
            float young = disk * arm * (0.4 + 1.2 * clump);
            float bulge = exp(-length(p * vec3(1.0, 1.6, 1.0)) / 0.09);
            float knots = disk * arm * smoothstep(0.72, 0.9, fbm3(vec3(p.xz * 30.0, 5.0)));
            float dust = disk * armWave(r, phi, 0.32) * smoothstep(0.35, 0.7, fbm3(vec3(p.xz * 20.0, 9.0))) * smoothstep(0.05, 0.2, r);
            vec3 e = vec3(0.55, 0.7, 1.0) * young * 2.2 + vec3(1.0, 0.82, 0.55) * (bulge * 6.0 + disk * 0.5) + vec3(1.0, 0.35, 0.6) * knots * 4.0;
            acc += trans * e * dt * 9.0;
            trans *= exp(-dust * dt * 260.0);
            if (trans < 0.01) break;
        }
    }
    col = col * trans + acc * (1.0 + 0.15 * uLevel);
    frag = present(col);
}
"""

    /**
     * Drifting through an emission nebula: hydrogen glowing red, oxygen teal and sulphur gold, lit by
     * the young stars inside it, with cold dark dust in front.
     */
    private const val NEBULA = """
void main() {
    vec3 eye = vec3(sin(uSeed) * 3.0, cos(uSeed * 1.3) * 2.0, uTime * 0.09 + uSeed);
    vec3 look = eye + vec3(sin(uTime * 0.013 + uSeed) * 0.4, sin(uTime * 0.009) * 0.25, 1.0);
    mat3 cam = lookAt(eye, look, vec3(sin(uTime * 0.005) * 0.2, 1.0, 0.0));
    vec3 d = ray(cam, 1.5);

    vec3 lightA = eye + vec3(1.2, 0.4, 5.0);
    vec3 lightB = eye + vec3(-2.0, -0.8, 8.0);
    vec3 acc = vec3(0.0);
    float trans = 1.0;
    float t = 0.3;
    for (int i = 0; i < 44; i++) {
        vec3 p = eye + d * t;
        vec3 q = p * 0.45;
        float warp = fbm3(q * 0.7 + 11.0);
        float gas = fbm(q + warp * 1.6) - 0.42;
        if (gas > 0.0) {
            float oiii = fbm3(q * 1.6 + 4.0);
            float sii = fbm3(q * 2.1 + 8.0);
            float la = 1.0 / (1.0 + dot(p - lightA, p - lightA) * 0.25);
            float lb = 1.0 / (1.0 + dot(p - lightB, p - lightB) * 0.12);
            vec3 c = vec3(0.95, 0.22, 0.28) * (1.0 - oiii) + vec3(0.2, 0.75, 0.85) * oiii * 1.2 + vec3(1.0, 0.75, 0.3) * sii * 0.35;
            float dens = gas * 1.8;
            acc += trans * c * dens * (0.25 + 2.5 * la + 1.6 * lb) * 0.22;
            float dust = smoothstep(0.55, 0.75, fbm3(q * 2.4 + 20.0));
            trans *= exp(-(dens * 0.35 + dust * 1.2) * 0.22);
        }
        if (trans < 0.02) break;
        t += 0.22 + t * 0.03;
    }
    // The stars that light it: bright cores with a soft halo
    vec3 glow = vec3(0.0);
    for (int k = 0; k < 2; k++) {
        vec3 L = k == 0 ? lightA : lightB;
        vec3 to = L - eye;
        float along = dot(to, d);
        float off = length(to - d * along);
        if (along > 0.0) glow += (k == 0 ? vec3(0.8, 0.9, 1.0) : vec3(1.0, 0.9, 0.8)) * (0.004 / (off * off + 0.0004) + 0.25 * exp(-off * 6.0));
    }
    vec3 col = stars(d) * trans + acc * (1.0 + 0.15 * uLevel) + glow * max(trans, 0.25);
    frag = present(col);
}
"""

    /**
     * A pulsar: a neutron star turning, its two beams of radio light sweeping round off its magnetic
     * poles, which sit at an angle to the spin as they do in the sky, with the dipole field's lines
     * looping between the poles. Slowed down: a real one turns from about once a second to hundreds
     * of times, which would only strobe.
     */
    private const val PULSAR = """
vec3 rotY(vec3 v, float a) { float c = cos(a), s = sin(a); return vec3(c * v.x + s * v.z, v.y, -s * v.x + c * v.z); }

void main() {
    float spin = uTime * 2.0 * PI * 0.22;
    vec3 axisTilt = normalize(vec3(0.25, 1.0, 0.0));
    float incl = 0.6;
    vec3 mLocal = vec3(sin(incl), cos(incl), 0.0);
    vec3 m = rotY(mLocal, spin);
    // tip the whole spin axis a little off vertical
    vec3 rax = normalize(cross(vec3(0.0, 1.0, 0.0), axisTilt));
    float ang = acos(dot(vec3(0.0, 1.0, 0.0), axisTilt));
    m = m * cos(ang) + cross(rax, m) * sin(ang) + rax * dot(rax, m) * (1.0 - cos(ang));

    float a = uSeed + uTime * 0.03;
    vec3 eye = vec3(cos(a) * 4.2, 0.8 + 0.6 * sin(uTime * 0.02), sin(a) * 4.2);
    mat3 cam = lookAt(eye, vec3(0.0), vec3(0.0, 1.0, 0.0));
    vec3 d = ray(cam, 1.6);

    vec3 col = stars(d) * 0.8;
    // the nebula its wind blows, a faint torus round it
    float tb = 0.0;
    vec3 acc = vec3(0.0);
    for (int i = 0; i < 48; i++) {
        float t = 1.6 + float(i) * 0.115;
        vec3 p = eye + d * t;
        float r = length(p);
        if (r < 0.09) break;
        float along = dot(p, m);
        float perp = length(p - along * m);
        float w = abs(along) * 0.13 + 0.012;
        float beam = exp(-(perp * perp) / (w * w)) * exp(-abs(along) * 0.45);
        acc += vec3(0.55, 0.75, 1.0) * beam * 0.11 * (1.0 + 0.8 * uLevel);
        // field lines: r = L sin^2(theta) about the magnetic axis
        float c = along / max(r, 1e-3);
        float s2 = max(1.0 - c * c, 1e-3);
        float L = r / s2;
        vec3 e1 = normalize(cross(m, vec3(0.0, 0.0, 1.0) + 0.01));
        vec3 e2 = cross(m, e1);
        float az = atan(dot(p, e2), dot(p, e1));
        float lines = 0.0;
        for (int j = 0; j < 3; j++) {
            float Lj = 0.5 + float(j) * 0.45;
            float dl = (L - Lj) / 0.035;
            lines += exp(-dl * dl);
        }
        float spokes = pow(0.5 + 0.5 * cos(az * 6.0), 30.0);
        acc += vec3(0.6, 0.45, 1.0) * lines * spokes * exp(-r * 0.8) * 0.05;
        float wind = fbm3(p * 1.6 + 3.0) * exp(-abs(dot(p, normalize(axisTilt))) * 3.0) * exp(-r * 0.5);
        acc += vec3(0.25, 0.4, 0.8) * wind * 0.012;
    }
    // the star itself, a small hot sphere with brighter polar caps
    vec3 oc = eye;
    float b = dot(oc, d);
    float cc = dot(oc, oc) - 0.09 * 0.09;
    float disc = b * b - cc;
    if (disc > 0.0) {
        vec3 hp = eye + d * (-b - sqrt(disc));
        vec3 n = normalize(hp);
        float cap = pow(abs(dot(n, m)), 8.0);
        col = vec3(0.7, 0.85, 1.0) * (1.2 + 4.0 * cap);
    } else {
        float off = length(cross(d, -eye));
        col += vec3(0.6, 0.8, 1.0) * 0.004 / (off * off + 0.002);
    }
    frag = present(col + acc);
}
"""

    /**
     * A supernova over one scene: a red supergiant churning and swelling, its core collapsing, the
     * light rising and falling over a few seconds, the shock shell racing out and cooling into
     * glowing filaments, with the neutron star left at the centre.
     */
    private const val SUPERNOVA = """
void main() {
    float P = uPhase;
    float a = uSeed + uTime * 0.02;
    vec3 eye = vec3(cos(a) * 7.0, 1.2 + sin(uTime * 0.015), sin(a) * 7.0);
    mat3 cam = lookAt(eye, vec3(0.0), vec3(0.0, 1.0, 0.0));
    vec3 d = ray(cam, 1.6);
    vec3 col = stars(d) * 0.8;

    float collapse = smoothstep(0.36, 0.42, P);
    float starR = mix(1.0 + 0.04 * sin(uTime * 0.9), 0.12, collapse) * (1.0 + 0.06 * smoothstep(0.2, 0.36, P));
    float flash = smoothstep(0.4, 0.45, P) * (1.0 - smoothstep(0.47, 0.62, P));
    float shellT = smoothstep(0.42, 1.0, P);
    float shellR = 0.25 + 3.4 * (1.0 - pow(1.0 - shellT, 2.2));

    // The star
    float b = dot(eye, d);
    float c = dot(eye, eye) - starR * starR;
    float disc = b * b - c;
    if (disc > 0.0 && P < 0.46) {
        vec3 hp = eye + d * (-b - sqrt(disc));
        vec3 n = normalize(hp);
        float mu = max(dot(n, -d), 0.0);
        float cells = fbm(n * 5.0 + vec3(0.0, uTime * 0.05, 0.0));
        vec3 red = vec3(1.0, 0.38, 0.12) * (0.5 + 0.9 * cells) * (0.4 + 0.6 * mu);
        vec3 hot = vec3(0.75, 0.85, 1.0) * 6.0;
        col = mix(red * 1.5, hot, collapse);
    } else {
        float off = length(cross(d, -eye));
        col += mix(vec3(1.0, 0.45, 0.2), vec3(0.8, 0.9, 1.0), collapse) * 0.06 / (off * off + 0.08) * (1.0 - shellT * 0.7);
    }

    // The shell, stepped from front to back of its outer sphere
    if (shellT > 0.0) {
        float R = shellR * 1.12;
        float cc = dot(eye, eye) - R * R;
        float dd = b * b - cc;
        if (dd > 0.0) {
            float s = sqrt(dd);
            float t0 = max(-b - s, 0.0);
            float t1 = -b + s;
            const int N = 40;
            float dt = (t1 - t0) / float(N);
            vec3 acc = vec3(0.0);
            for (int i = 0; i < N; i++) {
                vec3 p = eye + d * (t0 + (float(i) + 0.5) * dt);
                float r = length(p);
                float th = 0.12 * shellR + 0.05;
                float shell = exp(-pow((r - shellR) / th, 2.0));
                float fil = fbm(normalize(p) * 6.0 + shellR * 0.3);
                float dens = shell * smoothstep(0.38, 0.7, fil);
                vec3 hotc = vec3(0.7, 0.85, 1.0);
                vec3 coolc = mix(vec3(1.0, 0.3, 0.25), vec3(0.3, 0.85, 0.8), smoothstep(0.5, 0.7, fbm3(p * 2.0)));
                acc += mix(hotc, coolc, shellT) * dens * dt * (2.5 - 1.6 * shellT);
            }
            col += acc * (1.0 + 0.2 * uLevel);
        }
        // the neutron star left behind
        float off = length(cross(d, -eye));
        col += vec3(0.7, 0.85, 1.0) * 0.0015 / (off * off + 0.0006) * shellT;
    }
    col += vec3(1.0, 0.95, 0.9) * flash * 1.6;
    frag = present(col);
}
"""

    /**
     * A star close up: its surface boiling in convection cells, darker toward the edge as the
     * gas there is cooler, spots now and then, the corona's glow, and prominences of glowing
     * hydrogen arching off the limb. Each visit picks the kind: a red dwarf, a Sun or a blue giant.
     */
    private const val STAR = """
void main() {
    float kind = fract(uSeed * 0.731);
    vec3 tint = kind < 0.3 ? vec3(1.0, 0.45, 0.2) : (kind < 0.75 ? vec3(1.0, 0.78, 0.45) : vec3(0.65, 0.8, 1.0));
    float a = uSeed + uTime * 0.015;
    vec3 eye = vec3(cos(a) * 2.6, 0.5 * sin(uTime * 0.01 + uSeed), sin(a) * 2.6);
    vec3 target = vec3(0.0) + cross(normalize(eye), vec3(0.0, 1.0, 0.0)) * 0.75;
    mat3 cam = lookAt(eye, target, vec3(0.0, 1.0, 0.0));
    vec3 d = ray(cam, 1.4);

    float b = dot(eye, d);
    float c = dot(eye, eye) - 1.0;
    float disc = b * b - c;
    vec3 col = stars(d) * 0.6;
    float closest = length(cross(d, -eye));
    if (disc > 0.0 && -b > 0.0) {
        vec3 hp = eye + d * (-b - sqrt(disc));
        vec3 n = hp;
        float rot = uTime * 0.01;
        vec3 q = vec3(cos(rot) * n.x - sin(rot) * n.z, n.y, sin(rot) * n.x + cos(rot) * n.z);
        float gran = 1.0 - abs(noise(q * 38.0 + vec3(0.0, uTime * 0.08, 0.0)) * 2.0 - 1.0);
        float super_ = fbm3(q * 6.0 + uTime * 0.01);
        float spots = smoothstep(0.66, 0.74, fbm3(q * 3.0 + uSeed));
        float mu = max(dot(normalize(n), -d), 0.0);
        float limb = 1.0 - 0.6 * (1.0 - mu) - 0.15 * (1.0 - mu * mu);
        float lum = (0.7 + 0.35 * gran + 0.2 * super_) * limb * (1.0 - 0.75 * spots);
        col = tint * lum * 2.4;
    } else {
        float h = closest - 1.0;
        float corona = exp(-max(h, 0.0) * 6.0) * (0.6 + 0.4 * fbm3(vec3(atan(d.y, d.x) * 3.0, h * 2.0, uTime * 0.02)));
        col += tint * corona * 0.9;
        // prominences: glowing hydrogen threads looping just above the limb
        vec3 acc = vec3(0.0);
        for (int i = 0; i < 26; i++) {
            float t = -b + (float(i) - 13.0) * 0.03;
            vec3 p = eye + d * t;
            float r = length(p);
            if (r < 1.0 || r > 1.32) continue;
            float f = fbm(p * 4.5 + vec3(0.0, uTime * 0.03, uSeed));
            float thread = smoothstep(0.6, 0.66, f) * (1.0 - smoothstep(0.66, 0.74, f));
            acc += vec3(1.0, 0.3, 0.35) * thread * exp(-(r - 1.0) * 9.0) * 0.35;
        }
        col += acc * (1.0 + 0.2 * uLevel);
    }
    frag = present(col);
}
"""
}

/**
 * Deep Space on screen, the song driving it as it drives Waves; the right stick or a swipe moves on
 * to the next scene.
 */
@androidx.compose.runtime.Composable
internal fun XmbDeepSpaceVisualizer(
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
                XmbDeepSpacePresets.flick()
            } else if (held && v < 66f) {
                held = false
            }
        }
        XmbVisualizerStick.handler = h
        onDispose { if (XmbVisualizerStick.handler === h) XmbVisualizerStick.handler = null }
    }
    androidx.compose.ui.viewinterop.AndroidView(
        factory = { ctx -> XmbDeepSpaceView(ctx) { drive.next(current.value, position.value(), on.value()) } },
        modifier = modifier,
    )
}

/**
 * The scene's name for a few seconds as it comes in, and with it whose photograph or data it is,
 * as their licences ask.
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
