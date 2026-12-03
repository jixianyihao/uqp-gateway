---
name: plain-language-summaries
description: "User wants status reports in plain Chinese: say what changed and why it matters, without identifiers or jargon (「说人话」)"
metadata:
  node_type: memory
  type: feedback
  originSessionId: c948aa53-a5ba-48f7-9690-dfe2bbfdbf04
  modified: 2026-11-30T10:06:34.936Z
---

When reporting results to this user, write in plain Chinese. For each change, say what was wrong, what it now does, and why that matters. Keep error codes, config keys, class names, Lua and protocol details out of the summary unless the user asks; those belong in the docs.

**Why:** after a review summary full of names like DRAIN_TIMEOUT, SIGALRM, keep-alive and BACKEND_UNREACHABLE, the user replied 「说人话」 (2026-11-29).

**How to apply:**
- Lead with the effect on users or operators, for example 「发版时用户收不到重试提示」.
- Keep to one or two short lines per item.
- End with the one open decision in plain words.

This applies to the design docs too, not just to reports. On 2026-11-30 the user said 「说人话，租约是啥，git是什么？怎么还有git，你不清楚就及时和我确认，瞎编是不行的」 and then 「别搞一些莫名其妙的名词，中途我们过程性的描述都去掉」.
- Don't coin terms such as 租约 (now 占位), 计数单元 A, 闸门 or CP-1. Keep standard names such as Trino, Kafka and JWT, and define each needed term once in plain words.
- Don't write what was settled in discussion (「改取」「不需要谁配合」「原先」); state only the current design.
- Never fill a gap with an assumption, such as Git-managed config or who may edit something. Ask the user first, using AskUserQuestion with a recommended option.

Related: [[lean-design-docs]].
