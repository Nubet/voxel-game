package com.norbertfila.render;

import com.norbertfila.meshing.QuadMesh;
import com.norbertfila.render.GpuMeshPool.Allocation;
import com.norbertfila.streaming.RegionIndex;
import com.norbertfila.world.Chunk;
import com.norbertfila.world.ChunkPos;
import com.norbertfila.world.RenderLayer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.joml.Matrix4f;

/** Visibility, draw order and GPU command data for both terrain passes. */
final class TerrainDraws {
    static final int TRANSLUCENT_SOLID_PASS = 3;
    static final int OPAQUE_FLUID_PASS = 4;
    private final GpuMeshPool solidMeshes;
    private final GpuMeshPool waterMeshes;
    private final Frustum frustum = new Frustum();
    private final BackToFront translucentOrder = new BackToFront();
    private final List<ChunkPos> visibleChunks = new ArrayList<>();
    private final List<List<Allocation>> solidBatches = new ArrayList<>();
    private int batchCount;
    private final List<Allocation> opaqueFluids = new ArrayList<>();
    private final List<Allocation> visibleTranslucent = new ArrayList<>();
    private final Comparator<Allocation> byDistance = Comparator.comparing(Allocation::position, translucentOrder);
    private final RegionIndex regionIndex;
    private final RegionCuller regionCuller = new RegionCuller();
    private final Matrix4f previousProjection = new Matrix4f();
    private double previousX, previousY, previousZ;
    private boolean valid;
    private final DrawCommands commands = new DrawCommands();

    TerrainDraws(int regionEdge, GpuMeshPool solidMeshes, GpuMeshPool waterMeshes) {
        this.solidMeshes = solidMeshes;
        this.waterMeshes = waterMeshes;
        regionIndex = new RegionIndex(regionEdge);
    }

    void meshChanged(ChunkPos position) {
        if (solidMeshes.get(position) != null || waterMeshes.get(position) != null) {
            regionIndex.add(position);
            valid = false;
        } else if (regionIndex.remove(position)) valid = false;
    }

    DrawCommands commands() {
        return commands;
    }

    int visible() {
        return visibleChunks.size();
    }

    int culled() {
        return regionIndex.size() - visible();
    }

    boolean hasTranslucent() {
        return !visibleTranslucent.isEmpty();
    }

    long prepare(Matrix4f viewProjection, double cameraX, double cameraY, double cameraZ) {
        if (valid
                && previousX == cameraX
                && previousY == cameraY
                && previousZ == cameraZ
                && previousProjection.equals(viewProjection)) return 0;
        valid = false;
        long cullStarted = System.nanoTime();
        frustum.set(viewProjection);
        visibleChunks.clear();
        regionCuller.cull(frustum, regionIndex, cameraX, cameraY, cameraZ, visibleChunks);
        for (int i = 0; i < batchCount; i++) solidBatches.get(i).clear();
        batchCount = 0;
        opaqueFluids.clear();
        visibleTranslucent.clear();
        for (ChunkPos position : visibleChunks) {
            var solid = solidMeshes.allocation(position);
            var fluid = waterMeshes.allocation(position);
            // Stable sorting preserves water before translucent solids at the same position.
            if (fluid != null) {
                if (fluid.mesh().ranges().opaque() > 0) opaqueFluids.add(fluid);
                if (fluid.mesh().ranges().translucent() > 0) visibleTranslucent.add(fluid);
            }
            if (solid != null) {
                groupSolid(solid);
                if (solid.mesh().ranges().translucent() > 0) visibleTranslucent.add(solid);
            }
        }
        translucentOrder.camera(cameraX, cameraY, cameraZ);
        visibleTranslucent.sort(byDistance);
        long cullNanos = System.nanoTime() - cullStarted;
        commands.clear();
        addSolids(RenderLayer.OPAQUE);
        addSolids(RenderLayer.CUTOUT);
        for (var fluid : opaqueFluids) add(OPAQUE_FLUID_PASS, RenderLayer.OPAQUE, fluid);
        for (var entry : visibleTranslucent) {
            int pass = entry.mesh().format() == QuadMesh.Format.WATER
                    ? RenderLayer.TRANSLUCENT.ordinal()
                    : TRANSLUCENT_SOLID_PASS;
            add(pass, RenderLayer.TRANSLUCENT, entry);
        }
        previousX = cameraX;
        previousY = cameraY;
        previousZ = cameraZ;
        previousProjection.set(viewProjection);
        valid = true;
        return cullNanos;
    }

    /** Keep first-seen arena order and the front-to-back order within each arena. */
    private void groupSolid(Allocation entry) {
        int buffer = entry.mesh().buffer();
        for (int i = 0; i < batchCount; i++) {
            var batch = solidBatches.get(i);
            if (batch.getFirst().mesh().buffer() == buffer) {
                batch.add(entry);
                return;
            }
        }
        if (batchCount == solidBatches.size()) solidBatches.add(new ArrayList<>());
        solidBatches.get(batchCount++).add(entry);
    }

    private void addSolids(RenderLayer layer) {
        for (int i = 0; i < batchCount; i++) {
            var batch = solidBatches.get(i);
            for (int j = 0; j < batch.size(); j++) add(layer.ordinal(), layer, batch.get(j));
        }
    }

    private void add(int pass, RenderLayer layer, Allocation entry) {
        GpuMesh mesh = entry.mesh();
        int quads = mesh.ranges().count(layer);
        if (quads == 0) return;
        commands.add(
                pass,
                mesh.buffer(),
                (mesh.firstRecord() + mesh.ranges().first(layer)) * QuadMesh.VERTICES_PER_QUAD,
                quads * QuadMesh.VERTICES_PER_QUAD,
                entry.position());
    }

    static Comparator<ChunkPos> backToFront(double cameraX, double cameraY, double cameraZ) {
        if (!Double.isFinite(cameraX) || !Double.isFinite(cameraY) || !Double.isFinite(cameraZ))
            throw new IllegalArgumentException("Camera position must be finite");
        BackToFront order = new BackToFront();
        order.camera(cameraX, cameraY, cameraZ);
        return order;
    }

    /** Farthest chunk centers first, ties broken by coordinates; reused every frame to avoid allocation. */
    private static final class BackToFront implements Comparator<ChunkPos> {
        private double x, y, z;

        void camera(double x, double y, double z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }

        @Override
        public int compare(ChunkPos left, ChunkPos right) {
            int distance = Double.compare(distanceSquared(right, x, y, z), distanceSquared(left, x, y, z));
            if (distance != 0) return distance;
            if (left.x() != right.x()) return Integer.compare(left.x(), right.x());
            if (left.y() != right.y()) return Integer.compare(left.y(), right.y());
            return Integer.compare(left.z(), right.z());
        }
    }

    private static double distanceSquared(ChunkPos position, double x, double y, double z) {
        double dx = (double) position.x() * Chunk.SIZE + Chunk.SIZE * .5 - x;
        double dy = (double) position.y() * Chunk.SIZE + Chunk.SIZE * .5 - y;
        double dz = (double) position.z() * Chunk.SIZE + Chunk.SIZE * .5 - z;
        return dx * dx + dy * dy + dz * dz;
    }
}
