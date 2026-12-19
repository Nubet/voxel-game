package com.norbertfila.meshing;

import com.norbertfila.fluid.WaterSurface;
import com.norbertfila.world.*;

/** Solid geometry and separately replaceable fluid surfaces share the same neighborhood snapshot. */
public final class WaterMesher implements LayeredMesher {
    private static final QuadMesh NO_SOLID = QuadMesh.empty(QuadMesh.Format.SOLID);
    private static final QuadMesh NO_WATER = QuadMesh.empty(QuadMesh.Format.WATER);
    private static final ChunkMesh EMPTY = new ChunkMesh(NO_SOLID, NO_WATER);
    private static final ChunkMesh EMPTY_SOLID = new ChunkMesh(NO_SOLID, null);
    private static final ChunkMesh EMPTY_WATER = new ChunkMesh(null, NO_WATER);
    private static final ThreadLocal<IntList> WATER_RECORDS = ThreadLocal.withInitial(IntList::new);

    @Override
    public ChunkMesh mesh(ChunkSnapshot snapshot, BlockNeighborhood neighborhood, int cx, int cy, int cz, int parts) {
        ChunkMesh.checkParts(parts);
        int uniform = snapshot.uniformBlock();
        boolean solidNeeded =
                (parts & ChunkMesh.SOLID) != 0 && uniform != BlockId.AIR && !(uniform >= 0 && snapshot.containsFluid());
        boolean waterNeeded = (parts & ChunkMesh.WATER) != 0 && snapshot.containsFluid();
        // A requested empty part clears old geometry. Null would leave it on the GPU.
        if (!solidNeeded && !waterNeeded)
            return switch (parts) {
                case ChunkMesh.SOLID -> EMPTY_SOLID;
                case ChunkMesh.WATER -> EMPTY_WATER;
                default -> EMPTY;
            };
        QuadMesh solid = (parts & ChunkMesh.SOLID) == 0
                ? null
                : solidNeeded ? GreedyMesher.meshSolids(snapshot, neighborhood) : NO_SOLID;
        QuadMesh water =
                (parts & ChunkMesh.WATER) == 0 ? null : waterNeeded ? meshWater(snapshot, neighborhood) : NO_WATER;
        return new ChunkMesh(solid, water);
    }

    private static QuadMesh meshWater(ChunkSnapshot snapshot, BlockNeighborhood neighborhood) {
        IntList out = WATER_RECORDS.get();
        out.clear();
        if (snapshot.uniformBlock() != BlockId.WATER) meshFluid(snapshot, neighborhood, BlockId.LAVA, out);
        int opaque = out.size() / QuadMesh.Format.WATER.ints();
        if (snapshot.uniformBlock() != Byte.toUnsignedInt(BlockId.LAVA))
            meshFluid(snapshot, neighborhood, BlockId.WATER, out);
        int[] records = new int[out.size()];
        out.copyTo(records, 0);
        return new QuadMesh(
                QuadMesh.Format.WATER,
                records,
                new QuadRanges(opaque, 0, records.length / QuadMesh.Format.WATER.ints() - opaque));
    }

    private static void meshFluid(ChunkSnapshot snapshot, BlockNeighborhood neighborhood, byte fluid, IntList out) {
        var material = BlockRegistry.DEFAULT.definition(fluid);
        for (int y = 0; y < Chunk.SIZE; y++)
            for (int z = 0; z < Chunk.SIZE; z++)
                for (int x = 0; x < Chunk.SIZE; x++) {
                    if (snapshot.get(x, y, z) != fluid) continue;
                    var heights =
                            WaterSurface.corners((sx, sy, sz) -> neighborhood.fluidSample(sx, sy, sz, fluid), x, y, z);
                    float flowX = (heights.h00() + heights.h01() - heights.h10() - heights.h11()) * .5f;
                    float flowZ = (heights.h00() + heights.h10() - heights.h01() - heights.h11()) * .5f;
                    float length = (float) Math.hypot(flowX, flowZ);
                    if (length > .0001f) {
                        flowX /= length;
                        flowZ /= length;
                    }
                    boolean falling = snapshot.waterState(x, y, z) == WaterState.FALLING;
                    for (int face = 0; face < 6; face++) {
                        int[] normal = VisibleFaceMesher.NORMALS[face];
                        // Unloaded chunks are drawn by far terrain, so a water side there would show as a seam.
                        if (face != 2 && neighborhood.chunkAt(x + normal[0], y + normal[1], z + normal[2]) == null)
                            continue;
                        byte neighbor = neighborhood.block(x + normal[0], y + normal[1], z + normal[2]);
                        if (neighbor == fluid) continue;
                        if (BlockRegistry.DEFAULT.occludesFullFace(neighbor)
                                && (face != 2
                                        || heights.h00() == 1
                                                && heights.h10() == 1
                                                && heights.h11() == 1
                                                && heights.h01() == 1)) continue;
                        out.add(QuadCodec.waterCell(x, y, z, face, falling, material.textureLayer(face)));
                        out.add(QuadCodec.heights(heights.h00(), heights.h10()));
                        out.add(QuadCodec.heights(heights.h11(), heights.h01()));
                        out.add(face == 2 ? QuadCodec.flow(flowX, flowZ) : 0);
                    }
                }
    }
}
