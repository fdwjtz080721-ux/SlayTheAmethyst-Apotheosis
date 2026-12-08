#!/usr/bin/env python3
"""Stage Android Python extension modules in the APK's signed nativeLibraryDir.

Android 10+ does not permit executable mappings from writable app files. Python
must therefore import extension modules through symlinks to .so files extracted
from the APK's jniLibs directory, not copies under filesDir.
"""
from __future__ import annotations

import hashlib
import json
import shutil
import sys
from pathlib import Path

asset_root = Path(sys.argv[1]).resolve()
jni_libs = Path(sys.argv[2]).resolve()
jni_libs.mkdir(parents=True, exist_ok=True)

mapping: dict[str, str] = {}
for source in sorted(asset_root.rglob("*")):
    if not source.is_file():
        continue
    name = source.name
    if ".so" not in name:
        continue
    relative = source.relative_to(asset_root).as_posix()

    if relative.startswith("site-packages/numpy.libs/"):
        # These are DT_NEEDED dependencies, not Python extension modules.
        # Preserve their SONAME filenames in nativeLibraryDir.
        staged_name = name
    elif relative.startswith("lib/python3.14/lib-dynload/") or relative.startswith("site-packages/"):
        # The Android packager extracts lib*.so from jniLibs. Give each
        # extension a unique lib-prefixed filename and map its import path.
        digest = hashlib.sha256(relative.encode("utf-8")).hexdigest()[:20]
        staged_name = f"libpy_{digest}.so"
    else:
        continue

    destination = jni_libs / staged_name
    shutil.copy2(source, destination)
    mapping[relative] = staged_name
    source.unlink()

required = [
    "lib/python3.14/lib-dynload/_socket.cpython-314-aarch64-linux-android.so",
    "site-packages/sts_env/_native.abi3.so",
]
for relative in required:
    if relative not in mapping:
        raise SystemExit(f"required Android extension was not staged: {relative}")

manifest = asset_root / "native-libraries.json"
manifest.write_text(json.dumps(mapping, ensure_ascii=False, sort_keys=True, indent=2) + "\n", encoding="utf-8")
print(f"Staged {len(mapping)} Android Python native modules into {jni_libs}")
print(f"Wrote {manifest}")
