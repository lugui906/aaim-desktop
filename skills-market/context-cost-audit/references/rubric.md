# Rubric — turning numbers into a verdict

Thresholds are per session. "Fixed" means per turn.

## Fixed overhead (system prompt + tool schemas)

| Reading | Verdict |
|---|---|
| < 1,000 | Lean. Leave it. |
| 1,000 – 3,000 | Normal for a coding agent with 15–30 tools. |
| 3,000 – 6,000 | Heavy. At least one group of tools is only used occasionally; move it behind on-demand loading. |
| > 6,000 | Critical. The agent pays this before every user message, including "hi". |

Rule of thumb: one tool schema costs 60–250 tokens. 40 tools with verbose descriptions
is a 4k-token tax on every turn.

## Replay ratio (cumulative replay ÷ history)

| Reading | Verdict |
|---|---|
| < 1.5x | Session is short. Nothing to do. |
| 1.5x – 3x | Normal. |
| 3x – 8x | Long session. Compaction or earlier truncation pays off. |
| > 8x | The session is mostly paying to re-read itself. Split the work into sessions, or compact. |

## Duplicated text

| Reading | Verdict |
|---|---|
| < 2% of history | Ignore. |
| 2% – 10% | Replace the second copy with a path or ID. |
| > 10% | The agent is re-reading the same blob repeatedly; the workflow, not the prompt, is wrong. |

## Tool output share

| Reading | Verdict |
|---|---|
| < 20% of history | Healthy. |
| 20% – 50% | Truncate at the source (head/tail, `--quiet`, JSON field selection). |
| > 50% | The agent is a log viewer. Fix the commands, not the model. |

## Single messages over 4k tokens

Every one is replayed for the rest of the session. Above 4k, ask: would a file path
plus a 20-line excerpt have been enough? Usually yes.

## Quality warning

Low token counts are not the goal. A session that is cheap because the agent lost the
thread is a worse outcome. Only count a fix as good if the task outcome stayed the same
or improved.
