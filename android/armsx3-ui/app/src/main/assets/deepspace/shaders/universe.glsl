// The observable universe, in one long zoom out from home. The Milky Way; the Local Group, with
// Andromeda and Triangulum and the Magellanic Clouds where they really are; the cosmic web of
// galaxies in sheets and filaments round empty voids, and Laniakea, our supercluster, streaming
// toward the Great Attractor; the BOSS Great Wall, a chain of superclusters a billion light
// years long; the Hercules-Corona Borealis Great Wall, the largest structure known, a band ten
// billion light years long traced by gamma-ray bursts; then all of it, inside the glow of the
// cosmic microwave background (Planck's map), the oldest light, 46 billion light years out.
// Units: millions of light years (Mly). The frame is the real sky's (y to the celestial pole).

// the Milky Way fills the screen only for the opening seconds: fewer steps keep it inside the frame budget
#define GAL_STEPS 48

vec3 skyDir(float raDeg, float decDeg) {
    float ra = radians(raDeg), dec = radians(decDeg);
    return vec3(cos(dec) * cos(ra), sin(dec), cos(dec) * sin(ra));
}
const float CMB_R = 46500.0;
vec3 wallCentre() { return skyDir(245.0, 30.0) * 10500.0; }
// the BOSS Great Wall: about 5900 Mly out (redshift 0.47), in the northern sky the survey
// mapped; its exact place there is approximate
vec3 bossCentre() { return skyDir(180.0, 30.0) * 5900.0; }
// the Hercules-Corona Borealis wall's spine, s from -1 to 1 along its length, gently bent
vec3 hcbSpine(float s) {
    vec3 wc = wallCentre(), az = normalize(wc), ax = normalize(cross(az, GAL_POLE)), ay = cross(ax, az);
    return wc + ax * s * 5000.0 + ay * (330.0 * sin(s * 2.3 + 1.0) + 160.0 * sin(s * 5.1)) + az * 260.0 * sin(s * 3.7);
}

// How far out the camera is, in Mly, over the scene: paced so each stage gets its time
float zoomDist(float P) {
    // each stage gets a slow drift to look at, then a quick move out to the next
    const float K[11] = float[11](0.0, 0.11, 0.16, 0.27, 0.33, 0.45, 0.5, 0.6, 0.65, 0.8, 1.0);
    const float L[11] = float[11](0.11, 0.6, 3.0, 3.6, 560.0, 700.0, 2600.0, 3200.0, 24000.0, 30000.0, 165000.0);
    float l = log(L[10]);
    for (int i = 0; i < 10; i++) {
        if (P < K[i + 1]) { l = mix(log(L[i]), log(L[i + 1]), smoothstep(K[i], K[i + 1], P)); break; }
    }
    return exp(l);
}
// How much the camera turns to Andromeda, half way across the Local Group
float lgLook(float P) { return smoothstep(0.12, 0.17, P) * (1.0 - smoothstep(0.27, 0.32, P)); }
// Laniakea: the Great Attractor its galaxies stream toward, and the middle of its basin
vec3 gaPos() { return skyDir(243.0, -60.0) * 220.0; }
vec3 lanCentre() { return gaPos() * 0.7; }
float lanLook(float P) { return smoothstep(0.29, 0.35, P) * (1.0 - smoothstep(0.45, 0.5, P)); }
// How much the camera turns to the BOSS Great Wall, then to the Hercules-Corona Borealis one
float bossLook(float P) { return smoothstep(0.46, 0.51, P) * (1.0 - smoothstep(0.6, 0.65, P)); }
float wallLook(float P) { return smoothstep(0.6, 0.66, P) * (1.0 - smoothstep(0.8, 0.88, P)); }

// Galaxies' colours, as deep-field images show them: blue-white star-forming spirals, gold old
// ellipticals, and, as long exposures render them, violet, magenta and teal ones
vec3 galPalette(float h) {
    // pure enough to keep their hue through the tone curve; a bright point fades to white
    if (h < 0.24) return vec3(0.3, 0.5, 1.0);
    if (h < 0.42) return vec3(1.0, 0.62, 0.16);
    if (h < 0.62) return vec3(0.62, 0.18, 1.0);   // violet
    if (h < 0.75) return vec3(1.0, 0.16, 0.62);   // magenta
    if (h < 0.87) return vec3(0.1, 0.85, 1.0);    // teal
    if (h < 0.95) return vec3(1.0, 0.3, 0.12);    // red-orange
    return vec3(0.9, 0.92, 1.0);
}
// A galaxy's colour by where it is: regions of one hue, each galaxy a little off it, so the
// thousands that overlap keep their region's colour instead of adding up to white
vec3 regionColor(vec3 x, float s, float h) {
    float n = noise(x / s + 4.7);
    return galPalette(fract(n * 2.3 + (h - 0.5) * 0.12));
}
// The web's glow: hydrogen and starlight shifting through violet, blue and magenta over its
// cells, warm where the clusters sit
vec3 webTint(vec3 x, float s) {
    vec4 n = noise4(x / (s * 1.1) + 9.3);
    vec3 t = mix(vec3(0.32, 0.5, 1.0), vec3(0.62, 0.32, 1.0), smoothstep(0.35, 0.65, n.x));
    t = mix(t, vec3(1.0, 0.32, 0.7), smoothstep(0.55, 0.75, n.y) * 0.8);
    t = mix(t, vec3(0.2, 0.85, 0.95), smoothstep(0.6, 0.78, n.z) * 0.6);
    return t;
}

