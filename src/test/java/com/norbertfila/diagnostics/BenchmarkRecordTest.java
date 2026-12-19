package com.norbertfila.diagnostics;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BenchmarkRecordTest {
    @Test
    void appendsEachSampleOnOneLineUnderTheSameHeader(@TempDir Path root) throws IOException {
        var path = Files.createFile(root.resolve("runs.csv"));
        new BenchmarkRecord().put("scene", "a,b\nc").put("ms", 2.5).appendTo(path);
        new BenchmarkRecord().put("scene", "fly").put("ms", 1.0).appendTo(path);
        assertEquals(List.of("scene,ms", "a;b c,2.500", "fly,1.000"), Files.readAllLines(path));
    }

    @Test
    void mismatchedHeaderLeavesPreviousResultsIntact(@TempDir Path root) throws IOException {
        var path = root.resolve("runs.csv");
        new BenchmarkRecord().put("old", 1).appendTo(path);
        var next = new BenchmarkRecord().put("new", 2);
        assertThrows(IOException.class, () -> next.appendTo(path));
        assertEquals(List.of("old", "1"), Files.readAllLines(path));
    }
}
