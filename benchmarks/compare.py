import argparse
import csv
import json
import math
from collections import defaultdict
from pathlib import Path
from statistics import median


KEYS = ("scene", "rd", "far", "width", "height", "seed", "siteX", "siteZ",
        "clouds", "gpuTimers", "gpu", "glVersion", "java", "os", "cpus", "maxHeapMB",
        "directDraw", "requestedS", "simulationDistance", "hidden", "frameRateLimit",
        "generationWorkers", "meshingWorkers", "farWorkers")
METRICS = ("openToPlayableS", "settleS", "requestToUploadP95Ms", "requestToUploadP99Ms",
           "fps", "frameP95Ms", "frameP99Ms", "tickP95Ms", "ticksMissed",
           "streamingTickP95Ms", "lightTickP95Ms", "mobTickP95Ms", "waterTickP95Ms",
           "movementWaitingTicks", "totalAllocMBps", "gcMs", "renderP95Ms", "uploadP95Ms",
           "worldAllocMBps", "processCpuMsPerS", "discardedResults", "farBuildAvgMs")

HEADLESS_KEYS = ("scene", "rd", "far", "seed", "x", "y", "z", "generatorVersion", "targetTicks",
                 "traceEvery", "simulationDistance", "generationWorkers", "meshWorkers", "farWorkers",
                 "java", "os", "cpus", "maxHeapBytes")
LOAD_METRICS = ("spawnReadyNs", "settledNs", "residents", "farTiles", "generationNs", "meshNs",
                "farBuildNs", "acceptedCpuMeshes", "meshBytes", "discarded")
HEADLESS_METRICS = LOAD_METRICS + (
    "loadAllocatedBytes", "postLoadAllocatedBytes", "allocatedBytes", "tickP50Ms", "tickP95Ms", "tickP99Ms", "tickMaxNs",
    "ticksOverBudget", "streamingP95Ms", "lightP95Ms", "waterP95Ms", "mobsP95Ms",
    "waterUpdates", "movementWaitingTicks", "saveBytes", "saveNs", "readNs",
)


def game_rows(source):
    for row in csv.DictReader(source):
        if row.get("schema") != "3" or None in row:
            raise ValueError("expected schema 3 and one header per file")
        if row["jfr"] != "false":
            raise ValueError("diagnostic recordings cannot be used for A/B timing")
        if row["settleTimedOut"] != "false" or row["droppedCommands"] != "0":
            raise ValueError("incomplete workload")
        yield row


def headless_result(start, settled, end):
    if (end["savedRevision"] != end["saveSequence"] or end["saveSequence"] < 1
            or end["saveBytes"] <= 0):
        raise ValueError("inconsistent save")
    if end["spawnReadyNs"] != settled["spawnReadyNs"] or end["settledNs"] != settled["settledNs"]:
        raise ValueError("inconsistent load timings")
    # Flight and edits change both the position and cumulative counters after activation.
    return {
        **start, **end,
        **{k: settled[k] for k in LOAD_METRICS + ("x", "y", "z")},
        "loadAllocatedBytes": settled["allocatedBytes"],
        "postLoadAllocatedBytes": end["allocatedBytes"] - settled["allocatedBytes"],
    }


def headless_rows(source):
    # A file may contain several appended runs. Keep only the milestones in memory.
    start = spawn = settled = None
    for line in source:
        event = json.loads(line)
        if not isinstance(event, dict) or event.get("schema") != 2:
            raise ValueError("expected headless schema 2")
        kind = event["event"]
        if kind == "started" and start is None:
            if event["jfr"] is not False:
                raise ValueError("diagnostic recordings cannot be used for A/B timing")
            start = event
            elapsed = event["elapsedNs"]
            every = event["traceEvery"]
            target = event["targetTicks"]
            if type(every) is not int or type(target) is not int or every < 0 or target < 1:
                raise ValueError("invalid tick or trace count")
            next_tick = every
            continue
        if start is None or any(event[k] != start[k] for k in ("runId", "scene", "seed", "rd", "far")):
            raise ValueError("unexpected event or mismatched run")
        if kind == "failed":
            raise ValueError(f"run failed: {event.get('error', 'unknown')}")
        if (event["elapsedNs"] < elapsed or event["failedJobs"] != 0
                or event["farFailed"] != 0 or event["saveFailed"] is not False):
            raise ValueError("out-of-order event or worker failure")
        elapsed = event["elapsedNs"]
        if kind == "progress":
            continue
        if kind == "spawnReady" and spawn is None:
            spawn = event["spawnReadyNs"]
        elif kind == "settled" and spawn is not None and settled is None:
            pending = ("generationPending", "meshPending", "remeshPending", "outstandingAcks", "farPending")
            if (any(event[k] != 0 for k in pending) or event["farDesired"] != event["farTiles"]
                    or event["ready"] is not True or event["tick"] != 0 or event["spawnReadyNs"] != spawn
                    or not 0 <= spawn <= event["settledNs"] <= elapsed):
                raise ValueError("world did not settle")
            settled = event
        elif kind == "tick" and settled is not None and every and event["tick"] == next_tick <= target:
            next_tick += every
        elif kind == "complete" and settled is not None:
            if event["tick"] != target or (every and next_tick <= target):
                raise ValueError("incomplete tick trace")
            yield headless_result(start, settled, event)
            start = spawn = settled = None
        else:
            raise ValueError(f"unexpected {kind} event")
    if start is not None:
        raise ValueError("incomplete headless run")


