// Deep Space: what every shader starts with, vertex and fragment alike.
// The loader puts "#version 300 es" and the stage's own lines before this.
precision highp float;
precision highp int;
precision highp sampler2D;
precision highp sampler3D;

uniform vec2 uRes;      // this pass's target, in pixels
uniform vec2 uScreen;   // the screen, in pixels
uniform float uTime;    // seconds into the scene
uniform float uPhase;   // 0 to 1 over the scene
uniform float uSeed;    // 0 to 100, new each visit
uniform float uVariant; // which of the scene's variants, when it has them
uniform float uLevel;   // the music, 0 to 1, smoothed
uniform sampler3D uNoise; // four channels of smooth noise, repeating every 32 units

const float PI = 3.14159265;

// ---- noise: a texture lookup each, so whole clouds cost little ----

// Sampled with a smooth curve between texels rather than straight lines: plain linear filtering
// leaves faceted, blocky shapes wherever a scene sharpens the noise's contrast.
vec3 noiseUv(vec3 p) {
    vec3 q = p * 2.0;               // two texels a unit
    vec3 i = floor(q), f = q - i;
    f = f * f * (3.0 - 2.0 * f);
    return (i + f + 0.5) * (1.0 / 64.0);
}
float noise(vec3 p) { return texture(uNoise, noiseUv(p)).r; }
vec4 noise4(vec3 p) { return texture(uNoise, noiseUv(p)); }

const mat3 OCT = mat3(0.00, 0.80, 0.60, -0.80, 0.36, -0.48, -0.60, -0.48, 0.64) * 2.03;

float fbm(vec3 p) {
    float s = 0.0, a = 0.5;
    for (int i = 0; i < 5; i++) { s += a * noise(p); p = OCT * p + vec3(1.7, 9.2, 3.1); a *= 0.5; }
    return s / 0.96875;
}
float fbm3(vec3 p) {
    float s = 0.0, a = 0.5;
    for (int i = 0; i < 3; i++) { s += a * noise(p); p = OCT * p + vec3(5.1, 1.3, 7.7); a *= 0.5; }
    return s / 0.875;
}
vec4 fbm4(vec3 p) {
    vec4 s = vec4(0.0); float a = 0.5;
    for (int i = 0; i < 4; i++) { s += a * noise4(p); p = OCT * p + vec3(3.3, 8.1, 2.9); a *= 0.5; }
    return s / 0.9375;
}
// Ridges where the noise crosses its middle: veins, filaments, cell walls
float ridge(vec3 p) { return 1.0 - abs(noise(p) * 2.0 - 1.0); }
float ridged(vec3 p) {
    float s = 0.0, a = 0.5, w = 1.0;
    for (int i = 0; i < 5; i++) {
        float r = ridge(p);
        r *= r;
        s += a * r * w;
        w = clamp(r * 1.6, 0.0, 1.0);
        p = OCT * p + vec3(4.4, 2.2, 6.6);
        a *= 0.5;
    }
    return s / 0.96875;
}

// ---- integer hashing, exact on every GPU ----

uvec3 pcg3(uvec3 v) {
    v = v * 1664525u + 1013904223u;
    v.x += v.y * v.z; v.y += v.z * v.x; v.z += v.x * v.y;
    v ^= v >> 16u;
    v.x += v.y * v.z; v.y += v.z * v.x; v.z += v.x * v.y;
    return v;
}
vec3 hash3(vec3 p) { return vec3(pcg3(uvec3(ivec3(floor(p)) + 65536))) * (1.0 / 4294967296.0); }
vec3 hash3i(int i, int salt) { return vec3(pcg3(uvec3(uint(i), uint(salt), 7919u))) * (1.0 / 4294967296.0); }

// ---- colour ----

// A black body's colour at a temperature in kelvin, brightest channel 1
vec3 kelvin(float k) {
    float t = clamp(k, 1000.0, 40000.0) / 100.0;
    vec3 c;
    c.r = t <= 66.0 ? 1.0 : clamp(1.292936 * pow(max(t - 60.0, 1.0), -0.1332047592), 0.0, 1.0);
    c.g = t <= 66.0 ? clamp(0.3900816 * log(t) - 0.6318414, 0.0, 1.0) : clamp(1.1298909 * pow(max(t - 60.0, 1.0), -0.0755148492), 0.0, 1.0);
    c.b = t >= 66.0 ? 1.0 : (t <= 19.0 ? 0.0 : clamp(0.5432068 * log(max(t - 10.0, 1.0)) - 1.1962541, 0.0, 1.0));
    return c * c; // to linear light
}
// A star's colour from its B-V colour index
vec3 bvColour(float bv) {
    float k = 4600.0 * (1.0 / (0.92 * bv + 1.7) + 1.0 / (0.92 * bv + 0.62));
    return kelvin(k);
}

// ---- the camera, which each scene gives as camera() ----

void camera(out vec3 eye, out vec3 target, out vec3 up, out float fovy);

struct Cam { vec3 eye; mat3 m; float th; float aspect; };

// fovy is for a 16:9 screen; a narrower one sees as much across and more above and below
Cam getCam() {
    vec3 e, t, u; float f;
    camera(e, t, u, f);
    Cam c;
    vec3 fw = normalize(t - e);
    vec3 r = normalize(cross(fw, u));
    c.eye = e;
    c.m = mat3(r, cross(r, fw), fw);
    c.aspect = uScreen.x / uScreen.y;
    c.th = tan(radians(f) * 0.5);
    if (c.aspect < 16.0 / 9.0) c.th *= (16.0 / 9.0) / c.aspect;
    return c;
}
// A point (or, with w 0, a direction) to clip space, for the passes that draw points
vec4 project(Cam c, vec3 p) {
    vec3 q = (p - c.eye) * c.m;
    return vec4(q.x / (c.th * c.aspect), q.y / c.th, 0.0, q.z);
}
vec4 projectDir(Cam c, vec3 d) {
    vec3 q = d * c.m;
    return vec4(q.x / (c.th * c.aspect), q.y / c.th, 0.0, q.z);
}

// The real sky's frame: x toward the vernal equinox, y to the celestial north pole.
// The Milky Way's north pole and centre, in it:
const vec3 GAL_POLE = vec3(-0.86766, 0.45598, -0.19807);
const vec3 GAL_CENTRE = vec3(-0.05487, -0.48386, -0.87343);
