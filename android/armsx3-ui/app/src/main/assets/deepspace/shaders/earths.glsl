// Two Earths meet and end each other. Ours lies in the dark with its cities lit; then both fall
// toward each other, faster and faster, and do not stop when they touch: they plough on into one
// another, bulging, a wave running through the ground, and the crust of both breaks as the crush
// reaches it, first in plates, then in thousands of tumbling pieces (earths_mesh). The molten rock
// beneath burns down to the two cores, the cores meet in a golden flash, and everything is drawn
// into it as it fades to nothing but the stars.
//
// Both planets are radius 1, ours at the origin and the other along +x.

const float LENGTH = 46.0; // seconds, as scenes.json has it
const float TOUCH = 22.0;  // they meet
const float BLAST = 38.0;  // the cores do
const float SNAP = 38.75;  // the flash starts to fade
const float GONE = 39.90;  // and is gone

uniform vec4 uBeats; // when the last four strong beats came, in seconds into the scene

float now() { return uPhase * LENGTH; }
float apart() { // between their centres
    float t = now() - TOUCH;
    // falling: fastest as they touch, and on into each other at that speed, slowed by the crush
    if (t < 0.0) return 2.0 * pow((3.15 - t) / 3.15, 2.0 / 3.0);
    return 2.0 - 1.68 * (1.0 - exp(-t * 0.252));
}
vec3 contact() { return vec3(apart() * 0.5, 0.0, 0.0); }
// each visit is seen from one side or the other, higher or lower
float sideOf() { return fract(uSeed * 0.37) < 0.5 ? 1.0 : -1.0; }
vec3 sunDir() { return normalize(vec3(0.30, 0.45, -0.80 * sideOf())); }

// how far the flash reaches: out in a moment, never past the wreck of the two, then back
float blastR() {
    float T = now();
    if (T < BLAST || T > GONE) return 0.0;
    float k = clamp((T - SNAP) / (GONE - SNAP), 0.0, 1.0);
    return 1.0 * (1.0 - exp(-(T - BLAST) * 5.0)) * (1.0 - k) * (1.0 - 0.5 * k);
}
// everything drawn into it, 0 to 1
float drawnIn() { float k = clamp((now() - BLAST - 0.25) / (GONE - BLAST - 0.35), 0.0, 1.0); return k * k * (3.0 - 2.0 * k); }
bool swallowed() { return now() > GONE; }
// the burning rock under the crust, down to the core
float mantleR() { return mix(0.93, 0.30, smoothstep(TOUCH + 3.0, BLAST - 1.0, now())) * (1.0 - drawnIn()); }
float coreHeat() { return smoothstep(TOUCH + 6.5, BLAST + 0.5, now()); }

// Fire by how hot it is: dull red, orange, yellow, near white
vec3 fire(float h) {
    h = max(h, 0.0);
    return vec3(0.95, 0.13, 0.012) * h * h + vec3(0.75, 0.42, 0.05) * pow(h, 4.0) + vec3(0.25, 0.38, 0.22) * pow(h, 8.0);
}

// ---- where it is seen from: a different one of these each visit ----

const float CUT = TOUCH + 1.9; // when the fire reaches whoever stands on the ground
// 0 from space, 1 from the ground, 2 from the Moon, 3 over our horizon, 4 in the gap, 5 a long orbit
int view() {
    int v = int(uVariant + 0.5);
    return v == 1 && now() >= CUT ? 0 : v;
}
// the place on our Earth the ground view stands on, and which way is up there
vec3 standUp() { return normalize(vec3(0.57, 0.80, 0.18 * sideOf())); }
// the Moon under the camera in its view: its middle
vec3 moonAt(vec3 eye) { return eye - vec3(0.0, 1.045, 0.0); }

