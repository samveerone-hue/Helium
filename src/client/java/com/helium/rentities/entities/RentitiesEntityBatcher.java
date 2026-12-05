package com.helium.rentities.entities;

import com.helium.HeliumClient;
import com.helium.config.HeliumConfig;
import com.helium.rentities.gpu.RentitiesGpuCapabilities;
import com.helium.rentities.gpu.RentitiesGpuDrawBackend;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.rendertype.RenderType;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Conservative solid-entity mesh batcher for Minecraft 26.2.
 *
 * Models are still animated by their vanilla Model implementation. Their
 * submitted pose, vertex tint, light and overlay are applied while capturing
 * into one MeshData per RenderType. The original RenderType then performs the
 * draw through Minecraft's active Blaze3D backend (including Vulkan).
 *
 * This first 26.2 batcher coalesces CPU-captured model geometry into fewer
 * native draws. It intentionally does not claim to be hardware instancing:
 * the 26.2 RenderPipeline binding API changed to bind-group layouts, and the
 * old Rentities SSBO shader ABI is not compatible with it yet.
 *
 * Any unsupported submit or failed batch is rendered with the original
 * VertexConsumer using its original model state and pose.
 */
public final class RentitiesEntityBatcher {
    private static final RentitiesGpuDrawBackend DRAW_BACKEND = new RentitiesGpuDrawBackend();
    private static final Map<RenderType, List<QueuedModel>> QUEUED = new LinkedHashMap<>();
    private static boolean solidPassActive;
    private static boolean vulkanAvailable;
    private static boolean failureLogged;

    private RentitiesEntityBatcher() {
    }

    public static void beginSolidPass() {
        // A stale queue should never be dropped if an earlier injection was
        // skipped by another renderer mod.
        flushQueued();
        QUEUED.clear();
        solidPassActive = true;
        vulkanAvailable = false;

        HeliumConfig config = HeliumClient.getConfig();
        if (config == null || !config.modEnabled || !config.rentitiesGpuSubmission
                || !DRAW_BACKEND.isHealthy()) {
            return;
        }

        try {
            vulkanAvailable = RentitiesGpuCapabilities.query().vulkan();
        } catch (Throwable ignored) {
            vulkanAvailable = false;
        }
    }

    /**
     * Returns true only after the complete vanilla model submission has been
     * captured successfully and retained for the end-of-pass batch. Returning
     * false leaves the original renderModel body untouched.
     */
    public static boolean tryQueue(Object submit, Object renderTypeObject, Object fallbackBufferObject) {
        if (!solidPassActive || !vulkanAvailable || submit == null
                || !(renderTypeObject instanceof RenderType renderType)
                || !(fallbackBufferObject instanceof VertexConsumer fallbackBuffer)
                || !DRAW_BACKEND.isHealthy()) {
            return false;
        }

        try {
            Object modelObject = accessor(submit, "model");
            Object state = accessor(submit, "state");
            Object poseObject = accessor(submit, "pose");
            if (!(modelObject instanceof Model<?> model) || state == null
                    || !(poseObject instanceof PoseStack.Pose pose)) {
                return false;
            }

            // Restrict the first batch pass to the vanilla entity vertex layout
            // and opaque, unwrapped model submits. Armor/glint render types that
            // blend, outlines, sprites and breaking overlays remain vanilla.
            if (renderType.hasBlending() || renderType.isOutline()
                    || renderType.format() != DefaultVertexFormat.ENTITY
                    || accessor(submit, "sprite") != null
                    || accessor(submit, "crumblingOverlay") != null
                    || number(accessor(submit, "outlineColor")).intValue() != 0) {
                return false;
            }

            QueuedModel queued = new QueuedModel(
                    renderType,
                    model,
                    state,
                    pose,
                    fallbackBuffer,
                    number(accessor(submit, "lightCoords")).intValue(),
                    number(accessor(submit, "overlayCoords")).intValue(),
                    number(accessor(submit, "tintedColor")).intValue()
            );
            QUEUED.computeIfAbsent(renderType, ignored -> new ArrayList<>()).add(queued);
            return true;
        } catch (Throwable unsupportedSubmit) {
            logFailure("An entity submit could not be captured; vanilla will render it", unsupportedSubmit);
            return false;
        }
    }

    public static void endSolidPass() {
        if (!solidPassActive) {
            return;
        }
        solidPassActive = false;
        flushQueued();
    }

