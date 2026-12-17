#!/usr/bin/env python3
"""Merge the shared gomobile runtime classes for libXray + libbox AAR packaging.

Both pinned AARs carry go.Seq runtime classes. Android D8 rejects duplicate
classes even when the class files are byte-identical. Keep one verified copy
(from libXray) and strip only identical duplicates from libbox's classes.jar.
"""
from __future__ import annotations

import io
import sys
import zipfile
from pathlib import Path

XRAY_AAR = Path("app/libs/libXray.aar")
LIBBOX_AAR = Path("probe/libs/libbox.aar")


def read_classes(aar_path: Path) -> tuple[dict[str, bytes], bytes]:
    with zipfile.ZipFile(aar_path) as aar:
        raw = aar.read("classes.jar")
    with zipfile.ZipFile(io.BytesIO(raw)) as jar:
        return ({name: jar.read(name) for name in jar.namelist() if name.endswith(".class")}, raw)


def main() -> None:
    if not XRAY_AAR.is_file() or not LIBBOX_AAR.is_file():
        raise SystemExit("Both app/libs/libXray.aar and probe/libs/libbox.aar are required")

    xray_classes, _ = read_classes(XRAY_AAR)
    box_classes, _ = read_classes(LIBBOX_AAR)
    duplicates = set(xray_classes) & set(box_classes)
    if not duplicates:
        print("No duplicate Java classes between libXray and libbox")
        return

    non_runtime = sorted(name for name in duplicates if not name.startswith("go/"))
    if non_runtime:
        raise SystemExit("Unexpected non-gomobile duplicate classes: " + ", ".join(non_runtime[:20]))

    mismatched = sorted(name for name in duplicates if xray_classes[name] != box_classes[name])
    if mismatched:
        raise SystemExit(
            "gomobile runtime class versions differ; refusing to strip: " +
            ", ".join(mismatched[:20])
        )

    source = io.BytesIO()
    with zipfile.ZipFile(source, "w", zipfile.ZIP_DEFLATED) as output:
        with zipfile.ZipFile(io.BytesIO(read_classes(LIBBOX_AAR)[1])) as original:
            for info in original.infolist():
                if info.filename in duplicates:
                    continue
                output.writestr(info, original.read(info.filename))

    temp_aar = LIBBOX_AAR.with_suffix(".aar.tmp")
    with zipfile.ZipFile(LIBBOX_AAR) as original, zipfile.ZipFile(temp_aar, "w", zipfile.ZIP_DEFLATED) as output:
        for info in original.infolist():
            data = source.getvalue() if info.filename == "classes.jar" else original.read(info.filename)
            output.writestr(info, data)
    temp_aar.replace(LIBBOX_AAR)
    print(f"Removed {len(duplicates)} byte-identical shared gomobile classes from libbox AAR")


if __name__ == "__main__":
    main()
