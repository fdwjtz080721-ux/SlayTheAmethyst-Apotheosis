#!/usr/bin/env python3
"""Host-side structural validation for the Android Apotheosis full-search APK."""
from __future__ import annotations

import io
import json
import struct
import sys
import zipfile
from pathlib import Path

WHEEL_NAME = "self_sts_engine-1.3.0-cp311-abi3-linux_aarch64.whl"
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
            LINUX_PREFIX + "recipe_full.json",
            LINUX_PREFIX + "crates/sts-generated/src/cards.rs",
            LINUX_PREFIX + WHEEL_NAME,
            ASSET_PREFIX + "site-packages/sts_bridge/proot_wrapper.py",
            ASSET_PREFIX + "site-packages/sts_bridge/search_torch.py",
            ASSET_PREFIX + "site-packages/sts_bridge/agent.py",
            ASSET_PREFIX + "site-packages/sts_train/search.py",
            ASSET_PREFIX + "models/pi3c10/agent.json",
            ASSET_PREFIX + "models/pi3c10/agent.npz",
            ASSET_PREFIX + "mods/CommunicationMod.jar",
            ASSET_PREFIX + "mods/SelfStsBridge.jar",
            ASSET_PREFIX + "mods/SelfStsLaunch.jar",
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

        recipe = json.loads(read_entry(apk, LINUX_PREFIX + "recipe_full.json"))
        generated_cards = read_entry(apk, LINUX_PREFIX + "crates/sts-generated/src/cards.rs")
        require(b"pub const" in generated_cards and b"CardDef" in generated_cards,
                "upstream generated card definitions are missing or incomplete")
        require(recipe.get("kinds") == "all,-MATCH_GAME", "full-search recipe decision kinds changed")
        require(recipe.get("combat_k") == 12, "full-search recipe combat_k changed")
        require(recipe.get("macro_k") == 32, "full-search recipe macro_k changed")
        require(recipe.get("combat_exit") == "w", "full-search recipe combat_exit changed")
        require(recipe.get("combat_charges") == "none", "full-search recipe combat_charges changed")
        require(bool(recipe.get("macro_staged")), "full-search staged macro search is missing")

        wrapper = read_entry(
            apk, ASSET_PREFIX + "site-packages/sts_bridge/proot_wrapper.py"
        ).decode("utf-8")
        compile(wrapper, "sts_bridge/proot_wrapper.py", "exec")
        search_source = read_entry(
            apk, ASSET_PREFIX + "site-packages/sts_bridge/search_torch.py"
        ).decode("utf-8")
        require("class TorchPlayer" in search_source, "original TorchPlayer implementation is missing")
        require("Lookahead" in search_source, "upstream Lookahead search integration is missing")
        require("self.la.exit_snap.observe" in search_source, "live combat-exit snapshot search patch is missing")
        agent_source = read_entry(
            apk, ASSET_PREFIX + "site-packages/sts_bridge/agent.py"
        ).decode("utf-8")
        require("SearchFailed" in agent_source, "full-search failure handling is missing")

        wheel_data = read_entry(apk, LINUX_PREFIX + WHEEL_NAME)
        with zipfile.ZipFile(io.BytesIO(wheel_data)) as wheel:
            wheel_names = set(wheel.namelist())
            require("sts_env/__init__.py" in wheel_names, "Linux engine wheel lacks sts_env")
            require(
                any(name.startswith("sts_env/") and name.endswith(".so") for name in wheel_names),
                "Linux engine wheel lacks its ARM64 native extension",
            )

        bridge_jar = zipfile.ZipFile(io.BytesIO(read_entry(
            apk, ASSET_PREFIX + "mods/SelfStsBridge.jar"
        )))
        with bridge_jar:
            bridge_names = set(bridge_jar.namelist())
            require("selfsts/bridge/Advisor.class" in bridge_names, "SelfStsBridge JAR lacks its advisor class")
            require("selfsts/bridge/PortalGatePatch.class" in bridge_names, "SelfStsBridge JAR lacks its game bridge patch")
            bridge_manifest = json.loads(bridge_jar.read("ModTheSpire.json"))
            require(bridge_manifest.get("modid") == "selfstsbridge", "SelfStsBridge mod ID is incorrect")
            require(bridge_manifest.get("version") == "0.20.0", "SelfStsBridge version is incorrect")
        comm_jar = zipfile.ZipFile(io.BytesIO(read_entry(
            apk, ASSET_PREFIX + "mods/CommunicationMod.jar"
        )))
        with comm_jar:
            require(
                "communicationmod/CommunicationMod.class" in comm_jar.namelist(),
                "CommunicationMod JAR is incomplete",
            )

        dex_names = [name for name in names if name.startswith("classes") and name.endswith(".dex")]
        require(bool(dex_names), "APK contains no DEX files")
        dex = b"".join(read_entry(apk, name) for name in dex_names)
        for marker in [
            b"ApotheosisLinuxRuntime",
            b"sts_bridge.proot_wrapper",
            b"recipe_full.json",
            b"search",
        ]:
            require(marker in dex, f"launcher DEX is missing integration marker {marker!r}")

    print(json.dumps({
        "result": "APOTHEOSIS_FULL_SEARCH_APK_VALIDATED",
        "apk": str(apk_path),
        "apk_bytes": apk_path.stat().st_size,
        "required_entries": len(required_entries),
        "arm64_native_libraries": 4,
        "search": "full",
        "recipe": "recipe_full.json",
        "engine_wheel": WHEEL_NAME,
    }, indent=2))


if __name__ == "__main__":
    main()
