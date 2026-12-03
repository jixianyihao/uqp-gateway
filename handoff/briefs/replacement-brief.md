# Mature-component replacement (owner said 「开始替换」, 2026-12-02 03:10)

The plan is D:/code/bigdataprj/trino-gateway/handoff/briefs/mature-components-plan.md. It is binding: do each item exactly as written there.
- Keep interface paths, response formats, error codes, Chinese messages and config keys unchanged, unless the item says otherwise.

Owner decisions:
- The owner approved the plan by saying 「开始替换」.
- Item 5 is done: the self-built audit queues are removed, in line with the owner's rule that middleware needs no fault buffering (「中间件现成可用、不做故障缓冲」).
- The Spark Connect client stays as it is: official protocol classes plus gRPC.

Starting point:
- Everything is green on the local cluster: e2e 17/17.
- Current image tags are in uqp-platform/deploy/k8s-local/.generated/image-tags.json.
- HANDOFF: D:/code/bigdataprj/trino-gateway/handoff/HANDOFF.md (sections 2 and 7). Owner rules: handoff/owner-decisions/.

## Ownership (edit only your files)
- **STEP 0** (first, alone) owns:
  - uqp-platform/pom.xml;
  - the module poms of uqp-console, uqp-adapter, uqp-usage-meter and bd-cli, for adding or aligning dependencies only.
  It aligns Jackson, Jdbi and HikariCP to the gateway's versions, and declares every new library the plan uses in dependencyManagement and in the module poms that need it:
  - javalin 7.3.0, javalin-ssl and javalin-testtools;
  - flyway-core and flyway-mysql 13.13.0;
  - hibernate-validator 9.1.6.Final;
  - bcpkix-jdk18on 1.87;
  - ipaddress 5.6.2;
  - airlift units 1.13;
  - prometheus-metrics 1.10.0;
  - ayza 10.1.2;
  - trino-client 484, which the adapter needs.
  It runs one ONLINE build so the shared Maven cache gets them, then runs every platform module's tests.
- **CONSOLE** owns uqp-platform/uqp-console/src/** and test/**, except src/main/resources/ui/**, which must not change. It does items 1, 8 and 6, then 3, 7 and 9, then 4.
- **ADAPTER** owns uqp-platform/uqp-adapter/src/**. It does item 2 together with its part of item 9, then items 6 and 5.
- **GATEWAY** owns trino-gateway/uqp-gateway-plugin/** (including its pom, for item 12). It does items 12, 7, 6 and 5.
- **METER** owns uqp-platform/uqp-usage-meter/src/**. It does item 10, then its part of item 9.
- **CLI** owns uqp-platform/bd-cli/src/**. It does item 11, only if both preconditions hold: Java 11, and use as the JVM default trust. Otherwise it reports why it kept the current code.
- **DOCS** (at the end) owns the HLD and LLD. It updates them to match:
  - item 5 removes uqp.kafka.queue-size, uqp_audit_queue_size and uqp_audit_queued_bytes;
  - the console runs on Javalin with Flyway migrations, the uqp_schema_history table, and V1 plus a demo-seed folder;
  - the adapter's HTTP layer;
  - the meter's metrics library.
  Keep the docs lean and in plain Chinese, with no process wording.
- **INTEGRATION** (at the end) owns the cluster and verify-all-e2e.py. It may fix any file, one change at a time:
  - build every image that changed;
  - run deploy.ps1;
  - run the full `python verify-all-e2e.py --tenancy` until all 17 sections pass. The Spark sections are the owner's priority.

If a lane needs a pom change after STEP 0, it may edit only its own module's pom, and must say so.

## Rules
- Build and test in the Docker builder: image uqp-maven-builder:25, cache volume uqp-m2-cache, sources copied with tar (excluding target/ and .generated), -T 1, one build at a time within a lane. STEP 0 has already fetched the new libraries, so builds can run offline.
- After each item, the module's unit tests must all pass, and the item's listed protection tests are kept or adapted, with the new tests it asks for.
- Do not touch the cluster, except INTEGRATION. No git commits. Do not change console UI files.
- User-facing text is plain Chinese. Code comments are in English and short.
- Return:
  - per item: done / partly / kept-as-is, with a reason;
  - the libraries used;
  - the files;
  - the tests and build result;
  - the e2e sections to watch;
  - open items.
