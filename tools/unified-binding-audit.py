#!/usr/bin/env python3
"""Source-level audit for the JNI Xray + gomobile sing-box packaging boundary."""
from __future__ import annotations
import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
APP_GRADLE = ROOT / "app/build.gradle.kts"
BRIDGE_KT = ROOT / "app/src/main/java/com/goatvpn/app/engine/NativeXrayBridge.kt"
JNI_C = ROOT / "app/src/main/cpp/xray_jni.c"
ANDROID_WORKFLOW = ROOT / ".github/workflows/android-build.yml"

def main() -> int:
    gradle = APP_GRADLE.read_text(encoding="utf-8")
    kotlin = BRIDGE_KT.read_text(encoding="utf-8")
    jni = JNI_C.read_text(encoding="utf-8")
    workflow = ANDROID_WORKFLOW.read_text(encoding="utf-8")

    errors: list[str] = []
    if 'com.github.singbox-android:libbox:1.14.9' not in gradle:
        errors.append("GoatVPN app does not declare the pinned sing-box libbox binding")
    if 'files("libs/libXray.aar")' in gradle:
        errors.append("Legacy libXray gomobile AAR is still packaged")
    if 'abiFilters += listOf("arm64-v8a")' not in gradle:
        errors.append("Native Xray output is arm64-only but Gradle ABI filters are not explicit")
    if "app/src/main/jniLibs/arm64-v8a/" not in workflow:
        errors.append("Android workflow does not stage JNI libraries into jniLibs")

    methods = [
        "invokeNative", "registerProtectCallback", "clearProtectCallbackNative",
        "setDnsNative", "resetDnsNative",
    ]
    for method in methods:
        if not re.search(r"external\\s+fun\\s+" + re.escape(method) + r"\\b", kotlin):
            errors.append(f"Kotlin JNI declaration missing: {method}")
        if f"Java_com_goatvpn_app_engine_NativeXrayBridge_{method}" not in jni:
            errors.append(f"JNI C implementation missing: {method}")

    legacy: list[str] = []
    for path in (ROOT / "app/src/main").rglob("*.kt"):
        content = path.read_text(encoding="utf-8")
        if re.search(r"import\\s+libXray\\.|LibXray\\.(?:invoke|setDNS|resetDNS|touch|registerDialerController)\\s*\\(", content):
            legacy.append(str(path.relative_to(ROOT)))
    if legacy:
        errors.append("Legacy libXray API references remain: " + ", ".join(legacy))

    report = {
        "audit": "xray-jni-singbox-packaging-boundary",
        "xray": "C-shared + JNI; no gomobile AAR",
        "sing_box": "pinned libbox 1.14.9",
        "native_abi": "arm64-v8a",
        "jni_methods_checked": methods,
        "legacy_xray_references": legacy,
        "errors": errors,
        "result": "PASS" if not errors else "FAIL",
        "limitations": [
            "This source audit does not prove both Go runtimes are safe in one process.",
            "Production sing-box VPN service and physical-device acceptance tests are still required."
        ]
    }
    print(json.dumps(report, indent=2))
    return 0 if not errors else 2

if __name__ == "__main__":
    raise SystemExit(main())
