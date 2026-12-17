# Unified dual-engine APK — engineering spike

## Goal
Ship one GoatVPN APK containing sing-box (primary) and Xray (auxiliary/fallback), without requiring the Probe companion APK. Production engine selection must not change until native integration passes build and device acceptance tests.

## Pinned inputs
- Baseline main: `49d5dd67780e34127d1a989d3fccdf32a27ac1f1`.
- Xray source: `gmvpn/libXray@05e464c33d252ee50d4259a4f909ea6c56dbabbb`; Xray Core `a4a3dff5b20c2faae567b742c172c7b95e75c083`.
- sing-box Android binding: `com.github.singbox-android:libbox:1.14.9`.

## Packaging decision
The published Xray and sing-box gomobile AARs contain 12 duplicate Java runtime classes. They cannot be safely placed together in one APK.

The spike now removes the Xray gomobile AAR dependency from the app Gradle file. Xray is instead compiled from the pinned source as an Android arm64 C-shared library (`libXray.so`) plus a JNI shim (`libxray_jni.so`). The Android Build workflow builds these libraries and stages them under `app/src/main/jniLibs/arm64-v8a` before Gradle assembles the APK. The app now declares the pinned sing-box `libbox:1.14.9` dependency. The app's current native ABI filter is explicitly arm64-v8a; other ABIs are not claimed by this spike.

This removes the Gomobile Java-class duplication from Xray; it does not prove that the two native Go runtimes can safely coexist in one process. Do not initialize libbox and the Xray C-shared runtime in the same process. The production sing-box runtime must own a separate Android process from any process loading `NativeXrayBridge`.

## Xray JNI implementation
- `tools/libxray-cgo-android/main.go` exports Invoke/Free, protect callback registration, dialer-controller registration, DNS set, and DNS reset.
- `tools/libxray-cgo-android/protect_callback.c` provides a thread-safe C callback slot.
- `app/src/main/cpp/xray_jni.c` attaches native Go threads to the JVM when needed and dispatches socket-protection callbacks to Kotlin.
- `NativeXrayBridge.kt` declares the JNI API and checks DNS errors.
- Production VPN, test, health, IP-family selector, Probe helper, and config-conversion call sites have been migrated away from the old `LibXray` Gomobile API.

The pinned `anet v0.0.5` uses `go:linkname` to access `net.zoneCache`; the isolated Android C-shared build therefore uses `-checklinkname=0`. This is a narrow compatibility workaround, not proof of safe networking behavior. Test IPv4/IPv6, interface enumeration, DNS, socket protection, and real tunnel traffic on hardware.

## CI gates
- `.github/workflows/xray-android-jni-spike.yml`: independently compiles and audits the native Xray/JNI ABI.
- `.github/workflows/android-build.yml`: builds Xray native libraries, stages them into the app, runs Probe unit tests, and assembles GoatVPN and Probe APKs.
- `.github/workflows/unified-binding-audit.yml`: checks the JNI facade, native packaging workflow, sing-box dependency, and absence of legacy Xray Gomobile API references.

A source audit and successful APK assembly are necessary, not sufficient. Runtime callbacks, dynamic linker behavior, process isolation, TUN traffic, and lifecycle behavior still require device tests.

## Remaining acceptance gates
- Verify the newly packaged APK actually contains both `libXray.so` and `libxray_jni.so` and that the device loader resolves them.
- Implement a production sing-box engine service in a process separate from Xray; Probe's SOCKS-only test service is not a production TUN implementation.
- Implement/verify the production TUN lifecycle, socket protection, DNS, config routing, and engine fallback.
- Exercise both engines, engine switching, stop/restart, crash recovery, IPv4/IPv6, and the existing Active/Reserve/General/manual test isolation on a physical Android 12 device.
- Add other ABIs only after native build and device tests for each ABI.

## Current implementation status
- [x] Compile pinned libXray as Android arm64 C-shared and verify the C/JNI exports.
- [x] Add DNS and socket-protection callback ABI.
- [x] Migrate GoatVPN Xray service/test/health/helper and config-conversion call sites to the JNI facade.
- [x] Remove the Xray gomobile AAR dependency from app Gradle.
- [x] Add the pinned sing-box libbox dependency to the GoatVPN app.
- [x] Add CI steps to build and stage Xray native libraries before APK assembly.
- [x] Replace the old duplicate-class AAR audit with a source-level JNI/packaging boundary audit.
- [ ] Verify the new Android Build workflow and APK packaging on the latest commit.
- [ ] Implement production sing-box TUN service and process boundary.
- [ ] Complete physical-device acceptance tests.

## Explicit non-goals
- Do not merge this spike into `main` until all acceptance gates pass.
- Do not claim that Probe's existing sing-box SOCKS test path is a production VPN TUN engine.
- Do not load libbox and Xray C-shared into the same process.
