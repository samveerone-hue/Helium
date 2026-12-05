package com.helium.rentities.entities;

import com.helium.HeliumClient;
import com.helium.config.HeliumConfig;
import com.helium.mixin.render.RenderSetupAccessor;
import com.helium.mixin.render.RenderTypeAccessor;
import com.helium.rentities.gpu.RentitiesGpuDrawBackend;
import com.helium.rentities.gpu.RentitiesInstanceBuffer;
import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.pipeline.CompiledRenderPipeline;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.shaders.UniformType;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.texture.TextureTransform;
import net.minecraft.client.renderer.rendertype.LayeringTransform;
import net.minecraft.resources.Identifier;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.ScissorState;
import com.mojang.blaze3d.textures.FilterMode;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;

/**
 * Conservative instanced path for Minecraft's standard opaque entity-model
 * pipeline. Each model is animated on the CPU exactly as vanilla does, then
 * captured in model-local space. Equal animated meshes are instanced together;
 * each instance supplies the original SubmitNodeStorage pose matrix.
 *
 * This deliberately batches only identical captured geometry. It therefore
 * preserves arbitrary vanilla model animation rather than approximating it in a
 * replacement animation system. Unsupported render types and all draw failures
 * return to the original VertexConsumer path.
 */
public final class RentitiesEntityBatcher {
    private static final int INSTANCE_FLOATS = 16;
    private static final int MAX_CACHED_MESHES = 128;
    private static final long MAX_CACHE_BYTES = 48L * 1024L * 1024L;

    private static final RentitiesGpuDrawBackend DRAW_BACKEND = new RentitiesGpuDrawBackend();
    private static final Map<RenderPipeline, RenderPipeline> PIPELINES = new IdentityHashMap<>();
    private static final LinkedHashMap<MeshKey, GpuMesh> MESHES = new LinkedHashMap<>(32, 0.75f, true);
    private static final List<QueuedModel> QUEUED = new ArrayList<>();
    private static long cachedMeshBytes;
    private static boolean solidPassActive;
    private static boolean vulkanAvailable;
    private static boolean failureLogged;

    private RentitiesEntityBatcher() {
    }

    public static void beginSolidPass() {
        flushVanishedQueue();
        QUEUED.clear();
        solidPassActive = true;
        vulkanAvailable = false;

        HeliumConfig config = HeliumClient.getConfig();
        if (config == null || !config.modEnabled || !config.rentitiesGpuSubmission || !DRAW_BACKEND.isHealthy()) {
            return;
        }

        try {
            vulkanAvailable = com.helium.rentities.gpu.RentitiesGpuCapabilities.query().vulkan();
        } catch (Throwable ignored) {
            vulkanAvailable = false;
        }
    }

