// One body of the Solar System up close, from its real surface map: lit by the Sun from one
// side so the day turns into night across it, turning at its own pace on its own tilt. Rocky
// worlds show their relief in the low sunlight; Earth's seas catch the Sun, its cities light
// the night side and its clouds drift; the planets with air wear a thin glowing rim of it;
// Saturn has its rings, shadowed by the planet and shadowing it; the Sun shines by itself.

uniform float uEmissive, uTilt, uSpin, uBump, uOcean, uBands, uHasRing, uSize;
// The Sun's own scene: orange first, as it looks from the ground and in filtered images, then
// its true colour, white, as it is in space (our air scatters the blue out and leaves it yellow)
uniform float uTrueColour;
float gSunW = 0.0;
uniform vec4 uAtmo;

void camera(out vec3 eye, out vec3 target, out vec3 up, out float fovy) {
    float a = uSeed * 0.9 + uTime * 0.014;
    float ring = uHasRing > 0.5 ? 1.0 : 0.0;
    float dist = mix(3.1, 2.55, smoothstep(0.0, 1.0, uPhase)) + ring * 1.4;
    float el = 0.12 + 0.12 * sin(uTime * 0.011 + uSeed) + ring * 0.18;
    eye = vec3(cos(a) * cos(el), sin(el), sin(a) * cos(el)) * dist;
    // the planet a little off centre, as a photographer would frame it
    vec3 side = normalize(vec3(-sin(a), 0.0, cos(a)));
    target = side * (0.32 + ring * 0.2);
    up = vec3(0.0, 1.0, 0.0);
    fovy = 44.0;
}

//--main--

uniform sampler2D uMap, uNight, uClouds, uRing;

vec3 toLinear(vec3 c) { return c * c * (0.3 + 0.7 * c); } // close to the sRGB curve

// The Sun as the far-ultraviolet observatories see it, as the Deep Space stars are drawn: a
// mottled disc, active regions in belts either side of the equator burning with arcades of
// loops, coronal holes dark (the same recipe as star.glsl's, in gold)
float sunRidge(vec3 p, float k) { float r = 1.0 - abs(2.0 * noise(p) - 1.0); return pow(r, k); }
float sunGlow(vec3 q, vec3 n) {
    q += 3.1;
    float t = uTime * 0.02;
    float base = 0.3 + 0.45 * fbm(q * 7.0 + vec3(0.0, t, 0.0));
    float belt = smoothstep(0.6, 0.2, abs(abs(n.y) - 0.3));
    float act = smoothstep(0.5, 0.72, fbm3(q * 1.7 + 3.0)) * belt;
    vec3 w = q * 3.0 + (fbm4(q * 1.4 + vec3(t, 0.0, -t)).xyz - 0.5) * 2.2;
    float loops = sunRidge(w * 2.0, 10.0) + 0.7 * sunRidge(w * 4.3 + 5.0, 14.0) + 0.4 * sunRidge(w * 9.0 + 9.0, 18.0);
    float plage = smoothstep(0.62, 0.9, fbm3(q * 14.0 + t));
    float hole = smoothstep(0.62, 0.78, fbm3(q * 1.3 + 21.0)) * (1.0 - act);
    return base * (1.0 - 0.6 * hole) + act * (loops * 0.45 + plage * 0.35 + 0.12) + loops * 0.1;
}
vec3 sunRamp(float I) {
    vec3 gold = vec3(0.32, 0.1, 0.015) * I + vec3(0.62, 0.36, 0.06) * I * I + vec3(0.45, 0.45, 0.35) * I * I * I * I;
    vec3 orange = vec3(0.42, 0.07, 0.005) * I + vec3(0.72, 0.26, 0.02) * I * I + vec3(0.5, 0.4, 0.25) * I * I * I * I;
    vec3 white = vec3(0.3, 0.29, 0.27) * I + vec3(0.56, 0.55, 0.52) * I * I + vec3(0.4, 0.4, 0.4) * I * I * I * I;
    return mix(mix(gold, orange, uTrueColour), white, gSunW);
}

