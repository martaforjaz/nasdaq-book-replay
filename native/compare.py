"""Run the same binary replay in Java and C++ on alternating, fresh single-writer processes."""
import argparse
import csv
import hashlib
from pathlib import Path
import statistics
import subprocess

CASES = {
    "01302019": (18_000_000, 16_674_160, 1_511_464, "313f80159e52a095",
                 "2756e53e880b1edc95a4e67b1d7d9e912b7d71e41fd75d879fc9719888b626a0"),
    "01302020": (6_000_000, 5_752_878, 15_943, "80d86cc360d5179c",
                 "6833296c1f9b51ffcbe38cbf396d536e55a047ca43671f07d14d1f27d61831cd"),
}
JAVA = ["java", "-Xms2g", "-Xmx2g", "-XX:ActiveProcessorCount=2",
        "-cp", "build/classes", "itch.NativeParity"]
CPP = ["build/replay"]


def audit(path):
    with subprocess.Popen([*JAVA, "audit", path], stdout=subprocess.PIPE) as src:
        check = subprocess.run([*CPP, "audit", path], stdin=src.stdout, stdout=subprocess.PIPE, text=True)
        src.stdout.close()
        check.check_returncode()
        if src.wait():
            raise RuntimeError("Java stream failed")
    return check.stdout.strip()


def run(directory, output):
    output.mkdir(parents=True, exist_ok=True)
    with (output / "native-parity.txt").open("w") as parity, (output / "cpu.csv").open("w", newline="") as raw:
        writer = csv.writer(raw, lineterminator="\n")
        writer.writerow(["date", "engine", "process", "position", "pass", "frames", "elapsed_ns",
                         "quotes", "digest", "open_orders"])
        for date, (frames, quotes, orders, digest, sha) in CASES.items():
            path = directory / (date + ".itch")
            with path.open("rb") as stream:
                if hashlib.file_digest(stream, "sha256").hexdigest() != sha:
                    raise ValueError("incorrect input " + str(path))
            match = audit(path)
            print(date, match, flush=True)
            print(date, match, file=parity, flush=True)
            engines = [("Java", JAVA), ("C++", CPP)]
            rates = {name: [] for name, _ in engines}
            for trial in range(2):
                for position, (name, cmd) in enumerate(engines, 1):
                    result = subprocess.check_output([*cmd, "bench", path, "2", "3"], text=True)
                    rows = list(csv.reader(result.splitlines()))
                    if len(rows) != 3:
                        raise RuntimeError("missing rounds")
                    for row in rows:
                        if row[2:] != [str(quotes), digest, str(orders)]:
                            raise ValueError("wrong result in measured run")
                        writer.writerow([date, name, trial + 1, position, row[0], frames, *row[1:]])
                        rates[name].append(frames * 1000 / int(row[1]))
                    raw.flush()
                    print(date, name, trial + 1, "verified", flush=True)
                engines.reverse()
            for name, values in rates.items():
                print(date, name, "median M frames/s", round(statistics.median(values), 3))

    with (output / "cpu-latency.csv").open("w", newline="") as raw:
        writer = csv.writer(raw, lineterminator="\n")
        writer.writerow(["date", "engine", "pass", "p95_ns", "p99_ns", "p999_ns", "timer_pair_p99_ns",
                         "quotes", "digest", "open_orders"])
        for date, (_, quotes, orders, digest, _) in CASES.items():
            path = directory / (date + ".itch")
            for name, cmd in engines:
                result = subprocess.check_output([*cmd, "tail", path, "2", "3"], text=True)
                rows = list(csv.reader(result.splitlines()))
                if len(rows) != 3:
                    raise RuntimeError("missing latency rounds")
                for row in rows:
                    if row[5:] != [str(quotes), digest, str(orders)]:
                        raise ValueError("wrong result in latency run")
                    writer.writerow([date, name, *row])
                print(date, name, "p99 (ns)", statistics.median(int(row[2]) for row in rows), flush=True)
            engines.reverse()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--output", type=Path, default=Path("build/results"))
    args = parser.parse_args()
    run(args.directory, args.output)
