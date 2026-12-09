// A star up close, one of every colour, drawn as the far-ultraviolet observatories show stars:
// magnetic loops, active regions and a streaming corona, in its own colour. The kinds (uVariant):
// 0 a red dwarf (M, flaring), 1 a star like the Sun (G), 2 a blue giant (B, its wind a glow round
// it), 3 a blue supergiant (O), 4 a white star (A, like Sirius), 5 a yellow-white star (F, like
// Procyon), 6 an orange dwarf (K), 7 a red supergiant (giant boiling cells, like Betelgeuse), and
// white dwarfs whose dense air filters their light: 8 green (sodium and calcium), 9 pink and
// 10 purple (carbon).

void camera(out vec3 eye, out vec3 target, out vec3 up, out float fovy) {
    float a = uSeed + uTime * 0.012;
    float dist = 2.5 - 0.3 * sin(uTime * 0.015 + uSeed);
    eye = vec3(cos(a) * dist, 0.5 * sin(uTime * 0.01 + uSeed * 2.0), sin(a) * dist);
    // off centre, so the limb and what rises off it fill the frame
    target = vec3(0.0, 0.0, 0.0) + normalize(vec3(-sin(a), 0.0, cos(a))) * 0.55;
    up = vec3(0.0, 1.0, 0.0);
    fovy = 48.0;
}

//--main--

float kind() { return floor(uVariant + 0.5); }
bool isKind(float K, float k) { return abs(K - k) < 0.5; }
bool whiteDwarf(float K) { return K > 7.5; }
bool hot(float K) { return isKind(K, 2.0) || isKind(K, 3.0); }

// Each kind's own hue: the ramp runs dark in it, full in it, and white at the hottest
vec3 hue(float K) {
    if (isKind(K, 0.0)) return vec3(1.0, 0.2, 0.08);
    if (isKind(K, 1.0)) return vec3(1.0, 0.58, 0.1);
    if (isKind(K, 2.0)) return vec3(0.06, 0.38, 1.0);
    if (isKind(K, 3.0)) return vec3(0.28, 0.26, 1.0);
    if (isKind(K, 4.0)) return vec3(0.72, 0.84, 1.0);
    if (isKind(K, 5.0)) return vec3(1.0, 0.86, 0.55);
    if (isKind(K, 6.0)) return vec3(1.0, 0.4, 0.05);
    if (isKind(K, 7.0)) return vec3(1.0, 0.13, 0.03);
    if (isKind(K, 8.0)) return vec3(0.42, 1.0, 0.2);
    if (isKind(K, 9.0)) return vec3(1.0, 0.38, 0.68);
    return vec3(0.62, 0.28, 1.0);
}

vec3 rotY(vec3 p, float a) { float c = cos(a), s = sin(a); return vec3(c * p.x + s * p.z, p.y, -s * p.x + c * p.z); }

// Seen in far ultraviolet, as the solar observatories see the Sun: not a plain glowing ball but a
// mottled disc threaded with the magnetic field. Active regions burn bright with arcades of loops,
// and coronal holes are dark patches. A thread is where
// a warped noise field crosses its middle value: one minus its distance from it, raised steeply.
float ridge(vec3 p, float k) { float r = 1.0 - abs(2.0 * noise(p) - 1.0); return pow(r, k); }

// Brightness at the surface point n: x the glow, y how much is in an active region
vec2 surface(vec3 n, float K) {
    vec3 q = rotY(n, uTime * 0.01) + uSeed * 1.7;
    // a red supergiant's surface is a few giant boiling cells; a white dwarf's is smooth
    if (isKind(K, 7.0)) q *= 0.35;
    float t = uTime * 0.02;
    // the quiet disc: a mottled network
    float base = 0.3 + 0.45 * fbm(q * 7.0 + vec3(0.0, t, 0.0));
    // active regions: for the Sun in belts either side of the equator, for the others anywhere
    float belt = isKind(K, 1.0) || isKind(K, 5.0) || isKind(K, 6.0) ? smoothstep(0.6, 0.2, abs(abs(n.y) - 0.3)) : 1.0;
    float act = smoothstep(0.5, 0.72, fbm3(q * 1.7 + 3.0)) * belt;
    // the loops, bent along a slowly churning field
    vec3 w = q * 3.0 + (fbm4(q * 1.4 + vec3(t, 0.0, -t)).xyz - 0.5) * 2.2;
    float loops = ridge(w * 2.0, 10.0) + 0.7 * ridge(w * 4.3 + 5.0, 14.0) + 0.4 * ridge(w * 9.0 + 9.0, 18.0);
    // their footpoints: bright knots
    float plage = smoothstep(0.62, 0.9, fbm3(q * 14.0 + t));
    // coronal holes, dark patches in the quiet areas
    float hole = smoothstep(0.62, 0.78, fbm3(q * 1.3 + 21.0)) * (1.0 - act);
    // (no dark filaments: at this scale their thin lines read as scratches across the disc)
    float b = base * (1.0 - 0.6 * hole)
            + act * (loops * 0.45 + plage * 0.35 + 0.12)
            + loops * 0.1;
    // a white dwarf has almost no magnetic weather: an even glow, faintly mottled
    if (whiteDwarf(K)) b = 0.55 + 0.25 * base + 0.06 * loops;
    return vec2(b, act);
}

