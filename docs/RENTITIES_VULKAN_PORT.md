# Rentities graphics-backend port

## Target and branch

The work is isolated on `feature/rentities-vulkan`, based on Helium's
Minecraft 26.2 branch. The 26.2 client includes Mojang's own Vulkan backend.
Rentities must use the game-owned device and render graph rather than creating
a second Vulkan instance/device.

## Initial foundation in this branch

- `RentitiesGpuBuffer`: fixed-capacity GPU buffers allocated through the
  active Minecraft device and uploaded through a Minecraft command encoder.
- `RentitiesGpuCapabilities`: reports the active backend and device details.
- `RentitiesGpuDrawBackend`: guarded indexed-draw primitive through the
  active Minecraft render pass, with an explicit vanilla fallback contract.
- `RentitiesFrustum`: conservative CPU sphere/frustum testing. Invalid
  inputs fail open to avoid incorrectly hiding entities.

These are backend primitives, not yet a completed Rentities renderer. In
particular, `RentitiesGpuDrawBackend` currently performs a single-instance
indexed draw; it does not claim to provide true entity instancing.

## Why the full GPU batcher is not wired yet

The 1.21.11 branch contains the original Rentities implementation, but the
26.2 branch does not. The two branches also use different Minecraft mappings
and rendering architectures.

There is a second API limitation: 26.2's public `VertexFormat` compiler
currently creates one per-vertex Vulkan binding, and public
`RenderPass.drawIndexed` does not expose `firstInstance`. Therefore the
original Rentities SSBO/compute/instanced draw path cannot be represented
faithfully using only the public render-pass API.

A true port needs a deliberately scoped Vulkan-native extension integrated
with the game-owned Vulkan device, command buffer, render-pass attachments and
resource lifetimes. It must not create another device or submit outside the
game's render graph.

## Remaining integration work

1. Add a Vulkan-only bridge to the game-owned Vulkan device and active
   render-pass command buffer using narrow mixin accessors.
2. Add Rentities-owned Vulkan instance and mesh buffers with correct VMA
   allocation, staging, synchronization and destruction.
3. Add Vulkan descriptor layouts and pipelines for the existing entity shader
   data, including vertex-rate and instance-rate bindings.
4. Port entity render-state capture and model-pose extraction to 26.2's
   `EntityRenderState` and feature-render submission flow.
5. Port mesh baking, entity textures, lightmap, overlays, glint, outlines,
   equipment, transparency and special poses.
6. Keep unsupported rigs and all setup/submission failures on vanilla rendering.
7. Validate identical output and run repeatable OpenGL/Vulkan benchmarks before
   enabling batching by default.

## Correctness rule

A model may be removed from vanilla submission only after a replacement draw
has been recorded successfully in the same active render pass. Unsupported
models, missing pipelines, resource errors or Vulkan errors must retain or
invoke vanilla rendering.