void camera(out vec3 eye, out vec3 target, out vec3 up, out float fovy) {
    float T = now(), sd = sideOf(), v1 = fract(uSeed * 0.61), v2 = fract(uSeed * 0.83);
    float hit = T - TOUCH, meet = smoothstep(12.0, TOUCH + 1.5, T), late = smoothstep(TOUCH + 4.0, BLAST, T);
    vec3 C = contact();
    int v = view();
    up = vec3(0.0, 1.0, 0.0);
    fovy = 46.0;
    float shake = 1.0;
    if (v == 1) {
        vec3 N = standUp(), f = normalize(vec3(1.0, 0.0, 0.0) - N * N.x);
        eye = N * 1.02;
        float pitch = radians(mix(17.0, 13.0, meet));
        target = eye + f * cos(pitch) + N * sin(pitch) + cross(f, N) * 0.05 * sin(uTime * 0.07);
        up = N;
        fovy = 54.0;
        shake = 0.7;
    } else if (v == 2) {
        // low over the Moon, which carries us slowly past
        float az = 1.57 + (v1 - 0.5) * 0.5 + 0.012 * T, dist = mix(8.6, 6.4, smoothstep(4.0, TOUCH + 6.0, T));
        eye = C + dist * vec3(-cos(az), 0.0, sd * sin(az));
        target = eye + normalize(C - eye) - vec3(0.0, 0.135, 0.0);
        fovy = 42.0;
        shake = 0.05;
    } else if (v == 3) {
        // high over our own Earth, the other coming down beyond the edge of it
        float th = radians(106.0), h = 1.5 + 2.5 * smoothstep(TOUCH + 1.5, BLAST - 2.0, T), z = sd * (0.10 + 0.014 * T);
        eye = h * normalize(vec3(cos(th), sin(th), z));
        vec3 ahead = eye + normalize(vec3(cos(radians(21.0)), -sin(radians(21.0)), -z * 0.5)) * 3.0;
        target = mix(ahead, C, smoothstep(TOUCH + 1.0, BLAST - 4.0, T));
        fovy = 48.0;
    } else {
        float az, el, dist, come = 1.0;
        if (v == 4) {
            az = 1.57 + (v1 - 0.5) * 0.35 * late; el = 0.10 + 0.28 * late * (v2 - 0.3);
            dist = mix(7.6, 2.75, smoothstep(1.0, TOUCH, T)) + 2.3 * smoothstep(TOUCH + 0.5, BLAST - 3.0, T);
        } else if (v == 5) {
            az = mix(0.62, 2.75, smoothstep(-6.0, BLAST + 4.0, T)); el = mix(0.55, 0.12, smoothstep(0.0, BLAST, T));
            dist = mix(7.4, 5.0, smoothstep(2.0, TOUCH, T)) + 0.5 * late;
        } else {
            // from behind our own night side out to a place between them, where both are seen coming
            // in, then closer as they meet and slowly round
            come = smoothstep(2.5, 12.0, T);
            az = mix(0.46, 1.36, come) + mix(0.25, 0.75, v1) * smoothstep(TOUCH + 1.0, BLAST, T);
            el = mix(0.33, 0.12, come) + mix(-0.30, 0.42, v2) * smoothstep(TOUCH, BLAST - 2.0, T);
            dist = mix(2.7, 7.3, come) - 2.3 * meet + 0.5 * late;
        }
        eye = C * come + dist * vec3(-cos(az) * cos(el), sin(el), sd * sin(az) * cos(el));
        target = mix(vec3(0.0, 0.62, 0.62 * sd), C, come);
        eye += 0.03 * vec3(sin(uTime * 0.13), sin(uTime * 0.17), sin(uTime * 0.11));
    }
    // the blow as they touch, then a shudder that grows until the end
    float sh = hit < 0.0 ? 0.0 : (0.005 + 0.022 * exp(-hit * 0.7) * smoothstep(0.0, 0.15, hit) + 0.010 * smoothstep(BLAST - 4.0, BLAST, T)) * (1.0 - smoothstep(BLAST, SNAP, T));
    if (v == 1) sh += 0.004 * smoothstep(12.0, TOUCH, T);
    vec3 j = sh * shake * vec3(sin(uTime * 23.0), sin(uTime * 29.0 + 1.0), sin(uTime * 19.0));
    if (v == 1) target += j; else eye += j;
}