// The cosmic web as a field: filaments where two smooth noise fields are both near zero,
// sheets where one is, knots of clusters along the filaments. Three fixed scales (cells of
// about 100, 1000 and 10000 Mly), each seen while the zoom suits it, so pulling back shows
// the small web shrinking away inside the bigger one. Shared by the glow and the galaxies.
float octaveWeight(float D, float s) { float l = log(D / (s * 20.0)); return exp(-l * l); }
vec3 webAt(vec3 x, float s) {
    vec3 q = x / s;
    q += (noise4(q * 0.37 + 3.1).xyz - 0.5) * 1.6; // warped, so the cells are irregular
    vec4 n = noise4(q);
    float a = n.x - 0.5, b = n.y - 0.5;
    float fil = exp(-(a * a + b * b) / 0.0005);
    float sheet = exp(-a * a / 0.0008);
    float knot = fil * smoothstep(0.55, 0.8, n.z);
    return vec3(fil, sheet, knot);
}
// filament, sheet and cluster density at x for a camera D out
vec3 web(vec3 x, float D) {
    float w0 = octaveWeight(D, 60.0), w1 = octaveWeight(D, 600.0), w2 = octaveWeight(D, 6000.0);
    float ws = w0 + w1 + w2 + 1e-4;
    vec3 f = vec3(0.0);
    if (w0 > 0.02) f += webAt(x, 60.0) * w0;
    if (w1 > 0.02) f += webAt(x, 600.0) * w1;
    if (w2 > 0.02) f += webAt(x, 6000.0) * w2;
    f /= ws;
    // the Great Wall: the web there much richer, in a long slab
    // Laniakea and the two walls are drawn in the points; the glow steps back while they show,
    // so round them space stays black
    f *= mix(1.0, 0.1, wallLook(uPhase)) * mix(1.0, 0.15, bossLook(uPhase)) * mix(1.0, 0.12, lanLook(uPhase));
    // nothing past the edge of what we can see
    f *= smoothstep(CMB_R, CMB_R * 0.85, length(x));
    return f;
}

void camera(out vec3 eye, out vec3 target, out vec3 up, out float fovy) {
    float P = uPhase;
    float D = zoomDist(P);
    float a = uSeed + uTime * 0.012;
    // out above the Milky Way's disc at first, then round
    vec3 e1 = normalize(cross(GAL_POLE, vec3(0.0, 0.0, 1.0)));
    vec3 e3 = cross(e1, GAL_POLE);
    vec3 dir = normalize(GAL_POLE * 0.75 + (e1 * cos(a) + e3 * sin(a)) * 0.66);
    float w = wallLook(P), bo = bossLook(P);
    vec3 wc = wallCentre(), bc = bossCentre();
    // for each wall, stand in front of its broad face (from our side), so its length lies across
    // the view rather than end on, and drift slowly round it so its depth shows
    vec3 waz = normalize(wc), wax = normalize(cross(waz, GAL_POLE)), way = cross(wax, waz);
    float wa = 0.35 * sin(uTime * 0.025 + uSeed);
    vec3 wallEye = wc + (-waz * cos(wa) + wax * sin(wa) + way * 0.3) * D * 0.2;
    vec3 baz = normalize(bc), bax = normalize(cross(baz, GAL_POLE)), bay = cross(bax, baz);
    float ba = uTime * 0.03 + uSeed;
    vec3 bossEye = bc + (-baz * cos(0.6 * sin(ba)) + bax * sin(0.6 * sin(ba)) + bay * (0.3 + 0.15 * sin(ba * 0.7))) * D * 0.38;
    vec3 m31 = skyDir(10.68, 41.27) * 2.54;
    float g = lgLook(P);
    // for the Local Group, hang just off our own galaxy's disc and look across to Andromeda
    float lp = smoothstep(0.12, 0.32, P);
    vec3 toM = normalize(m31), sideM = normalize(cross(toM, GAL_POLE));
    vec3 lgEye = (-toM * 0.22 + sideM * (0.2 + 0.12 * lp) + GAL_POLE * (0.1 + 0.05 * lp)) * (1.0 + 0.4 * lp);
    // for Laniakea, centred on its basin rather than on home
    float ll = lanLook(P);
    eye = mix(mix(mix(dir * D + lanCentre() * ll, lgEye, g), bossEye, bo), wallEye, w);
    target = mix(mix(m31 * g + lanCentre() * ll, bc, bo), wc, w);
    // the Hercules-Corona Borealis wall a diagonal across the frame, as it is usually shown
    up = normalize(GAL_POLE + wax * 0.9 * w);
    fovy = 55.0;
}

