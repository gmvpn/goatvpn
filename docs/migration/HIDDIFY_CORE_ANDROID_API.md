# Hiddify Core Android API audit

- GoatVPN branch: `update-test`
- GoatVPN source commit used to produce the AAR: `e62c036353dc02789c5ff80b7e9f35f50ccf2aca`
- Hiddify Core: `0a0d403af1491d57cfbeb03fce04c2a6f22d4728`
- Artifact: `hiddify-core-android-aar-f36157bd`
- Artifact ID: `17775307757`
- AAR SHA-256 (from the AAR build): `f307f320bcab0d4127c761d12b22d181e70b137f74f54452c665ff9ad486d3c2`
- Inspection method: extracted `classes.jar` from the exact uploaded AAR and inspected bytecode signatures with `jar tf` / `javap`.

## Confirmed public entry points

Package: `com.hiddify.core`

- `HiddifyCoreKt.setup(SetupOptions)`
- `HiddifyCoreKt.setupWithPlatform(SetupOptions, PlatformInterface)`
- `HiddifyCoreKt.start(String, String)`
- `HiddifyCoreKt.parseConfig(String)` (GoatVPN FFI extension; returns normalized sing-box JSON)
- `HiddifyCoreKt.stop()`
- `HiddifyCoreKt.close(int)`
- `HiddifyCoreKt.cancelStart()`
- `HiddifyCoreKt.setCoreStoppedListener(CoreStoppedListener)`
- `HiddifyCoreKt.clearCoreStoppedListener()`
- `HiddifyCoreKt.wake()` / `wakeNow()`
- `HiddifyCoreKt.pause()`

The previously inspected baseline AAR contains `HiddifyCoreKt.class`,
`PlatformInterface.class`, and native libraries including
`jni/arm64-v8a/libhiddifycore.so`. The newly added `parseConfig` entry point
is part of the patched-source target and is **not yet confirmed in a built
AAR**; the manual AAR workflow now verifies its generated JVM signature.

## PlatformInterface contract

The Android host must implement all of the following methods:

- `openTun(TunOptions): Int`
- `getInterfaces(): List<NetworkInterface>`
- `includeAllNetworks(): Boolean`
- `localDNSTransport(): LocalDNSTransport`
- `readWIFIState(): WIFIState`
- `registerMyInterface(String)`
- `clearDNSCache()`
- `systemCertificates(): List<String>`
- `usePlatformAutoDetectInterfaceControl(): Boolean`
- `autoDetectInterfaceControl(Int)`
- `startDefaultInterfaceMonitor(InterfaceUpdateListenerRef)` / `closeDefaultInterfaceMonitor(InterfaceUpdateListenerRef)`
- `startNeighborMonitor(NeighborUpdateListenerRef)` / `closeNeighborMonitor(NeighborUpdateListenerRef)`
- `findConnectionOwner(Int, String, Int, String, Int): ConnectionOwner`
- `sendNotification(Notification)` / `cancelNotification(String, Int)`
- `usePlatformAutoRedirect(): Boolean` / `createAutoRedirect(ByteArray, AutoRedirectHandlerRef)`
- `usePlatformBridge(): Boolean` / `createBridge(BridgeOptions)`
- `usePlatformShell(): Boolean`, `checkPlatformShell()`, `lookupUser(String)`, `openShellSession(...)`, `lookupSFTPServer()`, `readSystemSSHHostKey()`
- `tailscaleHostname(): String`
- `underAppStore(): Boolean`
- `underNetworkExtension(): Boolean`

Several callbacks and session types are part of the ABI. They must not be replaced with fake success/no-op behavior without checking the corresponding Core feature path.

## Confirmed profile input contract

The Hiddify Next-matched Core source at `platform/ffi/core.go` confirms that Android's
`Start(configPath, configContent)` forwards the content to
`hcore.StartService`. On this revision, the normal Start path calls
`config.ReadSingOptions`, which unmarshals the content as sing-box JSON.
It does **not** call the user-profile parser for raw share links or Clash YAML.
Passing `ss://...` directly to Start therefore fails JSON decoding with
`invalid character 's' looking for beginning of value`.

The parser at `v2/config/parser.go` is a separate API. GoatVPN's Hiddify Next-matched-source
build patch now exposes it through `HiddifyCoreKt.parseConfig(String)`. This
extension calls `config.ParseConfig` and marshals the parsed `option.Options`
back to JSON without applying Hiddify's final runtime builder a second time.
The parser accepts:
- sing-box / Hiddify Core JSON,
- Clash YAML,
- Xray JSON (converted through ray2sing),
- share-link text (converted through ray2sing),
- protected profile text handled by Hiddify's in-memory unprotect path.

