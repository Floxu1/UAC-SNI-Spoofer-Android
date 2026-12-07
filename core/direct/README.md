# UAC Direct Core

Copyright (c) 2026 **Floxu1 (behroozuac)** for the original UAC-authored
contributions to this core and its Direct-specific Android integration.
Original project: [UAC SNI Spoofer Android](https://github.com/Floxu1/UAC-SNI-Spoofer-Android).

The [NOTICE](NOTICE.md) specifies additional terms under AGPL-3.0 sections
7(b) and 7(c): preserve reasonable attribution, accurately identify the origin,
and mark modified versions. These terms apply only to UAC-authored contributions.
Upstream code, including the Aether transport primitives, retains its authors'
rights, licenses, and notices; see [third-party notices](../../THIRD_PARTY_NOTICES.md).

The Android Engine 4 transport builds as `libDirect.so`. Its JNI bridge is in
`android/jni.cpp`. The transport keeps Engine 4's existing identities and
scan history under `files/direct-wireguard/`.

`src/route.rs` owns the HTTP/2 carrier selection, WireGuard session,
range scan, latency ranking, data verification, and local SOCKS entry point.
The build links shared Rust transport primitives from `../aether` into
`libDirect.so`. The separate JNI bridge links to `libDirect.so` at runtime.

From the repository root:

```powershell
./core/build-android.ps1 -Abi arm64-v8a -Core Direct
```

```sh
./core/build-android.sh -Abi arm64-v8a -Core Direct
```

Use the same commands with `armeabi-v7a` and `x86_64` for the other supported
Android ABIs. Gradle packages the Rust library with the JNI bridge.

The core is licensed under [AGPL-3.0-only](LICENSE), with the scoped additional
terms in [NOTICE.md](NOTICE.md). The standard license text is unchanged. See the
[third-party notices](../../THIRD_PARTY_NOTICES.md) for the source attribution.

## License compatibility

The native Direct crate and its shared Aether dependency already declared
`AGPL-3.0-only` before these notices were added. Their license identifiers and
standard license texts are unchanged. The Section 7 terms in [NOTICE.md](NOTICE.md)
apply only to original UAC-authored contributions, including Direct additions
in shared integration files; they do not relicense upstream code.

The patterniha preset sources credited in the [third-party notices](../../THIRD_PARTY_NOTICES.md)
publish GPLv3 license texts. Any incorporated GPLv3 material retains that license.
[AGPL-3.0 section 13](https://spdx.org/licenses/AGPL-3.0-only.html) permits the
combination of AGPLv3 and GPLv3 material while preserving each part's license;
it does not convert GPLv3 portions into exclusively AGPL-licensed code. The mixed
preset integration therefore records both licenses in its SPDX expression.
Existing Aether notices, its trademark policy, and all other third-party notices
and license texts remain applicable and are preserved.
