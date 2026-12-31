---
title: Cut Over
description: Estate dependency planning, preparation order, rehearsal sign-off, one-window offline and online cut-over choreography, and the Go/Rollback decision tree.
---

# Cut Over

Cutting over moves production traffic from a 9.x estate to V10 cleanly in a single write stop—9.x and V10 never write the same data concurrently and share no mixed-version protocol. This page owns the end-to-end choreography: mapping your estate graph, preparing modules in dependency order, rehearsing to sign-off, running the offline or online switch, and executing a safe rollback. For `migrate-data` command mechanics, see [Migrate the Data](./data).

## The recommended path

**Default to offline, moving the whole estate in one window.** Preparation proceeds one service at a time, while go-live happens together because 9.x and V10 share no topics, no api jars, and no HTTP contracts:

1. **Map the estate and its API dependency graph** (cycles included) before touching code ([Find the estate](#find-the-estate)).
2. **Prepare from leaves up:** shared libraries → API types → domains and contracts → servers and configuration ([Prepare in dependency order](#prepare-in-dependency-order)).
3. **Update front ends** once service contracts stabilize, releasing them inside the same window ([Front ends](#front-ends)).
4. **Rehearse the full estate** on copies of production data ([What the rehearsal must leave](#what-the-rehearsal-must-leave)).
5. **Cut over in one window:** stop 9.x, import and verify, start V10 on standby and activate, release front ends, open traffic. Decide Go vs Rollback *before* traffic opens ([One window](#one-window)).

Use [Online](#online) only for services whose full import exceeds the stop window, and [A service with no links](#a-service-with-no-links) for isolated services.

## Find the estate

List every service tied to yours by events, commands, calls, or api jars—including cycles—before writing code. Every downstream step follows from this graph.

### Why it moves together

No runtime bridge connects 9.x and V10:

- **No shared topics:** V10 reads only V10 published streams and command topics (never 9.x `.event`, `.state`, or `.command` topics), and there is no 9.x-format sink for 9.x consumers.
- **New HTTP contracts:** V10 serves V10 routes, headers, and RFC 9457 error bodies only ([HTTP and TypeScript Clients](./http-and-clients)).
- **Non-mixable api jars:** A module cannot place both 9.x and V10 api jars on its classpath—transitive api dependencies pull connected services into the same estate.

*(Calls to custom hand-written HTTP routes whose V10 version stays unchanged do not couple two services.)*

### Draw the graph {#draw-the-graph}

Create one node per 9.x service and shared library, and add edges from builds, code, config, and live Kafka brokers:

1. **API modules.** Inspect both server and api classpaths (`com.example` = your group; same-build modules appear as `project :<name>-api`):

   ```bash
   ./gradlew -q :order-server:dependencies --configuration runtimeClasspath | grep -o -E 'com\.example:[a-z0-9-]+-api:[^ ]+' | sort -u
   ```

   ```bash
   ./gradlew -q :order-api:dependencies --configuration runtimeClasspath | grep -o -E 'com\.example:[a-z0-9-]+-api:[^ ]+' | sort -u
   ```

   Mutual dependencies between api modules—direct or transitive—form a cycle.

2. **Events.** Find every `@EventProcessor`, `@StatelessSaga`, and `@ProjectionProcessor` whose `@OnEvent` / `@OnStateEvent` consumes another service's event or state class.
3. **Commands and reads.** Find cross-service `CommandGateway` / saga commands, `wow-apiclient` (`@CoApi`) interfaces, snapshot query clients, and CoCache readers.
4. **Configuration.** Check gateway routes, base URLs, and service ids (`lb://payment-service`) against step 3.
5. **Live Kafka brokers.** List all 9.x consumer groups and their topics:

   ```bash
   kafka-consumer-groups --bootstrap-server kafka-9x:9092 --describe --all-groups
   ```

   Groups owned by your services confirm event edges; external groups must move to V10 published streams in the same window.
6. **Shared libraries.** Identify non-api shared libraries (ids, values, interfaces) to prepare first. Any api module exposing a third-party library's types (such as a security model) pins consumers to that major version—either migrate it with the estate or stop exposing it.

Capture the estate as a dependency table:

| Service | Consumes events of | Sends commands / calls | Its api depends on |
| --- | --- | --- | --- |
| order | payment | inventory | payment api |
| payment | order | order | order api |
| inventory | order | — | — |

Here `order` and `payment` form a cycle and `inventory` consumes `order`: all three—plus their front ends, gateways, and external Kafka consumers—cut over in one estate. Inside a single service, rewrite in aggregate closures ([Migrate the Source](./source#the-build)).

## Prepare in dependency order

Prepare modules from graph leaves upward while 9.x stays live in production:

1. **Shared libraries** (plain libraries without the Wow plugin; domain event classes belong in their own context, not here).
2. **API types** in dependency order.
3. **Domains and contracts** (each api module publishes its contract from its domain).
4. **Servers and configuration** with peer clients.

Base services go first; cycles in one build compile together. For cross-repository cycles, bootstrap one side's api module without its contract using `./gradlew :<api>:publish -Pwow.contract.publish=false` under a pre-release version (such as `1.0.0-types` before `1.0.0`), build the peer against it, then publish the full release. Services refuse to merge Manifests or start against types-only artifacts.

### A service that reads its peers' streams {#a-service-that-reads-its-peers-streams}

A downstream service subscribing to a peer's published streams starts only when the peer's full V10 contract (`META-INF/wow/contract.json` from its V10 api jar) is on the classpath. Otherwise it fails fast before opening any store:

```text
The service's contracts do not hold together:
- subscription <context>.<processor>.<function> reads context <peer>, which no Manifest declares
```

Neither `-Pwow.contract.publish=false` nor `wow.peers.<context>.contract: manifest` (nor test fake peers) substitutes for a peer's stream contract—they cover synchronous calls only. Base services must publish full V10 api contracts before downstream services can boot locally.

## Front ends

Develop front ends once service contracts stabilize using Manifest-generated clients ([HTTP and TypeScript Clients](./http-and-clients)), and release them inside the cut-over window after services verify and before traffic opens. Old front ends cannot call V10 services:

| Breaking change | Reference |
| --- | --- |
| Per-command routes; tenant and owner from caller, never path | [Routes](./http-and-clients#routes) |
| `Wow-Wait`, `Wow-Request-Id`, `If-Match`, `Wow-Scope` replace `Command-*` | [Headers](./http-and-clients#headers) |
| RFC 9457 `application/problem+json` and renamed error codes | [Errors](./http-and-clients#errors) |
| Aggregate id in route (or body for `@AggregateId` commands), never header | [What changes without a type error](./http-and-clients#what-changes-without-a-type-error) |
| Single query route per aggregate with `kind` in body, returning full records | [Routes](./http-and-clients#routes), [Client code](./http-and-clients#client-code) |
| CoSec host requires fresh sign-in; app read from token | [Authenticate callers](../operate/security#authenticate-callers) |

## Inventory before any write

Before touching any target store, document:

- Environment, owner, databases, bounded contexts, and exact 9.x / V10 versions;
- All 9.x sources (MongoDB event store, `PrepareKey` collections, compensation DB) and V10 targets (log, snapshots, reservations, failure ledger);
- Stream/aggregate counts per type and 9.x snapshot coverage ratio;
- Every 9.x writer/reader and how each stops, every external Kafka event consumer and its V10 stream, and every external 9.x command-topic producer (`wow.<context>.<aggregate>.command`, audited via ACLs, client ids, and source: [Move the external command producers](#move-the-external-command-producers));
- Kafka brokers and topic prefixes: because 9.x state topics and V10 published streams both default to `wow.<context>.<aggregate>.state`, **set `wow.kafka.topics.prefix` on any broker shared with 9.x** (without it, V10 subscriptions stall on the first 9.x record, and a rollback exposes V10 records to 9.x);
- Tested backup and restore for every 9.x store;
- 9.x prerequisites: `(createTime, _id)` tail indexes on event collections, 9.x service time zone, and CosId segment state;
- Verified `migration-map.json`, V10 Manifests, and in-cluster `migrate-data` execution topology ([Run it next to the stores](./data#run-it-next-to-the-stores)).

Never begin writes with an unknown writer, unknown owner, or untested backup.

## What the rehearsal must leave

Run an end-to-end rehearsal on isolated targets using production-sized data copies and record six pieces of evidence:

1. `check` and `check --decode` passing on the production map (every 9.x event decodes under V10 models; `check --decode` fails until every unread field is read by a property, removed in `@Upgrade`, named in `@JsonIgnoreProperties` on its class, or mapped through a V10 domain event composed with `lifecycle`);
2. Interrupted `import` resumed without duplicates, plus a no-op second run;
3. `compare` output with every difference kind explained and signed off;
4. V10 services booted cleanly (isolated env with no inherited shared-infra vars, matching 9.x `TZ` if domain code uses local zone, all partitions acquired and held): verified command append at next version, state reads, queries, rebuilt projections, and imported parked entries;
5. Measured timings: offline full `import` + `compare` + `snapshot`, or online final pass;
6. Both rollback paths rehearsed, alongside the exact list of what cannot roll back.

### Rehearse the estate

After individual service rehearsals pass, rehearse the entire estate together on isolated targets and an isolated broker from point-in-time production copies:

1. Run the full cut-over window end to end with per-service `migrate-data` jobs in parallel, recording total stop duration and phase breakdown.
2. Confirm no saga or reactor fires on imported history (between activation and first request, only scheduled jobs and retried imported parked entries emit commands).
3. Exercise cross-service flows end to end (e.g. order paid → stock reserved) over Kafka and synchronous calls.
4. Rehearse both estate rollback paths and capture every service's `export --dry-run` verdict.

## The point of no easy return

Rolling back via `export` after V10 writes requires every V10-written stream to have a valid 9.x form. Audit your map and Manifests ahead of time and hand the list of window-closing writes to cut-over decision-makers:

- **Events written past `toRevision`:** e.g. a 9.x `OrderCreated` imported at revision `1` that V10 now writes at revision `2`—the very first new order closes the rollback window.
- **V10-only event or aggregate types** with no 9.x mapping, or a **V10 aggregate merged from multiple 9.x aggregates** (many-to-one aggregate mapping has no unique 9.x target).
- **Decimals exceeding BSON `Decimal128` precision** (>34 significant digits or exponent outside `[-6176, 6111]`), which V10 JSON / PostgreSQL stores losslessly while 9.x MongoDB `Decimal128` cannot.
- **`wow.schedule.ScheduleSet` / `ScheduleCancelled` in an aggregate's stream** (check Manifest `schedules`; `<context>.schedule` for `@OnSchedule` jobs stays in V10 and does not block `export`).
- **Unmapped deletions or restores** omitted by `draft-map` because 9.x never stored them (map `default_aggregate_deleted` and `default_aggregate_recovered` before import; `check` only warns).
- **A field named as a 9.x field the map renames, when nothing in the map gives a V10 field that name:** with `"fields": { "oldAmount": "amount" }`, a V10 event that has a field `oldAmount` of its own would overwrite the one `amount` goes back to. A name the same entry renames another 9.x field to still goes back (a swap, or a chain such as `a` to `b` and `b` to `c`), and so does an access attribute of the event mapped with `"tags": true`. On that event, a field that would go back as `tags` does not.
- **An access attribute 9.x's `tags` cannot give back as it is** (the event mapped with `"tags": true`): one the event lacks, holds in another type or too long, or a list with a value twice or a `null`. Nor can a payload of that event that is no JSON object go back.
- **An event whose 9.x revisions the map all gives other events:** an entry without `fromRevision` goes back at the latest revision the 9.x store holds of the event (`0.0.1` when it holds none) that no entry with that exact `fromRevision` maps. When none is left, the event has no way back.
- **A domain event without the lifecycle event its mapping composes with it** (`"lifecycle"`): 9.x would read the deletion, restore, or transfer V10 did not commit.
- **One id for instances of the same 9.x aggregate name in two tenants or contexts:** 9.x keeps one stream per aggregate name, id, and version, whatever the tenant or context, while V10 keeps them apart. This includes an id 9.x already holds in another tenant or context. Two aggregates of different 9.x names may share an id. Aggregates whose id is a user's or another fixed name are the ones to check.
- **A stream at an id the map excludes** (`excluded`), at any version: 9.x still holds the instance the import left out, sometimes without its first versions.

Either accept a one-way cut-over from the first such write, or defer those schema upgrades/types until after the rollback window closes. Also check every reserved key namespace: because V10 stores only key [digests](../guide/unique-keys#what-is-stored-of-a-key), verify which event or state field carries the raw key text—keys without recoverable text cannot be restored to 9.x on rollback.

## One window

All estate services share one write stop (offline services run full imports inside the window; online services run `import --final` inside the window after dual-run tailing, so the slowest service sets the stop duration):

1. **Stop every 9.x writer in the estate.** Close ingress (gateways, old front ends, schedules, external producers), drain every 9.x Kafka consumer group to zero `LAG` across repeated checks (since sagas trigger downstream events), stop all 9.x nodes and compensation services, and record the **stop instant**. *(V10 does not pick up unhandled 9.x consumer lag.)*
2. **Take and verify backups** of every 9.x store.
3. **Import, gate, and snapshot in parallel per V10 log store.** Run `check` + `import` (offline) or `import --final` (online), verify `compare` shows only signed-off differences and no unexplained unresolved key or execution, then run `snapshot`. If **any** service fails its gate, abort the estate and restart 9.x—no V10 service has written yet ([The offline switch](#the-offline-switch), step 4, explains what re-runs in the next window).
4. **Size published topic retention for imported history.** Each transport sink publishes history up to the recorded cut-over marked as imported so peer sagas/reactors skip it while peer projections build from it ([Published Streams](../guide/published-streams#history-imported-from-9x)).
5. **Start every V10 node on standby** (`wow.node.standby=true`)—including offline services—and probe reads and queries against imported data.
6. **Move external Kafka consumers** from 9.x topics to V10 published streams.
7. **Activate every node of every service** (`POST /wow/node/activate`). Where synchronous peer calls (`SagaContext.call`, `QueryApi` reads of a peer, `CommandClient` over `wow.peers`) have no cycle, activate callees before callers so standby nodes do not refuse synchronous calls (command-topic commands queue until activated).
8. **Let V10 catch up and verify.** Wait until [every subscription has finished](#let-every-subscription-finish), then check reads, queries, subscriptions, and parked entries. *(Any probe command counts as a V10 write.)*
9. **Go / Rollback decision point (before traffic opens).** Decide now: if V10 wrote nothing, restart 9.x directly; if V10 wrote (jobs, probes, or retried imported parked entries), roll back via `export` ([Roll back](#roll-back)). Once traffic opens, the first unexportable write closes the rollback window ([The point of no easy return](#the-point-of-no-easy-return)).
10. **Release front ends, open traffic, and start V10 external command producers.** Remove `wow.node.standby` from every service's configuration before scaling out or the next release ([Standby for a migration's cut-over](../operate/topology#standby-for-a-migrations-cut-over)). Keep all 9.x services stopped.
11. **Observe** every service and cross-service flow end to end.

### Who creates the topics {#who-creates-the-topics}

A context's topics are created by its own nodes or an operator—never by a consumer (`wow.kafka.ddl`, defaulting to `wow.ddl`):

- **`auto` *(default)*:** Each node creates its context's command, receipt, and published-stream topics on startup (including standby), without altering existing topics.
- **`validate`:** Nodes create nothing and fail startup if any owned topic is missing or its command topic's partition count differs from the log (`The topics of node … are not as it needs them (topic DDL validate)`). Create them beforehand (`kafka-topics --create`).
- **Readers never create peer topics.** A node waiting on missing peer topics starts and retries indefinitely, keeping `/actuator/health/readiness` (`topics` component) down after activation unless `wow.health.topics.required: false` (up as `standby` while on standby). Starting every node on standby in step 5 (`auto`) or pre-creating topics (`validate`) guarantees all topics exist before step 7. *(Unresolvable broker hostnames always exit the node immediately naming `wow.kafka.bootstrap-servers`.)*

## Online, when the import does not fit the window {#online}

Choose online only for services whose rehearsed full import exceeds your business stop window. It carries extra moving parts—continuous `tail`, standby nodes, dual-run + final `compare`/`snapshot`—and within an estate each service decides independently based on its own import time.

### Offline or online {#offline-or-online}

Decide from rehearsal timings against your allowed write stop. In our rehearsal (50,000 orders—half tagged—plus 12,500 views across 4 tenants, on one runner):

| Path | Total write stop (9.x stopped → V10 serving) | Phase breakdown |
| --- | --- | --- |
| Offline | 136.7 s | Full import 43.1 s, compare 25.1 s, snapshots 44.1 s, start both services 18.0 s |
| Online | 102.8 s | Final pass 19.7 s, compare 27.8 s, snapshots 47.1 s, activate both services 1.8 s |

*(Measured before `snapshot` added access-attribute stamping and before initial `import` added its pre-read pass; measure both in your rehearsal.)* Offline scales with total history; online scales with changes since the last dual-run pass. If full history fits your stop window, stay offline.

### The online switch {#the-online-switch}

While 9.x serves, run `import` → `tail` → dual-run `compare` + `snapshot` with V10 nodes on `wow.node.standby=true` (serving reads/queries, rejecting commands with `503 wow.node.standby`, creating tables/topics, zero V10 commits). Sign off every difference kind during the dual run, then execute the window:

1. **Announce window, drain and stop 9.x writers** (same as offline).
2. **Take and verify final backups.**
3. **Run final pass:** stop `tail` to release its lease, run `import --final` (falls back to `import --restart` if `tail` was interrupted), then run delta `compare` and delta `snapshot` ([Migrate the Data](./data#_5-compare), [Write the snapshots](./data#_6-write-the-snapshots)).
4. **Gate:** verify final `compare` shows only signed-off differences (if not, restart 9.x—standby V10 committed nothing).
5. **Probe standby nodes** against production target.
6. **Move external Kafka consumers.**
7. **Activate every V10 node:** `POST /wow/node/activate` on internal port (`Wow-Service: <service>`, `{"by": "<operator>", "reason": "<why>"}`; verify via `GET /wow/node/standby`). Activation ends the write stop.
8. **Switch traffic and V10 external command producers.** Remove `wow.node.standby` from the configuration before scaling out or the next release ([Standby for a migration's cut-over](../operate/topology#standby-for-a-migrations-cut-over)). Keep 9.x stopped.
9. **Observe** all agreed health, error, lag, and business signals.

## Move the external command producers

External Kafka producers writing to 9.x command topics (`wow.<context>.<aggregate>.command`) move with their service in the same window—V10 reads no 9.x command record. **Prefer migrating producers off Kafka onto the HTTP command route** ([Routes](./http-and-clients#routes)) or `WowClient` for non-Wow JVM apps ([Calling Other Services](../guide/calling-services#outside-a-wow-host)) so authentication and admission apply automatically.

For producers that must stay on Kafka, update five things:

- **Topic:** One topic per context (`wow.<context>.commands`, prefixed by `wow.kafka.topics.prefix`), matching the log's exact partition count (enabled via `wow.kafka.command-intake.enabled: true` or per-aggregate topic routing: [Kafka](../operate/kafka#durable-command-intake)).
- **Record envelope:** Kind `command` envelope `{format, kind, id, type, payload, transport}` ([Commands on a topic](../reference/protocols#commands-on-a-topic)). 9.x records fail decoding and park the keyed aggregate (or pass over if unkeyed).
- **Key and partition:** Aggregate reference as text, routed with Wow's log partitioner—not Kafka's default partitioner—so the record lands on the owning node.
- **No admission check:** Intake trusts the record's operator, tenant, and scope (running validation only); lock down topic write ACLs ([Restrict the command topics](../operate/security#restrict-the-command-topics)).
- **Access policies:** For policy-governed aggregates, populate `caller` (subject + claims); omit `causation` unless the producer is a saga, or send over HTTP instead.

Treat external producers as traffic: stop them in step 1 with 9.x ingress, keep them stopped through import and probes, and start their V10 build only when traffic switches (never earlier against a V10 node, or they become V10's first write).

## Roll back

Use this decision tree during any cut-over incident—never confuse the two rollback paths:

```mermaid
flowchart TD
    Q1["Has any V10 service committed a write?"]
    Q1 -->|No: stopped at gate or still on standby| R1["Fast rollback: stop V10, switch traffic back, restart 9.x"]
    Q1 -->|Yes: probes, jobs, parked retries, or live traffic| Q2["Stop V10 ingress, drain all subscriptions, stop V10, run export --dry-run"]
    Q2 --> Q3["Do ALL estate contexts allow export?"]
    Q3 -->|Yes: VERDICT allows export| R2["Export rollback: run export per service, reconcile keys & compensation, start 9.x"]
    Q3 -->|No: REFUSED / CONFLICT / window closed| R3["Window closed: stay on V10 and fix forward"]
```

| Situation | Path | Required manual reconciliation |
| --- | --- | --- |
| **No V10 writes yet** (gate failed, still on standby, or switched back before first commit) | Stop V10, switch traffic back, restart 9.x on untouched stores | None |
| **V10 has written & `export --dry-run` allows every context** | Stop V10 writes, drain subscriptions, run `export`, restart 9.x *(rehearsal exported & checked 16,914 order + 16,815 view commands in 52.9 s)* | Reconcile reserved keys, compensation entries, 9.x projections, external producers (below) |
| **Any context reports `REFUSED`, `CONFLICT`, or window closed** | Cannot roll back cleanly via `export`—redeploying 9.x alone loses V10 writes | Stay on V10 and fix forward |

**Reconciling non-stream state after `export`** (only event streams export back; let `wow.reservation` finish before stopping V10's last node, and settle what it parked, so that every key a commit took is confirmed):

1. **List changed key digests** from `key_changes` on commits after cut-over (take digests + namespaces only; do not infer owner order from log entries).
2. **Check current holder** by `key_digest` in `wow_reservation__…`. The row's `reservation` is a JSON text whose `conf` names the aggregate holding the key now by `tenantId` and `id`; no row means nobody holds it. When a row has `holds` and no `conf`, do not assume the key is free (for example, after an operator skipped a parked entry on `wow.reservation` after re-reserving): check each hold's `id` against the exported log's `key_changes` (`hold` and `reserved`)—a hold whose commit named it and whose aggregate did not release the key in a later commit still holds the key. Only when no hold stands is the key free.
3. **Recover raw key text** from exported events or aggregate state (normalized as decide does, e.g. `"Contoso"` → `"contoso"`), or from 9.x keys for released ones, and verify its [digest](../guide/unique-keys#what-is-stored-of-a-key). Any held key whose text exists nowhere is lost to rollback.
4. **Update 9.x `prepare_<name>`:** prepare held keys for the V10 holder (replacing prior owners) and remove released keys before 9.x accepts writes.
5. **Settle 9.x compensation:** Before starting 9.x compensation, settle imported saga/processor executions no longer parked in V10, while keeping projection executions so 9.x re-runs them.
6. **Restore external producers** to their 9.x builds/topics (keep 9.x builds until cut-over is final). 9.x snapshots refresh on next write or regeneration.

**Re-cutting over after an `export` rollback:** Re-importing advances the cut-over past both exported streams and new 9.x writes; service sagas/reactors resume from their prior checkpoints and skip re-imported 9.x activity while projections rebuild. Always [let every subscription finish](#let-every-subscription-finish) before stopping V10 for rollback so unpublished window streams are not later skipped as imported.

### Let every subscription finish {#let-every-subscription-finish}

A single `wow.subscription.backlog == 0` sample is insufficient. After stopping ingress, verify **all three** on every node:

- **Every topic is joined:** Health `topics` lists every subscribed topic with none still joining (unjoined topics emit no backlog metric).
- **No subscription is `failing`, `unread`, `unreadPartitions`, or `paused`** in health `subscriptions` (unread sources or partitions freeze backlog gauges at their last value, often zero).
- **`wow.subscription.backlog` stays `0` across several consecutive checks** (nodes sample heads every 10 s independently; new topic partitions take 30–60 s by default to join).

### Roll back the estate

An estate rolls back **as a whole or not at all**:

- **No V10 service wrote:** stop every V10 service, restore traffic, restart every 9.x service.
- **Any V10 service wrote:** stop ingress to the whole estate, drain until [every subscription of every service has finished](#let-every-subscription-finish), stop all V10 nodes, and run `export --dry-run` on every log store. The estate's rollback window closes at its earliest service's [point of no easy return](#the-point-of-no-easy-return). If all verdicts pass, `export` every service, reconcile keys/compensation/9.x projection read models (9.x does not republish exported streams), and restart all 9.x services.

## A service with no links

A standalone 9.x service with no peer events, commands, HTTP calls, or shared api jars cuts over alone using [The offline switch](#the-offline-switch) below (or [Online](#online) if full import exceeds its stop window).

### The offline switch

1. **Announce window, stop 9.x writes and external producers**, drain every 9.x consumer group to zero `LAG` repeatedly, stop all 9.x nodes and compensation, and confirm zero active writers. *(Unhandled 9.x consumer backlog is not picked up by V10 and not visible in `compare`.)*
2. **Take and verify 9.x backups.**
3. **Run `check`, then `import`.**
4. **Gate (`compare`):** Confirm only signed-off differences and zero unexplained unresolved keys/executions. Otherwise restart 9.x untouched. *(In the next window, re-running `import` over the same checkpoint brings in new streams only—not keys/executions; services with keys or executions plan `import --restart`, or `tail --once` + `import --final` if the commit-time index exists.)*
5. **Write snapshots:** run `snapshot`.
6. **Start V10** and probe a write on a migrated aggregate, state read, query, subscription, and parked entries.
7. **Move external consumers** to V10 published streams.
8. **Switch traffic and V10 external command producers** ([Move the external command producers](#move-the-external-command-producers)), then scale out. Keep 9.x stopped, not deleted.
9. **Observe** errors, latency, waits, subscription lag, parked aggregates, and consumers.

## Delete the 9.x keys {#delete-the-9-x-keys}

Because `migrate-data` records raw 9.x `PrepareKey` texts (which may hold emails or usernames) to converge with live 9.x, purge them once cut-over is final and no further `import` will run:

- **File checkpoints:** delete the checkpoint file, `<checkpoint>.reservations.jsonl`, and any `<checkpoint>.*.tmp` remnants;
- **Target checkpoints:** drop or clear `wow_migrate_checkpoint` and `wow_migrate_imported_key`;
- **Tool logs:** delete saved command outputs naming unplaced, released, or differing keys.

## Report

Record your final cut-over dossier: offline vs online rationale; estate graph, cycles, links, and stop instant; module preparation order; full inventory; rehearsal evidence (commands, exit codes, counts); signed-off difference kinds; window-closing types and decisions; actual window timings; and completed switch steps. Treat *data imported*, *V10 serving*, *consumers moved*, and *rollback rehearsed* as four distinct sign-offs—none implies the next.
