#version 310 es
// Level 0 of the luma pyramid: BT.709 luma of the RGB frame.
precision highp float;
layout(binding = 0) uniform highp sampler2D source;
layout(location = 0) out vec4 color;

void main() {
    vec3 rgb = texelFetch(source, ivec2(gl_FragCoord.xy), 0).rgb;
    color = vec4(dot(rgb, vec3(0.2126, 0.7152, 0.0722)));
}
