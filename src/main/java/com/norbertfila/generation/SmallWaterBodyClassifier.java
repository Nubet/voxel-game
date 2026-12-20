package com.norbertfila.generation;

import java.util.Arrays;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReferenceArray;

final class SmallWaterBodyClassifier {
    private static final int MAX_POOL_AREA = 1024;
    private static final int PAGE_SHIFT = 4;
    private static final int PAGE_SIZE = 1 << PAGE_SHIFT;
    private static final int[][] DIRECTIONS = {{-1, 0}, {1, 0}, {0, -1}, {0, 1}};
    private final Flooded flooded;
    // Concurrent searches can replace a page. A miss only repeats work, since a page is never reused at another
    // address.
    private final SampleGrid<AtomicReferenceArray<WaterKind>> pages = new SampleGrid<>(32);
    private final ThreadLocal<Search> searches = ThreadLocal.withInitial(Search::new);

    @FunctionalInterface
    interface Flooded {
        boolean test(int x, int z);
    }

    SmallWaterBodyClassifier(Flooded flooded) {
        this.flooded = flooded;
    }

    /** The caller already verified that the origin is sea-level water. */
    WaterKind classify(int x, int z) {
        var known = cached(x, z);
        if (known != null) return known;
        Search search = searches.get();
        search.start(key(x, z));
        WaterKind result = explore(search);
        for (int i = 0; i < search.size; i++) {
            long cell = search.water[i];
            remember((int) (cell >> 32), (int) cell, result);
        }
        return result;
    }

    private WaterKind explore(Search search) {
        for (int i = 0; i < search.size; i++) {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException();
            long current = search.water[i];
            int x = (int) (current >> 32), z = (int) current;
            for (int[] direction : DIRECTIONS) {
                long nx = (long) x + direction[0], nz = (long) z + direction[1];
                if (nx < Integer.MIN_VALUE
                        || nx > Integer.MAX_VALUE
                        || nz < Integer.MIN_VALUE
                        || nz > Integer.MAX_VALUE) return WaterKind.OCEAN;
                long next = key((int) nx, (int) nz);
                if (!search.visit(next)) continue;
                var known = cached((int) nx, (int) nz);
                if (known != null) return known;
                if (!flooded.test((int) nx, (int) nz)) continue;
                search.water[search.size++] = next;
                if (search.size > MAX_POOL_AREA) return WaterKind.OCEAN;
            }
        }
        return WaterKind.LAKE;
    }

    private WaterKind cached(int x, int z) {
        var page = pages.get(x >> PAGE_SHIFT, z >> PAGE_SHIFT);
        return page == null ? null : page.getAcquire(index(x, z));
    }

    private void remember(int x, int z, WaterKind kind) {
        var page = pages.get(x >> PAGE_SHIFT, z >> PAGE_SHIFT);
        if (page == null)
            page = pages.put(x >> PAGE_SHIFT, z >> PAGE_SHIFT, new AtomicReferenceArray<>(PAGE_SIZE * PAGE_SIZE));
        page.setRelease(index(x, z), kind);
    }

    private static int index(int x, int z) {
        return (z & (PAGE_SIZE - 1)) * PAGE_SIZE + (x & (PAGE_SIZE - 1));
    }

    private static long key(int x, int z) {
        return (long) x << 32 | Integer.toUnsignedLong(z);
    }

    private static final class Search {
        // At most four neighbors per expanded water cell, including the dry shoreline.
        private final long[] visited = new long[8 * MAX_POOL_AREA];
        private final int[] stamps = new int[visited.length];
        // The queue also holds all confirmed water cells for publishing after a successful search.
        private final long[] water = new long[MAX_POOL_AREA + 1];
        private int stamp;
        private int size;

        void start(long origin) {
            if (++stamp == 0) {
                Arrays.fill(stamps, 0);
                stamp = 1;
            }
            visit(origin);
            water[0] = origin;
            size = 1;
        }

        boolean visit(long cell) {
            long hash = cell * 0x9E3779B97F4A7C15L;
            int slot = (int) (hash ^ hash >>> 32) & (visited.length - 1);
            while (stamps[slot] == stamp) {
                if (visited[slot] == cell) return false;
                slot = (slot + 1) & (visited.length - 1);
            }
            stamps[slot] = stamp;
            visited[slot] = cell;
            return true;
        }
    }
}
