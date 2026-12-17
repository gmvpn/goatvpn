# Probe protocol parsing and connection-test design

This implementation was informed by the public architecture and test flows in:

- Hiddify Next / Hiddify Core: https://github.com/hiddify/hiddify-app and https://github.com/hiddify/hiddify-core
- v2rayNG: https://github.com/2dust/v2rayNG

The repository uses these projects as behavioral references. Their source files are not copied into GoatVPN; the Probe adapters are independently implemented against the pinned sing-box and Xray runtimes.

## Input pipeline

Probe normalizes input before selecting a runtime:

1. Plain share links, multi-link text, standard Base64 and URL-safe Base64 subscription bodies.
2. Native sing-box JSON and YAML, including full configs, standalone outbound objects, outbound arrays and endpoint-only configs.
3. Clash / Clash.Meta YAML. Supported proxy nodes are converted to native sing-box outbounds; the first usable proxy group is represented by a selector. Unsupported node types fail explicitly.
4. Xray JSON and standalone Xray outbound objects.
5. Native share-link adapters and the libXray share-link converter.

The native core is the final schema validator. Successful parsing or conversion is not treated as proof of connectivity.

## Engine selection

- sing-box 1.14.9 is the primary Probe runtime.
- libXray / Xray Core 26.10.31 is the auxiliary runtime for Xray-native links and Xray JSON.
- The Probe APK contains libbox only. The GoatVPN APK owns libXray and exposes a signature-protected service in a separate process. Both APKs must be signed with the same certificate for Xray fallback to work.
- Fallback occurs only when the sing-box adapter or Libbox.checkConfig explicitly rejects the representation. A runtime start failure, remote timeout or health failure is not silently retried on another engine.

## Protocol and format coverage

The adapters cover common VLESS, VMess (including legacy Base64 JSON), Trojan, Shadowsocks, Hysteria/Hysteria2, TUIC, AnyTLS, ShadowTLS, SOCKS4/5, HTTP(S), SSH, NaiveProxy, WireGuard URI and wg-quick configuration-file forms, and MASQUE URI forms. Clash conversion also covers common VLESS, VMess, Trojan, Shadowsocks, SOCKS5, HTTP, Hysteria/Hysteria2, TUIC, SSH and WireGuard nodes.

Full native sing-box/Xray JSON and sing-box YAML preserve additional protocol-specific fields supported by the pinned runtime. This is the preferred path for uncommon protocols or options that do not have a dedicated URI adapter.

Not every dialect is complete: SSR, AmneziaWG, some custom Clash fields, less common subscription metadata and several vendor-specific URI variants remain unsupported. Unknown query parameters are rejected by the extended sing-box URI adapter instead of being silently discarded.

## Connection test sequence

Each candidate follows the same high-level sequence regardless of engine:

1. **Parse / convert** — produce one canonical native config or a native outbound representation.
2. **Schema validation** — call Libbox.checkConfig for sing-box, or let the pinned libXray/Xray config converter and Core validate Xray.
3. **Start** — start the selected native core with a local loopback SOCKS inbound, bound to the Probe-selected cellular network.
4. **Readiness** — wait for the local SOCKS listener. A returned native start call alone is not considered ready.
5. **Health** — send the configured HTTP health request through the SOCKS listener.
6. **Download** — measure real proxied bytes from the configured download targets; compare with the direct cellular control to distinguish proxy failure from a broken local network.
7. **Stop** — stop the native core, verify the local listener is gone, release the network binding and poison the process if shutdown cannot be confirmed.

This is deliberately stronger than a raw TCP port check. v2rayNG uses a short TCP connect preflight for simple TCP profiles, but skips it for complex transports, Hysteria2, WireGuard and HTTP/3 ALPN. Probe does not use a raw TCP preflight as a universal pass/fail criterion because UDP-based and multiplexed protocols can be healthy even when a direct TCP check is irrelevant. The actual core path and proxied HTTP request are authoritative.

## Test fixtures

Unit tests cover native config classification, single-outbound and array forms, endpoint-only WireGuard configs, extended URI adapters, Clash YAML conversion, Base64 subscription decoding and multi-link aggregation. CI must pass unit tests and APK assembly before a build is considered validated. A physical-device run on the Probe handset and cellular carrier is still required to validate DNS, UDP transports, TLS fingerprints, Reality, process binding and native shutdown behavior.
