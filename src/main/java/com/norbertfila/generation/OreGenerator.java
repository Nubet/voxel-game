package com.norbertfila.generation;

import static com.norbertfila.generation.GenerationHash.hash;
import static com.norbertfila.generation.OreDefinition.HeightDistribution.*;

import com.norbertfila.world.BlockId;
import com.norbertfila.world.Chunk;
import com.norbertfila.world.ChunkPos;
import java.util.BitSet;
import java.util.List;
import java.util.Objects;
import java.util.Random;

final class OreGenerator {
    static final List<OreDefinition> DEFAULT_ORES = List.of(
            new OreDefinition(BlockId.COAL_ORE, -64, 63, 20, 17, UNIFORM, 0xA24BAED4963EE407L),
            new OreDefinition(BlockId.IRON_ORE, -64, -1, 20, 9, UNIFORM, 0x9FB21C651E98DF25L),
            new OreDefinition(BlockId.GOLD_ORE, -64, -33, 2, 9, UNIFORM, 0xC13FA9A902A6328FL),
            new OreDefinition(BlockId.DIAMOND_ORE, -64, -49, 1, 8, UNIFORM, 0x91E10DA5C79E7B1DL),
            new OreDefinition(BlockId.LAPIS_ORE, -64, -34, 1, 7, TRIANGULAR, 0xD1B54A32D192ED03L));
    private static final int NEIGHBORS = 9;
    // At most nine bit sets spanning the world's height. Workers only publish compact, sorted positions.
    private static final ThreadLocal<BitSet[]> SCRATCH = ThreadLocal.withInitial(() -> {
        var sets = new BitSet[NEIGHBORS];
        for (int i = 0; i < NEIGHBORS; i++) sets[i] = new BitSet();
        return sets;
    });

    private final GenerationCache<int[][]> deposits = new GenerationCache<>(512);
    private final GenerationCache<int[][]> columns = new GenerationCache<>(256);
    private final long seed;
    private final List<OreDefinition> ores;

    OreGenerator(long seed) {
        this(seed, DEFAULT_ORES);
    }

    OreGenerator(long seed, List<OreDefinition> ores) {
        this.seed = seed;
        this.ores = List.copyOf(ores);
    }

    boolean mayGenerate(int originY) {
        for (var ore : ores) if ((long) originY + Chunk.SIZE > ore.minY() && originY <= ore.maxY()) return true;
        return false;
    }

    boolean generate(ChunkPos position, byte[] blocks) {
        Objects.requireNonNull(position);
        if (blocks.length != ChunkData.BLOCK_COUNT) throw new IllegalArgumentException("Invalid ore buffer");
        Math.multiplyExact(position.x(), Chunk.SIZE);
        int oy = Math.multiplyExact(position.y(), Chunk.SIZE);
        Math.multiplyExact(position.z(), Chunk.SIZE);
        if (!mayGenerate(oy)) return false;

        int[][] column = columns.get(position.x(), position.z(), () -> column(position.x(), position.z()));
        // Keep the original material then source order. The first vein to reach stone wins.
        boolean changed = false;
        for (int type = 0; type < ores.size(); type++) {
            var ore = ores.get(type);
            if ((long) oy + Chunk.SIZE <= ore.minY() || oy > ore.maxY()) continue;
            int offset = (oy - ore.minY()) * Chunk.SIZE * Chunk.SIZE;
            for (int i = 0; i < NEIGHBORS; i++) {
                int[] positions = column[type * NEIGHBORS + i];
                if (positions == null) continue;
                for (int voxel : positions) {
                    int index = voxel - offset;
                    if (index >= blocks.length) break;
                    if (index >= 0 && blocks[index] == BlockId.STONE) {
                        blocks[index] = ore.block();
                        changed = true;
                    }
                }
            }
        }
        return changed;
    }