    private static void flushQueued() {
        if (QUEUED.isEmpty()) {
            return;
        }

        for (Map.Entry<RenderType, List<QueuedModel>> entry : QUEUED.entrySet()) {
            List<QueuedModel> models = entry.getValue();
            if (!drawBatch(entry.getKey(), models)) {
                for (QueuedModel model : models) {
                    renderVanillaFallback(model);
                }
            }
        }
        QUEUED.clear();
    }

    private static boolean drawBatch(RenderType renderType, List<QueuedModel> models) {
        if (models.isEmpty() || !DRAW_BACKEND.isHealthy()) {
            return false;
        }

        MeshData mesh = null;
        try (ByteBufferBuilder arena = new ByteBufferBuilder(256 * 1024)) {
            BufferBuilder capture = createCaptureBuilder(arena, renderType.format());
            for (QueuedModel queued : models) {
                PoseStack poseStack = new PoseStack();
                poseStack.last().set(queued.pose);
                ((Model) queued.model).setupAnim(queued.state);
                queued.model.renderToBuffer(
                        poseStack,
                        capture,
                        queued.lightCoords,
                        queued.overlayCoords,
                        queued.tintedColor
                );
            }

            mesh = capture.build();
            if (mesh == null || mesh.drawState().vertexCount() == 0) {
                return false;
            }

            // The RenderType is unchanged: Minecraft retains its native shader,
            // texture bindings, lightmap/overlay, depth/blend state and output
            // target on whichever backend is active.
            return DRAW_BACKEND.tryDrawRenderType(renderType, mesh);
        } catch (Throwable failure) {
            logFailure("A solid entity batch failed; replaying its vanilla submits", failure);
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

    /**
     * BufferBuilder's primitive-mode enum is intentionally resolved by name.
     * This avoids binding the mod to a RenderPipeline-era VertexFormat.Mode
     * symbol that changed in 26.2's mappings while still selecting QUADS.
     */
    private static BufferBuilder createCaptureBuilder(ByteBufferBuilder arena, Object format)
            throws ReflectiveOperationException {
        for (Constructor<?> constructor : BufferBuilder.class.getDeclaredConstructors()) {
            Class<?>[] parameters = constructor.getParameterTypes();
            if (parameters.length != 3
                    || !parameters[0].isAssignableFrom(arena.getClass())
                    || !parameters[2].isInstance(format)
                    || !parameters[1].isEnum()) {
                continue;
            }

            Object quadMode = null;
            for (Object constant : parameters[1].getEnumConstants()) {
                if (((Enum<?>) constant).name().equals("QUADS")) {
                    quadMode = constant;
                    break;
                }
            }
            if (quadMode != null) {
                constructor.setAccessible(true);
                return (BufferBuilder) constructor.newInstance(arena, quadMode, format);
            }
        }
        throw new IllegalStateException("No compatible QUADS BufferBuilder constructor was found");
    }

    private static void renderVanillaFallback(QueuedModel queued) {
        try {
            PoseStack poseStack = new PoseStack();
            poseStack.last().set(queued.pose);
            ((Model) queued.model).setupAnim(queued.state);
            queued.model.renderToBuffer(
                    poseStack,
                    queued.fallbackBuffer,
                    queued.lightCoords,
                    queued.overlayCoords,
                    queued.tintedColor
            );
        } catch (Throwable failure) {
            logFailure("Vanilla fallback replay failed for a queued entity model", failure);
        }
    }

    private static Object accessor(Object target, String methodName) throws ReflectiveOperationException {
        Method method = target.getClass().getMethod(methodName);
        return method.invoke(target);
    }

    private static Number number(Object value) {
        if (value instanceof Number number) {
            return number;
        }
        throw new IllegalStateException("Expected numeric model-submit property");
    }

    private static void logFailure(String message, Throwable failure) {
        if (!failureLogged) {
            failureLogged = true;
            HeliumClient.LOGGER.warn("[Rentities] {}; affected models use vanilla rendering", message, failure);
        }
    }

    private record QueuedModel(
            RenderType renderType,
            Model<?> model,
            Object state,
            PoseStack.Pose pose,
            VertexConsumer fallbackBuffer,
            int lightCoords,
            int overlayCoords,
            int tintedColor
    ) {
    }
}
