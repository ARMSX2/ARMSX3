// Two Earths meet and end each other. Ours lies in the dark with its cities lit; another nears
// until they touch, and from there both crumble alike: plates of crust lift away and break into
// thousands of tumbling pieces (earths_mesh), the molten rock beneath shows and burns down to
// the two cores, the cores meet, and one great blast swallows everything, then shrinks to a
// point and is gone, with nothing left but the stars.
//
// Both planets are radius 1, ours at the origin and the other along +x.

const float LENGTH = 60.0; // seconds, as scenes.json has it
const float TOUCH = 26.0;  // they meet
const float BLAST = 52.0;  // the cores do
const float SNAP = 53.15;  // the blast starts to shrink
const float GONE = 53.60;  // and is a point

uniform vec4 uBeats; // when the last four strong beats came, in seconds into the scene

float now() { return uPhase * LENGTH; }
float apart() { // between their centres
    float T = now();
    float a = clamp(T / TOUCH, 0.0, 1.0);
    return 2.0 + 13.0 * pow(1.0 - a, 2.2) - 0.55 * smoothstep(TOUCH, 46.0, T) - 0.95 * smoothstep(38.5, 51.0, T);
}
vec3 contact() { return vec3(apart() * 0.5, 0.0, 0.0); }
// each visit is seen from one side or the other, higher or lower
float sideOf() { return fract(uSeed * 0.37) < 0.5 ? 1.0 : -1.0; }
vec3 sunDir() { return normalize(vec3(0.30, 0.45, -0.80 * sideOf())); }

// how far the blast reaches: out in a moment, then back into nothing
float blastR() {
    float T = now();
    if (T < BLAST || T > GONE) return 0.0;
    float R = 7.5 * (1.0 - exp(-(T - BLAST) * 3.2));
    float k = clamp((T - SNAP) / (GONE - SNAP), 0.0, 1.0);
    return R * (1.0 - k) * (1.0 - k * k);
}
bool swallowed() { return now() > BLAST + 0.8; }
// the burning rock under the crust, down to the core
float mantleR() { return mix(0.93, 0.30, smoothstep(35.0, 50.5, now())); }
float coreHeat() { return smoothstep(39.0, BLAST + 1.0, now()); }

// Fire by how hot it is: dull red, orange, yellow, near white
vec3 fire(float h) {
    h = max(h, 0.0);
    return vec3(0.95, 0.13, 0.012) * h * h + vec3(0.75, 0.42, 0.05) * pow(h, 4.0) + vec3(0.25, 0.38, 0.22) * pow(h, 8.0);
}

void camera(out vec3 eye, out vec3 target, out vec3 up, out float fovy) {
    float T = now();
    float come = smoothstep(2.0, TOUCH - 1.0, T);
    float in_ = smoothstep(TOUCH, 38.0, T) * (1.0 - smoothstep(44.0, BLAST, T));
    // from behind our own night side out to where both are seen side by side, then slowly round
    float az = mix(0.46, 1.36, come) + mix(0.25, 0.75, fract(uSeed * 0.61)) * smoothstep(TOUCH + 4.0, 52.0, T);
    float el = mix(0.33, 0.12, come) + mix(-0.30, 0.42, fract(uSeed * 0.83)) * smoothstep(TOUCH, 50.0, T);
    float dist = mix(2.7, 5.4, come) - 0.75 * in_ + 0.5 * smoothstep(44.0, BLAST, T);
    eye = contact() * come + dist * vec3(-cos(az) * cos(el), sin(el), sideOf() * sin(az) * cos(el));
    eye += 0.03 * vec3(sin(uTime * 0.13), sin(uTime * 0.17), sin(uTime * 0.11));
    // a shudder as they grind together, growing until the end
    float sh = 0.004 * smoothstep(TOUCH, TOUCH + 1.0, T) + 0.016 * smoothstep(46.0, BLAST, T);
    if (T > GONE) sh = 0.0;
    eye += sh * vec3(sin(uTime * 23.0), sin(uTime * 29.0 + 1.0), sin(uTime * 19.0));
    target = mix(vec3(0.0, 0.62, 0.62 * sideOf()), contact(), come);
    up = vec3(0.0, 1.0, 0.0);
    fovy = 46.0;
}

// the mesh pass's depth, and back to a distance along the view
const float ZN = 0.05, ZF = 80.0;
float depthOf(float w) { return (ZF + ZN) / (ZF - ZN) * w - 2.0 * ZF * ZN / (ZF - ZN); }
float viewZ(float d) { return 2.0 * ZF * ZN / (ZF + ZN - (d * 2.0 - 1.0) * (ZF - ZN)); }

//--main--

uniform sampler2D uMesh, uMeshDepth;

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
        float h = mix(0.16 + 0.72 * smoothstep(0.30, 0.90, veins), 0.80 + 0.35 * veins, H * H);
        o.col = fire(h * (0.8 + 0.25 * mu) * (0.94 + 0.12 * uLevel)) * (1.0 + 1.6 * H * H * H);
    }
    float away = max(rr - R, 0.0);
    o.halo = (vec3(1.0, 0.36, 0.09) * exp(-away / (0.07 + 0.13 * H)) * 0.30 + vec3(1.0, 0.75, 0.45) * exp(-away / 0.06) * 0.5 * H * H)
           * smoothstep(36.0, 46.0, now()) * (0.8 + 0.4 * uLevel);
    return o;
}

