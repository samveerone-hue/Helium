package com.helium.rentities.gpu;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.RenderSystem;

import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * Fixed-capacity GPU buffer owned by Rentities.
 *
 * All allocation and upload work goes through Minecraft's public Blaze3D GPU API.
 * That API selects the active OpenGL or Vulkan implementation; this class never
 * creates a second device or touches backend-specific handles.
 *
 * Buffers are deliberately fixed-capacity. Growing or replacing a buffer while
 * submitted frames still reference it is unsafe, so the caller must recreate it
 * at a frame boundary after its own in-flight-use tracking says it is safe.
 */
public final class RentitiesGpuBuffer implements AutoCloseable {
    private final String label;
    private final int usage;
    private final long capacity;
    private GpuBuffer buffer;

    public RentitiesGpuBuffer(String label, int usage, long capacity) {
        this.label = Objects.requireNonNull(label, "label");
        if (capacity <= 0L) {
            throw new IllegalArgumentException("capacity must be greater than zero");
        }

        this.usage = usage | GpuBuffer.USAGE_COPY_DST;
        this.capacity = capacity;
        this.buffer = RenderSystem.getDevice().createBuffer(
                () -> this.label,
                this.usage,
                capacity
        );
    }

    public long capacity() {
        return capacity;
    }

    public int usage() {
        return usage;
    }

    public boolean isClosed() {
        return buffer == null || buffer.isClosed();
    }

    public GpuBuffer buffer() {
        GpuBuffer current = buffer;
        if (current == null || current.isClosed()) {
            throw new IllegalStateException("Rentities GPU buffer is closed: " + label);
        }
        return current;
    }

    public GpuBufferSlice slice() {
        return buffer().slice();
    }

    public GpuBufferSlice slice(long offset, long length) {
        checkRange(offset, length);
        return buffer().slice(offset, length);
    }

    /**
     * Records an upload into an existing command encoder. The caller can upload
     * several buffers and submit the encoder once.
     */
    public void write(CommandEncoder encoder, long offset, ByteBuffer source) {
        Objects.requireNonNull(encoder, "encoder");
        Objects.requireNonNull(source, "source");
        ByteBuffer data = source.slice();
        if (!data.hasRemaining()) {
            return;
        }

        checkRange(offset, data.remaining());
        encoder.writeToBuffer(buffer().slice(offset, data.remaining()), data);
    }

    /** Convenience upload for standalone updates. */
    public void upload(ByteBuffer source) {
        Objects.requireNonNull(source, "source");
        ByteBuffer data = source.slice();
        if (!data.hasRemaining()) {
            return;
        }

        checkRange(0L, data.remaining());
        CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
        write(encoder, 0L, data);
        encoder.submit();
    }

    private void checkRange(long offset, long length) {
        if (offset < 0L || length < 0L || offset > capacity || length > capacity - offset) {
            throw new IndexOutOfBoundsException(
                    "GPU buffer range [" + offset + ", " + (offset + length)
                            + ") exceeds capacity " + capacity + " for " + label
            );
        }
    }

    @Override
    public void close() {
        GpuBuffer current = buffer;
        buffer = null;
        if (current != null && !current.isClosed()) {
            current.close();
        }
    }
}
