---
name: context cost audit
description: Measures what an AI agent session actually costs in tokens — fixed per-turn overhead, duplicated blobs, oversized tool output, and the quadratic replay of history — then returns a prioritized fix list. Use when a session gets slow or expensive, before compacting, or when designing an agent's system prompt and tool set.
summary: Find out why your agent session is burning context, ranked by real token cost.
version: 1.0.0
tags: [agents, context-engineering, cost, tokens, prompt-caching, observability]
keywords: [context window, token cost, system prompt bloat, tool schema overhead, compaction, prompt caching, agent transcript]
use_cases:
  - Diagnose an expensive or slow agent session
  - Audit a system prompt and tool set before shipping an agent
  - Decide what to compact or truncate first
  - Prove a context refactor actually reduced tokens
docs_url: ""
---

# Context cost audit

Most "my agent is slow / expensive" problems are not model problems. They are one of
four measurable leaks. This skill measures them from the transcript instead of guessing,
then fixes them in order of payoff.

## The four leaks

1. **Fixed overhead.** System prompt + tool schemas are re-sent on *every* request.
   40 fat tool schemas can cost ~4k tokens before the user types anything.
2. **Replay.** Turn N re-sends turns 1..N-1. Cost grows quadratically with session
   length, so one long session can cost more than ten short ones doing the same work.
3. **Dead weight.** The same file, log, or document pasted more than once, and tool
   output kept in full when only three lines mattered.
4. **Single monsters.** One 15k-token paste sits in the prefix and is replayed forever.

## Step 1 — measure

Run the audit on the transcript. It accepts Claude Code `.jsonl`, a JSON array of
messages, or an object with a `messages` array, and a directory (recursively).

```bash
python3 scripts/audit_context.py ~/.claude/projects/<project>/*.jsonl
python3 scripts/audit_context.py transcript.json --out report.md
python3 scripts/audit_context.py transcript.json --json   # machine readable
```

Read the **Cumulative replay** row first. It is close to what the session really cost,
not the size of the file. Compare it to **History**: a 3x gap means the session is
paying mostly for repetition.

If no transcript exists (agent still being designed), audit the inputs instead: count
tokens of the system prompt and of the JSON schema of every tool, then multiply by
expected turns.

## Step 2 — classify with the rubric

Read `references/rubric.md`. It gives the thresholds and what each reading means.
Do not report raw numbers alone; every number must map to a verdict.

## Step 3 — fix in payoff order

Read `references/fixes.md` for the concrete change per leak. Priority is always:

1. fixed overhead (paid every turn, cheapest to remove, no quality loss)
2. replay (biggest absolute number on long sessions)
3. tool output truncation at the source
4. duplicates and single monsters
5. compaction (last resort — it loses information)

Never recommend "compress the history" as the first fix. Truncating tool output at the
source and moving tool schemas behind on-demand loading remove more tokens with zero
information loss.

## Step 4 — verify

Re-run the same command after the change and report before/after as a table:

| Metric | Before | After | Δ |
|---|---|---|---|
| Fixed per turn | | | |
| Replay | | | |
| Tool output | | | |

State clearly that token counts are **estimates** (CJK ≈ 1 token/char, other text
≈ 1 token per 3.6 chars) and are for ratios and prioritisation, not billing
reconciliation.

## Output format

Always end with:

```
## Verdict
<one sentence: which leak dominates>

## Fixes, in order
1. <change> — saves ~N tokens/turn or ~N per session
2. ...

## Not worth fixing
<anything measured but below threshold, with the reason>
```

## Rules

- Measure before advising. No numbers from intuition.
- One leak explained with evidence beats four described from memory.
- If `scripts/audit_context.py` cannot parse a format, say so and fall back to
  counting tokens of the system prompt and tool schemas by hand, then say it is
  a partial measurement.
- Do not invent token counts for providers whose tokenizer you have no data for;
  label every figure an estimate.
