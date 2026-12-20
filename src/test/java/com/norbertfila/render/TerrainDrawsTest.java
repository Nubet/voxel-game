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

    @Test
    void groupsEachSolidLayerByArenaInFirstSeenOrder() {
        var near = new ChunkPos(0, 0, -1);
        var far = new ChunkPos(0, 0, -3);
        for (ChunkPos p : new ChunkPos[] {near, position, far}) {
            int buffer = p.equals(position) ? 2 : 7;
            solids.put(p, new GpuMesh(buffer, 0, QuadMesh.Format.SOLID, new QuadRanges(1, 1, 0), 16, () -> {}));
            draws.meshChanged(p);
        }
        draws.prepare(projection, 0, 0, 0);
        var commands = draws.commands();
        assertEquals(6, commands.draws());
        assertEquals(4, commands.runs());
        for (int layer = 0; layer < 2; layer++) {
            int first = layer * 2;
            assertEquals(7, commands.runBuffer(first));
            assertEquals(2, commands.runCount(first));
            assertEquals(2, commands.runBuffer(first + 1));
            assertEquals(1, commands.runCount(first + 1));
            int start = commands.runStart(first);
            assertEquals(near.z(), commands.chunks()[start * DrawCommands.CHUNK_INTS + 2]);
            assertEquals(far.z(), commands.chunks()[(start + 1) * DrawCommands.CHUNK_INTS + 2]);
        }
        solids.remove(position);
        update();
        assertEquals(2, commands.runs());
        assertEquals(4, commands.draws());
    }

    @Test
    void drawsOpaqueFluidFirstAndWaterBeforeGlassAtTheSamePosition() {
        var near = new ChunkPos(0, 0, -1);
        water.put(near, new GpuMesh(3, 0, QuadMesh.Format.WATER, new QuadRanges(0, 0, 1), 16, () -> {}));
        draws.meshChanged(near);
        solids.put(position, new GpuMesh(1, 0, QuadMesh.Format.SOLID, new QuadRanges(0, 0, 1), 8, () -> {}));
        water.put(position, new GpuMesh(2, 0, QuadMesh.Format.WATER, new QuadRanges(1, 0, 1), 32, () -> {}));
        update();
        var commands = draws.commands();
        assertEquals(4, commands.draws());
        assertEquals(4, commands.runs());
        assertEquals(TerrainDraws.OPAQUE_FLUID_PASS, commands.runPass(0));
        assertEquals(2, commands.runBuffer(1));
        assertEquals(TerrainDraws.TRANSLUCENT_SOLID_PASS, commands.runPass(2));
        assertEquals(1, commands.runBuffer(2));
        assertEquals(3, commands.runBuffer(3));
        solids.remove(position);
        water.remove(near);
        draws.meshChanged(near);
        water.put(position, new GpuMesh(2, 0, QuadMesh.Format.WATER, new QuadRanges(1, 0, 0), 16, () -> {}));
        update();
        assertFalse(draws.hasTranslucent());
        assertEquals(1, commands.draws());
        assertEquals(TerrainDraws.OPAQUE_FLUID_PASS, commands.runPass(0));
    }

    private void update() {
        draws.meshChanged(position);
        draws.prepare(projection, 0, 0, 0);
    }

    private static GpuMesh solid(int buffer, int first) {
        return new GpuMesh(buffer, first, QuadMesh.Format.SOLID, new QuadRanges(1, 0, 0), 8, () -> {});
    }
}
