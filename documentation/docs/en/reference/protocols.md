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
| `events` | Each event's `name`, `revision` and `body`, its data, in order. Schedules set or cancelled are among them, as the system events `wow.schedule.ScheduleSet` and `wow.schedule.ScheduleCancelled`; a `ScheduleSet` holds the scheduled command's body in `command`, a JSON object. |
| `scope` | The aggregate's owner and space after this commit. |
| `access` | The aggregate's access attributes, `owner` and `space` among them: those after this commit, then kept current as they change; null for a stream not stamped. |
| `accessVersion` | The version `access` is of: this commit's own when it was committed with them, a later commit's once that one changed them. Every copy of the attributes, in the log, an index of the streams or a sink's table, keeps the one of the later version; null with `access`. |
| `accessEpoch` | The claim epoch of the access walk under which `access` was written (`0` before any claim). Among two stamps of the same `accessVersion`, the higher epoch stands. |
| `causation` | The chain the command belongs to, if a saga sent it. |
| `headers` | The request facts admission recorded, such as `app_id`, together with Wow's own stream headers: `wow.rejection.code`, `wow.rejection.message`, and `wow.rejection.extensions` (a JSON object, absent when empty) on a rejection that carried events so a reader tells it from an accepted command; `wow.commit.written-at` (epoch milliseconds in decimal) when a creation declared `@OccurredAt`, in which case `commitTime` is the declared time; `wow.transformed-from`, `wow.transformed-from-id`, and `wow.transformed-assigned` (`"true"` when admission chose the id) when a command transformer rewrote the request; and `wow.migrate.owner` when `migrate-data` filled a missing owner from 9.x. |
| `operator` | Whose name the commit is recorded under; null for an anonymous caller. |
| `keyChanges` | The [reserved keys](../guide/unique-keys) this commit took and gave up; null when it changed none. Only the log keeps them, as `key_changes`, one JSON text `{"hold", "reserved": [{"namespace", "digest", "system"}], "released": […]}`: the id of the hold the commit reserved its keys by, left out when it reserved none, and each key [by its digest](../guide/unique-keys#what-is-stored-of-a-key); an empty list, and a `system` that is false, are left out. No query and no published record shows them. |

Beside the facts, a log entry has a **position**, its sequence number within its partition, and may have **transport data**: the wait context of an open wait, and trace context.

Transport data has one form wherever it goes, the JSON object `{wait, trace}` the envelope and the cluster channel embed; an absent wait and an empty trace are left out. A log stores it as the bytes the node wrote and gives them back unchanged, without reading them, so a field a newer version adds needs no change to any backend.

## Stored log format {#stored-log-format}

Each log backend stores one aggregate type's streams in its own table or collection (`wow_log__<context>__<aggregate>`). The samples below come directly from the frozen files that the backend shape tests verify; fields not already named in [Event stream](#event-stream) are listed beneath each backend.

### PostgreSQL {#stored-log-postgresql}

Table definition (`CREATE TABLE`):

<!-- sample: backends/postgres/src/test/resources/frozen/postgres-ddl.sql#event_log_aggregate -->

```sql
CREATE TABLE IF NOT EXISTS "wow_log__shop__order" (
    partition integer NOT NULL,
    sequence bigint NOT NULL,
    tenant_id text COLLATE "C" NOT NULL,
    aggregate_id text COLLATE "C",
    version integer,
    command_id text,
    request_id text COLLATE "C" NOT NULL,
    command_type text,
    commit_time bigint,
    events jsonb,
    owner_id text,
    space_id text,
    correlation_id text,
    causation_id text,
    headers text,
    key_changes text,
    transport bytea,
    operator_id text,
    operator_tenant_id text,
    operator_acted_elsewhere boolean,
    access jsonb,
    access_version integer,
    access_as_of_epoch integer,
    CONSTRAINT "wow_log__shop__order__pkey" PRIMARY KEY (partition, sequence),
    CONSTRAINT "wow_log__shop__order__version_key" UNIQUE (tenant_id, aggregate_id, version),
    CONSTRAINT "wow_log__shop__order__request_key" UNIQUE (tenant_id, request_id),
    CONSTRAINT "wow_log__shop__order__shape" CHECK (
        (partition = -1 AND aggregate_id IS NULL AND version IS NULL AND command_id IS NULL AND command_type IS NULL AND commit_time IS NULL AND events IS NULL AND headers IS NULL)
        OR (partition >= 0 AND aggregate_id IS NOT NULL AND version IS NOT NULL AND command_id IS NOT NULL AND command_type IS NOT NULL AND commit_time IS NOT NULL AND events IS NOT NULL AND headers IS NOT NULL)
    )
);
```

One committed stream row (the values written to its columns; `headers` and `key_changes` are stored as JSON text, `events` and `access` as `jsonb`, and `transport` as raw UTF-8 `bytea` bytes):

<!-- sample: backends/postgres/src/test/resources/frozen/postgres-rows.json#log_stream_write -->

```json
{
  "tenant_id": "t1",
  "aggregate_id": "ord-1",
  "version": 2,
  "command_id": "cmd-2",
  "request_id": "req-2",
  "command_type": "shop.order.Pay",
  "commit_time": 1760950800000,
  "events": [
    {
      "name": "shop.order.Paid",
      "revision": 1,
      "body": {
        "amount": 19.50,
        "currency": "USD"
      }
    }
  ],
  "owner_id": "u-owner",
  "space_id": "sp-1",
  "correlation_id": "corr-1",
  "causation_id": "shop.cart/t1/c-1@1",
  "headers": {
    "app_id": "checkout-web"
  },
  "key_changes": "{\"hold\":\"hold-1\",\"reserved\":[{\"namespace\":\"order-no\",\"digest\":\"67e8350fa8acce40f76b5bd3c154fe87c0410ad8318f44fe815c7012071053b6\"},{\"namespace\":\"sys-lock\",\"digest\":\"97f3bd9cf8152e977f14049658a9bda19ae80d5c1cf39fe6593f1dcc8935cb51\",\"system\":true}],\"released\":[{\"namespace\":\"order-no\",\"digest\":\"3f9dabfc02f925871a769127d7f1c1ed3f1385e34d81bad263cb7eab1e88d447\"}]}",
  "transport": "{\"trace\":{\"traceparent\":\"00-abc-01\"}}",
  "operator_id": "u-op",
  "operator_tenant_id": "t1",
  "operator_acted_elsewhere": true,
  "access": {
    "owner": "u-owner",
    "space": "sp-1",
    "region": "eu",
    "tags": [
      "vip",
      "gold"
    ],
    "empty": null
  },
  "access_version": 2,
  "access_as_of_epoch": 1
}
```

Columns and constraints beyond the logical event stream:

- **`partition`, `sequence`**: the log entry's position — `partition` is the aggregate's log partition (`-1` for a void row that reserves only `request_id` with `NULL` facts), and `sequence` is its monotonic sequence within that partition (the `PRIMARY KEY`).
- **`tenant_id`, `aggregate_id`**: the flattened `ref` columns (the aggregate type comes from the table name); `(tenant_id, aggregate_id, version)` is the unique `version_key` and `(tenant_id, request_id)` is the unique `request_key`.
- **`owner_id`, `space_id`**: the flattened `scope` columns.
- **`correlation_id`, `causation_id`**: the flattened `causation` columns.
- **`operator_id`, `operator_tenant_id`, `operator_acted_elsewhere`**: the flattened `operator` columns.
- **`access_as_of_epoch`**: the stored column name for `accessEpoch`.
- **`events`, `headers`, `key_changes`, `transport`, `access`**: `events` and `access` are `jsonb`, `headers` and `key_changes` are JSON `text`, and `transport` is opaque UTF-8 JSON `bytea`.
- **`...__shape` `CHECK` constraint**: enforces that every row is either a void (`partition = -1` with `NULL` stream columns) or a complete stream (`partition >= 0` with non-null stream columns).

### MongoDB {#stored-log-mongodb}

One committed stream document (Canonical Extended JSON):

<!-- sample: backends/mongo/src/test/resources/frozen/mongo-documents.json#log_stream -->

```json
{
  "partition": {
    "$numberInt": "3"
  },
  "sequence": {
    "$numberLong": "0"
  },
  "tenant_id": "t1",
  "aggregate_id": "ord-1",
  "version": {
    "$numberInt": "2"
  },
  "command_id": "cmd-2",
  "request_id": "req-2",
  "command_type": "shop.order.Pay",
  "commit_time": {
    "$numberLong": "1760950800000"
  },
  "events": [
    {
      "name": "shop.order.Paid",
      "revision": {
        "$numberInt": "1"
      },
      "body": {
        "amount": {
          "$numberDecimal": "19.50"
        },
        "currency": "USD"
      }
    }
  ],
  "owner_id": "u-owner",
  "space_id": "sp-1",
  "causation": {
    "correlation_id": "corr-1",
    "causation_id": "shop.cart/t1/c-1@1"
  },
  "headers": {
    "app_id": "checkout-web"
  },
  "key_changes": "{\"hold\":\"hold-1\",\"reserved\":[{\"namespace\":\"order-no\",\"digest\":\"67e8350fa8acce40f76b5bd3c154fe87c0410ad8318f44fe815c7012071053b6\"},{\"namespace\":\"sys-lock\",\"digest\":\"97f3bd9cf8152e977f14049658a9bda19ae80d5c1cf39fe6593f1dcc8935cb51\",\"system\":true}],\"released\":[{\"namespace\":\"order-no\",\"digest\":\"3f9dabfc02f925871a769127d7f1c1ed3f1385e34d81bad263cb7eab1e88d447\"}]}",
  "operator": {
    "id": "u-op",
    "tenant_id": "t1",
    "acted_elsewhere": true
  },
  "access": {
    "owner": "u-owner",
    "space": "sp-1",
    "region": "eu",
    "tags": [
      "vip",
      "gold"
    ],
    "empty": null
  },
  "access_key": {
    "owner": "2:t1u-owner",
    "space": "2:t1sp-1",
    "region": "2:t1eu",
    "tags": [
      "2:t1vip",
      "2:t1gold"
    ]
  },
  "access_version": {
    "$numberInt": "2"
  },
  "access_as_of_epoch": {
    "$numberInt": "3"
  },
  "transport": {
    "$binary": {
      "base64": "eyJ0cmFjZSI6eyJ0cmFjZXBhcmVudCI6IjAwLWFiYy0wMSJ9fQ==",
      "subType": "00"
    }
  }
}
```

Collection indexes:

<!-- sample: backends/mongo/src/test/resources/frozen/mongo-indexes.json#indexes.event_log -->

```json
[
  {
    "key": {
      "partition": 1,
      "aggregate_id": 1,
      "tenant_id": 1,
      "version": 1
    },
    "name": "version_key",
    "unique": true,
    "partialFilterExpression": {
      "version": {
        "$exists": true
      }
    }
  },
  {
    "key": {
      "partition": 1,
      "tenant_id": 1,
      "request_id": 1
    },
    "name": "request_key",
    "unique": true,
    "partialFilterExpression": {
      "request_id": {
        "$exists": true
      }
    }
  },
  {
    "key": {
      "partition": 1,
      "_id": 1
    },
    "name": "shard_key"
  }
]
```

Fields and indexes beyond the logical event stream:

- **`_id`**: packed 64-bit integer `(partition << 51) | sequence` assigned at insert time from `partition` and `sequence` (not repeated in the field template above).
- **`partition`, `sequence`**: the aggregate's log partition and monotonic sequence within that partition (allocated in 256-sequence blocks from `wow_log_partition__<context>`).
- **`tenant_id`, `aggregate_id`**: the flattened `ref` fields (the aggregate type comes from the collection name).
- **`owner_id`, `space_id`**: the flattened `scope` fields.
- **`causation`, `operator`**: embedded BSON documents using snake_case (`correlation_id`, `causation_id`; `id`, `tenant_id`, `acted_elsewhere`).
- **`events`**: embedded BSON array of `{name, revision, body}` where decimals use BSON `Decimal128` (`$numberDecimal`) to preserve exact scale.
- **`headers`, `key_changes`**: `headers` is an embedded BSON document of string key-value pairs; `key_changes` is a JSON string.
- **`access_key`**: store-internal tenant-prefixed lookup keys derived from `access` (`<tenantLength>:<tenant><value>`, prefixed with `L` for integers and `B` for booleans) backing sparse per-attribute `access_<name>` indexes; never read back into the record.
- **`access_as_of_epoch`**: the stored field name for `accessEpoch`.
- **`transport`**: BSON `Binary` (`subType: "00"`) holding the opaque UTF-8 JSON bytes of `{wait, trace}`.
- **`version_key`, `request_key`, `shard_key`**: `version_key` (`{partition, aggregate_id, tenant_id, version}`, unique where `version` exists) and `request_key` (`{partition, tenant_id, request_id}`, unique where `request_id` exists) enforce uniqueness while skipping gap placeholders; `shard_key` (`{partition: 1, _id: 1}`) collocates each partition's streams and tail scans on one shard.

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
| Key | The aggregate reference as text; a creation whose id is not chosen yet is keyed `context.aggregate/tenant/(none):<requestId>`. A state event and a command name their partition: the one the context's log gives the aggregate, so one aggregate's messages stay in one Kafka partition and in order whatever partitions the topic gains. A receipt is placed by its key's hash. |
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
{
  "format": 1,
  "kind": "state-event",
  "id": "bank.account/t1/alice@2",
  "type": "bank.account",
  "payload": {
    "ref": {
      "type": {
        "context": "bank",
        "name": "account"
      },
      "tenantId": "t1",
      "id": "alice"
    },
    "version": 2,
    "commandId": "c-2",
    "requestId": "r-2",
    "commandType": "bank.account.Deposit",
    "commitTime": 1760950800000,
    "events": [
      {
        "name": "bank.account.Deposited",
        "revision": 1,
        "body": {
          "amount": 100
        }
      }
    ],
    "state": {
      "version": 2,
      "schemaFingerprint": "43bfa906ccc015f9",
      "state": {
        "owner": "Alice",
        "balance": 100
      }
    },
    "scope": {
      "ownerId": "u-42",
      "spaceId": null
    },
    "deleted": false,
    "access": null,
    "accessVersion": null,
    "accessEpoch": 0,
    "causation": null,
    "headers": {
      "app_id": "teller-app"
    },
    "operator": {
      "id": "u-42",
      "tenantId": "t1",
      "actedElsewhere": false
    }
  },
  "transport": null
}
```

An event's body and the state are embedded JSON objects, not escaped strings, so a consumer reads values by path.

A rejection that carries events (`reject(code, message, events)`) commits and publishes the same structure, with its rejection recorded in `headers` under `wow.rejection.*` so consumers tell it from an accepted command:

<!-- sample: core/runtime/src/test/resources/protocols/rejection-state-event.json -->

```json
{
  "format": 1,
  "kind": "state-event",
  "id": "bank.account/t1/alice@3",
  "type": "bank.account",
  "payload": {
    "ref": {
      "type": {
        "context": "bank",
        "name": "account"
      },
      "tenantId": "t1",
      "id": "alice"
    },
    "version": 3,
    "commandId": "c-3",
    "requestId": "r-3",
    "commandType": "bank.account.Withdraw",
    "commitTime": 1760950801000,
    "events": [
      {
        "name": "bank.account.WithdrawalRefused",
        "revision": 1,
        "body": {
          "amount": 150
        }
      }
    ],
    "state": {
      "version": 3,
      "schemaFingerprint": "43bfa906ccc015f9",
      "state": {
        "owner": "Alice",
        "balance": 20
      }
    },
    "scope": {
      "ownerId": "u-42",
      "spaceId": null
    },
    "deleted": false,
    "access": null,
    "accessVersion": null,
    "accessEpoch": 0,
    "causation": null,
    "headers": {
      "app_id": "teller-app",
      "wow.rejection.code": "bank.account.insufficient-balance",
      "wow.rejection.message": "The balance is 20.",
      "wow.rejection.extensions": "{\"balance\":20}"
    },
    "operator": {
      "id": "u-42",
      "tenantId": "t1",
      "actedElsewhere": false
    }
  },
  "transport": null
}
```

## Commands on a topic

A command sent to a context's command topic, and a command forwarded between the nodes of a service, has the same wire form:

| Field | Meaning |
| --- | --- |
| `type` | The command type; the receiver decodes `body` by it, from its Manifest. |
| `id`, `requestId` | The command's id and idempotency key. A saga's command has a request id derived from the commit it handled. |
| `ref` | The aggregate it addresses. A producer that wants the order of an aggregate whose id is its owner's writes the owner's id in `ref`, because a command without an id is ordered with no other. |
| `body` | The command's business data, read as a request's body is: a property its command type does not have is refused (`wow.command.malformed`, `unknown-property`). A property given twice is not: the envelope is read whole first, which keeps the last value, and the topic's writers are trusted to write none, as Wow's never do. |
| `expectedVersion` | The version the sender expects the aggregate to be at, or null. |
| `scope`, `operator`, `headers`, `causation` | As admission established them for the root command; a saga's command inherits them. |
| `replyTo` | Only on a command a saga sent to another context: `{context, subscription, ref, version, committed}`, the saga's commit to send the receipt for; `committed` asks for a receipt on success too. The target writes the receipt where it says, for the execution and aggregate it names, as the topic's writer wrote it ([Restrict the command topics](../operate/security#restrict-the-command-topics)). A `replyTo` that names no execution (a blank `context` or `subscription`, a `context` holding `.`, `:` or `%`, a `version` below 1) makes the record undecodable, which parks its aggregate, never decided ([Reading other contexts' streams](../operate/kafka#reading-other-contexts-streams)); a forward that carries one is refused as malformed. |
| `caller` | Who sent a command that no commit derived, as admission resolved them: `{tenantId, scope, subject, crossScope, attributes, service, tenantLevel}`, `tenantLevel` being whether its resolver states that it reaches the whole tenant (absent, it is false), and the claims the target's access policy compares (including standard attributes such as `roles`, `app`, and `credentialKind`), never a credential or a header. A command with a `causation` has none. Under an access policy, a command with neither is refused. The target's intake admits a command that carries one by its own tenant policy and reserved targets, as its port admits that caller, whoever wrote it, a producer included: a target the caller may not name, a tenant the type does not take, the platform tenant from a caller of another tenant, a `ref` naming another tenant and a subject the framework reserves are refused. Its command authorizers are asked only about a record `relayed` marks (below). A command with no `target` is admitted with its `caller` as written, so the reach of a producer's caller is not checked again. Never recorded in the log. |
| `actingTenant` | The tenant its sender sent it for: the caller's, when the request named no tenant; the execution's for a saga's command; the scheduling aggregate's for a timer's. The target decides the command's tenant from it and the one `ref` names: a `ref` in the acting tenant names none, so a type the target fixes to a tenant is in that tenant. Null when the sender says none (a request that named its tenant, or a producer's command): `ref`'s tenant is then named. |
| `target` | The target a caller's request named, as it named it, for a request another service relayed: `{tenantId, scope}`, each null when the request named none. Its `caller` is then the one the relaying node authenticated, not moved to where it acts, and the target's service admits the command by its own fixed tenants and reserved targets, as its port admits that caller, and authorizes it as `relayed` says. Null for every other command. A target whose `tenantId` is blank makes the record undecodable, which parks its aggregate ([Reading other contexts' streams](../operate/kafka#reading-other-contexts-streams)). |
| `relayed` | Whether a relaying node wrote it for a caller's request, which only that node's relay sets: the target's intake answers such a record for an internal command (`@InternalCommand`) as a command type it does not have, `wow.command.unhandled`, decided from `type` before the body is read: the topic's counterpart of the `404` its public port gives a path with no route. For any other command it asks its own command authorizers about the caller once it has admitted it, before the body is read: the `caller` as written, told that it is one a calling service vouches for (`CommandAction.vouched`, which CoSec's authorizer denies when `wow.cosec.authorizer.enabled` is on), in the tenant and scope its admission decided; a denial is answered with its own code and words. A producer that sets it is answered so too, but for a record whose caller is a service acting as itself (`caller.service = true`), which no relaying node writes: it is refused as `wow.command.malformed`; a record without it, or one that carries no `caller`, is not authorized there. A non-relayed record carrying another service's identity (`caller.service = true`, outside the serving service's own `service:<name>`) is instead checked against the serving service's `wow.callers.<service>.commands` before the body is read, refusing disallowed commands (including `@InternalCommand` and unlisted `wow.*` system commands) with `wow.call.command-forbidden`, matching the internal port. An authorizer that fails gives no answer, which neither refuses the request nor allows it: the command stays on the topic and is tried again, as any technical failure of the intake `wow.commands`. A store's outage pauses the partition, parking nothing, and it goes on once a command of it succeeds; a busy store backs the command off; any other failure, and an attempt past the subscription's timeout, is retried within its budget and then parks the aggregate in the failure ledger, where the command can be retried or skipped, its later commands waiting behind it. A wait for the command ends `FAILED`, `wow.subscription.parked`, once it is parked, or with its own deadline before that; a plan that ends at `ACCEPTED` sees neither. `false` for the service's own records (a topic-routed command, a saga's, the ledger's) whatever caller they carry, and when omitted by a producer. A `null` makes the record undecodable, which parks its aggregate ([Reading other contexts' streams](../operate/kafka#reading-other-contexts-streams)). |
| `assigned` | Whether admission chose the id of a creation that named none: another attempt of the same request may have been given another id, so the request found committed on another aggregate is answered as this request's creation, not as a request id reused there (`wow.command.request-id-reused`). Only admission sets it; nothing a caller sends does. A producer that sets it is answered, for a request committed on another aggregate, with that commit, and only if its caller may reach that aggregate, as every retry is. `false` for every other command, and when omitted by a producer. A `null` makes the record undecodable, which parks its aggregate ([Reading other contexts' streams](../operate/kafka#reading-other-contexts-streams)). |
| `decidedAt` | The time the command is decided and committed at, in place of the deciding node's clock. Wow writes it only on a command of a job or timer run by hand with a `now` ([Run a job or timer on demand](../guide/scheduling#run-on-demand)); any other command leaves the property out. Ignored on a `relayed` record. |

The topic's partition is the one the target context's log assigns to `ref`, so the topic has as many partitions as that log. A producer that is not a Wow node sets it on the record, because Kafka's own partitioner picks another; see [Partitioning](#partitioning) for the hash, constants and golden test vectors. The hash is part of the log's storage format and does not change between versions. The wait plan does not travel with the command; the wait context of an open wait goes in `transport`:

<!-- sample: core/runtime/src/test/resources/protocols/command.json -->

```json
{
  "format": 1,
  "kind": "command",
  "id": "c-3",
  "type": "bank.account.Withdraw",
  "payload": {
    "type": "bank.account.Withdraw",
    "id": "c-3",
    "requestId": "wow:b3281c3c-75c1-38a4-8549-5990c7fa0812",
    "ref": {
      "type": {
        "context": "bank",
        "name": "account"
      },
      "tenantId": "t1",
      "id": "alice"
    },
    "body": {
      "amount": 30
    },
    "expectedVersion": null,
    "scope": {
      "ownerId": null,
      "spaceId": null
    },
    "headers": {},
    "causation": {
      "correlationId": "c-1",
      "causationId": "bank.transfer/t1/tr-9@1"
    },
    "operator": {
      "id": "u-42",
      "tenantId": "t1",
      "actedElsewhere": false
    },
    "replyTo": {
      "context": "bank",
      "subscription": "TransferSaga.onRequested",
      "ref": {
        "type": {
          "context": "bank",
          "name": "transfer"
        },
        "tenantId": "t1",
        "id": "tr-9"
      },
      "version": 1,
      "committed": false
    },
    "caller": null,
    "actingTenant": null,
    "target": null,
    "relayed": false,
    "assigned": false
  },
  "transport": {
    "wait": {
      "waitId": "w-7",
      "origin": {
        "node": "bank-1",
        "service": "bank-service"
      },
      "remaining": [
        {
          "stage": "handled",
          "context": "bank",
          "subscription": "wow.snapshot"
        }
      ],
      "deadline": 1760950810000
    }
  }
}
```

The wait context names only the service and node id the command came from (`origin`: `service` and `node`, never an internal `host:port` address), the hops still to reach and the absolute deadline. When a signalling node delivers a signal, it resolves `(service, node)` to an internal `host:port` address on its own side — from its live lease memberships within the same service, or from peer discovery (`wow-node` metadata when available, else `GET /wow/internal/members` on a seed of the origin service) across services — and checks that the resolved address is a host and a port (a DNS name, an IPv4 literal or an IPv6 literal in brackets, and a port from 1 to 65535, with no path, query, fragment, user info or scheme) before dialling. When an origin cannot be resolved or resolves to no valid host and port, the signal is dropped cleanly and the waiter ends at its deadline.

## Receipts

The target of a cross-context command writes a receipt to the sending context's receipts topic before it acknowledges the command. A receipt is keyed by the reference of the commit the saga handled, so the receipts of one saga aggregate stay in order, and its `id` is the command's. A rejection without events writes nothing to the log, so a target that stops after the receipt, before its checkpoint passes the command, reads the command again and sends its receipt again, with the same `id`; the aggregate's next command on the topic waited for that checkpoint, so the command is decided again on the state it was rejected on, unless a commit reached the aggregate another way meanwhile (a request at the port for a type not routed through the topic, a command derived in process, a forward from another node), which nothing holds: it is then decided on the state it finds. A rejection that carries events commits them to the log before sending the receipt ([Reject with events](../guide/rejections#reject-with-events)), so a replay after a crash finds the request id already committed and answers with the recorded rejection.

| Receipt | Payload |
| --- | --- |
| Rejection | `{commandId, commandType, ref, error, causation, executionId, operator, scope, headers, version}`, without the command's body; `version` is the one the rejection's events reached, else the one the decision saw, and `null` for a creation or a command refused before any decision |
| Success, when asked | `{commandId, commandType, ref, version, result, causation, executionId, operator, scope, headers}`, where `result` is the [command result](#command-result) at its `COMMITTED` hop, without the state |

`executionId` is `{context, subscription, ref, version}`: the saga's handler call the command came from, its subscription named within its context. `headers` holds only the request facts that propagate.

A receipt is not signed. What names its subject comes from the command's record (`id`, `type`, `replyTo` as `executionId`, `causation`, `operator`, `scope`, `headers`); only the outcome is the target's (`error` or `result`, `version`, and `ref` once it decided the command). So the receiving context cannot tell the receipt of a command its saga sent from one of a command it never sent, and hands each to its saga as it comes, once per `id` and kind: a receipt read first under a genuine command's `id` makes the genuine one dropped as its copy. Who may write the command topics, and the receipts topics, bounds what a receipt can say ([Restrict the command topics](../operate/security#restrict-the-command-topics)). A receipt the target cannot write while its broker answers it, its topic missing, refusing the target or with a partition that takes no writes, parks the command at the target's intake ([Kafka](../operate/kafka#topics)).

<!-- sample: core/runtime/src/test/resources/protocols/command-receipt.json -->

```json
{
  "format": 1,
  "kind": "command-receipt",
  "id": "c-3",
  "type": "bank.account.Withdraw",
  "payload": {
    "commandId": "c-3",
    "commandType": "bank.account.Withdraw",
    "ref": {
      "type": {
        "context": "bank",
        "name": "account"
      },
      "tenantId": "t1",
      "id": "alice"
    },
    "error": {
      "code": "bank.account.insufficient-balance",
      "message": "The balance is 20.",
      "violations": [],
      "extensions": {}
    },
    "causation": {
      "correlationId": "c-1",
      "causationId": "bank.transfer/t1/tr-9@1"
    },
    "executionId": {
      "context": "bank",
      "subscription": "TransferSaga.onRequested",
      "ref": {
        "type": {
          "context": "bank",
          "name": "transfer"
        },
        "tenantId": "t1",
        "id": "tr-9"
      },
      "version": 1
    },
    "operator": {
      "id": "u-42",
      "tenantId": "t1",
      "actedElsewhere": false
    },
    "scope": {
      "ownerId": "u-42",
      "spaceId": null
    },
    "headers": {},
    "version": 4
  },
  "transport": null
}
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
{
  "format": 1,
  "waitId": "w-7",
  "result": {
    "format": 1,
    "commandId": "c-2",
    "requestId": "r-2",
    "correlationId": "c-2",
    "ref": {
      "type": {
        "context": "bank",
        "name": "account"
      },
      "tenantId": "t1",
      "id": "alice"
    },
    "hop": {
      "stage": "handled",
      "context": "bank",
      "subscription": "wow.snapshot"
    },
    "function": {
      "kind": "system",
      "context": "bank",
      "processor": "wow",
      "name": "snapshot"
    },
    "status": "succeeded",
    "version": 2,
    "duplicate": false,
    "error": null,
    "results": {},
    "derived": [],
    "signalTime": 1760950800042,
    "transformedFrom": null,
    "chainEnded": false,
    "pending": []
  }
}
```

A node may send several signals to one node as a JSON array of them. The receiving node deduplicates a signal by its wait id, its hop, its command and the function that produced its result (its context and subscription). A rejection at `ACCEPTED`, which a command topic's reader gives a command it refuses before any aggregate decides it, is no copy of the `ACCEPTED` the wait reached: it ends the wait. The node answers 400 to a body that is not signals, or holds a signal of a format it does not read, and 413 to one larger than its internal port takes (`spring.http.codecs.max-in-memory-size`): the sender sends a batch refused as malformed again one signal a request, and one refused as too large by halves, so that a signal the node cannot take costs only itself.

## Cluster channel

The nodes of one service forward commands to each other on their internal ports, naming their service in the `Wow-Service` header. A node takes a forward only from a node of its own service: without the header it answers 401 `wow.auth.unauthenticated`, from another service 403 `wow.auth.forbidden`.

| Message | Fields |
| --- | --- |
| Forward | `{format, command, transport, deadline}`: the [command](#commands-on-a-topic) in its wire form, the transport data (the wait context of an open wait and the trace propagation fields, null when there is neither) and the absolute deadline. |
| Reply | `{format, result, reached, refused}`: either the owner's `result` at `COMMITTED` with the later hops it `reached` at once, its `result` at `ACCEPTED` (`wow.command.malformed`) when it cannot read the body as the command's type, or `refused` with one of `not-owner`, `expired`, `unknown-type`, `too-large`, `unknown-format` (the forward, or a format it carries, is one the node does not read) and `malformed` (a body the node cannot read as a forward). |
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
| `operator`, `firstOperator` | The operators of its last and first commits. |
| `schedules` | The schedules it keeps, each rule by its key. |

The `snapshot` query model reads them as its system fields, flattened: `tenantId`, `aggregateId`, `version`, `ownerId`, `spaceId`, `deleted`, `access`, `firstEventTime`, `lastEventTime`, `operator`, `firstOperator`, `schedules` and `state`; `schemaFingerprint`, `stateRevision`, `epoch` and `staleVersion` are not among them.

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
{
  "slots": 4096,
  "fnv1a64": {
    "offsetBasis": "0xcbf29ce484222325",
    "prime": "0x100000001b3"
  },
  "fmix64": {
    "shift": 33,
    "mul1": "0xff51afd7ed558ccd",
    "mul2": "0xc4ceb9fe1a85ec53"
  },
  "raw": [
    {
      "text": "",
      "fnv1a64": "0xcbf29ce484222325",
      "mixed": "0xefd01f60ba992926",
      "slot": 2342
    },
    {
      "text": "a",
      "fnv1a64": "0xaf63dc4c8601ec8c",
      "mixed": "0x82a2a958a9bece5b",
      "slot": 3675
    },
    {
      "text": "foobar",
      "fnv1a64": "0x85944171f73967e8",
      "mixed": "0x2c22194922d1672b",
      "slot": 1835
    },
    {
      "text": "example.cart//id-1",
      "fnv1a64": "0xe7bca5c568bf6ac2",
      "mixed": "0x35a109321e04e2fb",
      "slot": 763
    }
  ],
  "aggregates": [
    {
      "context": "example",
      "aggregate": "cart",
      "tenant": "tenant",
      "id": "id-1",
      "key": "example.cart/tenant/id-1",
      "fnv1a64": "0x122c4afdb049964a",
      "mixed": "0x94f3d1e6861f2146",
      "slot": 326,
      "p2": 0,
      "p8": 6,
      "p32": 6,
      "p64": 6
    },
    {
      "context": "example",
      "aggregate": "cart",
      "tenant": "(0)",
      "id": "id-1",
      "key": "example.cart/(0)/id-1",
      "fnv1a64": "0x289c94d0553c790f",
      "mixed": "0xe68a3c07bde91e0a",
      "slot": 3594,
      "p2": 0,
      "p8": 2,
      "p32": 10,
      "p64": 10
    },
    {
      "context": "example",
      "aggregate": "cart",
      "tenant": "a/b",
      "id": "c",
      "key": "example.cart/a/b/c",
      "fnv1a64": "0x4ec56e178ea5f164",
      "mixed": "0xdd0dda8d0ef75f05",
      "slot": 3845,
      "p2": 1,
      "p8": 5,
      "p32": 5,
      "p64": 5
    },
    {
      "context": "example",
      "aggregate": "cart",
      "tenant": "a",
      "id": "b/c",
      "key": "example.cart/a/b/c",
      "fnv1a64": "0x4ec56e178ea5f164",
      "mixed": "0xdd0dda8d0ef75f05",
      "slot": 3845,
      "p2": 1,
      "p8": 5,
      "p32": 5,
      "p64": 5
    },
    {
      "context": "example",
      "aggregate": "cart",
      "tenant": "t",
      "id": "50%",
      "key": "example.cart/t/50%",
      "fnv1a64": "0x132af664d9eb7263",
      "mixed": "0x435135f5355ca39c",
      "slot": 924,
      "p2": 0,
      "p8": 4,
      "p32": 28,
      "p64": 28
    },
    {
      "context": "c",
      "aggregate": "a",
      "tenant": "t",
      "id": "a",
      "key": "c.a/t/a",
      "fnv1a64": "0x75dcd9efe7acd8b8",
      "mixed": "0x8fc00521779e0de9",
      "slot": 3561,
      "p2": 1,
      "p8": 1,
      "p32": 9,
      "p64": 41
    },
    {
      "context": "c",
      "aggregate": "a",
      "tenant": "t",
      "id": "A",
      "key": "c.a/t/A",
      "fnv1a64": "0x75dcb9efe7aca258",
      "mixed": "0x3e83f2eac8c53fbe",
      "slot": 4030,
      "p2": 0,
      "p8": 6,
      "p32": 30,
      "p64": 62
    },
    {
      "context": "shop",
      "aggregate": "order",
      "tenant": "café",
      "id": "straße",
      "key": "shop.order/café/straße",
      "fnv1a64": "0xd5b617a84304296a",
      "mixed": "0x610dc3d2350729cb",
      "slot": 2507,
      "p2": 1,
      "p8": 3,
      "p32": 11,
      "p64": 11
    },
    {
      "context": "shop",
      "aggregate": "order",
      "tenant": "租户",
      "id": "订单-1",
      "key": "shop.order/租户/订单-1",
      "fnv1a64": "0x7a6af700141ed6d0",
      "mixed": "0xdc05b62acf7d4a89",
      "slot": 2697,
      "p2": 1,
      "p8": 1,
      "p32": 9,
      "p64": 9
    },
    {
      "context": "shop",
      "aggregate": "order",
      "tenant": "tenant",
      "id": "😀-1",
      "key": "shop.order/tenant/😀-1",
      "fnv1a64": "0x088c94e9de146d22",
      "mixed": "0x53f9711db74cc3f2",
      "slot": 1010,
      "p2": 0,
      "p8": 2,
      "p32": 18,
      "p64": 50
    }
  ],
  "requests": [
    {
      "context": "example",
      "aggregate": "cart",
      "tenant": "tenant",
      "requestId": "request-1",
      "key": "example.cart/tenant?request-1",
      "fnv1a64": "0xf761ee974949543c",
      "mixed": "0xc2adafe9bbc998ab",
      "slot": 2219,
      "p2": 1,
      "p8": 3,
      "p32": 11,
      "p64": 43
    },
    {
      "context": "example",
      "aggregate": "cart",
      "tenant": "tenant",
      "requestId": "request-2",
      "key": "example.cart/tenant?request-2",
      "fnv1a64": "0xf761f19749495955",
      "mixed": "0x3dfd1868cbfe63e2",
      "slot": 994,
      "p2": 0,
      "p8": 2,
      "p32": 2,
      "p64": 34
    },
    {
      "context": "example",
      "aggregate": "cart",
      "tenant": "other",
      "requestId": "request-1",
      "key": "example.cart/other?request-1",
      "fnv1a64": "0xaabbf91580855a12",
      "mixed": "0x35f45192212fec81",
      "slot": 3201,
      "p2": 1,
      "p8": 1,
      "p32": 1,
      "p64": 1
    },
    {
      "context": "example",
      "aggregate": "cart",
      "tenant": "(0)",
      "requestId": "request-1",
      "key": "example.cart/(0)?request-1",
      "fnv1a64": "0x767a27320458364b",
      "mixed": "0x2b2b2b6da06b3069",
      "slot": 105,
      "p2": 1,
      "p8": 1,
      "p32": 9,
      "p64": 41
    },
    {
      "context": "example",
      "aggregate": "cart",
      "tenant": "",
      "requestId": "request-1",
      "key": "example.cart/?request-1",
      "fnv1a64": "0x1dc7bc85267a7c54",
      "mixed": "0x01c09d057f1ef568",
      "slot": 1384,
      "p2": 0,
      "p8": 0,
      "p32": 8,
      "p64": 40
    },
    {
      "context": "shop",
      "aggregate": "order",
      "tenant": "租户",
      "requestId": "请求-1",
      "key": "shop.order/租户?请求-1",
      "fnv1a64": "0xd514417337a2f7fe",
      "mixed": "0xdff4d98dc266024f",
      "slot": 591,
      "p2": 1,
      "p8": 7,
      "p32": 15,
      "p64": 15
    },
    {
      "context": "shop",
      "aggregate": "order",
      "tenant": "tenant",
      "requestId": "😀-req",
      "key": "shop.order/tenant?😀-req",
      "fnv1a64": "0x6f50da9469a1f06d",
      "mixed": "0x75a79c00672e89aa",
      "slot": 2474,
      "p2": 0,
      "p8": 2,
      "p32": 10,
      "p64": 42
    }
  ]
}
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
