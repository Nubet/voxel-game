package com.norbertfila.light;

import com.norbertfila.world.BlockMutation;
import com.norbertfila.world.BlockRegistry;
import com.norbertfila.world.Chunk;
import com.norbertfila.world.ChunkPos;
import com.norbertfila.world.World;
import com.norbertfila.world.WorldBounds;
import java.util.Arrays;
import java.util.Objects;
import java.util.OptionalInt;

/** Highest block that stops sky light in each column, cached until a block or chunk in the column changes. */
public final class SkyExposure {
    public static final int OPEN = WorldBounds.MIN_Y - 1;
    // At most 4 MiB of heights, allocated one chunk column at a time.
    private static final int CACHE_WIDTH = 64;
    private static final int UNKNOWN = OPEN - 1;
    private final World world;
    private final Page[] pages = new Page[CACHE_WIDTH * CACHE_WIDTH];

    private record Page(int x, int z, int[] heights) {
        Page(int x, int z) {
            this(x, z, new int[Chunk.SIZE * Chunk.SIZE]);
            Arrays.fill(heights, UNKNOWN);
        }
    }

    public SkyExposure(World world) {
        this.world = Objects.requireNonNull(world);
    }

    /** Y of the highest light-blocking block, {@link #OPEN} for a clear column, empty when a chunk is missing. */
    public OptionalInt top(int x, int z) {
        world.assertOwner();
        int cx = Math.floorDiv(x, Chunk.SIZE), cz = Math.floorDiv(z, Chunk.SIZE);
        int lx = Math.floorMod(x, Chunk.SIZE), lz = Math.floorMod(z, Chunk.SIZE);
        int index = lz * Chunk.SIZE + lx;
        var page = cachedPage(cx, cz);
        if (page != null && page.heights[index] != UNKNOWN) return OptionalInt.of(page.heights[index]);

        var scanned = scan(cx, cz, lx, lz);
        if (scanned.isPresent()) {
            if (page == null) {
                page = new Page(cx, cz);
                pages[slot(cx, cz)] = page;
            }
            page.heights[index] = scanned.getAsInt();
        }
        return scanned;
    }

    public void onBlockChanged(BlockMutation mutation) {
        int x = mutation.position().x(), z = mutation.position().z();
        int cx = Math.floorDiv(x, Chunk.SIZE), cz = Math.floorDiv(z, Chunk.SIZE);
        var page = cachedPage(cx, cz);
        if (page != null)
            page.heights[Math.floorMod(z, Chunk.SIZE) * Chunk.SIZE + Math.floorMod(x, Chunk.SIZE)] = UNKNOWN;
    }

    public void onChunkChanged(ChunkPos chunk) {
        if (cachedPage(chunk.x(), chunk.z()) != null) pages[slot(chunk.x(), chunk.z())] = null;
    }

    private Page cachedPage(int cx, int cz) {
        var page = pages[slot(cx, cz)];
        return page != null && page.x == cx && page.z == cz ? page : null;
    }

    private OptionalInt scan(int cx, int cz, int lx, int lz) {
        for (int cy = WorldBounds.MAX_CHUNK_Y; cy >= WorldBounds.MIN_CHUNK_Y; cy--) {
            var chunk = world.getChunk(new ChunkPos(cx, cy, cz));
            if (chunk == null) return OptionalInt.empty();
            int uniform = chunk.uniformBlock();
            if (uniform >= 0 && BlockRegistry.DEFAULT.transmitsLight((byte) uniform)) continue;
            for (int ly = Chunk.SIZE - 1; ly >= 0; ly--)
                if (!BlockRegistry.DEFAULT.transmitsLight(chunk.get(lx, ly, lz)))
                    return OptionalInt.of(cy * Chunk.SIZE + ly);
        }
        return OptionalInt.of(OPEN);
    }

    private static int slot(int cx, int cz) {
        return Math.floorMod(cz, CACHE_WIDTH) * CACHE_WIDTH + Math.floorMod(cx, CACHE_WIDTH);
    }
}
