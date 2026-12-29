---
title: Troubleshooting
description: Symptoms, their causes and what to do; a node that will not start, commands that time out or are refused, subscriptions that park or fall behind, partitions without an owner.
outline: deep
---

# Troubleshooting

Start with the triage matrix below to pinpoint the right metric, endpoint, and runbook within 30 seconds. Every error response from a Wow node carries a machine-readable code; see [Error Codes](../reference/error-codes) for the complete catalog.

## On-call triage matrix {#on-call-triage-matrix}

| Symptom / Alert | First metric or endpoint to check | Immediate action & runbook |
| --- | --- | --- |
| Node fails to start or crash-loops | Startup `ERROR` log line | Read the exact startup check failure (config key, backend, format, topic, Manifest) → [A node will not start](#a-node-will-not-start) |
| Commands return `504` / `503` (`wow.wait.timeout`, `decide-timeout`, `unknown`) | HTTP problem `code` & last stage reached; node `WARN` logs | For `wait.timeout` / `unknown`, retry safely with the **same request ID**; check lagging/parked subscriptions → [Commands time out](#commands-time-out) |
| Commands return `429` / `409` / `403` / `500` | HTTP problem `code`; `wow.command.forward.failures` | Match the exact error code (busy, contention, auth, unreadable event) → [Commands are refused](#commands-are-refused) |
| `wow.subscription.parked.aggregates > 0` | Ops Console queues or `POST /wow/ops/parked/list` | Fix the handler/downstream root cause first, then retry the parked entries → [A subscription parks aggregates](#a-subscription-parks-aggregates) |
| `wow.subscription.paused.partitions > 0` | Subscription logs; `/actuator/health` subscriptions detail | Identify the down dependency (store or downstream); partitions auto-resume once it recovers → [A subscription stops for every aggregate](#a-subscription-stops-for-every-aggregate) |
| `wow.subscription.stalled > 0` | `GET /wow/ops/subscriptions` (`stalled`); node `WARN` log | Inspect the stuck aggregate/call named in the log; check handler timeouts/interrupt handling → [A subscription is stalled in a partition](#a-subscription-is-stalled-in-a-partition) |
| `wow.subscription.backlog` climbing | `GET /wow/ops/subscriptions` (`failing`, `throttled`); `wow.subscription.throttled.partitions` | Check for `remedy` actions, slow downstream/missing index, or scale out nodes → [A subscription falls behind](#a-subscription-falls-behind) |
| `wow.snapshot.incomplete > 0` after a rollout, or `maintenance` health `DEGRADED` | `/actuator/health/wow` (`maintenance`: `fields`); node log `leaves … snapshots to a node of a newer release` | Check whether the named event fields hold values; roll forward to a release that reads them, or give them up in `@JsonIgnoreProperties` → [Incomplete snapshots keep a table rebuilding](#incomplete-snapshots-keep-a-table-rebuilding) |
| Ownership health `DOWN` or unowned partitions | `/actuator/health` (`ownership.leaseStore`); node `WARN` logs | Check internal port connectivity (`wow.node.address`) or lease store health → [A partition has no owner](#a-partition-has-no-owner) / [The lease store fails](#the-lease-store-fails) |
| Cross-context Kafka topic gaps or decode errors | `wow.subscription.offset.gaps`; `wow.subscription.undecodable.messages` | Raise retention, align peer API versions, or isolate topics via prefix → [A topic of another context](#a-topic-of-another-context) |
| Command topic gained partitions, or was deleted, while nodes run | `wow.command.topic.mismatches`; `topics` health `DEGRADED` with `partitions` ≠ `expectedPartitions` | Do not restart the nodes: they would refuse to start. Stop the senders, then move the commands no node reads → [Recover a grown command topic](./kafka#recover-a-grown-command-topic) |
| Queries return `429` / `504` / `400` / `500` | HTTP problem `code`; node logs for `NonContiguousHistoryException` | Check query bulkheads/indexes/replay bounds; on history gaps stop nodes and restore backup → [Queries are refused or slow](#queries-are-refused-or-slow) |
| Snapshot queries persistently return `Wow-Freshness: behind` | `wow.subscription.parked.aggregates`, `POST /wow/ops/parked/list`, `wow.subscription.backlog`, `_meta.wow_rewrite`, and Manifest `state.fingerprint` / `snapshot.stateRevision` | Rule out parked entries, lag, refused ES rewrites, or older `schema_fingerprint` (unraised `stateRevision` or skipped rewrite) → [Triage persistent `Wow-Freshness: behind`](./observability#triage-wow-freshness-behind) |
| Intermittent `401 TOKEN_INVALID` at CoSec gateway | Gateway logs & NTP clock skew between issuer and gateway | Issue tokens with `iat` 30 s in the past and sync clocks → [A CoSec gateway refuses a valid token now and then](#a-cosec-gateway-refuses-a-valid-token-now-and-then) |

## A node will not start {#a-node-will-not-start}

The host fails fast at startup rather than running with a setting that could silently misbehave. Match the startup log message below:

| The log says | Cause | Action |
| --- | --- | --- |
| No durable backend | No `DataSource` or `MongoClient` bean outside a development profile | Configure `spring.datasource.url` (with HikariCP on the class path) or `spring.mongodb.uri`, provide a store bean, or explicitly set `wow.backend: memory` |
| Nothing says who authorizes … of the public port | Outside a development profile, CoSec does not decide the requests and a named kind is unstated: no authorizer bean of its own, or only operational `CommandAuthorizer` beans (`CommandAuthorizer.operational*`) | Register the beans the log names (the type's `ALLOW_ALL` where the port is open or another gateway decides, beside operational authorizers too), or let CoSec decide ([Say who authorizes](./security#say-who-authorizes)) |
| The service has beans of … and no query plane | `wow.query.enabled: false` while an `AccessPolicy` or a custom `ReadAuthorizer` (other than `ReadAuthorizer.ALLOW_ALL`) is registered — fails in every mode, development profiles and CoSec included, because state/version/time/trace reads would not ask them | Turn the query plane on (`wow.query.enabled: true`), or remove those beans and register `ReadAuthorizer.ALLOW_ALL` if another gateway decides reads or reads are open ([Say who authorizes](./security#say-who-authorizes)) |
| The service's name is no name its nodes can state on the internal port | `wow.service` (or `spring.application.name`) contains characters outside letters, digits, `.`, `_`, `-`, does not start with a letter/digit, or exceeds 253 chars | Rename the service identically across all nodes and peers' `wow.callers` |
| Subscription group … has no checkpoint, while this store holds those of group … under another service's name | The service ran on this store under another name, which its checkpoints and parked aggregates are kept under | Start it under the old name in `wow.service` (else `spring.application.name`) and in the build (`wow { service }`); give a new service a store of its own ([Configure a Service](./configuration#what-must-match-across-nodes)) |
| Unknown Wow configuration keys | Mistyped key under `wow` (any casing/env-var form like `Wow.…`, `wow_…`), legacy key, or key for a module not on the class path | Fix the key, migrate via the linked configuration page, or add the missing module ([Configure a Service](./configuration#keys-are-checked)) |
| Wow configuration values that cannot be read | Value incompatible with its key (e.g., scalar where a map/nested block is expected, or relying on a custom app converter that does not apply to Wow settings) | Rewrite the value in standard Spring Boot format in the named property source ([Configure a Service](./configuration#keys-are-checked)) |
| Wow configuration keys read wrongly | Duplicate relaxed-binding map entry (`WOW_STORES_MAINSTORE_TYPE` beside `wow.stores.main-store`) or a Kubernetes Service env var parsed by Spring as a `wow.*` key | Rewrite the variable/entry as directed; for Kubernetes Service env vars, set `enableServiceLinks: false` on the pod or rename the Service ([Kubernetes](./kubernetes#service-links)) |
| Wow configuration keys under an entry given an empty value | Map entry set to empty (`basket: {}` or blank `basket:`), causing Spring to bind defaults and ignore nested keys from every source | Remove the empty value; for hyphenated keys overridden by legacy env vars (`ordering-service`), give the entry a nested key in the YAML file ([Configure a Service](./configuration#keys-are-checked)) |
| A value at wow itself, which nothing reads | Any property source sets `wow` directly (`wow: x`, `-Dwow=x`, `--wow=x`); Wow reads keys *under* `wow` (env var `WOW` is ignored) | Remove the value assigned directly to `wow` ([Configure a Service](./configuration#keys-are-checked)) |
| Wow configuration groups given an empty value | Empty settings group (`wow.cluster:` with nothing under it), which hides the group's keys across sources | Remove the empty value and set the group's actual keys ([Configure a Service](./configuration#keys-are-checked)) |
| Failed to bind properties under 'wow.…' | Spring Boot rejected a malformed value during host binding before the key check (e.g., `wow.peers.ordering.timeout: soon`, or `WOW_INTERNAL_PORT=tcp://…` from a `wow-internal` K8s Service) | Supply a valid typed value; if injected by a Kubernetes Service, set `enableServiceLinks: false` or rename the Service |
| A subscription, aggregate or context the node does not serve | Entry under `wow.subscriptions`, `wow.aggregates`, or `wow.contexts` matches nothing | Fix the name or remove the stale entry |
| No command transport | A saga sends cross-context commands with neither Kafka nor in-memory topics configured | Set `wow.kafka.bootstrap-servers`, or run in dev profile with in-JVM topics (`wow.transport`) |
| A missing topic, or a command topic with the wrong number of partitions | `wow.kafka.ddl: validate` is active and the topic was not pre-created matching the log | Create the topic; command topics must have exactly `wow.log.partitions` partitions ([Kafka](./kafka#creating-topics)). One that has more cannot shrink: [recover it](./kafka#recover-a-grown-command-topic) |
| A structure of another format | Table or collection recorded with a `wow_format` version this Wow release cannot read | Open with the Wow version that wrote it or start on an empty store; never edit `wow_format` |
| Node … runs Wow … and does not join the service's live nodes […] | Another live node of the same service runs a different major version of Wow or is more than one minor version away | Upgrade or go back one minor at a time, or stop every node of the service first. If the named nodes were killed, wait up to `wow.cluster.member-ttl` (10 seconds by default) for their member records to expire and start again ([Two versions side by side](./upgrades#two-versions-side-by-side)) |
| The log of `<type>` is on the store …, but the store … holds its commits | `wow.log.store`, or the type's own `log.store`, was changed after the type's first commit: the node would read an empty log and begin a second history | Name the store that holds the commits again ([Several databases](./postgresql#several-databases)) |
| The store … cannot say whether it holds commits of `<type>` | A start asks each other store that can hold a log (including snapshot-only stores): its account may not read the registry of logs, or the store did not answer | Give the account the grant the log names ([PostgreSQL](./postgresql#manage-the-schema), [MongoDB](./mongodb#several-databases)); otherwise bring the store back (the failure's cause says why it did not answer) and start again |
| its log stores record aggregate types its model does not know (WARN; `node.details.unmodelledLogTypes`) | A log store's registry (`wow_log_aggregate`) lists an aggregate or context name the service's model does not have — from a rename without keeping the old name, an aggregate removed on purpose, or a rollback past a release that added one. The node starts normally | If it was renamed, keep the old name with `@Name` on the aggregate or `@BoundedContext(name)` on the context and redeploy; if it was removed on purpose or added by a later release, leave it ([The Manifest and Compatibility](../guide/manifest#the-compatibility-check)) |
| The contract and the types of its api module are of different versions | Class path holds only some classes listed by a context contract (version mismatch between the API jar and its `contract` classifier, common in Maven) | Align both the API jar and its `contract` classifier to the same version ([A build fails over contracts](#a-build-fails-over-contracts)) |
| The Manifest fragments could not be read: fragment … refers to schemas it does not hold | A self-owned Manifest fragment references a schema missing from its own `$defs` (often from an older Wow Gradle plugin missing a peer event or scheduled command schema, or hand-edited) | Rebuild with the current Wow Gradle plugin (`me.ahoo.wow`), or add the missing schemas to a hand-written fragment ([The Manifest](../guide/manifest)) |
| The Manifest fragments could not be read: fragment … is not a Manifest: … is not a schema reference | Self-owned fragment writes a state/command/event schema reference in a form other than `#/$defs/<key>` | Generate via Wow Gradle plugin, or rewrite each schema reference as `#/$defs/<key>` |
| The Manifest fragments could not be read: fragment … is not a Manifest: The Manifest holds schemas outside Wow's schema dialect: … | Self-owned fragment holds a `$defs` or inline route schema using a keyword or value outside Wow's closed dialect (e.g., `patternProperties`, `{"not": {}}`, misspelled keyword, unknown `x-wow-*`, or wrong keyword value type) | Rewrite the declared schema in `wow { schemaOverrides }` (or regenerate the fragment) using only supported dialect keywords ([Declaring `schemaOverrides`](../reference/schema-and-serialization#declaring-schemaoverrides)) |
| The Manifest and the aggregate models disagree: … | Merged Manifest disagrees with compiled models (ownership, ID source, access attributes, retired events, command/event names, former names, creation, mount, `@InternalCommand`, or `@AggregateId`) — stale build output, hand-edited fragment, or domain built against a mismatched API version | Run a clean `generateWowManifestFragment` build of the module, or align a hand-written fragment with the compiled classes ([The Manifest and Compatibility](../guide/manifest#the-start-holds-the-manifest-to-the-models)) |

## Commands time out {#commands-time-out}

- **`wow.wait.timeout` (504):** The wait budget expired, **not** necessarily that the command failed — **it may have committed**. The response names the last stage reached.
  - Retry safely **with the exact same request ID**: if already committed, Wow returns the original result as an idempotent duplicate.
  - Waiting on downstream stages (`HANDLED`, a saga hop, or `SNAPSHOT`) depends on subscriptions; check for parked or lagging subscriptions on the chain ([Waiting for Outcomes](../concepts/waits)).
- **`wow.command.decide-timeout` (504):** The command's `decide` function exceeded `wow.executor.decide-timeout` (default 2 minutes), a store aborted a statement, a query timed out, a `withTimeout` block expired, or loading the aggregate's long history ran past `wow.log.read-timeout` while the log kept answering. **Nothing was committed.** Check the node's `WARN` log naming the command and cause; if an aggregate type legitimately needs longer decisions, raise `wow.aggregates.[<context>.<aggregate>].decide-timeout` ([Aggregates](../guide/aggregates)). If the message names `wow.log.read-timeout`, enable snapshots for the aggregate type, or raise that timeout (it stays below `wow.wait.default-timeout`).
- **`wow.command.unknown` (503):** Commit outcome is indeterminate — or, for a command to a `SHARDED` job, only some of its partition instances took it (forward to owner timed out, command topic did not acknowledge, store did not report append result, an older node met a retry of a command renamed with `@Alias` by a newer release, or a newer node returned an unrecognized status during a rolling upgrade).
  - Retrying with the **same request ID** is always safe (for a `SHARDED` job, the problem also carries `taken` and `total` counts and why the other instances did not take it: an instance that refused it answers the same until its reason is dealt with).
  - *Rolling-upgrade `@Alias` rename or rollback:* Check the node's `WARN` log for the unknown command type name (the HTTP problem `detail` is generic). Finishing the rollout heals retries as soon as a newer node handles them. If you **rolled back** past a release that committed under the new name, no remaining node recognizes it: HTTP retries keep returning `503`, while sagas, timers, and command-topic intake exhaust retries and park. For a parked **saga** (or any entry holding later events), roll forward to a release that knows the renamed command (via `@Alias`) and **retry** the entry — skipping a parked saga discards later held events for that source aggregate and any subsequent commands the handler had not sent yet ([Failures and Retries](../guide/failures#parked-aggregates)). Only **skip** an entry that holds nothing else back (such as a single already-committed command on `wow.commands` or a timer slot on `wow.timers.sends`) after confirming the commit in the event log, knowing skip discards that parked command or slot.
  - *Access-policy transfer edge case:* Retrying a command that transferred an aggregate under an access policy always returns `wow.command.unknown` if pre-transfer state cannot be replayed (>10,000 commits or an unreadable event): the commit succeeded, but caller visibility cannot be verified (see node log). If re-read from a command topic, it parks under `wow.commands` on every retry — verify the commit in the event log, then skip the ledger entry (no data is dropped).

## Commands are refused {#commands-are-refused}

| Code | Cause | Action |
| --- | --- | --- |
| `wow.command.busy` (429) | Too many in-flight commands on the node or aggregate, or too many forwards to the partition owner (`wow.command.forward.failures` with `wow.outcome=busy`) | Retry after `Retry-After`; scale out nodes if persistent ([Scaling and Capacity](./scaling#limits-a-node-enforces)) |
| `wow.aggregate.version-mismatch` (409; 412 with `If-Match`) | Aggregate is not at the client's expected version | Re-read current state and decide whether to retry |
| `wow.command.contended` (409) | Concurrent writers repeatedly won the optimistic version check | Retry with the same request ID |
| `wow.command.request-id-reused` (409) | Request ID already used by a different known command type or another aggregate of the same type (on MongoDB, within the same partition: a request ID reused in another partition is not recognized there and commits; an unknown command name on either side when the names differ during a rolling upgrade answers `503 wow.command.unknown` instead). A request a `CommandTransformer` takes is no reuse when its command type and the aggregate it names (or naming none) match the first, whatever its body names or the transformer makes of it now: it is answered by the first's commit as a duplicate | Generate a fresh unique request ID per command |
| `wow.command.request-voided` (409) | Unique-key reservation expired before commit and another aggregate claimed the key, voiding this request permanently. On MongoDB, one request ID sent to two aggregate IDs in different log partitions voids its own earlier attempt the same way | Resend the command under a **new** request ID, one per command |
| `wow.aggregate.forbidden` (403) | Creating command targets another owner/space's aggregate (other commands on it return `404 wow.aggregate.not-found`), or under an access policy the caller may read but not modify/create/re-attribute the aggregate | Check caller scope and target ID ([What the kernel checks](../guide/ownership#what-the-kernel-checks)) or policy `write` rules and caller claims ([Where a policy applies](../guide/ownership#where-a-policy-applies)) |
| `wow.auth.forbidden` (403) | Authorizer denied the command for this caller | Verify caller roles or authorization policies |
| `wow.call.command-forbidden` (403) | Peer service invoked a command not listed in its `wow.callers` entry | Allowlist the command under `wow.callers` on the target service |
| `wow.storage.unavailable` (503) | Backing store unreachable, or a log read got no answer within `wow.log.read-timeout` (a command load whose log keeps answering past it returns `504 wow.command.decide-timeout` instead) | Inspect database health; retry with the same request ID |
| `wow.node.standby` (503) | Node is in standby mode for a migration cut-over | Activate the node at cut-over ([Deployment Model](./topology#standby-for-a-migrations-cut-over)) |
| `wow.node.starting` (503) | Node opened its internal port first and is still finishing startup (standby check, store schemas, topics) | Wait — Wow clients automatically failover to another node; if persistent, inspect startup logs |
| `wow.command.failed` (500, `"stored event '…' at revision … could not be read"`) | State replay failed to decode or upgrade a historical event (e.g., field renamed/narrowed without `@Upgrade`) | Add an `@Upgrade` from the named revision (or restore schema compatibility), deploy, and retry; nothing was committed ([Event Evolution](../guide/event-evolution)) |
| `wow.aggregate.history-incomplete` (500) | The aggregate's event log lost a version or holds one twice, and the command needs it to rebuild state | Nothing was committed; do not retry until the log is restored — find what modified or partially restored event-log rows, stop every node, and restore a complete backup ([below](#queries-are-refused-or-slow)) |

## A subscription parks aggregates {#a-subscription-parks-aggregates}

`wow.subscription.parked.aggregates > 0` and affected aggregates appear in the Ops Console with the failure reason and exact version where processing stopped:

1. **Fix the root cause first** (deploy the fixed handler or restore the failing downstream dependency).
2. **Retry the parked entries** so the subscription replays each aggregate's stream from its stopped version ([The Ops Service and Console](./ops-console)).

**Special parking cases to know:**

- **Saga rejections:** An unhandled rejection (or error code not accepted via `rejected.accept(...)`) for a derived command parks the saga's source aggregate under the **deriving handler's subscription** (across both local and cross-context commands) so retry re-derives the command. Rejections that still park under `wow.receipts.<context>` (compensations, or when the deriving handler is gone/no longer matches/source cannot re-read by version) are marked `unrecoverable` and await operator skip or a release. Unhandled rejections for synchronously called commands also park under the saga subscription ([Failures and Retries](../guide/failures)).
- **Cross-context event revisions:** A typed handler parks records at unreadable revisions, naming the record revision, contract revision, and earliest readable revision. For a *newer* revision, upgrade to the producer's new contract and retry; for an *older* revision below what the class reads, take a contract whose event class carries an `@Upgrade` from that revision and retry (or skip / switch to a whole-stream `PublishedEvent` handler: [Publish and Consume Streams](../guide/published-streams#events-the-subscriber-has-no-class-for)). If a class-level `@Upgrade` throws, fix it in the producer's `api` module, upgrade, and retry.
- **Command intake (`wow.commands` / `wow.ledger.commands`):** Parks commands when the broker responds but writing the receipt fails (`receipts topic '…' is missing while the broker answers` → create the topic; `has too few partitions` → give it at least as many as the log of the context that reads it; `does not take writes of this node while the broker answers` → grant `Write` ACL or restore partition leader/ISR), then retry or let automatic retries finish. Retrying re-executes rejections (sending the receipt, or committing if another write changed state meanwhile) and re-sends receipts for already-committed duplicates; skipping drops the receipt permanently so the sending saga never hears back ([Kafka](./kafka#topics)). Also parks relayed caller requests if the local authorizer throws (`AuthorizerFailedException`): fix the authorizer to return denials cleanly instead of throwing, then retry ([Security](./security)).
- **Detached `accepted` commands (`wow.commands.accepted`):** Parks aggregates whose command was answered `accepted` (`202`) without a Kafka command topic and still failed after the node's bounded retries. Entries are `skipOnly` (no command body is stored, and no later command or subscription is held back): inspect the command type, command ID, request ID, and failure code in the reason, ask the sender to resend if still needed, and skip the entry. If `executor` health is `DEGRADED` with `accepted.waitingForLedger > 0`, the failure ledger store is unreachable and buffered entries flush automatically once it recovers (if `accepted.overflow > 0`, check node `ERROR` logs for commands dropped past the pending limit; `executor` stays `DEGRADED` until restart). Route aggregates that must survive node stops or long outages through a Kafka command topic ([Kafka](./kafka#durable-command-intake)).

### A commit lost its reserved key {#a-commit-lost-its-reserved-key}

The built-in `wow.reservation` subscription parks an aggregate at once, marked unrecoverable, when a commit of it reserved a [unique key](../guide/unique-keys) that is no longer its own, though the aggregate never released it. An expired reservation does not cause this; a row of `wow_reservation__…` changed or removed by hand can. The entry's other keys are settled first. The reason names the key's namespace, the aggregate, and the aggregate that holds the key now, or says that no aggregate holds it, but never the key: read the value from the aggregate's state. No retry gets the key back by itself. Decide which aggregate keeps the value:

- **The other one, or neither:** send the parked aggregate a command whose decision releases the key, such as a rename, then retry the entry. The key it has released since is no longer lost.
- **The parked one:** where another aggregate holds the key, have that one release it first. Then skip the parked entry and send the parked aggregate a command that reserves the key again so `wow.reservation` confirms the new commit into `conf` (reserving first and skipping after skips the new commit too, leaving the key protected only by its hold).

## A subscription starts over after a deploy {#a-subscription-starts-over-after-a-deploy}

If a saga/reactor skips events or a projection rebuilds from scratch right after a deploy, and startup logs say a subscription group `has checkpoints of subscriptions it no longer has`, a processor or handler was renamed or moved across contexts. Because a subscription's name is its identity, pin the original name with `@Name` and redeploy so it resumes from the old checkpoint ([Rename and rewind](./ops-console#rename-and-rewind)). Events already handled under the new name remain handled.

## A subscription stops for every aggregate {#a-subscription-stops-for-every-aggregate}

When `wow.subscription.paused.partitions > 0`, the subscription detected a systemic outage (such as a down store or downstream service) and paused the partition without parking individual aggregates. Check the subscription logs to identify and restore the failing dependency — the partition resumes automatically.

If a pause was inferred without an explicit systemic error (for example, 3 consecutive aggregates failed) and probes fail to succeed for 1 minute (`wow.subscription.systemic.max-inferred-pause`), Wow ends the pause and charges/parks the failing aggregates so genuine handler bugs surface in the failure ledger.

## A subscription is stalled in a partition {#a-subscription-is-stalled-in-a-partition}

When `wow.subscription.stalled > 0` and health lists the partition under `stalled`, a single attempt has run for at least `wow.subscription.stalled-after` (default 1 minute). The node logs one `WARN` naming the subscription, partition, and aggregate, and another line when it clears.

- The partition's checkpoint waits behind the stalled attempt, and once `wow.subscription.max-in-flight` entries queue behind it, the partition stops pulling more work.
- By default, the attempt times out after 5 minutes and parks the aggregate once retries exhaust (each attempt reports independently, clearing the signal between attempts).
- If a handler swallows interrupts or ignores timeouts and stays stalled indefinitely, trace the blocking call using the aggregate ID from the `WARN` log. For legitimately slow handlers or jobs, raise both `stalled-after` and the timeout ([Failures and Retries](../guide/failures)).

## A subscription falls behind {#a-subscription-falls-behind}

When `wow.subscription.backlog` climbs and the `subscriptions` health component degrades, the handler is slower than log growth (slow external call, missing store index, or downstream backpressure reflected by `wow.subscription.throttled.partitions > 0`). Optimize the handler first, then add nodes to spread partitions ([Scaling and Capacity](./scaling#subscriptions)).

Partitions listed under `failing` in health are not being read at all: check the subscription logs (they auto-recover once reads succeed). If a `remedy` field is present, operator action is required — for example, deleting stale Redis state-view cache keys after a log restore ([After a restore](../guide/extensions/cocache#after-a-restore)).

A log partition its health lists under `waiting` has stood behind the log's head with nothing in flight for a minute: the tail waits at a missing sequence or an unregistered log table or collection (`wow_log_aggregate`). Check the node's warning naming the partition and sequence ([A tail that waits at a sequence no block holds](./mongodb#a-tail-that-waits-at-a-sequence-no-block-holds), [Manage the schema](./postgresql#manage-the-schema)).

## Incomplete snapshots keep a table rebuilding {#incomplete-snapshots-keep-a-table-rebuilding}

A node whose classes do not know a field of a stored event computes the state without it and marks the snapshot incomplete. Only a node that knows the field rewrites it, and until then the table stays rebuilding (`Wow-Freshness: rebuilding`). In a rolling upgrade a newer node does so by itself. After a full rollback, or for an imported field that no release reads, no node can, and three signals stay:

- `wow.snapshot.incomplete > 0` counts the snapshots, by aggregate and store.
- `maintenance` health turns `DEGRADED` once this node has kept leaving the table alone for 15 minutes without it settling, with the unknown `fields`, each as `<Event>:<class>.<field>`, up to 128. A rollout or canary that takes longer turns it `DEGRADED` on the older nodes too; it clears once a newer node seals the table.
- The node's log repeats `The rebuild of … leaves … snapshots to a node of a newer release`, at `WARN` from then on. It names up to 5 of the fields; `maintenance` health has the full list.

The event log still holds every value. First check in the type's stored events whether each named field holds non-empty values, then decide:

- **The values matter:** roll forward to a release whose event class reads the field. Its nodes rewrite the snapshots and seal the table by themselves.
- **No release is to read the field:** name it in `@JsonIgnoreProperties("field")` on the class in its name, and redeploy. The next maintenance rounds seal the table.

`fields: many` means more than 128 distinct fields, usually the keys of a map that a class reads as fields: read them into a `Map` property.

## A partition has no owner {#a-partition-has-no-owner}

If `ownership` health is `DOWN` or commands slow down after a node disappears, wait `wow.cluster.lease-ttl` (default 10 s) for dead-node leases to expire and rebalance. If partitions still do not move:

- **Internal port unreachable:** Verify network policies and `wow.node.address` (the address each node advertises). In `dev` profile, nodes bind and advertise `127.0.0.1` unless `wow.internal.host` is set.
- **Lease store down:** Check the `leaseStore` detail of the `ownership` health component ([The lease store fails](#the-lease-store-fails)).

## The lease store fails {#the-lease-store-fails}

When the lease store fails, nodes hold back lease acquisitions ([While the lease store fails](./topology#while-the-lease-store-fails)) and log once at `WARN`:

```text
node-1 holds back its lease acquisitions in shop-service on its lease store: renewing 21 leases of shop-service/shop for 7s failed. It asks one again within 1s, then one at a time until the store answers.
```

The message names what failed first (acquisition, renewal, heartbeat, or lapsed renewal margin). Each partition whose lease expires is logged as stopped (`"has not renewed the lease of partition … it stops the partition"`), while the node probes one acquisition at a time. Once the store answers, the node logs at `INFO`:

```text
node-1 acquires leases in shop-service again: its probe, an acquisition of partition 2 of shop-service/shop, was answered, 117.6s after its lease store first failed (8 failed calls).
```

and reclaims missing partitions on the next reconcile (if no partition was missed, the recovery line names the succeeded call, e.g. `"a heartbeat succeeded"`). Between those two log lines, investigate the **store** rather than Wow: on MongoDB, a replica set with an arbiter that lost a data-bearing member cannot acknowledge majority writes ([MongoDB in production](./mongodb#in-production), warned at startup as `"connects to a replica set with an arbiter"`); on PostgreSQL, inspect the primary and network connectivity.

## A topic of another context {#a-topic-of-another-context}

| Symptom | Cause | Action |
| --- | --- | --- |
| Node stays not ready after startup | Cross-context topic subscription is still joining its lease group | Wait for join, or set `wow.health.topics.required: false` |
| `wow.subscription.offset.gaps > 0` | Broker retention deleted unread offsets | Increase topic retention and choose your `wow.kafka.offset-gap` policy ([Kafka](./kafka#reading-other-contexts-streams)) |
| `wow.subscription.undecodable.messages > 0` | Records this version cannot decode | Upgrade the consumer's peer API, or check if the producer sends an unknown format |
| Subscriptions stop logging non-Wow envelope | Another producer (e.g., 9.x on a shared broker) writes to the same topic | Isolate services' topics with `wow.kafka.topics.prefix` ([Kafka](./kafka#reading-other-contexts-streams)) |

## A build fails over contracts {#a-build-fails-over-contracts}

Domain and service builds enforce cross-service contract integrity ([One contract](../concepts/contract#contracts-between-services)):

- **Task cycle through two contracts:** Two domain modules both consume each other's generated views/contracts (`<State>View`, `<Context>Contract`), creating a Gradle circular dependency before tasks run:

  ```text
  Circular dependency between the following tasks:
  :a-api:assembleWowContract
  \--- :a-domain:generateWowContract
       +--- :a-domain:generateWowManifestFragment
       |    +--- :a-domain:compileJava
       |    |    +--- :a-domain:compileKotlin
       |    |    |    +--- :a-domain:kspKotlin
       |    |    |    |    \--- :b-api:wowContractJar
       |    |    |    |         +--- :b-api:assembleWowContract
       |    |    |    |         |    \--- :b-domain:generateWowContract
       |    |    |    |         |         +--- :a-api:wowContractJar
       |    |    |    |         |         |    +--- :a-api:assembleWowContract (*)
  ```

  Break the cycle in code: have one side read the other via events or a query instead of its generated view (depending on another context's commands, events, and value types alone never cycles).
- **`"…which no peer contract on the class path lists as an event: it is in <module>, whose api module carries no contract listing it."`** The API module was published without its contract (e.g., `-Pwow.contract.publish=false` or missing `wowContract`). Depend on the module's full release.
- **`"Unable to find a variant of '<group>:<artifactId>:<version>' with the requested capability: feature 'contract'"`** (listing `<group>:<project name>-contract`): Published by `10.0.0-beta.8` with an `artifactId` differing from the Gradle project name. Republish with a newer plugin, or temporarily request `capabilities { requireCapability("<group>:<project name>-contract") }` (Maven's `contract` classifier is unaffected).
- **`"No Manifest fragment and no model provider: the module declares 0 @BoundedContext that KSP handed the processor…"`** Either declare one `@BoundedContext` (or set `wow { context = "…" }`), or run a clean build / `--rerun` on the KSP task if stale KSP incremental caches survived moving source roots (with 2+ `@BoundedContext` declarations, set `wow.context` to disambiguate).
- **`"…in a build run with -Pwow.contract.publish=false…"`** That flag publishes types only; remove it when building a service.
- **`"…the contract and the types of its api module are of different versions."`** A consumer may hold a contract with *zero* of its classes (JSON-only access) or *all* matching classes, never a mixed subset. Align the API jar and `contract` classifier to one version.

## Queries are refused or slow {#queries-are-refused-or-slow}

- **Out-of-band store changes require a node restart:** Each node reads its store's indexes and mappings once when its query schema first compiles. Manual index additions/drops or in-place Elasticsearch mapping / `max_result_window` edits take effect only after nodes restart.
- **Throttling & timeouts:** `wow.query.busy` (429) indicates the store's query bulkhead is saturated (it adapts downward automatically when appends are under write pressure). `wow.query.timeout` (504) means the query exceeded its budget — narrow the filter instead of retrying blindly, and dedicate a connection pool or read replica ([PostgreSQL](./postgresql#size-the-pools)).
- **Bounded historical replay:** `wow.query.invalid` (400, violation `replay-too-long`) on a point-in-time state read or trace means replaying from version 1 exceeds `wow.query.state.max-replay` (default `10,000`). Use an `events` query instead (unbounded), or raise the limit if deep historical state reads are intentional ([Read State](../guide/reading-state#replaying-is-bounded)).
- **Corrupted / non-contiguous event history:** A `500` with `wow.aggregate.history-incomplete` (naming the aggregate and the version in `detail`) and `NonContiguousHistoryException` in the node's log means the event log is missing a version or has a duplicate version. Commands (which commit nothing and fail alike on retry) and state-dependent subscriptions fail and park whenever they must replay across the gap (reads/commands served from snapshots *past* the gap continue). Because Wow only ever appends events, investigate what modified or partially restored event-log rows, stop every node, and restore a complete backup ([Restore a database](./backup#restore-a-database)).

## A CoSec gateway refuses a valid token now and then {#a-cosec-gateway-refuses-a-valid-token-now-and-then}

Intermittent `401 TOKEN_INVALID` responses on otherwise valid tokens (a few calls per hundred, clustering right before a second boundary like `x.988–x.999 s`) indicate that the **token issuer's clock is slightly ahead of the CoSec gateway's clock**. CoSec rejects any token whose `iat` (issued-at) is in its future with zero leeway — even a 3 ms skew can trigger refusals. Until the gateway supports clock-skew leeway (Ahoo-Wang/CoSec#1666), issue tokens with `iat` backdated by 30 seconds and keep NTP clocks tightly synchronized.
