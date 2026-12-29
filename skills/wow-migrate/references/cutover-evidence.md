# Cut-over and rollback, 9.x to V10

The job: move traffic from a 9.x service to its V10 service with the history intact, and keep a way back that is real. 9.x and V10 never write the same data at once: there is no mixed-version protocol between them.

**Offline is the default**: stop 9.x writes, import everything, compare, write snapshots (stamping imported streams with access attributes), and start V10. Most 9.x systems fit a maintenance window; rehearsal timings decide. **Online is the option** when the import exceeds the acceptable write stop: 9.x keeps serving while `tail` follows it, V10 waits on standby, and the stop shrinks to a final pass. Record the choice. Each scope requires its own authorization: rehearsal writes, production reads, production data writes, traffic switch, and release.

## Inventory before any write

For every store and stream, recorded in the migration matrix:

- environment, owner, database or namespace, bounded context, and the 9.x and V10 versions;
- the 9.x store (MongoDB event store, `PrepareKey` collections, the compensation database) and the V10 target (PostgreSQL or MongoDB log, snapshots, reservations, failure ledger);
- streams, aggregates and size per aggregate type, and the share with a 9.x snapshot;
- every writer and reader of the 9.x data, how each is stopped, and every external consumer of the 9.x event bus with the V10 Kafka Sink it moves to;
- every external producer of commands on the 9.x command topics (`wow.<context>.<aggregate>.command`), found from the topics' ACLs, the brokers' producer client ids and the code that names them, with how it moves (*External command producers* below);
- the backup of each 9.x store and a restore that was tested;
- what the 9.x side provides: the `(createTime, _id)` index the tail reads each event stream collection by (created by the store's owner; `check` warns of each one missing), the 9.x services' time zone, and the CosId segments' state to carry over;
- the map (`migration-map.json`) and the V10 Manifests it was checked against.

Do not start a write with an unknown writer, an unknown owner or an untested backup.

## Evidence the rehearsal must leave

From an end-to-end rehearsal on an isolated target (`data.md`):

1. `check` passing on the production-shaped map, and `check --decode`: every 9.x event reads with the V10 models, and no `PROBLEM decode:` line is left, as it fails until each unread field is read by a property, removed in `@Upgrade`, named in `@JsonIgnoreProperties` on its class, or mapped through a V10 domain event composed with `lifecycle`. Current-revision unread fields keep snapshot tables rebuilding (and withhold `@Access` attributes on types declaring `@Access`), while `@Upgrade` leftovers are silently dropped on read.
2. An interrupted `import` resumed without duplicates, and a re-run that writes nothing.
3. `compare` with every kind of difference explained and signed off, and the share of instances compared.
4. The V10 services started on the target: a command on a migrated aggregate appends at the next version, reads and queries return the migrated state, projections rebuilt, parked entries listed.
   Started with a clean environment holding only the rehearsal's configuration (no shell-inherited variable, such as a `SPRING_*` one, pointing a service at shared infrastructure), their logs naming no address outside the target; in the 9.x services' time zone (`TZ`) when domain code uses the system's zone; and a first start on the migrated target with every partition acquired and kept.
5. Timings on production-sized data: the whole `import` (with `compare` and `snapshot`) for an offline cut-over, which sets the window and decides whether offline fits; or the final pass for an online one.
6. Both rollback paths below rehearsed, with the list of what cannot go back.

## Before the cut-over: the point of no easy return

Rolling back after V10 has written needs every stream V10 wrote to have a 9.x form. List, from the map and the V10 Manifests, each V10 event type that has none, and give the list to the user before the switch:

- **An event whose V10 revision moved past the map's `toRevision`**: the V10 class was upgraded (`@Upgrade`) beyond the shape 9.x stored, often at the migration itself (a 9.x `OrderCreated` imported as revision 1 that V10 writes as revision 2). Every stream V10 appends with the new revision has no way back to 9.x: a new order created in V10 blocks the rollback.
- **An event or aggregate V10 added** that no single 9.x aggregate uniquely maps to (many-to-one merged aggregates included), or **a decimal exceeding BSON `Decimal128` precision** (>34 significant digits or exponent outside `[-6176, 6111]`).
- **`wow.schedule.ScheduleSet` and `wow.schedule.ScheduleCancelled` in an aggregate's stream**: no Manifest lists Wow's own events; check each aggregate's Manifest `schedules` (`<context>.schedule` streams for `@OnSchedule` jobs stay in V10 and do not block `export`).
- **An unmapped deletion or restore** (when 9.x stored none so `draft-map` skipped it): map `default_aggregate_deleted` and `default_aggregate_recovered` before import (`check` only warns).

Once V10 writes any such type in production, `export` refuses: that first write is **the end of the rollback window**. Either accept a one-way cut-over from it or defer those types until the window closes; record the user's decision.

A reserved key closes no window, but V10 stores only its digest while 9.x prepares by text. For each namespace in `reservations` (and any V10 added), name the event or state field holding its text; otherwise rollback after V10 writes loses those keys and 9.x allows duplicate owners. Report gaps beside the list above.

## The offline switch (default)

1. **Stop 9.x writes and drain events.** Stop ingress and external command producers; drain command queues. Wait until every 9.x consumer group reports zero `LAG` (`kafka-consumer-groups --describe`) on repeated passes (a saga's command emits new events). Only then stop 9.x nodes and the compensation service: V10 sagas/reactors skip imported history, so unhandled 9.x events are silently lost. Confirm no writer remains and in-flight work meets the gate.
2. **Back up and verify** the 9.x stores.
3. **Import:** `check`, then `import` (streams, reservations, unresolved executions; resumable from checkpoint).
4. **Gate:** `compare` shows only signed-off kinds and no unexplained `UNRESOLVED` key/execution. Otherwise stop and restart 9.x (V10 has written nothing). On the next window over the same target/checkpoint, `import` fetches new streams only; if reservations or executions exist, run `import --restart`, or `tail --once` then `import --final` (if the commit-time index exists).
5. **Prepare reads:** `snapshot` (also stamps access attributes) inside the write stop.
6. **Start V10 and probe** against production: a command on a migrated aggregate, read, query, subscription, and ops parked entries. From here on V10 writes (jobs, retries, probe commands), so rollback requires `export`, not a plain 9.x restart.
7. **Move external consumers** of the 9.x bus to the V10 Kafka Sink.
8. **Confirm stamping** where an access policy, owner, or space filters `events` queries: `wow.access.walk.pending` is `0` per type (`data.md`). Unfinished types are walked by V10 nodes and omitted from those events queries until complete.
9. **Switch traffic** to V10 (external command producers included), **remove `wow.node.standby=true`** from deployment config (so restarted/new pods do not refuse commands with 503 `wow.node.standby`), then scale V10 out. Keep 9.x stopped, not deleted.
10. **Observe** errors/problem codes, latency, command waits, subscription lag, parked aggregates, and consumers.

No `tail`, standby, or final pass is needed for offline.

## The online switch (option, for large systems)

Use it only when the rehearsal shows the full import does not fit the stop the business accepts. It adds the tail during the dual-run, V10 nodes on standby, and a shorter final pass (`data.md`).

### The dual-run window

From first import until switch, 9.x serves and V10 waits on standby (`wow.node.standby=true`): it serves state reads/queries, refuses commands with retryable 503 `wow.node.standby`, joins no lease/topic group, and runs no subscriptions, retries, jobs, timers, or snapshot maintenance. On startup it creates its tables/collections/topics and claims snapshot tables, reporting readiness `UP` (lease groups/topics marked `standby`). Check mode with `GET /wow/node/standby` on the internal port.

### The switch

1. **Announce the window; stop 9.x's writes** as offline does: ingress, command queues, then every 9.x consumer group's `LAG` at zero before the 9.x nodes and the compensation service stop. `tail` copies the streams, not the work 9.x's consumers still owe. Check that no 9.x writer is left (the inventory), and that in-flight work meets the agreed gate.
2. **Take and verify the final backup** of the 9.x stores.
3. **Final pass**, then `compare` and `snapshot`:
   - Stop continuous `tail` first to release its checkpoint lock, then run **`import --final`** (pass `--overwrite-compensation` only if intentionally replacing V10 ledger state). It requires every mapped aggregate's full import to be complete and its last tail pass within `final.maxTailAgeMillis` (10 min default), else exits `1` writing nothing (fall back to `import --restart`). It re-reads `final.lookbackMillis` (60 s default; size as twice max(clock skew, slowest 9.x commit)) before the checkpoint, then reservations and unresolved executions.
   - Run **`import --restart`** when tail did not run continuously (full pass over every instance).
4. **Gate:** `compare` shows only the signed-off kinds, whichever pass ran; no unexplained `UNRESOLVED` key or execution. Otherwise stop here and go back to 9.x: the V10 nodes are still on standby and have committed nothing.
5. **Probe the standby nodes** against the production target: reads and queries of migrated aggregates, the ops service's parked entries.
6. **Move the external consumers** of the 9.x bus to the V10 Kafka Sink.
7. **Activate every V10 node:** `POST /wow/node/activate` (internal port, `Wow-Service` header, body `{"by": "<operator>", "reason": "<why>"}`; missing `by` returns 400). Activation admits commands from when group join starts (`NodeLifecycle.activate`), ending the write stop—so run `export --dry-run` before assuming a failed activation wrote nothing. Activation is recorded in process/log only and returned by `GET /wow/node/standby` (`Wow-Service`); verify every node. A failed activation stops the node (restart on standby, diagnose, retry). Activating a non-standby node is a no-op.
8. **Confirm stamping**, as offline; any pending walk starts at activation.
9. **Switch traffic** (external command producers included). Only after every node reports `standby: false`, remove `wow.node.standby` from config, then scale V10 out (while set, restarted/new pods boot on standby refusing commands with 503; removing it early lets unactivated restarts go active). Keep 9.x stopped, not deleted.
10. **Observe** as offline.

## External command producers

A producer outside the 9.x services that writes commands to a 9.x Kafka command topic (a batch job, a gateway, another system's connector) does not move with the data: V10 reads no 9.x command record and 9.x reads none of V10's. The site's Cut Over page, section *Move the external command producers*, is the procedure; check it at the pinned target. For each producer the agent records and changes:

- **The topic:** `wow.<context>.<aggregate>.command` (9.x, one per aggregate) becomes `wow.<context>.commands` (V10, one per context, after `wow.kafka.topics.prefix` when set, with exactly as many partitions as the context's log). The receiving service needs `wow.kafka.command-intake.enabled: true`, or the aggregate type routed through the topic (`wow.aggregates.[<context>.<aggregate>].routing: topic`).
- **The record:** a Kafka envelope of kind `command` whose `payload` is `CommandWire`; the fields and a sample record are in the site's Wire Protocols page, *Commands on a topic*. A 9.x record is logged as an error and not executed (parked at its offset when its key names an aggregate, else passed over).
- **The key and the partition:** the key is the aggregate reference as text and the record goes to the log partitioner's partition (64-bit FNV-1a of `context.aggregate/tenant/id` finished with MurmurHash3's `fmix64`, low bits), not Kafka's default one; the same page gives the hash.
- **Admission:** none. The operator, tenant and scope on the record are the producer's claims, so restrict write access to the topic (Secure a Deployment › Restrict the command topics). For an aggregate with an access policy, the record must populate `caller` (the subject and claims the policy compares): a record with neither `caller` nor `causation` is refused, and only a saga writes `causation` (`migrate/cutover.md`). Prefer moving the producer off the topic to the command route over HTTP, or to `WowClient` from a JVM application: both authenticate and admit.

Order: the producers stop with the 9.x ingress, stay stopped through the import, the gate and the probes, and restart on the V10 form with the traffic switch (step 9 of either path, online after the activation). Never against a V10 node before the gate decides: a command it executes is V10's first write. A producer that cannot change by the switch stays stopped; nothing translates its 9.x records. They go back with the traffic on a rollback, so keep each one's 9.x build or configuration until the cut-over is final. A producer found only after the switch is `MISSING EVIDENCE` for the inventory.

## Rollback

Two paths, never confused:

- **V10 has not written yet** (stopped at the gate or, online, before the activation; or traffic switched back before the first V10 commit): stop V10, switch traffic back, restart 9.x on its untouched stores. Nothing to reconcile.
- **V10 has written**: 9.x does not have V10's streams, so restarting 9.x alone loses them. Stop ingress to V10 and let every subscription finish before its nodes stop: after another cut-over V10's sagas pass over what they had not handled. Finished means, on every node, that every topic is joined (health `topics`; one not joined has no backlog series, and `wow.health.topics.required: false` keeps it out of readiness), that no subscription is `failing`, `unread`, `unreadPartitions` or `paused` (an unread source or partition freezes its backlog gauge at its last value, perhaps zero), and that `wow.subscription.backlog` is zero in several looks one after the other (nodes sample every ten seconds, each at its own time). Keep 9.x stopped. Run `migrate-data export --dry-run`: it scans each V10 context's log up to its heads and prints per aggregate type how many streams 9.x lacks, `REFUSED` for each stream of a type with no 9.x form (as listed above) and `CONFLICT` for a stream 9.x holds otherwise; either stops the export before anything is written. Each context ends with a `VERDICT` line, which is the answer to give the user:
  - `roll back by switching back`: 9.x holds every stream V10 holds;
  - `roll back by export: N streams go back to 9.x`;
  - `no rollback by export: the window closed at <time>`: the commit time of the first stream V10 wrote that 9.x cannot read;
  - `no rollback by export: 9.x was written after the cut-over`: a `CONFLICT`, which a person resolves before anything else.

  Then `export`: it writes the missing streams by the map read backwards, resumable and idempotent, and checks that each 9.x aggregate holds as many streams as V10 holds of its type (`EQUAL`, or `DIFFERS` with exit `4`). It needs 9.x's unique `(aggregateId, version)` index on each stream collection and stops, printing the command, without it. Streams of `<context>.schedule` stay in V10 without refusing or being counted, and a lifecycle event right after an event whose mapping composes it with `lifecycle` is left out when its payload is exactly what `lifecycle.fields` builds from that event.
  - Only event streams go back. Entries V10 parked and its projections' views have no 9.x form: list them and reconcile them by hand. External command producers go back with the traffic, to the 9.x topics and record.
  - Before starting 9.x, reconcile the keys V10 reserved and released (no V10 table lists their text). Let `wow.reservation` finish, and settle what it parked, before V10's last node stops. Then, before 9.x takes writes again: take only the digests from the `key_changes` of the log rows since the cut-over, never who reserved or released (a rename away and back, or a key that moved between two aggregates, would end free in 9.x), and look each up by `key_digest` in `wow_reservation__<context>__<aggregate>`. The `conf` in the row's `reservation` (a JSON text) names the holder by `tenantId` and `id`. When there is no row, nobody holds the key; when a row has `holds` and no `conf`, do not assume it is free—check each hold's `id` against the exported log's `key_changes` (`hold` and `reserved`), because a hold whose commit named it and whose aggregate did not release the key since still holds it. For each held key, read its text from the exported events or the holder's state, normalize it as the service's decision does, and prepare it for that holder in 9.x's `prepare_<name>` collection, in place of any other owner; when no row or standing hold remains, remove the key there, found among 9.x's own keys. Accept a text only when its digest is the one looked for. A held key whose text stands nowhere is lost to the rollback: report it.
  - Before the 9.x compensation service starts, settle in 9.x every imported execution of a saga or an event processor that is no longer parked in V10, and leave those of the projections (9.x's read model still lacks those events, and only this run brings them). `export` leaves the 9.x compensation database untouched: after V10's last node stops, run `migrate-data compare` with the import's map and configuration (exits `4`) — each `DIFFERS 9.x execution <id>` line ending in `V10 (none)` or `V10 parked from v<n>` names one V10 is done with. Start the 9.x compensation service alone with `wow.compensation.scheduler.enabled=false` and skip each saga/event-processor execution (`DELETE execution_failed/<id>`, a production write requiring its own authorization), leaving projections' and still-parked executions for 9.x to retry; only then enable the scheduler.
  - Then start 9.x. Its snapshots, which its queries read, show the state before the exported streams until 9.x writes the instance again or regenerates its snapshots; a 9.x consumer of the event bus does not see the exported streams.
  - `export` is a newer command of the tool. Confirm the pinned `wow-migrate-data` lists it; where it does not, there is no rollback after V10 writes: record `MISSING EVIDENCE` and say the cut-over is one-way.

"Redeploy 9.x" is not a rollback once V10 has written. Neither is a rollback rehearsed only before V10 wrote.

## Once the cut-over is final: delete the 9.x keys

`migrate-data` stores imported 9.x keys as text (emails, usernames) to converge with a running 9.x; V10 stores only digests. Once no `import` will run again and the rollback window closes, delete (with authorization):

- file checkpoints: checkpoint file, `<checkpoint>.reservations.jsonl`, and any `<checkpoint>.*.tmp` on every runner machine;
- target checkpoints: `wow_migrate_checkpoint` and `wow_migrate_imported_key` in the V10 database (copied into later backups);
- saved tool output containing `UNRESOLVED`, `RELEASED`, or `DIFFERS` lines naming keys.

## An estate of services

9.x services that consume each other's events, send each other commands, call each other's Wow routes or share api jars cut over together: V10 reads no 9.x topic, 9.x reads no V10 stream (no 9.x-format sink), Wow routes change, and no module mixes 9.x and V10 api jars. The site's Cut Over page, section *Cut over an estate*, is the procedure; check it at the pinned target. What the agent must not miss:

- **Find the estate** from `runtimeClasspath` and api jars (other services' `*-api`, cycles), 9.x processors/sagas/projections of peer events, commands/clients, config, and broker consumer groups (`kafka-consumer-groups --describe --all-groups`). Report services and links; unchecked links are `MISSING EVIDENCE`.
- **One drained write stop:** stop ingress estate-wide, wait for zero lag across all 9.x consumer groups, stop every 9.x node and compensation service, record the stop instant. Each service picks offline or online; every `migrate-data` run must pass its gate or the whole estate returns to 9.x.
- **Imported history reaches peers marked** (`CUTOVER` line; target rows `wow.migrate/<context>` / `cutover`): an activated service's transport sink publishes records up to it with `imported: true`, so peer sagas/reactors skip them and projections build. Size topic retention for the full history. If an older target omits `CUTOVER`, set cross-context subscriptions' `start` to the write stop.
- **Separate topics on shared brokers:** 9.x state topic and V10 published stream share `wow.<context>.<aggregate>.state`; set `wow.kafka.topics.prefix` so V10 subscriptions do not stall on 9.x records.
- **Start on standby, activate together** (callees first), switch traffic/front-ends/gateways/external producers only once every node is active, then remove `wow.node.standby` from every service (offline-imported included) before scaling out or redeploying.
- **All-or-none rollback:** every service's `export --dry-run` verdict must allow it; the earliest closed window closes the estate's.

## Report

Offline or online and why, for an estate its services, links and stop instant, the inventory, the rehearsal's evidence (each command with its exit code and counts), the signed-off difference kinds, the list of types with no way back and the user's decision on them, the window's timings, the switch's steps as done, the 9.x keys' text deleted (or who deletes it and when), and every gap as `MISSING EVIDENCE`. State separately: data imported and compared, V10 serving, external consumers and command producers moved, rollback rehearsed; none implies the next.
