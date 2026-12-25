---
title: Publish and Consume Streams
description: Choose what an aggregate publishes to other contexts, and read another context's published stream in a saga, a projection or a reactor, with the peer's own event classes.
outline: deep
---

# Publish and Consume Streams

Share domain events across bounded contexts without writing message DTOs, serializer glue, or Kafka consumer loops. Every aggregate publishes a contract-checked Kafka stream out of the box, and peer sagas, projections, or reactors subscribe to it just like their own local events—using the upstream's typed event classes and generated `<State>View`, with automatic checkpointing, per-aggregate parking, and `@Sensitive` masking built in. This page walks through publishing eShop's ordering stream and consuming it in payment. (For how streams compare with synchronous calls, see [Between Contexts](../concepts/cross-context).)

## What a context publishes

Every aggregate publishes its state events by default: one Kafka record per commit containing the commit's events and the resulting state. The Manifest lists them under `published`, and the context's Kafka sink writes them to `wow.<context>.<aggregate>.state`. Customize publishing per aggregate on `@AggregateRoot`:

| Setting | Effect |
| --- | --- |
| `published = false` | Do not publish this aggregate |
| `publishState = false` | Publish events without the state payload (for very large states; the service's own [warehouse](../operate/clickhouse) still keeps the state) |
| `topic = "…"` | Override the Kafka topic name |

Ordering publishes its order stream as-is to `wow.eshop-ordering.order.state`. Published streams are part of the context's public contract—removing or retyping a published event or state field is flagged as breaking by Manifest compatibility checks ([Compatibility Rules](../reference/compatibility-rules)). Publishing requires Kafka ([Kafka](../operate/kafka)).

## Read another context's stream

A handler consumes the upstream's event class and generated state view from its `*-api` module. The service resolves the aggregate automatically from the upstream contract (when two upstream aggregates share an event class, disambiguate with `@OnEvent(aggregates = [<Context>Contract.<Aggregate>.QUALIFIED_NAME])`):

<!-- sample: examples/eshop/payment/payment-domain/src/main/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/OrderPaymentSaga.kt#peer-stream -->

```kotlin
@OnEvent
fun onOrderStockConfirmed(
    event: StateTypedEvent<OrderStateView, OrderStockConfirmed>
): CommandRequest<RequestPayment> =
    RequestPayment(event.ref.id, event.state.totalAmount).toCommandRequest(event.ref.id)
```

- **Event classes:** `OrderStockConfirmed` comes from the ordering `*-api` module. Payment's domain module imports the contract—`implementation(wow.contract(project(":eshop-ordering-api")))`—to get the generated `OrderStateView`; payment's service discovers `META-INF/wow/contract.json` automatically.
- **Generated state view (`<State>View`):** Generated in the upstream `*-api` module for each aggregate publishing state. Fields are nullable if the type allows `null` or the upstream neither requires them nor declares a default; `writeOnly` properties are excluded (a type with only `writeOnly` properties generates an empty value-equal class; see [Manifest](./manifest)). API types (`OrderItem`, `OrderStatus`) are referenced directly, domain-internal types are copied as nested classes, and free-shape JSON maps to `ObjectNode`/`JsonNode`. Unknown extra fields are ignored so additive upstream changes never break consumers. When `publishState = false`, no view is generated and handlers must declare a nullable state (non-nullable state fails startup). States have no upcasters—if a new upstream major requires a new field, older records park on typed `event.state` handlers; use `StateEvent<*>` to read raw JSON states instead.
- **Access attributes:** Each published record's `access` holds the aggregate's post-commit access attributes (including owner and space, or `null` if unstamped), whether or not state is published. Handler `StateEvent` parameters do not expose it.
- **Aggregates & handler kinds:** All entries in `aggregates` must belong to one context (`context.aggregate`). Sagas, projections, and reactors all consume published streams identically.

## Events the subscriber has no class for

How a handler handles unknown event types or mismatched revisions depends on its parameter type:

- **Whole-stream handler (`StateEvent<S>`):** Decodes each event as the API class when its revision matches the contract, or as a raw `PublishedEvent` (`name`, `revision`, JSON `body`) otherwise—never upgrading older revisions, ideal when you intentionally process arbitrary revisions.
- **Typed handler (`StateTypedEvent<S, E>`):** Called only for events matching `E` (which must be a concrete API event class or a sealed hierarchy of API event classes; open interfaces/abstract classes fail compilation). Earlier revisions are automatically upgraded on a copy via upcasters declared on the event class's companion object ([Evolve Events](./event-evolution#upgrade-the-older-records))—note that domain-module upcasters upgrade only the upstream's own log, not downstream subscribers.
- **Unreadable revision behavior:** If a record carries `E` at a newer revision or an earlier revision unreachable by the class's upcasters, handling fails before the handler runs: the subscription retries and then parks the aggregate, recording the event name, found revision, contract revision, and earliest supported revision ([Failures](./failures)). Other aggregates continue unaffected.

Rollout and replay strategies when the upstream bumps an event revision (with companion-object upcasters):

- **Subscribers first (zero-parking upgrade):** Upgrade subscribers to the new contract before deploying the upstream. Subscribers upcast older records and read new ones natively; rolling a subscriber back parks only new-revision records until restored and retried.
- **Upstream first:** New-revision records park safely on older subscribers until upgraded and retried—nothing is lost as long as the topic still retains the parked records; once retention deletes them, a retry fails and the entry can only be skipped, so size topic retention for how long a subscriber may wait ([Reading other contexts' streams](../operate/kafka#reading-other-contexts-streams)).
- **Rebuilding from topic start:** A typed handler reading from the beginning upcasts older records in order. Records older than the earliest supported upcaster park (resolve by upgrading with an older upcaster, skipping the entry, or reading via `StateEvent<S>`). In 10.0, transport sinks do not re-publish history at newer revisions.
- **Generated non-JVM consumers:** TypeScript and Manifest-generated JVM clients have no upcasters and read only the current contract revision.
- **Renamed events (`@Alias`):** Subscribers on the new contract read both old-name and new-name records at the contract revision (and upcast reachable earlier revisions; [Evolve Events](./event-evolution#rename-a-command-or-an-event)). Deploy the new contract to subscribers before the upstream renames the event; subscribers still on the old contract skip new-name records as unknown events. Startup fails if two events of the same aggregate claim the same current or alias name, or if a handler accepts an event class missing from class-path contracts.

## Where it starts

A subscription to a peer stream with no checkpoint chooses its starting offset by kind:

- **Projections** start at the topic `BEGINNING` so read models backfill all retained history ([Kafka](../operate/kafka#reading-other-contexts-streams)).
- **Sagas and reactors** default to `JOIN` (per partition): if no other subscription in this service has read the topic yet, start at the beginning; once any has, newly added handlers start at the end so they do not re-trigger side effects on historical events. Newly added topic partitions are always read from the beginning ([Subscriptions](../concepts/subscriptions)).

Override via `@OnEvent(start = OnEvent.Start.BEGINNING)` / `END`, or at runtime with `wow.subscriptions.[<context>.<processor.function>].start` (`beginning`, `end`, or an ISO-8601 instant—starting at the first record per partition written at or after that instant, scanning retained records on first start while skipping undecodable ones).

Wow manages offsets in its own checkpoint store without Kafka consumer groups, also persisting the broker leader epoch of the last completed record—if a restart or catch-up encounters a lower leader epoch, reading is refused and retried until an operator clears the affected checkpoint ([Kafka](../operate/kafka#reading-other-contexts-streams)).

## History imported from 9.x {#history-imported-from-9x}

A service migrated from 9.x also publishes history imported by `migrate-data` so peer projections can build read models. Records up to the migration cut-over carry the `imported` flag ([state event](../reference/protocols#state-event)): sagas and reactors skip them (9.x already reacted to them), while projections and external consumers process them normally.

## Answer the upstream

A saga reacting to a peer event typically replies with a command back to that peer—here payment pays the order after gateway approval:

<!-- sample: examples/eshop/payment/payment-domain/src/main/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/OrderPaymentSaga.kt#peer-command -->

```kotlin
@OnEvent
fun onPaymentSucceeded(
    event: StateTypedEvent<PaymentState, PaymentSucceeded>
): CommandRequest<PayOrder> = PayOrder(event.ref.id, event.state.amount).toCommandRequest(event.state.orderId)
```

`toCommandRequest(id)` resolves ordering's aggregate from the ordering `*-api` contract and sends `PayOrder` to `wow.eshop-ordering.commands`. Rejections return as receipts to the saga's `@OnRejected` handler:

<!-- sample: examples/eshop/payment/payment-domain/src/main/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/OrderPaymentSaga.kt#peer-rejected -->

```kotlin
/** An order that refuses its payment has the payment refunded. */
@OnRejected
fun onPayRejected(rejected: CommandReceipt.Rejected<PayOrder>): CommandRequest<RefundPayment> =
    RefundPayment("The order ${rejected.ref.id} refused the payment: ${rejected.error.message}")
        .toCommandRequest(rejected.source.id)
```

See [Write a Saga](./sagas) for derived commands, receipts, and rejection handling.

## Sensitive values {#sensitive-values}

The upstream transport sink masks `@Sensitive` values in both state and event bodies before writing to Kafka, so sensitive data never leaves the owning context onto shared topics (the owning service's own subscriptions read its local event log unmasked). Every `CONFIDENTIAL` value—and every `DISPLAY` value unless explicitly revealed—is masked, and only properties matching the generated schema are emitted (closed-object extras and schema-mismatched shapes such as class-wrapping value classes, `@JsonValue`, or interface-typed fields are omitted with a one-time `WARN`; masked records are rewritten from the parsed JSON tree with canonical decimal formatting and last-key-wins semantics). For the full schema-walking and masking specification, see [Masking and Visibility](../reference/masking-and-visibility) and [Schema and Serialization](../reference/schema-and-serialization).

- **What readers receive:** Schema-described fields with the same schema fingerprint and masked strings in place of sensitive values (note that contract value types validating format on construction may reject a masked string).
- **Revealing `DISPLAY` values on a stream:** Annotate `@AggregateRoot(revealsDisplay = true)` when peers genuinely need raw `DISPLAY` values (e.g., a phone number for SMS). `CONFIDENTIAL` values always stay masked. The Manifest and peer contract record this flag, so turning it off later is a breaking contract change. The build refuses it if no published state/event holds a `DISPLAY` field, and the compiler refuses it on unpublished aggregates.
- **How a revealing stream differs from a revealing read:** The publisher (not the reader) decides; *every* topic consumer including external ones receives raw values (topic ACLs are the boundary, with no per-read audit); and raw values remain on the topic for its full retention window.
- **Kill switch & pre-upgrade records:** Setting `wow.query.sensitivity.display-shared: false` masks `DISPLAY` values on revealing streams just as it blocks peer revealing reads. Records already written before an upgrade keep their written bytes ([Upgrade a Deployment](../operate/upgrades#sensitive-values-on-a-published-stream)).

### During a rolling upgrade {#during-a-rolling-upgrade}

Because whichever node owns an aggregate's partition publishes its records, an older-version node during a rolling rollout publishes a newer node's event using its own schema at the revision it knows:

- **Added properties & mismatched shapes:** Older nodes strip properties added without a revision bump (including `@Sensitive` fields) and values whose JSON kind does not fit the older schema, computing state and `schemaFingerprint` accordingly ([State event](../reference/protocols#state-event)) until the last older node stops.
- **Unknown revisions & newly marked `@Sensitive`:** An older node refuses to publish an unknown event revision—retrying and parking the aggregate until a newer node takes over—which is why `checkWowManifest` requires a revision bump when adding a `@Sensitive` field to a published event ([Event Evolution](./event-evolution#changes-that-need-nothing)). Newly marking an existing field `@Sensitive` is a breaking change that older nodes still publish raw until drained.
- **Scheduled commands (`wow.schedule.ScheduleSet`):** Commands have no revision, so every node trims `command` to its own command schema when publishing (matching trace and event queries). Older nodes omit newly added properties without requiring a revision bump, while the timer still delivers the full scheduled command.

See [Masking and Visibility](../reference/masking-and-visibility) for rolling-upgrade masking boundaries across all surfaces.

## External consumers

Non-Wow systems consume the exact same Kafka topics. Each record is an aggregate-keyed envelope preserving per-aggregate ordering ([Wire Protocols](../reference/protocols#kafka-envelope)).

When a caller's wait continues onto a subscription in another context, the record carries the wait's origin `(service, node)`—never an internal `host:port` address—as long as the deadline has not elapsed and the next hop targets another context (or no specific context). In-platform readers resolve `(service, node)` via peer discovery and `GET /wow/internal/members`, keeping internal topology hidden from external consumers ([Secure a Deployment](../operate/security#published-topics)).

## Test it

Feed an upstream commit to your handler in unit tests using the test DSL's `stateEvent` helper with the upstream API's event class and state view: [Test Domain Code](./testing#sagas).
