package com.norbertfila.diagnostics;

import java.util.Arrays;

public final class FrameMetrics {
    private static final double REPORT_INTERVAL_SECONDS = 1.0;
    private static final int DEFAULT_WINDOW_SIZE = 4096;

    private int chunks;
    private final int vertices;
    private final long meshBytes;
    private final boolean debug;
    private final double[] frameMillis;
    private final double[] sortedMillis;
    private double reportStartSeconds;
    private long frameCount;
    private double frameSeconds;
    private int frameSamples;
    private int frameIndex;
    private boolean sorted;
    private double maxFrameMillis;
    private int over16Ms;
    private int over33Ms;
    private long uploadBytes;
    private long uploadNanos;
    private int uploadQueueDepth;
    private int visible;
    private int culled;
    private int drawCalls;
    private long workerNanos;
    private long workerCount;
    private int workerQueueDepth;
    private long previousTick = -1;
    private double previousSimulationSeconds;
    private boolean previouslyPaused;
    private long observedTicks;
    private double simulationSeconds;
    private OverlaySnapshot overlaySnapshot = new OverlaySnapshot(0, 0, 0, 0);

    public record OverlaySnapshot(double fps, double frameMillis, double p95Millis, double tps) {}

    public FrameMetrics(int chunks, int vertices, long meshBytes, boolean debug, double startSeconds) {
        this(chunks, vertices, meshBytes, debug, startSeconds, DEFAULT_WINDOW_SIZE);
    }

    public FrameMetrics(int chunks, int vertices, long meshBytes, boolean debug, double startSeconds, int windowSize) {
        if (windowSize <= 0) throw new IllegalArgumentException("Window size must be positive");
        this.chunks = chunks;
        this.vertices = vertices;
        this.meshBytes = meshBytes;
        this.debug = debug;
        frameMillis = new double[windowSize];
        sortedMillis = new double[windowSize];
        reportStartSeconds = startSeconds;
    }

    public void recordFrame(double deltaSeconds) {
        frameCount++;
        frameSeconds += deltaSeconds;
        double millis = deltaSeconds * 1000.0;
        frameMillis[frameIndex] = millis;
        sorted = false;
        maxFrameMillis = Math.max(maxFrameMillis, millis);
        if (millis > 16) over16Ms++;
        if (millis > 33) over33Ms++;
        frameIndex = (frameIndex + 1) % frameMillis.length;
        if (frameSamples < frameMillis.length) frameSamples++;
    }

    public double averageFps() {
        return frameSeconds == 0.0 ? 0.0 : frameCount / frameSeconds;
    }

    public void recordSimulation(long tick, boolean paused, double nowSeconds) {
        if (previousTick >= 0 && tick >= previousTick && !paused && !previouslyPaused) {
            observedTicks += tick - previousTick;
            simulationSeconds += nowSeconds - previousSimulationSeconds;
        }
        previousTick = tick;
        previousSimulationSeconds = nowSeconds;
        previouslyPaused = paused;
    }

    public OverlaySnapshot overlaySnapshot() {
        return overlaySnapshot;
    }

    public double averageFrameTimeMillis() {
        return frameCount == 0 ? 0.0 : frameSeconds * 1000.0 / frameCount;
    }

    public double p50FrameMillis() {
        return percentile(.50);
    }

    public double p95FrameMillis() {
        return percentile(.95);
    }

    public double p99FrameMillis() {
        return percentile(.99);
    }

    public double onePercentLowFps() {
        double slowFrameMillis = p99FrameMillis();
        return slowFrameMillis == 0.0 ? 0.0 : 1000.0 / slowFrameMillis;
    }

    public void recordUploads(long bytes, int queueDepth, long nanos) {
        uploadBytes += bytes;
        uploadNanos += nanos;
        uploadQueueDepth = queueDepth;
    }

    public void recordCulling(int visible, int culled, int drawCalls) {
        this.visible = visible;
        this.culled = culled;
        this.drawCalls = drawCalls;
    }

    public void recordResidentChunks(int chunks) {
        this.chunks = chunks;
    }

