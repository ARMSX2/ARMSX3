// One of the stars within 62 parsecs (200 light years) of the Sun, from the HYG catalogue:
// aPos in twentieths of a parsec, aInfo.x its absolute magnitude, aInfo.y its colour. It is
// drawn as bright as it looks from where the camera is now.
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec2 aInfo;
uniform float uFade;
uniform float uGain;
out vec3 vCol;

void main() {
    Cam c = getCam();
    vec3 p = aPos * 0.05;
    vec4 clip = project(c, p);
    gl_Position = clip;
    float dist = max(length(p - c.eye), 0.02);
    float absMag = aInfo.x / 10.0 - 10.0;
    float bv = aInfo.y / 255.0 * 2.4 - 0.4;
    float mag = absMag + 5.0 * log2(dist / 10.0) / log2(10.0);
    float b = pow(10.0, -0.4 * (mag - 10.4)) * 0.03;
    // a star close by swells into a disc of glow
    gl_PointSize = clamp(2.0 + 1.6 * log2(1.0 + b * 3.0), 2.0, 26.0) * uScreen.y / 1080.0;
    // fade in from nothing at the edge of the catalogue, so its border never shows
    float edge = smoothstep(62.0, 50.0, length(p));
    vCol = bvColour(bv) * min(b, 3.0) * uGain * uFade * edge;
    if (clip.w <= 0.0) vCol = vec3(0.0);
}
