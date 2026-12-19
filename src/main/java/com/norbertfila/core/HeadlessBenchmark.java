package com.norbertfila.core;

import com.norbertfila.diagnostics.DurationHistogram;
import com.norbertfila.diagnostics.JsonLine;
import com.norbertfila.generation.TerrainConfig;
import com.norbertfila.generation.TerrainGenerator;
import com.norbertfila.meshing.WaterMesher;
import com.norbertfila.persistence.world.*;
import com.norbertfila.player.PlayerInput;
import com.norbertfila.player.PlayerState;
import com.norbertfila.simulation.FixedSimulation;
import com.norbertfila.streaming.ViewDemand;
import com.norbertfila.streaming.WorkerCounts;
import com.norbertfila.world.WorldBounds;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Drives the normal world thread without a window or a graphics context. Acknowledgements here mean a valid CPU
 * mesh was consumed. They do not measure graphics uploads. The scratch world never opens a player's save.
 */
public final class HeadlessBenchmark {
    private static final String USAGE = """
            --headless [--scene=static|fly_new|edits|water|save] [--seed=123] [--rd=4] [--far=0]
                       [--ticks=120] [--timeout=180] [--every=0] [--out=events.jsonl]
                       [--genWorkers=2] [--meshWorkers=2] [--farWorkers=2]
            Timeout in seconds. Set every=N to trace every Nth simulation tick. Zero emits milestones and 1s progress.
            Appends JSON Lines or prints to stdout. Only a temporary world is used.
            """;
    private static final DurationHistogram.Snapshot EMPTY = new DurationHistogram().snapshot();
    private final UUID runId;
    private final long initialAllocation = allocatedBytes();
    private final Options options;
    private final PrintStream output;
    private final DurationHistogram ticks = new DurationHistogram(),
            streaming = new DurationHistogram(),
            light = new DurationHistogram(),
            water = new DurationHistogram(),
            mobs = new DurationHistogram();
    private final long start = System.nanoTime();
    private long lastReport = start, spawnNanos = -1, settledNanos = -1;
    private long accepted, bytes, samples, tickMax, overBudget, waterUpdates;
    private boolean initialMesh;
    private BenchmarkScene.Site site;

    private HeadlessBenchmark(Options options, PrintStream output, UUID runId) {
        this.options = options;
        this.output = output;
        this.runId = runId;
    }

    public static void run(String[] args, UUID runId) throws IOException, InterruptedException {
        if (args.length == 2 && args[1].equals("--help")) {
            System.out.print(USAGE);
            return;
        }
        var options = Options.parse(args);
        if (options.out == null) {
            new HeadlessBenchmark(options, System.out, runId).run();
            return;
        }
        Files.createDirectories(options.out.toAbsolutePath().getParent());
        try (var output = new PrintStream(
                Files.newOutputStream(options.out, StandardOpenOption.CREATE, StandardOpenOption.APPEND),
                true,
                StandardCharsets.UTF_8)) {
            new HeadlessBenchmark(options, output, runId).run();
        }
    }