// The rings' texture averaged across w (in texture units): five taps, so fine ringlets do not
// alias into dotted rows when the rings are far or foreshortened, and a shadow can be soft
vec4 ringAvg(float u, float w) {
    vec4 a = vec4(0.0);
    for (int i = -2; i <= 2; i++) a += textureLod(uRing, vec2(u + float(i) * w * 0.25, 0.5), 0.0);
    return a * 0.2;
}

mat3 bodyFrame() {
    float ct = cos(uTilt), st = sin(uTilt);
    float sp = uTime * uSpin + uSeed;
    float cs = cos(sp), ss = sin(sp);
    // spin about the body's axis, then tilt it
    mat3 spin = mat3(cs, 0.0, -ss, 0.0, 1.0, 0.0, ss, 0.0, cs);
    mat3 tilt = mat3(ct, st, 0.0, -st, ct, 0.0, 0.0, 0.0, 1.0);
    return tilt * spin;
}

// Equirectangular lookup, with gradients taken on whichever side of the seam is smooth
vec4 sphereTex(sampler2D s, vec3 n) {
    float lon = atan(n.z, n.x), lat = asin(clamp(n.y, -1.0, 1.0));
    vec2 uv = vec2(0.5 - lon / (2.0 * PI), 0.5 - lat / PI);
    vec2 uv2 = vec2(fract(uv.x + 0.5), uv.y);
    vec2 dx = dFdx(uv), dy = dFdy(uv), dx2 = dFdx(uv2), dy2 = dFdy(uv2);
    if (dot(dx2, dx2) + dot(dy2, dy2) < dot(dx, dx) + dot(dy, dy)) { dx = dx2; dy = dy2; }
    return textureGrad(s, uv, dx, dy);
}

