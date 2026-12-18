# -*- coding: utf-8 -*-
"""从 models.dev 社区模型目录生成瘦身推理能力快照。

产出 src/main/resources/catalog/models-catalog.json（< 20KB，随版本捆绑），
供 ModelCatalogService 做推理强度档位识别（目录优先，正则兜底）。

用法：
    # 先拉取原始数据（需代理）：
    #   curl -s --max-time 120 -x http://127.0.0.1:7897 "https://models.dev/api.json" -o api.json
    python scripts/update_model_catalog.py api.json

规则：
  1. 仅收录第一方官方供应商（白名单），避免第三方网关条目污染能力数据；
  2. 模型名统一小写；剥离尾部 -8位日期 / -preview / -customtools / -latest 后按合并键归并
     （effort 档位取并集，budget 取 min 的最小值与 max 的最大值，context/output 取上限最大，
     输入模态取并集，tool_call true 优先，temperature false 优先——硬约束）；
  3. 只保留有判别价值的条目：明确非推理（reasoning=false 且支持文本输入），
     或 reasoning=true 且带 effort 档位 / 完整 budget 区间（min+max）；
     仅有 toggle 无档位 knob 的条目丢弃（服务端回落正则推导）；
  4. effort 档位与服务端五档取交集，按 low<medium<high<xhigh<max 排序。
  5. 输出字段（均缺省省略）：r=推理标记；e=档位集；b=[min,max] 预算区间；
     ctx/out=上下文与最大输出 token 上限；m=除文本外的输入模态（字母序）；
     tc=工具调用标注；t=温度标注（false=不接受温度参数）；rd=发布日期 YYYY-MM-DD（归并取最新）；
     pi/po=每百万 tokens 输入/输出价格（美元，跟随发布日期最新的变体）。
"""
import json
import re
import sys

# 第一方官方供应商白名单（models.dev 的 provider id）
WHITELIST = {
    "anthropic", "openai", "google", "google-vertex", "google-vertex-anthropic",
    "deepseek", "moonshotai", "moonshotai-cn", "kimi-code-plan-cn", "kimi-code-plan-global",
    "minimax", "minimax-cn", "minimax-cn-coding-plan", "minimax-coding-plan",
    "xai", "zai", "zai-coding-plan",
}

FIVE = ["low", "medium", "high", "xhigh", "max"]
FIVE_ORDER = {v: i for i, v in enumerate(FIVE)}

# 归并时剥离的尾部后缀：8 位日期、预览/定制工具/最新别名
SUFFIX = re.compile(r"(-\d{8}|-preview|-customtools|-latest)$")


