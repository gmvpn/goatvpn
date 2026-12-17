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

Probe packages the pinned libXray AAR as an auxiliary runtime, but loads it only in the isolated `:xray_engine` Android process. The primary Probe process loads libbox only. This process separation is required because libbox and libXray each embed an independent Go runtime and must not be loaded into the same process. Legacy VMess Base64(JSON) is decoded locally; the GM Engine parser/renderer remains the preferred path, while links not representable by its current descriptor are offered to libXray's share-link converter and Xray runtime in the isolated process. Complete sing-box JSON configs are also accepted by the primary runtime, preserving sing-box-only outbounds that do not yet have share-URI adapters.

The Probe runtime is SOCKS-only and intentionally does not create a TUN device. Cellular network binding remains owned by Probe's existing network controller.
