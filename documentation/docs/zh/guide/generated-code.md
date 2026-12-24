---
title: 编译器生成什么
description: 编译器为领域模块写出的模型工厂、处理器处理函数、查询字段常量、绑定索引和 Manifest 片段，以及它为 api 模块写出的契约代码。
outline: deep
---

# 编译器生成什么

Wow 编译器是一个 KSP 处理器。它在构建时读取领域模块中带注解的类，在它们旁边的 `build/generated/ksp/main/` 中写出 Kotlin 源码和资源。服务运行时不靠扫描或反射寻找任何东西：宿主加载编译器写出的内容。编译器无法绑定的模型会让构建失败，消息会指出是哪个函数、违反了哪条规则。本页列出它写了什么，以及每一部分在哪里使用。

对 eShop 的 ordering 领域模块，编译器写出的文件中有：

```text
build/generated/ksp/main/
├── kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/
│   ├── EshopOrderingDomainModelProvider.kt    the binding index
│   ├── OrderModel.kt                          fun orderModel(context, paymentPolicy, configure)
│   ├── OrderProcessSagaSubscriptions.kt       fun orderProcessSagaHandlers(services… | dependencies)
│   └── OrderStateProperties.kt                the state's query fields
└── resources/META-INF/
    ├── services/me.ahoo.wow.kernel.ModelProvider
    └── wow/manifest/eshop-ordering-domain.json    the Manifest fragment
```

## 模型工厂 {#model-factories}

每个聚合根得到一个以它命名的函数 `<root>Model`，首字母小写：`Order` 得到 `orderModel`。它的参数依次是上下文（默认为模块所在的上下文）、命令函数接收的每个领域服务各一个，然后是一个可选的、作用于模型构建器的 `configure` 块。测试直接用它构建模型：`orderModel(paymentPolicy = PaymentPolicy(30.minutes))`。宿主则从应用的 Bean 传入服务。与它并列的 `<Root>Model`（`OrderModel`）持有聚合的 `CONTEXT`、`NAME` 与 `TYPE`，供看不到自己契约的领域模块使用。

## 处理器处理函数 {#processor-handlers}

每个 `@Saga`、`@Projection` 或 `@Reactor` 类得到 `<processor>Handlers(services…)`，以命名参数接收构造函数的服务；以及 `<processor>Handlers(dependencies)`，从宿主的 `Dependencies` 中查找这些服务：`OrderProcessSaga` 得到 `orderProcessSagaHandlers`。两者都构建一次处理器，为每个处理函数返回一个绑定，名为 `<processor>.<function>`，并附上 Saga 的 `@OnRejected` 和 `@OnCommitted` 处理函数。处理器用其源码确定的构造函数构建：Kotlin 主构造函数；否则是唯一的 public 构造函数；否则是唯一的非 private 构造函数；源码无法据此确定构造函数的处理器会让构建失败，例如有两个 public 构造函数且没有主构造函数的处理器。该构造函数的每个参数都是宿主提供的服务，带默认值的参数也是如此：默认值只服务于自行构造处理器的代码，例如测试。处理器测试把假实现作为服务传入（`orderSummaryProjectionHandlers(summaries = …)`，[测试领域代码](./testing)）；缺少依赖时，错误会指出正在构建的处理器或模型。

## 查询字段 {#query-fields}

