package com.norbertfila.core;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class HeadlessBenchmarkTest {
    @Test
    void rejectsInvalidWorkloadsInsteadOfMeasuringTheDefaults() {
        for (String value : new String[] {
            "--rd=-1",
            "--far=129",
            "--scene=unknown",
            "--timeout=0",
            "--ticks=0",
            "--every=-1",
            "--seed=",
            "--genWorkers=0",
            "--meshWorkers=65",
            "--farWorkers=0",
            "--typo=1"
        }) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> HeadlessBenchmark.Options.parse(new String[] {"--headless", value}),
                    value);
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> HeadlessBenchmark.Options.parse(new String[] {"--headless", "--rd=2", "--rd=4"}));
    }

    @Test
    @Timeout(45)
    void waitsForAllSectionsRunsExactTicksAndValidatesTheFinalSave(@TempDir Path temp) throws Exception {
        Path output = temp.resolve("nested/events.jsonl");
        UUID run = UUID.randomUUID();
        HeadlessBenchmark.run(
                new String[] {
                    // Run past the first removal. Placing stone in an already solid section can be a no-op.
                    "--headless", "--rd=2", "--seed=123", "--scene=edits", "--ticks=37", "--every=1", "--out=" + output
                },
                run);
        var lines = Files.readAllLines(output);
        assertTrue(lines.stream().allMatch(line -> line.contains("\"runId\":\"" + run + "\"")));
        assertTrue(lines.stream().allMatch(line -> line.contains("\"schema\":2,")));
        var events = lines.stream()
                .filter(line -> !line.contains("\"event\":\"progress\""))
                .toList();
        assertEquals(41, events.size());
        var started = events.getFirst();
        assertTrue(started.contains("\"event\":\"started\""));
        assertTrue(started.contains("\"simulationDistance\":2,"));
        assertTrue(started.contains("\"maxHeapBytes\":" + Runtime.getRuntime().maxMemory()));
        assertTrue(started.contains("\"cpus\":" + Runtime.getRuntime().availableProcessors()));
        assertTrue(started.contains("\"os\":\"" + System.getProperty("os.name")));
        assertTrue(started.contains("\"jfr\":"));
        assertTrue(events.get(1).contains("\"event\":\"spawnReady\""));
        var settled = events.get(2);
        assertTrue(settled.contains("\"event\":\"settled\""));
        assertTrue(settled.contains("\"residents\":500,"));
        assertTrue(settled.contains("\"generationPending\":0,"));
        assertTrue(settled.contains("\"meshPending\":0,"));
        assertTrue(settled.contains("\"remeshPending\":0,"));
        assertTrue(settled.contains("\"movementWaiting\":false,"));
        assertTrue(settled.contains("\"movementWaitingTicks\":0,"));
        for (int tick = 1; tick <= 37; tick++) {
            assertTrue(events.get(tick + 2).contains("\"event\":\"tick\""));
            assertTrue(events.get(tick + 2).contains("\"tick\":" + tick + ","));
        }
        var end = events.getLast();
        assertTrue(end.contains("\"event\":\"complete\""));
        assertTrue(end.contains("\"saveSequence\":1,"));
        assertTrue(end.contains("\"savedRevision\":1,"));
        assertTrue(end.contains("\"saveFailed\":false,"));
        assertTrue(end.matches(".*\"saveNs\":[1-9][0-9]*,.*"));
        assertFalse(end.contains("\"editedSections\":0,"));
        assertTrue(end.contains("\"tickP95Ms\":"));
    }
}
