import unittest
import csv
import tempfile
from pathlib import Path
from compare import compare, load, KEYS, METRICS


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
        key = ("FLY_NEW", "8", "64")
        self.assertIn("3.000 -> 3.000", compare({key: rows}, {key: rows}))
        with self.assertRaises(ValueError):
            compare({key: rows}, {})
        with self.assertRaises(ValueError):
            compare({key: rows[:1]}, {key: rows})


if __name__ == "__main__":
    unittest.main()
