// A black hole of one Schwarzschild radius and its accretion disk, light bent as general
// relativity bends it. Each ray is stepped through the hole's pull (the photon orbit equation,
// a = -1.5 h^2 r / |r|^5), so the far side of the disk shows above and below the shadow and a
// thin photon ring hugs it. The disk glows as a thin disk does (Novikov-Thorne: hottest just
// outside the innermost stable orbit at 3), each ring turning at its own speed, the side coming
// toward us brighter and bluer (Doppler beaming), all of it a little redder for climbing out.

void camera(out vec3 eye, out vec3 target, out vec3 up, out float fovy) {
    float a = uTime * 0.018 + uSeed;
    float dist = 22.0 - 3.0 * sin(uTime * 0.012 + uSeed * 1.7);
    float el = 0.035 + 0.09 * (0.5 + 0.5 * sin(uTime * 0.01 + uSeed * 0.3));
    eye = vec3(dist * cos(a) * cos(el), dist * sin(el), dist * sin(a) * cos(el));
    target = vec3(0.0);
    up = vec3(0.06, 1.0, 0.0);
    fovy = 46.0;
}

//--main--

// Disk temperature, 1 at its hottest
float diskT(float r) {
    float x = max(1.0 - sqrt(3.0 / r), 0.0);
    return pow(x / (r * r * r), 0.25) / 0.2140;
}

vec4 disk(vec3 q, vec3 dir) {
    float r = length(q.xz);
    if (r < 3.0 || r > 15.0) return vec4(0.0);
    float phi = atan(q.z, q.x);
    float omega = 0.9 / pow(r, 1.5);
    float a = phi - uTime * omega;
    vec3 ca = vec3(cos(a), sin(a), 0.0);
    // Turbulent streaks drawn out along each orbit, finer inward
    float n1 = fbm(vec3(r * 3.2, ca.x * 2.2, ca.y * 2.2) + uSeed);
    float n2 = fbm3(vec3(r * 11.0, ca.x * 6.0, ca.y * 6.0) + uSeed * 2.0);
    float streak = 0.2 + 1.8 * n1 * n1 * n1 + 0.7 * (n2 - 0.5);
    // Orbital speed and the Doppler factor toward the camera
    vec3 vdir = normalize(vec3(-q.z, 0.0, q.x));
    float beta = clamp(sqrt(0.5 / (r - 1.0)), 0.0, 0.75);
    float gamma = 1.0 / sqrt(1.0 - beta * beta);
    float g = 1.0 / (gamma * (1.0 - beta * dot(vdir, -dir)));
    g *= sqrt(1.0 - 1.0 / r);
    float T = diskT(r);
    float edge = smoothstep(3.0, 3.5, r) * smoothstep(15.0, 7.0, r);
    vec3 col = kelvin(3300.0 * T * g + 1300.0) * pow(T, 4.0) * pow(g, 4.0) * max(streak, 0.05) * edge * 1.6;
    col *= 1.0 + 0.35 * uLevel;
    float alpha = clamp(edge * (0.45 + 0.6 * n1) * smoothstep(15.0, 5.0, r) + 0.2 * edge, 0.0, 0.97);
    return vec4(col, alpha);
}

void main() {
    Cam c = getCam();
    vec3 dir = camRay(c);
    float px = pixelAngle(c);

    vec3 pos = c.eye;
    vec3 vel = dir;
    float h2 = dot(cross(pos, vel), cross(pos, vel));
    vec3 col = vec3(0.0);
    float trans = 1.0;
    bool escaped = false;
    for (int i = 0; i < 260; i++) {
        float r = length(pos);
        if (r < 1.0) break;
        if (r > 60.0 && dot(pos, vel) > 0.0) { escaped = true; break; }
        // Smaller steps near the photon sphere (1.5), where rays wind round
        float dt = clamp(0.07 * r * (r - 0.9), 0.012, 1.6);
        vec3 acc = -1.5 * h2 * pos / pow(r, 5.0);
        vel += acc * dt;
        vec3 np = pos + vel * dt;
        if (pos.y * np.y < 0.0) {
            vec3 q = mix(pos, np, pos.y / (pos.y - np.y));
            vec4 d = disk(q, normalize(vel));
            col += trans * d.rgb * d.a;
            trans *= 1.0 - d.a;
            if (trans < 0.01) break;
        }
        pos = np;
    }
    if (escaped) {
        vec3 d = normalize(vel);
        col += trans * (shaderStars(d, px) + milkyWay(d) * 0.7);
    }
    frag = present(col, 0.0);
}
