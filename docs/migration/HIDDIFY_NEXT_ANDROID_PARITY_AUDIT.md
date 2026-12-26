# Hiddify Next Android parity audit

Audit baseline (matched to the Hiddify Next Android submodule pin):
- Hiddify Next Android: `hiddify/hiddify-app`, source tree `999b5c0ead589219855d4f84a463058a929f00a1`
- Hiddify Core: `hiddify/hiddify-core`, exact Hiddify Next submodule commit `aabc19ac44a7137f9f809ca781a1a086116dd999`
- GoatVPN: `update-test`; audit work is kept off `main`.

This is a source comparison, not a claim that the resulting APK has been compiled or runtime-verified.

## Corrections applied to GoatVPN

| Area | Hiddify Next behavior | GoatVPN correction |
|---|---|---|
| Go runtime startup | `BoxService.initialize()` sets `GODEBUG=efence=1,stacktraceback=2` and `GOGC=off` before the first Core FFI call. | Added process-local initialization before Core setup in production, isolated test, and Probe processes. |
| Native diagnostics | Hiddify redirects Go stderr to `stderr.log` before Core setup. | Added the same stderr redirection for production, test, and Probe Core instances. |
| Initial physical network | `DefaultNetworkMonitor.start()` seeds the active non-VPN network before registering callbacks. | GoatVPN now seeds a validated physical default before waiting for the callback. |
| Network changes | Hiddify forwards capability/link-property updates even when the `Network` handle is unchanged. | GoatVPN now forwards same-network updates as well as network handovers. |
| DNS during handover | Hiddify's `DefaultNetworkListener.get()` suspends callers until a physical network is available. | Hiddify local DNS transport now waits cancellably for the physical network instead of failing immediately during a short handover gap. |
| Clearing default interface | Hiddify sends interface index `-1` when no default interface is available. | GoatVPN now uses `-1` rather than `0`. |
| TUN permission race | Hiddify retries `VpnService.prepare()` briefly before establishing the TUN. | Added the same bounded permission-readiness check. |
| Per-app precedence | Hiddify's enabled app-based routing selection takes precedence over profile package include/exclude settings. | GoatVPN's selected-app bypass list now takes precedence over a profile `includePackage` allow-list, instead of aborting TUN setup. |

## Confirmed architectural differences still requiring a decision

### Hiddify settings handoff

Hiddify Next sends its `SingboxConfigOption` JSON through `ChangeHiddifySettings` to the front and background cores before starting. GoatVPN has no separate DNS/routing settings UI, so the shared payload now explicitly maps the pinned Hiddify Android defaults rather than inheriting different raw Core defaults:

- DNS: remote `tcp://8.8.8.8`, direct `udp://1.1.1.1`, remote-DNS-only off, independent DNS cache on, fake DNS off.
- Routing: region `other`, default proxy `lowest`, default outbound `proxy`, QUIC blocking on, IPv6 mode `ipv4_only`, destination resolution on, network bonding off, unowned TUN `off`.
- URL testing: `http://captive.apple.com/hotspot-detect.html`, 600-second interval.
- VPN: TUN on, strict route, `sing15`, MTU 9000, system proxy off, mixed listener disabled.
- Isolated test/Probe processes use the same DNS/routing defaults but TUN off and a process-specific mixed/Clash API port.

The runtime-options patch no longer forces `BypassLAN=true`; the pinned Hiddify Android default is false. Settings not represented in GoatVPN's UI (TLS tricks, WARP, custom route rules, LAN sharing and profile-specific UI overrides) are not presented as user-configurable GoatVPN settings. mTLS identity provisioning remains a separate parity gap: the control channel is still insecure HTTP/2 on IPv4 loopback only.

### Test measurement path

Hiddify Next exposes `UrlTestActive`, `DownloadTest`, `UploadTest`, `OutboundsInfo` and `TestRoute` on its background Core. GoatVPN now calls the dedicated `UrlTestActive` RPC and resolves the root `select` group through nested `group_selected_tag` values before reading the result from `OutboundsInfo`. It uses the Core's timestamp to distinguish a fresh result even when latency is unchanged, and does not infer the result from the fastest unrelated member of a group.

GoatVPN deliberately retains its two-target Cloudflare/CacheFly throughput policy, direct-network control and 40 KB/s acceptance threshold. The official Core DownloadTest/UploadTest RPCs are exposed in the client but are not substituted for that verdict because the Core's built-in speed test does not provide GoatVPN's CacheFly fallback and direct-control classification.

