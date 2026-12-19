package com.norbertfila.generation;

import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Bounded, direct-mapped cache for pure, immutable samples. Adjacent coordinates have distinct slots.
 * Workers may duplicate a miss or evict one another, but always read the key and value as a unit.
 */
final class SampleGrid<T> {
    private final AtomicReferenceArray<Cell<T>> cells;
    private final int mask;
    private final int width;

    SampleGrid(int width) {
        if (width <= 0 || Integer.bitCount(width) != 1) throw new IllegalArgumentException("Expected power of two");
        this.width = width;
        mask = width - 1;
        cells = new AtomicReferenceArray<>(Math.multiplyExact(width, width));
    }

    T get(int x, int z) {
        var cell = cells.getAcquire(index(x, z));
        return cell != null && x == cell.x && z == cell.z ? cell.value : null;
    }

    T put(int x, int z, T value) {
        cells.setRelease(index(x, z), new Cell<>(x, z, value));
        return value;
    }

    private int index(int x, int z) {
        return (z & mask) * width + (x & mask);
    }

    private record Cell<T>(int x, int z, T value) {}
}
