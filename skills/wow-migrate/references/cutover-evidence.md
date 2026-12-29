# Cut-over and rollback, 9.x to V10

The job: move traffic from a 9.x service to its V10 service with the history intact, and keep a way back that is real. 9.x and V10 never write the same data at once: there is no mixed-version protocol between them.

**Offline is the default**: stop 9.x's writes, import everything, compare, write the snapshots, which stamps the imported streams with their access attributes, and start V10. It has the fewest steps and the least that can go wrong, and most 9.x systems import within a maintenance window; the rehearsal's timing proves whether this one does. **Online is the option** for a system whose import does not fit a window it can stop for: 9.x keeps serving while the data is imported and followed, V10 waits on standby, and the write stop shrinks to a final pass. Choose by the rehearsal's measured import time against the stop the business accepts, and record the choice. Every step below needs the authorization of its own scope: rehearsal writes, production reads, production data writes, the traffic switch and the release are separate.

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

1. `check` passing on the production-shaped map, and `check --decode`: every 9.x event reads with the V10 models, and each field of its `WARNING decode:` lines is read or named by its class.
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
- **`wow.schedule.ScheduleSet` and `wow.schedule.ScheduleCancelled` in an aggregate's stream**: no Manifest lists Wow's own events; check each aggregate's Manifest entry for `schedules` (streams of `<context>.schedule` for `@OnSchedule` jobs stay in V10 and do not block `export`).
- **A deletion or restore the map has no entry for**, when 9.x stored none so `draft-map` had nothing to map: map `default_aggregate_deleted` and `default_aggregate_recovered` before the import anyway (`check` only warns).

Each such type, once V10 writes it in production, makes the export refuse: the first such write is **the end of the rollback window**, and the cut-over plan names it as such. Either accept that the cut-over is one-way from that write, or keep those shapes and types out of the first V10 release until the window has closed. It is the user's decision; record it.

A reserved key closes no window but is checked at the same time: V10 stores a key as its digest alone, and 9.x prepares a key by its text. For each namespace of the map's `reservations`, and each one V10 added, name the event or the state field that holds the key's text. Where none does, a rollback after V10 writes loses the keys V10 reserved, and 9.x accepts a second owner of each: report it to the user beside the list above.

## The offline switch (default)

1. **Announce the window; stop 9.x's writes.** Stop ingress to the 9.x services, external command producers included, and drain their command queues. **Then drain the events:** wait until no 9.x consumer group of the service has any `LAG` (`kafka-consumer-groups --describe`), and look again until a pass finds none, since a saga's command makes new events. Only then stop the 9.x nodes, and the compensation service with them. V10's sagas and reactors pass over the imported history, so an event a 9.x consumer had not handled at the stop is handled by no one, and neither `compare` nor any V10 metric shows it. Check that no 9.x writer is left (the inventory), and that in-flight work meets the agreed gate.
2. **Take and verify the backup** of the 9.x stores.
3. **Import:** `check`, then `import` (the streams, then the reservations and the unresolved executions; resumable from its checkpoint if it stops).
4. **Gate:** `compare` shows only the signed-off kinds; no unexplained `UNRESOLVED` key or execution. Otherwise stop here and restart 9.x: V10 has written nothing. The next window runs these steps again over the same target and checkpoint: `import` brings in the streams 9.x committed since; it does not walk the reserved keys and the executions again, so a service that has either plans that window for `import --restart`, or, where the commit-time index may be created, for `tail --once` then `import --final`.
5. **Prepare the read side:** `snapshot`, which also stamps the imported streams with their access attributes, inside the write stop.
6. **Start the V10 services** against the production target and probe the critical paths: a command on a migrated aggregate, a read, a query, a subscription, the ops service's parked entries. From this start on V10 writes (its jobs, retries of imported executions, and probe commands), so rolling back from here uses the second path (`export`) below, not a plain restart of 9.x.
7. **Move the external consumers** of the 9.x bus to the V10 Kafka Sink.
8. **Check that nothing is left to stamp** where an access policy, or an owner or a space, reads the `events` model: `wow.access.walk.pending` 0 for every type, as `snapshot` leaves it (`data.md`). A type it did not finish is walked by the V10 nodes, and those events queries leave its streams out until then; nothing else waits for it.
9. **Switch traffic to V10**, the external command producers with it, **remove `wow.node.standby=true` from deployment configuration** (so new or restarted pods do not come up on standby refusing commands with 503 `wow.node.standby`), and then scale V10 out. Keep 9.x stopped, not deleted.
10. **Observe** the agreed signals: errors and problem codes, latency, command waits, subscription lag and parked aggregates, and the consumers. The rollback decision is taken on them.

