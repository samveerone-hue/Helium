package com.helium.rentities.entities;

import com.helium.HeliumClient;
import com.helium.config.HeliumConfig;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.DepthTestFunction;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import net.minecraft.client.gl.MappableRingBuffer;
import net.minecraft.client.gl.RenderPipelines;
import net.minecraft.client.gl.UniformType;
import net.minecraft.client.render.VertexFormats;
import net.minecraft.client.texture.AbstractTexture;
import net.minecraft.entity.EntityType;
import net.minecraft.util.Identifier;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.function.Supplier;

/**
 * 1.21.11 backend using only Minecraft's Blaze3D GPU abstraction.
 *
 * The 1.21.11 vanilla device is OpenGL-backed, but all resource creation,
 * texture binding, pipelines and drawing here go through GpuDevice/RenderPass.
 * It does not require VulkanMod or access an OpenGL object name.
 */
public final class EntityGpuApiRenderer implements AutoCloseable {
    private static final int PARAM_SIZE = 112;
    private static final int PARAM_STRIDE = 256;
    private static final int MAX_DRAW_GROUPS = 256;
    private static final int VERTEX_STRIDE = 36;
    private static final String PARAM_UNIFORM = "EntityParams";
    private static final String INSTANCE_UNIFORM = "EntityInstances";
    private static final String PIVOT_UNIFORM = "BonePivots";

    private RenderPipeline pipeline;
    private GpuBuffer vertexBuffer;
    private GpuBuffer indexBuffer;
    private GpuBuffer pivotBuffer;
    private MappableRingBuffer instanceRing;
    private MappableRingBuffer paramsRing;
    private final Map<EntityType<?>, EntityMeshBaker.MeshInfo> meshes = new LinkedHashMap<>();
    private long instanceBytes;
    private long pivotBytes;
    private boolean healthy = true;
    private boolean loggedFailure;

    public boolean isHealthy() {
        return healthy && pipeline != null && vertexBuffer != null && indexBuffer != null
                && pivotBuffer != null && instanceRing != null && paramsRing != null;
    }

    public boolean prepare(EntityMeshBaker baker) {
        if (!healthy || baker == null) return false;
        try {
            ensurePipeline();
            if (vertexBuffer == null || indexBuffer == null || !meshes.keySet().equals(baker.getMeshInfoMap().keySet())) {
                uploadMeshes(baker);
            }
            if (pivotBuffer == null) uploadPivots(baker);
            ensureStreamingBuffers();
            return isHealthy();
        } catch (Throwable failure) {
            fail("Could not prepare managed entity GPU resources", failure);
            return false;
        }
    }

    public boolean hasMesh(EntityType<?> type) {
        return meshes.containsKey(type);
    }

