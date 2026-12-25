// Two Earths meet and end each other. Ours lies in the dark with its cities lit; then both fall
// toward each other, faster and faster, and do not stop when they touch: they plough on into one
// another, and the crust of both breaks as the crush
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
const float CUT = TOUCH + 2.45; // when the fire reaches whoever stands on the ground
// 0 from space, 1 from the ground, 2 from the Moon, 3 over our horizon, 4 in the gap, 5 a long orbit
int view() {
    int v = int(uVariant + 0.5);
    return v == 1 && now() >= CUT ? 0 : v;
}
float apart() { // between their centres
    float t = now() - TOUCH;
    // falling: fastest as they touch, and on into each other at that speed, slowed by the crush
    if (t < 0.0) return 2.0 * pow((3.15 - t) / 3.15, 2.0 / 3.0);
    // from the ground it comes down whole beyond the horizon, and the blast is what reaches us
    if (view() == 1) return 2.0 - 0.10 * t;
    return 2.0 - 1.68 * (1.0 - exp(-t * 0.252));
}
vec3 contact() { return vec3(apart() * 0.5, 0.0, 0.0); }
// each visit is seen from one side or the other, higher or lower
float sideOf() { return fract(uSeed * 0.37) < 0.5 ? 1.0 : -1.0; }
vec3 sunDir() {
    if (view() == 2) return normalize(vec3(0.34, 0.80, 0.42 * sideOf())); // high, over the camera's shoulder
    return normalize(vec3(0.30, 0.45, -0.80 * sideOf()));
}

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

