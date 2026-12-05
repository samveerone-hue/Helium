#version 330

#moj_import <minecraft:dynamictransforms.glsl>
#moj_import <minecraft:fog.glsl>
#moj_import <minecraft:globals.glsl>

uniform sampler2D Sampler0;
uniform sampler2D Sampler1;
uniform sampler2D Sampler2;

in float sphericalVertexDistance;
in float cylindricalVertexDistance;
in vec2 texCoord0;
in vec4 vertexColor;
in vec4 vertexPerFaceColorBack;
in vec4 vertexPerFaceColorFront;
flat in int vertexLight;
flat in int vertexOverlay;

out vec4 fragColor;

void main() {
    vec4 color = texture(Sampler0, texCoord0);
#ifdef HELIUM_ALPHA_CUTOUT
    if (color.a < 0.1) {
        discard;
    }
#endif

#ifdef HELIUM_PER_FACE
    vec4 shadedTint = gl_FrontFacing ? vertexPerFaceColorFront : vertexPerFaceColorBack;
#else
    vec4 shadedTint = vertexColor;
#endif

    color *= shadedTint * ColorModulator;

    ivec2 overlayCoords = ivec2(
        vertexOverlay & 65535,
        (vertexOverlay >> 16) & 65535
    );
    vec4 overlayColor = texelFetch(Sampler1, overlayCoords, 0);
    color.rgb = mix(overlayColor.rgb, color.rgb, overlayColor.a);

    ivec2 lightCoords = ivec2(
        vertexLight & 65535,
        (vertexLight >> 16) & 65535
    ) / 16;
    color *= texelFetch(Sampler2, lightCoords, 0);

    color = apply_fog(
        color,
        sphericalVertexDistance,
        cylindricalVertexDistance,
        FogEnvironmentalStart,
        FogEnvironmentalEnd,
        FogRenderDistanceStart,
        FogRenderDistanceEnd,
        FogColor
    );
    fragColor = color;
}
