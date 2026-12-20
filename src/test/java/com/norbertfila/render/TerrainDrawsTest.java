package com.norbertfila.render;

import static org.junit.jupiter.api.Assertions.*;

import com.norbertfila.meshing.QuadMesh;
import com.norbertfila.meshing.QuadRanges;
import com.norbertfila.world.ChunkPos;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

class TerrainDrawsTest {
    private final GpuMemoryBudget budget = new GpuMemoryBudget(1024);
    private final GpuMeshPool solids = new GpuMeshPool(budget);
    private final GpuMeshPool water = new GpuMeshPool(budget);
    private final TerrainDraws draws = new TerrainDraws(8, solids, water);
    private final Matrix4f projection = new Matrix4f().ortho(-1, 17, -1, 17, .1f, 64);
    private final ChunkPos position = new ChunkPos(0, 0, -2);

    @Test
    void reusesEqualViewsButRechecksCameraPositionAndInPlaceMatrixChanges() {
        solids.put(position, solid(1, 0));
        draws.meshChanged(position);
        draws.prepare(projection, 0, 0, 0);
        assertEquals(1, draws.visible());
        assertEquals(0, draws.prepare(new Matrix4f(projection), 0, 0, 0));
        draws.prepare(projection, 100, 0, 0);
        assertEquals(0, draws.visible());
        assertEquals(1, draws.culled());
        assertEquals(0, draws.commands().draws());
        projection.translate(100, 0, 0);
        draws.prepare(projection, 100, 0, 0);
        assertEquals(1, draws.visible());
        assertEquals(1, draws.commands().draws());
    }

    @Test
    void sameViewReflectsReplacementPartialRemovalAndEviction() {
        solids.put(position, solid(1, 0));
        water.put(position, new GpuMesh(2, 0, QuadMesh.Format.WATER, new QuadRanges(0, 0, 1), 16, () -> {}));
        update();
        var commands = draws.commands();
        assertTrue(draws.hasTranslucent());
        assertEquals(2, commands.draws());
        assertTrue(commands.changedSinceLastUpload());
        solids.put(position, solid(4, 19));
        update();
        assertTrue(commands.changedSinceLastUpload());
        assertEquals(4, commands.runBuffer(0));
        assertEquals(19 * QuadMesh.VERTICES_PER_QUAD, commands.commands()[2]);
        water.remove(position);
        update();
        assertFalse(draws.hasTranslucent());
        assertEquals(1, commands.draws());
        solids.remove(position);
        update();
        assertEquals(0, commands.draws());
        assertEquals(0, draws.visible());
        assertEquals(0, draws.culled());
    }

    private void update() {
        draws.meshChanged(position);
        draws.prepare(projection, 0, 0, 0);
    }

    private static GpuMesh solid(int buffer, int first) {
        return new GpuMesh(buffer, first, QuadMesh.Format.SOLID, new QuadRanges(1, 0, 0), 8, () -> {});
    }
}
