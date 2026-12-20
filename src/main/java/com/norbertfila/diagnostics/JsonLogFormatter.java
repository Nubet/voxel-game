package com.norbertfila.diagnostics;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.UUID;
import java.util.logging.Formatter;
import java.util.logging.LogRecord;

/** FileHandler formats synchronously on the publishing thread, including worker exceptions. */
final class JsonLogFormatter extends Formatter {
    private final String runId;

    JsonLogFormatter(UUID runId) {
        this.runId = runId.toString();
    }

    @Override
    public String format(LogRecord record) {
        var line = new JsonLine()
                .put("schema", 1)
                .put("runId", runId)
                .put("time", record.getInstant().toString())
                .put("sequence", record.getSequenceNumber())
                .put("level", record.getLevel().getName())
                .put("logger", record.getLoggerName())
                .put("thread", Thread.currentThread().getName())
                .put("threadId", record.getLongThreadID())
                .put("context", RuntimeContext.value());
        Object[] params = record.getParameters();
        if (params != null && params.length == 1 && params[0] instanceof JsonLine metrics) {
            line.put("event", record.getMessage()).putObject("metrics", metrics);
        } else {
            line.put("message", formatMessage(record));
        }
        if (record.getThrown() != null) {
            var trace = new StringWriter();
            record.getThrown().printStackTrace(new PrintWriter(trace));
            line.put("exception", record.getThrown().getClass().getName()).put("stack", trace.toString());
        }
        return line + "\n";
    }
}
