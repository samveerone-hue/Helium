package com.helium.rentities.gpu;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.vertex.VertexFormat;

import java.util.Objects;

/**
 * Backend-neutral indexed draw primitive for Rentities.
 *
 * This uses Minecraft's public RenderPass API, so Minecraft owns the actual
 * OpenGL/Vulkan command submission. It deliberately submits a single instance:
 * 26.2's public VertexFormat currently describes one per-vertex binding and
 * RenderPass.drawIndexed does not expose a firstInstance parameter. True
 * per-instance streams and GPU-driven Rentities batches require a lower-level
 * Vulkan pipeline and are not claimed by this compatibility primitive.
 *
 * A failed submission permanently disables this helper instance. The caller
 * must keep or invoke the equivalent vanilla model-rendering path.
 */
public final class RentitiesGpuDrawBackend {
    private volatile boolean healthy = true;
    private volatile String failureReason = "";

    public boolean isHealthy() {
        return healthy;
    }

    public String failureReason() {
        return failureReason;
    }

    /**
     * Submits one indexed mesh through Minecraft's active graphics backend.
     *
     * @return true if a draw was recorded, false if this helper is unavailable
     *         or a runtime API call failed
     */
    public boolean tryDrawIndexed(
            RenderPass pass,
            RenderPipeline pipeline,
            GpuBuffer vertexBuffer,
            GpuBuffer indexBuffer,
            VertexFormat.IndexType indexType,
            int indexCount,
            int firstIndex,
            int baseVertex
    ) {
        if (!healthy) {
            return false;
        }

        try {
            Objects.requireNonNull(pass, "pass");
            Objects.requireNonNull(pipeline, "pipeline");
            Objects.requireNonNull(vertexBuffer, "vertexBuffer");
            Objects.requireNonNull(indexBuffer, "indexBuffer");
            Objects.requireNonNull(indexType, "indexType");

            if (indexCount <= 0 || firstIndex < 0) {
                throw new IllegalArgumentException("Invalid Rentities indexed draw parameters");
            }

            pass.setPipeline(pipeline);
            pass.setVertexBuffer(0, vertexBuffer);
            pass.setIndexBuffer(indexBuffer, indexType);
            pass.drawIndexed(baseVertex, firstIndex, indexCount, 1);
            return true;
        } catch (RuntimeException failure) {
            disable(failure);
            return false;
        }
    }

    /**
     * Attempts the GPU path and invokes vanilla rendering if it is unavailable
     * or fails. The fallback must be safe to execute in the current render pass.
     */
    public boolean tryDrawIndexedOrFallback(
            RenderPass pass,
            RenderPipeline pipeline,
            GpuBuffer vertexBuffer,
            GpuBuffer indexBuffer,
            VertexFormat.IndexType indexType,
            int indexCount,
            int firstIndex,
            int baseVertex,
            Runnable vanillaFallback
    ) {
        Objects.requireNonNull(vanillaFallback, "vanillaFallback");
        if (tryDrawIndexed(
                pass, pipeline, vertexBuffer, indexBuffer, indexType,
                indexCount, firstIndex, baseVertex
        )) {
            return true;
        }

        vanillaFallback.run();
        return false;
    }

    /** Records a failure detected by resource creation or shader preparation. */
    public void disable(Throwable failure) {
        healthy = false;
        failureReason = failure == null
                ? "unknown GPU backend failure"
                : failure.getClass().getSimpleName() + ": " + String.valueOf(failure.getMessage());
    }
}