模块的类路径上有 `wow-query-api` 时，每个状态得到 `<State>Properties`：快照查询能指明的每条路径一个 `QueryField` 常量，例如 `state.price` 对应 `ProductStateProperties.STATE__PRICE`，与 `SnapshotProperties` 中的系统字段放在一起（[查询快照](./queries#write-a-query-in-kotlin)）。编译器在类存在之前读取它们，所以路径只走进它能肯定 Jackson 按普通 bean 写出的类，其余地方都止于属性，属性保留自己的常量：少一个常量，查询只是少了带类型的名字，路径的文本照样能用；而一个指明 Jackson 不写出的路径的常量会让构建停止。普通 bean 是应用的类或普通接口，不是枚举、`object`、抽象类、密封类、值类、密封接口，也不是在自身上用 `@JsonSubTypes` 列出两个或更多子类型的类型，状态的 schema 把后者描述为这些类的各个备选（[Manifest 与兼容](./manifest#a-type-written-by-a-custom-serializer)）。它的超类型里没有 Jackson 另行写出的类型，按类型关系而不是包名判断：集合、映射、文本（`CharSequence`）、数字、日期，或 Jackson 的树（`JsonNode`，例如 `ObjectNode` 或继承它的类，Jackson 按它持有的 JSON 写出）。它、它的超类型与成员上也没有编译器不读的注解，无论是否捆绑在别的注解里（`@JacksonAnnotationsInside`），例如类上的 `@JsonValue`、`@JsonFormat`、`@JsonSerialize`，或把属性包进一层的类型标识。只列出一个子类型的普通接口或开放类被描述为那一个类，所以它的属性之下有该类型自己各属性的常量。以任何集合形态持有元素的属性，列表、集合、`SortedSet`、`Deque`、数组或声明为 `Iterable` 的属性，也会得到其元素的字段，在它的 `elementMatch { }` 内指明，除非某个注解把这个集合另行写出。属性自己的注解改变其值的写法时（`@JsonFormat`、`@JsonSerialize`、类型标识、`@JsonIdentityReference`），它有自己的常量，其下没有；注解以编译器看不出的方式隐藏或改名的属性（`@JsonUnwrapped`、setter 上的名字，包括 Java bean 的 `setCity`，或 Jackson 可能链接、也可能不链接到它的构造函数参数上的名字：另一个构造函数、工厂函数、子类的参数，或写出子类时超类以 `@param:` 标注的参数，`@get:JvmName`、`@get:JvmSynthetic`、`@get:java.beans.Transient`），Jackson 读取却不写出的属性（`@JsonProperty(access = WRITE_ONLY)`，标在 setter 上也算；生成 Manifest 会拒绝状态上的这种属性，因为它的快照不会保存它，见 [Manifest](./manifest)），以及类型标了 `@JsonIgnoreType` 的属性，没有常量；字段为 transient 的属性（`@Transient`、Java 的 `transient`）也没有。类的 `Sequence` 是指明该属性的编译错误：Jackson 把它的元素读回为映射，所以请用 `List` 或 `Set` 持有它们。

编译器把 Jackson 另行写出的类（例如由某个模块的序列化器写出）当成了普通 bean 时，在模块的构建里把它声明为查询叶子，写它的二进制名，或像 `schemaOverrides` 那样写它的某个属性。它的路径随即止于那里，Wow 的 JSON 写出和读入的内容都不变：`wow { queryLeaves.add("com.example.Audience") }`，或 `queryLeaves.add("com.example.Order#extra")`。模块在 `wow { schemaOverrides }` 里声明了 schema 的类或属性，也是查询叶子。

有两种形态的常量没有任何设置能找回，因为编译器无法得知 Jackson 为它们写出的路径：标了 `@JsonUnwrapped` 的属性没有常量，它的类的属性也没有，Jackson 以它们自己的名字把它们写在外层对象的属性之间；列出两个或更多子类型（`@JsonSubTypes`）的状态类完全没有常量，它的 schema 是这些类的备选项。查询用文本指明这样的路径：被展开的地址的 `city` 写作 `"state.city" eq "Paris"`，或自己定义一个常量 `QueryField.of<String>("state.note")`。

这些常量按编译器读到的 Jackson 标记生成：属性、它的 getter 或 setter 上的 `@JsonIgnore`（setter 上的只在没有访问器带有 Jackson 据以得出名字的标记时才算，例如 `@JsonProperty`、`@JsonGetter`、`@JsonFormat`、`@JsonSerialize`，否则 Jackson 只丢弃这个 setter），或捆绑了它的注解（`@JacksonAnnotationsInside`）里的，沿属性覆盖的声明取最近的那个（所以 `@JsonIgnore(false)` 能改回继承来的标记），以及类上的 `@JsonIgnoreProperties` 与 `@JsonNaming`，类上没有时取最近的超类型上的，顺序与 Jackson 找到它们的顺序相同：先接口（深度优先），后超类。生成 Manifest 时会在类已加载的情况下把它们与状态的 schema 对照，schema 就是 Jackson 写出的内容：schema 里没有其路径的常量会让构建失败，因为指明它的每个查询都会被拒绝。失败信息指明状态、常量、路径，以及 Wow 的 JSON 为何不写出这条路径，并给出与该原因相符的改法和它对 JSON 的影响：Jackson 不按其属性写成对象的类，声明为查询叶子；由自己的序列化器写出的属性，在属性处声明查询叶子（`<class>#<property>`）；被改名的属性，标上它写出的名字；它不写出的属性，Jackson 读取它时让 Wow 的 JSON 写出它，因为状态的快照不保存别的值；Jackson 不读取它时标记 `@JsonIgnore`，标在声明该属性的类里编译器读取标记的地方；类的成员都不叫这个名字时，把该类声明为查询叶子。改法用二进制名指明类，与 `queryLeaves` 的键一致，嵌套类的 `$` 写作 `\$`，这是 Kotlin 或 Groovy 构建脚本的字符串读取它的方式。any-getter 取代其位置的那个属性，在编译器与 Jackson 读法一致的写法下不生成常量：`@JsonAnyGetter` 标在属性的 getter 或字段上、Java bean 的 getter 上，或与该属性同名的函数上，无论直接标注、标在它覆盖的声明上，还是放在捆绑注解里；较少见的写法（一个类里同时有字段与方法的 any-getter、在标了标记的超类字段之上重新声明的属性、改了名而自身即是访问器的字段、覆盖两个超类型的声明而标记在编译器不沿的那一条上的成员、直接的停用标记旁边跟着一个捆绑注解）要么让构建失败并指明 any-getter 是原因，要么构建通过、却少了 Jackson 写出的属性的常量，所以请把 `@JsonAnyGetter` 直接标在属性的 getter 上（`@get:JsonAnyGetter`），或标在不与任何属性同名的函数上。schema 里有、却没有常量指明的路径（因编译器读不到的东西而缺失，例如 mix-in、映射器的命名策略）照样能构建，查询用它的文本指明它：`"state.code" eq "c-1"`，或 `QueryField.of<String>("state.code")`。

## 绑定索引 {#the-binding-index}

每个模块得到一个实现 `ModelProvider` 的类，为 `ServiceLoader` 注册，以模块命名：`eshop-ordering-domain` 得到 `EshopOrderingDomainModelProvider`。它指明模块的上下文和片段，用 `Dependencies` 构建它的模型和处理器，宿主加载类路径上的每一个。它还记录生成时所针对的绑定版本：由另一个 Wow 版本的编译器构建的模块会在启动时被拒绝，并提示重新构建，而不是等到第一条命令才失败。测试可以加载它，检查模块构建了什么（[测试领域代码](./testing#what-the-compiler-generated)）。

## Manifest 片段 {#the-manifest-fragment}

编译器把模块那部分服务契约写到 `META-INF/wow/manifest/<module>.json`，按模块的项目路径命名、路径的各段作为目录（`:eshop:ordering-domain` 写成 `eshop/ordering-domain.json`，`:eshop-ordering-domain` 写成 `eshop-ordering-domain.json`，根项目写成 `.root.json`），所以两个项目绝不会共用一个：上下文；它的聚合，带着它们的命令、事件、生命周期命令、查询模型和定时；它的订阅，带着每个订阅派生、定时和调用的东西；它发布的事件流和错误码。在 Gradle 插件用按 Jackson 规则得出的 JSON Schema（包括查询关键字）补全之前，其中的类型 schema 都是引用。它接下来会怎样，见 [Manifest 与兼容](./manifest)。

## api 模块的契约代码 {#the-contract-code-of-the-api-module}

api 模块在插件 `me.ahoo.wow.api` 下声明它的领域模块，`wowContract(project(":ordering-domain"))`，插件从片段中挑出对端需要的内容，即每个上下文的命令、事件、状态 schema 和错误，即 `META-INF/wow/contract.json`，api 模块的契约。契约还写明承载这些上下文的服务，由域模块的构建声明：

<!-- sample: fragment -->

```kotlin
wow {
    contractPackage = "me.ahoo.wow.example.eshop.ordering.api.order"
    service = "eshop-ordering-service"
}
```

依赖这个 api 模块的对端按这个名字找到服务，服务若以其他服务名（`wow.service`，仅在未设置 `wow.service` 时回退到 `spring.application.name`）启动则会拒绝启动：应用名必须与它不同的服务，设置 `wow.service`。服务自己的 Manifest 从它承载的上下文的契约中取得名字，所以承载这些上下文的服务器模块无需重复写明；契约写明不同服务时构建失败，都没写明时以服务器模块的项目路径命名。eShop 的领域模块也是这样声明的，例如 ordering 的 `wow { service = "eshop-ordering-service" }`。

api 模块还从中编译出 `<Context>Contract`，例如 `EshopOrderingContract`，放在领域模块的 `contractPackage` 指定的包里。别的服务从这里 import 它，所以这个包由构建声明，不按类恰好所在的位置推导：上下文以后增加多少聚合，它都不动。有上下文而没有 `contractPackage` 的领域模块会使 `generateWowContract` 失败，并打印要加的那一行，值是上下文的命令与事件类今天共有的包。某一段是 Kotlin 关键字（`object`、`in`、`fun`……）时，生成的代码给它加上反引号。`<State>View` 放在它的聚合的命令与事件类共有的包里，没有共有的包时放在 `contractPackage` 里。

一个上下文的命令与事件类都在同一个 api 模块里，即在 `wowContract` 中声明其领域模块的那个。上下文的类如果在领域模块类路径上的另一个项目里，而那个项目没有应用 `me.ahoo.wow.api` 或没有声明该领域模块，`generateWowContract` 就会失败，并指出该项目和要加到它构建里的行。上下文的类如果分散在几个 api 模块里，契约的组装会失败，并指出不在该模块里的类：没有 api 模块携带契约的上下文，对端看不到。所以只持有上下文一部分的 api 模块，要把这些类移到携带它的那个模块里。


| 成员 | 包含 |
| --- | --- |
| `NAME` | 上下文的名字 |
| `<Aggregate>.TYPE`、`<Aggregate>.ref(tenant, id)` | 聚合的类型，以及指向其中某个聚合的 ref |
| `<Aggregate>.Errors.*` | 它的错误码，按完整名字 |
| `<Aggregate>.STATE__*` | 它的状态的查询字段，需要 `wow-query-api` |
| `Wait.*` | 上下文里等待链的跳点：`ACCEPTED`、`COMMITTED`、`SNAPSHOT`、`QUERYABLE`，以及契约列出的每个处理提交的订阅一个（Saga 只处理拒绝的 `@OnRejected` 处理器没有：它处理的拒绝已结束了等待），`<PROCESSOR>__<FUNCTION>`（`ORDER_PROCESS_SAGA__ON_ORDER_SUBMITTED`）；TypeScript 生成的 `<Context>Contract.Wait` 给出同样的跳点 |

对端不用手写任何路径、名字或错误码：`EshopOrderingContract.Order.ref(tenant, id)` 寻址一个订单，`EshopOrderingContract.Order.Errors.WRONG_STATUS` 用于比较拒绝（[调用其他服务](./calling-services)、[拒绝与错误码](./rejections#what-the-caller-receives)）。聚合的对象以其名称的帕斯卡命名形式命名；上下文对象自身声明的名称 `NAME`、`Errors`（上下文共享的错误码）或 `Wait`（它的等待环节）则加上 `Aggregate`：名为 `errors` 的聚合是 `ErrorsAggregate`，名为 `wait` 的聚合是 `WaitAggregate`，与 TypeScript 契约一致。同一上下文里名字得出同一个对象的两个聚合（`order-item` 与 `order_item`），或一个聚合里名字得出 `<Aggregate>.Commands` 中同一个常量的两个命令（`PlaceOrder` 与 `place-order`），会让 `generateWowContract` 失败，并点名两者和它们共用的标识符：用 `@Name` 给其中一个另取名字。名字得出某个 `Errors` 中同一个常量的两个错误码（`invalid-item` 与 `invalid_item`）也一样：给其中一个换一个错误码。对象只有大小写不同的两个聚合（`orderItem` 与 `orderitem`，即 `OrderItem` 与 `Orderitem`）、对象与契约自己的 `Wait` 或 `Errors` 只有大小写不同的聚合，以及文件只有大小写不同的两个状态视图（`CartStateView` 与 `CartstateView`）同样被拒绝：它们各是一个 class 文件，而不区分大小写的文件系统（macOS 和 Windows 默认如此）只会留下其中一个。路径完全相同而内容不同的两个生成文件（例如共用一个契约包、又各有一个 `OrderState` 的两个上下文的视图）同样使它失败，并点名该路径和两个状态：后一个会覆盖前一个。TypeScript 生成器拒绝同样的聚合对和错误码对，并按大小写拒绝目录就是其名字的聚合与上下文。

契约和这些代码是 api 模块的特性 `contract`，在同一模块内以分类器为 `contract` 的 jar 发布；模块自己的 jar 只装类型，所以每个模块都针对类型编译，不必等任何领域模块，包括 api 自己的领域模块。这个特性的能力（capability）是 `<group>:<项目名>-contract`，同一构建中的模块按它请求；模块以另一个名字发布时，还有 `<group>:<artifactId>-contract`，按坐标请求的构建按它请求。谁能看到契约：

- **服务**无需写一行就能看到它所触及的每个 api 模块的契约，包括它自己的 api。
- **领域模块的测试**能看到本构建中各 api 模块的契约，包括自己的 api：多数测试用它的 `<Context>Contract`。从另一个仓库发布的对端要显式索取：`testImplementation(wow.contract(...))`。
- **用到另一个上下文生成代码的代码**要索取它：`implementation(wow.contract(project(":eshop-ordering-api")))`、`wow.contract("com.example:ordering-api:1.0.0")` 或 `wow.contract(libs.ordering.api)`。没有应用 Wow 插件的模块写 `implementation(project(":eshop-ordering-api")) { capabilities { requireFeature("contract") } }`；Maven 构建加上该模块分类器为 `contract`、版本相同的 jar。

## 覆盖率 {#coverage}

编译器和契约插件生成的每个类都带有 `@WowGenerated`（`me.ahoo.wow.api.annotation`，在 `wow-annotations` 中，由 `wow-api` 带入）：模型、访问属性和查询字段的对象，绑定索引，每个服务路由的对象，`<Context>Contract` 及其中嵌套的每个对象，`<State>View` 及它复制的每个类，以及生成函数的文件门面类（`<Root>ModelKt`、`<Processor>SubscriptionsKt`）。它的保留策略是 binary：写在类文件里，运行时什么也不需要。覆盖率工具按它排除生成代码，而不是按名字（名字还会误伤你自己的类）：

- **JaCoCo** 无需任何配置，就会跳过带有保留策略为 class 或 runtime、简单名包含 `Generated` 的注解的类。它只看每个类文件自己的注解。Kotlin 编译器在生成函数内部合成的类（挂起 lambda、内联函数的副本）不带注解，所以按名字排除两个门面类的这些类：`*ModelKt$*` 和 `*SubscriptionsKt$*`。手写的类不会叫这些名字。
- **Kover** 用 `annotatedBy` 排除它：

```kotlin
kover {
    reports {
        filters {
            excludes {
                annotatedBy("me.ahoo.wow.api.annotation.WowGenerated")
            }
        }
    }
}
```

  在 Kover 0.9.8 上观察到：这个过滤也排除了带注解的门面类的合成类，不需要名字模式。

如果已有构建仍在使用容易脆弱的名字通配符（`*ModelProvider`、`*Model`、`*ModelKt*`、`*SubscriptionsKt*`、`*StateProperties`、`*Contract`）来排除 Wow 生成的类，可以在 Kover 中直接替换为 `annotatedBy("me.ahoo.wow.api.annotation.WowGenerated")`（JaCoCo 则只需保留 `*ModelKt$*` 与 `*SubscriptionsKt$*`）。按注解排除不会误伤同后缀的手写类，也能自动覆盖后续 Wow 版本新增的生成类型。

生成的视图上的 `@StateView` 是另一回事：读取端靠它找到聚合类型，手写的视图也带着它。生成的视图两者都带。
