package com.helium.mixin.render;

import com.helium.rentities.entities.EntityModelSubmitBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Collects vanilla model submits during the solid-model pass and flushes them
 * through Minecraft's Blaze3D RenderPass API after the vanilla traversal.
 * Unsupported submits are left untouched; a failed batch is replayed through
 * the original VertexConsumer before renderSolid returns.
 */
@Mixin(targets = "net.minecraft.client.renderer.feature.ModelFeatureRenderer")
public abstract class RentitiesModelFeatureRendererMixin {
    @Inject(method = "renderSolid", at = @At("HEAD"), require = 0)
    private void helium$beginRentitiesSolidPass(
            @Coerce Object nodeCollection,
            @Coerce Object bufferSource,
            @Coerce Object outlineBufferSource,
            @Coerce Object crumblingBufferSource,
            CallbackInfo ci
    ) {
        EntityModelSubmitBridge.beginSolidPass();
    }

    @Inject(method = "renderSolid", at = @At("RETURN"), require = 0)
    private void helium$endRentitiesSolidPass(
            @Coerce Object nodeCollection,
            @Coerce Object bufferSource,
            @Coerce Object outlineBufferSource,
            @Coerce Object crumblingBufferSource,
            CallbackInfo ci
    ) {
        EntityModelSubmitBridge.endSolidPass();
    }

    @Inject(method = "renderModel", at = @At("HEAD"), cancellable = true, require = 0)
    private <S> void helium$queueSupportedModel(
            @Coerce Object submit,
            @Coerce Object renderType,
            @Coerce Object buffer,
            @Coerce Object outlineBufferSource,
            @Coerce Object crumblingBufferSource,
            CallbackInfo ci
    ) {
        if (EntityModelSubmitBridge.tryRender(submit, renderType, buffer)) {
            ci.cancel();
        }
    }
}
