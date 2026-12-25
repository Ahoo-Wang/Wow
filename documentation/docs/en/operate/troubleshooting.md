---
title: Troubleshooting
description: Symptoms, their causes and what to do; a node that will not start, commands that time out or are refused, subscriptions that park or fall behind, partitions without an owner.
outline: deep
---

# Troubleshooting

Each section starts from what you see, names the usual causes, and says what to do. Every answer a node gives carries a code; [Error Codes](../reference/error-codes) lists them all.

## A node will not start

The host refuses to start rather than run with a setting that would quietly do the wrong thing. The log names the cause:

| The log says | Cause | Do |
| --- | --- | --- |
| No durable backend | No `DataSource` or `MongoClient` bean, outside a development profile | Set `spring.datasource.url` (with HikariCP on the class path) or `spring.mongodb.uri`, give the application its store bean, or set `wow.backend: memory` on purpose |
| The service's name is no name its nodes can state on the internal port | `wow.service`, or `spring.application.name` without it, holds a character other than letters, digits, `.`, `_` and `-`, starts with a character other than a letter or a digit, or is longer than 253 | Rename the service, the same on every node and in the peers' `wow.callers` |
| Subscription group … has no checkpoint, while this store holds those of group … under another service's name | The service ran on this store under another name, which its checkpoints and parked aggregates are kept under | Start it under the old name, in `wow.service` (else `spring.application.name`) and in the build (`wow { service }`); give a new service a store of its own ([Configure a Service](./configuration#what-must-match-across-nodes)) |
| Unknown Wow configuration keys | A mistyped key under `wow`, however its root or its variable is written (`Wow.…`, `wow_…`), a key of an earlier version, or a key of a module that is not on the class path | Fix the key, take today's key from the migration guide's configuration page the message links, or add the module ([Configure a Service](./configuration#keys-are-checked)) |
| Wow configuration values that cannot be read | A value its key cannot take that no binding before the key check met, such as a single value where a map or nested settings go, or a value only a converter of the application reads | Write a value the key takes, as the note says and as Spring Boot reads it: an application's converters do not reach Wow's settings; the note names the property source the value was set in ([Configure a Service](./configuration#keys-are-checked)) |
| Wow configuration keys read wrongly | A key or variable that gives a map a second entry Spring takes for the same name (`WOW_STORES_MAINSTORE_TYPE` beside `wow.stores.main-store`), or a variable Kubernetes gives for a Service that Spring reads as a key | Write the variable or the entry the note names; for a Service's variable, set `enableServiceLinks: false` on the pod or rename the Service ([Kubernetes](./kubernetes#service-links)) |
| Wow configuration keys under an entry given an empty value | A map's entry given an empty value in one source (`basket: {}`, or `basket:` with nothing after it), which Spring binds as its defaults, reading no key under it from any source | Do as the note says: remove the empty value where the key writes the entry's name; where no variable writes it (`ordering-service`), keep the entry with a key of its own in the application's file instead, which the variable overrides in the legacy form ([Configure a Service](./configuration#keys-are-checked)) |
| A value at wow itself, which nothing reads | A key of any source that gives `wow` itself a value (`wow: x`, `-Dwow=x`, `--wow=x`); Wow's settings are the keys under it, and the variable `WOW` is never refused | Remove the value at `wow` ([Configure a Service](./configuration#keys-are-checked)) |
| Wow configuration groups given an empty value | A group of settings given an empty value (`wow.cluster:` with nothing after it), which nothing reads and which can hide the group's keys from every source | Remove the empty value, and set the group's keys ([Configure a Service](./configuration#keys-are-checked)) |
| Failed to bind properties under 'wow.…' | A value a setting of the host cannot take, which Spring Boot refuses as it binds the host's settings, before the key check: `wow.peers.ordering.timeout: soon`, or `WOW_INTERNAL_PORT=tcp://…` from a Service named `wow-internal` | Write a value the property takes; when the origin is a variable of a Service, set `enableServiceLinks: false` on the pod or rename the Service |
| A subscription, aggregate or context the node does not serve | A name under `wow.subscriptions`, `wow.aggregates` or `wow.contexts` that matches nothing | Fix the name, or remove the entry |
| No command transport | A saga sends commands to another context and the node has neither Kafka nor in-memory topics | Set `wow.kafka.bootstrap-servers`, or run it in development, where its topics are in its JVM (`wow.transport`) |
| A missing topic, or a command topic with the wrong number of partitions | `wow.kafka.ddl: validate`, and the operator has not created the topic as the log needs it | Create the topic: a command topic has exactly `wow.log.partitions` partitions ([Kafka](./kafka#creating-topics)) |
| A structure of another format | A table recorded in a format this version of Wow does not read | Open it with the version of Wow that wrote it, or start from an empty store; never edit `wow_format` |
| The log of `<type>` is on the store …, but the store … holds its commits | `wow.log.store`, or the type's own `log.store`, was changed after the type's first commit: the node would read an empty log and begin a second history | Name the store that holds the commits again ([Several databases](./postgresql#several-databases)) |
| The store … cannot say whether it holds commits of `<type>` | A start asks each other store that can hold a log, one that keeps snapshots alone too: its account may not read the registry of logs, or the store did not answer | Give the account the grant the log names ([PostgreSQL](./postgresql#manage-the-schema), [MongoDB](./mongodb#several-databases)); otherwise bring the store back, the failure's cause says why it did not answer, and start again |
| The contract and the types of its api module are of different versions | A context's contract lists classes of which the class path holds only some: a contract of one version beside types of another, as a Maven build resolving the two apart can take | Depend on one version of the api module, its jar and its classifier `contract` ([A build fails over contracts](#a-build-fails-over-contracts)) |
| The Manifest fragments could not be read: fragment … refers to schemas it does not hold | A fragment of the node's own on the class path names a schema its own `$defs` does not hold, even one another fragment holds: most often a fragment an earlier version of the Wow Gradle plugin completed, which may lack the schema of a peer's event a subscription takes by type or of a command it schedules; else one the build did not write, hand-written or edited after the build. The build refuses such a fragment too. A peer's contract is not held to it | Rebuild the module with this version of the Wow Gradle plugin (`me.ahoo.wow`), which writes every schema a fragment names, or give a hand-written fragment the schemas it names ([The Manifest](../guide/manifest)) |
| The Manifest fragments could not be read: fragment … is not a Manifest: … is not a schema reference | A fragment of the node's own names a state's, a command's or an event's schema otherwise than `#/$defs/<key>` (a bare name, another document's pointer, a URL), which the build never writes | Generate the fragment with the Wow Gradle plugin, or write each such schema as `#/$defs/<key>`, `<key>` the key of its schema in the fragment's `$defs` |
| The Manifest and the aggregate models disagree: … | The node's Manifest, merged from its modules' fragments, says of an aggregate another thing than the model its module builds: its ownership, id source, access attributes or retired events, or a command's or an event's name, former names, creation, mount, internal mark (`@InternalCommand`) or id property (`@AggregateId`), each line naming the aggregate and what each says. A fragment the Wow Gradle plugin generates from the classes beside it agrees with them, so this one is not of these classes: written by hand, edited after the build, or generated from another build of them, such as a stale output, or a domain module built against another version of the module whose command classes it names (the internal mark is read from the class the node loads) | Generate the fragment again with the module's classes (`generateWowManifestFragment`, a clean build of the module), or make a hand-written one say what the classes say ([The Manifest and Compatibility](../guide/manifest#the-start-holds-the-manifest-to-the-models)) |

## Commands time out

`wow.wait.timeout` (504) means the wait ran out, not that the command failed: **the command may have committed**. The problem names the last stage reached.

- Send it again **with the same request id**: a command that did commit is answered as a duplicate, with its original result.
- A wait for a later stage (`HANDLED`, a saga's hop, `SNAPSHOT`) waits for subscriptions too. A parked or lagging subscription on the chain makes it time out ([Waiting for Outcomes](../concepts/waits)).

`wow.command.decide-timeout` (504) is another answer: the command's decision ran past `wow.executor.decide-timeout` (2 minutes), a store stopped one of its statements, a query it made ran out of time, or a call it bounded with `withTimeout` did not answer. **Nothing was committed**; the node logs a WARN line naming the command and the cause. Find the call the decide function waits on; an aggregate type whose decisions legitimately run longer raises its own `wow.aggregates.[<context>.<aggregate>].decide-timeout` ([Aggregates](../guide/aggregates)).
- `wow.command.unknown` (503) means whether the command committed is unknown — or, for a command to a `SHARDED` job, only some of its partition instances took it: a forward to the owner got no answer in time, the command topic did not acknowledge it, a store did not say how its append ended, or a newer node or service answered a status this one does not know, as the problem's `detail` then says: finish the upgrade. A retry with the same request id is safe (for a `SHARDED` job, the problem also carries `taken` and `total` counts and why the other instances did not take it: an instance that refused it answers the same until its reason is dealt with). A retry of a command that transferred an aggregate under an access policy is answered so every time when the state before the transfer cannot be replayed (more than 10,000 commits, or one that cannot be read): it did commit, but whether its caller may be told cannot be decided. The node's log says which. Read again from a command topic, such a command parks its aggregate under `wow.commands`, and a retry of the entry parks it again: check in the log that the request committed, then skip the entry, which drops nothing.

## Commands are refused

| Code | Cause | Do |
| --- | --- | --- |
| `wow.command.busy` (429) | The node or the aggregate has too many commands in flight, or the partition's owner too many forwards from this node (`wow.command.forward.failures` with `wow.outcome=busy`) | Retry after `Retry-After`; add nodes if it persists ([Scaling and Capacity](./scaling#limits-a-node-enforces)) |
| `wow.aggregate.version-mismatch` (409, 412 with `If-Match`) | The aggregate is not at the version the client expected | Read it again and decide whether to retry |
| `wow.command.contended` (409) | Concurrent writers kept winning the version | Retry with the same request id |
| `wow.command.request-id-reused` (409) | The request id was used by another command: of another type, or on another aggregate of the type (on MongoDB, one in the same partition: a request id reused in another partition is not recognized there, and commits). A request a `CommandTransformer` takes is no reuse when its command type and the aggregate it names, or its naming none, are the first's, whatever its body names or the transformer makes of it now: it is answered by the first's commit, as a duplicate | Give each command its own request id |
| `wow.command.request-voided` (409) | The request's key reservation expired before it committed, and another aggregate taking the key voided the request: no attempt of it ever commits. One request id sent to two aggregate ids the caller chose voids itself the same way | Send the command again under a new request id, one per command |
| `wow.aggregate.forbidden` (403) | A creating command names an aggregate of another owner or space than the caller's: one that exists, or one whose id is another owner's. Any other command on such an aggregate is answered `wow.aggregate.not-found` (404), as if it did not exist. Under an access policy: the caller may read the aggregate but not change it, or the command would create the aggregate, or change its access attributes, out of the caller's reach | Check the caller's scope and the id the command names ([What the kernel checks](../guide/ownership#what-the-kernel-checks)), or the policy's `write` and the caller's claims ([Where a policy applies](../guide/ownership#where-a-policy-applies)) |
| `wow.auth.forbidden` (403) | The authorizer refused the command for the caller | Check the caller's roles or policies |
| `wow.call.command-forbidden` (403) | A service called a command its entry under `wow.callers` does not list | List the command for that service, on the target |
| `wow.storage.unavailable` (503) | A store could not be reached | Check the database; retry with the same request id |
| `wow.node.standby` (503) | The node is on standby for a migration's cut-over | Activate it at the cut-over ([Deployment Model](./topology#standby-for-a-migrations-cut-over)) |
| `wow.node.starting` (503) | The node is starting: the host opens its internal port first, and the node refuses commands until it is ready to join the cluster, once its start has decided whether it is on standby and readied its stores' schemas and its topics | None: the caller sends it again, Wow's clients to another node. If it persists, the node's start is stuck: read its log |
| `wow.command.failed` (500, "stored event '…' at revision … could not be read") | Rebuilding the aggregate's state failed to decode or upgrade a historical event (for example, a field was renamed or narrowed without an `@Upgrade`, or the event class no longer matches stored history) | Add an `@Upgrade` from the named revision (or restore compatibility with the stored event schema), deploy, and retry the command; the command committed nothing ([Event Evolution](../guide/event-evolution)) |

## A subscription parks aggregates

`wow.subscription.parked.aggregates` is above zero, and the ops console lists the aggregates. Each entry carries the error and the version the subscription stopped at.

- Fix the cause first: deploy the corrected handler, or bring back the outside system it calls.
- Then retry the aggregates: the subscription reads each one's stream again from where it stopped ([The Ops Service and Console](./ops-console)).
- A rejection of a command a saga derived parks the saga's source aggregate under the deriving handler's subscription when the saga has no `@OnRejected` handler for it, or one that does not accept its code, whatever the command's context, so its retry derives the command again. The rejections that still park under the receipts subscription, `wow.receipts.<context>` — a compensation's, or one whose deriving handler is gone, no longer takes the source aggregate or reads a source that cannot be re-read by version — are marked unrecoverable and wait for an operator's skip or a release. A rejection of a command the saga called parks the aggregate when the saga has no handler for it, whatever the command's context ([Failures and Retries](../guide/failures)).
- A typed handler of another context's event parks a record at a revision it cannot read; the reason names the revision found, the contract's and the earliest one the event's class reads. A newer revision is read once the consumer takes the producer's new contract and the entry is retried. An earlier one below what the class reads is read once the consumer takes a contract whose event class carries an upgrade from that revision, then a retry; otherwise skip the entry, or read the event with a handler of the whole stream ([Publish and Consume Streams](../guide/published-streams#events-the-subscriber-has-no-class-for)). An upgrade on the class that throws parks the record too, naming the class and the revision: fix the upgrade in the producer's api, take it, then retry.
- The command intake, `wow.commands` (`wow.ledger.commands` on a node that takes only the ledger's actions), parks a command whose receipt its node could not write while the broker answered it. The reason names the receipts topic and what the node's admin says of it: `receipts topic '…' is missing while the broker answers`, so create it; or `does not take writes of this node while the broker answers`, so grant the node's principal `Write` on it, or wait until its partitions take writes again (a partition without a leader or with too few in-sync replicas looks the same to the node). Then retry the command, or let its automatic retries take it. A retry handles the command again. A rejection is decided again: rejected again on the state its later commands were held from, its receipt sent, unless a commit reached the aggregate another way meanwhile; then it is decided on what it finds and may commit, and a receipt goes only when the record asked for a commit's. A commit is answered as the duplicate it is, its receipt sent. Skipping it drops the receipt, and the sending context's saga never hears of the command ([Kafka](./kafka#topics)). It also parks a caller's request another service relayed when this service's authorizer keeps failing on it (`AuthorizerFailedException`, its cause after it): mend the authorizer, or have it return its denial instead of throwing it, then retry the command, which asks it again ([Security](./security)).

### A commit lost its reserved key {#a-commit-lost-its-reserved-key}

The built-in `wow.reservation` subscription parks an aggregate at once, marked unrecoverable, when a commit of it reserved a [unique key](../guide/unique-keys) that is no longer its own, though the aggregate never released it. An expired reservation does not cause this; a row of `wow_reservation__…` changed or removed by hand can. The entry's other keys are settled first. The reason names the key's namespace, the aggregate, and the aggregate that holds the key now, or says that no aggregate holds it, but never the key: read the value from the aggregate's state. No retry gets the key back by itself. Decide which aggregate keeps the value:

- **The other one, or neither:** send the parked aggregate a command whose decision releases the key, such as a rename, then retry the entry. The key it has released since is no longer lost.
- **The parked one:** where another aggregate holds the key, have that one release it first. Then skip the parked entry and send the parked aggregate a command that reserves the key again so `wow.reservation` confirms the new commit into `conf` (reserving first and skipping after skips the new commit too, leaving the key protected only by its hold).

## A subscription starts over after a deploy

A saga or a reactor skips events, or a projection rebuilds from the beginning, right after a release, and the node logged at its start that a subscription group `has checkpoints of subscriptions it no longer has`. A processor or a handler was renamed, or moved to another context: its name is its identity, so it is a new subscription and starts as a new one does. Pin the old name with `@Name` and deploy again; the subscription then goes on from the old checkpoint ([Rename and rewind](./ops-console#rename-and-rewind)). What the new name handled in between stays handled.

## A subscription stops for every aggregate

`wow.subscription.paused.partitions` is above zero: the subscription took a failure for an outage of something every aggregate needs, a store or a downstream service, and pauses the partition until it is back. Nothing is parked meanwhile. Find what is down from the subscription's log; the partition resumes by itself. A pause whose probes fail with no failure classified systemic, such as one the log says 3 aggregates failed for, ends once 1 minute passes with no handling succeeding (`wow.subscription.systemic.max-inferred-pause`): the failing aggregates are then charged and parked, so a handler bug shows up in the ledger.

## A subscription is stalled in a partition

`wow.subscription.stalled` is above zero, and the subscription's health lists the partition under `stalled`: one of its attempts has run `wow.subscription.stalled-after` (1 minute) or longer. The node logs one WARN line naming the subscription, the partition and the aggregate, and one line once it clears. The partition's checkpoint waits for the attempt, and once `wow.subscription.max-in-flight` entries wait behind it the partition stops taking more. Its timeout (5 minutes by default) ends it and its aggregate parks once its retries are spent; each attempt is reported on its own, so the signal clears between them. One that does not end, a handler that swallows its interrupt or has no timeout, stays stalled: find the call it waits on from the aggregate the log names. A handler or a job that legitimately runs longer raises its stalled-after with its timeout ([Failures and Retries](../guide/failures)).

## A subscription falls behind

`wow.subscription.backlog` grows and the subscriptions health component is degraded. The handler is slower than the log grows: a slow external call, writes to a store that needs an index, or a downstream that pushes back (`wow.subscription.throttled.partitions` above zero). Speed up the handler, then add nodes to spread its partitions ([Scaling and Capacity](./scaling#subscriptions)).

A partition its health lists under `failing` is not read at all: the subscription's log says why, and it goes on by itself once a read succeeds. One with a `remedy` waits for you, such as a state view cache that outlived a restore of the log, whose keys have to be deleted ([After a restore](../guide/extensions/cocache#after-a-restore)).

A log partition its health lists under `waiting` has stood behind the log's head with nothing in flight for a minute: the tail waits at a missing sequence or an unregistered log table or collection (`wow_log_aggregate`). Check the node's warning naming the partition and sequence ([A tail that waits at a sequence no block holds](./mongodb#a-tail-that-waits-at-a-sequence-no-block-holds), [Manage the schema](./postgresql#manage-the-schema)).

## A partition has no owner

The ownership health component is `DOWN`, or commands for some aggregates are slow while a node is gone. Leases of a node that died expire after `wow.cluster.lease-ttl` (10 s), then the partitions move. When they do not:

- The nodes cannot reach each other's internal port: check the network policy and `wow.node.address`, the address each node advertises. A node in a development profile binds and advertises `127.0.0.1` unless `wow.internal.host` names another address.
- The lease store is down: the ownership health component's `leaseStore` detail says so, and the node holds back its acquisitions until it answers ([The lease store fails](#the-lease-store-fails)).

## The lease store fails {#the-lease-store-fails}

While its lease store fails, a node holds back its lease acquisitions on it ([While the lease store fails](./topology#while-the-lease-store-fails)) and logs it once at `WARN`:

```text
node-1 holds back its lease acquisitions in shop-service on its lease store: renewing 21 leases of shop-service/shop for 7s failed. It asks one again within 1s, then one at a time until the store answers.
```

What failed first is named: an acquisition, a renewal, a heartbeat, or leases left unrenewed past the margin (as here). Every partition whose lease lapsed meanwhile is logged as stopped ("has not renewed the lease of partition … it stops the partition"), and the node keeps trying one acquisition at a time. Once the store answers that one, the probe, it logs, at `INFO`:

```text
node-1 acquires leases in shop-service again: its probe, an acquisition of partition 2 of shop-service/shop, was answered, 117.6s after its lease store first failed (8 failed calls).
```

and takes its missing partitions on the next reconcile. A single renewal or heartbeat that failed while the node missed no partition ends with the same line naming that call ("a heartbeat succeeded"). Between the two lines, look at the store, not at Wow: on MongoDB a replica set that lost a data-bearing member and has an arbiter cannot acknowledge a majority write ([MongoDB in production](./mongodb#in-production)), which the node warned of at start ("connects to a replica set with an arbiter"); on PostgreSQL, the primary or the network to it.

## A topic of another context

| Symptom | Cause | Do |
| --- | --- | --- |
| A node stays not ready after it starts | A topic it reads is still joining its lease group | Wait; or set `wow.health.topics.required: false` |
| `wow.subscription.offset.gaps` is above zero | Retention deleted offsets a subscription had not read | Raise the topic's retention; decide on `wow.kafka.offset-gap` ([Kafka](./kafka#reading-other-contexts-streams)) |
| `wow.subscription.undecodable.messages` is above zero | Messages this version cannot decode | Upgrade the reading service's api, or the writer sends an unknown format |
| A topic's subscriptions stop, logging that a record is not a Wow envelope | Another producer writes the topic, such as 9.x on a shared broker | Give the services their own topics with `wow.kafka.topics.prefix` ([Kafka](./kafka#reading-other-contexts-streams)) |

## A build fails over contracts

A service's build, or a domain's, can stop over the api modules' contracts ([One contract](../concepts/contract#contracts-between-services)):

- **A task cycle through two contracts.** Two domain modules each use the other's generated code (a `<State>View`, `<Context>Contract`), so each needs the other's contract, which comes from compiling the other. Gradle reports it before anything runs:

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

  The fix is in the code: one side reads the other's state without its view, by an event or a query. Using another context's types alone (its commands, events and values) never cycles.
- **"…which no peer contract on the class path lists as an event: it is in `<module>`, whose api module carries no contract listing it."** The event's api module was published without its contract: a types-only release (`-Pwow.contract.publish=false`, the first release of a cycle), or an api module that declares no `wowContract`. Depend on the module's full release.
- **"Unable to find a variant of '`<group>:<artifactId>:<version>`' with the requested capability: feature 'contract'", listing variants that provide `<group>:<project name>-contract`.** The api module was published by 10.0.0-beta.8's plugin under an artifactId other than its project's name, and that plugin offered the contract by the project's name alone. Publish the module again with a later plugin. Until then, ask for the name it offers, `capabilities { requireCapability("<group>:<project name>-contract") }`; a Maven build adds the classifier `contract`, which this does not touch.
- **"No Manifest fragment and no model provider: the module declares 0 @BoundedContext that KSP handed the processor…"** A domain module of aggregates or processors compiles with no bounded context the compiler can name. Either the module has none: declare one `@BoundedContext` in it, or set the KSP option `wow.context` (`wow { context = "…" }`). Or it declares one that KSP did not hand the processor, because KSP's incremental caches describe other sources, as after a source set's roots moved (the staged migration's switch back to `src/`): build the module clean, or rerun its KSP task (`--rerun`). With two or more `@BoundedContext` declarations, the message says so and asks for `wow.context` to name one.
- **"…in a build run with -Pwow.contract.publish=false…"** The property publishes api modules' types alone; a service needs their contracts. Build the service without it.
- **"…the contract and the types of its api module are of different versions."** A context's contract lists classes of which the class path holds only some. A consumer may hold a context's contract with none of its classes and address it by JSON; it may not hold it with only some of them. Depend on one version of the module, its jar and its classifier `contract`.

## Queries are refused or slow

A query model reads its store's indexes and mapping once on each node, when its schema first compiles, and keeps them until the node restarts. So a change made to a store outside a deployment, such as a text index added or dropped by hand, or an Elasticsearch mapping or `max_result_window` changed in place, is picked up when the nodes restart. Until then a search the store no longer backs fails in the store, and a capability the change added is still refused.

`wow.query.busy` (429) means the store's query bound is reached; it adapts down while the store's appends are under pressure. `wow.query.timeout` (504) means the query ran longer than its budget: narrow it rather than run it again. Give the queries a pool or a replica of their own ([PostgreSQL](./postgresql#size-the-pools)).

`wow.query.invalid` (400) with the violation `replay-too-long` on a state read at a version or an instant, or a trace, means the state asked for is more commits away than `wow.query.state.max-replay` (10,000) allows: an older state is replayed from version 1. Read the aggregate's events through the events query instead, which has no such bound, or raise the bound if the deployment reads states that far back ([Read State](../guide/reading-state#replaying-is-bounded)).

A state read or a trace that answers `500` while the node's log holds `NonContiguousHistoryException`, `The history of … is not contiguous: expected version 2, got 3.`, met a log that has lost a version of that aggregate, or holds one twice. A command, or a subscription that needs the aggregate's state, fails the same way when it has to replay the lost version, and the subscription parks the aggregate. What needs none of the lost history goes on, such as a read or a command from a snapshot past the gap. Events are only ever appended, so find what removed or restored rows of the event log, stop every node and restore a complete backup ([Restore a database](./backup#restore-a-database)); nothing is read past the gap meanwhile.

## A CoSec gateway refuses a valid token now and then {#a-cosec-gateway-refuses-a-valid-token-now-and-then}

A `401` with the code `TOKEN_INVALID` that comes and goes, a few calls in a hundred or fewer, with tokens otherwise valid, is the token issuer's clock ahead of the gateway's. Each such refusal falls just before a second's boundary. CoSec's gateway refuses a token whose `iat` (issued at) is in its future, with no leeway and no setting for one, so a skew of a few milliseconds is enough. In a rehearsal with about 3 ms between the issuer's clock and the gateway's, 30 calls were refused so, each at x.988 to x.999 s. Until the gateway accepts a skew (Ahoo-Wang/CoSec#1666), issue tokens a little in the past, with an `iat` 30 s before now, and keep the clocks synchronized.
