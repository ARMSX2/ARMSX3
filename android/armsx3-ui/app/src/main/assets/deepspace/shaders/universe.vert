// The points of the zoom out. Laniakea's flow lines: galaxies' paths streaming through our
// supercluster into a few branches and on to the Great Attractor, as Tully and his colleagues
// mapped them in 2014, with home marked near the edge. The Hercules-Corona Borealis Great Wall:
// its own crowd of galaxies in a long slab, lit by quasars. Elsewhere, the galaxies of the
// cosmic web, as bright as the web is dense where they land, and the Local Group's dwarfs. Mly.
uniform float uFade;
uniform float uGain;
out vec3 vCol;

const int LINES = 1200;
const int PER_LINE = 80;
const int LINE_POINTS = LINES * PER_LINE;
const int WALL_POINTS = 80000;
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
        // a flow line, PER_LINE points from where it starts to the Great Attractor
        int l = id / PER_LINE, k = id - l * PER_LINE;
        float s = float(k) / float(PER_LINE - 1);
        vec3 hl = hash3i(l, 31);
        vec3 rdir = normalize((hash3i(l, 32) - 0.5) * vec3(1.0, 0.55, 1.0) + 1e-4);   // a flattened basin
        vec3 S = l == 0 ? vec3(0.0) : gaPos() + rdir * LAN_R * (0.35 + 0.65 * pow(hl.x, 0.6));
        // it joins the branch heading most its way (the great one draws from further round)
        int jb = 0; float best = -2.0;
        for (int j = 0; j < BRANCHES; j++) { float q = dot(normalize(S - gaPos() + 1e-4), branchDir(j)) + (j == 1 ? 0.35 : 0.0); if (q > best) { best = q; jb = j; } }
        float us = clamp(length(S - gaPos()) / LAN_R, 0.0, 1.0);
        vec3 c1 = mix(S, branchAt(jb, us * 0.85), 0.75);
        vec3 c2 = branchAt(jb, us * 0.35);
        // each ends somewhere along the trunk, so they meet in a spine, not a point
        vec3 end = gaPos() + trunkDir() * (hl.z - 0.35) * 110.0;
        p = bez(S, c1, c2, end, s);
        p += (hash3i(id, 33) - 0.5) * 2.5;
        // light flowing along it, toward the Attractor
        float pulse = smoothstep(0.7, 1.0, fract(s * 3.0 - uTime * 0.22 + hl.y));
        col = mix(vec3(1.0, 0.72, 0.3), vec3(1.0, 0.92, 0.75), s * s) * (0.5 + 0.7 * pulse) * 3.0;
        // a soft start, and dimmer where many crowd together near the Attractor
        col *= smoothstep(0.0, 0.08, s) * (1.0 - 0.75 * s);
        if (l == 0) col = vec3(1.0, 0.85, 0.6) * (0.6 + 0.8 * pulse);
        gain = lanLook(P);
        size = 1.6;
        bright = 0.8;
    } else if (id == LINE_POINTS) {
        // home
        p = vec3(0.0);
        col = vec3(1.0, 0.1, 0.06) * 6.0;
        gain = lanLook(P);
        size = 7.0;
        bright = 1.0;
    } else if (id < LINE_POINTS + 1 + WALL_POINTS) {
        // the Great Wall: a long slab, its galaxies gathered on the web's filaments within it
        vec3 wc = wallCentre(), az = normalize(wc), ax = normalize(cross(az, GAL_POLE)), ay = cross(ax, az);
        vec3 h = hash3i(id, 41);
        vec3 r = normalize(hash3i(id, 42) - 0.5 + 1e-4) * pow(h.x, 0.4);
        p = wc + ax * r.x * 5200.0 + ay * r.y * 2000.0 + az * r.z * 600.0;
        vec3 f = webAt(p, 1300.0);
        float dens = f.x + 0.2 * f.y + 2.0 * f.z;
        // strung along the filaments, black voids between: off them, nothing
        float clump = smoothstep(0.32, 0.62, fbm3(p / 2600.0 + 5.0));
        float onFil = smoothstep(0.12, 0.5, dens);
        gain = wallLook(P) * onFil * clump;
        // each galaxy, nebula and cluster its own vivid colour: apart along the threads, they do
        // not add up to white. A small one is a fine sparkle; one in twelve a big bright object
        col = galPalette(fract(h.y * 7.31 + h.z * 3.7)) * 3.2;
        size = 2.6;
        bright = 0.7 + 0.3 * h.z;
        gain *= 2.0;
        if (h.z > 0.88) { col = galPalette(fract(h.x * 11.7 + h.y)) * 4.0; size = 8.0 + 18.0 * pow((h.z - 0.88) / 0.12, 2.5); bright = 1.0; }
        if (h.y < 0.005) {
            // a quasar: rare, blue-white, brilliant
            col = vec3(0.65, 0.82, 1.0) * 5.0;
            gain = wallLook(P) * clump * smoothstep(0.05, 0.3, dens);
            size = 4.5;
            bright = 1.0;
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
