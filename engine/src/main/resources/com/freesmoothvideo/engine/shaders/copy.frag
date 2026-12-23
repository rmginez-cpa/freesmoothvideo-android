#version 310 es
// Copies the decoder's picture into a frame the pipeline owns.
precision highp float;
layout(binding = 0) uniform highp sampler2D source;
layout(location = 0) out vec4 color;

void main() {
    color = texelFetch(source, ivec2(gl_FragCoord.xy), 0);
}
