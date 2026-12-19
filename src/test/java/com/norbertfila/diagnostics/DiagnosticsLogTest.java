package com.norbertfila.diagnostics;

import static org.junit.jupiter.api.Assertions.*;

import com.norbertfila.streaming.ChunkScheduler;
import com.norbertfila.streaming.ChunkTask;
import com.norbertfila.world.ChunkPos;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class DiagnosticsLogTest {
    @TempDir
    Path root;

    @Test
    @Timeout(10)
    void capturesWorkerFailuresAndEngineLogsWithoutTakingOverOtherLoggers() throws Exception {
        var application = Logger.getLogger("com.norbertfila");
        var handlers = application.getHandlers();
        var parents = application.getUseParentHandlers();
        var level = application.getLevel();
        var global = Logger.getLogger("").getHandlers();
        var handler = Thread.getDefaultUncaughtExceptionHandler();
        var directory = root.resolve("100% local");
        try (var log = new DiagnosticsLog(directory)) {
            assertArrayEquals(global, Logger.getLogger("").getHandlers());
            Logger.getLogger("com.norbertfila.core.Game").warning("game");
            Logger.getLogger("com.norbertfila.persistence.SaveScheduler").warning("save");
            Logger.getLogger("unrelated.library").info("foreign");
            DiagnosticsLog.context("session=73");
            try (var pool = new ChunkScheduler<String>(1, 2, 2)) {
                assertTrue(pool.submit(new ChunkTask<>(new ChunkPos(-3, 4, 0), 17, () -> {
                    throw new IllegalStateException("line one\n\"line two\"");
                })));
                while (pool.pollReady() == null) Thread.sleep(2);
            } finally {
                DiagnosticsLog.context(null);
            }
        }
        assertArrayEquals(handlers, application.getHandlers());
        assertEquals(parents, application.getUseParentHandlers());
        assertEquals(level, application.getLevel());
        assertSame(handler, Thread.getDefaultUncaughtExceptionHandler());
        List<String> lines;
        try (var files = Files.list(directory)) {
            lines = Files.readAllLines(files.findFirst().orElseThrow());
        }
        assertEquals(5, lines.size());
        assertTrue(lines.get(1).contains("\"message\":\"game\""));
        assertTrue(lines.get(2).contains("\"message\":\"save\""));
        String worker = lines.get(3);
        assertTrue(worker.contains("\"thread\":\"chunk-worker-0\""));
        assertTrue(worker.contains("\"context\":\"session=73\""));
        assertTrue(worker.contains("token=17"));
        assertTrue(worker.contains("java.lang.IllegalStateException"));
        assertTrue(worker.contains("line one\\n\\\"line two\\\""));
        assertTrue(lines.stream().allMatch(line -> line.startsWith("{") && line.endsWith("}")));
    }

    @Test
    void unreadableLogDirectoryDoesNotStopTheGameOrLeakHandlers() throws IOException {
        var application = Logger.getLogger("com.norbertfila");
        var handlers = application.getHandlers();
        try (var log = new DiagnosticsLog(Files.createFile(root.resolve("file")))) {
            assertEquals(handlers.length + 1, application.getHandlers().length);
        }
        assertArrayEquals(handlers, application.getHandlers());
    }

    @Test
    void encodesControlCharactersAndSurrogatesInOneRecord() {
        var line = new JsonLine().put("a\"", "\\\0\u001b\r\n\t🌍ż").put("n", -7).put("missing", null);
        assertEquals(
                "{\"a\\\"\":\"\\\\\\u0000\\u001b\\r\\n\\t\\ud83c\\udf0dż\",\"n\":-7,\"missing\":null}",
                line.toString());
    }
}
