#version 330

#moj_import <minecraft:dynamictransforms.glsl>
#moj_import <minecraft:projection.glsl>
#moj_import <minecraft:fog.glsl>
#moj_import <minecraft:light.glsl>

in vec3 Position;
in vec3 Normal;
in vec2 UV0;
in float BoneIndex;

in mat4 RootMatrix;
in int BoneBase;
in int PackedLight;
in int PackedOverlay;
in int DecalBase;
in vec4 Tint;
in vec4 SpriteUvTransform;

uniform samplerBuffer Bones;

out float sphericalVertexDistance;
out float cylindricalVertexDistance;
out vec2 texCoord0;
out vec4 vertexColor;
out vec4 vertexPerFaceColorBack;
out vec4 vertexPerFaceColorFront;
flat out int vertexLight;
flat out int vertexOverlay;

void main() {
    int base = (BoneBase + int(BoneIndex)) * 7;
    mat4 bonePose = mat4(
        texelFetch(Bones, base),
        texelFetch(Bones, base + 1),
        texelFetch(Bones, base + 2),
        texelFetch(Bones, base + 3)
    );
    mat3 boneNormal = mat3(
        texelFetch(Bones, base + 4).xyz,
        texelFetch(Bones, base + 5).xyz,
        texelFetch(Bones, base + 6).xyz
    );

    vec4 modelPosition = RootMatrix * bonePose * vec4(Position, 1.0);
    vec4 cameraSpacePosition = ModelViewMat * modelPosition;
    gl_Position = ProjMat * cameraSpacePosition;
    sphericalVertexDistance = fog_spherical_distance(modelPosition.xyz);
    cylindricalVertexDistance = fog_cylindrical_distance(modelPosition.xyz);

    mat3 rootNormal = transpose(inverse(mat3(RootMatrix)));
    vec3 normal = normalize(rootNormal * boneNormal * Normal);

#ifdef HELIUM_PER_FACE
    vec2 faceLight = minecraft_compute_light(Light0_Direction, Light1_Direction, normal);
    vertexPerFaceColorBack = minecraft_mix_light_separate(-faceLight, Tint);
    vertexPerFaceColorFront = minecraft_mix_light_separate(faceLight, Tint);
#else
    vertexColor = minecraft_mix_light(Light0_Direction, Light1_Direction, normal, Tint);
#endif

    texCoord0 = SpriteUvTransform.xy + UV0 * SpriteUvTransform.zw;
    vertexLight = PackedLight;
    vertexOverlay = PackedOverlay;
}
