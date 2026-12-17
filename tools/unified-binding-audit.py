#!/usr/bin/env python3
"""Source-level audit for the isolated sing-box + Xray JNI dual-engine boundary."""
from __future__ import annotations
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
APP_GRADLE = ROOT / "app/build.gradle.kts"
MANIFEST = ROOT / "app/src/main/AndroidManifest.xml"
BRIDGE_KT = ROOT / "app/src/main/java/com/goatvpn/app/engine/NativeXrayBridge.kt"
JNI_C = ROOT / "app/src/main/cpp/xray_jni.c"
ANDROID_WORKFLOW = ROOT / ".github/workflows/android-build.yml"
GOAT_SERVICE = ROOT / "app/src/main/java/com/goatvpn/app/GoatVpnService.kt"
SINGBOX_SERVICE = ROOT / "app/src/main/java/com/goatvpn/app/engine/SingBoxRuntimeService.kt"
SINGBOX_CLIENT = ROOT / "app/src/main/java/com/goatvpn/app/engine/SingBoxEngineClient.kt"
HOST_AIDL = ROOT / "app/src/main/aidl/com/goatvpn/app/engine/ISingBoxVpnHost.aidl"
ENGINE_AIDL = ROOT / "app/src/main/aidl/com/goatvpn/app/engine/ISingBoxEngine.aidl"
ROUTE_PLANNER = ROOT / "gm-engine/src/main/java/com/gmvpn/engine/EngineRoutePlanner.kt"
SUBSCRIPTION_ADAPTER = ROOT / "gm-engine/src/main/java/com/gmvpn/engine/SingBoxSubscriptionAdapter.kt"
ROUTE_TEST = ROOT / "gm-engine/src/test/java/com/gmvpn/engine/EngineRoutePlannerTest.kt"
SUBSCRIPTION_TEST = ROOT / "gm-engine/src/test/java/com/gmvpn/engine/SingBoxSubscriptionAdapterTest.kt"
XRAY_TEST_CLIENT = ROOT / "app/src/main/java/com/goatvpn/app/XrayTestClient.kt"

def read(path: Path, errors: list[str]) -> str:
    if not path.is_file():
        errors.append("Required dual-engine file missing: " + str(path.relative_to(ROOT)))
        return ""
    return path.read_text(encoding="utf-8")