### Platform-interface review

Hiddify's Android `getInterfaces()` enumerates all Android networks and labels VPN transports as `InterfaceTypeOther`. GoatVPN does the same and no longer filters interfaces registered through `registerMyInterface()` (the callback is a no-op, matching upstream). In VPN mode, GoatVPN's `autoDetectInterfaceControl(fd)` calls `VpnService.protect(fd)`, matching Hiddify's `VPNService` override; the non-VPN Probe implementation remains a no-op.

Hiddify's Android implementation also keeps optional neighbor monitoring, bridge, auto-redirect, and shell helpers disabled. GoatVPN's disabled optional helpers are therefore not, by themselves, a parity defect.

## Required verification after the next build

1. Confirm the installed APK SHA/build corresponds to the current `update-test` head.
2. Confirm `GODEBUG`, `GOGC`, and `stderr.log` initialization occurs before the first Core FFI call in each process.
3. Confirm parser success is followed by Core start completion, not just a synchronous FFI return.
4. Confirm the Core reports a ready local proxy in isolated tests and a live TUN in production.
5. Verify HTTPS data-plane traffic through the selected Active profile.
6. Verify DNS A/AAAA behavior, IPv6 capture, and DNS behavior across Wi-Fi/cellular handovers.
7. Verify full-tunnel routing and selected-app bypass, including a profile that contains `includePackage`.
8. Verify graceful stop, failed-start cleanup, process recreation, and no duplicate TUN/Core ownership.

A source change is not considered verified until it compiles and the relevant behavior is observed on-device.


## Stage 3 — VPN connection lifecycle transfer

Source implementation committed on `update-test`:
- The production `GoatVpnService` continues to delegate TUN creation, DNS servers, route prefixes, route exclusions, per-app routing and optional system-proxy settings to the Hiddify Core `PlatformInterface.openTun()`; the legacy TUN descriptor remains unused by the production activation path.
- The physical-network monitor seeds the non-VPN network before Core setup, forwards Wi-Fi/cellular handovers and same-network link/capability changes, and updates the VPN underlying network after TUN establishment.
- The Core local-DNS transport remains bound to the selected physical Android `Network`, and waits cancellably through short network handover gaps.
- Active profile replacement is serialized as Core stop/close → TUN release → Core setup/start → TUN and HTTPS data-plane verification; the existing rollback path remains in place.
- The platform adapter's default-interface HandlerThread is now recreated for every Core monitor registration. This fixes a lifecycle defect where stopping one Active profile permanently quit the handler thread that a later Active profile reused.
- Core stop callbacks are generation-scoped so callbacks from a prior Start/Stop cycle do not masquerade as failures of a later profile. An unsolicited current-generation Core stop clears the failed Active role through the serialized recovery path and requests a new bootstrap.
- Core close and Android TUN descriptor close are now ordered strictly. If either close is unconfirmed, the runtime retains ownership rather than reporting a clean shutdown.
- Android VPN permission revocation now enters the same controlled shutdown path.

### Stage 3 boundaries and verification

- At the Stage 3 commit, production Start/Stop still used direct FFI in `MODE_OLD`. Stage 4 below supersedes that lifecycle path with official background gRPC Start/Stop and CoreInfoListener. The mTLS client identity path remains outstanding.
- No Gradle build, AAR build, APK build, or runtime test was run for this stage, by request. These are source-level changes and static review only.
- On-device verification is still required for: TUN establishment and release, DNS resolution, full-tunnel and per-app routing, Wi-Fi↔cellular handover, Active restart/rollback, unexpected Core exit recovery, and Android VPN permission revocation.


## Stage 3 — Hiddify Settings and final config construction

