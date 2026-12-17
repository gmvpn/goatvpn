#!/usr/bin/env python3
"""Compare two Android gomobile AARs for duplicate packaged classes and native libraries."""
from __future__ import annotations
import argparse
import hashlib
import json
import sys
import zipfile
from pathlib import Path


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def inspect_aar(path: Path) -> dict:
    if not path.is_file():
        raise FileNotFoundError(f"AAR not found: {path}")
    with zipfile.ZipFile(path) as aar:
        names = aar.namelist()
        classes: set[str] = set()
        nested_jars = [name for name in names if name.endswith(".jar")]
        for jar_name in nested_jars:
            with zipfile.ZipFile(aar.open(jar_name)) as jar:
                classes.update(name for name in jar.namelist()
                               if name.endswith(".class") and not name.startswith("META-INF/"))
        native = sorted(name for name in names if name.startswith("jni/") and name.endswith(".so"))
        return {"file": str(path), "sha256": sha256(path), "aar_entries": len(names),
                "nested_jars": nested_jars, "classes": sorted(classes), "native_libraries": native}


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("xray_aar", type=Path)
    parser.add_argument("singbox_aar", type=Path)
    parser.add_argument("--json-output", type=Path)
    args = parser.parse_args()
    xray, singbox = inspect_aar(args.xray_aar), inspect_aar(args.singbox_aar)
    class_collisions = sorted(set(xray["classes"]) & set(singbox["classes"]))
    xray_native = {Path(item).name for item in xray["native_libraries"]}
    singbox_native = {Path(item).name for item in singbox["native_libraries"]}
    native_collisions = sorted(xray_native & singbox_native)
    report = {
        "audit": "gomobile-aar-collision-audit",
        "xray": {k: v for k, v in xray.items() if k != "classes"},
        "singbox": {k: v for k, v in singbox.items() if k != "classes"},
        "class_count": {"xray": len(xray["classes"]), "singbox": len(singbox["classes"])},
        "duplicate_class_count": len(class_collisions),
        "duplicate_classes": class_collisions,
        "duplicate_native_library_names": native_collisions,
        "result": "COLLISIONS_FOUND" if class_collisions or native_collisions else "NO_PACKAGING_COLLISIONS_FOUND",
        "limitations": [
            "A clean class/native-name audit does not prove Go runtime compatibility.",
            "The audit does not merge AARs or validate JNI symbol interactions.",
            "A unified gomobile binding still requires compiling and exercising both engines in one Go package."
        ]
    }
    rendered = json.dumps(report, indent=2)
    print(rendered)
    if args.json_output:
        args.json_output.write_text(rendered + "\n", encoding="utf-8")
    if class_collisions:
        print("\nDuplicate Java classes detected:", file=sys.stderr)
        for name in class_collisions:
            print(f"  {name}", file=sys.stderr)
        return 2
    if native_collisions:
        print("\nNative library filename collisions detected:", file=sys.stderr)
        for name in native_collisions:
            print(f"  {name}", file=sys.stderr)
        return 3
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
