package com.norbertfila;

import com.norbertfila.core.Game;
import com.norbertfila.core.GameBenchmark;
import com.norbertfila.core.HeadlessBenchmark;
import com.norbertfila.diagnostics.DiagnosticsLog;
import java.util.logging.Level;

public final class Main {
    public static void main(String[] args) {
        DiagnosticsLog diagnostics = DiagnosticsLog.install();
        try {
            if (args.length > 0 && args[0].equals("--headless")) HeadlessBenchmark.run(args, diagnostics.runId());
            else if (GameBenchmark.requested()) new GameBenchmark().run(diagnostics.runId());
            else new Game().run();
        } catch (Throwable failure) {
            DiagnosticsLog.logger(Main.class).log(Level.SEVERE, "Game terminated with an uncaught failure", failure);
            if (failure instanceof RuntimeException runtime) throw runtime;
            if (failure instanceof Error error) throw error;
            throw new IllegalStateException("Game terminated with a checked failure", failure);
        } finally {
            diagnostics.close();
        }
    }
}