No `tail`, no standby and no final pass: they exist only to shorten the stop, and offline does not need them.

## The online switch (option, for large systems)

Use it only when the rehearsal shows the full import does not fit the stop the business accepts. It adds the tail during the dual-run, V10 nodes on standby, and a shorter final pass (`data.md`).

### The dual-run window

From the first import until the switch, 9.x serves and V10 waits on standby. Start every V10 node with `wow.node.standby=true` against the production target: it serves state reads and queries of what the import writes, refuses every command with 503 `wow.node.standby` (Wow's clients treat it as retryable), and joins no lease or topic group, so it runs no subscription, retries no parked entry and runs no job, timer or snapshot maintenance. The read side can be checked against production data before the switch, and V10 commits nothing of its own: as it starts it creates its tables or collections and its topics, and claims its snapshot tables. A standby node reports ready: `/actuator/health/readiness` is `UP`, its lease groups and topics marked `standby` rather than `DOWN`, so the load balancer can send it reads during the dual-run (traffic stays on 9.x until the switch decides otherwise). `GET /wow/node/standby` on a node's internal port says whether it is on standby.

### The switch

1. **Announce the window; stop 9.x's writes** as offline does: ingress, command queues, then every 9.x consumer group's `LAG` at zero before the 9.x nodes and the compensation service stop. `tail` copies the streams, not the work 9.x's consumers still owe. Check that no 9.x writer is left (the inventory), and that in-flight work meets the agreed gate.
2. **Take and verify the final backup** of the 9.x stores.
3. **Final pass**, then `compare` and `snapshot`:
   - Stop the continuous `tail` process first so it releases its checkpoint lock, then run **`import --final`** when `tail` followed 9.x continuously until it stopped (pass `--overwrite-compensation` only if intentionally replacing V10 ledger state). It first checks that every mapped aggregate's full import completed and that its tail's last pass ended within `final.maxTailAgeMillis` (10 minutes by default) of the command's start; otherwise it writes nothing, says why and exits `1`, and the final pass is `import --restart`. It then runs one tail pass from the checkpoint, reading again `final.lookbackMillis` before it (60 s by default; size it as twice the larger of the 9.x nodes' clock skew and the slowest 9.x commit latency), then the reservations and the unresolved executions again. Its cost is what 9.x committed since the tail last read.
   - **`import --restart`** when the tail did not run continuously: the complete pass over every instance, as long as the whole history (half the write stop of a 50,000-order rehearsal).
4. **Gate:** `compare` shows only the signed-off kinds, whichever pass ran; no unexplained `UNRESOLVED` key or execution. Otherwise stop here and go back to 9.x: the V10 nodes are still on standby and have committed nothing.
5. **Probe the standby nodes** against the production target: reads and queries of migrated aggregates, the ops service's parked entries.
6. **Move the external consumers** of the 9.x bus to the V10 Kafka Sink.
7. **Activate every V10 node:** `POST /wow/node/activate` on each node's internal port, naming the node's service in `Wow-Service`, with a body `{"by": "<operator>", "reason": "<why>"}` (`by` is required: without it the node answers 400). The node admits commands from when it starts to join its groups (`NodeLifecycle.activate`), not at the end, then starts the rest of its work; the activation ends the write stop. So a node whose activation failed may already have committed: run `export --dry-run` before V10 is taken as unwritten. A subscription that starts at the end of its stream starts where the stream ends at the activation. Each activation is recorded in the node's process and its log alone (node, time, operator, reason) and returned by `GET /wow/node/standby` (also naming the service in `Wow-Service`); check every node reports it, and keep the answers for the report. An activation that fails stops the node: start it again on standby, find the cause in its log, and activate it before the switch; a node that is not on standby treats an activation as a no-op.
8. **Check that nothing is left to stamp**, as offline does; a walk `snapshot` left starts at the activation.
9. **Switch traffic to V10**, the external command producers with it. Once every node answers `standby: false`, take `wow.node.standby` out of the configuration, and only then scale V10 out: activation lives in the running process alone, so while the key stays set, any node added, redeployed, or restarted comes up on standby, reports ready, and refuses every command (503 `wow.node.standby`) until activated (do not remove it earlier, or a restarting unactivated node starts active on its own). Keep 9.x stopped, not deleted.
10. **Observe** as offline does.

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

