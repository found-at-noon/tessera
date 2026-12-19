#version 150

uniform sampler2D uAtlas;
uniform vec3 uFogColor;
uniform float uFogAlpha;
uniform float uFogStart;
uniform float uFogEnd;

in vec2 vUV;
in vec4 vColor;
in float vFogDistance;

out vec4 fragColor;

// Solid-only terrain (fully opaque textures, no discard): light is folded into vColor by
// the vertex shader; the fragment shader does a single atlas fetch.
void main() {
    vec4 tex = texture(uAtlas, vUV);

    vec3 colour = tex.rgb * vColor.rgb;

    // Vanilla linear_fog(): smoothstep fade to fog colour.
    float fog = smoothstep(uFogStart, uFogEnd, vFogDistance);
    colour = mix(colour, uFogColor, fog * uFogAlpha);

    fragColor = vec4(colour, 1.0);
}
