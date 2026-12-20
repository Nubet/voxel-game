package com.norbertfila.fluid;

import com.norbertfila.world.BlockId;
import com.norbertfila.world.BlockPos;
import com.norbertfila.world.Chunk;
import com.norbertfila.world.ChunkPos;
import com.norbertfila.world.Coordinates;
import com.norbertfila.world.PlantRules;
import com.norbertfila.world.WaterState;
import com.norbertfila.world.World;
import com.norbertfila.world.WorldBounds;
import java.util.Set;

final class FluidFlowRules {
    private static final int DROP_RANGE = 4;
    static final int FLOW_RADIUS = DROP_RANGE + 1;
    static final int BLOCKED = -2;
    static final int UNAVAILABLE = -3;
    static final int[] DX = {-1, 1, 0, 0};
    static final int[] DZ = {0, 0, -1, 1};

    private FluidFlowRules() {}

    static int nextState(World world, BlockPos position, Set<ChunkPos> missing) {
        return nextState(world, position, missing, false);
    }

    static int nextState(World world, BlockPos position, Set<ChunkPos> missing, boolean extended) {
        return nextUpdate(world, position, missing, extended).state();
    }

    static Update nextUpdate(World world, BlockPos position, Set<ChunkPos> missing, boolean extended) {
        byte fluid = fluidAt(world, position);
        int state = nextState(world, position, missing, extended, fluid);
        if (state == WaterState.EMPTY
                && !BlockId.isFluid(world.getBlock(position).orElse(BlockId.AIR))) {
            byte other = fluid == BlockId.WATER ? BlockId.LAVA : BlockId.WATER;
            int alternative = nextState(world, position, missing, extended, other);
            if (alternative >= WaterState.SOURCE || alternative == UNAVAILABLE) return new Update(other, alternative);
        }
        return new Update(fluid, state);
    }

    record Update(byte fluid, int state) {}

    static byte fluidAt(World world, BlockPos position) {
        int own = world.getBlock(position).orElse(BlockId.AIR);
        if (BlockId.isFluid(own)) return (byte) own;
        BlockPos above = offset(position, 0, 1, 0);
        int upper = above == null ? BlockId.AIR : world.getBlock(above).orElse(BlockId.AIR);
        if (BlockId.isFluid(upper)) return (byte) upper;
        boolean lava = false;
        for (int direction = 0; direction < DX.length; direction++) {
            BlockPos neighbor = offset(position, DX[direction], 0, DZ[direction]);
            int block =
                    neighbor == null ? BlockId.AIR : world.getBlock(neighbor).orElse(BlockId.AIR);
            if (block == BlockId.WATER) return BlockId.WATER;
            lava |= block == Byte.toUnsignedInt(BlockId.LAVA);
        }
        // A single positional update resolves competing donors with a stable water-first priority.
        return lava ? BlockId.LAVA : BlockId.WATER;
    }

    private static int nextState(World world, BlockPos position, Set<ChunkPos> missing, boolean extended, byte fluid) {
        int current = read(world, position, missing, fluid);
        if (current == BLOCKED || current == UNAVAILABLE || current == WaterState.SOURCE) return current;
        if (extended && current >= WaterState.SOURCE) {
            int sources = 0;
            for (int direction = 0; direction < DX.length; direction++)
                if (read(world, offset(position, DX[direction], 0, DZ[direction]), missing, fluid) == WaterState.SOURCE)
                    sources++;
            if (sources >= 2) {
                int support = read(world, offset(position, 0, -1, 0), missing, fluid);
                if (support == BLOCKED || support == WaterState.SOURCE) return WaterState.SOURCE;
            }
            if (!missing.isEmpty()) return UNAVAILABLE;
        }
        int above = read(world, offset(position, 0, 1, 0), missing, fluid);
        if (above == UNAVAILABLE) return UNAVAILABLE;
        if (above >= WaterState.SOURCE) return WaterState.FALLING;

        int best = WaterState.MAX_DISTANCE + 1;
        boolean unknown = false;
        DropSearch routes = null;
        for (int direction = 0; direction < DX.length; direction++) {
            BlockPos neighbor = offset(position, DX[direction], 0, DZ[direction]);
            int state = read(world, neighbor, missing, fluid);
            if (state == UNAVAILABLE) unknown = true;
            if (state < WaterState.SOURCE) continue;
            int distance = WaterState.distance((byte) state) + 1;
            if (distance > WaterState.MAX_DISTANCE) continue;
            int below = read(world, offset(neighbor, 0, -1, 0), missing, fluid);
            if (below == UNAVAILABLE) unknown = true;
            // A donor that can continue downward must not feed a horizontal sheet.
            if (below != BLOCKED && below != WaterState.SOURCE) continue;
            if (extended) {
                if (routes == null) routes = new DropSearch(world, position, missing, fluid);
                if (!routes.feeds(direction)) continue;
            }
            best = Math.min(best, distance);
        }
        if (unknown || !missing.isEmpty()) return UNAVAILABLE;
        return best <= WaterState.MAX_DISTANCE ? best : WaterState.EMPTY;
    }

    private static final class DropSearch {
        // A donor is one step from the recipient, then its routes extend up to four more.
        private static final int WIDTH = FLOW_RADIUS * 2 + 1;
        private static final byte STOP = 1, DROP = 2, OPEN = 3;

