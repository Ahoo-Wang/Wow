---
title: 发送命令
description: 通过生成的客户端发送命令，等待它跨 Saga 和上下文带来的结果，以流的形式跟随等待，并处理它最终的结果或 problem。
---

# 发送命令

告别前端轮询、手拼 URL 与重复提交：生成的命令客户端为聚合的每条命令提供强类型方法，自动附加 UUIDv7 `Wow-Request-Id` 保障幂等，一次调用即可跨快照与多上下文 Saga 等待结果（或通过 SSE 流实时展示每一跳进度），并将拒绝精准映射为 `CommandRejectedError` 或 `WowProblemError`（[命令失败时](#when-a-command-fails)）。本页示例基于 eShop 生成的客户端（[生成客户端](./generate)）。

<!-- typecheck-generated: examples/eshop/web/src/generated -->

## 只创建一次客户端 {#create-the-clients-once}

每个客户端都通过一个 Fetcher 发送：服务的基础 URL，以及为每个请求签名的拦截器（[认证](./authentication)）。每个服务创建一次 Fetcher，再基于它创建客户端：

```ts
import { Fetcher } from '@ahoo-wang/fetcher';
import type { WowClientOptions } from '@ahoo-wang/wow-client';
import {
  OrderCommandClient,
  OrderStateClient,
} from './generated/ordering/index.js';

const ordering: WowClientOptions = {
  fetcher: new Fetcher({ baseURL: 'https://ordering.example.com' }),
};

export const orders = new OrderCommandClient(ordering);
export const orderStates = new OrderStateClient(ordering);
```

每个路由都以它的上下文开头，例如 `/eshop-ordering/order/…`，所以放在一个按这个前缀路由的网关上的 Fetcher 能服务所有服务；`basePath` 在每个路由前加上网关自己的前缀。

生成的客户端按它所在上下文的 `manifest.ts` 里的路由发送，即生成器根据服务的 Manifest 写出的 `<Context>Manifest`，所以运行时从不去拉取 Manifest。自己构建的 `CommandClient`，`new CommandClient(options, { manifest })`，同样接收这样的 Manifest；不给时它为所有等待它的命令只拉取一次 `GET /wow/manifest`，以 30 秒为界（命令自身的等待边界更短时则受其约束），在拉取失败、超时或所有等待它的调用方全部放弃时重置共享读取，让后续调用重新拉取；而服务只有设置了 `wow.http.manifest.enabled: true`（默认关闭）才会应答这个请求，否则请把生成的 Manifest 交给客户端。每条命令的等待各自独立：它的 `signal` 结束它自己的等待，拉取仍为其他命令继续；拉取失败时，每条命令各自以自己的错误拒绝（同一个 problem，或一个指明这次拉取并保留其 cause 的 `Error`），携带该命令自己的请求 ID。客户端的名字是 `CommandClient`，与 Kotlin 一致：Wow 所说的命令网关，指的是服务端的准入。

## 发送命令 {#send-a-command}

<!-- typecheck-context
import { OrderCommandClient } from './generated/ordering/index.js';
declare const orders: OrderCommandClient;
-->

```ts
const result = await orders.submitOrder({
  items: [{ productId: 'p-1', quantity: 2, unitPrice: '19.90' }],
});
console.log(result.ref.id, result.version, result.status);
```

`SubmitOrder` 会创建它的聚合，所以它的方法不接收 ID：服务生成一个，`result.ref.id` 给出它。在选项中传入 `{ aggregateId }` 可以自己选定。作用于已有聚合的命令先接收它的 ID：`orders.payOrder(id, body)`。ID 取其所有者的聚合，例如购物者的购物车，还有一个不带 ID 的 `…Own` 方法，`baskets.checkoutBasketOwn(body)`，作用于调用方自己的聚合；按 ID 的方法给没有所有者的调用方用，例如代购物者操作的后台。`unitPrice` 在服务端是 `BigDecimal`，所以它的类型是 `string`，以精确数字写入命令体。

结果说明命令到达了哪里：

| 成员 | 包含 |
| --- | --- |
| `status` | `succeeded`；没有成功的调用改为 reject（[命令失败时](#when-a-command-fails)） |
| `ref` | 聚合：它的类型、租户和 ID |
| `version` | 提交之后聚合的版本 |
| `hop` | 这个结果所回答的等待的那一跳 |
| `results` | 命令处理函数放进结果里的内容 |
| `duplicate` | 请求 ID 已经提交过、这次回答的是第一次提交时为 `true` |
| `requestId`、`commandId`、`correlationId` | 请求、命令及其开始的链的 ID |

### 命令体指明了聚合 {#a-body-that-names-its-aggregate}

命令体指明了聚合的命令（命令类上的 `@AggregateId`，Manifest 中的 `idProperty`）没有 ID 参数，也没有 `aggregateId` 选项。它的方法把命令体发往不带 `{id}` 的路由，服务作用于命令体指明的聚合。这个属性由其他字段算出时，命令体可以省略它，由服务算出 ID，与任何[计算属性](#a-computed-property)一样。

手写的 `CommandClient` 请求同样按这条路由发送这类命令。eShop 没有这类命令，所以这里发送的是[在命令体中指明聚合](../guide/aggregates#name-the-aggregate-in-the-body)里的 `RestockProduct`：

<!-- typecheck-context
import type { CommandClient } from '@ahoo-wang/wow-client';
declare const commands: CommandClient;
-->

```ts
await commands.wait({
  command: 'eshop-inventory.stock.RestockProduct',
  body: { productId: 'p-1', quantity: 2 },
});
```

这类请求给出的 `aggregateId` 必须就是命令体指明的那个：命令体没有指明时，客户端把它写入命令体；命令体指明了另一个 ID 时，在发出任何请求之前抛出 `TypeError`。计算出的 ID 属于服务：为它给出的 `aggregateId` 会被忽略，因为服务从字段算出 ID，所以不要传 `aggregateId`。

### 计算属性 {#a-computed-property}

命令体的计算属性，即背后没有字段的 getter（`val searchCode: String get() = "$code|$brandName"`），属于服务：Wow 的 JSON 写出它，却不读入任何值，所以命令体在任何深度都可以省略它，给出的值也会被忽略。schema 仍把它列为必填，因为服务写出的每个值都含有它，所以生成的客户端以单独的输入类型接收这样的命令体：`CreateOrder` 旁有 `CreateOrderInput`，`ProductRef` 旁有 `ProductRefInput`，命令体中每个含有计算属性的类型都如此，无论它是嵌套的、在列表中、在映射中，还是在某个分支中。在输入类型中，计算属性是可选的，仍是 `readonly`：`createOrder({ product: { id, code, brandName } })` 能通过编译，从状态读到的、含有该属性的值原样交回也能通过。`CreateOrder` 和 `ProductRef` 是服务写出的类型，其中该属性必填。所以，为自己构造的命令体标注方法接收的类型（`CreateOrderInput`，即方法的参数类型），而不是不带后缀的名字。不含计算属性的命令体没有输入类型，方法按原类型接收它。若 Manifest 已把这个名字给了自己的某个类型，输入类型的名字会加上编号（`ProductRefInput2`）。

## 等待命令带来的结果 {#wait-for-what-the-command-leads-to}

不指定等待时，调用在快照包含这次提交后回答（聚合不保存快照时则是在提交后），时长在服务的默认超时之内。`wait` 说明要等到哪里，是与 Kotlin 一致的 `WaitPlan`：`WaitPlan.ACCEPTED`、`COMMITTED` 和 `SNAPSHOT`，或用 `WaitPlan.of(...hops)` 组成自己的计划，用 `.within(ms)` 给它超时：

<!-- typecheck-context
import { OrderCommandClient } from './generated/ordering/index.js';
declare const orders: OrderCommandClient;
-->

```ts
import { WaitPlan } from '@ahoo-wang/wow-client';

const accepted = await orders.cancelOrder(
  'order-1',
  { reason: 'changed my mind' },
  { wait: WaitPlan.ACCEPTED },
);
```

组成计划的跳：

| 跳 | 何时回答 |
| --- | --- |
| `Hop.accepted()` | 命令通过了准入；路由以 202 回答 |
| `Hop.committed()` | 它的事件已在日志中 |
| `Hop.snapshot()` | 快照包含这次提交，所以主库上的状态读取或列表查询能看到它（计数可能来自缓存：[写后即可查](../concepts/read-models#reading-your-own-writes)） |
| `Hop.queryable()` | 聚合的快照查询所读的存储包含这次提交，所以紧接着重新加载的列表能看到它，但查询走只读副本或命中计数缓存时除外（[写后即可查](../concepts/read-models#reading-your-own-writes)）；查询读另一存储上的副本时比 `snapshot` 晚 |
| `Hop.handled('Processor.function')` | 那个订阅处理了这次提交 |

计划可以跟随命令走得更远：经过 Saga 的 `handled` 那一跳，到达 Saga 发出的、位于它们各自上下文中的命令。每个上下文的契约包含它的各跳，即 `<Context>Contract.Wait`，以它的订阅名提供类型。为购物车结账，并一直等到它提交的订单在 ordering 上下文中提交：

<!-- typecheck-context
import { BasketCommandClient } from './generated/basket/index.js';
declare const baskets: BasketCommandClient;
-->

```ts
import { WaitPlan } from '@ahoo-wang/wow-client';
import { EshopBasketContract } from './generated/basket/index.js';
import { EshopOrderingContract } from './generated/ordering/index.js';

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
console.log(`order ${placed.ref.id} at version ${placed.version}`);
```

调用以最后一跳的结果回答：这里是订单的提交，所以 `placed.ref` 是订单。`timeout` 以毫秒计，覆盖计划自己的超时（除非 `.within` 另给，计划的超时是 10 秒）；每个计划都把它的超时作为 `Wow-Wait-Timeout` 声明，与 Kotlin 客户端一样；`send` 声明受理的超时，除非 `timeout` 另给，是 10 秒。`parseWaitPlan` 像服务那样读取一个 `Wow-Wait` 值，拒绝长于 4,096 个字符或多于 32 跳的值，`formatWaitPlan` 写出一个。用完时间的等待以 504 `wow.wait.timeout` reject；命令仍可能已经提交。服务怎样跟随一条链，见[等待结果](../concepts/waits)。

## 以流的形式跟随等待 {#follow-the-wait-as-a-stream}

每个命令方法都有一个 `…Stream` 孪生方法，随着等待推进，每一跳回答一个结果，用于展示一条长链进度的页面。生命周期方法（`deleteAggregate` 等）没有。

<!-- typecheck-context
import { WaitPlan } from '@ahoo-wang/wow-client';
import { BasketCommandClient, EshopBasketContract } from './generated/basket/index.js';
import { EshopOrderingContract } from './generated/ordering/index.js';
declare const baskets: BasketCommandClient;
-->

```ts
const stream = await baskets.checkoutBasketOwnStream(
  {},
  {
    wait: WaitPlan.of(
      EshopBasketContract.Wait.committed(),
      EshopBasketContract.Wait.handled('BasketCheckoutSaga.onBasketCheckedOut'),
      EshopOrderingContract.Wait.committed(),
    ),
  },
);
const reader = stream.getReader();
for (;;) {
  const { value, done } = await reader.read();
  if (done) break;
  console.log(value.hop.stage, value.status);
  if (value.status !== 'succeeded' || value.chainEnded) break;
}
```

在准入时被拒绝的命令，会在任何结果流出之前 reject 这次调用，抛出的是 `result.status` 为 `rejected` 的 `WowProblemError`：流式调用不会像 `wait` 那样把它转成 `CommandRejectedError`，所以要检查 `error.result?.status`。准入之后的拒绝是流的最后一个结果，带着它的 `status` 和 `error`。当某个 Saga 不再发出任何东西时，链会在计划结束之前结束：那个结果带有 `chainEnded`，`pending` 指明不会到来的那些跳。eShop 的结账页面就是这样把它十五跳的链一直跟随到支付的（`examples/eshop/web/src/shop/checkout.ts`）。流在服务最后一个结果之后、原因为 `complete` 的 `end` 事件上关闭，`end` 不是结果。客户端不认识的事件（较新的服务可能发送）被跳过；客户端不认识的阶段的结果仍是结果，它的 `hop.stage` 照服务所写。没有 `end` 就结束的流（无论结束得多干净）、`end` 给出别的原因的流、开始之后连接断开的流、结果不是 JSON 或不具备结果形状的流，读取都以 `wow.command.unknown` 的 `WowProblemError`（`retry` 为 `same-request`）reject，网络的错误是它的 `cause`：命令可能已经提交，所以用它发送时的请求 ID 再发一次，`requestIdOf(error)` 交回这个 ID。内容类型不是 `text/event-stream` 的 2xx 回答（网关整份发来的一个 JSON 文档）被整份读取，与 Kotlin 客户端一致：结果是流唯一的结果，其他内容让读取以 `wow.command.unknown` reject。所以流的内容类型必须到达客户端：被中间层改了标签的事件流会被当作一个文档读取，同样 reject。

## 命令失败时 {#when-a-command-fails}

没有成功的调用会 reject，按结果的状态区分，与 Kotlin 的 `CommandClient` 一致：

- 被拒绝的命令，无论是聚合拒绝的（领域的错误码），还是在准入时拒绝的（未知的命令、无效的命令、授权方禁止的调用方），以 `CommandRejectedError` reject：它的 `code`、它的 `error`（`ErrorInfo`）、它的 `violations`、它的 `result`（尚未决定聚合 ID 时 `ref.id` 为 `null`），以及服务回答了 problem 时的 `problem`。用同一个请求 ID 再次发送，仍会被拒绝。等待越过提交时，处理函数或派生的命令被拒绝，也以它 reject，而命令本身已经提交：[由 `result` 区分](../guide/calling-services#when-what-failed-came-after-the-command)。
- 其他情况以 `WowProblemError` reject：在准入之前被拒绝的请求（无法解析的请求体、边缘拒绝的调用方）、技术性故障（繁忙或正在关闭的节点、宕掉的存储、用完时间的等待）或失败的结果。它带着 RFC 9457 problem、它的 `status`、Wow `code`（4xx 上可能是网关自己的码，例如它不提供的路由的 404；这时没有 `serviceCode`）、`violations`、服务发送了结果时的 `result`，以及 `retry`。在命令选项中传入 `throwOnFailed: true` 时，不可重试的 `status: 'failed'` 结果（`retry: 'none'`）会改为以 `CommandFailedError`（含 `code`、`error`、`violations`、`result`、`problem` 与 `requestId`）reject。

领域的拒绝与生成的契约中的 `<Context>Contract.<Aggregate>.Errors` 比较，框架的拒绝与 `FrameworkErrorCodes` 比较：

<!-- typecheck-context
import { OrderCommandClient } from './generated/ordering/index.js';
declare const orders: OrderCommandClient;
-->

```ts
import {
  CommandRejectedError,
  FrameworkErrorCodes,
  WowProblemError,
} from '@ahoo-wang/wow-client';
import { EshopOrderingContract } from './generated/ordering/index.js';

try {
  await orders.payOrder('order-1', { amount: '39.80', paymentId: 'pay-1' });
} catch (error) {
  if (error instanceof CommandRejectedError) {
    switch (error.code) {
      case EshopOrderingContract.Order.Errors.WRONG_AMOUNT:
        console.warn(error.error.message);
        break;
      case FrameworkErrorCodes.COMMAND_INVALID:
        for (const violation of error.violations)
          console.warn(violation.path, violation.message);
        break;
      default:
        throw error;
    }
  } else if (!(error instanceof WowProblemError) || error.retry === 'none') {
    throw error;
  }
}
```

### 重试与幂等辅助函数 {#retries-and-idempotency-helpers}

每条命令都携带 UUIDv7 格式的 `Wow-Request-Id`（`newRequestId()`），复用原 ID 重试即可安全去重，绝不会二次执行。失败后可用以下四个辅助工具决定下一步动作：

| 工具 | 作用 |
| --- | --- |
| `error.retry`（`'none' \| 'same-request' \| 'new-request'`） | 指示是否适合重试，以及重试时是否必须保留原 `Wow-Request-Id`（`error.retryAfterMs` 给出 `Retry-After` 等待毫秒数） |
| `requestIdOf(error)` | 提取该次调用发出的 `Wow-Request-Id`，即使遇到连接重置、超时或主动 `AbortSignal` 中止也能读出 |
| `mayHaveCommitted(error)` | 当命令可能已在服务端提交时返回 `true`（如 `wow.command.unknown`（包括发送后由你自己中止的命令）、`wow.wait.timeout`、网关 5xx、无法读取或更新版本的嵌套 `result`，或提交后下游步骤失败） |
| `settlesCommand(error)` / `failedAfterCommand(error)` | 聚合处理函数已明确裁决该请求 ID 时 `settlesCommand` 为 `true`；命令本身已提交（或仍会执行）但后续环节失败时 `failedAfterCommand` 为 `true` |

<details>
<summary>等待超时边界、请求 ID 裁决规则与传输异常细节</summary>

命令的整个应答都有界：以它的计划声明的等待再加 5 秒为界，与 Kotlin 客户端一样。没有计划的命令（既无 `wait` 也无 `timeout`）不声明等待，等待服务的默认时长（`wow.wait.default-timeout`），客户端并不知道这个时长，所以以客户端选项的 `defaultWaitMs` 再加同样的 5 秒为界：没有给出时是一分钟，即服务默认等待的最大值，除非服务调大了 `wow.wait.max-timeout`。服务默认等待更久的部署，在构建客户端的选项里设置 `defaultWaitMs`（`new OrderCommandClient({ fetcher, defaultWaitMs: 120_000 })`），或者让每条命令声明它的等待。服务在等待结束时应答 `wow.wait.timeout`，所以到那时仍未应答的节点不会再应答：请求被中止、连接关闭，调用以 `wow.command.unknown` reject。响应头到来前的传输故障（例如连接重置）或更短的 Fetcher 超时，以及 `wait` 或 `send` 的应答在开始之后丢失或无法读取时也是如此；`requestIdOf` 仍交回该命令的请求 ID 以便安全重试，并且错误的 `cause` 链会剥离 Fetcher 的 exchange 与请求头。命令交给 Fetcher 之后再中止请求自己的 `signal`，包括正在读取 `stream` 时，也是如此：调用以 `wow.command.unknown` reject，中止的原因是它的 `cause`，因为停止等待并不会停下命令。在那之前，也就是客户端还在读取服务的 Manifest 时，什么都没有发送，中止改以 `AbortError` reject，原因是它的 `cause`。无论哪种情况，每次调用都以自己的错误 reject，并带着自己的请求 ID，多个调用共用一个 `signal` 时也一样。Fetcher 的请求拦截器在命令自身请求发送任何内容之前抛出的 `WowRequestError` 会原样到达调用方，而不是变成 `wow.command.unknown`，即使 `signal` 也已中止。

`WowProblemError` 的 `retry` 说明重试能做什么，由错误目录按它的代码声明：`none`，重试同样失败；`same-request`，以同一个请求 ID 再发；`new-request`，原样再发。客户端不认识的 `retry` 值（更新的服务写出的）按不存在读取：取错误目录为该代码声明的值，与 Kotlin 客户端一样。`retryAfterMs` 说明要先等多久（`Retry-After`，秒数或 HTTP 日期；其他写法按不存在读取，于是采用错误目录的等待）。每条命令都带着一个请求 ID（`Wow-Request-Id`）：选项中给出的（须为两端不含空格的非空可打印 ASCII `0x20..0x7E`，其余值会在发送任何内容之前以 `WowRequestError` 拒绝），或者客户端生成的 UUIDv7（`newRequestId`，按生成时的毫秒排序，与 Kotlin 客户端一致），两种错误的 `requestId` 都会把它交回来。用同一个 ID 重试，会被当作第一次提交的重复请求来回答，绝不会执行两次，所以用它重试 `wow.command.unknown` 和 `wow.wait.timeout`。`mayHaveCommitted(error)` 对任何答复说明命令是否可能已经执行：这两个、网关的 5xx、无法读取或更新版本的 JSON 对象 `result`（`wow.command.request-voided` 单独结案时除外），以及命令之后的一步失败。你自己中止一条已发送的命令，属于其中第一种，即 `wow.command.unknown`，所以那个 ID（`requestIdOf(error)`）也要保留。在发送之前就拦下命令的错误不是答复，对它为 `false`：那时中止得到的 `AbortError`，或者 `WowRequestError`。你中止的服务路由无论何时都以 `AbortError` reject，但只要已经发送，路由就可能已经执行。这样的命令要保留它的 ID，直到重试的失败让 `settlesCommand(error)` 为 `true`，也就是答复来自命令处理之处：`result` 停在 `committed`（403 也算），或者是 `wow.command.request-voided`。准入时的拒绝（`result` 停在 `accepted`）、登录过期与网关的 400，对前一次尝试什么也没说——校验拒绝之前会先查请求 ID 并把已提交的作为重复答复（转给对端的命令与分片作业除外），但前一次尝试可能还在执行，而更早的准入拒绝并不查 ID；要求用同一个请求 ID 再发的答复（例如节点忙）也一样：结果仍然未知，换一个新的 ID 可能让命令执行两次。`failedAfterCommand(error)` 为 `true` 时，[失败的是命令之后的一步](../guide/calling-services#when-what-failed-came-after-the-command)，或者命令被挡住了，它已经执行，或以后还会执行。三个函数也都接受 `stream` 发出的结果，它的最后一个结果也是答复。请求 ID 标识的是这次请求：修改后的命令请使用新的 ID 发送，因为服务只按命令类型识别复用的 ID、不比较命令体（同一命令类型沿用同一 ID 重试时，无论命令体是什么，都以第一次的结果回答）。

</details>

如果重试可能跨越页面刷新等场景，请从一开始就显式传入 `requestId`：

<!-- typecheck-context
import { OrderCommandClient } from './generated/ordering/index.js';
declare const orders: OrderCommandClient;
-->

```ts
import { newRequestId } from '@ahoo-wang/wow-client';

const requestId = newRequestId();
await orders.shipOrder('order-1', {}, { requestId, expectedVersion: 4 });
```

`expectedVersion` 发送 `If-Match`：作用于处于其他版本的聚合的命令，会以 `wow.aggregate.version-mismatch` 被拒绝。每个框架错误码及其状态见[错误码](../reference/error-codes)。

## 生命周期命令、作用域和空间 {#lifecycle-commands-scope-and-space}

聚合的客户端还发送它的 Manifest 列出的生命周期命令：`deleteAggregate`、`restoreAggregate`、`transferOwner` 和 `transferSpace`。

其他人能否读取或修改一个聚合，取决于它的状态声明的访问属性（`@Access`）和服务的访问策略（[归属与访问](../guide/ownership#write-an-access-policy)）：授予访问是聚合自己的命令（如 `shareDocument`），不是生命周期命令。记录以 `access` 携带这些属性，类型是生成的 `<Aggregate>Access`（[查询快照](./queries#query-snapshots)）。

> [!NOTE] 从 10.0.0 预发布版升级（`applyTags` → `access`）
> 预发布版客户端曾提供 `applyTags` 与 `tags`。升级到 10.0.0 时：（1）用当前版本的 `wow-generator` 重新生成客户端；（2）将 `applyTags` 改为调用聚合自身更新 `@Access` 属性的命令；（3）将读取 `tags` 改为读取 `access.<name>`（整型属性为精确数字 `string`）；（4）将按 `tags` 过滤改为按 `access.<name>` 过滤（事件流上还可按 `access.owner` 与 `access.space` 过滤）。

每个方法的最后一个参数都是请求选项：`space` 选择调用方的一个空间（默认 `Wow-Space`，或客户端配置的 `spaceHeader`，例如 `'CoSec-Space-Id'`），`targetScope`（`{ tenantId?, ownerId?, spaceId? }`）通过 `Wow-Scope` 在另一个租户、所有者或空间中行事（详见[空间与作用域](./authentication#spaces-and-scopes)），`headers` 附加自定义请求头（客户端自身管理的 `Wow-Request-Id`、`Wow-Wait`、`Wow-Wait-Timeout`、`Wow-Scope`、`Wow-Space`、`spaceHeader`、`If-Match`、`If-None-Match`、`Last-Event-ID` 不分大小写均在发出前直接拒绝，请改传对应选项字段以确保 `requestIdOf` 与实际发出的请求 ID 一致），`signal` 用于取消请求。请求代表哪个调用方、允许执行什么操作，均由服务根据凭据裁决（[身份](../concepts/identity)）。
