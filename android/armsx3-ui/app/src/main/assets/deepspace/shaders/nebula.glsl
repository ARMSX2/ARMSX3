// An emission nebula: a cloud of gas lit from inside by a cluster of young hot stars. Their
// light strips the hydrogen's electrons, and it glows red (H-alpha) where they come back; close
// to the stars oxygen glows teal too. The edges facing the stars are bright fronts, eaten into
// pillars and wisps; cold dust in front shows as dark lanes, reddening what is behind it.
// Coloured as deep images show Orion's: a magenta-pink heart, white round the stars, and veils of
// blue-violet starlight scattered off dust at the edges.
// The second kind (uVariant 1): a planetary nebula, as the Butterfly: a dying star's two lobes of
// gas blown out either side of a dark dust waist, white and lavender inside, pink walls, and
// orange filaments fraying off their edges.

void camera(out vec3 eye, out vec3 target, out vec3 up, out float fovy) {
    float a = uSeed * 1.7 + uTime * 0.01;
    float dist = 9.5 - 2.5 * smoothstep(0.0, 1.0, uPhase) + (uVariant > 0.5 ? 2.5 : 0.0);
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

bool bipolar() { return uVariant > 0.5; }
const vec3 LOBE = vec3(0.7, 0.62, 0.3);

void lobes(vec3 p, out float dens, out float front, out float dust, out float inner, out float edge) {
    vec3 ax = normalize(LOBE);
    vec3 w = p + (fbm4(p * 0.45 + uSeed).xyz - 0.5) * 1.5;
    float z = dot(w, ax), az = abs(z);
    float rho = length(w - ax * z);
    // an hourglass, flaring from the waist and fraying open at the ends
    float rl = 0.15 + 1.25 * sqrt(min(az, 3.6) / 3.6);
    float wall = exp(-(rho - rl) * (rho - rl) / 0.06);
    float fill = smoothstep(rl, rl * 0.35, rho) * 0.12;
    float lumps = smoothstep(0.3, 0.75, fbm(w * 1.3 + 4.0)) * 1.2 + 0.1;
    float ends = smoothstep(4.0, 3.0, az);
    dens = (wall + fill) * lumps * ends;
    front = wall * smoothstep(0.58, 0.9, ridged(w * 1.7 + 7.0)) * ends;
    inner = smoothstep(rl * 0.95, rl * 0.3, rho) * ends;
    edge = smoothstep(0.5, 0.8, fbm(w * 2.3 + 9.0)) * exp(-(rho - rl * 1.25) * (rho - rl * 1.25) / 0.08) * ends;
    // the waist: a dark torus of dust round the star
    float pz = dot(p, ax), pr = length(p - ax * pz);
    dust = exp(-pz * pz / 0.12) * exp(-(pr - 0.55) * (pr - 0.55) / 0.1) * 3.0
         + max(fbm3(w * 1.6 + 21.0) - 0.62, 0.0) * wall * 2.0;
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
            if (bipolar()) {
                float inner, edge;
                lobes(p, dens, front, dust, inner, edge);
                if (dens + dust > 0.001) {
                    float d15 = dens * sqrt(dens);
                    vec3 e = vec3(0.92, 0.86, 1.0) * inner * inner * (d15 * 4.0 + front * 3.0)                // hot inside: white, lavender
                           + vec3(1.0, 0.28, 0.6) * (d15 * 0.6 + front * 2.4) * (1.0 - inner * 0.7) // pink walls
                           + vec3(1.0, 0.38, 0.06) * (edge * 2.2 + front * 0.9 * (1.0 - inner))      // orange fraying edges
                           + vec3(0.2, 0.75, 0.7) * inner * front * 0.6;                // teal where it is hottest
                    acc += trans * e * dt * 0.12;
                    trans *= exp(-(vec3(0.9, 1.05, 1.25) * dust * 2.4 + dens * 0.25) * dt);
                }
                if (trans.g < 0.01) break;
                continue;
            }
            gas(p, dens, front, dust, oiii);
            if (dens + dust > 0.001) {
                float lit = 1.0 / (1.0 + dot(p, p) * 0.1);
                vec3 ha = vec3(1.0, 0.12, 0.42);   // hydrogen: magenta-pink
                vec3 o3 = vec3(1.0, 0.82, 0.95);   // round the stars: near white
                vec3 s2 = vec3(1.0, 0.5, 0.6);
                float d15 = dens * sqrt(dens) * 1.6;
                float r = length(p);
                vec3 e = ha * (d15 * 1.0 + front * 6.0) * lit * (1.0 - 0.5 * oiii * oiii * oiii)
                       + o3 * oiii * oiii * oiii * (d15 * 2.2 + front * 0.8) * lit
                       + s2 * front * 0.5 * (1.0 - oiii) * lit;
                // the outer veils: blue-violet starlight scattered off thin gas and dust
                float veil = smoothstep(2.4, 3.6, r);
                e = mix(e, vec3(0.42, 0.45, 1.0) * (d15 * 1.4 + front * 2.0) * lit, veil * 0.75);
                e += vec3(0.4, 0.45, 1.0) * dust * lit * 0.5;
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
    frag = present(col * (bipolar() ? 1.3 : 1.7), dot(trans, vec3(0.3, 0.4, 0.3)));
}