Source changes on `update-test`:
- Added the pinned Core's `hcore.Core/ChangeHiddifySettings` gRPC contract to the shared `:gm-engine` module using Wire 6.4.7. The proto contains the exact service path and wire field numbers/types needed by this RPC.
- Added a loopback-only HTTP/2 client matching Hiddify Next's insecure background-client path. The endpoint is explicitly `127.0.0.1`; no LAN-facing gRPC listener is configured. The Core uses `GRPC_BACKGROUND_INSECURE (4)`, and its matching close mode is retained.
- Added one settings payload builder for production VPN and non-TUN proxy/test sessions. The VPN payload explicitly enables TUN, disables the unused mixed listener and system proxy, and sets the Clash API port; test/Probe payloads explicitly disable TUN and enable only their local mixed listener and Clash API.
- Settings are sent after Core setup and before the official profile Parse call. The Core's `ChangeHiddifySettings` applies JSON to `static.HiddifyOptions`; the subsequent official Parse validates/normalizes the profile, and `Start` uses Core's `BuildConfig` path to build the final sing-box configuration from those settings. GoatVPN does not render the final sing-box config itself.
- Applied the same settings/config pipeline to production VPN, isolated GoatVPN test Core, and GMVPN Probe Core. All three now use the same generated gRPC contract and shared settings payload builder.
- Diagnostics record settings application begin/success and a SHA-256 of the settings payload; the raw settings JSON is not logged.
- SetupOptions app version fields now match Hiddify Next's `coreSetupOptions` behavior (empty strings). Memory, low-memory and Android-stack flags continue to follow the same upstream formulas.

### Stage 3 boundaries and verification

- The gRPC endpoint is loopback-only and currently uses the Core's insecure-background mode because GoatVPN does not provision Hiddify Next's mTLS client identity files. This is not equivalent to Hiddify Next's mTLS path when that app has a client certificate; the RPC contract and settings semantics are shared, but transport security is intentionally limited to local loopback in this stage.
- The selected port is obtained from an OS-assigned free loopback port and then handed to Core. Since the Core FFI does not expose its final gRPC listen address, the code cannot use port 0 directly; the brief close/rebind interval has a small local port-race risk.
- No Gradle build, AAR build, APK build, or runtime test was run. Wire code generation, generated API names, Kotlin compilation, gRPC reachability, and final Core config behavior still require verification in stage 8.


## Stage 4 — Setup / Start / Stop lifecycle and status parity

Source changes on `update-test`:
- Kept native FFI `setupWithPlatform` and `close(mode)` for Android PlatformInterface ownership and service teardown.
- Kept the production VPN's native FFI lifecycle (`setupWithPlatform`, `coreStart`, `coreStop`, `coreClose`) to match Hiddify Next Android's managed `BoxService`. The isolated GoatVPN test Core and GMVPN Probe use the official background gRPC `Start` / `Stop` methods because they are separately controlled non-TUN proxy cores.
- Added the exact pinned `CoreInfoListener` server-stream contract and state/message enums. Production attaches the status stream before native Start, records the Core's `STARTING`, `WAITING`, `STARTED` and `NO_AVAILABLE_PROXIES` transitions, and treats a post-start `STOPPED` as an unexpected Core exit.
- Production registers the pinned Core's native `CoreStoppedListener` before Start as Hiddify's Android service does. Native callbacks and CoreInfoListener STOPPED events are generation-scoped and deduplicated.
- Status stream interruptions are diagnosed and retried; they are not falsely reported as a Core stop. The Android service still performs separate TUN and HTTPS data-plane verification before publishing the app-level connected state.
- Native Stop is invoked before Core Close; PlatformInterface/TUN resources are released only after Core Close returns. For the isolated test/Probe processes, gRPC Stop is followed by a bounded SOCKS-listener closure check before Core Close. An unconfirmed stop preserves platform ownership.
- Core status transitions and lifecycle outcomes are recorded in diagnostics. Test and Probe retain SOCKS readiness/closure checks as data-plane confirmation.

### Stage 4 boundaries and verification

- The transport remains `GRPC_BACKGROUND_INSECURE` bound to `127.0.0.1`; the mTLS identity and trust lifecycle from Hiddify Next is not implemented yet.
- Hiddify Next's native Android service owns foreground-service and Android VPN-service orchestration. GoatVPN retains its own `GoatVpnService` orchestration and aligns the native Core lifecycle and CoreInfoListener status semantics; it does not copy Flutter's UI/service architecture.
- No Gradle task, unit test, AAR/APK build, or runtime test was run. Wire-generated method signatures, Kotlin compilation, Start/Stop status ordering, gRPC stream reconnect behavior, and real-device TUN teardown remain to be verified in stage 8.


## Stage 5 — Official Core API for outbound tests

