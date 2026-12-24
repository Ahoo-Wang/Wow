---
title: Migrate the Data
description: Move a 9.x service's event history, reserved keys and unresolved compensation executions into V10 with migrate-data, check that V10 rebuilds the same states, and get ready to cut over.
outline: deep
---

# Migrate the Data

This page walks through moving a 9.x service's data into V10 with the `migrate-data` tool and cutting over. By the end, the V10 log holds the whole history, V10 rebuilds the same state as 9.x for every aggregate you can compare, and V10 serves the traffic. Every command and setting is listed in the [migrate-data reference](../reference/migrate-data).

There are two ways to cut over:

| | Offline, the default | Online, for large systems |
| --- | --- | --- |
| 9.x writes stop | Before the import, for the whole migration | Only for the final pass, after the history is imported while 9.x serves |
| Steps | Import, compare, snapshots, start V10 | Import, follow 9.x, V10 on standby, then a short final pass and activation |
| Use it when | The service can stop writing for as long as a full import takes | A full import takes longer than the service can stop writing |

Offline, the whole estate in one window, is the recommended path ([Cut Over](./cutover)): it is shorter and has fewer moving parts, so use it unless the write stop is too long. Measure it in a rehearsal: on 50,000 orders, the offline path stopped writes for 136.7 seconds, of which the full import took 43.1; the online path stopped them for 102.8 seconds, of which its final pass took 19.7 ([Cut Over](./cutover)). The online path pays off only once the history is much larger than the final window.

## What moves, and what does not

| 9.x data | V10 result |
| --- | --- |
| Event streams in the MongoDB event store | Entries of the V10 log, on PostgreSQL or MongoDB |
| Snapshots | Not copied: compared with the states V10 rebuilds, then V10 writes its own snapshots |
| Confirmed `PrepareKey` keys | Confirmed reservations |
| Unresolved executions of the compensation service | Parked aggregates in the V10 service's failure ledger |
| Custom projections and their views | Not migrated: their V10 subscriptions rebuild them from the log |
| Tags, applied and derived | Access attributes of the V10 state: the applied ones written into the domain event the 9.x tags event maps to, the derived ones derived by V10 |

Each imported stream keeps its version, command id, request id and commit time, so idempotency and history carry over. A stream without a request id takes its command id, and one whose request id another stream of the type and tenant already holds takes `<request id>#<9.x stream id>`. Its tenant and aggregate id become the V10 aggregate reference. The owner and space follow the V10 aggregate's ownership, the operator comes from the 9.x operator header, and the 9.x trace id becomes the chain's root. Headers the map does not list, framework headers and wait headers are dropped.

## Before you start