The required sequence is now: validate non-empty `ConfigEntity.config`,
call Hiddify's `parseConfig`, validate non-empty normalized JSON, then pass
that normalized JSON to `Start("", normalizedJson)`. This sequence is shared
by production runtime, full/health test runtime, and standalone Probe.
GoatVPN must not force the original profile through its narrower legacy
renderer. Parser acceptance still does not guarantee every protocol or
feature works at runtime; representative fixture and device tests remain
required. Never log the profile body because it may contain UUIDs,
passwords, or tokens.

## Required GoatVPN integration design

1. Keep `GoatVpnService` as the Android `VpnService` and foreground-service owner.
2. Add a dedicated Kotlin implementation of `PlatformInterface`. Its `openTun(TunOptions)` must translate the supplied IPv4/IPv6 addresses, DNS, MTU, routes, route exclusions, and package include/exclude lists into an Android `VpnService.Builder`, call `establish()`, retain the resulting `ParcelFileDescriptor`, and return the correct FD ownership expected by this Core version.
3. Preserve `protect(fd)`, physical-network binding/monitoring, notifications, and service lifecycle in the Android host. Implement unsupported optional platform capabilities explicitly and conservatively.
4. Initialize Core with `setupWithPlatform`, then use the exact start/stop lifecycle and callback semantics verified against the pinned Core source before enabling production traffic.
5. Keep current Xray/Sing-box runtime code and Probe paths untouched until the Hiddify path builds and passes device tests. Do not start a second production engine in parallel.
6. Before switching traffic, test full-tunnel routing, per-app exclusions, IPv4/IPv6, DNS, UDP/QUIC, network handover, reconnect, shutdown/FD cleanup, and Probe isolation.

## Current migration boundary

This audit records source integration and the pinned ABI. The previous baseline
GoatVPN build (before the new `parseConfig` FFI extension) completed CI, but
the current patched AAR and APK have deliberately not been built yet. No
successful device run of the Hiddify production data plane has been confirmed.
The production service still owns its legacy TUN path; the Hiddify production
runtime wrapper is prepared but has not been selected as the active engine.
No legacy engine has been removed.

## Raw profile handoff and start semantics

`GoatHiddifyProfileInput` is the typed boundary between Room's selected
`ConfigEntity` and the Hiddify runtime. It preserves the original
`config` string and carries only the config id, protocol and UTF-8 byte
count as safe metadata. Its string representation must never include profile
content. Runtime start accepts this type rather than an arbitrary rendered
string, preventing accidental use of the legacy sing-box renderer.

The pinned FFI's `Start` calls `hcore.StartService`. The pinned
`StartService` implementation queues the operation and waits for its
result; this differs from the separate internal `startInBackground`
path. A returned Kotlin call therefore means the FFI start operation returned,
not that the VPN data plane has passed connectivity/health checks. The
`CoreStoppedListener` remains necessary for a subsequent self-stop or
failed-start notification.

## Service integration safety gate

The service still establishes and owns the legacy TUN before Bootstrap and
Active switching. Hiddify's `openTun` independently calls
`VpnService.Builder.establish()`; both engines must never be started
against overlapping TUN ownership. The next service integration must therefore
select one exclusive startup path before either TUN is established, and its
shutdown path must call Hiddify `cancelStart/stop/close` before releasing
the adapter's `ParcelFileDescriptor`. Until that path and Active/Reserve
switching are integrated, the production engine remains legacy and the Hiddify
runtime must not be enabled by default.


## GoatVPN runtime-options patch

The pinned Hiddify Core checkout is patched during the Android build workflow
and the manual standalone AAR workflow with
`tools/hiddify-core/apply-runtime-options.py`. The patch exposes
`HiddifyCoreKt.setRuntimeOptions(enableTun, mixedPort, clashApiPort)` and
`HiddifyCoreKt.parseConfig(configContent)`. Runtime defaults are applied to
`DefaultHiddifyOptions()` before profile parsing; `parseConfig` returns the
parsed input as sing-box JSON for the subsequent Start call.

This is required because the upstream defaults are non-TUN (`EnableTun=false`),
use the same mixed-proxy port (`12334`) and Clash API port (`16756`) in every
process. GoatVPN runs production VPN, full-test, Reserve-health and standalone
Probe Core instances in isolated Android processes. Without per-process
runtime options, production would not request a TUN and the test processes
would collide on loopback ports.

| Runtime owner | TUN | Mixed proxy | Clash API |
|---|---:|---:|---:|
| Production VPN | enabled | disabled | 16756 |
| Full/General/IPv6 tests | disabled | 12334 | 16757 |
| Reserve health | disabled | 12335 | 16758 |
| Standalone Probe | disabled | 12336 | 16759 |

The patch is applied to the pinned source commit at build time; it does not
change the upstream pin. The resulting AAR must be rebuilt and compiled before
the migration can be considered validated.
