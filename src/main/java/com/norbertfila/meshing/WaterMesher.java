package com.norbertfila.meshing;

import com.norbertfila.world.*;

/** Solid geometry and separately replaceable fluid surfaces share the same neighborhood snapshot. */
public final class WaterMesher implements LayeredMesher {
    private static final QuadMesh NO_SOLID = QuadMesh.empty(QuadMesh.Format.SOLID);
    static final QuadMesh NO_WATER = QuadMesh.empty(QuadMesh.Format.WATER);
    private static final ChunkMesh EMPTY = new ChunkMesh(NO_SOLID, NO_WATER);
    private static final ChunkMesh EMPTY_SOLID = new ChunkMesh(NO_SOLID, null);
    private static final ChunkMesh EMPTY_WATER = new ChunkMesh(null, NO_WATER);
    private static final ThreadLocal<FluidMeshBuilder> FLUIDS = ThreadLocal.withInitial(FluidMeshBuilder::new);

    @Override
    public int affectedParts(Chunk resident, int neighborBlock, boolean sharesFace) {
        // Solid faces see a missing neighbor as air. Fluid corners distinguish missing samples from air and
        // read diagonals, including the layer above the surface.
        if (!sharesFace || neighborBlock == BlockId.AIR) return resident.containsWater() ? ChunkMesh.WATER : 0;
        return resident.uniformBlock() == BlockId.AIR ? 0 : ChunkMesh.ALL;
    }

    @Override
    public ChunkMesh mesh(ChunkSnapshot snapshot, BlockNeighborhood neighborhood, int cx, int cy, int cz, int parts) {
        ChunkMesh.checkParts(parts);
        // A requested empty part clears old geometry. Null would leave it on the GPU.
        QuadMesh solid = null;
        if ((parts & ChunkMesh.SOLID) != 0) {
            int uniform = snapshot.uniformBlock();
            boolean empty = uniform == BlockId.AIR || BlockId.isFluid(uniform);
            solid = empty ? NO_SOLID : GreedyMesher.meshSolids(snapshot, neighborhood);
        }
        QuadMesh water = null;
        if ((parts & ChunkMesh.WATER) != 0)
            water = snapshot.containsFluid() ? FLUIDS.get().build(snapshot, neighborhood) : NO_WATER;
        if (solid == NO_SOLID && water == NO_WATER) return EMPTY;
        if (solid == NO_SOLID && water == null) return EMPTY_SOLID;
        if (solid == null && water == NO_WATER) return EMPTY_WATER;
        return new ChunkMesh(solid, water);
    }
}
