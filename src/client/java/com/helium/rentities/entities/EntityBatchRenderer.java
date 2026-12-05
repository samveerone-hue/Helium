package com.helium.rentities.entities;

import com.helium.rentities.render.RendererBackendManager;

import com.helium.HeliumClient;
import com.helium.config.HeliumConfig;
import com.helium.rentities.RendererCapabilityState;
import com.helium.rentities.gl.GlShader;
import com.helium.rentities.gl.GlStateGuard;
import com.helium.rentities.gl.GpuFenceRing;
import com.helium.rentities.gl.InstanceBufferBackend;
import com.helium.rentities.gl.PersistentMappedInstanceBufferBackend;
import com.helium.rentities.gl.StandardInstanceBufferBackend;
import com.helium.rentities.gl.GpuSync;
import com.helium.render.GLStateCache;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL13C.GL_ACTIVE_TEXTURE;
import static org.lwjgl.opengl.GL13C.GL_TEXTURE0;
import static org.lwjgl.opengl.GL13C.glActiveTexture;
import static org.lwjgl.opengl.GL20C.glGetUniformLocation;
import static org.lwjgl.opengl.GL20C.glUniform1f;
import static org.lwjgl.opengl.GL20C.glUniform1i;
import static org.lwjgl.opengl.GL20C.glUniform3f;
import static org.lwjgl.opengl.GL20C.glUniformMatrix4fv;
import static org.lwjgl.opengl.GL20C.glUseProgram;
import static org.lwjgl.opengl.GL30C.glBindVertexArray;
import static org.lwjgl.opengl.GL30C.glBindBufferRange;
import static org.lwjgl.opengl.GL30C.glBindBufferBase;
import static org.lwjgl.opengl.GL43C.glMultiDrawElementsIndirect;
import static org.lwjgl.opengl.GL43C.GL_SHADER_STORAGE_BUFFER;
import static org.lwjgl.opengl.GL31C.glDrawElementsInstanced;

public class EntityBatchRenderer {
    private static final class BatchGlStateCache {
        void reset() { GLStateCache.reset(); }
        void useProgram(int id) { if (GLStateCache.shouldUseProgram(id)) glUseProgram(id); }
        void bindVertexArray(int id) { if (GLStateCache.shouldBindVao(id)) glBindVertexArray(id); }
        void depthTest(boolean enabled) {
            if (GLStateCache.shouldEnableDepthTest(enabled)) {
                if (enabled) glEnable(GL_DEPTH_TEST); else glDisable(GL_DEPTH_TEST);
            }
        }
        void cullFace(boolean enabled) {
            if (GLStateCache.shouldEnableCullFace(enabled)) {
                if (enabled) glEnable(GL_CULL_FACE); else glDisable(GL_CULL_FACE);
            }
        }
        void scissor(boolean enabled) {
            if (GLStateCache.shouldEnableScissor(enabled)) {
                if (enabled) glEnable(GL_SCISSOR_TEST); else glDisable(GL_SCISSOR_TEST);
            }
        }
        void stencil(boolean enabled) {
            if (GLStateCache.shouldEnableStencil(enabled)) {
                if (enabled) glEnable(GL_STENCIL_TEST); else glDisable(GL_STENCIL_TEST);
            }
        }
        void blend(boolean enabled) {
            if (GLStateCache.shouldEnableBlend(enabled)) {
                if (enabled) glEnable(GL_BLEND); else glDisable(GL_BLEND);
            }
        }
        void depthFunc(int func) {
            if (GLStateCache.shouldSetDepthFunc(func)) glDepthFunc(func);
        }
        void blendFunc(int src, int dst) {
            if (GLStateCache.shouldSetBlendFunc(src, dst, src, dst)) glBlendFunc(src, dst);
        }
    }

    private static boolean isDebugLogging() {
        var cfg = HeliumClient.getConfig();
        return cfg != null && cfg.rentitiesEntityBatchingDebug;
    }

    private final RendererBackendManager backendManager = new RendererBackendManager();


    /**
     * Invokes a reflective MethodHandle used by the compatibility accessor layer.
     *
     * MethodHandle.invoke() declares Throwable, while the renderer methods intentionally
     * do not expose Throwable. Keep the exception boundary here so one failed optional
     * accessor can be handled by the caller's existing null/default checks.
     */
    private static Object invokeAccessor(java.lang.invoke.MethodHandle handle, Object state) {
        return EntityCompatibility.invokeAccessor(handle, state);
    }



