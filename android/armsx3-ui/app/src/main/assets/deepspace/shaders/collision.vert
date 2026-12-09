// A star of the two colliding galaxies. aInfo.x: 0 bulge (old, yellow), 1 disc (blue-white),
// 2 a star-forming knot (pink, and brighter where the tides squeeze the gas).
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
    vec3 col = k < 0.5 ? vec3(1.0, 0.7, 0.38) : (k < 1.5 ? mix(vec3(0.35, 0.55, 1.0), vec3(0.75, 0.82, 1.0), r) : vec3(1.0, 0.3, 0.55));
    // closer to a core, the more stars pile up: dim each so the cores glow rather than clip
    float d0 = length(aPos - uCore0.xyz), d1 = length(aPos - uCore1.xyz);
    float crowd = 1.0 / (1.0 + 2.5 / (min(d0, d1) * min(d0, d1) + 0.05));
    float b = (k < 0.5 ? 0.3 : (k < 1.5 ? 0.12 + 0.7 * r * r * r : 0.45)) * (0.4 + 0.6 * crowd);
    // the tides light up star formation once the galaxies have met
    if (k > 1.5) b *= 1.0 + 1.0 * smoothstep(0.3, 0.6, uPhase);
    float dist = max(clip.w, 0.1);
    gl_PointSize = clamp(30.0 / dist, 2.5, 6.0) * uRes.y / 1080.0 * 4.5;
    vCol = col * b * uGain * uFade * (1.0 + 0.3 * uLevel) * 0.06;
}