    private void run() throws IOException, InterruptedException {
        var terrain = new TerrainGenerator(options.seed, TerrainConfig.defaults());
        var identity = new WorldIdentity(runId, options.seed, "default", terrain.generatorVersion());
        var demand =
                new ViewDemand(options.rd, WorldBounds.MIN_CHUNK_Y, WorldBounds.MAX_CHUNK_Y, ViewDemand.Shape.SQUARE);
        emit(event("started")
                .put("generatorVersion", terrain.generatorVersion())
                .put("targetTicks", options.ticks)
                .put("traceEvery", options.every)
                .put("revision", System.getProperty("voxel.benchmark.revision", "unknown"))
                .put("generationWorkers", options.workers.generation())
                .put("meshWorkers", options.workers.meshing())
                .put("farWorkers", options.workers.far())
                .put("java", Runtime.version().toString()));
        Path save = Files.createTempFile("voxel-benchmark-", ".vxl");
        try (var io = new WorldIo()) {
            WorldStateCodec.write(save, WorldSnapshot.initial(identity, Instant.now()));
            var runtime =
                    new WorldRuntime(terrain, new WaterMesher(), demand, save, io, options.workers, this::published);
            try {
                runtime.controls(new WorldRuntime.Controls(
                        PlayerInput.NONE,
                        0,
                        0,
                        false,
                        false,
                        options.rd,
                        0,
                        false,
                        options.far,
                        Math.min(options.rd, GameSettings.DEFAULT_SIMULATION_DISTANCE)));
                while (!runtime.isStopped() && runtime.state() != WorldRuntime.State.SAVE_ERROR) {
                    if (System.nanoTime() - start > options.timeout.toNanos())
                        throw new IllegalStateException("Headless benchmark timed out after " + options.timeout);
                    Thread.sleep(5);
                }
            } finally {
                // A failed save needs an explicit decision. Only this disposable world can be discarded.
                try {
                    runtime.close();
                } catch (IllegalStateException failure) {
                    if (runtime.state() == WorldRuntime.State.SAVE_ERROR) {
                        runtime.discardChanges();
                        runtime.close();
                    }
                    throw failure;
                }
            }
            long readStart = System.nanoTime();
            var restored = WorldStateCodec.read(save, identity);
            long readNanos = System.nanoTime() - readStart;
            if (samples != options.ticks || !restored.equals(runtime.retainedSnapshot()))
                throw new IllegalStateException("Incomplete run or inconsistent save");
            emit(metrics("complete", runtime.frame())
                    .put("saveBytes", Files.size(save))
                    .put("saveSequence", restored.sequence())
                    .put("editedSections", restored.deltas().size())
                    .put("readNs", readNanos)
                    .put("tickP50Ms", percentile(ticks, .5))
                    .put("tickP95Ms", percentile(ticks, .95))
                    .put("tickP99Ms", percentile(ticks, .99))
                    .put("tickMaxNs", tickMax)
                    .put("ticksOverBudget", overBudget)
                    .put("streamingP95Ms", percentile(streaming, .95))
                    .put("lightP95Ms", percentile(light, .95))
                    .put("waterP95Ms", percentile(water, .95))
                    .put("mobsP95Ms", percentile(mobs, .95))
                    .put("waterUpdates", waterUpdates));
        } catch (Exception failure) {
            emit(event("failed").put("error", failure.toString()).put("ticks", samples));
            throw failure;
        } finally {
            Files.deleteIfExists(save);
        }
    }

