package com.norbertfila.lod;

import com.norbertfila.generation.TerrainSource;
import com.norbertfila.generation.TerrainSummary;
import com.norbertfila.world.BlockId;
import com.norbertfila.world.BlockRegistry;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Objects;

/**
 * Builds far tiles from per-column terrain summaries and an edit snapshot, without generating any chunk. Safe to call
 * from worker threads: the source is thread-safe and the edits are immutable.
 *
 * <p>The source selects a column per cell so narrow landmarks survive coarse sampling. Edits on that column apply
 * directly; edits elsewhere can only raise the cell so buildings stay visible from afar.
 */
public final class FarTerrainGenerator {
    private static final BlockRegistry BLOCKS = BlockRegistry.DEFAULT;
    private static final int EDITED_TILES = 8;

    private record SampleKey(int tileX, int tileZ, int step) {}

    private record Samples(TerrainSource.SurfaceSample[] columns, byte[] tints, int[] border) {}

    private final TerrainSource source;
    private final LinkedHashMap<SampleKey, Samples> recent = new LinkedHashMap<>(EDITED_TILES, .75f, true);

    public FarTerrainGenerator(TerrainSource source) {
        this.source = Objects.requireNonNull(source);
    }

    public FarTerrainTile generate(int tileX, int tileZ, int sampleStep, AreaEdits edits) {
        if (!FarTerrainTile.validStep(sampleStep))
            throw new IllegalArgumentException("Sample step must divide the tile size");
        int originX = Math.multiplyExact(tileX, FarTerrainTile.SIZE);
        int originZ = Math.multiplyExact(tileZ, FarTerrainTile.SIZE);
        if (!edits.covers(originX, originZ, FarTerrainTile.SIZE))
            throw new IllegalArgumentException("Edits do not cover the tile");
        int cells = FarTerrainTile.SIZE / sampleStep;
        int[] heights = new int[cells * cells];
        byte[] materials = new byte[heights.length];
        byte[] wallMaterials = new byte[heights.length];
        var wallColumns = new FarTerrainTile.WallColumn[heights.length];
        int[] waterTops = new int[heights.length];
        SampleKey key = edits.revision() == 0 ? null : new SampleKey(tileX, tileZ, sampleStep);
        Samples cached = key == null ? null : lookup(key);
        var columns = key != null && cached == null ? new TerrainSource.SurfaceSample[heights.length] : null;
        byte[] tints =
                cached == null ? new byte[heights.length] : cached.tints().clone();
        Arrays.fill(waterTops, FarTerrainTile.NO_WATER);
        for (int cellZ = 0; cellZ < cells; cellZ++)
            for (int cellX = 0; cellX < cells; cellX++) {
                if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
                int index = cellZ * cells + cellX;
                TerrainSource.SurfaceSample sample;
                if (cached == null) {
                    sample = source.sampleArea(originX + cellX * sampleStep, originZ + cellZ * sampleStep, sampleStep);
                    tints[index] = (byte) source.tintIndex(sample.x(), sample.z());
                    if (columns != null) columns[index] = sample;
                } else {
                    sample = cached.columns()[index];
                }
                int x = sample.x(), z = sample.z();
                TerrainSummary terrain = sample.terrain();
                int column = edits.find(x, z);
                long surface = surface(terrain, edits, column);
                heights[index] = (int) (surface >> 8);
                materials[index] = (byte) surface;
                wallMaterials[index] =
                        materials[index] == BlockId.SNOW_LAYER ? terrain.surfaceMaterial() : materials[index];
                if (terrain.badlands() != null || terrain.shape() != null || sample.detailedWalls())
                    wallColumns[index] = new FarTerrainTile.WallColumn(terrain, edits, column);
                waterTops[index] = waterTop(terrain, edits, column, heights[index]);
            }
        if (columns != null) remember(key, new Samples(columns, tints.clone(), null));
        for (int column = 0; column < edits.columnCount(); column++) {
            int localX = edits.columnX(column) - originX, localZ = edits.columnZ(column) - originZ;
            int index = localZ / sampleStep * cells + localX / sampleStep;
            for (int change = 0; change < edits.changeCount(column); change++) {
                byte block = edits.changeBlock(column, change);
                if (!BLOCKS.isCollidable(block)) continue;
                int y = edits.changeY(column, change);
                if (y > heights[index]) {
                    heights[index] = y;
                    materials[index] = block;
                    wallMaterials[index] = block == BlockId.SNOW_LAYER ? BlockId.DIRT : block;
                    if (wallColumns[index] != null)
                        wallColumns[index] = new FarTerrainTile.WallColumn(wallColumns[index].terrain(), edits, column);
                    if (waterTops[index] <= y) waterTops[index] = FarTerrainTile.NO_WATER;
                }
                break;
            }
        }
        return new FarTerrainTile(
                tileX,
                tileZ,
                sampleStep,
                edits.revision(),
                heights,
                materials,
                waterTops,
                tints,
                wallMaterials,
                wallColumns,
                FarCanopyMesher.mesh(source, originX, originZ, sampleStep, edits));
    }

