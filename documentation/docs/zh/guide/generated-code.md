---
title: 编译器生成什么
description: Wow KSP 编译器在构建期生成的模型工厂、处理器绑定、查询字段常量、绑定索引、Manifest 片段以及 API 契约代码。
outline: deep
---

# 编译器生成什么

::: tip 零运行时反射，零手写胶水
Wow 不在启动时做类路径扫描或反射代理装配，而是在构建期运行 **KSP 编译器**，把普通的 Kotlin 领域类直接编译为强类型模型工厂、处理器绑定、编译期查询常量、对端契约与 `<State>View` 视图——在服务启动之前就拦截处理器配置错误、非法查询路径与契约命名冲突。
:::

生成文件全部位于 `build/generated/ksp/main/`。以 eShop 订单领域模块为例，KSP 会产出：

```text
build/generated/ksp/main/
├── kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/
│   ├── EshopOrderingDomainModelProvider.kt    绑定索引
│   ├── OrderModel.kt                          fun orderModel(context, paymentPolicy, configure)
│   ├── OrderProcessSagaSubscriptions.kt       fun orderProcessSagaHandlers(services… | dependencies)
│   └── OrderStateProperties.kt                状态查询字段常量
└── resources/META-INF/
    ├── services/me.ahoo.wow.kernel.ModelProvider
    └── wow/manifest/eshop-ordering/eshop-ordering-domain.json    Manifest 片段
```

## 模型工厂 {#model-factories}

每个 `@AggregateRoot` 都会生成工厂函数 `<root>Model(context, services…, configure)`（如 `Order` → `orderModel`）以及包含 `CONTEXT`、`NAME`、`TYPE` 的 `<Root>Model` 对象。

- 领域测试直接调用 `orderModel(paymentPolicy = PaymentPolicy(30.minutes))`，无需启动 Spring。
- Spring Boot 宿主使用同一工厂函数，从应用上下文注入对应 Bean。

## 处理器绑定 {#processor-handlers}

每个 `@Saga`、`@Projection` 或 `@Reactor` 都会生成两个函数：供测试用的具名参数版本 `<processor>Handlers(services…)`，以及供宿主用的 `<processor>Handlers(dependencies)`。

- 编译器选用类的 Kotlin 主构造函数（否则选唯一的 public 或非 private 构造函数；存在歧义时构建失败）。
- 该构造函数的每个参数均由宿主作为依赖注入（默认值仅用于测试等直接构造场景）。

## 查询字段 {#query-fields}