- **The rewritten source.** The V10 service compiles and its domain tests pass. Its build has produced the merged Manifest of each service whose aggregates you migrate.
- **The map.** The `wow-migrate` Skill wrote `migration-map.json` while rewriting the source. It names, for each 9.x aggregate, its V10 type and every command and event mapping. See [The map](../reference/migrate-data#the-map). For a large service, `draft-map` drafts the renames from the 9.x store and the Manifest, and lists what it cannot match for you to resolve ([Draft the map](../reference/migrate-data#draft-the-map)).
- **Reads on the 9.x store.** The tool only reads the 9.x MongoDB store, unless you let it create the index the tail needs, and except for the rollback's `export`, which writes back to it.
- **An empty V10 target**, or one this tool alone has written to. A target a 10.0.0 pre-release wrote is not carried over to the next one: a migration tried on one pre-release imports 9.x again, into empty stores, on the next ([From a 10.0.0 pre-release](../operate/upgrades#from-a-10-0-0-pre-release)).
- **The V10 domain modules on a class path.** `compare` and `snapshot` rebuild states with the service's own V10 models, the same evolve and upgrade functions the service runs. List the modules in `classpath`.
- **The partition count of each V10 context**, the one the service will run with. A log refuses another.

Rehearse the whole procedure against a copy of production data before the real cut-over.

## 1. Configure

Write a configuration file next to the map. Relative paths resolve against the file, and `env:NAME` reads a secret from the environment:

<!-- sample: migration/migrate-data/src/test/resources/docs/migrate-data.json -->

```json
{
  "map": "migration-map.json",
  "manifests": ["../order-service/build/wow/manifest.json"],
  "checkpoint": "migrate-data.checkpoint.json",
  "source": {
    "uri": "mongodb://mongo-9x:27017",
    "database": "order_db"
  },
  "target": {
    "type": "postgres",
    "jdbcUrl": "jdbc:postgresql://postgres:5432/wow",
    "username": "wow",
    "password": "env:WOW_PG_PASSWORD",
    "poolSize": 16
  },
  "partitions": { "example": 64 },
  "classpath": ["../order-service/build/install/order-service/lib"],
  "compensation": {
    "database": "compensation_db",
    "service": "order-service"
  }
}
```

Run the tool from a checkout of the Wow release you migrate to:

```bash
./gradlew :migrate-data:run --args="check --config /path/to/migrate-data.json"
```

Or run that release's image, `ahoowang/wow-migrate-data:<version>`, whose arguments are the command line's ([Running](../reference/migrate-data#running)):

```bash
docker run --rm -v /path/to/migration:/config:ro -e WOW_PG_PASSWORD \
  ahoowang/wow-migrate-data:<version> check --config /config/migrate-data.json
```

### Run it next to the stores

A long import waits on its stores, stream by stream. When they are in a Kubernetes cluster, run the tool inside it, not through a port-forward or a VPN for hours. [`deploy/migrate-data`](https://github.com/Ahoo-Wang/Wow/tree/main/deploy/migrate-data) runs each command as a Job of the image, and `tail` as a Deployment of one replica:

- **The service's classes.** An init container copies the service's `lib` from the image its nodes run into a volume the tool reads (`"classpath": ["/service/lib"]`). The configuration names no `manifests`: the tool reads each service's Manifest from its modules' fragments in that `lib`, as the node does at startup.
- **The configuration and the secrets.** The configuration and the map come from a ConfigMap, the passwords from a Secret, which `env:NAME` reads.
- **The checkpoints.** They are kept in the target (`"checkpoint": "target:<name>"`), so a Pod that restarts on another node resumes where the last one stopped. One run of each kind writes them at a time; a second one waits for the first's lease, or fails, naming it ([Checkpoints](../reference/migrate-data#checkpoints)). They record the 9.x source and the V10 target they were made against, and a run against other stores is refused rather than resuming from progress those stores lack ([The stores they were made against](../reference/migrate-data#the-stores-they-were-made-against)). Two steps come with this version: a new run, the checkpoints in a file included, records the target's identity in `wow_migrate_checkpoint`, so under `target.ddl` `validate` create `wow_migrate_checkpoint` and `wow_migrate_imported_key` (with its index) first, under `none` `wow_migrate_checkpoint` (a resume of checkpoints an earlier version wrote goes on, warned, until they exist); and checkpoints this version wrote are refused by an earlier version, so finish a migration with the version that started recording them.
- **The network.** A NetworkPolicy admits nothing, and lets the pods reach DNS and their stores alone: the 9.x MongoDB and the V10 target.

A Job ends with the tool's exit code. A failed check, a usage error and differences fail it at once, since running it again changes nothing. A Pod lost to its node or its memory limit, a run the JVM ended on an `OutOfMemoryError` (exit code `3`), and one that ended as a store or the network was unavailable or timed out (`5`), are run again, and resume from the checkpoints.

In the rehearsal's kind cluster, the full import of 50,000 orders took 99 seconds inside the cluster, 114 seconds from the cluster's host through the stores' NodePorts, and 227 seconds through `kubectl port-forward`. That was before the first import read every stream once more ahead of it ([2. Check the map](#_2-check-the-map)): time both in your rehearsal. Across a real network the gap grows with the round trip, which bounds the import stream by stream ([Limits](#limits)).

## 2. Check the map

`check` scans the 9.x store and compares what it finds with the map and the V10 Manifests. It writes nothing. It fails when:

- an event type, revision or command name the store holds has no mapping;
- a mapping names a V10 command, event or subscription the Manifest does not have, or a revision higher than the Manifest's;
- a retired event is not retired in the Manifest;
- dropping events would leave a stream with no events: a version cannot be empty, so map such an event as retired instead;
- a `PrepareKey` the store holds has no reservation mapping;
- a key of a mapped `PrepareKey` has a `ttlAt` that is no date, a number say, as only a change by hand leaves it. 9.x writes a date there, and MongoDB never compares one with a number, so the tool does not read the number as a time. The problem counts such keys and lists the first 20, each with the type it has. In the 9.x store, set each to the date the key expires at, or to `new Date(148204944000000)`, which 9.x writes for a key held forever;
- a 9.x processor with unresolved compensation executions has no subscription mapping;
- an event stream collection has no `(aggregateId, version)` index, which 9.x creates, unique, on each one when it starts, and which the import walks the instances in: the problem prints the command that creates it. An index with a `partialFilterExpression` does not count, since the import would not see the streams it leaves out, nor does one with a collation of its own, which is not in the order the import reads, nor a hidden one, which the command shows again. Add `unique: true` to the options of a `createIndex` it prints when no id is held by two tenants and no version twice: 9.x refuses to start on an index that is not unique, `export` refuses it for a rollback, and `check` groups every stream by its version first, which takes more temporary disk on the 9.x server;
- an instance has an aggregate id V10 refuses, a 9.x data defect: an empty, blank or `(none)` id, or one V10's admission refuses, so that no command could reach the instance after the migration. Admission refuses an id longer than 256 characters, one holding a control character (`\u0000` among them), one with white space at either end, `.` or `..`, one holding `/`, `;` or `\`, and one longer than 512 bytes in UTF-8, which a gateway's path check such as CoSec's refuses ([Aggregate ids](../reference/http#aggregate-ids)). The problem names the 9.x aggregate and how many instances, then each id as the map's `excluded` names it, its control characters and every white space but the plain space escaped (`"a\u0000b"`, `"o-1\u3000"`), with the reason and the number of its streams and its tenants ([The map](../reference/migrate-data#top-level)).

  What to do with such an instance is the team's decision, per aggregate. The tool has no rule that renames an id as it imports. So today there are two ways: correct the id in the 9.x store before the import (in its streams, its snapshot, and whatever names it elsewhere), or leave the instance out with an `excluded` entry whose `reason` says why. An excluded instance is not imported: its history stays in 9.x alone, and V10 has no aggregate of that id.
- streams record an aggregate id that is no text, a number say, as only a change by hand leaves them: 9.x writes every id as a text, and the import would pass over them or stop at them. The problem lists each such id with its type and the number of its streams. No `excluded` entry can name one: correct the id in the 9.x store, or remove the streams. A stream whose `contextName` or `aggregateName` is missing or no text ends the check, which names it;
- a collection the import reads holds streams of another aggregate, as only a change by hand leaves them: 9.x reads each aggregate from its own collection alone, but the import would read these with the collection's own. Move them to the collection of their aggregate, or remove them. In a collection the import does not read, a copy someone kept say, such streams are a warning: they are not imported;
- an instance's streams are not every version from 1 to their last: the first was lost, one between is missing, a version is no whole number, or, in a store without 9.x's unique index, a version is held twice. A V10 log holds every version from 1 on, and the import appends them in order, so it would stop at the first out of its place. The problem names the 9.x aggregate and how many instances, then each id as the map's `excluded` names it, with the number of its streams, its tenant, and the stream where its history breaks: the stream's id, its version, and the lowest version that no stream holds, or that another stream is at the same version. The two ways: mend the 9.x store before the import (restore the missing stream, correct the wrong version, remove a stream that is there twice), or exclude the instance with its reason. `import` refuses such a stream too, if the store changed since the check: it stops there and names the stream and its version. A history that lost its last streams is whole up to where it ends, so `check` passes it; `compare` shows the loss where 9.x took a snapshot of a later version.
- an instance of an aggregate that is one per owner in V10 (`@AggregateRoot(idSource = AggregateIdSource.OWNER)`, 9.x `OwnerPolicy.AGGREGATE_ID`) has streams that record another owner than its id, or none. V10 records such an aggregate's id as its owner ([One aggregate per owner](../guide/ownership#one-aggregate-per-owner)), so its owner could not reach an instance imported with another one, neither through the routes without an id nor by naming it: the kernel answers `404 wow.aggregate.not-found`. The check reads each such aggregate's streams once, and the kernel's own rule decides each. The problem lists each instance as `excluded` names it, with the owners its streams record (`the owner "customer-1"`, or `no owner`), its streams and its tenants. The two ways are those above: set each stream's `ownerId` to its aggregate id in the 9.x store before the import, or exclude the instance with its reason. `import` refuses such a stream too, if the store changed since the check.

  A stream that records **no** owner has a third way: `"missingOwner": "aggregate-id"` on the aggregate's mapping imports it with its instance's id as its owner, as V10 records it, and marks it with the header `wow.migrate.owner` ([The map](../reference/migrate-data#aggregates)). The import, the tail and `compare` fill it alike, and each pass prints how many owners it filled. A stream that records another owner is not filled: it still fails the check. The check then warns instead, counting the streams it fills and listing each instance none of whose streams records the id as its owner, whose owner is inferred from the id alone. Before you set it, know its two consequences:

  - **It gives an access 9.x did not give.** 9.x refused such an instance to its user's own routes, as the instance recorded no owner. If an instance's id happens to be another real user's id (ids drawn from one sequence for carts and for users, say), that user gets the instance. The tool cannot find this out: check each instance the warning lists.
  - **A rollback writes the filled owner back.** `export` writes the owner V10 holds into 9.x, so after a switch back 9.x lets that user reach the instance, unlike before the migration.
- an instance of an aggregate type whose tenant the services fix (`wow.aggregates.[<context>.<aggregate>].tenant`, 9.x `@StaticTenantId`) is in another tenant. V10 serves such a type in its fixed tenant only, to writes and reads alike, so no caller could reach the instance, and a command would create the aggregate again in the fixed tenant. The check does not read the services' configuration: state the same fixed tenants in `migrate-data.json`, copied from the hosts ([Configuration file](../reference/migrate-data#configuration-file)):

  <!-- sample: fragment -->

  ```json
  "tenants": { "example.region": "platform" }
  ```

  The problem counts the instances in each other tenant and lists the first 20 as `excluded` names them. The two ways: fix the type's tenant to the one they are in, in the hosts and in `tenants` alike, or exclude them. `import` refuses such a stream too, if the store changed since the check. A type `tenants` does not fix whose instances are all in one tenant other than the default one, `(0)`, is a warning: 9.x may have fixed it with `@StaticTenantId`, and V10 then serves them to that tenant's callers only.
- a map writes `wow.lifecycle.OwnerTransferred`, as an event's `to` or its `lifecycle`, for an aggregate whose owner is fixed in V10: one of its tenant, or one per owner. V10 never commits that event for it, so the map may not write it either. Map the 9.x event without the transfer, or drop it.
- a stream does not convert, whatever the target. No query finds every such stream, so once the map has passed, `check` reads every stream of the mapped aggregates and converts it as `import` does. It prints a `PROBLEM` for each one that does not convert, with the reason:
  - it has no `commandId`, or no event;
  - its payload holds both a field the map renames and that field's V10 name, or lacks the field a lifecycle event takes;
  - its tenant, owner, space, request id or an event's name or revision is no text, a number say, or a header holds an object or an array, as only a change by hand leaves them: 9.x writes each as a text;
  - an event's payload is no JSON object, and the target is MongoDB, whose log stores no other, or the map reads the event's tags from it;
  - the target is PostgreSQL, and it holds the character `\u0000` in a text: in an event's payload, or in its id, tenant, owner, space, command id, request id, trace id or operator. PostgreSQL's `text` and `jsonb` do not take it; MongoDB keeps it. The problem names the 9.x fields that hold the character.

  After a stream that lacks what the import needs, or holds no text where 9.x writes one, `check` goes on with the next instance: run it again once that stream is mended, as a later one of the same instance may not convert either.

  The two ways: correct the stream in the 9.x store, and the instance's snapshot where it holds the same, or exclude the instance with its reason.

  `import` reads the streams of an aggregate so too, before its first one is imported, and not in a run again. Each is one more read of the whole 9.x store, so run `check` before the write stop, and count the first `import`'s in it.

  `check` then reads each reserved key and each unresolved execution, which `import` comes to after all the streams. One that lacks a field the import needs, or an execution V10 cannot park, with a negative number of retries say, ends the check by its name: correct it in the 9.x store, or settle the execution in 9.x.

  A `PrepareKey` key holding `\u0000`, or an unresolved execution whose error code, aggregate id or tenant holds one, or whose failure ledger index row exceeds 2,600 bytes in UTF-8 on PostgreSQL, does not fail the check. `check` warns of each by its name, and `import` leaves it out, printed as `UNRESOLVED`. V10 stores a key as a digest, whatever it holds, but the import records the text of each 9.x key, and a checkpoint kept in a PostgreSQL target could not hold this one; so the key is left out wherever the checkpoint is. V10 on PostgreSQL could not hold such an entry either. So settle each in 9.x before the cut-over: retry or skip the execution, which nothing retries afterwards, and reserve another key for the owner.
- the target is PostgreSQL, and a stream's ids are too long together for one of its indexes, whose rows take 2,704 bytes at most. The log and the snapshots index the tenant with the aggregate id, with the request id, with the owner and with the space. `check` refuses a stream when the tenant and one of these take more than 2,600 bytes in UTF-8, or an owner or a space alone more than 2,048, the most V10 takes of one. A request id counts with the stream's own id, which `import` writes behind it when another instance holds the same request id, and a stream without a request id counts its command id. An owner or a space counts in every stream, though a snapshot indexes the last one's alone. `check` finds these streams in the same read, and the `PROBLEM` names the 9.x fields with the length of each. The two ways are the same as for `\u0000`. A `PrepareKey` key may be of any length: V10 indexes its digest.

  PostgreSQL compresses a long text before it indexes it, so it would have taken some of these ids. Their length does not tell which, so a long id that would have compressed is refused too. MongoDB's indexes take ids of any length. V10's own admission takes none longer than 256 characters, and those always fit.

Fix the map, or the source, and check again until it passes. `import --dry-run` goes one step further: it reads and converts every stream, reserved key and unresolved execution without writing.

**Events V10 does not read.** V10 reads events with Jackson 3's Kotlin module, which refuses a `null` element in a collection of a non-null type, such as a `List<String>` holding `null`: a shape some 9.x events stored. Wow keeps that strictness for new data, so a 9.x event of such a shape does not decode in V10, and the state that holds it does not rebuild, in `compare`, in `snapshot` or in the service. `check --decode` reads every 9.x event with the V10 models and lists, in one pass, each one that does not read, with its type, revision, stream and the reason. Do not loosen the class for old data: give each type it lists an `@Upgrade` that cleans the old shape, such as dropping the `null` elements, defaulting a field an older shape lacked (a number, or a field a peer's newer class requires) or turning a stored Wow query type into the service's own ([Wow types in events and state](./source#events-and-state)), from the revision the map gives the 9.x events (`toRevision`, 1 for the 9.x shape), raising the class's `@Revision` above it if it is not already, and run it again until it passes.

**History the code no longer has.** 9.x streams keep events, commands and aggregates that the 9.x code deleted long ago, and 9.x snapshots keep the effects of those events. Map each by what it did, not by whether its class exists; `draft-map` cannot tell these apart:

- an aggregate the code no longer has, whose streams 9.x never loads: exclude it, with its reason, and its `PrepareKey`s;
- an event that deleted its aggregate, a 9.x domain event that implemented `AggregateDeleted` or a removal event: give it `lifecycle: { "to": "wow.lifecycle.AggregateDeleted" }`, or map it to `wow.lifecycle.AggregateDeleted` when its class is gone. Never `retire` it: a retired deletion leaves the aggregate alive;
- an event that changed no state, such as a failure or a notice: `retire`;
- an event that changed state and whose class 9.x deleted: add a history-only event to the V10 aggregate, with its sourcing function and no command producing it, and map the 9.x name to it. Retiring it drops its effect, which the 9.x snapshots still hold;
- a command 9.x deleted: map it to the V10 command closest to it, since a stream records its command only as metadata.

A wrong choice shows in `compare` (step 5), as `$deleted` or as fields 9.x changed and V10 did not.

**Tags.** 9.x tags become access attributes of the V10 state ([Tags and attribute-based access](./source#tags-and-attribute-based-access)). The map names, for each tag key the store holds, the attribute it becomes and whether 9.x's tags event applied it or the 9.x state derived it, and maps the tags event, with `"tags": true`, to the domain event that sets them ([The map](../reference/migrate-data#tags)). The check reads the store's tags events and snapshots, and fails on a key the map does not name and on values the import would write that an attribute cannot hold: two values or more for a single attribute, or a value that does not read as the integer (ASCII digits within a 64-bit integer's range) or boolean its attribute is. It counts them and names up to three streams that hold them. Before importing, make such an attribute hold several values, map the key to another, or correct the 9.x data: the import fails the stream that holds one. A key of the tags event the map does not name fails the stream too, in `import` and in `tail`, so a key 9.x begins to write during a dual run stops the tail and is named, instead of being left out. The same values in the snapshots of a derived key are a warning: 9.x merged what its state derived into the tags it kept, so a snapshot can hold a key's former values beside its current one, and `compare` reports them.

**Headers.** The import keeps only the 9.x stream headers the map's `headers` lists ([The map](../reference/migrate-data#top-level)). `check` warns of every other one the store holds, such as `app_id` or one of the service's own, with the number of its streams; it does not name 9.x's framework headers. `tail` and `import --final` also warn once per run of each unmapped header they meet, naming the stream, without stopping. List those to keep before the import: a stream the log holds is not written again.

## 3. Stop 9.x writing

Stop the ingress, wait until no 9.x consumer group lags, then stop every 9.x node that writes, and the 9.x compensation service. V10 does not take up what a 9.x consumer had not handled ([Cut Over](./cutover#the-offline-switch), step 1). 9.x may keep serving reads from its own store, but nothing may commit until V10 takes over: a stream 9.x commits after the import is not in V10.

## 4. Import

`import` checks again, then imports every mapped aggregate, the reserved keys and the unresolved compensation executions. It records its progress in its checkpoints, a file or the V10 target ([Checkpoints](../reference/migrate-data#checkpoints)), so a run that stops resumes where it stopped, repeating at most the few pages it had in flight. Run again over an earlier import's checkpoint, it then brings in what 9.x committed since that one started, or since the tail last read; stopped there, it reads that part again from its start. Its stop signal (`SIGTERM`, Ctrl-C) stops `import`, `compare`, `snapshot` and `export` where a page is recorded, and each says where the next run resumes (`STOPPED`). It reads the next page while it appends one, and walks `readParallelism` ranges of ids at once, each its own scan of the 9.x store. Appends are idempotent: a stream already in the log is not written twice. It reads each aggregate in 9.x's own `(aggregateId, version)` index, a page of instances and their streams in one scan, so a page costs the same wherever it is in the store.

**When an imported stream was written.** An imported stream keeps 9.x's `createTime` as its commit time, so the snapshots' event times and the history keep their 9.x dates, and records when the import wrote it in its `wow.commit.written-at` header. A subscription's lag, a subscription started at an instant, and a timer an imported stream sets count from that time: after an import, lag measures how far a subscription is behind the import, not behind 9.x's history ([Import from Another System](../guide/importing#what-the-declared-time-changes)).

**A map change needs a fresh target.** `import`, `--restart` included, passes over a stream the log already holds, as it was converted then: a mapping change, a lifecycle added or an event no longer retired, does not reach the streams imported before it. Import into a fresh target, then compare again.

- **Reserved keys.** A key 9.x holds forever becomes a confirmed reservation of the aggregate whose id its value holds, in the tenant that aggregate's 9.x streams record, and in the namespace and tenancy the map gives. V10 stores its [digest](../guide/unique-keys#what-is-stored-of-a-key), not its text. Keys with a time to live, and expired keys, are skipped. A key whose owner cannot be found, or appears in several tenants, is printed as `UNRESOLVED` and not imported, and so is a key that is empty or no well-formed text.
- **Unresolved executions.** Each `FAILED` or `PREPARED` execution of the 9.x compensation service becomes a parked aggregate of the mapped V10 subscription, from the failed version, with its retry state and its recoverable mark. After the cut-over, the V10 service retries it, once the subscription has read the imported history up to that version, and the ops console lists it. An execution that cannot be placed is printed as `UNRESOLVED`. Once V10 is enabled or an operator has marked entries in the V10 failure ledger (recoverability, retry spec, retry/skip requests, or V10 scheduling/retrying/parking entries), `import` refuses to overwrite those marks by default: run `import --final` before enabling V10, or pass `--overwrite-compensation` to overwrite imported entries explicitly.
- **Numbers that are not finite.** A 9.x `Decimal128` NaN or infinity reads as a BSON double of that value does. It is imported as Wow's JSON writes it, the string `"NaN"`, `"Infinity"` or `"-Infinity"`. A `Double` or `Float` field of the V10 event reads it, and a `BigDecimal`, an integer or a `Number` field refuses it. A `String` field, or an untyped one (`Any`, a map), reads the text as it is, which `compare` reports as a difference from the 9.x number. `import` does not read events with the V10 models, so it copies such an event as it is. It fails its instance only where V10 rebuilds the state: in `snapshot`, in `compare`, and in the service, whose every command on that aggregate then fails. Run `check --decode` before `import` ([2. Check the map](#_2-check-the-map)): it lists each such event. A negative zero (`-0`, `-0.00`) is imported as zero with its scale (`0.00`).
- **Whole numbers stored as doubles.** The old mongo shell writes every number as a double, so a document someone saved with it holds `2.0` where 9.x wrote `2`. The tool reads its own fields either way: versions, times, and an execution's retry state. An event's payload is imported as it is stored, and an integer field of the V10 event refuses `2.0`. `check --decode` lists each such event; give it an `@Upgrade`, or correct the number in the 9.x store.
- **A text PostgreSQL does not take.** It takes none holding `\u0000`, and no ids too long together for one of its indexes; MongoDB keeps both. `check` names each stream that holds one, and `import` does not start ([2. Check the map](#_2-check-the-map)). One that 9.x writes after the check stops `import` or `tail` at that stream, by name. Correct the text in the 9.x store, in the stream and in the instance's snapshot, and run it again; or exclude the instance with its reason, into a fresh target when some of its streams were imported already.

## 5. Compare

`compare` rebuilds each aggregate that has a 9.x snapshot to the snapshot's version, with the V10 model, and compares:

- the state, as normalized JSON: fields in any order, a null field the same as a missing one, numbers by value (`NaN` and the infinities as the doubles they are), arrays in order and by length (a null element still counts);
- the deleted mark, the owner and the space;
- the access attributes the map's `tags` name, as `$access.<attribute>`: the 9.x snapshot's tags converted as the import converts them, against the attributes V10 derives from the rebuilt state, each side normalized the same way, so the order of a key's values is never a difference;
- whether the V10 log holds the snapshot's version at all.

It also checks the reservations and the parked entries both ways. Each difference is printed with the aggregate, its version and the fields:

```text
DIFFERS example-service.order (0)/0VY3GwaK4OmV00E v4: paidAmount: 9.x 25.00, V10 20.00
```

The summary of each aggregate gives the share of instances that have a 9.x snapshot, how many were compared, and the differing fields by kind. The command exits with `4` when anything differs.

An instance that does not compare is not compared: its V10 state does not rebuild (an event the V10 model does not read, or a sourcing or an upgrade function that throws on what 9.x stored; `check --decode` finds the first beforehand, not the second), its 9.x snapshot does not read, or the state does not compare. It is printed with the reason, as `snapshot` prints an instance it cannot write:

```text
FAILED example.cart/(0)/0VY3GwKq4OmV001, the 9.x instance example-service.cart/(0)/0VY3GwKq4OmV001 v4: example.cart/(0)/0VY3GwKq4OmV001 v4: the event example.cart.CartItemRemoved@1 does not read: …
```

The comparison goes on past it, and the summary counts it as failed (`…, 1 compared, 0 differ, 1 failed`), not as compared. Once every aggregate and the other checks are done, the command exits with `1`. Fix the model, its upgrade function or the 9.x snapshot, then run `compare` again, which compares those instances again; or leave an instance V10 cannot take out of the map (`excluded`). A failure that is not the instance's ends the run instead, naming the instance it was on: a failure of the V10 log other than its refusal of the record, such as an account that lost its read permission, or of the 9.x read other than a snapshot that does not read (`FAILED the run stopped at …, a failure not of the instance: …`). The run ends with that failure, its exit code included (`5` when a store is unavailable), and the next `compare` takes that instance again.

The values are printed as both stores hold them, a [`@Sensitive`](../guide/queries#where-masking-stops) value unmasked, so the report is as sensitive as the stores it reads: keep it where only those who may read the stores read it.

**The imported streams themselves.** A state is compared at its 9.x snapshot's version, so a stream after an instance's latest snapshot is not seen: with 9.x's `version_offset` snapshot strategy, before 9.x writes the snapshot, or for an instance without one. So `compare` also reads the streams 9.x committed since each full import started (less the tail's `lookbackMillis`), on the tail's commit-time index where the tail ran, and checks that the log holds the latest of each instance, by version and command, one log read per instance. It reads up to `final.lookbackMillis` before the tail's checkpoint: during the dual run the tail may still be reading what came after, and after `import --final` that last window is what the final pass read once 9.x had stopped. Each stream missing is printed, and the command exits with `4`:

```text
MISSING view-store.view t0/0VZwlu3X00016xF v4: 9.x stream 0VZwlu3X00016xG (command 0VZwlu3X00016xH), committed at 2026-11-03T22:33:01.200Z, is not in the log, which holds v3
```

Import them before the cut-over: one `tail --once` whose `lookbackMillis` reaches back to the earliest one, or `import --restart`. A check that finds nothing missing records how far it read, so the next one reads only what 9.x committed since, less the look-back; `--restart` reads again from each import's start. Where no tail follows 9.x any more, as none ran or its last pass ended more than `final.maxTailAgeMillis` ago, `compare` reads them up to the last one 9.x holds, in one read of the collection that needs no index, and records no position; a stream missing there that 9.x committed since the import or the tail last read, `import` brings in.

**Do not cut over on an unexplained difference.** Zero differences may not be reachable: 9.x snapshots can carry defects that V10 does not reproduce, and some aggregates have no snapshot to compare with. So review the differences kind by kind. Each kind must be explained, as a known 9.x defect or an intended change of semantics, and signed off. Where a field exists on one side only by design, list it in the map's `state.ignore`, and where the Skill renamed a state field, in `state.fields`. Review the kinds in a rehearsal, so the real cut-over only confirms them.

`compare --sample 10` compares 10% of the instances, always the same ones, for quicker iterations.

**Compare in the service's time zone.** A state that turns a date into an instant with the system's zone, `LocalDate.atStartOfDay(ZoneId.systemDefault())` say, rebuilds to another instant in another zone: run `compare` in the zone 9.x ran in (`-Duser.timezone`, or `TZ`), as the V10 service must run.

**A stopped comparison resumes on the same inputs only.** `compare` records its progress after each page, in full and when it compares again, so a run that stops resumes where it stopped and keeps what it found before. Otherwise what it compared no longer stands, and it starts again from the first instance and says why, `<aggregate> is compared in full again from the first instance: <reason>`, when:

- the sample changed since the saved comparison, stopped or completed;
- an earlier version stopped it, which recorded no inputs;
- the map, a Manifest, the classpath (the V10 models), the time zone or the tool changed since it stopped.

**Compared again, only what changed.** Once a full comparison of an aggregate has completed, `compare` compares again only the instances whose result can have changed since the last comparison started:

- the 9.x snapshots taken since then, by their `snapshotTime`, going back the final pass's look-back window (`final.lookbackMillis`), which covers the 9.x nodes' clocks running behind the tool's;
- the instances 9.x committed streams of since then, read on the tail's commit-time index;
- the instances the V10 log holds entries of after where it ended when the last comparison started;
- the instances the last comparison found differing, or that failed.

Its summary gives how many it compared, how many instances differ in all and how many failed; each difference is printed again. It records where it started, so the next `compare` goes on from there. It checks the reservations and the parked entries in full, on every run.

The result is the full comparison's. One instance's comparison reads its 9.x snapshot, its V10 log up to the snapshot's version, and the map, the Manifests, the V10 classes, the sample, the time zone and the tool, and nothing else. The V10 log only grows. So an instance unchanged on both sides compares as it did. That holds when:

- 9.x stamps each snapshot with the time it takes it, by a clock no further behind the tool's than the look-back window. A snapshot stamped earlier than that is not read again;
- the map, the Manifests and the files of the classpath, the sample, the time zone and the tool are the ones the last comparison ran with. The tool checks this with a fingerprint of them.

Otherwise it compares in full, and says why, `<aggregate> is compared in full again: <reason>`, when:

- the last comparison ran with an earlier version, which recorded no position to compare again from;
- the map, a Manifest, the classpath (the V10 models), the sample, the time zone or the tool changed since the last comparison;
- more than 1000 instances differed or failed, too many to record, or one failed whose id holds `\u0000`, which the checkpoints in a PostgreSQL target cannot hold;
- the 9.x store has no commit-time index to read what 9.x committed since. The tail creates it;
- a 9.x snapshot taken since then does not read. One of an instance the map excludes is not read.

`compare --restart` compares in full whatever was recorded. **`compare` is still required before switching traffic**: comparing again makes it short, and its result is the one to sign off.

**Classify each difference** before explaining it:

- **Shape**, a field one side has by design: a V10 field with its default, a field only an older 9.x snapshot holds, a peer's newer class, a number 9.x stored as a string, a decimal 9.x stored with less precision. List it in `state.ignore` once explained.
- **Environment**, which a rerun under the right conditions removes: what 9.x wrote after the import and the tail did not follow, a value computed from the current time, the time zone.
- **Real**: a mapping that dropped an event's effect or a deletion, or logic that changed after the 9.x snapshot was written. Fix the map or the code, or have the domain's owners sign the difference off.

## 6. Write the snapshots

`snapshot`, or `import --snapshots`, writes the V10 snapshot of every imported aggregate at its last version, so V10's queries have data the moment traffic arrives. The V10 service's own snapshot subscription then finds them in place. It also stamps each instance's history with its access attributes ([The access attributes](#_7-the-access-attributes)).

Once a walk has completed, `snapshot` catches up instead: it writes the snapshot of each instance the V10 log holds entries of after where the log ended when that walk started, or the last catch-up, and records where the log ends now. So a walk during the dual run leaves the cut-over only the instances changed since. `snapshot --restart` walks every instance again.

**An instance whose snapshot it cannot write** (a state that does not rebuild, an event the model does not read, an instance 9.x wrote after the import, a snapshot the store refuses, such as one beyond its size limit) is printed as `FAILED` with the reason, and the walk goes on and completes. It records each such instance, up to 1000 of an aggregate. The aggregate's line names them (`…, 2 failed: (0)/order-1, (0)/order-2`), the command exits with `1`, and the type's access walk is not recorded as completed. The next `snapshot` writes those instances first, each once, then catches up as above: a failure costs those instances again, not another walk. One that fails again stays recorded and named, run after run, until its cause is fixed (an `@Upgrade`, the tail for a missing instance). Past 1000 failures of an aggregate the line says so, and the next run walks every instance of it again, then catches up from where the failed walk started; so does the run after a failure whose id holds `\u0000`, which the checkpoints in a PostgreSQL target cannot hold. So a `snapshot` at the cut-over after a dual-run walk that left failures writes those instances and the changes, and fails again, naming them, while any still fails: it never reads as complete. A failure that is not the instance's ends the run instead, naming the instance it was on: a failure of the log or the snapshot store other than its refusal of the record, such as a closed client (`FAILED the run stopped at …`). The run ends with that failure, its exit code included, and the next `snapshot` takes that instance again.

This is safe because a V10 snapshot is a cache of the log: V10 loads an aggregate from its snapshot and the log after it. An instance whose log did not change has the history its snapshot was written from. On MongoDB, an append in flight while the walk read where the log ended can land below that point, and the catch-up does not see it: that instance keeps its older snapshot, and V10 replays the rest of its log when it loads it. A change of the V10 models between two runs is not covered, by the catch-up or by `--restart`: neither writes a snapshot again at a version the store holds.

**Types with millions of instances and concurrency tuning.** Every long step (`import`, reservations, `compare` and `snapshot`) reports its rate, its share done and ETA when the total is known, and a final `worker time:` breakdown by phase so you can see which store or phase bounds the run before changing knobs:

- **`snapshot` and `compare`.** Check `read 9.x ids` / `read 9.x`, `read log`, `replay` / `compare`, `save snapshot` and `stamp`. When `read log` or `save snapshot` dominates and the target store still has CPU and I/O headroom, raise `concurrency` (and `target.poolSize` on PostgreSQL, to at least twice `concurrency`); when `replay` dominates, give the tool JVM more cores.
- **Reservations.** Each page of `pageSize` keys runs one batched 9.x `$in` tenant query, one batched V10 read and one batched V10 write. When network round trips dominate `tenants 9.x`, `lookup V10` or `confirm V10`, use a larger `pageSize` (such as `500` to `1000`).
- **Event streams.** Keep `readParallelism` at `1` or `2` while 9.x serves production traffic so the scan does not hurt 9.x's tail latency, and raise it once 9.x stops writing if `read 9.x` dominates.
- **Leaving snapshots to the V10 nodes.** For an aggregate type with millions of instances where running `snapshot` offline or during the dual run would still take many hours (for example on a small target shard), skip `snapshot` and let the V10 node's own snapshot subscription fill the snapshot store from the log (the [A new snapshot store](../operate/replay#a-new-snapshot-store) path). Until the subscription catches up, snapshot queries for that type answer `rebuilding`, commands load any aggregate without a snapshot yet by replaying its log, and the V10 nodes stamp its history in the background ([The access attributes](#_7-the-access-attributes)).

## 7. The access attributes

The import writes the tags the map names into the domain event the 9.x tags event maps to, so the state holds its access attributes at every version, and the snapshots `snapshot` writes carry them. The streams the import appends carry none. `snapshot` stamps them: beside each instance's snapshot, it stamps the instance's whole history with the attributes of the state it rebuilt, as of the history's last version, as the V10 nodes' access walk would ([Rebuild and Replay](../operate/replay#access-attributes)). Its catch-up stamps again the instances the log changed since, so the final pass's `snapshot` leaves no imported stream without attributes, and none waits for the activation. A stream stamped as of a later version keeps its attributes.

- **The walk is recorded.** Once every 9.x aggregate mapped to a V10 type has written its snapshots without a failure, `snapshot` records the type's access walk as completed for the type's access schema, and prints `<type>: its access walk is recorded as completed for the schema [<schema>]: <n> instances stamped.` The V10 nodes then do not walk the type again when they start or are activated, and `wow.access.walk.pending` reads 0 for it. A stream without attributes they read after that, one `snapshot` did not reach, is stamped by the built-in subscription `wow.access`. A V10 model whose access attributes differ from those `snapshot` ran with walks the type again.
- **What waits for it.** An imported stream not yet stamped is left out of an events query under an access policy, and of an events query, without a policy, by a caller acting as an owner or in a space. A caller of the whole tenant still reads it. A state read, a snapshot query, a version, a time and a trace are not affected: they decide on the state.
- **What it costs.** One stamp of each instance's history, beside its snapshot, under the same `concurrency`. In the final pass, `snapshot` runs inside the write stop of an online cut-over: time it in the rehearsal.
- **Without the snapshots.** When `snapshot` has not run, or failed for an instance of a type, the V10 nodes stamp the type's history once they start, or once they are activated from standby: one node at a time walks it, taking at most `wow.access.walk-share` of the log store's time, 25% by default, so it takes the imported instances divided by its pace, which slows under the commands' load ([Rebuild and Replay](../operate/replay#access-attributes) gives the pace and how to raise it in a maintenance window). Without the share, the rehearsal's 50,000 orders, three to four streams each, took three to four minutes, about 250 a second, on one PostgreSQL, longer than an online cut-over's write stop; run `snapshot` so the nodes have nothing to walk. `wow.access.walk.pending` reads 1 for each type until its walk completes, and the walking node logs `The access walk of <type> is completed: <n> aggregates stamped.` Streams appended after the walk began are stamped as `wow.access` reads them: its lag is `wow.subscription.lag` of the subscription `wow.access`, normally seconds ([Metrics](../reference/observability#metrics)). Switching traffic before then hides those streams from the queries above until they are stamped, and nothing else.

## 8. Start V10 and switch traffic

1. Start the V10 service's nodes. A saga or a reactor of the service's own context does not act on the imported 9.x history: it starts at the end of its log, and passes over every entry up to the cut-over the import recorded however it starts, a cut-over again after a rollback included; a projection starts at the beginning and builds its read model from it. Its transport sink publishes the imported history too, each record up to the cut-over the import recorded marked imported: a peer's saga or reactor passes over it, and a peer's projection builds from it ([Published Streams](../guide/published-streams#history-imported-from-9x)).
2. Switch traffic to V10, and move every external consumer of 9.x topics to the V10 published streams. There is no 9.x-format sink.

A service of an estate takes these steps in the estate's window, with the others ([One window](./cutover#one-window)).

The first start after an import is longer than the next ones: each partition catches up on the imported history before the node owns it. Measure it in the rehearsal, and give the node's start that much time.

V10 parks the aggregate, not the event: a parked aggregate's later events wait while it is parked, and retrying it replays its streams from the failed version on, including streams 9.x had already handled after the failure. Handlers must tolerate that, as they tolerate any redelivery.

## Online cut-over for large systems

This is the exception to the recommended offline window: when a full import takes longer than the service can stop writing, import the history while 9.x still serves, follow what it keeps writing, and stop its writes only for a short final pass.

### Import while 9.x serves

Run steps 1 and 2, then `import` (step 4) without stopping 9.x. 9.x keeps changing keys and executions while you migrate: each import from the start reconciles what earlier runs imported, releasing a key 9.x gave up and resolving an entry whose execution 9.x has since settled.

### Follow 9.x

`tail` follows the streams 9.x commits after the import. 9.x has no position to resume from, so the tail scans by commit time, going back a window each pass, five minutes by default, to catch streams that became visible late; the log's version key absorbs the overlap. A stream whose `createTime` is missing or no time, as only a change by hand leaves it, stops the pass by its name: correct it in the 9.x store, or exclude the instance, into a fresh target when some of its streams were imported already. A `createTime` that holds an array is not supported: when it holds an old number, `tail`, `import --final` and `compare`'s coverage check pass over it, and `check` or `import --restart` finds and refuses it. One whose `createTime` is a date, or whose `_id` is no text, is read again in each pass, up to `pageSize` of them. Each pass ends at the latest stream committed when it starts, so under steady writes a pass still ends, saves the tail's checkpoint and goes on to the next aggregate, and a stream that becomes visible within the window of its commit time is read by a later pass.

The tail reads each event stream collection by a `(createTime, _id)` index, which 9.x does not create. Without it, the tail refuses to start and prints the command that creates it. Creating it writes to the 9.x store, so it is a prerequisite of the cut-over on the 9.x side: build it before the dual run, when it suits the 9.x database, or let the tool create it (`source.createCommitTimeIndex`). A store the tool reads with read-only credentials needs its owner to build it. `check` warns of each mapped collection without it.

`tail` runs until it is stopped. `tail --once` makes one pass. Keep `tail` running until 9.x stops writing: the cut-over's final pass is then `import --final`, which reads from where the tail stopped instead of walking every stream again. Stop the tail before the final pass, which takes the same role: on Kubernetes, delete the tail's Deployment, which ends its current pass and releases its lease.

### V10 on standby

Through this dual run, start the V10 service's nodes on standby, with [`wow.node.standby`](../reference/configuration) set to `true`. A node on standby serves state reads and queries of what the tail imports, and refuses every command with [`wow.node.standby`](../reference/error-codes) (503), so V10 commits nothing of its own before the cut-over. It joins no lease group: no subscription handles anything, no parked entry is retried, and no job or schedule runs. A saga or a reactor that starts at the end of its stream starts where the stream ends when the node is activated, so it never acts on the imported 9.x history.

Import only while the V10 nodes are on standby or stopped, so that nothing writes to V10 before the cut-over. A node can create its types' tables or collections as it starts, on standby too (its query indexes need them), and so record their access walks as completed for its schema. The import claims each type's walk in that one's place once its first streams of that type are in, by the full import or by the tail for a type 9.x had no streams of before, so the nodes walk them when they are activated. On a node that is already running, the built-in subscription `wow.access` stamps each imported stream when it reads it, within its lag; until then an events query under an access policy leaves the stream out ([The access attributes](#_7-the-access-attributes)).

### Compare and snapshot during the dual run

Once the import is done and the tail follows 9.x, run `compare` and `snapshot`. Each walks every instance once and records where it started. At the cut-over, each then works only on what changed since (steps 5 and 6), which keeps the write stop short. Review the differences the full comparison finds now, so the cut-over only confirms them.

### The cut-over

1. Stop 9.x writing and the 9.x compensation service, once no 9.x consumer group lags (step 3).
2. Run the final pass. If `tail` followed 9.x until it stopped, run `import --final`: one tail pass from the tail's checkpoint, then the reserved keys and the compensation executions walked again, since the tail follows neither. It refuses, writing nothing, when an aggregate's tail did not run continuously. Otherwise, or after it refuses, run `import --restart`: a complete pass from the first instance, which takes as long as the whole history.
3. Run `compare` and review the result (step 5). After a full comparison during the dual run, it compares only what changed since, unless it says why it compares in full.
4. Run `snapshot` (step 6). After a walk during the dual run, it writes only the instances the log changed since.
5. Activate every V10 node: `POST /wow/node/activate` on its internal port, with `Wow-Service: <the node's service>` and a JSON body naming who activates it and why (`by`, `reason`). The node joins its lease groups and starts its subscriptions, retries and jobs, admitting commands from when it starts to join; the activation ends the write stop. Its subscriptions start reading once the node has started every partition it takes, so the imported history does not slow the activation down: the projections catch up on it afterwards, at most [`wow.subscription.max-catch-ups`](../reference/configuration) (2) partitions of the node at a time, so the commands it admits meanwhile keep the store, and the `subscriptions` health shows their lag until they have. `GET /wow/node/standby` answers a node's status. A node left on standby keeps refusing commands and takes no partition.
6. Switch traffic to V10, move every external consumer of 9.x topics to the V10 published streams, and remove `wow.node.standby` from the configuration before scaling out or the next release ([Standby for a migration's cut-over](../operate/topology#standby-for-a-migrations-cut-over)).

## Roll back

Until V10 writes anything, rolling back is switching traffic back to 9.x. Once V10 has served writes, 9.x lacks what V10 committed since the cut-over, and `export` writes it back into the 9.x store, for the event types 9.x already had.

**There is a point of no return.** An event V10 writes at a revision beyond the one the map imports into (an event the V10 model moved on with `@Upgrade`), or of a type 9.x never had, has no 9.x form. No Manifest lists Wow's own events, and `export` refuses two kinds of them: `wow.schedule.ScheduleSet` and `wow.schedule.ScheduleCancelled` in an aggregate's stream (check each aggregate's Manifest entry for `schedules`; `<context>.schedule` for `@OnSchedule` jobs stays in V10), and a deletion or restore the map has no entry for because 9.x stored none (map `default_aggregate_deleted` and `default_aggregate_recovered` before the import anyway; `check` only warns). The first such event V10 commits closes the rollback window. Put that moment in the cut-over plan, and decide before then whether to roll back.

1. Stop V10's writes, and keep 9.x stopped. What V10 commits after `export` starts is not exported.
2. Run `export --dry-run`. It scans each V10 context's log and prints, per aggregate type, how many streams 9.x lacks. A stream with a V10-only type is printed as `REFUSED`, and a stream 9.x holds at the same version with other content as `CONFLICT`; either one stops the export before anything is written. Each context ends with a `VERDICT` line: roll back by switching back, roll back by export (and how many streams go back), or no rollback by export, with the time the window closed.
3. Run `export`. It scans again, writes the streams 9.x lacks, resuming from its checkpoint, and skips any stream 9.x already holds. It then compares, per aggregate, how many streams 9.x and V10 hold, and exits with `4` when they differ.
4. Before starting 9.x, reconcile what `export` does not carry back: give 9.x the keys V10 reserved and remove those it released ([Roll back in Cut Over](./cutover#roll-back)), and before the 9.x compensation service starts, settle in 9.x every imported execution of a saga or an event processor that is no longer parked in V10, leaving those of the projections because 9.x has to run them (`export` prints no list of them).
5. Start 9.x. Its snapshots still show the state before the exported streams until 9.x writes those aggregates again or regenerates its snapshots.

Only event streams go back. Reserved keys V10 made, aggregates it parked and its projections' views do not, and 9.x does not publish the exported streams on its event bus. V10 holds a reserved key as a digest alone, so its text must come from the events or the state: check before the cut-over that it can ([Cut Over](./cutover#roll-back)).

A number that is not finite goes back as the string V10 holds (`"NaN"`, `"Infinity"`, `"-Infinity"`), not as the `Decimal128` or the double 9.x held, and a 9.x class that reads that field as a number refuses it. A negative zero goes back as zero.

## A sharded MongoDB

The tool reads a sharded 9.x store and writes a sharded V10 target through the cluster's `mongos` routers. Nothing in it is specific to sharding: it uses what the routers offer any client.

### What is supported

- **The source.** Give `source.uri` the routers (`mongodb://mongos-1,mongos-2/`). The tool reads with the URI's read preference: keep the default, the primary, so a resumed import and the tail read the latest commits. Its reads and counts go through the routers, which leave out the documents a chunk migration has not yet cleaned up, so the balancer may run. Each `<aggregate>_event_stream` needs 9.x's `(aggregateId, version)` index, which the import walks in, unique for `export` ([Roll back](#roll-back)). 9.x's usual shard key, `{aggregateId: "hashed"}`, keeps that index unique, whether 9.x built it before the collection was sharded or after.
- **The target.** Give `target.uri` the routers. The tool creates each V10 collection the first time it touches it and shards it as the nodes would, by the keys in [Sharded clusters](../operate/mongodb#sharded-clusters):
  - the log by `{partition: 1}`, split at each partition and spread over the shards while it is empty;
  - the snapshots by `{tenant_id: 1, aggregate_id: "hashed"}`;
  - the reserved keys by `{tenant_id: 1, key_digest: "hashed"}`.

  The checkpoints, the leases and the failure ledger stay unsharded. The connection's user needs the rights to shard (in addition to `readWrite` on the target database): `clusterManager`, or `enableSharding` (which authorizes `shardCollection`), `splitChunk` and `moveChunk` on the database, `find` on the `config` database (`config.collections` and `config.chunks`), and `listShards` on the cluster.
- **The same choices as the nodes.** Give `target` the nodes' `wow.mongo.sharding` as `sharding` and their `wow.ddl` as `ddl` ([Configuration file](../reference/migrate-data#configuration-file)). With `sharding: none` the tool leaves the collections it creates unsharded. With `ddl: validate` it creates nothing and refuses a target missing a collection. With `ddl: none` it creates nothing, refuses a collection recorded in a format it does not write, and its first write to a collection that is missing or lacks a unique key of Wow's is refused, naming it ([MongoDB](../operate/mongodb#the-collections)). A collection already sharded by another key stops the import with an error that names it.

### What was rehearsed

`ShardedMigrationTest` runs on the repository's sharded cluster: two shards of three members behind two `mongos`, on MongoDB 8.0.38 (`test/mongo-cluster/cluster.sh up sharded`, then `./gradlew :migrate-data:integrationTest -Dwow-test.mongo.url=$(test/mongo-cluster/cluster.sh url sharded)`). It shards the 9.x example's store as a 9.x script usually does: the event streams by `{aggregateId: "hashed"}` and the snapshots by `{_id: "hashed"}`. It builds the unique index before sharding one collection and after sharding the other. It writes 20 copies of each instance, spread over both shards, and runs these through the routers into a target database on the same cluster:

1. `check` and `import`;
2. `import --restart` over a target that already holds part of an instance's history;
3. `compare` (no differences) and `snapshot`;
4. `export` of a stream V10 wrote after.

It checks that the target's log and snapshot collections are sharded by the keys above and that the log's chunks are on both shards. `TargetDdlShardingTest` runs each value of the target's `sharding` and `ddl` there. The cluster runs the MongoDB backend's tests every night. It runs migrate-data's tests only when someone starts them. No real 9.x data has been migrated between sharded clusters, so rehearse yours.

### What the operator redoes, and when

- **The 9.x sharding script.** It names 9.x's collections and keys: do not run it on the V10 names. The tool and the nodes shard the V10 collections as they create them, and a collection that a script has already sharded by another key makes both of them refuse it. Leave the script out of the V10 deployment. To shard by hand, set `wow.mongo.sharding: none` on the nodes and `"sharding": "none"` on the tool's `target`. The tool then creates each collection unsharded as it first writes to it, and you shard them after `import` and `snapshot`, before traffic, by the keys in [Sharded clusters](../operate/mongodb#sharded-clusters). Each key needs an index of its own: for the log, `{partition: 1, _id: 1}`, as its unique keys are partial and no partial index serves a shard key. After the import, the whole log is on the database's primary shard. Spread it by moving partitions as [Sharded clusters](../operate/mongodb#sharded-clusters) says (`moveChunk` with `forceJumbo`). Each move copies the partition's history between shards: time it in the rehearsal. A target of any size is better imported with `sharding: auto`, which shards each collection while it is empty ([#6479](https://github.com/Ahoo-Wang/Wow/issues/6479) asks for a way to shard by hand before the first write). Do not create a V10 collection before Wow does: one without Wow's format record is refused, by name. A collection sharded by another key is refused by the first run that shards it, and MongoDB refuses any key but the partition for a log collection.
- **Hand-made snapshot indexes.** An index made on a 9.x `<aggregate>_snapshot` does not carry over. The V10 snapshots are in `wow_snapshot__<context>__<aggregate>`, with renamed fields:

  | 9.x | V10 |
  | --- | --- |
  | `_id` | `aggregate_id` |
  | `tenantId` | `tenant_id` |
  | `ownerId` | `owner_id` |
  | `spaceId` | `space_id` |
  | `firstEventTime` | `first_event_time` |
  | `eventTime` | `last_event_time` |
  | `tags` | `access`, each tag under the attribute the map names |

  The state stays under `state`, at its own paths, and `deleted` keeps its name. V10 creates the indexes its own queries need: the snapshot's key and `{tenant_id, owner_id}` and `{tenant_id, space_id}` over the snapshots not deleted. Rebuild only those your own queries need, on the new names. Build them after `snapshot` has written the collection and before traffic switches. A build on a full collection takes time inside the window, so time it in the rehearsal. In an online cut-over, build them after the dual run's `snapshot` and before the final pass, which then only adds the changed instances.
- **Event-stream indexes.** An index made for 9.x's event streams has no V10 counterpart: the V10 log keeps its own. A 9.x index the import needs, the `(createTime, _id)` index of the tail, is created on the 9.x side, as [Follow 9.x](#follow-9-x) says.

## Limits

- Only the 9.x MongoDB event store is read. Move a Redis or Elasticsearch event store, or a compensation service on Elasticsearch, to MongoDB in 9.x first.
- A command a saga sent records only the chain's root as its cause, because 9.x keeps only the root.
- An aggregate without a 9.x snapshot cannot be compared; the report gives the share that can.
- Each V10 log store is migrated by its own run, with a map of the aggregates that store holds.
- The import's speed is bound per stream more than per event: an aggregate whose instances hold one stream each imports at the store's round trip. Plan the window from the rehearsal's measurement per aggregate, not from the event count.
