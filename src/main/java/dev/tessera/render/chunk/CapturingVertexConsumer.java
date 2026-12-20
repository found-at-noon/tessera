package dev.tessera.render.chunk;

import dev.tessera.render.vertex.MeshBuffer;
import net.minecraft.client.render.VertexConsumer;

/**
 * Translates the vanilla block-model pipeline's 44-byte vertex stream into
 * Tessera's 16-byte layout on the fly.
 *
 * Vanilla finalises a vertex when the next {@code vertex(...)} call arrives (or when
 * the buffer is ended), so we keep one vertex pending and flush it on the next
 * position or at the end of a block.
 *
 * <p>Vanilla's block renderer and fluid renderer both emit section-local coordinates
 * (0..16) into this consumer, the same coordinates vanilla stores in its own chunk
 * buffers. The shader adds the section origin (relative to the camera) as a uniform,
 * so positions are stored unchanged here.
 */
public final class CapturingVertexConsumer implements VertexConsumer {
    private final MeshBuffer out;

    private float x, y, z, u, v;
    private int r = 255, g = 255, b = 255, a = 255;
    private int blockLight, skyLight;
    private float nx, ny, nz;
    private boolean pending;

    public CapturingVertexConsumer(MeshBuffer out) {
        this.out = out;
    }

//? if >=1.21 {
    @Override
    public VertexConsumer vertex(float x, float y, float z) {
        flush();
        // Section-local coordinates: do not subtract the section's world origin.
        this.x = x;
        this.y = y;
        this.z = z;
        pending = true;
        return this;
    }
//?} else {
    /*@Override
    public VertexConsumer vertex(double x, double y, double z) {
        flush();
        // Section-local coordinates: do not subtract the section's world origin.
        // (BlockModelRenderer uses a matrix translated by the local x/y/z, and
        // FluidRenderer uses pos & 15, so x/y/z are already 0..16.)
        this.x = (float) x;
        this.y = (float) y;
        this.z = (float) z;
        pending = true;
        return this;
    }

    @Override
    public void fixedColor(int red, int green, int blue, int alpha) {
        // not used by terrain meshing
    }

    @Override
    public void unfixColor() {
        // not used by terrain meshing
    }

    @Override
    public void next() {
        flush();
    }
    *///?}

    @Override
    public VertexConsumer color(int red, int green, int blue, int alpha) {
        this.r = red;
        this.g = green;
        this.b = blue;
        this.a = alpha;
        return this;
    }

    @Override
    public VertexConsumer texture(float u, float v) {
        this.u = u;
        this.v = v;
        return this;
    }

    @Override
    public VertexConsumer overlay(int u, int v) {
        // no overlay in terrain
        return this;
    }

    @Override
    public VertexConsumer light(int u, int v) {
        // u = block lightmap coordinate, v = sky lightmap coordinate, both 0..240
        this.blockLight = u >> 4;
        this.skyLight = v >> 4;
        return this;
    }

    @Override
    public VertexConsumer normal(float x, float y, float z) {
        this.nx = x;
        this.ny = y;
        this.nz = z;
        return this;
    }

    /** Finalises the pending vertex, if any. */
    public void flush() {
        if (!pending) {
            return;
        }
        pending = false;

        // Vanilla's block renderer has already folded ambient occlusion, tint, directional
        // face shading and brightness into the colour it passes here, so store it as-is.
        out.vertex(x, y, z, u, v, blockLight, skyLight, r, g, b, a);
    }

    public void resetState() {
        pending = false;
        r = g = b = a = 255;
        blockLight = skyLight = 0;
        nx = ny = nz = 0;
    }
}