`migrate-data` records the 9.x keys it imports as their text, email addresses and user names among them, to converge with a 9.x that still runs. V10 itself holds only digests. Once no `import` will run again and the rollback window is closed, have the owner of the data delete what holds them, which needs its own authorization, and do not report the cut-over complete before:

- a file checkpoint: the checkpoint file, `<checkpoint>.reservations.jsonl` beside it, and what a stopped run left of either (`<checkpoint>.*.tmp`), on every machine the tool ran on;
- a checkpoint in the target: `wow_migrate_checkpoint` and `wow_migrate_imported_key` in the V10 database, which every later backup copies;
- the tool's saved output, whose `UNRESOLVED`, `RELEASED` and `DIFFERS` lines name keys.

## An estate of services

9.x services that consume each other's events, send each other commands, call each other's Wow routes or share api jars cut over together: V10 reads no 9.x topic, 9.x reads no V10 stream (no 9.x-format sink), Wow routes change, and no module mixes 9.x and V10 api jars. The site's Cut Over page, section *Cut over an estate*, is the procedure; check it at the pinned target. What the agent must not miss:

- **Find the estate** from each service's `runtimeClasspath` and its api module's (other services' `*-api` jars, cycles), its 9.x processors, sagas and projections of other services' events, the commands and clients it uses, the services its configuration names, and the 9.x brokers' consumer groups (`kafka-consumer-groups --describe --all-groups`). Report the table of services and links; a link not checked is `MISSING EVIDENCE`.
- **One write stop**, drained: stop ingress estate-wide, wait until no 9.x consumer group lags, then stop every 9.x node and compensation service; record the stop instant. Each service picks offline or online on its own; every `migrate-data` run (one per V10 log store) passes its own gate, and one failed gate sends the whole estate back to 9.x.
- **Imported history reaches peers marked** (X-38): each appending pass records the cut-over (`CUTOVER` line; checkpoint rows `wow.migrate/<context>` / `cutover` in the target), and an activated service's transport sink publishes every record up to it with `imported: true`. A peer's saga or reactor passes over those records, its projection builds from them; nothing to configure. Size the published topics' retention for the whole history. Confirm the pinned target prints `CUTOVER`; an older one does not mark the history, and a cross-context saga then acts on all of it again: record it, and set those subscriptions' `start` to the write stop.
- **V10 topics apart from 9.x topics**: a 9.x state topic and a V10 published stream share `wow.<context>.<aggregate>.state`; on a shared broker V10 needs `wow.kafka.topics.prefix`, else a V10 topic subscription stops at the first 9.x record (the read fails, logged with the topic and the prefix; nothing parks).
- **Start every node on standby, activate together**, callees of synchronous calls first; switch traffic, front ends, gateways and external command producers with it, only once every node is active. Then take `wow.node.standby` out of every service's configuration (offline-imported services included) before any scales out or redeploys (the online switch, step 9).
- **Roll back the whole estate or none**: every service's `export --dry-run` verdict must allow it, so the earliest window to close closes the estate's.

## Report

Offline or online and why, for an estate its services, links and stop instant, the inventory, the rehearsal's evidence (each command with its exit code and counts), the signed-off difference kinds, the list of types with no way back and the user's decision on them, the window's timings, the switch's steps as done, the 9.x keys' text deleted (or who deletes it and when), and every gap as `MISSING EVIDENCE`. State separately: data imported and compared, V10 serving, external consumers and command producers moved, rollback rehearsed; none implies the next.
