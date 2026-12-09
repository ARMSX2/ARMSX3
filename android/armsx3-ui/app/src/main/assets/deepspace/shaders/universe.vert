// The points of the zoom out. Laniakea's flow lines: galaxies' paths streaming through our
// supercluster into a few branches and on to the Great Attractor, as Tully and his colleagues
// mapped them in 2014, with home marked near the edge. The BOSS Great Wall's chains of vivid
// galaxies; the Hercules-Corona Borealis Great Wall's golden band. Elsewhere, the galaxies of the
// cosmic web, as bright as the web is dense where they land, and the Local Group's dwarfs. Mly.
uniform float uFade;
uniform float uGain;
out vec3 vCol;

// Laniakea's streamlines are drawn as lines, in their own pass (LINE_PASS): SEGS segments each.
// The points pass adds a few galaxies along each.
const int LINES = 1200;
const int GOLD_LINES = 880;     // Laniakea's own; the rest flow into two neighbouring basins, blue
const int SEGS = 40;
const int DOTS_PER_LINE = 10;
const int LINE_POINTS = LINES * DOTS_PER_LINE;
const int BOSS_POINTS = 60000;
const int WALL_POINTS = 70000;
const float LAN_R = 300.0;
const int BRANCHES = 4;

// a branch of the flow: from the Great Attractor out along a gently bent path
vec3 branchDir(int j) {
    if (j == 0) return normalize(-gaPos());   // the one our own galaxy streams down
    // the others spread round it, roughly in the supercluster's flattened plane
    vec3 a = normalize(-gaPos()), b = normalize(cross(a, GAL_POLE));
    // uneven, as the real flow is: one great branch beside ours, two lesser ones
    float ang = j == 1 ? 1.15 : (j == 2 ? 2.9 : 4.3);
    return normalize(a * cos(ang) + b * sin(ang) + GAL_POLE * (hash3i(j, 78).x - 0.5) * 0.5);
}
// the trunk: where the branches meet, a bright spine running past the Attractor
vec3 trunkDir() { return normalize(cross(normalize(gaPos()), GAL_POLE) + GAL_POLE * 0.3); }
vec3 branchAt(int j, float u) {
    vec3 dj = branchDir(j);
    vec3 pj = normalize(cross(dj, vec3(0.3, 1.0, 0.2)));
    return gaPos() + dj * u * LAN_R + pj * sin(u * 3.1416) * 0.38 * LAN_R * u;
}
vec3 bez(vec3 a, vec3 b, vec3 c, vec3 d, float t) {
    float s = 1.0 - t;
    return s * s * s * a + 3.0 * s * s * t * b + 3.0 * s * t * t * c + t * t * t * d;
}

// a neighbouring basin's attractor, either side of ours
vec3 nbAttr(int n) {
    vec3 side = normalize(cross(normalize(gaPos()), GAL_POLE));
    return gaPos() + side * (n == 0 ? 1.0 : -1.0) * LAN_R * 2.3 + GAL_POLE * (n == 0 ? 0.3 : -0.4) * LAN_R;
}

