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
        QuadMesh water = (parts & ChunkMesh.WATER) == 0
                ? null
                : waterNeeded ? FLUIDS.get().build(snapshot, neighborhood) : NO_WATER;
        return new ChunkMesh(solid, water);
    }
}
