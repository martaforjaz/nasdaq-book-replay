"""Validate archived paired runs and print medians. Only the Python standard library is required."""
from csv import DictReader
from pathlib import Path
from statistics import median
import sys


ARCHIVES = {
    "2756e53e880b1edc95a4e67b1d7d9e912b7d71e41fd75d879fc9719888b626a0": (18000000, 16674160, 1511464),
    "6833296c1f9b51ffcbe38cbf396d536e55a047ca43671f07d14d1f27d61831cd": (6000000, 5752878, 15943),
}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def report(path):
    with path.open(encoding="utf-8-sig", newline="") as file:
        rows = list(DictReader(file))
    require(len(rows) == 6, "expected three paired trials")
    require(len({r["archive_sha256"] for r in rows}) == 1, "inconsistent archives")
    for pos, r in enumerate(rows):
        require(int(r["trial"]) == pos // 2 + 1, "trial index")
        require(r["mode"] == ("clean" if pos in [0, 3, 4] else "faults"), "trial ordering")
        frames, quotes, orders = (int(r[k]) for k in ["frames", "quotes", "open_orders"])
        require((frames, quotes, orders) == ARCHIVES.get(r["archive_sha256"]),
                "unexpected sample")
        require(frames == int(rows[0]["frames"]), "mixed samples")
        require(int(r["burst"]) == 4096 and int(r["shards"]) == 2 and int(r["offered_fps"]) == 1500000,
                "load changed")
        require(all(int(r[k]) == 0 for k in ["visible_duplicates", "missing_quotes", "quote_differences"]),
                "output mismatch")
        for k, count in [("frames_s", frames), ("quotes_s", quotes)]:
            require(abs(float(r[k]) - count / float(r["elapsed_s"])) < 1.0, "throughput mismatch")
        require(0 < float(r["p50_ms"]) <= float(r["p99_ms"]) <= float(r["p999_ms"]) <= float(r["max_ms"]),
                "latency percentile order")
        require(0 < float(r["send_p99_ms"]) <= float(r["send_p999_ms"]) <= float(r["p999_ms"]),
                "TCP latency")
        gaps = int(r["gaps"])
        require(gaps * 16 == int(r["omitted_frames"]) and gaps * 512 == int(r["duplicate_frames"]),
                "unexpected sequence challenge")
        if r["mode"] == "clean":
            require(gaps == int(r["restarts"]) == int(r["suppressed_quotes"]) == 0, "fault in control")
        else:
            require(gaps == (20 if frames == 18000000 else 19) and int(r["restarts"]) == 1, "missing fault")
            require(int(r["replayed_frames"]) >= int(r["suppressed_quotes"]) > 0, "missing replay")
            require(0 < float(r["reconnected_ms"]) <= float(r["resumed_ms"]) <= float(r["caught_up_ms"]),
                    "restart ordering")
    for mode in ["clean", "faults"]:
        group = [r for r in rows if r["mode"] == mode]
        print(path.name, mode)
        for key in ["frames_s", "quotes_s", "p50_ms", "p99_ms", "p999_ms", "send_p99_ms",
                    "send_p999_ms", "reconnected_ms", "resumed_ms", "caught_up_ms"]:
            print(f"{key}: {median(float(r[key]) for r in group):,.4f}")


    return rows


def compare(first, second):
    for old, new in zip(first, second):
        for col in ["mode", "frames", "quotes", "gaps", "duplicate_frames", "omitted_frames", "restarts"]:
            require(old[col] == new[col], "different workload")
        if old["mode"] == "faults":
            require(int(new["replayed_frames"]) < int(old["replayed_frames"]),
                    "expected less replay after a later checkpoint")
    for condition in ["clean", "faults"]:
        print(f"Relative changes with four snapshots ({condition})")
        fields = ["p99_ms", "p999_ms", "frames_s"]
        if condition == "faults":
            fields.extend(["resumed_ms", "caught_up_ms", "replayed_frames"])
        for key in fields:
            before, after = [median(float(r[key]) for r in rows if r['mode'] == condition)
                             for rows in (first, second)]
            wins = sum(float(n[key]) < float(o[key]) for o, n in zip(first, second)
                       if o["mode"] == condition)
            print(f"{key}: {100 * (after / before - 1):+.2f}% ({wins}/3 lower)")


if __name__ == "__main__":
    root = Path(__file__).parent
    sources = sys.argv[1:] or [root / f"tcp-{policy}{date}.csv" for policy in ["", "fifths-"]
                                for date in (2019, 2020)]
    recorded = {}
    for source in map(Path, sources):
        data = report(source)
        key = data[0]["archive_sha256"]
        if key in recorded:
            compare(recorded[key], data)
        recorded[key] = data
