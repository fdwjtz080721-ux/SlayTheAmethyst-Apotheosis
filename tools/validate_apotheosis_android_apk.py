#!/usr/bin/env python3
"""Host-side structural validation for the Android Apotheosis Greedy-only APK."""
from __future__ import annotations

import hashlib
import io
import json
import struct
import sys
import zipfile
from pathlib import Path

WHEEL_NAME = "self_sts_engine-1.4.0-cp311-abi3-linux_aarch64.whl"
ASSET_PREFIX = "assets/apotheosis-python/"
LINUX_PREFIX = "assets/apotheosis-linux/"


def require(condition: bool, message: str) -> None:
    if not condition:
        raise SystemExit("APK validation failed: " + message)


def read_entry(apk: zipfile.ZipFile, name: str) -> bytes:
    try:
        return apk.read(name)
    except KeyError as error:
        raise SystemExit(f"APK validation failed: missing {name}") from error


def check_elf(apk: zipfile.ZipFile, name: str) -> None:
    data = read_entry(apk, name)
    require(len(data) >= 20 and data[:4] == b"\x7fELF", f"{name} is not an ELF binary")
    require(data[5] == 1, f"{name} is not little-endian ELF")
    machine = struct.unpack_from("<H", data, 18)[0]
    require(machine == 183, f"{name} is not AArch64 (e_machine={machine})")


