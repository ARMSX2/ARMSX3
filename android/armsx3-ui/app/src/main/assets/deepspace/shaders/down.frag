// Bloom: half the size, a soft average; on the first step only what is bright gets through.
in vec2 vUv;
out vec4 frag;
uniform sampler2D uSrc;
uniform vec2 uTexel;
uniform float uThreshold;
void main() {
    vec3 c = texture(uSrc, vUv).rgb * 4.0;
    c += texture(uSrc, vUv + uTexel * vec2(-1.0, -1.0)).rgb;
    c += texture(uSrc, vUv + uTexel * vec2(1.0, -1.0)).rgb;
    c += texture(uSrc, vUv + uTexel * vec2(-1.0, 1.0)).rgb;
    c += texture(uSrc, vUv + uTexel * vec2(1.0, 1.0)).rgb;
    c /= 8.0;
    if (uThreshold > 0.0) {
        float l = max(c.r, max(c.g, c.b));
        c *= smoothstep(uThreshold, uThreshold + 0.35, l);
    }
    frag = vec4(c, 1.0);
}
