package com.helium.rentities.gpu;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.vertex.IndexType;

import java.util.List;
import java.util.Objects;

/**
 * Backend-neutral Rentities draw submission.
 *
 * Minecraft owns the active GPU device and render pass. Calling this class from
 * either graphics configuration therefore uses Minecraft's OpenGL or Vulkan
 * implementation without creating backend-specific state.
 *
 * A failed submission permanently disables this renderer instance. The caller
 * must immediately execute the corresponding vanilla model-rendering path.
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
     * Draws one indexed batch. Each entry in vertexBuffers maps to the matching
     * vertex binding declared by the RenderPipeline. Per-instance streams use
     * vertex formats with a non-zero step rate.
     */
    public boolean tryDrawIndexed(
            RenderPass pass,
            RenderPipeline pipeline,
            List<GpuBufferSlice> vertexBuffers,
            GpuBuffer indexBuffer,
            IndexType indexType,
            int indexCount,
            int instanceCount,
            int firstIndex,
            int baseVertex,
            int firstInstance
    ) {
        if (!healthy) {
            return false;
        }

        try {
            Objects.requireNonNull(pass, "pass");
            Objects.requireNonNull(pipeline, "pipeline");
            Objects.requireNonNull(vertexBuffers, "vertexBuffers");
            Objects.requireNonNull(indexBuffer, "indexBuffer");
            Objects.requireNonNull(indexType, "indexType");

            if (vertexBuffers.isEmpty() || vertexBuffers.size() > RenderPass.MAX_VERTEX_BUFFERS) {
                throw new IllegalArgumentException("Unsupported Rentities vertex-buffer count: " + vertexBuffers.size());
            }
            if (indexCount <= 0 || instanceCount <= 0 || firstIndex < 0 || firstInstance < 0) {
                throw new IllegalArgumentException("Invalid Rentities indexed draw parameters");
            }

            pass.setPipeline(pipeline);
            for (int slot = 0; slot < vertexBuffers.size(); slot++) {
                pass.setVertexBuffer(slot, Objects.requireNonNull(vertexBuffers.get(slot), "vertex buffer " + slot));
            }
            pass.setIndexBuffer(indexBuffer, indexType);
            pass.drawIndexed(indexCount, instanceCount, firstIndex, baseVertex, firstInstance);
            return true;
        } catch (RuntimeException failure) {
            disable(failure);
            return false;
        }
    }

    /**
     * Attempts the GPU path and invokes vanilla rendering if it is unavailable
     * or fails. This keeps the caller's correctness path explicit.
     */
    public boolean tryDrawIndexedOrFallback(
            RenderPass pass,
            RenderPipeline pipeline,
            List<GpuBufferSlice> vertexBuffers,
            GpuBuffer indexBuffer,
            IndexType indexType,
            int indexCount,
            int instanceCount,
            int firstIndex,
            int baseVertex,
            int firstInstance,
            Runnable vanillaFallback
    ) {
        Objects.requireNonNull(vanillaFallback, "vanillaFallback");
        if (tryDrawIndexed(
                pass, pipeline, vertexBuffers, indexBuffer, indexType,
                indexCount, instanceCount, firstIndex, baseVertex, firstInstance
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
