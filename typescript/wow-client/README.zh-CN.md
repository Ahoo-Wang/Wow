# `@ahoo-wang/wow-client`

[![npm version](https://img.shields.io/npm/v/@ahoo-wang/wow-client.svg)](https://www.npmjs.com/package/@ahoo-wang/wow-client)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](https://github.com/Ahoo-Wang/Wow/blob/main/LICENSE)
[![文档](https://img.shields.io/badge/docs-wow.ahoo.me-4f46e5.svg)](https://wow.ahoo.me/zh/typescript/)

**告别手写 REST 封装、异步轮询、重复提交与 IEEE-754 精度丢失。** `@ahoo-wang/wow-client` 是 Wow v10 Manifest 驱动技术栈的 TypeScript 运行时——基于 Fetcher 提供带跨上下文 `WaitPlan`（及逐跳 SSE 进度流）的命令发送、UUIDv7 `Wow-Request-Id` 幂等保障、状态读取、强类型快照/事件/数据集查询、精确 `int64`/`decimal` 序列化以及 RFC 9457 错误体。无 HTTP 依赖的查询 DSL（`filter`、`aggregation`、排序、投影、分页）位于独立入口 `@ahoo-wang/wow-client/dsl`。

Node `>=22.12.0` 或现代浏览器。只发布 ES 模块（Node.js `>=22.12.0` 上的
CommonJS 代码仍可通过 Node 的 `require(esm)` 执行 `require('@ahoo-wang/wow-client')`）。
TypeScript 6 或更高版本：CI 测试 6.0 到最新的 7.x。随 Wow 发布，与 Wow 同一个
tag、同一个版本号。

## 安装

```bash
pnpm add @ahoo-wang/fetcher @ahoo-wang/fetcher-eventstream @ahoo-wang/wow-client
```

次版本可能改变什么，见[兼容性与版本](https://wow.ahoo.me/zh/typescript/compatibility#versions)。用 `save-prefix=~` 或 `--save-exact` 让 Wow 包停在同一个次版本上，见[版本范围](https://wow.ahoo.me/zh/typescript/compatibility#version-ranges)。

Peer 依赖：`@ahoo-wang/fetcher` 和 `@ahoo-wang/fetcher-eventstream`。

多数应用用 `wow-generator` 按服务的 Manifest 生成的客户端，它们建在下面这些类之上；
每个类也能手工调用任意路由。

## 查询

聚合的快照在 `/{context}/{aggregate}/snapshot/query` 上查询，请求体用 `kind` 说明
操作，由客户端填写。

```ts
import { Fetcher } from '@ahoo-wang/fetcher';
import { SnapshotQueryClient } from '@ahoo-wang/wow-client';
import { filter, listQuery } from '@ahoo-wang/wow-client/dsl';

interface CartState {
  status: 'ACTIVE' | 'CHECKED_OUT';
}

const fetcher = new Fetcher({ baseURL: 'https://api.example.com' });
const carts = new SnapshotQueryClient<CartState>(
  { context: 'shop', name: 'cart' },
  { fetcher },
);

const active = await carts.list(
  listQuery({ filter: filter.eq('state.status', 'ACTIVE'), limit: 50 }),
);
```

`single`、`list`、`paged`、`cursor`、`count`、`aggregate` 各对应一种操作；
`stream` 以服务端推送事件读列表，服务中断的流从中断处续读。`describe(version?)`
读查询模型的能力描述（同一路由的 `GET`）：每个字段可用的运算符、排序与聚合，以及
各项上限；传入已持有的版本，304 时返回 `{ notModified: true, version }`。
`EventQueryClient` 以同样方式查询聚合的事件流，`QueryModelClient` 查询任意查询路由，
`DatasetClient` 列出服务的数据集（`GET /wow/dataset`）。

每个方法最后一个参数是 `RequestOptions`：要在其中操作的 `scope` 和 `space`、附加的
`headers`（不能是客户端由请求自身字段写出的请求头，例如 `Wow-Request-Id`：请设置对应字段），
以及取消请求的 `signal`。

相对时间由服务端解析，从不用浏览器的时钟：

```ts
import { filter } from '@ahoo-wang/wow-client/dsl';

const overdue = filter.beforeNow('state.timeoutAt');
const lastHalfHour = filter.afterNow('state.createTime', '-PT30M');
```

## 发送命令

<!-- typecheck-context
import { Fetcher } from '@ahoo-wang/fetcher';
declare const fetcher: Fetcher;
-->

```ts
import { CommandClient, WaitPlan } from '@ahoo-wang/wow-client';

const commands = new CommandClient({ fetcher });
const result = await commands.wait({
  command: 'shop.cart.AddCartItem',
  body: { productId: 'p-1', quantity: 1 },
  aggregateId: 'cart-42',
  wait: WaitPlan.SNAPSHOT,
  timeout: 10_000,
});
```

`command` 是完整类型名 `context.aggregate.Command`。命令按服务 Manifest 列出的路由发送：
交给客户端的 Manifest（`new CommandClient(options, { manifest })`，完整的 Manifest，或生成的客户端的
`manifest.ts`，只有路由），否则取服务的 Manifest（`GET /wow/manifest`，所有等待它的命令只取一次；单条命令的 `signal` 结束它自己的等待，拉取失败则让每条等待的命令各自以携带自身请求 id 的错误 reject）。可以创建聚合的命令不带 `aggregateId`，走不带 id 的路由。
与 Kotlin 的 `CommandClient` 一样，`send` 在命令被接受后应答，`wait` 以等待计划最后
一跳的结果应答（没有计划时用服务端的默认计划），`stream` 每到一跳应答一个
`CommandResult`。`wait` 是与 Kotlin 一致的 `WaitPlan`：`WaitPlan.ACCEPTED`、`COMMITTED`、
`SNAPSHOT`，或由与 Kotlin 一样构建的 `Hop`（`Hop.accepted()`、`committed`、`snapshot`、`queryable`，或某个订阅的 `handled`，
也可以跨过 Saga 派生的命令）组成的 `WaitPlan.of(...hops)`，`.within(ms)` 给它超时；
`timeout` 以毫秒计并覆盖计划的超时；每个计划都声明它的超时（`Wow-Wait-Timeout`），与 Kotlin 客户端一样。`parseWaitPlan` 和 `formatWaitPlan` 读写 `Wow-Wait` 头。
`targetScope`（`{ tenantId?, ownerId?, spaceId? }`）在另一个租户、所有者或空间中操作。
每条命令都带请求 id（`Wow-Request-Id`），传入的或生成的：用同一个 id 重试，应答的是
第一次提交的重复结果；`requestIdOf(error)` 取回失败请求所用的 id。系统命令（例如聚合列出的生命周期命令
`LifecycleCommands.DELETE_AGGREGATE` 等）还要指明聚合的 `type: { context, name }`，
生命周期命令还要指明 `aggregateId`。

`StateClient` 按版本或时间读取聚合的状态及其轨迹；聚合不存在时（404
`wow.aggregate.not-found`）`get` 和 `read` 拒绝，`find(id, options?)` 则返回
`undefined`，其他 404 仍然拒绝；`fetchManifest` 读取服务的
Manifest（`GET /wow/manifest`）。

## 错误

`send` 和 `wait` 只以成功的结果 resolve，其余按结果的状态区分，与 Kotlin 的
`CommandClient` 一致：被拒绝的命令（聚合拒绝或在准入时拒绝）以 `CommandRejectedError`
reject（它的 `code`、`error`、`violations`、`result`，服务回答了问题时还有 `problem`）；其他情况以
`WowProblemError` reject：原样的 RFC 9457 `problem`、`status`、Wow 的 `code`、
`violations`，服务发送了结果时还有 `result`。`stream` 发出准入之后的每个结果，不论
状态；在准入时被拒绝的命令，让 `stream` 调用本身以 `result.status` 为 `rejected` 的
`WowProblemError` reject。中途失败的流以同一个错误结束，`for await` 会抛出它。内容类型
不是 `text/event-stream` 的 2xx 回答（网关整份发来的一个 JSON 文档）被整份读取，与 Kotlin
客户端一致：它的结果是流唯一的结果；其中的其他内容以 `wow.command.unknown` 结束。所以流的
内容类型必须到达客户端：被中间层改了标签的事件流会被当作一个文档读取，同样以它结束。流式
列表查询收到内容类型不是 `text/event-stream` 的 2xx 回答时，不会重试也不会被读成空列表：
客户端丢弃其正文并立即以不可重试的 `wow.query.failed`（502）`WowProblemError` 失败，与
Kotlin 客户端一致。

两种错误说的都可能是命令之后的一步：处理这次提交的函数，或者 Saga 派生的命令。
这时命令本身已经提交：结果的 `hop.stage` 是 `handled`，或者它的 `commandId` 不是
`correlationId`。`wow.subscription.parked` 无论在哪一跳，都不表示命令被拒绝。
不要把这样的命令作为新的请求再发一次；用它发送时的请求 ID 再发，会作为重复被答复。

```ts
import { FrameworkErrorCodes, WowProblemError } from '@ahoo-wang/wow-client';

declare const error: unknown;
if (
  error instanceof WowProblemError &&
  error.code === FrameworkErrorCodes.AGGREGATE_NOT_FOUND
) {
  // …
}
```

被拒绝的查询在每条 violation 里说明违反的规则：`code` 是 `QueryErrorCodes`（来自
`/dsl`）之一，`path` 是 JSON 路径或字段，还有 `message`。代码只增不减，没处理的代码
回退到问题的 `detail`。错误的 `retry` 说明请求能否重试、何时重试、是否沿用同一个
请求 id。

## 不带 HTTP 构建查询：`@ahoo-wang/wow-client/dsl`

`filter`、`aggregation`、排序、投影、分页、游标查询、查询工厂、能力描述的类型和
`QueryErrorCodes`，不含客户端：没有 Fetcher，也没有 `fetcher-eventstream` 安装的流
补丁。只构建查询的包用它。`aggregation.query()` 按 Wow 收到聚合时执行的规则校验整个
聚合，错误的查询在构建处就失败。

## 对着服务测试：`@ahoo-wang/wow-client/testing`

Wow 服务的开发模式从请求头读取调用者（`DevelopmentCallerHeaders`）；
`developmentCaller` 在一个 fetcher 的每个请求上发送它们。`commandResultOf`、
`problemOf`、`problemResponse` 和 `snapshotOf` 为假服务构造服务的应答。这个入口不加载
任何测试运行器。

```ts
import { Fetcher } from '@ahoo-wang/fetcher';
import {
  commandResultOf,
  developmentCaller,
  problemOf,
  problemResponse,
} from '@ahoo-wang/wow-client/testing';

const fetcher = new Fetcher({ baseURL: 'http://localhost:8080' });
fetcher.interceptors.request.use(
  developmentCaller({ user: 'alice', owner: 'alice', tenant: 'acme' }),
);

const mug = {
  type: { context: 'eshop-catalog', name: 'product' },
  tenantId: 'acme',
  id: 'mug',
};
const refused = problemResponse(
  problemOf(409, 'wow.command.refused', {
    result: commandResultOf(mug, { status: 'rejected' }),
  }),
);
```

## 文档

- [TypeScript 概览](https://wow.ahoo.me/zh/typescript/)
- [从 Manifest 生成强类型客户端](https://wow.ahoo.me/zh/typescript/generate)
- [发送命令与 WaitPlan](https://wow.ahoo.me/zh/typescript/commands)
- [读取与查询快照、事件和数据集](https://wow.ahoo.me/zh/typescript/queries)
- [AI 工具（`@ahoo-wang/wow-ai-tools`）](https://wow.ahoo.me/zh/typescript/ai-tools)
- [wow-client API 参考](https://wow.ahoo.me/zh/reference/typescript/wow-client/)
- [交互式查询示例（Storybook）](https://wow.ahoo.me/storybook/)

[English](./README.md) · [许可证](https://github.com/Ahoo-Wang/Wow/blob/main/LICENSE)