    /** Called on the world thread after the frame and its meshes are both available. */
    private void published(WorldRuntime runtime, WorldRuntime.Frame frame) {
        var m = frame.metrics();
        if (m.streaming().failedJobs() != 0
                || m.far().failedBuilds() != 0
                || m.save().failed()) throw new IllegalStateException("Worker failed at tick " + frame.tick());
        WorldRuntime.SessionMesh mesh;
        while ((mesh = runtime.pollMesh()) != null) {
            boolean current = frame.isCurrent(mesh);
            if (current) {
                initialMesh |= mesh.mesh().position().equals(runtime.initialView());
                accepted++;
                bytes += mesh.mesh().bytes();
            }
            runtime.acknowledge(mesh, current);
        }
        long now = System.nanoTime();
        if (now - lastReport >= 1_000_000_000L) {
            emit(metrics("progress", frame));
            lastReport = now;
        }
        if (spawnNanos < 0 && frame.ready() && initialMesh) {
            spawnNanos = now - start;
            emit(metrics("spawnReady", frame));
        }
        if (settledNanos < 0) {
            if (spawnNanos < 0 || !settled(frame)) return;
            settledNanos = now - start;
            emit(metrics("settled", frame));
            if (!runtime.activate()) throw new IllegalStateException("World activation failed");
            var p = frame.playerState().position();
            int y = (int) Math.floor(p.y()) - 1;
            site = new BenchmarkScene.Site((int) Math.floor(p.x()), (int) Math.floor(p.z()), y, y + 24);
        } else {
            if (frame.tick() != ++samples) throw new IllegalStateException("Missed simulation tick " + samples);
            ticks.record(m.tickNanos());
            streaming.record(m.streamingNanos());
            light.record(m.lightNanos());
            water.record(m.waterNanos());
            mobs.record(m.mobNanos());
            waterUpdates += m.waterProcessed();
            tickMax = Math.max(tickMax, m.tickNanos());
            if (m.tickNanos() > 1_000_000_000L / FixedSimulation.TICKS_PER_SECOND) overBudget++;
            if (options.every > 0 && samples % options.every == 0) emit(metrics("tick", frame));
            if (samples == options.ticks) {
                runtime.requestStop();
                return;
            }
        }
        double t = samples * FixedSimulation.TICK_SECONDS;
        if (options.scene == BenchmarkScene.FLY_NEW) {
            var pose = options.scene.pose(t, site);
            offer(runtime, new WorldRuntime.Teleport(pose.x(), pose.y() - PlayerState.EYE_HEIGHT, pose.z()));
        }
        options.scene.commands(t, (samples + 1) * FixedSimulation.TICK_SECONDS, site, action -> offer(runtime, action));
    }

    private static void offer(WorldRuntime runtime, WorldRuntime.Action action) {
        if (!runtime.offer(action)) throw new IllegalStateException("Command queue full");
    }

    private boolean settled(WorldRuntime.Frame frame) {
        var m = frame.metrics();
        var s = m.streaming();
        var far = m.far();
        if (s.generationOutstanding() != 0
                || s.meshOutstanding() != 0
                || s.pendingRemesh() != 0
                || m.outstandingAcks() != 0
                || m.publishedMeshes() != 0
                || far.inFlight() != 0
                || far.queued() != 0
                || far.desired() != far.resident()) return false;
        var coverage = frame.coverage();
        int centerX = coverage.minChunkX() + coverage.size() / 2;
        int centerZ = coverage.minChunkZ() + coverage.size() / 2;
        for (int z = -options.rd; z <= options.rd; z++)
            for (int x = -options.rd; x <= options.rd; x++) if (!coverage.drawn(centerX + x, centerZ + z)) return false;
        return true;
    }

    private JsonLine event(String name) {
        return new JsonLine()
                .put("schema", 1)
                .put("runId", runId.toString())
                .put("event", name)
                .put("elapsedNs", System.nanoTime() - start)
                .put("scene", options.scene.name())
                .put("seed", options.seed)
                .put("rd", options.rd)
                .put("far", options.far);
    }

    private JsonLine metrics(String name, WorldRuntime.Frame frame) {
        var m = frame.metrics();
        var s = m.streaming();
        var far = m.far();
        return event(name)
                .put("session", frame.sessionId())
                .put("tick", frame.tick())
                .put("x", frame.eye().x())
                .put("y", frame.eye().y())
                .put("z", frame.eye().z())
                .put("allocatedBytes", initialAllocation < 0 ? -1 : allocatedBytes() - initialAllocation)
                .put("spawnReadyNs", spawnNanos)
                .put("settledNs", settledNanos)
                .put("residents", frame.residents().size())
                .put("generated", s.generatedResults())
                .put("generationNs", s.generationNanos())
                .put("generationWaitNs", s.generationWaitNanos())
                .put("generationPending", s.generationOutstanding())
                .put("meshNs", s.meshNanos())
                .put("meshWaitNs", s.meshWaitNanos())
                .put("meshPending", s.meshOutstanding())
                .put("remeshPending", s.pendingRemesh())
                .put("discarded", s.discardedResults())
                .put("acceptedCpuMeshes", accepted)
                .put("meshBytes", bytes)
                .put("farTiles", far.resident())
                .put("farPending", far.queued() + far.inFlight())
                .put("farBuildNs", far.buildNanos())
                .put("mobs", m.mobs())
                .put("pendingWater", frame.pendingWater())
                .put("tickNs", m.tickNanos())
                .put("streamingNs", m.streamingNanos())
                .put("lightNs", m.lightNanos())
                .put("waterNs", m.waterNanos())
                .put("mobNs", m.mobNanos())
                .put("publishNs", m.publishNanos());
    }

