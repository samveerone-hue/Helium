package com.helium.mixin.render;

import com.helium.rentities.entities.EntityModelSubmitBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Replaces only model submits handled by the first Rentities Vulkan bridge.
 * Opaque/coerced arguments keep this hook compatible with the 26.2 internal
 * submit-record and buffer-source type changes.
 */
@Mixin(targets = "net.minecraft.client.renderer.feature.ModelFeatureRenderer")
public abstract class RentitiesModelFeatureRendererMixin {
    @Inject(method = "renderModel", at = @At("HEAD"), cancellable = true, require = 0)
    private <S> void helium$renderSupportedModelOnGpu(
            @Coerce Object submit,
            @Coerce Object renderType,
            @Coerce Object buffer,
            @Coerce Object outlineBufferSource,
            @Coerce Object crumblingBufferSource,
            CallbackInfo ci
    ) {
        if (EntityModelSubmitBridge.tryRender(submit, renderType)) {
            ci.cancel();
        }
    }
}
