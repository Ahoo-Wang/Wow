---
title: Publish and Consume Streams
description: Choose what an aggregate publishes to other contexts, and read another context's published stream in a saga, a projection or a reactor, with the peer's own event classes.
outline: deep
---

# Publish and Consume Streams

A context shares what happened in it by publishing its aggregates' event streams. Other contexts read them as they read their own: a handler names the aggregate, takes the peer's event classes, and keeps its position in its own checkpoints. This page publishes the ordering's order and reads it in the payment context. [Between Contexts](../concepts/cross-context) compares this with the other ways contexts talk.

## What a context publishes

Every aggregate publishes its state events by default: one record per commit, with the commit's events and the state after it. The Manifest lists them as the context's `published` streams, and the context's Kafka sink writes them to the topic `wow.<context>.<aggregate>.state`. `@AggregateRoot` changes that per aggregate:

| Setting | Effect |
| --- | --- |
| `published = false` | The aggregate is not published |
| `publishState = false` | Its events are published without the state, for a state too large to send. The service's own [warehouse](../operate/clickhouse) still holds it |
| `topic = "…"` | Another topic name |

The ordering publishes its order as it is, on `wow.eshop-ordering.order.state`. A published stream is part of the context's contract: its events and its state's fields are what peers read, and the Manifest's compatibility check treats a removed or retyped field as breaking.

Publishing needs Kafka: [Kafka](../operate/kafka) describes the topics and the envelope.

## Read another context's stream

A handler takes that context's event class and the view of its state, both from its api module. The service's Manifest finds the aggregate from the context's contract; an event two of its aggregates share is named with `@OnEvent(aggregates = [<Context>Contract.<Aggregate>.QUALIFIED_NAME])`:

<!-- sample: examples/eshop/payment/payment-domain/src/main/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/OrderPaymentSaga.kt#peer-stream -->

```kotlin
@OnEvent
fun onOrderStockConfirmed(
    event: StateTypedEvent<OrderStateView, OrderStockConfirmed>
): CommandRequest<RequestPayment> =
    RequestPayment(event.ref.id, event.state.totalAmount).toCommandRequest(event.ref.id)
```

- **The event classes.** `OrderStockConfirmed` is the ordering api's class. The payment's domain module asks for the ordering api's contract, `implementation(wow.contract(project(":eshop-ordering-api")))`, for the generated `OrderStateView`; the payment's service finds the ordering's contract (`META-INF/wow/contract.json`) without a line.
- **The state.** `OrderStateView` is generated into the ordering api from its contract, one view per aggregate whose stream carries its state, named after the state class with `View` appended. It holds the state's fields: one is nullable when its type accepts `null`, or when the ordering neither requires it nor declares a default for it. A write-only property (`writeOnly` in the schema, which a state's schema holds only where a declared schema marks it, see the [Manifest guide](./manifest)) is no field of the view nor of a class it copies, since no read answers it and no stream carries it. A class whose every property is write-only is a plain class with no field, every instance of it equal; a state of write-only properties alone keeps such a class as its view. A class of the api (`OrderItem`, `OrderStatus`) is referenced; a type of the ordering's domain is copied into the view as a nested class; free-shape content is an `ObjectNode` (a free value a `JsonNode`). Fields the view does not have are ignored, so the ordering adding one breaks no reader. When the upstream publishes without the state (`publishState = false`), its api generates no view of it, and the handler declares its state nullable: a non-nullable state of a stream without state fails when the node starts. A state has no upgrades, as an event has: a record carries it as it was published. Once a later major of the upstream requires a new field, the new view does not read the records from before it, and a handler that reads their `event.state` parks for good; `StateEvent<*>` reads them, its state the record's JSON.
- **The access attributes.** Each published record's `access` holds the aggregate's access attributes after the commit, owner and space among them, as the upstream published them, with the state or without it; it is `null` when the stream was not stamped. A handler's `StateEvent` does not carry it.
- **The aggregates.** All the aggregates in `aggregates` belong to one context, written `context.aggregate`.
- **The kinds.** A saga, a projection and a reactor read a published stream the same way.

## Events the subscriber has no class for

