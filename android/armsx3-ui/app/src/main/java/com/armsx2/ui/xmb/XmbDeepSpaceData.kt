package com.armsx2.ui.xmb

import android.content.Context
import android.opengl.GLES30
import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Deep Space's scenes built on real data, from files in the APK's assets/deepspace (made by
 * android/tools/deepspace_assets.py, which says where each comes from and under what licence):
 *
 * - planets/<name>.webp: the planets' surfaces, as maps (Solar System Scope, CC BY 4.0);
 * - photos/photos.json + photos/<id>.webp: Hubble and Webb photographs (ESA/Hubble, ESA/Webb,
 *   CC BY 4.0);
 * - stars.bin: the stars of the HYG catalogue (CC BY-SA 4.0) within reach, where they really are;
 * - galaxies.bin: galaxies the Sloan Digital Sky Survey measured, where they really are;
 * - cmb.webp: the cosmic microwave background as Planck saw it (ESA and the Planck Collaboration,
 *   CC BY 4.0).
 *
 * A scene whose files are missing is left out, so the visualizer runs on its shader scenes alone.
 */
internal object XmbDeepSpaceData {
    private const val DIR = "deepspace"

    fun scenes(context: Context): List<XmbDeepSpaceView.Scene> {
        val have = { path: String -> runCatching { context.assets.open("$DIR/$path").close(); true }.getOrDefault(false) }
        val list = ArrayList<XmbDeepSpaceView.Scene>()
        if (have("planets/earth.webp")) list += planetScene()
        if (have("planets/sun.webp") && have("planets/neptune.webp")) list += solarSystemScene()
        val photos = runCatching { context.assets.open("$DIR/photos/photos.json").use { String(it.readBytes()) } }.getOrNull()
        if (photos != null) list += photoScene(photos)
        if (have("stars.bin")) list += XmbDeepSpaceView.Scene("The Stars Around Us", "Star positions: HYG database (CC BY-SA 4.0)", "", 0.6f, custom = { StarFlight() })
        if (have("galaxies.bin") && have("cmb.webp")) {
            list += XmbDeepSpaceView.Scene(
                "The Observable Universe",
                "Galaxies: Sloan Digital Sky Survey. Microwave sky: ESA and the Planck Collaboration (CC BY 4.0)",
                "", 0.6f, custom = { Universe() },
            )
        }
        return list
    }

    // ---- Planets: one each visit, lit by the Sun, turning ----

    private class Planet(
        val name: String,
        val file: String,
        val atmo: FloatArray?,
        val night: String? = null,
        val clouds: String? = null,
        val ring: String? = null,
        val emissive: Boolean = false,
        val tilt: Float = 0f,
    )

    private val PLANETS = listOf(
        Planet("Mercury", "mercury.webp", null, tilt = 0.0f),
        Planet("Venus", "venus.webp", floatArrayOf(1.0f, 0.85f, 0.55f), tilt = 0.05f),
        Planet("Earth", "earth.webp", floatArrayOf(0.35f, 0.6f, 1.0f), night = "earth_night.webp", clouds = "earth_clouds.webp", tilt = 0.41f),
        Planet("The Moon", "moon.webp", null, tilt = 0.03f),
        Planet("Mars", "mars.webp", floatArrayOf(1.0f, 0.6f, 0.4f), tilt = 0.44f),
        Planet("Jupiter", "jupiter.webp", floatArrayOf(0.9f, 0.8f, 0.65f), tilt = 0.05f),
        Planet("Saturn", "saturn.webp", floatArrayOf(0.95f, 0.85f, 0.6f), ring = "saturn_ring.webp", tilt = 0.47f),
        Planet("Uranus", "uranus.webp", floatArrayOf(0.6f, 0.9f, 0.95f), tilt = 1.71f),
        Planet("Neptune", "neptune.webp", floatArrayOf(0.4f, 0.55f, 1.0f), tilt = 0.49f),
        Planet("The Sun", "sun.webp", null, emissive = true, tilt = 0.13f),
    )
    private var lastPlanet = -1

