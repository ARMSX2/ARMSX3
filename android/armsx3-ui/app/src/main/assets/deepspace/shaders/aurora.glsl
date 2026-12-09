// The northern lights over a still lake in the mountains. Charged particles from the Sun pour
// down the Earth's field lines and make the thin upper air glow: oxygen green from 100 to 200
// km, oxygen red above that, nitrogen's purple-pink on the curtains' lower edges. The curtains
// hang in folds along the auroral oval and their rays ripple and drift; the lake mirrors it,
// the snow on the peaks catches the green. Units are kilometres; the camera stands on the shore.

void camera(out vec3 eye, out vec3 target, out vec3 up, out float fovy) {
    float yaw = (uSeed / 100.0 - 0.5) * 0.9 + 0.2 * sin(uTime * 0.011);
    float pitch = 0.27 + 0.04 * sin(uTime * 0.008 + uSeed);
    eye = vec3(0.0, 0.006, 0.0);
    target = eye + vec3(sin(yaw) * cos(pitch), sin(pitch), cos(yaw) * cos(pitch));
    up = vec3(0.0, 1.0, 0.0);
    fovy = 62.0;
}

//--main--

// Where a ray from o along d first reaches the shore's circle (the lake inside is flat)
float toShore(vec3 o, vec3 d) {
    vec2 oo = o.xz, dd = d.xz;
    float a = dot(dd, dd), b = dot(oo, dd), c = dot(oo, oo) - 7.8 * 7.8;
    if (c > 0.0) return 0.0;
    return (-b + sqrt(max(b * b - a * c, 0.0))) / max(a, 1e-6);
}

// Mountains round the lake: ridged peaks beyond the far shore
float terrain(vec2 p) {
    float r = length(p);
    float shore = smoothstep(8.0, 13.0, r);
    vec3 q = vec3(p.x, 0.0, p.y) * 0.16 + vec3(uSeed, 0.0, 0.0);
    float rg = ridged(q * 0.8);
    float h = rg * rg * 1.6 + ridged(q * 3.0) * 0.18 + fbm(q * 2.0) * 0.08;
    return shore * h * smoothstep(40.0, 12.0, r) * 1.2 - 0.02;
}

// The aurora along a ray: each curtain is a folded vertical sheet running east-west, hung from
// 90 to 300 km. Find where the ray crosses it, then light it by height, rays and brightness.
vec3 aurora(vec3 d, float jitter) {
    if (d.y <= 0.005) return vec3(0.0);
    vec3 acc = vec3(0.0);
    float T = uTime;
    for (int k = 0; k < 3; k++) {
        float fk = float(k);
        for (int j = 0; j < 3; j++) {
            // a few sheets close behind each other give the curtain depth
            float z0 = 200.0 + fk * 130.0 + 40.0 * sin(uSeed + fk * 2.0) + float(j) * 6.0;
            if (d.z <= 0.0) continue;
            float tt = z0 / d.z;
            float x = d.x * tt, fold = 0.0;
            for (int it = 0; it < 3; it++) {
                fold = (fbm(vec3(x * 0.0025 + fk * 3.1, T * 0.01, fk)) - 0.5) * 420.0 + 25.0 * sin(x * 0.02 + T * 0.08 + fk);
                tt = (z0 + fold) / d.z;
                x = d.x * tt;
            }
            float h = d.y * tt;
            if (h < 80.0 || h > 340.0) continue;
            // the rays: fine vertical striations that drift along the curtain
            float rays = 0.25 + 1.1 * smoothstep(0.3, 0.95, noise(vec3(x * 0.12 - T * 0.5, fk * 5.0 + float(j), T * 0.04)));
            float along = smoothstep(0.45, 0.75, fbm(vec3(x * 0.004 - T * 0.015, fk * 9.0, 2.0)));
            if (along <= 0.0) continue;
            // a sharp bottom edge, a long fade upward
            float base = 95.0 + 10.0 * (noise(vec3(x * 0.03, fk, 4.0)) - 0.5);
            float above = max(h - base, 0.0);
            float prof = smoothstep(base - 2.0, base + 2.0, h) * (exp(-above / 45.0) + 1.6 * exp(-above / 8.0));
            vec3 col = vec3(0.08, 1.0, 0.3) * smoothstep(250.0, 150.0, h)
                     + vec3(0.6, 1.0, 0.7) * exp(-above / 6.0) * 0.6
                     + vec3(1.0, 0.08, 0.3) * smoothstep(180.0, 270.0, h) * 1.2
                     + vec3(0.9, 0.15, 0.9) * (1.0 - smoothstep(base - 3.0, base + 1.0, h)) * 0.0;
            // seen more edge-on, a sheet looks brighter; capped
            float edge = min(1.0 / max(abs(d.z), 0.05), 6.0) * 0.25;
            acc += col * prof * rays * along * edge * (1.0 - fk * 0.25) * 0.3;
        }
    }
    return acc * smoothstep(0.0, 0.08, d.y) * (0.8 + 0.4 * uLevel);
}