// the place on our Earth the ground view stands on, and which way is up there
vec3 standUp() { return normalize(vec3(0.57, 0.80, 0.18 * sideOf())); }
// the Moon under the camera in its view: which way is up from it, and how far its middle is
const float MOON_H = 1.075;
vec3 moonUp(vec3 eye) {
    vec3 F = normalize(contact() - eye), S = normalize(cross(F, vec3(0.0, 1.0, 0.0))), Y = cross(S, F);
    Y = normalize(Y + S * 0.10 * sideOf()); // the horizon a little aslant
    return normalize(Y * 0.988 - F * 0.156);
}
// its radius squared toward a direction, for hills along the horizon
float moonEdge(vec3 d, vec3 U, vec3 S, vec3 Fh) {
    vec2 a = normalize(vec2(dot(d, S), dot(d, Fh)));
    return 1.0 + 0.0065 * (fbm(vec3(a * 9.0, 4.0 + uTime * 0.004)) - 0.5);
}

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
        float pitch = radians(17.0 + 2.0 * meet);
        target = eye + f * cos(pitch) + N * sin(pitch) + cross(f, N) * 0.05 * sin(uTime * 0.07);
        up = N;
        fovy = 54.0;
        shake = 0.7;
    } else if (v == 2) {
        // low over the Moon, the two hanging above its horizon
        float az = 1.57 + (v1 - 0.5) * 0.5 + 0.008 * T, dist = mix(9.4, 6.7, smoothstep(6.0, TOUCH + 4.0, T));
        eye = C + dist * vec3(-cos(az), 0.0, sd * sin(az));
        target = eye + normalize(C - eye) - vec3(0.0, 0.055, 0.0);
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

// What the ground or the Moon stands in front of
bool masked(vec3 eye, vec3 d) {
    int v = view();
    if (v == 1) {
        return dot(d, standUp()) < 0.03;
    }
    if (v == 2) {
        float b = dot(moonUp(eye), d) * MOON_H;
        return b < 0.0 && b * b > MOON_H * MOON_H - 1.0;
    }
    return false;
}

// the mesh pass's depth, and back to a distance along the view
const float ZN = 0.05, ZF = 80.0;
float depthOf(float w) { return (ZF + ZN) / (ZF - ZN) * w - 2.0 * ZF * ZN / (ZF - ZN); }
float viewZ(float d) { return 2.0 * ZF * ZN / (ZF + ZN - (d * 2.0 - 1.0) * (ZF - ZN)); }

//--main--

uniform sampler2D uMesh, uMeshDepth, uMoon, uMap, uNight, uClouds;
uniform sampler2D uMapNear, uNightNear, uMapMid, uNightMid, uMoonNear; // the parts seen up close, sharper

// How much the fire lights what stands round the camera
float firelight() {
    float T = now();
    return 0.10 * (1.0 - smoothstep(2.0, 4.0, apart())) + (0.45 + 0.75 * coreHeat() + 0.2 * uLevel) * smoothstep(TOUCH - 0.3, TOUCH + 2.5, T) * (1.0 - drawnIn())
         + 1.1 * blastR();
}

// ---- the other world, from the ground: a planet at its true size, coming down on us ----
// Far off it is a disc over the city. Near, its curve falls away past the horizon on every side,
// so it is the whole sky: Europe hanging overhead, upside down, from NASA's own pictures of it.

// how far off its ground is (planets are radius 1), and how far its near edge stands over ours
float skyGap() {
    float T = now(), x = max(TOUCH - T, 0.0) / TOUCH;
    return 0.040 + 5.4 * pow(x, 2.25) - 0.018 * (1.0 - exp(-max(T - TOUCH, 0.0) * 0.9));
}
float skyEdge() { float x = max(TOUCH - now(), 0.0) / TOUCH; return radians(0.7 + 15.0 * pow(x, 1.15)); }
float covered() { return 1.0 - smoothstep(0.06, 0.75, skyGap()); } // how much of the sky it has taken

vec3 lin(vec3 c) { return c * c * (0.3 + 0.7 * c); }
// latitude and longitude, in degrees, north and east
vec2 latLon(vec3 q) { return degrees(vec2(asin(clamp(q.y, -1.0, 1.0)), -atan(q.z, q.x))); }
vec2 globeUv(vec2 ll) { return vec2(0.5 + ll.y / 360.0, 0.5 - ll.x / 180.0); }
// inside the close pictures' own area, fading at its border
float inside(vec2 uv, float soft) { vec2 e = min(uv, 1.0 - uv); return smoothstep(0.0, soft, min(e.x, e.y)); }

float cloudAt(vec3 q, float big, float near) {
    vec3 u = q * 88.0;
    u += (noise4(u * 0.45).xyz - 0.5) * 1.5;
    float n = fbm(u) + 0.16 * (fbm3(q * 1700.0) - 0.5) * near;
    return smoothstep(0.0, 0.17, n - 0.665 + 0.30 * big);
}

// Colour, and how solid (1 on it). dx, dy: how the view changes to the next pixel over and up
vec4 otherWorld(vec3 d, vec3 dx, vec3 dy, float px) {
    float T = now(), sd = sideOf(), gap = skyGap(), R = 1.0 + gap;
    vec3 N = standUp(), f = normalize(vec3(1.0, 0.0, 0.0) - N * N.x), s = cross(f, N);
    mat3 G = transpose(mat3(f, N, s));
    vec3 r = G * d; // the way we look: ahead, up, aside
    float el = asin(1.0 / R) + skyEdge(), ce = cos(el), se = sin(el);
    vec3 dir = vec3(ce, se, 0.0), o = -dir * R; // from its middle to us
    float b = dot(o, r), miss = dot(o, o) - b * b, near = covered();
    if (b > 0.0) return vec4(0.0);
    // the Sun is under our own horizon: it lights the side of the other that faces us, aslant,
    // and less of it gets between the two as they close
    vec3 L = normalize(vec3(-0.30, -0.50, 0.81 * sd));
    float day = mix(0.62, 1.0, smoothstep(0.03, 0.55, gap));
    float limb = sqrt(miss) - 1.0;
    vec3 air = vec3(0.28, 0.55, 1.0) * exp(-max(limb, 0.0) / 0.011) * 0.5 * smoothstep(-0.5, 0.5, dot(normalize(o - r * b), L)) * mix(1.0, 0.6, near);
    if (miss > 1.0) return vec4(air, 0.0);

    // our place in its own frame: what hangs overhead drifts slowly past
    float lat = radians(44.6 + 0.045 * uTime), lon = radians(11.5 - 0.075 * uTime * sd);
    vec3 spot = vec3(cos(lat) * cos(lon), sin(lat), -cos(lat) * sin(lon)), A = normalize(vec3(0.0, 1.0, 0.0) - spot * spot.y), B = cross(spot, A);
    mat3 M = mat3(spot, A, B) * transpose(mat3(-dir, vec3(se, -ce, 0.0), vec3(0.0, 0.0, 1.0)));
    float t = -b - sqrt(1.0 - miss);
    vec3 n = o + r * t, q = M * n;
    // where the next pixels land on it, for its pictures to be filtered by, right to the edge
    float mu = max(dot(n, -r), 0.02);
    vec3 rx = G * dx, ry = G * dy;
    vec3 qx = normalize(q + M * (rx + r * dot(rx, n) / mu) * t), qy = normalize(q + M * (ry + r * dot(ry, n) / mu) * t);
    vec2 ll = latLon(q), lx = latLon(qx) - ll, ly = latLon(qy) - ll;
    vec2 g = globeUv(ll), gx = globeUv(lx) - 0.5, gy = globeUv(ly) - 0.5;
    vec2 u = vec2(ll.y / 32.0, (56.0 - ll.x) / 24.0), ux = vec2(lx.y / 32.0, -lx.x / 24.0), uy = vec2(ly.y / 32.0, -ly.x / 24.0);
    float in_ = inside(u, 0.10);
    vec3 alb = lin(textureGrad(uMap, g, gx, gy).rgb), night = lin(textureGrad(uNight, g, gx, gy).rgb);
    vec2 uc = clamp(u, 0.0, 1.0), v = vec2((ll.y + 40.0) / 104.0, (72.0 - ll.x) / 56.0), vx = vec2(lx.y / 104.0, -lx.x / 56.0), vy = vec2(ly.y / 104.0, -ly.x / 56.0);
    float mid_ = inside(v, 0.08);
    v = clamp(v, 0.0, 1.0);
    alb = mix(alb, lin(textureGrad(uMapMid, v, vx, vy).rgb) * 1.55, mid_);
    night = mix(night, max(lin(textureGrad(uNightMid, v, vx, vy).rgb) - 0.012, 0.0) * 1.5, mid_);
    if (in_ > 0.0) {
        alb = mix(alb, lin(textureGrad(uMapNear, uc, ux, uy).rgb) * 1.55, in_);
        night = mix(night, max(lin(textureGrad(uNightNear, uc, ux, uy).rgb) - 0.012, 0.0) * 1.5, in_);
    }
    float water = smoothstep(0.02, 0.07, alb.b - alb.r * 1.25);
    alb = mix(alb, vec3(0.012, 0.036, 0.070) + alb * vec3(0.10, 0.22, 0.30), water);

    vec3 Lq = M * L;
    float ndl = dot(n, L), sun = max(ndl, 0.0) * smoothstep(-0.05, 0.10, ndl) * day;
    float big = textureGrad(uClouds, g, gx, gy).r;
    float cl = cloudAt(q, big, near), shade = cloudAt(normalize(q + Lq * 0.0045), big, 0.0);
    float red = 1.0 - smoothstep(2.0, 6.5, apart()), lit = smoothstep(TOUCH - 0.2, TOUCH + 1.6, T);
    float ahead = exp(-max(1.0 - t, 0.0) * 1.4);
    vec3 amb = mix(vec3(0.035, 0.050, 0.085), vec3(0.10, 0.060, 0.065), red) * mix(0.3, 1.0, near);
    vec3 burn = vec3(1.0, 0.42, 0.13) * lit * (0.10 + 0.5 * max(n.x * 1.0, 0.0) + 0.35 * ahead);
    vec3 light = vec3(1.0, 0.94, 0.85) * sun * 2.9;
    vec3 col = alb * (light * (1.0 - 0.60 * shade * (1.0 - cl)) + amb + burn);
    col += vec3(1.0, 0.88, 0.70) * water * pow(max(dot(n, normalize(L - r)), 0.0), 34.0) * 0.10 * day;
    // its cities, brighter as the light between the two goes
    col += night * vec3(1.0, 0.66, 0.32) * (1.0 - 0.75 * smoothstep(0.05, 0.45, sun)) * 0.62 * near * (1.0 - smoothstep(TOUCH + 0.6, TOUCH + 1.6, T));
    col = mix(col, vec3(0.62, 0.64, 0.68) * (light * 0.34 + amb + burn), cl * 0.88);
    // the ground up there splitting as they meet
    float open_ = smoothstep(TOUCH - 0.4, TOUCH + 1.8, T);
    if (open_ > 0.0) {
        vec3 w = q * 38.0 + (fbm4(q * 44.0).xyz - 0.5) * 1.6;
        float rg = ridge(w), c1 = pow(rg, 46.0) + 0.7 * pow(ridge(w * 2.7 + 5.0), 34.0) * smoothstep(0.55, 0.92, rg) + 0.10 * pow(rg, 7.0);
        col += fire(min(c1 * open_ * 1.1, 0.95)) * 1.1;
    }
    // the air of both between us: thin and blue, whiter where the two horizons close together
    float deep = 1.0 - exp(-t * 1.5 * near), slant = pow(1.0 - mu, 4.0);
    vec3 mist = mix(vec3(0.085, 0.140, 0.250), vec3(0.17, 0.115, 0.145), red * 0.7) * mix(0.75, 1.1, day) + vec3(1.0, 0.42, 0.12) * lit * 0.32;
    col = mix(col, mist, deep * 0.85);
    col += vec3(0.28, 0.55, 1.0) * slant * 0.22 * smoothstep(-0.25, 0.4, ndl) * (1.0 - 0.7 * near);
    return vec4(col, 1.0);
}

// ---- the ground view: a field of grass at night, a city at the far end of it ----

// The city's lit windows and dark towers in a direction: colour, and how solid
vec4 city(float az, float e, float px, float T, vec3 haze, vec3 burn) {
    vec4 o = vec4(0.0);
    float gone = T - TOUCH - 0.30;
    for (int i = 0; i < 3; i++) {
        float k = float(i), w = 0.0135 + 0.005 * k, x = az / w + k * 0.37 + 40.0, id = floor(x), fx = x - id;
        vec3 r = hash3(vec3(id, 3.0 + k, floor(uSeed))), r2 = hash3(vec3(id, 13.0 + k, floor(uSeed)));
        float env = 0.100 * exp(-az * az / 0.026) * (1.0 - 0.30 * k) + 0.026 * exp(-az * az / 0.22) + 0.005;
        float h = env * (0.28 + 0.85 * r.x * r.x), half_ = 0.5 * (0.60 + 0.40 * r.y);
        // set back near the top on some, a mast on a few of the tallest
        if (r2.x > 0.62 && e > h * (0.70 + 0.2 * r2.y)) half_ *= 0.78;
        // broken from the top down as the blast goes through
        float fall = clamp((gone - 0.45 * r2.y - abs(az) * 1.2) / 0.55, 0.0, 1.0);
        float bite = noise(vec3(az * 420.0, e * 420.0, k * 5.0 + 2.0));
        h *= 1.0 - fall * (0.65 + 0.7 * bite);
        float side = (half_ - abs(fx - 0.5)) * w;
        float a = smoothstep(-px * 0.6, px * 0.6, min(side, h - e));
        if (r2.x > 0.90 && r.x > 0.72) a = max(a, smoothstep(px, 0.0, abs(fx - 0.5) * w - 0.0003) * step(e, h * 1.22) * (1.0 - fall));
        if (a <= 0.0) continue;
        vec3 c = haze * (0.10 + 0.10 * (2.0 - k)) + vec3(0.003, 0.004, 0.006);
        // edges facing the fire
        c += burn * exp(-side / 0.0009) * 0.35;
        vec2 g = vec2(fx * w / 0.0019, e / 0.0027), gi = floor(g), gf = g - gi - 0.5;
        vec3 q = hash3(vec3(gi, id * 7.0 + k));
        float out_ = T - TOUCH + 0.5 - 0.9 * r2.z; // the power goes, block by block
        float on = step(0.50 + 0.38 * r.z, q.x) * (1.0 - smoothstep(0.0, 0.08, out_));
        c += mix(vec3(1.0, 0.62, 0.28), vec3(0.75, 0.85, 1.0), step(0.78, q.y)) * on * (0.10 + 0.75 * q.z * q.z) * exp(-dot(gf, gf) * 5.0) * smoothstep(0.0, 0.0012, side) * 0.85;
        o = vec4(mix(o.rgb, c, a), max(o.a, a));
    }
    return o;
}

// The blast coming over the ground: how high it stands (radians), and where its foot is
float frontTop(float T) { return 0.020 * exp(max(T - TOUCH - 0.10, 0.0) * 1.62) * smoothstep(TOUCH - 0.1, TOUCH + 0.3, T); }
float frontFoot(float T) { return -0.55 * exp((T - CUT + 0.15) * 3.6); }
vec4 front(float az, float e, float T) {
    float top = frontTop(T);
    if (top < 0.002) return vec4(0.0);
    vec2 p = vec2(az, e - max(frontFoot(T), -0.6)) / top;
    if (p.y > 1.9) return vec4(0.0);
    float t = uTime * 0.55;
    vec3 u = vec3(p.x * 1.15, p.y * 1.25 - t * 0.7, 4.0 + t * 0.5);
    u += (noise4(u * 0.7).xyz - 0.5) * 1.1;
    float n = 0.0, a = 0.5; vec3 v = u;
    for (int i = 0; i < 6; i++) { n += a * abs(noise(v) * 2.0 - 1.0); v = OCT * v + vec3(1.7, 9.2, 3.1 + t * 0.4); a *= 0.55; }
    float puff = clamp((n - 0.10) / 0.32, 0.0, 1.0);
    float edge = 0.86 + 0.35 * noise(vec3(p.x * 0.8, t * 0.4, 8.0)) + 0.32 * (puff - 0.5) - p.y;
    // lower to the sides, so it comes from where they meet
    edge -= 0.22 * min(az * az * 1.2, 1.5);
    float dens = smoothstep(0.0, 0.10, edge);
    float hot = 0.24 + 0.58 * (1.0 - smoothstep(0.02, 0.62, puff)) + 0.20 * exp(-max(p.y, 0.0) * 2.2) - 0.22 * p.y * p.y;
    return vec4(fire(clamp(hot, 0.10, 0.98)) * 0.72 + vec3(0.020, 0.010, 0.008), dens);
}

// One stand of grass at a distance (eye height is 1): colour, and how solid
vec4 blades(float az, float y, float dist, float px, int layer, vec3 light, vec3 burn, float storm) {
    const float W = 0.052;
    float x = az * dist;
    // the wind: slow waves over the field, then the blast's own
    float wind = (noise(vec3(x * 0.35 - uTime * 0.5, dist * 0.5, uTime * 0.16)) - 0.42) * 0.55 + 0.04 * sin(uTime * 2.1 + x * 3.0 + dist);
    wind += storm * (0.75 + 0.25 * sin(uTime * 31.0 + x * 9.0)) * sign(az + 0.001) * 0.8;
    float v0 = clamp(y / 0.5, 0.0, 1.4);
    x -= wind * v0 * v0 * 0.55;
    float at = x / W, id0 = floor(at);
    vec4 o = vec4(0.0);
    for (int j = -1; j <= 1; j++) {
        float id = id0 + float(j);
        vec3 r = hash3(vec3(id, float(layer), 5.0)), r2 = hash3(vec3(id, float(layer), 6.0));
        float tall = (0.26 + 0.52 * r.x * r.x) * (1.0 - 0.45 * storm) * (0.65 + 0.7 * noise(vec3(x * 0.5, dist, 1.0)));
        float v = y / tall;
        if (v > 1.0) continue;
        float c = (id + 0.15 + 0.7 * r.y) * W + (r.z - 0.5) * 0.085 * v * v;
        float wide = 0.0085 * (0.7 + 0.6 * r2.x) * pow(1.0 - max(v, 0.0), 0.65), off = abs(x - c), soft = px * dist * 0.75;
        float a = smoothstep(wide + soft, wide - soft, off) * min(1.0, wide / soft + 0.25);
        if (a <= 0.0) continue;
        float up = clamp(v, 0.0, 1.0);
        vec3 col = mix(vec3(0.050, 0.088, 0.026), vec3(0.115, 0.120, 0.045), r2.y * r2.y) * light * (0.10 + 0.90 * up * up) * (0.7 + 0.6 * r2.z);
        // light through the thin tips from what burns beyond
        col += burn * up * up * up * 0.16 * (0.4 + r2.z);
        o = vec4(mix(o.rgb, col, a), 1.0 - (1.0 - o.a) * (1.0 - a));
    }
    return o;
}

void fromGround(vec3 eye, vec3 d, float px, float solid, inout vec3 col, inout float sky) {
    float T = now();
    vec3 N = standUp(), f = normalize(vec3(1.0, 0.0, 0.0) - N * N.x), s = cross(f, N);
    float e = asin(clamp(dot(d, N), -1.0, 1.0)), az = atan(dot(d, s), dot(d, f));
    float near = 1.0 - smoothstep(2.0, 6.5, apart()), lit = smoothstep(TOUCH - 0.2, TOUCH + 1.6, T);
    float toward = exp(-az * az * 1.4);
    vec3 night = vec3(0.010, 0.018, 0.040), red = vec3(0.17, 0.035, 0.022), burn = vec3(1.0, 0.42, 0.12) * lit * (0.6 + 0.4 * toward);
    vec3 haze = mix(night, red, near) + burn * 0.30;
    // the air: thick over the horizon; the other world stands clear of it, a solid thing behind
    float thick = exp(-max(e, 0.0) / mix(0.13, 0.035, solid)) * mix(0.75, 0.55 - 0.40 * covered(), solid);
    col = mix(col, haze, thick) + haze * 0.06 * (1.0 - solid);
    sky *= 1.0 - thick;
    // the city's own glow
    col += vec3(0.30, 0.17, 0.08) * exp(-max(e, 0.0) / 0.045 - az * az / 0.10) * 0.22 * (1.0 - smoothstep(TOUCH - 0.5, TOUCH + 0.2, T));
    if (e > 0.0 && solid < 1.0) {
        // clouds, behind and beside it
        vec2 q = vec2(dot(d, f), dot(d, s)) / (sin(e) + 0.10);
        q.x -= uTime * 0.03 + 3.0 * near * near;
        vec3 u = vec3(q * 1.1, 2.0 + uTime * 0.01);
        u.xy += (noise4(u * 0.8).xy - 0.5) * 0.9;
        float c = smoothstep(0.50, 0.78, fbm(u)) * smoothstep(0.0, 0.10, e) * 0.7 * (1.0 - solid);
        col = mix(col, (mix(vec3(0.020, 0.026, 0.045), vec3(0.16, 0.045, 0.030), near) + burn * 0.25) * (0.5 + fbm3(u * 2.7 + 4.0)), c);
        sky *= 1.0 - c;
    }
    vec4 F = e > frontFoot(T) ? front(az, e, T) : vec4(0.0);
    bool past = T > TOUCH + 1.35; // it has come through the city
    if (!past) { col = mix(col, F.rgb, F.a); sky *= 1.0 - F.a; }
    if (e > 0.0) {
        if (e < 0.14) {
            vec4 c = city(az, e, px, T, haze, burn);
            col = mix(col, c.rgb, c.a);
            sky *= 1.0 - c.a;
        }
        // trees along the edge of the field
        float tree = 0.0035 + 0.007 * fbm3(vec3(az * 26.0, 3.0, 1.0)) + 0.0025 * noise(vec3(az * 260.0, 1.0, 1.0));
        float a = smoothstep(-px, px, tree - e);
        col = mix(col, haze * 0.10 + vec3(0.002, 0.003, 0.003), a);
        sky *= 1.0 - a;
    } else {
        sky = 0.0;
        float at = 1.0 / max(tan(-e), 1e-3), storm = max(smoothstep(CUT - 1.3, CUT - 0.2, T), 0.22 * covered());
        // light on it: the other world's, brighter as it nears, the red sky's, then the fire's
        vec3 light = vec3(0.55, 0.70, 1.0) * (0.42 + 0.9 * near) + vec3(1.0, 0.25, 0.12) * near * 0.7 + burn * 1.5;
        vec2 p = vec2(az * at, at);
        float gust = noise(vec3(p.x * 0.35 - uTime * 0.5, p.y * 0.5, uTime * 0.16));
        float tuft = fbm3(vec3(p.x * 1.4, p.y * 0.45, 2.0)), fine = noise(vec3(az * 420.0, -e * 900.0, 3.0));
        vec3 g = vec3(0.060, 0.092, 0.032) * light * (0.12 + 0.55 * tuft * (0.55 + 0.9 * gust)) * mix(0.75 + 0.5 * fine, 0.35, smoothstep(9.0, 3.0, at));
        g += burn * 0.05 * smoothstep(8.0, 60.0, at);
        col = mix(g, haze * 0.32, 1.0 - exp(-at / 130.0));
        float dist = 13.0;
        for (int i = 0; i < 12; i++) {
            float y = 1.0 + tan(e) * dist;
            if (y > 0.0 && y < 0.95) { vec4 b = blades(az, y, dist, px, i, light, burn, storm); col = mix(col, b.rgb, b.a); }
            dist *= 0.845;
        }
    }
    if (past) { col = mix(col, F.rgb, F.a); sky *= 1.0 - F.a; }
}

// ---- the Moon view: low over its real ground, as the Apollo crews saw the Earth come up ----

void fromMoon(vec3 eye, vec3 d, vec3 dx, vec3 dy, float px, inout vec3 col, inout float sky) {
    vec3 U = moonUp(eye), o = U * MOON_H, F = normalize(contact() - eye), S = normalize(cross(F, U)), Fh = cross(U, S);
    float r2 = moonEdge(d, U, S, Fh), b = dot(o, d), disc = b * b - dot(o, o) + r2;
    if (b > 0.0 || disc < 0.0) return;
    float t = -b - sqrt(disc);
    vec3 n = normalize(o + d * t);
    // carried slowly west along the equator, over the ground the orbiter's pictures show
    float a = -radians(28.0 - 0.055 * uTime), ca = cos(a), sa = sin(a);
    mat3 M = mat3(ca, 0.0, sa, 0.0, 1.0, 0.0, -sa, 0.0, ca) * transpose(mat3(U, S, Fh));
    float mu = max(dot(n, -d), 0.02);
    vec3 q = M * n, qx = normalize(q + M * (dx + d * dot(dx, n) / mu) * t), qy = normalize(q + M * (dy + d * dot(dy, n) / mu) * t);
    vec2 ll = latLon(q), lx = latLon(qx) - ll, ly = latLon(qy) - ll;
    vec2 u = vec2(ll.y / 30.0, (15.0 - ll.x) / 30.0), ux = vec2(lx.y, -lx.x) / 30.0, uy = vec2(ly.y, -ly.x) / 30.0;
    float in_ = inside(u, 0.03);
    float far = textureGrad(uMoon, globeUv(ll), globeUv(lx) - 0.5, globeUv(ly) - 0.5).g * 0.62;
    float l = mix(far, textureGrad(uMoonNear, clamp(u, 0.0, 1.0), ux, uy).g, in_);
    // its own light and shadow are in the pictures: the Sun low in the east
    float alb = 0.85 * pow(l, 1.75);
    vec3 g = vec3(1.06, 0.98, 0.86) * alb * (0.80 + 0.35 * max(dot(n, sunDir()), 0.0));
    g += vec3(1.0, 0.50, 0.19) * alb * firelight() * max(dot(n, normalize(F + U * 0.25)) + 0.35, 0.0) * 0.55;
    float edge = smoothstep(0.0, px * 2.0, sqrt(disc) * 0.25);
    col = mix(col, g, edge);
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
    vec3 d = camRay(c), eye = c.eye, dx = dFdx(d), dy = dFdy(d);
    float px = pixelAngle(c), T = now(), D = apart(), beat = uLevel;
    vec3 C = contact(), L = sunDir(), o = eye - C;
    float off = length(cross(d, o));
    float B = blastR();
    bool over = swallowed();

    // space reddens between them as they near: thin torn veils
    vec3 col = vec3(0.0);
    float sky = 1.0, solid = 0.0;
    int vw = view();
    if (!over) {
        float red = (1.0 - smoothstep(2.0, 6.5, D)) * (1.0 - smoothstep(BLAST + 0.4, GONE + 0.1, T));
        vec4 v = fbm4(d * 2.1 + uSeed);
        float veil = ridged(d * 1.7 + (v.xyz - 0.5) * 1.6 + uSeed);
        col += (vec3(0.42, 0.045, 0.03) * smoothstep(0.25, 0.95, veil) * 0.42 + vec3(0.07, 0.012, 0.05) * v.w * v.w * v.w)
             * red * exp(-off * off / 9.0) * (0.55 + 0.25 * beat);
        if (vw == 2) col *= 0.45;
        sky = 1.0 - 0.25 * red;

        float tEnd = 1e9;
        vec3 halo = vec3(0.0);
        if (T > TOUCH && vw != 1) {
            Body a, b = molten(eye, d, vec3(D, 0.0, 0.0), 41.0, px);
            a = molten(eye, d, vec3(0.0), 3.0, px);
            halo = a.halo + b.halo;
            tEnd = min(a.t, b.t);
            if (tEnd < 1e8) { col = a.t < b.t ? a.col : b.col; sky = 0.0; }
        }
        // the crust, whole or in pieces, over it
        float z = viewZ(texture(uMeshDepth, vUv).r) / dot(d, c.m[2]);
        vec4 m = texture(uMesh, vUv);
        if (m.a > 0.5 && z < tEnd) { col = m.rgb * m.rgb * 4.0; halo *= 0.35 * smoothstep(TOUCH + 5.0, TOUCH + 11.0, T); tEnd = z; sky = 0.0; solid = 1.0; }
        col += halo;

        // the air round each while it still has any
        float air = 1.0 - smoothstep(TOUCH + 0.5, TOUCH + 6.0, T);
        for (int i = vw == 1 ? 2 : 0; i < 2; i++) {
            vec3 e = eye - vec3(float(i) * D, 0.0, 0.0);
            float b = dot(e, d), h = length(cross(e, d)) - 1.0;
            if (b < 0.0 && h > -0.004 && -b < tEnd) {
                float sun = smoothstep(-0.45, 0.5, dot(normalize(e - d * b), L));
                col += vec3(0.28, 0.55, 1.0) * sun * 0.55 * exp(-max(h, 0.0) / 0.018) * air;
            }
        }
        // the air alight in the gap before the ground meets, and the first bright bite of it
        float warm = (1.0 - smoothstep(2.0, 2.7, D)) * (1.0 - smoothstep(TOUCH + 0.3, TOUCH + 3.0, T)) * (vw == 1 ? 0.0 : 1.0);
        vec3 pc = o + d * dot(-o, d);
        col += vec3(1.0, 0.52, 0.22) * (exp(-dot(pc.yz, pc.yz) / 0.16 - pc.x * pc.x / 0.006) + 0.4 * exp(-dot(pc, pc) / 0.10)) * warm * warm * 1.3;
        float bite = smoothstep(TOUCH - 0.2, TOUCH + 0.8, T) * (1.0 - smoothstep(TOUCH + 1.5, TOUCH + 5.0, T)) * (vw == 1 ? 0.0 : 1.0);
        col += vec3(1.0, 0.72, 0.42) * 0.006 / (dot(pc, pc) + 0.012) * bite * (0.6 + 0.5 * beat);

        if (T > TOUCH && vw != 1) {
            // just outside the ring where the two are cutting into each other, and further as it goes
            float ring = sqrt(max(1.0 - D * D * 0.25, 0.0));
            float R = 1.2 * ring + 0.55 * (1.0 - exp(-(T - TOUCH) / 4.0)), thin = 1.0 - smoothstep(TOUCH + 8.0, TOUCH + 12.5, T);
            float lim = R * 1.6 + 0.12, bb = dot(o, d), disc = bb * bb - dot(o, o) + lim * lim;
            if (disc > 0.0 && thin > 0.0) {
                float s = sqrt(disc), t0 = max(-bb - s, 0.0), t1 = min(-bb + s, tEnd);
                float st = max((t1 - t0) / 64.0, 0.011), t = t0 + st * dither(), thru = 1.0;
                vec3 acc = vec3(0.0);
                for (int i = 0; i < 88; i++) {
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
    if (vw == 1) {
        vec4 w = dot(d, standUp()) > -0.01 ? otherWorld(d, dx, dy, px) : vec4(0.0);
        if (w.a > 0.5) { col = w.rgb; sky = 0.0; solid = 1.0; } else col += w.rgb;
    }
    if (vw == 1) fromGround(eye, d, px, solid, col, sky);
    if (vw == 2) fromMoon(eye, d, dx, dy, px, col, sky);
    // the ground view ends in the fire that reaches it, and opens again on both from space
    if (int(uVariant + 0.5) == 1 && !over) {
        float wall = smoothstep(CUT - 0.45, CUT - 0.05, T) * (1.0 - smoothstep(CUT, CUT + 0.9, T));
        if (wall > 0.0) {
            float f = fbm(vec3(vUv * vec2(3.2, 1.8) - vec2(0.0, uTime * 1.3), uTime * 0.6));
            col = mix(col, fire(0.10 + 1.05 * smoothstep(0.30, 0.72, f)) * 0.8, smoothstep(0.0, 1.0, wall * 1.7 - (1.0 - f) * 0.7));
            sky *= 1.0 - wall;
        }
    }
    frag = present(col, sky);
}
