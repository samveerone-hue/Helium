package com.helium.rentities.entities;

import com.helium.HeliumClient;
import com.helium.config.HeliumConfig;
import com.helium.mixin.render.ModelPartAccessor;
import com.helium.rentities.gpu.RentitiesGpuCapabilities;
import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.IndexType;
import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.pipeline.BindGroupLayout;
import com.mojang.blaze3d.pipeline.CompiledRenderPipeline;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.shaders.UniformType;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.resources.Identifier;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;

/**
 * 26.2 Rentities mesh/instance path.
 *
 * Vanilla still evaluates each model's setupAnim on the render thread. The
 * immutable ModelPart geometry is baked once into Blaze3D vertex/index buffers;
 * current part transforms are written to a texel buffer and one instance record
 * per model is streamed to a second vertex binding. Minecraft owns the device,
 * pipelines, output target and RenderPass, so the same code is usable by its
 * Vulkan and OpenGL implementations.
 *
 * The first supported set is deliberately narrow: ENTITY_SOLID,
 * ENTITY_CUTOUT and ENTITY_CUTOUT_CULL, with no sorting, sprite/decal wrappers,
 * outlines or blending. Other model groups are left entirely to vanilla.
 */
public final class RentitiesEntityBatcher {
    private static final int VERTEX_FLOATS = 9;
    private static final int VERTEX_STRIDE = 36;
    private static final int BONE_FLOATS = 28;
    private static final int BONE_STRIDE = 112;
    private static final int INSTANCE_STRIDE = 112;
    private static final int MAX_INSTANCES = 2048;
    private static final int MAX_BONES = 32768;
    private static final int MAX_MESHES = 128;
    private static final long MAX_MESH_BYTES = 48L * 1024L * 1024L;

    private static final VertexFormatHolder FORMATS = new VertexFormatHolder();
    private static final BindGroupLayout BONES_LAYOUT = BindGroupLayout.builder()
            .withUniform("Bones", UniformType.TEXEL_BUFFER, GpuFormat.RGBA32_FLOAT)
            .build();

    private static final IdentityHashMap<RenderPipeline, RenderPipeline> PIPELINES = new IdentityHashMap<>();
    private static final Set<RenderPipeline> FAILED_PIPELINES = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    private static final IdentityHashMap<ModelPart, Topology> TOPOLOGIES = new IdentityHashMap<>();
    private static final LinkedHashMap<StructuralKey, Mesh> MESHES = new LinkedHashMap<>(32, 0.75f, true);
    private static final Map<Integer, PreparedGroup> PENDING_GROUPS = new LinkedHashMap<>();
    private static final Set<Integer> STRICTLY_ORDERED_GROUPS = new java.util.HashSet<>();

    private static GpuBuffer boneBuffer;
    private static GpuBuffer instanceBuffer;
    private static ByteBuffer boneStaging;
    private static ByteBuffer instanceStaging;
    private static long cachedMeshBytes;
    private static long resourceGeneration;
    private static boolean backendHealthy = true;
    private static boolean failureLogged;

    private static final PoseExtractor POSE_EXTRACTOR = new PoseExtractor();

    private RentitiesEntityBatcher() {
    }

