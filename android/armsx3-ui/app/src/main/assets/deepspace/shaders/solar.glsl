// The Solar System today: the eight planets where they really are right now (from JPL's orbital
// elements, worked out when the scene starts), then running forward, a few days a second, each
// at its own pace round the Sun. Distances are squeezed (by their square root) and the planets
// drawn far larger than they are, or the whole would be empty space with specks.

uniform vec4 uPlanet[8]; // where each is: x, y, z, and its drawn radius
uniform vec4 uOrbit[8];  // its orbit's drawn radius, its pace (radians a day), its angle today

void camera(out vec3 eye, out vec3 target, out vec3 up, out float fovy) {
    float a = uSeed + uTime * 0.025;
    // wide over the whole, then swinging in over the inner planets, then out again
    float zoom = 0.5 - 0.5 * cos(uPhase * 2.0 * PI);
    float dist = mix(26.0, 9.0, zoom);
    float el = mix(0.62, 0.32, zoom);
    eye = vec3(cos(a) * cos(el), sin(el), sin(a) * cos(el)) * dist;
    target = vec3(0.0);
    up = vec3(0.0, 1.0, 0.0);
    fovy = 50.0;
}

//--main--

uniform sampler2D uSun, uP0, uP1, uP2, uP3, uP4, uP5, uP6, uP7, uRing;

const float DAYS_PER_SECOND = 3.0;
const float SUN_R = 0.62;

vec3 toLinear(vec3 c) { return c * c * (0.3 + 0.7 * c); }

vec3 planetPos(int i) {
    vec4 o = uOrbit[i];
    float a = o.z + o.y * uTime * DAYS_PER_SECOND;
    return vec3(cos(a) * o.x, uPlanet[i].y, sin(a) * o.x);
}

vec3 mapAt(int i, vec2 uv, float lod) {
    if (i == 0) return textureLod(uP0, uv, lod).rgb;
    if (i == 1) return textureLod(uP1, uv, lod).rgb;
    if (i == 2) return textureLod(uP2, uv, lod).rgb;
    if (i == 3) return textureLod(uP3, uv, lod).rgb;
    if (i == 4) return textureLod(uP4, uv, lod).rgb;
    if (i == 5) return textureLod(uP5, uv, lod).rgb;
    if (i == 6) return textureLod(uP6, uv, lod).rgb;
    return textureLod(uP7, uv, lod).rgb;
}

vec2 sphereUv(vec3 n, float spin) {
    float lon = atan(n.z, n.x) + spin;
    return vec2(fract(0.5 - lon / (2.0 * PI)), 0.5 - asin(clamp(n.y, -1.0, 1.0)) / PI);
}

void main() {
    Cam c = getCam();
    vec3 d = camRay(c);
    vec3 eye = c.eye;
    float px = pixelAngle(c);

    vec3 col = vec3(0.0);
    float cover = 0.0;
    float tBest = 1e9;

    // the Sun
    {
        float b = dot(eye, d), cc = dot(eye, eye) - SUN_R * SUN_R, disc = b * b - cc;
        float rayR = length(cross(eye, d));
        if (disc > 0.0) {
            float t = -b - sqrt(disc);
            vec3 n = normalize(eye + d * t);
            float mu = max(dot(n, -d), 0.0);
            float lod = log2(max(326.0 * px * t / SUN_R, 1.0));
            vec3 s = toLinear(textureLod(uSun, sphereUv(n, uTime * 0.01), lod).rgb);
            col = s * s * vec3(1.0, 0.62, 0.3) * (0.3 + 0.7 * sqrt(mu)) * 1.1;
            cover = smoothstep(0.0, px * 1.5 * length(eye), SUN_R - rayR);
            col *= cover;
            tBest = t;
        }
        float h = max(rayR - SUN_R, 0.0);
        if (-b > 0.0) col += vec3(1.0, 0.6, 0.3) * (exp(-h / 0.12) * 0.5 + exp(-h / 0.9) * 0.08) * (1.0 - cover);
    }

    // the orbits: thin rings on the plane of the planets' paths
    if (abs(d.y) > 1e-4) {
        float tp = -eye.y / d.y;
        if (tp > 0.0 && tp < tBest) {
            vec3 p = eye + d * tp;
            float r = length(p.xz);
            float w = px * tp * 1.1 / max(abs(d.y), 0.15); // a pixel's width there, slanted
            float lines = 0.0;
            for (int i = 0; i < 8; i++) {
                float dr = (r - uOrbit[i].x) / max(w, 0.004);
                lines += exp(-dr * dr) * min(0.004 / max(w, 0.004), 1.0) * 1.0;
            }
            col += vec3(0.35, 0.55, 0.9) * lines * 0.22;
        }
    }

    // the planets
    for (int i = 0; i < 8; i++) {
        vec3 pc = planetPos(i);
        float R = uPlanet[i].w;
        vec3 oc = eye - pc;
        float b = dot(oc, d), cc = dot(oc, oc) - R * R, disc = b * b - cc;
        // a planet never shrinks below a soft dot, so none of them flicker away when small
        float rayR = length(cross(oc, d));
        float t0 = -b;
        if (t0 <= 0.0 || t0 > tBest) continue;
        vec3 L = normalize(-pc);
        if (disc > 0.0) {
            float t = -b - sqrt(disc);
            vec3 p = oc + d * t;
            vec3 n = p / R;
            float lod = log2(max(326.0 * px * t / R, 1.0));
            vec3 alb = toLinear(mapAt(i, sphereUv(n, uTime * 0.05 * (i < 4 ? 0.5 : 1.5)), lod));
            float lit = max((dot(n, L) + 0.05) / 1.05, 0.0);
            vec3 pcol = alb * lit * 0.95 + alb * 0.012;
            float a = smoothstep(0.0, px * 1.5 * t0, R - rayR);
            col = mix(col, pcol, a);
            cover = max(cover, a);
            tBest = t;
        }
        // a glint so the small ones read from afar
        float sig = max(px * t0 * 1.2, R);
        float g = exp(-rayR * rayR / (2.0 * sig * sig)) * smoothstep(0.0, 0.004, px * t0 - R * 0.3);
        col += toLinear(mapAt(i, vec2(0.3, 0.5), 8.0)) * g * 0.35;
        // Saturn's rings
        if (i == 5) {
            float tr = -oc.y / (abs(d.y) > 1e-5 ? d.y : 1e-5);
            vec3 q = oc + d * tr;
            float rr = length(q) / R;
            if (tr > 0.0 && rr > 1.24 && rr < 2.27 && tr < tBest + R * 3.0) {
                vec4 rt = textureLod(uRing, vec2((rr - 1.24) / 1.03, 0.5), 0.0);
                float a = rt.a * 0.9 * (tr < tBest ? 1.0 : 0.0);
                col = mix(col, toLinear(rt.rgb) * 0.9, a);
                cover = max(cover, a);
            }
        }
    }
    frag = present(col * (1.0 + 0.15 * uLevel), 1.0 - cover);
}
