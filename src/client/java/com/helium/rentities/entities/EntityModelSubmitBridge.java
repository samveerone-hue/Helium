package com.helium.rentities.entities;

import com.helium.HeliumClient;
import com.helium.config.HeliumConfig;
import com.helium.rentities.gpu.RentitiesGpuCapabilities;
import com.helium.rentities.gpu.RentitiesGpuDrawBackend;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.rendertype.RenderType;

import java.lang.reflect.Method;

/**
 * First live Rentities bridge for Minecraft 26.2.
 *
 * Captures the model after its current animation state is available and submits
 * the captured mesh through the same RenderType used by vanilla. This keeps the
 * game's material, shader, textures, uniforms, attachments and active graphics
 * backend (including Minecraft's Vulkan backend) authoritative.
 *
 * This is a conservative per-submit bridge, not yet the persistent/instanced
 * Rentities batcher. Unsupported submits always return to vanilla rendering.
 */
public final class EntityModelSubmitBridge {
    private static final RentitiesGpuDrawBackend GPU = new RentitiesGpuDrawBackend();
    private static volatile boolean failureLogged;

    private EntityModelSubmitBridge() {
    }

    public static boolean tryRender(Object submit, Object renderTypeObject) {
        HeliumConfig config = HeliumClient.getConfig();
        if (config == null || !config.modEnabled || !config.rentitiesGpuSubmission
                || submit == null || !(renderTypeObject instanceof RenderType) || !GPU.isHealthy()) {
            return false;
        }

        MeshData mesh = null;
        ByteBufferBuilder uploadArena = null;
        try {
            if (!RentitiesGpuCapabilities.query().vulkan()) {
                return false;
            }

            Object sprite = accessor(submit, "sprite");
            Object crumblingOverlay = accessor(submit, "crumblingOverlay");
            int outlineColor = number(accessor(submit, "outlineColor")).intValue();
            if (sprite != null || crumblingOverlay != null || outlineColor != 0) {
                return false;
            }

            if (booleanAccessor(renderTypeObject, "hasBlending")
                    || booleanAccessor(renderTypeObject, "isOutline")) {
                return false;
            }

            Object modelObject = accessor(submit, "model");
            Object state = accessor(submit, "state");
            Object poseObject = accessor(submit, "pose");
            if (!(modelObject instanceof Model<?> model)
                    || !(poseObject instanceof PoseStack.Pose pose)) {
                return false;
            }

            int lightCoords = number(accessor(submit, "lightCoords")).intValue();
            int overlayCoords = number(accessor(submit, "overlayCoords")).intValue();
            int tintedColor = number(accessor(submit, "tintedColor")).intValue();

            RenderType renderType = (RenderType) renderTypeObject;
            Object format = renderType.format();
            uploadArena = new ByteBufferBuilder(64 * 1024);
            BufferBuilder capture = createCaptureBuilder(uploadArena, format);
            PoseStack poseStack = new PoseStack();
            poseStack.last().set(pose);

            ((Model) model).setupAnim(state);
            model.renderToBuffer(poseStack, capture, lightCoords, overlayCoords, tintedColor);

            mesh = capture.build();
            // An empty/unsupported capture is not a successful replacement.
            // Let vanilla render it rather than silently dropping the model.
            if (mesh == null) {
                return false;
            }

            return GPU.tryDrawRenderType(renderType, mesh);
        } catch (Throwable failure) {
            // Model/state access and mesh capture are compatibility boundaries.
            // A single unsupported modded model must not disable the renderer
            // for every other entity. Actual draw failures are handled and
            // latched by RentitiesGpuDrawBackend.tryDrawRenderType().
            if (!failureLogged) {
                failureLogged = true;
                HeliumClient.LOGGER.debug(
                        "[Rentities] Vulkan model capture was unsupported; using vanilla rendering",
                        failure
                );
            }
            return false;
        } finally {
            if (mesh != null) {
                try {
                    mesh.close();
                } catch (Throwable ignored) {
                }
            }
            if (uploadArena != null) {
                try {
                    uploadArena.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * Uses the actual BufferBuilder constructor signature from the running
     * 26.2 mappings. Resolve QUADS by name to avoid a direct enum dependency.
     */
    private static BufferBuilder createCaptureBuilder(ByteBufferBuilder arena, Object format)
            throws ReflectiveOperationException {
        for (java.lang.reflect.Constructor<?> constructor : BufferBuilder.class.getDeclaredConstructors()) {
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
            if (quadMode == null) {
                continue;
            }

            constructor.setAccessible(true);
            return (BufferBuilder) constructor.newInstance(arena, quadMode, format);
        }

        throw new IllegalStateException("The running BufferBuilder has no compatible QUADS constructor");
    }

    private static Object accessor(Object target, String methodName) throws ReflectiveOperationException {
        Method method = target.getClass().getMethod(methodName);
        return method.invoke(target);
    }

    private static Number number(Object value) {
        if (value instanceof Number number) {
            return number;
        }
        throw new IllegalStateException("Expected numeric model submit field");
    }

    private static boolean booleanAccessor(Object target, String methodName) throws ReflectiveOperationException {
        Object value = accessor(target, methodName);
        if (value instanceof Boolean flag) {
            return flag;
        }
        throw new IllegalStateException("Expected boolean RenderType accessor");
    }

    public static boolean isHealthy() {
        return GPU.isHealthy();
    }
}
