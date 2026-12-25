// The crust: the Earth's map, clouds and city lights on top, broken rock at the sides, hot from
// beneath and cooling as it drifts.
in vec3 vRest;
in vec3 vPos;
in vec3 vNorm;
in vec4 vInfo;
out vec4 frag;
uniform sampler2D uMap, uNight, uClouds;

vec3 toLinear(vec3 c) { return c * c * (0.3 + 0.7 * c); }
vec4 sphereTex(sampler2D s, vec3 n) {
    float lon = atan(n.z, n.x), lat = asin(clamp(n.y, -1.0, 1.0));
    vec2 uv = vec2(0.5 - lon / (2.0 * PI), 0.5 - lat / PI);
    vec2 uv2 = vec2(fract(uv.x + 0.5), uv.y);
    vec2 dx = dFdx(uv), dy = dFdy(uv), dx2 = dFdx(uv2), dy2 = dFdy(uv2);
    if (dot(dx2, dx2) + dot(dy2, dy2) < dot(dx, dx) + dot(dy, dy)) { dx = dx2; dy = dy2; }
    return textureGrad(s, uv, dx, dy);
}
vec3 turn(vec3 v, float a) { float c = cos(a), s = sin(a); return vec3(c * v.x - s * v.z, v.y, s * v.x + c * v.z); }
vec3 tip(vec3 v, float a) { float c = cos(a), s = sin(a); return vec3(c * v.x - s * v.y, s * v.x + c * v.y, v.z); }

void main() {
    float T = now(), broke = vInfo.y, ang = vInfo.z;
    bool other = vInfo.w > 0.5;
    vec3 d = normalize(vPos - getCam().eye), L = sunDir(), C = contact();
    vec3 toC = vec3(other ? -1.0 : 1.0, 0.0, 0.0);
    float lean = other ? -0.38 : 0.28, sp = other ? 0.35 - uTime * 0.012 : 2.55 + uTime * 0.012;
    vec3 rest = normalize(vRest);

    // light from the fire and the cores
    vec3 toF = C - vPos;
    float fd = dot(toF, toF), H = coreHeat();
    float glow = 0.35 * (1.0 - smoothstep(2.0, 2.8, apart())) + (0.60 + 1.1 * H) * smoothstep(TOUCH, TOUCH + 2.0, T) * (0.85 + 0.4 * uLevel);
    vec3 fl = vec3(1.0, 0.45, 0.16) * glow / (0.30 + 1.3 * fd);
    vec3 col;
    if (vInfo.x > 0.001) {
        vec3 n = normalize(cross(dFdx(vPos), dFdy(vPos)));
        if (dot(n, d) > 0.0) n = -n;
        float rough = fbm3(vPos * 17.0 + rest * 9.0);
        vec3 rock = vec3(0.10, 0.075, 0.06) * (0.5 + rough);
        col = rock * (max(dot(n, L), 0.0) + fl * (0.4 + max(dot(n, normalize(toF)), 0.0)));
        // glowing at the root, less as it cools
        float hot = smoothstep(0.02, 0.85, vInfo.x + (rough - 0.5) * 0.5) * mix(0.92, 0.36, smoothstep(0.0, 6.0, broke));
        col += fire(hot);
    } else {
        vec3 n = normalize(vNorm);
        vec3 q = turn(tip(rest, lean), sp);
        vec3 alb = toLinear(sphereTex(uMap, q).rgb);
        float ndl = dot(n, L), day = smoothstep(-0.03, 0.14, ndl), lit = max((ndl + 0.05) / 1.05, 0.0);
        float water = smoothstep(0.02, 0.1, alb.b - alb.r * 0.8) * (1.0 - smoothstep(0.25, 0.5, alb.g));
        // the clouds, drawn in toward the other world as it nears
        float near = 1.0 - smoothstep(2.0, 4.5, apart());
        vec3 cq = turn(tip(normalize(rest - toC * near * 0.22 * exp(-ang * 1.6)), lean), sp + uTime * 0.004);
        float cl = smoothstep(0.08, 0.8, sphereTex(uClouds, cq).r * (0.75 + 0.5 * fbm3(cq * 22.0)));

        // burnt and split ahead of the break
        float hurt = smoothstep(-2.3, 0.2, broke + (fbm3(q * 5.0) - 0.5) * 2.6);
        vec3 w = q * 3.2 + (fbm4(q * 2.6).xyz - 0.5) * 1.7;
        float r1 = ridge(w), r2 = ridge(w * 2.7 + 5.0), r3 = ridge(w * 6.1 + 9.0);
        float crack = pow(r1, 17.0) + 0.7 * pow(r2, 14.0) * smoothstep(0.55, 0.9, r1) + 0.3 * pow(r3, 16.0) * smoothstep(0.7, 0.95, r2);
        vec3 ground = mix(alb, alb * 0.55 + vec3(0.015, 0.012, 0.010), hurt);
        cl *= 1.0 - hurt * 0.65;
        vec3 light = vec3(1.0, 0.96, 0.9) * lit + vec3(0.42, 0.34, 0.28) * smoothstep(TOUCH - 3.0, TOUCH + 2.5, T) * (0.35 + 0.65 * max(dot(n, -d), 0.0)) + fl * max(dot(n, normalize(toF)) * 0.7 + 0.45, 0.0);
        vec3 surf = ground * light * 0.85;
        surf += vec3(1.0, 0.92, 0.8) * water * (1.0 - hurt) * pow(max(dot(n, normalize(L - d)), 0.0), 60.0) * 0.45 * day;
        surf = mix(surf * (1.0 - 0.35 * cl), vec3(0.85, 0.87, 0.92) * light * 0.95, cl * 0.88);

        // the cities, going dark in patches as the wave from the contact reaches them
        float dark = smoothstep(TOUCH * 0.55, TOUCH + 2.0, T) * 3.6;
        float on = smoothstep(dark - 0.12, dark + 0.12, ang + (noise(q * 14.0) - 0.5) * 0.7);
        surf += toLinear(sphereTex(uNight, q).rgb) * vec3(1.0, 0.72, 0.4) * 2.2 * (1.0 - day) * (1.0 - cl * 0.8) * on;
        surf += fire(min(crack * hurt * 1.05, 0.95)) * mix(1.0, 0.25, smoothstep(0.0, 7.0, broke));

        float slant = pow(1.0 - max(dot(n, -d), 0.0), 3.0);
        surf += (vec3(0.28, 0.55, 1.0) * smoothstep(-0.25, 0.4, ndl) * 0.32 + fl * 0.3) * slant * (1.0 - smoothstep(-1.0, 1.0, broke));
        col = surf;
    }
    // seen from over the day side: exposed for the clouds
    if (view() == 1) col *= 0.55;
    if (view() == 3) col *= mix(0.5, 1.0, smoothstep(TOUCH + 1.0, TOUCH + 5.0, T));
    frag = vec4(sqrt(clamp(col * 0.25, 0.0, 1.0)), 1.0);
}
