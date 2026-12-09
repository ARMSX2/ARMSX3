// The stars around us: a flight out from the Sun through the real neighbourhood, every star
// the HYG catalogue knows within 200 light years where it really is and as bright and coloured
// as it really is, toward one of the constellations. Its stars, at all their different depths,
// come apart as you go; the ones you pass swing by. The Sun shrinks to one star among many.

vec3 skyDir(float raDeg, float decDeg) {
    float ra = radians(raDeg), dec = radians(decDeg);
    return vec3(cos(dec) * cos(ra), sin(dec), cos(dec) * sin(ra));
}

vec3 flightDir() {
    int v = int(floor(uVariant + 0.5));
    if (v == 0) return skyDir(84.0, -1.0);   // Orion
    if (v == 1) return skyDir(178.0, 55.0);  // the Big Dipper
    if (v == 2) return skyDir(187.0, -60.0); // the Southern Cross
    if (v == 3) return skyDir(252.0, -32.0); // Scorpius
    return skyDir(14.0, 60.0);               // Cassiopeia
}

// How far out, in parsecs: slow off the start, then cruising
float flightDist(float t) { return 46.0 * smoothstep(0.0, 1.0, t) * (0.25 + 0.75 * t); }

void camera(out vec3 eye, out vec3 target, out vec3 up, out float fovy) {
    vec3 D = flightDir();
    float s = flightDist(uPhase);
    // a little off the straight line, so the near stars slide past rather than straight at us
    vec3 side = normalize(cross(D, vec3(0.0, 1.0, 0.0)) + vec3(1e-4));
    eye = D * s + side * (1.2 * sin(uPhase * 3.0 + uSeed));
    vec3 look = normalize(D + side * 0.06 * sin(uTime * 0.03 + uSeed) + cross(side, D) * 0.05 * cos(uTime * 0.025));
    target = eye + look;
    up = normalize(cross(side, D) + side * 0.15 * sin(uTime * 0.02));
    fovy = 60.0;
}

//--main--

void main() {
    Cam c = getCam();
    vec3 d = camRay(c);
    // faint: drawn at a quarter of the screen, the band's grain blurs, and bright it read as fog
    frag = present(milkyWay(d) * 0.45, 1.0);
}
