#version 310 es
// Test picture with known motion: a panning background, crossing discs, a spinning wheel and
// thin bars. The exact in-between picture can be drawn too, so results can be scored.
precision highp float;
layout(binding = 0) uniform highp sampler2D noise; // 512x512, repeating
layout(location = 0) out vec4 color;

uniform float time;  // in source frames
uniform float scene; // changes every texture and tint, for cut tests
uniform vec2 size;

vec3 textured(vec2 p, vec3 tint, float seed) {
    vec3 n = textureLod(noise, (p + seed * 97.0 + scene * 211.0) / 512.0, 0.0).rgb;
    return n * tint;
}

void main() {
    // The pattern is designed on a 1920-wide canvas and scales with the output.
    float unit = size.x / 1920.0;
    vec2 p = gl_FragCoord.xy / unit;
    vec2 canvas = size / unit;
    vec3 tintA = mod(scene, 2.0) < 0.5 ? vec3(0.75, 0.95, 0.85) : vec3(0.40, 0.25, 0.30);
    vec3 rgb = textured(p - vec2(14.0, 5.0) * time, tintA, 0.0);

    for (int i = 0; i < 4; i++) {
        float n = float(i);
        float radius = 90.0 + 30.0 * n;
        vec2 velocity = vec2(i % 2 == 0 ? -22.0 : 26.0, 6.0 * n - 9.0);
        vec2 span = canvas + 2.0 * radius;
        vec2 center = mod(vec2(300.0 + 420.0 * n, 200.0 + 190.0 * n) + velocity * time + radius, span) - radius;
        float edge = clamp(radius - distance(p, center) + 0.5, 0.0, 1.0);
        vec3 tint = i == 0 ? vec3(1.0, 0.5, 0.3) : i == 1 ? vec3(0.4, 0.7, 1.0) : i == 2 ? vec3(1.0, 0.9, 0.4) : vec3(0.7, 1.0, 0.5);
        rgb = mix(rgb, textured(p - center, tint, n + 1.0), edge);
    }

    vec2 d = p - canvas * vec2(0.8, 0.28);
    float wheel = clamp(130.0 - length(d) + 0.5, 0.0, 1.0);
    if (wheel > 0.0) {
        float angle = 0.06 * time;
        vec2 r = vec2(cos(angle) * d.x + sin(angle) * d.y, cos(angle) * d.y - sin(angle) * d.x);
        float spokes = smoothstep(-6.0, 6.0, abs(r.x) < abs(r.y) ? r.x + 0.3 * r.y : r.y - 0.3 * r.x);
        rgb = mix(rgb, mix(vec3(0.95), vec3(0.1, 0.1, 0.35), spokes), wheel);
    }

    float barX = p.x - (mod(18.0 * time, canvas.x + 400.0) - 200.0);
    if (barX > 0.0 && barX < 180.0 && p.y > canvas.y * 0.86 && p.y < canvas.y * 0.94) {
        rgb = mix(rgb, vec3(1.0), smoothstep(0.35, 0.65, abs(fract(barX / 18.0) - 0.5) * 2.0));
    }
    color = vec4(rgb, 1.0);
}
