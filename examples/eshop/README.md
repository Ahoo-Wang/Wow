# Wow eShop

A complete **5-context, full-stack event-sourced microservices reference application** on Wow v10 (modelled on [dotnet/eShop](https://github.com/dotnet/eShop)) — proving Wow's **Write, Deliver, and Use** values end to end across PostgreSQL, Kafka, ClickHouse, CoSec, and a generated React web UI.

## Try the full 5-service shop + React UI in 2 minutes

Run all five services in a single JVM (in-memory topics, zero Docker required) with the React storefront (JDK 21 + pnpm):

```bash
./gradlew :eshop-e2e:eshopLocal          # starts all 5 services on ports 8081–8085
pnpm --filter wow-eshop-web... build     # once: build workspace TypeScript packages
pnpm --filter wow-eshop-web dev          # open http://localhost:5173
```

Switch between buyers (`alice`, `bob`) and staff (`erin`) in the header to publish products, receive stock, check out a basket while streaming a **15-hop cross-service `Wow-Wait`** live, trigger short-stock rejections and declined payments, and ship paid orders.

> Looking for the guided walkthrough? See the [End-to-End Tutorial](https://wow.ahoo.me/start/tutorial), [Developer Guide](https://wow.ahoo.me/guide/), [TypeScript Clients](https://wow.ahoo.me/typescript/), and [Datasets](https://wow.ahoo.me/data/datasets). Open developer-experience tracking notes live in [DX-GAPS.md](DX-GAPS.md); multi-service container tests and load baselines live in [e2e/README.md](e2e/README.md).

## Contexts

Five bounded contexts, each deployable as its own Spring Boot service and communicating over Kafka and internal HTTP ports:

| Context | Projects (`examples/eshop/<context>/`) | Aggregates | What it demonstrates | In classic eShop |
| --- | --- | --- | --- | --- |
| `eshop-catalog` | `:eshop-catalog-{api,domain,server}` | `product`, `brand`, `category` ([Catalog](#catalog)) | `Ownership.TENANT`, unique keys (`DecideScope.reserve`), `@QueryIndex` storefront queries, `@ServiceRoute` | `Catalog.API` |
| `eshop-basket` | `:eshop-basket-{api,domain,server}` | `basket` (one per buyer, `AggregateIdSource.OWNER`) | Owner-addressed ID-less routes, synchronous `context.call` checkout saga, 15-hop `Wow-Wait` | `Basket.API` |
| `eshop-ordering` | `:eshop-ordering-{api,domain,server}` | `order` | Order state machine, `wow-cosid` order numbering (`SO-…`), durable payment grace-period timer, ClickHouse `sales` dataset | `Ordering.API`, `OrderProcessor`, `GracePeriodManager` |
| `eshop-inventory` | `:eshop-inventory-{api,domain,server}` | `stock` (one per product) | Atomic reservation/commit/release, `@OnCommitted` & `@OnRejected` cross-context receipts, `@OnSchedule` morning delivery job | `AvailableStock` |
| `eshop-payment` | `:eshop-payment-{api,domain,server}` | `payment` (one per order) | `@InternalCommand`, `@MountedCommand` + `CommandTransformer` chargeback callback, published-stream consumption, gateway retries & refunds | `PaymentProcessor` |

The rest of the classic eShop maps like this:

- **Identity.** `Identity.API` becomes Wow's `:cosec`. It is not a context of its own.
- **Event bus.** The RabbitMQ event bus becomes Kafka.
- **Sales data.** The ordering's order stream reaches ClickHouse through the ClickHouse Sink, and the ordering serves it as the `eshop-ordering.sales` dataset (see [Sales](#sales)).
- **Web front ends.** One web UI, `examples/eshop/web`, on the TypeScript clients generated from the services' Manifests (see [Web UI](#web-ui)).
- **End-to-end tests.** `:eshop-e2e` (`examples/eshop/e2e`) holds them (see [Tests](#tests)): all five services on PostgreSQL, Kafka and ClickHouse, with failure scenarios and a load script.

## The order flow

```text
basket                       ordering                                   inventory
------                       --------                                   ---------
CheckoutBasket
  BasketCheckedOut ──SubmitOrder──▶ SUBMITTED
  (BasketCheckoutSaga)              │ AwaitStockValidation (OrderProcessSaga)
                                    ▼
                             AWAITING_VALIDATION ──ReserveStock (each product)──▶ StockReserved
                                    │                                             │ (or rejected: short stock)
                                    │ ◀──ConfirmOrderStock── @OnCommitted receipt ◀─┘ OrderProcessSaga, on wow.eshop-ordering.receipts
                                    ▼
                             STOCK_CONFIRMED ── schedules CancelOrder after the payment grace period
                                    │
                                    │ OrderPaymentSaga reads wow.eshop-ordering.order.state ──RequestPayment──▶ payment REQUESTED
                                    │                                       PaymentGatewaySaga charges the gateway │
                                    │ ◀──PayOrder (cancels the schedule)── OrderPaymentSaga ◀── SUCCEEDED ◀────────┤
                                    ▼                                                                              │
                             PAID ── ShipOrder ──▶ SHIPPED ──CommitReservation──▶ ReservationCommitted             │
                                                                                                                   │
                             CANCELLED ◀──CancelOrder── OrderPaymentSaga ◀── FAILED ◀──────────────────────────────┘

A rejected ReserveStock comes back as a receipt on wow.eshop-ordering.receipts:
OrderProcessSaga's @OnRejected sends CancelOrder ──▶ CANCELLED ──ReleaseReservation──▶ ReservationReleased
A declined payment's CancelOrder, and the grace period's scheduled one for an order not paid in time, do the same.
```

- **Order numbers.** An order's id is its number, `SO-<yyMMdd>-<sequence>` (`SO-261031-42`), which the ordering gives the order a `SubmitOrder` without an id creates, at admission. The basket names no order: its checkout saga calls `SubmitOrder` without one, and the call's request id comes from the basket's commit, so a retry or a replay is the same request, answered with the same order and number, and takes no other. A checkout learns the number from its wait: the result of `committed(eshop-ordering)`, and of every later hop of the ordering, names the order as its aggregate id. A checkout that waits for the basket's commit alone learns none.
  - **Where the numbers come from.** `wow-cosid` takes the order's ids from CosId's generator named after the aggregate, `eshop-ordering.order` (`ordering-server/src/main/resources/eshop-ordering-ids.yaml`, which the ordering's `application.yaml` imports). It is a segment: each node reserves ranges of one sequence from one store, so no two nodes give one number, and no machine slot is needed at any replica count. The store is the service's own database: CosId's `jdbc` store in the `postgres` profile, which creates its tables (`cosid_range`, ...) if they are missing, its `mongo` store in the `mongo` profile, and the service's memory on the memory backend. The day is the day the number was issued, in UTC, and the sequence never restarts, so a number is unique by its sequence alone, whatever the day or a node's clock; numbers have gaps (a node's unused range when it stops) and are not issued in order across nodes. `wow-cosid` also needs CosId's `default` generator, for aggregate types with none of their own; the ordering has no other, and it is a UUIDv7, which needs no machine slot either.
- **States.** `SUBMITTED → AWAITING_VALIDATION → STOCK_CONFIRMED → PAID → SHIPPED`, or `CANCELLED` from any state before `PAID`.
- **Grace period.** `eshop.ordering.payment-grace-period` (30 minutes) is a durable scheduled command, written with the commit that confirms the stock. Paying or cancelling the order cancels it. If it fires late on a paid order, the order rejects it, which is a normal guard.
- **Payment.** See [Payment](#payment). An employee may send `pay-order` itself, with the order's total; a buyer may not, since a word that the order is paid is no payment.
- **Buyer.** The order belongs to its buyer. The basket's owner is its buyer, and the checkout saga's `SubmitOrder` carries the basket's scope, as every command a saga derives carries the scope of the commit it handles. The order takes its owner from that command, and so does the payment the payment context's saga creates for it.
- **Employees.** As the catalog does, the inventory, ordering, and payment services each have a `CommandAuthorizer`. The basket's keeps the anonymous caller alone from a basket outside development, since the kernel keeps every other buyer from it. `InventoryAuthorization` lets only an employee (a tenant-level caller, `Caller.tenantLevel`), a service, or, in a development profile alone, the anonymous caller of a service tried out change a stock, so a buyer can neither receive nor reserve stock over HTTP. `OrderingAuthorization` likewise keeps a buyer from declaring its order paid (`PayOrder`), shipping it (`ShipOrder`) or sending the saga-driven stock-validation commands (`AwaitStockValidation`, `ConfirmOrderStock`), and `PaymentAuthorization` keeps a buyer from requesting payments (`RequestPayment`), triggering refunds (`RefundPayment`) or deleting its payment, and everyone but the payment gateway's own principal (the role `payment-gateway`) from posting its chargeback callback (`ChargebackNotified`). The sagas' own commands reach the stock, order, and payment on their contexts' command topics, where no authorizer is asked about them. In each service the snapshot rebuild is an employee's alone. A scheduled job runs for the whole service, so its commands also take a caller that may act across scopes; none of the example's development callers is one, an employee included.
- **Pricing simplification.** For example simplicity, `AddBasketItem` accepts `unitPrice` from the buyer client and `BasketCheckoutSaga` forwards it into `SubmitOrder` without re-validating against the catalog's authoritative prices. Do not copy that pattern to production: look up or verify authoritative prices from the catalog service (for example via `POST /eshop-catalog/quotes`) before creating an order.
- **Stock confirmation.** The inventory sends the receipt of each reservation it commits back to `wow.eshop-ordering.receipts`, because `OrderProcessSaga` declares an `@OnCommitted` handler of `ReserveStock`; the handler confirms the product on the order. The receipt carries the stock's id, its version and the command's result, not its state, and the saga handles each receipt once.
- **Waiting for the order.** A checkout's `Wow-Wait` can follow the order the whole way to its payment, in 15 hops: every saga on the way, the ordering's `@OnCommitted` handler of the reservations' receipts included, until the payment's `PayOrder` is committed in the ordering context. Each hop names its saga and context:

  ```text
  committed > handled(eshop-basket/BasketCheckoutSaga.onBasketCheckedOut) > committed(eshop-ordering)
    > handled(eshop-ordering/OrderProcessSaga.onOrderSubmitted) > committed(eshop-ordering)
    > handled(eshop-ordering/OrderProcessSaga.onOrderAwaitingValidation) > committed(eshop-inventory)
    > handled(eshop-ordering/OrderProcessSaga.onReserveCommitted) > committed(eshop-ordering)
    > handled(eshop-payment/OrderPaymentSaga.onOrderStockConfirmed) > committed(eshop-payment)
    > handled(eshop-payment/PaymentGatewaySaga.onPaymentRequested) > committed(eshop-payment)
    > handled(eshop-payment/OrderPaymentSaga.onPaymentSucceeded) > committed(eshop-ordering)
  ```

  (written on one line in the header). The basket knows only the ordering's Manifest, its one peer. It lets the hops of the inventory and the payment through, and each is checked where the chain arrives. Each saga adds two hops, its own and the next commit, and the 15 hops fit in the default of 16 (`wow.wait.max-hops`). Shipping is the client's command, so the wait cannot go past the payment. A declined payment's `onPaymentSucceeded` sends nothing: the wait ends at its hop, its result marked `chainEnded` and naming the order's commit as `pending`, the hop that will not come. A reservation's receipt carries the rest of the chain back to the ordering, where the `@OnCommitted` handler's hop is signalled and its confirmation goes on with it.

### Naming

- **Context names.** Each context is named `eshop-<context>` (`@BoundedContext` in each `-domain`), so it does not clash with the 9.x example's `example`.
- **No dots.** A context name holds no dot, because Wow writes a type as `<context>.<aggregate>`.
- **Commands and routes.** Commands and events are named `eshop-catalog.product.CreateProduct`. Routes start with `/eshop-catalog/product/`.
- **Gradle projects.** Every Gradle project is named `eshop-*`, so none clashes with a 9.x example's projects.

### Dependencies

Each `-api` depends on `:api`. Each `-domain` depends on its API and on `:kernel`, and the compiler (KSP) generates its models, its binding index and its Manifest fragment. Each `-server` is a Spring Boot application on the host, `:spring-boot`. The architecture tests (`test/architecture`, `ArchitectureRules`) enforce the rest:

- The eShop reaches Wow modules and other eShop projects only.
- No `-api` or `-domain` reaches `:runtime`.

### Validation

A command's shape is checked before its aggregate decides: each `-api` puts Jakarta constraints on its commands (`@field:Positive`, `@field:NotBlank`, `@field:NotEmpty`; `List<@Valid OrderItem>` for the items of an order, whose module enables `-Xemit-jvm-type-annotations` so that the annotation reaches the class file; a single nested object takes `@field:Valid`), and each `-server` has a Bean Validation provider (`spring-boot-starter-validation`). The gateway checks every command it takes, from HTTP, in process, or from a saga or another context, and answers a violation `wow.command.invalid` (400) with its `violations`. An aggregate rejects only what needs its state, with an `@ErrorCode`: a product the basket does not hold, an empty basket, a short stock. Which basket a buyer reaches is not the basket's rule: its id is its buyer's (`@AggregateRoot(idSource = AggregateIdSource.OWNER)`), so a buyer's routes name no basket, and another buyer's basket is `wow.aggregate.forbidden` (403).

## Payment

Modelled on classic eShop's `PaymentProcessor`: one aggregate, `payment`, one per order (its ID is the order's ID).

| Command | Sent by | Accepted when | Rejections |
| --- | --- | --- | --- |
| `RequestPayment` (creates it) | `OrderPaymentSaga`, on the order's `OrderStockConfirmed` | The payment does not exist yet | None: an amount that is not positive breaks the command's constraint (`wow.command.invalid`, 400) |
| `ConfirmPayment` (internal) | `PaymentGatewaySaga`, when the gateway approves | `REQUESTED`; again on `SUCCEEDED` changes nothing | `wrong-status` (409) |
| `FailPayment` (internal) | `PaymentGatewaySaga`, when the gateway declines | `REQUESTED`; again on `FAILED` changes nothing | `wrong-status` (409) |
| `RefundPayment` | `OrderPaymentSaga`, when the order rejects its `PayOrder`; an employee | `SUCCEEDED`; again on `REFUNDED` changes nothing | `wrong-status` (409) |
| `RecordChargeback` (internal) | the gateway's chargeback callback, `ChargebackNotified` | `SUCCEEDED` or `REFUNDED`; the last dispute again changes nothing | `wrong-status` (409), also while the payment is still `REQUESTED`: the gateway calls back again |

- **States.** `REQUESTED`, then `SUCCEEDED` or `FAILED`; a succeeded payment may become `REFUNDED`.
- **Internal commands.** `ConfirmPayment` and `FailPayment` record the gateway's answer, so only the gateway saga sends them: they are `@InternalCommand`, the public port serves no route of them, and the web app's generated clients have none. A buyer cannot confirm a payment the gateway never charged.
- **Request.** `OrderPaymentSaga.onOrderStockConfirmed` reads the order stream the ordering context publishes, `wow.eshop-ordering.order.state`, matches `eshop-ordering.order.OrderStockConfirmed` by name and reads the order's `totalAmount` from its published state. The server starts it at the beginning of the stream.
- **Gateway.** `PaymentGatewaySaga` charges the `PaymentGateway` for each requested payment, with its execution as the idempotency key, and records the answer. It is a saga, not a reactor, because it sends a command. The server binds the `SimulatedPaymentGateway`: it approves an amount up to `eshop.payment.gateway.limit` (1000.00) and declines one above it, so a test picks the outcome by the order's total.
- **Outcome.** A succeeded payment sends `PayOrder` (the payment's id and amount) to the ordering context; a failed one sends `CancelOrder`, and the cancelled order releases its stock as any cancelled order does.
- **Refund.** An order that rejects its `PayOrder` (cancelled meanwhile, when its grace period passed, say) comes back as a receipt on `wow.eshop-payment.receipts`, and `OrderPaymentSaga.onPayRejected` refunds the payment. `PaymentGatewaySaga.onPaymentRefunded` then returns the money through the gateway (`PaymentGateway.refund`), once per refund by its idempotency key; a gateway that does not make the refund is retried, then the payment is parked for an operator. What a dispute took back is not returned: it is another event, `PaymentChargedBack`. A parked refund has no automatic retry (`wow.subscriptions` in the service's `application.yaml`): the operator retries it, or skips it when a dispute took the money back meanwhile. Nothing follows a chargeback on the order: the example does not stop its shipment.
- **A refused cancellation.** An order that rejects a failed payment's `CancelOrder` is already paid or shipped, so `OrderPaymentSaga.onCancelRejected` accepts that code (`rejected.accept`) and derives nothing; any other code parks the payment.
- **Chargeback.** The gateway calls back when a buyer disputes a payment with their bank: `ChargebackNotified` (`merchantReference`, `disputeId`, `reason`), in the gateway's shape, is a mounted command (`@MountedCommand(aggregate = "payment")`) with no `@OnCommand`. The server's transformer, `Chargebacks`, turns it into the `RecordChargeback` of the payment the reference names, an `@InternalCommand`, so no client sends it by itself, and keeps the dispute in the `dispute-id` header. The gateway knows no payment id, so it posts to the route without one, `POST /eshop-payment/payment/chargeback-notified`, signed in as a principal of its own with the role `payment-gateway`, which lets it send nothing else (behind CoSec, its documents should keep it from the other routes too); the result's `transformedFrom` and the stream's `wow.transformed-from` header name the callback, and the command it becomes is authorized again as itself.
- **Peers.** The payment knows the ordering's contract from the jar of `eshop-ordering-api`, which its domain module depends on. The ordering knows nothing of the payment.

## Sales

The ordering's `clickhouse` profile turns on the ClickHouse Sink: it writes the order stream to `eshop_ordering__order__state_events`, with the views `eshop_ordering__order__state` and `eshop_ordering__order__state_flat`. The dataset file `META-INF/wow/dataset/eshop-ordering.sales.json` of the ordering server declares the `eshop-ordering.sales` dataset over the flat view: one row per order in its current state, with its `status` and `totalAmount` beside the system columns (`aggregate_id`, `owner_id`, the buyer, `commit_time`, ...). The items are a list, which the flat view leaves out, so the dataset has no revenue per product.

The ordering serves it at `/wow/dataset/eshop-ordering/sales/query`. For example, the revenue by status, then the shipped revenue by day:

```bash
curl -s -X POST localhost:8083/wow/dataset/eshop-ordering/sales/query -H 'Content-Type: application/json' -d '{
  "kind": "aggregate", "filter": {"op": "match-all"},
  "groupBy": [{"type": "terms", "field": "status", "alias": "status"}],
  "metrics": [{"type": "count", "alias": "orders"},
              {"type": "numeric", "function": "sum", "expression": {"type": "field", "field": "totalAmount"}, "alias": "revenue"}]}'
curl -s -X POST localhost:8083/wow/dataset/eshop-ordering/sales/query -H 'Content-Type: application/json' -d '{
  "kind": "aggregate", "filter": {"op": "eq", "field": "status", "value": "SHIPPED"},
  "groupBy": [{"type": "date-histogram", "field": "commit_time", "alias": "day", "unit": "day"}],
  "metrics": [{"type": "numeric", "function": "sum", "expression": {"type": "field", "field": "totalAmount"}, "alias": "revenue"}]}'
```

The Sink writes behind the commits, so a query right after an order's change may still read its previous state.

## Catalog

Three aggregates corresponding to classic eShop's catalog items, brands, and types:

| Aggregate | Commands | Rejections |
| --- | --- | --- |
| `product` | `CreateProduct` (a draft; brand and category optional), `UpdateProduct` (name, description, brand, category), `ChangeProductPrice`, `PublishProduct`, `DelistProduct`, `DiscontinueProduct` (for good, with a reason: the product leaves the catalog, deleted as `DeleteAggregate` deletes it) | `incomplete` (409): publishing without a brand and a category, or removing one from a published product; `not-published` (409): delisting a product that is not published |
| `brand` | `CreateBrand`, `RenameBrand`, `RemoveBrand`, `RestoreBrand` | `name-taken` (409) |
| `category` | `CreateCategory`, `RenameCategory`, `RemoveCategory`, `RestoreCategory` | `name-taken` (409) |

- **Codes.** Each code is `eshop-catalog.<aggregate>.<code>`, answered as an RFC 9457 problem. A blank name or a price that is not more than zero breaks the command's constraints instead (`wow.command.invalid`, 400).
- **Product status.** A product is `DRAFT`, `PUBLISHED` or `DELISTED`. A delisted product can be published again. Publishing a published product, or a command that changes nothing, is accepted and writes nothing.
- **Unique names.** Brand and category names are unique, ignoring case and surrounding blanks. The aggregate reserves the name with `DecideScope.reserve`, and a rename releases the old name once its events are appended (`DecideScope.release`) when the normalized key changes. A removed brand or category gives its name up, and its restore takes the name again or is refused when another holds it by now; neither takes the built-in `DeleteAggregate` and `RestoreAggregate`, which release and reserve no key.
- **References.** A product names its brand and category by id. The catalog does not check that they exist.
- **Callers.** The products, brands and categories belong to the tenant (`@AggregateRoot(ownership = Ownership.TENANT)`), so every shopper reads them. In development the host gives the two caller levels from headers, standing in for CoSec: `Wow-User: <id>` with `Wow-Owner: <id>` is a buyer, and `Wow-User` with `Wow-Roles: employee` and no owner is an employee, a caller of the whole tenant. The server's `CommandAuthorizer` (`CatalogAuthorization`) lets only an employee change the catalog. A request without `Wow-User` is the anonymous caller, for trying the service out; outside a development profile the authorizers refuse it every command. The snapshot rebuild (`POST /eshop-catalog/<aggregate>/wow.snapshot.rebuild-snapshot`), one of Wow's operational commands, is an employee's alone, never a buyer's or the anonymous caller's: the server's `CommandAuthorizer.operational` bean decides those commands, which the public port refuses without one.

The storefront reads the product snapshots through the HTTP query routes: `POST /eshop-catalog/product/snapshot/query`. The product's state declares `@QueryIndex` indexes for what the storefront filters and sorts on:

- `state.categoryId` with `state.status` and `state.price`;
- `state.brandId` with `state.status` and `state.price`;
- `state.status` with `state.price`;
- `state.price`.

Run the catalog on PostgreSQL to query it with these indexes. For example, the published products of a category, cheapest first, two per page:

```bash
./gradlew :eshop-catalog-server:run --args='--spring.profiles.active=postgres'   # a database eshop_catalog on localhost:5432
curl -s -X POST localhost:8081/eshop-catalog/product/snapshot/query -H 'Content-Type: application/json' -d '{
  "kind": "paged",
  "filter": {"op": "and", "operands": [
    {"op": "eq", "field": "state.categoryId", "value": "mugs"},
    {"op": "eq", "field": "state.status", "value": "PUBLISHED"}]},
  "sort": [{"field": "state.price", "direction": "asc"}],
  "pagination": {"index": 1, "size": 2}}'
```

`GET` on the same path answers the model's descriptor: its fields and their operators; the [Query Language](https://wow.ahoo.me/reference/query-language) reference describes the filter language.

The catalog also serves service routes of its own code, `Storefront` (`@ServiceRoute`, [Service Routes](https://wow.ahoo.me/guide/service-routes)): `GET /eshop-catalog/listings/{id}`, a published product as a shopper sees it, `204 No Content` for any other; `GET /eshop-catalog/categories/{categoryId}/listings?limit=`, a category's published products, cheapest first; and `POST /eshop-catalog/quotes`, the price of a basket's lines. The web app's generated client calls them as `catalog.routes`.

## Running

Use JDK 21. Start a service from the repository root. Each one runs on the memory backend by default, on its own public port and its own internal (cluster) port:

| Service | Command | Public port | Internal port | Swagger UI |
| --- | --- | --- | --- | --- |
| catalog | `./gradlew :eshop-catalog-server:run` | 8081 | 9091 | http://localhost:8081/swagger-ui.html |
| basket | `./gradlew :eshop-basket-server:run` | 8082 | 9092 | http://localhost:8082/swagger-ui.html |
| ordering | `./gradlew :eshop-ordering-server:run` | 8083 | 9093 | http://localhost:8083/swagger-ui.html |
| inventory | `./gradlew :eshop-inventory-server:run` | 8084 | 9094 | http://localhost:8084/swagger-ui.html |
| payment | `./gradlew :eshop-payment-server:run` | 8085 | 9095 | http://localhost:8085/swagger-ui.html |

The basket, ordering, inventory and payment services talk over Kafka. Run on this machine without the `kafka` profile, each service keeps its topics in its own JVM (`wow.transport` derives this in development), where other services do not see them; `./gradlew :eshop-e2e:eshopLocal` runs all five in one JVM that way. Each of the four has two profiles:

- **`kafka`** sets Kafka on `localhost:9092`: each service creates the topics it owns at startup (`wow.kafka.ddl` follows `wow.ddl`, `auto` by default). On ordering and inventory it also turns on the command intake. On payment it starts `OrderPaymentSaga.onOrderStockConfirmed` at the beginning of the order stream.
- **`postgres`** puts the service on PostgreSQL. Its database is `eshop_basket`, `eshop_ordering`, `eshop_inventory` or `eshop_payment` on `localhost:5432`.

The ordering has a third profile, **`clickhouse`**: the Sink writes its order stream to ClickHouse on `localhost:8123`, and it serves the sales dataset (see [Sales](#sales)).

Every server has two more:

- **`cosec`** is how the services are deployed, behind the CoSec gateway ([Secure a Deployment](https://wow.ahoo.me/operate/security)). The gateway verifies each request's CoSec token, decides the request with its documents and forwards the principal it verified in the `CoSec-Identity` header; the service reads it in CoSec's gateway mode, without a secret, documents or Redis of its own, and wow-cosec's resolver makes it the caller. A request without the header is anonymous, and since the service believes any `CoSec-Identity`, only the gateway may reach it. A principal with the role `employee` is an employee, which the role states to be tenant-level (`wow.cosec.tenant-level.roles`), any other a buyer; the payment service also knows the payment gateway's own principal, by the role `payment-gateway`. The headers above name nobody there.
- **`mongo`** puts the service on a MongoDB replica set (`spring.mongodb.uri`, `localhost:27017` by default), its database `eshop_catalog`, `eshop_basket`, … like the PostgreSQL ones. The host creates the client from the URI.

Each server's image is built from its Gradle distribution with `deploy/eshop-<context>/Dockerfile`.

With the `kafka` profile, each service creates the topics it owns when they are missing: its command topic with exactly as many partitions as its log (`wow.log.partitions`, 64 by default), its receipts topic, with as many, when its sagas send commands to another context (the inventory's send none), and its state topics. A service that reads another's topic waits until that service has created it. In production, set `wow.ddl: validate` (or `wow.kafka.ddl` alone) and create the topics beforehand ([Deployment](https://wow.ahoo.me/operate/kafka)):

```bash
./gradlew :eshop-inventory-server:run --args='--spring.profiles.active=kafka'
./gradlew :eshop-ordering-server:run --args='--spring.profiles.active=kafka'
./gradlew :eshop-basket-server:run --args='--spring.profiles.active=kafka'
./gradlew :eshop-payment-server:run --args='--spring.profiles.active=kafka'
```

In a development profile (`dev`, which `./gradlew run` and `eshopLocal` add), every server reads the caller from the host's development headers: `Wow-User` (the subject), `Wow-Owner` (the owner of what it creates; none for a caller of the whole tenant), `Wow-Roles` and `Wow-Tenant`. A request without `Wow-User` is the anonymous caller. A server in a development profile binds its internal port to the loopback interface unless `wow.internal.host` names another address. Without that profile a server without CoSec does not start, whatever address it binds, since any client could name its caller. For example:

```bash
curl -s localhost:8081/wow/manifest
EMPLOYEE=(-H 'Wow-User: erin' -H 'Wow-Roles: employee')    # changes the catalog
BUYER=(-H 'Wow-User: alice' -H 'Wow-Owner: alice')        # reads the catalog, owns her basket (id alice) and orders
curl -s -X POST localhost:8081/eshop-catalog/brand/wow/create-brand "${EMPLOYEE[@]}" \
  -H 'Content-Type: application/json' -d '{"name":"Wow"}'
curl -s -X POST localhost:8081/eshop-catalog/category/mugs/create-category "${EMPLOYEE[@]}" \
  -H 'Content-Type: application/json' -d '{"name":"Mugs"}'
curl -s -X POST localhost:8081/eshop-catalog/product/mug/create-product "${EMPLOYEE[@]}" \
  -H 'Content-Type: application/json' -d '{"name":"Wow mug","price":8.50,"brandId":"wow","categoryId":"mugs"}'
curl -s -X POST localhost:8081/eshop-catalog/product/mug/publish-product "${EMPLOYEE[@]}"
curl -s localhost:8081/eshop-catalog/product/mug/state "${BUYER[@]}"
curl -s -X POST localhost:8084/eshop-inventory/stock/mug/receive-stock \
  -H 'Content-Type: application/json' -d '{"quantity":10}'
curl -s -X POST localhost:8082/eshop-basket/basket/add-basket-item "${BUYER[@]}" \
  -H 'Content-Type: application/json' -d '{"productId":"mug","unitPrice":8.50,"quantity":2}'
ORDER=$(curl -s -X POST localhost:8082/eshop-basket/basket/checkout-basket "${BUYER[@]}" -H 'Content-Type: application/json' -d '{}' \
  -H 'Wow-Wait: committed > handled(eshop-basket/BasketCheckoutSaga.onBasketCheckedOut) > committed(eshop-ordering)' |
  jq -r .ref.id)                                                          # the order's number, SO-261031-1
curl -s "localhost:8083/eshop-ordering/order/$ORDER/state" "${BUYER[@]}"  # alice's order: STOCK_CONFIRMED, then PAID
curl -s "localhost:8085/eshop-payment/payment/$ORDER/state"
```

## Web UI

`examples/eshop/web` is a React app (Vite, shadcn) built on the TypeScript clients `wow-generator` generates from the five Manifest baselines into `src/generated/<context>/` (`pnpm --filter wow-eshop-web generate`; a test holds them byte for byte). A switcher in its header picks the caller it sends as `Wow-User` with `Wow-Owner` or `Wow-Roles`: the buyers `alice` and `bob`, or the employee `erin`.

- **Shop.** Products from the catalog's snapshot query, searched by name and category, sorted and paged, and their stock from the inventory's, in one query. The search, category, sort and page are kept in the address, so a link, a reload and Back show the same products. A buyer sees the published ones and adds those in stock to the basket.
- **Catalog admin** (employee). Brands and categories, each listed and renamed in place. Products: created as drafts, edited (name, description, brand, category), priced, published or delisted, discontinued, and their stock received in the inventory. Each action's outcome shows where it was taken.
- **Basket and checkout** (buyer). The checkout streams the 15-hop wait of [Waiting for the order](#the-order-flow) and shows each hop as it is reached: to the paid order, to the hop that failed, or to the hop where the server says the chain ended (`chainEnded`, with the hops `pending`). Results are grouped by hop and by the function that sent them, never by their place in the stream. An order of several products reserves and confirms each of them, so the stream has more results than the plan has hops, and the page shows each hop once with its functions (`ReserveStock ×2`).
- **Orders.** A buyer's own orders, and every order for an employee, who ships the paid ones. An order shows with its payment, read apart, so a payment service that does not answer leaves the order shown.
- **Problems.** A refusal or rejection shows its title, status, code, detail and violations. A service that did not answer is named, with a button to try again. A command whose answer was lost may have been carried out: the same request sent again goes out under the same `Wow-Request-Id`, so nothing is done twice (`src/shop/sameRequest.ts`). The basket's `+` and `-` compute the quantity from the row read again, so once the lost change shows there the next press is another request: their problem asks the buyer to check the row first.
- **Users.** Switching user starts each page afresh: nothing of the last user's checkout or problems shows.

The dev server forwards each context's routes (`/eshop-<context>/`) to its service on the ports of [Running](#running) (`ESHOP_<CONTEXT>_URL` overrides one). Without Kafka, run the whole shop in one JVM, in memory: `EshopLocal` runs the five services with `runWowLocal` of `wow-test-spring-boot`, sharing one set of in-memory topics among them ([Run several services locally](https://wow.ahoo.me/start/quickstart#run-several-services-locally)). `-Dwow-local.ports=random` binds every port at 0, and it prints `wow-local ready {…}` with the public ports once they listen.

```bash
./gradlew :eshop-e2e:eshopLocal          # the five services, ports 8081 to 8085
pnpm --filter wow-eshop-web... build                     # once: the workspace packages it uses
pnpm --filter wow-eshop-web dev                          # http://localhost:5173
```

`pnpm test` runs the component tests. `pnpm test:e2e` is the end-to-end test: it starts `EshopLocal` on ports bound to 0 (`-Dwow-local.ports=random`, stopping when its standard input closes: `-Dwow-local.exit-on-stdin-eof=true`), the dev server against them, and drives the UI in Chromium from the catalog to a shipped order, with a short stock and a declined payment. Build its class path first with `./gradlew :eshop-e2e:eshopLocalClasspath` (JDK 21). Set `ESHOP_WEB_BROWSER_CHANNEL=chrome` to run it in an installed Chrome.

## Tests

The catalog's tests are in three places:

- **`:eshop-catalog-domain`.** The specs of the three aggregates (`aggregateSpec`), a test of the binding index and fragment, and `StatePropertiesTest`: the compiler's `ProductStateProperties`, `BrandStateProperties` and `CategoryStateProperties` name exactly the state schemas' paths, and the query DSL takes them.
- **`:eshop-catalog-server`.** Its commands and rejections over HTTP (`CatalogEndToEndTest`), and the storefront's query contract on the memory backend (`CatalogQueryContract`): the descriptor, lists, pages, cursors and counts, a list as server-sent events, a product's events by version, the operator and the creator from the employee's command to the snapshot query, and the storefront's query written with the DSL and `ProductStateProperties`, run on the node's query gateway.
- **`:eshop-e2e`.** The storefront queries, the DSL's query and the indexes on PostgreSQL, in a container (`CatalogPostgresTest`). The catalog server is not in the root build's `integrationTestProjects` list (#5344), so its container test lives in `:eshop-e2e`.

The basket, ordering and inventory tests:

- **Aggregates.** Each domain module has `aggregateSpec` specs: `BasketSpec`, `OrderSpec` (the state machine and the grace period, with `advanceTime`), `StockSpec` and `PaymentSpec`.
- **Sagas.** `BasketCheckoutSagaTest`, `OrderProcessSagaTest` (with the `@OnRejected` and `@OnCommitted` handlers), `PaymentGatewaySagaTest` (over the simulated gateway) and `OrderPaymentSagaTest` (with the refund on a rejected `PayOrder`).
- **Servers.** Each server test starts its service on the memory backend. The basket, ordering and payment tests give it in-memory topics and drive it over HTTP: the basket's checkout (and its `DeleteAggregate` / `RestoreAggregate` lifecycle, refused with `wow.aggregate.deleted` (410) while deleted), the order's flow and grace period without an inventory, and the payment's approval and decline without an ordering. Besides:
  - `OrderLifecycleTest`: the lifecycle routes on an order (`Order` narrows its lifecycle to `TransferOwner` and `TransferSpace` so deleting an order cannot strand reserved stock): moved to another buyer's account, which the former owner then neither reads nor changes; moved into a fulfilment space by an employee; and `DeleteAggregate` / `RestoreAggregate` absent and refused.
  - `PaymentTransformationTest`: the chargeback callback is recorded on the payment it names through the route without an id, an unknown reference is `wow.aggregate.not-found` naming the callback, and a second transformer of the callback stops the service from starting. `PaymentTransformationAuthorizationTest` gives the service an authorizer that lets one gateway alone record a chargeback: another gateway's callback is taken, and the command it becomes is refused.
  - `PaymentJoinsLaterTest`: the ordering's stream already holds an order whose stock was confirmed when the payment service first starts; with no configured start, the order-payment saga reads that stream, another context's, from its beginning, so the payment is still requested and charged.
- **`:eshop-ordering-server` `integrationTest`.** `OrderingAnalyticsTest` runs the ordering in the test's JVM in its `postgres` and `clickhouse` profiles, on PostgreSQL and ClickHouse in containers: the orders' snapshot and event queries are each buyer's own and every order an employee's; the Sink writes each order's current state to the flat view, and the sales dataset is read in the caller's scope, aggregated by buyer, listed and described with its version as ETag.
- **`:eshop-e2e`.** Besides `CatalogPostgresTest`:
  - `EshopE2eTest`: the catalog and inventory, each in a JVM of its own.
  - `EshopSharedJvmTest`: services in the test's JVM, on one class path, each including its own context: the catalog and basket; and the inventory, ordering and payment, whose servers carry each other's Manifests as peers (#4385). Services on one class path read one `application.yaml`, so the test passes each one's configuration as arguments.
  - `EshopOrderFlowTest`: the basket, ordering and inventory, each in a JVM of its own with its `postgres` and `kafka` profiles, on PostgreSQL and Kafka in containers. It covers the checkout end to end, the rejection's compensation and the grace period. No payment service runs, so the test pays the order itself.
  - `EshopPaymentFlowTest`: the ordering, inventory and payment the same way, with a gateway limit of 100.00. An order of 29.00 is paid and shipped; an order of 150.00 is declined, cancelled, and its stock released.
  - `EshopFullChainTest`: all five services the same way (`EshopStack`), the ordering with its `clickhouse` profile, on PostgreSQL, Kafka and ClickHouse in containers. In order:
    1. **Full chain.** Products created and published in the catalog, their stock received, a basket filled at the catalog's prices and checked out with the 15-hop wait of [Waiting for the order](#the-order-flow), which answers with the committed `PayOrder`; then the order shipped and its reservations committed, each order event once.
    2. **Declined payment** (#4487). An order over the gateway's limit: `OrderPaymentSaga.onPaymentSucceeded` sends nothing, so the 15-hop wait ends at that hop, answered `chainEnded` with the ordering's commit as its `pending` hop, at once and as server-sent events alike, and the order is cancelled.
    3. **Rejection.** A stock too short cancels the order, and no payment is requested.
    4. **Sales.** The sales dataset sums the revenue of those two orders by status (29.00 shipped, 6.00 cancelled) and the shipped revenue by day.
    5. **Node killed.** The ordering node owning the order's partition is killed (`SIGKILL`) right after a checkout, before the payment is requested, and a node of another id is started in its place. The order is paid and shipped with every effect once: one order with each event once, the stock reserved and committed once, one payment requested and succeeded once. The test logs how long the order's partition was unavailable. On this machine the replacement served after about 1.7 s and took the partition's commands at once (a node without the lease runs them itself), after about 2 s; the partition's lease, and with it the order process's subscriptions, followed after about 4.6 to 5.2 s (the lease's 5 s TTL), and the order was paid after about 5 to 5.4 s. The test's bound is 90 s, for slow CI runners.

    The ordering runs on two nodes sharing its database: a saga's commands go to the owner of their partition like any other (#4390), and the order process's subscriptions save their starting checkpoints as they start, so a node killed before its first save does not make its successor skip the partition's first orders (#4390).
- **Load.** `EshopLoad`, in the same source set, starts `EshopStack` and drives checkouts through the full chain, each with the 15-hop wait, and reports their throughput and latency. It is not part of any check; [e2e/README.md](e2e/README.md) has the baseline and how to run it.

```bash
./gradlew :eshop-catalog-domain:check :eshop-catalog-server:check   # one context
./gradlew :eshop-e2e:integrationTest                                # the services together
./gradlew :eshop-e2e:integrationTest --tests '*EshopFullChainTest'  # all five services
./gradlew :eshop-e2e:eshopLoad                                      # the load script
./gradlew :check :integrationTest                               # everything, the eShop included
```

Each service's output of a run of `:eshop-e2e` is kept in `examples/eshop/e2e/build/eshop-logs/`.
