# GM Engine and sing-box source pins

The Kotlin canonical renderer is vendored from:

- Repository: https://github.com/gmvpn/gmvpn-engine
- Commit: `cd5300f9954eafaa48b02c55cf7c95bcf7d2df51`
- Source path: `engine-kotlin/src/main/kotlin/com/gmvpn/engine/SingBoxRenderer.kt`
- Target schema: sing-box 1.14.9

Probe executes the pinned Android binding:

- Artifact: `com.github.singbox-android:libbox:1.14.9`
- Upstream: https://github.com/singbox-android/libbox
- Runtime API: `CommandServer` / `StartOrReloadService`

The Probe runner now executes proxy traffic through sing-box. libXray remains only as a temporary share-link parsing/conversion bridge; it is not started as a proxy core and its download RPC is not used. The Android runtime is SOCKS-only and intentionally does not create a TUN device. Cellular network binding remains owned by Probe's existing network controller.
