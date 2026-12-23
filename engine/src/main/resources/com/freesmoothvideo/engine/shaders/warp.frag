#version 310 es
// Draws the picture at time t between frames A (t = 0) and B (t = 1).
// OVERLAPPED (injected): 1 lets the four nearest blocks each predict the pixel, which is
// better at motion edges. 0 interpolates one vector per pixel, which is cheaper.
precision highp float;
layout(binding = 0) uniform highp sampler2D frameA;
layout(binding = 1) uniform highp sampler2D frameB;
layout(binding = 2) uniform highp sampler2D field;   // xy motion, z error, in field-level pixels
layout(binding = 3) uniform highp sampler2D verdict;
layout(location = 0) out vec4 color;

uniform float t;
uniform vec2 origin;     // lower-left corner of the viewport
uniform vec2 scale;      // source pixels per output pixel
uniform int flip;        // 1 when the output's first row is at the bottom
uniform float fieldScale; // full-resolution pixels per field-level pixel

const float BLOCK = 8.0;
const float FADE_FROM = 24.0 / 255.0; // block error where the fallback blend starts
const float FADE_TO = 48.0 / 255.0;

vec2 size;

float inside(vec2 p) {
    return float(all(greaterThanEqual(p, vec2(0.0))) && all(lessThanEqual(p, size)));
}

// An unmoved pixel. At original size it is read exactly: some GPUs round even a centred
// bilinear read, and real frames must stay byte-identical.
vec3 unmoved(highp sampler2D frame, vec2 x) {
    if (scale == vec2(1.0)) return texelFetch(frame, ivec2(x), 0).rgb;
    return textureLod(frame, x / size, 0.0).rgb;
}

vec3 predict(vec2 x, vec2 v) {
    vec2 pa = x - v * t;
    vec2 pb = x + v * (1.0 - t);
    float wa = (1.0 - t) * (inside(pa) + 1e-3);
    float wb = t * (inside(pb) + 1e-3);
    return (textureLod(frameA, pa / size, 0.0).rgb * wa + textureLod(frameB, pb / size, 0.0).rgb * wb) / (wa + wb);
}

void main() {
    size = vec2(textureSize(frameA, 0));
    vec2 x = (gl_FragCoord.xy - origin) * scale;
    if (flip == 1) x.y = size.y - x.y;

    // Real frames are never altered, and nothing is invented across a cut.
    bool cut = texelFetch(verdict, ivec2(0), 0).x > 0.5;
    if (t <= 0.0 || (cut && t < 0.5)) { color = vec4(unmoved(frameA, x), 1.0); return; }
    if (t >= 1.0 || cut) { color = vec4(unmoved(frameB, x), 1.0); return; }

    vec2 grid = vec2(textureSize(field, 0));
    vec2 g = x / (BLOCK * fieldScale);
    vec3 motion = textureLod(field, g / grid, 0.0).xyz; // bilinear between block centres
    vec3 rgb;
#if OVERLAPPED
    vec2 q = g - 0.5;
    ivec2 cell = ivec2(floor(q));
    vec2 f = fract(q);
    ivec2 last = ivec2(grid) - 1;
    rgb = vec3(0.0);
    for (int j = 0; j < 2; j++) {
        for (int i = 0; i < 2; i++) {
            vec2 v = texelFetch(field, clamp(cell + ivec2(i, j), ivec2(0), last), 0).xy * fieldScale;
            float w = (i == 0 ? 1.0 - f.x : f.x) * (j == 0 ? 1.0 - f.y : f.y);
            rgb += predict(x, v) * w;
        }
    }
#else
    rgb = predict(x, motion.xy * fieldScale);
#endif
    float fade = smoothstep(FADE_FROM, FADE_TO, motion.z);
    if (fade > 0.0) {
        vec3 plain = mix(unmoved(frameA, x), unmoved(frameB, x), t);
        rgb = mix(rgb, plain, fade);
    }
    color = vec4(rgb, 1.0);
}