当领域模块类路径包含 `wow-query-api` 时，编译器为每个状态类生成 `<State>Properties`——每个可查询路径对应一个 `QueryField` 常量（如 `ProductStateProperties.STATE__PRICE` 对应 `state.price`），与 `SnapshotProperties` 的系统字段常量配合使用（[查询快照](./queries#write-a-query-in-kotlin)）。

- **普通 Bean 与集合**：KSP 自动展开普通应用 Bean 和集合元素字段（用于 `elementMatch { }`）。类的 `Sequence` 属性会触发编译错误（请改用 `List` 或 `Set`）。
- **自定义查询叶节点**：若某类型或属性由自定义 Jackson 序列化器写为标量或不透明结构，可在 `build.gradle.kts` 中通过 `wow { queryLeaves.add("com.example.Audience") }` 或 `"com.example.Order#extra"` 终止展开（所有 `schemaOverrides` 键自动成为查询叶节点）。
- **多态状态**：列出多个 `@JsonSubTypes` 的状态类不生成常量，请用字符串路径（`"state.city" eq "Paris"`）或 `QueryField.of<String>("state.note")` 查询。`@JsonUnwrapped` 成员的字段也一样，而状态只有在[声明了 schema](../reference/schema-and-serialization#shapes-only-a-service-route-may-hold) 时才能持有这种成员。
- **Schema 交叉校验**：`generateWowManifestFragment` 会核对每个生成的常量是否存在于编译后的状态 schema 中，不匹配则构建失败。

完整的 KSP Bean 遍历、`@JsonIgnore`/`@JsonNaming`/`@JsonAnyGetter` 规则见[Schema 内省与序列化规则](../reference/schema-and-serialization#query-field-stateproperties-generation-and-queryleaves)。

## 绑定索引 {#the-binding-index}

每个领域模块生成一个通过 `ServiceLoader` 注册的 `ModelProvider` 实现，按限界上下文与模块名命名（如上下文 `orders` 下的 `:domain` 生成 `OrdersDomainModelProvider`，模块名已以上下文开头时保持 `EshopOrderingDomainModelProvider`）。宿主加载类路径上所有提供者以装配上下文、Manifest 片段、模型与处理器，并在启动时校验编译器绑定版本，版本不兼容时直接提示重新构建。可在领域测试中直接加载校验（[测试领域代码](./testing#what-the-compiler-generated)）。

## Manifest 片段 {#the-manifest-fragment}

KSP 将模块的 Manifest 片段写入 `META-INF/wow/manifest/<context>/<module>.json`（以限界上下文为第一段目录、项目路径分段为后续目录，如上下文 `orders` 下的 `:domain` → `orders/domain.json`、`:eshop:ordering-domain` → `eshop-ordering/eshop/ordering-domain.json`，不同上下文或同一上下文下不同项目路径的模块无论单仓还是多仓布局均不会冲突；同一上下文且项目路径相同的两个模块仍会在构建期与启动期被拒绝）。随后 `generateWowManifestFragment` 用编译后的 JSON Schema、查询元数据与状态指纹将其补全（[Manifest 与兼容](./manifest)）。

## api 模块的契约代码 {#the-contract-code-of-the-api-module}

当 `*-api` 模块应用 `me.ahoo.wow.api` 插件并声明 `wowContract(project(":ordering-domain"))` 时，构建会将 `META-INF/wow/contract.json`、`<Context>Contract` 与 `<State>View` 打包为该模块的 **`contract` feature**（发布 classifier 为 `contract`）。

在领域模块的 `build.gradle.kts` 中声明 `contractPackage` 与 `service`：

<!-- sample: fragment -->

```kotlin
wow {
    contractPackage = "me.ahoo.wow.example.eshop.ordering.api.order"
    service = "eshop-ordering-service"
}
```

- **`service`** 指明宿主服务名，用于对端发现（宿主若配置了不同的 `wow.service` / `spring.application.name` 会拒绝启动）。
- **一个上下文对应一个 API 模块**：上下文的所有命令与事件类集中在声明 `wowContract(...)` 的单个 `*-api` 模块中。
- **`<Context>Contract`** 让跨服务调用告别硬编码聚合名、错误码、查询字段和等待跳点：

| 成员 | 内容 |
| --- | --- |
| `NAME` | 上下文名称 |
| `<Aggregate>.QUALIFIED_NAME`、`<Aggregate>.TYPE`、`<Aggregate>.ref(tenant, id)` | `"<context>.<aggregate>"` 完整名（用于 `@OnEvent(aggregates = […])`）、聚合类型与强类型引用构建器 |
| `<Aggregate>.Errors.*`、`Errors.*` | 聚合级与上下文级完整错误码常量（如 `EshopOrderingContract.Order.Errors.WRONG_STATUS`） |
| `<Aggregate>.STATE__*` | 状态查询字段常量（引入 `wow-query-api` 时生成） |
| `Wait.*` | `ACCEPTED`、`COMMITTED`、`SNAPSHOT`、`QUERYABLE` 及 `<PROCESSOR>__<FUNCTION>` 跳点（与 TypeScript 契约一致） |

- **命名冲突拦截**：`generateWowContract` 会在构建期拦截聚合/命令/错误码常量名冲突及仅大小写不同的文件名冲突（如 `CartStateView` 与 `CartstateView`，防止在 macOS/Windows 文件系统上互相覆盖）；请用 `@Name` 区分。
- **谁能看到 `contract` feature**：
  - **服务模块**与**同构建的领域测试**自动获得，无需额外配置。
  - **使用 `<Context>Contract` 或 `<State>View` 的对端模块**声明 `implementation(wow.contract(project(":eshop-ordering-api")))`（或 `wow.contract("com.example:ordering-api:1.0.0")`；Maven 构建引入同版本的 `contract` classifier jar）。

## 覆盖率 {#coverage}

所有生成类均带有二进制保留期注解 `@WowGenerated`（`me.ahoo.wow.api.annotation`），使覆盖率报告只统计你的业务代码：

- **JaCoCo**：自动跳过带 `*Generated*` 注解的类；仅需额外排除 Kotlin 编译器在生成文件门面中合成的 lambda/inline 类 `*ModelKt$*` 与 `*SubscriptionsKt$*`。
- **Kover**：仅按注解排除即可（Kover 0.9.8+ 会自动排除被标注门面内的合成类）：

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

请将旧构建中脆弱的名称通配符（`*ModelProvider`、`*Model`、`*StateProperties`、`*Contract`）替换为 `@WowGenerated`，避免误藏手写类，同时自动覆盖未来新增的生成类型。（生成的状态视图还同时带有供运行时查找聚合类型的 `@StateView`。）