// How high the hills round the ground view stand in a direction (radians): 0 the far ones, 2 the near
float hills(vec3 d, int i) {
    vec3 N = standUp(), f = normalize(vec3(1.0, 0.0, 0.0) - N * N.x), s = cross(f, N);
    vec2 a = normalize(vec2(dot(d, f), dot(d, s)));
    float k = float(i);
    float h = fbm(vec3(a * (5.0 + 2.5 * k), 3.0 + k * 11.0 + floor(uSeed)));
    return i == 0 ? -0.005 + 0.17 * (h - 0.36) : i == 1 ? -0.045 + 0.22 * (h - 0.38) : -0.125 + 0.30 * (h - 0.36);
}
// What the ground or the Moon stands in front of
bool masked(vec3 eye, vec3 d) {
    int v = view();
    if (v == 1) {
        float e = asin(clamp(dot(d, standUp()), -1.0, 1.0));
        return e < max(hills(d, 0), max(hills(d, 1), hills(d, 2)));
    }
    if (v == 2) {
        vec3 o = eye - moonAt(eye);
        float b = dot(o, d);
        return b < 0.0 && b * b > dot(o, o) - 1.0;
    }
    return false;
}

// the mesh pass's depth, and back to a distance along the view
const float ZN = 0.05, ZF = 80.0;
float depthOf(float w) { return (ZF + ZN) / (ZF - ZN) * w - 2.0 * ZF * ZN / (ZF - ZN); }
float viewZ(float d) { return 2.0 * ZF * ZN / (ZF + ZN - (d * 2.0 - 1.0) * (ZF - ZN)); }

//--main--

uniform sampler2D uMesh, uMeshDepth, uMoon;

// How much the fire lights what stands round the camera
float firelight() {
    float T = now();
    return 0.10 * (1.0 - smoothstep(2.0, 4.0, apart())) + (0.45 + 0.75 * coreHeat() + 0.2 * uLevel) * smoothstep(TOUCH - 0.3, TOUCH + 2.5, T) * (1.0 - drawnIn())
         + 1.1 * blastR();
}

// Night on our Earth: the haze and clouds of a sky going red, hills, and a plain with its lights
void fromGround(vec3 eye, vec3 d, float px, inout vec3 col, inout float sky) {
    float T = now();
    vec3 N = standUp(), f = normalize(vec3(1.0, 0.0, 0.0) - N * N.x), s = cross(f, N);
    float e = asin(clamp(dot(d, N), -1.0, 1.0));
    float near = 1.0 - smoothstep(2.0, 6.5, apart()), fl = firelight();
    float toward = max(dot(normalize(d - N * dot(d, N) + 1e-4), f), 0.0);
    // haze, thick at the horizon: blue night, then red, then the light of the fire beyond it
    vec3 night = vec3(0.010, 0.018, 0.040), red = vec3(0.26, 0.045, 0.020), burn = vec3(1.0, 0.40, 0.11);
    vec3 haze = mix(night, red, near) + burn * min(fl, 0.9) * pow(toward, 3.0) * 0.38;
    float thick = exp(-max(e, 0.0) / 0.13);
    col = mix(col, haze, thick * 0.75) + haze * 0.06;
    sky *= 1.0 - thick * 0.75;
    // clouds, streaming toward the other world and torn thinner as it pulls at them
    if (e > 0.0) {
        vec2 q = vec2(dot(d, f), dot(d, s)) / (sin(e) + 0.10);
        q.x -= uTime * 0.03 + 5.0 * near * near;
        vec3 u = vec3(q * vec2(mix(1.0, 0.45, near), 1.0) * 1.1, 2.0 + uTime * 0.01);
        u.xy += (noise4(u * 0.8).xy - 0.5) * 0.9;
        float c = smoothstep(0.50, 0.78, fbm(u)) * smoothstep(0.0, 0.10, e) * 0.8;
        float thin = fbm3(u * 2.7 + 4.0);
        vec3 lit = mix(vec3(0.020, 0.026, 0.045), vec3(0.20, 0.050, 0.030), near) + burn * min(fl, 0.9) * (0.06 + 0.26 * pow(toward, 2.0)) * (0.4 + thin);
        col = mix(col, lit * (0.5 + thin), c);
        sky *= 1.0 - c;
    }
    for (int i = 0; i < 3; i++) {
        float h = hills(d, i), k = float(i);
        float a = smoothstep(-px, px, h - e);
        if (a <= 0.0) continue;
        // dark, each nearer one darker, the fire catching the ridges that face it
        float under = h - e;
        float rough = fbm3(vec3(dot(d, s) * 26.0, e * 34.0, k * 7.0));
        vec3 g = haze * (0.34 - 0.12 * k) * exp(-under * 9.0) + vec3(0.004, 0.005, 0.007);
        g += burn * min(fl, 0.9) * 0.11 * exp(-under / 0.030) * (0.2 + rough);
        // the towns below: warm lights that go out before the end
        if (i < 2) {
            vec2 cell = vec2(dot(d, s) / max(dot(d, f), 0.2), e) * vec2(230.0, 520.0);
            vec2 id = floor(cell);
            vec3 r = hash3(vec3(id, 5.0 + k));
            float town = smoothstep(0.50, 0.68, noise(vec3(id * vec2(0.036, 0.040), 8.0 + k)));
            vec2 to = cell - id - 0.28 - 0.44 * hash3(vec3(id, 9.0 + k)).xy;
            float spot = exp(-dot(to, to) * 13.0);
            float on = step(0.62, r.x) * (1.0 - step(11.0 + 8.0 * r.y, T)) * (0.8 + 0.2 * sin(uTime * (1.0 + 3.0 * r.z)));
            g += vec3(1.0, 0.66, 0.32) * spot * town * on * (0.35 + 0.9 * r.z) * smoothstep(0.004, 0.02, under);
        }
        col = mix(col, g, a);
        sky *= 1.0 - a;
    }
}

