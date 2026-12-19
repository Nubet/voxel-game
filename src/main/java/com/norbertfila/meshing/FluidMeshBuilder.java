package com.norbertfila.meshing;

import com.norbertfila.fluid.WaterSurface;
import com.norbertfila.world.*;
import java.util.Arrays;

/** Per-worker fluid visibility masks and surface heights. Only the finished records leave this builder. */
final class FluidMeshBuilder implements WaterSurface.Samples {
    private static final int TOP = 2;
    private static final int SIDE = Chunk.SIZE + 2;
    private static final int CENTER_BITS = (1 << (Chunk.SIZE + 1)) - 2;
    private static final boolean[] OCCLUDES = new boolean[256];

    static {
        for (int id = 0; id < 256; id++)
            OCCLUDES[id] = BlockId.isValid((byte) id) && BlockRegistry.DEFAULT.occludesFullFace((byte) id);
    }

    private final IntList records = new IntList();
    private final int[] water = new int[SIDE * SIDE];
    private final int[] lava = new int[SIDE * SIDE];
    private final int[] blocked = new int[SIDE * SIDE];
    private final int[] faces = new int[6];
    // Below this size a direct scan avoids building three masks for every row.
    private final int[] sparseCells = new int[64];
    private final float[] corners = new float[(Chunk.SIZE + 1) * (Chunk.SIZE + 1)];

    private ChunkSnapshot center;
    private BlockNeighborhood neighborhood;
    private byte fluid;
    private BlockDefinition material;
    private int cachedY;
    private int sparseCount;

    QuadMesh build(ChunkSnapshot snapshot, BlockNeighborhood neighbors) {
        if (snapshot.uniformBlock() >= 0 && submerged(neighbors, snapshot.uniformBlock())) return WaterMesher.NO_WATER;
        center = snapshot;
        neighborhood = neighbors;
        try {
            records.clear();
            sparseCount = snapshot.collectFluidCells(sparseCells);
            if (sparseCount < 0) loadRows();
            if (snapshot.uniformBlock() != BlockId.WATER) append(BlockId.LAVA, lava);
            int opaque = records.size() / QuadMesh.Format.WATER.ints();
            if (snapshot.uniformBlock() != Byte.toUnsignedInt(BlockId.LAVA)) append(BlockId.WATER, water);
            if (records.size() == 0) return WaterMesher.NO_WATER;
            return new QuadMesh(
                    QuadMesh.Format.WATER,
                    records.toArray(),
                    new QuadRanges(opaque, 0, records.size() / QuadMesh.Format.WATER.ints() - opaque));
        } finally {
            center = null;
            neighborhood = null;
        }
    }

    private static boolean submerged(BlockNeighborhood neighborhood, int fluid) {
        for (int[] normal : VisibleFaceMesher.NORMALS) {
            var adjacent = neighborhood.chunkAt(normal[0] * Chunk.SIZE, normal[1] * Chunk.SIZE, normal[2] * Chunk.SIZE);
            if (adjacent == null || adjacent.uniformBlock() != fluid) return false;
        }
        return true;
    }

    // Bit x+1 represents cell x. The extra rows and bits are the six neighboring chunk faces.
    private void loadRows() {
        var left = neighborhood.chunkAt(-1, 0, 0);
        var right = neighborhood.chunkAt(Chunk.SIZE, 0, 0);
        for (int y = -1; y <= Chunk.SIZE; y++) {
            for (int z = -1; z <= Chunk.SIZE; z++) {
                int i = (y + 1) * SIDE + z + 1;
                var row = neighborhood.chunkAt(0, y, z);
                int waterBits = 0, lavaBits = 0, solidBits = 0;
                if (row == null) {
                    // Keep top faces under missing chunks. Far terrain covers the sides.
                    if (y != Chunk.SIZE) solidBits = CENTER_BITS;
                } else {
                    int ly = Math.floorMod(y, Chunk.SIZE), lz = Math.floorMod(z, Chunk.SIZE);
                    boolean inside = ly == y && lz == z;
                    for (int x = inside ? -1 : 0; x < (inside ? Chunk.SIZE + 1 : Chunk.SIZE); x++) {
                        int bit = 1 << (x + 1);
                        var section = x < 0 ? left : x == Chunk.SIZE ? right : row;
                        if (section == null) {
                            solidBits |= bit;
                            continue;
                        }
                        byte block = section.get(Math.floorMod(x, Chunk.SIZE), ly, lz);
                        if (block == BlockId.WATER) waterBits |= bit;
                        if (block == BlockId.LAVA) lavaBits |= bit;
                        if (OCCLUDES[Byte.toUnsignedInt(block)]) solidBits |= bit;
                    }
                }
                water[i] = waterBits;
                lava[i] = lavaBits;
                blocked[i] = solidBits;
            }
        }
    }