    public void recordWorker(long nanos, int queueDepth) {
        workerNanos += nanos;
        workerCount++;
        workerQueueDepth = queueDepth;
    }

    public PerformanceReport snapshot(int width, int height, String hardware) {
        return new PerformanceReport(
                averageFps(),
                p50FrameMillis(),
                p95FrameMillis(),
                p99FrameMillis(),
                onePercentLowFps(),
                workerCount == 0 ? 0.0 : workerNanos / 1_000_000.0 / workerCount,
                workerQueueDepth,
                hardware,
                width,
                height);
    }

    public JsonLine reportIfDue(double nowSeconds, int width, int height, String hardware) {
        double elapsedSeconds = nowSeconds - reportStartSeconds;
        if (elapsedSeconds < REPORT_INTERVAL_SECONDS) return null;
        PerformanceReport report = snapshot(width, height, hardware);
        overlaySnapshot = new OverlaySnapshot(
                report.averageFps(),
                averageFrameTimeMillis(),
                report.p95FrameMillis(),
                simulationSeconds == 0 ? 0 : observedTicks / simulationSeconds);
        var event = new JsonLine()
                .put("intervalSeconds", elapsedSeconds)
                .put("frames", frameCount)
                .put("frameSamples", frameSamples)
                .put("fps", report.averageFps())
                .put("tps", overlaySnapshot.tps())
                .put("frameP50Ms", report.p50FrameMillis())
                .put("frameP95Ms", report.p95FrameMillis())
                .put("frameP99Ms", report.p99FrameMillis())
                .put("frameMaxMs", maxFrameMillis)
                .put("over16Ms", over16Ms)
                .put("over33Ms", over33Ms)
                .put("width", width)
                .put("height", height)
                .put("visible", visible)
                .put("culled", culled)
                .put("drawCalls", drawCalls)
                .put("uploadBytes", uploadBytes)
                .put("uploadNs", uploadNanos)
                .put("uploadQueue", uploadQueueDepth);
        observedTicks = 0;
        simulationSeconds = 0;
        if (debug) {
            System.out.printf(
                    "[debug] FPS: %.0f | p50: %.2f ms | p95: %.2f ms | p99: %.2f ms | 1%% low: %.0f | sections: %d | visible: %d | culled: %d | draws: %d | worker: %.2f ms | worker queue: %d | GPU upload: %d bytes / %.2f ms | upload queue: %d%n",
                    report.averageFps(),
                    report.p50FrameMillis(),
                    report.p95FrameMillis(),
                    report.p99FrameMillis(),
                    report.onePercentLowFps(),
                    chunks,
                    visible,
                    culled,
                    drawCalls,
                    report.averageWorkerMillis(),
                    report.workerQueueDepth(),
                    uploadBytes,
                    uploadNanos / 1_000_000.0,
                    uploadQueueDepth);
        } else {
            System.out.printf(
                    "FPS: %.0f | frame: %.2f ms | sections: %d%n",
                    report.averageFps(), averageFrameTimeMillis(), chunks);
        }
        frameCount = 0;
        frameSeconds = 0.0;
        frameSamples = 0;
        frameIndex = 0;
        maxFrameMillis = 0;
        over16Ms = over33Ms = 0;
        uploadBytes = 0;
        uploadNanos = 0;
        uploadQueueDepth = 0;
        visible = 0;
        culled = 0;
        drawCalls = 0;
        workerNanos = 0;
        workerCount = 0;
        workerQueueDepth = 0;
        reportStartSeconds = nowSeconds;
        return event;
    }

    public void reportIfDue(double nowSeconds) {
        reportIfDue(nowSeconds, 0, 0, "unknown");
    }

    private double percentile(double quantile) {
        if (frameSamples == 0) return 0.0;
        if (!sorted) {
            System.arraycopy(frameMillis, 0, sortedMillis, 0, frameSamples);
            Arrays.sort(sortedMillis, 0, frameSamples);
            sorted = true;
        }
        int index = Math.min(frameSamples - 1, Math.max(0, (int) Math.ceil(quantile * frameSamples) - 1));
        return sortedMillis[index];
    }
}