    // Only keep generated data for recently edited tiles. Build outside the lock so cancellation
    // can't expose a partial grid or interrupt another worker rebuilding the same tile.
    private Samples lookup(SampleKey key) {
        synchronized (recent) {
            return recent.get(key);
        }
    }

    private void remember(SampleKey key, Samples samples) {
        synchronized (recent) {
            recent.put(key, samples);
            if (recent.size() > EDITED_TILES) recent.pollFirstEntry();
        }
    }

    /**
     * Generated heights of the cells just outside a tile in the layout {@link FarTileMesher#mesh} expects. Edits are
     * left out; a neighbor tile draws its own edited walls, and the edge skirt hides small disagreements.
     */
    public int[] border(int tileX, int tileZ, int sampleStep) {
        if (!FarTerrainTile.validStep(sampleStep))
            throw new IllegalArgumentException("Sample step must divide the tile size");
        int cells = FarTerrainTile.SIZE / sampleStep;
        int originX = Math.multiplyExact(tileX, FarTerrainTile.SIZE);
        int originZ = Math.multiplyExact(tileZ, FarTerrainTile.SIZE);
        SampleKey key = new SampleKey(tileX, tileZ, sampleStep);
        Samples cached = lookup(key);
        if (cached != null && cached.border() != null) return cached.border().clone();

        int[] border = new int[4 * cells];
        for (int cell = 0; cell < cells; cell++) {
            if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
            int along = cell * sampleStep;
            border[cell] = source.sampleArea(originX - sampleStep, originZ + along, sampleStep)
                    .terrain()
                    .surfaceHeight();
            border[cells + cell] = source.sampleArea(originX + FarTerrainTile.SIZE, originZ + along, sampleStep)
                    .terrain()
                    .surfaceHeight();
            border[2 * cells + cell] = source.sampleArea(originX + along, originZ - sampleStep, sampleStep)
                    .terrain()
                    .surfaceHeight();
            border[3 * cells + cell] = source.sampleArea(originX + along, originZ + FarTerrainTile.SIZE, sampleStep)
                    .terrain()
                    .surfaceHeight();
        }
        if (cached != null) {
            synchronized (recent) {
                recent.replace(key, new Samples(cached.columns(), cached.tints(), border.clone()));
            }
        }
        return border;
    }

    /**
     * Highest solid block of a column with its edits applied, packed as {@code height << 8 | material}. Walks down
     * from the highest change, jumping over generated air so a tower or a deep shaft costs one step per change.
     */
    private static long surface(TerrainSummary terrain, AreaEdits edits, int column) {
        int changes = column < 0 ? 0 : edits.changeCount(column);
        int surface = terrain.surfaceHeight() + (terrain.snowCover() ? 1 : 0);
        if (terrain.frozenWater()) surface = Math.max(surface, terrain.waterLevel());
        long y = changes > 0 ? Math.max(surface, edits.changeY(column, 0)) : surface;
        int change = 0;
        while (true) {
            while (change < changes && edits.changeY(column, change) > y) change++;
            byte block;
            if (change < changes && edits.changeY(column, change) == y) {
                block = edits.changeBlock(column, change);
            } else {
                block = terrain.materialAt((int) y);
                if (!BLOCKS.isCollidable(block)) {
                    if (terrain.shape() != null && y >= terrain.shape().minY() && y <= terrain.surfaceHeight()) {
                        y--;
                        continue;
                    }
                    // Generated columns are air or water above the surface and air below bedrock.
                    long next = change < changes ? edits.changeY(column, change) : Long.MIN_VALUE;
                    if (y > terrain.surfaceHeight()) next = Math.max(next, terrain.surfaceHeight());
                    if (next == Long.MIN_VALUE) return (long) FarTerrainTile.NO_SURFACE << 8;
                    y = next;
                    continue;
                }
            }
            if (BLOCKS.isCollidable(block)) return y << 8 | Byte.toUnsignedLong(block);
            y--;
        }
    }

    /** Highest water block above {@code floor}, the column's surface, or {@link FarTerrainTile#NO_WATER}. */
    private static int waterTop(TerrainSummary terrain, AreaEdits edits, int column, int floor) {
        int changes = column < 0 ? 0 : edits.changeCount(column);
        int waterLevel = terrain.waterLevel();
        long y = Math.max(changes > 0 ? edits.changeY(column, 0) : Long.MIN_VALUE, waterLevel);
        int change = 0;
        while (y > floor) {
            while (change < changes && edits.changeY(column, change) > y) change++;
            byte block = change < changes && edits.changeY(column, change) == y
                    ? edits.changeBlock(column, change)
                    : terrain.materialAt((int) y);
            if (block == BlockId.WATER) return (int) y;
            if (change < changes && edits.changeY(column, change) == y) {
                y--;
                continue;
            }
            long next = change < changes ? edits.changeY(column, change) : Long.MIN_VALUE;
            if (y > waterLevel) next = Math.max(next, waterLevel);
            y = next;
        }
        return FarTerrainTile.NO_WATER;
    }
}