//--main--

uniform sampler2D uCmb;

// A galaxy seen from afar: a disc of light with two arms and a yellow core, by its centre, its
// axis and its radius (Mly)
vec3 discGalaxy(vec3 ro, vec3 rd, vec3 c, vec3 n, float R, float px, float seed) {
    vec3 col = vec3(0.0);
    vec3 oc = ro - c;
    float along = dot(c - ro, rd);
    if (along <= 0.0) return col;
    float dn = dot(rd, n);
    // the disc's plane
    float t = abs(dn) > 1e-4 ? -dot(oc, n) / dn : -1.0;
    if (t > 0.0) {
        vec3 p = (oc + rd * t) / R;
        float r = length(p);
        if (r < 1.4) {
            vec3 b1 = normalize(cross(n, vec3(0.3, 1.0, 0.2)));
            vec3 b2 = cross(n, b1);
            float phi = atan(dot(p, b2), dot(p, b1)) + seed;
            float arms = pow(max(0.5 + 0.5 * cos(2.0 * (phi - log(r + 1e-3) / 0.3)), 0.0), 3.0);
            float clump = fbm(vec3(p.xz * 8.0 + seed, seed));
            float disk = exp(-r / 0.3) * smoothstep(1.4, 0.9, r);
            col += vec3(0.55, 0.7, 1.0) * disk * arms * (0.4 + clump) * 1.2 + vec3(1.0, 0.82, 0.6) * disk * 0.35;
            col *= 0.6 + 0.4 * abs(dn); // edge on, less of its face shows
        }
    }
    // its core, and a floor of light so it never vanishes below a pixel
    float perp = length(oc - dot(oc, rd) * rd);
    float sig = max(R * 0.06, px * along * 0.8);
    col += vec3(1.0, 0.85, 0.65) * exp(-perp * perp / (2.0 * sig * sig)) * min(R * 0.06 / sig, 1.0) * min(R * 0.06 / sig, 1.0) * 1.6;
    return col;
}

// galaxy_lib's spiral, by its centre, axis and size (Mly per model unit)
vec4 galaxyAt(vec3 eye, vec3 d, vec3 centre, vec3 n, float unit, float spin, float seed) {
    vec3 oc = eye - centre;
    // cheap reject: a ray that misses its bounding sphere
    float bR = 1.75 * unit;
    float b = dot(oc, d), cc = dot(oc, oc) - bR * bR;
    if (cc > 0.0 && (b > 0.0 || b * b < cc)) return vec4(0.0, 0.0, 0.0, 1.0);
    vec3 b1 = normalize(cross(n, abs(n.y) < 0.9 ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0)));
    vec3 b2 = cross(b1, n);
    mat3 toG = transpose(mat3(b1, n, b2));
    return galaxyMarch(toG * (oc / unit), toG * d, spin, dither(), seed);
}

