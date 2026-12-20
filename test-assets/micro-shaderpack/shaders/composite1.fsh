#version 330 compatibility
/* RENDERTARGETS: 2 */
// Expected classification: conditional (depends on worldTime, sunAngle, colortex1)
uniform sampler2D colortex1;
uniform int worldTime;
uniform float sunAngle;

in vec2 texcoord;
layout(location = 0) out vec4 color2;

void main() {
    vec4 base = texture(colortex1, texcoord);
    float dayFactor = clamp(sin(sunAngle * 6.2831853), 0.1, 1.0);
    float tickBias = float(worldTime % 24000) / 24000.0;
    color2 = vec4(base.rgb * dayFactor, mix(base.a, 1.0, tickBias));
}
