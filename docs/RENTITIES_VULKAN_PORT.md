# Rentities graphics-backend port

## Target

This work is isolated on `feature/rentities-vulkan`, based on Helium's
Minecraft 26.2 branch. The renderer uses Minecraft's own device and
`RenderType` draw path; it does not create a second Vulkan device or issue
raw OpenGL calls from the Vulkan path.

## Implemented baseline

- `RentitiesGpuBuffer` allocates and updates buffers through the active
  Minecraft GPU device and command encoder.
- `RentitiesInstanceBuffer` provides a fixed-capacity RGBA32F texel-buffer
  record store for future instance pipelines.
- `RentitiesGpuDrawBackend` contains an indexed-instanced RenderPass helper
  and a conservative draw failure latch.
- `RentitiesGpuCapabilities` identifies the active backend.
- `RentitiesEntityBatcher` captures opaque solid entity models after vanilla
  `setupAnim`, uses each submit's original pose/light/overlay/tint, and
  combines models using the same `RenderType` into one `MeshData` draw.
- The merged geometry is submitted through the original Minecraft
  `RenderType`, so its native texture bindings, shader, lightmap/overlay,
  depth state and Vulkan/OpenGL backend remain in control.
- Unsupported submissions are left on vanilla; if a queued batch cannot be
  drawn, its original models are replayed through their original
  `VertexConsumer` instances.

The batcher is opt-in through `rentitiesGpuSubmission` and is currently
restricted to opaque, unwrapped `DefaultVertexFormat.ENTITY` models during
the solid-model pass. Translucent/glint, outline, sprite and crumbling
submissions remain vanilla.

## Important limitation

This is a **native solid-mesh batching baseline**, not yet hardware-instanced
Rentities. The original 1.21.11 entity shader uses SSBOs and a custom
per-bone animation ABI. Minecraft 26.2 changed its RenderPipeline interface
to bind-group layouts and pipeline snippets, so the old shader/pipeline setup
cannot simply be carried over. The current path keeps vanilla animation and
material behaviour by baking the animated model pose on the CPU and issuing
one native draw for each compatible RenderType group.

## Remaining work

1. Port the persistent mesh baker and its CPU cache to 26.2 buffer/vertex APIs.
2. Implement a 26.2 bind-group layout and pipeline for a true per-instance
   transform stream, then connect it to indexed-instanced drawing.
3. Port the original bone-pivot and animation ABI, or prove equivalent vanilla
   pose parity for the supported model families.
4. Add material batching for armour/equipment and handle glint/translucent
   layers without changing sort order.
5. Add safe frame-slot rotation and GPU-completion tracking for cached buffers.
6. Add tests for capture/fallback and compare screenshots on Vulkan and
   OpenGL, including player, mobs, armour, damage overlays and resource packs.
7. Benchmark before expanding support or enabling anything by default.

## Verification status

The branch has CI compilation checks, but a successful compile alone does not
establish correct runtime rendering. In-game visual parity, Vulkan runtime
behaviour, fallback under resource/modded model failures, and performance have
not yet been verified. Keep the feature disabled by default until those checks
are completed.
