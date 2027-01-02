---
title: Wire Protocols
description: The structures Wow writes across process, storage and version boundaries — event streams, state events, Kafka envelopes, command results, wait signals and cluster messages — and the rules they evolve by.
outline: deep
---

# Wire Protocols

This page lists the structures Wow writes to storage, to Kafka and between nodes: what each field means and how the structures change between versions. Read it when you consume a published stream from a system that is not a Wow service, decode a command result yourself, or need to know what an upgrade may change.

The JSON examples are written by Wow itself: a test encodes each one and fails when the wire form changes.

## Principles

- **Facts, views and transport data are kept apart.** A fact, the event stream of a commit, is written once and never changed. A view, such as a state or a snapshot, is derived from facts and can be rebuilt. Transport data, an open wait or trace context, only helps delivery, and nothing correct depends on it: domain code and queries never see it, and migration and replay drop it.
- **Names, not classes.** Commands, events and error codes are identified by the model's stable names. Classes can be renamed or moved without affecting history.
- **JSON on the wire.** Payloads are JSON, and their schemas are in the Manifest. Numbers keep their exact value and scale: `2.50` stays `2.50`; a negative scale alone is written as the integer it is.
- **Every structure has a format version.** See [Format versions](#format-versions).

## Names

| Name | Form | Example |
| --- | --- | --- |
| Aggregate type | `context.aggregate` | `bank.account` |
| Aggregate reference, as text | `context.aggregate/tenant/id` | `bank.account/t1/alice` |
| Command type | `context.aggregate.Command` | `bank.account.Deposit` |
| Event type | `context.aggregate.Event` | `bank.account.Deposited` |
| Error code | `wow.*` for the framework's; the aggregate's own are prefixed with its type | `wow.wait.timeout`, `bank.account.insufficient-balance` |
| Commit id | `<aggregate reference>@<version>` | `bank.account/t1/alice@2` |

A command type defaults to the command class's simple name, and an event type to the event class's; `@Name` overrides either.

## Common values

These values appear inside most structures.

| Value | JSON | Notes |
| --- | --- | --- |
| Aggregate reference | `{"type": {"context", "name"}, "tenantId", "id"}` | A creation that leaves its id to the server has a null `id` until the server chooses one. `(none)` is never an id: a ref that names it is refused. |
| Scope | `{"ownerId", "spaceId"}` | Either may be null. On a command, the caller's scope; on a commit or a snapshot, the aggregate's after the commit. |
| Causation | `{"correlationId", "causationId"}` | `correlationId` is the root command's id; `causationId` is the direct cause, for a saga's command the commit it handled. A command sent directly by a caller has none and is its own root. |
| Operator | `{"id", "tenantId", "actedElsewhere"}` | Whose name a commit is recorded under: the caller's subject and own tenant; `actedElsewhere` when it acted in another tenant or scope. |
| Hop | `{"stage", "context", "subscription"}` | `stage` is `accepted`, `committed` or `handled`; `subscription` only for `handled`; the snapshot hop is `handled` with the subscription `wow.snapshot`. |

Times are epoch milliseconds.

## Entity tags

A state read answers `ETag: "<version>-<digest>"`: the aggregate's version, then the first 64 bits of the SHA-256 of the body as 16 hex digits. The tag changes with whatever changes what the caller reads, not only with the version.

A conditional header is `*` or a comma-separated list of entity tags, each `"<opaque>"` or weak `W/"<opaque>"` (RFC 9110 §8.8.3). An `If-Match` that is anything else is 400 `wow.request.malformed`; an `If-None-Match` that does not parse is ignored.

- **`If-Match` on a command** compares strongly (RFC 9110 §13.1.1). A strong tag names a version, either as a state read tags it (`"3-0123456789abcdef"`) or alone (`"3"`). The command runs when the aggregate is at that version; otherwise it is 412 `wow.aggregate.version-mismatch`. A command takes one expected version: a list whose tags name the same version is that version, and one naming two or more is 400 `wow.request.malformed`. A weak tag, or a tag that names no version (`"03"`, `"2147483648"`), never matches, and a list of only those gave no version, so is 400 `wow.request.malformed`, not a mismatch. The digest of a state's tag is not compared: the version decides. The lines of an `If-Match` given more than once are one list. `*` on a command that always creates its aggregate is 412; on any other command, unlike RFC 9110, `*` adds no condition, and a missing aggregate stays 404 `wow.aggregate.not-found`.
- **`If-None-Match` on a state read** compares weakly (§13.1.2). `W/` is ignored, `*` matches any state, and a matching tag answers 304.

Every tagged answer, a state read's and a query model's or a dataset's descriptor's, its 304 included, carries `Cache-Control: private, no-cache` (RFC 9111 §5.2.2.4, §5.2.2.7). Who may read it is the caller's, and so is what a state read reads: the same path names an aggregate in each caller's own tenant. So a shared cache in front of the service stores none of it, and a browser's cache keeps it but asks again with `If-None-Match` each time, a 304 when nothing changed.

## Event stream

The event stream is the fact: the events one command produced, committed by one append. It is one entry of the log, and the storage backends lay its fields out as columns or document fields.

| Field | Meaning |
| --- | --- |
| `ref` | The aggregate. |
| `version` | The aggregate's version after this commit: 1 for its first, one more for each next. |
| `commandId`, `requestId` | The command that produced it and its idempotency key. |
| `commandType` | The type name of that command. A request id reused with another known command type, or on another aggregate, is refused (an unknown name on either side when the names differ during a rolling upgrade with `@Alias` answers `503 wow.command.unknown`); with the same type on the same aggregate, it is answered as a retry whatever its body (the body is not compared, and no digest of it is stored). |
| `commitTime` | When it was committed. |
| `appendId` | The append that wrote it: an id of its own for each decision, which a retry of that append keeps. `migrate-data` derives it from the 9.x stream, so an import run again gives the same one. It is for Wow's own checks: whether a commit is a node's own, and whether a snapshot or a sink's mark is of this log's history. A reader still deduplicates by `ref@version`. Never blank; no query shows it. |
| `sourceAppendId` | On the stream of a command a saga sent, the `appendId` of the commit the saga handled; on that of a command a timer sent, the `appendId` of the commit that set the schedule; null on any other. A later command of the same request that names another commit is refused, not answered as a repeat. For Wow's own checks; no query shows it. |
| `events` | Each event's `name`, `revision` and `body`, its data, in order. Schedules set or cancelled are among them, as the system events `wow.schedule.ScheduleSet` and `wow.schedule.ScheduleCancelled`; a `ScheduleSet` holds the scheduled command's body in `command`, a JSON object. |
| `scope` | The aggregate's owner and space after this commit. |
| `access` | The aggregate's access attributes, `owner` and `space` among them: those after this commit, then kept current as they change; null for a stream not stamped. |
| `accessVersion` | The version `access` is of: this commit's own when it was committed with them, a later commit's once that one changed them. Every copy of the attributes, in the log, an index of the streams or a sink's table, keeps the one of the later version; null with `access`. |
| `accessEpoch` | The claim epoch of the access walk under which `access` was written (`0` before any claim). Among two stamps of the same `accessVersion`, the higher epoch stands. |
| `causation` | The chain the command belongs to, if a saga sent it. |
| `headers` | The request facts admission recorded, such as `app_id`, together with Wow's own stream headers: `wow.rejection.code`, `wow.rejection.message`, and `wow.rejection.extensions` (a JSON object, absent when empty) on a rejection that carried events so a reader tells it from an accepted command; `wow.commit.written-at` (epoch milliseconds in decimal) when a creation declared `@OccurredAt` or when `migrate-data` imported the commit from 9.x, in which case `commitTime` is the declared or 9.x time and `wow.commit.written-at` is when it was written; `wow.transformed-from`, `wow.transformed-from-id` (absent when the original request named no aggregate id), and `wow.transformed-assigned` (`"true"` when admission chose the id) when a command transformer rewrote the request; and `wow.migrate.owner` when `migrate-data` filled a missing owner from 9.x. |
| `operator` | Whose name the commit is recorded under; null for an anonymous caller. |
| `keyChanges` | The [reserved keys](../guide/unique-keys) this commit took and gave up; null when it changed none. Only the log keeps them, as `key_changes`, one JSON text `{"hold", "reserved": [{"namespace", "digest", "system"}], "released": […]}`: the id of the hold the commit reserved its keys by, left out when it reserved none, and each key [by its digest](../guide/unique-keys#what-is-stored-of-a-key); an empty list, and a `system` that is false, are left out. No query and no published record shows them. |

Beside the facts, a log entry has a **position**, its sequence number within its partition, and may have **transport data**: the wait context of an open wait, and trace context.

Transport data has one form wherever it goes, the JSON object `{wait, trace}` the envelope and the cluster channel embed; an absent wait and an empty trace are left out. A log stores it as the bytes the node wrote and gives them back unchanged, without reading them, so a field a newer version adds needs no change to any backend.

## Stored log format {#stored-log-format}

Each log backend stores one aggregate type's streams in its own table or collection (`wow_log__<context>__<aggregate>`). The samples below are read directly from the frozen files that the backend shape tests verify; fields not already named in [Event stream](#event-stream) are listed beneath each backend.

### PostgreSQL {#stored-log-postgresql}

Table definition (`CREATE TABLE`):

<!-- sample: backends/postgres/src/test/resources/frozen/postgres-ddl.sql#event_log_aggregate -->

```sql
```

One committed stream row (the column values bound on write; `partition` and `sequence` are assigned by the append statement, `headers` and `key_changes` are stored as JSON text, `events` and `access` as `jsonb`, and `transport` as raw UTF-8 `bytea` bytes):

<!-- sample: backends/postgres/src/test/resources/frozen/postgres-rows.json#log_stream_write -->

```json
```

The same row's `source_append_id` when a saga or a timer sent its command:

<!-- sample: backends/postgres/src/test/resources/frozen/postgres-rows.json#log_source_write -->

```json
```

Columns and constraints beyond the logical event stream:

- **`partition`, `sequence`**: the log entry's position — `partition` is the aggregate's log partition (`-1` for a void row that reserves only `request_id` with `NULL` facts), and `sequence` is its monotonic sequence within that partition (the `PRIMARY KEY`).
- **`tenant_id`, `aggregate_id`**: the flattened `ref` columns (the aggregate type comes from the table name); `(tenant_id, aggregate_id, version)` is the unique `version_key` and `(tenant_id, request_id)` is the unique `request_key`.
- **`owner_id`, `space_id`**: the flattened `scope` columns.
- **`correlation_id`, `causation_id`**: the flattened `causation` columns.
- **`operator_id`, `operator_tenant_id`, `operator_acted_elsewhere`**: the flattened `operator` columns.
- **`access_as_of_epoch`**: the stored column name for `accessEpoch`.
- **`source_append_id`**: the stored column name for `sourceAppendId`; a void row keeps its command's too.
- **`events`, `headers`, `key_changes`, `transport`, `access`**: `events` and `access` are `jsonb`, `headers` and `key_changes` are JSON `text`, and `transport` is opaque UTF-8 JSON `bytea`. A partial index `...__key_changes_ix` on `(tenant_id, aggregate_id, version) WHERE key_changes IS NOT NULL` serves key-release lookups without scanning streams that changed no keys.
- **`...__shape` `CHECK` constraint**: enforces that every row is either a void (`partition = -1` with all eight required fact columns `NULL`) or a stream (`partition >= 0` with `aggregate_id`, `version`, `command_id`, `command_type`, `commit_time`, `events`, `headers`, and `append_id` non-null); optional columns (`owner_id`, `space_id`, `correlation_id`, `causation_id`, `source_append_id`, `key_changes`, `transport`, `operator_*`, `access`, `access_version`, and `access_as_of_epoch`) may be `NULL`.

### MongoDB {#stored-log-mongodb}

One committed stream document (Canonical Extended JSON; shows the pre-insert template with `sequence: 0`, before insert assigns `sequence >= 1` and `_id`):

<!-- sample: backends/mongo/src/test/resources/frozen/mongo-documents.json#log_stream -->

```json
```

One request-void document (reserves `(partition, tenant_id, request_id)` without taking a sequence or aggregate version):

<!-- sample: backends/mongo/src/test/resources/frozen/mongo-documents.json#log_void -->

```json
```

The same two when a saga or a timer sent their command: the `source_append_id` its stream document has (`stream`), and its whole request-void document (`void`):

<!-- sample: backends/mongo/src/test/resources/frozen/mongo-documents.json#log_sourced -->

```json
```

Collection indexes (`shard_key` is created only when Wow shards the collection on a sharded cluster; replica sets create `version_key`, `request_key`, and `key_changes_ix`):

<!-- sample: backends/mongo/src/test/resources/frozen/mongo-indexes.json#indexes.event_log -->

```json
```

Fields and indexes beyond the logical event stream:

- **`_id`**: packed 64-bit integer `(partition << 51) | sequence` assigned at insert time from `partition` and `sequence` (not repeated in the pre-insert template above).
- **`partition`, `sequence`**: the aggregate's log partition and monotonic sequence within that partition (allocated in 256-sequence blocks from `wow_log_partition__<context>`).
- **Omitted optional fields**: unlike PostgreSQL columns, MongoDB omits optional fields that have no value rather than storing `null` (inside `access`, empty `owner` and `space` are omitted while declared attributes keep explicit `null` or `[]`).
- **`tenant_id`, `aggregate_id`**: the flattened `ref` fields (the aggregate type comes from the collection name).
- **`owner_id`, `space_id`**: the flattened `scope` fields.
- **`causation`, `operator`**: embedded BSON documents using snake_case (`correlation_id`, `causation_id`; `id`, `tenant_id`, `acted_elsewhere`).
- **`events`**: embedded BSON array of `{name, revision, body}` where decimals and integers beyond signed 64-bit (`Long`, scale 0) use BSON `Decimal128` (`$numberDecimal`) to preserve exact values and scale.
- **`headers`, `key_changes`**: `headers` is an embedded BSON document of string key-value pairs; `key_changes` is a JSON string.
- **`access_key`**: store-internal tenant-prefixed lookup keys derived from `access` (`<tenantLength>:<tenant><value>`, prefixed with `L` for integers and `B` for booleans) backing sparse per-attribute `access_<name>` indexes; never read back into the record.
- **`access_as_of_epoch`**: the stored field name for `accessEpoch`.
- **`source_append_id`**: the stored field name for `sourceAppendId`, left out when there is none.
- **`transport`**: BSON `Binary` (`subType: "00"`) holding the opaque UTF-8 JSON bytes of `{wait, trace}`.
- **`void`, `gap`, `gap_to`, `gap_node`**: non-stream entries in the same collection — a request void holds only `{partition, tenant_id, request_id, void: true}`, and `source_append_id` when its command named a source commit; a gap placeholder fills unused sequences so tails never stall on holes, carrying `_id`, `partition`, `sequence`, `gap` (`"failed"`, `"unknown"`, `"closed"`, or `"sealed"`), and `gap_node` (the node that wrote the placeholder, present on every gap placeholder), plus `gap_to` on `closed` placeholders (the last sequence of a multi-sequence range), with no `version` or `request_id`.
- **`version_key`, `request_key`, `key_changes_ix`, `shard_key`**: `version_key` (`{partition, aggregate_id, tenant_id, version}`, unique where `version` exists) covers streams only; `request_key` (`{partition, tenant_id, request_id}`, unique where `request_id` exists) covers both streams and voids so a voided request can never commit; `key_changes_ix` (`{partition, tenant_id, aggregate_id, version}`, partial where `key_changes` exists) serves key-release lookups without scanning streams that changed no keys; none of them covers gap placeholders. `shard_key` (`{partition: 1, _id: 1}`) is created only when Wow shards the collection on a sharded cluster (`wow.mongo.sharding: auto` with `ddl: auto`) to support the `{partition: 1}` shard key ([Sharded clusters](../operate/mongodb#sharded-clusters)).

## State event

A state event is a commit together with the aggregate's state after it. Handlers receive it in process, and published streams carry it on Kafka. Its fields are the event stream's, plus:

| Field | Meaning |
| --- | --- |
| `state` | `{version, schemaFingerprint, state}`: the state serialized once when the version committed, with the fingerprint of its JSON's shape, and after it the fields the state was computed without, as in a [snapshot](#snapshot). Null when the aggregate publishes without state. |
| `deleted` | Whether the aggregate is deleted after this commit. |
| `imported` | `true` for a commit `migrate-data` imported from 9.x, up to the context's cut-over; left out otherwise. A saga or a reactor of another context passes over it, since 9.x acted on it. |

Each element of `events` is `{name, revision, body}`. An event whose 0-based stored position in the commit is not its place in `events`, because an earlier event of the same commit was retired, also carries that position as `index`, an integer from 0; otherwise `index` is left out. A subscription derives request IDs and `invocationKey` from the stored position, so another context derives the same ones before and after the retirement. The stored positions rise strictly along `events`: a record that breaks this, or whose `index` is not an integer from 0, cannot be decoded, and a reader parks its aggregate.

Events are upgraded to their current revision before they are published. A schedule's command (`command` of `wow.schedule.ScheduleSet`) is published with what its command type's schema declares, and as `null` when the node holds no schema of that type or the type is one of Wow's own (`wow.schedule.SetSchedule`, `wow.lifecycle.*`): an events query and a trace answer it alike ([Queries](../guide/queries#describe-what-types-cannot)). A published stream's `headers` leave out the client's address and user agent (`remote_ip`, `user_agent`), which stay with the service the request reached; `app_id` and the host's request facts go on.

A published stream has a record for every commit of the aggregate type, so an aggregate's versions on its topic run on without a gap from its first record. A commit whose events the aggregate all retired is published with `events` empty: a Wow subscription passes over it and calls no handler, as for the same commit in the context's own log. A commit that only sets or cancels schedules is published with its `wow.schedule.*` events, as they are in any commit. A version is missing from a topic only where the publishing service's operator skipped a commit its transport sink could not write, where the sink was set to start after the aggregate's first commits, or where the topic's retention removed the aggregate's first versions. A state topic written by a 10.0 pre-release is created again, as every pre-release store is, before a 10.0 release publishes to it.

## Kafka envelope

Every message Wow writes to Kafka is an envelope.

| Part | Content |
| --- | --- |
| Key | The aggregate reference as text; a creation whose id is not chosen yet is keyed by the reference whose id is `(none)/<requestId>`. In the text a `/` within the id is percent-escaped, so the key reads `context.aggregate/tenant/(none)%2F<requestId>`. No [aggregate id](./http#aggregate-ids) holds a `/`, so the key is never that of an aggregate that has an id. A state event and a command name their partition: the one the context's log gives the aggregate, so one aggregate's messages stay in one Kafka partition and in order whatever partitions the topic gains. A receipt goes to the partition its command's `replyTo` names. |
| Headers | `wow-format`, `wow-kind` and `wow-type`: the envelope's format, kind and type, readable without parsing the value. A state event also carries `wow-partitions`, the partition count of the publishing context's log as a decimal number: the record is in partition `partitionOf(ref, count)`, the log's hash described [below](#commands-on-a-topic). A state event without it names no placement: a reader parks its aggregate as undecodable. A reader that does not know a header ignores it. |
| Value | `{format, kind, id, type, payload, transport}`. |

| `kind` | `id` | `type` | `payload` | Topic |
| --- | --- | --- | --- | --- |
| `state-event` | the commit id, `ref@version` | the aggregate type | a [state event](#state-event) | `wow.<context>.<aggregate>.state`, unless the aggregate names another |
| `command` | the command id | the command type | a [command](#commands-on-a-topic) | `wow.<context>.commands` |
| `command-receipt` | the command id | the command type | a [receipt](#receipts) | `wow.<context>.receipts` of the sending context |

A consumer deduplicates by `id`. `transport` is null or holds the `wait` context and the `trace` propagation fields only.

A state event carries the `wait` context while a reader of the stream may answer it and signal the node it names (its `origin`, naming only `service` and `node` — never an internal address): the wait is not past its `deadline`, and the hop it reaches next is a `HANDLED` hop of a subscription of another context than the publishing one, or names no context. The publisher reads no contract of that context, so the record carries the wait whether or not the subscription reads the stream ([Published topics](../operate/security#published-topics)). A wait that goes on or ended in the publishing context (a saga's derived commands carry the rest of its chain), or is past its deadline, is left out of the record. `trace` is that of the sink's handling when it is observed, else the entry's; a record that has neither carries none.

A published state event:

<!-- sample: core/runtime/src/test/resources/protocols/state-event.json -->

```json
```

An event's body and the state are embedded JSON objects, not escaped strings, so a consumer reads values by path.

A rejection that carries events (`reject(code, message, events)`) commits and publishes the same structure, with its rejection recorded in `headers` under `wow.rejection.*` so consumers tell it from an accepted command:

<!-- sample: core/runtime/src/test/resources/protocols/rejection-state-event.json -->

```json
```

## Commands on a topic

A command sent to a context's command topic, and a command forwarded between the nodes of a service, has the same wire form:

| Field | Meaning |
| --- | --- |
| `type` | The command type; the receiver decodes `body` by it, from its Manifest. |
| `id`, `requestId` | The command's id and idempotency key. A saga's command has a request id derived from the commit it handled. A timer's command has one id for both: `wow:` and a UUID derived from the request that set the schedule and the occurrence, so a resend has the same. |
| `ref` | The aggregate it addresses. A producer that wants the order of an aggregate whose id is its owner's writes the owner's id in `ref`, because a command without an id is ordered with no other. |
| `body` | The command's business data, read as a request's body is: a property its command type does not have is refused (`wow.command.malformed`, `unknown-property`). A property given twice is not: the envelope is read whole first, which keeps the last value, and the topic's writers are trusted to write none, as Wow's never do. |
| `expectedVersion` | The version the sender expects the aggregate to be at, or null. |
| `scope`, `operator`, `headers`, `causation` | As admission established them for the root command; a saga's command inherits them. |
| `replyTo` | Only on a command a saga sent to another context: `{context, subscription, ref, version, partition, committed}`, the saga's commit to send the receipt for; `partition` is the partition of the receipts topic the receipt goes to, the one the sending context's log assigns to `ref`; `committed` asks for a receipt on success too. The target writes the receipt where it says, for the execution and aggregate it names, as the topic's writer wrote it ([Restrict the command topics](../operate/security#restrict-the-command-topics)). A `replyTo` that names no execution (a blank `context` or `subscription`, a `context` holding `.`, `:` or `%`, a `version` below 1), or no `partition` or a negative one, makes the record undecodable, which parks its aggregate, never decided ([Reading other contexts' streams](../operate/kafka#reading-other-contexts-streams)); a forward that carries one is refused as malformed. |
| `caller` | Who sent a command that no commit derived, as admission resolved them: `{tenantId, scope, subject, crossScope, attributes, service, tenantLevel, roles}`, `tenantLevel` being whether its resolver states that it reaches the whole tenant (absent, it is false), `roles` being the caller's known roles (an array, possibly empty) or `null` when unknown (absent or `null` on the wire decodes as `null`, for callers rebuilt from facts carrying no roles), and `attributes` holding the claims the target's access policy compares (including standard attributes such as `app` and `credentialKind`; `"roles"` is never an attribute), never a credential or a header. A command with a `causation` has none. Under an access policy, a command with neither is refused. The target's intake admits a command that carries one by its own tenant policy and reserved targets, as its port admits that caller, whoever wrote it, a producer included: a target the caller may not name, a tenant the type does not take, the platform tenant from a caller of another tenant, a `ref` naming another tenant and a subject the framework reserves are refused. Its command authorizers are asked only about a record `relayed` marks (below). A command with no `target` is admitted with its `caller` as written, so the reach of a producer's caller is not checked again. Never recorded in the log. |
| `actingTenant` | The tenant its sender sent it for: the caller's, when the request named no tenant; the execution's for a saga's command; the scheduling aggregate's for a timer's. The target decides the command's tenant from it and the one `ref` names: a `ref` in the acting tenant names none, so a type the target fixes to a tenant is in that tenant. Null when the sender says none (a request that named its tenant, or a producer's command): `ref`'s tenant is then named. |
| `target` | The target a caller's request named, as it named it, for a request another service relayed: `{tenantId, scope}`, each null when the request named none. Its `caller` is then the one the relaying node authenticated, not moved to where it acts, and the target's service admits the command by its own fixed tenants and reserved targets, as its port admits that caller, and authorizes it as `relayed` says. Null for every other command. A target whose `tenantId` is blank makes the record undecodable, which parks its aggregate ([Reading other contexts' streams](../operate/kafka#reading-other-contexts-streams)). |
| `relayed` | Whether a relaying node wrote it for a caller's request, which only that node's relay sets: the target's intake answers such a record for an internal command (`@InternalCommand`) as a command type it does not have, `wow.command.unhandled`, decided from `type` before the body is read: the topic's counterpart of the `404` its public port gives a path with no route. For any other command it asks its own command authorizers about the caller once it has admitted it, before the body is read: the `caller` as written, told that it is one a calling service vouches for (`CommandAction.vouched`, which CoSec's authorizer denies when `wow.cosec.authorizer.enabled` is on), in the tenant and scope its admission decided; a denial is answered with its own code and words. A producer that sets it is answered so too, but for a record whose caller is a service acting as itself (`caller.service = true`), which no relaying node writes: it is refused as `wow.command.malformed`; a record without it, or one that carries no `caller`, is not authorized there. A non-relayed record carrying another service's identity (`caller.service = true`, outside the serving service's own `service:<name>`) is instead checked against the serving service's `wow.callers.<service>.commands` before the body is read, refusing disallowed commands (including `@InternalCommand` and unlisted `wow.*` system commands) with `wow.call.command-forbidden`, matching the internal port. An authorizer that fails gives no answer, which neither refuses the request nor allows it: the command stays on the topic and is tried again, as any technical failure of the intake `wow.commands`. A store's outage pauses the partition, parking nothing, and it goes on once a command of it succeeds; a busy store backs the command off; any other failure, and an attempt past the subscription's timeout, is retried within its budget and then parks the aggregate in the failure ledger, where the command can be retried or skipped, its later commands waiting behind it. A wait for the command ends `FAILED`, `wow.subscription.parked`, once it is parked, or with its own deadline before that; a plan that ends at `ACCEPTED` sees neither. `false` for the service's own records (a topic-routed command, a saga's, the ledger's) whatever caller they carry, and when omitted by a producer. A `null` makes the record undecodable, which parks its aggregate ([Reading other contexts' streams](../operate/kafka#reading-other-contexts-streams)). |
| `assigned` | Whether admission chose the id of a creation that named none: another attempt of the same request may have been given another id, so the request found committed on another aggregate is answered as this request's creation, not as a request id reused there (`wow.command.request-id-reused`). Only admission sets it; nothing a caller sends does. A producer that sets it is answered, for a request committed on another aggregate, with that commit, and only if its caller may reach that aggregate, as every retry is. `false` for every other command, and when omitted by a producer. A `null` makes the record undecodable, which parks its aggregate ([Reading other contexts' streams](../operate/kafka#reading-other-contexts-streams)). |
| `decidedAt` | The time the command is decided at (and checked against its schedule due time), in place of the deciding node's clock; the stream itself still commits at the node's clock (or its `@OccurredAt` time, up to the node's clock). Wow writes it only on a command of a job or timer run by hand with a `now` ([Run a job or timer on demand](../guide/scheduling#run-on-demand)); any other command leaves the property out. Ignored on a `relayed` record. |
| `sourceAppendId` | The `appendId` of the commit a saga's command was derived from, or of the one that set the schedule of a timer's; any other command leaves the property out. A target that holds `requestId` from another commit, or with none recorded, runs nothing, and the record parks. Ignored unless the record carries a saga's or a timer's fields (no `caller`, not `relayed`, a `wow:` `requestId`, an `id` equal to it, and a `causation` or valid schedule context headers); a blank one makes the record malformed. |

The topic's partition is the one the target context's log assigns to `ref`, so the topic has as many partitions as that log. A producer that is not a Wow node sets it on the record, because Kafka's own partitioner picks another; see [Partitioning](#partitioning) for the hash, constants and golden test vectors. The hash is part of the log's storage format and does not change between versions. The wait plan does not travel with the command; the wait context of an open wait goes in `transport`:

<!-- sample: core/runtime/src/test/resources/protocols/command.json -->

```json
```

The wait context names only the service and node id the command came from (`origin`: `service` and `node`, never an internal `host:port` address), the hops still to reach and the absolute deadline. When a signalling node delivers a signal, it resolves `(service, node)` to an internal `host:port` address on its own side — from its live lease memberships within the same service, or from peer discovery (`wow-node` metadata when available, else `GET /wow/internal/members` on a seed of the origin service) across services — and checks that the resolved address is a host and a port (a DNS name, an IPv4 literal or an IPv6 literal in brackets, and a port from 1 to 65535, with no path, query, fragment, user info or scheme) before dialling. When an origin cannot be resolved or resolves to no valid host and port, the signal is dropped cleanly and the waiter ends at its deadline.

## Receipts

The target of a cross-context command writes a receipt to the sending context's receipts topic before it acknowledges the command. A receipt is keyed by the reference of the commit the saga handled and goes to the partition `replyTo.partition` names, so the receipts of one saga aggregate stay in order whatever partitions the topic gains, and its `id` is the command's. The receipts topic has at least as many partitions as the sending context's log; while it lacks the one named, the command is parked at the target. A rejection without events writes nothing to the log, so a target that stops after the receipt, before its checkpoint passes the command, reads the command again and sends its receipt again, with the same `id`; the aggregate's next command on the topic waited for that checkpoint, so the command is decided again on the state it was rejected on, unless a commit reached the aggregate another way meanwhile (a request at the port for a type not routed through the topic, a command derived in process, a forward from another node), which nothing holds: it is then decided on the state it finds. A rejection that carries events commits them to the log before sending the receipt ([Reject with events](../guide/rejections#reject-with-events)), so a replay after a crash finds the request id already committed and answers with the recorded rejection.

| Receipt | Payload |
| --- | --- |
| Rejection | `{outcome, commandId, commandType, ref, error, causation, executionId, operator, scope, headers, version}`, with `outcome` set to `"rejected"` and without the command's body; `version` is the one the rejection's events reached, else the one the decision saw, and `null` for a creation or a command refused before any decision |
| Success, when asked | `{outcome, commandId, commandType, ref, version, result, causation, executionId, operator, scope, headers}`, with `outcome` set to `"committed"` and `result` being the [command result](#command-result) at its `COMMITTED` hop, without the state |

`outcome` is required on every receipt (`"committed"` or `"rejected"`): a missing, non-string, or unrecognized `outcome` makes the record undecodable, which parks the saga aggregate rather than guessing its shape. `executionId` is `{context, subscription, ref, version}`: the saga's handler call the command came from, its subscription named within its context. `headers` holds only the request facts that propagate. Either receipt also carries `sourceAppendId`, the one its command was taken with, which the commands a receipt handler derives name too; left out when the command had none.

A receipt is not signed. What names its subject comes from the command's record (`id`, `type`, `replyTo` as `executionId`, `causation`, `operator`, `scope`, `headers`); only the outcome is the target's (`error` or `result`, `version`, and `ref` once it decided the command). So the receiving context cannot tell the receipt of a command its saga sent from one of a command it never sent, and hands each to its saga as it comes, deduplicating in memory per `(id, kind, sourceAppendId)` (an absent source is distinct from a present one so a replacement commit after a restore still reaches the handler): a receipt read first under a genuine command's `id`, kind and source makes the genuine one dropped as its copy. Who may write the command topics, and the receipts topics, bounds what a receipt can say ([Restrict the command topics](../operate/security#restrict-the-command-topics)). A receipt the target cannot write while its broker answers it, its topic missing, refusing the target or with a partition that takes no writes, parks the command at the target's intake ([Kafka](../operate/kafka#topics)).

<!-- sample: core/runtime/src/test/resources/protocols/command-receipt.json -->

```json
```

## Command result

One structure reports the outcome of a command everywhere outside the kernel: the HTTP response, each event of a server-sent event stream, wait signals, receipts and the clients.

| Field | Meaning |
| --- | --- |
| `format` | The structure's format version. |
| `commandId`, `requestId`, `correlationId` | The command, its idempotency key and the root of its chain. |
| `ref` | The aggregate. |
| `hop` | The hop of the wait plan this result reports. |
| `function` | Who produced it: `{kind, context, processor, name}`. `kind` is `command`, `project`, `react`, `saga` or `system`, the last a built-in subscription of Wow's; for a command, `processor` and `name` are the aggregate and the command; for a subscription, its processor and function (`wow` and `snapshot` for the built-in `wow.snapshot`). |
| `status` | `succeeded`, `rejected` or `failed`. |
| `version` | The aggregate's version after the commit, or unchanged when nothing was appended. |
| `duplicate` | The request had already committed; it was not decided again. |
| `error` | For `rejected` and `failed`: `{code, message, violations, extensions}`, each violation `{path, code, message}`. |
| `results` | Extra results decide returned; present only on the first commit, never on a duplicate. |
| `derived` | For a saga hop: the ids of the commands it sent for this commit. |
| `signalTime` | When the result was produced. |
| `transformedFrom` | When a transformer rewrote the command at admission: `{command, aggregateId}` of the original. |
| `chainEnded`, `pending` | The wait ended before its last hop because a saga sent nothing further: `chainEnded` is true and `pending` lists the hops not reached, in order. |

How the kernel's outcomes map to a result at `committed`:

| Outcome | `status` | Notes |
| --- | --- | --- |
| Committed | `succeeded` | `version` is the new version; `results` as decide returned them |
| Already committed | `succeeded` | `duplicate` is true; no `results` |
| No change | `succeeded` | `version` is unchanged |
| Rejected | `rejected` | `error.code` is the rejection's code; `version` is the one its events reached, else the one the decision saw, and null for a creation; `duplicate` on a retry |
| Contended | `failed` | `wow.command.contended`; retry with the same request id |
| Unknown | `failed` | `wow.command.unknown`; retry with the same request id, which cannot commit twice |
| Wait timed out | `failed` | `wow.wait.timeout`; the waiter stopped waiting, which does not mean the command failed |
| Decision timed out | `failed` | `wow.command.decide-timeout`; the decision did not finish in time and nothing was committed; retry with the same request id |
| History incomplete | `failed` | `wow.aggregate.history-incomplete`; the log lost a version or holds one twice; nothing was committed, and a retry fails alike until the log is restored |

Over HTTP, a successful command answers 200 with the result. A rejection or a failure answers `application/problem+json` (RFC 9457) with `type` set to `urn:wow:error:<code>`, the extension members `code`, `retry`, `violations` and `version`, the aggregate's version the problem answered (a rejection's, or the current one of a state read below its minimum version; never an extension's), and the whole result under `result`, so a client parses one shape either way. With `Accept: text/event-stream`, each result is one event, and the stream closes after the last.

## Wait signal

A hop that completes sends a signal straight to the internal port of the node the command came from. The signal carries the result for that hop:

<!-- sample: core/runtime/src/test/resources/protocols/wait-signal.json -->

```json
```

A node may send several signals to one node as a JSON array of them. The receiving node deduplicates a signal by its wait id, its hop, its command and the function that produced its result (its context and subscription). A rejection at `ACCEPTED`, which a command topic's reader gives a command it refuses before any aggregate decides it, is no copy of the `ACCEPTED` the wait reached: it ends the wait. The node answers 400 to a body that is not signals, or holds a signal of a format it does not read, and 413 to one larger than its internal port takes (`spring.http.codecs.max-in-memory-size`): the sender sends a batch refused as malformed again one signal a request, and one refused as too large by halves, so that a signal the node cannot take costs only itself.

## Cluster channel

The nodes of one service forward commands to each other on their internal ports, naming their service in the `Wow-Service` header. A node takes a forward only from a node of its own service: without the header it answers 401 `wow.auth.unauthenticated`, from another service 403 `wow.auth.forbidden`.

| Message | Fields |
| --- | --- |
| Forward | `{format, command, transport, deadline}`: the [command](#commands-on-a-topic) in its wire form, the transport data (the wait context of an open wait and the trace propagation fields, null when there is neither) and the absolute deadline. |
| Reply | `{format, result, reached, refused, sourceConflict, unchanged}`: either the owner's `result` at `COMMITTED` with the later hops it `reached` at once (and `unchanged: true` when the decision made no change; omitted when `false`), its `result` at `ACCEPTED` (`wow.command.malformed`) when it cannot read the body as the command's type, or `refused` with one of `not-owner`, `expired`, `unknown-type`, `too-large`, `unknown-format` (the forward, or a format it carries, is one the node does not read) and `malformed` (a body the node cannot read as a forward), or `sourceConflict`, `{storedSourceAppendId}`: the target holds the request of a saga's or a timer's command from that source commit, not the one the command names, and nothing ran. `storedSourceAppendId` is left out when the target records none, and `sourceConflict` from every other reply. |
| Parked | `{format, subscription, ref, partition}`: a node that parked an aggregate tells the partition's owner, which then holds the aggregate's later entries back at once. When it is lost, the owner finds the parked entry at its next scan of the failure ledger. |
| Members | `{format, service, members}`: the answer to `GET /wow/internal/members`, listing the live nodes of `service` as one of its nodes knows them, each `{node, address}` (its node id and internal `host:port` address), so a node of another service resolves a wait's `origin` without carrying internal addresses on stored rows or published records. |

A node answers every forward it does not run with a refusal, never with a 400, so its sender knows it was not executed. A forward refused before its deadline is executed by the sending node itself; one refused after it is not executed at all. A reply of a format the sender does not read leaves the outcome unknown to it, as no reply does. A forward that was sent and got no reply by its deadline and the 2 seconds after it is not executed by the sender either: the sender answers that the outcome is unknown, and the caller retries with the same request id.

## Service calls (`Wow-Call`) {#wow-call}

A service's synchronous call to another service carries the root command it acts for in the `Wow-Call` header: unpadded base64url of the JSON of one structure. The edge accepts it from a service identity only and refuses it from any other caller.

| Field | Meaning |
| --- | --- |
| `format` | The structure's format version. |
| `commandId` | The id of the call's command. |
| `tenantId`, `ownerId`, `spaceId` | The root command's tenant, owner and space (the caller's own when `request` is set). |
| `causation` | For the service's own call (a saga's call or the service acting as itself): the root chain (`{correlationId, causationId}`); null when `request` is set. |
| `operator` | Whose name the call acts under; null when none. |
| `wait` | Wait context for a wait following the calling saga: `{waitId, origin, remaining, deadline}`, with `origin` `{node, service}` (never an internal address); null when none. |
| `facts` | The root request's facts that propagate (such as `app_id`). |
| `actingTenant` | The tenant the calling saga's execution acts for, which the target decides its aggregate's tenant from; null when absent (`tenantId` then counts as named). |
| `request` | For a service calling on a caller's behalf (`wow-client` in service mode), with `causation` null: `{crossScope, target, frameworkRequestId, tenantLevel}`. `tenantLevel` says that this caller, who has no owner, reaches its whole tenant; absent, it is false, and on a root with an owner it is malformed. `target` is null or `{tenantId, ownerId, spaceId}`; `frameworkRequestId` marks a request id derived by the framework (`wow:`). A call with both `causation` and `request`, or neither, is malformed. |
| `sourceAppendId` | For a saga's call: the `appendId` of the commit the saga handled; null when none. Ignored unless the call is the service's own and its effective request id (`Wow-Request-Id`, or `commandId` when omitted) starts with `wow:` and equals `commandId`; a blank one is malformed. |

A target that holds the call's request from another source commit, or with none recorded, runs nothing and answers 409 with a problem that has neither `code` nor `result`, and a member `sourceConflict`: `{storedSourceAppendId}`, left empty when the target records none. The calling saga's aggregate parks at once. Only the internal port answers so.

## Snapshot

A snapshot is the latest state of one aggregate with its metadata, as the snapshot stores keep it:

| Field | Meaning |
| --- | --- |
| `ref`, `version` | The aggregate and the version of the last commit folded into the state. |
| `state` | The serialized state. |
| `schemaFingerprint` | The fingerprint of the shape of the state's JSON, 16 hexadecimal characters, the same as a state view's. When the node that computed the state left out fields of the events, which its classes do not know, their names follow: `7c1f0a9be2d45386 without OrderPlaced:com.shop.OrderPlaced.discount`, that is the event, the class that lacks the field and the field, sorted and separated by a comma and a space; `without *` for more than 128. In each of the three parts `%`, `:`, `,`, `*`, a space, a tab and a line break stand as `%` and two upper-case hexadecimal digits (`%2C` for a comma), and so does a `.` in the field, so the last `.` ends the class. Only a node that leaves out every one of them itself goes on from such a state ([What an older node does with a new field](../guide/event-evolution#what-an-older-node-does-with-a-new-field)). |
| `stateRevision` | The aggregate's state revision when the snapshot was written. A snapshot of a lower revision never replaces one of a higher revision. |
| `epoch` | The table claim epoch under which the snapshot was written (`0` before any claim). Rebuilds sweep rows whose `epoch` differs from the table's claim epoch. |
| `staleVersion` | Read-only mark set by the store when a save could not replace the row or left it incomplete; null when clean. A rebuild clears it when rewriting at or above that version. |
| `scope`, `access`, `deleted` | The aggregate's owner and space, its declared access attributes and its deletion mark, as of the last commit. |
| `firstEventTime`, `lastEventTime` | The commit times of its first and last commits. |
| `appendId` | The `appendId` of its last commit. A snapshot whose own is not that of the log's commit at its version is of a history the log lost, and is not used; one without it is refused. For Wow's own checks: a reader still deduplicates by `ref@version`. |
| `operator`, `firstOperator` | The operators of its last and first commits. |
| `schedules` | The schedules it keeps, each rule by its key. |

The `snapshot` query model reads them as its system fields, flattened: `tenantId`, `aggregateId`, `version`, `ownerId`, `spaceId`, `deleted`, `access`, `firstEventTime`, `lastEventTime`, `operator`, `firstOperator`, `schedules` and `state`; `schemaFingerprint`, `stateRevision`, `epoch`, `staleVersion` and `appendId` are not among them.

## Partitioning

The partition hash is part of the storage and wire format (`me.ahoo.wow.spi.log.Partitioner`): every node, third-party storage backend and non-JVM producer must produce the same slot and partition for every key, and it does not change between versions.

- **Key text.** Fields are joined raw as UTF-8, without `AggregateRef`'s percent-escaping:
  - Aggregate partition: `context.aggregate/tenant/id`
  - Request partition (id-less creation and request lookup): `context.aggregate/tenant?requestId`
- **Hash and mixer.** Compute 64-bit unsigned FNV-1a over the key's UTF-8 bytes (offset basis `0xcbf29ce484222325`, prime `0x100000001b3`, wrapping 64-bit multiplication), then finish with MurmurHash3's 64-bit mixer `fmix64` (`h ^= h >>> 33; h *= 0xff51afd7ed558ccd; h ^= h >>> 33; h *= 0xc4ceb9fe1a85ec53; h ^= h >>> 33`, logical right shift and wrapping 64-bit multiplication).
- **Slots and partitions.** `slot = h & 4095` (out of `4096` fixed slots; on the JVM `Math.floorMod(signedH, 4096)` is bit-identical to `unsignedH & 0xFFF`), and `partition = slot % partitions` (equivalently `h & (partitions - 1)`). Valid partition counts are powers of two dividing `4096` (`1, 2, 4, …, 4096`), so doubling `partitions` splits every partition `p` only into `p` and `p + P`.

Non-JVM implementations (such as Rust, Go or TypeScript backends and producers) can verify exact bit parity against the golden test vectors pinned by `PartitionerTest`:

<!-- sample: core/spi/src/test/resources/protocols/partitioner-golden.json -->

```json
```

## Format versions

The structures with a format version are: the log entry's facts and transport data, the snapshot record, the state event, the command's wire form, the command result, the wait signal, the Kafka envelope, the cluster channel's messages and the call a service's synchronous call carries (`Wow-Call`).

- Logs and snapshot stores record their format version per table. Every message on the wire carries its own, `format`.
- **A format a reader does not read is refused**, never read as its own: a node refuses a forward of another format (`unknown-format`), answers 400 to signals of another format, or with a result of one, and 400 `wow.command.malformed` to a `Wow-Call` of another; a sender reads a forward's reply of another format as an unknown outcome, and both the Kotlin and TypeScript clients read a `CommandResult` of another format as `wow.command.unknown` (safe to retry with the same request id) and drop an unsupported `result` embedded in a problem. Each is a comparison of a number the reader has already read.
- **Adding is not a format change.** A new optional field with a default keeps the format version. Readers ignore fields they do not know, and fill in the default for a field that is missing; writers never write a defaulted member as `null`. A removal or change of meaning takes two minors (readers first, writers in the next), a forward refusal always means "not run", and internal routes and `Wow-` header names are only added within 10.x (the internal port and call routes ignore unknown `Wow-` headers). On PostgreSQL such a field is a column added within the format (`ALTER TABLE … ADD COLUMN IF NOT EXISTS`; 10.0 adds none, every column it has is in its table's `CREATE TABLE`): `ddl: auto` adds it to a table made before it, and `validate` refuses the table without it, naming the statement.
- **A value a newer writer added** to a result's status, a hop's stage or a function's kind is read as `UNKNOWN`, wherever a node reads it: a log entry's transport, a topic's envelope, the cluster channel, a peer's `Wow-Call`. A node never treats an unknown result status as a success or a business rejection (each runtime source retries it as `wow.command.unknown` under the same request id, and the answers over HTTP and in process say `wow.command.unknown`, 503, as do the clients: safe to send again with the same request id); an unknown wait hop stage is dropped so a wait on a new stage times out until every node knows it, never giving a wrong answer. A server still refuses an unknown value in a client's request, and peer reads fail closed (400) on unknown query members, parameters or `Wow-Reveal` values.
- **A value every node reads before one writes it.** A schedule rule's kind (`at`, `after`, `cron`), a cron rule's `misfire` and a timer's status have no `UNKNOWN`, since a node that cannot read one can neither load the aggregate whose schedule it is nor settle its timer. A new one is added in two steps instead. The minor whose nodes first read it does not let an application write it (a Kotlin source cannot name the `misfire` case, and `wow.schedules.<name>.misfire` refuses it at start), and the next minor does. So two adjacent minors side by side, and a rollback one minor down, read what either writes. The timer stores also skip a row whose rule they cannot read when they read many, and name it when they read one.
- **Within a major version**, a new field is first read by one minor version and written only by the next, so two adjacent minor versions can run side by side during a rolling upgrade.
- **A change old readers cannot read** waits for the next major version, whose migration tool converts the data.

A reader refuses an envelope whose `format` it does not know, and an envelope `kind` it does not know.