// The Moon's ground: its own map, with craters down to the size the map cannot show
float craters(vec3 q) {
    float h = 0.0, k = 7.0, w = 0.026;
    for (int i = 0; i < 4; i++) {
        vec3 p = q * k, c = floor(p), r = hash3(c + float(i) * 57.0);
        float rad = 0.16 + 0.24 * r.x;
        float x = length(p - c - 0.42 - 0.16 * r) / rad;
        h += w * step(0.35, r.y) * ((x < 1.0 ? x * x - 1.0 : 0.0) * 0.8 + 0.35 * exp(-(x - 1.0) * (x - 1.0) * 14.0));
        k *= 2.3; w /= 2.2;
    }
    return h + 0.010 * fbm(q * 26.0);
}
vec3 moonTex(vec3 n) {
    vec2 uv = vec2(0.5 - atan(n.z, n.x) / (2.0 * PI), 0.5 - asin(clamp(n.y, -1.0, 1.0)) / PI);
    vec3 c = textureLod(uMoon, uv, 0.0).rgb;
    return c * c;
}
void fromMoon(vec3 eye, vec3 d, float px, inout vec3 col, inout float sky) {
    vec3 o = eye - moonAt(eye);
    float b = dot(o, d), disc = b * b - dot(o, o) + 1.0;
    if (b > 0.0 || disc < 0.0) return;
    float t = -b - sqrt(disc);
    vec3 n = o + d * t;
    // carried past under us; laid on its side so no pole of the map is in sight
    float a = uTime * 0.0035 + uSeed;
    vec3 q = vec3(n.x, cos(a) * n.y - sin(a) * n.z, sin(a) * n.y + cos(a) * n.z).yxz;
    float s = max(0.0016, t * px * 1.5), h0 = craters(q);
    vec3 g = vec3(craters(q + vec3(s, 0.0, 0.0)), craters(q + vec3(0.0, s, 0.0)), craters(q + vec3(0.0, 0.0, s))) - h0;
    g /= s;
    g = g.yxz;
    g = vec3(g.x, cos(a) * g.y + sin(a) * g.z, -sin(a) * g.y + cos(a) * g.z);
    vec3 m = normalize(n - (g - n * dot(g, n)) * 0.9);
    vec3 alb = moonTex(q) * (0.75 + 0.5 * fbm3(q * 60.0)) * 0.75;
    vec3 L = sunDir(), F = normalize(contact() - eye + vec3(0.0, 0.25, 0.0));
    float mu0 = max(dot(m, L), 0.0);
    vec3 lit = vec3(1.0, 0.97, 0.92) * min(1.5 * mu0 / (mu0 + max(dot(m, -d), 0.05)), 1.0) * 0.55
             + vec3(1.0, 0.46, 0.15) * firelight() * (0.12 + max(dot(m, F), 0.0)) * 0.9;
    float edge = smoothstep(0.0, px * 2.0, sqrt(disc) * 0.25);
    col = mix(col, alb * lit, edge);
    sky *= 1.0 - edge;
}