    private fun planetScene() = XmbDeepSpaceView.Scene(
        "Planets", "Surface maps: Solar System Scope (CC BY 4.0), from NASA mission data", PLANET, 0.55f,
        setup = {
            val choices = PLANETS.indices.filter { i -> i != lastPlanet && readAsset("$DIR/planets/${PLANETS[i].file}") != null }
            val i = choices.randomOrNull() ?: 0
            lastPlanet = i
            val p = PLANETS[i]
            textures["uMap"] = loadTexture("$DIR/planets/${p.file}", true)
            p.night?.let { textures["uNight"] = loadTexture("$DIR/planets/$it", true) }
            p.clouds?.let { textures["uClouds"] = loadTexture("$DIR/planets/$it", true) }
            p.ring?.let { textures["uRing"] = loadTexture("$DIR/planets/$it", false) }
            floats["uHasNight"] = if (p.night != null && textures["uNight"] != 0) 1f else 0f
            floats["uHasClouds"] = if (p.clouds != null && textures["uClouds"] != 0) 1f else 0f
            floats["uHasRing"] = if (p.ring != null && textures["uRing"] != 0) 1f else 0f
            floats["uEmissive"] = if (p.emissive) 1f else 0f
            floats["uTilt"] = p.tilt
            vec4s["uAtmo"] = p.atmo?.let { floatArrayOf(it[0], it[1], it[2], 1f) } ?: floatArrayOf(0f, 0f, 0f, 0f)
            captionName = p.name
        },
    )

    private const val PLANET = """
uniform sampler2D uMap;
uniform sampler2D uNight;
uniform sampler2D uClouds;
uniform sampler2D uRing;
uniform float uHasNight;
uniform float uHasClouds;
uniform float uHasRing;
uniform float uEmissive;
uniform float uTilt;
uniform vec4 uAtmo;

vec3 lin(vec3 c) { return pow(c, vec3(2.2)); }

vec2 sphereUv(vec3 n, float spin) {
    float lon = atan(n.z, n.x) + spin;
    float lat = asin(clamp(n.y, -1.0, 1.0));
    return vec2(lon / (2.0 * PI) + 0.5, 0.5 - lat / PI);
}

// The planet's frame: its axis tipped by uTilt toward the camera's right
vec3 toBody(vec3 v) {
    float c = cos(uTilt), s = sin(uTilt);
    return vec3(c * v.x + s * v.y, -s * v.x + c * v.y, v.z);
}

void main() {
    float a = uSeed + uTime * 0.03;
    float dist = uHasRing > 0.5 ? 5.6 : 3.3;
    vec3 eye = vec3(cos(a) * dist, 0.35 * dist * sin(uTime * 0.02 + uSeed), sin(a) * dist);
    mat3 cam = lookAt(eye, vec3(0.0), vec3(0.0, 1.0, 0.0));
    vec3 d = ray(cam, 1.6);
    vec3 sun = normalize(vec3(cos(uSeed * 3.0), 0.25, sin(uSeed * 3.0)));
    if (uEmissive > 0.5) sun = -normalize(eye);
    float spin = uTime * 0.05;

    vec3 col = stars(d) * 0.7;
    float b = dot(eye, d);
    float c = dot(eye, eye) - 1.0;
    float disc = b * b - c;
    float tPlanet = 1e9;
    if (disc > 0.0 && -b > 0.0) {
        tPlanet = -b - sqrt(disc);
        vec3 n = normalize(eye + d * tPlanet);
        vec3 bn = toBody(n);
        vec2 uv = sphereUv(bn, spin);
        vec3 albedo = lin(texture(uMap, uv).rgb);
        float mu = max(dot(n, -d), 0.0);
        if (uEmissive > 0.5) {
            float limb = 1.0 - 0.6 * (1.0 - mu);
            col = albedo * limb * 3.0;
        } else {
            float lit = dot(n, sun);
            float diff = max(lit, 0.0);
            vec3 surf = albedo * diff * 1.6;
            if (uHasClouds > 0.5) {
                float cl = texture(uClouds, sphereUv(bn, spin * 1.08)).r;
                surf = mix(surf, vec3(diff * 1.5), cl * 0.85);
            }
            if (uHasNight > 0.5) {
                vec3 city = lin(texture(uNight, uv).rgb);
                surf += city * smoothstep(0.1, -0.15, lit) * 1.2;
            }
            if (uAtmo.w > 0.0) {
                float rim = pow(1.0 - mu, 3.0);
                surf += uAtmo.rgb * rim * smoothstep(-0.25, 0.4, lit) * 0.8;
            }
            col = surf;
        }
    } else if (uAtmo.w > 0.0 && uEmissive < 0.5) {
        float off = length(cross(d, -eye)) - 1.0;
        float glow = exp(-max(off, 0.0) * 30.0);
        vec3 side = normalize(cross(cross(eye, d), d));
        col += uAtmo.rgb * glow * smoothstep(-0.3, 0.6, dot(side, sun)) * 0.5;
    } else if (uEmissive > 0.5) {
        float off = length(cross(d, -eye)) - 1.0;
        col += vec3(1.0, 0.8, 0.5) * exp(-max(off, 0.0) * 5.0) * 0.8;
    }

    // Saturn's rings, in the planet's equator, shadowed by it
    if (uHasRing > 0.5) {
        vec3 axis = normalize(vec3(sin(uTilt), cos(uTilt), 0.0));
        float dn = dot(d, axis);
        if (abs(dn) > 1e-4) {
            float tr = -dot(eye, axis) / dn;
            if (tr > 0.0) {
                vec3 q = eye + d * tr;
                float r = length(q);
                if (r > 1.24 && r < 2.27) {
                    vec4 ring = texture(uRing, vec2((r - 1.24) / 1.03, 0.5));
                    vec3 rc = lin(vec3(0.92, 0.84, 0.7)) * ring.r * 1.4;
                    float sb = dot(q, sun);
                    float sh = (sb < 0.0 && length(q - sun * sb) < 1.0) ? 0.15 : 1.0;
                    float alpha = ring.a * 0.9;
                    if (tr < tPlanet) col = mix(col, rc * sh, alpha);
                }
            }
        }
    }
    frag = present(col * (1.0 + 0.1 * uLevel));
}
"""

