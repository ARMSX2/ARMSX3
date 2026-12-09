// A wormhole, as the Ellis solution draws it (the one Interstellar's was built on): a sphere
// you can look into, showing the sky of the other end, a different part of the universe with
// a spiral galaxy close by and a glowing nebula, while our own sky is bent round its rim into
// rings of stars. The camera drifts round it and, near the end, slowly in.

void camera(out vec3 eye, out vec3 target, out vec3 up, out float fovy) {
    float a = uSeed + uTime * 0.02;
    float dist = mix(9.0, 4.2, smoothstep(0.2, 1.0, uPhase));
    eye = vec3(cos(a) * dist, 1.2 * sin(uTime * 0.013 + uSeed), sin(a) * dist);
    target = vec3(0.0);
    up = vec3(0.05, 1.0, 0.0);
    fovy = 50.0;
}

//--main--

const float B0 = 1.0; // the throat's radius

vec3 rotAbout(vec3 v, vec3 k, float a) {
    return v * cos(a) + cross(k, v) * sin(a) + k * dot(k, v) * (1.0 - cos(a));
}

// The far end's sky: a face-on spiral galaxy, a nebula and its own stars
vec3 otherSky(vec3 d, float px, vec3 g) {
    vec3 e1 = normalize(cross(g, vec3(0.2, 1.0, 0.1)));
    vec3 e2 = cross(g, e1);
    vec3 col = vec3(0.0);
    float z = dot(d, g);
    if (z > 0.0) {
        vec2 uv = vec2(dot(d, e1), dot(d, e2) * 1.35) / z;
        float r = length(uv) / 0.9;
        float phi = atan(uv.y, uv.x) + uTime * 0.004;
        float arms = pow(max(0.5 + 0.5 * cos(2.0 * (phi - log(r + 1e-3) / 0.28)), 0.0), 4.0);
        float clumps = fbm(vec3(uv * 14.0, 3.0));
        float disk = exp(-r / 0.35) * smoothstep(0.0, 0.12, r);
        float bulge = exp(-r / 0.025) * 0.9 + exp(-r / 0.08) * 0.12;
        float dust = smoothstep(0.35, 0.75, fbm(vec3(uv * 9.0, 7.0))) * pow(max(0.5 + 0.5 * cos(2.0 * (phi - log(r + 1e-3) / 0.28) - 0.5), 0.0), 3.0);
        col += vec3(0.5, 0.65, 1.0) * disk * arms * (0.3 + clumps * clumps * 2.5) * 0.7;
        col += vec3(1.0, 0.8, 0.55) * (bulge + disk * 0.12);
        col *= 1.0 - 0.7 * dust * smoothstep(0.03, 0.2, r);
        col += vec3(1.0, 0.35, 0.5) * disk * arms * smoothstep(0.7, 0.85, fbm3(vec3(uv * 30.0, 1.0))) * 2.0;
    }
    // a nebula across that sky
    vec3 w = d * 2.2 + 11.0;
    float neb = smoothstep(0.45, 0.8, fbm(w + (fbm4(w * 0.6).xyz - 0.5) * 1.6));
    col += mix(vec3(0.9, 0.25, 0.4), vec3(0.2, 0.55, 0.9), fbm3(w * 1.5)) * neb * neb * 0.35;
    col += shaderStars(d.zxy, px) * 1.4;
    return col;
}

void main() {
    Cam c = getCam();
    vec3 d = camRay(c);
    vec3 eye = c.eye;
    float px = pixelAngle(c);
    float D = length(eye);

    vec3 axis = cross(eye, d);
    float b = length(axis); // impact parameter
    axis /= max(b, 1e-6);
    float x = b / B0;
    vec3 col;
    float tClose = -dot(eye, d);
    bool ahead = tClose > 0.0;
    if (ahead && x < 1.0) {
        // through the throat: the other sky, turned inside out and squeezed toward the rim
        float a = PI * x * x * 0.85;
        vec3 out1 = rotAbout(d, axis, a);
        vec3 g = normalize(-eye + (hash3i(int(uSeed), 41) - 0.5) * 2.5);
        col = otherSky(out1, px / max(1.0 - x * x, 0.05), g);
        // the rim, where light circles the throat many times
        float rim = smoothstep(0.86, 1.0, x);
        col = mix(col, col * 0.4 + vec3(0.7, 0.8, 1.0) * 0.08, rim * rim);
    } else {
        // our side: bent round the throat, more the closer it passes
        float bend = ahead || D < 2.0 ? (B0 * B0) / (b * b) * 1.6 : 0.0;
        bend = min(bend, PI);
        vec3 out1 = rotAbout(d, axis, bend);
        col = shaderStars(out1, px * (1.0 + bend)) * 0.6 + milkyWay(out1) * 0.8;
        // the Einstein ring's glow
        col += vec3(0.6, 0.7, 1.0) * exp(-(x - 1.0) * (x - 1.0) / 0.0009) * 0.25 * (ahead ? 1.0 : 0.0);
    }
    frag = present(col * (1.0 + 0.2 * uLevel), 0.0);
}
