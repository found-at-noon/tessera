#version 150

in vec3 aPos;
in vec2 aUV;
// Packed light byte: low nibble = block light (0..15), high nibble = sky light (0..15).
in int aLight;
in vec4 aColor;

uniform mat4 uMVP;
uniform vec3 uCellOrigin;
uniform sampler2D uLightmap;
uniform int uFogShape;

out vec2 vUV;
out vec4 vColor;
out float vFogDistance;

void main() {
    // cell-local fixed point (1/511 block) -> block units, then cell centre -> world space
    vec3 world = aPos * (1.0 / 511.0) + uCellOrigin;
    // world is camera-relative. Fog distance matches vanilla fog.glsl: spherical length
    // or cylindrical max(horizontal distance, |y|) depending on the active FogShape.
    if (uFogShape == 0) {
        vFogDistance = length(world);
    } else {
        vFogDistance = max(length(world.xz), abs(world.y));
    }
    gl_Position = uMVP * vec4(world, 1.0);
    vUV = aUV;
    // Lightmap sampled per vertex (vanilla does the same in its terrain vertex shader),
    // folded into the vertex colour so the fragment shader needs only one atlas fetch.
    ivec2 lm = ivec2(aLight & 15, aLight >> 4);
    vec3 light = texelFetch(uLightmap, lm, 0).rgb;
    vColor = vec4(aColor.rgb * light, aColor.a);
}