    public static EntityBatchRenderer INSTANCE;
    private final AsyncRenderPreparation asyncPreparation;
    private final AsyncVisibilityManager asyncVisibility;
    private long renderFrame;

    private static final int MAX_QUEUE = EntityInstance.MAX_INSTANCES;
    private static final EntityBatchQueue batchQueue = new EntityBatchQueue(MAX_QUEUE);
    private Set<String> cachedWhitelist = Set.of();
    private Set<String> cachedBlacklist = Set.of();
    private boolean cachedWhitelistOnly;
    private int cachedFilterHash;
    private static final EntityType<?>[] queuedTypes = batchQueue.queuedTypes;
    private static final EntityType<?>[] extractionTypes = batchQueue.extractionTypes;
    private static final int[] queuedOriginalIndices = batchQueue.originalIndices;
    private static final Object QUEUE_LOCK = batchQueue.lock();
    private static long extractionBuffer;

    // Stored VP matrix from terrain render pass
    public static org.joml.Matrix4f storedViewProjection;
    private boolean textureCacheLoaded = false;
    private boolean passPrepared = false;

    /**
     * Three slots is the sweet spot for a persistently mapped ring: two lets the CPU run
     * exactly one frame ahead, which the driver's own queueing already consumes, while four
     * or more only adds input latency and VRAM. With three, the CPU writes slot N while the
     * GPU still reads N-1 and N-2, so the fence wait is a no-op in steady state.
     */
    private static final int NUM_BUFFERS = 3;
    // Pre-allocated to avoid per-frame heap allocation
    private final float[] vpFloats = new float[16];
    private final InstanceBufferBackend instanceBuffer;
    private final GpuFenceRing fenceRing = new GpuFenceRing(NUM_BUFFERS);
    private final EntityCullingPipeline cullPipeline;
    private final BatchGlStateCache stateCache = new BatchGlStateCache();
    private static final int SSBO_BINDING = 12;
    private static final int PIVOT_SSBO_BINDING = 13;

    private final GlStateGuard stateGuard = new GlStateGuard(
            SSBO_BINDING,
            PIVOT_SSBO_BINDING,
            EntityCullingPipeline.GROUP_SSBO_BINDING,
            EntityCullingPipeline.CMD_SSBO_BINDING,
            EntityCullingPipeline.VISIBLE_SSBO_BINDING);
    private int currentBufferIdx = 0;
    private int pendingBatchCount;
    private boolean batchingDisabled;
    private static volatile int lastBatchCount;

    private GlShader entityShader;
    private final EntityShaderManager shaderManager = new EntityShaderManager();
    private int uViewProjection = -1;
    private int uGameTime = -1;
    private int uEntityTextures = -1; // sampler2D uEntityTexture — bound per draw call
    private int lastBoundGlTexId = 0;
    private int uBaseInstance  = -1;
    private int uIndirect      = -1;
    private int uCameraPos    = -1;
    private int uSlimeOverlay = -1;
    private int uLightMap = -1;
    private int uHasLightMap = -1;
    private boolean lightMapResolveFailed = false;

    private final EntityMeshBaker meshBaker;
    private final EntityGpuApiRenderer gpuApiRenderer;
    private final com.helium.rentities.EntityErrorRenderer errorRenderer;