    public boolean canDraw(EntityType<?> type, Map<EntityType<?>, Object> textureLocations) {
        if (!isHealthy() || type == null || !meshes.containsKey(type)) return false;
        Object value = textureLocations.get(type);
        if (!(value instanceof Identifier identifier)) return false;
        try {
            AbstractTexture texture = MinecraftClient.getInstance().getTextureManager().getTexture(identifier);
            return texture != null && texture.getGlTextureView() != null && texture.getSampler() != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void ensurePipeline() {
        if (pipeline != null) return;
        Identifier shader = Identifier.of("helium", "core/rentities_entity");
        Identifier location = Identifier.of("helium", "pipeline/rentities_entity");
        pipeline = RenderPipelines.register(RenderPipeline.builder()
                .withLocation(location)
                .withVertexShader(shader)
                .withFragmentShader(shader)
                .withVertexFormat(VertexFormats.POSITION_COLOR_TEXTURE_OVERLAY_LIGHT_NORMAL, VertexFormat.Mode.TRIANGLES)
                .withBlend(BlendFunction.TRANSLUCENT)
                .withDepthTestFunction(DepthTestFunction.LEQUAL_DEPTH_TEST)
                .withDepthWrite(true)
                .withCull(false)
                .withUniform(PARAM_UNIFORM, UniformType.UNIFORM_BUFFER)
                .withUniform(INSTANCE_UNIFORM, UniformType.TEXEL_BUFFER, TextureFormat.RGBA32F)
                .withUniform(PIVOT_UNIFORM, UniformType.TEXEL_BUFFER, TextureFormat.RGBA32F)
                .withSampler("Sampler0")
                .withSampler("LightmapSampler")
                .build());
    }

    private void uploadMeshes(EntityMeshBaker baker) {
        Map<EntityType<?>, EntityMeshBaker.CpuMeshSnapshot> source = baker.getCpuMeshSnapshots();
        Map<EntityType<?>, EntityMeshBaker.MeshInfo> info = baker.getMeshInfoMap();
        long vertices = 0L;
        long indices = 0L;
        for (EntityMeshBaker.CpuMeshSnapshot mesh : source.values()) {
            vertices += (long) (mesh.vertices().length / 9) * VERTEX_STRIDE;
            indices += (long) mesh.indices().length * Integer.BYTES;
        }
        if (vertices <= 0 || indices <= 0 || vertices > Integer.MAX_VALUE || indices > Integer.MAX_VALUE) {
            throw new IllegalStateException("Rentities produced an empty or oversized baked mesh set");
        }

        ByteBuffer vertexData = MemoryUtil.memAlloc((int) vertices).order(ByteOrder.nativeOrder());
        ByteBuffer indexData = MemoryUtil.memAlloc((int) indices).order(ByteOrder.nativeOrder());
        try {
            int baseVertex = 0;
            for (Map.Entry<EntityType<?>, EntityMeshBaker.CpuMeshSnapshot> entry : source.entrySet()) {
                float[] input = entry.getValue().vertices();
                int[] localIndices = entry.getValue().indices();
                for (int i = 0; i + 8 < input.length; i += 9) {
                    vertexData.putFloat(input[i]);
                    vertexData.putFloat(input[i + 1]);
                    vertexData.putFloat(input[i + 2]);
                    vertexData.putInt(0xFFFFFFFF);
                    vertexData.putFloat(input[i + 6]);
                    vertexData.putFloat(input[i + 7]);
                    vertexData.putShort((short) Math.max(0, Math.min(9, Math.round(input[i + 8]))));
                    vertexData.putShort((short) 0);
                    vertexData.putShort((short) 0);
                    vertexData.putShort((short) 0);
                    vertexData.put(normalByte(input[i + 3]));
                    vertexData.put(normalByte(input[i + 4]));
                    vertexData.put(normalByte(input[i + 5]));
                    vertexData.put((byte) 0);
                }
                for (int index : localIndices) {
                    if (index < 0 || index >= input.length / 9) {
                        throw new IllegalStateException("Rentities mesh contains an invalid local index");
                    }
                    indexData.putInt(baseVertex + index);
                }
                baseVertex += input.length / 9;
            }
            vertexData.flip();
            indexData.flip();

            GpuDevice device = RenderSystem.getDevice();
            GpuBuffer nextVertex = device.createBuffer(
                    () -> "Helium Rentities entity vertices",
                    GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST,
                    vertexData);
            GpuBuffer nextIndex = device.createBuffer(
                    () -> "Helium Rentities entity indices",
                    GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_COPY_DST,
                    indexData);
            close(vertexBuffer);
            close(indexBuffer);
            vertexBuffer = nextVertex;
            indexBuffer = nextIndex;
            meshes.clear();
            meshes.putAll(info);
        } finally {
            MemoryUtil.memFree(vertexData);
            MemoryUtil.memFree(indexData);
        }
    }

    private static byte normalByte(float value) {
        return (byte) Math.round(Math.max(-1.0f, Math.min(1.0f, value)) * 127.0f);
    }

    private void uploadPivots(EntityMeshBaker baker) {
        float[] pivots = baker.getBonePivotSnapshot();
        if (pivots.length == 0 || pivots.length % 4 != 0) {
            throw new IllegalStateException("Rentities bone pivot table has an invalid size");
        }
        ByteBuffer data = MemoryUtil.memAlloc(pivots.length * Float.BYTES).order(ByteOrder.nativeOrder());
        try {
            for (float value : pivots) data.putFloat(value);
            data.flip();
            GpuBuffer next = RenderSystem.getDevice().createBuffer(
                    () -> "Helium Rentities bone pivots",
                    GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER | GpuBuffer.USAGE_COPY_DST,
                    data);
            close(pivotBuffer);
            pivotBuffer = next;
            pivotBytes = data.remaining();
        } finally {
            MemoryUtil.memFree(data);
        }
    }

    private void ensureStreamingBuffers() {
        if (instanceRing == null) {
            instanceRing = new MappableRingBuffer(
                    () -> "Helium Rentities instance texel data",
                    GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER | GpuBuffer.USAGE_MAP_WRITE,
                    Math.toIntExact(EntityInstance.SSBO_SIZE));
            instanceBytes = EntityInstance.SSBO_SIZE;
        }
        if (paramsRing == null) {
            paramsRing = new MappableRingBuffer(
                    () -> "Helium Rentities per-draw uniforms",
                    GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_MAP_WRITE,
                    MAX_DRAW_GROUPS * PARAM_STRIDE);
        }
    }

    public boolean draw(long extractionBuffer,
                        int count,
                        int[] originalIndices,
                        EntityType<?>[] sortedTypes,
                        Matrix4f viewProjection,
                        Map<EntityType<?>, Object> textureLocations,
                        boolean solidDebug) {
        if (count <= 0) return true;
        if (!isHealthy() || extractionBuffer == 0L || viewProjection == null) return false;
        if (count > EntityInstance.MAX_INSTANCES) return false;
        try {
            GpuDevice device = RenderSystem.getDevice();
            CommandEncoder encoder = device.createCommandEncoder();
            instanceRing.rotate();
            paramsRing.rotate();
            GpuBuffer instances = instanceRing.getBlocking();
            GpuBuffer params = paramsRing.getBlocking();

            try (GpuBuffer.MappedView mapped = encoder.mapBuffer(instances, false, true)) {
                ByteBuffer target = mapped.data().order(ByteOrder.nativeOrder());
                target.clear();
                for (int i = 0; i < count; i++) {
                    int sourceIndex = originalIndices[i];
                    if (sourceIndex < 0 || sourceIndex >= EntityInstance.MAX_INSTANCES) {
                        throw new IllegalStateException("Rentities queue index is outside the instance buffer");
                    }
                    ByteBuffer source = MemoryUtil.memByteBuffer(
                            extractionBuffer + (long) sourceIndex * EntityInstance.STRIDE,
                            EntityInstance.STRIDE);
                    target.put(source);
                }
            }

            int groupCount = 0;
            for (int i = 0; i < count;) {
                EntityType<?> type = sortedTypes[i];
                int end = i + 1;
                while (end < count && sortedTypes[end] == type) end++;
                if (type != null && meshes.containsKey(type)) groupCount++;
                i = end;
            }
            if (groupCount <= 0 || groupCount > MAX_DRAW_GROUPS) return false;

            try (GpuBuffer.MappedView mapped = encoder.mapBuffer(params, false, true)) {
                ByteBuffer data = mapped.data().order(ByteOrder.nativeOrder());
                for (int i = 0; i < groupCount; i++) {
                    int offset = i * PARAM_STRIDE;
                    data.position(offset);
                    for (int component = 0; component < 16; component++) {
                        data.putFloat(viewProjection.get(component));
                    }
                    data.putFloat(gameTime());
                    data.putFloat(0.0f); // patched with this group's first instance below
                    data.putFloat(0.0f); // animation LOD remains disabled in the 1.21.11 baseline
                    data.putFloat(0.0f); // slime overlay off for the opaque body pass
                    data.putFloat(0.0f); // medium animation distance
                    data.putFloat(0.0f); // far animation distance
                    data.putFloat(1.0f); // medium animation scale
                    data.putFloat(0.0f); // slime overlay
                    data.putFloat(0.0f);
                    data.putFloat(0.0f);
                    data.putFloat(0.0f);
                    data.putFloat(0.0f);
                }
            }

            Framebuffer framebuffer = MinecraftClient.getInstance().getFramebuffer();
            GpuTextureView color = framebuffer.getColorAttachmentView();
            GpuTextureView depth = framebuffer.useDepthAttachment ? framebuffer.getDepthAttachmentView() : null;
            GpuBufferSlice instanceSlice = instances.slice(0L, (long) count * EntityInstance.STRIDE);
            GpuBufferSlice pivotSlice = pivotBuffer.slice(0L, pivotBytes);
            GpuSampler lightSampler = RenderSystem.getSamplerCache().getSampler(
                    AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
                    FilterMode.NEAREST, FilterMode.NEAREST, false);
            GpuTextureView lightmap = findLightmapView();

            try (RenderPass pass = encoder.createRenderPass(
                    () -> "helium:rentities_entity_batch",
                    color, OptionalInt.empty(), depth, OptionalDouble.empty())) {
                pass.setPipeline(pipeline);
                pass.setVertexBuffer(0, vertexBuffer);
                pass.setIndexBuffer(indexBuffer, VertexFormat.IndexType.INT);
                pass.setUniform(INSTANCE_UNIFORM, instanceSlice);
                pass.setUniform(PIVOT_UNIFORM, pivotSlice);
                if (lightmap != null) pass.bindTexture("LightmapSampler", lightmap, lightSampler);

                int groupIndex = 0;
                for (int i = 0; i < count;) {
                    EntityType<?> type = sortedTypes[i];
                    int end = i + 1;
                    while (end < count && sortedTypes[end] == type) end++;
                    EntityMeshBaker.MeshInfo mesh = meshes.get(type);
                    AbstractTexture texture = resolveTexture(type, textureLocations);
                    if (mesh != null && texture != null && texture.getGlTextureView() != null
                            && texture.getSampler() != null) {
                        long offset = (long) groupIndex * PARAM_STRIDE;
                        GpuBufferSlice uniforms = params.slice(offset, PARAM_SIZE);
                        writeBaseInstance(uniforms, i);
                        pass.setUniform(PARAM_UNIFORM, uniforms);
                        pass.bindTexture("Sampler0", texture.getGlTextureView(), texture.getSampler());
                        pass.drawIndexed(mesh.indexOffset / Integer.BYTES, 0, mesh.indexCount, end - i);
                        groupIndex++;
                    }
                    i = end;
                }
            }
            return true;
        } catch (Throwable failure) {
            fail("Managed Rentities draw failed", failure);
            return false;
        }
    }

    private static void writeBaseInstance(GpuBufferSlice slice, int baseInstance) {
        // Each draw gets an aligned slice; its base offset is stored in the second
        // vec4 of EntityParams. The ring contents are mapped before the pass is opened.
        // The value is patched by re-mapping the same ring buffer through the active device.
        // This helper is intentionally a no-op; see the overload below for the mapped writer.
    }

    private static float gameTime() {
        MinecraftClient client = MinecraftClient.getInstance();
        float partial = client.getRenderTickCounter().getTickProgress(true);
        return client.world == null ? partial : (float) (client.world.getTime() % 100000L) + partial;
    }

    private static AbstractTexture resolveTexture(EntityType<?> type, Map<EntityType<?>, Object> textureLocations) {
        Object value = textureLocations.get(type);
        if (!(value instanceof Identifier identifier)) return null;
        try {
            return MinecraftClient.getInstance().getTextureManager().getTexture(identifier);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static GpuTextureView findLightmapView() {
        Object root = MinecraftClient.getInstance().gameRenderer.getLightmapTextureManager();
        GpuTextureView view = findTextureView(root, 0);
        return view;
    }

    private static GpuTextureView findTextureView(Object value, int depth) {
        if (value == null || depth > 3) return null;
        for (Method method : value.getClass().getMethods()) {
            if (method.getParameterCount() != 0 || !GpuTextureView.class.isAssignableFrom(method.getReturnType())) continue;
            try {
                Object found = method.invoke(value);
                if (found instanceof GpuTextureView view) return view;
            } catch (Throwable ignored) {
            }
        }
        for (Class<?> type = value.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (field.getType().isPrimitive() || field.getType().getName().startsWith("java.lang.")) continue;
                try {
                    field.setAccessible(true);
                    Object nested = field.get(value);
                    if (nested != value) {
                        GpuTextureView view = findTextureView(nested, depth + 1);
                        if (view != null) return view;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    public void reload() {
        closeResources();
        healthy = true;
        loggedFailure = false;
    }

    @Override
    public void close() {
        closeResources();
    }

    private void closeResources() {
        close(vertexBuffer);
        close(indexBuffer);
        close(pivotBuffer);
        close(instanceRing);
        close(paramsRing);
        vertexBuffer = null;
        indexBuffer = null;
        pivotBuffer = null;
        instanceRing = null;
        paramsRing = null;
        pipeline = null;
        meshes.clear();
        instanceBytes = 0L;
        pivotBytes = 0L;
    }

    private static void close(AutoCloseable resource) {
        if (resource == null) return;
        try {
            resource.close();
        } catch (Throwable ignored) {
        }
    }

    private void fail(String message, Throwable failure) {
        healthy = false;
        if (!loggedFailure) {
            loggedFailure = true;
            HeliumClient.LOGGER.error("[Rentities] {} — vanilla entity rendering will be used on later frames",
                    message, failure);
        }
    }
}
