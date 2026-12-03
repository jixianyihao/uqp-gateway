---
name: lean-design-docs
description: "User wants design docs streamlined and non-redundant (\"要精简下方案，不要过于冗余，我希望是一个良好设计\")"
metadata:
  node_type: memory
  type: feedback
  originSessionId: c948aa53-a5ba-48f7-9690-dfe2bbfdbf04
  modified: 2026-11-30T16:56:55.315Z
---

When writing or revising design documents (HLD/LLD), keep them lean: one source of truth per fact, no repeated explanations, cut mechanisms that aren't needed, and prefer the simpler infrastructure option when it is adequate.

**Why:** the user said "要精简下方案，不要过于冗余，我希望是一个良好设计" when asking for HLD v2.
**How to apply:** state each decision once and cross-reference it; when a review proposes extra infrastructure or hardening, check whether it is truly needed first. The HLD v2 was held to about 16.5K chars. Related: [[uqp-design-constraints]].

Also (2026-11-28, 「要大改么？留出可插拔的机制来就行了。」): when new requirements arrive, prefer the smallest edit plus a reserved extension point (an interface with today's behaviour as its default) over redesigning or fully specifying a future feature.

Also (2026-11-29, 「你动动脑子想想啊，不要蛮搞」 then 「架构师，要做到高屋建瓴，大道至简」): work top-down like an architect. Start from the one principle that governs a question (e.g. "backends trust only the gateway"), choose the simplest existing mechanism that satisfies it, and only then derive details. Think a change through end to end before touching the docs. Don't flip-flop with quick partial edits, and don't hang unrelated concerns on a mechanism (e.g. header rewriting on the auth hook). Present the reasoning in a few lines, not a wall of detail.

Also (2026-11-29, 「过程信息去掉」 during HLD review): design docs describe only the design itself. Leave out process information: version history or "changes since v1", verification status (「已核实/待核实」), rollout phases and go-live gates, migration or cutover steps, plans to contribute upstream, dev-environment notes, and drill/load-test to-dos. Scope that matters (main line vs. on-demand extension vs. later) goes into the goals as one line.

Also (2026-11-30, 「你为什么就想不到呢」, about SSO tokens expiring after 30 minutes): I kept pushing the problem onto clients (refresh, token files, exchanging for a platform token). The user's simpler answer was a gateway-side mapping: verify the token once, then the gateway decides how long it trusts that identity.
**Why:** I treated an external system's limit (IdP token expiry) as binding on our own layer, and I didn't generalize a mechanism I had already built (a Redis token→user record that I used only for paging). I also claimed 「trino-cli 不用改」 without first checking that the CLI reads the token only once.
**How to apply:**
- When an external constraint causes pain, first ask whether our layer must inherit it after the trust handoff, or can own the policy itself (gateway-side session or mapping).
- Do that before adding client work or new services.
- Reuse and generalize mechanisms already in the design.
- Verify how native clients actually behave before saying 「不用改」.

Also (2026-11-30, 「配额组？是指的资源组吧？没有这么多概念，就权限和资源两个」, then 「你再看看还有全文各说各说的名词么」): keep the number of concepts minimal and give each concept exactly one name across the whole document.
**Why:** I had coined 资源配额组 next to 额度/配额, and edits left synonyms (记录/事件, 吊销/作废, 续期/续占位, 配置库/网关配置库) and a word with shifting meaning (库 = catalog, schema or database) scattered through the HLD.
**How to apply:** use the simplest established word (资源组, not 资源配额组); after each batch of edits, sweep the whole document for synonyms and shifting meanings and fix them in one pass; define anything a reader needs once in the glossary.

Reinforced 2026-12-01 on tenancy (「恩，大道至简，不要过度抽象过度管理」): keep designs minimal in both concepts and management. Avoid extra layers, reservations, reconciliations or admin workflows unless the user asks for them, and keep logical limits separate from physical capacity.
