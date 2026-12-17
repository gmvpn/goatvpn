# Unified dual-engine APK — engineering spike

## Goal
Ship one GoatVPN APK containing sing-box (primary) and Xray (auxiliary/fallback), without requiring the Probe companion APK. Production engine selection must not change until native integration passes build and device acceptance tests.

## Pinned inputs on the baseline
- GoatVPN main: 49d5dd67780e34127d1a989d3fccdf32a27ac1f1
- Xray AAR: app/libs/libXray.aar; libXray source commit 05e464c33d252ee50d4259a4f909ea6c56dbabbb; Xray Core commit a4a3dff5b20c2faae567b742c172c7b95e75c083.
- sing-box Android AAR: com.github.singbox-android:libbox:1.14.9; sing-box source tag v1.14.9.

## Phase 1 — evidence, not assumptions
The workflow .github/workflows/unified-binding-audit.yml downloads the exact libbox release and compares it with the checked-in libXray AAR. It inventories Java classes (including nested JARs) and native library names, then publishes a JSON artifact. This detects actual DEX-level duplicate classes.

A no-collision result is necessary but not sufficient: native Go runtime compatibility, gomobile fork compatibility, JNI symbols, and process/global state still need validation.

## Phase 2 — Xray native binding spike
The Xray JNI workflow compiles the pinned libXray cgo_bridge as an Android arm64 C-shared library and verifies the CGoInvoke/CGoFree exports. The pinned libXray go.mod requires Go 1.27.3 and pins github.com/wlynxg/anet v0.0.5.

That anet version uses //go:linkname to access net.zoneCache. Go 1.23+ rejects that reference by default, producing "invalid reference to net.zoneCache". The spike therefore applies the documented Go linker compatibility switch -checklinkname=0 only to this isolated Xray native build. This is a compatibility workaround, not proof that the dependency is safe: preserve anet's Android interface-enumeration behavior and test IPv4/IPv6, multicast/interface handling, DNS, and actual tunnel traffic on a physical device. Do not apply this flag globally to unrelated app builds.

The repository now also contains an initial JNI bridge source at `app/src/main/cpp/xray_jni.c` and a Kotlin declaration at `app/src/main/java/com/goatvpn/app/engine/NativeXrayBridge.kt`. The JNI bridge converts Java UTF-16 strings to UTF-8, calls the exported `CGoInvoke`, converts the response back to a Java string, and releases the response with `CGoFree`. The workflow compiles this shim against the C-shared library and checks its exported JNI symbol and `DT_NEEDED` dependency. This is only an ABI smoke-test; it is not yet wired into any production service.

This C-shared route is an integration experiment, not the final architecture. Before production wiring, verify:
1. Complete C ABI/JNI validation, including malformed UTF-8, error propagation, concurrent calls, thread attachment, and memory ownership.
2. Xray's Go runtime is loaded only in its dedicated Android service process; do not load it into the same process as libbox unless a single-runtime design is proven.
3. Binder start/stop/restart and crash recovery work without affecting sing-box or the VPN TUN descriptor.
4. The exact supported configuration formats are parsed and routed to the correct engine without lossy conversion.

## Phase 3 — acceptance gates
- One AAR and one APK; no external Probe APK dependency.
- D8/R8 succeeds for arm64-v8a and every ABI the app claims to support.
- Both engines initialize in separate Android Services/processes inside the same APK.
- sing-box connects a supported config and carries real TUN traffic.
- Xray connects an Xray-only config and carries real TUN traffic.
- Engine switching, stop/restart, crash recovery, DNS, socket protection, IPv4/IPv6 and app lifecycle pass on a physical Android 12 device.
- Active/Reserve/General/manual tests remain isolated, cancellable, and cannot stop the user's active engine.

## Current implementation status\n- [x] Compile pinned libXray as Android arm64 C-shared and verify CGoInvoke/CGoFree.\n- [x] Add a JNI shim source and Kotlin declaration; compile/link it in CI.\n- [ ] Replace the Gomobile AAR in the APK with the native libraries.\n- [ ] Migrate DNS configuration and socket-protection callbacks without weakening VPN safety.\n- [ ] Add the Xray engine service/Binder contract and migrate callers.\n- [ ] Package sing-box and Xray in one APK and pass DEX/ELF audits.\n- [ ] Run physical-device acceptance tests.\n\n## Explicit non-goals for this spike
- No production Gradle dependency changes.
- No removal of Probe or ProbeXrayService.
- No claim of a successful combined runtime until native build and device tests pass.
- No changes to main.

## Architectural warning
The existing Probe architecture deliberately puts libbox in Probe and libXray in GoatVPN because the two published AARs package overlapping gomobile Java runtime classes. Process separation does not remove duplicate classes from a single APK. The audit workflow is the first measurable gate; a single facade-generated AAR is the intended end state, not a blind AAR merge.
