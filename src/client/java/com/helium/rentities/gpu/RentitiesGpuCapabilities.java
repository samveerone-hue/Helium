package com.helium.rentities.gpu;

import com.mojang.blaze3d.systems.DeviceInfo;
import com.mojang.blaze3d.systems.RenderSystem;

/**
 * Snapshot of the graphics backend selected by Minecraft.
 *
 * Rentities never creates a parallel graphics device. It uses Minecraft's
 * initialized device, which may be OpenGL or Vulkan depending on user settings
 * and platform support.
 */
public record RentitiesGpuCapabilities(
        String backendName,
        String deviceName,
        String vendorName,
        boolean vulkan,
        boolean zeroToOneDepth
) {
    public static RentitiesGpuCapabilities query() {
        DeviceInfo info = RenderSystem.getDevice().getDeviceInfo();
        String backend = safe(info.backendName());
        String normalized = backend.toLowerCase(java.util.Locale.ROOT);
        return new RentitiesGpuCapabilities(
                backend,
                safe(info.name()),
                safe(info.vendorName()),
                normalized.contains("vulkan"),
                info.isZZeroToOne()
        );
    }

    private static String safe(String value) {
        return value == null ? "unknown" : value;
    }
}