struct Body { vec3 col; float t; vec3 halo; };

// The molten inside of one planet
Body molten(vec3 eye, vec3 d, vec3 centre, float salt, float px) {
    Body o; o.col = vec3(0.0); o.t = 1e9; o.halo = vec3(0.0);
    vec3 e = eye - centre;
    float R = mantleR(), H = coreHeat();
    float b = dot(e, d), rr = length(cross(e, d)), disc = R * R - rr * rr;
    if (b > 0.0) return o;
    if (disc > 0.0) {
        o.t = -b - sqrt(disc);
        vec3 n = (e + d * o.t) / R;
        vec3 q = n * 2.6 + salt;
        q += (noise4(q * 0.9 + uTime * 0.05).xyz - 0.5) * 1.3;
        float veins = ridged(q * 1.25 + vec3(0.0, uTime * 0.03, 0.0));
        float mu = max(dot(n, -d), 0.0);
        float h = mix(0.16 + 0.72 * smoothstep(0.30, 0.90, veins), 0.70 + 0.32 * veins, H * H);
        o.col = fire(h * (0.8 + 0.25 * mu) * (0.94 + 0.12 * uLevel)) * (1.0 + 0.3 * H * H * H);
    }
    float away = max(rr - R, 0.0);
    o.halo = (vec3(1.0, 0.36, 0.09) * exp(-away / (0.07 + 0.13 * H)) * 0.30 + vec3(1.0, 0.62, 0.26) * exp(-away / 0.06) * 0.35 * H * H)
           * smoothstep(TOUCH + 4.0, TOUCH + 11.0, now()) * (0.8 + 0.4 * uLevel) * (1.0 - drawnIn());
    return o;
}

// The fire: a sheet squeezed out between the two, rolling outward. x how thick, y how hot.
vec2 burning(vec3 p, float R, float churn) {
    float r = length(p.yz), ax = abs(p.x);
    float thick = 0.05 + 0.44 * smoothstep(0.35, 1.7, r) + 0.06 * R;
    // further out here, hardly there: tongues of it, not a wall
    vec2 way = p.yz / max(r, 1e-3);
    R *= 0.62 + 0.75 * noise(vec3(way * 1.9, churn * 0.7 + 5.0));
    float outer = (r - R * 0.62) / (R * 0.42);
    float s = length(vec2(ax / thick, max(outer, 0.0)));
    if (s > 1.75) return vec2(0.0);
    // the billows grow out with the fire itself and turn over slowly as they go
    vec3 q = p / (0.18 + 0.17 * R) + vec3(churn * 0.45, 0.0, 0.0);
    q += noise4(q * 1.1 + vec3(3.0, churn * 0.5, 0.0)).xyz - 0.5;
    float n = 0.0, a = 0.5; vec3 u = q * 1.7;
    for (int i = 0; i < 6; i++) { n += a * abs(noise(u) * 2.0 - 1.0); u = OCT * u + vec3(1.7, 9.2, 3.1 + churn * 0.6); a *= 0.55; }
    // folds of |noise| read as cauliflower billows: round outside, creased where they meet
    float puff = clamp((n - 0.10) / 0.30, 0.0, 1.0);
    float dens = clamp((0.85 - s) * 1.6 + puff * 1.5 - 0.62, 0.0, 1.0) * (1.0 - smoothstep(1.2, 1.75, s));
    float seam = 1.0 - smoothstep(0.10, 0.80, puff);
    float where = smoothstep(0.32, 0.64, noise(q * 0.45 + 11.0));
    float hot = 0.20 + 0.70 * seam * (0.45 + 0.55 * where) + 0.20 * (1.0 - smoothstep(0.1, 0.9, s)) + 0.20 * where - 0.14 * s;
    return vec2(dens, hot * mix(1.15, 0.88, clamp(r / max(R, 0.3), 0.0, 1.2)));
}

