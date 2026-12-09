// One slice of the noise texture: four channels of gradient noise (each its own), repeating
// every 32 units so the texture tiles. Two texels a unit keep it smooth under linear filtering.
in vec2 vUv;
out vec4 frag;
uniform float uSlice;

float gnoise(vec3 p, uint salt) {
    vec3 i = floor(p);
    vec3 f = p - i;
    vec3 u = f * f * f * (f * (f * 6.0 - 15.0) + 10.0);
    ivec3 b = ivec3(i);
    float v[8];
    for (int k = 0; k < 8; k++) {
        ivec3 o = ivec3(k & 1, (k >> 1) & 1, (k >> 2) & 1);
        ivec3 c = ((b + o) % 32 + 32) % 32;
        uvec3 h = pcg3(uvec3(c) + uvec3(salt * 101u, salt * 211u, salt * 307u));
        vec3 g = normalize(vec3(h & 0xffffu) / 32767.5 - 1.0 + 1e-4);
        v[k] = dot(g, f - vec3(o));
    }
    return mix(mix(mix(v[0], v[1], u.x), mix(v[2], v[3], u.x), u.y),
               mix(mix(v[4], v[5], u.x), mix(v[6], v[7], u.x), u.y), u.z);
}

void main() {
    vec3 p = vec3(vUv, uSlice) * 32.0;
    vec4 n = vec4(gnoise(p, 1u), gnoise(p, 2u), gnoise(p, 3u), gnoise(p, 4u));
    frag = clamp(n * 0.8 + 0.5, 0.0, 1.0);
}