    // ---- The solar system: where the planets are today, from their orbital elements ----

    /**
     * The planets' orbits as JPL gives them for 1800-2050 (Standish, "Keplerian Elements for
     * Approximate Positions of the Major Planets"): a, e, I, L, long. perihelion, long. node at J2000,
     * then their rates per century.
     */
    private val ELEMENTS = arrayOf(
        doubleArrayOf(0.38709927, 0.20563593, 7.00497902, 252.25032350, 77.45779628, 48.33076593, 0.00000037, 0.00001906, -0.00594749, 149472.67411175, 0.16047689, -0.12534081),
        doubleArrayOf(0.72333566, 0.00677672, 3.39467605, 181.97909950, 131.60246718, 76.67984255, 0.00000390, -0.00004107, -0.00078890, 58517.81538729, 0.00268329, -0.27769418),
        doubleArrayOf(1.00000261, 0.01671123, -0.00001531, 100.46457166, 102.93768193, 0.0, 0.00000562, -0.00004392, -0.01294668, 35999.37244981, 0.32327364, 0.0),
        doubleArrayOf(1.52371034, 0.09339410, 1.84969142, -4.55343205, -23.94362959, 49.55953891, 0.00001847, 0.00007882, -0.00813131, 19140.30268499, 0.44441088, -0.29257343),
        doubleArrayOf(5.20288700, 0.04838624, 1.30439695, 34.39644051, 14.72847983, 100.47390909, -0.00011607, -0.00013253, -0.00183714, 3034.74612775, 0.21252668, 0.20469106),
        doubleArrayOf(9.53667594, 0.05386179, 2.48599187, 49.95424423, 92.59887831, 113.66242448, -0.00125060, -0.00050991, 0.00193609, 1222.49362201, -0.41897216, -0.28867794),
        doubleArrayOf(19.18916464, 0.04725744, 0.77263783, 313.23810451, 170.95427630, 74.01692503, -0.00196176, -0.00004397, -0.00242939, 428.48202785, 0.40805281, 0.04240589),
        doubleArrayOf(30.06992276, 0.00859048, 1.77004347, -55.12002969, 44.96476227, 131.78422574, 0.00026291, 0.00005105, 0.00035372, 218.45945325, -0.32241464, -0.00508664),
    )
    private val SOLAR_FILES = listOf("mercury", "venus", "earth", "mars", "jupiter", "saturn", "uranus", "neptune")
    private val SOLAR_SIZE = floatArrayOf(0.07f, 0.11f, 0.12f, 0.09f, 0.3f, 0.26f, 0.18f, 0.18f)