void main() {
    Cam c = getCam();
    vec3 d = camRay(c), eye = c.eye;
    float px = pixelAngle(c), T = now(), D = apart(), beat = uLevel;
    vec3 C = contact(), L = sunDir(), o = eye - C;
    float off = length(cross(d, o));
    float B = blastR();
    bool over = swallowed();

    // space reddens between them as they near: thin torn veils
    vec3 col = vec3(0.0);
    float sky = 1.0;
    if (!over) {
        float red = (1.0 - smoothstep(2.0, 6.5, D)) * (1.0 - smoothstep(BLAST + 0.4, GONE + 0.1, T));
        vec4 v = fbm4(d * 2.1 + uSeed);
        float veil = ridged(d * 1.7 + (v.xyz - 0.5) * 1.6 + uSeed);
        col += (vec3(0.42, 0.045, 0.03) * smoothstep(0.25, 0.95, veil) * 0.42 + vec3(0.07, 0.012, 0.05) * v.w * v.w * v.w)
             * red * exp(-off * off / 9.0) * (0.55 + 0.25 * beat);
        sky = 1.0 - 0.25 * red;

        float tEnd = 1e9;
        vec3 halo = vec3(0.0);
        if (T > TOUCH) {
            Body a = molten(eye, d, vec3(0.0), 3.0, px), b = molten(eye, d, vec3(D, 0.0, 0.0), 41.0, px);
            halo = a.halo + b.halo;
            tEnd = min(a.t, b.t);
            if (tEnd < 1e8) { col = a.t < b.t ? a.col : b.col; sky = 0.0; }
        }
        // the crust, whole or in pieces, over it
        float z = viewZ(texture(uMeshDepth, vUv).r) / dot(d, c.m[2]);
        vec4 m = texture(uMesh, vUv);
        if (m.a > 0.5 && z < tEnd) { col = m.rgb * m.rgb * 4.0; halo *= 0.35 * smoothstep(TOUCH + 5.0, TOUCH + 11.0, T); tEnd = z; sky = 0.0; }
        col += halo;

        // the air round each while it still has any
        float air = 1.0 - smoothstep(TOUCH + 0.5, TOUCH + 6.0, T);
        for (int i = view() == 1 ? 1 : 0; i < 2; i++) {
            vec3 e = eye - vec3(float(i) * D, 0.0, 0.0);
            float b = dot(e, d), h = length(cross(e, d)) - 1.0;
            if (b < 0.0 && h > -0.004 && -b < tEnd) {
                float sun = smoothstep(-0.45, 0.5, dot(normalize(e - d * b), L));
                col += vec3(0.28, 0.55, 1.0) * sun * 0.55 * exp(-max(h, 0.0) / 0.018) * air;
            }
        }
        // the air alight in the gap before the ground meets, and the first bright bite of it
        float warm = (1.0 - smoothstep(2.0, 2.7, D)) * (1.0 - smoothstep(TOUCH + 0.3, TOUCH + 3.0, T));
        vec3 pc = o + d * dot(-o, d);
        col += vec3(1.0, 0.52, 0.22) * (exp(-dot(pc.yz, pc.yz) / 0.16 - pc.x * pc.x / 0.006) + 0.4 * exp(-dot(pc, pc) / 0.10)) * warm * warm * 1.3;
        float bite = smoothstep(TOUCH - 0.2, TOUCH + 0.8, T) * (1.0 - smoothstep(TOUCH + 1.5, TOUCH + 5.0, T));
        col += vec3(1.0, 0.72, 0.42) * 0.006 / (dot(pc, pc) + 0.012) * bite * (0.6 + 0.5 * beat);

        if (T > TOUCH) {
            // just outside the ring where the two are cutting into each other, and further as it goes
            float ring = sqrt(max(1.0 - D * D * 0.25, 0.0));
            float R = 1.2 * ring + 0.55 * (1.0 - exp(-(T - TOUCH) / 4.0)), thin = 1.0 - smoothstep(TOUCH + 8.0, TOUCH + 12.5, T);
            float lim = R * 1.6 + 0.12, bb = dot(o, d), disc = bb * bb - dot(o, o) + lim * lim;
            if (disc > 0.0 && thin > 0.0) {
                float s = sqrt(disc), t0 = max(-bb - s, 0.0), t1 = min(-bb + s, tEnd);
                float st = max((t1 - t0) / 76.0, 0.009), t = t0 + st * dither(), thru = 1.0;
                vec3 acc = vec3(0.0);
                for (int i = 0; i < 104; i++) {
                    if (t > t1) break;
                    vec2 f = burning(o + d * t, R, uTime * 0.10);
                    float dt = st * 1.5;
                    if (f.x > 0.004) {
                        dt = st * 0.7;
                        float k = 1.0 - exp(-f.x * dt * 15.0 * thin);
                        acc += thru * k * (fire(clamp(f.y, 0.0, 1.5) * (0.92 + 0.22 * beat)) + vec3(0.016, 0.008, 0.007));
                        thru *= 1.0 - k;
                        if (thru < 0.015) break;
                    }
                    t += dt;
                }
                col = col * thru + acc;
                sky *= thru;
            }
        }
        // the cores about to meet
        float brink = smoothstep(BLAST - 4.0, BLAST, T) * (1.0 - smoothstep(BLAST + 0.3, GONE, T));
        col += vec3(1.0, 0.80, 0.50) * brink * brink * 0.018 / (off * off + 0.06);
    }

    // the flash: gold, ragged and soft at the edge, dimming as it shrinks
    if (B > 0.0) {
        vec3 pc = normalize(o + d * dot(-o, d));
        float back = smoothstep(SNAP, GONE, T), up = smoothstep(BLAST, BLAST + 0.12, T);
        float x = off / (B * (1.0 + 0.5 * (fbm3(pc * 2.6 + uTime * 0.7) - 0.5)));
        float body = exp(-x * x * x * 1.6), wide = exp(-x * 1.7);
        float dim = up * (1.0 - 0.55 * back);
        col = mix(col, vec3(0.0), body * up);
        col += (vec3(0.80, 0.43, 0.065) * body + vec3(0.42, 0.32, 0.13) * exp(-x * x * 5.0) + vec3(0.55, 0.20, 0.03) * wide * 0.45) * dim;
        sky *= 1.0 - body * up;
    }
    // what it leaves: a spark with a thin streak across, gone in a blink
    float spark = smoothstep(SNAP + 0.6, GONE, T) * (1.0 - smoothstep(GONE, GONE + 0.7, T));
    if (spark > 0.0) {
        vec3 q = (C - eye) * c.m;
        vec2 at = vUv * 2.0 - 1.0 - vec2(q.x / (c.th * c.aspect), q.y / c.th) / q.z;
        at.x *= c.aspect;
        col += vec3(1.0, 0.80, 0.42) * spark * spark * (0.0008 / (dot(at, at) + 0.0005) + 0.5 * exp(-abs(at.y) / 0.004 - abs(at.x) / (0.35 * spark + 0.01)));
    }
    int vw = view();
    if (vw == 1) col *= mix(1.0, 0.42, smoothstep(TOUCH, TOUCH + 0.8, T)); // eyes shut against it
    if (vw == 1) fromGround(eye, d, px, col, sky);
    if (vw == 2) fromMoon(eye, d, px, col, sky);
    // the ground view ends in the fire that reaches it, and opens again on both from space
    if (int(uVariant + 0.5) == 1 && !over) {
        float wall = smoothstep(CUT - 0.9, CUT - 0.1, T) * (1.0 - smoothstep(CUT, CUT + 0.9, T));
        if (wall > 0.0) {
            float f = fbm(vec3(vUv * vec2(3.2, 1.8) - vec2(0.0, uTime * 1.3), uTime * 0.6));
            col = mix(col, fire(0.10 + 1.05 * smoothstep(0.30, 0.72, f)) * 0.8, smoothstep(0.0, 1.0, wall * 1.7 - (1.0 - f) * 0.7));
            sky *= 1.0 - wall;
        }
    }
    frag = present(col, sky);
}
