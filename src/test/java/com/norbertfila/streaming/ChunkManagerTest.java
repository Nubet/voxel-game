package com.norbertfila.streaming;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.norbertfila.generation.ChunkData;
import com.norbertfila.generation.HillsGenerator;
import com.norbertfila.generation.TerrainConfig;
import com.norbertfila.generation.TerrainGenerator;
import com.norbertfila.generation.TerrainSource;
import com.norbertfila.generation.WorldGenerator;
import com.norbertfila.meshing.ChunkMesh;
import com.norbertfila.meshing.WaterMesher;
import com.norbertfila.player.PlayerController;
import com.norbertfila.player.PlayerState;
import com.norbertfila.player.TeleportController;
import com.norbertfila.render.UploadQueue;
import com.norbertfila.world.BlockId;
import com.norbertfila.world.BlockPos;
import com.norbertfila.world.Chunk;
import com.norbertfila.world.ChunkPos;
import com.norbertfila.world.Coordinates;
import com.norbertfila.world.World;
import com.norbertfila.world.WorldEdit;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ChunkManagerTest {
    @Test
    void teleportDestinationGetsFreedGenerationSlotsBeforeNear32VisualBacklog() throws Exception {
        var world = new World();
        var center = new ChunkPos(0, 24, 0);
        var teleports = new TeleportController();
        var destination = new PlayerState.Position(4096.5, 85, -2048.5);
        assertTrue(teleports.request(destination, 0));
        var required = teleports.requiredChunks();
        assertEquals(1, required.size());
        var demand = new ViewDemand(32, 0, 15, ViewDemand.Shape.SQUARE);
        try (var manager = new ChunkManager(world, emptyGenerator(), demand)) {
            manager.update(center);
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (manager.metrics().generationCompleted() < 128) {
                assertTrue(System.nanoTime() < deadline, "Initial generation queue did not fill");
                Thread.sleep(1);
            }
            assertEquals(128, manager.metrics().generationOutstanding());
            assertFalse(manager.ensureCollisionChunks(required));
            while (manager.metrics().generatedResults() < 129) {
                assertTrue(System.nanoTime() < deadline, "Generation results did not arrive");
                manager.ensureCollisionChunks(required);
                manager.update(center);
                manager.processResults(1, 0);
                Thread.sleep(1);
            }
            assertTrue(
                    required.stream().allMatch(manager::readyForPlayer), "Visual refills starved teleport generation");
            var player = new PlayerController();
            assertFalse(teleports
                    .update(world, player, manager::readyForPlayer, 1)
                    .orElseThrow()
                    .error());
            assertEquals(destination, player.state().position());
            assertTrue(world.residentCount() < demand.size());
        }
    }

    @Test
    void resultIntakeRefillsGenerationWithoutAnotherDemandUpdate() throws Exception {
        World world = new World();
        ViewDemand demand = new ViewDemand(6, 0, 0, ViewDemand.Shape.SQUARE);
        try (ChunkManager manager = new ChunkManager(world, emptyGenerator(), demand)) {
            manager.update(new ChunkPos(0, 0, 0));
            assertTrue(manager.metrics().generationOutstanding() < demand.size());
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (world.residentCount() < demand.size()) {
                assertTrue(System.nanoTime() < deadline, "Generation stopped after the first admitted batch");
                manager.processResults(ChunkManager.RESULTS_PER_UPDATE, 0);
                assertTrue(manager.metrics().generationOutstanding() <= 128);
                Thread.sleep(1);
            }
            assertTrue(demand.requested().stream().allMatch(world::hasChunk));
        }
    }

    @ParameterizedTest
    @CsvSource({"0,0,false", "-1,-1,false", "0,0,true", "-1,-1,true"})
    void reloadsPlacedAndRemovedBlocksBeforeMeshing(int chunkX, int chunkZ, boolean perlin) {
        World world = new World();
        TerrainSource generator = perlin ? new TerrainGenerator(0, TerrainConfig.defaults()) : new HillsGenerator();
        int removeX = chunkX * Chunk.SIZE + 3;
        int removeZ = chunkZ * Chunk.SIZE + 4;
        int placeX = chunkX * Chunk.SIZE + 5;
        int placeZ = chunkZ * Chunk.SIZE + 6;
        BlockPos removed =
                new BlockPos(removeX, generator.sample(removeX, removeZ).surfaceHeight(), removeZ);
        BlockPos placed = new BlockPos(placeX, generator.sample(placeX, placeZ).surfaceHeight() + 1, placeZ);
        ChunkPos center = Coordinates.worldToChunk(removed);
        assertEquals(center, Coordinates.worldToChunk(placed));
        try (ChunkManager manager = new ChunkManager(
                world, generator, new ViewDemand(0, center.y(), center.y(), ViewDemand.Shape.SQUARE))) {
            manager.update(center);
            assertTrue(manager.markUploaded(awaitMesh(manager).meshes().get(0)));
            WorldEdit edits = new WorldEdit(world, 8);
            manager.requestRemesh(edits.setBlock(removed, BlockId.AIR));
            manager.requestRemesh(edits.setBlock(placed, BlockId.STONE));
            var editedMesh = awaitMesh(manager).meshes().get(0);
            assertTrue(manager.markUploaded(editedMesh));
            var deltas = world.changes().changes();
            world.changes().drainDirtyTiles();

            manager.update(new ChunkPos(chunkX + 10, center.y(), chunkZ));
            assertFalse(world.hasChunk(center));
            manager.update(center);
            var reloadedMesh = awaitMesh(manager).meshes().get(0);

            Chunk reloaded = world.getChunk(center);
            BlockPos localRemoved = Coordinates.worldToLocal(removed);
            BlockPos localPlaced = Coordinates.worldToLocal(placed);
            assertEquals(BlockId.AIR, reloaded.get(localRemoved.x(), localRemoved.y(), localRemoved.z()));
            assertEquals(BlockId.STONE, reloaded.get(localPlaced.x(), localPlaced.y(), localPlaced.z()));
            assertFalse(world.isSolid(removed));
            assertTrue(world.isSolid(placed));
            assertArrayEquals(
                    editedMesh.mesh().solid().records(),
                    reloadedMesh.mesh().solid().records());
            assertEquals(2, reloadedMesh.dataRevision());
            assertEquals(reloaded.revision(), reloadedMesh.dataRevision());
            assertTrue(reloadedMesh.token() != editedMesh.token());
            assertFalse(manager.markUploaded(editedMesh));
            assertTrue(manager.markUploaded(reloadedMesh));
            assertEquals(deltas, world.changes().changes());
            assertTrue(world.changes().dirtyTiles().isEmpty());
        }
    }

    @Test
    void rejectsAnUploadEditedWhileQueuedAndIgnoresItsLateAcknowledgements() {
        World world = new World();
        try (ChunkManager manager =
                new ChunkManager(world, emptyGenerator(), new ViewDemand(0, 0, 0, ViewDemand.Shape.SQUARE))) {
            ChunkPos center = new ChunkPos(0, 0, 0);
            manager.update(center);
            var stale = awaitMesh(manager).meshes().get(0);
            UploadQueue queue = new UploadQueue();
            queue.enqueue(stale);
            manager.requestRemesh(new WorldEdit(world, 8).setBlock(new BlockPos(1, 1, 1), BlockId.STONE));

            assertFalse(manager.isCurrentMesh(stale));
            assertNull(queue.poll(Long.MAX_VALUE, true, manager::isCurrentMesh));
            assertEquals(0, queue.size());
            assertFalse(manager.markUploaded(stale));
            assertTrue(manager.rejectUpload(stale));
            assertFalse(manager.rejectUpload(stale));
            var latest = awaitMesh(manager).meshes().get(0);
            assertFalse(manager.markUploaded(stale));
            assertFalse(manager.rejectUpload(stale));
            assertTrue(manager.isCurrentMesh(latest));
            assertEquals(1, latest.dataRevision());
            assertEquals(1, latest.meshDependencyRevision());
            assertTrue(manager.markUploaded(latest));
            assertFalse(manager.rejectUpload(latest));
            assertFalse(manager.markUploaded(latest));
        }
    }

    @Test
    void airNeighborsDoNotCancelAnEmptyMeshWaitingForUpload() throws Exception {
        var world = new World();
        var center = new ChunkPos(0, 0, 0);
        try (var manager =
                new ChunkManager(world, emptyGenerator(), new ViewDemand(0, 0, 0, ViewDemand.Shape.SQUARE))) {
            manager.update(center);
            var first = awaitMesh(manager).meshes().getFirst();
            manager.update(new ChunkPos(1, 0, 0));
            manager.awaitGeneration(Duration.ofSeconds(5));
            assertTrue(world.hasChunk(new ChunkPos(1, 0, 0)));
            assertTrue(manager.markUploaded(first));
            assertEquals(0, world.getChunk(center).meshDependencyRevision());
            assertEquals(0, manager.metrics().pendingRemesh());
        }
    }

    @Test
    void neighborChangesInvalidateQueuedGeometryWithoutChangingItsDataRevision() {
        World world = new World();
        try (ChunkManager manager =
                new ChunkManager(world, emptyGenerator(), new ViewDemand(0, 0, 0, ViewDemand.Shape.SQUARE))) {
            ChunkPos center = new ChunkPos(0, 0, 0);
            manager.update(center);
            assertTrue(manager.markUploaded(awaitMesh(manager).meshes().get(0)));
            manager.requestRemesh(new WorldEdit(world, 8).setBlock(new BlockPos(15, 1, 1), BlockId.STONE));
            var beforeNeighbor = awaitMesh(manager).meshes().get(0);
            assertEquals(6, beforeNeighbor.mesh().solid().quadCount());
            Chunk neighbor = new Chunk();
            neighbor.set(0, 1, 1, BlockId.STONE);
            world.putChunk(new ChunkPos(1, 0, 0), neighbor);

            assertFalse(manager.isCurrentMesh(beforeNeighbor));
            assertTrue(manager.rejectUpload(beforeNeighbor));
            var hiddenFace = awaitMesh(manager).meshes().get(0);
            assertEquals(beforeNeighbor.dataRevision(), hiddenFace.dataRevision());
            assertTrue(hiddenFace.meshDependencyRevision() > beforeNeighbor.meshDependencyRevision());
            assertEquals(5, hiddenFace.mesh().solid().quadCount());

            new WorldEdit(world, 8).setBlock(new BlockPos(16, 1, 1), BlockId.AIR);
            assertFalse(manager.isCurrentMesh(hiddenFace));
            assertTrue(manager.rejectUpload(hiddenFace));
            var restoredFace = awaitMesh(manager).meshes().get(0);
            assertEquals(hiddenFace.dataRevision(), restoredFace.dataRevision());
            assertEquals(6, restoredFace.mesh().solid().quadCount());
            assertTrue(manager.markUploaded(restoredFace));
        }
    }

    @Test
    void staleUploadCannotAcknowledgeARegeneratedChunkAtTheSamePosition() {
        try (ChunkManager manager =
                new ChunkManager(new World(), emptyGenerator(), new ViewDemand(0, 0, 0, ViewDemand.Shape.SQUARE))) {
            ChunkPos center = new ChunkPos(0, 0, 0);
            manager.update(center);
            var stale = awaitMesh(manager).meshes().get(0);
            manager.update(new ChunkPos(10, 0, 0));
            assertFalse(manager.isCurrentMesh(stale));
            manager.update(center);
            var latest = awaitMesh(manager).meshes().get(0);
            assertEquals(stale.meshRevision(), latest.meshRevision());
            assertTrue(stale.token() != latest.token());
            assertFalse(manager.markUploaded(stale));
            assertFalse(manager.rejectUpload(stale));
            assertTrue(manager.isCurrentMesh(latest));
            assertTrue(manager.markUploaded(latest));
        }
    }

    @Test
    void neighborArrivalInvalidatesAnInFlightCpuResultWithoutEditingItsData() throws Exception {
        World world = new World();
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        WaterMesher mesher = new WaterMesher();
        try (ChunkManager manager = new ChunkManager(
                world,
                emptyGenerator(),
                (snapshot, neighborhood, x, y, z, parts) -> {
                    if (calls.incrementAndGet() == 1) {
                        started.countDown();
                        try {
                            if (!release.await(2, TimeUnit.SECONDS))
                                throw new AssertionError("Worker release timed out");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(interrupted);
                        }
                    }
                    return mesher.mesh(snapshot, neighborhood, x, y, z, parts);
                },
                new ViewDemand(0, 0, 0, ViewDemand.Shape.SQUARE))) {
            manager.update(new ChunkPos(0, 0, 0));
            long deadline = System.nanoTime() + Duration.ofSeconds(1).toNanos();
            while (started.getCount() != 0 && System.nanoTime() < deadline) {
                manager.processResults();
                Thread.sleep(1);
            }
            assertEquals(0, started.getCount());
            world.putChunk(new ChunkPos(1, 0, 0), new Chunk());
            release.countDown();
            var latest = awaitMesh(manager).meshes().get(0);
            assertEquals(0, latest.dataRevision());
            assertEquals(1, latest.meshDependencyRevision());
            assertEquals(2, calls.get());
            assertTrue(manager.markUploaded(latest));
        } finally {
            release.countDown();
        }
    }

    @Test
    void coalescesTenThousandEditsIntoOneLatestMeshWithoutMeshingOnCallerThread() {
        World world = new World();
        AtomicInteger calls = new AtomicInteger();
        Thread owner = Thread.currentThread();
        WaterMesher mesher = new WaterMesher();
        try (ChunkManager manager = new ChunkManager(
                world,
                emptyGenerator(),
                (snapshot, neighborhood, x, y, z, parts) -> {
                    assertFalse(Thread.currentThread() == owner);
                    calls.incrementAndGet();
                    return mesher.mesh(snapshot, neighborhood, x, y, z, parts);
                },
                new ViewDemand(0, 0, 0, ViewDemand.Shape.SQUARE))) {
            ChunkPos center = new ChunkPos(0, 0, 0);
            manager.update(center);
            assertTrue(manager.markUploaded(awaitMesh(manager).meshes().get(0)));
            int initialCalls = calls.get();
            WorldEdit edits = new WorldEdit(world, 8);
            BlockPos position = new BlockPos(1, 1, 1);

            for (int index = 0; index < 10_000; index++)
                manager.requestRemesh(edits.setBlock(position, index % 2 == 0 ? BlockId.STONE : BlockId.DIRT));

            assertEquals(initialCalls, calls.get());
            var result = awaitMesh(manager).meshes().get(0);
            var neighborhood = world.blockNeighborhood(center);
            assertArrayEquals(
                    mesher.mesh(neighborhood.center(), neighborhood, 0, 0, 0, ChunkMesh.ALL)
                            .solid()
                            .records(),
                    result.mesh().solid().records());
            assertEquals(initialCalls + 1, calls.get());
            assertEquals(10_000, world.getChunk(center).revision());
            assertTrue(manager.markUploaded(result));
            manager.requestRemesh(edits.setBlock(position, BlockId.DIRT));
            manager.requestRemesh(edits.setBlock(new BlockPos(16, 0, 0), BlockId.STONE));
            manager.processResults();
            assertEquals(initialCalls + 1, calls.get());
            assertEquals(1, world.residentCount());
        }
    }

    @Test
    void coalescesEditsWhileWorkerUsesAnImmutableOldSnapshot() throws Exception {
        World world = new World();
        AtomicInteger calls = new AtomicInteger();
        AtomicBoolean blockNext = new AtomicBoolean();
        AtomicReference<com.norbertfila.world.ChunkSnapshot> blockedSnapshot = new AtomicReference<>();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        WaterMesher mesher = new WaterMesher();
        try (ChunkManager manager = new ChunkManager(
                world,
                emptyGenerator(),
                (snapshot, neighborhood, x, y, z, parts) -> {
                    calls.incrementAndGet();
                    if (blockNext.getAndSet(false)) {
                        blockedSnapshot.set(snapshot);
                        started.countDown();
                        try {
                            if (!release.await(2, TimeUnit.SECONDS))
                                throw new AssertionError("Worker release timed out");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(interrupted);
                        }
                    }
                    return mesher.mesh(snapshot, neighborhood, x, y, z, parts);
                },
                new ViewDemand(0, 0, 0, ViewDemand.Shape.SQUARE))) {
            ChunkPos center = new ChunkPos(0, 0, 0);
            manager.update(center);
            assertTrue(manager.markUploaded(awaitMesh(manager).meshes().get(0)));
            WorldEdit edits = new WorldEdit(world, 8);
            BlockPos position = new BlockPos(1, 1, 1);
            blockNext.set(true);
            manager.requestRemesh(edits.setBlock(position, BlockId.STONE));
            manager.processResults();
            assertTrue(started.await(1, TimeUnit.SECONDS));
            try {
                for (int index = 0; index < 20; index++) {
                    manager.requestRemesh(edits.setBlock(position, index % 2 == 0 ? BlockId.GRASS : BlockId.DIRT));
                    manager.processResults();
                }
                assertEquals(BlockId.STONE, blockedSnapshot.get().get(1, 1, 1));
                assertEquals(2, calls.get());
            } finally {
                release.countDown();
            }
            var result = awaitMesh(manager).meshes().get(0);
            var neighborhood = world.blockNeighborhood(center);
            assertArrayEquals(
                    mesher.mesh(neighborhood.center(), neighborhood, 0, 0, 0, ChunkMesh.ALL)
                            .solid()
                            .records(),
                    result.mesh().solid().records());
            assertEquals(3, calls.get());
            assertTrue(manager.markUploaded(result));
        } finally {
            release.countDown();
        }
    }

    @Test
    void queuesOnlyResidentChunksForACornerEdit() {
        World world = new World();
        AtomicInteger calls = new AtomicInteger();
        WaterMesher mesher = new WaterMesher();
        try (ChunkManager manager = new ChunkManager(
                world,
                emptyGenerator(),
                (snapshot, neighborhood, x, y, z, parts) -> {
                    calls.incrementAndGet();
                    return mesher.mesh(snapshot, neighborhood, x, y, z, parts);
                },
                new ViewDemand(0, 0, 0, ViewDemand.Shape.SQUARE))) {
            ChunkPos center = new ChunkPos(0, 0, 0);
            manager.update(center);
            assertTrue(manager.markUploaded(awaitMesh(manager).meshes().get(0)));
            var change = new WorldEdit(world, 8).setBlock(new BlockPos(15, 15, 15), BlockId.STONE);
            assertEquals(8, change.dirtyChunks().size());
            manager.requestRemesh(change);
            var result = awaitMesh(manager).meshes();
            assertEquals(1, result.size());
            assertEquals(center, result.get(0).position());
            assertEquals(6, result.get(0).mesh().solid().quadCount());
            assertEquals(2, calls.get());
            assertEquals(1, world.residentCount());
        }
    }

    @Test
    void loadsSpawnAndPublishesCompleteTerrainAfterDistanceChanges() throws Exception {
        World world = new World();
        ViewDemand demand = new ViewDemand(4, -1, 1, ViewDemand.Shape.SQUARE);
        ChunkPos center = new ChunkPos(0, 0, 0);
        var uploaded = new java.util.HashMap<ChunkPos, ChunkManager.MeshResult>();
        try (ChunkManager manager = new ChunkManager(world, new HillsGenerator(), demand)) {
            for (int radius : new int[] {4, 6, 16, 2, 5}) {
                manager.setRenderDistance(radius);
                long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
                int quietUpdates = 0;
                while (quietUpdates < 20 && System.nanoTime() < deadline) {
                    var update = manager.update(center);
                    update.evicted().forEach(uploaded::remove);
                    var processed = manager.processResults();
                    for (var mesh : processed.meshes()) {
                        assertTrue(manager.markUploaded(mesh));
                        uploaded.put(mesh.position(), mesh);
                    }
                    if (processed.generated() == 0
                            && processed.meshes().isEmpty()
                            && demand.requested().stream().allMatch(uploaded::containsKey)) quietUpdates++;
                    else quietUpdates = 0;
                    Thread.sleep(2);
                }
                assertEquals(20, quietUpdates, "Streaming did not settle for radius " + radius);
                assertTrue(manager.readyForPlayer(center), "Spawn chunk missing");
                var spawn = new com.norbertfila.player.SpawnResolver(new HillsGenerator()).resolve(0, 0);
                assertTrue(world.isSolid(new com.norbertfila.world.BlockPos(0, (int) spawn.y() - 1, 0)));
                assertFalse(world.isSolid(new com.norbertfila.world.BlockPos(0, (int) spawn.y(), 0)));
                WaterMesher mesher = new WaterMesher();
                for (ChunkPos position : demand.requested()) {
                    var neighborhood = world.blockNeighborhood(position);
                    var expected = mesher.mesh(
                                    neighborhood.center(),
                                    neighborhood,
                                    position.x(),
                                    position.y(),
                                    position.z(),
                                    ChunkMesh.ALL)
                            .solid();
                    assertArrayEquals(
                            expected.records(),
                            uploaded.get(position).mesh().solid().records(),
                            "Outdated terrain at " + position);
                }
            }
        }
    }

    @Test
    void generatesMissingChunksOnceAndKeepsExistingChunks() {
        List<ChunkPos> generated = new ArrayList<>();
        World world = new World();
        ViewDemand demand = new ViewDemand(0, 0, 0, ViewDemand.Shape.SQUARE);
        ChunkManager manager = new ChunkManager(
                world,
                new WorldGenerator() {
                    @Override
                    public long seed() {
                        return 0;
                    }

                    @Override
                    public int generatorVersion() {
                        return 1;
                    }

                    @Override
                    public ChunkData generate(ChunkPos position) {
                        generated.add(position);
                        return emptyData(position);
                    }
                },
                demand);

        ChunkManager.UpdateResult first = manager.update(new ChunkPos(-1, 0, -1));
        await(manager);
        ChunkManager.UpdateResult same = manager.update(new ChunkPos(-1, 0, -1));
        ChunkManager.UpdateResult next = manager.update(new ChunkPos(0, 0, -1));
        await(manager);

        assertEquals(1, first.scheduled());
        assertEquals(0, same.scheduled());
        assertEquals(1, next.scheduled());
        assertEquals(Set.of(new ChunkPos(-1, 0, -1), new ChunkPos(0, 0, -1)), new HashSet<>(generated));
        assertEquals(2, manager.residentPositions().size());
        assertTrue(world.hasChunk(new ChunkPos(-1, 0, -1)));
        assertFalse(world.isChunkRequested(new ChunkPos(-1, 0, -1)));
        manager.close();
    }

    @Test
    void residentPositionsHaveDeterministicOrder() {
        World world = new World();
        ViewDemand demand = new ViewDemand(1, -1, 1, ViewDemand.Shape.SQUARE);
        ChunkManager manager = new ChunkManager(world, emptyGenerator(), demand);

        ChunkManager.UpdateResult result = manager.update(new ChunkPos(0, 0, 0));
        await(manager);

        assertEquals(27, result.scheduled());
        assertEquals(new ChunkPos(-1, -1, -1), manager.residentPositions().get(0));
        assertEquals(new ChunkPos(1, 1, 1), manager.residentPositions().get(26));
        manager.close();
    }

    @Test
    void hysteresisUnloadingKeepsResidentCountBounded() {
        World world = new World();
        ViewDemand demand = new ViewDemand(0, 0, 0, ViewDemand.Shape.SQUARE);
        ChunkManager manager = new ChunkManager(world, emptyGenerator(), demand);

        manager.update(new ChunkPos(0, 0, 0));
        await(manager);
        ChunkPos away = new ChunkPos(ChunkManager.UNLOAD_MARGIN + 1, 0, 0);
        assertTrue(manager.update(new ChunkPos(ChunkManager.UNLOAD_MARGIN, 0, 0))
                .evicted()
                .isEmpty());
        await(manager);
        ChunkManager.UpdateResult moved = manager.update(away);
        await(manager);
        ChunkManager.UpdateResult steady = manager.update(away);

        assertEquals(List.of(new ChunkPos(0, 0, 0)), moved.evicted());
        assertEquals(1, moved.scheduled());
        assertEquals(2, manager.residentCount());
        assertTrue(steady.evicted().isEmpty());
        assertEquals(0, steady.generated());
        manager.close();
    }

    @Test
    void supportsSeparateLoadAndUnloadRadius() {
        World world = new World();
        ViewDemand demand = new ViewDemand(1, 0, 0, ViewDemand.Shape.SQUARE);
        ChunkManager manager = new ChunkManager(world, emptyGenerator(), demand, 3);

        assertEquals(1, manager.loadRadius());
        assertEquals(3, manager.unloadRadius());
        manager.close();
    }

    @Test
    void publishesGeneratedChunkMeshWithCurrentRevision() {
        ChunkManager manager =
                new ChunkManager(new World(), emptyGenerator(), new ViewDemand(0, 0, 0, ViewDemand.Shape.SQUARE));
        manager.update(new ChunkPos(0, 0, 0));

        ChunkManager.ProcessResult result = awaitMesh(manager);

        assertEquals(1, result.generated());
        assertEquals(1, result.meshes().size());
        ChunkManager.MeshResult mesh = result.meshes().get(0);
        assertEquals(new ChunkPos(0, 0, 0), mesh.position());
        manager.markUploaded(mesh);
        manager.close();
    }

    @Test
    void workerFailureIsDiscardedWithoutLeavingAResidentChunk() {
        WorldGenerator failing = new WorldGenerator() {
            @Override
            public long seed() {
                return 0;
            }

            @Override
            public int generatorVersion() {
                return 1;
            }

            @Override
            public ChunkData generate(ChunkPos position) {
                throw new IllegalStateException("test generation failure");
            }
        };
        ChunkManager manager = new ChunkManager(new World(), failing, new ViewDemand(0, 0, 0, ViewDemand.Shape.SQUARE));

        manager.update(new ChunkPos(0, 0, 0));
        await(manager);

        assertEquals(0, manager.residentCount());
        manager.close();
    }

    @Test
    void retriesMeshAfterUploadFailure() {
        ChunkManager manager =
                new ChunkManager(new World(), emptyGenerator(), new ViewDemand(0, 0, 0, ViewDemand.Shape.SQUARE));
        manager.update(new ChunkPos(0, 0, 0));

        ChunkManager.MeshResult first = awaitMesh(manager).meshes().get(0);
        assertTrue(manager.rejectUpload(first));

        ChunkManager.MeshResult retry = awaitMesh(manager).meshes().get(0);
        assertEquals(first.position(), retry.position());
        assertTrue(retry.meshRevision() > first.meshRevision());
        manager.close();
    }

    private static void await(ChunkManager manager) {
        try {
            manager.awaitGeneration(Duration.ofSeconds(2));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    @ParameterizedTest
    @CsvSource({"SQUARE", "CIRCLE"})
    void incrementalStreamingMatchesFullDemandAfterMovesAndTeleports(ViewDemand.Shape shape) throws Exception {
        World world = new World();
        ViewDemand demand = new ViewDemand(3, -1, 1, shape);
        ChunkPos[] path = {
            new ChunkPos(0, 0, 0),
            new ChunkPos(1, 0, 0),
            new ChunkPos(1, 1, -1),
            new ChunkPos(-1, 0, -2),
            new ChunkPos(-30, 0, 25),
            new ChunkPos(-29, -1, 25)
        };
        try (ChunkManager manager = new ChunkManager(world, new HillsGenerator(), demand)) {
            for (ChunkPos center : path) {
                long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
                do {
                    assertTrue(System.nanoTime() < deadline, "Demand not loaded around " + center);
                    manager.update(center);
                    manager.processResults().meshes().forEach(manager::markUploaded);
                    Thread.sleep(1);
                } while (!demand.requested().stream().allMatch(world::hasChunk));
                for (ChunkPos resident : world.residentPositions()) {
                    long dx = resident.x() - center.x(), dz = resident.z() - center.z();
                    int unload = manager.unloadRadius();
                    boolean inside = shape == ViewDemand.Shape.SQUARE
                            ? Math.abs(dx) <= unload && Math.abs(dz) <= unload
                            : dx * dx + dz * dz <= (long) unload * unload;
                    assertTrue(inside, resident + " stayed resident around " + center);
                }
                var idle = manager.update(center);
                assertEquals(0, idle.scheduled());
                assertTrue(idle.evicted().isEmpty());
            }
        }
    }

    @Test
    void residencySnapshotIsReusedUntilAChunkLoadsOrUnloads() throws Exception {
        World world = new World();
        ChunkPos origin = new ChunkPos(0, 0, 0);
        try (ChunkManager manager =
                new ChunkManager(world, new HillsGenerator(), new ViewDemand(0, 0, 0, ViewDemand.Shape.SQUARE))) {
            assertEquals(ChunkResidency.EMPTY, manager.residency());
            manager.update(origin);
            manager.awaitGeneration(Duration.ofSeconds(5));
            var loaded = manager.residency();
            assertEquals(1, loaded.size());
            manager.update(origin);
            manager.processResults();
            assertSame(loaded, manager.residency());

            manager.update(new ChunkPos(5, 0, 0));
            var away = manager.residency();
            var removed = new ArrayList<ChunkPos>();
            away.forEachRemovedSince(loaded, removed::add);
            assertEquals(List.of(origin), removed);
            manager.awaitGeneration(Duration.ofSeconds(5));
            manager.residency().forEachRemovedSince(away, removed::add);
            assertEquals(List.of(origin), removed, "Loading a new chunk must not evict an existing mesh");

            manager.update(origin);
            manager.awaitGeneration(Duration.ofSeconds(5));
            removed.clear();
            manager.residency().forEachRemovedSince(loaded, removed::add);
            assertEquals(List.of(origin), removed, "A skipped eviction must still invalidate the original mesh");
        }
    }

    @Test
    void enclosedUniformStoneMeshesEmptyButExposedStoneGetsFaces() throws Exception {
        World world = new World();
        WorldGenerator stone = new WorldGenerator() {
            @Override
            public long seed() {
                return 0;
            }

            @Override
            public int generatorVersion() {
                return 1;
            }

            @Override
            public ChunkData generate(ChunkPos position) {
                return ChunkData.uniform(position, BlockId.STONE);
            }
        };
        ChunkPos center = new ChunkPos(0, 0, 0);
        try (ChunkManager manager = new ChunkManager(world, stone, new ViewDemand(1, -1, 1, ViewDemand.Shape.SQUARE))) {
            var meshes = new java.util.HashMap<ChunkPos, ChunkManager.MeshResult>();
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (meshes.size() < 27
                    || manager.metrics().meshOutstanding() > 0
                    || manager.metrics().pendingRemesh() > 0) {
                assertTrue(System.nanoTime() < deadline, "Stone block did not settle");
                manager.update(center);
                for (var mesh : manager.processResults().meshes()) {
                    assertTrue(manager.markUploaded(mesh));
                    meshes.put(mesh.position(), mesh);
                }
                Thread.sleep(1);
            }
            assertEquals(0, meshes.get(center).mesh().quadCount(), "enclosed stone must have no faces");
            assertTrue(meshes.get(new ChunkPos(1, 0, 0)).mesh().quadCount() > 0, "edge stone borders unloaded space");

            manager.requestRemesh(new WorldEdit(world, 8).setBlock(new BlockPos(16, 8, 8), BlockId.AIR));
            ChunkManager.MeshResult opened = null;
            deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (opened == null) {
                assertTrue(System.nanoTime() < deadline, "Edited neighbor was not remeshed");
                manager.update(center);
                for (var mesh : manager.processResults().meshes()) {
                    manager.markUploaded(mesh);
                    if (mesh.position().equals(center) && mesh.mesh().quadCount() > 0) opened = mesh;
                }
                Thread.sleep(1);
            }
            assertEquals(
                    1, opened.mesh().solid().quadCount(), "only the face toward the removed block becomes visible");
        }
    }

    @Test
    void skipsNewAirExceptTheFirstViewButStillUploadsEditsAndClears() throws Exception {
        var world = new World();
        var view = new ChunkPos(0, 0, 0);
        var demand = new ViewDemand(0, 0, 1, ViewDemand.Shape.SQUARE);
        try (var manager = new ChunkManager(world, emptyGenerator(), demand)) {
            manager.skipEmptyInitialUploadsExcept(view);
            manager.update(view);
            assertEquals(2, manager.awaitGeneration(Duration.ofSeconds(2)));
            assertEquals(1, manager.metrics().acceptedRemeshes());
            assertEquals(1, manager.metrics().emptySections());
            assertEquals(0, manager.metrics().visibleLatency().count());
            var first = awaitMesh(manager).meshes().getFirst();
            assertEquals(view, first.position());
            assertFalse(manager.coverage().drawn(0, 0));
            assertTrue(manager.markUploaded(first));
            assertTrue(manager.coverage().drawn(0, 0));
            assertEquals(1, manager.metrics().visibleLatency().count());

            var edit = new WorldEdit(world, 8);
            var position = new BlockPos(8, 24, 8);
            manager.requestRemesh(edit.setBlock(position, BlockId.STONE));
            var filled = awaitMesh(manager).meshes().getFirst();
            assertEquals(new ChunkPos(0, 1, 0), filled.position());
            assertEquals(6, filled.mesh().quadCount());
            assertTrue(manager.markUploaded(filled));
            manager.requestRemesh(edit.setBlock(position, BlockId.AIR));
            var cleared = awaitMesh(manager).meshes().getFirst();
            assertEquals(filled.position(), cleared.position());
            assertEquals(ChunkMesh.ALL, cleared.mesh().parts());
            assertEquals(0, cleared.mesh().quadCount());
            assertTrue(manager.markUploaded(cleared));
            assertTrue(manager.coverage().drawn(0, 0));
            assertEquals(1, manager.metrics().emptySections());
            assertEquals(1, manager.metrics().visibleLatency().count());

            manager.update(new ChunkPos(100, 0, 0));
            manager.awaitGeneration(Duration.ofSeconds(2));
            assertFalse(manager.coverage().drawn(0, 0));
            assertTrue(manager.coverage().drawn(100, 0));
            assertEquals(0, manager.metrics().meshOutstanding());
            assertEquals(3, manager.metrics().emptySections());
        }
    }

    @Test
    void publishesOnlyCompletedColumnsAndKeepsOlderCoverageImmutable() throws Exception {
        var demand = new ViewDemand(1, -1, 1, ViewDemand.Shape.SQUARE);
        var center = new ChunkPos(-3, 0, 7);
        try (var manager = new ChunkManager(new World(), emptyGenerator(), demand)) {
            manager.update(center);
            var empty = manager.coverage();
            assertEquals(27, manager.awaitGeneration(Duration.ofSeconds(2)));
            var columns = new int[9];
            int uploaded = 0;
            while (uploaded < 27) {
                for (var mesh : awaitMesh(manager).meshes()) {
                    var before = manager.coverage();
                    var pos = mesh.position();
                    assertTrue(manager.markUploaded(mesh));
                    var after = manager.coverage();
                    int column = (pos.z() - center.z() + 1) * 3 + pos.x() - center.x() + 1;
                    if (++columns[column] < 3) {
                        assertSame(before, after);
                    } else {
                        assertFalse(before.drawn(pos.x(), pos.z()));
                        assertTrue(after.drawn(pos.x(), pos.z()));
                        assertTrue(after.revision() > before.revision());
                    }
                    uploaded++;
                }
            }

            var full = manager.coverage();
            manager.update(new ChunkPos(20, 0, 11));
            for (int z = 6; z <= 8; z++) {
                for (int x = -4; x <= -2; x++) {
                    assertFalse(empty.drawn(x, z));
                    assertTrue(full.drawn(x, z));
                    assertFalse(manager.coverage().drawn(x, z));
                }
            }
        }
    }

    @Test
    void columnCountsAsDrawnOnlyOnceEverySectionIsUploadedAndStopsAfterEviction() {
        try (ChunkManager manager =
                new ChunkManager(new World(), emptyGenerator(), new ViewDemand(0, 0, 1, ViewDemand.Shape.SQUARE))) {
            manager.update(new ChunkPos(0, 0, 0));
            var first = awaitMesh(manager).meshes();
            assertFalse(manager.coverage().drawn(0, 0));
            assertTrue(manager.markUploaded(first.get(0)));
            if (first.size() > 1) assertTrue(manager.markUploaded(first.get(1)));
            else {
                assertFalse(manager.coverage().drawn(0, 0), "one of two sections uploaded");
                assertTrue(manager.markUploaded(awaitMesh(manager).meshes().get(0)));
            }
            var drawn = manager.coverage();
            assertTrue(drawn.drawn(0, 0));
            assertFalse(drawn.drawn(1, 0));
            assertSame(drawn, manager.coverage(), "unchanged coverage is not rebuilt");

            manager.update(new ChunkPos(100, 0, 0));
            assertFalse(manager.coverage().drawn(0, 0));
        }
    }

    private static ChunkManager.ProcessResult awaitMesh(ChunkManager manager) {
        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        int generated = 0;
        while (System.nanoTime() < deadline) {
            ChunkManager.ProcessResult result = manager.processResults();
            generated += result.generated();
            if (!result.meshes().isEmpty()) {
                return new ChunkManager.ProcessResult(generated, result.meshes(), result.discarded());
            }
            Thread.yield();
        }
        throw new AssertionError("Chunk mesh was not published");
    }

    private static WorldGenerator emptyGenerator() {
        return new WorldGenerator() {
            @Override
            public long seed() {
                return 0;
            }

            @Override
            public int generatorVersion() {
                return 1;
            }

            @Override
            public ChunkData generate(ChunkPos position) {
                return emptyData(position);
            }
        };
    }

    private static ChunkData emptyData(ChunkPos position) {
        return new ChunkData(position, new byte[ChunkData.BLOCK_COUNT]);
    }
}