    /** Heliocentric ecliptic position in AU (x, y in the ecliptic, z north) of planet [i] at Julian day [jd]. */
    fun planetPosition(i: Int, jd: Double): DoubleArray {
        val k = ELEMENTS[i]
        val t = (jd - 2451545.0) / 36525.0
        val a = k[0] + k[6] * t
        val e = k[1] + k[7] * t
        val inc = Math.toRadians(k[2] + k[8] * t)
        val l = k[3] + k[9] * t
        val peri = k[4] + k[10] * t
        val node = k[5] + k[11] * t
        val w = Math.toRadians(peri - node)
        var m = Math.toRadians(((l - peri) % 360.0 + 540.0) % 360.0 - 180.0)
        var ea = m + e * sin(m)
        repeat(8) { ea -= (ea - e * sin(ea) - m) / (1 - e * cos(ea)) }
        val xp = a * (cos(ea) - e)
        val yp = a * sqrt(1 - e * e) * sin(ea)
        val o = Math.toRadians(node)
        val x = (cos(w) * cos(o) - sin(w) * sin(o) * cos(inc)) * xp + (-sin(w) * cos(o) - cos(w) * sin(o) * cos(inc)) * yp
        val y = (cos(w) * sin(o) + sin(w) * cos(o) * cos(inc)) * xp + (-sin(w) * sin(o) + cos(w) * cos(o) * cos(inc)) * yp
        val z = (sin(w) * sin(inc)) * xp + (cos(w) * sin(inc)) * yp
        return doubleArrayOf(x, y, z)
    }

    private fun solarSystemScene() = XmbDeepSpaceView.Scene(
        "The Solar System Today", "Orbits: NASA JPL. Surface maps: Solar System Scope (CC BY 4.0)", SOLAR, 0.55f,
        setup = {
            textures["uSun"] = loadTexture("$DIR/planets/sun.webp", true)
            SOLAR_FILES.forEachIndexed { i, f -> textures["uP$i"] = loadTexture("$DIR/planets/$f.webp", true) }
            textures["uRing"] = loadTexture("$DIR/planets/saturn_ring.webp", false)
            // Where they are now; the scene then runs their year on, a month in a second.
            val jd = System.currentTimeMillis() / 86400000.0 + 2440587.5
            val pos = FloatArray(8 * 4)
            val orbit = FloatArray(8 * 4)
            for (i in 0 until 8) {
                val p = planetPosition(i, jd)
                val r = sqrt(p[0] * p[0] + p[1] * p[1])
                val shown = solarScale(r)
                // The ecliptic as the scene's ground plane: x, z across it, y up
                pos[i * 4] = (p[0] / r * shown).toFloat()
                pos[i * 4 + 1] = (p[2] / r * shown).toFloat()
                pos[i * 4 + 2] = (p[1] / r * shown).toFloat()
                pos[i * 4 + 3] = SOLAR_SIZE[i]
                val k = ELEMENTS[i]
                orbit[i * 4] = solarScale(k[0]).toFloat()
                orbit[i * 4 + 1] = (2 * PI / (36525.0 * 360.0 / k[9])).toFloat() // radians a day
                orbit[i * 4 + 2] = atan2(pos[i * 4 + 2], pos[i * 4]).toFloat()
                orbit[i * 4 + 3] = 0f
            }
            vec4s["uPlanet[0]"] = pos
            vec4s["uOrbit[0]"] = orbit
        },
    )

    /** Distances squeezed so Mercury and Neptune both fit: as the square root of the AU. */
    private fun solarScale(au: Double) = 2.2 * sqrt(au)