    /**
     * Called at ModelFeatureRenderer.buildGroup HEAD. The whole group is
     * preflighted before vanilla is suppressed; mixed/unsupported groups remain
     * vanilla, avoiding partial entity loss during preparation.
     */
    public static boolean prepareGroup(int groupIndex, List<ModelFeatureRenderer.Submit<?>> submits) {
        if (STRICTLY_ORDERED_GROUPS.contains(groupIndex)
                || submits == null || submits.size() < 2 || !backendHealthy || !enabledOnVulkan()) {
            return false;
        }

        PreparedGroup preparedGroup = null;
        try {
            RenderType renderType = submits.getFirst().renderType();
            Descriptor descriptor = descriptor(renderType);
            if (descriptor == null || !isEligibleRenderType(renderType)) {
                return false;
            }

            // Keep group ordering and material state exact. The first pass only
            // replaces a single homogeneous RenderType group at a time.
            for (ModelFeatureRenderer.Submit<?> submit : submits) {
                if (submit.renderType() != renderType
                        || submit.sprite() != null
                        || submit.sheetedDecalPose() != null
                        || submit.model() == null
                        || submit.state() == null) {
                    return false;
                }
            }

            PreparedRenderType prepared = renderType.prepare();
            RenderPipeline gpuPipeline = pipelineFor(renderType.pipeline(), descriptor);
            if (gpuPipeline == null || !hasRequiredTextures(prepared)) {
                return false;
            }

            ensureStreamingBuffers();
            if (!backendHealthy || boneBuffer == null || instanceBuffer == null) {
                return false;
            }

            List<QueuedModel> queued = new ArrayList<>(submits.size());
            int totalBones = 0;
            for (ModelFeatureRenderer.Submit<?> submit : submits) {
                Model<?> model = submit.model();
                if (!usesStandardModelRender(model)) {
                    return false;
                }

                ((Model) model).setupAnim(submit.state());
                ModelPart root = model.root();
                Topology topology = topologyFor(root);
                if (topology.nodes.size() == 0) {
                    return false;
                }

                Mesh mesh = meshFor(topology);
                if (mesh == null) {
                    return false;
                }

                BoneData pose = POSE_EXTRACTOR.extract(topology);
                totalBones = Math.addExact(totalBones, topology.nodes.size());
                if (totalBones > MAX_BONES) {
                    return false;
                }

                float[] rootMatrix = new float[16];
                submit.pose().pose().get(rootMatrix);
                queued.add(new QueuedModel(
                        mesh,
                        rootMatrix,
                        pose,
                        submit.lightCoords(),
                        submit.overlayCoords(),
                        submit.tintedColor()
                ));
            }

            if (queued.size() > MAX_INSTANCES) {
                return false;
            }

            preparedGroup = new PreparedGroup(renderType, prepared, gpuPipeline, queued);
            PENDING_GROUPS.put(groupIndex, preparedGroup);
            return true;
        } catch (Throwable failure) {
            logFailure("Could not prepare a supported entity group; vanilla will render it", failure);
            return false;
        }
    }

    /** Resets indices/queues at the start of each vanilla feature-preparation frame. */
    public static void beginGroupPreparation(int groupIndex, boolean strictlyOrdered) {
        if (groupIndex == 0) {
            PENDING_GROUPS.clear();
            STRICTLY_ORDERED_GROUPS.clear();
        }
        if (strictlyOrdered) {
            STRICTLY_ORDERED_GROUPS.add(groupIndex);
        } else {
            STRICTLY_ORDERED_GROUPS.remove(groupIndex);
        }
    }

    /** Called from RenderTypeFeatureRenderer.executeGroup at the matching index. */
    public static boolean executeGroup(int groupIndex) {
        STRICTLY_ORDERED_GROUPS.remove(groupIndex);
        PreparedGroup group = PENDING_GROUPS.remove(groupIndex);
        if (group == null) {
            return false;
        }

        try {
            drawGroup(group);
            return true;
        } catch (Throwable failure) {
            // This is a runtime submission failure after the group was prepared.
            // Permanently stop replacing models so subsequent frames are vanilla.
            // The current already-suppressed group cannot safely be replayed into
            // Minecraft's consumed StagedVertexBuffer; fail closed from next frame.
            disableBackend("GPU entity draw failed; future groups will use vanilla", failure);
            return true;
        }
    }

    private static boolean enabledOnVulkan() {
        HeliumConfig config = HeliumClient.getConfig();
        if (config == null || !config.modEnabled || !config.rentitiesGpuSubmission) {
            return false;
        }
        try {
            return RentitiesGpuCapabilities.query().vulkan();
        } catch (Throwable failure) {
            return false;
        }
    }

    private static boolean isEligibleRenderType(RenderType type) {
        return !type.hasBlending() && !type.isOutline() && !type.sortOnUpload() && !type.affectsCrumbling();
    }

