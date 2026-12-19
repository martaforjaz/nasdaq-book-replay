"""Independent integer arithmetic, adversarial frame tests and Java/C++ parity."""
import csv
import hashlib
from pathlib import Path
import struct
import subprocess
import sys
import tempfile

from compare import audit

TAPES = {
    "AAPL2019.csv": "692e19aeb706400481351208c3c70b6eabb954bdd2f97b807fe2fd0ce72d55eb",
    "AAPL2020.csv": "452fea9891c2f18b2ae95e810a5949ad9bf7742eda71a527de5659b1b4927f31",
}


def frame(kind, size, fields=b""):
    body = kind.encode() + struct.pack(">HQ", 65535, 0) + fields
    if len(body) > size:
        raise ValueError("oversized test message")
    return struct.pack(">H", size) + body.ljust(size, b"\x00")


def lifecycle(folder):
    ticker = b"TEST    "
    directory = frame("R", 39, ticker)

    def add(order_id, qty, price, side=b"B", kind="A"):
        return frame(kind, 36 if kind == "A" else 40,
                     struct.pack(">QcI8sI", order_id, side, qty, ticker, price))

    path = folder / "test.itch"
    first = add(1, 0xffffffff, 100)
    data = bytearray(directory + first + add(2**32, 1, 100) + directory)
    data += add(3, 700, 0xffffffff, b"S", "F")
    data += frame("C", 36, struct.pack(">QIQcI", 3, 300, 999, b"Y", 101))
    data += frame("X", 23, struct.pack(">QI", 1, 40))
    data += frame("E", 31, struct.pack(">QI", 1, 100))
    data += frame("U", 35, struct.pack(">QQII", 3, 2**64 - 1, 5, 104))
    data += frame("D", 19, struct.pack(">Q", 1))
    # Force index expansion, price array movement, hash collisions and recycled slots.
    for i in range(20_000):
        data += add(i + 10, 100, i + 101)
    for i in reversed(range(20_000)):
        data += frame("D", 19, struct.pack(">Q", i + 10))
    path.write_bytes(data)
    print("synthetic", audit(path))
    bad = [b"\0", directory[:-1], first, directory + first * 2, directory + add(1, 0, 1),
           directory + add(1, 1, 1, b"!"), frame("?", 11), frame("A", 20),
           directory + frame("D", 19, struct.pack(">Q", 5)),
           directory + add(1, 3, 1) + frame("E", 31, struct.pack(">QI", 1, 4))]
    for invalid in bad:
        path.write_bytes(invalid)
        result = subprocess.run(["build/replay", "bench", path, "0", "1"], capture_output=True)
        if result.returncode != 1 or b"Sanitizer" in result.stderr or b"runtime error:" in result.stderr:
            raise AssertionError(f"malformed frame rejected incorrectly: {result.stderr}")


def pick(path, block, size):
    mask = 2**32 - 1
    x = (8 * path + block) ^ 20261219
    for shift, factor in [(16, 0x7feb352d), (15, 0x846ca68b)]:
        x = ((x ^ (x >> shift)) * factor) & mask
    return ((x ^ (x >> 16)) * (size - 15)) // 2**32


def oracle(path, quotes):
    # Python integers have no fixed-width overflow. int(a/b) truncates toward zero
    # for the bounded operands used here, including negative imbalance.
    steps = []
    midpoint = variation = squares = pressure = shift = 0
    for block in range(8):
        start = pick(path, block, len(quotes) - 1) + 1
        for index in range(start, start + 16):
            bid, ask, bids, asks = quotes[index]
            move = bid + ask - sum(quotes[index - 1][:2])
            midpoint += move
            squares += move**2
            imbalance = int(1024 * (bids - asks) / (bids + asks))
            micro = int((ask - bid) * (bids - asks) / (bids + asks))
            pressure += imbalance
            shift += micro
            variation = (7 * variation + abs(move)) // 8
            steps.append((midpoint, ask - bid, asks, micro, variation))
    result = [path, squares, pressure, shift]
    for multiplier in (0.5, 1, 2):
        for policy in range(3):
            filled = residual = cost = impact = tail = 0
            for t, (mid, spread, asks, micro, variation) in enumerate(steps, 1):
                depth = max(1, int(asks * multiplier))
                bias = 4 if micro > spread / 4 else -4 if micro < -spread / 4 else 0
                target = (8 * t - filled, min(16, (depth + 9) // 10),
                          8 + bias + 2 * (variation > spread // 2))[policy]
                buy = min(1024 - filled, target, max(1, depth // 4))
                if t == 128:
                    tail = buy = 1024 - filled
                temp = -(-200 * buy // depth)
                impact += buy * (residual + temp)
                cost += buy * (mid + spread + residual + temp)
                residual = 7 * residual // 8 + temp // 4
                filled += buy
            result.extend([cost, impact, tail, filled])
    return result


def scenarios(filename):
    if filename.name in TAPES and hashlib.sha256(filename.read_bytes()).hexdigest() != TAPES[filename.name]:
        raise ValueError(f"unexpected benchmark tape {filename.name}")
    with filename.open() as file:
        quotes = [list(map(int, row[1:])) for row in list(csv.reader(file))[1:]]
    output = subprocess.check_output(["build/scenario_check", filename], text=True)
    records = output.splitlines()
    if len(records) != 257:
        raise AssertionError("missing output paths")
    for path, record in enumerate(records):
        actual = list(map(int, record.split(",")))
        if actual != oracle(path, quotes):
            raise AssertionError(f"reference mismatch on path {path}")
    print(filename.name, "257 paths, 2313 policy results, zero differences versus Python")


def main():
    with tempfile.TemporaryDirectory() as directory:
        folder = Path(directory)
        lifecycle(folder)
        test = folder / "synthetic.csv"
        with test.open("w", newline="") as file:
            writer = csv.writer(file, lineterminator="\n")
            writer.writerow(["ns", "bid", "ask", "bid_shares", "ask_shares"])
            for i in range(65):
                bid = 100000 + (37 * i) % 2000
                writer.writerow([i, bid, bid + 100 + i, 32767 if i % 2 else 1, 1 if i % 3 else 900])
        scenarios(test)
        with test.open("a") as file:
            file.write("65,1,40000,1,2\n")
        invalid = subprocess.run(["build/scenario_check", test], capture_output=True)
        if invalid.returncode != 1 or b"outside validated" not in invalid.stderr:
            raise AssertionError("invalid price tape accepted")
        for path in sys.argv[1:]:
            scenarios(Path(path))


if __name__ == "__main__":
    main()
