// A star of the two colliding galaxies, coloured as deep images show a spiral: a big warm
// white-pink core, arms pink-red with star-forming knots on the inside and blue further out,
// faint gold between them. aInfo.x: 0 bulge, 1 between the arms, 2 a star-forming knot,
// 3 an arm; aInfo.y how far out it started (0 to 1).
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec2 aInfo;
uniform float uFade;
uniform float uGain;
uniform vec4 uCore0, uCore1;
out vec3 vCol;

void main() {
    Cam c = getCam();
    vec4 clip = project(c, aPos);
    gl_Position = clip;
    float k = aInfo.x, r = aInfo.y;
    vec3 h = hash3i(gl_VertexID, 61);
    vec3 col;
    float b, size = 1.0;
    if (k < 0.5) {
        col = mix(vec3(1.0, 0.86, 0.8), vec3(1.0, 0.7, 0.75), h.x);
        b = 0.5;
        // a few big soft ones: the core's glow
        if (h.y < 0.04) { size = 9.0; b = 0.05; }
    } else if (k < 1.5) {
        col = vec3(1.0, 0.76, 0.5);
        b = 0.18;
    } else if (k < 2.5) {
        col = h.x < 0.6 ? vec3(1.0, 0.32, 0.6) : vec3(0.72, 0.38, 1.0);
        b = 1.2;
        size = 1.3;
    } else {
        col = mix(vec3(1.0, 0.42, 0.42), vec3(0.4, 0.62, 1.0), smoothstep(0.35, 0.75, r + 0.15 * (h.x - 0.5)));
        b = 0.55 + 0.6 * h.y * h.y;
    }
    // closer to a core, the more stars pile up: dim each so the cores glow rather than clip
    float d0 = length(aPos - uCore0.xyz), d1 = length(aPos - uCore1.xyz);
    float crowd = 1.0 / (1.0 + 1.2 / (min(d0, d1) * min(d0, d1) + 0.05));
    b *= k < 0.5 ? 1.0 : (0.35 + 0.65 * crowd);
    // the tides light up star formation once the galaxies have met
    if (k > 1.5 && k < 2.5) b *= 1.0 + 1.0 * smoothstep(0.3, 0.6, uPhase);
    float dist = max(clip.w, 0.1);
    // small and sharp, so the stars sparkle instead of smearing into a fog
    gl_PointSize = clamp(30.0 / dist, 2.5, 6.0) * size * uRes.y / 1080.0 * 1.7;
    vCol = col * b * uGain * uFade * (1.0 + 0.3 * uLevel) * 0.2 / size;
}
