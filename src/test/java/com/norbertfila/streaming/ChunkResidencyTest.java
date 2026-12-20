package com.norbertfila.streaming;

import static org.junit.jupiter.api.Assertions.*;

import com.norbertfila.world.ChunkPos;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ChunkResidencyTest {
    @Test
    void removesOnlyChangedGenerationsAcrossPageBoundariesAndMissedFrames() {
        var builder = new ChunkResidency.Builder();
        var positions = new ChunkPos[] {
            new ChunkPos(-8, -9, -1),
            new ChunkPos(-7, -9, -1),
            new ChunkPos(7, 8, 0),
            new ChunkPos(Integer.MIN_VALUE, -4, Integer.MAX_VALUE)
        };
        for (int i = 0; i < positions.length; i++) builder.put(positions[i], i + 1);
        var first = builder.snapshot();
        builder.remove(positions[0]);
        builder.remove(positions[3]);
        var second = builder.snapshot();
        builder.put(positions[0], 5);
        builder.remove(positions[2]);
        var third = builder.snapshot();
        assertSame(third, builder.snapshot());
        assertEquals(4, first.size());
        assertEquals(2, second.size());
        assertEquals(2, third.size());
        assertRemoved(first, second, positions[0], positions[3]);
        assertRemoved(second, third, positions[2]);
        assertRemoved(first, third, positions[0], positions[2], positions[3]);
        assertRemoved(third, third);
        assertThrows(IllegalArgumentException.class, () -> builder.put(positions[0], 0));
    }

    @Test
    void matchesFullMapsWhileMovingAndSkippingPublications() {
        var random = new Random(123);
        var builder = new ChunkResidency.Builder();
        var previous = ChunkResidency.EMPTY;
        Map<ChunkPos, Long> current = new HashMap<>(), old = Map.of();
        long token = 0;
        for (int step = 0; step < 300; step++) {
            for (int edit = 0; edit < 40; edit++) {
                var p = new ChunkPos(random.nextInt(20) - 10, random.nextInt(3) - 1, random.nextInt(20) - 10);
                if (random.nextBoolean()) {
                    builder.put(p, ++token);
                    current.put(p, token);
                } else {
                    builder.remove(p);
                    current.remove(p);
                }
            }
            var next = builder.snapshot();
            assertEquals(current.size(), next.size());
            if (step % 4 != 3) continue;
            var expected = new HashSet<ChunkPos>();
            for (var entry : old.entrySet()) {
                if (!entry.getValue().equals(current.get(entry.getKey()))) expected.add(entry.getKey());
            }
            assertRemoved(previous, next, expected.toArray(ChunkPos[]::new));
            previous = next;
            old = Map.copyOf(current);
        }
    }

    private static void assertRemoved(ChunkResidency old, ChunkResidency current, ChunkPos... expected) {
        var removed = new ArrayList<ChunkPos>();
        current.forEachRemovedSince(old, removed::add);
        assertEquals(expected.length, removed.size());
        assertEquals(Set.of(expected), new HashSet<>(removed));
    }
}