// streamline l at s (0 where it starts, 1 at its attractor): where, and its colour
vec3 flowAt(int l, float s, out vec3 col) {
    vec3 hl = hash3i(l, 31);
    if (l >= GOLD_LINES) {
        // a neighbouring basin's flow, curling into its own attractor
        int n = l & 1;
        vec3 A = nbAttr(n);
        vec3 rd = normalize((hash3i(l, 32) - 0.5) * vec3(1.0, 0.5, 1.0) + 1e-4);
        vec3 S = A + rd * LAN_R * (0.5 + 0.7 * hl.x);
        vec3 tw = normalize(cross(rd, GAL_POLE)) * LAN_R * 0.45 * (hl.y - 0.5);
        vec3 p = bez(S, mix(S, A, 0.35) + tw, mix(S, A, 0.75) + tw * 0.3, A, s);
        float pulse = smoothstep(0.75, 1.0, fract(s * 3.0 - uTime * 0.2 + hl.z));
        col = vec3(0.35, 0.55, 1.0) * (0.55 + 0.6 * pulse) * smoothstep(0.0, 0.1, s) * (1.0 - 0.6 * s) * 0.8;
        return p;
    }
    // ours: a few streams start right by home, so it sits at the tip of a branch as in the map
    vec3 rdir = normalize((hash3i(l, 32) - 0.5) * vec3(1.0, 0.55, 1.0) + 1e-4);   // a flattened basin
    vec3 S = l < 24 ? (hash3i(l, 34) - 0.5) * 30.0 : gaPos() + rdir * LAN_R * (0.35 + 0.65 * pow(hl.x, 0.6));
    // it joins the branch heading most its way (the great one draws from further round)
    int jb = 0; float best = -2.0;
    for (int j = 0; j < BRANCHES; j++) { float q = dot(normalize(S - gaPos() + 1e-4), branchDir(j)) + (j == 1 ? 0.35 : 0.0); if (q > best) { best = q; jb = j; } }
    float us = clamp(length(S - gaPos()) / LAN_R, 0.0, 1.0);
    vec3 c1 = mix(S, branchAt(jb, us * 0.85), 0.75);
    vec3 c2 = branchAt(jb, us * 0.35) + (hash3i(l, 35) - 0.5) * 10.0;
    // they bundle down their branch and meet in a knot at the Attractor: endpoints spread along a
    // line instead wove into a flat twisted ribbon there
    vec3 end = gaPos() + (hash3i(l, 36) - 0.5) * 9.0;
    vec3 p = bez(S, c1, c2, end, s);
    // light flowing along it, toward the Attractor; white where they bundle together
    float pulse = smoothstep(0.7, 1.0, fract(s * 3.0 - uTime * 0.22 + hl.y));
    col = mix(vec3(1.0, 0.62, 0.18), vec3(1.0, 0.9, 0.72), s * s) * (0.55 + 0.6 * pulse);
    col *= smoothstep(0.0, 0.08, s) * (1.0 - 0.6 * s);
    return p;
}