Source changes on `update-test`:
- Added the pinned Core's dedicated `UrlTestActive` RPC and `OutboundsInfo` server stream to the Wire-compatible subset used by GoatVPN. The client now calls `UrlTestActive(Empty)` directly and reads the selected outbound, rather than calling `UrlTest` with an empty request.
- Added the exact pinned `OutboundGroup.selected`, `OutboundInfo.is_selected`, group-selected tag, upload/download fields and queue field numbers. A protobuf contract test checks that `upload_queued` is field 33 and `download_queued` is field 34.
- Added `HiddifyCoreLifecycleRpc.urlTestActiveBlocking()` and an `OutboundsInfo` stream wrapper. The isolated test Core subscribes before requesting UrlTest, then records the reported outbound tag, delay, Core error and whether a post-request update arrived.
- Integrated this into the shared `XrayTestService.testConfig` path, so General and Active/Reserve candidate-config tests routed through `MSG_TEST_CONFIG` use the same official Core outbound-latency test through the same Hiddify test Core. The network-path-only diagnostic path is intentionally excluded. The separate periodic in-tunnel Active Health check remains a live-VPN data-plane probe and does not start a second Core instance.
- Preserved the existing two-target Cloudflare/CacheFly throughput measurement, direct-network control, 40 KB/s threshold, test scheduling and Active/Reserve/Triple policies. Core UrlTest is a reachability/latency measurement, not a replacement for the existing throughput verdict.

### Stage 5 boundaries and verification

- The official Core `DownloadTest` speed-test RPC is not yet used for the app's throughput verdict; the existing dual-target speed policy remains authoritative so CacheFly fallback and direct-control classification are not lost.
- The production VPN runtime is not used as a test host; the isolated non-TUN test Core remains the owner of these outbound tests.
- No Gradle task, unit test, AAR/APK build or device runtime test was run. Wire generation, Kotlin API names, stream behavior and real outbound results remain to be verified in stage 8.


## Stage 6 — PlatformInterface and DNS parity

Source changes on `update-test`:
- Compared the Android host adapter with Hiddify Next Android at `999b5c0ead589219855d4f84a463058a929f00a1`, including `PlatformInterfaceWrapper.kt`, `DefaultNetworkListener.kt`, `DefaultNetworkMonitor.kt` and `LocalResolver.kt`; the Core ABI remains pinned at `aabc19ac44a7137f9f809ca781a1a086116dd999`.
- Aligned the app adapter's auto-detect contract with Hiddify's actual VPN host: enabled the platform hook and call `VpnService.protect(fd)` from `autoDetectInterfaceControl(fd)`. Hiddify's generic `PlatformInterfaceWrapper` is no-op, but its Android `VPNService` overrides this callback to protect the socket; GoatVPN now matches the VPN-specific implementation.
- Aligned interface discovery with Hiddify Android by enumerating `ConnectivityManager.allNetworks` in both VPN and non-TUN modes, removing the custom registered-interface filter, and returning empty DNS search-domain and gateway arrays as upstream does. Existing Android network type, address, flags, DNS server and metered reporting remain.
- Aligned connection-owner lookup failure semantics: Android Q+ uses `getConnectionOwnerUid`; Android 7–9 uses the Core's `findConnectionOwnerUid`; failures are logged and rethrown instead of silently becoming UID -1.
- Normalized IPv6 interface addresses without Android interface scope suffixes, matching the upstream host adapter.
- Updated the standalone Probe PlatformInterface to use the same all-network inventory, auto-detect contract, connection-owner lookup and hostname reporting. Its process remains bound to the selected physical Network and still refuses TUN creation.
- Kept the Android DNS contract: raw DNS exchange on API 29+, typed A/AAAA lookup where requested, `FLAG_NO_RETRY`, errno propagation and cancellation through `CancellationSignal`. Probe DNS now waits cancellably for its process-bound physical Network during short handover gaps, matching the app's local DNS transport and Hiddify's pending-network behavior.
- Kept unsupported optional Android helpers disabled (neighbor monitor, shell, bridge and auto-redirect) and retained safe no-op Wi-Fi state / DNS cache hooks.

### Stage 6 verification boundary

- No Gradle build, unit test, AAR/APK build or device test was run.
- Verify at stage 8 that the pinned AAR's generated `PlatformInterface` method signatures match both adapters, Core sockets remain on the intended physical network, DNS A/AAAA and raw exchange work on API 29+, API 24–28 lookup works, and Wi-Fi/cellular handovers do not strand DNS calls.
- Verify on-device that protected Core sockets use the physical network and do not loop into the VPN TUN. The default-interface monitor remains the authority for interface selection; socket protection is a separate VPNService responsibility.