    private const val SOLAR = """
uniform sampler2D uSun;
uniform sampler2D uP0;
uniform sampler2D uP1;
uniform sampler2D uP2;
uniform sampler2D uP3;
uniform sampler2D uP4;
uniform sampler2D uP5;
uniform sampler2D uP6;
uniform sampler2D uP7;
uniform sampler2D uRing;
uniform vec4 uPlanet[8];
uniform vec4 uOrbit[8];

vec3 lin(vec3 c) { return pow(c, vec3(2.2)); }

vec3 planetTex(int i, vec2 uv) {
    if (i == 0) return texture(uP0, uv).rgb;
    if (i == 1) return texture(uP1, uv).rgb;
    if (i == 2) return texture(uP2, uv).rgb;
    if (i == 3) return texture(uP3, uv).rgb;
    if (i == 4) return texture(uP4, uv).rgb;
    if (i == 5) return texture(uP5, uv).rgb;
    if (i == 6) return texture(uP6, uv).rgb;
    return texture(uP7, uv).rgb;
}

vec2 sphereUv(vec3 n, float spin) {
    return vec2(atan(n.z, n.x) / (2.0 * PI) + 0.5 + spin, 0.5 - asin(clamp(n.y, -1.0, 1.0)) / PI);
}

// Planet i's centre: its orbit radius, at its angle today plus its motion since (30 days a second)
vec3 planetAt(int i) {
    float days = uTime * 30.0;
    float ang = uOrbit[i].z + uOrbit[i].y * days;
    vec3 p = vec3(cos(ang), 0.0, sin(ang)) * uOrbit[i].x;
    p.y = uPlanet[i].y;
    return p;
}

float hitSphere(vec3 o, vec3 d, vec3 c, float r) {
    vec3 oc = o - c;
    float b = dot(oc, d);
    float h = b * b - dot(oc, oc) + r * r;
    if (h < 0.0) return -1.0;
    return -b - sqrt(h);
}

void main() {
    float a = uSeed + uTime * 0.02;
    float dist = 15.0 - 3.0 * sin(uTime * 0.015);
    vec3 eye = vec3(cos(a) * dist, dist * (0.38 + 0.12 * sin(uTime * 0.01 + uSeed)), sin(a) * dist);
    mat3 cam = lookAt(eye, vec3(0.0), vec3(0.0, 1.0, 0.0));
    vec3 d = ray(cam, 1.7);
    vec3 col = stars(d) * 0.7;

    float best = 1e9;
    int hit = -2;
    float ts = hitSphere(eye, d, vec3(0.0), 0.55);
    if (ts > 0.0) { best = ts; hit = -1; }
    for (int i = 0; i < 8; i++) {
        float t = hitSphere(eye, d, planetAt(i), uPlanet[i].w);
        if (t > 0.0 && t < best) { best = t; hit = i; }
    }
    // the orbits, faint circles on the ecliptic
    if (abs(d.y) > 1e-4) {
        float tp = -eye.y / d.y;
        if (tp > 0.0 && tp < best) {
            float r = length((eye + d * tp).xz);
            for (int i = 0; i < 8; i++) {
                float dl = (r - uOrbit[i].x) / (0.012 + 0.002 * tp);
                col += vec3(0.35, 0.45, 0.7) * exp(-dl * dl) * 0.09;
            }
            // Saturn's rings
            vec3 sp = planetAt(5);
            float rr = length((eye + d * tp) - sp) / uPlanet[5].w;
            if (rr > 1.24 && rr < 2.27) {
                vec4 ring = texture(uRing, vec2((rr - 1.24) / 1.03, 0.5));
                col = mix(col, lin(vec3(0.9, 0.82, 0.68)) * ring.r * 1.2, ring.a * 0.8);
            }
        }
    }
    if (hit == -1) {
        vec3 n = normalize(eye + d * best);
        float mu = max(dot(n, -d), 0.0);
        col = lin(texture(uSun, sphereUv(n, uTime * 0.005)).rgb) * (1.0 - 0.5 * (1.0 - mu)) * 3.5;
    } else if (hit >= 0) {
        vec3 c = planetAt(hit);
        vec3 n = normalize(eye + d * best - c);
        float diff = max(dot(n, normalize(-c)), 0.0);
        col = lin(planetTex(hit, sphereUv(n, uTime * 0.02))) * (0.04 + diff * 1.7);
    }
    float off = length(cross(d, -eye));
    if (hit != -1) col += vec3(1.0, 0.8, 0.5) * 0.04 / (max(off - 0.55, 0.0) * max(off - 0.55, 0.0) * 4.0 + 0.05);
    frag = present(col);
}
"""

    // ---- Hubble and Webb photographs, slowly panned and zoomed ----

    private class Photo(val file: String, val title: String, val credit: String)
    private var lastPhoto = -1

    private fun photoScene(json: String): XmbDeepSpaceView.Scene {
        val photos = runCatching {
            val a = org.json.JSONArray(json)
            (0 until a.length()).map { a.getJSONObject(it).let { o -> Photo(o.getString("file"), o.getString("title"), o.getString("credit")) } }
        }.getOrDefault(emptyList())
        return XmbDeepSpaceView.Scene(
            "Through the Telescope", "", PHOTO, 1f,
            setup = {
                val i = if (photos.isEmpty()) -1 else photos.indices.filter { it != lastPhoto }.randomOrNull() ?: 0
                if (i >= 0) {
                lastPhoto = i
                val p = photos[i]
                val bytes = readAsset("$DIR/photos/${p.file}")
                val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                if (bytes != null) android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                textures["uPhoto"] = loadTexture("$DIR/photos/${p.file}", false)
                floats["uImgAspect"] = if (opts.outHeight > 0) opts.outWidth.toFloat() / opts.outHeight else 1.5f
                floats["uPanX"] = (Math.random().toFloat() - 0.5f)
                floats["uPanY"] = (Math.random().toFloat() - 0.5f)
                captionName = p.title
                captionCredit = p.credit
                }
            },
        )
    }

