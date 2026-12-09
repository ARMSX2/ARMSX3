// A pulsar: a neutron star turning, its two beams sweeping round off its magnetic poles, which
// sit at an angle to the spin as they do in the sky, flashing each time one sweeps past us, and
// beams white at the core and violet at the edges. Two kinds (uVariant): a slow one, turning
// once every three seconds, its beams two clean lances sweeping round; and a fast one, four turns
// a second, its beams blurred over each frame into cones of light that strobe as they pass. Real
// ones turn from once every few seconds to hundreds of times a second.

void camera(out vec3 eye, out vec3 target, out vec3 up, out float fovy) {
    float a = uSeed + uTime * 0.03;
    float dist = 4.6 - 0.8 * sin(uTime * 0.02 + uSeed);
    eye = vec3(cos(a) * dist, 0.9 + 0.7 * sin(uTime * 0.017 + uSeed), sin(a) * dist);
    target = vec3(0.0);
    up = vec3(0.0, 1.0, 0.0);
    fovy = 52.0;
}

//--main--

vec3 rotAxis(vec3 v, vec3 k, float a) {
    return v * cos(a) + cross(k, v) * sin(a) + k * dot(k, v) * (1.0 - cos(a));
}

void main() {
    Cam c = getCam();
    vec3 d = camRay(c);
    vec3 eye = c.eye;
    float px = pixelAngle(c);

    vec3 spinAxis = normalize(vec3(0.22, 1.0, 0.08));
    float turns = uVariant > 0.5 ? 4.0 : 1.0 / 3.0;
    float spin = uTime * 2.0 * PI * turns;
    // the magnetic axis, 35 degrees off the spin axis, turning round it: four positions across
    // one frame (a thirtieth of a second) for the motion blur
    vec3 side = normalize(cross(spinAxis, vec3(0.0, 0.0, 1.0)));
    vec3 m0 = normalize(spinAxis * cos(0.6) + side * sin(0.6));
    float FRAME_TURN = 2.0 * PI * turns / 30.0;
    // positions across the frame's turn: one is enough for the slow one, the fast one needs eight
    // or its blur breaks into separate lines
    bool fast = uVariant > 0.5;
    int NB = fast ? 8 : 1;
    float bw = 4.0 / float(NB);
    vec3 ms[8];
    for (int k = 0; k < 8; k++) ms[k] = rotAxis(m0, spinAxis, spin - FRAME_TURN * float(k) / 8.0);
    vec3 m = ms[0];

    vec3 acc = vec3(0.0);
    const int N = 72;
    float t0 = max(length(eye) - 3.2, 0.2), t1 = length(eye) + 3.2;
    float dt = (t1 - t0) / float(N);
    float t = t0 + dt * dither();
    float starT = 1e9;
    const float NS = 0.2;
    float b = dot(eye, d), cc = dot(eye, eye) - NS * NS, disc = b * b - cc;
    if (disc > 0.0) starT = -b - sqrt(disc);
    for (int i = 0; i < N; i++) {
        vec3 p = eye + d * t;
        t += dt;
        if (t > starT) break;
        float r = length(p);
        // the beams: narrow cones of light off both poles, averaged over the frame's turn
        float beam = 0.0, core = 0.0;
        for (int k = 0; k < 8; k++) {
            if (k >= NB) break;
            float along = dot(p, ms[k]);
            float perp = length(p - along * ms[k]);
            // thin lances that widen slowly with distance
            float w = (abs(along) * 0.035 + 0.012) * (fast ? 1.8 : 1.0);
            float fall = exp(-abs(along) * 0.3) * smoothstep(NS * 0.8, NS * 1.5, abs(along));
            beam += exp(-(perp * perp) / (w * w)) * fall * bw;
            core += exp(-(perp * perp) / (w * w * 0.12)) * fall * bw;
        }
        float flicker = 0.85 + 0.3 * noise(vec3(r * 3.0 - uTime * 4.0, r * 9.0, 1.0));
        acc += (vec3(0.6, 0.35, 1.0) * beam + vec3(1.0, 0.85, 1.0) * core * 1.5) * 0.25 * flicker * 0.5 * (1.0 + 0.9 * uLevel);
    }
    acc *= dt * 3.0;

    vec3 col = acc;
    float sky = 1.0;
    if (disc > 0.0) {
        // the star itself: white-hot, mottled, its edge a little darker, the poles brighter
        vec3 n = normalize(eye + d * starT);
        float cap = pow(abs(dot(n, m)), 10.0);
        float mu = max(dot(n, -d), 0.0);
        vec3 sn = rotAxis(n, spinAxis, -spin);
        float mott = 0.75 + 0.35 * fbm(sn * 9.0);
        col += vec3(0.82, 0.88, 1.0) * mott * (0.55 + 0.45 * mu) * 1.6 + vec3(0.8, 0.85, 1.0) * cap * 3.0;
        sky = 0.0;
    }
    // the pulse: a flash each time a beam sweeps across us, over the frame's turn
    vec3 toEye = normalize(eye);
    float pulse = 0.0;
    for (int k = 0; k < 8; k++) {
        if (k >= NB) break;
        float a = acos(min(abs(dot(ms[k], toEye)), 1.0));
        pulse += exp(-a * a / 0.02) * 0.25 * bw;
    }
    // the star's glare, spread over at least a pixel
    float off = length(cross(d, -eye)) / length(eye);
    float sig = max(px, 0.004);
    // a blue halo round it, brightening as each beam sweeps past
    float halo = exp(-off * 9.0) * 0.12 + exp(-off * off / 0.004) * 0.25;
    col += vec3(0.35, 0.5, 1.0) * halo * (0.7 + 1.5 * pulse) * sky + vec3(0.7, 0.85, 1.0) * exp(-off * off / (2.0 * sig * sig)) * pulse;
    frag = present(col, sky);
}