    public static boolean tryQueue(Object submitObject, Object renderTypeObject, Object fallbackBufferObject) {
        if (!solidPassActive || !vulkanAvailable || submitObject == null
                || !(renderTypeObject instanceof RenderType renderType)
                || !(fallbackBufferObject instanceof VertexConsumer fallbackBuffer)) {
            return false;
        }

        if (!isSupportedSubmit(submitObject, renderType)) {
            return false;
        }

        MeshData mesh = null;
        try {
            SubmitNodeStorage.ModelSubmit<?> submit = (SubmitNodeStorage.ModelSubmit<?>) submitObject;
            Model<?> model = submit.model();
            if (model == null || submit.state() == null) {
                return false;
            }

            // The capture intentionally excludes the entity/world pose. That
            // matrix is supplied per instance below, so geometry can be shared.
            try (ByteBufferBuilder arena = new ByteBufferBuilder(Math.max(64 * 1024, renderType.bufferSize()))) {
                BufferBuilder capture = new BufferBuilder(arena, VertexFormat.Mode.QUADS, DefaultVertexFormat.ENTITY);
                ((Model) model).setupAnim(submit.state());
                model.renderToBuffer(new PoseStack(), capture, submit.lightCoords(), submit.overlayCoords(), submit.tintedColor());
                mesh = capture.build();
                if (mesh == null || mesh.drawState().vertexCount() == 0 || mesh.drawState().indexCount() == 0) {
                    return false;
                }

                MeshKey key = meshKey(mesh);
                GpuMesh gpuMesh = getOrCreateMesh(key, mesh);
                if (gpuMesh == null) {
                    return false;
                }

                float[] transform = new float[INSTANCE_FLOATS];
                submit.pose().pose().get(transform);
                QUEUED.add(new QueuedModel(renderType, submit, fallbackBuffer, gpuMesh, transform));
                return true;
            }
        } catch (Throwable failure) {
            logFailure("Could not prepare an entity model for Rentities batching", failure);
            return false;
        } finally {
            if (mesh != null) {
                try {
                    mesh.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public static void endSolidPass() {
        if (!solidPassActive) {
            return;
        }
        solidPassActive = false;

        if (QUEUED.isEmpty()) {
            return;
        }

        Map<GroupKey, List<QueuedModel>> groups = new LinkedHashMap<>();
        for (QueuedModel model : QUEUED) {
            groups.computeIfAbsent(new GroupKey(model.renderType, model.mesh.key), ignored -> new ArrayList<>()).add(model);
        }

        for (List<QueuedModel> group : groups.values()) {
            if (!drawGroup(group)) {
                for (QueuedModel model : group) {
                    renderVanillaFallback(model);
                }
            }
        }

        QUEUED.clear();
        trimMeshCache();
    }

    private static boolean isSupportedSubmit(Object submitObject, RenderType renderType) {
        try {
            SubmitNodeStorage.ModelSubmit<?> submit = (SubmitNodeStorage.ModelSubmit<?>) submitObject;
            if (submit.sprite() != null || submit.outlineColor() != 0 || submit.crumblingOverlay() != null) {
                return false;
            }
            if (renderType.hasBlending() || renderType.isOutline()
                    || !renderType.format().equals(DefaultVertexFormat.ENTITY)
                    || renderType.mode() != VertexFormat.Mode.QUADS) {
                return false;
            }
            RenderPipeline base = renderType.pipeline();
            if (!Identifier.withDefaultNamespace("core/entity").equals(base.getVertexShader())
                    || !Identifier.withDefaultNamespace("core/entity").equals(base.getFragmentShader())) {
                return false;
            }
            if (!base.getSamplers().contains("Sampler0")) {
                return false;
            }
            if (!base.getVertexFormat().equals(DefaultVertexFormat.ENTITY)
                    || base.getVertexFormatMode() != VertexFormat.Mode.QUADS) {
                return false;
            }

            RenderSetup setup = ((RenderTypeAccessor) renderType).helium$getSetup();
            Map<String, RenderSetup.TextureAndSampler> boundTextures = setup.getTextures();
            for (String sampler : base.getSamplers()) {
                if (!boundTextures.containsKey(sampler)) {
                    return false;
                }
            }
            RenderSetupAccessor accessor = (RenderSetupAccessor) setup;
            if (accessor.helium$getTextureTransform() != TextureTransform.DEFAULT_TEXTURING
                    || accessor.helium$getLayeringTransform() != LayeringTransform.NO_LAYERING) {
                return false;
            }

            // The stock entity shader uses only these standard blocks. Unknown
            // uniforms/samplers are left to vanilla rather than guessed at.
            for (RenderPipeline.UniformDescription uniform : base.getUniforms()) {
                String name = uniform.name();
                if (!name.equals("DynamicTransforms") && !name.equals("Projection")
                        && !name.equals("Fog") && !name.equals("Lighting")) {
                    return false;
                }
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static MeshKey meshKey(MeshData mesh) {
        ByteBuffer vertices = mesh.vertexBuffer().duplicate();
        long hash = hash64(vertices);
        return new MeshKey(hash, vertices.remaining(), mesh.drawState().indexCount(),
                mesh.drawState().vertexCount(), mesh.drawState().indexType());
    }

    private static long hash64(ByteBuffer source) {
        ByteBuffer bytes = source.duplicate();
        long hash = 0xcbf29ce484222325L;
        while (bytes.hasRemaining()) {
            hash ^= bytes.get() & 0xffL;
            hash *= 0x100000001b3L;
        }
        return hash;
    }

    private static GpuMesh getOrCreateMesh(MeshKey key, MeshData mesh) {
        GpuMesh cached = MESHES.get(key);
        if (cached != null && !cached.vertexBuffer.isClosed()) {
            return cached;
        }

        ByteBuffer vertices = mesh.vertexBuffer().duplicate();
        if (!vertices.hasRemaining()) {
            return null;
        }

        GpuBuffer vertexBuffer = RenderSystem.getDevice().createBuffer(
                () -> "Helium Rentities entity mesh",
                GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST,
                vertices
        );
        GpuMesh created = new GpuMesh(key, vertexBuffer, mesh.drawState().indexCount(),
                mesh.drawState().mode(), mesh.drawState().indexType(), vertices.remaining());
        MESHES.put(key, created);
        cachedMeshBytes += created.byteSize;
        return created;
    }

    private static boolean drawGroup(List<QueuedModel> group) {
        if (group.isEmpty() || !DRAW_BACKEND.isHealthy()) {
            return false;
        }

        RenderType renderType = group.get(0).renderType;
        GpuMesh mesh = group.get(0).mesh;
        RenderPipeline pipeline = getOrCreatePipeline(renderType);
        if (pipeline == null) {
            return false;
        }

        int instanceCount = group.size();
        float[] transforms = new float[Math.multiplyExact(instanceCount, INSTANCE_FLOATS)];
        for (int i = 0; i < instanceCount; i++) {
            System.arraycopy(group.get(i).transform, 0, transforms, i * INSTANCE_FLOATS, INSTANCE_FLOATS);
        }

        try (RentitiesInstanceBuffer instances = new RentitiesInstanceBuffer(
                "Helium Rentities entity instances", instanceCount, INSTANCE_FLOATS)) {
            instances.upload(transforms, transforms.length);

            RenderSetup setup = ((RenderTypeAccessor) renderType).helium$getSetup();
            Map<String, RenderSetup.TextureAndSampler> textures = setup.getTextures();
            RenderTarget target = renderType.outputTarget().getRenderTarget();
            if (target == null || target.getColorTextureView() == null) {
                return false;
            }

            GpuTextureView colorTexture = RenderSystem.outputColorTextureOverride != null
                    ? RenderSystem.outputColorTextureOverride : target.getColorTextureView();
            GpuTextureView depthTexture = target.useDepth
                    ? (RenderSystem.outputDepthTextureOverride != null
                        ? RenderSystem.outputDepthTextureOverride : target.getDepthTextureView())
                    : null;

            CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
            try (RenderPass pass = encoder.createRenderPass(
                    () -> "Helium Rentities entity batch",
                    colorTexture,
                    OptionalInt.empty(),
                    depthTexture,
                    OptionalDouble.empty())) {
                pass.setPipeline(pipeline);
                ScissorState scissor = RenderSystem.getScissorStateForRenderTypeDraws();
                if (scissor.enabled()) {
                    pass.enableScissor(scissor.x(), scissor.y(), scissor.width(), scissor.height());
                }

                RenderSystem.bindDefaultUniforms(pass);
                pass.setUniform("DynamicTransforms", RenderSystem.getDynamicUniforms().writeTransform(
                        RenderSystem.getModelViewMatrixCopy(), TextureTransform.DEFAULT_TEXTURING.createMatrix()));

                for (Map.Entry<String, RenderSetup.TextureAndSampler> entry : textures.entrySet()) {
                    RenderSetup.TextureAndSampler texture = entry.getValue();
                    pass.bindTexture(entry.getKey(), texture.textureView(), texture.sampler());
                }

                RenderSystem.AutoStorageIndexBuffer autoIndices = RenderSystem.getSequentialBuffer(mesh.mode);
                GpuBuffer indexBuffer = autoIndices.getBuffer(mesh.indexCount);
                if (!DRAW_BACKEND.tryDrawInstanced(
                        pass,
                        pipeline,
                        mesh.vertexBuffer,
                        indexBuffer,
                        autoIndices.type(),
                        instances.buffer(),
                        "RentitiesInstances",
                        mesh.indexCount,
                        instanceCount,
                        0,
                        0)) {
                    return false;
                }
            }
            return true;
        } catch (Throwable failure) {
            logFailure("Rentities instanced draw failed; restoring vanilla model submits", failure);
            return false;
        }
    }

    private static RenderPipeline getOrCreatePipeline(RenderType renderType) {
        RenderPipeline base = renderType.pipeline();
        RenderPipeline cached = PIPELINES.get(base);
        if (cached != null) {
            return cached;
        }

        try {
            RenderPipeline.Builder builder = RenderPipeline.builder()
                    .withLocation(Identifier.fromNamespaceAndPath(
                            "helium",
                            "rentities/entity/" + base.getLocation().getNamespace() + "/"
                                    + base.getLocation().getPath().replace('/', '_')))
                    .withVertexShader(Identifier.fromNamespaceAndPath("helium", "core/rentities_entity"))
                    .withFragmentShader(Identifier.fromNamespaceAndPath("helium", "core/rentities_entity"));

            for (String sampler : base.getSamplers()) {
                builder.withSampler(sampler);
            }
            for (RenderPipeline.UniformDescription uniform : base.getUniforms()) {
                if (uniform.gpuFormat() == null) {
                    builder.withUniform(uniform.name(), uniform.type());
                } else {
                    builder.withUniform(uniform.name(), uniform.type(), uniform.gpuFormat());
                }
            }
            builder.withUniform("RentitiesInstances", UniformType.TEXEL_BUFFER, GpuFormat.RGBA32_FLOAT);

            ShaderDefines defines = base.getShaderDefines();
            for (String flag : defines.flags()) {
                builder.withShaderDefine(flag);
            }
            if (!base.getSamplers().contains("Sampler1") && !defines.flags().contains("NO_OVERLAY")) {
                builder.withShaderDefine("NO_OVERLAY");
            }
            if (!base.getSamplers().contains("Sampler2") && !defines.flags().contains("EMISSIVE")) {
                builder.withShaderDefine("EMISSIVE");
            }
            for (Map.Entry<String, String> define : defines.values().entrySet()) {
                String value = define.getValue();
                try {
                    builder.withShaderDefine(define.getKey(), Integer.parseInt(value));
                } catch (NumberFormatException notInteger) {
                    try {
                        builder.withShaderDefine(define.getKey(), Float.parseFloat(value));
                    } catch (NumberFormatException notFloat) {
                        return null;
                    }
                }
            }

            builder.withCull(base.isCull())
                    .withPolygonMode(base.getPolygonMode())
                    .withColorTargetState(base.getColorTargetState())
                    .withDepthStencilState(Optional.ofNullable(base.getDepthStencilState()))
                    .withVertexFormat(DefaultVertexFormat.ENTITY, VertexFormat.Mode.QUADS);

            RenderPipeline created = builder.build();
            CompiledRenderPipeline compiled = RenderSystem.getDevice().precompilePipeline(created);
            if (compiled == null || !compiled.isValid()) {
                return null;
            }
            PIPELINES.put(base, created);
            return created;
        } catch (Throwable failure) {
            logFailure("Rentities entity pipeline could not be compiled; using vanilla", failure);
            return null;
        }
    }

    private static void renderVanillaFallback(QueuedModel queued) {
        try {
            SubmitNodeStorage.ModelSubmit<?> submit = queued.submit;
            Model model = submit.model();
            PoseStack poseStack = new PoseStack();
            poseStack.last().set(submit.pose());
            model.setupAnim(submit.state());
            model.renderToBuffer(poseStack, queued.fallbackBuffer,
                    submit.lightCoords(), submit.overlayCoords(), submit.tintedColor());
        } catch (Throwable failure) {
            logFailure("Rentities fallback could not render a queued model", failure);
        }
    }

    private static void flushVanishedQueue() {
        if (QUEUED.isEmpty()) {
            return;
        }
        for (QueuedModel queued : QUEUED) {
            renderVanillaFallback(queued);
        }
    }

    private static void trimMeshCache() {
        var iterator = MESHES.entrySet().iterator();
        while ((MESHES.size() > MAX_CACHED_MESHES || cachedMeshBytes > MAX_CACHE_BYTES) && iterator.hasNext()) {
            Map.Entry<MeshKey, GpuMesh> entry = iterator.next();
            iterator.remove();
            cachedMeshBytes -= entry.getValue().byteSize;
            try {
                entry.getValue().vertexBuffer.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void logFailure(String message, Throwable failure) {
        if (!failureLogged) {
            failureLogged = true;
            HeliumClient.LOGGER.warn("[Rentities] {}; the affected models will use vanilla rendering", message, failure);
        }
    }

    private record MeshKey(long hash, int vertexBytes, int indexCount, int vertexCount, VertexFormat.IndexType indexType) {
    }

    private static final class GpuMesh {
        private final MeshKey key;
        private final GpuBuffer vertexBuffer;
        private final int indexCount;
        private final VertexFormat.Mode mode;
        private final VertexFormat.IndexType indexType;
        private final long byteSize;

        private GpuMesh(MeshKey key, GpuBuffer vertexBuffer, int indexCount,
                        VertexFormat.Mode mode, VertexFormat.IndexType indexType, long byteSize) {
            this.key = key;
            this.vertexBuffer = vertexBuffer;
            this.indexCount = indexCount;
            this.mode = mode;
            this.indexType = indexType;
            this.byteSize = byteSize;
        }
    }

    private record QueuedModel(RenderType renderType, SubmitNodeStorage.ModelSubmit<?> submit,
                               VertexConsumer fallbackBuffer, GpuMesh mesh, float[] transform) {
    }

    private record GroupKey(RenderType renderType, MeshKey mesh) {
    }
}