    /** Gather only the arrays that reach this column and share them between its vertical sections. */
    private int[][] column(int x, int z) {
        int[][] result = new int[ores.size() * NEIGHBORS][];
        for (int i = 0; i < NEIGHBORS; i++) {
            int cx = x + i % 3 - 1, cz = z + i / 3 - 1;
            int[][] source = deposits.get(cx, cz, () -> plan(cx, cz));
            // In the source column's frame the target is in the opposite direction.
            int target = NEIGHBORS - 1 - i;
            for (int base = 0; base < result.length; base += NEIGHBORS) result[base + i] = source[base + target];
        }
        return result;
    }

    /** Generate each source column once, including veins crossing its horizontal or vertical boundaries. */
    private int[][] plan(int cx, int cz) {
        long ox = (long) cx * Chunk.SIZE, oz = (long) cz * Chunk.SIZE;
        var positions = new int[ores.size() * NEIGHBORS][];
        var sets = SCRATCH.get();
        for (int type = 0; type < ores.size(); type++) {
            var ore = ores.get(type);
            for (var set : sets) set.clear();
            var random = new Random(hash(seed ^ ore.salt(), cx, cz));
            for (int attempt = 0; attempt < ore.attempts(); attempt++) {
                double x = ox + random.nextInt(Chunk.SIZE) + .5;
                double y = ore.height(random) + .5;
                double z = oz + random.nextInt(Chunk.SIZE) + .5;
                double angle = random.nextDouble() * Math.PI;
                double dx = Math.sin(angle) * ore.size() / 8;
                double dz = Math.cos(angle) * ore.size() / 8;
                double startY = y + random.nextInt(3) - 1;
                double endY = y + random.nextInt(3) - 1;
                for (int step = 0; step < ore.size(); step++) {
                    double t = (step + .5) / ore.size();
                    double radius = .75 + Math.sin(Math.PI * t) * random.nextDouble() * ore.size() / 16;
                    sphere(
                            sets,
                            ore,
                            ox,
                            oz,
                            x + dx * (2 * t - 1),
                            startY + (endY - startY) * t,
                            z + dz * (2 * t - 1),
                            radius);
                }
            }
            for (int i = 0; i < NEIGHBORS; i++) {
                BitSet set = sets[i];
                if (set.isEmpty()) continue;
                int[] cells = new int[set.cardinality()];
                int n = 0;
                for (int bit = set.nextSetBit(0); bit >= 0; bit = set.nextSetBit(bit + 1)) cells[n++] = bit;
                positions[type * NEIGHBORS + i] = cells;
            }
        }
        return positions;
    }

    private static void sphere(
            BitSet[] sets, OreDefinition ore, long ox, long oz, double cx, double cy, double cz, double radius) {
        // Size <= 32 bounds horizontal reach below 16 blocks. Only adjacent columns can intersect.
        int minX = (int) Math.ceil(cx - radius - ox - .5);
        int maxX = (int) Math.floor(cx + radius - ox - .5);
        int minY = (int) Math.max(ore.minY(), Math.ceil(cy - radius - .5));
        int maxY = (int) Math.min(ore.maxY(), Math.floor(cy + radius - .5));
        int minZ = (int) Math.ceil(cz - radius - oz - .5);
        int maxZ = (int) Math.floor(cz + radius - oz - .5);
        for (int y = minY; y <= maxY; y++)
            for (int z = minZ; z <= maxZ; z++)
                for (int x = minX; x <= maxX; x++) {
                    double dx = ox + (double) x + .5 - cx;
                    double dy = y + .5 - cy;
                    double dz = oz + (double) z + .5 - cz;
                    if (dx * dx + dy * dy + dz * dz >= radius * radius) continue;
                    int target = (Math.floorDiv(z, Chunk.SIZE) + 1) * 3 + Math.floorDiv(x, Chunk.SIZE) + 1;
                    int index = ((y - ore.minY()) * Chunk.SIZE + Math.floorMod(z, Chunk.SIZE)) * Chunk.SIZE
                            + Math.floorMod(x, Chunk.SIZE);
                    sets[target].set(index);
                }
    }
}
