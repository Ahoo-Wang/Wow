---
title: 'Tutorial: Two Contexts End to End'
description: Follow a basket checkout into an order across two bounded contexts of the eShop — through an aggregate, a cross-context saga, a projection, a snapshot query, and a generated TypeScript client with multi-hop WaitPlan.
---

# Tutorial: Two Contexts End to End

The [Quickstart](./quickstart) builds one service. Real systems span multiple bounded contexts that own their own data and collaborate through commands and events. This tutorial walks through one vertical slice of the [eShop](https://github.com/Ahoo-Wang/Wow/tree/main/examples/eshop) in the Wow repository: a buyer checks out a basket, a saga submits an order in the ordering context, a read model summarizes it, and the React web UI follows the entire cross-service chain without polling.

```mermaid
flowchart LR
    UI[React Web UI<br/>Generated TS Client] -->|CheckoutBasket + WaitPlan| B[eshop-basket<br/>Basket Aggregate]
    B -->|BasketCheckedOut| S[BasketCheckoutSaga]
    S -->|SubmitOrder<br/>idempotent call| O[eshop-ordering<br/>Order Aggregate]
    O -->|OrderSubmitted| P[OrderSummaryProjection]
    O -->|OrderProcessSaga| I[eshop-inventory & eshop-payment]
    P --> Q[Read Model & Snapshot Query]
```

## Run all five services in one JVM

From a clone of the Wow repository (JDK 21+), start the eShop's five services in memory with shared in-process topics:

```bash
./gradlew :eshop-e2e:eshopLocal
```

Receive ten mugs into stock, add two to Alice's basket, and check out while waiting until the order is committed in `eshop-ordering`:

```bash
BUYER=(-H 'Wow-User: alice' -H 'Wow-Owner: alice')
curl -s -X POST localhost:8084/eshop-inventory/stock/mug/receive-stock \
  -H 'Content-Type: application/json' -d '{"quantity":10}'
curl -s -X POST localhost:8082/eshop-basket/basket/add-basket-item "${BUYER[@]}" \
  -H 'Content-Type: application/json' -d '{"productId":"mug","unitPrice":8.50,"quantity":2}'
ORDER=$(curl -s -X POST localhost:8082/eshop-basket/basket/checkout-basket "${BUYER[@]}" \
  -H 'Content-Type: application/json' -d '{}' \
  -H 'Wow-Wait: committed > handled(eshop-basket/BasketCheckoutSaga.onBasketCheckedOut) > committed(eshop-ordering)' |
  jq -r .ref.id)
echo "$ORDER" # SO-261031-1
curl -s "localhost:8083/eshop-ordering/order/$ORDER/state" "${BUYER[@]}"
```

Notice three things that worked with zero boilerplate:

- **Owner-keyed routing:** A buyer owns exactly one basket whose aggregate ID is the buyer's user ID, so the basket routes omit `{id}` and automatically target `alice`.
- **Cross-service causal wait:** `Wow-Wait` follows the commit from `eshop-basket` through `BasketCheckoutSaga` into `eshop-ordering` and returns the newly generated order ID (`SO-261031-1`).
- **Automatic ownership propagation:** The order inherits `alice` as its owner from the checkout command. (In `dev` mode callers come from `Wow-User` / `Wow-Owner` headers; production services authenticate callers via CoSec or a custom `CallerResolver`, see [Secure a Deployment](../operate/security).)

## 1. The basket decides

Input constraints live on the command data class and are checked at admission before the aggregate ever loads; invalid input returns `400 wow.command.invalid`:

<!-- sample: examples/eshop/basket/basket-api/src/main/kotlin/me/ahoo/wow/example/eshop/basket/api/basket/BasketCommands.kt#add-item -->

```kotlin
/**
 * Adds [quantity] of [productId] at [unitPrice] to the basket, creating the basket on its first item. Adding a product
 * already in the basket adds to its quantity, at the new price. The constraints are the command's shape: the gateway
 * checks them before the basket decides, and answers a violation `wow.command.invalid` (400).
 */
@AllowCreate
@Summary("Add an item to the basket")
data class AddBasketItem(
    val productId: String,
    @field:Positive val unitPrice: BigDecimal,
    @field:Positive val quantity: Int,
)
```

`Basket` is annotated with `@AggregateRoot(idSource = AggregateIdSource.OWNER)`, so the kernel already restricts every buyer to their own basket ([One aggregate per owner](../guide/ownership#one-aggregate-per-owner)). The aggregate focuses purely on domain invariants:

<!-- sample: examples/eshop/basket/basket-domain/src/main/kotlin/me/ahoo/wow/example/eshop/basket/domain/basket/Basket.kt#add-item -->

```kotlin
fun onCommand(command: AddBasketItem): BasketItemAdded {
    if (state.items.sumOf { it.quantity.toLong() } + command.quantity > Int.MAX_VALUE) {
        reject(
            Rejections.QUANTITY_OVERFLOW,
            "Adding ${command.quantity} of ${command.productId} exceeds the maximum basket quantity.",
        )
    }
    return BasketItemAdded(command.productId, command.unitPrice, command.quantity)
}
```

Checking out refuses an empty basket and records the items in `BasketCheckedOut`:

<!-- sample: examples/eshop/basket/basket-domain/src/main/kotlin/me/ahoo/wow/example/eshop/basket/domain/basket/Basket.kt#checkout -->

```kotlin
@Suppress("UnusedParameter") // The command has no body: its type is what the function handles.
fun onCommand(command: CheckoutBasket): BasketCheckedOut {
    if (state.items.isEmpty()) {
        reject(Rejections.EMPTY, "The basket is empty.")
    }
    return BasketCheckedOut(state.items)
}
```

Neither method touches a database. The kernel appends the returned event atomically at the next version or responds with the declared rejection code ([Aggregates](../guide/aggregates)).

## 2. A saga crosses into ordering

The basket context never creates orders directly — `eshop-ordering` owns orders. `BasketCheckoutSaga` subscribes to `BasketCheckedOut` and derives `SubmitOrder` using `eshop-ordering-api`:

<!-- sample: examples/eshop/basket/basket-domain/src/main/kotlin/me/ahoo/wow/example/eshop/basket/domain/basket/BasketCheckoutSaga.kt#call -->

```kotlin
@OnEvent
@Sends(calls = [SubmitOrder::class])
suspend fun onBasketCheckedOut(event: StateTypedEvent<BasketState, BasketCheckedOut>, context: SagaContext) {
    val checkedOut = event.event
    context.call(SubmitOrder(checkedOut.items.map { OrderItem(it.productId, it.unitPrice, it.quantity) }))
}
```

Why this is safe in production without hand-written outbox or deduplication tables:

- **Deterministic idempotency:** `context.call` derives a deterministic request ID from the basket commit. If the saga retries after a crash, `eshop-ordering` recognizes the duplicate request ID and returns the exact same order instead of creating a second one.
- **Startup contract verification:** `@Sends(calls = [SubmitOrder::class])` declares the cross-context dependency in the Manifest; the service refuses to start if no peer handles it ([Sagas](../guide/sagas)).

In `eshop-ordering`, `Order` validates cross-line total quantity and emits `OrderSubmitted`:

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/Order.kt#submit -->

```kotlin
fun onCommand(command: SubmitOrder): OrderSubmitted {
    var totalUnits = 0L
    for (item in command.items) {
        totalUnits += item.quantity
        if (totalUnits > Int.MAX_VALUE) {
            reject(
                Rejections.QUANTITY_OVERFLOW,
                "The order's total quantity exceeds the maximum supported count.",
            )
        }
    }
    return OrderSubmitted(command.items)
}
```

From there, `OrderProcessSaga` reserves stock in `eshop-inventory` and `OrderPaymentSaga` requests payment in `eshop-payment` ([Full order flow](https://github.com/Ahoo-Wang/Wow/tree/main/examples/eshop#the-order-flow)).

## 3. A read model follows — and snapshots stay queryable

Every order is already queryable via its built-in snapshot route with zero projection code. When a screen needs a custom summary table, add a projection that follows the ordering log and guards writes with `version` so replays never move state backward:

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderSummaryProjection.kt#project -->

```kotlin
@Blocking
@OnEvent
fun onEvent(event: StateEvent<OrderState>) {
    val state = event.state
    summaries.save(
        OrderSummary(
            tenantId = event.ref.tenantId,
            orderId = event.ref.id,
            buyerId = event.scope.ownerId,
            status = state.status,
            totalAmount = state.totalAmount,
            units = state.quantities().values.sum(),
            updatedAt = event.commitTime,
        ),
        version = event.version,
    )
}
```

If a projection keeps failing on one order, Wow retries and then **parks only that single order** in the failure ledger — other orders keep flowing uninterrupted ([Projections](../guide/projections)). Because projections read from the log, you can drop and rebuild the summary table at any time.

To query Alice's paid orders directly from snapshots:

```bash
curl -s -X POST localhost:8083/eshop-ordering/order/snapshot/query "${BUYER[@]}" \
  -H 'Content-Type: application/json' \
  -d '{"kind":"list","filter":{"op":"eq","field":"state.status","value":"PAID"}}'
```

The query never passes `buyerId`: Wow enforces Alice's owner scope automatically ([Query Snapshots](../guide/queries)).

## 4. The web page follows the chain in TypeScript

The eShop web UI uses TypeScript clients generated directly from each service's Manifest ([Generate a Client](../typescript/generate)). Instead of polling an order endpoint after checkout, the browser passes a typed `WaitPlan` to await the order commit — or streams every hop as server-sent events with `checkoutBasketOwnStream`:

```ts
import { WaitPlan } from '@ahoo-wang/wow-client';
import { EshopBasketContract } from './generated/basket/index.js';
import { EshopOrderingContract } from './generated/ordering/index.js';

// `baskets` is a generated BasketCommandClient
const placed = await baskets.checkoutBasketOwn(
  {},
  {
    wait: WaitPlan.of(
      EshopBasketContract.Wait.committed(),
      EshopBasketContract.Wait.handled('BasketCheckoutSaga.onBasketCheckedOut'),
      EshopOrderingContract.Wait.committed(),
    ),
    timeout: 10_000,
  },
);
console.log(`Order ${placed.ref.id} committed at version ${placed.version}`);
```

If admission rejects the command (such as an empty basket), the call rejects with a typed `WowProblemError`. When using `checkoutBasketOwnStream` across a longer multi-service chain (the eShop UI tracks 15 hops all the way to `PAID`), each hop arrives in real time; if a downstream saga ends the workflow early (for example, a declined payment), the stream finishes cleanly with `chainEnded` and lists the remaining hops that will not run ([Send Commands](../typescript/commands)). See the full React checkout stream with abort and `wow.command.unknown` retry handling in [`examples/eshop/web/src/shop/checkout.ts`](https://github.com/Ahoo-Wang/Wow/blob/main/examples/eshop/web/src/shop/checkout.ts).

## What you just saw

Across two independent services with separate event logs, neither team wrote a REST controller, an outbox table, an idempotency table, a manual owner filter, or a handwritten HTTP client. Next: explore the [Developer Guide](../guide/), try [TypeScript & View Engine](../typescript/), or prepare for production in [Running Wow](../operate/).
