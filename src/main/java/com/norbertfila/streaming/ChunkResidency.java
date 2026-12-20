package com.norbertfila.streaming;

import com.norbertfila.world.ChunkPos;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/** Immutable view of resident generation tokens. Only pages touched since the last frame are copied. */
public final class ChunkResidency {
    public static final ChunkResidency EMPTY = new ChunkResidency(Map.of(), 0, 0, 0);
    private static final int SHIFT = 3;
    private static final int MASK = (1 << SHIFT) - 1;

    private final Map<ChunkPos, Page> pages;
    private final int size;
    private final long revision;
    private final long evictionRevision;

    private ChunkResidency(Map<ChunkPos, Page> pages, int size, long revision, long evictionRevision) {
        this.pages = Map.copyOf(pages);
        this.size = size;
        this.revision = revision;
        this.evictionRevision = evictionRevision;
    }

    public int size() {
        return size;
    }

    /** Detects reloads at the same position even if the renderer skipped the frame with the eviction. */
    public void forEachRemovedSince(ChunkResidency previous, Consumer<ChunkPos> removed) {
        if (evictionRevision <= previous.revision) return;
        for (var entry : previous.pages.entrySet()) {
            ChunkPos key = entry.getKey();
            Page current = pages.get(key);
            if (current == entry.getValue()) continue;
            long[] old = entry.getValue().tokens;
            for (int i = 0; i < old.length; i++) {
                if (old[i] == 0 || current != null && current.tokens[i] == old[i]) continue;
                removed.accept(new ChunkPos(
                        (key.x() << SHIFT) + (i & MASK),
                        (key.y() << SHIFT) + ((i >> SHIFT) & MASK),
                        (key.z() << SHIFT) + (i >> (2 * SHIFT))));
            }
        }
    }

    private static ChunkPos key(ChunkPos p) {
        return new ChunkPos(p.x() >> SHIFT, p.y() >> SHIFT, p.z() >> SHIFT);
    }

    private static int index(ChunkPos p) {
        return (p.x() & MASK) | ((p.y() & MASK) << SHIFT) | ((p.z() & MASK) << (2 * SHIFT));
    }

    private static final class Page {
        final long[] tokens;
        int count;

        Page() {
            tokens = new long[1 << (3 * SHIFT)];
        }

        Page(Page source) {
            tokens = source.tokens.clone();
            count = source.count;
        }
    }

    static final class Builder {
        private final Map<ChunkPos, Page> pages = new HashMap<>();
        private ChunkResidency published = EMPTY;
        private long revision, evictionRevision;
        private int size;

        void put(ChunkPos position, long token) {
            if (token == 0) throw new IllegalArgumentException("Zero denotes an absent chunk");
            update(position, token);
        }

        void remove(ChunkPos position) {
            update(position, 0);
        }

        private void update(ChunkPos position, long token) {
            ChunkPos key = key(position);
            int i = index(position);
            Page page = pages.get(key);
            long prior = page == null ? 0 : page.tokens[i];
            if (prior == token) return;
            revision++;
            if (prior != 0) evictionRevision = revision;
            // A page is private to the writer until the next publication. Never mutate a published page.
            if (page == null || page == published.pages.get(key)) {
                page = page == null ? new Page() : new Page(page);
                pages.put(key, page);
            }
            page.tokens[i] = token;
            int delta = prior == 0 ? 1 : token == 0 ? -1 : 0;
            size += delta;
            page.count += delta;
            if (page.count == 0) pages.remove(key);
        }

        ChunkResidency snapshot() {
            if (published.revision != revision) published = new ChunkResidency(pages, size, revision, evictionRevision);
            return published;
        }
    }
}
