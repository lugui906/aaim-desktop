#!/usr/bin/env python3
"""Audit an AI agent session transcript for context cost.

Answers three questions:
  1. What do I pay on every turn no matter what (fixed overhead)?
  2. How much of the context is dead weight (duplicated blobs, oversized tool output)?
  3. How much am I paying for replays of history (prefix re-sent each turn)?

Reads Claude Code style .jsonl transcripts, a plain .json array of messages,
or an object with a "messages" array. Prints a markdown report.

Usage:
  python3 audit_context.py <file-or-dir> [more...] [--json] [--out report.md]
"""
import json
import os
import re
import sys
from collections import Counter

CJK = re.compile(r"[\u3400-\u4dbf\u4e00-\u9fff\u3040-\u30ff\uac00-\ud7af]")

# chars-per-token for non-CJK text. BPE tokenizers average ~3.6-4.2 for prose
# and closer to 2.5-3 for code. 3.6 is a deliberate middle estimate.
ASCII_PER_TOKEN = 3.6
# CJK characters are roughly 1 token each on most current tokenizers.
CJK_PER_TOKEN = 1.0


def est_tokens(text: str) -> int:
    """Estimate tokens for a string. Heuristic, not a tokenizer."""
    if not text:
        return 0
    cjk = len(CJK.findall(text))
    other = len(text) - cjk
    return int(cjk / CJK_PER_TOKEN + other / ASCII_PER_TOKEN)


def _text_of(content) -> str:
    """Flatten an Anthropic-style content value into plain text."""
    if content is None:
        return ""
    if isinstance(content, str):
        return content
    if isinstance(content, list):
        parts = []
        for b in content:
            if isinstance(b, str):
                parts.append(b)
            elif isinstance(b, dict):
                t = b.get("type")
                if t == "text":
                    parts.append(b.get("text", "") or "")
                elif t == "tool_result":
                    parts.append(_text_of(b.get("content")))
                elif t == "tool_use":
                    parts.append(json.dumps(b.get("input", {}), ensure_ascii=False))
                elif t == "thinking":
                    parts.append(b.get("thinking", "") or "")
                else:
                    parts.append(json.dumps(b, ensure_ascii=False))
        return "\n".join(p for p in parts if p)
    if isinstance(content, dict):
        return _text_of(content.get("content") or content.get("text") or "")
    return str(content)


def _records(path):
    """Yield raw records from a transcript file."""
    ext = os.path.splitext(path)[1].lower()
    if ext == ".jsonl":
        with open(path, encoding="utf-8", errors="replace") as f:
            for line in f:
                line = line.strip()
                if not line:
                    continue
                try:
                    yield json.loads(line)
                except json.JSONDecodeError:
                    continue
        return
    with open(path, encoding="utf-8", errors="replace") as f:
        data = json.load(f)
    if isinstance(data, list):
        for item in data:
            if isinstance(item, dict) and "messages" in item:
                yield item  # conversation object
            else:
                yield item
    elif isinstance(data, dict):
        if "messages" in data:
            yield data
        else:
            for v in data.values():
                if isinstance(v, dict) and "messages" in v:
                    yield v


def normalize(path):
    """Return (sessions, system_text, tools_json_text).

    Each session is a separate conversation: history replay must never be
    accumulated across conversation boundaries.
    """
    sessions = []
    msgs = []
    system_text = ""
    tools_text = ""

    def begin():
        nonlocal msgs
        if msgs:
            sessions.append(msgs)
        msgs = []

    def take(obj):
        nonlocal system_text, tools_text
        if not isinstance(obj, dict):
            return
        if isinstance(obj.get("tools"), list) and obj["tools"]:
            if not tools_text:
                tools_text = json.dumps(obj["tools"], ensure_ascii=False)
        m = obj.get("message") if isinstance(obj.get("message"), dict) else obj
        role = m.get("role") or obj.get("role") or obj.get("type") or "unknown"
        if role in ("system",) or obj.get("type") == "system":
            txt = _text_of(m.get("content", obj.get("content")))
            if txt and len(txt) > len(system_text):
                system_text = txt
            return
        if role in ("summary", "meta", "file-history-snapshot"):
            return
        content = m.get("content", obj.get("content"))
        txt = _text_of(content)
        if not txt:
            return
        is_tool = bool(
            isinstance(content, list)
            and any(isinstance(b, dict) and b.get("type") == "tool_result" for b in content)
        )
        msgs.append({"role": role, "text": txt, "tokens": est_tokens(txt), "tool": is_tool})

    for rec in _records(path):
        if isinstance(rec, dict) and "messages" in rec and not isinstance(rec.get("message"), dict):
            begin()
            for sub in rec["messages"]:
                take(sub)
        else:
            take(rec)
    if msgs:
        sessions.append(msgs)
    return sessions, system_text, tools_text