    private static boolean usesStandardModelRender(Model<?> model) {
        try {
            return model.getClass().getMethod(
                    "renderToBuffer",
                    PoseStack.class,
                    com.mojang.blaze3d.vertex.VertexConsumer.class,
                    int.class,
                    int.class,
                    int.class
            ).getDeclaringClass() == Model.class;
        } catch (ReflectiveOperationException failure) {
            return false;
        }
    }

    private static boolean hasRequiredTextures(PreparedRenderType prepared) {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        for (PreparedRenderType.Texture texture : prepared.textures()) {
            names.add(texture.name());
        }
        return names.contains("Sampler0") && names.contains("Sampler1") && names.contains("Sampler2");
    }

    private static Descriptor descriptor(RenderType type) {
        RenderPipeline pipeline = type.pipeline();
        if (pipeline == RenderPipelines.ENTITY_SOLID) {
            return Descriptor.ENTITY_SOLID;
        }
        if (pipeline == RenderPipelines.ENTITY_CUTOUT) {
            return Descriptor.ENTITY_CUTOUT;
        }
        if (pipeline == RenderPipelines.ENTITY_CUTOUT_CULL) {
            return Descriptor.ENTITY_CUTOUT_CULL;
        }
        return null;
    }

    private static RenderPipeline pipelineFor(RenderPipeline source, Descriptor descriptor) {
        RenderPipeline existing = PIPELINES.get(source);
        if (existing != null) {
            return existing;
        }
        if (FAILED_PIPELINES.contains(source)) {
            return null;
        }

        try {
            RenderPipeline.Builder builder = RenderPipeline.builder(RenderPipelines.MATRICES_FOG_LIGHT_DIR_SNIPPET)
                    .withLocation(Identifier.fromNamespaceAndPath("helium", "rentities/" + descriptor.key))
                    .withVertexShader(Identifier.fromNamespaceAndPath("helium", "core/rentities_modelpart"))
                    .withFragmentShader(Identifier.fromNamespaceAndPath("helium", "core/rentities_modelpart"))
                    .withBindGroupLayout(BONES_LAYOUT)
                    .withBindGroupLayout(BindGroupLayouts.SAMPLER0_SAMPLER1_SAMPLER2)
                    .withColorTargetState(source.getColorTargetState())
                    .withDepthStencilState(Optional.ofNullable(source.getDepthStencilState()))
                    .withCull(source.isCull())
                    .withVertexBinding(0, FORMATS.mesh)
                    .withVertexBinding(1, FORMATS.instance)
                    .withPrimitiveTopology(PrimitiveTopology.TRIANGLES);

            if (descriptor.perFaceLighting) {
                builder.withShaderDefine("HELIUM_PER_FACE");
            }
            if (descriptor.alphaCutout) {
                builder.withShaderDefine("HELIUM_ALPHA_CUTOUT");
            }

            RenderPipeline pipeline = RenderPipelines.register(builder.build());
            CompiledRenderPipeline compiled = RenderSystem.getDevice().precompilePipeline(pipeline);
            if (compiled == null || !compiled.isValid()) {
                FAILED_PIPELINES.add(source);
                return null;
            }
            PIPELINES.put(source, pipeline);
            return pipeline;
        } catch (Throwable failure) {
            FAILED_PIPELINES.add(source);
            logFailure("Could not compile the Rentities entity render pipeline; vanilla will render it", failure);
            return null;
        }
    }

    private static void ensureStreamingBuffers() {
        if (boneBuffer != null && instanceBuffer != null
                && !boneBuffer.isClosed() && !instanceBuffer.isClosed()) {
            return;
        }

        try {
            var device = RenderSystem.getDevice();
            boneBuffer = device.createBuffer(
                    () -> "Helium Rentities bone palettes",
                    GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER | GpuBuffer.USAGE_COPY_DST,
                    (long) MAX_BONES * BONE_STRIDE);
            instanceBuffer = device.createBuffer(
                    () -> "Helium Rentities model instances",
                    GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST,
                    (long) MAX_INSTANCES * INSTANCE_STRIDE);
            boneStaging = MemoryUtil.memAlloc(MAX_BONES * BONE_STRIDE);
            instanceStaging = MemoryUtil.memAlloc(MAX_INSTANCES * INSTANCE_STRIDE);
        } catch (Throwable failure) {
            disableBackend("Could not allocate Rentities GPU streaming buffers", failure);
        }
    }

