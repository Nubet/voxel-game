package com.norbertfila.diagnostics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

class FrameMetricsTest {
    @Test
    @ResourceLock(Resources.SYSTEM_OUT)
    void normalReportsKeepTimingAndSectionCountsOffTheConsole() {
        var original = System.out;
        var console = new ByteArrayOutputStream();
        try (var capture = new PrintStream(console)) {
            System.setOut(capture);
            var metrics = new FrameMetrics(0, 0, 0, false, 0);
            metrics.recordResidentChunks(512);
            metrics.recordFrame(.01);
            var report = metrics.reportIfDue(1, 1280, 720, "gpu").toString();
            assertTrue(report.contains("\"fps\":100.0"));
            assertTrue(report.contains("\"frameMeanMs\":10.0"));
            assertTrue(report.contains("\"sections\":512"));
            assertEquals(0, console.size());

            var debug = new FrameMetrics(0, 0, 0, true, 0);
            debug.recordFrame(.01);
            debug.reportIfDue(1);
            assertTrue(console.toString().contains("[debug] FPS"));
        } finally {
            System.setOut(original);
        }
    }

    @Test
    void reportsOneWindowAtATimeWithUncappedSlowFrameCounts() {
        var metrics = new FrameMetrics(0, 0, 0, false, 0, 2);
        metrics.recordFrame(.07);
        metrics.recordUploads(25, 2, 32);
        assertEquals(70, metrics.p95FrameMillis());
        assertNull(metrics.reportIfDue(.9, 20, 10, "gpu"));
        metrics.recordFrame(.02);
        metrics.recordFrame(.01);
        metrics.recordUploads(10, 4, 8);
        metrics.recordCulling(4, 6, 2);
        var first = metrics.reportIfDue(1, 20, 10, "gpu").toString();
        assertTrue(first.contains("\"frames\":3,\"frameSamples\":2"));
        assertTrue(first.contains("\"frameP95Ms\":20.0"));
        assertTrue(first.contains("\"frameMaxMs\":70.0,\"over16Ms\":2,\"over33Ms\":1"));
        assertTrue(first.contains("\"visible\":4,\"culled\":6,\"drawCalls\":2"));
        assertTrue(first.contains("\"uploadBytes\":35,\"uploadNs\":40,\"uploadQueue\":4"));
        assertNull(metrics.reportIfDue(1, 20, 10, "gpu"));
        metrics.recordFrame(.005);
        var second = metrics.reportIfDue(2, 20, 10, "gpu").toString();
        assertTrue(second.contains("\"frames\":1,\"frameSamples\":1"));
        assertTrue(second.contains("\"frameMaxMs\":5.0,\"over16Ms\":0,\"over33Ms\":0"));
        assertTrue(second.contains("\"uploadBytes\":0,\"uploadNs\":0,\"uploadQueue\":0"));
    }

    @Test
    void overlayRetainsCompletedWindowAndMeasuresTicksIndependentlyFromFrames() {
        var metrics = new FrameMetrics(0, 0, 0, false, 0);
        metrics.recordSimulation(500, false, 0);
        for (int i = 1; i <= 120; i++) {
            metrics.recordFrame(1.0 / 120);
            metrics.recordSimulation(500 + i / 2, false, i / 120.0);
        }
        metrics.reportIfDue(1);
        var snapshot = metrics.overlaySnapshot();
        assertEquals(120, snapshot.fps(), .0001);
        assertEquals(1000.0 / 120, snapshot.frameMillis(), .0001);
        assertEquals(60, snapshot.tps(), .0001);
        assertEquals(0, metrics.averageFps());
        assertEquals(snapshot, metrics.overlaySnapshot());

        metrics.recordFrame(.5);
        metrics.recordSimulation(575, false, 1.5);
        metrics.recordFrame(.5);
        metrics.recordSimulation(590, false, 2);
        metrics.reportIfDue(2);
        assertEquals(2, metrics.overlaySnapshot().fps());
        assertEquals(30, metrics.overlaySnapshot().tps());
        assertEquals(500, metrics.overlaySnapshot().p95Millis());
    }

    @Test
    void pauseAndCounterResetDoNotCreateNegativeOrInflatedTickRates() {
        var metrics = new FrameMetrics(0, 0, 0, false, 0);
        metrics.recordSimulation(100, false, 0);
        metrics.recordSimulation(100, true, 1);
        metrics.reportIfDue(1);
        assertEquals(0, metrics.overlaySnapshot().tps());
        metrics.recordSimulation(100, true, 10);
        metrics.recordSimulation(100, false, 11);
        metrics.recordSimulation(160, false, 12);
        metrics.reportIfDue(12);
        assertEquals(60, metrics.overlaySnapshot().tps());
        metrics.recordSimulation(0, false, 13);
        metrics.recordSimulation(30, false, 14);
        metrics.reportIfDue(14);
        assertEquals(30, metrics.overlaySnapshot().tps());
    }

    @Test
    void calculatesAverageFpsAndFrameTime() {
        FrameMetrics metrics = new FrameMetrics(81, 1000, 24000, false, 0.0);
        metrics.recordFrame(0.016);
        metrics.recordFrame(0.016);

        assertEquals(62.5, metrics.averageFps(), 0.0001);
        assertEquals(16.0, metrics.averageFrameTimeMillis(), 0.0001);
    }

    @Test
    void emptyWindowHasZeroAverages() {
        FrameMetrics metrics = new FrameMetrics(0, 0, 0, false, 0.0);

        assertEquals(0.0, metrics.averageFps());
        assertEquals(0.0, metrics.averageFrameTimeMillis());
    }

    @Test
    void calculatesPercentilesAndOnePercentLowFromKnownSamples() {
        FrameMetrics metrics = new FrameMetrics(0, 0, 0, false, 0.0, 5);
        metrics.recordFrame(0.010);
        metrics.recordFrame(0.020);
        metrics.recordFrame(0.030);
        metrics.recordFrame(0.040);
        metrics.recordFrame(0.050);

        assertEquals(30.0, metrics.p50FrameMillis());
        assertEquals(50.0, metrics.p95FrameMillis());
        assertEquals(50.0, metrics.p99FrameMillis());
        assertEquals(20.0, metrics.onePercentLowFps());
    }

    @Test
    void reportContainsConfigurationAndWorkerMetrics() {
        FrameMetrics metrics = new FrameMetrics(0, 0, 0, false, 0.0, 4);
        metrics.recordFrame(0.016);
        metrics.recordWorker(2_000_000, 3);

        PerformanceReport report = metrics.snapshot(1920, 1080, "test hardware");

        assertEquals(1920, report.width());
        assertEquals(1080, report.height());
        assertEquals(2.0, report.averageWorkerMillis());
        assertTrue(report.toJson().contains("test hardware"));
        assertTrue(report.csvRow().contains("1920"));
    }
}
