---
title: 服务路由
description: 用 @ServiceRoute 以自己的代码提供 HTTP 路由：它的参数、请求体、应答与拒绝，以及 Manifest、OpenAPI 文档和生成的 TypeScript 客户端怎样描述它。
outline: deep
---

# 服务路由

客户端要的大多由命令或查询满足。当一次读取为某个界面而塑形，或一次计算不是任何聚合的命令时，就用服务路由：上下文的一条 HTTP 路由，处理它的是你自己的函数。它和其他路由一样属于服务的契约：Manifest 列出它，边缘层挂载它并接纳它的调用方，OpenAPI 文档描述它，生成的客户端调用它。本页以 eShop 目录的店面为例：它按购物者看到的样子列出一件商品，列出一个类目的商品，并为购物篮的各行报价。

## 声明路由 {#declare-a-route}

路由是一个标注 `@ServiceRoute` 的 `suspend` 成员函数，所在的类由宿主提供实例：

<!-- sample: examples/eshop/catalog/catalog-domain/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/domain/product/Storefront.kt#listing -->

```kotlin
/** The product [id] as the storefront shows it; none (`204 No Content`) while it is not published. */
@ServiceRoute(method = RouteMethod.GET, path = "listings/{id}")
suspend fun listing(call: RouteCall, id: String): ProductListing? {
    val product = call.queries.snapshots<ProductState>().state(id)?.state ?: return null
    return product.takeIf { it.status == ProductStatus.PUBLISHED }?.listing(id)
}
```