    private static Topology topologyFor(ModelPart root) {
        Topology topology = TOPOLOGIES.get(root);
        if (topology != null) {
            return topology;
        }
        topology = Topology.inspect(root, 256, 64);
        TOPOLOGIES.put(root, topology);
        if (TOPOLOGIES.size() > 512) {
            TOPOLOGIES.clear();
            TOPOLOGIES.put(root, topology);
        }
        return topology;
    }

    private static Mesh meshFor(Topology topology) {
        Mesh cached = MESHES.get(topology.key);
        if (cached != null && !cached.vertices.isClosed() && !cached.indices.isClosed()) {
            return cached;
        }

        if (MESHES.size() >= MAX_MESHES) {
            return null;
        }
        MeshCpu cpu = MeshCpu.bake(topology, 1_000_000);
        long estimatedBytes = (long) cpu.vertexData.length * Float.BYTES
                + (long) cpu.indexData.length * Integer.BYTES;
        if (cpu.vertexData.length == 0 || cpu.indexData.length == 0
                || estimatedBytes > MAX_MESH_BYTES - cachedMeshBytes) {
            return null;
        }

        ByteBuffer vertices = MemoryUtil.memAlloc(Math.multiplyExact(cpu.vertexData.length, Float.BYTES));
        ByteBuffer indices = MemoryUtil.memAlloc(Math.multiplyExact(cpu.indexData.length, Integer.BYTES));
        try {
            for (float value : cpu.vertexData) {
                vertices.putFloat(value);
            }
            for (int value : cpu.indexData) {
                indices.putInt(value);
            }
            vertices.flip();
            indices.flip();

            var device = RenderSystem.getDevice();
            GpuBuffer vertexBuffer = null;
            GpuBuffer indexBuffer = null;
            try {
                vertexBuffer = device.createBuffer(
                        () -> "Helium Rentities mesh vertices",
                        GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST,
                        vertices);
                indexBuffer = device.createBuffer(
                        () -> "Helium Rentities mesh indices",
                        GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_COPY_DST,
                        indices);

                Mesh mesh = new Mesh(topology.key, vertexBuffer, indexBuffer,
                        cpu.indexData.length, cpu.vertexData.length * Float.BYTES + cpu.indexData.length * Integer.BYTES);
                MESHES.put(topology.key, mesh);
                cachedMeshBytes += mesh.byteSize;
                return mesh;
            } catch (Throwable failure) {
                if (vertexBuffer != null && !vertexBuffer.isClosed()) vertexBuffer.close();
                if (indexBuffer != null && !indexBuffer.isClosed()) indexBuffer.close();
                if (failure instanceof RuntimeException runtimeFailure) throw runtimeFailure;
                if (failure instanceof Error error) throw error;
                throw new IllegalStateException("Could not upload Rentities mesh buffers", failure);
            }
        } finally {
            MemoryUtil.memFree(vertices);
            MemoryUtil.memFree(indices);
        }
    }


