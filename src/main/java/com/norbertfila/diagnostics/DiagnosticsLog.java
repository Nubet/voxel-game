package com.norbertfila.diagnostics;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.UUID;
import java.util.logging.ConsoleHandler;
import java.util.logging.FileHandler;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Owns only the application's JUL handlers for the lifetime of one game run. */
public final class DiagnosticsLog implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger("com.norbertfila");
    private static final DateTimeFormatter START_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private final Level previousLevel = LOG.getLevel();
    private final boolean previousParents = LOG.getUseParentHandlers();
    private final Thread.UncaughtExceptionHandler previousHandler = Thread.getDefaultUncaughtExceptionHandler();
    private final Thread.UncaughtExceptionHandler uncaught = (thread, failure) -> {
        LOG.log(Level.SEVERE, "Uncaught exception on " + thread.getName(), failure);
        if (previousHandler != null) previousHandler.uncaughtException(thread, failure);
    };
    private final ConsoleHandler console = new ConsoleHandler();
    private final UUID runId = UUID.randomUUID();
    private FileHandler file;
    private boolean closed;

    public static DiagnosticsLog install() {
        return new DiagnosticsLog(System.getProperty("voxel.logDir", "logs"));
    }

    DiagnosticsLog(String location) {
        console.setLevel(Level.INFO);
        LOG.setUseParentHandlers(false);
        LOG.setLevel(Level.ALL);
        LOG.addHandler(console);
        try {
            Path directory = Path.of(location);
            Files.createDirectories(directory);
            String pattern = directory.toAbsolutePath().toString().replace("%", "%%") + "/voxel-"
                    + LocalDateTime.now().format(START_TIME) + "-%g.jsonl";
            file = new FileHandler(pattern, 4 * 1024 * 1024, 4, true);
            file.setEncoding(StandardCharsets.UTF_8.name());
            file.setFormatter(new JsonLogFormatter(runId));
            file.setLevel(Level.ALL);
            LOG.addHandler(file);
        } catch (IOException | InvalidPathException failure) {
            LOG.log(Level.WARNING, "Cannot open diagnostics file, continuing with console logging", failure);
        }
        Thread.setDefaultUncaughtExceptionHandler(uncaught);
        LOG.info(() -> "Diagnostics started java=" + Runtime.version() + " os=" + System.getProperty("os.name")
                + " arch=" + System.getProperty("os.arch"));
    }

    public UUID runId() {
        return runId;
    }

    public static Logger logger(Class<?> source) {
        return Logger.getLogger(source.getName());
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        LOG.info("Diagnostics stopped");
        if (Thread.getDefaultUncaughtExceptionHandler() == uncaught)
            Thread.setDefaultUncaughtExceptionHandler(previousHandler);
        if (file != null) {
            LOG.removeHandler(file);
            file.close();
        }
        LOG.removeHandler(console);
        console.close();
        LOG.setLevel(previousLevel);
        LOG.setUseParentHandlers(previousParents);
    }
}
