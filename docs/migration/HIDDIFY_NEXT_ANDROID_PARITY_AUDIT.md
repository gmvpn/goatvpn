# Hiddify Next Android parity audit

Audit baseline (matched to the Hiddify Next Android submodule pin):
- Hiddify Next Android: `hiddify/hiddify-app`, source tree `999b5c0ead589219855d4f84a463058a929f00a1`
- Hiddify Core: `hiddify/hiddify-core`, exact Hiddify Next submodule commit `0a0d403af1491d57cfbeb03fce04c2a6f22d4728`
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

Hiddify Next sends the full `SingboxConfigOption` JSON through `ChangeHiddifySettings` to the front and background cores before starting. GoatVPN currently uses the pinned Core's direct FFI in `MODE_OLD`, sets only process-local runtime options (TUN, mixed port, Clash API port, LAN bypass), and otherwise relies on Core defaults loaded during setup.

That means the following Hiddify options are not yet explicitly mapped from GoatVPN settings:
- DNS options and DNS routing
- route options (region, resolve destination, IPv6 mode, LAN bypass)
- URL-test settings
- TLS tricks
- inbound options beyond the runtime TUN/port values

Do not change these defaults blindly. First map the existing GoatVPN user-facing settings and the intended DNS/IP-family policy to the pinned Core's `HiddifyOptions`, then apply one complete settings JSON before each Core start.

### Test measurement path

Hiddify Next's normal proxy testing uses the background Core RPCs: `UrlTest`, `DownloadTest`, `UploadTest`, and `TestRoute`. GoatVPN currently starts an isolated Hiddify test Core with TUN disabled, then measures through its local SOCKS listener using GoatVPN's own downloader and acceptance thresholds.

This separation is intentional for candidate, Active, and Reserve testing, but it is not identical to Hiddify Next's native measurement path. Before replacing it, compare:
- URL-test latency and failure semantics
- download/upload byte accounting and speed calculation
- cancellation and timeout behavior
- whether a test result proves the same outbound was used
- preserving GoatVPN's existing thresholds, target fallback, and Active/Reserve scheduling

### Platform-interface review

Hiddify's Android `getInterfaces()` enumerates all Android networks and labels VPN transports as `InterfaceTypeOther`. GoatVPN also enumerates `ConnectivityManager.allNetworks` in production mode and labels VPN transports as `InterfaceTypeOther`; it additionally excludes interface names explicitly registered through `registerMyInterface()`.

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

- The production Core remains in `MODE_OLD` and is controlled through the pinned Core's in-process FFI lifecycle functions. The optional `GRPC_BACKGROUND` server/mTLS client control plane has not been introduced in this stage; Hiddify Next's gRPC settings/status client parity remains a separate integration decision.
- No Gradle build, AAR build, APK build, or runtime test was run for this stage, by request. These are source-level changes and static review only.
- On-device verification is still required for: TUN establishment and release, DNS resolution, full-tunnel and per-app routing, Wi-Fi↔cellular handover, Active restart/rollback, unexpected Core exit recovery, and Android VPN permission revocation.
