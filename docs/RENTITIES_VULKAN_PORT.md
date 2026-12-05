# Rentities graphics-backend port

## Target and branch

The work is isolated on `feature/rentities-vulkan`, based on Helium's
Minecraft 26.2 branch. Minecraft 26.2 includes Mojang's own Vulkan backend.
Rentities must use the game-owned device and render graph rather than create
a second Vulkan instance/device.

## Backend foundation

- `RentitiesGpuBuffer`: fixed-capacity GPU buffers allocated through the
  active Minecraft device and uploaded through a Minecraft command encoder.
- `RentitiesGpuCapabilities`: reports the active backend and device details.
- `RentitiesInstanceBuffer`: host-updated RGBA32_FLOAT texel-buffer instance
  records. Each draw batch starts at instance index zero.
- `RentitiesGpuDrawBackend`: indexed and indexed-instanced draw submission
  through the active Minecraft render pass, with a vanilla fallback contract.
- `EntityModelSubmitBridge`: opt-in Vulkan submission hook in 26.2's
  `ModelFeatureRenderer`. It captures the already animated model vertices and
  hands the mesh to Minecraft's original `RenderType.draw` implementation,
  preserving the full native pipeline/material setup and selected Vulkan backend.
  Translucent, outlined, sprite-wrapped and crumbling submits remain vanilla.
- `RentitiesFrustum`: conservative CPU sphere/frustum testing. Invalid
  inputs fail open to avoid incorrectly hiding entities.

The public 26.2 vertex format API exposes one per-vertex stream. The instance
records therefore use a `TEXEL_BUFFER` shader uniform (`samplerBuffer`), and
the shader indexes the records using `gl_InstanceID` / `gl_InstanceIndex`.
This makes the draw instanced while keeping the mesh in the normal vertex and
index streams. The pipeline must declare the texel uniform using
`UniformType.TEXEL_BUFFER` and `GpuFormat.RGBA32_FLOAT`.

## Remaining integration work

The 1.21.11 branch contains the original Rentities implementation, but the
26.2 branch does not. The two branches also use different Minecraft mappings
and rendering architectures.

1. Port entity render-state capture and model-pose extraction to 26.2's
   `EntityRenderState` and feature-render submission flow.
2. Port the mesh baker and map its mesh layout to 26.2's `VertexFormat`.
3. Port the current entity shader's instance ABI to texel-buffer reads,
   retaining animation, exact poses, lightmap, overlays, glint and equipment.
4. Build the Rentities render pipeline and texture bindings.
5. Integrate at a frame-graph/render-pass boundary where the correct
   color/depth attachments and entity draw ordering are available.
6. Add frame-slot rotation and GPU-completion tracking for instance, mesh and
   index buffers.
7. Keep unsupported rigs and all setup/submission failures on vanilla
   rendering.
8. Compare rendered frames on OpenGL and Vulkan and benchmark before enabling
   the path by default.

## Correctness rule

A model may be removed from vanilla submission only after its replacement
batch has been prepared and recorded successfully in the same active render
pass. Unsupported models, missing pipelines, resource errors or Vulkan errors
must retain or invoke vanilla rendering.

The live submit bridge is deliberately a per-model draw baseline, not yet the
original persistent/instanced Rentities batcher. It is disabled by default and
can be enabled with `rentitiesGpuSubmission` in `config/helium.json` (or the
Rendering settings screen). It has not yet been visually compared in-game.

The code in this branch is an initial backend foundation, not yet the
completed end-to-end entity renderer.
