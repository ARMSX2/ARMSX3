// A spiral galaxy as light and dust in a thin disk, for the galaxy, the wormhole's far side and
// the universe's Milky Way. In its own units (the disk about 1 across the arms), in its own frame
// (y its axis). Two logarithmic arms, pitched 14 degrees as most spirals' are, ragged with spurs:
// blue with young stars, pink with the hydrogen they light, dark lanes of dust along their inner
// edges, round a yellow core of old stars.

float galArm(float r, float phi, float shift, vec3 q) {
    float pitch = 0.25;
    float a = phi - log(max(r, 0.03)) / tan(pitch) + shift + 0.9 * (fbm3(q * 2.5) - 0.5);
    return pow(max(0.5 + 0.5 * cos(2.0 * a), 0.0), 7.0);
}

// rgb: light toward the eye; a: how much of what is behind shows through
vec4 galaxyMarch(vec3 ro, vec3 rd, float spin, float jitter, float seed) {
    // the slab |y| < 0.14 and inside radius 1.7
    float th = 0.14;
    if (abs(rd.y) < 1e-5) rd.y = 1e-5;
    float ta = (th - ro.y) / rd.y, tb = (-th - ro.y) / rd.y;
    float t0 = max(min(ta, tb), 0.0), t1 = max(ta, tb);
    // and the cylinder
    vec2 o = ro.xz, d = rd.xz;
    float A = dot(d, d), B = dot(o, d), C = dot(o, o) - 1.7 * 1.7;
    float disc = B * B - A * C;
    if (disc < 0.0 || t1 <= t0) return vec4(0.0, 0.0, 0.0, 1.0);
    float s = sqrt(disc);
    t0 = max(t0, (-B - s) / A);
    t1 = min(t1, (-B + s) / A);
    if (t1 <= t0) return vec4(0.0, 0.0, 0.0, 1.0);
    const int N = 72;
    float dt = (t1 - t0) / float(N);
    vec3 acc = vec3(0.0);
    vec3 trans = vec3(1.0);
    float t = t0 + dt * jitter;
    for (int i = 0; i < N; i++) {
        vec3 p = ro + rd * t;
        t += dt;
        float r = length(p.xz);
        float phi = atan(p.z, p.x) + spin;
        // where the gas is: the pattern turns, the noise keeps to the gas
        vec3 q = vec3(r * cos(phi), p.y, r * sin(phi)) + seed;
        float hgt = 0.018 + 0.022 * r;
        float disk = exp(-r / 0.34) * exp(-abs(p.y) / hgt) * smoothstep(1.7, 1.0, r);
        float thin = exp(-r / 0.4) * exp(-abs(p.y) / (hgt * 0.45)) * smoothstep(1.6, 0.9, r) * smoothstep(0.03, 0.18, r);
        float arm = galArm(r, phi, 0.0, q);
        float clumps = fbm(q * 9.0);
        float armDisk = exp(-r / 0.6) * exp(-abs(p.y) / (hgt * 0.5)) * smoothstep(1.7, 1.1, r) * smoothstep(0.05, 0.25, r);
        float young = armDisk * (arm + 0.25 * galArm(r, phi, 1.57, q * 1.3)) * smoothstep(0.25, 0.85, clumps) * 30.0;
        float grain = 0.35 + 1.3 * smoothstep(0.35, 0.8, noise(q * 70.0));
        float hii = armDisk * arm * smoothstep(0.6, 0.78, fbm3(q * 22.0)) * 40.0;
        float bulgeR = length(p * vec3(1.0, 1.7, 1.0));
        float bulge = exp(-bulgeR / 0.045) * 3.0 + exp(-bulgeR / 0.14) * 0.6;
        float dust = thin * (galArm(r, phi, 0.42, q) * 1.6 + 0.1) * smoothstep(0.3, 0.75, fbm(q * 7.0 + 11.0));
        vec3 e = vec3(0.45, 0.62, 1.0) * young * grain
               + vec3(1.0, 0.36, 0.55) * hii
               + vec3(1.0, 0.8, 0.55) * bulge
               + vec3(1.0, 0.82, 0.6) * disk * (0.25 + 0.4 * clumps);
        acc += trans * e * dt * 1.2;
        trans *= exp(-dust * dt * vec3(520.0, 600.0, 700.0));
        if (trans.g < 0.01) break;
    }
    return vec4(acc, dot(trans, vec3(0.3, 0.4, 0.3)));
}
