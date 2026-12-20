package com.norbertfila.world;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeSet;

public final class WorldEdit {
    private static final Comparator<ChunkPos> ORDER =
            Comparator.comparingInt(ChunkPos::x).thenComparingInt(ChunkPos::y).thenComparingInt(ChunkPos::z);

    private static final int[][] PLANT_NEIGHBORS = {{1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, -1, 0}};
    private static final int[][] HORIZONTAL = {{-1, 0}, {1, 0}, {0, -1}, {0, 1}};

    private final World world;
    private final int farTileSize;

    public WorldEdit(World world, int farTileSize) {
        this.world = Objects.requireNonNull(world);
        if (farTileSize < 1) throw new IllegalArgumentException("Far tile size must be positive");
        this.farTileSize = farTileSize;
    }

    public BlockChangeResult setBlock(BlockPos position, byte value) {
        return setBlock(position, value, WaterState.defaultFor(value));
    }

    public BlockChangeResult setBlock(BlockPos position, byte value, byte waterState) {
        Objects.requireNonNull(position);
        WaterState.validate(value, waterState);
        if (!WorldBounds.containsY(position.y()))
            return new BlockChangeResult(BlockChangeResult.Status.OUT_OF_BOUNDS, OptionalInt.empty(), List.of(), -1);
        ChunkPos chunk = Coordinates.worldToChunk(position);
        if (!world.hasChunk(chunk))
            return new BlockChangeResult(BlockChangeResult.Status.UNAVAILABLE, OptionalInt.empty(), List.of(), -1);
        OptionalInt previous = world.getBlock(position);
        if (previous.orElseThrow() == BlockId.toUnsignedInt(value)
                && world.getWaterState(position).orElseThrow() == waterState)
            return new BlockChangeResult(BlockChangeResult.Status.UNCHANGED, previous, List.of(), revision(position));
        world.setBlock(position, value, waterState, farTileSize);
        List<ChunkPos> dirty = affectedChunks(chunk, Coordinates.worldToLocal(position));
        if (value == BlockId.TALL_GRASS || value == BlockId.LARGE_FERN) {
            var upper = new BlockPos(position.x(), position.y() + 1, position.z());
            if (world.getBlock(upper).isPresent())
                dirty = merge(
                        dirty,
                        setBlock(upper, value == BlockId.TALL_GRASS ? BlockId.TALL_GRASS_TOP : BlockId.LARGE_FERN_TOP));
        }
        for (int[] d : PLANT_NEIGHBORS) {
            long x = (long) position.x() + d[0], y = (long) position.y() + d[1], z = (long) position.z() + d[2];
            if (x < Integer.MIN_VALUE
                    || x > Integer.MAX_VALUE
                    || y < Integer.MIN_VALUE
                    || y > Integer.MAX_VALUE
                    || z < Integer.MIN_VALUE
                    || z > Integer.MAX_VALUE) continue;
            var p = new BlockPos((int) x, (int) y, (int) z);
            var neighbor = world.getBlock(p);
            if (neighbor.isPresent()
                    && PlantRules.isPlant((byte) neighbor.getAsInt())
                    && PlantRules.unsupported(world, p)) dirty = merge(dirty, setBlock(p, BlockId.AIR));
        }
        for (ChunkPos dirtyPosition : dirty) {
            if (dirtyPosition.equals(chunk)) continue;
            Chunk neighbor = world.getChunk(dirtyPosition);
            if (neighbor != null) neighbor.invalidateMesh();
        }
        if (position.y() < Integer.MAX_VALUE) {
            BlockPos above = new BlockPos(position.x(), position.y() + 1, position.z());
            if (world.hasChunk(Coordinates.worldToChunk(above))
                    && PlantRules.isPlant((byte) world.getBlock(above).orElseThrow())
                    && PlantRules.unsupported(world, above)) dirty = merge(dirty, setBlock(above, BlockId.AIR));
            if (previous.orElseThrow() == BlockId.WATER && value != BlockId.WATER)
                for (int[] d : HORIZONTAL) {
                    long x = (long) position.x() + d[0], z = (long) position.z() + d[1];
                    if (x < Integer.MIN_VALUE
                            || x > Integer.MAX_VALUE
                            || z < Integer.MIN_VALUE
                            || z > Integer.MAX_VALUE) continue;
                    BlockPos reed = new BlockPos((int) x, position.y() + 1, (int) z);
                    if (world.getBlock(reed).orElse(BlockId.AIR) == BlockId.REED && PlantRules.unsupported(world, reed))
                        dirty = merge(dirty, setBlock(reed, BlockId.AIR));
                }
        }
        return new BlockChangeResult(BlockChangeResult.Status.CHANGED, previous, dirty, revision(position));
    }

