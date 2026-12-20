package com.norbertfila.world;

import java.util.Arrays;

public final class LayerStorage {
    public static final int LAYER_BLOCKS = Chunk.SIZE * Chunk.SIZE;
    private static final ChunkData EMPTY = ChunkData.empty(LAYER_BLOCKS);
    // A uniform section shares one immutable layer until the first edit.
    private ChunkData fill;
    private ChunkData[] layers;

    public LayerStorage() {
        this(BlockId.AIR);
    }

    private LayerStorage(byte value) {
        fill = value == BlockId.AIR ? EMPTY : new ChunkData.Uniform(value, LAYER_BLOCKS);
    }

    private LayerStorage(ChunkData[] layers) {
        this.layers = layers;
    }

    public static LayerStorage uniform(byte value) {
        return new LayerStorage(value);
    }

    public static LayerStorage fromBlocks(byte[] source) {
        if (source.length != Chunk.BLOCK_BYTES)
            throw new IllegalArgumentException("Invalid chunk data size: " + source.length);
        var layers = new ChunkData[Chunk.SIZE];
        for (int y = 0; y < Chunk.SIZE; y++) {
            layers[y] = ChunkData.fromBlocks(source, y * LAYER_BLOCKS, LAYER_BLOCKS);
        }
        return new LayerStorage(layers);
    }

    public byte get(int x, int y, int z) {
        checkHorizontalCoordinate(x, "x");
        checkHorizontalCoordinate(z, "z");
        return layer(y).get(z * Chunk.SIZE + x);
    }

    public void set(int x, int y, int z, byte value) {
        checkHorizontalCoordinate(x, "x");
        checkHorizontalCoordinate(z, "z");
        int index = z * Chunk.SIZE + x;
        ChunkData layer = layer(y);
        if (layer.get(index) == value) return;
        ChunkData updated = layer.set(index, value);
        if (layers == null) {
            layers = new ChunkData[Chunk.SIZE];
            Arrays.fill(layers, fill);
            fill = null;
        }
        layers[y] = updated;
    }

    /** Replaces dense layers that now hold a single block type by their compact form. */
    public void compactLayers() {
        if (layers == null) return;
        for (int y = 0; y < Chunk.SIZE; y++) {
            ChunkData layer = layers[y];
            if (layer.kind() != ChunkData.Kind.DENSE) continue;
            byte first = layer.get(0);
            boolean uniform = true;
            for (int index = 1; index < LAYER_BLOCKS && uniform; index++) uniform = layer.get(index) == first;
            if (uniform) layers[y] = first == BlockId.AIR ? EMPTY : new ChunkData.Uniform(first, LAYER_BLOCKS);
        }
    }

    public void copyInto(byte[] target) {
        if (target.length != Chunk.BLOCK_BYTES) throw new IllegalArgumentException("Invalid target size");
        if (layers == null) {
            Arrays.fill(target, fill.get(0));
            return;
        }
        for (int y = 0; y < Chunk.SIZE; y++) layers[y].copyInto(target, y * LAYER_BLOCKS);
    }

    public byte[] toBlocks() {
        byte[] blocks = new byte[Chunk.BLOCK_BYTES];
        copyInto(blocks);
        return blocks;
    }

    public long estimatedBytes() {
        if (layers == null) return Chunk.SIZE * fill.estimatedBytes();
        long bytes = 0;
        for (ChunkData layer : layers) bytes += layer.estimatedBytes();
        return bytes;
    }

    /** The single block filling every layer, or -1 when the layers differ. */
    public int uniformBlock() {
        if (layers == null) return Byte.toUnsignedInt(fill.get(0));
        ChunkData first = layers[0];
        if (first.kind() == ChunkData.Kind.DENSE) return -1;
        byte value = first.get(0);
        for (int y = 1; y < Chunk.SIZE; y++)
            if (layers[y].kind() == ChunkData.Kind.DENSE || layers[y].get(0) != value) return -1;
        return Byte.toUnsignedInt(value);
    }

    public ChunkData.Kind kind() {
        int block = uniformBlock();
        if (block < 0) return ChunkData.Kind.DENSE;
        return block == BlockId.AIR ? ChunkData.Kind.EMPTY : ChunkData.Kind.UNIFORM;
    }

    private ChunkData layer(int y) {
        if (y < 0 || y >= Chunk.SIZE) throw new IndexOutOfBoundsException("y must be in [0, " + Chunk.SIZE + "): " + y);
        return layers == null ? fill : layers[y];
    }

    private static void checkHorizontalCoordinate(int coordinate, String axis) {
        if (coordinate < 0 || coordinate >= Chunk.SIZE) {
            throw new IndexOutOfBoundsException(axis + " must be in [0, " + Chunk.SIZE + "): " + coordinate);
        }
    }
}