    private static void drawGroup(PreparedGroup group) {
        if (group.models.isEmpty() || boneBuffer == null || instanceBuffer == null) {
            throw new IllegalStateException("Rentities GPU buffers unavailable at draw time");
        }

        // Merge adjacent identical meshes only. This keeps the submit order
        // exactly as vanilla supplied it, including when the caller marks the
        // feature group as strictly ordered.
        boneStaging.clear();
        instanceStaging.clear();
        List<DrawBatch> drawBatches = new ArrayList<>();
        int instanceBase = 0;
        int boneCount = 0;

        for (QueuedModel model : group.models) {
            int modelBones = model.bones.matrices.length / BONE_FLOATS;
            if (boneCount + modelBones > MAX_BONES || instanceBase >= MAX_INSTANCES) {
                throw new IllegalStateException("Rentities per-frame instance or bone capacity exceeded");
            }

            writeBones(boneStaging, model.bones);
            writeInstance(instanceStaging, model, boneCount);
            boneCount += modelBones;

            if (!drawBatches.isEmpty()
                    && drawBatches.get(drawBatches.size() - 1).mesh == model.mesh) {
                DrawBatch previous = drawBatches.remove(drawBatches.size() - 1);
                drawBatches.add(new DrawBatch(previous.mesh, previous.firstInstance, previous.instanceCount + 1));
            } else {
                drawBatches.add(new DrawBatch(model.mesh, instanceBase, 1));
            }
            instanceBase++;
        }

        int boneBytes = boneStaging.position();
        int instanceBytes = instanceStaging.position();
        boneStaging.flip();
        instanceStaging.flip();

        CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
        encoder.writeToBuffer(boneBuffer.slice(0, boneBytes), boneStaging);
        encoder.writeToBuffer(instanceBuffer.slice(0, instanceBytes), instanceStaging);

        RenderTarget target = group.prepared.outputTarget().getRenderTarget();
        var color = RenderSystem.outputColorTextureOverride != null
                ? RenderSystem.outputColorTextureOverride
                : target.getColorTextureView();
        var depth = target.useDepth
                ? (RenderSystem.outputDepthTextureOverride != null
                        ? RenderSystem.outputDepthTextureOverride
                        : target.getDepthTextureView())
                : null;

        try (RenderPass pass = encoder.createRenderPass(
                () -> "Helium Rentities model batches",
                color,
                Optional.empty(),
                depth,
                OptionalDouble.empty())) {
            pass.setPipeline(group.pipeline);
            if (group.prepared.scissorState().enabled()) {
                var scissor = group.prepared.scissorState();
                pass.enableScissor(scissor.x(), scissor.y(), scissor.width(), scissor.height());
            }

            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("DynamicTransforms", group.prepared.dynamicTransforms());
            pass.setUniform("Bones", boneBuffer);
            for (PreparedRenderType.Texture texture : group.prepared.textures()) {
                pass.bindTexture(texture.name(), texture.textureView(), texture.sampler());
            }

            for (DrawBatch batch : drawBatches) {
                pass.setVertexBuffer(0, batch.mesh.vertices.slice());
                pass.setVertexBuffer(1, instanceBuffer.slice(
                        (long) batch.firstInstance * INSTANCE_STRIDE,
                        (long) batch.instanceCount * INSTANCE_STRIDE));
                pass.setIndexBuffer(batch.mesh.indices, IndexType.INT);
                pass.drawIndexed(batch.mesh.indexCount, batch.instanceCount, 0, 0, 0);
            }
        }
    }

    private static void writeBones(ByteBuffer out, BoneData data) {
        float[] values = data.matrices;
        int count = values.length / BONE_FLOATS;
        for (int bone = 0; bone < count; bone++) {
            boolean visible = (data.visibility[bone >>> 6] & (1L << (bone & 63))) != 0;
            int base = bone * BONE_FLOATS;
            for (int component = 0; component < BONE_FLOATS; component++) {
                out.putFloat(visible ? values[base + component] : 0.0f);
            }
        }
    }

    private static void writeInstance(ByteBuffer out, QueuedModel model, int boneBase) {
        for (float value : model.rootMatrix) {
            out.putFloat(value);
        }

        int tint = model.tint;
        out.putInt(boneBase)
                .putInt(model.light)
                .putInt(model.overlay)
                .putInt(-1);
        out.putFloat(((tint >>> 16) & 255) / 255.0f)
                .putFloat(((tint >>> 8) & 255) / 255.0f)
                .putFloat((tint & 255) / 255.0f)
                .putFloat(((tint >>> 24) & 255) / 255.0f)
                .putFloat(0.0f)
                .putFloat(0.0f)
                .putFloat(1.0f)
                .putFloat(1.0f);
    }

