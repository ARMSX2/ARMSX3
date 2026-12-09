// One galaxy of the cosmic web, made up here from its index: scattered through the volume the
// camera is looking at and as bright as the web is dense where it lands, so the galaxies trace
// the same filaments, clusters and walls the glow does. Some are the Great Wall's quasars, and
// a few the Local Group's dwarf galaxies. Mly.
uniform float uFade;
uniform float uGain;
out vec3 vCol;

void main() {
    Cam c = getCam();
    int id = gl_VertexID;
    vec3 h = hash3i(id, 1), h2 = hash3i(id, 2);
    float P = uPhase;
    float D = length(c.eye);
    vec3 p;
    vec3 col = vec3(1.0, 0.92, 0.82);
    float gain = 0.0;
    if (h.x < 0.01) {
        // the Local Group's dwarf galaxies, round the Milky Way and Andromeda
        vec3 host = h2.y < 0.5 ? vec3(0.0) : skyDir(10.68, 41.27) * 2.54;
        vec3 k = hash3i(id, 8) - 0.5;
        p = host + normalize(k + 1e-4) * (0.06 + 0.6 * h.y * h.y);
        gain = 0.8 * lgLook(P);
    } else {
        // somewhere in a ball round what the camera looks at, as many in each step out as in the
        // last, and kept only as far as the web is dense there
        vec3 fw = c.m[2];
        vec3 centre = c.eye + fw * D * 0.9;
        float r = D * 1.6 * pow(h.y, 0.6);
        vec3 dir = normalize(hash3i(id, 3) - 0.5 + 1e-4);
        p = centre + dir * r;
        // the population of galaxies only changes slowly, not every frame: snap the ball's
        // centre to a coarse grid of its own size so they stay put as the camera moves
        vec3 f = web(p, D);
        float dens = f.x + 0.15 * f.y + 1.5 * f.z;
        float z = length(p) / 14000.0;
        col = mix(vec3(0.9, 0.93, 1.0), vec3(1.0, 0.65, 0.42), clamp(z * 0.6, 0.0, 1.0));
        gain = smoothstep(0.04, 0.3, dens) / (1.0 + z * z) * smoothstep(8.0, 60.0, D);
        // the Great Wall's quasars: rare, blue-white, bright
        vec3 wc = wallCentre();
        if (h2.y < 0.02 && length(p - wc) < 7000.0 && wallLook(P) > 0.0) { col = vec3(0.6, 0.8, 1.0) * 3.0; gain = 1.0; }
    }
    vec4 clip = project(c, p);
    gl_Position = clip;
    float dist = length(p - c.eye);
    float b = clamp(D * D / (dist * dist) * 0.3, 0.0, 1.0);
    gl_PointSize = (1.3 + 1.7 * b) * uScreen.y / 1080.0;
    vCol = col * (0.08 + 0.4 * b) * gain * uGain * uFade * (0.4 + 0.6 * h2.z);
    if (clip.w <= 0.0) vCol = vec3(0.0);
}
