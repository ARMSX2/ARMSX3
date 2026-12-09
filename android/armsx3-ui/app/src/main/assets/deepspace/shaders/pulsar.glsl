// A pulsar: a neutron star turning, its two beams sweeping round off its magnetic poles, which
// sit at an angle to the spin as they do in the sky, the dipole field's lines looping between
// the poles, and the nebula its wind blows (a torus round the equator, jets along the spin, as
// the Crab's and Vela's show). Slowed: a real one turns from once a second to hundreds of times.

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
    float spin = uTime * 2.0 * PI * 0.2;
    // the magnetic axis, 35 degrees off the spin axis, turning round it
    vec3 side = normalize(cross(spinAxis, vec3(0.0, 0.0, 1.0)));
    vec3 m = rotAxis(normalize(spinAxis * cos(0.6) + side * sin(0.6)), spinAxis, spin);
    vec3 e1 = normalize(cross(m, vec3(0.3, 0.1, 1.0)));
    vec3 e2 = cross(m, e1);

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
        // the beams: narrow cones of light off both poles
        float along = dot(p, m);
        float perp = length(p - along * m);
        float w = abs(along) * 0.11 + 0.01;
        float beam = exp(-(perp * perp) / (w * w)) * exp(-abs(along) * 0.55);
        float flicker = 0.85 + 0.3 * noise(vec3(along * 3.0 - uTime * 4.0, perp * 9.0, 1.0));
        acc += vec3(0.55, 0.72, 1.0) * beam * flicker * 0.22 * (1.0 + 0.9 * uLevel);
        // field lines: r = L sin^2(theta) round the magnetic axis
        float cth = along / max(r, 1e-3);
        float s2 = max(1.0 - cth * cth, 1e-3);
        float L = r / s2;
        float az = atan(dot(p, e2), dot(p, e1));
        float lines = 0.0;
        for (int j = 0; j < 3; j++) {
            float Lj = 0.55 + float(j) * 0.5;
            float dl = (L - Lj) / 0.028;
            lines += exp(-dl * dl);
        }
        float spokes = pow(max(0.5 + 0.5 * cos(az * 5.0), 0.0), 40.0);
        acc += vec3(0.6, 0.42, 1.0) * lines * spokes * exp(-r * 0.9) * 0.22;
        // the wind nebula: a torus at the spin equator and faint jets along the spin
        float h = dot(p, spinAxis);
        float rq = length(p - h * spinAxis);
        float tq = (rq - 1.4) / 0.45, th2 = h / 0.22;
        float torus = exp(-tq * tq - th2 * th2);
        float jr = rq / (0.06 + 0.05 * abs(h));
        float jet = exp(-jr * jr) * smoothstep(2.6, 0.3, abs(h));
        float tex = fbm(p * 2.2 + vec3(0.0, uTime * 0.02, 0.0));
        acc += vec3(0.35, 0.55, 1.0) * torus * tex * tex * 0.07 + vec3(0.6, 0.7, 1.0) * jet * tex * 0.12;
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
    // the star's glare, spread over at least a pixel
    float off = length(cross(d, -eye)) / length(eye);
    float sig = max(px, 0.004);
    col += vec3(0.7, 0.85, 1.0) * (0.02 / (off * off * 400.0 + 0.02) * 0.6 + exp(-off * off / (2.0 * sig * sig)) * 0.8);
    frag = present(col, sky);
}