    public static void clearCaches() {
        PENDING_GROUPS.clear();
        STRICTLY_ORDERED_GROUPS.clear();
        releaseMeshCache();
        resourceGeneration++;
        closeStreamingBuffers();
        backendHealthy = true;
    }

    public static void close() {
        clearCaches();
        backendHealthy = false;
    }

    private static void closeStreamingBuffers() {
        if (boneBuffer != null) {
            try {
                if (!boneBuffer.isClosed()) boneBuffer.close();
            } catch (Throwable ignored) {
            }
            boneBuffer = null;
        }
        if (instanceBuffer != null) {
            try {
                if (!instanceBuffer.isClosed()) instanceBuffer.close();
            } catch (Throwable ignored) {
            }
            instanceBuffer = null;
        }
        if (boneStaging != null) {
            MemoryUtil.memFree(boneStaging);
            boneStaging = null;
        }
        if (instanceStaging != null) {
            MemoryUtil.memFree(instanceStaging);
            instanceStaging = null;
        }
    }

    private static void disableBackend(String message, Throwable failure) {
        backendHealthy = false;
        PENDING_GROUPS.clear();
        STRICTLY_ORDERED_GROUPS.clear();
        releaseMeshCache();
        closeStreamingBuffers();
        logFailure(message, failure);
    }

    private static void releaseMeshCache() {
        for (Mesh mesh : MESHES.values()) {
            try {
                mesh.close();
            } catch (Throwable ignored) {
            }
        }
        MESHES.clear();
        TOPOLOGIES.clear();
        cachedMeshBytes = 0L;
    }

    private static void logFailure(String message, Throwable failure) {
        if (!failureLogged) {
            failureLogged = true;
            HeliumClient.LOGGER.warn("[Rentities] {}; future entity groups use vanilla rendering", message, failure);
        }
    }

    private enum Descriptor {
        ENTITY_SOLID("entity_solid", false, false),
        ENTITY_CUTOUT("entity_cutout", true, true),
        ENTITY_CUTOUT_CULL("entity_cutout_cull", false, true);

        final String key;
        final boolean perFaceLighting;
        final boolean alphaCutout;

        Descriptor(String key, boolean perFaceLighting, boolean alphaCutout) {
            this.key = key;
            this.perFaceLighting = perFaceLighting;
            this.alphaCutout = alphaCutout;
        }
    }

    private static final class VertexFormatHolder {
        final com.mojang.blaze3d.vertex.VertexFormat mesh =
                com.mojang.blaze3d.vertex.VertexFormat.builder(0)
                        .addAttribute("Position", GpuFormat.RGB32_FLOAT)
                        .addAttribute("Normal", GpuFormat.RGB32_FLOAT)
                        .addAttribute("UV0", GpuFormat.RG32_FLOAT)
                        .addAttribute("BoneIndex", GpuFormat.R32_FLOAT)
                        .build();

        final com.mojang.blaze3d.vertex.VertexFormat instance =
                com.mojang.blaze3d.vertex.VertexFormat.builder(1)
                        .addAttribute("RootMatrix", GpuFormat.RGBA32_FLOAT, 4)
                        .addAttribute("BoneBase", GpuFormat.R32_SINT)
                        .addAttribute("PackedLight", GpuFormat.R32_SINT)
                        .addAttribute("PackedOverlay", GpuFormat.R32_SINT)
                        .addAttribute("DecalBase", GpuFormat.R32_SINT)
                        .addAttribute("Tint", GpuFormat.RGBA32_FLOAT)
                        .addAttribute("SpriteUvTransform", GpuFormat.RGBA32_FLOAT)
                        .build();
    }

    private static final class Topology {
        final List<Node> nodes;
        final StructuralKey key;

        private Topology(List<Node> nodes, StructuralKey key) {
            this.nodes = nodes;
            this.key = key;
        }

        static Topology inspect(ModelPart root, int maxBones, int maxDepth) {
            List<Node> nodes = new ArrayList<>();
            List<Long> exact = new ArrayList<>();
            visit(root, -1, 0, maxBones, maxDepth, nodes, exact);
            long hash = 0xcbf29ce484222325L;
            for (long value : exact) {
                hash = (hash ^ value) * 0x100000001b3L;
            }
            return new Topology(List.copyOf(nodes), new StructuralKey(hash, List.copyOf(exact)));
        }