void main() {
    gSunW = uTrueColour * smoothstep(0.42, 0.62, uPhase);
    Cam c = getCam();
    vec3 d = camRay(c);
    vec3 eye = c.eye;
    float px = pixelAngle(c);
    // the Sun's direction: from one side and a little behind, so the terminator shows
    float la = uSeed * 0.9 + uTime * 0.014 + 1.25;
    vec3 L = normalize(vec3(cos(la), 0.15, sin(la)));
    mat3 B = bodyFrame();
    vec3 axis = B * vec3(0.0, 1.0, 0.0);
    // Saturn: the Sun well off the ring plane (it reaches 27 degrees over Saturn's year) and on the
    // camera's side of it, so we see the rings' lit face and their shadow falls on the far
    // hemisphere, not as a thin line or stripes across the side we look at
    if (uHasRing > 0.5) {
        // eased through the plane, where the rings are edge-on, so the light never jumps
        float camSide = clamp(dot(normalize(eye), axis) * 8.0, -1.0, 1.0);
        L = normalize(L - axis * dot(L, axis) + axis * 0.45 * camSide);
    }

    vec3 col = vec3(0.0);
    float cover = 0.0;
    float b = dot(eye, d), cc = dot(eye, eye) - 1.0, disc = b * b - cc;
    float rayR = length(cross(eye, d));
    float tHit = disc > 0.0 ? -b - sqrt(disc) : 1e9;

    if (disc > 0.0) {
        vec3 p = eye + d * tHit;
        vec3 n = p;
        vec3 q = transpose(B) * n; // in the body's own frame
        vec3 alb = toLinear(sphereTex(uMap, q).rgb);
        if (uEmissive > 0.5) {
            float mu = max(dot(n, -d), 0.0);
            float I = sunGlow(q, q);
            if (gSunW > 0.0) {
                // in white light: the loops fade (they shine in the ultraviolet), the edge darkens,
                // and a few sunspots show in the belts
                float spot = smoothstep(0.68, 0.73, fbm3(q * 9.0 + 11.0)) * smoothstep(0.6, 0.2, abs(abs(q.y) - 0.3));
                float vis = (0.66 + 0.12 * I) * (0.45 + 0.55 * sqrt(mu)) * (1.0 - 0.85 * spot);
                I = mix(I * (0.85 + 0.3 * pow(1.0 - mu, 3.0)), vis, gSunW);
            } else I *= 0.85 + 0.3 * pow(1.0 - mu, 3.0);
            col = sunRamp(I) * 0.5;
            // the chromosphere's glow carried over the edge, so disc and corona meet without a dark
            // seam between them
            col += sunRamp(0.8) * smoothstep(0.96, 1.0, rayR) * 0.14;
        } else {
            vec3 nn = n;
            if (uBump > 0.0) {
                // relief from the map's own shading: brightness gradients become slopes
                vec3 t1 = normalize(cross(axis, n) + vec3(1e-4, 0.0, 0.0));
                vec3 t2 = cross(n, t1);
                float e = 0.0025;
                float h0 = dot(sphereTex(uMap, q).rgb, vec3(0.33));
                float h1 = dot(sphereTex(uMap, transpose(B) * normalize(n + t1 * e)).rgb, vec3(0.33));
                float h2 = dot(sphereTex(uMap, transpose(B) * normalize(n + t2 * e)).rgb, vec3(0.33));
                nn = normalize(n - (t1 * (h1 - h0) + t2 * (h2 - h0)) * uBump * 3.5);
            }
            float ndl = dot(nn, L), ndl0 = dot(n, L);
            float day = smoothstep(-0.02, 0.12, ndl0);
            float lit;
            if (uBump > 0.0) {
                // airless dust: bright to the edge (Lommel-Seeliger), sharp shadows
                float mu0 = max(ndl, 0.0), mu = max(dot(n, -d), 0.05);
                lit = min(1.5 * mu0 / (mu0 + mu), 1.0) * smoothstep(-0.01, 0.06, ndl0);
            } else {
                // gas and cloud tops: soft, a little light wraps past the terminator
                lit = max((ndl + 0.08) / 1.08, 0.0);
                lit *= lit * 0.4 + 0.6;
            }
            vec3 surf = alb * lit * 0.8;
            if (uOcean > 0.5) {
                // Earth: water from the map's colour, its glint; clouds; city lights
                float water = smoothstep(0.02, 0.1, alb.b - alb.r * 0.8) * (1.0 - smoothstep(0.25, 0.5, alb.g));
                vec3 h = normalize(L - d);
                surf += vec3(1.0, 0.92, 0.8) * water * pow(max(dot(n, h), 0.0), 60.0) * 1.6 * day;
                vec3 qc = transpose(B) * n;
                float ca = uTime * 0.004;
                qc = vec3(cos(ca) * qc.x - sin(ca) * qc.z, qc.y, sin(ca) * qc.x + cos(ca) * qc.z);
                float cl = sphereTex(uClouds, qc).r;
                cl = smoothstep(0.08, 0.85, cl);
                surf = mix(surf * (1.0 - 0.35 * cl), vec3(0.9) * lit * 1.1, cl * 0.9);
                vec3 night = toLinear(sphereTex(uNight, q).rgb);
                surf += night * vec3(1.0, 0.75, 0.45) * 1.4 * (1.0 - day) * (1.0 - cl * 0.8);
            }
            if (uAtmo.a > 0.0) {
                // the air seen at a slant: a haze of its colour, brightest at the lit limb
                float mu = max(dot(n, -d), 0.0);
                float slant = pow(1.0 - mu, 3.0);
                surf += uAtmo.rgb * slant * uAtmo.a * 0.25 * smoothstep(-0.2, 0.4, ndl0);
                surf *= 1.0 - 0.25 * slant * uAtmo.a;
            }
            col = surf;
            // the rings' shadow on the planet
            if (uHasRing > 0.5) {
                float tl = -dot(p, axis) / dot(L, axis);
                if (tl > 0.0) {
                    float rr = length(p + L * tl);
                    // only where it lies across the face: foreshortened toward the edge it is a thin
                    // black arc that reads as a seam, not a shadow
                    if (rr > 1.24 && rr < 2.27) col *= 1.0 - 0.6 * smoothstep(0.2, 0.55, dot(n, -d)) * ringAvg((rr - 1.24) / 1.03, 0.12).a;
                }
            }
        }
        cover = smoothstep(0.0, px * 1.5 * length(eye), 1.0 - rayR);
        col *= cover;
    }

    // the air's glow just outside the limb, on the day side
    if (uAtmo.a > 0.0 && uEmissive < 0.5) {
        float h = rayR - 1.0;
        vec3 pc = eye + d * max(-b, 0.0);
        float sun = smoothstep(-0.35, 0.5, dot(normalize(pc), L));
        float glow = exp(-max(h, 0.0) / (0.012 + 0.012 * uAtmo.a)) * sun * uAtmo.a;
        col += uAtmo.rgb * glow * 0.4 * (1.0 - cover);
    }
    // the Sun's corona
    if (uEmissive > 0.5) {
        float h = max(rayR - 1.0, 0.0);
        vec3 pc = normalize(eye + d * max(-b, 0.0));
        float ang = atan(pc.y, dot(pc, normalize(cross(vec3(0.0, 1.0, 0.0), d))));
        // round the limb on a circle, not by angle: an angle wraps at one point and left a seam
        vec2 ca = vec2(cos(ang), sin(ang));
        float rays = fbm(vec3(ca * 3.0, h * 0.8 - uTime * 0.01 + 3.0));
        float outside = tHit > 1e8 ? 1.0 : 0.0;
        // streamers and loops standing off the limb; a Gaussian cut, so no haze over the sky
        float corona = exp(-h / 0.22) * exp(-h * h / 0.3) * (0.2 + 1.2 * rays * rays);
        // loops low on the limb, rising from it: the Sun fills the screen, so taller ones read as
        // loose worms floating off it
        float arc = sunRidge(vec3(ca * 9.0, h * 5.0 - uTime * 0.01 + 7.0), 12.0) * exp(-h / 0.035);
        col += sunRamp(0.8) * exp(-h / 0.02) * 0.08 * (1.0 - cover)
             + sunRamp(0.85) * (corona * 0.22 + arc * 0.35) * outside;
    }

    // Saturn's rings: the equatorial plane, in front of or behind the planet
    if (uHasRing > 0.5) {
        float dn = dot(d, axis);
        float tr = -dot(eye, axis) / (abs(dn) > 1e-5 ? dn : 1e-5);
        if (tr > 0.0) {
            vec3 pr = eye + d * tr;
            float rr = length(pr);
            if (rr > 1.24 && rr < 2.27) {
                float u = (rr - 1.24) / 1.03;
                vec4 rt = ringAvg(u, max(fwidth(u), 0.002));
                vec3 rc = toLinear(rt.rgb);
                // lit from above or below; seen from the other side, light leaks through
                float sideL = dot(L, axis), sideV = dot(-d, axis);
                float lit = (0.35 + 0.65 * abs(sideL)) * (sideL * sideV > 0.0 ? 1.0 : 0.35 * (1.0 - rt.a)) * 1.3 + 0.02;
                // the planet's shadow across the rings
                float bs = dot(pr, L), cs2 = dot(pr, pr) - 1.0;
                if (bs < 0.0) lit *= mix(1.0, 0.05, smoothstep(-0.02, 0.02, bs * bs - cs2));
                float a = rt.a * 0.95;
                if (tr < tHit) { col = mix(col, rc * lit * 1.3, a); cover = max(cover, a); }
                else if (cover < 0.5) { col += rc * lit * 1.3 * a; cover = max(cover, a); }
            }
        }
    }
    frag = present(col * (1.0 + 0.15 * uLevel), 1.0 - cover);
}
