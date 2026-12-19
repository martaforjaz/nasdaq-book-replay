"""Build and run the pinned JMH benchmark with Java 21 on PATH."""
import argparse
import csv
import hashlib
import json
import os
from pathlib import Path
import statistics
import subprocess
import tempfile
import urllib.request

from samples import SOURCES


ARTIFACTS = {
    "org/openjdk/jmh/jmh-core/1.37/jmh-core-1.37.jar":
        "dc0eaf2bbf0036a70b60798c785d6e03a9daf06b68b8edb0f1ba9eb3421baeb3",
    "org/openjdk/jmh/jmh-generator-annprocess/1.37/jmh-generator-annprocess-1.37.jar":
        "6a5604b5b804e0daca1145df1077609321687734a8b49387e49f10557c186c77",
    "net/sf/jopt-simple/jopt-simple/5.0.4/jopt-simple-5.0.4.jar":
        "df26cc58f235f477db07f753ba5a3ab243ebe5789d9f89ecf68dd62ea9a66c28",
    "org/apache/commons/commons-math3/3.6.1/commons-math3-3.6.1.jar":
        "1e56d7b058d28b65abd256b8458e3885b674c1d588fa43cd7d1cbb9c7ef2b308",
}


def dependencies(folder):
    folder.mkdir(parents=True, exist_ok=True)
    jars = []
    for relative, sha in ARTIFACTS.items():
        path = folder / Path(relative).name
        if path.exists():
            data = path.read_bytes()
        else:
            with urllib.request.urlopen("https://repo.maven.apache.org/maven2/" + relative, timeout=45) as src:
                data = src.read()
        if hashlib.sha256(data).hexdigest() != sha:
            raise ValueError(f"{path.name} SHA-256 mismatch")
        if not path.exists():
            path.write_bytes(data)
        jars.append(str(path))
    return os.pathsep.join(jars)


def run(folder):
    jars = dependencies(folder / "jmh")
    sources = sorted(Path(__file__).parent.glob("*.java"))
    with tempfile.TemporaryDirectory() as classes:
        subprocess.run(["javac", "-cp", jars, "-processor", "org.openjdk.jmh.generators.BenchmarkProcessor",
                        "-d", classes, *sources], check=True)
        subprocess.run(["java", "-cp", classes + os.pathsep + jars, "org.openjdk.jmh.Main", "itch.Bench",
                        "-foe", "true", "-prof", "gc", "-rf", "json", "-rff", folder / "jmh.json"],
                       env={**os.environ, "ITCH_DIR": str(folder)}, check=True)


def report(results):
    # Export raw measurements without machine-specific paths in JMH's JVM metadata.
    with results.with_suffix(".csv").open("w", newline="") as file:
        output = csv.writer(file, lineterminator="\n")
        output.writerow(["date", "engine", "fork", "round", "frames", "seconds", "allocated_bytes"])
        for row in json.loads(results.read_text()):
            date = row["params"]["date"]
            engine = row["params"]["engine"]
            frames = SOURCES[date][1]
            times = row["primaryMetric"]["rawData"]
            allocations = row["secondaryMetrics"]["gc.alloc.rate.norm"]["rawData"]
            rates, per_frame = [], []
            for i, trial in enumerate(times):
                for j, seconds in enumerate(trial):
                    allocated = allocations[i][j]
                    output.writerow([date, engine, i + 1, j + 1, frames, seconds, allocated])
                    rates.append(frames / seconds / 1e6)
                    per_frame.append(allocated / frames)
            print(f"{date} {engine:10} {statistics.median(rates):.3f} M frames/s"
                  f" ({min(rates):.3f}-{max(rates):.3f}), {statistics.median(per_frame):.3f} B/frame")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--report-only", action="store_true")
    args = parser.parse_args()
    target = args.directory.resolve()
    if not args.report_only:
        run(target)
    report(target / "jmh.json")