        private static void visit(
                ModelPart part,
                int parent,
                int depth,
                int maxBones,
                int maxDepth,
                List<Node> nodes,
                List<Long> exact) {
            if (depth > maxDepth || nodes.size() >= maxBones) {
                throw new IllegalArgumentException("ModelPart hierarchy exceeds Rentities limits");
            }

            int index = nodes.size();
            nodes.add(new Node(part, parent, index));
            ModelPartAccessor access = (ModelPartAccessor) (Object) part;
            exact.add((long) parent);
            exact.add((long) access.helium$cubes().size());
            exact.add((long) access.helium$children().size());
            var initial = part.getInitialPose();
            exact.add((long) Float.floatToRawIntBits(initial.x()));
            exact.add((long) Float.floatToRawIntBits(initial.y()));
            exact.add((long) Float.floatToRawIntBits(initial.z()));

            for (ModelPart.Cube cube : access.helium$cubes()) {
                exact.add((long) cube.polygons.length);
                for (ModelPart.Polygon polygon : cube.polygons) {
                    exact.add((long) polygon.vertices().length);
                    exact.add((long) Float.floatToRawIntBits(polygon.normal().x()));
                    exact.add((long) Float.floatToRawIntBits(polygon.normal().y()));
                    exact.add((long) Float.floatToRawIntBits(polygon.normal().z()));
                    for (ModelPart.Vertex vertex : polygon.vertices()) {
                        exact.add((long) Float.floatToRawIntBits(vertex.worldX()));
                        exact.add((long) Float.floatToRawIntBits(vertex.worldY()));
                        exact.add((long) Float.floatToRawIntBits(vertex.worldZ()));
                        exact.add((long) Float.floatToRawIntBits(vertex.u()));
                        exact.add((long) Float.floatToRawIntBits(vertex.v()));
                    }
                }
            }

            for (ModelPart child : access.helium$children().values()) {
                visit(child, index, depth + 1, maxBones, maxDepth, nodes, exact);
            }
        }
    }

    private record Node(ModelPart part, int parent, int index) {
    }

    private record StructuralKey(long fingerprint, List<Long> exact) {
        @Override
        public int hashCode() {
            return Long.hashCode(fingerprint);
        }
    }

    private static final class MeshCpu {
        final float[] vertexData;
        final int[] indexData;

        private MeshCpu(float[] vertexData, int[] indexData) {
            this.vertexData = vertexData;
            this.indexData = indexData;
        }

        static MeshCpu bake(Topology topology, int maxIndices) {
            List<Float> vertices = new ArrayList<>();
            List<Integer> indices = new ArrayList<>();
            for (Node node : topology.nodes) {
                ModelPartAccessor access = (ModelPartAccessor) (Object) node.part;
                for (ModelPart.Cube cube : access.helium$cubes()) {
                    for (ModelPart.Polygon polygon : cube.polygons) {
                        if (polygon.vertices().length != 4) {
                            throw new IllegalArgumentException("Rentities currently expects quad ModelPart polygons");
                        }
                        int base = vertices.size() / VERTEX_FLOATS;
                        for (ModelPart.Vertex vertex : polygon.vertices()) {
                            vertices.add(vertex.worldX());
                            vertices.add(vertex.worldY());
                            vertices.add(vertex.worldZ());
                            vertices.add(polygon.normal().x());
                            vertices.add(polygon.normal().y());
                            vertices.add(polygon.normal().z());
                            vertices.add(vertex.u());
                            vertices.add(vertex.v());
                            vertices.add((float) node.index);
                        }
                        indices.add(base);
                        indices.add(base + 1);
                        indices.add(base + 2);
                        indices.add(base + 2);
                        indices.add(base + 3);
                        indices.add(base);
                        if (indices.size() > maxIndices) {
                            throw new IllegalArgumentException("Rentities mesh index limit exceeded");
                        }
                    }
                }
            }

            float[] packedVertices = new float[vertices.size()];
            for (int i = 0; i < packedVertices.length; i++) {
                packedVertices[i] = vertices.get(i);
            }
            int[] packedIndices = new int[indices.size()];
            for (int i = 0; i < packedIndices.length; i++) {
                packedIndices[i] = indices.get(i);
            }
            return new MeshCpu(packedVertices, packedIndices);
        }
    }

