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

// The photosphere's brightness: granules, faculae, spots
float surface(vec3 n, float K) {
    vec3 q = rotY(n, uTime * 0.01);
    float cellScale = K < 0.5 ? 9.0 : (K < 1.5 ? 44.0 : 14.0);
    vec3 w = q * cellScale + vec3(0.0, uTime * 0.05, 0.0);
    // granules: bright cell middles, dark lanes
    float g = noise(w + (noise4(w * 0.5).xyz - 0.5) * 1.5);
    float gran = smoothstep(0.2, 0.75, g);
    float fine = noise(w * 2.7);
    float b = 0.72 + 0.28 * gran + 0.08 * (fine - 0.5);
    if (K > 1.5) b = 0.9 + 0.1 * gran;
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
        float corona = exp(-h / (K > 1.5 ? 0.35 : 0.3)) * (0.25 + 0.9 * streak * streak);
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
        if (K > 1.5) col += tint * exp(-h / 1.0) * 0.04;
    }

    // a red dwarf flares now and then
    if (K < 0.5) {
        float f = max(sin(uTime * 0.21 + uSeed), 0.0);
        f = pow(f, 30.0);
        col += vec3(0.8, 0.85, 1.0) * f * exp(-max(rayR - 1.0, 0.0) * 8.0) * 0.6;
    }
    frag = present(col * (1.0 + 0.15 * uLevel), sky);
}