A handler that takes a `StateTypedEvent<S, E>` is called only for the events that are an `E`. A handler that takes the whole `StateEvent<S>` gets each event as the api's class when the event's revision is the one the api's contract declares, and as a `PublishedEvent` otherwise: its `name` (`eshop-ordering.order.OrderShipped`), its `revision` and its JSON `body`. So a handler of the whole stream reads every revision the upstream publishes, and decides for itself what to do with a body its api has no class for.

A handler that takes a `StateTypedEvent<S, E>` does not pass over an `E` it cannot read. A record of the event at an earlier revision than the api's contract declares is read through the upgrades the event's class carries on itself, in its companion object ([Evolve Events](./event-evolution#upgrade-the-older-records)): the compiler binds them for each class the handler takes, each concrete class of a sealed `E` included, and the record is upgraded, on a copy, before the handler is called, as the upstream reads its own log. The upgrades travel from the earliest revision they reach without a gap: one the upstream wrote in its domain module upgrades its own log alone, and a record below it is not read. An `E` must be the event's class or a sealed type of the api's event classes: an interface or an abstract class that is not sealed is refused at build time.

When a record holds an event the handler takes at a revision it cannot read, a newer one or an earlier one its class's upgrades do not reach, the handling fails: the subscription retries and then parks the aggregate, and the parked entry names the event, the revision found, the contract's revision and the earliest one the class reads ([Failures](./failures)). This is decided once a commit, before the handler is called, so a commit is handled whole or not at all. The parked aggregate holds back its later commits for that subscription until it is retried or skipped; other aggregates go on. So when the upstream raises an event's revision, with its upgrade on the event's class:

- **Deploy the subscribers on the new contract first**, then the upstream. A subscriber reads the records of the earlier revision through the class's upgrades, and those of the new one as the class: nothing parks. A subscriber rolled back to the earlier contract parks at the records of the new revision, and handles them once it holds the new contract again and they are retried.
- **Deploy the upstream first**, then the subscribers on its new contract, then retry what parked: the records at the new revision park until a subscriber holds the new contract. Nothing is lost as long as the topic still retains the parked records; once retention deletes them, a retry fails and the entry can only be skipped, so size the topic's retention for how long a subscriber may wait ([Reading other contexts' streams](../operate/kafka#reading-other-contexts-streams)). Meanwhile, the subscription waits.
- **A typed handler that reads the topic from the beginning on the new contract**, a new subscriber or a projection rebuilt, reads each earlier record through the upgrades, in order. A record below the earliest revision the class's upgrades reach parks: take a contract whose class carries an upgrade from that revision and retry, skip the entry, which goes on without that commit for the subscription, or read the event with a handler of the whole stream. Nothing in 10.0 publishes a stream's history again at the current revision: the transport sink has no generation, unlike the ClickHouse and Elasticsearch sinks.
- **A handler of the whole stream** takes every revision, the older ones as a `PublishedEvent`, not upgraded: the way to read any revision on purpose.

A consumer generated from the Manifest, a TypeScript client or a generated JVM client, has no class and no upgrade: it reads the current revision alone. Only a JVM consumer that depends on the upstream's api module reads earlier ones.

An event the upstream renamed with `@Alias` is read the same way under its former name, on its own aggregate's stream. The topic keeps records under the former name: what was published before the rename, and what a node of the upstream's earlier code publishes until it is upgraded. Such a record is the api's class when its revision is the contract's. At another revision it is what a record under the current name at another revision is: a `PublishedEvent` of the former name to a handler of the whole stream; to a handler of the event's class, the upgraded class at an earlier revision the class's upgrades reach, and a parked aggregate otherwise. So take the upstream's new contract before the upstream renames the event. A handler of the event's class then receives every record of it at the contract's revision, under either name ([Evolve Events](./event-evolution#rename-a-command-or-an-event)). A subscriber still on the earlier contract does not know the new name, and passes its records over as those of an event it has no class for. The node does not start when two events of one aggregate claim one name by their names or former ones, in a contract on its class path or in the service's own Manifest; it names both.

The node does not start when a handler takes an event class the contract on its class path does not declare.

## Where it starts

A subscription to another context's stream that has no checkpoint yet starts by its kind:

- **A projection** starts at the beginning of the topic, so it fills its read model with what was published before, as far back as the topic still holds it ([Kafka](../operate/kafka#reading-other-contexts-streams)).
- **A saga's or a reactor's handler** starts where its service joins the stream. When no other subscription of the service has read the topic yet, that is the beginning, so a service that joins later still gets what was published before. When one has, it is the end, so a handler added later to a service that already reads the stream does not act on its history again: a new saga handler does not send commands for events its service read long ago. This is decided partition by partition, and a partition added to the topic later is read from its beginning whatever the start ([Subscriptions](../concepts/subscriptions)). The Manifest writes this start as `JOIN`.

`@OnEvent(start = OnEvent.Start.BEGINNING)` or `END` fixes it, and the host's `wow.subscriptions.[<context>.<processor.function>].start` overrides both, with `beginning`, `end` or an instant. An instant starts at the first record of each partition, in offset order, written at or after it, and every record after that one is handled, whatever its written time; at the end when none is. Its first start in a partition reads the retained records from the first to find it, skipping those it cannot decode. After its first checkpoint it goes on from there.

The service reads the topic without a Kafka consumer group: its offsets are in its own checkpoint store, beside its other subscriptions' positions. Each topic checkpoint also records the broker leader epoch of the last completed record; if a restart or catch-up later meets a record at a lower leader epoch than persisted, the read is refused and retried until an operator clears the affected checkpoint ([Kafka](../operate/kafka#reading-other-contexts-streams)).

## History imported from 9.x {#history-imported-from-9x}

A service migrated from 9.x publishes the history `migrate-data` imported into its log too, so its peers' projections can build their read models from it. Each record up to the cut-over the import recorded is marked imported (`imported` in the [state event](../reference/protocols#state-event)). A saga or a reactor passes over such a record as it passes over an event it does not handle, since 9.x already acted on it; a projection, and any system reading the topic, takes it. A service that was never migrated publishes no record so marked.

## Answer the upstream

A saga that reacts to a peer's event often answers with a command to that peer: the payment pays the order once its gateway approves the payment.

<!-- sample: examples/eshop/payment/payment-domain/src/main/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/OrderPaymentSaga.kt#peer-command -->

```kotlin
@OnEvent
fun onPaymentSucceeded(
    event: StateTypedEvent<PaymentState, PaymentSucceeded>
): CommandRequest<PayOrder> = PayOrder(event.ref.id, event.state.amount).toCommandRequest(event.state.orderId)
```

`body.toCommandRequest(id)` finds the ordering's order from the ordering api's contract, and the command goes to the ordering's command topic, `wow.eshop-ordering.commands`. A rejection comes back as a receipt, to the saga's `@OnRejected` handler:

<!-- sample: examples/eshop/payment/payment-domain/src/main/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/OrderPaymentSaga.kt#peer-rejected -->

```kotlin
/** An order that refuses its payment has the payment refunded. */
@OnRejected
fun onPayRejected(rejected: CommandReceipt.Rejected<PayOrder>): CommandRequest<RefundPayment> =
    RefundPayment("The order ${rejected.ref.id} refused the payment: ${rejected.error.message}")
        .toCommandRequest(rejected.source.id)
```

[Write a Saga](./sagas) covers derived commands, receipts and rejections in full.

## Sensitive values {#sensitive-values}

A published record carries the [`@Sensitive`](./queries#where-masking-stops) values of its state and of its events' bodies masked, as a read masks them: every `CONFIDENTIAL` value, and every `DISPLAY` value unless the ordering declares that the stream reveals them. The ordering's transport sink masks them as it writes the record. So a password hash or a phone number in the ordering's state reaches neither the payment's handler nor any other reader of the topic, and the topic does not hold it. The ordering's own subscriptions read its log, and get the values as they were committed.

A record carries only what its schema describes, as a read answers it: a property of a closed object that the schema does not declare, and a value of another JSON kind than its schema admits, are left out ([Where masking stops](./queries#where-masking-stops)). So a value Wow's JSON writes otherwise than the generated schema says, a value class over a class, a `@JsonValue` member, a value held as an interface, is published by no node, whatever it holds; the node logs a WARN line once for each such path. A record nothing is left out of, whose schema masks no value, goes out as the codec's text, byte for byte. One the masks change, or whose schema masks a value, is written from its parsed tree: the same values, a number in the token a decimal writes (`1.0E20` as `1.0E+20`, `1.2345678E7` as `12345678`, `-0.0` as `0.0`), and a key written twice by its last value.

- **What a reader gets:** the fields the schema describes and the same schema fingerprint, with the mask in place of each sensitive value. A mask is still a string, but a value type of the contract that checks its content when it is constructed may refuse it.
- **A stream that reveals its `DISPLAY` values:** the ordering declares it on the aggregate, `@AggregateRoot(revealsDisplay = true)`, when its peers need them raw, such as the phone number a payment sends a text to. Its `CONFIDENTIAL` values stay masked. The Manifest's `published` and the peer contract carry the declaration, so a consumer knows what it receives; turning it off later is a breaking change of the contract. The build refuses it on an aggregate whose published state and events hold no `DISPLAY` value, and the compiler on one that is not published.
- **How it differs from a revealing read:**
  - the ordering says the word, not the reader;
  - every reader of the topic gets the raw values, external consumers included: the topic's ACL is the boundary, and no read of it is audited;
  - the values stay in the topic for its retention.
- **The ordering's switch:** `wow.query.sensitivity.display-shared` off masks a revealing stream's `DISPLAY` values all the same, as it refuses a peer's revealing read.
- **Records published before the upgrade:** they keep every value as it was written ([Upgrade a Deployment](../operate/upgrades#sensitive-values-on-a-published-stream)).

### During a rolling upgrade {#during-a-rolling-upgrade}

The node that owns an aggregate's partition writes its records, and while a new version rolls out that is as often a node of the older code. It publishes a newer node's event at the revision it knows as its own read answers it: with only what its own schema describes, masked where its own schema marks a value. So the older nodes leave out every property a new version adds to an event without a new revision, a `@Sensitive` one among them, and every value it writes as another JSON kind than their schema admits; a consumer gets those from the newer nodes' records alone until the last older node stops. The state in such a record is computed without them too, and its `schemaFingerprint` names them ([State event](../reference/protocols#state-event)). An older node does not publish an event of a revision it does not know: it retries the entry and parks the aggregate until a newer node owns it, which is why `checkWowManifest` asks a new revision of a `@Sensitive` value added to an event of a published stream ([Event Evolution](./event-evolution#changes-that-need-nothing)). A field a new version newly marks `@Sensitive`, which the older schema declares already, is published by the older nodes as their schema says, raw if it says nothing: a break of that check, which a baseline records only to accept it until the last of them stops.

A scheduled command is trimmed the same way. The `command` of `wow.schedule.ScheduleSet` was serialised by whichever node scheduled it, and a command has no revision. So every node publishes it with only what its own schema of the command type describes, as a trace and an events query answer it. An older node leaves out every property a new version adds to a scheduled command, a `@Sensitive` one among them, and no revision is needed for it. The timer still sends the command as it was scheduled.

## External consumers

A system that is not a Wow service reads the same topics. Each record is an envelope keyed by the aggregate, so one aggregate's records stay in order: [Wire Protocols](../reference/protocols#kafka-envelope) describes it.

A record whose caller's wait goes on at a subscription of another context carries it, so that the subscription answers it if it reads the stream: the wait names only the service and node id it started on, never an internal `host:port` address. The publishing node keeps it on the record while the wait is not past its deadline and its next hop is a subscription of another context, or names no context; it reads no contract of that context to tell whether the subscription reads the stream. Readers inside the platform resolve `(service, node)` to the origin's internal port through peer discovery and `GET /wow/internal/members`, so external readers never see internal addresses ([Secure a Deployment](../operate/security#published-topics)).

## Test it

A test hands the handler a commit of the upstream's aggregate with the test DSL's `stateEvent`, built from the api's event class and its state view: [Test Domain Code](./testing#sagas).
