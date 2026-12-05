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
 * The actual 26.2 build no longer exposes the older SubmitNodeStorage.ModelSubmit
 * and MultiBufferSource types. This bridge therefore treats the queued model
 * submit as an opaque record and reads its public record accessors reflectively.
 *
 * A model is captured only after vanilla has prepared its current animation pose.
 * The resulting mesh is then passed to the original RenderType.draw method, which
 * preserves the game's pipeline, material textures, uniforms, output attachments
 * and active Vulkan backend.
 *
 * This is intentionally a per-submit baseline, not yet the old persistent/
 * instanced Rentities batcher. Translucent materials, outline-only submits,
 * sprite-remapped geometry and crumbling overlays remain on vanilla rendering.
 */
public final class EntityModelSubmitBridge {
    private static final RentitiesGpuDrawBackend GPU = new RentitiesGpuDrawBackend();
    private static volatile boolean failureLogged;

    private EntityModelSubmitBridge() {
    }

    public static boolean tryRender(Object submit, Object renderTypeObject) {
        HeliumConfig config = HeliumClient.getConfig();
        if (config == null || !config.modEnabled || !config.rentitiesGpuSubmission
                || submit == null || renderTypeObject == null || !GPU.isHealthy()) {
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
            if (!(modelObject instanceof Model<?>)) {
                return false;
            }
            if (!(poseObject instanceof PoseStack.Pose pose)) {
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

            @SuppressWarnings("rawtypes")
            Model model = (Model) modelObject;
            model.setupAnim(state);
            model.renderToBuffer(poseStack, capture, lightCoords, overlayCoords, tintedColor);

            mesh = capture.build();
            if (mesh == null) {
                return true;
            }

            return GPU.tryDrawRenderType(renderTypeObject, mesh);
        } catch (Throwable failure) {
            GPU.disable(failure);
            if (!failureLogged) {
                failureLogged = true;
                HeliumClient.LOGGER.warn(
                        "[Rentities] Vulkan model submission disabled after a render failure; vanilla rendering restored",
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
     * 26.2 mappings. Entity ModelPart geometry is quads; resolve the enum
     * constant by name so a renamed enum does not become a compile dependency.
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
