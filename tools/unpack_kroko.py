#!/usr/bin/env python3
"""Unpack a Kroko community model package (.data) into the files the app loads.

A package is a sequence of blobs, each prefixed by a little-endian uint32 length:
a JSON header, then encoder, decoder and joiner ONNX models, then tokens.txt.

Usage: unpack_kroko.py Kroko-SV-Community-64-L-Streaming-001.data out/sv
"""
import json
import struct
import sys
from pathlib import Path

NAMES = ["encoder.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt"]


def blobs(path):
    with open(path, "rb") as f:
        while header := f.read(4):
            if len(header) < 4:
                raise ValueError("truncated length prefix")
            (size,) = struct.unpack("<I", header)
            data = f.read(size)
            if len(data) != size:
                raise ValueError("truncated blob")
            yield data


def main():
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    package, out = Path(sys.argv[1]), Path(sys.argv[2])
    meta, *files = blobs(package)
    if len(files) != len(NAMES):
        sys.exit(f"expected {len(NAMES)} files after the header, found {len(files)}")
    info = json.loads(meta)
    out.mkdir(parents=True, exist_ok=True)
    for name, data in zip(NAMES, files):
        (out / name).write_bytes(data)
    print(f"{info.get('language', {}).get('name', '?')} {info.get('type', '?')} model -> {out}")


if __name__ == "__main__":
    main()
