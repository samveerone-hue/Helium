package com.helium.mixin.render;

import com.helium.rentities.entities.RentitiesEntityBatcher;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/** Flushes the queued GPU draw at the matching 26.2 feature-group execution point. */
@Mixin(RenderTypeFeatureRenderer.class)
public abstract class RentitiesRenderTypeFeatureRendererMixin {
    @Inject(
            method = "prepareGroup(Lnet/minecraft/client/renderer/feature/FeatureFrameContext;Ljava/util/List;Z)V",
            at = @At("HEAD"),
            require = 0)
    private void helium$beginRentitiesFrameGroup(
            FeatureFrameContext context,
            List<?> submits,
            boolean strictlyOrdered,
            CallbackInfo ci) {
        if ((Object) this instanceof ModelFeatureRenderer) {
            int groupIndex = ((RenderTypeFeatureRendererAccessor) (Object) this).helium$getGroupCount();
            RentitiesEntityBatcher.beginGroupPreparation(groupIndex, strictlyOrdered);
        }
    }

    @Inject(
            method = "executeGroup(Lnet/minecraft/client/renderer/feature/FeatureFrameContext;ILjava/util/List;Z)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0)
    private void helium$executeRentitiesGroup(
            FeatureFrameContext context,
            int groupIndex,
            List<?> submits,
            boolean strictlyOrdered,
            CallbackInfo ci) {
        if ((Object) this instanceof ModelFeatureRenderer
                && RentitiesEntityBatcher.executeGroup(groupIndex)) {
            ci.cancel();
        }
    }
}
