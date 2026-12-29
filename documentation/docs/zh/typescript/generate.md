---
title: 生成客户端
description: 用 wow-generator 从 Manifest 生成 Wow 服务的类型化客户端，在 CI 中让它们与服务保持同步，并了解每个生成的文件包含什么。
---

# 生成客户端

告别手写 REST 封装、重复维护 DTO 与运行时接口漂移：`wow-generator` 直接读取服务的 Manifest，为每个聚合生成完整的强类型客户端——每条命令一个方法，外加快照与事件查询、状态读取、精确数字序列化、领域错误码和跨上下文等待链。后端修改 Kotlin 命令或字段时，TypeScript 会在编译期精准标出每一处受影响的调用，绝不把契约偏差带到线上。

## Manifest 从哪里来 {#where-the-manifest-comes-from}

服务在 `GET /wow/manifest` 上提供它的 Manifest（在公开端口上，只有设置 `wow.http.manifest.enabled: true` 时才提供），它的构建也把同一份文档提交为 `manifest/baseline.json`，由 `check` 保证它与服务提供的一致（[Manifest 与兼容](../guide/manifest)）。从基线生成：不需要运行中的服务，它是经过评审的版本，它的改变就是客户端的改变。

```bash
pnpm add @ahoo-wang/fetcher @ahoo-wang/fetcher-eventstream @ahoo-wang/wow-client
pnpm add -D @ahoo-wang/wow-generator typescript
pnpm exec wow-generator generate \
  --input ../ordering-server/manifest/baseline.json \
  --output src/generated/ordering \
  --strict
```

`--input` 也接受 http(s) URL，并用 `-H 'Name: value'` 带上需要的请求头。`--strict` 让记录了警告的运行失败。一次运行读取一份 Manifest；面向多个服务的前端，为每个服务运行一次生成器，各自输出到一个目录。eShop 的 Web 界面为它的五个服务这样做：

<!-- sample: examples/eshop/web/scripts/generate.mjs -->

```js
// Generates the clients of the eShop's five services from their Manifest
// baselines (`examples/eshop/<context>/<context>-server/manifest/baseline.json`,
// which each server's `check` holds to what it serves) into
// src/generated/<context>/, one wow-generator run per service:
//
//   pnpm --filter @ahoo-wang/wow-generator... build
//   pnpm --filter wow-eshop-web generate
//
// The output is committed byte for byte. With `--check` (`node
// scripts/generate.mjs --check`), wow-generator writes nothing and fails,
// listing the files, when src/generated/<context>/ differs from what it would
// write; src/generated.test.ts runs it for each service.

