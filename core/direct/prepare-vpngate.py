# UAC Direct Core
# Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
# SPDX-License-Identifier: AGPL-3.0-only
# Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
# Third-party rights and attributions are preserved.

"""Install the pinned OpenVPN for Android executable used by the Direct exit."""
import hashlib
from pathlib import Path
import sys
import urllib.request
import zipfile

root = Path(__file__).resolve().parents[2]
version = "0.7.69"
archive = Path(sys.argv[1]) if len(sys.argv) > 1 else root / "build/gate-deps/openvpn-android.apk"
if not archive.exists():
    archive.parent.mkdir(parents=True, exist_ok=True)
    urllib.request.urlretrieve(f"https://github.com/schwabe/ics-openvpn/releases/download/v{version}/ics-openvpn-{version}.apk", archive)
if hashlib.sha256(archive.read_bytes()).hexdigest() != "883b90c4640c94ed3fc1fb6e078341d85276fb66cecb277cb8cd4c3ba4426efb":
    raise SystemExit("Unexpected OpenVPN for Android release digest")
with zipfile.ZipFile(archive) as apk:
    for abi in ("arm64-v8a", "armeabi-v7a", "x86_64"):
        for name in ("libovpnexec.so", "libopenvpn.so"):
            dest = root / "app/src/main/jniLibs" / abi / name
            dest.write_bytes(apk.read(f"lib/{abi}/{name}"))
