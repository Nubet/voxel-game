package com.norbertfila.world;

import java.util.BitSet;

public final class Chunk {
    public static final int SIZE = 16;
    public static final int BLOCK_BYTES = SIZE * SIZE * SIZE;
    private final LayerStorage data;
    // Zero metadata means a source for either fluid and no fluid for every other block.
    private byte[] waterData;
    private int flowingBlocks;
    private int waterBlocks;
    private BitSet plants;
    private ChunkSnapshot snapshot;
    private long revision;
    private long meshDependencyRevision;
    private byte[] tints;

    public void setTints(byte[] values) {
        if (values.length != SIZE * SIZE) throw new IllegalArgumentException("Invalid tint grid");
        for (byte value : values) if (value < 0 || value > 31) throw new IllegalArgumentException("Invalid tint index");
        tints = values.clone();
        snapshot = null;
        invalidateMesh();
    }

    public Chunk() {
        this(new LayerStorage());
    }

    public static Chunk fromBlocks(byte[] source) {
        Chunk chunk = new Chunk(LayerStorage.fromBlocks(source));
        for (int i = 0; i < source.length; i++) {
            if (BlockId.isFluid(Byte.toUnsignedInt(source[i]))) chunk.waterBlocks++;
            if (PlantRules.isPlant(source[i])) chunk.addPlant(i);
        }
        return chunk;
    }

    public static Chunk uniform(byte block) {
        Chunk chunk = new Chunk(LayerStorage.uniform(block));
        if (BlockId.isFluid(Byte.toUnsignedInt(block))) chunk.waterBlocks = BLOCK_BYTES;
        if (PlantRules.isPlant(block)) {
            chunk.plants = new BitSet(BLOCK_BYTES);
            chunk.plants.set(0, BLOCK_BYTES);
        }
        return chunk;
    }

    private Chunk(LayerStorage data) {
        this.data = data;
    }

    /** The block filling the whole chunk as an unsigned ID, or -1 when the chunk holds more than one block type. */
    public int uniformBlock() {
        return data.uniformBlock();
    }

    public boolean containsWater() {
        return waterBlocks > 0;
    }

    private void addPlant(int index) {
        if (plants == null) plants = new BitSet(BLOCK_BYTES);
        plants.set(index);
    }

    /** Next candidate for support validation, in the same Y/Z/X order as the block array. */
    int nextPlant(int from) {
        return plants == null ? -1 : plants.nextSetBit(from);
    }

    public byte get(int x, int y, int z) {
        checkLocalCoordinates(x, y, z);
        return data.get(x, y, z);
    }

    public void set(int x, int y, int z, byte value) {
        set(x, y, z, value, WaterState.defaultFor(value));
    }

    public byte waterState(int x, int y, int z) {
        checkLocalCoordinates(x, y, z);
        if (!BlockId.isFluid(Byte.toUnsignedInt(data.get(x, y, z)))) return WaterState.EMPTY;
        return waterData == null ? WaterState.SOURCE : waterData[index(x, y, z)];
    }

    public void set(int x, int y, int z, byte value, byte waterState) {
        WaterState.validate(value, waterState);
        checkLocalCoordinates(x, y, z);
        int index = index(x, y, z);
        byte previous = waterData == null ? 0 : waterData[index];
        byte next = BlockId.isFluid(Byte.toUnsignedInt(value)) ? waterState : 0;
        if (data.get(x, y, z) == value && previous == next) return;
        if (next != 0 && waterData == null) waterData = new byte[BLOCK_BYTES];
        byte old = data.get(x, y, z);
        waterBlocks += (BlockId.isFluid(Byte.toUnsignedInt(value)) ? 1 : 0)
                - (BlockId.isFluid(Byte.toUnsignedInt(old)) ? 1 : 0);
        data.set(x, y, z, value);
        if (PlantRules.isPlant(value)) addPlant(index);
        else if (plants != null && PlantRules.isPlant(old)) {
            plants.clear(index);
            if (plants.isEmpty()) plants = null;
        }
        if (waterData != null) {
            flowingBlocks += (next != 0 ? 1 : 0) - (previous != 0 ? 1 : 0);
            waterData[index] = next;
            if (flowingBlocks == 0) waterData = null;
        }
        revision++;
        invalidateMesh();
    }

    /** Returns a snapshot that shares its arrays with every other snapshot taken at the same content revision. */
    public ChunkSnapshot snapshot() {
        if (snapshot == null || snapshot.revision() != revision) {
            // Edits can leave layers holding one block type; compact them now, while the data is copied anyway.
            data.compactLayers();
            byte[] water = waterData == null ? null : waterData.clone();
            int uniform = data.uniformBlock();
            if (uniform >= 0) {
                snapshot = ChunkSnapshot.uniform((byte) uniform, water, revision, meshDependencyRevision);
            } else {
                byte[] blocks = new byte[BLOCK_BYTES];
                data.copyInto(blocks);
                snapshot = ChunkSnapshot.owning(blocks, water, revision, meshDependencyRevision, containsWater());
            }
        }
        snapshot = snapshot.withTints(tints);
        return snapshot.withMeshDependencyRevision(meshDependencyRevision);
    }

    /** True when a cached snapshot holds a block array; the world bounds how many chunks keep one. */
    boolean holdsSnapshotArrays() {
        return snapshot != null && snapshot.arrayBytes() > 0;
    }

    /** Drops the cached snapshot; the next {@link #snapshot()} rebuilds it. Published snapshots stay valid. */
    void releaseSnapshot() {
        snapshot = null;
    }

    public ChunkData.Kind storageKind() {
        return data.kind();
    }

    public long revision() {
        return revision;
    }

    public long meshDependencyRevision() {
        return meshDependencyRevision;
    }

    void invalidateMesh() {
        meshDependencyRevision++;
    }

    public long estimatedBytes() {
        return data.estimatedBytes()
                + (waterData == null ? 0 : waterData.length)
                + (tints == null ? 0 : tints.length)
                + (plants == null ? 0 : plants.size() / Byte.SIZE);
    }

    /** Bytes of block and water arrays held only by the cached meshing snapshot. */
    long snapshotBytes() {
        return snapshot == null ? 0 : snapshot.arrayBytes();
    }

    private static int index(int x, int y, int z) {
        return (y * SIZE + z) * SIZE + x;
    }

    private static void checkLocalCoordinates(int x, int y, int z) {
        checkLocalCoordinate(x, "x");
        checkLocalCoordinate(y, "y");
        checkLocalCoordinate(z, "z");
    }

    private static void checkLocalCoordinate(int coordinate, String axis) {
        if (coordinate < 0 || coordinate >= SIZE) {
            throw new IndexOutOfBoundsException(axis + " must be in [0, " + SIZE + "): " + coordinate);
        }
    }
}
