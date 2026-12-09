// The real sky: every star the HYG catalogue lists brighter than magnitude 7, where it is, as
// bright and as coloured as it is, drawn at the screen's own resolution so none of them flicker.
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec2 aInfo;
uniform float uFade;
uniform float uGain;
out vec3 vCol;

void main() {
    Cam c = getCam();
    gl_Position = projectDir(c, normalize(aPos));
    float mag = aInfo.x / 20.0 - 2.0;
    float bv = aInfo.y / 255.0 * 2.4 - 0.4;
    float b = pow(10.0, -0.4 * (mag - 6.5)) * 0.05;
    gl_PointSize = clamp(2.0 + 1.5 * log2(1.0 + b * 3.0), 2.0, 9.0) * uScreen.y / 1080.0;
    vCol = bvColour(bv) * min(b, 2.0) * uGain * uFade;
}
