// A star up close, one of three kinds: a red dwarf (3200 K, its surface churned by big
// convection cells and dark spots, flaring), a star like the Sun (5800 K, fine granulation,
// sunspot groups, prominences arching off the limb, the corona's streamers), or a blue giant
// (25000 K, smooth and blinding, its fast wind a glow round it). The surface darkens to the
// limb as real ones do, and it turns slowly.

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

vec3 rotY(vec3 p, float a) { float c = cos(a), s = sin(a); return vec3(c * p.x + s * p.z, p.y, -s * p.x + c * p.z); }

// Convection cells: distance to the nearest and second nearest cell centre (centres drift
// slowly, so the cells churn). Granules are the cells' bright tops, the lanes where they meet.
vec2 cells(vec3 p) {
    vec3 i = floor(p), f = p - i;
    float d1 = 8.0, d2 = 8.0;
    for (int z = -1; z <= 1; z++)
    for (int y = -1; y <= 1; y++)
    for (int x = -1; x <= 1; x++) {
        vec3 o = vec3(float(x), float(y), float(z));
        vec3 h = hash3(i + o + 0.5);
        vec3 c = o + 0.5 + 0.4 * sin(uTime * 0.12 + 6.2832 * h) - f;
        float d = dot(c, c);
        if (d < d1) { d2 = d1; d1 = d; } else if (d < d2) { d2 = d; }
    }
    return sqrt(vec2(d1, d2));
}

// The photosphere's brightness: granules, faculae, spots
float surface(vec3 n, float K) {
    vec3 q = rotY(n, uTime * 0.01);
    float cellScale = K < 0.5 ? 16.0 : (K < 1.5 ? 44.0 : 14.0);
    vec3 w = q * cellScale + vec3(0.0, uTime * 0.05, 0.0);
    // granules: bright cell tops, domed, with thin dark lanes where the cells meet
    // warped hard, so the cells are irregular rather than a honeycomb; soft lanes
    vec2 cl = cells(w + (noise4(w * 0.3).xyz - 0.5) * 1.6 + (noise4(w * 1.3 + 7.0).xyz - 0.5) * 0.35);
    float lane = smoothstep(0.0, 0.3, cl.y - cl.x);
    float dome = 1.0 - 0.45 * cl.x;
    float gran = lane * dome * (0.75 + 0.5 * noise(w * 0.7 + 3.0));
    float fine = noise(w * 3.1);
    // gentle contrast: at this distance the granules are a mottling, not a cracked crust
    float b = (K < 0.5 ? 0.86 : 0.8) + (K < 0.5 ? 0.14 : 0.2) * gran + 0.05 * (fine - 0.5);
    // a hot giant's surface is all but smooth: only a faint mottling
    if (K > 1.5) b = 0.96 + 0.04 * noise(q * 14.0 + vec3(0.0, uTime * 0.02, 0.0));
    // spots: umbra and penumbra, in belts either side of the equator
    float belt = K < 0.5 ? 1.0 : smoothstep(0.55, 0.2, abs(abs(q.y) - 0.3));
    float sp = fbm(q * (K < 0.5 ? 2.2 : 3.6) + uSeed) * belt;
    float pen = smoothstep(0.6, 0.66, sp);
    float umb = smoothstep(0.66, 0.7, sp);
    if (K < 1.5) b *= 1.0 - 0.45 * pen - 0.45 * umb;
    return b;
}

void main() {
    Cam c = getCam();
    vec3 d = camRay(c);
    vec3 eye = c.eye;
    float px = pixelAngle(c);
    float K = kind();
    float T = K < 0.5 ? 3200.0 : (K < 1.5 ? 5800.0 : 25000.0);
    vec3 tint = kelvin(T);
    // limb darkening: strong in cool stars, weak in hot ones
    float ld = K < 0.5 ? 0.75 : (K < 1.5 ? 0.62 : 0.35);

    float b = dot(eye, d), cs = dot(eye, eye) - 1.0, disc = b * b - cs;
    float dEdge = length(cross(d, -eye)) - 1.0; // distance of the ray from the limb, in radii, roughly
    vec3 col = vec3(0.0);
    float sky = 1.0;
    float rayR = length(cross(eye, d)); // closest approach to the centre
    float tClose = -b;

    if (disc > 0.0) {
        vec3 n = normalize(eye + d * (-b - sqrt(disc)));
        float mu = max(dot(n, -d), 0.0);
        float limb = 1.0 - ld * (1.0 - pow(mu, 0.6));
        float s = surface(n, K);
        // cooler (redder) toward the limb, as the light comes from higher, cooler layers
        vec3 hot = K > 1.5 ? tint : kelvin(T * 0.68);
        vec3 tcol = mix(kelvin(T * 0.55), hot, smoothstep(0.0, 0.7, mu));
        vec3 tc = K > 1.5 ? mix(tcol * tcol, tcol, 0.45) : tcol * tcol;
        col = tc * s * s * s * limb * (K > 1.5 ? 0.26 : (K < 0.5 ? 0.55 : 0.4));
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
        float chrom = exp(-max(h, 0.0) / 0.012) * (K < 1.5 ? 1.0 : 0.2);
        col += vec3(1.0, 0.3, 0.25) * chrom * 0.35;
        // corona and streamers: rays that follow the field outward
        float ang = atan(pn.y, dot(pn, normalize(cross(vec3(0.0, 1.0, 0.0), d))));
        float streak = fbm(vec3(ang * 3.0, h * 0.8 - uTime * 0.01, uSeed));
        // its long exponential tail cut off further out, or it hangs over the whole sky as a haze
        float corona = exp(-h / (K > 1.5 ? 0.35 : 0.3)) * exp(-h * h / 0.3) * (0.25 + 0.9 * streak * streak);
        col += mix(tint, vec3(0.85, 0.9, 1.0), 0.5) * corona * (K > 1.5 ? 0.12 : 0.08);
        // prominences: loops of plasma off the limb, as glowing arches with fine threads
        if (K < 1.5) {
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
            col += vec3(1.0, 0.28, 0.2) * lp * (K < 0.5 ? 0.25 : 0.4);
        }
        // the blue giant's wind
        // (a Gaussian, not an exponential: a long tail lit the whole sky as fog)
        if (K > 1.5) col += tint * exp(-h * h / 0.08) * 0.04;
    }

    // a red dwarf flares now and then
    if (K < 0.5) {
        float f = max(sin(uTime * 0.21 + uSeed), 0.0);
        f = pow(f, 30.0);
        col += vec3(0.8, 0.85, 1.0) * f * exp(-max(rayR - 1.0, 0.0) * 8.0) * 0.6;
    }
    frag = present(col * (1.0 + 0.15 * uLevel), sky);
}
