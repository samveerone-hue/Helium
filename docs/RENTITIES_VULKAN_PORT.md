# Rentities 26.2 Vulkan / Blaze3D port

## Design

Rentities uses Minecraft 26.2's active Blaze3D GPU device. It does not create a
second Vulkan device and does not call raw OpenGL from this path. Mesh buffers,
texel buffers, bind-group layouts, registered render pipelines and render
passes are all created through Minecraft's GPU API, which selects the backend.

The feature remains opt-in through `rentitiesGpuSubmission` and is restricted
to sessions where Minecraft reports the active backend as Vulkan.

## Implemented instanced path

- Hooks the real 26.2 `ModelFeatureRenderer.buildGroup` preparation and the
  matching `RenderTypeFeatureRenderer.executeGroup` execution boundary.
- Lets vanilla build the group's staged geometry first, then preflights a
  complete homogeneous group for the Rentities replacement. Only groups whose
  every submit uses the same supported `RenderType`, has no sprite/decal
  wrapper, and passes the model/pipeline/resource checks are queued for GPU
  drawing.
- Bakes the immutable `ModelPart` hierarchy into cached indexed geometry.
  The 36-byte vertex layout stores position, normal, UV and owning bone index.
- Keeps vanilla `Model.setupAnim` on the render thread, then extracts the
  current hierarchy transforms and inverse-transpose normal matrices.
- Uploads bone palettes as a `RGBA32_FLOAT` texel buffer, and the submit pose,
  bone base, packed light, overlay and tint as a per-instance vertex stream.
- Uses a Minecraft-managed `RenderPipeline` with bind-group layouts and a
  two-binding vertex format. Each mesh batch is recorded using
  `RenderPass.drawIndexed(indexCount, instanceCount, ...)`.
- Retains the source render type's color/depth state, output target, texture
  samplers and scissor; the shaders apply entity texture, directional lighting,
  overlay, lightmap, tint and fog.
- Uses fixed-capacity streaming buffers and a bounded immutable mesh cache.
  Persistent buffers and cached GPU meshes are released on client shutdown.

The initial supported pipeline set is deliberately small:
`ENTITY_SOLID`, `ENTITY_CUTOUT`, and `ENTITY_CUTOUT_CULL`. A group must
contain at least two submits and be homogeneous in render type. This avoids
changing material or ordering semantics while the port is being validated.

## Vanilla fallback

Groups rejected during preflight are not cancelled, so vanilla executes the
original `buildGroup` and model submission unchanged. That includes single
models, custom render methods, mixed render types, translucent or sorted
geometry, blending, outlines, crumbling, sprite/decal wrappers, unsupported
pipelines, unavailable Vulkan, failed buffer allocation, failed mesh baking,
and failed pipeline compilation.

A GPU submission exception after a group has already been suppressed disables
the experimental path for subsequent groups/frames. The current already-
suppressed group cannot be reconstructed inside Minecraft's consumed
`StagedVertexBuffer`; this is a remaining limitation, not a guaranteed
same-frame fallback. The feature remains disabled by default for this reason
and until runtime testing is complete.

## Not yet ported from the 1.21.11 renderer

This is a true GPU-instanced mesh/bone renderer, but it is not yet a literal
port of the entire old 336-byte `EntityInstance` shader ABI. Animation is
evaluated by vanilla `setupAnim` on the CPU and the current per-part pose is
uploaded; the old category-specific procedural animation functions and
compute-culling path are not yet ported.

Armour/equipment material passes, enchantment glint, emissive layers,
translucent/sorted models, outlines and custom model shader integrations are
not replaced. They remain on their vanilla render paths, preserving those
features while the base supported model group is instanced.

## Verification

The implementation is build-checked through GitHub Actions on this branch.
A successful build establishes Java/API integration only; it does not prove
shader compilation on a real driver, Vulkan runtime behaviour, visual parity,
performance improvement or correct fallback after a runtime device failure.

Before enabling by default, test Vulkan and OpenGL, compare screenshots for
player and mob models at different animations, confirm UVs/tint/lightmap/overlay
and fog, and test resource packs, modded ModelPart models, armour, glint,
translucency, outlines, damage/crumbling layers, resource reload and
disconnect/shutdown cleanup. Benchmark repeated scenes against vanilla.
