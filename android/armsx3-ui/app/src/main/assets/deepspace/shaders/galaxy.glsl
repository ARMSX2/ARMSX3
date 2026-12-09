// A spiral galaxy seen from outside, turning slowly as the camera drifts round it.

void camera(out vec3 eye, out vec3 target, out vec3 up, out float fovy) {
    float a = uSeed * 2.0 + uTime * 0.012;
    float tilt = 0.68 + 0.3 * sin(uSeed * 1.3 + uTime * 0.008);
    float dist = 2.7 - 0.45 * uPhase;
    eye = vec3(cos(a) * cos(tilt), sin(tilt), sin(a) * cos(tilt)) * dist;
    target = vec3(0.0, 0.0, 0.0);
    up = vec3(0.0, 1.0, 0.0);
    fovy = 48.0;
}

//--main--

void main() {
    Cam c = getCam();
    vec3 d = camRay(c);
    vec4 g = galaxyMarch(c.eye, d, -uTime * 0.01, dither(), uSeed);
    vec3 col = g.rgb * 1.7 * (1.0 + 0.2 * uLevel);
    frag = present(col, g.a);
}