- **方法与路径。** `method` 为 `GET`、`POST`、`PUT`、`PATCH` 或 `DELETE`。`path` 位于上下文之下，不以斜杠开头：由小写短横线单词和 `{变量}` 组成。路由挂在 `<METHOD> /<context>/<path>`，这里是 `GET /eshop-catalog/listings/{id}`。
- **名字。** `name` 是路由在 Manifest 中的名字，是它在兼容检查中的身份，也是生成客户端的方法名；留空时取函数名。它是 lowerCamelCase。
- **错误码。** `errors` 列出路由拒绝时用的错误码（[见下文](#refusals-and-error-codes)）。
- **模块。** 函数属于领域模块，由编译器处理：模型处理器把路由连同请求体与应答的 schema 列入上下文的 Manifest，并生成它的绑定。

违反这些规则的路由会被编译器拒绝：函数不是 `suspend`、路径变量没有绑定参数、某个参数什么也没绑定、有两个请求体、两个参数取同一个查询参数名（用 `@RouteQuery(name)` 分别命名；查询参数可以与路径变量同名），或用了路由不能承载的类型。路由的参数在线路上、在 Manifest 中、在 OpenAPI 文档中都是每个名字每个位置一个：合并服务的 Manifest 时会拒绝把某个参数列出两次的片段（由较早的编译器或手工写成），在构建中以及节点启动时都是如此；`wow-generator` 也会拒绝这样的 Manifest，并点明路由和参数。

路由的路径位于它自己的上下文之下，即 `/<context>/<segment>…`，与上下文的命令、查询和作业共用这些路径，所以有些段已被占用。它的首段不能是上下文中某个聚合的名字，那是该聚合的路由的起点；在运行调度作业的上下文中也不能是 `schedule`，作业命令由 `POST /<context>/schedule/{id}/wow.schedule.<command>` 提供。在有聚合或调度作业的上下文中，首段须是字面值，不含 `{`、`*` 和 `?`：边缘层先挂载聚合和作业的路由，请求用它们的名字填入那里的模式时，这些路由可能先作答，所以 `kind` 取某个聚合名字时，`DELETE /<context>/{kind}/{id}` 会删除那个聚合。请给这样的路由一个属于它自己的首段，例如 `/<context>/by-kind/{kind}/{id}`。它的任何一段都不能是 `query` 或 `state`，也不能以 `wow.` 开头，这些由框架自己保留。合并服务的 Manifest 时会拒绝这样的路由，并点明路由及其路径：在构建中（`mergeWowManifest`），以及节点启动时。

同一个上下文与 HTTP 方法下，两条仅路径变量名不同的服务路由（如 `lookup/{id}` 与 `lookup/{key}`）会在合并 Manifest 时被作为冲突拒绝。两条因某一段一边是字面值、另一边是变量而重叠的路由（如 `lookup/latest` 与 `lookup/{id}`）允许合并；边缘层挂载上下文的服务路由时，按路径段从左到右由更具体到更宽泛排序——字面值排在变量之前——与路由名字无关。因此 `/<context>/lookup/latest` 会命中 `lookup/latest`，而 `/<context>/lookup/42` 会命中 `lookup/{id}`（`id = "42"`）。若两条路由在不同段上各自使用字面值与变量（如 `items/top/{id}` 与 `items/{category}/latest`），字面值出现更靠前的那条应答 `/<context>/items/top/latest`。

### 把实例交给宿主 {#give-the-host-its-instance}

生成的绑定在宿主依赖中该类的实例上调用函数：在 Spring Boot 宿主上，就是一个 bean。目录服务在自己的一个配置类中声明了它：

<!-- sample: examples/eshop/catalog/catalog-server/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/server/CatalogRoutes.kt#storefront -->

```kotlin
/** The storefront's service routes: their generated binding calls them on this bean. */
@Bean
fun storefront(): Storefront = Storefront()
```

节点启动时把 Manifest 中的每条路由绑定到它的处理函数；有路由没有处理函数，或有处理函数不对应路由，节点都不会启动。

每个提供该上下文的宿主都需要这个实例，不只是服务自己的服务器：类路径上有该领域模块的第二个应用或测试宿主，缺了它就无法启动，并以指明该类的 `MissingDependencyException` 失败（"No dependency of … Storefront to build the service routes of … Storefront"）。所以模块的第一条路由会改变它的每个宿主，它们要像服务器一样声明这个 bean。不提供该上下文的节点（`wow.contexts.include`、`wow.contexts.exclude`）不构建它的任何路由，也就不需要。

## 参数 {#parameters}

每个参数按种类绑定：

| 参数 | 绑定 |
| --- | --- |
| 以路径变量命名（`{categoryId}`） | 那段路径：`String`、`Int`、`Long`、`Double`、`Boolean` 或枚举；不可为空 |
| 标注 `@RouteQuery` | 同名（或 `@RouteQuery(name)` 所给名字）的查询参数，类型同上：参数可空时可选，否则必填 |
| `RouteCall` | 这次调用：已认证的调用方、调用所在的租户与作用域、请求 id，以及处理函数在那里以该调用方身份发送的命令和运行的查询 |
| 其余唯一的一个参数，用于 `POST`、`PUT` 或 `PATCH` | 请求体（[见下文](#bodies)） |

参数都没有默认值：绑定会传入每个参数，所以默认值会让编译失败，并说明应改写成什么。可选的查询参数声明为可空，由函数取默认值（`limit ?: 20`），接受 JSON `null` 的请求体也一样；路径变量和这次调用总会给出。

店面的类目列表接收一个路径变量、一个可选查询参数和这次调用：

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

- 处理函数看不到 HTTP 请求。`call.queries` 以调用方身份读取，所以路由只看得到调用方可见的（[查询快照](./queries)）；`call.commands` 以调用方身份发送（[调用其他服务](./calling-services)）。两者都在这次调用的租户与作用域中行事。`Wow-Scope` 指明另一个租户时，经 `call.queries` 读取租户固定为别的租户的类型，与查询路由一样被拒绝，答 `400 wow.query.malformed`，而不会在那个固定的租户里读取。这对服务自己的模型成立；对端的模型以不带目标的调用方读取，由对端自己的规则判定（[#7665](https://github.com/Ahoo-Wang/Wow/issues/7665)）。
- 可以跨作用域行事的调用方，像在命令路由上一样，在 `Wow-Scope` 中指定另一个租户或作用域；服务保留的目标，任何调用方都可以指定。`call.caller` 仍是在它自己租户与作用域中的调用方，`call.tenantId` 与 `call.scope` 是这次调用所在之处。处理函数经 `call.commands` 在那里发送的命令，把调用方记录为它的操作人，带它自己的租户，且在别处行事（[谁是调用方](../concepts/identity#who-the-caller-is)）；它能否在那里行事、平台租户对其他租户调用方的拒绝以及授权器，都针对调用方本身来判定，对本服务接纳的命令而言。自己指定目标（`targetScope`）的请求，替换它指定的租户和作用域；它未指定的仍是这次调用的。目标只属于这个调用方：`call.commands.of(another)` 以那个调用方的身份，在它自己的租户与作用域中发送。
- `call.caller` 说明谁在调用，而不是调用在哪里行事。拿到它的自有 `CommandClient` 或 `QueryApi`，即 `of(call.caller)`，在调用方自己的租户与作用域中行事，而不是在 `Wow-Scope` 的目标中：经 `call.commands` 发送，经 `call.queries` 读取。
- 调用以它的请求 ID（`Wow-Request-Id`，即 `call.requestId`）重试，它的命令也一样：经 `call.commands`（或 `call.commands.of(another)`）发送、未自带请求 ID 的命令，取一个推导出的 ID，推导自路由、调用的调用方、调用所在的租户与作用域、调用的请求 ID，以及该命令的目标（它的聚合与命令类型）和它在这次调用发往该目标的命令中的位置。用一次应答丢失的调用的请求 ID 再次调用路由（`retry: 'same-request'`），会以相同的 ID 发送相同的命令，每条命令都作为重复请求、以它首次的提交应答，而不会再次决策，即使其间另一个请求改变了聚合；首次调用未走到的命令只决策一次。这只在重试指定相同的目标时成立，见下一条。在请求中指定不同聚合的命令无论顺序如何都能区分，因此处理函数可以并发发送它们。发往同一聚合的同类型命令，以及请求中未指定聚合的同类型命令（由 body 指定聚合的命令、由转换器查找聚合的命令，或创建命令），只靠顺序区分，因此处理函数应按固定顺序、逐条发送这些命令，如同决策函数发送它的调用：若顺序改变，一条会以另一条的提交应答，或者在另一聚合上被拒绝 `409 wow.command.request-id-reused`。重试无论 body 如何都以首次提交应答，所以依赖处理函数读取结果的命令，按它首次决策时的样子应答；重复请求也只应答给仍可修改该聚合的调用方。处理函数自己指定的请求 ID 优先。没有 subject 的调用方（例如匿名调用方）无法与其他调用方区分：它的命令取新的 ID，重试会再次决策。以 user 模式（`mode: user`）发往对等服务的命令也取新的 ID，因为对等服务的公共端口拒绝来自调用方的框架 ID：需要重试去重的路由以 service 模式调用对等服务，或自己指定请求 ID。交给路由的自有 `CommandClient`，只有经 Wow 的客户端发送时才会取到推导出的 ID（[#8973](https://github.com/Ahoo-Wang/Wow/issues/8973)）。处理函数本身在重试时会再次运行，因此除了经 `call.commands` 发出的命令之外，其他任何外部效果都必须以 `call.requestId` 保持幂等。
- **只有指定相同的目标，重试才是重复请求。** 每个请求都必须指定它在首次调用中指定的聚合，或者同样不指定聚合，并且发送同一命令类型。否则重试会取另一个推导出的 ID，并再次提交，在任何存储上都是如此（[#10899](https://github.com/Ahoo-Wang/Wow/issues/10899)）：重试时查询找到了另一个目标，就在两个聚合上提交；首次调用不带聚合 ID 而创建了一个聚合，重试时查询又找到了它，就在同一个聚合上提交两次。有两种办法让重试仍是重复请求：
  - 按重试时仍然相同的内容查找目标，无论谁可能改变它，例如调用方给出的 ID。仅仅调用本身不改变它还不够：另一个请求（例如结账）可能在重试之前改变查询找到的内容。
  - 对本服务准入的命令，或[以 service 模式经 HTTP](./calling-services) 发往对等服务的命令，把目标交给 `CommandTransformer` 查找：发送命令时不指定聚合 ID（[`@Unaddressed`](../reference/annotations#unaddressed) 命令可以这样发送），无论转换器现在找到哪里，重试都取相同的请求 ID，准入便以它首次的提交应答，但须符合[转换器的规则](./rejections#reject-in-a-transformer)。经对等服务的命令主题发送的命令不运行转换器：不带聚合 ID 时，不创建聚合的命令被拒绝 `400 wow.command.malformed`，创建命令则得到一个新的聚合。
- 路径变量或查询参数读不成它的类型，或请求体读不成路由的请求，答以 `400 wow.route.malformed`，其 violation 指明那个参数（请求体为 `body`）。缺少必填查询参数也这样答复。

## 请求体 {#bodies}

`POST`、`PUT` 或 `PATCH` 路由把唯一一个不属于其他种类的参数当作请求体。报价读取购物篮的各行：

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

请求体和应答一样，是一个自己的类，或这样一个类的 `List`、`Set` 或 `Collection`；映射、标量、裸 `JsonNode` 或流（`Flow`、`Publisher`）会让编译失败。可空的请求体（`QuoteRequest?`）接受 JSON `null`；非空的请求体拒绝它，答以 `400 wow.route.malformed`。把这些类和命令一起放在 api 模块（`ProductListing`、`QuoteRequest` 和 `Quote` 在 `eshop-catalog-api` 中），Manifest 才带上它们的 schema，同伴服务也才拿得到它们。Jackson 的 `ObjectNode`（`tools.jackson.databind`），即任意形状的 JSON 对象，用于转发一个不归自己的请求体的路由，例如另一个服务的命令；你自己的路由用类，契约才有类型。Jackson 2 的树（`com.fasterxml.jackson.databind`）无论作请求体、元素还是应答都会让编译失败：Wow 的 JSON 是 Jackson 3 的，它把这种树写成由其 getter 组成的 bean，而不是它所持有的 JSON。

请求体是 JSON，按命令请求体的读法读取（[JSON 值](../reference/json-values)）；请求不是路由能读的请求时，路由在处理函数运行之前答复：以 `application/json` 或 `application/<name>+json` 之外的类型发送或不带 `Content-Type` 的请求体答以 `415`，某个属性给了两次或给了请求类没有的属性的请求体答以 `400 wow.route.malformed`，`Accept` 不接受 JSON 的请求答以 `406`。不接收请求体的路由只检查 `Accept`。

## 应答 {#answers}

函数的返回类型就是路由的应答：

| 函数返回 | 路由答复 | Manifest 写明 |
| --- | --- | --- |
| 一个类，或这样一个类的 `List`、`Set`、`Collection` | `200`，值以 JSON 返回 | 它的 `response` schema |
| `Unit` | `204 No Content` | 没有 `response` |
| 可空类型（`ProductListing?`） | `200` 带值；为 `null` 时 `204 No Content` | 它的 `response` schema 与 `responseOptional: true` |

店面的 `listing` 对未发布的商品（草稿或已下架）答 `204`，对调用方看不到的 id 也是如此。路由的客户端把 `204` 读作没有值：生成的 TypeScript 方法解析为 `undefined`（[见下文](#the-generated-typescript-client)）。

服务路由的应答按处理函数返回的样子直接写出：Wow 不会按它的应答 schema 对它脱敏，即使返回类型带有 `@Sensitive`（它仍会作为 `x-wow-sensitive` 出现在 Manifest 和 OpenAPI 文档中）。Wow 脱敏的是它为调用方从存储中读取的数据，因此处理函数经 `call.queries` 读到的值已经脱敏；返回自己构造或从别处读来数据的处理函数，要自己负责遮蔽或省去敏感值（[脱敏止步之处](./queries#where-masking-stops)）。

## 拒绝与错误码 {#refusals-and-error-codes}

处理函数抛出 `RouteRefusal` 来拒绝一次调用，带上错误码、展示给调用方的消息，以及可选的 `extensions`（problem 会把它们写成自己的成员）。错误码是模块的 `@ErrorCode` 常量，且是上下文的完整错误码：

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

- **完整错误码。** 本地名（不含点）会用拒绝它的聚合来限定，而路由不属于任何聚合：路由的错误码写成 `<context>.<code>`，像这里一样声明在聚合之外（[拒绝与错误码](./rejections#declare-the-codes)）。
- **列出它们。** `@ServiceRoute(errors)` 列出路由拒绝时用的每个错误码：Manifest、OpenAPI 文档和客户端从这里读出路由的拒绝。服务合并后的 Manifest 拒绝列出了上下文未声明的错误码。处理函数抛出了路由未列出的错误码，照样答复，节点记录一次日志。
- **答复。** 拒绝答以该错误码的 RFC 9457 problem，状态码取其 `@ErrorCode(status)`；上下文没有为它声明状态码时为 `422`。店面的 `limit=0` 答 `400 eshop-catalog.limit-out-of-range`。
- **转发的答复。** 处理函数放行的 `WowProblemException`，即它调用另一个服务得到的答复，原样带着状态码、错误码与结果传出。回答的是那个服务前面的网关时，错误码是 `http.<状态码>`，不管网关自己给了什么码。

## 谁可以调用 {#who-may-call-it}

边缘层像接纳查询的调用方一样接纳路由的调用方：认证请求，采用它可以在 `Wow-Scope` 中指定的作用域，再询问节点的各个 `ServiceRouteAuthorizer`，第一个拒绝就是答复。一个也没有注册时，每个已认证的调用方都可以调用该上下文的路由。在公共端口上，带 `Wow-Call`（服务的同步调用）的请求被拒绝，答 `403 wow.auth.forbidden`。CoSec 把路由命名为 `<context>:<route>`（[保护部署](../operate/security#where-cosec-decides)）。

## Manifest 怎样描述它 {#what-the-manifest-says}

Manifest 中上下文的 `routes` 列出每条路由（[Manifest 参考](../reference/manifest#serviceroute)）：

| 字段 | 内容 |
| --- | --- |
| `name` | 路由的名字 |
| `route` | 方法与完整路径：`GET /eshop-catalog/listings/{id}` |
| `parameters` | 每个路径变量和查询参数：`name`、读取位置（`in`）、schema，以及是否 `required` |
| `request` | 请求体的 schema；没有请求体时没有 |
| `response` | 应答的 schema；`Unit` 时没有 |
| `responseOptional` | 应答可能缺席（`null` 答 `204`）时为 `true` |
| `errors` | 路由拒绝时用的错误码 |
| `description` | 函数的 KDoc |
| `deprecated` | 函数标注 `@Deprecated` 时为 `true` |

兼容检查按名字把路由与基线比较（[Manifest 与兼容](./manifest)）：

| 变化 | 属于 |
| --- | --- |
| 新增路由、新增可选查询参数、新增或不再列出某个错误码、应答改为必有、参数接受得更多（数字放宽、枚举新增取值） | 增量 |
| 删除路由、改变方法或路径、参数改为必填或接受得更少、新增必填参数、查询参数改名、路径变量改名（按名字填路径的客户端与 OpenAPI 文档都用它的名字）、路径变量互换位置 | 破坏性 |
| 新增或删除请求体或应答；请求体接受得更少、应答可能写出更多 | 破坏性 |
| 应答改为可选：期待请求体的读者可能拿到 `204` | 破坏性 |

## OpenAPI 文档怎样描述它 {#what-the-openapi-document-says}

`GET /wow/openapi` 把每条路由描述为其路径与方法上的一个操作（[OpenAPI 与 springdoc](./openapi)）：

- `operationId` 为 `<context>.<name>`（`eshop-catalog.listing`），上下文为它的 tag，名字为 summary，KDoc 为 description。
- 参数是各路径变量和查询参数及其 schema，然后是路由读取的请求头：`Wow-Scope`（调用所在的范围）、`Wow-Request-Id`（调用的请求 id）和宿主的空间请求头（`Wow-Space`，在 CoSec 宿主上是 `CoSec-Space-Id`）。`requestBody` 为必填，其 schema 是请求体的。
- 应答为带应答 schema 的 `200`；`responseOptional` 的路由在 `200` 旁还有 `204`，没有应答的路由只有 `204`。它列出框架对路由的答复：`400`（`wow.route.malformed`，以及公共端口在任何路由上都会拒绝的请求所得的 `wow.request.malformed`）、`401`、`403` 和 `406`，带请求体的路由还有 `413` 和 `415`。它还列出 `errors` 中每个错误码的状态码，只带该错误码。类目列表的 `400` 列出 `wow.route.malformed`、`wow.request.malformed` 与 `eshop-catalog.limit-out-of-range`，报价的 `409` 列出 `eshop-catalog.not-on-sale`，任何路由都不列出其他路由或命令的错误码。`@ErrorCode` 未声明状态码的错误码为 `422`。`x-wow-route.errors` 也是路由自己的错误码。

## 生成的 TypeScript 客户端 {#the-generated-typescript-client}

`wow-generator` 把上下文的路由写进 `routes.ts`：类 `<Context>Routes`，每条路由一个方法，`<Context>Client` 以 `routes` 持有它（[生成客户端](../typescript/generate)）。目录服务的是 `EshopCatalogRoutes`：`listing(id)` 答 `Promise<ProductListing | undefined>`，`categoryListings(categoryId, query?)` 以对象接收查询参数，`quote(body)` 接收请求体。eShop 的 Web 应用这样调用：

<!-- sample: examples/eshop/web/src/shop/storefront.test.ts#listing -->

```ts
const mug = await catalog.routes.listing("mug");
const draft = await catalog.routes.listing("draft");
```

答以 `204` 的 `draft` 为 `undefined`。拒绝以 problem 拒绝 Promise，即带状态码与错误码的 `WowProblemError`：

<!-- sample: examples/eshop/web/src/shop/storefront.test.ts#refusal -->

```ts
const refused = catalog.routes.categoryListings("mugs", { limit: 0 });
await expect(refused).rejects.toMatchObject({
  status: 400,
  code: "eshop-catalog.limit-out-of-range",
});
```

请求体或应答中的 `BigDecimal` 读成文本，与生成客户端的其他地方一样：`ProductListing.price` 是 `string`。

每个生成的方法（以及 `ServiceRoutes.call`）最后一个参数都是 `ServiceRouteOptions`，包含 `requestId`（`Wow-Request-Id`）。未提供时，客户端生成一个 UUIDv7（`newRequestId`）并在任何失败时记住它，因此 `requestIdOf(error)` 与 `WowProblemError.requestId` 会交回发出的请求 ID；收到 `retry: 'same-request'` 的调用方可以用 `{ requestId: requestIdOf(error) }` 重试该方法。

## 测试路由 {#test-a-route}

测试处理函数，就用测试 DSL 构建的调用去调用它（`routeCall` 像路由那样拒绝路由会拒绝的调用方与请求 id）：`wow-test` 的 `routeCall(caller, target, queries, commands, requestId)`。除非 `target`（`TargetScope`）给出别处，它在调用方的租户与作用域中行事（调用方无权指定该目标时，构建调用即被拒绝，`403 wow.auth.forbidden`，与路由拒绝请求相同），并以调用方的身份发送命令；处理函数若读取或发送了测试未提供的东西，就会失败并说明要提供什么。查询是尚未选定调用方的查询侧，这次调用像节点一样，以它的调用方身份、在它的租户与作用域中向其查询：可以是一个真实的查询侧，背后是内存中的快照（`wow-test-query` 的 `memoryQueries`），命令可以是 `answeringCommandClient { call -> … }`，它应答每个请求并把请求记入 `calls`（[测试](./testing#service-routes)）。：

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

`StorefrontTest` 给它 `memoryQueries { snapshot(productModel(), "mug", ProductCreated(...), ProductPublished) }`，这次调用以它的调用方身份、在它的租户与作用域中向其查询，于是每件商品的状态就是它自己的事件构建出的状态，再断言每条路由的应答与拒绝。`CatalogEndToEndTest` 在启动的服务上经 HTTP 调用这些路由：`204`、商品列表项与 `400` problem。
