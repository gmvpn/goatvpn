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

Probe does not package libXray. The GoatVPN APK owns the pinned libXray AAR and exposes a signature-protected `ProbeXrayService` in its isolated `:probe_xray_engine` process. The separate Probe APK packages libbox only and calls the helper over Messenger IPC; the selected cellular Network is passed to the helper. This APK/process separation is required because libbox and libXray ship colliding gomobile Java runtime classes and independent Go runtimes. Install GoatVPN and Probe APKs signed with the same certificate to enable Xray fallback. Legacy VMess Base64(JSON) is decoded locally; the GM Engine parser/renderer remains the preferred path, while links not representable by its current descriptor are offered to libXray's share-link converter and Xray runtime in the isolated process. Complete sing-box JSON configs are also accepted by the primary runtime, preserving sing-box-only outbounds that do not yet have share-URI adapters.

The Probe runtime is SOCKS-only and intentionally does not create a TUN device. Cellular network binding remains owned by Probe's existing network controller.
