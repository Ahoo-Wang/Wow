# `@ahoo-wang/wow-generator`

[![npm version](https://img.shields.io/npm/v/@ahoo-wang/wow-generator.svg)](https://www.npmjs.com/package/@ahoo-wang/wow-generator)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](https://github.com/Ahoo-Wang/Wow/blob/main/LICENSE)
[![文档](https://img.shields.io/badge/docs-wow.ahoo.me-4f46e5.svg)](https://wow.ahoo.me/zh/typescript/generate)

**告别手写 DTO 与线上接口漂移。** 将 `wow-generator` 指向 Wow 服务提交的 Manifest（`manifest/baseline.json`），即可一键生成强类型命令、查询、状态与服务路由客户端，内置精确数字序列化、领域错误码与跨上下文等待跳，并在 CI 中用 `--check` 拦截任何前后端偏差。同时也支持从任意 OpenAPI 3 文档生成 TypeScript 模型与 Fetcher Decorator 客户端。

## 从 Wow Manifest 生成

Wow 服务在 Manifest（`GET /wow/manifest`，或服务提交的 `manifest/baseline.json`）里描述它的
限界上下文、聚合、命令、事件与状态。生成器据此为每个聚合生成基于 `@ahoo-wang/wow-client` 的客户端：

```bash
pnpm add @ahoo-wang/fetcher @ahoo-wang/fetcher-eventstream @ahoo-wang/wow-client
pnpm add -D @ahoo-wang/wow-generator typescript
curl -s http://localhost:8080/wow/manifest > manifest.json
pnpm exec wow-generator generate \
  --input ./manifest.json \
  --output ./src/generated
```

每个限界上下文写出 `types.ts`（Manifest 中 schema 对应的命令、事件与状态类型）、
`contract.ts`（`<Context>Contract`：上下文名、错误码与各聚合，以及等待节点）、
`manifest.ts`（`<Context>Manifest`：客户端发送所按的路由，所以它们不拉取 Manifest）、
`client.ts`（`<Context>Client`：它的 `CommandClient` 与每个聚合的客户端）、`routes.ts`（`<Context>Routes`，上下文有服务路由时）以及 `schemas.ts`（`<Context>Schemas` 与带类型的 `$defs` 枚举辅助声明，开启 `--emit-schemas` 时）；每个聚合写出：

- `aggregate.ts`：聚合的描述、状态字段与事件联合类型；
- `commandClient.ts`：`<Aggregate>CommandClient`，每条命令一个方法，另有按等待的每个节点逐个返回结果的 `…Stream` 方法；公开端口不提供的内部命令（`"internal": true`）没有方法；
- `queryClient.ts`：`<Aggregate>SnapshotQueryClient`、`<Aggregate>EventQueryClient` 与 `<Aggregate>StateClient`。

<!-- typecheck-generated: examples/eshop/web/src/generated/basket -->

```ts
import { Fetcher } from '@ahoo-wang/fetcher';
import { filter } from '@ahoo-wang/wow-client/dsl';
import { EshopBasketClient } from './generated/index.js';

const fetcher = new Fetcher({ baseURL: 'http://localhost:8080' });
const { basket } = new EshopBasketClient({ fetcher });

// 购物车的 id 就是买家的 id：调用方自己的，不带 id。
await basket.commands.addBasketItemOwn({
  productId: 'p-1',
  quantity: 2,
  unitPrice: '10.00',
});
const page = await basket.snapshots.paged({ filter: filter.matchAll() });
console.log(page.total);
```

`--strict` 让有警告的运行失败；在 CI 里从服务提交的 Manifest 重新生成客户端时正需要它。`--check` 什么也不写，已提交的输出与本次运行要写的不同时，列出这些文件并以退出码 6 结束。

### 多个服务共用一个 barrel

每个服务生成到各自的目录。自 schema 修订 3 起，每个类、枚举与联合类型无论只被一处属性引用还是
多处引用，一律作为顶层 `$defs` 条目以其类型名写出（此前仅引用一次的类型会内联写出），两个服务
因此常常都导出 `Status` 或 `Money`，同时再导出两者的 barrel 会以 `TS2308` 编译失败。
为每个服务加上 `--namespace-exports`（`CodeGenerator` 中为 `namespaceExports: true`），它的根
`index.ts` 就把每个限界上下文放在自己的名字下再导出，即
`export * as EshopOrdering from './eshop-ordering/index.js'`：

<!-- typecheck: skip — 演示在两个以 --namespace-exports 生成的服务目录之上手写汇总 barrel -->

```ts
// src/generated/index.ts，手写，汇总两个服务的目录
export * from './ordering/index.js';
export * from './payment/index.js';
```

<!-- typecheck: skip — 依赖两个以 --namespace-exports 生成的服务客户端 -->

```ts
import { EshopOrdering, EshopPayment } from './generated/index.js';

const order: EshopOrdering.OrderStatus = 'SHIPPED';
const payment: EshopPayment.PaymentStatus = 'SUCCEEDED';
```

同一个 Manifest 中两个上下文的名字得到同一个命名空间时（`a-1` 与 `a1` 都是 `A1`），按目录顺序
编号：`A1` 与 `A12`。同一份 Manifest 中多个上下文共同引用的类型只声明并导出在排在最前的那个上
下文的命名空间下。每个上下文自己的 `index.ts` 仍平铺导出；不加这个选项时，根 `index.ts` 也是。

### 编译期校验的枚举文案

由于 schema 修订 3 将所有枚举提升为顶层 `$defs` 条目，旧的 `Aggregate.field` 路径键随之变为
`$defs` 键。`--emit-schemas`（`emitSchemas: true`）为每个上下文另外写出 `schemas.ts`：
`<Context>Schemas` 是 Manifest 中的 JSON Schema，另有按 `$defs` 键为枚举提供类型的几个名字，
取代已移除的 `<context>/enums.ts` 中的文案键：

- `<Context>EnumDefKeys`：`<Context>Schemas.$defs` 中所有枚举的键；
- `<Context>EnumDefKey`：这些键的联合类型；
- `<Context>EnumValue<K>`：枚举 `K` 列出的字符串与数字。

用它们标注的文案表，缺少、改名或写错枚举或枚举值时都无法编译，旧的 `Aggregate.field` 键也不例外：

<!-- typecheck: skip — 依赖以 --emit-schemas 生成的 ordering schemas 模块 -->

```ts
import type {
  EshopOrderingEnumDefKey,
  EshopOrderingEnumValue,
} from './generated/ordering/eshop-ordering/index.js';

const labels: {
  [K in EshopOrderingEnumDefKey]: Record<EshopOrderingEnumValue<K>, string>;
} = {
  'eshop-ordering.OrderStatus': {
    SUBMITTED: '已提交',
    AWAITING_VALIDATION: '待校验',
    STOCK_CONFIRMED: '库存已确认',
    PAID: '已支付',
    SHIPPED: '已发货',
    CANCELLED: '已取消',
  },
};
```

## 从 OpenAPI 文档生成

任意 OpenAPI 3 文档——服务自己的路由或第三方接口——为每个组件 schema 生成一个模型，为每个
tag 生成一个 Fetcher Decorator 客户端：

```bash
pnpm add @ahoo-wang/fetcher @ahoo-wang/fetcher-decorator \
  @ahoo-wang/fetcher-eventstream
pnpm add -D @ahoo-wang/wow-generator typescript
pnpm exec wow-generator generate \
  --input ./openapi.yaml \
  --output ./src/generated
```

生成的 API 客户端是装饰器类，编译它们的项目需要在 `tsconfig.json` 中设置
`"experimentalDecorators": true`。文档只按 OpenAPI 读取：schema 键、tag 与路径参数就是它们在文档里的
含义，不叠加 Wow 的约定。

## 版本

次版本可能改变什么，见[兼容性与版本](https://wow.ahoo.me/zh/typescript/compatibility#versions)。在应用中用 `save-prefix=~` 或 `--save-exact` 让 Wow 包停在同一个次版本上，见[版本范围](https://wow.ahoo.me/zh/typescript/compatibility#version-ranges)。`wow-client` 须与生成器的次版本一致。

若将生成的客户端打包为供多个前端应用复用的共享 npm 库，应在 `peerDependencies` 中将 `@ahoo-wang/wow-client` 声明为次版本兼容范围——预发布期间用 `>=10.0.0-rc.37 <10.1.0`，10.0.0 GA 后用 `~10.0.0`——而不要写死精确版本，也不要使用插入符范围（`^10.0.0` 会接受与生成客户端时不同的次版本）。仅在 `devDependencies` 中固定 `@ahoo-wang/wow-generator` 与 `@ahoo-wang/wow-client` 的精确版本，以保证重新生成与编译可复现，同时避免前端应用升级到更新的预发布或补丁版本时触发 unmet peer 警告。

需要 Node 22.12 或更高版本，以及 TypeScript 6 或更高版本：CI 测试 6.0 到最新的 7.x。本包只发布 ES 模块；Node.js 22.12+ 上的 CommonJS 代码仍可通过 `require()` 加载。

生成成功时先输出警告（如有），最后输出一行摘要：

```text
Generated 12 files into src/generated with wow-generator.config.json, 1 warning
```

## 选项与退出码

| 选项                    | 含义                                                                                                |
| ----------------------- | --------------------------------------------------------------------------------------------------- |
| `-i, --input <file>`    | Wow Manifest 或 OpenAPI 3.x 文档：文件路径或 http(s) URL（必填）                                    |
| `-o, --output <path>`   | 输出目录，默认 `src/generated`                                                                      |
| `-c, --config <file>`   | 配置文件，默认 `./wow-generator.config.json`                                                        |
| `-H, --header <header>` | 读取 http(s) 输入或配置时发送的 `Name: value` 请求头，可重复                                        |
| `--timeout <ms>`        | http(s) 请求超过这个毫秒数即放弃，默认 30000                                                        |
| `--schema-docs <mode>`  | `summary`（默认）或 `full`（还嵌入每个模型的 JSON schema）；仅适用于 OpenAPI 文档，对 Manifest 忽略 |
| `--emit-schemas`        | 为每个上下文另写 `schemas.ts`：JSON Schema 与带类型的枚举键；仅用于 Manifest                        |
| `--namespace-exports`   | 根 `index.ts` 把每个上下文放在其命名空间下再导出（`export * as <Context>`）；仅用于 Manifest        |
| `--strict`              | 本次运行有警告时以退出码 4 结束                                                                     |
| `--check`               | 什么也不写；输出不同时列出这些文件并以退出码 6 结束                                                 |
| `--verbose`             | 输出每一步（带时间戳），失败时输出堆栈                                                              |
| `--quiet`               | 只输出警告和错误                                                                                    |

http(s) 输入的响应不是 2xx 或超时都会失败。Swagger 2.0 文档会被拒绝，请先转换为 OpenAPI 3。

| 退出码 | 含义                                                                                                                                     |
| ------ | ---------------------------------------------------------------------------------------------------------------------------------------- |
| 0      | 生成成功；或已输出 `--help`、`help`、`--version`                                                                                         |
| 1      | 内部错误；加 `--verbose` 重跑可看到堆栈                                                                                                  |
| 2      | 输入或用法：读不到、取不到、不支持的 Manifest `format` 或未知的 `requires`、不是 OpenAPI 3.x；或选项值无效、缺少必填选项、未知选项或命令 |
| 3      | 配置：读不到、解析不了或校验不通过                                                                                                       |
| 4      | 规范：文档无法生成代码，或开启 `--strict` 且本次运行有警告                                                                               |
| 5      | 输出：清单解析不了或由更新版本的生成器写出、路径越出输出目录，或写入、删除文件失败                                                       |
| 6      | 检查：开启 `--check` 时输出目录与本次运行要写的不同，并列出这些文件                                                                      |
| 130    | 被中断（Ctrl-C）                                                                                                                         |

失败时只输出一行，说明哪里失败；`--verbose` 会附上原因。

## 配置

配置作用于 OpenAPI 文档的 API 客户端：

```json
{
  "apiClients": {
    "Catalog": {
      "ignorePathParameters": ["tenantId", "ownerId"],
      "methodNames": { "getCatalog_1": "getArchivedCatalog" }
    }
  }
}
```

默认配置路径为 `./wow-generator.config.json`，相对 CLI 的运行目录解析。只有这个默认路径是
可选的：该位置没有文件时，CLI 按默认值生成。`--config` 指定的路径必须
存在；配置读不到、解析不了，或某个选项的形态不对，都会让本次生成失败，而不是退回默认值。
生成器不认识的选项——例如拼错的 `apiClient`——会被逐个点名警告并忽略。

摘要行会写出实际读取的配置相对于运行目录的路径，一次运行就能回答"我的配置生效了吗"；`--verbose` 还会
写出解析出的设置：

```text
[10:42:07] Configuration loaded from /work/app/wow-generator.config.json: apiClients=Catalog
```

如果摘要里没有配置路径，说明配置文件根本没送到生成器——请检查 CLI 的运行目录。

生成器把写出的文件记录在输出目录根下的 `.wow-generator.json` 中，之后的运行据此删除不再生成的
文件。请把它和输出一起提交。

`ignorePathParameters` 指定某个 tag 的客户端省略的路径参数（由拦截器填充），默认不省略。
`methodNames` 为 operationId 指定方法名。

## 生成的代码

- 每个文件以 `// Code generated by wow-generator. DO NOT EDIT.` 开头。相对导入以 `.js` 结尾，
  所以输出在 `NodeNext` 和 `bundler` 下都能编译，且写到哪里都一样。
- API 方法名依次取 `methodNames`、`x-fetcher-method`，否则取 operationId 最后一段的 camelCase
  （`catalog.get_item` → `getItem`）。新增操作不会让已有方法改名；同一客户端的两个
  操作同名时以退出码 4 失败。方法名为 `constructor`、`apiMetadata`、
  `beforeExecute`、`afterExecute`、`requestExecutors`、`then`、`toString`、`valueOf`、
  `toJSON` 或 `toLocaleString` 时同样失败：前两个是客户端自身的成员，接下来两个会被装饰器
  在每次请求时调用，`@ahoo-wang/fetcher-decorator` 5.x 把执行器存放在
  `requestExecutors` 中，其余会被语言在未点名的情况下调用（`await client`、
  `String(client)`）；用 `methodNames` 为该操作另起名字。
- `--schema-docs full` 会在每个模型的文档注释中嵌入其 JSON schema（针对 OpenAPI 文档）；默认只含摘要。对 Manifest 忽略。

## 属性可选性

OpenAPI schema 声明的每个属性都生成为必填。强类型后端根本没有"缺席的 `int`/`boolean`"可以返回，
满屏 `?` 的模型描述的是导出器而不是线上格式——导出器常把带默认值的属性排除在 `required`
之外，由此产生的空值判断纯属噪音。

文档真正想表达的可选性，则由各自合适的位置承载：

- **可空**留在类型里。可空属性生成 `T | null`，可能缺席的值依然不可能被忘记。
- **API 客户端请求体**也同样处理：JSON 请求体生成为 `PartialBy<Model, 'field' | ...>`，覆盖 schema
  未列入 `required` 的属性。

有一点值得知道：引用自身 schema 的非空属性没有有限字面量，因为每一层都还要下一层。能终止
的递归模型会把这条链声明为可空，生成 `T | null`，构造起来毫无问题。

## 核心能力

- Wow Manifest 输入：每个聚合基于 `@ahoo-wang/wow-client` 的命令、查询与状态客户端。
- 本地 JSON/YAML 与 HTTP(S) OpenAPI 输入：按 tag 分组的 TypeScript 模型与 Decorator API 客户端，path、query、header 参数和请求体都带类型，必填的在前。
- 递归生成 `index.ts`，并通过 ts-morph 格式化。
- 支持注入日志的编程式 `CodeGenerator` API，返回写出的文件与警告数。

每次契约变更后重新生成，并在发布前编译结果。

## 文档

- [从 Wow Manifest 生成客户端](https://wow.ahoo.me/zh/typescript/generate)
- [在 CI 中校验客户端同步（`--check`）](https://wow.ahoo.me/zh/typescript/generate#keep-the-clients-in-step)
- [从任意 OpenAPI 文档生成客户端](https://wow.ahoo.me/zh/typescript/openapi-client)
- [wow-generator 参考](https://wow.ahoo.me/zh/reference/typescript/wow-generator/)
- [兼容性与版本](https://wow.ahoo.me/zh/typescript/compatibility)

[English](./README.md) · [许可证](https://github.com/Ahoo-Wang/Wow/blob/main/LICENSE)
