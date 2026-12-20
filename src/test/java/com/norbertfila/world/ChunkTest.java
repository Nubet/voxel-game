package com.norbertfila.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class ChunkTest {
    @Test
    void onlySectionsWithPlantsHoldAnIndex() {
        var chunk = new Chunk();
        chunk.set(7, 5, 1, BlockId.STONE);
        long baseline = chunk.estimatedBytes();
        chunk.set(7, 5, 1, BlockId.SNOW_LAYER);
        assertEquals(baseline + Chunk.BLOCK_BYTES / Byte.SIZE, chunk.estimatedBytes());
        chunk.set(7, 5, 1, BlockId.STONE);
        assertEquals(baseline, chunk.estimatedBytes());
    }

    @Test
    void plantCandidatesMatchFullScansAfterGenerationAndEdits() {
        var blocks = new byte[Chunk.BLOCK_BYTES];
        for (int i = 0; i < blocks.length; i++) {
            if (BlockId.isValid((byte) i)) blocks[i] = (byte) i;
        }
        Chunk mixed = Chunk.fromBlocks(blocks);
        for (var chunk : new Chunk[] {new Chunk(), Chunk.uniform(BlockId.SNOW_LAYER), mixed}) {
            assertPlantCandidates(chunk);
            for (int y = 0; y < Chunk.SIZE; y++) {
                for (int z = 0; z < Chunk.SIZE; z++) {
                    chunk.set(0, y, z, BlockId.TORCH);
                    chunk.set(15, y, z, BlockId.STONE);
                }
            }
            assertPlantCandidates(chunk);
        }
    }

    private static void assertPlantCandidates(Chunk chunk) {
        int next = chunk.nextPlant(0);
        for (int i = 0; i < Chunk.BLOCK_BYTES; i++) {
            byte block = chunk.get(i % Chunk.SIZE, i / LayerStorage.LAYER_BLOCKS, i / Chunk.SIZE % Chunk.SIZE);
            if (!PlantRules.isPlant(block)) continue;
            assertEquals(i, next);
            next = chunk.nextPlant(i + 1);
        }
        assertEquals(-1, next);
    }

    @Test
    void readsAndWritesAllCornerCoordinates() {
        Chunk chunk = new Chunk();

        chunk.set(0, 0, 0, BlockId.GRASS);
        chunk.set(Chunk.SIZE - 1, Chunk.SIZE - 1, Chunk.SIZE - 1, BlockId.STONE);

        assertEquals(BlockId.GRASS, chunk.get(0, 0, 0));
        assertEquals(BlockId.STONE, chunk.get(Chunk.SIZE - 1, Chunk.SIZE - 1, Chunk.SIZE - 1));
    }

    @Test
    void cellsAreIndependent() {
        Chunk chunk = new Chunk();

        chunk.set(1, 2, 3, BlockId.DIRT);
        chunk.set(1, 2, 4, BlockId.GRASS);

        assertEquals(BlockId.DIRT, chunk.get(1, 2, 3));
        assertEquals(BlockId.GRASS, chunk.get(1, 2, 4));
        assertEquals(BlockId.AIR, chunk.get(1, 2, 2));
    }

    @Test
    void rejectsCoordinatesOutsideLocalRange() {
        Chunk chunk = new Chunk();

        assertThrows(IndexOutOfBoundsException.class, () -> chunk.get(-1, 0, 0));
        assertThrows(IndexOutOfBoundsException.class, () -> chunk.get(Chunk.SIZE, 0, 0));
        assertThrows(IndexOutOfBoundsException.class, () -> chunk.set(0, -1, 0, BlockId.AIR));
        assertThrows(IndexOutOfBoundsException.class, () -> chunk.set(0, 0, Chunk.SIZE, BlockId.AIR));
    }

    @Test
    void usesUnsignedBlockIds() {
        assertEquals(255, BlockId.toUnsignedInt((byte) 0xff));
        assertFalse(BlockId.isValid((byte) 0xff));
        assertThrows(IllegalArgumentException.class, () -> new Chunk().set(0, 0, 0, (byte) 0xff));
    }

    @Test
    void changesUniformStorageToDenseOnWrite() {
        byte[] blocks = new byte[Chunk.BLOCK_BYTES];
        java.util.Arrays.fill(blocks, BlockId.STONE);
        Chunk chunk = Chunk.fromBlocks(blocks);
        assertEquals(ChunkData.Kind.UNIFORM, chunk.storageKind());
        assertEquals(Chunk.SIZE, chunk.estimatedBytes());

        chunk.set(0, 0, 0, BlockId.DIRT);

        assertEquals(ChunkData.Kind.DENSE, chunk.storageKind());
        assertEquals(LayerStorage.LAYER_BLOCKS + Chunk.SIZE - 1, chunk.estimatedBytes());
        assertEquals(BlockId.DIRT, chunk.get(0, 0, 0));
        assertEquals(BlockId.STONE, chunk.get(1, 0, 0));
    }

    @Test
    void emptyChunkUsesNoBlockArray() {
        Chunk chunk = new Chunk();

        assertEquals(ChunkData.Kind.EMPTY, chunk.storageKind());
        assertEquals(0, chunk.estimatedBytes());
        assertEquals(BlockId.AIR, chunk.get(Chunk.SIZE - 1, Chunk.SIZE - 1, Chunk.SIZE - 1));
    }
}