def main(raw_path: str, out_path: str) -> None:
    with open(raw_path, encoding="utf-8") as f:
        data = json.load(f)

    merged = {}
    dropped_non_text = 0
    toggle_only = 0
    for pid, p in data.items():
        if pid not in WHITELIST:
            continue
        for mid, m in p.get("models", {}).items():
            reasoning = m.get("reasoning")
            modalities = m.get("modalities") or {}
            input_text = "text" in (modalities.get("input") or [])
            # 非文本输入（embedding/tts/image 等）一律丢弃；非推理但支持文本输入的保留
            if not ((reasoning is True) or (reasoning is False and input_text)):
                dropped_non_text += 1
                continue
            efforts, budget = set(), None
            for o in (m.get("reasoning_options") or []):
                t = o.get("type")
                if t == "effort":
                    efforts |= set(o.get("values") or [])
                elif t == "budget_tokens":
                    mn, mx = o.get("min"), o.get("max")
                    if mn is not None and mx is not None:
                        budget = [mn, mx] if budget is None else [min(budget[0], mn), max(budget[1], mx)]
            # 仅 toggle 无档位 knob：无判别价值，丢弃（服务端回落正则）
            if reasoning is True and not efforts and not budget:
                toggle_only += 1
                continue
            base = mid.lower()
            while SUFFIX.search(base):
                base = SUFFIX.sub("", base)
            # 新字段：token 上限 / 输入模态（除 text）/ 工具调用 / 温度标注
            limit = m.get("limit") or {}
            ctx = limit.get("context") if isinstance(limit.get("context"), (int, float)) else None
            max_out = limit.get("output") if isinstance(limit.get("output"), (int, float)) else None
            mods = {x for x in (modalities.get("input") or []) if x and x != "text"}
            # 官方是否给了模态数据：给了但只有 text（纯文本模型）与没给（数据缺失）是两回事——
            # 视觉门控只剥前者（m: []），后者保持未知不门控（null，字段省略）
            mods_known = isinstance(modalities.get("input"), list)
            tool_call = m.get("tool_call") if isinstance(m.get("tool_call"), bool) else None
            temp = m.get("temperature") if isinstance(m.get("temperature"), bool) else None
            rd = m.get("release_date") if isinstance(m.get("release_date"), str) else None
            cost = m.get("cost") or {}
            pi = cost.get("input") if isinstance(cost.get("input"), (int, float)) else None
            po = cost.get("output") if isinstance(cost.get("output"), (int, float)) else None
            e = merged.setdefault(base, {"r": False, "e": set(), "b": None,
                                         "ctx": 0, "out": 0, "m": set(), "mk": False, "tc": None, "t": None, "rd": None,
                                         "pi": None, "po": None})
            e["r"] = e["r"] or (reasoning is True)
            e["e"] |= (efforts & set(FIVE))
            if budget:
                e["b"] = [min(e["b"][0], budget[0]), max(e["b"][1], budget[1])] if e["b"] else budget
            if ctx:
                e["ctx"] = max(e["ctx"], ctx)
            if max_out:
                e["out"] = max(e["out"], max_out)
            e["m"] |= mods
            e["mk"] = e["mk"] or mods_known
            # true 优先：任一变体支持函数调用即视为支持
            if tool_call is not None:
                e["tc"] = (e["tc"] is True) or tool_call
            # false 优先：temperature=false 是硬约束，任一变体不接受即不接受
            if temp is not None:
                e["t"] = (e["t"] is not False) and temp
            # 发布日期取最新（ISO 日期字典序即时间序）；价格跟随发布日期最新的变体（缺失字段保留旧值）
            if rd and (e["rd"] is None or rd > e["rd"]):
                e["rd"] = rd
                if pi is not None:
                    e["pi"] = pi
                if po is not None:
                    e["po"] = po
            elif e["rd"] is None and pi is not None and e["pi"] is None:
                # 全部变体都无日期时的兜底：首个带价格的生效
                e["pi"] = pi
                if po is not None:
                    e["po"] = po

    models = {}
    for k, v in merged.items():
        entry = {"r": v["r"]}
        if v["e"]:
            entry["e"] = sorted(v["e"], key=FIVE_ORDER.get)
        if v["b"]:
            entry["b"] = v["b"]
        if v["ctx"]:
            entry["ctx"] = v["ctx"]
        if v["out"]:
            entry["out"] = v["out"]
        if v["m"]:
            entry["m"] = sorted(v["m"])
        elif v["mk"]:
            entry["m"] = []  # 官方标纯文本：与字段省略（未标模态）区分，视觉门控据此剥离
        if v["tc"] is not None:
            entry["tc"] = v["tc"]
        if v["t"] is not None:
            entry["t"] = v["t"]
        if v["rd"]:
            entry["rd"] = v["rd"]
        if v["pi"] is not None:
            entry["pi"] = v["pi"]
        if v["po"] is not None:
            entry["po"] = v["po"]
        models[k] = entry

    doc = {
        "generated": __import__("datetime").date.today().isoformat(),
        "source": "models.dev api.json",
        "models": models,
    }
    blob = json.dumps(doc, separators=(",", ":"), ensure_ascii=False)
    with open(out_path, "w", encoding="utf-8", newline="\n") as f:
        f.write(blob)
    print(f"entries={len(models)} dropped_non_text={dropped_non_text} toggle_only={toggle_only} bytes={len(blob.encode('utf-8'))} -> {out_path}")


if __name__ == "__main__":
    if len(sys.argv) < 3:
        print("usage: python update_model_catalog.py <models.dev api.json> <output path>")
        sys.exit(2)
    main(sys.argv[1], sys.argv[2])
