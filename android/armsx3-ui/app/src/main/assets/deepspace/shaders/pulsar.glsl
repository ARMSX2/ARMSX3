// A pulsar: a neutron star turning, its two beams sweeping round off its magnetic poles, which
// sit at an angle to the spin as they do in the sky, flashing each time one sweeps past us, and
// the nebula its wind blows (a torus round the equator, as the Crab's and Vela's show). Four
// turns a second, the beams blurred over each frame so the sweep reads as speed rather than a
// strobe; a real one turns from once a second to hundreds of times.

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
    float spin = uTime * 2.0 * PI * 4.0;
    // the magnetic axis, 35 degrees off the spin axis, turning round it: four positions across
    // one frame (a thirtieth of a second) for the motion blur
    vec3 side = normalize(cross(spinAxis, vec3(0.0, 0.0, 1.0)));
    vec3 m0 = normalize(spinAxis * cos(0.6) + side * sin(0.6));
    const float FRAME_TURN = 2.0 * PI * 4.0 / 30.0;
    vec3 ms[4];
    for (int k = 0; k < 4; k++) ms[k] = rotAxis(m0, spinAxis, spin - FRAME_TURN * float(k) / 4.0);
    vec3 m = ms[0];

    vec3 acc = vec3(0.0);
    const int N = 72;
    float t0 = max(length(eye) - 3.2, 0.2), t1 = length(eye) + 3.2;
    float dt = (t1 - t0) / float(N);
    float t = t0 + dt * dither();
    float starT = 1e9;
    float b = dot(eye, d), cc = dot(eye, eye) - 0.08 * 0.08, disc = b * b - cc;
    if (disc > 0.0) starT = -b - sqrt(disc);
    for (int i = 0; i < N; i++) {
        vec3 p = eye + d * t;
        t += dt;
        if (t > starT) break;
        float r = length(p);
        // the beams: narrow cones of light off both poles, averaged over the frame's turn
        float beam = 0.0;
        for (int k = 0; k < 4; k++) {
            float along = dot(p, ms[k]);
            float perp = length(p - along * ms[k]);
            float w = abs(along) * 0.11 + 0.01;
            beam += exp(-(perp * perp) / (w * w)) * exp(-abs(along) * 0.55);
        }
        float flicker = 0.85 + 0.3 * noise(vec3(r * 3.0 - uTime * 4.0, r * 9.0, 1.0));
        acc += vec3(0.55, 0.72, 1.0) * beam * 0.25 * flicker * 0.22 * (1.0 + 0.9 * uLevel);
        // the wind nebula: a torus at the spin equator (no jets: beside the spinning beams a
        // fixed one read as a second beam that had stuck)
        float h = dot(p, spinAxis);
        float rq = length(p - h * spinAxis);
        // as the Crab and Vela show it: thin bright rings of wisps, not a soft cloud
        float ra = (rq - 1.15) / 0.09, rb = (rq - 1.7) / 0.14, th2 = h / 0.16;
        float torus = (exp(-ra * ra) + 0.6 * exp(-rb * rb)) * exp(-th2 * th2);
        float wisp = 1.0 - abs(2.0 * fbm(p * 4.5 + vec3(0.0, uTime * 0.03, 0.0)) - 1.0);
        wisp = wisp * wisp * wisp * wisp;
        acc += vec3(0.4, 0.6, 1.0) * torus * (0.1 + 1.4 * wisp) * 0.09;
    }
    acc *= dt * 3.0;

    vec3 col = acc;
    float sky = 1.0;
    if (disc > 0.0) {
        vec3 n = normalize(eye + d * starT);
        float cap = pow(abs(dot(n, m)), 10.0);
        col += vec3(0.75, 0.88, 1.0) * (1.5 + 6.0 * cap);
        sky = 0.0;
    }
    // the pulse: a flash each time a beam sweeps across us, over the frame's turn
    vec3 toEye = normalize(eye);
    float pulse = 0.0;
    for (int k = 0; k < 4; k++) {
        float a = acos(min(abs(dot(ms[k], toEye)), 1.0));
        pulse += exp(-a * a / 0.02) * 0.25;
    }
    // the star's glare, spread over at least a pixel
    float off = length(cross(d, -eye)) / length(eye);
    float sig = max(px, 0.004);
    col += vec3(0.7, 0.85, 1.0) * (0.02 / (off * off * 400.0 + 0.02) * (0.6 + 3.0 * pulse) + exp(-off * off / (2.0 * sig * sig)) * (0.8 + 2.0 * pulse));
    frag = present(col, sky);
}
