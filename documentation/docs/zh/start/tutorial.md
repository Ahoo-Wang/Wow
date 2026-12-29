---
title: 端到端教程：跨两个限界上下文
description: 跟随 eShop 中一次购物篮结账跨越两个限界上下文生成订单，串联聚合、跨上下文 Saga、投影、快照查询与带多跳 WaitPlan 的自动生成 TypeScript 客户端。
---

# 端到端教程：跨两个限界上下文

[快速开始](./quickstart)构建了单个服务，而真实业务系统往往由多个限界上下文协同组成，每个上下文各自拥有独立数据，通过命令与事件协作。本教程沿着 Wow 仓库中 [eShop](https://github.com/Ahoo-Wang/Wow/tree/main/examples/eshop) 的一条完整业务链路展开：买家提交购物篮结账，Saga 在订单上下文中创建订单，读模型生成订单摘要，React 前端借助多跳等待实时跟踪全链路，无需轮询。

```mermaid
flowchart LR
    UI[React Web 界面<br/>自动生成 TS 客户端] -->|CheckoutBasket + WaitPlan| B[eshop-basket<br/>Basket 聚合]
    B -->|BasketCheckedOut| S[BasketCheckoutSaga]
    S -->|SubmitOrder<br/>幂等跨服务调用| O[eshop-ordering<br/>Order 聚合]
    O -->|OrderSubmitted| P[OrderSummaryProjection]
    O -->|OrderProcessSaga| I[eshop-inventory 与 eshop-payment]
    P --> Q[读模型与快照查询]
```

## 在单个 JVM 中运行全部五个服务 {#run-all-five-services-in-one-jvm}

克隆 Wow 仓库后（需 JDK 21+），一条命令即可用内存后端与进程内共享主题启动 eShop 的全部五个微服务：

```bash
./gradlew :eshop-e2e:eshopLocal
```

往库存入库 10 个杯子，给 Alice 的购物篮加入 2 个并结账，同时等待订单在 `eshop-ordering` 中提交完成：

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

注意上述几条请求背后零样板代码生效的三件事：

- **按归属自动路由：** 每位买家只有一个购物篮，聚合 ID 即用户 ID，因此购物篮路由无需传 `{id}`，自动定位到 `alice`。
- **跨服务因果等待：** `Wow-Wait` 从 `eshop-basket` 提交一路跟过 `BasketCheckoutSaga` 直到 `eshop-ordering` 提交，直接返回新生成的订单号（`SO-261031-1`）。
- **归属自动传递：** 订单自动继承结账命令的归属者 `alice`。（开发模式通过 `Wow-User` / `Wow-Owner` 请求头模拟身份；生产环境由 CoSec 或自定义 `CallerResolver` 鉴权，见[保护部署](../operate/security)。）

## 1. 购物篮做出决定 {#_1-the-basket-decides}

输入合法性直接写在命令数据类的 Jakarta 校验注解上，在聚合加载之前由准入层统一检查；违规请求直接返回 `400 wow.command.invalid`：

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

`Basket` 标注了 `@AggregateRoot(idSource = AggregateIdSource.OWNER)`，内核已自动把每位买家隔离在自己的购物篮内（[每个所有者一个聚合](../guide/ownership#one-aggregate-per-owner)）。聚合代码只专注业务不变式：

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

结账时拒绝空购物篮，否则把当前商品列表记入 `BasketCheckedOut` 事件：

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

两个方法都不直接操作数据库。内核会在下一个版本原子追加事件，或按声明的业务错误码拒绝命令（[编写聚合](../guide/aggregates)）。

## 2. Saga 跨越上下文进入订单服务 {#_2-a-saga-crosses-into-ordering}

购物篮上下文不直接创建订单，订单归 `eshop-ordering` 拥有。`BasketCheckoutSaga` 订阅 `BasketCheckedOut`，通过 `eshop-ordering-api` 发起 `SubmitOrder`：

<!-- sample: examples/eshop/basket/basket-domain/src/main/kotlin/me/ahoo/wow/example/eshop/basket/domain/basket/BasketCheckoutSaga.kt#call -->

```kotlin
@OnEvent
@Sends(calls = [SubmitOrder::class])
suspend fun onBasketCheckedOut(event: StateTypedEvent<BasketState, BasketCheckedOut>, context: SagaContext) {
    val checkedOut = event.event
    context.call(SubmitOrder(checkedOut.items.map { OrderItem(it.productId, it.unitPrice, it.quantity) }))
}
```

无需手写事务外箱或幂等去重表，这一跨服务调用在生产环境天然安全：

- **确定性幂等：** `context.call` 会基于购物篮提交确定性地派生请求 ID。即使节点宕机后 Saga 重试，`eshop-ordering` 也能识别重复请求并返回同一个订单，绝不会重复下单。
- **启动期契约校验：** `@Sends(calls = [SubmitOrder::class])` 会把跨服务依赖写入 Manifest；启动时若没有对端服务承接该命令，服务将直接拒绝启动（[Saga](../guide/sagas)）。

在 `eshop-ordering` 中，`Order` 校验订单商品总数后发出 `OrderSubmitted`：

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

随后 `OrderProcessSaga` 向 `eshop-inventory` 预留库存，`OrderPaymentSaga` 向 `eshop-payment` 发起支付（[完整订单流程](https://github.com/Ahoo-Wang/Wow/tree/main/examples/eshop#the-order-flow)）。

## 3. 读模型同步跟进，快照随时可查 {#_3-a-read-model-follows-and-snapshots-stay-queryable}

每个订单无需一行投影代码即可通过内置快照路由查询。当界面需要定制化的摘要表时，可以编写一个投影跟随订单日志，并以 `version` 守卫写入，防止重放时旧版本覆盖新状态：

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

若投影处理某个订单时持续失败，Wow 重试后仅**停放该单个订单**并记入失败台账，其他订单照常处理（[投影](../guide/projections)）。因为投影源自事件日志，摘要表随时可以清空并从头重建。

直接通过快照路由查询 Alice 已支付的订单：

```bash
curl -s -X POST localhost:8083/eshop-ordering/order/snapshot/query "${BUYER[@]}" \
  -H 'Content-Type: application/json' \
  -d '{"kind":"list","filter":{"op":"eq","field":"state.status","value":"PAID"}}'
```

请求体中无需手动传入 `buyerId`，Wow 会自动按 Alice 的归属范围过滤数据（[查询快照](../guide/queries)）。

## 4. Web 前端用 TypeScript 跟踪整条链路 {#_4-the-web-page-follows-the-chain-in-typescript}

eShop 前端直接使用从各服务 Manifest 生成的 TypeScript 客户端（[生成客户端](../typescript/generate)）。结账后无需反复轮询订单接口，只需传入强类型 `WaitPlan` 等待订单落库——或调用 `checkoutBasketOwnStream` 以 SSE 实时接收每一跳进度：

```ts
import { WaitPlan } from '@ahoo-wang/wow-client';
import { EshopBasketContract } from './generated/basket/index.js';
import { EshopOrderingContract } from './generated/ordering/index.js';

// `baskets` 为自动生成的 BasketCommandClient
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

若命令在准入阶段被拒绝（例如购物篮为空），调用会直接抛出强类型 `WowProblemError`。使用 `checkoutBasketOwnStream` 跟踪更长的跨服务链路时（eShop 界面全程跟踪 15 跳直到订单 `PAID`），每到达一跳都会实时推送结果；如果下游 Saga 提前结束流程（例如支付被拒），流会携带 `chainEnded` 清晰收尾，并列出不再执行的剩余步骤（[发送命令](../typescript/commands)）。包含取消控制与 `wow.command.unknown` 幂等重试的完整生产代码见 [`examples/eshop/web/src/shop/checkout.ts`](https://github.com/Ahoo-Wang/Wow/blob/main/examples/eshop/web/src/shop/checkout.ts)。

## 回顾刚刚发生的一切 {#what-you-just-saw}

跨越两个独立部署、各自拥有事件日志的服务，双方团队没有写一行 REST 控制器、事务外箱表、幂等去重表、手动归属过滤条件或手写 HTTP 客户端。下一步：深入阅读[开发指南](../guide/)、体验 [TypeScript 与视图引擎](../typescript/)，或在[运行 Wow](../operate/)中了解生产部署。
