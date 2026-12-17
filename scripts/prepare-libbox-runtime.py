#!/usr/bin/env python3
"""Extract only the arm64 libbox runtime for an isolated DexClassLoader.

libXray and libbox ship different versions of gomobile's shared go.Seq classes.
They cannot both be placed in the app's normal DEX classpath. Keeping libbox's
classes.jar as an asset and loading it child-first in a dedicated DexClassLoader
isolates its go.* runtime while the native libbox.so is loaded from jniLibs.
"""
from __future__ import annotations

import sys
import zipfile
from pathlib import Path

AAR = Path(sys.argv[1]) if len(sys.argv) > 1 else Path("probe/libs/libbox.aar")
ASSET_DIR = Path("probe/src/main/assets/libbox")
JNI_DIR = Path("probe/src/main/jniLibs/arm64-v8a")


def main() -> None:
    if not AAR.is_file():
        raise SystemExit(f"libbox AAR not found: {AAR}")
    ASSET_DIR.mkdir(parents=True, exist_ok=True)
    JNI_DIR.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(AAR) as archive:
        classes = archive.read("classes.jar")
        native = archive.read("jni/arm64-v8a/libbox.so")
    if len(classes) < 100_000 or len(native) < 10_000_000:
        raise SystemExit("Pinned libbox AAR payload is unexpectedly small")
    (ASSET_DIR / "classes.jar").write_bytes(classes)
    (JNI_DIR / "libbox.so").write_bytes(native)
    print(
        f"Prepared isolated libbox runtime: classes.jar={len(classes)} bytes, "
        f"arm64 libbox.so={len(native)} bytes"
    )


if __name__ == "__main__":
    main()
