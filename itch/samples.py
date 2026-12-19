"""Download bounded ITCH prefixes and extract complete messages, without snapshot input."""
import argparse
import hashlib
from pathlib import Path
import urllib.request
import zlib


SOURCES = {
    # Date: compressed range in MiB, number of complete frames, compressed prefix digest.
    "01302019": (300, 18_000_000, "f55a47259db8beb80b85257397ec0fa4ff1fb3f423c2bdca19d7ba5a2caeb678"),
    "01302020": (100, 6_000_000, "07328085a70e41f941df022959b10dc17806ce6fff351fd1615c3ec913b02a4f"),
}


def fetch(date, directory):
    mib, _, expected = SOURCES[date]
    length = mib * 1024 * 1024
    path = directory / f"{date}.itch.gz.part"
    if not path.exists():
        url = f"https://emi.nasdaq.com/ITCH/Nasdaq%20ITCH/{date}.NASDAQ_ITCH50.gz"
        request = urllib.request.Request(url, headers={"Range": f"bytes=0-{length - 1}"})
        with urllib.request.urlopen(request, timeout=90) as response:
            if response.status != 206:
                raise ValueError(f"{date}: expected a partial response, got {response.status}")
            data = response.read(length + 1)
    else:
        data = path.read_bytes()
    if hashlib.sha256(data).hexdigest() != expected:
        raise ValueError(f"{date}: compressed prefix checksum mismatch")
    if not path.exists():
        path.write_bytes(data)
    return data


def extract(date, directory):
    # A range has no gzip footer. Authenticate the compressed range before inflating.
    raw = zlib.decompressobj(16 + zlib.MAX_WBITS).decompress(fetch(date, directory))
    pos = 0
    messages = SOURCES[date][1]
    for _ in range(messages):
        size = int.from_bytes(raw[pos:pos + 2], "big")
        if size < 11 or pos + 2 + size > len(raw):
            raise ValueError(f"{date}: incomplete frame at {pos}")
        pos += 2 + size
    prefix = memoryview(raw)[:pos]
    (directory / f"{date}.itch").write_bytes(prefix)
    print(date, messages, pos, hashlib.sha256(prefix).hexdigest())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    target = parser.parse_args().directory
    target.mkdir(parents=True, exist_ok=True)
    for sample in SOURCES:
        extract(sample, target)
