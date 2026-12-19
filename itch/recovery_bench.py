"""Inject a crash before rename, time clean JVM restarts and verify every final order and level."""
import argparse
import csv
import itertools
from pathlib import Path
import shutil
import statistics
import subprocess
import tempfile
import time

try:
    import psutil
except ImportError:
    psutil = None


# Pinned file hashes from samples.py and quote digests from the independent lockstep audit.
CASES = {
    "01302019": (18_000_000, "313f80159e52a095", "2756e53e880b1edc95a4e67b1d7d9e912b7d71e41fd75d879fc9719888b626a0"),
    "01302020": (6_000_000, "80d86cc360d5179c", "6833296c1f9b51ffcbe38cbf396d536e55a047ca43671f07d14d1f27d61831cd"),
}
JAVA = ["java", "-Xms32m", "-Xmx512m", "-XX:ActiveProcessorCount=2", "-Ditch.disposableWorker=true",
        "-cp", "build/classes", "itch.RecoveryDrill"]


def prepare(log, sha, total, paths):
    process = subprocess.run([*JAVA, "prepare", log, sha, paths["latest"], str(total)],
                             stdout=subprocess.PIPE, text=True)
    snapshots = sorted(paths["latest"].glob("*.snap"))
    pending = list(paths["latest"].glob(".pending-*.tmp"))
    if process.returncode != 73 or len(snapshots) != 2 or len(pending) != 1:
        raise RuntimeError("crash injection did not leave the expected staging file")
    for file in snapshots:
        shutil.copyfile(file, paths["fallback"] / file.name)
    # Flip a payload byte only in the disposable copy of the latest checkpoint.
    with (paths["fallback"] / snapshots[-1].name).open("r+b") as bad:
        bad.seek(124)
        byte = bad.read(1)[0]
        bad.seek(124)
        bad.write(bytes([byte ^ 1]))
    return list(csv.reader(process.stdout.splitlines()))


def trial(log, sha, total, digest, path, arm):
    command = [*JAVA, "run", log, sha, path, str(total), digest]
    start = time.perf_counter_ns()
    with subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as worker:
        ready = worker.stdout.readline().strip().split(",")
        elapsed_ms = (time.perf_counter_ns() - start) / 1e6
        peak = ""
        if psutil is not None and worker.poll() is None:
            peak = getattr(psutil.Process(worker.pid).memory_info(), "peak_wset", "")
        levels, _ = worker.communicate("V\n", timeout=90)
        if worker.returncode != 0 or len(ready) != 6:
            raise RuntimeError(f"recovery failed for {log.name} {arm}")
    expected = {"full": (0, 0), "latest": (total * 95 // 100, 0), "fallback": (total // 2, 1)}
    if (int(ready[0]), int(ready[1])) != expected[arm] or ready[4] != digest:
        raise RuntimeError("incorrect generation or digest")
    return [*ready, round(elapsed_ms, 3), peak, int(levels.strip()), 0]


def benchmark(directory, output):
    output.mkdir(parents=True, exist_ok=True)
    with (output / "recovery.csv").open("w", newline="") as runs, (output / "saves.csv").open("w", newline="") as saves:
        record = csv.writer(runs, lineterminator="\n")
        save = csv.writer(saves, lineterminator="\n")
        record.writerow(["date", "round", "position", "mode", "restored_frames", "rejected", "replayed_frames",
                         "orders", "digest", "java_ms", "launch_to_ready_ms", "peak_working_set_bytes", "levels",
                         "mismatches"])
        save.writerow(["date", "frame", "orders", "bytes", "save_ms"])
        for date, (total, digest, sha) in CASES.items():
            log = directory / f"{date}.itch"
            with tempfile.TemporaryDirectory(dir=output) as tmp:
                paths = {arm: Path(tmp) / arm for arm in ("full", "latest", "fallback")}
                for path in paths.values():
                    path.mkdir()
                for row in prepare(log, sha, total, paths):
                    save.writerow([date, *row])
                saves.flush()
                times = {arm: [] for arm in paths}
                for run, order in enumerate(itertools.permutations(paths), 1):
                    for position, arm in enumerate(order, 1):
                        row = trial(log, sha, total, digest, paths[arm], arm)
                        record.writerow([date, run, position, arm, *row])
                        runs.flush()
                        times[arm].append(row[6])
                    print(date, "round", run, "verified", flush=True)
                for arm, values in times.items():
                    print(date, arm, "median launch to ready (ms)", round(statistics.median(values), 3))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--output", type=Path, default=Path("build/recovery"))
    args = parser.parse_args()
    benchmark(args.directory, args.output)