    private static long allocatedBytes() {
        if (ManagementFactory.getThreadMXBean() instanceof com.sun.management.ThreadMXBean threads
                && threads.isThreadAllocatedMemorySupported()
                && threads.isThreadAllocatedMemoryEnabled()) return threads.getTotalThreadAllocatedBytes();
        return -1;
    }

    private static double percentile(DurationHistogram histogram, double p) {
        return histogram.snapshot().percentileMillisSince(EMPTY, p);
    }

    private void emit(JsonLine line) {
        output.println(line);
        if (output.checkError()) throw new IllegalStateException("Cannot write benchmark events");
    }

    record Options(
            long seed,
            int rd,
            int far,
            int ticks,
            int every,
            Duration timeout,
            BenchmarkScene scene,
            WorkerCounts workers,
            Path out) {
        static Options parse(String[] args) {
            var values = new HashMap<String, String>();
            var names = Set.of(
                    "scene",
                    "seed",
                    "rd",
                    "far",
                    "ticks",
                    "every",
                    "timeout",
                    "genWorkers",
                    "meshWorkers",
                    "farWorkers",
                    "out");
            for (int i = 1; i < args.length; i++) {
                String[] pair = args[i].split("=", 2);
                if (pair.length != 2
                        || !pair[0].startsWith("--")
                        || !names.contains(pair[0].substring(2))
                        || pair[1].isBlank()
                        || values.put(pair[0].substring(2), pair[1]) != null)
                    throw new IllegalArgumentException("Invalid or duplicate option " + pair[0] + "\n" + USAGE);
            }
            int rd = Integer.parseInt(values.getOrDefault("rd", "4"));
            int far = Integer.parseInt(values.getOrDefault("far", "0"));
            int ticks = Integer.parseInt(values.getOrDefault("ticks", "120"));
            int every = Integer.parseInt(values.getOrDefault("every", "0"));
            int timeout = Integer.parseInt(values.getOrDefault("timeout", "180"));
            var scene = BenchmarkScene.valueOf(
                    values.getOrDefault("scene", "static").toUpperCase(Locale.ROOT));
            if (rd < GameSettings.MIN_RENDER_DISTANCE
                    || rd > GameSettings.MAX_RENDER_DISTANCE
                    || far < 0
                    || far > GameSettings.MAX_FAR_DISTANCE
                    || ticks < 1
                    || every < 0
                    || timeout < 1
                    || !Set.of(
                                    BenchmarkScene.STATIC,
                                    BenchmarkScene.FLY_NEW,
                                    BenchmarkScene.EDITS,
                                    BenchmarkScene.WATER,
                                    BenchmarkScene.SAVE)
                            .contains(scene)) throw new IllegalArgumentException(USAGE);
            return new Options(
                    Long.parseLong(values.getOrDefault("seed", "123")),
                    rd,
                    far,
                    ticks,
                    every,
                    Duration.ofSeconds(timeout),
                    scene,
                    new WorkerCounts(
                            Integer.parseInt(values.getOrDefault("genWorkers", "2")),
                            Integer.parseInt(values.getOrDefault("meshWorkers", "2")),
                            Integer.parseInt(values.getOrDefault("farWorkers", "2"))),
                    values.containsKey("out") ? Path.of(values.get("out")) : null);
        }
    }
}
