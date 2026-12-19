#version 150

in ivec3 aPos;
in vec2 aUV;
// Packed light byte: low nibble = block light (0..15), high nibble = sky light (0..15).
in int aLight;
in vec4 aColor;

uniform mat4 uMVP;
uniform ivec3 uCameraFixed;
uniform vec3 uCameraFrac;
uniform sampler2D uLightmap;
uniform int uFogShape;

out vec2 vUV;
out vec4 vColor;
out float vFogDistance;

void main() {
    // world-fixed vertex (1/64 block) minus the integer camera anchor, then camera fraction
    ivec3 rel = aPos - uCameraFixed;
    vec3 world = vec3(float(rel.x), float(rel.y), float(rel.z)) * (1.0 / 64.0) - uCameraFrac;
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