// glow to colour: dark at the faint end, full colour through the middle, white where hottest
vec3 ramp(float I, float K) {
    vec3 H = hue(K);
    vec3 c1 = 0.32 * H * H, c2 = 0.62 * H, c3 = mix(H, vec3(1.0), 0.6) * 0.45;
    return c1 * I + c2 * I * I + c3 * I * I * I * I;
}

void main() {
    Cam c = getCam();
    vec3 d = camRay(c);
    vec3 eye = c.eye;
    float px = pixelAngle(c);
    float K = kind();

    float b = dot(eye, d), cs = dot(eye, eye) - 1.0, disc = b * b - cs;
    float dEdge = length(cross(d, -eye)) - 1.0; // distance of the ray from the limb, in radii, roughly
    vec3 col = vec3(0.0);
    float sky = 1.0;
    float rayR = length(cross(eye, d)); // closest approach to the centre
    float tClose = -b;

    if (disc > 0.0) {
        vec3 n = normalize(eye + d * (-b - sqrt(disc)));
        float mu = max(dot(n, -d), 0.0);
        vec2 sf = surface(n, K);
        // in the ultraviolet the edge brightens a little (more hot corona along the line of sight)
        float I = sf.x * (0.85 + 0.3 * pow(1.0 - mu, 3.0));
        col = ramp(I, K) * 0.5;
        float aa = smoothstep(0.0, px * 2.0 * length(eye), 1.0 - rayR);
        col *= aa;
        sky = 1.0 - aa;
    }

    // Above the limb: chromosphere, prominences, corona, wind
    if (tClose > 0.0 && rayR > 0.98) {
        float h = rayR - 1.0;
        vec3 pc = eye + d * tClose; // the ray's closest point to the star
        vec3 pn = normalize(pc);
        // chromosphere: a thin pink-red rim (H-alpha) on cool and Sun-like stars
        float chrom = exp(-max(h, 0.0) / 0.02);
        col += ramp(0.8, K) * chrom * 0.08;
        // corona and streamers: rays that follow the field outward
        float ang = atan(pn.y, dot(pn, normalize(cross(vec3(0.0, 1.0, 0.0), d))));
        // round the limb on a circle, not by angle: an angle wraps at one point and left a seam
        vec2 ca = vec2(cos(ang), sin(ang));
        float streak = fbm(vec3(ca * 3.0, h * 0.8 - uTime * 0.01 + uSeed));
        // its long exponential tail cut off further out, or it hangs over the whole sky as a haze
        float corona = exp(-h / 0.22) * exp(-h * h / 0.3) * (0.2 + 1.2 * streak * streak);
        // loops standing off the limb, the arcades seen side on
        float arc = ridge(vec3(ca * 5.0, h * 9.0 - uTime * 0.01 + uSeed + 3.0), 12.0) * exp(-h / 0.08);
        col += ramp(0.85, K) * (corona * 0.22 + arc * 0.35) * (whiteDwarf(K) ? 0.15 : 1.0);
        // prominences: loops of plasma off the limb, as glowing arches with fine threads
        {
            float lp = 0.0;
            for (int k = 0; k < 5; k++) {
                vec3 hk = hash3i(k + int(uSeed), 3);
                float a0 = hk.x * 6.2832 + uTime * 0.006;
                float span = 0.12 + 0.25 * hk.y;
                float height = 0.06 + 0.18 * hk.z;
                // in the plane of the sky: a semicircular arch at position angle a0
                float da = ang - a0;
                da = mod(da + PI, 2.0 * PI) - PI;
                float x = da / span;
                if (abs(x) < 1.0) {
                    float arch = height * sqrt(1.0 - x * x);
                    float wob = (fbm(vec3(x * 4.0, float(k) * 7.0, uTime * 0.03)) - 0.5) * 0.05;
                    float dd = (h - arch - wob) / (0.018 + 0.02 * hk.y);
                    float threads = smoothstep(0.25, 0.85, noise(vec3(x * 9.0, h * 40.0, float(k) + uTime * 0.1)));
                    float body = fbm(vec3(x * 8.0, h * 30.0, float(k) * 3.0 + uTime * 0.04));
                    lp += exp(-dd * dd) * (0.25 + threads) * body * body * 2.0 * sqrt(1.0 - x * x);
                    // the arch's foot, a bright fringe in the chromosphere
                    lp += exp(-h / 0.02) * exp(-x * x * 8.0) * 0.4;
                }
            }
            // (a white dwarf's gravity holds everything down: no prominences; a supergiant's are vast)
            col += ramp(1.0, K) * lp * (whiteDwarf(K) ? 0.0 : (isKind(K, 7.0) || isKind(K, 3.0) ? 0.5 : 0.35));
        }
        // the blue giant's wind
        // (a Gaussian, not an exponential: a long tail lit the whole sky as fog)
        if (hot(K)) col += ramp(0.8, K) * exp(-h * h / 0.08) * (isKind(K, 3.0) ? 0.08 : 0.05);
        // a white dwarf's halo: a smooth glow in its colour, no streamers
        if (whiteDwarf(K)) col += ramp(0.9, K) * exp(-h * h / 0.02) * 0.12;
    }

    // a red dwarf flares now and then
    if (isKind(K, 0.0)) {
        float f = max(sin(uTime * 0.21 + uSeed), 0.0);
        f = pow(f, 30.0);
        col += vec3(1.0, 0.6, 0.45) * f * exp(-max(rayR - 1.0, 0.0) * 8.0) * 0.05;
    }
    frag = present(col * (1.0 + 0.15 * uLevel), sky);
}
