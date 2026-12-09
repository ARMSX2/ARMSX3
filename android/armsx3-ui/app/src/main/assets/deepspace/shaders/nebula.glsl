// An emission nebula: a cloud of gas lit from inside by a cluster of young hot stars. Their
// light strips the hydrogen's electrons, and it glows red (H-alpha) where they come back; close
// to the stars oxygen glows teal too. The edges facing the stars are bright fronts, eaten into
// pillars and wisps; cold dust in front shows as dark lanes, reddening what is behind it.

void camera(out vec3 eye, out vec3 target, out vec3 up, out float fovy) {
    float a = uSeed * 1.7 + uTime * 0.01;
    float dist = 9.5 - 2.5 * smoothstep(0.0, 1.0, uPhase);
    float el = 0.25 * sin(uSeed + uTime * 0.007);
    eye = vec3(cos(a) * cos(el), sin(el), sin(a) * cos(el)) * dist;
    target = vec3(0.4 * sin(uTime * 0.011), 0.2 * sin(uTime * 0.009), 0.0);
    up = vec3(0.1 * sin(uSeed), 1.0, 0.0);
    fovy = 50.0;
}

//--main--

const float R = 4.2;

// The gas: a lumpy cloud, hollowed round the cluster by its wind, with ridged fronts
void gas(vec3 p, out float dens, out float front, out float dust, out float oiii) {
    vec3 w = p + (fbm4(p * 0.32 + uSeed).xyz - 0.5) * 2.6;
    float r = length(p);
    float shell = smoothstep(1.0, 2.3, r) * smoothstep(R, R * 0.6, r);
    float body = fbm(w * 0.55) * 0.62 + fbm(w * 1.7 + 3.0) * 0.38;
    dens = max(body - 0.47, 0.0) * shell * 4.0;
    float rid = ridged(w * 1.4 + 7.0);
    front = dens * smoothstep(0.62, 0.92, rid);
    dust = max(fbm3(w * 1.3 + 21.0) - 0.5, 0.0) * smoothstep(R, R * 0.6, r) * smoothstep(1.0, 2.2, r) * 4.0;
    oiii = smoothstep(2.7, 1.7, r);
}

void main() {
    Cam c = getCam();
    vec3 d = camRay(c);
    vec3 ro = c.eye;
    // through the cloud's sphere
    float b = dot(ro, d);
    float h = b * b - dot(ro, ro) + R * R;
    vec3 acc = vec3(0.0);
    vec3 trans = vec3(1.0);
    if (h > 0.0) {
        float s = sqrt(h);
        float t0 = max(-b - s, 0.0), t1 = -b + s;
        const int N = 64;
        float dt = (t1 - t0) / float(N);
        float t = t0 + dt * dither();
        for (int i = 0; i < N; i++) {
            vec3 p = ro + d * t;
            t += dt;
            float dens, front, dust, oiii;
            gas(p, dens, front, dust, oiii);
            if (dens + dust > 0.001) {
                float lit = 1.0 / (1.0 + dot(p, p) * 0.1);
                vec3 ha = vec3(1.0, 0.16, 0.22);
                vec3 o3 = vec3(0.15, 0.85, 0.8);
                vec3 s2 = vec3(1.0, 0.6, 0.25);
                float d15 = dens * sqrt(dens) * 1.6;
                vec3 e = ha * (d15 * 0.6 + front * 5.0) * lit * (1.0 - 0.6 * oiii)
                       + o3 * oiii * (d15 * 2.6 + front * 0.6) * lit
                       + s2 * front * 0.6 * (1.0 - oiii) * lit;
                // starlight scattered off the dust, blue
                e += vec3(0.35, 0.5, 0.9) * dust * lit * 0.35;
                acc += trans * e * dt * 0.16;
                trans *= exp(-(vec3(0.9, 1.05, 1.25) * dust * 2.4 + dens * 0.3) * dt);
            }
            if (trans.g < 0.01) break;
        }
    }
    // the cluster that lights it: a few blue-white stars near the middle
    vec3 stars = vec3(0.0);
    float px = pixelAngle(c);
    for (int k = 0; k < 7; k++) {
        vec3 sp = (hash3i(k, 11) - 0.5) * 1.3;
        vec3 to = sp - ro;
        float along = dot(to, d);
        if (along <= 0.0) continue;
        float ang = length(to - d * along) / along;
        float sig = max(px * 0.8, 0.0006);
        float bright = 0.6 + 2.5 * hash3i(k, 5).x;
        stars += vec3(0.75, 0.85, 1.0) * bright * (0.0006 * 0.0006 / (sig * sig) * exp(-ang * ang / (2.0 * sig * sig)) * 6.0 + 0.0009 / (ang * ang * 900.0 + 0.0009) * 0.08);
    }
    // the cluster sits inside: dimmed by what is in front of it
    vec3 col = acc * (1.0 + 0.2 * uLevel) + stars * trans;
    frag = present(col * 1.3, dot(trans, vec3(0.3, 0.4, 0.3)));
}