vec3 land(vec3 p, float dist) {
    float e = 0.02;
    vec3 n = normalize(vec3(terrain(p.xz - vec2(e, 0.0)) - terrain(p.xz + vec2(e, 0.0)), 2.0 * e,
                            terrain(p.xz - vec2(0.0, e)) - terrain(p.xz + vec2(0.0, e))));
    // snow from well down the slopes, patchy, off the steepest rock: the lower slopes dusted
    // rather than a solid dark band under the peaks
    float patchy = noise(vec3(p.xz * 3.0, 1.0)) - 0.5 + 0.5 * (noise(vec3(p.xz * 11.0, 2.0)) - 0.5);
    float snow = smoothstep(0.08, 0.5, p.y + 0.45 * patchy) * smoothstep(0.4, 0.75, n.y);
    vec3 alb = mix(vec3(0.05, 0.06, 0.06), vec3(0.8, 0.85, 0.9), snow);
    // lit by the aurora, high and ahead, and the faint sky
    float lit = max(dot(n, normalize(vec3(0.0, 0.7, 1.0))), 0.0) * 0.8 + 0.25;
    vec3 c = alb * vec3(0.04, 0.16, 0.09) * lit * (0.8 + 0.3 * uLevel);
    // a low mist along the mountains' feet, lit faintly green, so the slopes fade into the shore
    float mist = exp(-max(p.y, 0.0) / 0.12) * 0.75;
    c = mix(c, vec3(0.006, 0.022, 0.018) * (0.8 + 0.3 * uLevel), mist);
    return mix(c, vec3(0.004, 0.012, 0.012), 1.0 - exp(-dist * 0.025));
}

vec3 skyGlow(vec3 d) {
    // airglow and the faint green the aurora casts over the whole sky
    float h = max(d.y, 0.0);
    return vec3(0.002, 0.006, 0.012) * exp(-h * 4.0) + vec3(0.0, 0.006, 0.004) * exp(-h * 2.0);
}

void main() {
    Cam c = getCam();
    vec3 d = camRay(c);
    vec3 eye = c.eye;
    float px = pixelAngle(c);
    float jit = dither();

    vec3 col = vec3(0.0);
    float sky = 0.0;

    // the mountains: march the heightfield
    float t = max(toShore(eye, d), 0.05);
    bool hit = false;
    for (int i = 0; i < 100; i++) {
        vec3 p = eye + d * t;
        float hgt = terrain(p.xz);
        float dh = p.y - hgt;
        if (dh < 0.002 * t) { hit = true; break; }
        if (t > 45.0 || p.y > 3.0) break;
        t += max(dh * 0.6, 0.02 + 0.006 * t);
    }
    // the lake: the plane y = 0 inside the shore
    float tl = d.y < 0.0 ? -eye.y / d.y : 1e9;
    bool lake = tl < t || (!hit && d.y < 0.0);
    // the aurora's light on the land, from above and ahead
    if (lake && tl < 60.0) {
        vec3 p = eye + d * tl;
        // ripples: a slightly bent normal
        vec2 rq = p.xz * 40.0;
        vec3 n = normalize(vec3((noise(vec3(rq, uTime * 0.3)) - 0.5) * 0.04, 1.0, (noise(vec3(rq + 17.0, uTime * 0.3)) - 0.5) * 0.04));
        vec3 r = reflect(d, n);
        float fres = 0.04 + 0.96 * pow(1.0 - max(dot(-d, n), 0.0), 5.0);
        float refl = mix(0.55, 1.0, fres);
        // what the lake mirrors: the mountains (dark) or the sky
        float tr = max(toShore(p, r), 0.05);
        bool rhit = false;
        for (int i = 0; i < 60; i++) {
            vec3 q = p + r * tr;
            float dh = q.y - terrain(q.xz);
            if (dh < 0.003 * tr) { rhit = true; break; }
            if (tr > 45.0 || q.y > 3.0) break;
            tr += max(dh * 0.7, 0.03 + 0.01 * tr);
        }
        if (rhit) col = land(p + r * tr, tl + tr) * refl;
        else col = (aurora(r, jit) + skyGlow(r) + shaderStars(r, px * 1.5) * 0.15) * refl;
    } else if (hit) {
        col = land(eye + d * t, t);
    } else {
        col = aurora(d, jit) + skyGlow(d);
        sky = smoothstep(0.0, 0.03, d.y);
    }
    frag = present(col, sky);
}
