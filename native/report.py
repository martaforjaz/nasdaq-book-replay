"""Validate archived run counts, workload sizes, golden digests and comparison results."""
import argparse
import csv
from pathlib import Path
from statistics import median

from compare import CASES


def read(path):
    with path.open() as source:
        return list(csv.DictReader(source))


def require(condition, message):
    if not condition:
        raise ValueError(message)


def summary(folder):
    timing = read(folder / "cpu.csv")
    tails = read(folder / "cpu-latency.csv")
    require(len(timing) == 24 and len(tails) == 12, "replay measurement counts")
    for date, (frames, quotes, orders, digest, _) in CASES.items():
        for name in ("Java", "C++"):
            def select(records):
                return [r for r in records if r["date"] == date and r["engine"] == name]

            rows, latency = select(timing), select(tails)
            require(len(rows) == 6 and len(latency) == 3, "missing timing rounds")
            require(all((int(r["quotes"]), int(r["open_orders"]), r["digest"]) == (quotes, orders, digest)
                        for r in rows + latency), "replay digest, orders or quotes")
            require(all(int(r["frames"]) == frames for r in rows), "frame count")
            rate = median(frames * 1000 / int(r["elapsed_ns"]) for r in rows)
            p99 = median(int(r["p99_ns"]) for r in latency)
            print(f"{date} {name} {rate:.3f} M frames/s, p99 {p99} ns")
        ticker = "AAPL" + date[4:]
        records = read(folder / (ticker + "-timings.csv"))
        require(len(records) == 75, "expected three sizes, five methods and five rounds")
        for row in records:
            is_gpu = row["method"].startswith("cuda_")
            require(float(row["wall_ms"]) > 0, "nonpositive wall time")
            for name in ("kernel_ms", "h2d_ms", "d2h_ms"):
                require((is_gpu and float(row[name]) > 0) or (not is_gpu and not row[name]),
                        "incorrect transfer or kernel record")
        for n in (4096, 32768, 131072):
            for method in ("cpu_1", "cpu_omp", "cuda_1", "cuda_3", "cuda_9"):
                rows = [r for r in records if int(r["paths"]) == n and r["method"] == method]
                require(len(rows) == 5 and {int(r["round"]) for r in rows} == set(range(1, 6))
                        and {int(r["position"]) for r in rows} == set(range(1, 6)), "rounds or rotation")
                require(all(int(r["results_checked"]) == n * 9 and int(r["features_checked"]) == n
                            and int(r["differences"]) == 0 for r in rows), "incorrect result")
                wall = median(float(r["wall_ms"]) for r in rows)
                kernel = median(float(r["kernel_ms"] or 0) for r in rows)
                threads = int(rows[0]["cpu_threads"])
                print(f"{ticker} {n:6} {method:8} CPU threads {threads} wall {wall:.4f} ms kernel {kernel:.4f} ms")
        results = read(folder / (ticker + "-costs.csv"))
        require(len(results) == 9 and all(int(r["paths"]) == 131072 and float(r["mean_impact_usd"]) >= 0
                                          and 0 <= float(r["mean_final_shares"]) <= 1024 for r in results),
                "policy results")
        require({(r["liquidity"], r["strategy"]) for r in results}
                == {(d, p) for d in ("half", "actual", "double") for p in ("uniform", "depth", "adaptive")},
                "expected three policies at three depths")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path, nargs="?", default=Path(__file__).parent / "results")
    summary(parser.parse_args().folder)