    private const val PHOTO = """
uniform sampler2D uPhoto;
uniform float uImgAspect;
uniform float uPanX;
uniform float uPanY;

void main() {
    float sa = uRes.x / uRes.y;
    vec2 uv = vUv - 0.5;
    // fill the screen, then zoom in a little over the scene and drift toward one side
    if (sa > uImgAspect) uv.y *= uImgAspect / sa; else uv.x *= sa / uImgAspect;
    float e = smoothstep(0.0, 1.0, uPhase);
    float z = mix(1.0, 0.8, e);
    uv *= z;
    uv += vec2(uPanX, uPanY) * (1.0 - z) * 0.9;
    uv += 0.5;
    uv.y = 1.0 - uv.y;
    vec3 c = texture(uPhoto, uv).rgb;
    frag = vec4(c * (1.0 + 0.06 * uLevel), 1.0);
}
"""

    // ---- Points: the stars around us and the galaxies ----

    private const val POINT_VS = """#version 300 es
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec2 aInfo;
uniform mat4 uViewProj;
uniform vec3 uEye;
uniform float uUnit;
uniform float uPx;
uniform float uMode;
uniform float uFade;
out vec3 vCol;
out float vBright;

vec3 bvColour(float bv) {
    float t = clamp((bv + 0.4) / 2.4, 0.0, 1.0);
    vec3 hot = vec3(0.62, 0.74, 1.0);
    vec3 sun = vec3(1.0, 0.94, 0.86);
    vec3 cool = vec3(1.0, 0.58, 0.32);
    return t < 0.3 ? mix(hot, sun, t / 0.3) : mix(sun, cool, (t - 0.3) / 0.7);
}

void main() {
    vec3 p = aPos * uUnit;
    gl_Position = uViewProj * vec4(p, 1.0);
    if (uMode < 0.5) {
        // a star: its absolute magnitude seen from the camera
        float d = max(length(p - uEye), 0.02);
        float absMag = aInfo.x / 10.0 - 10.0;
        float m = absMag + 5.0 * log(d / 10.0) / log(10.0);
        float flux = pow(10.0, -0.4 * (m - 1.5));
        vBright = clamp(flux, 0.0, 6.0) * uFade;
        gl_PointSize = clamp(1.2 + sqrt(flux) * 2.6, 1.0, 22.0) * uPx;
        vCol = bvColour(aInfo.y / 255.0 * 2.4 - 0.4);
        if (vBright < 0.004) gl_PointSize = 0.0;
    } else {
        // a galaxy: all alike, fainter with distance
        float d = max(length(p - uEye), 1.0);
        vBright = clamp(60.0 / d, 0.05, 1.0) * uFade * 0.55;
        gl_PointSize = clamp(240.0 / d, 1.0, 8.0) * uPx;
        float h = fract(sin(float(gl_VertexID) * 12.9898) * 43758.5453);
        vCol = mix(vec3(1.0, 0.85, 0.65), vec3(0.7, 0.8, 1.0), h);
    }
}
"""

    private const val POINT_FS = """#version 300 es
precision mediump float;
in vec3 vCol;
in float vBright;
out vec4 frag;
void main() {
    vec2 q = gl_PointCoord * 2.0 - 1.0;
    float r2 = dot(q, q);
    float a = exp(-r2 * 4.0) + 0.25 * exp(-r2 * 0.8);
    frag = vec4(vCol * vBright * a, 1.0);
}
"""

    /** A set of points from a .bin: "DSPT", count, then per point int16 x, y, z and two bytes. */
    private class Points(bytes: ByteArray) {
        val count: Int
        val vbo: Int
        val vao: Int

