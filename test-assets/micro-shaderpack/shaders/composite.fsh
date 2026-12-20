#version 330 compatibility
/* RENDERTARGETS: 1 */
// Expected classification: exact_static
in vec2 texcoord;
layout(location = 0) out vec4 color1;

void main() {
    // Pure deterministic mathematical function of UV coordinates only.
    vec2 uv = clamp(texcoord, 0.0, 1.0);
    color1 = vec4(uv.x, uv.y, 0.5 * (uv.x + uv.y), 1.0);
}
