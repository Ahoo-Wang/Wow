---
title: 服务路由
description: 使用 @ServiceRoute 以纯 Kotlin 函数提供自定义 HTTP 路由：参数、请求体、应答与拒绝，以及 Manifest、OpenAPI 文档和生成的 TypeScript 客户端。
outline: deep
---

# 服务路由

当界面需要定制读取视图，或需要不属于单个聚合的无状态计算接口时，只需在 Kotlin `suspend` 函数上标注 `@ServiceRoute`——无需编写控制器样板代码，即可自动获得 Manifest 注册、调用方认证与作用域控制、OpenAPI 3.1 文档、下游命令的幂等重试传播以及强类型 TypeScript 客户端方法。本页以 eShop 目录服务的 `Storefront` 店面路由（商品详情、类目列表与购物篮报价）为例。

## 声明路由 {#declare-a-route}

服务路由是声明在宿主托管类上的 `@ServiceRoute` `suspend` 成员函数：

<!-- sample: examples/eshop/catalog/catalog-domain/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/domain/product/Storefront.kt#listing -->

```kotlin
/** The product [id] as the storefront shows it; none (`204 No Content`) while it is not published. */
@ServiceRoute(method = RouteMethod.GET, path = "listings/{id}")
suspend fun listing(call: RouteCall, id: String): ProductListing? {
    val product = call.queries.snapshots<ProductState>().state(id)?.state ?: return null
    return product.takeIf { it.status == ProductStatus.PUBLISHED }?.listing(id)
}
```

