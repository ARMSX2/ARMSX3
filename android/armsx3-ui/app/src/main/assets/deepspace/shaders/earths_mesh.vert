// The two Earths' crust in pieces: a cube's faces, 36 cells a side, blown up to a sphere with every
// corner moved at random, each cell a wedge of rock with its map on top. At rest they fit together
// without a gap. The break runs from where the planets touch round to the far side as they
// plough into each other, behind a wave in the ground: first whole plates lift, then the pieces
// of each come apart and tumble.
out vec3 vRest;   // where on the planet this was
out vec3 vPos;
out vec3 vNorm;
out vec4 vInfo;   // depth into the crust, seconds since it broke, angle from the contact, which planet

const int SIDE = 36;

vec3 rnd(ivec3 c, int salt) { return vec3(pcg3(uvec3(c + 512) + uvec3(uint(salt) * 131u, uint(salt) * 17u, 5u))) * (1.0 / 4294967296.0); }
ivec3 lattice(int face, ivec2 g) {
    int k = (face & 1) * SIDE, a = face >> 1;
    return a == 0 ? ivec3(k, g) : a == 1 ? ivec3(g.x, k, g.y) : ivec3(g, k);
}
vec3 corner(ivec3 l, int salt) {
    vec3 c = tan((vec3(l) / float(SIDE) * 2.0 - 1.0) * PI * 0.25);
    return normalize(c + (rnd(l, salt) - 0.5) * 1.65 / float(SIDE));
}
vec3 spin(vec3 v, vec3 k, float a) { float c = cos(a), s = sin(a); return v * c + cross(k, v) * s + k * dot(k, v) * (1.0 - c); }

void main() {
    int id = gl_VertexID / 18, v = gl_VertexID % 18, per = 6 * SIDE * SIDE;
    int pl = id / per; id %= per;
    int face = id / (SIDE * SIDE); id %= SIDE * SIDE;
    ivec2 g = ivec2(id % SIDE, id / SIDE);
    vec3 A = corner(lattice(face, g), pl), B = corner(lattice(face, g + ivec2(1, 0)), pl);
    vec3 E = corner(lattice(face, g + ivec2(1, 1)), pl), F = corner(lattice(face, g + ivec2(0, 1)), pl);
    vec3 mid = normalize(A + B + E + F);
    vec3 h = rnd(ivec3(g, face), 40 + pl), h2 = rnd(ivec3(g, face), 80 + pl);

    vec3 toC = vec3(pl == 0 ? 1.0 : -1.0, 0.0, 0.0), centre = vec3(pl == 0 ? 0.0 : apart(), 0.0, 0.0);
    float T = now(), ang = acos(clamp(dot(mid, toC), -1.0, 1.0));
    // the plate it belongs to: a patch with a ragged edge
    vec3 gc = floor(mid * 2.9 + (noise4(mid * 2.3 + float(pl) * 7.0).xyz - 0.5) * 2.2);
    vec3 gh = rnd(ivec3(gc), 7 + pl), gn = normalize(gc + 0.5);
    float t1 = T - (TOUCH + 8.5 * pow(ang / PI, 1.1) + 1.3 * gh.x);
    if (view() == 1) t1 -= 1.7; // cracked, still whole, until the blast is on us
    float t2 = t1 - 0.5 - 1.5 * h.x - 2.2 * gh.y * gh.y;

    // the corner this vertex is: two triangles on top, four down to the wedge's point
    float deep = 0.0;
    vec3 p;
    if (v < 6) p = v == 0 || v == 3 ? A : v == 1 ? B : v == 2 || v == 4 ? E : F;
    else {
        int s = (v - 6) / 3, k = (v - 6) % 3;
        if (k == 2) { deep = 1.0; p = mid * (1.0 - 0.05 - 0.12 * h.y * h.y); }
        else { int q = (s + k) % 4; p = q == 0 ? A : q == 1 ? B : q == 2 ? E : F; }
        if (t1 <= 0.0) { gl_Position = vec4(2.0, 2.0, 2.0, 1.0); return; }
    }
    if (swallowed()) { gl_Position = vec4(2.0, 2.0, 2.0, 1.0); return; }
    // standing on ours, the ground underfoot is the scene's own
    if (pl == 0 && view() == 1) { gl_Position = vec4(2.0, 2.0, 2.0, 1.0); return; }
    vRest = normalize(p);
    vec3 n = vRest;

    vec3 away = mid - toC * dot(mid, toC);
    away /= max(length(away), 1e-3);
    // before the break: drawn toward the other as it nears, swollen round the crush, and a wave
    // running ahead of it through the ground. By the corner's own place, so neighbours still meet
    vec3 out_ = vRest, side = out_ - toC * dot(out_, toC);
    side /= max(length(side), 1e-3);
    float at = acos(clamp(dot(out_, toC), -1.0, 1.0));
    float since = T - TOUCH, D = apart();
    p += toC * 0.10 * exp(-at * 1.7) * (1.0 - smoothstep(2.0, 3.2, D));
    if (since > 0.0) {
        float cut = acos(clamp(D * 0.5, 0.0, 1.0)), g1 = (at - cut - 0.16) / 0.22, g2 = (at - 0.30 - since * 0.42) / 0.13;
        float keep = 1.0 - smoothstep(0.0, 2.0, t1);
        p += (side * 0.13 + out_ * 0.05) * exp(-g1 * g1) * smoothstep(0.0, 1.2, since) * keep;
        p += out_ * 0.045 * exp(-g2 * g2) * smoothstep(0.0, 0.8, since) * keep;
    }
    vec3 mid0 = mid;
    if (t1 > 0.0) {
        float a1 = t1 * smoothstep(0.0, 1.6, t1);
        if (t2 > 0.0) {
            // on its own: tumbling, slower as it goes, a little of it worn off
            vec3 axis = normalize(h - 0.5 + 1e-3);
            float turn = t2 * (0.3 + 1.8 * h2.x) * smoothstep(0.0, 1.5, t2);
            p = mid0 + spin(p - mid0, axis, turn) * (1.0 - 0.45 * h2.y * smoothstep(0.0, 9.0, t2));
            n = spin(n, axis, turn);
            float go = t2 * smoothstep(0.0, 1.0, t2) / (1.0 + 0.07 * t2);
            p += normalize(mid + (h2 - 0.5) * 1.5 + away * 0.35) * go * (0.035 + 0.20 * h.z * h.z);
            // what the crush throws out sideways
            p += away * go * (0.10 + 0.42 * h2.z) * exp(-ang * 1.5);
        }
        vec3 ax = normalize(gh - 0.5 + 1e-3);
        p = gn + spin(p - gn, ax, 0.055 * a1 * (gh.y - 0.2));
        n = spin(n, ax, 0.055 * a1 * (gh.y - 0.2));
        p += normalize(gn + away * 0.3) * a1 * (0.035 + 0.07 * gh.z);
    }
    vec3 w = centre + p, C = contact();
    // pressed flat where they meet
    float x = pl == 0 ? min(w.x, C.x) : max(w.x, C.x);
    w.x = mix(x, w.x, smoothstep(0.0, 1.0, t2));
    // and all of it drawn into the flash, the nearest first
    w = mix(w, C, 0.15 * smoothstep(BLAST - 2.5, BLAST, T));
    float far = length(w - C);
    w = mix(w, C, clamp(drawnIn() * (1.0 + 0.5 / (0.6 + far)), 0.0, 1.0));

    vPos = w; vNorm = n;
    vInfo = vec4(deep, t1, ang, float(pl));
    gl_Position = project(getCam(), w);
    gl_Position.z = depthOf(gl_Position.w);
}
