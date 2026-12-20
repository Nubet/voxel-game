package com.norbertfila.render;

import com.norbertfila.meshing.QuadMesh;
import com.norbertfila.streaming.RegionIndex;
import com.norbertfila.world.Chunk;
import com.norbertfila.world.ChunkPos;
import com.norbertfila.world.RenderLayer;
import java.util.ArrayList;
import java.util.Arrays;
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
    private final List<ChunkPos> visibleSolids = new ArrayList<>();
    private final List<ChunkPos> visibleTranslucent = new ArrayList<>();
    private final RegionIndex regionIndex;
    private final RegionCuller regionCuller = new RegionCuller();
    private final Matrix4f previousProjection = new Matrix4f();
    private double previousX, previousY, previousZ;
    private boolean valid;
    private final DrawCommands commands = new DrawCommands();
    private int[] distinctBuffers = new int[8];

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
        visibleSolids.clear();
        visibleTranslucent.clear();
        for (ChunkPos position : visibleChunks) {
            GpuMesh solid = solidMeshes.get(position);
            if (solid != null) visibleSolids.add(position);
            if (waterMeshes.get(position) != null
                    || solid != null && solid.ranges().translucent() > 0) visibleTranslucent.add(position);
        }
        // Centers approximate back-to-front order for overlapping translucent geometry.
        translucentOrder.camera(cameraX, cameraY, cameraZ);
        visibleTranslucent.sort(translucentOrder);
        long cullNanos = System.nanoTime() - cullStarted;
        commands.clear();
        addGroupedByBuffer(RenderLayer.OPAQUE, solidMeshes, visibleSolids);
        addGroupedByBuffer(RenderLayer.CUTOUT, solidMeshes, visibleSolids);
        for (ChunkPos position : visibleChunks) {
            GpuMesh fluid = waterMeshes.get(position);
            if (fluid != null) add(OPAQUE_FLUID_PASS, RenderLayer.OPAQUE, fluid, position);
        }
        for (ChunkPos position : visibleTranslucent) {
            GpuMesh water = waterMeshes.get(position), solid = solidMeshes.get(position);
            if (water != null) add(RenderLayer.TRANSLUCENT, water, position);
            if (solid != null) add(TRANSLUCENT_SOLID_PASS, RenderLayer.TRANSLUCENT, solid, position);
        }
        previousX = cameraX;
        previousY = cameraY;
        previousZ = cameraZ;
        previousProjection.set(viewProjection);
        valid = true;
        return cullNanos;
    }

    /** Opaque and cutout order does not matter for blending, so draws are grouped to make one run per arena. */
    private void addGroupedByBuffer(RenderLayer layer, GpuMeshPool pool, List<ChunkPos> positions) {
        int distinct = 0;
        for (ChunkPos position : positions) {
            int buffer = pool.get(position).buffer();
            int index = 0;
            while (index < distinct && distinctBuffers[index] != buffer) index++;
            if (index < distinct) continue;
            if (distinct == distinctBuffers.length) distinctBuffers = Arrays.copyOf(distinctBuffers, distinct * 2);
            distinctBuffers[distinct++] = buffer;
        }
        for (int index = 0; index < distinct; index++) {
            int buffer = distinctBuffers[index];
            for (ChunkPos position : positions) {
                GpuMesh mesh = pool.get(position);
                if (mesh.buffer() == buffer) add(layer, mesh, position);
            }
        }
    }

    private void add(RenderLayer layer, GpuMesh mesh, ChunkPos position) {
        add(layer.ordinal(), layer, mesh, position);
    }

    private void add(int pass, RenderLayer layer, GpuMesh mesh, ChunkPos position) {
        int quads = mesh.ranges().count(layer);
        if (quads == 0) return;
        commands.add(
                pass,
                mesh.buffer(),
                (mesh.firstRecord() + mesh.ranges().first(layer)) * QuadMesh.VERTICES_PER_QUAD,
                quads * QuadMesh.VERTICES_PER_QUAD,
                position);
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