    private static final class Mesh implements AutoCloseable {
        final StructuralKey key;
        final GpuBuffer vertices;
        final GpuBuffer indices;
        final int indexCount;
        final long byteSize;

        private Mesh(StructuralKey key, GpuBuffer vertices, GpuBuffer indices, int indexCount, long byteSize) {
            this.key = key;
            this.vertices = vertices;
            this.indices = indices;
            this.indexCount = indexCount;
            this.byteSize = byteSize;
        }

        @Override
        public void close() {
            if (!vertices.isClosed()) {
                vertices.close();
            }
            if (!indices.isClosed()) {
                indices.close();
            }
        }
    }

    private static final class BoneData {
        final float[] matrices;
        final long[] visibility;

        private BoneData(float[] matrices, long[] visibility) {
            this.matrices = matrices;
            this.visibility = visibility;
        }
    }

    private static final class PoseExtractor {
        private final Matrix4f identity = new Matrix4f();
        private final Matrix3f normalScratch = new Matrix3f();
        private Matrix4f[] matrices = new Matrix4f[0];
        private boolean[] treeVisible = new boolean[0];

        BoneData extract(Topology topology) {
            int count = topology.nodes.size();
            ensureCapacity(count);
            float[] output = new float[Math.multiplyExact(count, BONE_FLOATS)];
            long[] visibility = new long[(count + 63) >>> 6];

            for (Node node : topology.nodes) {
                ModelPart part = node.part;
                Matrix4f matrix = matrices[node.index]
                        .set(node.parent < 0 ? identity : matrices[node.parent])
                        .translate(part.x / 16.0f, part.y / 16.0f, part.z / 16.0f)
                        .rotateZYX(part.zRot, part.yRot, part.xRot)
                        .scale(part.xScale, part.yScale, part.zScale);

                boolean parentVisible = node.parent < 0 || treeVisible[node.parent];
                boolean visible = parentVisible && part.visible;
                treeVisible[node.index] = visible;
                if (visible && !part.skipDraw) {
                    visibility[node.index >>> 6] |= 1L << (node.index & 63);
                }

                int base = node.index * BONE_FLOATS;
                matrix.get(output, base);
                Matrix3f normal = normalScratch.set(matrix).normal();
                output[base + 16] = normal.m00();
                output[base + 17] = normal.m01();
                output[base + 18] = normal.m02();
                output[base + 19] = 0.0f;
                output[base + 20] = normal.m10();
                output[base + 21] = normal.m11();
                output[base + 22] = normal.m12();
                output[base + 23] = 0.0f;
                output[base + 24] = normal.m20();
                output[base + 25] = normal.m21();
                output[base + 26] = normal.m22();
                output[base + 27] = 0.0f;
            }

            return new BoneData(output, visibility);
        }

        private void ensureCapacity(int count) {
            if (matrices.length >= count) {
                return;
            }
            int old = matrices.length;
            int capacity = Math.max(count, old == 0 ? 8 : old + (old >>> 1));
            matrices = Arrays.copyOf(matrices, capacity);
            treeVisible = Arrays.copyOf(treeVisible, capacity);
            for (int i = old; i < capacity; i++) {
                matrices[i] = new Matrix4f();
            }
        }
    }

    private record QueuedModel(
            Mesh mesh,
            float[] rootMatrix,
            BoneData bones,
            int light,
            int overlay,
            int tint) {
    }

    private record DrawBatch(Mesh mesh, int firstInstance, int instanceCount) {
    }

    private record PreparedGroup(
            RenderType renderType,
            PreparedRenderType prepared,
            RenderPipeline pipeline,
            List<QueuedModel> models) {
    }
}
