# Hiddify Core Android API audit

## Exact source pins

- GoatVPN branch: `update-test`
- Hiddify Next Android: `hiddify/hiddify-app` commit `999b5c0ead589219855d4f84a463058a929f00a1`
- Hiddify Core: `hiddify/hiddify-core` commit `0a0d403af1491d57cfbeb03fce04c2a6f22d4728` (the exact Core submodule pin in that Hiddify Android commit)
- Native ABI validation is performed by `.github/workflows/android-build.yml` and `.github/workflows/hiddify-core-android-aar.yml`; an AAR from an older Core commit is not evidence for this pin.

## FFI extensions applied at build time

`tools/hiddify-core/apply-runtime-options.py` applies two small extensions to the pinned Core source before the AAR is built:

- `HiddifyCoreKt.setRuntimeOptions(enableTun, mixedPort, clashApiPort)` sets process-local TUN and loopback listener ports before Core setup/profile parsing. Production VPN enables TUN and disables the local mixed listener; isolated test/Probe processes disable TUN and use distinct mixed/Clash API ports.
- `HiddifyCoreKt.parseConfig(configContent, configPath, hwid, password, unlock)` calls the pinned Core's official `hcore.Parse` API. It validates the source profile and writes the parsed/protected representation to `configPath`; Start then reads that same path. It does not replace the parser with a GoatVPN renderer.

The build workflow checks the exact Core commit and the patched Go function signatures before invoking `make -C hiddify-core android`.

## Profile handoff

The Hiddify path is:

1. Validate the selected `ConfigEntity.config` is non-empty.
2. Pass the original profile content to the FFI `parseConfig` wrapper.
3. Require the parser-written config file to exist and be non-empty.
4. Start from that path, not from a GoatVPN-generated sing-box JSON string.

This path is shared by production VPN, isolated full/health tests and standalone Probe. The profile body is not written to diagnostics.

## Setup, lifecycle and status

- Production: `GoatHiddifyEngineSession` owns the Hiddify runtime exclusively. The runtime calls `setupWithPlatform`, applies Hiddify settings through the loopback `ChangeHiddifySettings` RPC, subscribes to `CoreInfoListener`, registers `CoreStoppedListener`, then uses native FFI Start/Stop/Close. Android TUN ownership is retained until Core Close returns.
- Test and Probe: separate Android processes disable TUN, bind to a selected physical network, use the official gRPC Start/Stop APIs, and verify local SOCKS listener readiness/closure before releasing resources.
- Status callbacks are generation-scoped; an unexpected Core stop enters the serialized recovery path rather than being treated as a successful connection.

## PlatformInterface, DNS and TUN

- Production VPN implements the pinned `PlatformInterface`; `openTun` translates Core MTU, interface addresses, DNS, IPv4/IPv6 routes, route exclusions and per-app package rules into Android's `VpnService.Builder`.
- The returned FD is backed by a retained `ParcelFileDescriptor`; the descriptor is closed only after Core Stop/Close. The VPN auto-detect socket callback calls `VpnService.protect(fd)`, as Hiddify's Android `VPNService` does.
- DNS uses the selected physical Android `Network`: raw exchange on API 29+, typed A/AAAA lookups where requested, `FLAG_NO_RETRY`, errno propagation and cancellable requests. API 24–28 uses `Network.getAllByName`.
- Probe has a separate non-TUN PlatformInterface adapter. It is bound to the selected physical Network and explicitly refuses `openTun`.

## Settings parity

GoatVPN's shared settings payload maps the pinned Hiddify Android defaults that GoatVPN does not expose as user preferences: region `other`, default proxy `lowest`, QUIC blocking enabled, IPv6 mode `ipv4_only`, remote DNS `tcp://8.8.8.8`, direct DNS `udp://1.1.1.1`, independent DNS cache enabled, URL-test interval 600 seconds and Hiddify's default connection-test URL. VPN/test process-specific TUN and listener options are then applied. The runtime patch does not force `BypassLAN`; it follows the pinned Core/Hiddify default.

## Known differences and verification boundary

- mTLS client identity generation and certificate-pinned gRPC transport from Hiddify Next are not implemented. GoatVPN's control endpoint is restricted to IPv4 loopback and uses `GRPC_BACKGROUND_INSECURE`; this is a known transport-security parity gap.
- The official `UrlTestActive` RPC is used for selected-outbound reachability/latency. GoatVPN retains its Cloudflare/CacheFly two-target throughput policy; Core DownloadTest/UploadTest RPC wrappers are available but do not replace that policy.
- Source parity does not prove native ABI compatibility, APK compilation or runtime behavior. Stage 8 must build the pinned AAR, compile both apps, run unit tests and inspect the APK native libraries. Device tests are still required for TUN, DNS, IPv4/IPv6, per-app routing, handover, socket protection and teardown.