        init {
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            require(bb.int == 0x54505344) { "not a point file" }
            count = bb.int
            val data = ByteBuffer.allocateDirect(count * 8).order(ByteOrder.nativeOrder())
            data.put(bytes, 8, count * 8).flip()
            val ids = IntArray(1)
            GLES30.glGenVertexArrays(1, ids, 0)
            vao = ids[0]
            GLES30.glBindVertexArray(vao)
            GLES30.glGenBuffers(1, ids, 0)
            vbo = ids[0]
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, count * 8, data, GLES30.GL_STATIC_DRAW)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 3, GLES30.GL_SHORT, false, 8, 0)
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(1, 2, GLES30.GL_UNSIGNED_BYTE, false, 8, 6)
            GLES30.glBindVertexArray(0)
        }

        fun release() {
            GLES30.glDeleteBuffers(1, intArrayOf(vbo), 0)
            GLES30.glDeleteVertexArrays(1, intArrayOf(vao), 0)
        }
    }

    private fun drawPoints(th: XmbDeepSpaceView.RenderThread, prog: Int, pts: Points, viewProj: FloatArray, eye: FloatArray, unit: Float, px: Float, mode: Float, fade: Float) {
        GLES30.glUseProgram(prog)
        GLES30.glUniformMatrix4fv(th.u(prog, "uViewProj"), 1, false, viewProj, 0)
        GLES30.glUniform3f(th.u(prog, "uEye"), eye[0], eye[1], eye[2])
        GLES30.glUniform1f(th.u(prog, "uUnit"), unit)
        GLES30.glUniform1f(th.u(prog, "uPx"), px)
        GLES30.glUniform1f(th.u(prog, "uMode"), mode)
        GLES30.glUniform1f(th.u(prog, "uFade"), fade)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE)
        GLES30.glBindVertexArray(pts.vao)
        GLES30.glDrawArrays(GLES30.GL_POINTS, 0, pts.count)
        GLES30.glBindVertexArray(0)
    }

    /**
     * A flight out from the Sun through the stars around it, every one where the catalogue puts it
     * and as bright and as coloured as it is: the constellations come apart as we leave.
     */
    private class StarFlight : XmbDeepSpaceView.Custom {
        private var prog = 0
        private var pts: Points? = null
        private var dir = floatArrayOf(0f, 0f, 1f)
        private val view = FloatArray(16)
        private val proj = FloatArray(16)
        private val vp = FloatArray(16)

        override fun draw(th: XmbDeepSpaceView.RenderThread, w: Int, h: Int, time: Float, phase: Float, level: Float, seed: Float) {
            if (prog == 0) {
                prog = th.link(POINT_VS, POINT_FS)
                pts = th.readAsset("$DIR/stars.bin")?.let { Points(it) }
                val a = seed * 0.37f
                dir = floatArrayOf(cos(a) * 0.8f, sin(seed * 0.11f) * 0.4f, sin(a) * 0.8f)
            }
            val p = pts ?: return
            // Out to 60 parsecs over the scene, easing in and out
            val s = phase * phase * (3f - 2f * phase)
            val eye = floatArrayOf(dir[0] * 60f * s, dir[1] * 60f * s, dir[2] * 60f * s)
            val yaw = time * 0.02f
            val look = floatArrayOf(eye[0] + dir[0] + sin(yaw) * 0.3f, eye[1] + dir[1], eye[2] + dir[2] + cos(yaw) * 0.3f)
            Matrix.setLookAtM(view, 0, eye[0], eye[1], eye[2], look[0], look[1], look[2], 0f, 1f, 0f)
            val aspect = w.toFloat() / h
            Matrix.perspectiveM(proj, 0, xmbFovy(62f, aspect), aspect, 0.01f, 5000f)
            Matrix.multiplyMM(vp, 0, proj, 0, view, 0)
            drawPoints(th, prog, p, vp, eye, 0.05f, h / 540f, 0f, 1f + 0.1f * level)
        }

        override fun release() {
            pts?.release()
            if (prog != 0) GLES30.glDeleteProgram(prog)
        }
    }

    private const val CMB_VS = """#version 300 es
out vec2 vUv;
void main() {
    vec2 p = vec2(float((gl_VertexID & 1) * 2 - 1), float((gl_VertexID >> 1) * 2 - 1));
    vUv = p * 0.5 + 0.5;
    gl_Position = vec4(p, 0.0, 1.0);
}
"""

    /** The microwave sky on a sphere round everything, seen from outside once we are far enough out. */
    private const val CMB_FS = """#version 300 es
precision highp float;
in vec2 vUv;
out vec4 frag;
uniform sampler2D uCmb;
uniform mat4 uInvViewProj;
uniform vec3 uEye;
uniform float uRadius;
uniform float uFade;
void main() {
    vec4 far = uInvViewProj * vec4(vUv * 2.0 - 1.0, 1.0, 1.0);
    vec3 d = normalize(far.xyz / far.w - uEye);
    float b = dot(uEye, d);
    float c = dot(uEye, uEye) - uRadius * uRadius;
    float h = b * b - c;
    if (h < 0.0 || -b < 0.0) discard;
    vec3 n = normalize(uEye + d * (-b - sqrt(h)));
    vec2 uv = vec2(atan(n.z, n.x) / 6.2831853 + 0.5, 0.5 - asin(clamp(n.y, -1.0, 1.0)) / 3.14159265);
    vec3 col = pow(texture(uCmb, uv).rgb, vec3(2.2)) * 0.9;
    float mu = max(dot(n, -d), 0.0);
    frag = vec4(col * (0.35 + 0.65 * mu), uFade * (0.55 + 0.35 * (1.0 - mu)));
}
"""

    /**
     * The observable universe: the cosmic web as the Sloan survey mapped it, the camera pulling back
     * from our own neighbourhood through its walls and voids, until the whole of it sits inside the
     * oldest light there is, the microwave background, seen as a sphere from outside.
     */
    private class Universe : XmbDeepSpaceView.Custom {
        private var prog = 0
        private var cmbProg = 0
        private var cmbTex = 0
        private var vao = 0
        private var pts: Points? = null
        private val centre = FloatArray(3)
        private val view = FloatArray(16)
        private val proj = FloatArray(16)
        private val vp = FloatArray(16)
        private val inv = FloatArray(16)

        override fun draw(th: XmbDeepSpaceView.RenderThread, w: Int, h: Int, time: Float, phase: Float, level: Float, seed: Float) {
            if (prog == 0) {
                prog = th.link(POINT_VS, POINT_FS)
                cmbProg = th.link(CMB_VS, CMB_FS)
                cmbTex = th.loadTexture("$DIR/cmb.webp", true)
                val bytes = th.readAsset("$DIR/galaxies.bin")
                pts = bytes?.let { Points(it) }
                // Where the survey's galaxies lie on average, to look toward
                if (bytes != null) {
                    val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                    bb.int
                    val n = bb.int
                    var sx = 0.0; var sy = 0.0; var sz = 0.0
                    for (i in 0 until n) {
                        sx += bb.short; sy += bb.short; sz += bb.short
                        bb.short
                    }
                    val len = sqrt(sx * sx + sy * sy + sz * sz).coerceAtLeast(1.0)
                    centre[0] = (sx / len).toFloat(); centre[1] = (sy / len).toFloat(); centre[2] = (sz / len).toFloat()
                }
                val v = IntArray(1)
                GLES30.glGenVertexArrays(1, v, 0)
                vao = v[0]
            }
            val p = pts ?: return
            // Megaparsecs: from just outside the Milky Way to far beyond the survey's reach
            val e = phase * phase
            val back = 8f + e * 14000f
            val swing = time * 0.015f + seed
            val side = floatArrayOf(-centre[2], 0f, centre[0])
            val eye = FloatArray(3) { -centre[it] * back + side[it] * back * 0.45f * sin(swing) + (if (it == 1) back * 0.25f else 0f) }
            val target = FloatArray(3) { centre[it] * 220f * (1f - e) }
            Matrix.setLookAtM(view, 0, eye[0], eye[1], eye[2], target[0], target[1], target[2], 0f, 1f, 0f)
            val aspect = w.toFloat() / h
            Matrix.perspectiveM(proj, 0, xmbFovy(55f, aspect), aspect, 0.5f, 200000f)
            Matrix.multiplyMM(vp, 0, proj, 0, view, 0)
            drawPoints(th, prog, p, vp, eye, 0.02f, h / 540f, 1f, 1f - 0.7f * smoothstep(0.7f, 1f, phase))

            // The microwave sky, 14,000 Mpc out (the observable universe's edge, as far as light has
            // come since then), as we pass outside it
            val fade = smoothstep(0.62f, 0.9f, phase)
            if (fade > 0f && cmbTex != 0) {
                Matrix.invertM(inv, 0, vp, 0)
                GLES30.glUseProgram(cmbProg)
                GLES30.glEnable(GLES30.GL_BLEND)
                GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cmbTex)
                GLES30.glUniform1i(th.u(cmbProg, "uCmb"), 0)
                GLES30.glUniformMatrix4fv(th.u(cmbProg, "uInvViewProj"), 1, false, inv, 0)
                GLES30.glUniform3f(th.u(cmbProg, "uEye"), eye[0], eye[1], eye[2])
                GLES30.glUniform1f(th.u(cmbProg, "uRadius"), 9000f)
                GLES30.glUniform1f(th.u(cmbProg, "uFade"), fade)
                GLES30.glBindVertexArray(vao)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
                GLES30.glBindVertexArray(0)
            }
        }

        private fun smoothstep(a: Float, b: Float, x: Float): Float {
            val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        override fun release() {
            pts?.release()
            if (prog != 0) GLES30.glDeleteProgram(prog)
            if (cmbProg != 0) GLES30.glDeleteProgram(cmbProg)
            if (cmbTex != 0) GLES30.glDeleteTextures(1, intArrayOf(cmbTex), 0)
            if (vao != 0) GLES30.glDeleteVertexArrays(1, intArrayOf(vao), 0)
        }
    }
}