def load(directory, headless=False):
    keys = HEADLESS_KEYS if headless else KEYS
    read = headless_rows if headless else game_rows
    groups = defaultdict(list)
    seen = set()
    for path in sorted(Path(directory).glob("*.jsonl" if headless else "*.csv")):
        try:
            with path.open(newline="", encoding="utf-8") as source:
                count = 0
                for row in read(source):
                    count += 1
                    key = tuple(row[k] for k in keys)
                    if not isinstance(row["runId"], str) or not row["runId"].strip():
                        raise ValueError("missing run ID")
                    if any(v is None or not str(v).strip() or (isinstance(v, float) and not math.isfinite(v))
                           for v in key):
                        raise ValueError("missing or invalid configuration")
                    identity = (row["runId"], None if headless else key)
                    if identity in seen:
                        raise ValueError("duplicate run for the same workload")
                    seen.add(identity)
                    groups[key].append(row)
                if count == 0:
                    raise ValueError("empty benchmark file")
        except (ValueError, KeyError, TypeError, csv.Error) as error:
            raise ValueError(f"{path}: {error}") from error
    if not groups:
        raise ValueError(f"{directory}: no benchmark rows")
    return groups


def summarize(rows, name):
    try:
        values = [float(row[name]) for row in rows]
    except (ValueError, KeyError, TypeError) as error:
        raise ValueError(f"missing or invalid metric {name}") from error
    if not all(math.isfinite(value) and value >= 0 for value in values):
        raise ValueError(f"invalid or unavailable metric {name}")
    return {"median": median(values), "min": min(values), "max": max(values)}


def report(baseline, candidate, headless=False):
    keys = HEADLESS_KEYS if headless else KEYS
    if baseline.keys() != candidate.keys():
        missing = next(iter(baseline.keys() ^ candidate.keys()))
        raise ValueError(f"Unmatched workload: {dict(zip(keys, missing))}")
    metrics = HEADLESS_METRICS if headless else METRICS
    result = []
    for key, before in baseline.items():
        after = candidate[key]
        first, second = ({r["runId"] for r in rows} for rows in (before, after))
        if (min(len(first), len(second)) < 5 or first & second
                or len(first) != len(before) or len(second) != len(after)):
            raise ValueError("At least five independent runs per configuration are required")
        changes = {}
        for name in metrics:
            a = summarize(before, name)
            b = summarize(after, name)
            change = (b["median"] / a["median"] - 1) * 100 if a["median"] else None
            changes[name] = {"baseline": a, "candidate": b, "changePct": change}
        result.append({"workload": dict(zip(keys, key)), "baselineRuns": len(before),
                       "candidateRuns": len(after), "metrics": changes})
    return result


def compare(baseline, candidate, headless=False, as_json=False):
    groups = report(baseline, candidate, headless)
    if as_json:
        return json.dumps(groups, indent=2, allow_nan=False)
    lines = []
    for group in groups:
        workload = group["workload"]
        lines.append("{scene} rd={rd} far={far} seed={seed}".format(**workload))
        for name, metric in group["metrics"].items():
            a, b = metric["baseline"], metric["candidate"]
            pct = metric["changePct"]
            change = f"{pct:+.1f}%" if pct is not None else "n/a"
            lines.append(f"  {name}: {a['median']:.3f} -> {b['median']:.3f} ({change}) "
                         f"ranges [{a['min']:.3f}, {a['max']:.3f}] / [{b['min']:.3f}, {b['max']:.3f}]")
    return "\n".join(lines)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Compare benchmark directories using at least five runs per side.")
    parser.add_argument("baseline")
    parser.add_argument("candidate")
    parser.add_argument("--headless", action="store_true",
                        help="Read headless JSONL schema 2 instead of game CSV schema 3")
    parser.add_argument("--json", action="store_true", help="Emit medians, ranges and percentage changes as JSON")
    args = parser.parse_args()
    try:
        print(compare(load(args.baseline, args.headless), load(args.candidate, args.headless),
                      args.headless, args.json))
    except ValueError as error:
        parser.error(str(error))