def main() -> None:
    if len(sys.argv) != 2:
        raise SystemExit("usage: validate_apotheosis_android_apk.py app-debug.apk")
    apk_path = Path(sys.argv[1])
    require(apk_path.is_file(), f"APK does not exist: {apk_path}")

    with zipfile.ZipFile(apk_path) as apk:
        names = set(apk.namelist())
        required_entries = [
            "lib/arm64-v8a/libpr-cli.so",
            "lib/arm64-v8a/libproot.so",
            "lib/arm64-v8a/libproot-loader.so",
            "lib/arm64-v8a/libapotheosis_python_exec.so",
            "assets/third-party-licenses/PRoot-LICENSE.txt",
            LINUX_PREFIX + "crates/sts-generated/src/cards.rs",
            LINUX_PREFIX + WHEEL_NAME,
            ASSET_PREFIX + "site-packages/sts_bridge/proot_wrapper.py",
            ASSET_PREFIX + "site-packages/sts_bridge/agent.py",
            ASSET_PREFIX + "site-packages/sts_bridge/net.py",
            ASSET_PREFIX + "site-packages/sts_bridge/search_torch.py",
            ASSET_PREFIX + "site-packages/sts_env/__init__.py",
            ASSET_PREFIX + "models/pi3c10/agent.json",
            ASSET_PREFIX + "models/pi3c10/agent.npz",
            ASSET_PREFIX + "models/pi3c10/parity.npz",
            ASSET_PREFIX + "mods/CommunicationMod.jar",
            ASSET_PREFIX + "mods/SelfStsBridge.jar",
            ASSET_PREFIX + "mods/SelfStsLaunch.jar",
            ASSET_PREFIX + "profile/profile.json",
            ASSET_PREFIX + "profile/profile.sha256",
            ASSET_PREFIX + "profile/jar.sha256",
            ASSET_PREFIX + "native-libraries.json",
        ]
        for name in required_entries:
            require(name in names, f"missing required APK entry {name}")

        for name in [
            "lib/arm64-v8a/libpr-cli.so",
            "lib/arm64-v8a/libproot.so",
            "lib/arm64-v8a/libproot-loader.so",
            "lib/arm64-v8a/libapotheosis_python_exec.so",
        ]:
            check_elf(apk, name)

        model = json.loads(read_entry(apk, ASSET_PREFIX + "models/pi3c10/agent.json"))
        require(model.get("format") == "sts-numpy-agent", "Greedy model export format is incorrect")
        require(model.get("format_version") == 1, "Greedy model export version is unsupported")
        require(model.get("model", {}).get("kind") == "transformer", "pi3c10 model architecture is missing")
        require(model.get("model", {}).get("actions") == 256, "pi3c10 action layout is unexpected")
        require(model.get("schema", {}).get("version") == [2, 0], "pi3c10 observation schema is unexpected")

        for model_name in ["agent.npz", "parity.npz"]:
            data = read_entry(apk, ASSET_PREFIX + "models/pi3c10/" + model_name)
            with zipfile.ZipFile(io.BytesIO(data)) as archive:
                entries = [name for name in archive.namelist() if name.endswith(".npy")]
                require(bool(entries), f"{model_name} contains no NumPy arrays")
                bad = archive.testzip()
                require(bad is None, f"{model_name} contains a corrupt array: {bad}")

        profile = read_entry(apk, ASSET_PREFIX + "profile/profile.json")
        expected_profile_hash = read_entry(apk, ASSET_PREFIX + "profile/profile.sha256").decode("ascii").split()[0]
        actual_profile_hash = hashlib.sha256(profile).hexdigest()
        require(actual_profile_hash == expected_profile_hash,
                f"pinned profile SHA-256 mismatch: {actual_profile_hash}")
        profile_json = json.loads(profile)
        require(profile_json.get("display_config") == ["1280", "720", "60", "false", "false", "true"],
                "pinned profile display configuration changed")
        game_hash = read_entry(apk, ASSET_PREFIX + "profile/jar.sha256").decode("ascii").split()[0]
        require(len(game_hash) == 64 and all(ch in "0123456789abcdef" for ch in game_hash),
                "pinned game JAR SHA-256 is malformed")

        generated_cards = read_entry(apk, LINUX_PREFIX + "crates/sts-generated/src/cards.rs")
        require(b"pub const" in generated_cards and b"CardDef" in generated_cards,
                "upstream generated card definitions are missing or incomplete")

        wrapper = read_entry(apk, ASSET_PREFIX + "site-packages/sts_bridge/proot_wrapper.py").decode("utf-8")
        compile(wrapper, "sts_bridge/proot_wrapper.py", "exec")
        agent_source = read_entry(apk, ASSET_PREFIX + "site-packages/sts_bridge/agent.py").decode("utf-8")
        compile(agent_source, "sts_bridge/agent.py", "exec")
        require("Net.load" in agent_source and "net.greedy" in agent_source,
                "agent does not use the upstream NumPy Greedy policy")
        net_source = read_entry(apk, ASSET_PREFIX + "site-packages/sts_bridge/net.py").decode("utf-8")
        compile(net_source, "sts_bridge/net.py", "exec")
        require("class Net" in net_source and "def greedy(" in net_source,
                "upstream NumPy Greedy inference implementation is missing")

        wheel_data = read_entry(apk, LINUX_PREFIX + WHEEL_NAME)
        with zipfile.ZipFile(io.BytesIO(wheel_data)) as wheel:
            wheel_names = set(wheel.namelist())
            require("sts_env/__init__.py" in wheel_names, "Linux engine wheel lacks sts_env")
            require(any(name.startswith("sts_env/") and name.endswith(".so") for name in wheel_names),
                    "Linux engine wheel lacks its ARM64 native extension")

        bridge_data = read_entry(apk, ASSET_PREFIX + "mods/SelfStsBridge.jar")
        with zipfile.ZipFile(io.BytesIO(bridge_data)) as bridge:
            bridge_names = set(bridge.namelist())
            require("selfsts/bridge/Advisor.class" in bridge_names, "SelfStsBridge JAR lacks its advisor class")
            require("selfsts/bridge/PortalGatePatch.class" in bridge_names, "SelfStsBridge JAR lacks its game bridge patch")
            manifest = json.loads(bridge.read("ModTheSpire.json"))
            require(manifest.get("modid") == "selfstsbridge", "SelfStsBridge mod ID is incorrect")
            require(manifest.get("version") == "0.20.0", "SelfStsBridge version is incorrect")

        comm_data = read_entry(apk, ASSET_PREFIX + "mods/CommunicationMod.jar")
        with zipfile.ZipFile(io.BytesIO(comm_data)) as comm:
            require("communicationmod/CommunicationMod.class" in comm.namelist(),
                    "CommunicationMod JAR is incomplete")

        # The policy-only APK must not carry the optional PyTorch search checkpoints.
        forbidden = [name for name in names if name.startswith(ASSET_PREFIX) and
                     (name.endswith(".pt") or "/models/torch/" in name)]
        require(not forbidden, f"full-search checkpoints unexpectedly packaged: {forbidden[:8]}")

        dex_names = [name for name in names if name.startswith("classes") and name.endswith(".dex")]
        require(bool(dex_names), "APK contains no DEX files")
        dex = b"".join(read_entry(apk, name) for name in dex_names)
        for marker in [
            b"ApotheosisIntegrationManager",
            b"ApotheosisLinuxRuntime",
            b"sts_bridge.proot_wrapper",
            b"search",
            b"off",
        ]:
            require(marker in dex, f"launcher DEX is missing Greedy integration marker {marker!r}")

        native_manifest = json.loads(read_entry(apk, ASSET_PREFIX + "native-libraries.json"))
        native_required = [
            "lib/python3.14/lib-dynload/_socket.cpython-314-aarch64-linux-android.so",
            "site-packages/sts_env/_native.abi3.so",
        ]
        for relative in native_required:
            require(relative in native_manifest, f"native extension missing from manifest: {relative}")
        for relative, staged_name in native_manifest.items():
            require("lib/arm64-v8a/" + staged_name in names,
                    f"staged native extension missing from APK: {relative} -> {staged_name}")

    print(json.dumps({
        "result": "APOTHEOSIS_GREEDY_APK_VALIDATED",
        "apk": str(apk_path),
        "apk_bytes": apk_path.stat().st_size,
        "required_entries": len(required_entries),
        "arm64_native_libraries": 4,
        "policy": "pi3c10 NumPy Greedy",
        "search": "off",
        "profile": "pinned O7",
        "engine_wheel": WHEEL_NAME,
    }, indent=2))


if __name__ == "__main__":
    main()
