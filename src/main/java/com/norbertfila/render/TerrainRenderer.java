package com.norbertfila.render;

import static com.norbertfila.render.TerrainDraws.OPAQUE_FLUID_PASS;
import static com.norbertfila.render.TerrainDraws.TRANSLUCENT_SOLID_PASS;
import static org.lwjgl.opengl.GL46C.*;

import com.norbertfila.light.BlockLightState;
import com.norbertfila.meshing.ChunkMesh;
import com.norbertfila.meshing.QuadMesh;
import com.norbertfila.streaming.ChunkManager.MeshResult;
import com.norbertfila.world.ChunkPos;
import com.norbertfila.world.RenderLayer;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.joml.Matrix4f;

/**
 * Draws chunk quad meshes by vertex pulling: each mesh part is a shader storage buffer of quad records, and the vertex
 * shaders rebuild the vertices. Positions are camera-relative so far-away chunks keep full float precision.
 */
public final class TerrainRenderer implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(TerrainRenderer.class.getName());
    private static final long DEFAULT_GPU_BUDGET_BYTES = 256L * 1024 * 1024;
    private static final long ARENA_BYTES = 1024L * 1024;
    private final GpuMemoryBudget memoryBudget;
    private final GpuMemoryBudget arenaBudget;
    private final QuadArenas solidArenas;
    private final QuadArenas waterArenas;
    // Solid and water parts of a chunk are separate GPU meshes so either can be replaced alone.
    private final GpuMeshPool solidMeshes;
    private final GpuMeshPool waterMeshes;
    private final TerrainDraws draws;
    private final UploadQueue uploads = new UploadQueue();
    private final BlockTextureArray blockTextures;
    private final BlockLightTextures blockLight = new BlockLightTextures();
    private final TerrainProgram solidProgram;
    private final TerrainProgram waterProgram;
    private final int emptyVertexArray;
    private final IndirectDraws indirect;
    private final FarTerrainRenderer far;
    private final long startedAt = System.nanoTime();
    private boolean closed;

    public TerrainRenderer(BlockTextureArray blockTextures) {
        this(blockTextures, 8, DEFAULT_GPU_BUDGET_BYTES);
    }

    public void viewDistances(int detailChunks, int landscapeChunks) {
        distanceFog(DistanceFog.forDistances(detailChunks, landscapeChunks));
    }

    public void distanceFog(DistanceFog fog) {
        solidProgram.distanceFog(fog);
        waterProgram.distanceFog(fog);
        far.distanceFog(fog);
    }

    public void blockLight(BlockLightState state) {
        blockLight.update(state);
    }

    public void environment(SkyState sky) {
        solidProgram.environment(sky);
        waterProgram.environment(sky);
        far.environment(sky);
    }

    public TerrainRenderer(BlockTextureArray blockTextures, int regionEdge, long gpuBudgetBytes) {
        this.blockTextures = Objects.requireNonNull(blockTextures);
        memoryBudget = new GpuMemoryBudget(gpuBudgetBytes);
        arenaBudget = new GpuMemoryBudget(gpuBudgetBytes);
        solidMeshes = new GpuMeshPool(memoryBudget);
        waterMeshes = new GpuMeshPool(memoryBudget);
        draws = new TerrainDraws(regionEdge, solidMeshes, waterMeshes);
        solidArenas = new QuadArenas(
                QuadArenas.OPENGL, QuadMesh.Format.SOLID.ints() * Integer.BYTES, ARENA_BYTES, arenaBudget);
        waterArenas = new QuadArenas(
                QuadArenas.OPENGL, QuadMesh.Format.WATER.ints() * Integer.BYTES, ARENA_BYTES, arenaBudget);
        TerrainProgram solid = null;
        try {
            solid = new TerrainProgram("/shaders/terrain_solid.vert");
            waterProgram = new TerrainProgram("/shaders/terrain_water.vert");
        } catch (RuntimeException | Error failure) {
            if (solid != null) solid.close();
            throw failure;
        }
        solidProgram = solid;
        // Vertex pulling reads no attributes, but the core profile still requires a bound vertex array.
        emptyVertexArray = glGenVertexArrays();
        indirect = new IndirectDraws(multiDraw());
        far = new FarTerrainRenderer(blockTextures);
        glEnable(GL_DEPTH_TEST);
        glEnable(GL_CULL_FACE);
        glCullFace(GL_BACK);
    }

    public void upload(ChunkPos position, ChunkMesh mesh) {
        Objects.requireNonNull(position);
        Objects.requireNonNull(mesh);
        try {
            if (mesh.solid() != null) upload(solidMeshes, solidArenas, position, mesh.solid());
            if (mesh.water() != null) upload(waterMeshes, waterArenas, position, mesh.water());
        } finally {
            // The first layer may have been replaced even if the second upload failed.
            draws.meshChanged(position);
        }
    }

    /** Replaces the part only after the new records are on the GPU; on failure the previous mesh stays. */
    private static void upload(GpuMeshPool pool, QuadArenas arenas, ChunkPos position, QuadMesh mesh) {
        if (mesh.quadCount() == 0) {
            pool.remove(position);
            return;
        }
        QuadArenas.Slice slice = arenas.allocate(mesh.records());
        if (slice == null) throw new IllegalStateException("GPU geometry budget exhausted");
        try {
            pool.put(
                    position,
                    new GpuMesh(
                            slice.buffer(),
                            slice.firstRecord(),
                            mesh.format(),
                            mesh.ranges(),
                            mesh.bytes(),
                            () -> arenas.release(slice)));
        } catch (RuntimeException | Error failure) {
            arenas.release(slice);
            throw failure;
        }
    }

    public FarTerrainRenderer far() {
        return far;
    }

    public BlockTextureArray blockTextures() {
        return blockTextures;
    }

    public void enqueueUpload(MeshResult result) {
        uploads.enqueue(result);
    }

    public UploadStats processUploads(long byteBudget, long timeBudgetNanos, Predicate<MeshResult> isCurrent) {
        Objects.requireNonNull(isCurrent);
        if (byteBudget <= 0 || timeBudgetNanos <= 0) {
            throw new IllegalArgumentException("Upload budgets must be positive");
        }
        long start = System.nanoTime();
        long bytesUploaded = 0, slowestUpload = 0;
        int uploadCount = 0;
        List<MeshResult> uploaded = new ArrayList<>();
        List<MeshResult> failed = new ArrayList<>();
        List<MeshResult> discarded = new ArrayList<>();
        while (true) {
            MeshResult request = uploads.poll(byteBudget - bytesUploaded, uploadCount == 0, result -> {
                if (isCurrent.test(result)) return true;
                discarded.add(result);
                return false;
            });
            if (request == null) break;
            long uploadStarted = System.nanoTime();
            try {
                upload(request.position(), request.mesh());
                bytesUploaded += request.bytes();
                uploaded.add(request);
            } catch (RuntimeException failure) {
                failed.add(request);
                LOG.log(
                        Level.SEVERE,
                        "GPU upload failed position=" + request.position() + " bytes=" + request.bytes()
                                + " queueDepth=" + uploads.size(),
                        failure);
            }
            slowestUpload = Math.max(slowestUpload, System.nanoTime() - uploadStarted);
            uploadCount++;
            if (bytesUploaded >= byteBudget || System.nanoTime() - start >= timeBudgetNanos) break;
        }
        return new UploadStats(
                bytesUploaded,
                uploads.size(),
                System.nanoTime() - start,
                uploadCount,
                slowestUpload,
                List.copyOf(uploaded),
                List.copyOf(failed),
                List.copyOf(discarded));
    }

    public void remove(ChunkPos position) {
        uploads.remove(Objects.requireNonNull(position));
        solidMeshes.remove(position);
        waterMeshes.remove(position);
        draws.meshChanged(position);
    }

    /**
     * Draws visible terrain. {@code viewProjection} must place the camera at the origin; culling and drawing both
     * work relative to the camera position.
     */
    public RenderStats render(
            Matrix4f viewProjection, double cameraX, double cameraY, double cameraZ, float underwater) {
        RenderStats opaque = renderOpaque(viewProjection, cameraX, cameraY, cameraZ, underwater);
        int waterCalls = renderWater(viewProjection, cameraX, cameraY, cameraZ, underwater);
        return new RenderStats(
                opaque.visible(), opaque.culled(), opaque.drawCalls() + waterCalls, opaque.draws(), opaque.cullNanos());
    }

    public RenderStats renderOpaque(
            Matrix4f viewProjection, double cameraX, double cameraY, double cameraZ, float underwater) {
        if (!Double.isFinite(cameraX) || !Double.isFinite(cameraY) || !Double.isFinite(cameraZ))
            throw new IllegalArgumentException("Camera position must be finite");
        if (!Float.isFinite(underwater) || underwater < 0 || underwater > 1)
            throw new IllegalArgumentException("Underwater visibility must be in [0, 1]");
        long cullNanos = draws.prepare(viewProjection, cameraX, cameraY, cameraZ);
        var commands = draws.commands();
        float time = (float) ((System.nanoTime() - startedAt) / 1e9 % 4096);
        blockTextures.bind(0);
        blockLight.bind();
        glBindVertexArray(emptyVertexArray);
        int calls = 0;
        try {
            indirect.bind(commands);
            restoreTerrainState();
            solidProgram.use(viewProjection, underwater, time, cameraX, cameraY, cameraZ);
            solidProgram.blockLight(blockLight, cameraX, cameraY, cameraZ);
            solidProgram.renderLayer(RenderLayer.OPAQUE);
            calls += indirect.submit(commands, RenderLayer.OPAQUE.ordinal());
            solidProgram.renderLayer(RenderLayer.CUTOUT);
            calls += indirect.submit(commands, RenderLayer.CUTOUT.ordinal());
            glDisable(GL_CULL_FACE);
            waterProgram.use(viewProjection, underwater, time, cameraX, cameraY, cameraZ);
            waterProgram.blockLight(blockLight, cameraX, cameraY, cameraZ);
            waterProgram.renderLayer(RenderLayer.OPAQUE);
            calls += indirect.submit(commands, OPAQUE_FLUID_PASS);
        } finally {
            restoreTerrainState();
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, 0);
            glBindVertexArray(0);
        }
        return new RenderStats(draws.visible(), draws.culled(), calls, commands.draws(), cullNanos);
    }

    /** Draws translucent terrain after the scene background is complete. */
    public int renderWater(Matrix4f viewProjection, double cameraX, double cameraY, double cameraZ, float underwater) {
        try {
            if (draws.hasTranslucent()) {
                var commands = draws.commands();
                blockTextures.bind(0);
                blockLight.bind();
                glBindVertexArray(emptyVertexArray);
                indirect.bind(commands);
                restoreTerrainState();
                glEnable(GL_BLEND);
                glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
                glDepthMask(false);
                glDisable(GL_CULL_FACE);
                float time = (float) ((System.nanoTime() - startedAt) / 1e9 % 4096);
                int calls = 0, activePass = -1;
                for (int run = 0; run < commands.runs(); run++) {
                    int pass = commands.runPass(run);
                    if (pass != RenderLayer.TRANSLUCENT.ordinal() && pass != TRANSLUCENT_SOLID_PASS) continue;
                    if (activePass != pass) {
                        TerrainProgram program = pass == TRANSLUCENT_SOLID_PASS ? solidProgram : waterProgram;
                        program.use(viewProjection, underwater, time, cameraX, cameraY, cameraZ);
                        program.blockLight(blockLight, cameraX, cameraY, cameraZ);
                        program.renderLayer(RenderLayer.TRANSLUCENT);
                        activePass = pass;
                    }
                    calls += indirect.submitRun(commands, run);
                }
                return calls;
            }
            return 0;
        } finally {
            restoreTerrainState();
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, 0);
            glBindVertexArray(0);
            endFrame();
        }
    }

    /** Hands replaced or removed meshes to the arenas, which reuse their ranges once the GPU is done with them. */
    private void endFrame() {
        solidMeshes.drainDeletions(Integer.MAX_VALUE);
        waterMeshes.drainDeletions(Integer.MAX_VALUE);
        solidArenas.endFrame();
        waterArenas.endFrame();
    }

    static void restoreTerrainState() {
        glEnable(GL_DEPTH_TEST);
        glDepthMask(true);
        glDisable(GL_BLEND);
        glEnable(GL_CULL_FACE);
        glCullFace(GL_BACK);
    }

    /** False when {@code -Dvoxel.render.directDraw=true} asks for one GL call per draw, the A/B reference path. */
    static boolean multiDraw() {
        return !Boolean.getBoolean("voxel.render.directDraw");
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        solidMeshes.close();
        waterMeshes.close();
        solidArenas.close();
        waterArenas.close();
        solidProgram.close();
        waterProgram.close();
        blockLight.close();
        glDeleteVertexArrays(emptyVertexArray);
        indirect.close();
        far.close();
    }

    public record UploadStats(
            long bytesUploaded,
            int queueDepth,
            long uploadNanos,
            int uploadCount,
            long slowestUploadNanos,
            List<MeshResult> uploaded,
            List<MeshResult> failed,
            List<MeshResult> discarded) {}

    /** {@code drawCalls} counts GL calls issued; {@code draws} counts mesh ranges drawn, the same on both paths. */
    public record RenderStats(int visible, int culled, int drawCalls, int draws, long cullNanos) {}

    public MemoryStats memoryStats() {
        return new MemoryStats(
                memoryBudget.allocatedBytes(),
                memoryBudget.peakBytes(),
                memoryBudget.uploadedBytes(),
                memoryBudget.deletedBytes(),
                solidArenas.capacityBytes() + waterArenas.capacityBytes(),
                solidArenas.arenaCount() + waterArenas.arenaCount(),
                solidArenas.fragmentationBytes() + waterArenas.fragmentationBytes());
    }

    /**
     * {@code allocated} counts bytes of live meshes; {@code arenaBytes} is the GPU memory reserved for them across
     * {@code arenas} buffers.
     */
    public record MemoryStats(
            long allocated, long peak, long uploaded, long deleted, long arenaBytes, int arenas, long fragmentation) {}
}
