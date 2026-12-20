package com.norbertfila.player;

import static org.junit.jupiter.api.Assertions.*;

import com.norbertfila.generation.*;
import com.norbertfila.world.*;
import org.junit.jupiter.api.Test;

class WaterSpawnTest {
    @Test
    void findsDeterministicDryClearSpawnsNearFloodedCoordinatesForSeveralSeeds() {
        long[] seeds = {0, 42, -7, 1234};
        for (int i = 0; i < seeds.length; i++) {
            TerrainGenerator terrain = new TerrainGenerator(seeds[i], TerrainConfig.defaults());
            int[] wet = wetShore(terrain);
            assertTrue(terrain.sample(wet[0], wet[1]).flooded());
            SpawnResolver resolver = new SpawnResolver(terrain);
            var spawn = resolver.resolve(wet[0], wet[1]);
            assertEquals(spawn, resolver.resolve(wet[0], wet[1]));
            int x = (int) Math.floor(spawn.x()), z = (int) Math.floor(spawn.z());
            assertFalse(terrain.sample(x, z).flooded());
            assertTrue(Math.abs((long) x - wet[0]) <= 1024 && Math.abs((long) z - wet[1]) <= 1024);
            int feetY = (int) spawn.y();
            assertTrue(BlockRegistry.DEFAULT.isCollidable(block(terrain, x, feetY - 1, z)));
            byte cover = block(terrain, x, feetY, z);
            assertTrue(cover == BlockId.AIR || cover == BlockId.SNOW_LAYER);
            double coverHeight = cover == BlockId.SNOW_LAYER
                    ? BlockRegistry.DEFAULT.definition(cover).model().maxY()
                    : 0;
            assertEquals(feetY + coverHeight, spawn.y());
            assertEquals(BlockId.AIR, block(terrain, x, feetY + 1, z));
        }
    }

    private static int[] wetShore(TerrainSource terrain) {
        for (int z = -2048; z <= 2048; z += 32)
            for (int x = -2048; x <= 2048; x += 16)
                if (terrain.sample(x, z).flooded() && !terrain.sample(x + 32, z).flooded()) return new int[] {x, z};
        throw new AssertionError("No wet shore found");
    }

    @Test
    void groundAtTheWaterLevelIsDryButEntirelyFloodedTerrainFailsBoundedly() {
        TerrainSource dry = flat(8, 8);
        assertEquals(new PlayerState.Position(.5, 9, .5), new SpawnResolver(dry).resolve(0, 0));
        assertThrows(IllegalStateException.class, () -> new SpawnResolver(flat(8, 16)).resolve(0, 0));
    }

    @Test
    void rejectsActualCanopyVoxelsEvenWhenHeightSamplesAreDry() {
        TerrainSource terrain = flat(8, 8);
        TerrainSource canopy = withOriginBlocks(terrain, 9, BlockId.LEAVES);
        var spawn = new SpawnResolver(canopy).resolve(0, 0);
        assertFalse(spawn.x() == .5 && spawn.z() == .5);
        assertEquals(BlockId.AIR, block(canopy, (int) Math.floor(spawn.x()), 9, (int) Math.floor(spawn.z())));
    }

    @Test
    void spawnsOnThinSnowAcrossSectionBoundariesButRejectsMissingGround() {
        var terrain = flat(15, 8);
        var snow = withOriginBlocks(terrain, 15, BlockId.GRASS, BlockId.SNOW_LAYER, BlockId.AIR);
        double snowHeight =
                BlockRegistry.DEFAULT.definition(BlockId.SNOW_LAYER).model().maxY();
        assertEquals(new PlayerState.Position(.5, 16 + snowHeight, .5), new SpawnResolver(snow).resolve(0, 0));
        var blocked = withOriginBlocks(snow, 17, BlockId.LEAVES);
        var obstructedSpawn = new SpawnResolver(blocked).resolve(0, 0);
        assertFalse(obstructedSpawn.x() == .5 && obstructedSpawn.z() == .5);
        var missingFloor = withOriginBlocks(snow, 15, BlockId.AIR);
        var unsupportedSpawn = new SpawnResolver(missingFloor).resolve(0, 0);
        assertFalse(unsupportedSpawn.x() == .5 && unsupportedSpawn.z() == .5);
    }

    private static TerrainSource withOriginBlocks(TerrainSource terrain, int firstY, byte... replacements) {
        return new TerrainSource() {
            public long seed() {
                return terrain.seed();
            }

            public int generatorVersion() {
                return terrain.generatorVersion();
            }

            public int surfaceHeight(int x, int z) {
                return terrain.surfaceHeight(x, z);
            }

            public TerrainSummary sample(int x, int z) {
                return terrain.sample(x, z);
            }

            public com.norbertfila.generation.ChunkData generate(ChunkPos position) {
                byte[] blocks = terrain.generate(position).blocks();
                for (int i = 0; i < replacements.length; i++) {
                    int y = firstY + i;
                    if (position.equals(new ChunkPos(0, Math.floorDiv(y, Chunk.SIZE), 0)))
                        blocks[Math.floorMod(y, Chunk.SIZE) * Chunk.SIZE * Chunk.SIZE] = replacements[i];
                }
                return new com.norbertfila.generation.ChunkData(position, blocks);
            }
        };
    }

    private static TerrainGenerator flat(int height, int level) {
        TerrainConfig.Layer disabled = new TerrainConfig.Layer(.01, 1, .5, 2, 0);
        TerrainConfig c = new TerrainConfig(height, disabled, disabled, disabled);
        return new TerrainGenerator(
                0,
                new TerrainConfig(height, disabled, disabled, disabled, c.mountains(), c.warp(), level),
                (x, z) -> 0);
    }

    private static byte block(TerrainSource source, int x, int y, int z) {
        BlockPos position = new BlockPos(x, y, z);
        BlockPos local = Coordinates.worldToLocal(position);
        return source.generate(Coordinates.worldToChunk(position)).get(local.x(), local.y(), local.z());
    }
}