    private static List<ChunkPos> affectedChunks(ChunkPos center, BlockPos local) {
        int x = boundary(local.x()), y = boundary(local.y()), z = boundary(local.z());
        if (x == 0 && y == 0 && z == 0) return List.of(center);

        // Visit the sections sharing this face, edge or corner in the same order as ORDER.
        List<ChunkPos> chunks = new ArrayList<>(8);
        for (int dx = Math.min(0, x); dx <= Math.max(0, x); dx++)
            for (int dy = Math.min(0, y); dy <= Math.max(0, y); dy++)
                for (int dz = Math.min(0, z); dz <= Math.max(0, z); dz++)
                    chunks.add(
                            dx == 0 && dy == 0 && dz == 0
                                    ? center
                                    : new ChunkPos(center.x() + dx, center.y() + dy, center.z() + dz));
        return chunks;
    }

    private static int boundary(int local) {
        if (local == 0) return -1;
        return local == Chunk.SIZE - 1 ? 1 : 0;
    }

    private static List<ChunkPos> merge(List<ChunkPos> dirty, BlockChangeResult plantChange) {
        if (dirty.containsAll(plantChange.dirtyChunks())) return dirty;
        var combined = new TreeSet<>(ORDER);
        combined.addAll(dirty);
        combined.addAll(plantChange.dirtyChunks());
        return List.copyOf(combined);
    }

    public List<ChunkPos> validatePlants(ChunkPos loaded) {
        if (!world.hasChunk(loaded)) return List.of();
        Set<ChunkPos> dirty = new LinkedHashSet<>();
        validatePlantsIn(loaded, 0, Chunk.SIZE, dirty);
        for (int[] d : HORIZONTAL) {
            long x = (long) loaded.x() + d[0], z = (long) loaded.z() + d[1];
            if (x < Integer.MIN_VALUE || x > Integer.MAX_VALUE || z < Integer.MIN_VALUE || z > Integer.MAX_VALUE)
                continue;
            var neighbor = new ChunkPos((int) x, loaded.y(), (int) z);
            validatePlantsIn(neighbor, 0, Chunk.SIZE, dirty);
            if (loaded.y() < Integer.MAX_VALUE) {
                var aboveNeighbor = new ChunkPos((int) x, loaded.y() + 1, (int) z);
                validatePlantsIn(aboveNeighbor, 0, 1, dirty);
            }
        }
        if (loaded.y() < Integer.MAX_VALUE) {
            ChunkPos above = new ChunkPos(loaded.x(), loaded.y() + 1, loaded.z());
            validatePlantsIn(above, 0, 1, dirty);
        }
        if (loaded.y() > Integer.MIN_VALUE) {
            var below = new ChunkPos(loaded.x(), loaded.y() - 1, loaded.z());
            validatePlantsIn(below, Chunk.SIZE - 1, Chunk.SIZE, dirty);
        }
        return List.copyOf(dirty);
    }

    private void validatePlantsIn(ChunkPos chunkPos, int minY, int maxY, Set<ChunkPos> dirty) {
        Chunk chunk = world.getChunk(chunkPos);
        if (chunk == null) return;
        int end = maxY * LayerStorage.LAYER_BLOCKS;
        for (int i = chunk.nextPlant(minY * LayerStorage.LAYER_BLOCKS); i >= 0 && i < end; i = chunk.nextPlant(i + 1)) {
            var local = new BlockPos(i % Chunk.SIZE, i / LayerStorage.LAYER_BLOCKS, i / Chunk.SIZE % Chunk.SIZE);
            var position = Coordinates.chunkLocalToWorld(chunkPos, local);
            if (PlantRules.unsupported(world, position))
                dirty.addAll(setBlock(position, BlockId.AIR).dirtyChunks());
        }
    }

    private long revision(BlockPos position) {
        Chunk chunk = world.getChunk(Coordinates.worldToChunk(position));
        return chunk == null ? -1 : chunk.revision();
    }
}