        private final World world;
        private final BlockPos origin;
        private final Set<ChunkPos> missing;
        private final byte fluid;
        private final byte[] cells = new byte[WIDTH * WIDTH];

        DropSearch(World world, BlockPos origin, Set<ChunkPos> missing, byte fluid) {
            this.world = world;
            this.origin = origin;
            this.missing = missing;
            this.fluid = fluid;
        }

        boolean feeds(int donor) {
            int target = Integer.MAX_VALUE;
            int best = Integer.MAX_VALUE;
            for (int direction = 0; direction < DX.length; direction++) {
                int distance = distance(DX[donor] + DX[direction], DZ[donor] + DZ[direction], direction, 1);
                if (direction == (donor ^ 1)) target = distance;
                best = Math.min(best, distance);
            }
            return target == best;
        }

        private int distance(int dx, int dz, int incoming, int depth) {
            int index = (dz + FLOW_RADIUS) * WIDTH + dx + FLOW_RADIUS;
            byte cell = cells[index];
            if (cell == 0) {
                cell = classify(offset(origin, dx, 0, dz));
                cells[index] = cell;
            }
            if (cell == DROP) return depth;
            if (cell == STOP || depth == DROP_RANGE) return Integer.MAX_VALUE;
            int best = Integer.MAX_VALUE;
            for (int direction = 0; direction < DX.length; direction++) {
                if (direction == (incoming ^ 1)) continue;
                best = Math.min(best, distance(dx + DX[direction], dz + DZ[direction], direction, depth + 1));
            }
            return best;
        }

        // Cache each cell with its support, preserving the order in which missing chunks are recorded.
        private byte classify(BlockPos position) {
            int state = read(world, position, missing, fluid);
            if (state == BLOCKED || state == UNAVAILABLE || state == WaterState.SOURCE) return STOP;
            int below = read(world, offset(position, 0, -1, 0), missing, fluid);
            if (below == WaterState.EMPTY || below > WaterState.SOURCE) return DROP;
            return below == UNAVAILABLE ? STOP : OPEN;
        }
    }

    private static int read(World world, BlockPos position, Set<ChunkPos> missing, byte fluid) {
        int state = state(world, position, fluid);
        if (state == UNAVAILABLE) missing.add(Coordinates.worldToChunk(position));
        return state;
    }

    /**
     * True for a source whose wake-up neighborhood, the cells below, above and beside it and beside the cell above,
     * holds only sources and blocking blocks. A source never changes, so updating any of those cells does nothing.
     */
    static boolean settledSource(World world, BlockPos position) {
        byte fluid = fluidAt(world, position);
        if (state(world, position, fluid) != WaterState.SOURCE) return false;
        if (!sourceOrBlocked(world, offset(position, 0, -1, 0), fluid)) return false;
        BlockPos above = offset(position, 0, 1, 0);
        if (!sourceOrBlocked(world, above, fluid)) return false;
        for (int direction = 0; direction < DX.length; direction++)
            if (!sourceOrBlocked(world, offset(position, DX[direction], 0, DZ[direction]), fluid)
                    || !sourceOrBlocked(world, offset(above, DX[direction], 0, DZ[direction]), fluid)) return false;
        return true;
    }

    private static boolean sourceOrBlocked(World world, BlockPos position, byte fluid) {
        int state = state(world, position, fluid);
        return state == WaterState.SOURCE || state == BLOCKED;
    }

    static boolean stable(World world, BlockPos position) {
        Chunk chunk = world.getChunk(Coordinates.worldToChunk(position));
        if (chunk == null) return false;
        BlockPos p = Coordinates.worldToLocal(position);
        // No donor can reach this cell if the entire neighborhood lies in one dry section.
        if (!chunk.containsWater()
                && p.x() > 0
                && p.x() < Chunk.SIZE - 1
                && p.z() > 0
                && p.z() < Chunk.SIZE - 1
                && p.y() < Chunk.SIZE - 1) return true;
        byte block = chunk.get(p.x(), p.y(), p.z());
        if (BlockId.isFluid(block)) return chunk.waterState(p.x(), p.y(), p.z()) == WaterState.SOURCE;
        return block != BlockId.AIR && !PlantRules.isPlant(block);
    }

    private static int state(World world, BlockPos position, byte fluid) {
        if (position == null || !WorldBounds.containsY(position.y())) return BLOCKED;
        Chunk chunk = world.getChunk(Coordinates.worldToChunk(position));
        if (chunk == null) return UNAVAILABLE;
        BlockPos local = Coordinates.worldToLocal(position);
        byte block = chunk.get(local.x(), local.y(), local.z());
        if (block == BlockId.AIR || PlantRules.isPlant(block)) return WaterState.EMPTY;
        if (block != fluid) return BLOCKED;
        return chunk.waterState(local.x(), local.y(), local.z());
    }

    static BlockPos offset(BlockPos position, int dx, int dy, int dz) {
        if (position == null) return null;
        long x = (long) position.x() + dx, y = (long) position.y() + dy, z = (long) position.z() + dz;
        if (x < Integer.MIN_VALUE
                || x > Integer.MAX_VALUE
                || y < Integer.MIN_VALUE
                || y > Integer.MAX_VALUE
                || z < Integer.MIN_VALUE
                || z > Integer.MAX_VALUE) return null;
        return new BlockPos((int) x, (int) y, (int) z);
    }
}
