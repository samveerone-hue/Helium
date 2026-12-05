package com.helium.rentities;

import com.helium.HeliumClient;
import com.helium.config.HeliumConfig;
import com.mojang.blaze3d.systems.RenderSystem;
import net.fabricmc.loader.api.FabricLoader;

/**
 * Capability and health state for the managed Rentities renderer.
 *
 * This deliberately probes Minecraft's own Blaze3D device instead of requiring
 * OpenGL entry points or VulkanMod. Vanilla 1.21.11 supplies the OpenGL device;
 * the same code remains isolated behind this capability object if a later game
 * version supplies another backend.
 */
public final class RendererCapabilityState {
    private static volatile RendererCapabilityState CURRENT;

    public static RendererCapabilityState current() {
        return CURRENT;
    }

    public enum RenderPath { GPU_BATCHING, CPU_INSTANCED, VANILLA }
    public enum Feature { GPU_BATCHING, INDIRECT_CULLING, PERSISTENT_MAPPING, CUSTOM_SHADER, MESH_GPU, STATE_CACHE }

    private boolean probed;
    private boolean deviceAvailable;
    private boolean irisLoaded;

    private boolean gpuBatchingHealthy = true;
    private boolean customShaderHealthy = true;
    private boolean meshHealthy = true;
    private boolean indirectHealthy;
    private boolean persistentHealthy;
    private boolean stateCacheHealthy = true;

    private String gpuBatchingReason = "ready";
    private String customShaderReason = "ready";
    private String meshReason = "ready";
    private String indirectReason = "not used by the managed 1.21.11 backend";
    private String persistentReason = "not used by the managed 1.21.11 backend";
    private String stateCacheReason = "not used by the managed 1.21.11 backend";

    public static RendererCapabilityState probe() {
        RendererCapabilityState state = new RendererCapabilityState();
        CURRENT = state;
        state.probed = true;
        try {
            state.deviceAvailable = RenderSystem.getDevice() != null;
            state.irisLoaded = FabricLoader.getInstance().isModLoaded("iris");

            if (!state.deviceAvailable) {
                state.gpuBatchingHealthy = false;
                state.meshHealthy = false;
                state.customShaderHealthy = false;
                state.gpuBatchingReason = "Minecraft Blaze3D GPU device unavailable";
                state.meshReason = state.gpuBatchingReason;
                state.customShaderReason = state.gpuBatchingReason;
            }
            if (state.irisLoaded) {
                state.customShaderHealthy = false;
                state.customShaderReason = "Iris compatibility has not been validated for the managed Rentities pipeline";
            }

            HeliumClient.LOGGER.info(
                    "[Rentities] Managed GPU backend: device={}, Iris={}, enabled={}",
                    state.deviceAvailable, state.irisLoaded,
                    state.deviceAvailable && !state.irisLoaded);
        } catch (Throwable failure) {
            state.deviceAvailable = false;
            state.gpuBatchingHealthy = false;
            state.meshHealthy = false;
            state.customShaderHealthy = false;
            state.gpuBatchingReason = "Blaze3D capability probe failed: " + failure.getClass().getSimpleName();
            state.meshReason = state.gpuBatchingReason;
            state.customShaderReason = state.gpuBatchingReason;
            HeliumClient.LOGGER.error("[Rentities] Managed GPU capability probe failed; vanilla rendering will be used", failure);
        }
        return state;
    }

    public boolean isProbed() {
        return probed;
    }

    public boolean customShaderAllowed() {
        return deviceAvailable && customShaderHealthy;
    }

    public boolean meshGpuAllowed() {
        return deviceAvailable && meshHealthy;
    }

    public boolean persistentMappingAllowed() {
        return false;
    }

    public boolean stateCacheAllowed() {
        return stateCacheHealthy;
    }

    public boolean gpuBatchingAllowed(HeliumConfig config) {
        return config != null && config.entityGpuBatching && deviceAvailable
                && gpuBatchingHealthy && customShaderAllowed() && meshGpuAllowed();
    }

    public boolean indirectAllowed(HeliumConfig config) {
        return false;
    }

    public RenderPath choosePath(HeliumConfig config) {
        return gpuBatchingAllowed(config) ? RenderPath.GPU_BATCHING : RenderPath.VANILLA;
    }

    public String describe() {
        return "GPU batching=" + status(gpuBatchingHealthy, gpuBatchingReason)
                + ", indirect=disabled(" + indirectReason + ")"
                + ", persistent=disabled(" + persistentReason + ")"
                + ", shader=" + status(customShaderAllowed(), customShaderReason)
                + ", mesh=" + status(meshGpuAllowed(), meshReason)
                + ", stateCache=disabled(" + stateCacheReason + ")";
    }

    private static String status(boolean healthy, String reason) {
        return healthy ? "ready" : "disabled(" + reason + ")";
    }

    public void markFailed(Feature feature, Throwable error) {
        String reason = error == null ? "runtime validation failed"
                : error.getClass().getSimpleName() + ": " + String.valueOf(error.getMessage());
        switch (feature) {
            case GPU_BATCHING -> {
                gpuBatchingHealthy = false;
                gpuBatchingReason = reason;
            }
            case INDIRECT_CULLING -> {
                indirectHealthy = false;
                indirectReason = reason;
            }
            case PERSISTENT_MAPPING -> {
                persistentHealthy = false;
                persistentReason = reason;
            }
            case CUSTOM_SHADER -> {
                customShaderHealthy = false;
                customShaderReason = reason;
            }
            case MESH_GPU -> {
                meshHealthy = false;
                meshReason = reason;
            }
            case STATE_CACHE -> {
                stateCacheHealthy = false;
                stateCacheReason = reason;
            }
        }
        HeliumClient.LOGGER.error("[Rentities] Disabled feature {} for safety: {}", feature, reason, error);
    }

    public void resetTransientHealth() {
    }
}
