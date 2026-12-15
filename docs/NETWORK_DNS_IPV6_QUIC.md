# GoatVPN DNS, IPv6 and QUIC behavior

## TUN DNS path

The Android VPN interface advertises Cloudflare and Google IPv4 DNS addresses.
Classic DNS packets (UDP or TCP destination port 53) entering the `tun-in`
inbound are routed first to the dedicated `goat-dns-out` Xray DNS outbound.
That outbound hands A/AAAA requests to Xray's built-in DNS engine.

The built-in resolver uses two independent DNS-over-HTTPS upstreams:

- `https://cloudflare-dns.com/dns-query`
- `https://dns.google/dns-query`

Queries run in parallel. Xray's static `dns.hosts` map pins those provider
hostnames to their documented anycast addresses (1.1.1.1 and 8.8.8.8), so TLS
hostname verification/SNI remains intact without a bootstrap DNS lookup. The
DoH transport follows normal Xray outbound routing, so DNS upstream traffic
uses the selected proxy rather than requiring the proxy server to carry raw
UDP/53. Both A and AAAA records remain enabled.

This policy applies only to classic DNS arriving from the TUN. Applications
that use their own DoH/DoT implementation bypass Android's configured DNS
server and continue to use their own HTTPS/TLS connection.

## IPv4 and IPv6 safety

The TUN continues to support both IPv4 and IPv6. Do not set
`sockopt.domainStrategy=UseIPv4/UseIPv6` on proxy outbounds as a workaround:
in the currently bundled libXray build that path can bypass
`LibXray.setDNS()` and attempt to resolve through an unavailable local
resolver, breaking domain-based proxy server connections.

The IP-family selector remains disabled for actual forcing until the core's
dialer/resolver path can honor the selected family without changing DNS
resolution. The DNS policy deliberately returns both A and AAAA records; it
does not silently disable IPv6 for application traffic.

## VLESS Vision and UDP/443

For VLESS `xtls-rprx-vision`, Xray intentionally intercepts UDP traffic to
destination port 443 (typically QUIC/HTTP/3) so compatible applications can
fall back to ordinary HTTPS over TCP. The corresponding
`xtls-rprx-vision-udp443` flow permits UDP/443 instead, but it requires
matching server-side support. GoatVPN must not rewrite subscription Flow
values automatically: doing so can make otherwise-working nodes fail to
connect when their servers do not support that mode.

Therefore an `XTLS rejected UDP/443 traffic` log line is not, by itself, proof
of a VPN defect. Diagnose whether the application retries TCP and whether the
TCP stream succeeds. A `connection reset by peer` on the VLESS transport is a
separate remote-path/server failure and cannot safely be repaired by changing
the client's QUIC setting.

## Scope of the DNS change

The DNS routing rule is prepended to Xray routing rules and matches only
`tun-in` traffic on port 53. Other application traffic, proxy outbounds,
Active/Reserve/General scheduling, speed-test timing, and promotion thresholds
are unchanged.
