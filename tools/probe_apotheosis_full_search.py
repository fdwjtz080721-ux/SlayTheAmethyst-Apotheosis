#!/usr/bin/env python3
from __future__ import annotations

import json
from pathlib import Path

from sts_bridge.net import model_files
from sts_bridge.search import COMBAT_KINDS, MACRO_KINDS
from sts_bridge.search_torch import from_job
from sts_bridge.shadow import Shadow, env_config


def main() -> None:
    root = Path(__file__).resolve().parents[1]
    model = root / "models" / "pi3c10"
    torch_dir = root / "models" / "torch"
    job = {
        "model": str(model),
        "ascension": 20,
        "stop": "none",
        "final_act": True,
        "search": "full",
        "search_ckpt": str(torch_dir / "pi3c10.pt"),
        "search_recipe": str(torch_dir / "recipe_full.json"),
        "search_device": "cpu",
        "search_seed": 0,
        "search_nets": {
            "combat_v_net": str(torch_dir / "vp_c10.pt"),
            "combat_w_net": str(torch_dir / "Wp3c10.pt"),
            "macro_w_net": str(torch_dir / "Wp3c10.pt"),
        },
    }
    (root / "full-search-probe-job.json").write_text(json.dumps(job, indent=2), encoding="utf-8")
    meta = json.loads(model_files(model)[0].read_text(encoding="utf-8"))
    cfg = env_config(20, meta.get("env_config"), "none", True, False)
    shadow = Shadow(1, 20, env_base=meta["env_config"], stop="none", final_act=True, free_kill=False)
    player = from_job(job, cfg)
    seen: dict[str, dict] = {}
    try:
        for decision_index in range(512):
            action = int(player(shadow))
            mask = shadow.mask()
            assert 0 <= action < len(mask) and bool(mask[action]), f"illegal action {action}"
            record = player.records[-1]
            if record.get("searched"):
                kind = record["kind"]
                result = {
                    "kind": kind,
                    "seconds": record["seconds"],
                    "searched": True,
                    "action": action,
                    "decision_index": decision_index,
                }
                if kind in MACRO_KINDS:
                    seen.setdefault("macro", result)
                elif kind in COMBAT_KINDS:
                    seen.setdefault("combat", result)
                if "macro" in seen and "combat" in seen:
                    break
            shadow.step(action)
            assert not shadow.done, f"shadow ended before both search paths were exercised: {seen}"
        assert "macro" in seen, f"no macro search decision reached: {player.records[-20:]}"
        assert "combat" in seen, f"no combat search decision reached: {player.records[-20:]}"
        print(json.dumps({
            "result": "FULL_SEARCH_MACRO_AND_COMBAT_OK",
            "device": str(player.device),
            "recipe": str(torch_dir / "recipe_full.json"),
            "decisions": len(player.records),
            "macro_search": seen["macro"],
            "combat_search": seen["combat"],
            "failures": player.failures,
        }, indent=2))
    finally:
        player.close()


if __name__ == "__main__":
    main()