    private int visible(int[] fluidRows, int i) {
        int row = fluidRows[i] & CENTER_BITS;
        if (row == 0) return 0;
        int adjacent = blocked[i] | fluidRows[i];
        faces[0] = row & ~(adjacent >>> 1);
        faces[1] = row & ~(adjacent << 1);
        // Even an opaque ceiling can leave a gap above a fractional surface.
        faces[TOP] = row & ~fluidRows[i + SIDE];
        faces[3] = row & ~(blocked[i - SIDE] | fluidRows[i - SIDE]);
        faces[4] = row & ~(blocked[i + 1] | fluidRows[i + 1]);
        faces[5] = row & ~(blocked[i - 1] | fluidRows[i - 1]);
        return faces[0] | faces[1] | faces[TOP] | faces[3] | faces[4] | faces[5];
    }

    private void append(byte block, int[] rows) {
        fluid = block;
        material = BlockRegistry.DEFAULT.definition(block);
        cachedY = -1;
        if (sparseCount >= 0) {
            for (int i = 0; i < sparseCount; i++) {
                int cell = sparseCells[i];
                int x = cell % Chunk.SIZE, y = cell / (Chunk.SIZE * Chunk.SIZE), z = cell / Chunk.SIZE % Chunk.SIZE;
                if (center.get(x, y, z) == fluid) sparseCell(x, y, z);
            }
            return;
        }
        for (int y = 0; y < Chunk.SIZE; y++) {
            for (int z = 0; z < Chunk.SIZE; z++) {
                int index = (y + 1) * SIDE + z + 1;
                int candidates = visible(rows, index);
                for (; candidates != 0; candidates &= candidates - 1) {
                    int bit = Integer.lowestOneBit(candidates);
                    int x = Integer.numberOfTrailingZeros(bit) - 1;
                    emit(x, y, z, bit, (blocked[index + SIDE] & bit) != 0);
                }
            }
        }
    }

    private void sparseCell(int x, int y, int z) {
        boolean ceiling = false;
        for (int face = 0; face < 6; face++) {
            int[] normal = VisibleFaceMesher.NORMALS[face];
            int nx = x + normal[0], ny = y + normal[1], nz = z + normal[2];
            var chunk = neighborhood.chunkAt(nx, ny, nz);
            if (chunk == null) {
                faces[face] = face == TOP ? 1 : 0;
                continue;
            }
            byte other = chunk.get(
                    Math.floorMod(nx, Chunk.SIZE), Math.floorMod(ny, Chunk.SIZE), Math.floorMod(nz, Chunk.SIZE));
            boolean solid = OCCLUDES[Byte.toUnsignedInt(other)];
            if (face == TOP) ceiling = solid;
            faces[face] = other != fluid && (face == TOP || !solid) ? 1 : 0;
        }
        emit(x, y, z, 1, ceiling);
    }

    @Override
    public int at(int x, int y, int z) {
        return neighborhood.fluidSample(x, y, z, fluid);
    }

    private float height(int x, int y, int z) {
        if (sparseCount >= 0) return WaterSurface.corner(this, x, y, z);
        if (cachedY != y) {
            Arrays.fill(corners, -1);
            cachedY = y;
        }
        int index = z * (Chunk.SIZE + 1) + x;
        float height = corners[index];
        if (height < 0) {
            height = WaterSurface.corner(this, x, y, z);
            corners[index] = height;
        }
        return height;
    }

    private void emit(int x, int y, int z, int bit, boolean ceiling) {
        // Every corner includes this cell. A matching fluid above fills all four to the top.
        float a = 1, b = 1, c = 1, d = 1;
        if ((faces[TOP] & bit) != 0) {
            a = height(x, y, z);
            b = height(x + 1, y, z);
            c = height(x + 1, y, z + 1);
            d = height(x, y, z + 1);
        }
        boolean falling = center.waterState(x, y, z) == WaterState.FALLING;
        for (int face = 0; face < 6; face++) {
            if ((faces[face] & bit) == 0) continue;
            if (face == TOP && ceiling && a == 1 && b == 1 && c == 1 && d == 1) continue;
            records.add(QuadCodec.waterCell(x, y, z, face, falling, material.textureLayer(face)));
            records.add(QuadCodec.heights(a, b));
            records.add(QuadCodec.heights(c, d));
            records.add(face == TOP ? flow(a, b, c, d) : 0);
        }
    }

    private static int flow(float h00, float h10, float h11, float h01) {
        float flowX = (h00 + h01 - h10 - h11) * .5f;
        float flowZ = (h00 + h10 - h01 - h11) * .5f;
        float length = (float) Math.hypot(flowX, flowZ);
        if (length > .0001f) {
            flowX /= length;
            flowZ /= length;
        }
        return QuadCodec.flow(flowX, flowZ);
    }
}
