package com.helium.mixin.render;

import com.helium.rentities.entities.EntityModelSubmitBridge;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.OutlineBufferSource;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Replaces only the narrow set of solid entity model submits handled by the
 * first Rentities Vulkan bridge. Returning false leaves the original vanilla
 * ModelFeatureRenderer.renderModel implementation untouched.
 */
@Mixin(ModelFeatureRenderer.class)
public abstract class RentitiesModelFeatureRendererMixin {
    @Inject(method = "renderModel", at = @At("HEAD"), cancellable = true, require = 0)
    private <S> void helium$renderSupportedModelOnGpu(
            SubmitNodeStorage.ModelSubmit<S> submit,
            RenderType renderType,
            VertexConsumer buffer,
            OutlineBufferSource outlineBufferSource,
            MultiBufferSource.BufferSource crumblingBufferSource,
            CallbackInfo ci
    ) {
        if (EntityModelSubmitBridge.tryRender(submit, renderType)) {
            ci.cancel();
        }
    }
}
