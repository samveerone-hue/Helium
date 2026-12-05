package com.helium.rentities.gpu;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.RenderSystem;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Objects;

/**
 * Host-updated instance records exposed to shaders as an RGBA32_FLOAT texel
 * buffer. Each instance occupies a fixed number of vec4 texels.
 *
 * Use one buffer per draw batch. Shader code addresses records using
 * gl_InstanceID / gl_InstanceIndex, so the first record in each batch is zero.
 * For higher-throughput frame streaming, callers should own multiple instances
 * of this class and rotate them only after their associated GPU submissions
 * have completed.
 */
public final class RentitiesInstanceBuffer implements AutoCloseable {
    public static final int FLOATS_PER_TEXEL = 4;
    public static final int BYTES_PER_FLOAT = Float.BYTES;
    public static final int BYTES_PER_TEXEL = FLOATS_PER_TEXEL * BYTES_PER_FLOAT;

    private final int floatsPerInstance;
    private final int maxInstances;
    private final int capacityFloats;
    private final GpuBuffer buffer;
    private int uploadedInstances;
    private boolean closed;

    public RentitiesInstanceBuffer(String label, int maxInstances, int floatsPerInstance) {
        Objects.requireNonNull(label, "label");
        if (maxInstances <= 0) {
            throw new IllegalArgumentException("maxInstances must be greater than zero");
        }
        if (floatsPerInstance <= 0 || floatsPerInstance % FLOATS_PER_TEXEL != 0) {
            throw new IllegalArgumentException("floatsPerInstance must be a positive multiple of four");
        }

        this.maxInstances = maxInstances;
        this.floatsPerInstance = floatsPerInstance;
        this.capacityFloats = Math.multiplyExact(maxInstances, floatsPerInstance);
        long bytes = Math.multiplyExact((long) capacityFloats, BYTES_PER_FLOAT);
        this.buffer = RenderSystem.getDevice().createBuffer(
                () -> label,
                GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER,
                bytes
        );
    }

    public int floatsPerInstance() {
        return floatsPerInstance;
    }

    public int maxInstances() {
        return maxInstances;
    }

    public int uploadedInstances() {
        return uploadedInstances;
    }

    public GpuBuffer buffer() {
        ensureOpen();
        return buffer;
    }

    /**
     * Uploads a contiguous batch of packed records. Values are stored as
     * native-order floats; bit-packed integer fields should use
     * Float.intBitsToFloat so the shader can recover the original bits.
     */
    public void upload(float[] records, int floatCount) {
        Objects.requireNonNull(records, "records");
        ensureOpen();
        if (floatCount < 0 || floatCount > records.length || floatCount > capacityFloats) {
            throw new IllegalArgumentException("floatCount is outside the source or GPU buffer capacity");
        }
        if (floatCount % floatsPerInstance != 0) {
            throw new IllegalArgumentException("floatCount must contain whole instance records");
        }

        CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
        try (GpuBuffer.MappedView mapped = encoder.mapBuffer(buffer, false, true)) {
            ByteBuffer bytes = mapped.data().order(ByteOrder.nativeOrder());
            FloatBuffer floats = bytes.asFloatBuffer();
            floats.put(records, 0, floatCount);
        }
        uploadedInstances = floatCount / floatsPerInstance;
    }

    public void clearCount() {
        ensureOpen();
        uploadedInstances = 0;
    }

    private void ensureOpen() {
        if (closed || buffer.isClosed()) {
            throw new IllegalStateException("Rentities instance buffer is closed");
        }
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            uploadedInstances = 0;
            buffer.close();
        }
    }
}
