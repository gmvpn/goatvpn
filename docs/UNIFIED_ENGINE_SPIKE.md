# Unified dual-engine APK — implementation status

## Product target

One GoatVPN APK with **sing-box as the primary VPN engine** and **Xray as the auxiliary engine**. The app must detect the input format, attempt the sing-box adapter first, and use Xray only when the configuration is not representable by the pinned sing-box runtime. Unsupported by both engines must fail explicitly; no protocol may be silently rewritten or discarded.

The app must retain the existing Active/Reserve/General scheduler, manual-test isolation, traffic-health checks, DNS policy, per-app bypass settings, and rollback behavior.

## Pinned runtimes

- sing-box Android binding: `com.github.singbox-android:libbox:1.14.9`.
- Xray source: `gmvpn/libXray@05e464c33d252ee50d4259a4f909ea6c56dbabbb`.
- Xray Core: `a4a3dff5b20c2faae567b742c172c7b95e75c083`.
- Supported app ABI in this spike: `arm64-v8a` only.

## Native packaging and process boundary

The old Xray Gomobile AAR is not used by the app. The Android Build workflow compiles the pinned Xray source as `libXray.so` and the JNI facade as `libxray_jni.so`. The APK also packages `libbox.so`.

The Xray and sing-box Go runtimes **must never be initialized in the same Android process**. The intended production boundary is:
- Existing `GoatVpnService` process owns the Android `VpnService`, the TUN descriptor and Xray JNI runtime.
- A dedicated `:singbox_engine` process owns `Libbox.setup`, `CommandServer` and the sing-box Go runtime.
- A narrow Binder contract passes a duplicated TUN file descriptor to sing-box and forwards socket-protection requests back to the owning `VpnService`. The host retains the original TUN descriptor for safe teardown.
- Only one engine may own the active TUN at a time. Switching is transactional: stop and confirm the old engine, start and verify the selected engine, then commit the Active role; on failure, restore the previous engine/config. Never start the replacement over an unconfirmed old core.

This is the selected architecture, **not yet implemented**. Probe's sing-box SOCKS-only helper is not the production VPN engine.

## Shared engine routing

`gm-engine` is now linked into the GoatVPN app. It contains the pure-Kotlin `EngineRoutePlanner`, which does not load either native runtime and can safely run in the coordinator/Xray process.

Current planner behavior:
- Common VLESS, VMess URI, Trojan, Shadowsocks and Hysteria2 share links are parsed and rendered through the sing-box adapter first.
- Legacy VMess Base64(JSON), unsupported transports/features and other share-link schemes become explicit Xray auxiliary candidates for the Xray converter to accept or reject.
- Native sing-box JSON/outbound arrays route to sing-box; native Xray JSON routes to Xray.
- Mixed sing-box/Xray native outbound schemas are rejected instead of being guessed.
- Native startup/connectivity failure is not automatically retried in Xray. Fallback is for format/capability incompatibility, not a way to hide network failures or broken credentials.

**Important:** The planner is currently a tested shared component; it is not yet wired into `GoatVpnService.switchActiveConfig`, the production TUN lifecycle, the test scheduler, or the IP-family selector. The current active VPN path therefore remains Xray-only until those integrations are implemented and tested.

## Protocol coverage policy

"All protocols" means all protocol/outbound types actually compiled into the pinned sing-box 1.14.9 or Xray build, with the exact config format accepted by that runtime. It does not mean every URI dialect is already supported.

- Prefer native sing-box JSON for sing-box-only outbound types and endpoints.
- Prefer sing-box URI adapters for common share links where strict conversion is implemented.
- Route Xray-specific transports such as XHTTP/SplitHTTP or MASQUE to the Xray adapter when the pinned converter/core accepts them.
- Never map SSR to ordinary Shadowsocks or silently drop transport/security fields.
- Add dedicated adapters for subscription dialects only with fixtures and tests; retain native JSON as the lossless path for advanced options.
- Maintain an explicit capability matrix with tested, conditional, and unsupported states. A successful parse/render is not a runtime or connectivity PASS.

## CI

- `.github/workflows/xray-android-jni-spike.yml`: builds/audits the isolated Xray C-shared/JNI ABI.
- `.github/workflows/android-build.yml`: runs shared engine-routing tests and Probe tests, builds GoatVPN/Probe, and verifies all three native libraries in the GoatVPN APK.
- `.github/workflows/unified-binding-audit.yml`: checks the JNI packaging boundary.

## Acceptance gates still open

1. Implement the isolated sing-box runtime service and Binder host contract.
2. Implement a production TUN config renderer and a real `PlatformInterface.openTun` implementation that receives the existing VpnService TUN FD; implement socket protection through the host.
3. Wire engine routing into Active switching, rollback, startup restore, bootstrap, scheduler tests, health checks, traffic stats and shutdown.
4. Make IP-family selection engine-aware; do not send Xray-specific commands to sing-box.
5. Port/complete URI and native-config adapters so every protocol advertised by the UI has a tested execution path.
6. Run parser/renderer/native validation tests, then physical-device acceptance on Redmi Note 9S / Android 12 / Irancell: each protocol family, DNS A/AAAA, UDP, IPv4/IPv6, app bypass, stop/restart, engine switching, rollback and crash recovery.
7. Add more ABIs only after native builds and device validation for each ABI.

Do not merge this Draft spike into `main` or claim production dual-engine support until all gates above pass.
