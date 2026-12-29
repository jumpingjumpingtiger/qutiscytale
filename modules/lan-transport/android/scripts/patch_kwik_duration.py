#!/usr/bin/env python3
"""Patch Kwik ServerConnectorImpl for Android API < 31.

Rewrites invokevirtual Duration.toSeconds()J -> Duration.getSeconds()J
by renaming the Utf8 constant-pool entry (rebuilding the class file).
"""

from __future__ import annotations

import struct
import sys
from pathlib import Path


def patch_class(data: bytes, old: str, new: str) -> bytes:
    if len(data) < 10 or data[:4] != b"\xca\xfe\xba\xbe":
        raise ValueError("not a class file")
    # minor, major, cp_count
    cp_count = struct.unpack_from(">H", data, 8)[0]
    i = 10
    parts: list[bytes] = [data[:10]]
    # entries are 1-based; index 0 unused
    idx = 1
    renamed = 0
    while idx < cp_count:
        tag = data[i]
        if tag == 1:  # Utf8
            length = struct.unpack_from(">H", data, i + 1)[0]
            start = i
            end = i + 3 + length
            s = data[i + 3 : end]
            if s == old.encode("utf-8"):
                nb = new.encode("utf-8")
                parts.append(b"\x01" + struct.pack(">H", len(nb)) + nb)
                renamed += 1
            else:
                parts.append(data[start:end])
            i = end
        elif tag in (7, 8, 16, 19, 20):  # Class, String, MethodType, Module, Package
            parts.append(data[i : i + 3])
            i += 3
        elif tag in (3, 4, 9, 10, 11, 12, 17, 18):  # Integer/Float/Fieldref/Methodref/.../NameAndType/Dynamic
            parts.append(data[i : i + 5])
            i += 5
        elif tag in (5, 6):  # Long, Double — take two slots
            parts.append(data[i : i + 9])
            i += 9
            idx += 1
        elif tag == 15:  # MethodHandle
            parts.append(data[i : i + 4])
            i += 4
        else:
            raise ValueError(f"unknown CP tag {tag} at {i}")
        idx += 1
    if renamed == 0:
        raise ValueError(f"Utf8 {old!r} not found")
    parts.append(data[i:])
    return b"".join(parts)


def main() -> int:
    if len(sys.argv) != 2:
        print(f"usage: {sys.argv[0]} <ServerConnectorImpl.class>", file=sys.stderr)
        return 2
    path = Path(sys.argv[1])
    raw = path.read_bytes()
    patched = patch_class(raw, "toSeconds", "getSeconds")
    path.write_bytes(patched)
    print(f"patched {path}: toSeconds -> getSeconds")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