    // Entity type -> texture ResourceLocation; GL ids cached separately in entityGlTexIds
    public final java.util.Map<EntityType<?>, Object> entityTextureLocs = new ConcurrentHashMap<>();
    public final java.util.Map<EntityType<?>, Integer> entityGlTexIds = new ConcurrentHashMap<>();
    public final java.util.Set<EntityType<?>> entityTexFailed = java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());

    public EntityBatchRenderer() {
        INSTANCE = this;
        this.asyncPreparation = new AsyncRenderPreparation();
        this.asyncVisibility = new AsyncVisibilityManager();
        this.meshBaker = new EntityMeshBaker();
        this.meshBaker.setManagedGpuApiMode(true);
        this.gpuApiRenderer = new EntityGpuApiRenderer();
        this.errorRenderer = null;

        // 1.21.11 has no vanilla Vulkan backend. Use Blaze3D-managed GPU
        // buffers, texture-buffer uniforms, pipelines and render passes; this
        // works on a normal installation and does not depend on VulkanMod.
        this.instanceBuffer = null;
        this.cullPipeline = null;
        extractionBuffer = MemoryUtil.nmemAlloc(EntityInstance.SSBO_SIZE);
    }

    public static boolean queueEntityStateDirect(Object state, double x, double y, double z,
                                                 EntityType<?> type) {
        if (INSTANCE == null) return false;
        synchronized (QUEUE_LOCK) {
            if (INSTANCE.batchingDisabled || INSTANCE.pendingBatchCount > 0) return false;
            return batchQueue.enqueue(INSTANCE, extractionBuffer, type, state, x, y, z, isDebugLogging());
        }
    }

    /**
     * Reserves a queue slot for direct extraction. The reservation slot is tracked per
     * calling thread so rollback cannot accidentally remove another producer's slot.
     */
    public static long reserveInstance(EntityType<?> type) {
        if (INSTANCE == null) return 0L;
        synchronized (QUEUE_LOCK) {
            if (INSTANCE.batchingDisabled || INSTANCE.pendingBatchCount > 0) return 0L;
            return batchQueue.reserve(extractionBuffer, type, isDebugLogging());
        }
    }

    /** Rolls back the calling thread's most recent direct-extraction reservation. */
    public static void releaseReservedInstance(EntityType<?> type) {
        if (INSTANCE == null) return;
        synchronized (QUEUE_LOCK) {
            batchQueue.release(type);
        }
    }

    public static boolean queueEntityState(Object state, double x, double y, double z) {
        if (INSTANCE == null) return false;
        synchronized (QUEUE_LOCK) {
            if (INSTANCE.batchingDisabled || INSTANCE.pendingBatchCount > 0) return false;
            EntityType<?> type = getEntityType(state);
            return batchQueue.enqueue(INSTANCE, extractionBuffer, type, state, x, y, z, isDebugLogging());
        }
    }

    private static double cameraX;
    private static double cameraY;
    private static double cameraZ;

    private static org.joml.Matrix4f capturedPositionMatrix;
    private static org.joml.Matrix4f capturedProjectionMatrix;
    public static void captureWorldRenderMatrices(Matrix4f positionMatrix, Matrix4f projectionMatrix,
                                                   double x, double y, double z) {
        capturedPositionMatrix = positionMatrix == null ? null : new Matrix4f(positionMatrix);
        capturedProjectionMatrix = projectionMatrix == null ? null : new Matrix4f(projectionMatrix);
        cameraX = x;
        cameraY = y;
        cameraZ = z;
    }

    public static void beginCapturedWorldRender() {
        if (capturedPositionMatrix == null || capturedProjectionMatrix == null) return;
        beginWorldRender(capturedPositionMatrix, capturedProjectionMatrix);
    }

    public static void beginWorldRender(Matrix4f positionMatrix, Matrix4f projectionMatrix) {
        if (INSTANCE != null) {
            INSTANCE.refreshEntityFilterCache(HeliumClient.getConfig());
            INSTANCE.passPrepared = false;
            INSTANCE.renderFrame++;
            INSTANCE.asyncVisibility.beginFrame(INSTANCE.renderFrame);
        }
        setViewMatrix(positionMatrix);
        updateProjectionMatrix(projectionMatrix);
        prepareForEntityPass();
    }

    public static void ensurePrepared() {
        if (INSTANCE != null && !INSTANCE.passPrepared) {
            prepareForEntityPass();
        }
    }

    public static void prepareForEntityPass() {
        if (INSTANCE == null) return;

        if (!INSTANCE.meshBaker.isBaked()) {
        INSTANCE.meshBaker.bake();
        }

        INSTANCE.meshBaker.ensureTexturesBootstrapped();
        INSTANCE.passPrepared = INSTANCE.gpuApiRenderer.prepare(INSTANCE.meshBaker);
        if (!INSTANCE.passPrepared) {
            RendererCapabilityState capabilities = RendererCapabilityState.current();
            if (capabilities != null) {
                capabilities.markFailed(RendererCapabilityState.Feature.GPU_BATCHING,
                        new IllegalStateException("Minecraft-managed Rentities pipeline or mesh upload is unavailable"));
            }
        }
    }
    
    public static void flushBatch() {
        if (INSTANCE == null) return;
        synchronized (QUEUE_LOCK) {
            INSTANCE.doFlush();
        }
    }

    public static int getLastBatchCount() { return lastBatchCount; }

    public static long getLastFencePollDurationNanos() {
        return INSTANCE == null ? 0L : INSTANCE.fenceRing.lastWaitDurationNanos();
    }

    private void doFlush() {
        int rawCount = batchQueue.takeCount();
        int count = batchQueue.compact(rawCount, extractionBuffer);
        lastBatchCount = count;
        batchQueue.clearReservations();
        if (count == 0) return;

        // Instance records are sorted only after extraction is complete so one
        // indexed mesh draw can cover all entities of the same type.
        batchQueue.sortByEntityType(count);
        try {
            if (storedViewProjection == null || !passPrepared || !gpuApiRenderer.isHealthy()) {
                throw new IllegalStateException("Rentities managed GPU resources are not ready");
            }
            boolean rendered = gpuApiRenderer.draw(
                    extractionBuffer,
                    count,
                    queuedOriginalIndices,
                    queuedTypes,
                    storedViewProjection,
                    entityTextureLocs,
                    HeliumClient.getConfig() != null && HeliumClient.getConfig().rentitiesEntityBatchingDebugSolid);
            if (!rendered) {
                throw new IllegalStateException("Rentities managed GPU submission was rejected");
            }
        } catch (Throwable failure) {
            passPrepared = false;
            RendererCapabilityState capabilities = RendererCapabilityState.current();
            if (capabilities != null) {
                capabilities.markFailed(RendererCapabilityState.Feature.GPU_BATCHING, failure);
            }
            HeliumClient.LOGGER.warn("[Rentities] Managed GPU draw failed; later entity groups will use vanilla", failure);
        } finally {
            batchQueue.clearReferences(count);
        }
    }

    public static void queueErrorEntity(double x, double y, double z) {
        // Error geometry is deliberately left to vanilla until it has a managed
        // Blaze3D implementation; do not instantiate the legacy OpenGL error renderer.
    }

    private static final int MAX_DRAW_GROUPS = 256;
    private final EntityType<?>[] groupTypes = new EntityType[MAX_DRAW_GROUPS];

    private boolean renderIndirect(int count, int bufIdx) {
        var meshInfoMap = meshBaker.getMeshInfoMap();
        cullPipeline.begin(bufIdx);

        int runStart = 0;
        for (int i = 1; i <= count; i++) {
            if (i < count && queuedTypes[i] == queuedTypes[runStart]) continue;

            EntityType<?> type = queuedTypes[runStart];
            var meshInfo = type != null ? meshInfoMap.get(type) : null;
            if (meshInfo != null) {
                int g = cullPipeline.addGroup(meshInfo.indexCount, meshInfo.indexOffset,
                        runStart, i - runStart, type);
                if (g < 0) {
                    /*
                     * Group-table overflow: drawing a partial group table would silently
                     * drop every type after index 256. Abort indirect entirely; the
                     * caller (doFlush) falls back to CPU-ordered rendering.
                     */
                    if (isDebugLogging()) {
                        HeliumClient.LOGGER.warn(
                                "[Rentities] Indirect draw group table overflow (>{}) — "
                                        + "falling back to CPU-ordered drawing",
                                MAX_DRAW_GROUPS);
                    }
                    return false;
                }
                groupTypes[g] = type;
            }
            runStart = i;
        }

        int groups = cullPipeline.groupCount();
        if (groups == 0) return false;

                cullPipeline.dispatch(count, storedViewProjection);
        stateCache.reset();

        stateCache.useProgram(entityShader.id);
        glUniform1i(uIndirect, 1);
        cullPipeline.bindForDraw();

        int runFirst = 0;
        Object runLoc = entityTextureLocs.get(groupTypes[0]);
        for (int g = 1; g <= groups; g++) {
            Object loc = g < groups ? entityTextureLocs.get(groupTypes[g]) : null;
            if (g < groups && java.util.Objects.equals(loc, runLoc)) continue;

            bindEntityTexture(groupTypes[runFirst]);
            glMultiDrawElementsIndirect(GL_TRIANGLES, GL_UNSIGNED_INT,
                    cullPipeline.indirectOffset(runFirst), g - runFirst,
                    EntityCullingPipeline.CMD_STRIDE);
            runFirst = g;
            runLoc = loc;
        }

        for (int g = 0; g < groups; g++) groupTypes[g] = null;
        return true;
    }

    private void renderBySortedEntityType(int count) {
        var meshInfoMap = meshBaker.getMeshInfoMap();
        int instanceOffset = 0;
        EntityType<?> currentType = null;
        int currentCount = 0;

        for (int i = 0; i <= count; i++) {
            EntityType<?> type = (i < count) ? queuedTypes[i] : null;
            if (type != currentType) {
                if (currentType != null && currentCount > 0) {
                    var meshInfo = meshInfoMap.get(currentType);
                    if (meshInfo != null) {
                        bindEntityTexture(currentType);
                        boolean slime = currentType == EntityType.SLIME || currentType == EntityType.MAGMA_CUBE;
                        glUniform1i(uBaseInstance, instanceOffset);
                        if (uSlimeOverlay >= 0) glUniform1i(uSlimeOverlay, 0);
                        glDepthMask(true);
                        if (isDebugLogging() && (System.currentTimeMillis() % 2000 < 50)) {
                            HeliumClient.LOGGER.info("DRAW: type={}, count={}, indexCount={}, indexOffset={}, baseInstance={}",
                                currentType, currentCount, meshInfo.indexCount, meshInfo.indexOffset, instanceOffset);
                        }
                        glDrawElementsInstanced(
                                GL_TRIANGLES, meshInfo.indexCount, GL_UNSIGNED_INT,
                                (long)meshInfo.indexOffset, currentCount);

                        if (slime) {
                            // Second pass: translucent outer shell around the inner slime model.
                            // GL_CULL_FACE is already disabled for the whole entity batch (see the
                            // flush setup above) — do not touch it here, or the very next group's
                            // draw in this same flush inherits face culling it isn't expecting.
                            if (uSlimeOverlay >= 0) glUniform1i(uSlimeOverlay, 1);
                            glDepthMask(false);
                            glDrawElementsInstanced(
                                    GL_TRIANGLES, meshInfo.indexCount, GL_UNSIGNED_INT,
                                    (long)meshInfo.indexOffset, currentCount);
                            glDepthMask(true);
                            if (uSlimeOverlay >= 0) glUniform1i(uSlimeOverlay, 0);
                        }
                    } else {
                        if (isDebugLogging()) {
                            HeliumClient.LOGGER.warn("SKIP_NO_MESH: type={}, count={} — no meshInfo found!", currentType, currentCount);
                        }
                    }
                    instanceOffset += currentCount;
                }
                currentType = type;
                currentCount = 1;
            } else {
                currentCount++;
            }
        }
    }

    public void setCamera(double x, double y, double z) {
        cameraX = x;
        cameraY = y;
        cameraZ = z;
    }

    private static final Matrix4f lastViewMatrix = new Matrix4f();

    public static void updateProjectionMatrix(Matrix4f projection) {
        if (storedViewProjection == null) {
            storedViewProjection = new Matrix4f();
        }
        projection.mul(lastViewMatrix, storedViewProjection);
    }

    public static void setViewMatrix(Matrix4f view) {
        lastViewMatrix.set(view);
        lastViewMatrix.m30(0.0f);
        lastViewMatrix.m31(0.0f);
        lastViewMatrix.m32(0.0f);
    }

    private static final class StateAccessor extends EntityCompatibility.StateAccessor {
        StateAccessor(Class<?> cls) {
            super(cls);
        }
    }

    private static float clampBodyYaw(float bodyYaw, float headYaw) {
        return EntityPoseNormalizer.clampBodyYaw(bodyYaw, headYaw);
    }

    private static float wrapDegrees(float deg) {
        return EntityPoseNormalizer.wrapDegrees(deg);
    }

    private static final ClassValue<StateAccessor> ACCESSOR_CACHE = new ClassValue<>() {
        @Override protected StateAccessor computeValue(Class<?> type) { return new StateAccessor(type); }
    };



    /** Binds the entity type's texture to unit 0; returns true on success. */
    private boolean bindEntityTexture(EntityType<?> type) {
        if (type == null) return false;

        Integer cached = entityGlTexIds.get(type);
        if (cached != null && cached > 0 && glIsTexture(cached)) {
            bindTextureUnit0(cached);
            return true;
        }
        if (cached != null) entityGlTexIds.remove(type, cached);

        Object loc = entityTextureLocs.get(type);
        if (loc == null) {
            unbindTextureUnit0();
            return false;
        }

        int glId = EntityGlTextureResolver.resolveGlId(loc);
        if (glId > 0 && glIsTexture(glId)) {
            entityGlTexIds.put(type, glId);
            bindTextureUnit0(glId);
            return true;
        }

        // Do not unbind another valid texture on a resolver miss. The caller will
        // fall back to vanilla/CPU rendering if it needs a guaranteed texture.
        return false;
    }

    /** Binds texture unit 0 to 0 so a stale entity texture can never be re-sampled. */
    private void unbindTextureUnit0() {
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, 0);
        lastBoundGlTexId = 0;
    }


    private RendererBackendManager.Backend selectRenderBackend() {
        return backendManager.select();
    }


    private void bindTextureUnit0(int glId) {
        if (glId <= 0) return;
        glActiveTexture(GL_TEXTURE0);
        int bound = org.lwjgl.opengl.GL11C.glGetInteger(GL_TEXTURE_BINDING_2D);
        if (bound != glId || lastBoundGlTexId != glId) {
            glBindTexture(GL_TEXTURE_2D, glId);
        }
        glUniform1i(uEntityTextures, 0);
        lastBoundGlTexId = glId;
    }
    
    public boolean writeEntityInstance(long ptr, Object state, double rx, double ry, double rz) {
        if (state == null) return false;
        StateAccessor acc = ACCESSOR_CACHE.get(state.getClass());
        try {
            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_POSITION_X, (float) rx);
            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_POSITION_Y, (float) ry);
            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_POSITION_Z, (float) rz);

            float partialTick = MinecraftClient.getInstance().getRenderTickCounter().getTickProgress(true);

            EntityType<?> type = acc.type != null ? (EntityType<?>) invokeAccessor(acc.type, state) : null;
            boolean isArmorStand = (type == EntityType.ARMOR_STAND);

            float bodyYawDeg = acc.yaw != null ? (float) invokeAccessor(acc.yaw, state) : 0f;
            if (acc.yawO != null) {
                float yawODeg = (float) invokeAccessor(acc.yawO, state);
                bodyYawDeg = net.minecraft.util.math.MathHelper.lerpAngleDegrees(partialTick, yawODeg, bodyYawDeg);
            }

            float headYawDeg = bodyYawDeg;
            if (acc.headYaw != null) {
                headYawDeg = (float) invokeAccessor(acc.headYaw, state);
                if (acc.headYawO != null) {
                    float headYawO = (float) invokeAccessor(acc.headYawO, state);
                    headYawDeg = net.minecraft.util.math.MathHelper.lerpAngleDegrees(partialTick, headYawO, headYawDeg);
                }
            }

            bodyYawDeg = clampBodyYaw(bodyYawDeg, headYawDeg);

            float rotY = (float) Math.toRadians(180.0f - bodyYawDeg);
            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_ROTATION_Y, rotY);

            float headYawRel = 0f;
            float headPitchRel = 0f;
            headYawRel = (float) Math.toRadians(EntityPoseNormalizer.relativeHeadYaw(bodyYawDeg, headYawDeg));
            if (acc.headPitch != null) {
                float pitchDeg = (float) invokeAccessor(acc.headPitch, state);
                if (acc.headPitchO != null) {
                    float pitchODeg = (float) invokeAccessor(acc.headPitchO, state);
                    pitchDeg = net.minecraft.util.math.MathHelper.lerp(partialTick, pitchODeg, pitchDeg);
                }
                headPitchRel = (float) Math.toRadians(pitchDeg);
            }

            float limbSwing = 0f, limbSwingAmt = 0f, attackProgress = 0f, swimProgress = 0f;
            float sneakProg = 0f, deathTime = 0f, hurtTime = 0f;
            if (!isArmorStand) {
                if (acc.limbSwing != null) limbSwing = (float) invokeAccessor(acc.limbSwing, state);
                if (acc.limbSwingAmt != null) {
                    float raw = (float) invokeAccessor(acc.limbSwingAmt, state);
                    limbSwingAmt = raw < 0f ? 0f : raw > 1f ? 1f : raw;
                }
                if (acc.attackProgress != null) attackProgress = (float) invokeAccessor(acc.attackProgress, state);
                if (acc.swimProgress != null) swimProgress = (float) invokeAccessor(acc.swimProgress, state);
                if (acc.sneaking != null && (boolean) invokeAccessor(acc.sneaking, state)) sneakProg = 1f;
                if (acc.hurtTime != null && (boolean) invokeAccessor(acc.hurtTime, state)) hurtTime = 10f;
                if (acc.deathTime != null) {
                    float raw = (float) invokeAccessor(acc.deathTime, state);
                    if (raw >= 0f && raw <= 20f) deathTime = raw;
                }
            }

            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_LIMB_SWING, limbSwing);
            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_LIMB_SWING_AMT, limbSwingAmt);
            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_HEAD_YAW, headYawRel);
            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_HEAD_PITCH, headPitchRel);
            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_ATTACK_PROGRESS, attackProgress);
            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_BOW_PULL, 0f);
            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_HURT_TIME, hurtTime);
            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_DEATH_TIME, deathTime);
            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_SNEAK_PROGRESS, sneakProg);
            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_SWIM_PROGRESS, swimProgress);
            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_RIPTIDE, 0f);
            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_SIT_PROGRESS, 0f);
            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_EAT_PROGRESS, 0f);
            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_SWELL_AMOUNT, 0f);
            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_EXPLODE_PROGRESS, 0f);
            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_ROLL_PROGRESS, 0f);

            int flags = 0;
            if (acc.invisible != null && (boolean) invokeAccessor(acc.invisible, state)) flags |= EntityInstance.FLAG_IS_INVISIBLE;
            if (acc.onGround != null && (boolean) invokeAccessor(acc.onGround, state)) flags |= EntityInstance.FLAG_ON_GROUND;
            if (acc.inWater != null && (boolean) invokeAccessor(acc.inWater, state)) flags |= EntityInstance.FLAG_IS_IN_WATER;
            if (type == EntityType.PLAYER) flags |= EntityInstance.FLAG_IS_PLAYER;
            if (type != null && EntityBatchRegistry.hasZombieArms(type)) flags |= EntityInstance.FLAG_ZOMBIE_ARMS;
            if (type == EntityType.ARMOR_STAND) flags |= EntityInstance.FLAG_ARMOR_STAND;
            MemoryUtil.memPutInt(ptr + EntityInstance.OFFSET_FLAGS, flags);

            int typeIdx = type != null ? EntityBatchRegistry.getEntityTypeIndex(type) : 0;
            EntityAnimationCategory cat = type != null ? EntityBatchRegistry.getCategory(type) : EntityAnimationCategory.CPU_ANIMATED;
            MemoryUtil.memPutInt(ptr + EntityInstance.OFFSET_ENTITY_TYPE, typeIdx);
            MemoryUtil.memPutInt(ptr + EntityInstance.OFFSET_ANIM_CATEGORY, cat.glslId);
            MemoryUtil.memPutInt(ptr + EntityInstance.OFFSET_TEXTURE_LAYER, 0);
            MemoryUtil.memPutInt(ptr + EntityInstance.OFFSET_HELD_MAIN, EntityInstance.NO_ITEM);
            MemoryUtil.memPutInt(ptr + EntityInstance.OFFSET_HELD_OFFHAND, EntityInstance.NO_ITEM);
            MemoryUtil.memPutInt(ptr + EntityInstance.OFFSET_ARMOR_HEAD, EntityInstance.NO_ARMOR);
            MemoryUtil.memPutInt(ptr + EntityInstance.OFFSET_ARMOR_CHEST, EntityInstance.NO_ARMOR);
            MemoryUtil.memPutInt(ptr + EntityInstance.OFFSET_ARMOR_LEGS, EntityInstance.NO_ARMOR);
            MemoryUtil.memPutInt(ptr + EntityInstance.OFFSET_ARMOR_FEET, EntityInstance.NO_ARMOR);
            MemoryUtil.memPutInt(ptr + EntityInstance.OFFSET_MOUNT_ID, EntityInstance.NO_MOUNT);
            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_SEAT_OFFSET_X, 0f);
            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_SEAT_OFFSET_Y, 0f);
            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_SEAT_OFFSET_Z, 0f);
            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_TEX_SCALE_X, 1f);
            MemoryUtil.memPutFloat(ptr + EntityInstance.OFFSET_TEX_SCALE_Y, 1f);
            return true;
        } catch (Exception e) {
            if (isDebugLogging()) {
                HeliumClient.LOGGER.warn("[Rentities] Failed to extract entity instance data for {}",
                    state != null ? state.getClass().getName() : "null", e);
            }
            MemoryUtil.memSet(ptr, 0, EntityInstance.STRIDE);
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    public static EntityType<?> getEntityType(Object state) {
        if (state == null) return null;

        StateAccessor acc = ACCESSOR_CACHE.get(state.getClass());
    
        if (acc.type != null) {
            try {
                return (EntityType<?>) invokeAccessor(acc.type, state);
            } catch (Exception e) {
                if (isDebugLogging()) {
                    HeliumClient.LOGGER.warn(
                            "[Rentities] Failed to resolve EntityType from {}",
                            state.getClass().getName(),
                            e);
                }
             }
        }

        return null;
    }

    /**
     * Best-effort entity id from an opaque render state, or -1 if this state's class
     * doesn't expose one under any of the attempted field names. Used to resolve the
     * live {@link net.minecraft.entity.Entity} for checks that can't be answered
     * from the render state alone (see {@link EntityDirectExtractor#mustFallBackToVanilla}).
     */
    public static int getEntityId(Object state) {
        if (state == null) return -1;
        StateAccessor acc = ACCESSOR_CACHE.get(state.getClass());
        if (acc.entityId == null) return -1;
        Object result = invokeAccessor(acc.entityId, state);
        return result != null ? (int) result : -1;
    }

    private void compileShader() {
        EntityShaderManager.Program program = shaderManager.compile();
        entityShader = program.shader();
        uViewProjection = program.viewProjection();
        uGameTime = program.gameTime();
        uEntityTextures = program.entityTextures();
        uBaseInstance = program.baseInstance();
        uIndirect = program.indirect();
        uCameraPos = program.cameraPos();
        uSlimeOverlay = program.slimeOverlay();
        uLightMap = program.lightMap();
        uHasLightMap = program.hasLightMap();
    }

    private void refreshEntityFilterCache(HeliumConfig config) {
        if (config == null) {
            cachedWhitelist = Set.of();
            cachedBlacklist = Set.of();
            cachedWhitelistOnly = false;
            cachedFilterHash = 0;
            return;
        }
        int hash = 31 * (31 * (config.rentitiesEntityBatchWhitelistOnly ? 1 : 0)
                + config.rentitiesEntityBatchWhitelist.hashCode())
                + config.rentitiesEntityBatchBlacklist.hashCode();
        if (hash == cachedFilterHash) return;
        cachedWhitelistOnly = config.rentitiesEntityBatchWhitelistOnly;
        cachedWhitelist = Set.copyOf(config.rentitiesEntityBatchWhitelist);
        cachedBlacklist = Set.copyOf(config.rentitiesEntityBatchBlacklist);
        cachedFilterHash = hash;
    }

    public boolean asyncAllowsBatch(EntityType<?> type) {
        HeliumConfig config = HeliumClient.getConfig();
        if (config == null || type == null) return false;
        if (cachedBlacklist.contains(type.toString())) return false;
        if (cachedWhitelistOnly && !cachedWhitelist.contains(type.toString())) return false;
        if (!config.rentitiesAsyncRenderPreparationEnabled) return true;
        return asyncPreparation.allowsBatch(type, cachedWhitelistOnly, cachedWhitelist, cachedBlacklist);
    }

    public boolean asyncVisibilityAllows(Entity entity) {
        HeliumConfig config = HeliumClient.getConfig();
        if (config == null) return true;
        return asyncVisibility.shouldBatch(entity, cameraX, cameraY, cameraZ,
                config.rentitiesAsyncVisibilityEnabled,
                config.rentitiesAsyncVisibilityRefreshFrames,
                config.rentitiesAsyncVisibilityMaxAgeFrames,
                config.rentitiesAsyncVisibilityMaxDistance);
    }

    public boolean canBatchEntity(EntityType<?> type) {
        if (type == null || !passPrepared || storedViewProjection == null) return false;
        RendererCapabilityState capabilities = RendererCapabilityState.current();
        HeliumConfig config = HeliumClient.getConfig();
        if (config == null || capabilities == null
                || capabilities.choosePath(config) == RendererCapabilityState.RenderPath.VANILLA) return false;
        if (!meshBaker.getMeshInfoMap().containsKey(type) || entityTexFailed.contains(type)) return false;
        return gpuApiRenderer.canDraw(type, entityTextureLocs);
    }

    public void refreshGpuMeshes() {
        if (gpuApiRenderer != null) {
            passPrepared = gpuApiRenderer.prepare(meshBaker);
        }
    }

    public boolean hasMeshFor(EntityType<?> type) {
        return meshBaker.getMeshInfoMap().containsKey(type);
    }

    public EntityMeshBaker getMeshBaker() {
        return meshBaker;
    }

    public void reloadShaders() {
        gpuApiRenderer.reload();
        if (passPrepared) gpuApiRenderer.prepare(meshBaker);
    }

    public void delete() {
        asyncPreparation.shutdown();
        asyncVisibility.shutdown();
        EntityGlTextureResolver.invalidateCache();
        gpuApiRenderer.close();
        if (entityShader != null) entityShader.delete();
        fenceRing.deleteAll();
        if (instanceBuffer != null) instanceBuffer.delete();
        if (cullPipeline != null) cullPipeline.delete();
        if (extractionBuffer != 0) MemoryUtil.nmemFree(extractionBuffer);
        meshBaker.delete();
        if (errorRenderer != null) errorRenderer.delete();
        INSTANCE = null;
    }
}