#ifdef LINE_PASS
void main() {
    Cam c = getCam();
    int seg = gl_VertexID / 2;
    int l = seg / SEGS;
    int k = seg - l * SEGS + (gl_VertexID - seg * 2);
    vec3 col;
    vec3 p = flowAt(l, float(k) / float(SEGS), col);
    vec4 clip = project(c, p);
    gl_Position = clip;
    vCol = col * 0.5 * lanLook(uPhase) * uGain * uFade;
    if (clip.w <= 0.0) vCol = vec3(0.0);
}
#else
void main() {
    Cam c = getCam();
    int id = gl_VertexID;
    float P = uPhase;
    float D = length(c.eye - lanCentre() * lanLook(P));
    vec3 p;
    vec3 col;
    float gain = 0.0;
    float size = 1.0;
    float bright = -1.0;

    if (id < LINE_POINTS) {
        // galaxies along the streams, small and white-violet, as the map dots them
        int l = id / DOTS_PER_LINE;
        vec3 hd = hash3i(id, 33);
        vec3 lc;
        p = flowAt(l, 0.05 + 0.9 * hd.x, lc) + (hd - 0.5) * 6.0;
        col = vec3(0.85, 0.85, 1.0) * (1.0 + hd.y);
        gain = lanLook(P);
        size = 1.0 + 1.2 * hd.z;
        bright = 0.7;
    } else if (id == LINE_POINTS) {
        // home
        p = vec3(0.0);
        col = vec3(1.0, 0.1, 0.06) * 6.0;
        gain = lanLook(P);
        size = 7.0;
        bright = 1.0;
    } else if (id < LINE_POINTS + 1 + BOSS_POINTS) {
        // the BOSS Great Wall: vivid galaxies, clusters and nebulae strung along the filaments of a
        // slab a billion light years long, black voids between. Each its own colour: apart along
        // the threads they do not add up to white. Light runs along the threads in slow waves,
        // each object twinkles, and they drift a little, so it lives
        vec3 bc = bossCentre(), az = normalize(bc), ax = normalize(cross(az, GAL_POLE)), ay = cross(ax, az);
        vec3 h = hash3i(id, 41);
        vec3 r = normalize(hash3i(id, 42) - 0.5 + 1e-4) * pow(h.x, 0.4);
        p = bc + ax * r.x * 1000.0 + ay * r.y * 420.0 + az * r.z * 260.0;
        vec3 f = webAt(p, 250.0);
        float dens = f.x + 0.2 * f.y + 2.0 * f.z;
        float clump = smoothstep(0.32, 0.62, fbm3(p / 500.0 + 5.0));
        gain = bossLook(P) * smoothstep(0.12, 0.5, dens) * clump * 2.0;
        p += (hash3i(id, 43) - 0.5) * 6.0 * sin(uTime * 0.3 + h * 6.2832);
        float wave = 0.65 + 0.7 * smoothstep(0.55, 1.0, fract(dot(p - bc, ax) / 260.0 - uTime * 0.12 + 0.3 * h.y));
        col = galPalette(fract(h.y * 7.31 + h.z * 3.7)) * 3.2 * wave * (0.75 + 0.25 * sin(uTime * (0.8 + 2.0 * h.x) + 6.2832 * h.y));
        size = 2.6;
        bright = 0.7 + 0.3 * h.z;
        if (h.z > 0.88) {
            col = galPalette(fract(h.x * 11.7 + h.y)) * 4.0 * (0.8 + 0.3 * sin(uTime * (0.4 + h.y) + 6.2832 * h.x)) * (0.8 + 0.25 * wave);
            size = 8.0 + 18.0 * pow((h.z - 0.88) / 0.12, 2.5);
            bright = 1.0;
        }
    } else if (id < LINE_POINTS + 1 + BOSS_POINTS + WALL_POINTS) {
        // the Hercules-Corona Borealis Great Wall: a band ten billion light years long, gold at its
        // heart and blue at its edges, knotted with the clusters of gamma-ray bursts that found
        // it, each in a soft violet glow, and wisps of gas curling off it
        vec3 wc = wallCentre(), az = normalize(wc), ax = normalize(cross(az, GAL_POLE)), ay = cross(ax, az);
        vec3 h = hash3i(id, 51), h2 = hash3i(id, 52);
        gain = wallLook(P);
        float tw = 0.8 + 0.2 * sin(uTime * (0.7 + 1.5 * h2.z) + 6.2832 * h.z);
        if (h.x < 0.5) {
            // the band
            // its stars stream slowly along it, the band turning about its spine as they go
            float sb = fract(h.y + uTime * 0.005) * 2.0 - 1.0;
            float rr = pow(h2.x, 1.15), an = 6.2832 * h2.y + uTime * 0.06 * (1.2 - rr);
            float sig = 850.0 * (0.6 + 0.8 * noise(vec3(sb * 3.0, 1.0, 2.0)));
            p = hcbSpine(sb) + (ay * cos(an) + az * sin(an)) * rr * sig;
            col = mix(vec3(1.0, 0.7, 0.34) * 2.6, vec3(0.35, 0.52, 1.0) * 1.7, smoothstep(0.15, 0.7, rr)) * tw;
            col *= smoothstep(1.0, 0.8, abs(sb));
            // and light runs along it in slow waves
            col *= 0.55 + 0.9 * smoothstep(0.6, 1.0, fract(sb * 2.2 - uTime * 0.09 + 0.25 * h2.x));
            size = 2.2;
            bright = 0.75;
            // a few big soft ones near the spine: the warm glow of its heart
            if (h2.z < 0.05) { p = hcbSpine(sb) + (ay * cos(an) + az * sin(an)) * rr * sig * 0.3; col = vec3(1.0, 0.62, 0.28) * 0.22 * tw * smoothstep(1.0, 0.8, abs(sb)); size = 34.0; bright = 1.0; }
            else col *= 1.25;
        } else if (h.x < 0.97) {
            int kk = int(h.y * 22.0);
            vec3 hk = hash3i(kk, 54);
            vec3 kc = hcbSpine(hk.x * 1.8 - 0.9) + (ay * (hk.y - 0.5) + az * (hk.z - 0.5)) * 300.0;
            float pulse = 0.7 + 0.5 * sin(uTime * 0.5 + float(kk) * 1.7);
            if (h.x < 0.72) {
                // a knot: a cluster, gold
                float rr = pow(h2.x, 2.0);
                // its galaxies swarm round it
                vec3 o = normalize(hash3i(id, 55) - 0.5 + 1e-4) * rr * 260.0;
                vec3 sa = normalize(hk - 0.5 + 1e-4);
                float oa = uTime * (0.15 + 0.3 * (1.0 - rr));
                o = o * cos(oa) + cross(sa, o) * sin(oa) + sa * dot(sa, o) * (1.0 - cos(oa));
                p = kc + o;
                col = vec3(1.0, 0.7, 0.3) * (2.6 - 1.8 * rr) * pulse * tw;
                size = 2.4;
                bright = 0.8;
                if (h2.z > 0.993) { col = vec3(1.0, 0.86, 0.62) * 3.0 * pulse; size = 16.0; bright = 1.0; }
                if (h2.z < 0.025) { col = vec3(0.5, 0.25, 0.65) * 0.1 * pulse; size = 48.0; bright = 1.0; }  // its violet glow
            } else {
                // a wisp, curling off from near a knot
                int wi = int(h2.y * 150.0);
                vec3 hw = hash3i(wi, 56);
                vec3 base = hcbSpine(hw.x * 2.0 - 1.0);
                // gas flowing out along the wisp as it unrolls
                float u = fract(h2.x + uTime * 0.015 * (0.6 + hw.x));
                float an = 6.2832 * hw.y;
                vec3 d1 = ay * cos(an) + az * sin(an);
                float curl = (2.5 + 4.0 * hw.z) * (hw.y > 0.5 ? 1.0 : -1.0) + 0.5 * sin(uTime * 0.12 + float(wi));
                float R = 600.0 + 1200.0 * hw.z;
                float a = u * curl + 0.6 * sin(uTime * 0.07 + float(wi) * 2.3);
                p = base + (d1 * sin(a) + ax * (1.0 - cos(a)) * 0.6) * R * (0.4 + 0.6 * u);
                p += (hash3i(id, 57) - 0.5) * 10.0;
                col = vec3(1.0, 0.46, 0.14) * (3.2 - 2.4 * u) * tw * smoothstep(0.0, 0.08, u) * smoothstep(1.0, 0.85, u);
                size = 1.7;
                bright = 0.6;
            }
        } else {
            // the sparkle of field galaxies round it
            p = wc + ax * (h.y * 2.0 - 1.0) * 6000.0 + (ay * (h2.x - 0.5) + az * (h2.y - 0.5)) * 4000.0;
            col = galPalette(h2.z) * 1.2 * tw;
            size = 1.8;
            bright = 0.7;
        }
    } else {
        vec3 h = hash3i(id, 1), h2 = hash3i(id, 2);
        col = galPalette(h2.x);
        if (h.x < 0.01) {
            // the Local Group's dwarf galaxies, round the Milky Way and Andromeda
            vec3 host = h2.y < 0.5 ? vec3(0.0) : skyDir(10.68, 41.27) * 2.54;
            vec3 k = hash3i(id, 8) - 0.5;
            p = host + normalize(k + 1e-4) * (0.06 + 0.6 * h.y * h.y);
            gain = 0.8 * lgLook(P);
        } else {
            // somewhere in a ball round what the camera looks at, kept as far as the web is dense
            vec3 fw = c.m[2];
            vec3 centre = c.eye + fw * D * 0.9;
            float r = D * 1.6 * pow(h.y, 0.6);
            vec3 dir = normalize(hash3i(id, 3) - 0.5 + 1e-4);
            p = centre + dir * r;
            vec3 f = web(p, D);
            float dens = f.x + 0.15 * f.y + 1.5 * f.z;
            float z = length(p) / 14000.0;
            col = mix(regionColor(p, D * 0.35, h2.x), vec3(1.0, 0.6, 0.4), clamp(z * 0.3, 0.0, 0.3)) * 2.2;   // the furthest a little reddened
            gain = smoothstep(0.04, 0.3, dens) / (1.0 + z * z) * smoothstep(8.0, 60.0, D) * mix(1.0, 0.6, lanLook(P)) * mix(1.0, 0.25, wallLook(P));
        }
        size = 1.5;
        col *= 0.5 + 0.7 * h2.z;
        // one in thirty a big bright one, so each colour reads on its own, not lost in the haze
        if (h2.y > 0.967 && h.x >= 0.01) { col = galPalette(fract(h2.x * 5.3 + 0.37)) * 2.2; size = 2.6 + 2.4 * h.z; bright = 0.9; }
    }
    vec4 clip = project(c, p);
    gl_Position = clip;
    float dist = length(p - c.eye);
    float b = bright >= 0.0 ? bright : clamp(D * D / (dist * dist) * 0.3, 0.0, 1.0);
    // the web's galaxies grow as the camera nears them; the flow lines, home, the wall keep a set size
    gl_PointSize = (bright >= 0.0 ? 1.2 + size : (1.3 + 1.7 * b) * size) * uScreen.y / 1080.0;
    vCol = col * (0.08 + 0.4 * b) * gain * uGain * uFade;
    if (clip.w <= 0.0 || gain <= 0.0) vCol = vec3(0.0);
}
#endif