// The fire: a sheet squeezed out between the two, rolling outward. x how thick, y how hot.
vec2 burning(vec3 p, float R, float churn) {
    float r = length(p.yz), ax = abs(p.x);
    float thick = 0.05 + 0.34 * smoothstep(0.35, 1.7, r) + 0.05 * R;
    float outer = (r - R * 0.62) / (R * 0.42);
    float s = length(vec2(ax / thick, max(outer, 0.0)));
    if (s > 1.75) return vec2(0.0);
    // the billows grow out with the fire itself and turn over slowly as they go
    vec3 q = p / (0.18 + 0.17 * R) + vec3(churn * 0.45, 0.0, 0.0);
    q += noise4(q * 1.1 + vec3(3.0, churn * 0.5, 0.0)).xyz - 0.5;
    float n = 0.0, a = 0.5; vec3 u = q * 1.7;
    for (int i = 0; i < 5; i++) { n += a * abs(noise(u) * 2.0 - 1.0); u = OCT * u + vec3(1.7, 9.2, 3.1 + churn * 0.6); a *= 0.55; }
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
        float red = smoothstep(7.0, 2.0, D);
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
        if (m.a > 0.5 && z < tEnd) { col = m.rgb * m.rgb * 4.0; halo *= 0.35 * smoothstep(38.0, 46.0, T); tEnd = z; sky = 0.0; }
        col += halo;

        // the air round each while it still has any
        float air = 1.0 - smoothstep(TOUCH + 3.0, TOUCH + 13.0, T);
        for (int i = 0; i < 2; i++) {
            vec3 e = eye - vec3(float(i) * D, 0.0, 0.0);
            float b = dot(e, d), h = length(cross(e, d)) - 1.0;
            if (b < 0.0 && h > -0.004 && -b < tEnd) {
                float sun = smoothstep(-0.45, 0.5, dot(normalize(e - d * b), L));
                col += vec3(0.28, 0.55, 1.0) * sun * 0.55 * exp(-max(h, 0.0) / 0.018) * air;
            }
        }
        // the air alight in the gap before the ground meets, and the first bright bite of it
        float warm = smoothstep(2.9, 2.0, D) * (1.0 - smoothstep(TOUCH + 1.0, TOUCH + 6.0, T));
        vec3 pc = o + d * dot(-o, d);
        col += vec3(1.0, 0.52, 0.22) * (exp(-dot(pc.yz, pc.yz) / 0.16 - pc.x * pc.x / 0.006) + 0.4 * exp(-dot(pc, pc) / 0.10)) * warm * warm * 1.3;
        float bite = smoothstep(TOUCH - 0.2, TOUCH + 0.8, T) * (1.0 - smoothstep(TOUCH + 3.0, TOUCH + 9.0, T));
        col += vec3(1.0, 0.72, 0.42) * 0.006 / (dot(pc, pc) + 0.012) * bite * (0.6 + 0.5 * beat);

        if (T > TOUCH) {
            float R = 1.75 * (1.0 - exp(-(T - TOUCH) / 7.0)), thin = 1.0 - smoothstep(39.0, 45.0, T);
            float lim = R * 1.32 + 0.12, bb = dot(o, d), disc = bb * bb - dot(o, o) + lim * lim;
            if (disc > 0.0 && thin > 0.0) {
                float s = sqrt(disc), t0 = max(-bb - s, 0.0), t1 = min(-bb + s, tEnd);
                float st = max((t1 - t0) / 56.0, 0.012), t = t0 + st * dither(), thru = 1.0;
                vec3 acc = vec3(0.0);
                for (int i = 0; i < 76; i++) {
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
        float brink = smoothstep(47.0, BLAST, T);
        col += vec3(1.0, 0.86, 0.66) * brink * brink * 0.05 / (off * off + 0.06);
    }

    // the blast: a ball of light with a torn, burning edge
    if (B > 0.0) {
        vec3 pc = normalize(o + d * dot(-o, d));
        float back = smoothstep(SNAP, GONE, T);
        float edge = B * (1.0 + 0.16 * (fbm3(pc * 3.5 + B * 0.25) - 0.5) * (1.0 - back));
        float x = (off - edge) / max(0.05 * B, px * 4.0);
        float in_ = 1.0 - smoothstep(-1.0, 0.0, x);
        float skin = exp(-max(x, 0.0) * 0.9);
        col = mix(col, vec3(2.6, 2.5, 2.4), in_);
        col += mix(vec3(1.0, 0.45, 0.14), vec3(0.45, 0.65, 1.0), back) * skin * (1.0 - in_) * 1.6;
        sky *= 1.0 - max(in_, skin * 0.8);
    }
    // what it leaves: a spark with a thin streak across, gone in a blink
    float spark = smoothstep(SNAP + 0.2, GONE, T) * (1.0 - smoothstep(GONE, GONE + 0.55, T));
    if (spark > 0.0) {
        vec3 q = (C - eye) * c.m;
        vec2 at = vUv * 2.0 - 1.0 - vec2(q.x / (c.th * c.aspect), q.y / c.th) / q.z;
        at.x *= c.aspect;
        col += vec3(0.75, 0.87, 1.0) * spark * spark * (0.0012 / (dot(at, at) + 0.0004) + 0.9 * exp(-abs(at.y) / 0.004 - abs(at.x) / (0.7 * spark + 0.01)));
    }
    frag = present(col, sky);
}
