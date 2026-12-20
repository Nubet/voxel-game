import csv
import json
import tempfile
import unittest
from pathlib import Path

from compare import HEADLESS_KEYS, HEADLESS_METRICS, KEYS, METRICS, compare, load


class CompareTest(unittest.TestCase):
    def test_rejects_diagnostic_and_duplicate_runs(self):
        row = {key: "10" for key in KEYS}
        row.update(schema="3", runId="one", settleTimedOut="false", droppedCommands="0", jfr="true")
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "run.csv"
            def write(rows):
                with path.open("w", newline="", encoding="utf-8") as target:
                    writer = csv.DictWriter(target, fieldnames=row.keys())
                    writer.writeheader()
                    writer.writerows(rows)
            write([row])
            with self.assertRaises(ValueError):
                load(directory)
            row["jfr"] = "false"
            write([row, row])
            with self.assertRaises(ValueError):
                load(directory)

    def test_groups_by_requested_workload_and_frame_cap(self):
        row = dict.fromkeys(KEYS, "1")
        row.update(schema="3", settleTimedOut="false", droppedCommands="0", jfr="false")
        rows = [
            dict(row, runId="a", frameRateLimit="0", measuredS="1.001"),
            dict(row, runId="b", frameRateLimit="0", measuredS="0.997"),
            dict(row, runId="c", frameRateLimit="120", measuredS="1.001"),
            dict(row, runId="d", frameRateLimit="0", measuredS="1.100", requestedS="1.1"),
            dict(row, runId="e", frameRateLimit="0", measuredS="1.001", hidden="false"),
        ]
        with tempfile.TemporaryDirectory() as directory:
            with (Path(directory) / "runs.csv").open("w", newline="", encoding="utf-8") as target:
                writer = csv.DictWriter(target, fieldnames=rows[0].keys())
                writer.writeheader()
                writer.writerows(rows)
            self.assertEqual(sorted(len(group) for group in load(directory).values()), [1, 1, 1, 2])

    def test_requires_independent_runs_and_matching_workloads(self):
        rows = [dict(runId=str(i), **{k: str(i + 1) for k in METRICS}) for i in range(5)]
        other = [dict(r, runId="new-" + r["runId"]) for r in rows]
        key = ("FLY_NEW", "8", "64") + ("1",) * (len(KEYS) - 3)
        self.assertIn("3.000 -> 3.000", compare({key: rows}, {key: other}))
        for invalid in ({}, {key: rows}, {key: other[:4]}, {key: other + other}):
            with self.assertRaises(ValueError):
                compare({key: rows}, invalid)
        for value in ("NaN", "inf", "", None, "-1"):
            with self.subTest(value=value), self.assertRaises(ValueError):
                other[0]["fps"] = value
                compare({key: rows}, {key: other})


def trace(run, water=1):
    common = dict(schema=2, runId=run, scene="WATER", seed=123, rd=2, far=4)
    start = dict.fromkeys(HEADLESS_KEYS, 1)
    start.update(common, event="started", elapsedNs=1, jfr=False, targetTicks=5, traceEvery=2)
    frame = dict(common, failedJobs=0, farFailed=0, saveFailed=False, spawnReadyNs=2)
    settled = dict.fromkeys(HEADLESS_METRICS, 0)
    settled.update(frame, event="settled", tick=0, elapsedNs=4, settledNs=3, x=-1.5, y=50, z=0.5,
                   ready=True, generationPending=0, meshPending=0, remeshPending=0, outstandingAcks=0,
                   farPending=0, farTiles=4, farDesired=4, allocatedBytes=20, residents=500)
    return [
        start,
        dict(frame, event="progress", elapsedNs=2),
        dict(frame, event="spawnReady", elapsedNs=2),
        settled,
        dict(frame, event="tick", elapsedNs=5, tick=2),
        dict(frame, event="tick", elapsedNs=6, tick=4),
        dict(settled, event="complete", elapsedNs=7, tick=5, saveSequence=1, savedRevision=1,
             saveBytes=272, x=90, residents=600, waterP95Ms=water, allocatedBytes=55),
    ]


class HeadlessCompareTest(unittest.TestCase):
    def read(self, events):
        with tempfile.TemporaryDirectory() as directory:
            with (Path(directory) / "runs.jsonl").open("w", encoding="utf-8") as target:
                for event in events:
                    print(json.dumps(event), file=target)
            return load(directory, headless=True)

    def test_summarizes_appended_runs_and_keeps_the_load_snapshot_separate(self):
        before = self.read(e for i in range(5) for e in trace(f"a{i}", i + 1))
        after = self.read(e for i in range(5) for e in trace(f"b{i}", (i + 1) / 2))
        group, = json.loads(compare(before, after, headless=True, as_json=True))
        self.assertEqual(group["workload"]["x"], -1.5)
        self.assertEqual(group["baselineRuns"], 5)
        m = group["metrics"]
        self.assertEqual(m["residents"]["baseline"]["median"], 500)
        self.assertEqual(m["waterP95Ms"]["baseline"], {"median": 3, "min": 1, "max": 5})
        self.assertEqual(m["waterP95Ms"]["changePct"], -50)
        self.assertIsNone(m["ticksOverBudget"]["changePct"])
        self.assertEqual(m["loadAllocatedBytes"]["candidate"]["median"], 20)
        self.assertEqual(m["postLoadAllocatedBytes"]["candidate"]["median"], 35)

    def test_rejects_mismatched_environment_or_trace_frequency(self):
        for key in ("traceEvery", "generatorVersion", "cpus", "simulationDistance", "meshWorkers", "maxHeapBytes"):
            other = trace("b")
            other[0][key] += 1
            if key == "traceEvery":
                other[4]["tick"] = 3
                del other[5]
            with self.subTest(key=key), self.assertRaisesRegex(ValueError, "Unmatched workload"):
                compare(self.read(trace("a")), self.read(other), headless=True)

    def test_rejects_invalid_milestones_and_partial_or_repeated_runs(self):
        for index, fields in [
            (0, {"schema": 1}), (0, {"jfr": True}), (1, {"runId": "other"}), (2, {"event": "failed"}),
            (3, {"outstandingAcks": 1}), (3, {"farTiles": 2}), (3, {"farFailed": 1}),
            (4, {"tick": 3}), (4, {"elapsedNs": 1}), (5, {"saveFailed": True}), (5, {"seed": 0}),
            (6, {"tick": 4}), (6, {"savedRevision": -1}), (6, {"failedJobs": 1}), (6, {"settledNs": 5}),
        ]:
            events = trace("a")
            events[index].update(fields)
            with self.subTest(fields=fields), self.assertRaises(ValueError):
                self.read(events)
        events = trace("a")
        for invalid in (events[:-1], events + events, events[1:], events[:5] + events[6:]):
            with self.assertRaises(ValueError):
                self.read(invalid)

    def test_trace_can_be_disabled(self):
        events = trace("a")
        events[0]["traceEvery"] = 0
        self.assertEqual(len(self.read(events[:4] + events[-1:])), 1)


if __name__ == "__main__":
    unittest.main()
