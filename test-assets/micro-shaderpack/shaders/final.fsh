#version 330 compatibility
/* RENDERTARGETS: 0 */
// Expected classification: dynamic_unsafe (reads previous frame colortex0 and cameraPosition)
uniform sampler2D colortex0;
uniform sampler2D colortex2;
uniform vec3 cameraPosition;

in vec2 texcoord;
layout(location = 0) out vec4 finalColor;

void main() {
    vec4 prev = texture(colortex0, texcoord);
    vec4 curr = texture(colortex2, texcoord);
    float camMod = fract(length(cameraPosition) * 0.01);
    finalColor = mix(curr, prev, 0.25 + 0.05 * camMod);
}
