// A point: a soft disc that ends at its edge.
in vec3 vCol;
out vec4 frag;
void main() {
    vec2 q = gl_PointCoord * 2.0 - 1.0;
    float r2 = dot(q, q);
    if (r2 >= 1.0) discard;
    float a = exp(-r2 * 5.0) + 0.12 * exp(-r2 * 1.2);
    a *= 1.0 - r2 * r2;
    frag = vec4(vCol * a, 1.0);
}
