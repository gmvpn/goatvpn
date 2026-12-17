# Probe and GoatVPN engine capability matrix

This document describes Probe's current protocol adapters and the planned GoatVPN dual-engine route. It is not a claim that GoatVPN's production VPN path already runs sing-box.

## Runtime versions and app boundaries

- Primary target runtime: sing-box Android binding **1.14.9**.
- Auxiliary target runtime: Xray Core **26.10.31**, source commit `05e464c33d252ee50d4259a4f909ea6c56dbabbb`.
- GoatVPN packages `libbox.so`, `libXray.so` and `libxray_jni.so` for arm64-v8a.
- Xray is accessed through JNI. sing-box and Xray Go runtimes must be initialized in separate Android processes.
- Probe's sing-box implementation runs a local SOCKS inbound and does not establish a production VPN TUN.
- GoatVPN's production active VPN path remains Xray-only until its isolated sing-box runtime, TUN bridge and engine-aware switch/rollback lifecycle are completed.

## Routing model

| Layer | Current state |
|---|---|
| Shared app route planner | Added in `gm-engine/EngineRoutePlanner.kt`; pure Kotlin, no native runtime load. |
| sing-box primary adapter | `ShareLinkParser` + `SingBoxRenderer` in shared `gm-engine`; currently common VLESS, VMess URI, Trojan, Shadowsocks and Hysteria2. |
| Xray auxiliary candidate | Unsupported sing-box share links become candidates for the pinned libXray converter. Converter/Core remain authoritative and may reject them. |
| Native JSON routing | sing-box `type` outbound schema routes to sing-box; Xray `protocol` schema routes to Xray; mixed schema is rejected. |
| Production VPN integration | Not yet wired into `GoatVpnService.switchActiveConfig`; current production connection remains Xray. |
| Runtime fallback | Only capability/format fallback is intended. Native startup or network failures must not be hidden by silently retrying another engine. |

## Protocols implemented in Probe adapters

The following entries describe Probe parser/renderer coverage and remain subject to exact config validation by the pinned runtime.

| Protocol / input | Probe adapter | Runtime target | Caveat |
|---|---|---|---|
| VLESS URI | Supported | sing-box primary | Reality, Vision, transport and TLS fields require valid combinations. |
| VMess URI | Supported | sing-box primary | Legacy Base64(JSON) is routed to the Xray converter by the current shared GoatVPN planner. |
| Trojan URI | Supported | sing-box primary | TLS is required by the adapter. |
| Shadowsocks SIP002 / legacy URI | Supported | sing-box primary | Plugin support depends on the compiled libbox feature set. |
| Hysteria2 / hy2 URI | Supported | sing-box primary; Xray candidate on conversion gap | Exact obfuscation, TLS and port-hop options are runtime-validated. |
| TUIC, AnyTLS, ShadowTLS, Hysteria v1 | Extended Probe URI adapter | sing-box | These Probe adapters have not yet been moved into the shared app engine module. |
| SOCKS4/5, HTTP(S), SSH, NaiveProxy | Extended Probe URI adapter | sing-box | NaiveProxy depends on build feature availability. |
| WireGuard URI / wg-quick | Extended Probe adapter | sing-box endpoint | Not yet exposed through GoatVPN's production route planner. |
| MASQUE URI | Extended Xray adapter | Xray | Pinned Xray converter and Core must both accept the generated configuration. |
| Xray XHTTP/SplitHTTP links | libXray converter | Xray | Exact options depend on converter/Core support. |
| Native sing-box JSON | Probe native config classifier | sing-box | Full config is the lossless path for advanced outbound/endpoint types. |
| Native Xray JSON | Probe native config classifier | Xray | Native Xray schema only; not interchangeable with sing-box JSON. |
| Clash / Clash.Meta YAML | Safe YAML adapter | sing-box | Common proxy subset; unsupported types fail explicitly. |
| ShadowsocksR (SSR) | Unsupported | Neither adapter currently claims support | Never downgrade SSR to ordinary Shadowsocks. |

## Transport / feature policy

- TCP/raw, WebSocket, gRPC, HTTP, HTTPUpgrade and QUIC are only supported for protocol combinations accepted by the renderer and native runtime.
- TLS, Reality, ECH, ALPN, multiplexing and Hysteria2 obfuscation are conditional on exact option combinations.
- XHTTP/SplitHTTP and MASQUE are Xray auxiliary paths when accepted by the pinned Xray build.
- WireGuard, Snell, Tor, Tailtail and other native sing-box outbounds/endpoints may be represented through full native sing-box JSON if compiled into libbox; dedicated URI adapters are separate work.
- Unknown parameters or conflicting values must be rejected. Never silently discard credentials, transport, TLS or routing settings.

## Validation status

- Shared engine route planner tests are now included in `:gm-engine:testDebugUnitTest`.
- Probe parser tests run through `:probe:testDebugUnitTest`.
- Native APK packaging checks confirm the presence of the three libraries, but this alone does not prove runtime initialization or traffic forwarding.
- No physical Redmi Note 9S / Irancell acceptance result is established by CI.

## Required device acceptance

Test at least one known-good config for each advertised protocol family. Record parse, render, native validation, engine selection, native start/stop, TUN FD ownership, socket protection, DNS A/AAAA, IPv4/IPv6, UDP, download bytes/speed, per-app bypass, engine switching, rollback and crash recovery. Attach the exact APK commit and redacted diagnostics.