void main() {
    Cam c = getCam();
    vec3 d = camRay(c);
    vec3 eye = c.eye;
    float px = pixelAngle(c);
    float P = uPhase;
    float D = length(eye);
    vec3 col = vec3(0.0);
    float sky = 1.0;

    // the Milky Way, Andromeda and Triangulum, each the full galaxy model in its own frame
    float lgVis = 1.0 - smoothstep(150.0, 900.0, D);
    if (lgVis > 0.0) {
        vec4 g = galaxyAt(eye, d, vec3(0.0), GAL_POLE, 0.06, -uTime * 0.004, 7.0);
        col += g.rgb * sky * lgVis; sky *= mix(1.0, g.a, lgVis);
        g = galaxyAt(eye, d, skyDir(10.68, 41.27) * 2.54, normalize(vec3(-0.6, 0.3, 0.75)), 0.13, uTime * 0.003, 3.0);
        col += g.rgb * sky * lgVis; sky *= mix(1.0, g.a, lgVis);
        g = galaxyAt(eye, d, skyDir(23.46, 30.66) * 2.73, normalize(vec3(0.4, 0.8, 0.45)), 0.035, uTime * 0.005, 11.0);
        col += g.rgb * sky * lgVis * 0.8; sky *= mix(1.0, g.a, lgVis);
        col += discGalaxy(eye, d, skyDir(80.9, -69.75) * 0.163, normalize(vec3(0.2, 0.9, 0.3)), 0.016, px, 4.0) * lgVis * 0.5; // the Large Magellanic Cloud
        col += discGalaxy(eye, d, skyDir(13.2, -72.8) * 0.2, normalize(vec3(0.7, 0.3, 0.6)), 0.008, px, 5.0) * lgVis * 0.4;  // the Small one
    }
    // from far off, a faint mark where home is
    col += discGalaxy(eye, d, vec3(0.0), GAL_POLE, 0.05, px, 1.0) * smoothstep(150.0, 900.0, D) * (1.0 - 0.9 * smoothstep(2000.0, 20000.0, D)) * 0.5;

    // the web's glow, marched out from the camera with steps growing as they go
    float webVis = smoothstep(8.0, 60.0, D);
    if (webVis > 0.0) {
        float tn = D * 0.04, tf = D * 2.2;
        float bb = dot(eye, d), cc = dot(eye, eye) - CMB_R * CMB_R, disc = bb * bb - cc;
        if (disc > 0.0) {
            float s = sqrt(disc);
            tn = max(tn, -bb - s);
            tf = min(tf, -bb + s);
            const int N = 40;
            float lr = log(tf / tn);
            float j = fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715)) * 52.9829189);
            vec3 glow = vec3(0.0);
            for (int i = 0; i < N; i++) {
                if (tf <= tn) break;
                float tt = tn * exp(lr * (float(i) + j) / float(N));
                vec3 x = eye + d * tt;
                vec3 f = web(x, D);
                float z = length(x) / 14000.0;
                vec3 tint = mix(webTint(x, D), vec3(1.0, 0.5, 0.4), clamp(z * 0.25, 0.0, 0.3)) * 1.5;
                glow += (tint * (f.x * 0.9 + f.y * 0.025) + vec3(1.0, 0.7, 0.55) * f.z * 4.0) * tt * lr / float(N) / (1.0 + 0.35 * z * z) * exp(-tt / (1.3 * D));
            }
            col += glow / D * 1.1 * webVis * (1.0 + 0.25 * uLevel);
        }
    }

    // the cosmic microwave background: a shell round everything, seen from outside at the end
    float cm = smoothstep(42000.0, 70000.0, D);
    if (cm > 0.0) {
        float b = dot(eye, d), cc = dot(eye, eye) - CMB_R * CMB_R, disc = b * b - cc;
        if (disc > 0.0) {
            float s = sqrt(disc);
            vec3 nf = normalize(eye + d * (-b - s)), nb = normalize(eye + d * (-b + s));
            vec2 uf = vec2(0.5 + atan(nf.z, nf.x) / (2.0 * PI), 0.5 - asin(nf.y) / PI);
            vec2 ub = vec2(0.5 + atan(nb.z, nb.x) / (2.0 * PI), 0.5 - asin(nb.y) / PI);
            vec3 cf = textureLod(uCmb, uf, 0.0).rgb, cb = textureLod(uCmb, ub, 0.0).rgb;
            cf *= cf; cb *= cb;
            float mu = abs(dot(nf, d));
            float rim = pow(1.0 - mu, 4.0);
            // the far side through the near, and the near side as a thin glowing skin
            col += (cb * 0.08 + cf * (0.04 + 0.5 * rim)) * cm;
            sky *= 1.0 - 0.5 * cm;
        }
    }
    // the rest of the universe, too far to see: very faint
    // Laniakea's basin: a soft golden glow behind its streamlines, as in Tully's map (a Gaussian
    // round the basin, so it ends rather than fogging the sky)
    float lnl = lanLook(uPhase);
    if (lnl > 0.0) {
        vec3 tc = lanCentre() - eye;
        float tca = max(dot(tc, d), 0.0);
        float dd = length(tc - d * tca) / 190.0;
        col += vec3(1.0, 0.55, 0.15) * exp(-dd * dd) * 0.022 * lnl;
        // the knot where they meet: the Great Attractor
        vec3 ga = gaPos() - eye;
        float gd = length(ga - d * max(dot(ga, d), 0.0)) / 14.0;
        col += vec3(1.0, 0.9, 0.75) * exp(-gd * gd) * 0.35 * lnl;
    }
    frag = present(col * (1.0 + 0.2 * uLevel), sky);
}
