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

## Phase 2 — unified Go binding
Do not simply add both AARs to Gradle. Build a dedicated Go facade package that imports the pinned Xray and sing-box Go APIs and exposes a small stable API to Kotlin. Generate exactly one Android AAR from that facade. Before implementing the facade, resolve and pin:
1. The exact gomobile toolchain/fork expected by sing-box Android binding and the one used by libXray.
2. Whether both engines compile in one Go module/toolchain without incompatible gomobile runtime packages or generated symbols.
3. Whether the generated Java package namespace can be isolated while retaining one native Go runtime and valid JNI registrations.
4. The minimal exported API for sing-box setup/command server/TUN callbacks and Xray run/stop/config conversion/dialer protection.

The facade must own engine lifecycle, serialization, cancellation, and error mapping. Kotlin must not call engine-specific generated classes directly.

## Phase 3 — acceptance gates
- One AAR and one APK; no external Probe APK dependency.
- D8/R8 succeeds for arm64-v8a and every ABI the app claims to support.
- Both engines initialize in separate Android Services/processes inside the same APK.
- sing-box connects a supported config and carries real TUN traffic.
- Xray connects an Xray-only config and carries real TUN traffic.
- Engine switching, stop/restart, crash recovery, DNS, socket protection, IPv4/IPv6 and app lifecycle pass on a physical Android 12 device.
- Active/Reserve/General/manual tests remain isolated, cancellable, and cannot stop the user's active engine.

## Explicit non-goals for this spike
- No production Gradle dependency changes.
- No removal of Probe or ProbeXrayService.
- No claim of a successful combined runtime until native build and device tests pass.
- No changes to main.

## Architectural warning
The existing Probe architecture deliberately puts libbox in Probe and libXray in GoatVPN because the two published AARs package overlapping gomobile Java runtime classes. Process separation does not remove duplicate classes from a single APK. The audit workflow is the first measurable gate; a single facade-generated AAR is the intended end state, not a blind AAR merge.
