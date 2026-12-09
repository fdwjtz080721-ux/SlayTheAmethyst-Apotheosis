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
        # The checked-in JAR can lag the pinned Java sources. Localize every
        # matching constant that is actually present, but do not abort the
        # entire Android build over optional/default labels (the Python agent
        # supplies the localized deck title in its payload).
        with zipfile.ZipFile(temporary, "r") as built:
            class_files = set(built.namelist())
        for class_name, expected in EXPECTED.items():
            if class_name not in class_files:
                temporary.unlink(missing_ok=True)
                raise SystemExit(f"{path}: required bridge class is missing: {class_name}")
            missing = expected - seen.get(class_name, set())
            if missing:
                print(f"note: optional UI constants absent from {class_name}: {sorted(missing)}")
        if not manifest_found:
            temporary.unlink(missing_ok=True)
            raise SystemExit(f"{path}: SelfStsBridge ModTheSpire.json was not localized")
    elif not manifest_found:
        print(f"note: no CommunicationMod ModTheSpire.json found in {path}; its UI has no patched strings")

    temporary.replace(path)
    print(f"Localized {path}")


PYTHON_REPLACEMENTS = {
    "advisor.py": [
        (r'"log_title": "Last rooms"', r'"log_title": "最近房间"'),
        (r'"deck_title": "Deck"', r'"deck_title": "卡组"'),
    ],
    "estimate.py": [
        (r'GOALS = {"heart": "the Heart", "act3": "through Act 3", "act1": "Act 1"}',
         r'GOALS = {"heart": "心脏", "act3": "通关第三幕", "act1": "第一幕"}'),
    ],
    "hud.py": [
        (r'MAP_SYMBOLS = {"M": "Monster", "E": "Elite", "R": "Rest", "$": "Shop", "?": "Unknown", "T": "Treasure"}',
         r'MAP_SYMBOLS = {"M": "怪物", "E": "精英", "R": "休息", "$": "商店", "?": "未知", "T": "宝箱"}'),
        (r'REWARDS = {"CARD": "Card reward", "EMERALD_KEY": "Emerald key", "SAPPHIRE_KEY": "Sapphire key"}',
         r'REWARDS = {"CARD": "卡牌奖励", "EMERALD_KEY": "绿宝石钥匙", "SAPPHIRE_KEY": "蓝宝石钥匙"}'),
        (r'return "Boss"', r'return "首领"'),
        (r'clean(node.get("symbol") or "Node")', r'clean(node.get("symbol") or "节点")'),
        (r'return f"{name} (col {x})"', r'return f"{name}（第{x + 1}列）"'),
        (r'''return f"{name} ({'left' if x < cx else 'right' if x > cx else 'ahead'})''',
         r'''return f"{name}（{'左侧' if x < cx else '右侧' if x > cx else '前方'}）'''),
        (r'''return f"{item.get('gold', '?')} gold''', r'''return f"{item.get('gold', '?')} 金币'''),
        (r'return "Remove a card"', r'return "移除一张卡牌"'),
        (r'return f"Shop item {slot}"', r'return f"商店物品 {slot}"'),
        (r'return "End turn"', r'return "结束回合"'),
        (r'_name(_at(cs.get("hand"), int(tok[1])), "Card")', r'_name(_at(cs.get("hand"), int(tok[1])), "卡牌")'),
        (r'_name(_at(ss.get("cards"), i), "Card")', r'_name(_at(ss.get("cards"), i), "卡牌")'),
        (r'_name(_at(gs.get("potions"), int(tok[1])), "potion")', r'_name(_at(gs.get("potions"), int(tok[1])), "药水")'),
        (r'_name(_at(gs.get("potions"), int(tok[1])), "Potion")', r'_name(_at(gs.get("potions"), int(tok[1])), "药水")'),
        (r'return "Discard " +', r'return "丢弃" +'),
        (r'return "Confirm" if kind in ("HAND_SELECT", "GRID_SELECT", "DECK_SELECT") else "Proceed"',
         r'return "确认" if kind in ("HAND_SELECT", "GRID_SELECT", "DECK_SELECT") else "继续"'),
        (r'{"HAND_SELECT": "Cancel", "GRID_SELECT": "Cancel", "DECK_SELECT": "Cancel", "SHOP": "Leave"}.get(kind, "Skip")',
         r'{"HAND_SELECT": "取消", "GRID_SELECT": "取消", "DECK_SELECT": "取消", "SHOP": "离开"}.get(kind, "跳过")'),
        (r'return "Flip a card"', r'return "翻开卡牌"'),
        (r'return ("Take " + _name(card)) if card else "Singing Bowl"',
         r'return ("选取 " + _name(card)) if card else "歌唱碗"'),
        (r'return _name(_at(ss.get("relics"), k), "Boss relic")',
         r'return _name(_at(ss.get("relics"), k), "首领遗物")'),
        (r'return "Open the shop"', r'return "进入商店"'),
        (r'or "Campfire").title()', r'or "篝火").title()'),
        (r'return "Open the chest"', r'return "打开宝箱"'),
        (r'f"Option {k}"', r'f"选项 {k}"'),
        (r'or "self-sts"', r'or "Apotheosis AI"'),
        (r'["Fight win ", "text"]', r'["战斗胜率 ", "text"]'),
        (r'f" (-{hp} HP if won)"', r'f"（胜利后损失 {hp} 点生命）"'),
        (r'head = "Act 1 win " if goal == "act1" else "Run win "',
         r'head = "第一幕胜率 " if goal == "act1" else "通关胜率 "'),
        (r'["Search ", "text"]', r'["搜索 ", "text"]'),
        (r'f": {t} per decision"', r'f"：每次决策耗时 {t}"'),
        (r'''f" ({search['failures']} fell back to the network)''',
         r'''f"（{search['failures']} 次回退到神经网络）'''),
        (r'["HUD off: ", "bad"]', r'["HUD 已关闭：", "bad"]'),
        (r'["Run over: ", "text"]', r'["本局结束：", "text"]'),
        (r'["FREE KILL: ", "bad"]', r'["免费击杀：", "bad"]'),
        (r'["Passed up a free kill: ", "bad"]', r'["错过免费击杀：", "bad"]'),
        (r'["Took a free kill: ", "good"]', r'["已执行免费击杀：", "good"]'),
        (r'who = took[3] if len(took) > 3 else "network"',
         r'who = took[3] if len(took) > 3 else "AI"'),
        (r'f" (the {who}: {took[1]})"', r'f"（{who}：{took[1]}）"'),
        (r'f"{mean * 1000:.0f} ms"', r'f"{mean * 1000:.0f} 毫秒"'),
        (r'f"{mean:.1f} s"', r'f"{mean:.1f} 秒"'),
    ],
    "summary.py": [
        (r'DUNGEONS = {1: "Exordium", 2: "The City", 3: "The Beyond", 4: "The Ending"}',
         r'DUNGEONS = {1: "序幕", 2: "城市", 3: "彼岸", 4: "终幕"}'),
        (r'"neow": ("Neow", "cyan")', r'"neow": ("涅奥", "cyan")'),
        (r'"event": ("Event", "cyan")', r'"event": ("事件", "cyan")'),
        (r'"rewards": ("Rewards", "")', r'"rewards": ("奖励", "")'),
        (r'"chest": ("Chest", "yellow")', r'"chest": ("宝箱", "yellow")'),
        (r'"campfire": ("Campfire", "green")', r'"campfire": ("篝火", "green")'),
        (r'"shop": ("Shop", "yellow")', r'"shop": ("商店", "yellow")'),
        (r'"boss_relic": ("Boss relic", "bold magenta")', r'"boss_relic": ("首领遗物", "bold magenta")'),
        (r'"map": ("Map", "dim")', r'"map": ("地图", "dim")'),
        (r'"true_victory": ("Victory", "bold green")', r'"true_victory": ("胜利", "bold green")'),
        (r'_FIGHTS = {"MonsterRoomBoss": ("Boss", "bold red"), "MonsterRoomElite": ("Elite", "bold yellow")}',
         r'_FIGHTS = {"MonsterRoomBoss": ("首领", "bold red"), "MonsterRoomElite": ("精英", "bold yellow")}'),
        (r'_listed("Upgraded:",', r'_listed("升级：",'),
        (r'_listed("Added:",', r'_listed("获得：",'),
        (r'_listed("Removed:",', r'_listed("移除：",'),
        (r'_listed("Relic:",', r'_listed("遗物：",'),
        (r'_listed("Lost relic:",', r'_listed("失去遗物：",'),
        (r'_listed("Potion:",', r'_listed("药水：",'),
        (r'_listed("Key:",', r'_listed("钥匙：",'),
        (r'_listed("Potions used:",', r'_listed("使用药水：",'),
        (r'_listed("Discarded:",', r'_listed("丢弃：",'),
        (r'_listed("Offered:",', r'_listed("可选奖励：",'),
        (r'("Singing Bowl: Max HP +2", "pick")', r'("歌唱碗：最大生命 +2", "pick")'),
        (r'("Key: ", "")', r'("钥匙：", "")'),
        (r'if room[0] == "Boss":', r'if room[0] == "首领":'),
        (r'room = ("Boss 2", room[1])', r'room = ("第二位首领", room[1])'),
        (r'room[0] in ("Boss", "Elite")', r'room[0] in ("首领", "精英")'),
        (r'''turns = f" ({p.turns} turn{'s' * (p.turns != 1)})''',
         r'''turns = f"（{p.turns} 回合）'''),
        (r'_listed("Potions consumed:",', r'_listed("消耗药水：",'),
        (r'("DIED", "bold red")', r'("阵亡", "bold red")'),
        (r'("The keys open the door", "bold cyan")', r'("钥匙打开了大门", "bold cyan")'),
        (r'room = ("Spire Heart", "bold cyan")', r'room = ("尖塔之心", "bold cyan")'),
        (r'room = ("Victory", "bold green")', r'room = ("胜利", "bold green")'),
        (r'''title: list[Span] = [(f"Act {act}", "bold"), (f": {DUNGEONS.get(act, '?')}", "bold")]''',
         r'''title: list[Span] = [(f"第 {act} 幕", "bold"), (f"：{DUNGEONS.get(act, '?')}", "bold")]'''),
        (r'''title.append((f" (boss: {gs['act_boss']})", ""))''',
         r'''title.append((f"（首领：{gs['act_boss']}）", ""))'''),
        (r'("The Heart: the run is won", "bold green")', r'("击败心脏：通关成功", "bold green")'),
        (r"""f"The door stays shut (keys: {', '.join(k.title() for k in held) or 'none'})""",
         r"""f"大门仍然关闭（钥匙：{', '.join(k.title() for k in held) or '无'}）"""),
        (r'("Heart killed: the run is won", "bold green")', r'("击败心脏：通关成功", "bold green")'),
        (r'("Skipped", "dim")', r'("已跳过", "dim")'),
        (r'("Opened", "")', r'("已打开", "")'),
        (r'choices = [f"{flips} cards flipped"]', r'choices = [f"翻开 {flips} 张卡牌"]'),
        (r'f"Spent {-d.gold} gold"', r'f"花费 {-d.gold} 金币"'),
        (r'_listed("Bought:",', r'_listed("购买：",'),
        (r'("Bought nothing", "dim")', r'("未购买物品", "dim")'),
        (r'("Chest not opened", "dim")', r'("宝箱未开启", "dim")'),
        (r'''f"Entered Act {p.end['act']} (heal)''', r'''f"进入第 {p.end['act']} 幕（恢复生命）'''),
        (r'heads = ["Floor", "Room", "HP"] + (["Win"] if wins else []) + ["Gold"] + ([extra] if extra else []) + ["What happened"]',
         r'heads = ["层数", "房间", "生命"] + (["胜率"] if wins else []) + ["金币"] + ([extra] if extra else []) + ["事件记录"]'),
    ],
    "recent.py": [
        (r'startswith("Offered:")', r'startswith("可选奖励：")'),
        (r'len("Offered:")', r'len("可选奖励：")'),
        (r'[["Skipped: ", "dim"]]', r'[["已跳过：", "dim"]]'),
        (r'text.partition("Upgraded: ")', r'text.partition("升级：")'),
        (r'if room == "Boss":', r'if room == "首领":'),
        (r'room = "Boss 2" if bosses[act] > 1 else room', r'room = "第二位首领" if bosses[act] > 1 else room'),
    ],
}


def patch_python_package(package: Path) -> None:
    for filename, replacements in PYTHON_REPLACEMENTS.items():
        source = package / filename
        if not source.is_file():
            raise SystemExit(f"Python localization target is missing: {source}")
        text = source.read_text(encoding="utf-8")
        for old_text, new_text in replacements:
            if old_text not in text:
                raise SystemExit(f"Python localization anchor not found in {source}: {old_text}")
            text = text.replace(old_text, new_text)
        compile(text, str(source), "exec")
        source.write_text(text, encoding="utf-8")
        print(f"Localized {source}")


if len(sys.argv) != 4:
    raise SystemExit("usage: patch_apotheosis_zh.py SelfStsBridge.jar CommunicationMod.jar sts_bridge_package")

patch_jar(Path(sys.argv[1]), bridge=True)
patch_jar(Path(sys.argv[2]), bridge=False)
patch_python_package(Path(sys.argv[3]))

# Keep this patcher syntax-checked before assembling the Android APK.
