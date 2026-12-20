package com.norbertfila.fluid;

import com.norbertfila.world.BlockPos;
import com.norbertfila.world.ChunkPos;
import com.norbertfila.world.Coordinates;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

public final class FluidScheduler {
    public static final int WATER_TICK_DELAY = 15;
    public static final int DEFAULT_MAX_UPDATES_PER_TICK = 2_000;
    private final int maxUpdatesPerTick;
    private static final Comparator<FluidTick> ORDER =
            Comparator.comparingLong((FluidTick t) -> t.executeAtTick).thenComparingLong(t -> t.sequence);
    private final Map<BlockPos, FluidTick> scheduled = new HashMap<>();
    // Positions sharing a deadline run in admission order. Only the distinct deadlines need sorting.
    private final NavigableMap<Long, Batch> queue = new TreeMap<>();
    // Scheduled positions per chunk, so unloading a chunk finds its updates without scanning the whole queue.
    private final Map<ChunkPos, Set<BlockPos>> byChunk = new HashMap<>();
    private long sequence;
    private long currentTick = -1;
    private int updatesThisTick;
    private boolean processing;

    public FluidScheduler() {
        this(DEFAULT_MAX_UPDATES_PER_TICK);
    }

    public FluidScheduler(int maxUpdatesPerTick) {
        if (maxUpdatesPerTick <= 0) throw new IllegalArgumentException("Fluid update budget must be positive");
        this.maxUpdatesPerTick = maxUpdatesPerTick;
    }

    public boolean scheduleWater(BlockPos position, long currentTick) {
        if (currentTick < 0) throw new IllegalArgumentException("Tick must not be negative");
        return schedule(position, Math.addExact(currentTick, WATER_TICK_DELAY));
    }

    public boolean schedule(BlockPos position, long executeAtTick) {
        Objects.requireNonNull(position);
        if (executeAtTick < 0) throw new IllegalArgumentException("Tick must not be negative");
        FluidTick previous = scheduled.get(position);
        if (previous != null && previous.executeAtTick <= executeAtTick) return false;
        long nextSequence = Math.incrementExact(sequence);
        FluidTick tick = new FluidTick(position, executeAtTick, sequence);
        if (previous != null) dequeue(previous);
        else index(position);
        scheduled.put(position, tick);
        bucket(executeAtTick).addLast(tick);
        sequence = nextSequence;
        return true;
    }

    public int processDue(long tick, Consumer<BlockPos> update) {
        Objects.requireNonNull(update);
        if (tick < 0 || tick < currentTick) throw new IllegalArgumentException("Fluid clock must not go backwards");
        if (processing) throw new IllegalStateException("Fluid updates must not be processed recursively");
        if (tick != currentTick) {
            currentTick = tick;
            updatesThisTick = 0;
        }
        int processed = 0;
        processing = true;
        try {
            while (updatesThisTick < maxUpdatesPerTick && !queue.isEmpty()) {
                Long deadline = queue.firstKey();
                if (deadline > tick) break;
                var batch = queue.get(deadline);
                FluidTick next = batch.first;
                batch.remove(next);
                if (batch.size == 0) queue.remove(deadline);
                scheduled.remove(next.position);
                unindex(next.position);
                updatesThisTick++;
                try {
                    update.accept(next.position);
                } catch (RuntimeException | Error failure) {
                    FluidTick replacement = scheduled.get(next.position);
                    if (replacement == null || replacement.executeAtTick > next.executeAtTick) {
                        if (replacement != null) dequeue(replacement);
                        else index(next.position);
                        scheduled.put(next.position, next);
                        bucket(next.executeAtTick).addFirst(next);
                    }
                    throw failure;
                }
                processed++;
            }
        } finally {
            processing = false;
        }
        return processed;
    }

    public int size() {
        return scheduled.size();
    }

    public boolean hasDue(long tick) {
        return !queue.isEmpty() && queue.firstKey() <= tick;
    }

    public long oldestDueAge(long tick) {
        return queue.isEmpty() ? 0 : Math.max(0, tick - queue.firstKey());
    }

    public int dueUpdates(long tick) {
        int count = 0;
        for (var entry : queue.entrySet()) {
            if (entry.getKey() > tick) break;
            count += entry.getValue().size;
        }
        return count;
    }

    public List<PendingUpdate> pending() {
        var result = new ArrayList<PendingUpdate>(size());
        for (var batch : queue.values())
            for (FluidTick tick = batch.first; tick != null; tick = tick.next)
                result.add(new PendingUpdate(tick.position, tick.executeAtTick));
        return List.copyOf(result);
    }

    /** Chunks holding at least one pending update. */
    public List<ChunkPos> chunks() {
        return List.copyOf(byChunk.keySet());
    }

    /** Pending updates inside one chunk, in execution order. */
    public List<PendingUpdate> pendingIn(ChunkPos chunk) {
        Set<BlockPos> positions = byChunk.get(Objects.requireNonNull(chunk));
        if (positions == null) return List.of();
        List<FluidTick> ticks = new ArrayList<>(positions.size());
        for (BlockPos position : positions) ticks.add(scheduled.get(position));
        ticks.sort(ORDER);
        List<PendingUpdate> result = new ArrayList<>(ticks.size());
        for (FluidTick tick : ticks) result.add(new PendingUpdate(tick.position, tick.executeAtTick));
        return result;
    }

    public void cancel(BlockPos position) {
        FluidTick previous = scheduled.remove(position);
        if (previous == null) return;
        dequeue(previous);
        unindex(position);
    }

    private Batch bucket(long deadline) {
        var batch = queue.get(deadline);
        if (batch == null) {
            batch = new Batch();
            queue.put(deadline, batch);
        }
        return batch;
    }

    private void dequeue(FluidTick tick) {
        var batch = queue.get(tick.executeAtTick);
        batch.remove(tick);
        if (batch.size == 0) queue.remove(tick.executeAtTick);
    }

    private void index(BlockPos position) {
        byChunk.computeIfAbsent(Coordinates.worldToChunk(position), ignored -> new HashSet<>())
                .add(position);
    }

    private void unindex(BlockPos position) {
        ChunkPos chunk = Coordinates.worldToChunk(position);
        Set<BlockPos> positions = byChunk.get(chunk);
        if (positions != null && positions.remove(position) && positions.isEmpty()) byChunk.remove(chunk);
    }

    public record PendingUpdate(BlockPos position, long executeAtTick) {}

    // The position index already identifies the exact node. Linking those nodes avoids a second hash table
    // and lets cancellations unlink a position without searching the other entries at that deadline.
    private static final class FluidTick {
        final BlockPos position;
        final long executeAtTick, sequence;
        FluidTick previous, next;

        FluidTick(BlockPos position, long executeAtTick, long sequence) {
            this.position = position;
            this.executeAtTick = executeAtTick;
            this.sequence = sequence;
        }
    }

    private static final class Batch {
        FluidTick first, last;
        int size;

        void addLast(FluidTick tick) {
            if (last == null) first = tick;
            else last.next = tick;
            tick.previous = last;
            last = tick;
            size++;
        }

        void addFirst(FluidTick tick) {
            if (first == null) last = tick;
            else first.previous = tick;
            tick.next = first;
            first = tick;
            size++;
        }

        void remove(FluidTick tick) {
            if (tick.previous == null) first = tick.next;
            else tick.previous.next = tick.next;
            if (tick.next == null) last = tick.previous;
            else tick.next.previous = tick.previous;
            tick.previous = tick.next = null;
            size--;
        }
    }
}
