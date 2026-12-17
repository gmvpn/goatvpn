# GM Engine and sing-box source pins

The Kotlin canonical renderer and native share-link parser are maintained in:

- Repository: https://github.com/gmvpn/gmvpn-engine
- Renderer source commit: `cd5300f9954eafaa48b02c55cf7c95bcf7d2df51`
- Share-link parser source commit: `5ea1e2af14c790e51344023c14c2e77622bd0190`
- Target schema: sing-box 1.14.9

Probe executes the pinned Android binding:

- Artifact: `com.github.singbox-android:libbox:1.14.9`
- Upstream: https://github.com/singbox-android/libbox
- Runtime API: `Libbox.setup`, `Libbox.newCommandServer`, and `CommandServer`

Probe no longer depends on or packages libXray. Legacy VMess Base64(JSON) is decoded locally; VLESS, modern VMess, Trojan, Shadowsocks, and Hysteria2 URI links are parsed by the independent GM Engine parser. The resulting canonical descriptor is validated by the embedded sing-box build before runtime startup.

The Probe runtime is SOCKS-only and intentionally does not create a TUN device. Cellular network binding remains owned by Probe's existing network controller.
