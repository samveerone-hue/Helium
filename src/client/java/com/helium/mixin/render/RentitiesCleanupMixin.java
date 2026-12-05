package com.helium.mixin.render;

import com.helium.rentities.entities.RentitiesEntityBatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Releases persistent Rentities GPU buffers before Minecraft tears down its device. */
@Mixin(targets = "net.minecraft.client.MinecraftClient")
public abstract class RentitiesCleanupMixin {
    @Inject(method = "close", at = @At("HEAD"), require = 0)
    private void helium$releaseRentitiesResources(CallbackInfo ci) {
        RentitiesEntityBatcher.close();
    }
}
