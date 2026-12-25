// What flies: long burning arcs thrown from where the planets touch, and the dust and embers of
// both as they come apart. Worked out from the vertex number, so there is nothing to store.
uniform float uFade;
uniform float uGain;
uniform sampler2D uMeshDepth;
out vec3 vCol;

const int TRAIL = 200, ARCS = 60, KICK = 80, KICKS = 96; // KICKS: 24 pieces for each of four beats

void main() {
    gl_Position = vec4(2.0, 2.0, 0.0, 1.0);
    gl_PointSize = 1.0;
    vCol = vec3(0.0);
    float T = now(), A = T - TOUCH;
    if (A <= 0.0 || swallowed()) return;
    vec3 p, col; float size;
    Cam c = getCam();
    float px = uRes.y / 600.0, D = apart();
    if (gl_VertexID < TRAIL * ARCS) {
        int piece = gl_VertexID / TRAIL, k = gl_VertexID % TRAIL;
        vec3 h0 = hash3i(piece, 11);
        float life = 7.0 + 5.0 * h0.x, since = A - h0.y * 5.0;
        if (since < 0.0) return;
        int turnNo = int(floor(since / life));
        float t = since - float(turnNo) * life;
        vec3 h = hash3i(piece, 100 + turnNo), g = hash3i(piece, 300 + turnNo);
        // out from the ring where they meet, slowing, bending back a little
        float f = h.x * 2.0 * PI, fk = float(k) / float(TRAIL - 1);
        float s = t - fk * (0.5 + 0.9 * g.y) * smoothstep(0.0, 1.5, t);
        if (s < 0.0) return;
        vec3 out_ = vec3((h.y - 0.5) * 1.5, cos(f), sin(f));
        float go = s / (1.0 + 0.16 * s);
        p = contact() + vec3(0.0, cos(f), sin(f)) * 0.25 + out_ * go * (0.35 + 0.65 * g.x) - vec3(out_.x, 0.0, 0.0) * go * go * 0.03;
        float die = 1.0 - smoothstep(life * 0.55, life * 0.95, t);
        size = k == 0 ? 5.5 : mix(4.2, 1.6, fk);
        col = (k == 0 ? vec3(1.0, 0.72, 0.42) : mix(vec3(1.0, 0.5, 0.18), vec3(0.5, 0.14, 0.06), fk) * 0.26 * (1.0 - fk) * (1.0 - fk)) * die;
    } else if (gl_VertexID < TRAIL * ARCS + KICK * KICKS) {
        // a strong beat throws a handful of its own, fast and short-lived
        int id = gl_VertexID - TRAIL * ARCS, piece = id / KICK, k = id % KICK;
        float at = uBeats[piece & 3], t = uTime - at;
        if (at < TOUCH || t < 0.0 || t > 2.6) return;
        vec3 h = hash3i(piece, int(at * 8.0)), g = hash3i(piece, int(at * 8.0) + 1);
        float f = h.x * 2.0 * PI, fk = float(k) / float(KICK - 1);
        float s = max(t - fk * 0.30 * smoothstep(0.0, 0.5, t), 0.0);
        float go = s / (1.0 + 0.45 * s);
        p = contact() + vec3(0.0, cos(f), sin(f)) * 0.2 + vec3((h.y - 0.5) * 1.3, cos(f), sin(f)) * go * (1.1 + 1.3 * g.x);
        float die = 1.0 - smoothstep(1.0, 2.5, t);
        size = k == 0 ? 6.5 : mix(4.6, 1.5, fk);
        col = (k == 0 ? vec3(1.0, 0.80, 0.52) : mix(vec3(1.0, 0.56, 0.22), vec3(0.6, 0.16, 0.06), fk) * 0.34 * (1.0 - fk)) * die;
    } else {
        int i = gl_VertexID - TRAIL * ARCS - KICK * KICKS;
        vec3 h = hash3i(i, 21), g = hash3i(i, 22);
        float z = h.x * 2.0 - 1.0, f = h.y * 2.0 * PI, side = (i & 1) == 0 ? 1.0 : -1.0;
        vec3 n = vec3(z, sqrt(max(1.0 - z * z, 0.0)) * vec2(cos(f), sin(f)));
        float t = A - 0.3 - 8.5 * pow(acos(clamp(n.x * side, -1.0, 1.0)) / PI, 1.1) - 3.5 * h.z;
        if (t < 0.0) return;
        float go = t / (1.0 + 0.09 * t);
        p = vec3(side > 0.0 ? 0.0 : D, 0.0, 0.0) + n * 0.97 + normalize(n + (g - 0.5) * 1.6) * go * (0.05 + 0.34 * g.x * g.x);
        size = 1.3 + 1.6 * g.y * g.y;
        float twinkle = 0.65 + 0.35 * sin(uTime * (2.0 + 4.0 * g.z) + h.x * 40.0);
        col = mix(vec3(1.0, 0.48, 0.16), vec3(0.42, 0.20, 0.13), smoothstep(0.0, 9.0, t)) * twinkle * 0.55 * smoothstep(0.0, 0.6, t);
    }
    p = mix(p, contact(), drawnIn());
    vec4 q = project(c, p);
    if (q.w < 0.1 || masked(c.eye, normalize(p - c.eye))) return;
    vec2 uv = q.xy / q.w * 0.5 + 0.5;
    if (viewZ(textureLod(uMeshDepth, uv, 0.0).r) < q.w - 0.03) return;
    gl_Position = q;
    gl_PointSize = clamp(size * px * 3.6 / q.w, 1.2, 26.0 * px);
    vCol = col * (0.8 + 0.5 * uLevel) * uFade * uGain;
}
