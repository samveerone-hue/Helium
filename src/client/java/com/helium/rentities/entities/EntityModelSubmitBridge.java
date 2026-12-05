package com.helium.rentities.entities;

import com.helium.HeliumClient;
import com.helium.config.HeliumConfig;
import com.helium.mixin.render.RenderSetupAccessor;
import com.helium.mixin.render.RenderTypeAccessor;
import com.helium.rentities.gpu.RentitiesGpuCapabilities;
import com.helium.rentities.gpu.RentitiesGpuDrawBackend;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.systems.ScissorState;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.DynamicUniforms;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.TextureTransform;
import net.minecraft.client.renderer.rendertype.LayeringTransform;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;

import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.function.Consumer;

/**
 * First live Rentities bridge for Minecraft 26.2.
 *
 * It captures the model after vanilla has prepared its current animation pose,
 * then submits the exact generated vertex format through Minecraft's active GPU
 * render pass. That means Vulkan owns the actual draw and resource upload.
 *
 * To retain vanilla output, this first slice is deliberately narrow: solid
 * model submits only; translucent materials, outline-only submits, sprite
 * remapping and block-crumbling overlays remain on the original vanilla path.
 *
 * This is not yet the old persistent/instanced Rentities batcher. It is a
 * per-submit GPU draw baseline which gives the port a safe place to add a
 * shared mesh cache and instance ABI later.
 */
public final class EntityModelSubmitBridge {
    private static final RentitiesGpuDrawBackend GPU = new RentitiesGpuDrawBackend();
    private static volatile boolean failureLogged;

    private EntityModelSubmitBridge() {
    }

    public static boolean tryRender(SubmitNodeStorage.ModelSubmit<?> submit, RenderType renderType) {
        HeliumConfig config = HeliumClient.getConfig();
        if (config == null || !config.modEnabled || !config.rentitiesGpuSubmission) {
            return false;
        }

        if (submit == null || renderType == null
                || submit.sprite() != null
                || submit.outlineColor() != 0
                || submit.crumblingOverlay() != null
                || renderType.hasBlending()
                || renderType.isOutline()
                || !GPU.isHealthy()) {
            return false;
        }

        try {
            RentitiesGpuCapabilities capabilities = RentitiesGpuCapabilities.query();
            if (!capabilities.vulkan()) {
                return false;
            }

            Model<?> model = submit.model();
            if (model == null) {
                return false;
            }

            ByteBufferBuilder uploadArena = new ByteBufferBuilder(64 * 1024);
            MeshData mesh = null;
            try {
                BufferBuilder capture = new BufferBuilder(uploadArena, renderType.mode(), renderType.format());
                PoseStack poseStack = new PoseStack();
                poseStack.last().set(submit.pose());

                // Entity and feature model setup happens immediately before the
                // original model submission in the same place in vanilla's order.
                model.setupAnim(submit.state());
                model.renderToBuffer(
                        poseStack,
                        capture,
                        submit.lightCoords(),
                        submit.overlayCoords(),
                        submit.tintedColor()
                );

                mesh = capture.build();
                if (mesh == null) {
                    return true;
                }

                return drawMesh(renderType, mesh);
            } finally {
                if (mesh != null) {
                    mesh.close();
                }
                uploadArena.close();
            }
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
        }
    }

    private static boolean drawMesh(RenderType renderType, MeshData mesh) {
        RenderSetup setup = ((RenderTypeAccessor) (Object) renderType).helium$getSetup();
        RenderSetupAccessor setupAccessor = (RenderSetupAccessor) (Object) setup;
        var pipeline = renderType.pipeline();

        GpuBuffer vertices = pipeline.getVertexFormat().uploadImmediateVertexBuffer(mesh.vertexBuffer());
        GpuBuffer indices;
        var indexType = mesh.drawState().indexType();
        if (mesh.indexBuffer() == null) {
            RenderSystem.AutoStorageIndexBuffer sequential = RenderSystem.getSequentialBuffer(mesh.drawState().mode());
            indices = sequential.getBuffer(mesh.drawState().indexCount());
            indexType = sequential.type();
        } else {
            indices = pipeline.getVertexFormat().uploadImmediateIndexBuffer(mesh.indexBuffer());
        }

        RenderTarget target = renderType.outputTarget().getRenderTarget();
        GpuTextureView colorTexture = RenderSystem.outputColorTextureOverride != null
                ? RenderSystem.outputColorTextureOverride
                : target.getColorTextureView();
        GpuTextureView depthTexture = target.useDepth
                ? (RenderSystem.outputDepthTextureOverride != null
                    ? RenderSystem.outputDepthTextureOverride
                    : target.getDepthTextureView())
                : null;

        if (colorTexture == null || (target.useDepth && depthTexture == null)) {
            return false;
        }

        Matrix4fStack modelViewStack = RenderSystem.getModelViewStack();
        Consumer<Matrix4fStack> layeringModifier = setupAccessor.helium$getLayeringTransform().getModifier();
        if (layeringModifier != null) {
            modelViewStack.pushMatrix();
            layeringModifier.accept(modelViewStack);
        }

        try {
            Matrix4f textureMatrix = setupAccessor.helium$getTextureTransform().createMatrix();
            GpuBufferSlice dynamicTransforms = RenderSystem.getDynamicUniforms()
                    .writeTransform(RenderSystem.getModelViewMatrixCopy(), textureMatrix);

            try (RenderPass pass = RenderSystem.getDevice()
                    .createCommandEncoder()
                    .createRenderPass(
                            () -> "Rentities entity model",
                            colorTexture,
                            OptionalInt.empty(),
                            depthTexture,
                            OptionalDouble.empty()
                    )) {
                RenderSystem.bindDefaultUniforms(pass);
                pass.setUniform("DynamicTransforms", dynamicTransforms);

                ScissorState scissor = RenderSystem.getScissorStateForRenderTypeDraws();
                if (scissor.enabled()) {
                    pass.enableScissor(scissor.x(), scissor.y(), scissor.width(), scissor.height());
                }

                for (Map.Entry<String, RenderSetup.TextureAndSampler> entry : setup.getTextures().entrySet()) {
                    RenderSetup.TextureAndSampler texture = entry.getValue();
                    pass.bindTexture(entry.getKey(), texture.textureView(), texture.sampler());
                }

                return GPU.tryDrawIndexed(
                        pass,
                        pipeline,
                        vertices,
                        indices,
                        indexType,
                        mesh.drawState().indexCount()
                );
            }
        } finally {
            if (layeringModifier != null) {
                modelViewStack.popMatrix();
            }
        }
    }

    public static boolean isHealthy() {
        return GPU.isHealthy();
    }
}
