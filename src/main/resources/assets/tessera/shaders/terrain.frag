#version 150

uniform sampler2D uAtlas;
uniform vec3 uFogColor;
uniform float uFogAlpha;
uniform float uFogStart;
uniform float uFogEnd;
uniform float uAlphaCutoff;

in vec2 vUV;
in vec4 vColor;
in float vFogDistance;

out vec4 fragColor;

// Light is folded into vColor by the vertex shader: a single atlas fetch per fragment.
void main() {
    vec4 tex = texture(uAtlas, vUV);
    float alpha = tex.a * vColor.a;
    if (alpha < uAlphaCutoff) {
        discard;
    }

    vec3 colour = tex.rgb * vColor.rgb;

    // Vanilla linear_fog(): smoothstep fade to fog colour (hard linear fog made the
    // render-distance terrain edge visible as a crease on the horizon).
    float fog = smoothstep(uFogStart, uFogEnd, vFogDistance);
    colour = mix(colour, uFogColor, fog * uFogAlpha);

    fragColor = vec4(colour, alpha);
}