import { execFileSync } from 'node:child_process';
import { rmSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

export const CONTEXTS = ['catalog', 'basket', 'ordering', 'inventory', 'payment'];

const WEB = fileURLToPath(new URL('..', import.meta.url));
export const ESHOP = join(WEB, '..');
export const CLI = join(WEB, '../../../typescript/wow-generator/dist/cli.js');

/** The Manifest baseline of the service of `context`. */
export function baselineOf(context) {
  return join(ESHOP, context, `${context}-server`, 'manifest', 'baseline.json');
}

/** Writes the clients of `context` into `output`, or with `--check` compares them. */
export function generate(context, output, ...options) {
  execFileSync(
    process.execPath,
    [CLI, 'generate', '-i', baselineOf(context), '-o', output, '--strict', '--quiet', ...options],
    { stdio: 'inherit' },
  );
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const check = process.argv.includes('--check');
  for (const context of CONTEXTS) {
    const output = join(WEB, 'src', 'generated', context);
    if (check) {
      generate(context, output, '--check');
    } else {
      rmSync(output, { recursive: true, force: true });
      generate(context, output);
    }
  }
}
```

所有选项和退出码见 [CLI 参考](../reference/typescript/wow-generator/cli)。

## 它写出什么 {#what-it-writes}

每个限界上下文一个以它命名的目录：

| 文件 | 包含 |
| --- | --- |
| `contract.ts` | `<Context>Contract`：上下文的名字、上下文级的错误码和它的各个聚合（各带自己的错误码）；`<Context>ErrorCode` 联合类型，以及在其中等待的各跳 |
| `manifest.ts` | `<Context>Manifest`：上下文列出的每条命令的路由（按名字与曾用名，包括系统命令与作业的命令，内部命令除外）与它的服务路由，以及命令体指明了聚合的命令里承载 ID 的属性（`idProperty`），与 Manifest 列出的一致，不含 schema。命令客户端按它发送，因此不必获取 Manifest |
| `client.ts` | `<Context>Client`：上下文的 `CommandClient`（`commands`），它像聚合的命令客户端一样把每条命令的精确数字不加引号写出，以及每个聚合的命令、快照、事件和状态客户端；有服务路由时还有它们（`routes`） |
| `routes.ts` | `<Context>Routes`：上下文每个服务路由一个方法，基于 `@ahoo-wang/wow-client/routes` 的 `ServiceRoutes`，返回路由的应答类型；Manifest 标为 `responseOptional` 的路由（`null` 以 `204 No Content` 应答）再加上 `undefined`，没有应答的路由返回 `void`；只在 Manifest 列出服务路由时写出 |
| `textNumbers.ts` | 持有精确数字的递归类型的共享 `TextNumbers` 标记；仅当上下文存在此类递归类型时写出 |
| `types.ts` | Manifest `$defs` 中的命令、事件与状态类型，按类的简单名命名（含 `readOnly` 计算属性的入参另生成 `<Name>Input`，含 `writeOnly` 只写属性的读取结果另生成 `<Name>Read`）。同名同结构的定义合并为同一类型；同名不同结构或与保留名冲突时按 Schema 键前缀限定（`shop.Record` → `ShopRecord`，`wow.result.CommandResult` → `WowCommandResult`），递归泛型特化命名为 `<Class>Of<Args>`（`NodeOfString`）。完整规则见[生成产物与重新生成](../reference/typescript/wow-generator/generated-output#从-manifest) |
| `<aggregate>/aggregate.ts` | 聚合的描述符、查询能指明的 `state.*` 字段，以及它的事件的联合类型；以 `@Alias` 改名的事件也以每个旧名字列出，即尚未升级的服务端回答它的名字 |
| `<aggregate>/commandClient.ts` | `<Aggregate>CommandClient`：每条命令一个方法，每个方法有一个 `…Stream` 孪生方法，以及聚合列出的生命周期命令。内部命令（`"internal": true`，[只在内部受理的命令](../guide/aggregates#keep-a-command-internal)）没有方法，`manifest.ts` 里也没有它的条目，只有它用到的类型也不生成：公开端口不提供它 |
| `<aggregate>/queryClient.ts` | `<Aggregate>SnapshotQueryClient`、`<Aggregate>EventQueryClient` 和 `<Aggregate>StateClient` |
| `schemas.ts` | `<Context>Schemas`（上下文可达的 `$defs` 与各聚合的 schema 引用）以及带类型的 `$defs` 枚举键与值辅助声明（`<Context>EnumDefKeys`、`<Context>EnumDefKey`、`<Context>EnumValue<K>`），供 UI 枚举文案表在编译期校验；仅在开启 `--emit-schemas`（`emitSchemas: true`）时写出 |
| `index.ts` | 以上全部，再导出一次。默认在根目录中，两个上下文都导出的名字（两者都有的聚合名）不进入根索引，也不产生警告：从它所在上下文的 `index.ts` 导入。传入 `--namespace-exports`（`namespaceExports: true`）后，根 `index.ts` 改为将每个上下文按其 PascalCase 命名空间再导出（`export * as <Context>`），使汇总多个服务的 barrel 避免 schema 修订 3 中 `$defs` 同名类型引发的 `TS2308` 冲突（同一份 Manifest 中多个上下文共用的类型只导出在排在最前的上下文命名空间下） |
| `.wow-generator.json` | 这次运行写出的文件及其哈希，以便之后的运行删除它不再写出的文件，以及因此变空的目录 |

<details>
<summary>标识符命名规则、重名冲突与 JavaScript 保留成员</summary>

- **错误码常量：** 与 Kotlin 契约保持一致——截取 `context.aggregate.`（或 `context.`）之后的各段转为大写蛇形（`UPPER_SNAKE`）并以 `__` 连接（数字开头前加 `_`），如 `invalid-item` → `INVALID_ITEM`，`analytics.catalog.incomplete` → `ANALYTICS__CATALOG__INCOMPLETE`。
- **方法与属性避让后缀：** 与内置生成成员（`…Stream` 孪生方法、`commands`、`then`、生命周期命令）重名的命令自动追加 `Command`（`Command2`……）；名为 `commands` 或 `routes` 的聚合在 `<Context>Client` 上生成为 `commandsAggregate` / `routesAggregate`（契约中的 `errors` / `wait` 生成为 `ErrorsAggregate` / `WaitAggregate`）；名为 `routes` 的路由生成为 `routesRoute`。
- **JavaScript 隐式协议成员：** 生成类绝不暴露 `then`、`toString`、`valueOf`、`toJSON` 或 `toLocaleString`，遇到同名命令、聚合或路由统一追加 `Command`、`Aggregate` 或 `Route`，避免客户端被 `await` 误判为 thenable 或在 `String(client)` / `JSON.stringify(client)` 时异常触发。
- **Manifest 校验与冲突拒绝：** 标识符遵循 Wow 编译器规则（`[A-Za-z][A-Za-z0-9_-]*`）。非法名称、生成后重名的聚合/错误码/事件别名（如 `order-item` 与 `order_item`），以及仅大小写不同的聚合或上下文（如 `orderItem` 与 `orderitem`，在 macOS/Windows 默认大小写不敏感文件系统上会冲突）均直接使生成失败（退出码 4）。完整规范见[生成产物与重新生成](../reference/typescript/wow-generator/generated-output#从-manifest)。

</details>

eShop ordering 的契约。它的错误码只是领域的拒绝：违反约束的命令回答框架的 `wow.command.invalid`（`FrameworkErrorCodes.COMMAND_INVALID`）及其 `violations`（[发送命令](./commands)）。

<!-- typecheck-generated: examples/eshop/web/src/generated/ordering -->

<!-- typecheck: file=generated/eshop-ordering/contract.ts -->

<!-- sample: examples/eshop/web/src/generated/ordering/eshop-ordering/contract.ts -->

```ts
// Code generated by wow-generator. DO NOT EDIT.

import { Hop } from '@ahoo-wang/wow-client';
import { OrderAggregate } from './order/aggregate.js';

/**
 * The bounded context `eshop-ordering`: its name, its error codes, its wait hops and its aggregates, as the Kotlin `EshopOrderingContract` names them. A problem's `code` is one of its `Errors`, or of an aggregate's.
 * The eShop ordering: orders from placement to shipment
 */
export const EshopOrderingContract = {
  NAME: 'eshop-ordering',
  /** The hops of a wait chain (`Wow-Wait`) in `eshop-ordering`, as the Kotlin contract's `Wait` holds them. `WaitPlan.of(...)` chains them, those of other contexts too. */
  Wait: {
    /** Until a command of `eshop-ordering` passed admission. */
    accepted: (): Hop => Hop.accepted(EshopOrderingContract.NAME),
    /** Until a command's events are appended to the log of `eshop-ordering`. */
    committed: (): Hop => Hop.committed(EshopOrderingContract.NAME),
    /** Until the snapshot of `eshop-ordering` holds the commit. */
    snapshot: (): Hop => Hop.snapshot(EshopOrderingContract.NAME),
    /** Until the store the snapshot queries of `eshop-ordering` read holds the commit. */
    queryable: (): Hop => Hop.queryable(EshopOrderingContract.NAME),
    /** Until a subscription of `eshop-ordering` handled the commit. */
    handled: (subscription: EshopOrderingSubscription): Hop => Hop.handled(subscription, EshopOrderingContract.NAME),
  },
  Order: OrderAggregate,
} as const;

/** An error code of `eshop-ordering`, of the context or of one of its aggregates. */
export type EshopOrderingErrorCode = 'eshop-ordering.order.quantity-overflow' | 'eshop-ordering.order.wrong-amount' | 'eshop-ordering.order.wrong-status';

/** The subscriptions of `eshop-ordering` a `handled` hop names. */
export type EshopOrderingSubscription = 'OrderProcessSaga.onOrderAwaitingValidation' | 'OrderProcessSaga.onOrderSubmitted' | 'OrderProcessSaga.onReserveCommitted' | 'OrderSummaryProjection.onEvent' | 'ShipmentNotifier.onOrderShipped';
```

每个文件都以 `// Code generated by wow-generator. DO NOT EDIT.` 开头，下一次运行会覆盖它。把输出连同 `.wow-generator.json` 一起提交。生成器写出 `\n` 行尾，它的哈希和 `--check` 把 `\r\n` 当作 `\n` 读，所以转换行尾的检出（Git 的 `core.autocrlf`）持有的是同样的文件；要保持原样，在 `.gitattributes` 中加上 `src/generated/** text eol=lf`。

输出是普通的 TypeScript，不带装饰器，它的相对导入以 `.js` 结尾，所以在 `"moduleResolution": "bundler"` 和 `"nodenext"` 下都能编译。打包工具项目保留它自己的设置；运行编译后输出、并在 `package.json` 中带 `"type": "module"` 的 Node 项目，可以使用这个 `tsconfig.json`：

<!-- typecheck: file=tsconfig.json -->

```json
{
  "compilerOptions": {
    "target": "ES2022",
    "module": "NodeNext",
    "moduleResolution": "NodeNext",
    "strict": true,
    "skipLibCheck": true,
    "rootDir": "src",
    "outDir": "dist"
  },
  "include": ["src/**/*.ts"]
}
```

CI 正是用这个 `tsconfig.json` 编译本页的代码。

### 精确数字 {#exact-numbers}

Kotlin 的 `Long`、`UInt`、`BigInteger`、`ULong`、`BigDecimal` 或 `Number` 字段（schema 格式为 `int64`、`bigint` 或 `decimal`），在生成的类型中是 `string`，以普通小数形式保留全部数字与标度（400 位以内的指数记法会展开，例如 `1E-7` 读作 `0.0000001`）；JavaScript 的 `number` 会对它们取整。线上仍然传输 JSON 数字：聚合的描述符列出这些字段，客户端从响应的文本中读取它们，并在命令体中不加引号地写回去；查询的过滤条件也一样，根上的过滤条件以及聚合查询中元素和指标的过滤条件，每个字段都按服务读取它的位置读取（在元素之下时相对于该元素）：这类字段上的比较操作数（`value`、`values` 中的每一个、`BETWEEN` 的两个边界，经由 `and`、`or`、`nor` 与 `elementMatch`）是这样的文本时，按它表示的数字写出，所以从记录读到的键按服务读取该字段的方式比较。不是 JSON 数字的操作数仍是字符串。在事件查询中，事件体路径（`events.body.<path>`，或 `element('events')` 之下的 `body.<path>`）只要有一个声明它的事件标记了它，就是精确的，与服务在每个声明该路径的事件中读取它一致：另一个事件把它作为 double 保存时，它的值也按文本读取；另一个事件把它作为字符串保存时，表示数字的操作数按数字写出。

这在任何深度、Manifest 描述了其值的每条路径上都成立：状态、事件（以旧名字 `@Alias` 到来时也是如此）、命令体、查询的记录，以及服务路由的请求体和响应（它没有描述的两类值见下文）。递归类型（`children` 仍是树的树）只在上下文的 `textNumbers.ts` 中标记一次，值到达哪里就在哪里读取。联合类型的各个分支保留各自的数字：一个值是 `decimal` 或由它们组成的对象时，按它实际是哪一种读取；由某个取常量值的成员区分的对象（Jackson 的 `@JsonTypeInfo` 写出子类型的方式）各自按自己的标记读取。如果分支对同一个数字的读法不同（一个精确、一个按数字），又没有这样的成员可以区分，生成就会失败（退出码 4），并指明 schema、路径和两种格式：给这些分支加上判别字段，或者使用同一种数字格式。

<!-- typecheck: skip — generated code, compiled with the rest of the eShop web UI -->

<!-- sample: examples/eshop/web/src/generated/ordering/eshop-ordering/order/aggregate.ts -->

```ts
// Code generated by wow-generator. DO NOT EDIT.

import type { CommittedEvent, NoAccess, SystemEvent } from '@ahoo-wang/wow-client';
import type { OrderAwaitingValidation, OrderCancelled, OrderPaid, OrderShipped, OrderStockConfirmed, OrderStockItemConfirmed, OrderSubmitted } from '../types.js';

/**
 * The aggregate `eshop-ordering.order`.
 * A buyer's order, from its submission to its shipment
 */
export const OrderAggregate = {
  context: 'eshop-ordering',
  name: 'order',
  ownership: 'owner',
  idSource: 'assigned',
  snapshot: true,
  textNumbers: {
    state: { items: { '*': { unitPrice: true } }, totalAmount: true },
    events: {
      'eshop-ordering.order.OrderPaid': { amount: true },
      'eshop-ordering.order.OrderSubmitted': { items: { '*': { unitPrice: true } } },
    },
    commands: {
      'eshop-ordering.order.PayOrder': { amount: true },
      'eshop-ordering.order.SubmitOrder': { items: { '*': { unitPrice: true } } },
    },
  },
  Errors: {
    /** 422: The order's total quantity exceeds the maximum supported count. */
    QUANTITY_OVERFLOW: 'eshop-ordering.order.quantity-overflow',
    /** 422: A payment pays the order's total amount. */
    WRONG_AMOUNT: 'eshop-ordering.order.wrong-amount',
    /** 409: The order's status does not allow the command. */
    WRONG_STATUS: 'eshop-ordering.order.wrong-status',
  },
} as const;

/** The `state.*` paths of `order`'s snapshots a query filters, sorts and projects on. */
export type OrderStateField = 'state.cancelReason' | 'state.confirmedProducts' | 'state.items' | 'state.items.productId' | 'state.items.quantity' | 'state.items.unitPrice' | 'state.paymentId' | 'state.status' | 'state.totalAmount';

/** The access attributes of `eshop-ordering.order`: it declares none. */
export type OrderAccess = NoAccess;

/** The events of `order`, named as the server sends them, `eshop-ordering.order.<Event>` at its current revision (the `events` query upgrades older records), and the system events every aggregate has. */
export type OrderEvent = CommittedEvent<'eshop-ordering.order.OrderAwaitingValidation', OrderAwaitingValidation> | CommittedEvent<'eshop-ordering.order.OrderCancelled', OrderCancelled> | CommittedEvent<'eshop-ordering.order.OrderPaid', OrderPaid> | CommittedEvent<'eshop-ordering.order.OrderShipped', OrderShipped> | CommittedEvent<'eshop-ordering.order.OrderStockConfirmed', OrderStockConfirmed> | CommittedEvent<'eshop-ordering.order.OrderStockItemConfirmed', OrderStockItemConfirmed> | CommittedEvent<'eshop-ordering.order.OrderSubmitted', OrderSubmitted> | SystemEvent;
```

`@ahoo-wang/wow-client` 的 `parseJson` 和 `stringifyJson` 为你自己的请求做同样的事；手写的客户端接收同样的标记（`TextNumbers`）：`ServiceRoutes` 通过 `textNumbers: { 'context.route': { request, response } }`，数据集的行通过 `DatasetClient.dataset(context, dataset, textNumbers)`，代替它从数据集描述符取得的标记（[查询数据集](./queries#query-datasets)）。标记有这些形式：

| 形式 | 标记的是 | 示例 |
| --- | --- | --- |
| `true` | 这个值是精确数字 | `{ price: true }` |
| 成员、`'*'` | 对象按名字的成员；`'*'` 是数组的每一项 | `{ lines: { '*': { amount: true } } }` |
| `textNumbersMap(values, members?)` | 映射（对象动态键）的值，可选同时声明固定 `members`（让按键路径筛选与聚合时知道该路径是映射值） | `textNumbersMap(true)` 或 `textNumbersMap(true, { color: {} })` |
| `() => marks` | 只在值到达那里时才读取的标记：递归类型的标记 | `const tree: TextNumbers = { amount: true, children: { '*': () => tree } }` |
| `textNumbersOr(marks)` | 精确数字，或以 `marks` 标记的对象或数组，取决于值是哪一种 | `decimal \| { amount: decimal }` 用 `textNumbersOr({ amount: true })` |
| `textNumbersBy(member, cases)` | 按对象成员 `member` 的字符串值选择该对象的标记；`'*'` 一项标记其余的 | `textNumbersBy('kind', { decimal: { amount: true } })` |

有两类值没有自己的标记（聚合查询中以带标记的字段分组的 `terms` 键，以及对这类字段取 `any`、`first` 或 `last` 的指标值，即该字段的一个值，与该字段一样按文本读取，在元素之下也是如此，所以两个分组不会读成同一个键）：

- 命令结果的 `results` 是服务自己的值，Manifest 没有给出它们的 schema：命令在其中返回的 `Long` 或 `BigDecimal`，在 JavaScript 的 `number` 装得下时以 `number` 到达，装不下时（超出 ±(2^53 − 1) 的整数，或 double 装不下的小数）以其数字文本（`string`）到达。请把这样的值按 `number | string` 读，或者以字符串返回。拒绝的 `extensions` 也是这样，无论它在结果的 `error` 里还是在 problem 里；快照的 `schedules` 里规则的 `epochMillis` 与 `millis`，以及事件 `wow.schedule.ScheduleSet` 的 `rule` 与 `command` 也是。
- 聚合查询中计算得出的指标值：平均值、百分位数或表达式上的指标，结果超出 `number` 能表示的范围时会被取整。对精确字段取 `min`、`max` 或 `sum`，在 `number` 装得下时是 `number`，装不下时为其数字文本（[查询快照](./queries#query-snapshots)）。

Kotlin 的 `Double` 或 `Float` 是 `number`。持有非数或无穷的值以字符串 `"NaN"`、`"Infinity"` 或 `"-Infinity"` 到达，与 Wow 的 JSON 写出的一样（[JSON 值](../reference/json-values)），尽管它的类型写着 `number`：可能持有这类值的字段要检查 `typeof value === 'string'`。为一个状态很少持有的值放宽每个 double，会让每个调用方都多一层负担。

## 让客户端保持同步 {#keep-the-clients-in-step}

基线改变时就重新生成，并让 CI 在提交的客户端与生成器现在写出的不同时失败：

```bash
pnpm exec wow-generator generate --input ../ordering-server/manifest/baseline.json --output src/generated/ordering --strict
git diff --exit-code -- src/generated
```

然后编译：命令体改变了、字段被删除了或聚合改了名，都会让使用它的代码在 `tsc` 中失败。eShop 在一个测试 `src/generated.test.ts` 中让它的客户端与基线保持一致，这个测试运行 `generate --check`：它什么也不写，已提交的客户端与它要写的不同时失败，并列出这些文件。

让生成器与生成代码所编译依赖的 `wow-client` 保持同一个版本，也就是它所调用的服务的版本。

### 将生成的客户端打包为共享库 {#packaging-generated-clients-as-a-library}

如果你将生成的客户端发布为供多个前端应用复用的共享 npm 包，应把 `@ahoo-wang/wow-client`（连同它导入的 Fetcher peer 依赖）声明在 `peerDependencies` 而非 `dependencies` 中，并使用次版本兼容范围而非固定精确版本：

- **预发布期间：** `>=10.0.0-rc.36 <10.1.0` —— 接受后续的候选版本、`10.0.0` 以及 `10.0.x` 补丁，不会跨入 `10.1.0`。
- **10.0.0 GA 之后：** `~10.0.0` —— 只接受同一个次版本线内的 `10.0.x` 补丁。避免使用插入符范围（`^10.0.0`），因为它会接受与生成你的客户端时不同的次版本（[版本范围](./compatibility#version-ranges)）。
- **仅在 `devDependencies` 中：** 固定 `@ahoo-wang/wow-generator` 与 `@ahoo-wang/wow-client` 的精确版本，确保 CI 中的重新生成、类型检查和打包可复现。

```json
{
  "peerDependencies": {
    "@ahoo-wang/fetcher": "^5.1.5 || ^6.0.0 || ^8.0.0-rc.1",
    "@ahoo-wang/fetcher-eventstream": "^5.1.5 || ^6.0.0 || ^8.0.0-rc.1",
    "@ahoo-wang/wow-client": "~10.0.0"
  },
  "devDependencies": {
    "@ahoo-wang/wow-client": "10.0.0",
    "@ahoo-wang/wow-generator": "10.0.0"
  }
}
```

在 `peerDependencies` 中固定精确版本，会让每个消费它的前端应用在客户端库尚未重新发布前升级 `@ahoo-wang/wow-client` 到更新的预发布或补丁版本时，都收到 unmet peer 依赖警告。使用次版本兼容的 peer 范围既能避免这类警告，又能让应用停在生成你的客户端时的那个次版本上。

## 基于任何 OpenAPI 文档 {#from-any-openapi-document}

生成器也能从不是来自 Wow 的 OpenAPI 3 文档（例如某个第三方 API 的）写出 TypeScript 模型和 Fetcher 装饰器客户端；做法见[从任意 OpenAPI 文档生成客户端](./openapi-client)。Wow 服务自己的 OpenAPI 文档（[OpenAPI 与 springdoc](../guide/openapi)）供其他工具使用：它的 TypeScript 客户端要从 Manifest 生成。
