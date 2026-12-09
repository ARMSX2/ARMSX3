// A core-collapse supernova over one scene, as a time-lapse. A red supergiant churns in a few
// giant convection cells; its core gives way, the shock breaks out of the surface (the light
// rises over seconds and fades slower, never a flash), and the debris races out. It cools into
// a remnant like Cassiopeia A: knots and fingers of oxygen (green-teal), sulphur and hydrogen
// (red), torn by the gas mixing as it slows, inside a thin blue shock front, round the neutron
// star left behind, whose wind lights a small blue nebula as the Crab's does.

float swell(float p) { return smoothstep(0.1, 0.17, p); }

void camera(out vec3 eye, out vec3 target, out vec3 up, out float fovy) {
    float a = uSeed + uTime * 0.02;
    float dist = mix(6.0, 21.0, smoothstep(0.12, 0.85, uPhase));
    eye = vec3(cos(a) * dist, dist * (0.15 + 0.1 * sin(uTime * 0.013)), sin(a) * dist);
    target = vec3(0.0);
    up = vec3(0.0, 1.0, 0.0);
    fovy = 48.0;
}

//--main--

void main() {
    Cam c = getCam();
    vec3 d = camRay(c);
    vec3 eye = c.eye;
    float px = pixelAngle(c);
    float P = uPhase;

    float boom = swell(P);                         // the shock reaches the surface
    float light = smoothstep(0.1, 0.16, P) * (1.0 - smoothstep(0.17, 0.42, P)); // the light curve
    float age = smoothstep(0.12, 1.0, P);
    float shellR = 0.9 + 4.3 * (1.0 - pow(1.0 - age, 1.8));
    float shockR = shellR * 1.18;

    vec3 col = vec3(0.0);
    float sky = 1.0;

    // The supergiant, until the debris overruns it
    float starR = 1.0 + 0.03 * sin(uTime * 0.7);
    float b = dot(eye, d), cs = dot(eye, eye) - starR * starR, disc = b * b - cs;
    float starFade = 1.0 - smoothstep(0.13, 0.2, P);
    if (starFade > 0.0) {
        if (disc > 0.0) {
            vec3 n = normalize(eye + d * (-b - sqrt(disc)));
            float mu = max(dot(n, -d), 0.0);
            vec3 q = n * 2.2 + vec3(0.0, uTime * 0.03, 0.0);
            float cells = fbm(q) * 0.7 + fbm(n * 7.0 + uTime * 0.02) * 0.3;
            float limb = pow(mu, 0.8);
            vec3 surf = kelvin(2300.0 + 1100.0 * cells) * (0.08 + 0.9 * cells * cells * cells) * limb * 0.9;
            surf = mix(surf, kelvin(12000.0) * 3.0, boom);
            // its edge, soft over a pixel
            float edge = smoothstep(0.0, px * 2.5, sqrt(disc) / length(eye));
            col += surf * edge * starFade;
            sky = 1.0 - edge * starFade;
        }
        // its glow
        float off = length(cross(d, -eye)) / length(eye);
        col += mix(vec3(1.0, 0.4, 0.15), vec3(0.75, 0.85, 1.0), boom) * 0.002 / (off * off + 0.002) * 0.12 * starFade;
    }

    // The debris: stepped through the shock front's sphere
    if (P > 0.12) {
        float R = shockR * 1.06;
        float cc = dot(eye, eye) - R * R;
        float dd = b * b - cc;
        if (dd > 0.0) {
            float s = sqrt(dd);
            float t0 = max(-b - s, 0.0), t1 = -b + s;
            const int N = 64;
            float dt = (t1 - t0) / float(N);
            float t = t0 + dt * dither();
            vec3 acc = vec3(0.0);
            for (int i = 0; i < N; i++) {
                vec3 p = eye + d * t;
                t += dt;
                float r = length(p);
                vec3 n = p / max(r, 1e-3);
                float lump = 1.0 + 0.4 * (noise(n * 1.6 + uSeed * 3.0) - 0.5);
                float x = r / (shellR * lump);
                // fingers and knots: ridged noise on the sphere, stretched outward
                vec3 q = p / shellR;
                float fingers = ridged(q * 3.2 + n * 1.5 + uSeed);
                float kn = noise(q * 9.0 + uSeed);
                // thin bright filaments, as the X-ray images show it, not soft clouds
                float fil = smoothstep(0.68, 0.97, fingers);
                float knots = fil * fil * (0.2 + 2.6 * kn * kn * kn);
                float sx = (x - 1.0) / (x < 1.0 ? 0.12 : 0.05);
                float shell = exp(-sx * sx);
                float inner = smoothstep(1.0, 0.3, x) * 0.35;
                float ej = (shell + inner * 0.4) * knots;
                // each element where the mixing left it, in Cas A's colours: silicon and sulphur
                // orange-gold, calcium and oxygen yellow-green, iron magenta, the rest violet
                vec4 mixn = noise4(n * 2.4 + q * 0.8 + 9.0);
                vec3 e = vec3(0.55, 0.28, 1.0);
                e = mix(e, vec3(1.0, 0.42, 0.08), smoothstep(0.36, 0.48, mixn.x));
                e = mix(e, vec3(0.78, 1.0, 0.3), smoothstep(0.5, 0.62, mixn.y));
                e = mix(e, vec3(1.0, 0.15, 0.85), smoothstep(0.6, 0.72, mixn.z));
                // hot and blue-white while young, its colours as it cools
                e = mix(vec3(0.85, 0.9, 1.0) * 2.0, e, smoothstep(0.15, 0.45, P));
                // the forward shock: a thin, faint blue skin
                float sk = (r / lump - shockR) / (0.03 * shockR);
                // the forward shock: electric blue filaments
                float wisp = ridge(n * 9.0 + 5.0) * 0.7 + 0.3 * ridge(n * 23.0 + 2.0);
                float shock = exp(-sk * sk) * pow(wisp, 6.0);
                // the pulsar wind nebula, late
                float pwn = exp(-r * r / 0.35) * smoothstep(0.35, 0.7, P) * (0.4 + fbm3(p * 4.0));
                // a dim violet haze inside, the hot gas between the filaments
                float haze = smoothstep(1.05, 0.5, x) * 0.05 * (0.5 + kn);
                acc += e * ej * 0.8 + vec3(0.15, 0.5, 1.0) * shock * 0.2 + vec3(0.35, 0.55, 1.0) * pwn * 0.12
                     + vec3(0.3, 0.16, 0.5) * haze * 0.5 * smoothstep(0.2, 0.4, P);
            }
            col += acc * dt * (3.2 / shellR) * (1.0 + 0.25 * uLevel) * mix(4.0, 1.0, smoothstep(0.15, 0.4, P));
        }
        // the neutron star
        float off = length(cross(d, -eye)) / length(eye);
        float sig = max(px, 0.0015);
        col += vec3(0.7, 0.85, 1.0) * exp(-off * off / (2.0 * sig * sig)) * smoothstep(0.3, 0.45, P) * 1.5;
    }

    // The explosion's light: a glow that swells over the scene and fades, not a flash
    float off = length(cross(d, -eye)) / length(eye);
    col += vec3(0.85, 0.9, 1.0) * light * (0.004 / (off * off + 0.004) * 1.2 + 0.15 * exp(-off * 8.0));
    frag = present(col, sky);
}