def audit(path):
    sessions, system_text, tools_text = normalize(path)
    fixed = est_tokens(system_text) + est_tokens(tools_text)
    msgs = [m for s in sessions for m in s]
    total = sum(m["tokens"] for m in msgs) + fixed * max(1, len(sessions))

    # Replay cost: every turn re-sends the whole prefix, so within one
    # conversation the cost grows quadratically. Summed per session.
    replay = 0
    worst = 0
    for s in sessions:
        prefix = fixed
        cost = 0
        for m in s:
            prefix += m["tokens"]
            cost += prefix
        worst = max(worst, cost)
        replay += cost

    by_role = Counter()
    for m in msgs:
        by_role[m["role"]] += m["tokens"]

    big = sorted(msgs, key=lambda m: -m["tokens"])[:10]

    # Duplicate detection: identical normalized text appearing more than once.
    seen = Counter()
    for m in msgs:
        key = re.sub(r"\s+", " ", m["text"])[:4000]
        if len(key) > 200:
            seen[key] += 1
    dup_tokens = sum(m["tokens"] for m in msgs
                     if len(re.sub(r"\s+", " ", m["text"])[:4000]) > 200
                     and seen[re.sub(r"\s+", " ", m["text"])[:4000]] > 1)

    tool_msgs = [m for m in msgs if m["tool"] or m["role"] == "tool"]
    tool_tokens = sum(m["tokens"] for m in tool_msgs)

    return {
        "file": path,
        "messages": len(msgs),
        "total_tokens": total,
        "fixed_tokens": fixed,
        "system_tokens": est_tokens(system_text),
        "tools_tokens": est_tokens(tools_text),
        "history_tokens": total - fixed,
        "replay_tokens": replay,
        "worst_session_replay": worst,
        "sessions": len(sessions),
        "by_role": dict(by_role),
        "largest": [(m["role"], m["tokens"], m["text"][:120].replace("\n", " ")) for m in big],
        "duplicate_tokens": dup_tokens,
        "tool_result_tokens": tool_tokens,
        "tool_results": len(tool_msgs),
    }


FIXES = [
    # (condition, priority, text)
    ("fixed", 1, "Fixed overhead is {fixed:,} tokens per turn. Move rarely used tool "
                 "schemas and long instructions behind on-demand loading (one index line each)."),
    ("replay", 1, "History replay costs {replay:,} tokens across this session vs {history:,} "
                  "of unique history. Compress or trim earlier turns instead of resending them."),
    ("dup", 2, "{dup:,} tokens are duplicated text. Reference a file path or a stable ID "
               "instead of pasting the same blob twice."),
    ("tool", 2, "{tool:,} tokens ({pct:.0%} of history) is tool output. Truncate command output "
                "at the source (head/tail, --quiet, JSON field selection) rather than in the prompt."),
    ("big", 3, "Single messages over 4k tokens: {n}. Split or summarize them before they enter history."),
]


def report(r):
    out = []
    out.append(f"# Context cost: {os.path.basename(r['file'])}")
    out.append("")
    out.append("| Metric | Tokens |")
    out.append("|---|---|")
    out.append(f"| Messages | {r['messages']} |")
    out.append(f"| Total in transcript | {r['total_tokens']:,} |")
    out.append(f"| Fixed per turn (system + tool schemas) | {r['fixed_tokens']:,} |")
    out.append(f"| History | {r['history_tokens']:,} |")
    out.append(f"| Cumulative replay (what you actually pay) | {r['replay_tokens']:,} |")
    out.append(f"| Duplicated text | {r['duplicate_tokens']:,} |")
    out.append(f"| Tool output | {r['tool_result_tokens']:,} |")
    out.append("")
    roles = ", ".join(f"{k} {v:,}" for k, v in sorted(r["by_role"].items(), key=lambda kv: -kv[1]))
    out.append(f"By role: {roles}")
    out.append("")
    out.append("## Largest messages")
    out.append("")
    out.append("| # | Role | Tokens | Start of message |")
    out.append("|---|---|---|---|")
    for i, (role, tok, head) in enumerate(r["largest"], 1):
        if tok < 200:
            break
        out.append(f"| {i} | {role} | {tok:,} | {head.replace('|', '/')} |")
    out.append("")
    out.append("## Fixes, in priority order")
    out.append("")
    pct = (r["tool_result_tokens"] / r["history_tokens"]) if r["history_tokens"] else 0
    big_n = sum(1 for _, tok, _ in r["largest"] if tok > 4000)
    notes = {
        "fixed": r["fixed_tokens"],
        "replay": r["replay_tokens"],
        "dup": r["duplicate_tokens"],
        "tool": r["tool_result_tokens"],
        "pct": pct,
        "history": r["history_tokens"],
        "n": big_n,
    }
    lines = []
    for key, prio, text in FIXES:
        v = big_n if key == "big" else notes[key]
        if key in ("fixed", "replay", "dup", "tool") and v <= 0:
            continue
        if key == "big" and v == 0:
            continue
        if key == "tool" and pct < 0.2:
            continue
        lines.append((prio, "- " + text.format(**notes)))
    lines.sort(key=lambda x: x[0])
    out.extend(t for _, t in lines)
    if not lines:
        out.append("- Nothing over threshold. The session is lean.")
    out.append("")
    out.append("Token counts are estimates (CJK 1 tok/char, other text 1 tok per 3.6 chars). "
               "Use them for ratios and priorities, not for billing reconciliation.")
    return "\n".join(out)


def main(argv):
    args = [a for a in argv[1:] if not a.startswith("--")]
    as_json = "--json" in argv
    out_path = None
    if "--out" in argv:
        i = argv.index("--out")
        if i + 1 < len(argv):
            out_path = argv[i + 1]
            args = [a for a in args if a != out_path]
    if not args:
        print(__doc__)
        return 2
    files = []
    for a in args:
        if os.path.isdir(a):
            for root, _, names in os.walk(a):
                for n in names:
                    if n.endswith((".jsonl", ".json")):
                        files.append(os.path.join(root, n))
        elif os.path.isfile(a):
            files.append(a)
    if not files:
        print("no transcript files found", file=sys.stderr)
        return 1
    results = []
    for f in files:
        try:
            results.append(audit(f))
        except Exception as e:  # keep going on a bad file
            print(f"skip {f}: {e}", file=sys.stderr)
    if not results:
        return 1
    if as_json:
        text = json.dumps(results, ensure_ascii=False, indent=2)
    else:
        text = "\n\n---\n\n".join(report(r) for r in results)
    if out_path:
        with open(out_path, "w", encoding="utf-8") as f:
            f.write(text + "\n")
        print(f"wrote {out_path}")
    else:
        print(text)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