- **方法与路径：** `method` 支持 `GET`、`POST`、`PUT`、`PATCH`、`DELETE`。`path` 位于上下文之下且不以斜杠开头（小写短横线单词与 `{变量}`），最终挂载为 `<METHOD> /<context>/<path>`（此处为 `GET /eshop-catalog/listings/{id}`）。与只允许不带变量或仅带 `{id}` 的聚合及定时作业命令路由不同，服务路由可自由声明绑定到函数参数的 `{变量}`。
- **名称与错误码：** `name`（lowerCamelCase，留空取函数名）是路由在 Manifest、兼容性检查与生成客户端方法中的唯一标识；`errors` 列出路由可能抛出的拒绝错误码（[见下文](#refusals-and-error-codes)）。
- **所在模块与编译期校验：** 将路由放在领域模块中，由 KSP 生成 Manifest schema 与绑定代码。编译器会拒绝非 `suspend` 函数、未绑定的路径变量或参数、多个请求体、重复查询参数名（可通过 `@RouteQuery(name)` 区分；查询参数允许与路径变量同名）以及不支持的载荷类型。旧编译器或手写片段中重复的 `(name, in)` 参数会在合并 Manifest、节点启动与 `wow-generator` 阶段被拒绝。
- **保留路径段与匹配优先级：** 服务路由与聚合命令、查询及定时作业共享 `/<context>/…` 路径空间。首段不能与本上下文的聚合名冲突，存在定时作业时也不能为 `schedule`；在包含聚合或定时作业的上下文中，首段必须为字面量（不含 `{`、`*`、`?`），避免 `DELETE /<context>/{kind}/{id}` 误删聚合（应改为 `by-kind/{kind}/{id}`）。任何路径段均不可为 `query`、`state` 或以 `wow.` 开头，违规会在 `mergeWowManifest` 与启动时被拒绝。仅路径变量名不同的同方法模板（如 `lookup/{id}` 与 `lookup/{key}`）会在合并时冲突失败；字面量与变量重叠的路由（如 `lookup/latest` 与 `lookup/{id}`）允许合并，边缘层按路径段从左到右优先匹配更具体的字面量（与路由名无关，因此 `/<context>/items/top/latest` 命中 `items/top/{id}` 而非 `items/{category}/latest`）。

### 把实例交给宿主 {#give-the-host-its-instance}

生成的绑定代码会在宿主提供的 Bean 实例上调用路由函数：

<!-- sample: examples/eshop/catalog/catalog-server/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/server/CatalogRoutes.kt#storefront -->

```kotlin
/** The storefront's service routes: their generated binding calls them on this bean. */
@Bean
fun storefront(): Storefront = Storefront()
```

每个承载该上下文的宿主（包括类路径包含该领域模块的其他应用与测试宿主）都必须提供该 Bean——若 Manifest 路由缺少对应 Bean 或反之，节点启动时会以 `MissingDependencyException` 快速失败。排除了该上下文的节点（`wow.contexts.include`、`wow.contexts.exclude`）不构建其路由，无需提供该 Bean。

## 参数 {#parameters}

参数按角色自动绑定：

| 参数 | 绑定目标 |
| --- | --- |
| 与路径变量同名（`{categoryId}`） | 对应路径段（`String`、`Int`、`Long`、`Double`、`Boolean` 或枚举；不可为空） |
| 标注 `@RouteQuery` | 同名或 `@RouteQuery(name)` 指定的查询参数（支持同上类型；可空即选填，非空即必填） |
| `RouteCall` | 调用上下文：已认证调用方、生效租户/作用域、请求 ID、已绑定作用域的 `call.queries` / `call.commands`，以及用于报告[应答新鲜度](#report-freshness)的 `call.freshness` |
| 唯一其余参数（`POST`/`PUT`/`PATCH`） | JSON 请求体（[见下文](#bodies)） |

编译期禁止声明 Kotlin 默认参数值（绑定代码总会传入全部参数）；可选查询参数或接受 JSON `null` 的请求体请声明为可空并在函数内赋予默认值（`limit ?: 20`）。

<!-- sample: examples/eshop/catalog/catalog-domain/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/domain/product/Storefront.kt#category -->

```kotlin
/** The published products of [categoryId], cheapest first: [limit] of them, 20 when it is not given. */
@ServiceRoute(
    method = RouteMethod.GET,
    path = "categories/{categoryId}/listings",
    errors = [Refusals.LIMIT_OUT_OF_RANGE],
)
suspend fun categoryListings(call: RouteCall, categoryId: String, @RouteQuery limit: Int?): List<ProductListing> {
    val size = limit ?: DEFAULT_LIMIT
    if (size !in 1..MAX_LIMIT) {
        throw RouteRefusal(Refusals.LIMIT_OUT_OF_RANGE, "A page holds 1 to $MAX_LIMIT products, not $size.")
    }
    val query = listQuery {
        filter {
            ProductStateProperties.STATE__CATEGORY_ID eq categoryId
            ProductStateProperties.STATE__STATUS eq ProductStatus.PUBLISHED
        }
        sort { ProductStateProperties.STATE__PRICE.asc() }
        limit(size)
    }
    return call.queries.snapshots<ProductState>().list(query).map { it.state.listing(it.ref.id) }.toList()
}
```

- **使用绑定作用域的 `call.queries` 与 `call.commands`：** 请始终通过 `call.queries` 读取、通过 `call.commands` 发送命令——切勿直接对自有客户端调用 `of(call.caller)`——因为 `call.caller` 保存的是调用方原租户/作用域，而 `call.tenantId` 与 `call.scope` 才反映 `Wow-Scope` 跨作用域目标。在跨租户 `Wow-Scope` 下查询租户固定为另一租户的本地模型时返回 `400 wow.query.malformed`（对端模型按对端规则无目标读取，见 [#7665](https://github.com/Ahoo-Wang/Wow/issues/7665)）。经 `call.commands` 发出的命令以 `call.caller` 为操作人并在 `call.tenantId`/`call.scope` 中执行（[谁是调用方](../concepts/identity#who-the-caller-is)）；显式 `targetScope` 仅覆盖其指定部分，`call.commands.of(another)` 则切换至另一调用方自身的作用域。
- **基于 `Wow-Request-Id` 的命令重试去重：** 经 `call.commands`（或 `call.commands.of(another)`）发送且未指定 `requestId` 的命令，会依据路由、调用方、生效租户/作用域、`call.requestId`、目标聚合与命令的稳定线上名（首个 `@Alias`，无则当前线上名，或系统名——因此用 `@Name` 或 `@Alias` 移动/重命名命令类仍保持同一 ID；使用 `NamedCommand` 若跨重试变更名称字符串，请显式传入 `requestId`）以及向该目标发送的顺序自动推导确定性 ID。当调用响应丢失后以同一 `Wow-Request-Id` 重试路由（`retry: 'same-request'`）时，只要重试仍指明同一目标（见下），已提交命令便会自动去重。指向不同聚合的命令可并发发送；发往同一聚合的同类型命令或未指定聚合 ID（含由转换器定位或创建命令）的同类型命令依赖调用顺序，应按固定顺序逐条发送（否则重放可能命中错误提交或返回 `409 wow.command.request-id-reused`）。重试不比对命令体，且要求调用方仍具备修改权限。匿名调用方（无主体）以及 `user` 模式下的对端调用会生成新 ID（公开端口拒绝框架命名空间 ID）——如需去重请使用 `service` 模式或显式指定 `requestId`（自定义 `CommandClient` 仅在底层经 Wow 客户端发送时继承推导 ID，见 [#8973](https://github.com/Ahoo-Wang/Wow/issues/8973)）。重试时处理器本身会重新执行，因此除 `call.commands` 以外的任何副作用都须基于 `call.requestId` 保持幂等。详见[重试与幂等性](../reference/retry-and-idempotency)。
- **仅当重试指明相同目标时才去重：** 每条请求必须与首次调用指明相同的聚合（或再次不指明聚合）且命令类型一致，否则会推导出新的请求 ID 并在所有存储上再次提交（见 [#10899](https://github.com/Ahoo-Wang/Wow/issues/10899)）。保持同一目标有两种方式：依据调用方传入的不可变 ID（而非可能被其他请求改变的查询结果）定位目标；或将目标解析交给 `CommandTransformer`，发送不带聚合 ID 的 [`@Unaddressed`](../reference/annotations#unaddressed) 命令（限进程内或[服务模式 HTTP](./calling-services)调用对端；经 Kafka 命令主题发送的命令不运行转换器），使准入层按[转换器规则](./rejections#reject-in-a-transformer)直接返回首次提交。
- **参数格式错误：** 路径变量、查询参数或请求体无法解析，或缺少必填查询参数时，返回 `400 wow.route.malformed`，`violations` 指明参数名（请求体记为 `body`）。能定位到请求体中读不出的成员时，请求体的消息写明它的路径，类型没有声明的名称写作 `{key}`（`labels.{key}`），未知属性本身的名称除外；JSON 语法损坏时没有这样的成员，消息只有固定的文字，不带路径。

## 请求体 {#bodies}

在 `POST`、`PUT` 或 `PATCH` 路由中，唯一不属于路径、查询参数或 `RouteCall` 的参数即 JSON 请求体：

<!-- sample: examples/eshop/catalog/catalog-domain/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/domain/product/Storefront.kt#quote -->

```kotlin
/** The price of [request]'s lines, each at its product's price; refused when one is not on the storefront. */
@ServiceRoute(
    method = RouteMethod.POST,
    path = "quotes",
    errors = [Refusals.NOT_ON_SALE, Refusals.QUANTITY_NOT_POSITIVE],
)
suspend fun quote(call: RouteCall, request: QuoteRequest): Quote {
    val products = call.queries.snapshots<ProductState>()
    val lines = request.lines.map { line ->
        if (line.quantity < 1) {
            throw RouteRefusal(
                Refusals.QUANTITY_NOT_POSITIVE,
                "Product [${line.productId}] is quoted ${line.quantity}.",
            )
        }
        val product = products.state(line.productId)?.state?.takeIf { it.status == ProductStatus.PUBLISHED }
            ?: throw RouteRefusal(Refusals.NOT_ON_SALE, "Product [${line.productId}] is not on the storefront.")
        QuotedLine(line.productId, line.quantity, product.price, product.price * line.quantity.toBigDecimal())
    }
    return Quote(lines, lines.fold(BigDecimal.ZERO) { total, line -> total + line.amount })
}
```

- **支持的载荷类型：** 独立数据类/值类（建议与命令一同放在 `*-api` 模块以便 Manifest 与对端共享），或它们的 `List`/`Set`/`Collection`。Map、标量、裸 `JsonNode`、流（`Flow`/`Publisher`）及 Jackson 2 树（`com.fasterxml.jackson.databind`）均无法通过编译（Wow 基于 Jackson 3；仅透传转发路由可使用 `tools.jackson.databind.node.ObjectNode`）。可空请求体接受 JSON `null`，非空请求体则拒绝并返回 `400 wow.route.malformed`。详见[Schema 与序列化](../reference/schema-and-serialization)。
- **调用前协议校验：** 请求体遵循命令 JSON 解析规则（[JSON 值](../reference/json-values)）：缺少或非 JSON 的 `Content-Type`（须为 `application/json` 或 `application/*+json`）返回 `415`，重复或未知属性返回 `400 wow.route.malformed`，`Accept` 不接受 JSON 返回 `406`（无请求体路由仅检查 `Accept`）。

## 应答 {#answers}

| 函数返回类型 | HTTP 响应 | Manifest 描述 |
| --- | --- | --- |
| 类，或类的 `List`/`Set`/`Collection` | `200` + JSON 响应体 | `response` schema |
| `Unit` | `204 No Content` | 无 `response` |
| 可空类型（`ProductListing?`） | 有值返回 `200` + JSON，`null` 返回 `204 No Content` | `response` schema + `responseOptional: true` |

例如 `listing` 对未发布或不可见商品返回 `204`，生成的 TypeScript 客户端会将其解析为 `undefined`（[见下文](#the-generated-typescript-client)）。

**脱敏注意事项：** Wow 按处理函数返回值原样序列化输出，**不会**按响应 schema 自动脱敏（即使返回类型标注了 `@Sensitive`，Manifest 与 OpenAPI 仍会输出 `x-wow-sensitive`）。通过 `call.queries` 读取的数据已按调用方自动脱敏；若处理函数自行构造数据或读取外部存储，请自行脱敏或省略敏感字段（[脱敏与可见性](../reference/masking-and-visibility)）。

### 报告应答的新鲜度 {#report-freshness}

把 `call.freshness` 传给应答所读的查询，边缘层就会告诉调用方这些数据有多新：

```kotlin
val queries = call.queries.observing(call.freshness)
```

- **取最差的值：** 无论查询是先后执行还是并行执行，边缘层都保留报告过的最差新鲜度（`current` < `unknown` < `rebuilding` < `behind`），并写入 `200` 或 `204` 的 [`Wow-Freshness`](../reference/http#responses)。
- **不报告就没有该响应头：** 没有报告的路由，其应答不带 `Wow-Freshness`，这并不说明数据有多新。`state()` 读取已提交的状态，不报告新鲜度（[查询](./queries)）。拒绝与失败都不携带该响应头，无论之前报告过什么。
- **其他读取：** 以其他方式读取的数据，可以自行报告一个值：`call.freshness.read(ReadFreshness.UNKNOWN)`。

## 拒绝与错误码 {#refusals-and-error-codes}

处理函数抛出 `RouteRefusal(code, message, extensions)` 拒绝请求，使用上下文级的完整 `@ErrorCode` 常量：

<!-- sample: examples/eshop/catalog/catalog-domain/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/domain/product/Storefront.kt#refusals -->

```kotlin
/** The codes the storefront refuses a call with: full codes of the context, which its routes list. */
object Refusals {
    @ErrorCode(description = "A page of listings holds 1 to 50 products.", status = 400)
    const val LIMIT_OUT_OF_RANGE = "eshop-catalog.limit-out-of-range"

    @ErrorCode(description = "A quote's product is not published on the storefront.", status = 409)
    const val NOT_ON_SALE = "eshop-catalog.not-on-sale"

    @ErrorCode(description = "A quote's line asks for one or more of its product.", status = 400)
    const val QUANTITY_NOT_POSITIVE = "eshop-catalog.quantity-not-positive"
}
```

- **完整上下文错误码：** 服务路由不属于任何聚合，因此须在聚合之外声明完整格式 `<context>.<code>`（[声明错误码](./rejections#declare-the-codes)）。
- **在 `@ServiceRoute(errors)` 中声明：** 列出的错误码会同步至 Manifest、OpenAPI 与客户端；列出未声明的错误码会导致合并 Manifest 失败。抛出未列出的错误码仍会返回给调用方，但节点会记录一次警告日志。
- **HTTP Problem 与错误透传：** 拒绝返回 RFC 9457 Problem 并采用 `@ErrorCode(status)`（默认 `422`）。未捕获的下游 `WowProblemException` 会保留状态码、错误码与结果原样透传（若由下游网关代答，错误码为 `http.<状态码>`）。

## 谁可以调用 {#who-may-call-it}

边缘层先完成调用方认证与 `Wow-Scope` 解析，再依次调用已注册的 `ServiceRouteAuthorizer` Bean（首个拒绝生效）。开发 profile 之外，且请求不由 CoSec 决定时，带 `@ServiceRoute` 的服务要注册一个，否则不启动：路由对所有人开放、或由别的网关决定时，注册 `ServiceRouteAuthorizer.ALLOW_ALL`（[说明由谁授权](../operate/security#say-who-authorizes)）。没有注册的节点谁也不问，任意已认证调用方都能访问。公开端口上携带 `Wow-Call` 的请求会被拒绝并返回 `403 wow.auth.forbidden`。在 CoSec 中，服务路由的资源名为 `<context>:<route>`（[CoSec 决策点](../operate/security#where-cosec-decides)）。

## Manifest 怎样描述它 {#what-the-manifest-says}

上下文在 Manifest 的 `routes` 下列出每条路由（[Manifest 参考](../reference/manifest#serviceroute)）：

| 字段 | 含义 |
| --- | --- |
| `name` | 路由名称 |
| `route` | HTTP 方法与完整路径（`GET /eshop-catalog/listings/{id}`） |
| `parameters` | 路径变量与查询参数（`name`、`in`、schema、`required`） |
| `request` | 请求体 schema（无请求体时省略） |
| `response` | 应答 schema（`Unit` 时省略） |
| `responseOptional` | `null` 返回 `204` 时为 `true` |
| `errors` | 声明的拒绝错误码 |
| `description` | 函数 KDoc |
| `deprecated` | 标注 `@Deprecated` 时为 `true` |

兼容性检查按路由名与基线比对（[兼容性规则](../reference/compatibility-rules)）：

| 变更 | 兼容性分类 |
| --- | --- |
| 新增路由、新增可选查询参数、增删声明错误码、应答由可选改为必有、参数放宽（如拓宽数值范围或新增枚举值） | 增量兼容 |
| 删除路由、修改方法或路径、参数收紧或改为必填、新增必填参数、查询参数或路径变量改名、路径变量互换位置 | 破坏性变更 |
| 增删请求体或应答；请求体收紧；应答放宽 | 破坏性变更 |
| 应答改为可选（期待 JSON 的客户端可能收到 `204`） | 破坏性变更 |

## OpenAPI 文档怎样描述它 {#what-the-openapi-document-says}

`GET /wow/openapi` 为每条路由生成对应的 OpenAPI 操作（[OpenAPI 与 springdoc](./openapi)）：

- `operationId` 为 `<context>.<name>`（如 `eshop-catalog.listing`），上下文作为 tag，路由名作为 summary，KDoc 作为 description。
- 参数涵盖路径变量、查询参数以及路由读取的请求头（`Wow-Scope`、`Wow-Request-Id` 与 `Wow-Space` / `CoSec-Space-Id`），带请求体的路由包含必填 `requestBody`。
- 响应包含 `200`（带 schema）、`204`（`responseOptional` 路由在 `200` 旁列出，`Unit` 路由仅列出 `204`）、框架状态码（`400` 含 `wow.route.malformed`/`wow.request.malformed`、`401`、`403`、`406`，带请求体路由另含 `413`/`415`）以及 `errors` 中各错误码对应的状态码（仅列出该路由自身错误码，未声明状态默认 `422`）。`x-wow-route.errors` 同样记录路由错误码。
- 每条路由的 `200` 与 `204` 都把 `Wow-Freshness` 列为可选响应头，因为文档无从得知哪些路由会[报告它](#report-freshness)；拒绝响应不列出。在查询应答及其描述符上（不含 `GET /wow/dataset`），该响应头是必有的。

## 生成的 TypeScript 客户端 {#the-generated-typescript-client}

`wow-generator` 会在 `routes.ts` 中生成 `<Context>Routes` 类并挂载为 `client.routes`（[生成客户端](../typescript/generate)）——例如 `EshopCatalogRoutes` 提供 `listing(id): Promise<ProductListing | undefined>`、`categoryListings(categoryId, query?)` 与 `quote(body)`：

<!-- sample: examples/eshop/web/src/shop/storefront.test.ts#listing -->

```ts
const mug = await catalog.routes.listing("mug");
const draft = await catalog.routes.listing("draft");
```

返回 `204` 的 `draft` 会解析为 `undefined`；拒绝则会以 `WowProblemError` 拒绝 Promise：

<!-- sample: examples/eshop/web/src/shop/storefront.test.ts#refusal -->

```ts
const refused = catalog.routes.categoryListings("mugs", { limit: 0 });
await expect(refused).rejects.toMatchObject({
  status: 400,
  code: "eshop-catalog.limit-out-of-range",
});
```

`BigDecimal` 字段在生成客户端中序列化为字符串（`ProductListing.price: string`）。每个生成方法（及 `ServiceRoutes.call`）最后一个参数均为 `ServiceRouteOptions`（含 `requestId` 对应 `Wow-Request-Id`）。未传时客户端自动生成 UUIDv7（`newRequestId`）并在出错时保留在错误对象上（`requestIdOf(error)` / `WowProblemError.requestId`），收到 `retry: 'same-request'` 时传入 `{ requestId: requestIdOf(error) }` 即可安全重试。

`ServiceRouteOptions.onFreshness` 用于观测应答的 [`Wow-Freshness`](#report-freshness)。每个成功应答（`200` 或 `204`）调用一次，时机在整个应答读完之后、调用返回结果之前；响应头缺失或无法识别时传入 `'unknown'`，失败时从不调用：

```ts
await catalog.routes.listing("mug", {
  onFreshness: freshness => {
    if (freshness !== "current") console.warn(`The listing is ${freshness}.`);
  },
});
```

## 测试路由 {#test-a-route}

使用 `wow-test` 提供的 `routeCall(caller, target, queries, commands, requestId)` 可直接对路由函数进行单元测试，并搭配 `memoryQueries`（`wow-test-query`）与 `answeringCommandClient { call -> … }`（[测试](./testing#service-routes)）。`routeCall` 执行与 HTTP 边缘一致的调用方、`TargetScope`（`403 wow.auth.forbidden`）和请求 ID 校验，并在处理函数访问未注入依赖时快速失败：

<!-- sample: examples/eshop/catalog/catalog-domain/src/test/kotlin/me/ahoo/wow/example/eshop/catalog/domain/product/StorefrontTest.kt#call -->

```kotlin
/** A shopper's call: the anonymous caller's reads, on a query side in memory; it sends no command. */
private val call = routeCall(
    queries = memoryQueries {
        snapshot(model, "mug", created("8.50"), ProductPublished)
        snapshot(model, "cup", created("5.00"), ProductPublished)
        snapshot(model, "bowl", created("7.00"), ProductPublished)
        snapshot(model, "plate", created("3.00", categoryId = "plates"), ProductPublished)
        snapshot(model, "draft", created("1.00"))
        snapshot(model, "old", created("2.00"), ProductPublished, ProductDelisted("Out of season"))
    },
)
```

`StorefrontTest` 通过真实领域事件初始化内存快照以断言各类应答与拒绝，而 `CatalogEndToEndTest` 则在运行中的服务上经 HTTP 验证 `204`、商品列表与 `400` Problem。