## Stage 7 — TUN, routes and per-app routing

Reference: Hiddify Android `VPNService.kt` and `BoxService.kt` at pinned app commit `999b5c0ead589219855d4f84a463058a929f00a1`.

- Production activation remains Core-owned: `PlatformInterface.openTun()` is the only production TUN establishment path; the legacy `GoatVpnService.tunInterface` remains unused during Hiddify activation.
- TUN setup forwards Core MTU, IPv4/IPv6 interface addresses, DNS servers (unless Core DNS mode is disabled), IPv4/IPv6 route prefixes, API 33+ route exclusions, and pre-33 route ranges to Android's `VpnService.Builder`, matching the pinned Hiddify implementation.
- The physical-network monitor continues to publish the selected non-VPN network through `setUnderlyingNetworks()` after the TUN exists and forwards network changes to the Core adapter.
- Per-app selection remains authoritative over profile package include/exclude rules when a non-empty app selection exists. EXCLUDE mode bypasses selected apps; INCLUDE mode allows only selected apps. GoatVPN itself is excluded from user selection.
- Corrected the Core auto-detect socket callback to call Android `VpnService.protect(fd)` in VPN mode, matching Hiddify's `VPNService`; non-VPN test runtimes without a `VpnService` remain no-op.
- Corrected profile `includePackage` handling to omit GoatVPN itself and fail closed if no valid non-GoatVPN application can be added. This prevents Android's empty allowed-app list semantics from unintentionally routing every application.
- Shutdown still follows Core stop/close before releasing the TUN descriptor; an unconfirmed Core stop or descriptor close retains ownership and does not report a clean disconnect.
- Static source review only. No Gradle task, unit test, AAR/APK build, or device test was run. Stage 8 must verify socket protection, full-tunnel and split-tunnel behavior, IPv4/IPv6 routing, DNS, handovers, and teardown on Android devices.


## Cross-stage source re-audit (before Stage 8 build)

This correction block supersedes earlier historical notes above where they describe incomplete settings mapping or an empty-request `UrlTest` substitute.

- **Stage 1:** both the main Android Build workflow and standalone Hiddify AAR workflow pin Core to `aabc19ac44a7137f9f809ca781a1a086116dd999`, the exact Core submodule commit in Hiddify Android `999b5c0ead589219855d4f84a463058a929f00a1`. The manual adapter-compile workflow was stale and has been corrected to the same pin and parser signature.
- **Stage 2:** production VPN, isolated full-test/health Core and standalone Probe all call the patched FFI wrapper around Hiddify's official `hcore.Parse`, then Start from the parser-written config path. Legacy parser classes remain for non-Hiddify/legacy utilities and are not the Hiddify profile handoff.
- **Stage 3:** the shared settings payload now explicitly maps the Hiddify Android defaults listed above. The per-process runtime patch only isolates TUN and loopback ports; it no longer forces LAN bypass.
- **Stage 4:** production uses native FFI Setup/Start/Stop/Close plus CoreInfoListener and CoreStoppedListener, as Hiddify's Android BoxService does. Isolated non-TUN test/Probe processes use the official gRPC Start/Stop path and verify SOCKS listener readiness/closure.
- **Stage 5:** the test path calls the dedicated `UrlTestActive` RPC. The Wire schema now matches the selected-outbound and queue field numbers used by the pinned Core. Throughput remains the intentional Cloudflare/CacheFly dual-target policy.
- **Stage 6:** the production VPN callback protects Core sockets; Probe keeps it no-op because it has no VPN service. Probe's dynamic PlatformInterface proxy now throws for an unimplemented method instead of returning a fabricated primitive default.
- **Stage 7:** TUN, IPv4/IPv6 route translation, DNS, underlying network publication, per-app include/exclude behavior, GoatVPN self-exclusion and Core-before-FD-close ordering were rechecked against the pinned Android VPNService.

The changes above are source-level corrections only. The current branch must still pass Stage 8's native AAR build, Wire generation, unit tests and both APK builds. Device verification (DNS, handover, IPv4/IPv6, split routing and socket protection) is not implied by CI success.
