package com.helium.rentities.gpu;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.IndexType;

import java.util.Objects;

/**
 * Backend-neutral indexed instanced draw primitive for Rentities.
 *
 * Minecraft 26.2 exposes a single per-vertex buffer binding through its public
 * VertexFormat API. Rentities instance records therefore travel as a uniform
 * texel buffer and are fetched in the vertex shader with gl_InstanceID /
 * gl_InstanceIndex. The mesh remains the ordinary vertex + index stream.
 *
 * The supplied RenderPipeline must declare {@code instanceUniformName} as a
 * TEXEL_BUFFER uniform using RGBA32_FLOAT. The matching shader must use a
 * samplerBuffer and index it with gl_InstanceID. This works with Minecraft's
 * OpenGL and Vulkan RenderPass implementations.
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
     * Records one ordinary indexed draw through the active Minecraft GPU backend.
     * This is used by the first Rentities entity-submission slice while the mesh
     * is still baked at the current animated pose on the CPU.
     */
    public boolean tryDrawIndexed(
            RenderPass pass,
            RenderPipeline pipeline,
            GpuBuffer vertexBuffer,
            GpuBuffer indexBuffer,
            IndexType indexType,
            int indexCount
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

            if (vertexBuffer.isClosed() || indexBuffer.isClosed()) {
                throw new IllegalStateException("Rentities draw references a closed GPU buffer");
            }
            if (indexCount <= 0) {
                throw new IllegalArgumentException("Rentities indexed draw must contain indices");
            }

            pass.setPipeline(pipeline);
            pass.setVertexBuffer(0, vertexBuffer.slice());
            pass.setIndexBuffer(indexBuffer, indexType);
            pass.drawIndexed(indexCount, 1, 0, 0, 0);
            return true;
        } catch (RuntimeException failure) {
            disable(failure);
            return false;
        }
    }

    /**
     * Records one indexed draw for {@code instanceCount} entities. Instance
     * buffer records are expected to start at index zero for this draw.
     *
     * @return true if the draw was recorded; false if the helper is unavailable
     *         or a runtime API call failed
     */
    public boolean tryDrawInstanced(
            RenderPass pass,
            RenderPipeline pipeline,
            GpuBuffer vertexBuffer,
            GpuBuffer indexBuffer,
            IndexType indexType,
            GpuBuffer instanceData,
            String instanceUniformName,
            int indexCount,
            int instanceCount,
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
            Objects.requireNonNull(instanceData, "instanceData");
            Objects.requireNonNull(instanceUniformName, "instanceUniformName");

            if ((instanceData.usage() & GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER) == 0) {
                throw new IllegalArgumentException("Rentities instance data must use USAGE_UNIFORM_TEXEL_BUFFER");
            }
            if (instanceData.isClosed() || vertexBuffer.isClosed() || indexBuffer.isClosed()) {
                throw new IllegalStateException("Rentities draw references a closed GPU buffer");
            }
            if (indexCount <= 0 || instanceCount <= 0 || firstIndex < 0) {
                throw new IllegalArgumentException("Invalid Rentities indexed draw parameters");
            }

            pass.setPipeline(pipeline);
            pass.setVertexBuffer(0, vertexBuffer.slice());
            pass.setIndexBuffer(indexBuffer, indexType);
            pass.setUniform(instanceUniformName, instanceData);
            pass.drawIndexed(indexCount, instanceCount, firstIndex, baseVertex, 0);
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
    public boolean tryDrawInstancedOrFallback(
            RenderPass pass,
            RenderPipeline pipeline,
            GpuBuffer vertexBuffer,
            GpuBuffer indexBuffer,
            IndexType indexType,
            GpuBuffer instanceData,
            String instanceUniformName,
            int indexCount,
            int instanceCount,
            int firstIndex,
            int baseVertex,
            Runnable vanillaFallback
    ) {
        Objects.requireNonNull(vanillaFallback, "vanillaFallback");
        if (tryDrawInstanced(
                pass, pipeline, vertexBuffer, indexBuffer, indexType, instanceData,
                instanceUniformName, indexCount, instanceCount, firstIndex, baseVertex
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
