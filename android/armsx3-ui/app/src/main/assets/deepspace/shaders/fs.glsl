// Deep Space: what every scene's fragment shader has, after common.glsl.
in vec2 vUv;
out vec4 frag;

// This pixel's ray
vec3 camRay(Cam c) {
    vec2 p = vUv * 2.0 - 1.0;
    return normalize(c.m * vec3(p.x * c.th * c.aspect, p.y * c.th, 1.0));
}
vec3 camRayAt(Cam c, vec2 uv) {
    vec2 p = uv * 2.0 - 1.0;
    return normalize(c.m * vec3(p.x * c.th * c.aspect, p.y * c.th, 1.0));
}
// How wide a pixel is, in radians
float pixelAngle(Cam c) { return 2.0 * c.th / uRes.y; }
// A different number each pixel and frame, to break up banding in ray marches
float dither() {
    return fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715)) * 52.9829189 + uTime * 7.31);
}

// Stars drawn in the shader, for the scenes that bend light (the sky pass cannot follow a bent
// ray). Each star is spread over at least a pixel with its light kept, so none of them flicker.
vec3 shaderStars(vec3 d, float px) {
    vec3 col = vec3(0.0);
    for (int l = 0; l < 3; l++) {
        float sc = 55.0 + float(l) * 85.0;
        vec3 p = d * sc;
        vec3 c = floor(p);
        vec3 h = hash3(c + float(l) * 97.0);
        if (h.x > 0.94) {
            vec3 sp = c + 0.3 + 0.4 * hash3(c + 31.0);
            float r = length(p - sp) / sc;
            float rs = 0.00035;
            float sig = max(rs, px * 0.6);
            float flux = 0.12 + 10.0 * pow(h.y, 14.0);
            col += bvColour(h.z * 1.9 - 0.2) * flux * (rs * rs) / (sig * sig) * exp(-r * r / (2.0 * sig * sig)) * 2.2;
        }
    }
    return col;
}

// The Milky Way's glow across the real sky: its band, the bright clouds toward the centre in
// Sagittarius, and the dark rift of dust along it. Faint, as it is to the eye, and grainy, as
// unresolved stars are: big soft cloud shapes alone read as fog, not starlight.
vec3 milkyWay(vec3 d) {
    float lat = dot(d, GAL_POLE);
    float toward = dot(d, GAL_CENTRE);
    float band = exp(-lat * lat / 0.012);
    float core = exp(-(1.0 - toward) * 3.0);
    float bulge = exp(-dot(d - GAL_CENTRE, d - GAL_CENTRE) * 12.0);
    float clouds = fbm(d * 7.0);
    // star clouds: fine grain with contrast, so the band is speckled light rather than haze
    float grain = fbm3(d * 38.0);
    grain = 0.25 + 1.6 * grain * grain * grain;
    float rift = smoothstep(0.48, 0.62, fbm(d * 9.0 + 4.0)) * exp(-lat * lat / 0.0025) * (0.4 + 0.6 * core);
    float glow = band * (0.2 + 0.8 * core) * (0.55 + 0.6 * clouds) * grain + bulge * 0.35 * grain;
    glow *= 1.0 - 0.9 * rift;
    vec3 tint = mix(vec3(0.78, 0.82, 0.95), vec3(1.0, 0.88, 0.72), core * core);
    return tint * glow * 0.045;
}

// Filmic tone mapping (ACES, as Narkowicz fits it): rich colour, soft highlights. The alpha is
// how much of the sky behind (the star pass) shows through.
vec4 present(vec3 c, float sky) {
    c = max(c, 0.0);
    // a toe: the faintest light pulled down to black. Gamma lifts a glow of a few tenths of a
    // percent to a visible grey, and every soft tail (coronas, halos, glows) read as fog on an
    // OLED in the dark; anything brighter than a few percent is all but untouched.
    c = c * c / (c + 0.006);
    c = (c * (2.51 * c + 0.03)) / (c * (2.43 * c + 0.59) + 0.14);
    return vec4(pow(clamp(c, 0.0, 1.0), vec3(1.0 / 2.2)), clamp(sky, 0.0, 1.0));
}
