// A line: its colour, flat (they are a pixel wide; overlapping ones add up).
in vec3 vCol;
out vec4 frag;
void main() { frag = vec4(vCol, 1.0); }
