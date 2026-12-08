#!/usr/bin/env python3
"""Localize the bundled Apotheosis bridge JARs without recompiling game-linked Java."""
from __future__ import annotations

import json
import struct
import sys
import zipfile
from pathlib import Path

SELF_STS_STRINGS = {
    "Autoplay": "AI托管",
    "You play": "手动操作",
    ": take over": "：接管",
    ": autoplay": "：交给AI",
    "   [ ]: delay ": "   [ ]：操作间隔 ",
    " s": " 秒",
    "Deck": "卡组",
    " more": " 更多",
    "Last rooms": "最近房间",
    ": hide": "：隐藏",
}

EXPECTED = {
    "selfsts/bridge/Advisor.class": {
        "Autoplay", "You play", ": take over", ": autoplay", "   [ ]: delay ", " s"
    },
    "selfsts/bridge/DeckPanel.class": {"Deck", " more"},
    "selfsts/bridge/LogPanel.class": {"Last rooms"},
    "selfsts/bridge/HudOverlay.class": {": hide"},
}


def patch_class(data: bytes) -> tuple[bytes, set[str]]:
    if data[:4] != b"\xca\xfe\xba\xbe":
        raise ValueError("not a Java class file")
    cp_count = struct.unpack_from(">H", data, 8)[0]
    pos = 10
    out = bytearray(data[:10])
    index = 1
    changed: set[str] = set()

    while index < cp_count:
        tag = data[pos]
        out.append(tag)
        pos += 1
        if tag == 1:  # CONSTANT_Utf8
            length = struct.unpack_from(">H", data, pos)[0]
            pos += 2
            raw = data[pos:pos + length]
            pos += length
            try:
                text = raw.decode("utf-8")
            except UnicodeDecodeError:
                text = None
            if text in SELF_STS_STRINGS:
                replacement = SELF_STS_STRINGS[text].encode("utf-8")
                if len(replacement) > 65535:
                    raise ValueError("localized constant exceeds JVM UTF-8 limit")
                out.extend(struct.pack(">H", len(replacement)))
                out.extend(replacement)
                changed.add(text)
            else:
                out.extend(struct.pack(">H", length))
                out.extend(raw)
        elif tag in (3, 4):
            out.extend(data[pos:pos + 4])
            pos += 4
        elif tag in (5, 6):
            out.extend(data[pos:pos + 8])
            pos += 8
            index += 1
        elif tag in (7, 8, 16, 19, 20):
            out.extend(data[pos:pos + 2])
            pos += 2
        elif tag in (9, 10, 11, 12, 17, 18):
            out.extend(data[pos:pos + 4])
            pos += 4
        elif tag == 15:
            out.extend(data[pos:pos + 3])
            pos += 3
        else:
            raise ValueError(f"unknown constant-pool tag {tag}")
        index += 1

    out.extend(data[pos:])
    return bytes(out), changed


def patch_jar(path: Path, *, bridge: bool) -> None:
    temporary = path.with_suffix(path.suffix + ".zh.tmp")
    seen: dict[str, set[str]] = {}
    manifest_found = False
    with zipfile.ZipFile(path, "r") as source, zipfile.ZipFile(temporary, "w") as target:
        for info in source.infolist():
            upper = info.filename.upper()
            if upper.startswith("META-INF/") and upper.endswith((".SF", ".RSA", ".DSA")):
                continue
            data = source.read(info.filename)
            if bridge and info.filename.endswith(".class"):
                data, changed = patch_class(data)
                if changed:
                    seen[info.filename] = changed
            if info.filename.endswith("ModTheSpire.json"):
                try:
                    metadata = json.loads(data.decode("utf-8"))
                except (UnicodeDecodeError, json.JSONDecodeError):
                    metadata = None
                if isinstance(metadata, dict):
                    if bridge and metadata.get("modid", "").lower() == "selfstsbridge":
                        metadata["name"] = "Apotheosis AI 桥接"
                        metadata["description"] = (
                            "为 Apotheosis AI 提供游戏状态同步与自动操作桥接；"
                            "支持 AI 托管、手动接管、最近房间记录和卡组面板。"
                        )
                        manifest_found = True
                    elif not bridge and metadata.get("modid", "").lower() == "communicationmod":
                        metadata["name"] = "游戏通信模块"
                        metadata["description"] = "为 Apotheosis AI 提供游戏状态与操作指令的标准输入输出通道。"
                        manifest_found = True
                    data = (json.dumps(metadata, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
            target.writestr(info, data, compress_type=info.compress_type)

    if bridge:
        for class_name, expected in EXPECTED.items():
            changed = seen.get(class_name, set())
            missing = expected - changed
            if missing:
                temporary.unlink(missing_ok=True)
                raise SystemExit(f"{path}: expected UI strings not found in {class_name}: {sorted(missing)}")
        if not manifest_found:
            temporary.unlink(missing_ok=True)
            raise SystemExit(f"{path}: SelfStsBridge ModTheSpire.json was not localized")
    elif not manifest_found:
        print(f"note: no CommunicationMod ModTheSpire.json found in {path}; its UI has no patched strings")

    temporary.replace(path)
    print(f"Localized {path}")


if len(sys.argv) != 3:
    raise SystemExit("usage: patch_apotheosis_zh.py SelfStsBridge.jar CommunicationMod.jar")

patch_jar(Path(sys.argv[1]), bridge=True)
patch_jar(Path(sys.argv[2]), bridge=False)
