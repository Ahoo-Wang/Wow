---
title: 编写聚合
description: 编写聚合的命令、命令函数和状态；在决定中使用领域服务、创建聚合、附加结果、预留键和定时命令。
outline: deep
---

# 编写聚合

聚合是做出决定的单位：它一次接收一条命令，查看自己的状态，决定发生哪些事件。本页以 eShop 的订单为例写一个聚合。背后的模型见[决定与演化](../concepts/programming-model)。

## 代码放在哪里 {#where-the-code-goes}

一个聚合跨越它所在上下文的两个模块：

| 模块 | 包含 | 由谁读取 |
| --- | --- | --- |
| `*-api` | 命令和事件，普通的数据类 | 服务本身，以及发送它的命令或读取它的事件的每个对端 |
| `*-domain` | 根类及其状态类 | 只有服务本身 |

编译器在构建期读取领域模块，生成聚合的模型、它的绑定以及它那部分 Manifest。运行时不扫描任何东西。

## 编写命令 {#write-the-commands}

命令是 api 模块里的一个数据类。它承载调用方要求的内容，从不承载调用方是谁：租户、所有者和空间来自调用方，期望版本来自 `If-Match`。聚合 ID 来自路由或发送命令的 Saga，除非命令体本身已经指明了聚合（[在命令体中指明聚合](#name-the-aggregate-in-the-body)）。

<!-- sample: examples/eshop/ordering/ordering-api/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/api/order/OrderCommands.kt#submit-order -->

```kotlin
/**
 * Submits an order of [items]. The basket context sends it when its buyer checks out, with no order id: the ordering
 * numbers the order it creates. The order belongs to the buyer: a saga's command carries the scope of the basket it is
 * derived from, whose owner is its buyer, and the order takes its owner from the command that creates it. An order has
 * items, each valid ([OrderItem]'s constraints): the gateway checks that before the order decides.
 */
@CreateAggregate
@Summary("Submit an order")
data class SubmitOrder(
    @field:NotEmpty @field:Valid val items: List<OrderItem>,
)
```

`@Summary` 为命令提供一行摘要：它是命令的 schema 在 Manifest 和 OpenAPI 文档中的 `title`。不带数据的命令是一个 `data object`，例如 `ShipOrder`。

命令类没有类型参数。命令体只按它的类读取，在端点上和每一跳都是如此，所以 `Wrap<String>` 和 `Wrap<Money>` 会是同一条命令，命令体到达时类型参数已经丢失。构建会拒绝接收这种类的命令函数（直接接收或以 `Command<Wrap<String>>` 接收），以及带类型参数的 `@MountedCommand` 类，并要求每种载荷类型各用一个命令类。命令类继承一个绑定了类型参数的泛型基类或接口，或者持有泛型类型的属性（`List<OrderItem>`），都没有问题。

### 检查它的形状 {#check-its-shape}

只关乎命令本身的规则，例如数量为正、名称不为空白、订单有条目，是命令类上的 Jakarta Bean Validation 约束，用 Kotlin 的 `@field:` 目标：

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

网关在聚合决定之前检查它接收的每条命令的约束：来自路由、进程内 `CommandClient`、Saga、定时器或另一个上下文的命令都一样。违反约束时回答 `wow.command.invalid`（400），problem 列出每个违反项的属性路径（`items[0].quantity`）、约束（`positive`，即注解在线上的名字）和消息。被拒绝的定时器命令就是该定时器被拒绝的命令：连同违反项记入日志，不会被决定，也不再重试。已经提交的命令以同一个请求 ID 再次发来，而约束如今不再放行它（例如其中的日期已经过去）时，不会被拒绝（转给对端上下文的命令与分片定时作业除外）：由那次提交作为重复来答复。属性标注 `@field:Valid` 时检查嵌套的值，`SubmitOrder` 的条目就是这样。api 模块依赖 `jakarta.validation:jakarta.validation-api`，服务需要一个 Bean Validation 实现（[托管在 Spring Boot 上](./spring-boot#what-the-class-path-decides)）。

约束是命令契约的一部分。它们是 Manifest 和 OpenAPI 文档中命令 schema 的校验关键字（`quantity` 是 `{"type": "integer", "format": "int32", "exclusiveMinimum": 0}`），生成的客户端或 Swagger UI 在发送之前就能看到它们。收紧一个约束，例如提高最小值，是破坏性改变（[Manifest 与兼容](./manifest#the-compatibility-check)）。

需要聚合状态、调用方或跨字段不变量的规则留在命令函数里，作为带错误码的拒绝（[拒绝与错误码](./rejections)），如下面订单对总数量的守卫。

命令能否创建它的聚合，由它的类决定：

| 命令类 | 何时被接受 |
| --- | --- |
| `@CreateAggregate` | 聚合尚不存在；否则 `wow.aggregate.exists` |
| `@AllowCreate` | 无论聚合是否存在 |
| 两者都没有 | 聚合已存在；否则 `wow.aggregate.not-found` |

每条命令的路由是 `POST /<context>/<aggregate>/{id}/<command>`，命令名采用 kebab case，与 Manifest 列出的路由一致：`POST /eshop-ordering/order/{id}/submit-order`。创建命令还提供不带 `{id}` 的路由，由服务端为聚合分配 ID。准入会先查找同一个请求 ID 已经创建过的聚合并复用它的 ID，所以同一个创建发两次只会创建一个聚合。ID 即所有者 ID 的聚合（每个所有者一个）的每条命令也都提供不带 `{id}` 的路由，指调用方自己的聚合，并且不生成 ID（[每个所有者一个聚合](./ownership#one-aggregate-per-owner)）。

### 为字段写文档 {#document-its-fields}

`@Summary` 和 `@Description` 为字段写文档，与为类写文档一样。标在属性上，`@Summary` 是该属性的 schema 在 Manifest 中的 `title`，`@Description` 是它的 `description`；标在类上，它们是类型的。两者互不替代，没写的那个就不出现：

<!-- sample: examples/eshop/basket/basket-api/src/main/kotlin/me/ahoo/wow/example/eshop/basket/api/basket/BasketCommands.kt#change-quantity -->

```kotlin
/** Changes the quantity of [productId] in the basket to [quantity]. */
@Summary("Change an item's quantity")
data class ChangeBasketItemQuantity(
    @Summary("Product")
    @Description("The id of the product whose quantity changes; it is in the basket.")
    val productId: String,
    @Summary("Quantity")
    @field:Positive val quantity: Int,
)
```

于是命令的 schema 中有 `"productId": {"type": "string", "title": "Product", "description": "The id of the product whose quantity changes; it is in the basket."}`。生成的 TypeScript 客户端把两者写成该属性的文档注释，OpenAPI 文档在命令的组件中带上它们，对端从契约生成的状态视图把状态的写成 KDoc。状态属性的文字还会到达查询模型的描述符，成为字段的 `title` 与 `description`。

这两个注解可以标在 Kotlin 属性上（在构造函数或类体中声明的，或计算属性），也可以标在它的字段上（`@field:Summary`）。属性自身未声明摘要或描述时，会按字段各自继承它所实现的接口或父类中最近的同名属性/getter 上的声明（具体类优先于直接父类/接口，直接接口优先于父接口）。类型有名字的属性，自己的文字写在对该类型的引用旁边，类型的文字留在类型上。文字不是契约的一部分：改动摘要或描述，对[兼容检查](./manifest#the-compatibility-check)不是变更，也不改变任何状态的指纹。

用 swagger 为类写过文档的服务，这些文字可以保留。类或属性上没有 `@Summary` 时，它上面的 `io.swagger.v3.oas.annotations.media.Schema` 的 `title` 被读作它的摘要；没有 `@Description` 时，`@Schema` 的 `description` 被读作它的描述。属性和类型的 schema 如此，命令、事件和聚合在 Manifest 中的描述也如此：它紧跟在 `@Description` 之后，先于 KDoc。同一个类或属性上，Wow 自己的注解优先；空白的值等于没有值。

`@Schema` 的其他内容一概不读：它的 `name`、`hidden`、`requiredMode`、`nullable`、`type`、`format`、各种界限、`defaultValue`、示例和 `deprecated` 不改变任何 schema，schema 的名字、是否必填和形状仍是 Jackson 写出的、Kotlin 类型说明的；其他 swagger 注解也都不读。在 Kotlin 属性上，能看到的写法有 `@get:Schema`、`@field:Schema`、构造函数属性上不带目标的 `@Schema`（Kotlin 把它放在构造函数的参数上，等同 `@param:Schema`）、类体属性上不带目标的 `@Schema`（在它的字段上）；计算属性用 `@get:Schema`。`@set:Schema` 和 `@setparam:Schema` 看不到；具体属性自身未提供时，会继承所实现接口或父类属性上的 `@get:Schema`。在库的 Java 类型中，字段、getter 和 record 的组件上的都能看到。Wow 为此不需要任何 swagger 制品：没有它的构建不受影响。

### 在命令体中指明聚合 {#name-the-aggregate-in-the-body}

有些命令的业务数据里本来就有它的聚合 ID：一次补货指明要给哪个商品的库存补货。在这个属性上标注 `@AggregateId`，命令体就指明了聚合，发送方不必再另给 ID：

<!-- sample: fragment -->

```kotlin
@AllowCreate
@Summary("Restock a product")
data class RestockProduct(
    @AggregateId val productId: String,
    @field:Positive val quantity: Int,
)
```

这样的命令只提供 `POST /<context>/<aggregate>/<command>` 一条路由，不带 `{id}`，作用于命令体指明的聚合。Saga 用 `body.toCommandRequest()` 发送它，客户端发送时也不带 ID。发往另一个上下文的这类命令进入该上下文的命令主题时按聚合分区，同一个聚合的命令因此保持顺序。准入在授权之前读取命令体，所以策略看到的仍是聚合 `<aggregate>/<id>`。该聚合的生命周期命令保留带 `{id}` 的路由。

| 属性 | 承载 |
| --- | --- |
| 有字段或构造参数的 `String` | ID，即命令体里的值 |
| 计算属性 `String`，如 `val stockId: String get() = "$warehouseId-$sku"` | 由其他字段算出的 ID：只发送那些字段的发送方可以不带它，由服务算出 |
| 可创建聚合的命令上的 `String?` | ID；为 null 时交给服务端分配，与任何不指明 ID 的创建一样，重试沿用第一次的 ID |

准入会检查这个 ID：空白的 ID 是 `wow.command.malformed`（400），[ID 规则](../reference/http#aggregate-ids)拒绝的 ID 也是；在命令体之外又指明了另一个聚合的请求（例如 Kotlin 客户端的 `wait(body, to = ref)`）同样是 `wow.command.malformed`。指明同一个聚合的请求会被接受。

这个属性由命令类或它实现的接口声明，是 public 或 internal，并且没有 `@JsonIgnore`，因为 Wow 从节点写出的命令体中读取 ID，计算出的 ID 则按 Wow 的 JSON 写出命令的方式从命令中读取。存储的 ID 在每个发送方的命令体里，只写的 ID（`@JsonProperty(access = WRITE_ONLY)`）也在：每个节点都从命令体中读取它，任何读取都不会返回它，定时会拒绝它，就像拒绝任何只写值一样（[Manifest](./manifest#the-compatibility-check)）。计算出的 ID 不在节点写出的命令体里，这种命令体恰好包含命令的类读取的内容（[JSON 值](../reference/json-values)）：命令的 ref 携带它，服务由命令算出它。在 Kotlin 属性上，标记要放在属性本身：`@get:AggregateId` 无法编译，因为这个注解不适用于 getter；节点写出的命令体和 Wow 的 JSON 都不写出这个 ID 时，生成 Manifest 会失败并指明该命令：这由 Jackson 决定，构建在类已加载时询问这两个写出方，所以属性任一访问器上的 `@JsonIgnore`（setter 上的也算）、捆绑了 Jackson 注解的注解里的 `@JsonIgnore`，以及 `@JsonIgnoreProperties` 中列出的名字都算在内，而命令用 `@JsonIgnore(false)` 改回的标记不算。计算出的 `val` 同样可以标：发送方只发送计算 ID 所用的那些属性时，可以不带 ID，命令会由这些属性算出它。一条命令只有一个属性指明聚合。编译器拒绝把它用在 `@Unaddressed` 命令或挂载命令上（它们的聚合由转换器找到），也拒绝用在 ID 即所有者 ID 的聚合上。接收这类命令的 `CommandTransformer` 会让服务在启动时失败。

Wow 10 只按 `@AggregateId` 从命令体取得命令的聚合，从不按属性名推断。因此，命令有 `String` 类型、名为 `id` 的属性却没有 `@AggregateId`，而它本可以指明聚合时，无论命令在哪里编译（包括上下文的 api 模块），编译器都会报告它。这个 `id` 可以是存储的或计算的，可以是命令自己的、超类的，也可以来自接口，例如 9.x 的 `Identifier.id`。由于 9.x 是从命令对象读取这个 `id` 的，报告也涵盖 Wow 的 JSON 不写出的（`@JsonIgnore`）或私有的 `id`，并指出这个 `id` 来自哪里、是什么使它无法标注。

对创建聚合的命令（`@CreateAggregate` 或 `@AllowCreate`），这个报告是编译错误：创建命令不带 ID 发送时（例如 Saga 用 `body.toCommandRequest()` 发送），会得到生成的 ID，无论它的 `id` 是什么，都会成为一个新聚合。其他命令不带 ID 发送时会在发送处被拒绝，错误码为 `wow.command.malformed`（"`<command>` needs an aggregate id."）：由网关拒绝；Saga 或定时器发出的命令则由目标的准入拒绝，Saga 的 `@OnRejected` 处理器会收到这个拒绝。所以对它们，报告是一个更早说明这一点的警告。如果这个 `id` 指明的是聚合，就给它标注 `@AggregateId`：命令体指明聚合的 9.x 命令都需要这样做；如果它还不是 Wow 的 JSON 写出的公开属性，先把它改成这样。如果 9.x 从路径绑定它，它只是重复了路由：删掉它，改读 `command.ref.id`（[命令体承载什么](../migrate/source#what-a-command-body-holds)）。指明其他东西的 `id` 保留不动，用 `@Suppress("UnmarkedAggregateId")` 说明这一点：标在命令类上；命令类在另一个模块中编译时（例如上下文的 api 模块，它的 `@Suppress` 到不了领域模块的编译），标在它的命令函数上。标在函数上是编译错误；用作命令的库中 Java record 标在它的组件上。

### 只在内部受理的命令 {#keep-a-command-internal}

有些命令记录的是服务自己的流程得出的结果，而不是客户端的请求：支付网关的答复、定时器的判定、只由 Saga 走的一步。在命令类上标注 `@InternalCommand`，公开端口就不受理它：

<!-- sample: examples/eshop/payment/payment-api/src/main/kotlin/me/ahoo/wow/example/eshop/payment/api/payment/PaymentCommands.kt#internal -->

```kotlin
/**
 * Records that the gateway approved the payment, under its [transactionId]. The gateway saga sends it, and only it:
 * the command is internal, so the public port serves no route of it, and a client cannot confirm a payment the gateway
 * never charged.
 */
@InternalCommand
@Summary("Confirm a payment")
data class ConfirmPayment(
    val transactionId: String,
)
```

内部命令只由平台发送：本服务的 Saga 与定时器、进程内的 `CommandClient`，以及别的服务经内部端口的调用；后者与任何命令一样，受 [`wow.callers.<service>.commands`](../reference/configuration#wow-callers-service) 的许可约束（[调用其他服务](./calling-services)）。这份列表只收窄它点名了领域命令的服务：其他服务，包括只点名了系统命令（`wow.*`）的，可以发送每一条领域命令，内部命令也不例外，所以挡住其他调用方的是内部端口外面的网络（[关闭内部端口](../operate/security#close-the-internal-port)）。Manifest 把它记为 `"internal": true`，路由与同类命令一样照写，内部端口按相同路径受理。公开端口不挂这些路由：在公开端口请求 `POST /eshop-payment/payment/{id}/confirm-payment` 答 `404`，与任何未知路径的 problem 相同，不透露这条命令存在。公开端口的 OpenAPI 文档与 `wow-generator` 生成的客户端都不含这条命令，也不含只有它用到的类型。内部端口受理的每次调用仍由命令授权器裁决。

404 让探测分不清内部命令与未知路径。Manifest 与列出其他命令一样列出它，并标注 `"internal": true`：内部端口把 Manifest 提供给集群中的服务，Saga 的 `derives` 与等待链也指向这条命令；公开端口只为公开其契约的部署在 `GET /wow/manifest` 上提供它，即设置 [`wow.http.manifest.enabled: true`](../reference/configuration#wow-http-manifest)（默认关闭）。

eShop 的 `ConfirmPayment` 与 `FailPayment` 是内部命令：网关 Saga 用它们记录网关的答复；买家若能发送 `ConfirmPayment`，就能不付款而完成支付。把公开命令改为内部会删去它的公开路由，兼容检查把它报告为破坏；把内部命令改为公开则增加路由，是加法（[Manifest 与兼容性](./manifest#the-compatibility-check)）。系统命令（包括生命周期命令）从不是内部命令。

## 编写根 {#write-the-root}

根是一个标注了 `@AggregateRoot`、由它的状态构造的类。它的命令函数做出决定：每个函数接收一条命令，返回它的决定。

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

编译器找出每个标注 `@OnCommand` 或名为 `onCommand` 的非私有函数。第一个参数是命令；返回值是决定：

| 返回 | 含义 |
| --- | --- |
| `Decision.events(e1, e2, …)` | 这些事件，作为一条事件流一起追加 |
| `Decision.NoOp` | 命令被接受但什么都不改变；不写入任何东西 |
| `Decision.reject(code, message)` | 命令被拒绝；不写入任何东西，调用方拿到错误码（[拒绝与错误码](./rejections)） |
| 一个事件，或一个事件列表 | 这些事件 |
| `Unit`、`null` 或空列表 | 什么都不改变 |

第一个参数指明一个命令类：内核按它读到的命令的类找到命令函数，这个类从不是密封类型、接口或抽象类，而开放的（非 final）具体类会让它的子类无人处理。所以接收密封类型、接口、抽象类或开放（非 final）类的命令函数，例如对密封的 `CartCommand` 写 `fun onCommand(command: CartCommand)`，会让构建失败，并写明密封类型的各个命令，或提示把该类改成 final。为每个命令类写一个函数；共用代码的函数调用聚合根的一个私有函数。演化函数仍可接收密封的事件类型，因为事件不是路由，但它的具体事件类同样必须是 final；每个命令都是一条路由，有自己的名称和创建方式。以代码写成的模型在构建时守同一条规则：对接口、抽象类（密封与否）、开放（非 final）类、`Any` 或 `Command<X>` 调用 `decide` 或 `evolve`，为没有 `evolve` 的类声明 `upgrade`，以及 `include` 或 `exclude` 写了模型不决定的类的命令后钩子，会以写明该类的 `IllegalArgumentException` 失败。

处理函数属于它的模型，编译器不会在别处绑定它。标注了 `@OnCommand`、`@AfterCommand` 或 `@OnSourcing`、却不是聚合根或其状态之成员的函数，会让构建失败，并写明它和它应在的类：文件顶层的函数、局部函数或扩展函数，或者别的类、对象或处理器里的函数。标注了 `@OnEvent`、`@OnSchedule`、`@OnRejected` 或 `@OnCommitted`、却不是处理器之成员的函数也一样；在聚合根上，构建会写明它是聚合根，以及这个函数应在 `@Projection`、`@Reactor` 或 `@Saga` 类里。一个函数只是它的聚合的一个处理函数：按注解（它自己的，或它所覆盖的函数的）或按名称，同时是命令函数、命令后钩子和演化函数中两种的函数，会让构建失败，并写明该函数和这两者；把它写成两个函数。根由状态构造时，状态上名为 `onCommand` 或 `afterCommand` 的非私有函数，或者根上名为 `onSourcing` 的非私有函数，也会让构建失败，并写明它和它应在的类：命令函数和命令后钩子只在根上读取，演化函数只在状态上读取。正确的类也有的函数，例如继承了状态的根从状态继承来的演化函数，在那里绑定。抽象类、密封类或接口里的函数留给继承它们的类，那些类可能声明在别的模块里；开放类里的聚合处理函数也一样。枚举里的处理器处理函数则不留给任何类：没有类能继承枚举，所以声明了这类函数的枚举会让构建失败。开放类里的处理器处理函数则不然：既非 final 也非抽象、又声明了这类函数的类会被当作处理器读取，没有 `@Projection`、`@Reactor` 或 `@Saga` 就会让构建失败。它若是处理器的基类，就把它改成抽象类；它若本身就是处理器，就给它加上注解。加了处理器种类注解的基类自己也是一个处理器：它的处理函数接收的每个事件，除了继承它的每个处理器各处理一次，它自己还会再处理一次。

返回 `Decision` 的函数没有告诉编译器它能产生哪些事件，所以要在 `@OnCommand(produces = [...])` 里列出它们。Manifest 会发布这份列表。返回类型本身已经指明事件的函数，例如返回某个事件类或它们的密封类型，不必重复列出。

返回 `Decision`（或 `Any`、类型参数）且没有列出 `produces` 的函数可以编译，但会得到一条警告：它的事件不在 Manifest 中，所以内核无法拒绝它本不该产生的事件，客户端和对端也不知道它会提交什么。把这些事件列在 `produces` 里。只拒绝或什么都不改变的函数没有事件可列；在它上面写 `@Suppress("UnlistedEvents")` 表明这一点并消除警告。从库中继承的命令函数，在继承它的模块里不会被警告：由它的作者列出它产生的事件。

返回类型是接口或抽象类、又不是密封的，会导致编译错误。这样的函数返回的是几个实现中的一个，而这个类型说不出是哪几个。改为把它们列出来：把这个类型改成以这些事件为子类的密封接口，直接返回事件类本身，或者返回 `Decision` 并写上 `produces`。元素类型（`List<OrderEvent>`）和密封类型的子类也适用同样的规则。

聚合以根类名的 snake case 命名（`Order` 是 `order`，`ViewPreferences` 是 `view_preferences`），或者用 `@Name` 指定。无论哪一种，名字都是一个字母后接字母、数字、`_` 和 `-`（`[A-Za-z][A-Za-z0-9_-]*`），这是模型里每个名字共守的一条规则：聚合、命令、事件、处理器和处理函数的名字都是如此。名字是主题、路由和 `Wow-Wait` 一跳中的一段，生成的契约也从它取标识符，所以编译器在声明处拒绝其他写法，不论它是 `@Name` 写的，还是取自类自己的名字；类名取不出名字时，用 `@Name` 给它一个。每个上下文都保留 `schedule` 和 `snapshot`（不区分 ASCII 大小写），用于其内置作业聚合与快照重建聚合，因此编译器和 Manifest 合并器在任何上下文中都会拒绝把它们用作聚合名；遇到同名聚合根类时，用 `@Name` 指定别的名字。聚合名还是其存储名的一段，如 `wow_snapshot__<context>__<aggregate>`，转为小写并把 `-` 读作 `_`。所以它不含连续两个 `_` 或 `-`，否则会被读作连接各段的 `__`；同一上下文里的两个聚合也不能折成同一段（`Order-Item` 与 `order_item`）。编译器在声明处拒绝这两种情况，读取 Manifest 时同样拒绝。

## 读取准入后的命令 {#read-the-admitted-command}

需要准入从请求中得知的信息的命令函数，接收 `Command<X>` 而不是 `X`：

| 成员 | 包含 |
| --- | --- |
| `body` | 命令 `X` |
| `ref` | 聚合：它的上下文、名字、租户和 ID |
| `scope` | 调用方的所有者和空间，按聚合的所有权保留：租户级聚合（`Ownership.TENANT`）看不到所有者；ID 即所有者 ID 的聚合，对派生的命令或没有所有者的命令，以自己的 ID 作为所有者 |
| `headers` | 宿主保留的请求事实（`wow.http.request-facts`），例如调用的应用 |
| `causation`、`operator` | 命令所属的链，以及它以谁的名义记录 |

记录提交来源应用的反馈表单读取请求事实：

<!-- sample: fragment -->

```kotlin
fun onCommand(command: Command<SubmitFeedback>): FeedbackSubmitted =
    FeedbackSubmitted(command.body.text, app = command.headers["app_id"])
```

函数不必检查调用方能否接触这个聚合：内核根据作用域或聚合的访问策略检查它（[内核检查什么](./ownership#what-the-kernel-checks)）。每个所有者只有一个的聚合，例如购物车，以所有者的 ID 为 ID（[每个所有者一个聚合](./ownership#one-aggregate-per-owner)）。

## 使用领域服务 {#take-domain-services}

命令之后的参数是领域服务，或者 `DecideScope`。服务会成为生成的模型的一个参数，宿主在构建模型时绑定一次：取应用中该类型唯一的 Bean，或者它的 primary Bean。在参数上写 `@DependencyName("…")` 则取这个名字的 Bean，于是同一类型的两个参数可以取两个不同的 Bean。

订单把它的支付策略作为服务接收，并在库存确认后用 `DecideScope` 为自己定时取消：

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/Order.kt#confirm-stock -->

```kotlin
/**
 * Confirms one product. A confirmation the order does not wait for changes nothing: one read again from the
 * stock stream, or one that arrives after another product's shortage cancelled the order (that reservation is
 * released when the inventory hears of the cancellation).
 */
// Decision: the last confirmation produces two events, the item's and the order's.
@OnCommand(
    produces = [OrderStockItemConfirmed::class, OrderStockConfirmed::class],
    schedules = [CancelOrder::class],
)
fun onCommand(command: ConfirmOrderStock, paymentPolicy: PaymentPolicy, scope: DecideScope): Decision {
    val waiting = state.status == OrderStatus.AWAITING_VALIDATION &&
        command.productId in state.products() &&
        command.productId !in state.confirmedProducts
    if (!waiting) {
        return Decision.NoOp
    }
    val confirmed = OrderStockItemConfirmed(command.productId)
    if (state.confirmedProducts + command.productId != state.products()) {
        return Decision.events(confirmed)
    }
    scope.schedule(
        PAYMENT_GRACE_PERIOD,
        ScheduleRule.after(paymentPolicy.gracePeriod),
        CancelOrder(PAYMENT_TIMEOUT)
    )
    return Decision.events(confirmed, OrderStockConfirmed)
}
```

服务可以做 I/O。会阻塞线程的函数，例如调用 JDBC 的函数，要标注 `@Blocking`，它会在虚拟线程上运行。函数也可以是 `suspend`，或者返回 Reactor 的 `Mono`，这需要类路径上有 `wow-reactor`。

做 I/O 的决策函数及其 after 钩子（`suspend`、`@Blocking`，或返回 Reactor 类型的）合计最多运行 `wow.executor.decide-timeout`（2 分钟），每次尝试各自计算：版本冲突后再次决策的命令重新开始计时。超过之后它们被结束，命令以 `wow.command.decide-timeout`（504）应答，没有任何追加，于是这个聚合之后的命令得以执行。`@Blocking` 的函数会被中断其线程，节点停止时同样会中断：阻塞在中断能到达之处的调用（套接字的读、JDBC 语句）会抛出异常。处在 JDBC 事务中间时，中断会关闭连接的套接字：语句失败，事务不会提交，连接池丢弃这个连接。中断还会关闭调用正在使用的 `FileChannel`，所以以这种方式打开文件的嵌入式数据库（例如 H2）会对所有使用者关闭。不响应中断或取消的调用（监视器、`Lock.lock`、从不挂起的代码）会一直占住这个聚合，直到它返回。存储在它自己的时限处停止的语句、用完了时间的查询（`wow.query.timeout`，进程内的或来自对端的），以及函数用 `withTimeout` 限定而没有按时应答的调用，也以同样的方式应答；函数发出的命令中用完了时间的等待（`wow.wait.timeout`）则不是，因为那条命令可能已经提交，它像任何失败一样使命令失败（`wow.command.failed`）。这个应答说的是什么都没有提交，而不是什么都没有发生：决策对其他系统发出的调用可能已经完成，所以这样的调用每次都要是同一个调用，这也是版本冲突后的重试所要求的（[拒绝与错误码](./rejections)）。决策本就需要运行更久的聚合类型设置自己的 `wow.aggregates.[<context>.<aggregate>].decide-timeout`，或设为 `0` 表示不限。不做 I/O 的决策函数（普通函数）不受这个上限约束。

### 查询读取端 {#query-the-read-side}

命令函数需要聚合状态以外的信息时，例如它引用的账户是否存在，就把节点的读取 API 作为服务接收：`QueryApi`，或者用于受信读取的 `NodeQueryApi`。两者都在 `wow-api`（`me.ahoo.wow.api.read`）里，领域模块不需要别的依赖，宿主会把节点自己的读取 API 交给模型。如果调用方已经知道这个事实，就把它放进命令（用 `CommandTransformer`，或由发送命令的 Saga 放入）：读取会在每次版本冲突后的重试中再跑一遍，而且读到的内容可能在事件追加之前就变了。

以命令记录下来的调用方身份读取，即 `scope.command.recordedCaller`：聚合的租户、命令的所有者和空间，以及它的操作员。读取能看到的，就是这个调用方在命令所在的租户和作用域里能看到的；操作员从别的租户到这里行事时也是如此。不是终端用户发出的命令（定时器的、作业的或服务自己的命令）记录下来的调用方不带主体，因为它的操作员 id 属于框架保留的主体（[安全](../operate/security)）：它以命令所在租户和作用域里的匿名调用方读取，读取对端时也是如此。不应受任何策略限制的读取，对服务自己的模型用 `trusted()`（见下文），对对端的模型用服务自己的身份 `Caller.ofService`：

<!-- sample: fragment -->

```kotlin
@OnCommand
suspend fun onCommand(command: LendBook, queries: QueryApi, scope: DecideScope): BookLent {
    queries.of(scope.command.recordedCaller).snapshots<AccountState>().state(command.accountId)
        ?: reject("library.book.no-account", "No account ${command.accountId}.")
    return BookLent(command.accountId)
}
```

记录下来的调用方没有角色、策略或声明，也从不是服务身份。同一条命令，不论是从请求接纳的、由 Saga 派生的、从命令主题取来的，还是版本冲突后重新决策的，决策读到的都必须相同，而这几种情况下都相同的只有命令记录下来的东西。读取角色或声明的读取授权器什么也看不到，要求某个角色的授权器会拒绝这次读取。

不应受任何策略限制的读取，接收 `NodeQueryApi` 并用 `trusted()` 读取。

::: warning 受信读取跨越租户
`trusted()` 读取所有租户。在有多个租户的服务里，函数要自己按命令的租户过滤，如示例所示。
:::

<!-- sample: fragment -->

```kotlin
@OnCommand
suspend fun onCommand(command: LendBook, queries: NodeQueryApi, scope: DecideScope): BookLent {
    val lent = queries.trusted().snapshots<BookState>().count(
        countQuery {
            filter {
                tenantId(scope.command.ref.tenantId)
                "state.account" eq command.accountId
            }
        },
    )
    if (lent.count >= MAX_BOOKS) {
        reject("library.book.too-many", "Account ${command.accountId} has $MAX_BOOKS books.")
    }
    return BookLent(command.accountId)
}
```

**读取端跟随日志。** 快照在每次提交之后写入，而不是随提交一起写入，所以命令函数或 Saga 里的查询，可能看不到片刻之前的写入，比如某个 Saga 刚刚改过的聚合。要为此而设计：某行缺失或过期会让命令被拒绝时，让调用方重试这种拒绝，或者由发送方在命令里带上检查所需的事实。函数收到的聚合自身状态总是最新的。

读取失败时，命令以 `wow.command.failed`（500）失败，与任何意外异常一样。读取端拒绝的读取，以及代码写错的读取（例如没有聚合使用的状态类），都是如此：过错在代码，不在调用方。在聚合规格里，把 `memoryQueries { snapshots(...) }` 作为 `QueryApi` 交给模型工厂（[测试](./testing)）。

## 向内核要更多东西 {#ask-the-kernel-for-more}

`DecideScope` 是一次决定除了事件之外还能向内核要的东西：

| 成员 | 作用 |
| --- | --- |
| `command` | 正在决定的命令，类型为 `Command<*>` |
| `now` | 这次决定在节点时钟上的时间（纪元毫秒）：它的事件被记录的提交时间。用它而不是系统时钟计算截止时间或过期时间，测试就能设定它（[测试](./testing#arrange-and-act)） |
| `ids` | 节点的 ID 生成器，用于决定需要的 ID |
| `putResult(key, value)` | 往事件追加之后给调用方的回答里加一个值。它不存储：重复的请求不会再得到它 |
| `reject(code, message)` | 用一个错误码拒绝命令，可以附带用于 problem 的 `extensions`（[拒绝](./rejections#reject-with-a-code)） |
| `reserve(namespace, key)` | 为这个聚合预留一个唯一键，例如用户名；被另一个聚合持有时返回 `false`。`ReservationTenancy` 参数扩大它的范围（[唯一键](./unique-keys#reserve-a-key)） |
| `release(namespace, key)` | 在事件追加之后，释放这个聚合持有的一个键；使用预留它时的 `ReservationTenancy` |
| `onAppendFailure { … }` | 在确定事件没有追加时，撤销一个外部动作（[见下文](#undo-an-outside-act)） |
| `attemptKey()` | 只属于本次尝试的键，别的尝试与重试都不会用到，每次调用都是新的：本次尝试会撤销的外部动作的键，即 Wow 调用的请求 ID 或第三方的幂等键（[见下文](#undo-an-outside-act)） |
| `afterAppend { … }` | 事件追加之后运行；失败只记日志，不抛出（[见下文](#undo-an-outside-act)） |
| `schedule(key, rule, command, target)` | 定时一条命令，发往这个聚合，除非 `target` 指定了另一个。它与事件一起写入，要么都写入，要么都不写 |
| `cancelSchedule(key)` | 取消这个聚合在 `key` 下保持的定时 |

决定可以通过 `putResult` 把它算出的值（比如一个报价）回答给调用方；调用方从结果的 `results` 里读取，这里是 `{"cost": 4.50}`：

<!-- sample: fragment -->

```kotlin
fun onCommand(command: QuoteShipping, scope: DecideScope): ShippingQuoted {
    val cost = rates.costOf(state.weight, command.destination)
    scope.putResult("cost", cost)
    return ShippingQuoted(command.destination, cost)
}
```

命令创建的东西最好按它的聚合 ID 查找，重复的请求也会再次得到它。eShop 的结账不回答订单 ID：订单由 ordering 编号（`SO-261031-42`），等到订单提交（`committed(eshop-ordering)`）的结账，从这一跳的聚合 ID 读到订单号（[Saga](./sagas#call-another-context-synchronously)）。

定时命令的函数要在 `@OnCommand(schedules = [...])` 里声明命令的类，就像订单对 `CancelOrder::class` 做的那样：编译器读不到函数体里的调用，而 Manifest 按完整类型名列出它们。

## 撤销对外部的操作 {#undo-an-outside-act}

决策可能在事件追加之前就对聚合之外做了事：预授权一张卡，在另一个系统里占一个座位，给另一个上下文发一条命令。`onAppendFailure` 登记怎样撤销这件事，内核在确知事件没有追加时执行它。会被撤销的动作以本次尝试为键，用 `attemptKey()`：

<!-- sample: fragment -->

```kotlin
@OnCommand
suspend fun onCommand(command: PayOrder, scope: DecideScope): Decision {
    val authorization = payments.authorize(state.totalAmount, key = scope.attemptKey())
    scope.onAppendFailure { payments.void(authorization) }
    return Decision.events(OrderPaid(authorization.id))
}
```

外部动作分两种，各有各的键：

- **会被撤销的动作**用 `attemptKey()`，即别的尝试与重试都不会用到的键，如上例；Wow 的调用把它作为请求 ID（`CommandRequest.requestId = scope.attemptKey()`）。补偿执行之后，下一次尝试（版本冲突之后）或调用方对该请求的重试（被拒绝之后）会以新的键再做一次。若以命令为键，即命令的 `requestId` 或 Wow 客户端推导的 ID，下一次尝试就会重复刚被撤销的请求，而对重复的键回答第一次结果的系统，会把已撤销的东西（作废的预授权）交回来。
- **保留下来的动作**不会被撤销，以命令为键。Wow 客户端默认如此：它从正在决定的命令的聚合类型和租户、它的请求 ID 和调用的顺序推导所发每条命令的请求 ID，所以下一次尝试发出的是同样的请求。其中不含聚合 ID：准入每次处理不带 ID 的创建命令时都会给它一个新 ID，调用方的重试、命令主题再次投递的副本或再次处理的 Saga 派生创建命令发出的也是同样的请求，目标把它们当作重复来回答（[拒绝](./rejections#remote-calls-in-a-decide-function)）。这样的调用在每次尝试中都必须是同一个调用。下一次尝试基于更新的状态决定，在同一位置发出了另一个目标、命令类型或命令体时，命令失败（`wow.command.failed`），并指出是哪个调用，而不是拿第一次调用的提交来回答。另一个节点在两次尝试之间提交，即调用方无法避免的竞争，于是让命令失败，而不是基于另一个调用的回答提交。可能变化的调用应当被撤销并使用 `attemptKey()`，或者带上自己的业务请求 ID（`CommandRequest.requestId`）。

以下情况会执行补偿：

- 决策拒绝了命令（[三种方式](./rejections)中的任意一种），或者什么也不追加（`Decision.NoOp`）；
- 决策函数抛出异常；
- 追加遇到版本冲突。每次尝试先撤销自己做的事，命令再基于更新后的状态重新决定；
- 存储拒绝了追加，或者以确定没有写入的方式失败；
- 追加时发现这个请求已经由另一次尝试提交。

追加结果未知时不执行。内核会先读取这次追加本应占用的版本；只有仍然无法判断时，才回答 `wow.command.unknown`，此时事件可能已经提交。与聚合中排在它前面的命令一起追加的命令，如果前面某条命令的结果仍然未知，就随它一起回答未知，不再读取，因为刚才那次读取已经失败或什么也没读到。进程崩溃时也无法执行。所以，命令丢失后不能留下的外部操作，还需要自己的清理手段：外部系统里的过期机制，或者读取日志的对账。以 `attemptKey()` 为键的动作，会在这样的命令被重试时以新的键再做一次，而第一次做的仍然留着，直到那次清理。

- **顺序。** 补偿按登记的逆序逐个执行，每个都会等待完成，调用方已经离开时也一样。没有超时：卡住的补偿会挡住这个聚合的命令，所以要给它的调用设上限。
- **失败。** 一个补偿失败不会阻止其余的补偿。失败会被记日志，或附加到它所撤销的那个失败上，命令的应答不变。
- **两次。** 基于已落后于日志的缓存状态被拒绝、或未作改变的命令会重新决定，第一次尝试先被补偿。以 `attemptKey()` 为键的动作于是做了、撤销、再做一次；保留下来的动作以同一个键再发一次，被当作重复来回答。
- **预留的键。** `reserve` 会登记自己的补偿：确定事件没有追加时，放弃这次尝试的持有，而这个聚合原本就持有的键继续持有。一次尝试预留和释放的键随它追加的事件一起记录，由内置的 `wow.reservation` 订阅按日志确认和释放，所以结果未知、或进程在追加之后崩溃，都不会丢掉任何一个。内核在追加之后也会立刻释放，这样被释放的键马上就空闲。只有没有任何已追加条目写明的持有，才会在 30 秒后过期，由这个键的下一次预留取得：进程在追加之前崩溃了，或者决定预留后又释放了这个键，进程在追加之后、放弃这次持有之前崩溃了。

在领域测试中，`whenConflicted` 对内核制造版本冲突，`expectCompensated` 和 `expectContended` 检查补偿与冲突耗尽（[准备与执行](./testing#arrange-and-act)、[断言](./testing#expect)）。

`afterAppend` 是另一面：事件追加之后、应答调用方之前，按登记顺序执行。重复请求不执行，任何没有追加的结果也不执行，拒绝也不执行，即使是提交了事件的拒绝：那时执行的是补偿。失败只记日志，事件仍然已提交。订阅可能在它结束之前就看到这次提交；进程在两者之间崩溃，它就被跳过。所以它适合可以丢失的工作，例如预热缓存。必须跟随每次提交的工作应放在反应器或 Saga 中，由它们读取已提交的事件。

## 编写状态 {#write-the-state}

状态类为每个事件提供一个演化函数，标注 `@OnSourcing` 或名为 `onSourcing`。演化函数应用一个事件：它不接收服务，也不做 I/O。

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderState.kt#sourcing -->

```kotlin
fun onSourcing(event: OrderSubmitted) {
    items = event.items
    totalAmount = event.items.fold(BigDecimal.ZERO) { total, item ->
        total + item.unitPrice.multiply(BigDecimal(item.quantity))
    }
    status = OrderStatus.SUBMITTED
}
```

- 聚合能产生的每个事件都需要一个演化函数，即使它什么都不改变。
- 原地修改状态的演化函数不返回任何东西。返回状态类型的演化函数则返回新的状态，用于不可变状态。内核会丢弃其他任何返回值，所以构建会拒绝它将丢失的返回：可空的状态、状态的子类（内核存储状态后按状态自己的类读回）以及状态的超类型，例如它实现的接口。请把返回类型声明为状态类型。`Any` 和 `Any?` 仍视为原地修改，因为它们是 `= attributes.put(key, value)` 这类修改型表达式体的类型；以 `Any` 返回的新状态会被丢弃。
- 在第一个事件之前就给每个属性一个值。内核按状态的原样序列化它，用于快照和发布的事件流。
- 没有 setter 的 `val` 属性，从快照或查询返回的状态读回时会写入它的字段：状态边执行边填充的集合或映射（`val items = sortedSetOf<String>()`、`MutableList` 或 `MutableMap`）和构造时设定的值都是如此。计算属性（背后没有字段的 getter）只写出，不读回。所以状态填充的集合要放在这样的 `val` 中，而不是放在私有字段上、由自己的 getter 暴露（`val items: List<Item> get() = lines`）：后者读不回，内核会回放聚合的日志，而不是加载它的快照。
- 状态及其事件不持有 Wow 查询协议的类型（`me.ahoo.wow.api.query`：过滤条件、排序、投影、字段）。它们是随 Wow 演进的传输类型，构建会拒绝持有它们的状态或事件，并给出路径：改持应用自己的类型（例如字段名列表），在执行查询时再据此构建查询。命令或查询可以自由持有它们。
- 状态、它的根和它的事件没有类型参数。事件日志、快照和 Manifest 只按类来命名它们，一个名字、一份 schema，所以类型参数在读回时丢失：回放出来的 `Envelope<Money>` 里会是一个 Map，而决策时它是 `Money`。构建会对每个类只报一次地拒绝：接收这种事件的演化函数（直接接收、经由 sealed 类型，或以 `Envelope<*>` 接收）、接收它的处理函数，以及带类型参数的状态或根，并要求每种载荷类型各用一个类。状态、根或事件继承一个绑定了类型参数的泛型基类（wow-models 的 `Tree` 和 `TreeState`），带类型参数、但子类都不带的 sealed 父类型，以及泛型类型的属性，都没有问题。
- 命令函数从不修改状态，只读取它。测试 DSL 比较每次决定前后的状态，若有改变就让测试失败。
- 标注 `@Access` 的成员是聚合的访问属性之一，聚合的访问策略用调用方的声明比较它（[声明访问属性](./ownership#declare-access-attributes)）。

### 构造初始状态 {#construct-the-initial-state}

生成的模型在聚合的第一个事件之前，用状态类属于以下四种形状之一的构造函数构建它的状态：Kotlin 类的主构造函数属于其中之一时用它，否则在生成的模型能调用、且属于其中之一的构造函数中，用参数最少的那个。没有构造函数属于这四种形状的状态，编译器会拒绝：

| 构造函数 | 状态怎样构建 |
| --- | --- |
| `()` | 不带参数。推荐这种：聚合的 id 与租户在它的 ref 和事件流里，不在状态里 |
| 参数全部有默认值 | 不带参数：每个参数保留它的默认值 |
| `(id: String)`，没有默认值 | 带上聚合的 id |
| `(id: String, tenantId: String)`，没有默认值 | 带上聚合的 id 与它的租户 |

- id 与租户按位置传入，与参数叫什么名字无关。
- 有默认值的参数收不到 id：`(id: String = "")` 是参数全部有默认值的构造函数，状态从 `""` 开始。要让状态收到 id，就不要给 `id` 默认值。只有领域离开 id 无法工作时才接收它。
- 两个 `String` 参数中只有一个有默认值的构造函数，如 `(id: String, nickname: String = "")`，不属于这些形状：按位置传入时，`nickname` 会收到租户 id。请给两个参数都加默认值。两个 `String` 参数都没有默认值的构造函数会收到 id 与租户 id，无论第二个参数叫什么名字。
- 自身就是状态、旁边没有状态类的聚合根，也这样构建。

### 读取提交 {#read-the-commit}

演化函数可以在事件之后再接收该事件所属的提交：一个 `EventStream`，带有日志记录的提交时间、操作人、版本和命令的 ID。内核在决定时和重放时（从日志，或从快照及其后的事件流）给出同一个提交，所以之后重建的状态是同一个状态。要保存时间的状态从提交读取它，绝不从时钟读取：

<!-- sample: fragment -->

```kotlin
fun onSourcing(event: OrderPaid, commit: EventStream) {
    paidAt = commit.commitTime
    paidBy = commit.operator?.id
}
```

- 不可变状态以同样的方式接收它：`fun onSourcing(event: OrderPaid, commit: EventStream): OrderState`。
- 以代码编写模型时，写作 `evolve<OrderPaid> { event, commit -> … }` 或 `evolveTo<OrderPaid> { state, event, commit -> … }`。
- 提交时间就是这次决定的 `scope.now`：决定据此计算的截止时间与状态读到的时间一致。
- 从 9.x 导入的历史把每条流的创建时间和操作人保留为其提交的提交时间和操作人（[迁移](../migrate/source#events-and-state)）。

### 不读时钟 {#read-no-clock}

状态不读时钟，也不读随机源，属性里不读，演化函数里也不读。内核在每个节点上、每次重启后、从每个快照出发，都会从日志重建状态，还会为快照和发布流写出状态：时钟在每一次都给出各自的值，于是同一份日志得出不同的状态。时间来自事件或提交（`commit.commitTime`，[见上文](#read-the-commit)）；随机值或 ID 在决定时选定（`scope.ids`），由事件携带。由时间算出的属性（比如 `isExpired`）属于读取方：状态保存截止时间，读取方用自己的时钟与它比较。

规格会让这类读取失败。每条提交了事件的命令之后，等 JVM 的时钟走过之后，规格从日志重建状态；状态的 JSON 若不是命令留下的那个，测试失败，并指出是哪个属性（[测试](./testing#expect)）。读取精确到毫秒或更细的时钟，或读取随机源，无论在属性里还是在演化函数里，每次运行都会失败。读取日期或截到分钟的时间，以及与截止时间的比较，只在跨过各自的边界时才不同，而规格几乎不会跨过：下面的 detekt 规则拒绝这些。节点不做这些检查。

领域模块可以在构建时用 detekt 的 `ForbiddenMethodCall` 和 `ForbiddenImport` 规则拒绝这些调用，写在它的 detekt 配置里：

```yaml
style:
  ForbiddenMethodCall:
    active: true
    methods:
      - value: 'java.lang.System.currentTimeMillis'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.lang.System.nanoTime'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.Instant.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.LocalDate.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.LocalDateTime.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.LocalTime.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.OffsetDateTime.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.ZonedDateTime.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.YearMonth.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.Year.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.Clock.systemUTC'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.time.Clock.systemDefaultZone'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'kotlin.time.Clock.System.now'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.util.Date.<init>()'
        reason: 'A state reads no clock: the time comes from the event or the commit.'
      - value: 'java.util.UUID.randomUUID'
        reason: 'A state reads no random source: the event carries the value.'
      - value: 'kotlin.uuid.Uuid.Companion.random'
        reason: 'A state reads no random source: the event carries the value.'
      - value: 'java.lang.Math.random'
        reason: 'A state reads no random source: the event carries the value.'
      - value: 'java.util.Random.<init>()'
        reason: 'A state reads no random source: the event carries the value.'
      - value: 'java.util.concurrent.ThreadLocalRandom.current'
        reason: 'A state reads no random source: the event carries the value.'
  ForbiddenImport:
    active: true
    imports:
      - value: 'kotlin.random.Random'
        reason: 'A state reads no random source: the event carries the value.'
```

- `ForbiddenMethodCall` 需要类型解析：它在 `detektMain` 中运行（detekt 1.23），普通的 `detekt` 任务会跳过它。
- 它覆盖整个模块，命令函数也在内，命令函数同样从 `scope.now` 取时间、从 `scope.ids` 取 ID。确实需要的调用加上 `@Suppress("ForbiddenMethodCall")`，或用 `includes` 把规则收窄到状态类所在的文件。
- 它只看到模块自己的调用：经由另一个模块中的辅助函数读取时钟，或传入一个 `Clock`，都能通过。

## 在每条命令之后运行代码 {#run-code-after-every-command}

标注 `@AfterCommand` 或名为 `afterCommand` 的函数，在它适用的命令函数之后运行：`include` 里的命令函数，`include` 为空时是全部，再减去 `exclude` 里的。它看到的是命令函数看到的那个状态，返回事件，这些事件在同一条流里追加在命令自己的事件之后。命令被拒绝时它不运行。它自己也可以拒绝命令，与命令函数一样（`scope.reject(...)`，或抛出的拒绝）：命令随之被拒绝，它的事件一条都不写，本次尝试的 `onAppendFailure` 补偿照常运行。它失败时整条命令失败，什么都不写。

## 生命周期命令 {#lifecycle-commands}

每个聚合还处理 `me.ahoo.wow.api.lifecycle` 中的四条系统命令：`DeleteAggregate`、`RestoreAggregate`、`TransferOwner` 和 `TransferSpace`。它们改变的是聚合的元数据，而不是它的状态；已删除的聚合拒绝除 `RestoreAggregate`、`CancelSchedule` 和函数标有 `@OnCommand(onDeleted = true)` 的命令之外的每条命令。不会带来任何改变的命令是空操作：恢复一个未删除的聚合，把它转给它已有的所有者或空间。你自己的函数返回的生命周期事件也是如此：在未删除的聚合上返回 `AggregateRestored`，或在已删除的聚合上返回 `AggregateDeleted`，这个事件会从决策中去掉、永远不会提交；去掉后没有事件的决策即为未改变，并像任何未改变的决策一样放弃它预留的键。`@AggregateRoot(lifecycle = [...])` 可以收窄这份列表；空列表则一条都不启用。所有者固定的聚合，默认列表不含 `TransferOwner`：属于租户的聚合（`ownership = Ownership.TENANT`）没有所有者可转，ID 即所有者 ID 的聚合（`idSource = AggregateIdSource.OWNER`）又改不了所有者。在这两种聚合上把 `TransferOwner` 列进 `lifecycle`，编译器会拒绝（[所有权与访问](./ownership)）。

## 测试 {#test-it}

用 `aggregateSpec` 测试每个命令函数：给定这些事件，执行这条命令，期望得到这些事件和这个状态。做法见[测试领域代码](./testing)。

## 下一步 {#next}

- [拒绝与错误码](./rejections)：声明命令被拒绝时用的错误码。
- [编写 Saga](./sagas)：从聚合的决定派生命令。
- [从其他系统导入](./importing)：创建在别处已经存在的聚合，取它们在那里创建的时间。
