package com.helium.mixin.render;

import com.helium.rentities.entities.RentitiesEntityBatcher;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * 26.2 groups submitted entity models in ModelFeatureRenderer.buildGroup.
 * We only replace a complete homogeneous group after all meshes, poses,
 * pipelines and streaming buffers have passed preflight.
 */
@Mixin(ModelFeatureRenderer.class)
public abstract class RentitiesModelFeatureRendererMixin {
    @Inject(
            method = "buildGroup(Lnet/minecraft/client/renderer/feature/FeatureFrameContext;Ljava/util/List;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0)
    private void helium$prepareRentitiesGroup(
            FeatureFrameContext context,
            List<ModelFeatureRenderer.Submit<?>> submits,
            CallbackInfo ci) {
        int groupIndex = ((RenderTypeFeatureRendererAccessor) (Object) this).helium$getGroupCount();
        if (RentitiesEntityBatcher.prepareGroup(groupIndex, submits)) {
            ci.cancel();
        }
    }
}
