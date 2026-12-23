#version 310 es
// Halves a luma level. One bilinear read between four texels is their exact average.
precision highp float;
layout(binding = 0) uniform highp sampler2D source;
layout(location = 0) out vec4 color;

void main() {
    vec2 size = vec2(textureSize(source, 0));
    color = vec4(textureLod(source, (floor(gl_FragCoord.xy) * 2.0 + 1.0) / size, 0.0).r);
}
