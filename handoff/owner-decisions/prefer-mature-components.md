---
name: prefer-mature-components
description: "User wants mature, well-known Java libraries used instead of hand-rolled infrastructure (don't reinvent wheels)"
metadata:
  node_type: memory
  type: feedback
  originSessionId: dda11bfe-74b1-41cd-8c5e-02e99a40b4a9
  modified: 2026-12-02T04:29:34.452Z
---

On 2026-12-01 the user said 「java要尽可能选用成熟组件，有些没必要自己造轮子的就不要自己造轮子」: when implementing, pick mature components wherever one exists, and don't hand-roll infrastructure.

**Why:** they want a mature, maintainable project ([[uqp-design-constraints]]: 「最后交付给我一个成熟的工程」). Earlier work hand-rolled pieces that libraries cover:
- console: a web framework on JDK HttpServer, validation, schema migration in SchemaInitializer;
- gateway plugin: CIDR matcher, PEM loader, gson plus org.json next to Jackson;
- adapter: the Spark Connect client written on raw protos.

**How to apply:**
- Prefer, in order: the library already on the classpath (Airlift/Jackson/Guava in the gateway, Jdbi/HikariCP/Jackson in the console), then a widely used library. Examples: Flyway for schema, Jakarta Bean Validation (Hibernate Validator), seancfoley IPAddress or commons-net for CIDR, Airlift PemReader or Bouncy Castle for PEM, Javalin or Jetty/Jersey for HTTP, Caffeine for caches, the official Spark Connect JVM client when it runs on the JDK.
- Say which library you chose for each piece.
- Flag existing hand-rolled code for replacement instead of extending it.