def main() -> int:
    errors: list[str] = []
    gradle = read(APP_GRADLE, errors)
    manifest = read(MANIFEST, errors)
    kotlin = read(BRIDGE_KT, errors)
    jni = read(JNI_C, errors)
    workflow = read(ANDROID_WORKFLOW, errors)
    goat = read(GOAT_SERVICE, errors)
    singbox = read(SINGBOX_SERVICE, errors)
    client = read(SINGBOX_CLIENT, errors)
    host_aidl = read(HOST_AIDL, errors)
    engine_aidl = read(ENGINE_AIDL, errors)
    planner = read(ROUTE_PLANNER, errors)
    adapter = read(SUBSCRIPTION_ADAPTER, errors)
    route_test = read(ROUTE_TEST, errors)
    adapter_test = read(SUBSCRIPTION_TEST, errors)
    xray_test_client = read(XRAY_TEST_CLIENT, errors)

    if 'com.github.singbox-android:libbox:1.14.9' not in gradle:
        errors.append("GoatVPN app does not declare pinned sing-box libbox 1.14.9")
    if 'files("libs/libXray.aar")' in gradle:
        errors.append("Legacy libXray gomobile AAR is still packaged")
    if 'abiFilters += listOf("arm64-v8a")' not in gradle:
        errors.append("Native Xray output is arm64-only but Gradle ABI filters are not explicit")
    if "aidl = true" not in gradle:
        errors.append("Android AIDL support is not enabled")
    if 'android:process=":singbox_engine"' not in manifest:
        errors.append("sing-box service is not isolated in :singbox_engine")
    if '.engine.SingBoxRuntimeService' not in manifest:
        errors.append("Isolated sing-box service is not declared in the manifest")
    if "app/src/main/jniLibs/arm64-v8a/" not in workflow:
        errors.append("Android workflow does not stage JNI libraries into jniLibs")

    methods = [
        "invokeNative", "registerProtectCallback", "clearProtectCallbackNative",
        "setDnsNative", "resetDnsNative",
    ]
    for method in methods:
        if not re.search(r"external\s+fun\s+" + re.escape(method) + r"\b", kotlin):
            errors.append(f"Kotlin JNI declaration missing: {method}")
        if f"Java_com_goatvpn_app_engine_NativeXrayBridge_{method}" not in jni:
            errors.append(f"JNI C implementation missing: {method}")

    if "Libbox.setup" not in singbox or "Libbox.checkConfig" not in singbox:
        errors.append("Isolated sing-box runtime does not initialize and validate native config")
    if "startOrReloadService" not in singbox or "CommandServer" not in singbox:
        errors.append("Isolated sing-box service does not start a libbox CommandServer")
    if "TunOptions" not in singbox or '"openTun"' not in singbox:
        errors.append("sing-box PlatformInterface does not validate and receive the host TUN")
    if "autoDetectInterfaceControl" not in singbox or "protectSocket" not in singbox:
        errors.append("sing-box outbound sockets are not protected from VPN routing")
    if "CommandClient" not in singbox or "CommandStatus" not in singbox:
        errors.append("sing-box traffic status bridge is missing")
    if "duplicateTunFd" not in host_aidl or "protectSocket" not in host_aidl:
        errors.append("AIDL host contract is missing TUN duplication or socket protection")
    if "recordEngineLog" not in host_aidl or "recordEngineLog" not in goat:
        errors.append("Redacted sing-box native logs are not forwarded to the diagnostic journal")
    if "EngineRoutePlanner.plan" not in goat or "startCore(newPreparedCore.engine" not in goat:
        errors.append("GoatVpnService Active switching is not routed through the engine planner")
    if "rollbackPreparedCore" not in goat or "preferredEngine = oldEngine" not in goat:
        errors.append("Engine-aware rollback does not preserve the previously active engine")
    if "SingBoxSubscriptionAdapter.parse" not in planner or "fun parse(" not in adapter:
        errors.append("Shared multi-protocol sing-box subscription adapter is not wired")
    if "trafficStats" not in engine_aidl or "trafficStats" not in client:
        errors.append("sing-box traffic counters are not exposed through the host Binder client")
    if "SING_BOX_TEST_ENGINE_REQUIRED" not in xray_test_client:
        errors.append("Xray-only test client can still falsely fail sing-box-only configs")
    if "EngineRoutePlannerTest" not in str(ROUTE_TEST) or "SingBoxSubscriptionAdapterTest" not in str(SUBSCRIPTION_TEST):
        errors.append("Engine routing/adapter test files are missing")

    legacy: list[str] = []
    for path in (ROOT / "app/src/main").rglob("*.kt"):
        content = path.read_text(encoding="utf-8")
        if re.search(r"import\s+libXray\.|LibXray\.(?:invoke|setDNS|resetDNS|touch|registerDialerController)\s*\(", content):
            legacy.append(str(path.relative_to(ROOT)))
    if legacy:
        errors.append("Legacy libXray API references remain: " + ", ".join(legacy))

    report = {
        "audit": "isolated-singbox-primary-xray-auxiliary",
        "xray": "C-shared + JNI in GoatVpnService process",
        "sing_box": "libbox 1.14.9 in :singbox_engine process",
        "active_routing": "EngineRoutePlanner + engine-aware rollback",
        "native_abi": "arm64-v8a",
        "jni_methods_checked": methods,
        "required_engine_components": [
            str(p.relative_to(ROOT)) for p in [
                SINGBOX_SERVICE, SINGBOX_CLIENT, HOST_AIDL, ENGINE_AIDL,
                ROUTE_PLANNER, SUBSCRIPTION_ADAPTER, ROUTE_TEST, SUBSCRIPTION_TEST
            ]
        ],
        "legacy_xray_references": legacy,
        "errors": errors,
        "result": "PASS" if not errors else "FAIL",
        "limitations": [
            "Source audit does not prove runtime correctness or physical-device acceptance.",
            "Active/Reserve/General testing is not yet engine-aware; sing-box-only nodes are not eligible for automatic promotion until that is implemented.",
            "The IPv4/IPv6 selector is still Xray-specific and is paused while sing-box is Active.",
            "This spike currently packages arm64-v8a only."
        ]
    }
    print(json.dumps(report, indent=2))
    return 0 if not errors else 2

if __name__ == "__main__":
    raise SystemExit(main())
