# Rentities graphics-backend port

## Target

This work is being developed on `feature/rentities-vulkan`, based on the repository's
Minecraft 26.2 branch. Minecraft 26.2 exposes its selected graphics implementation
through the public Blaze3D GPU API. Rentities should use that API rather than create
a second Vulkan device or depend on renderer internals.

The same code path can therefore run on Minecraft's OpenGL and Vulkan backends.
The game remains responsible for choosing and initializing the actual device.

## First backend primitives

The initial port adds:

- `RentitiesGpuBuffer`: fixed-capacity GPU buffers created and uploaded through
  `RenderSystem.getDevice()` and `CommandEncoder`.
- `RentitiesGpuDrawBackend`: indexed instanced draw submission through
  `RenderPass`, with an explicit vanilla fallback contract.
- `RentitiesFrustum`: conservative CPU sphere/frustum testing. Malformed input
  fails open rather than incorrectly hiding an entity.

The buffer abstraction is fixed-capacity on purpose. Replacing a buffer while an
older submitted frame may still reference it requires explicit in-flight lifetime
tracking. That must be supplied by the eventual frame/ring-buffer owner rather than
being hidden inside a convenience resize method.

## Remaining integration work

The 1.21.11 branch contains the original Rentities implementation, but the 26.2
branch does not. The two branches also use different Minecraft mappings and render
architectures. These primitives are the backend foundation; they do not yet replace
Minecraft's entity model submission or activate Rentities in-game.

The next porting steps are:

1. Port entity render-state capture and model-pose extraction to the 26.2
   `EntityRenderState` / `ModelFeatureRenderer` flow.
2. Port the mesh baker to the 26.2 `ModelPart` and dynamic `VertexFormat` APIs.
3. Build compatible vertex/instance formats and render pipelines with the
   current Minecraft shader system.
4. Integrate at a render-pass boundary where the correct color/depth attachments,
   lightmap, overlay and texture bindings are available.
5. Keep unsupported rigs, translucency, outlines, hurt flash, equipment and
   special render states on the original vanilla submission path.
6. Add a real frame-slot/fence owner, then enable indirect drawing where the
   active device advertises support.
7. Run visual comparisons and builds on both OpenGL and Vulkan before enabling
   the feature by default.

## Correctness rule

A model may be removed from vanilla submission only after the replacement batch
has been successfully prepared and submitted. Any unsupported model, unavailable
pipeline, resource failure or draw failure must retain or invoke vanilla rendering.
