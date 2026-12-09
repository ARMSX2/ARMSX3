// Two spiral galaxies meeting, as Toomre and Toomre first showed it in 1972: each disc's stars
// orbit their own centre, the two centres fall past each other, and the pull tears out long
// tidal tails and bridges, as in the Antennae and the Mice. Simulated as it plays (eighty
// thousand stars, the two centres as point masses), drawn as points over a faint glow.

void camera(out vec3 eye, out vec3 target, out vec3 up, out float fovy) {
    float a = uSeed + uTime * 0.018;
    float dist = 7.5 + 3.0 * smoothstep(0.45, 1.0, uPhase);
    float el = 0.95 + 0.2 * sin(uTime * 0.01 + uSeed);
    eye = vec3(cos(a) * cos(el), sin(el), sin(a) * cos(el)) * dist;
    target = vec3(0.0);
    up = vec3(0.0, 1.0, 0.0);
    fovy = 50.0;
}

//--main--

void main() {
    // the deep background: a few far galaxies' faint smudges
    Cam c = getCam();
    vec3 d = camRay(c);
    float f = smoothstep(0.72, 0.9, fbm(d * 6.0 + uSeed));
    vec3 col = vec3(0.25, 0.3, 0.45) * f * 0.03;
    frag = present(col, 1.0);
}
