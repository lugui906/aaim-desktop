# Fixes — one per leak, in payoff order

## 1. Fixed overhead → progressive disclosure

Symptom: `Fixed per turn` is thousands of tokens.

Do this:

- Keep a one-line index of every tool and load the full schema only when the agent
  enters a task that needs it. (Claude Code skills, MCP tool lazy-loading, or a
  `useTool` meta-tool all do the same thing.)
- Cut tool descriptions to one sentence of *when to use*, and push the "how" into an
  error message or a reference file.
- Delete tools that overlap: `readFile` + `cat` + `head` + `tail` as four tools costs
  four schemas for one job.
- Move long standing instructions ("house style", "our deploy rules") into a skill or
  a file the agent reads on demand.

Do not: shorten instructions so much that the agent stops following them. Overhead
trading against correctness is a bad trade.

## 2. Replay → stop resending, or stop growing

Symptom: `Replay` is many multiples of `History`.

Options in order of information loss:

1. **Split the work.** Two 40-turn sessions cost far less than one 80-turn session
   because of the quadratic term. Pass a written handoff instead of the whole history.
2. **Truncate tool output at the source** (see 3). This shrinks every future replay,
   not just the current turn.
3. **Cache the prefix.** If the provider supports prompt caching, keep the system
   prompt and early turns byte-stable so the prefix cache hits. Changing the system
   prompt every turn (timestamps, random ids, injected state) destroys the cache and
   multiplies the bill. This is the most commonly missed fix.
4. **Summarise** (compaction) only after 1–3. It costs information.

## 3. Tool output → truncate at the source

Symptom: `Tool output` over 20% of history.

- `head -50` / `tail -50` instead of dumping a log.
- `--quiet`, `--no-progress`, `-q` where available.
- `jq '.items[] | {id,name}'` instead of the whole API response.
- `rg -l` (file names) before `rg` (all matching lines).
- For test runs: `pytest -q --tb=short`, `cargo test -q`, `gradle --quiet`.
- Keep the *command* and a 10-line excerpt in context, not the full output; the agent
  can re-run a narrower command if it needs more.

## 4. Duplicates and single monsters

- Second and later copies become `see path/to/file` or `same as message 12`.
- A 10k-token paste becomes a file on disk plus a 20-line excerpt.
- Long documents belong in `references/`, read on demand, not in the prompt.

## 5. Compaction, last

Only when a session must continue and cannot be split. Keep: decisions, file paths,
open questions, failed approaches. Drop: raw tool output, restated instructions,
resolved exploration.

## Anti-patterns seen in real audits

- A timestamp or session id in the system prompt → prompt cache never hits.
- "Current working directory: /home/x" recomputed and injected every turn.
- Whole `git diff` pasted after every edit instead of only the changed hunk.
- The agent re-reading the same 300-line file in every turn because it does not trust
  its own note from turn 3 — a fix is "write the fact to a notes file once".
