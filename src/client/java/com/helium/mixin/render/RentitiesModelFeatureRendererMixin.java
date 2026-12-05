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

/**
 * Prepares the Rentities replacement after vanilla has built its staged group.
 * The vanilla geometry is retained as a same-frame fallback until the GPU draw
 * reports success at executeGroup.
 */
@Mixin(ModelFeatureRenderer.class)
public abstract class RentitiesModelFeatureRendererMixin {
    @Inject(
            method = "buildGroup(Lnet/minecraft/client/renderer/feature/FeatureFrameContext;Ljava/util/List;)V",
            at = @At("RETURN"),
            require = 0)
    private void helium$prepareRentitiesGroup(
            FeatureFrameContext context,
            List<ModelFeatureRenderer.Submit<?>> submits,
            CallbackInfo ci) {
        int groupIndex = ((RenderTypeFeatureRendererAccessor) (Object) this).helium$getGroupCount();
        RentitiesEntityBatcher.prepareGroup(groupIndex, submits);
    }
}
