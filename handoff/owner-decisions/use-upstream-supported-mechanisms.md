---
name: use-upstream-supported-mechanisms
description: "Don't redesign what trino-gateway already supports; reuse its existing mechanism, preset in config, and keep unrelated concerns off it (user had to repeat this)"
metadata:
  node_type: memory
  type: feedback
  originSessionId: c948aa53-a5ba-48f7-9690-dfe2bbfdbf04
  modified: 2026-11-29T08:06:57.041Z
---

For any hop or feature trino-gateway already handles (gateway→Trino authentication, routing, health checks, query history), reuse the existing upstream mechanism and preset it in configuration. Don't design a parallel mechanism, and don't hang unrelated concerns on it.

**Why:** the user said 「再说一遍，从trino-gateway 到trino实例的认证我们不要重新设计，从它支持的里面取」 and then 「gateway 到trino的认证，不要和客户端扯上关系，要复用已有的trino-gateway机制，提前预设好就行」 (2026-11-29). I wrongly switched to pass-through, which ties backend auth to client tokens. I then flip-flopped, and the user said 「你动动脑子想想啊，不要蛮搞」.

**How to apply:**
- Before proposing anything, check upstream `docs/` and the source for the options, then pick the one that satisfies the governing principle ("backends trust only the gateway").
- For gateway→backend auth that option is the cert JWT bridge with a preset key pair. The identity comes from `MAPPED_USER_ATTRIBUTE`, and the binding stays unpatched.
- Header rewriting is not authentication. It lives in a module servlet Filter.
- Verify facts in the source before changing the docs, and change them once.

Related: [[uqp-design-constraints]], [[lean-design-docs]].

Also (2026-11-30, 「trino的gateway有自己策略，你不要管」): when upstream already has a policy for something it owns (here, how trino-gateway picks a Trino backend inside a group), leave it to upstream. Don't specify or tune it in our design. Solve only the problem that is ours: Spark adapters with per-instance caps, fixed by a gateway-side pool counter.

Also (2026-12-01, 「没说不改上游代码」): this preference does NOT mean upstream code may never change. Small, well-placed core extension points are acceptable. Separate the user's stated constraints from my own design choices, and never present my inference as their rule.
