# Unified dual-engine APK — implementation status

## Product target

One GoatVPN APK with **sing-box as the primary VPN engine** and **Xray as the auxiliary engine**. The app detects the input format and routes each configuration to the engine whose adapter can represent it. Native startup/network failures are not hidden by retrying a different engine.

The app must retain the Active/Reserve/General scheduler, manual-test isolation, traffic-health checks, DNS policy, per-app bypass settings, IPv4/IPv6 policy and rollback behavior.

## Pinned runtimes

- sing-box Android binding: `com.github.singbox-android:libbox:1.14.9`.
- Xray source: `gmvpn/libXray@05e464c33d252ee50d4259a4f909ea6c56dbabbb`.
- Xray Core: `26.10.31`.
- Current app ABI in this spike: `arm64-v8a` only.

## Native packaging and process isolation

The old Xray Gomobile AAR is not used by the app. CI compiles the pinned Xray source as `libXray.so` and the JNI facade as `libxray_jni.so`. The APK also packages `libbox.so`.

The Go runtimes are isolated:
- The existing `GoatVpnService` process owns Android `VpnService`, the original TUN descriptor and the Xray JNI runtime.
- `SingBoxRuntimeService` runs in Android process `:singbox_engine` and owns `Libbox.setup`, `CommandServer` and the sing-box Go runtime.
- AIDL Binder passes a duplicated TUN FD to sing-box and forwards socket-protection requests to `VpnService.protect()` in the host process. The host retains the original TUN FD for teardown.
- The sing-box `openTun` callback validates `auto_route=false` and MTU 1300 before accepting the host-owned TUN FD.
- Only one engine may own the active TUN at a time. Engine changes stop and confirm the old runtime, start and verify the new runtime, then commit Active. Rollback uses the exact previously active engine/config.
- sing-box status counters are collected through libbox `CommandClient` and bridged to the host process.

This process boundary is implemented in the spike. It must still pass physical-device validation; packaging and successful Kotlin compilation do not prove runtime correctness.

## Production engine routing

`GoatVpnService.switchActiveConfig` now calls the pure-Kotlin `EngineRoutePlanner` and starts the selected engine:
- sing-box is primary for inputs accepted by the shared sing-box adapters or native sing-box JSON.
- Xray is auxiliary for Xray-native JSON, MASQUE and share links/features the sing-box adapter cannot represent.
- A malformed sing-box-only URI (for example invalid TUIC parameters) is rejected explicitly; it is not mislabeled as an Xray candidate.
- ShadowsocksR is explicitly unsupported by the pinned adapters. No SSR-to-Shadowsocks downgrade is attempted.
- A mixed sing-box/Xray native outbound schema is rejected rather than guessed.
- A sing-box native/runtime/network failure is not automatically retried in Xray. Fallback is for format/capability incompatibility only.

### Shared input adapters in `gm-engine`

The app now uses the shared parsers and renderers for:
- VLESS, VMess URI, Trojan, Shadowsocks and Hysteria2 share links.
- TUIC, AnyTLS, ShadowTLS, Hysteria v1, SOCKS, HTTP(S), SSH and NaiveProxy links.
- WireGuard URI and wg-quick configuration.
- Common Clash / Clash.Meta YAML proxy subsets; routing rules, DNS/TUN/listeners, multiple groups and unsupported group semantics are rejected rather than discarded.
- MASQUE URI to an Xray-native config, including mixed MASQUE + Xray-compatible share-link subscriptions.
- Standard and URL-safe Base64 subscription bodies.
- Native sing-box JSON/outbounds/endpoints and native Xray JSON.

Subscriptions containing several sing-box protocol families are merged into one sing-box selector without dropping nodes. Unsupported mixed-engine subscriptions are not silently truncated. Full native JSON remains the lossless path for advanced outbound/endpoint options supported by the pinned cores.

### Active VPN lifecycle

Implemented in this spike:
- TUN-mode sing-box config rendering, with the same TUN addresses/MTU as the host-owned Android interface.
- Isolated sing-box runtime service and AIDL host callbacks for TUN FD duplication and socket protection.
- sing-box native config validation with `Libbox.checkConfig` before start.
- Engine-aware Active switch, shutdown, status, traffic snapshot and rollback paths.
- Xray DNS hooks are reset when leaving Xray and reconfigured when returning.
- Xray-specific IP-family selector is not sent to sing-box; it is currently paused while sing-box is Active.
- Redacted sing-box native logs are forwarded to the GoatVPN diagnostic journal.

## Remaining acceptance gates

1. Make the Active/Reserve/General automatic and manual test scheduler engine-aware. Until the sing-box test path is ready, Xray-only candidate and IPv6 tests now return INCONCLUSIVE for sing-box-only/native inputs; these results are not persisted as FAIL and cannot promote or delete those configs. Sing-box-native tests are still required before promotion.
2. Implement sing-box-aware IPv4/IPv6 comparison and switching. The current Xray-specific selector is intentionally skipped for sing-box.
3. Validate DNS A/AAAA, UDP, app bypass, traffic counters, process death, stop/restart, switching and rollback on device.
4. Verify every advertised protocol with fixtures, `Libbox.checkConfig` or Xray native validation, and a real network test. Parsing/rendering PASS is not runtime PASS.
5. Test on Redmi Note 9S / Android 12 / Irancell, then add other ABIs only with native builds and device tests.

Do not merge this Draft spike into `main` or claim production-ready dual-engine support until the remaining acceptance gates pass.
