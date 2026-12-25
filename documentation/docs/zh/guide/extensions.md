---
title: Reactor、ID 与模型
description: 按需引入可选扩展模块：用 wow-reactor 兼容 Reactor 处理函数，用 wow-cosid 接入 CosId 分布式 ID，用 wow-models 复用能力接口与树形聚合。
---

# Reactor、ID 与模型

Wow 保持核心精简——默认采用协程、免协调的 UUIDv7 ID 以及纯 Kotlin 领域类，不为用不到的能力增加负担。当业务确实需要时，可以按需引入三个可选扩展模块，分别接入 Reactor 处理函数（`wow-reactor`）、紧凑有序的 CosId 序列（`wow-cosid`）以及可复用的树形聚合与能力接口（`wow-models`）；第四个扩展模块 `wow-cocache` 则用于跨服务共享聚合状态（[经 CoCache 共享状态](./extensions/cocache)）。

## Reactor 处理函数：`wow-reactor` {#reactor-handlers-wow-reactor}

Wow 的原生 API 全面基于协程，但决策函数、处理器或它们调用的领域服务依然可以返回 Reactor 类型。返回 `Mono` 的处理函数会产出单个结果（或空）；返回 `Flux` 或任意 `Publisher` 的处理函数会将发出的全部元素收集为事件或命令列表：

<!-- sample: fragment -->

```kotlin
@OnCommand(produces = [OrderShipped::class])
fun onCommand(command: ShipOrder, carriers: CarrierService): Mono<OrderShipped> =
    carriers.book(command.carrier).map { booking -> OrderShipped(booking.trackingNumber) }
```

编译器会通过 `wow-reactor` 自动生成等待 `Publisher` 的桥接代码；若类路径未引入该模块，返回 Reactor 类型的处理函数将无法编译。返回 `Publisher` 的处理函数无需标注 `@Blocking`，其执行线程由 `Publisher` 自身调度。如果 Reactor 代码需要调用基于 `suspend` 的 `CommandClient` 或 `QueryApi`，用 `kotlinx-coroutines-reactor` 的 `mono { … }` 包装即可。

## ID：`wow-cosid` {#ids-wow-cosid}

节点会生成两类 ID：**全局 ID**（命令 ID、请求 ID、等待 ID 以及领域代码中的 `scope.ids.next()`）与**聚合 ID**（分配给未指定 ID 的创建命令，以及 `scope.ids.next(type)` 的返回值）。默认情况下两者均为 UUIDv7：按时间有序，且无需中心协调即可全局唯一。

当类路径上同时包含 `wow-cosid` 与 [CosId](https://github.com/Ahoo-Wang/CosId) 5 的 starter 时，Spring Boot 宿主会自动改用 CosId 运行时来生成聚合 ID。节点自身的全局 ID 仍保持 UUIDv7：CosId 仅在其命名空间（默认为服务名）内唯一，而来自多个服务的请求 ID 会汇聚到同一上下文的幂等键中；聚合 ID 则只需在所属服务的命名空间内唯一，因为只有拥有该聚合类型的上下文才会创建它的实例。

Wow 自身不会创建生成器，而是按以下优先级查找你在 CosId 中配置好的生成器：

1. `wow.aggregates.[<context>.<aggregate>].id-generator` 指定的 CosId 生成器；若不存在则拒绝启动并在错误中指明该配置键；
2. 与聚合限定名 `<context>.<aggregate>` 同名的生成器；
3. `wow.cosid.aggregate-generator` 指定的默认生成器（未设置时默认为 `default`）。CosId 本身不预置该生成器，必须显式配置，否则节点拒绝启动并指明该配置键。

每个聚合类型在首次生成 ID 时会以 INFO 级别记录所选用的生成器名称。

使用 62 进制编码（radix-62）的 `cosid80` 生成器可以生成 15 位按时间有序的字符串 ID，与 CosId 4.x 的 `CosIdGenerator` 形态一致。若要为某个聚合类型分配独立的序列空间或编码布局，只需在 CosId 中新增一个以该聚合限定名命名的生成器即可，无需修改任何 Wow 配置（含点号的名称用方括号括起）：

```yaml
cosid:
  machine:
    leased:
      store: db # 单机时也可用 static: { slot: 0 }
  stores:
    db:
      type: jdbc
  generators:
    default:
      strategy: cosid80
      codec: [{ radix: { radix: 62 } }]
    '[eshop-ordering.order]':
      strategy: cosid80
      codec: [{ radix: { radix: 62 } }]
```

基于时间的生成器必须分配机器槽位——可从存储租约分配（`cosid.machine.leased`），也可静态指定（`cosid.machine.static.slot`）；未配置时 CosId 无法启动。本地开发可直接使用 `cosid.machine.static.slot: 0`，无需依赖外部存储。同一应用的所有实例必须保持一致的 `cosid.namespace`（默认取 `spring.application.name`）、`bits` 与 `tolerance`，配置不一致的实例会被拒绝。如需迁移 CosId 4.x 生成的旧 ID，请参阅 CosId 5 [迁移指南](https://github.com/Ahoo-Wang/CosId/blob/main/documentation/docs/zh/guide/migration/from-4x.md)。

如果应用自行定义了 `wowAggregateIdGenerator` Bean，`wow-cosid` 会自动退让。在决策函数中生成的 ID 若因版本冲突而重试决策，会重新生成一次，这是完全安全的：冲突尝试不会追加任何事件，而重复请求会直接返回首次提交的结果。

## 模型：`wow-models` {#models-wow-models}

`wow-models` 提供可跨领域复用的通用模型组件，包括常用能力接口（`NameCapable`、`TitleCapable`、`RemarkCapable`、`ReasonCapable`、`QuantityCapable`、`TypeCapable`、`StatusCapable` 等）、`EnumText`，以及配合 `Trees.toTree` 使用的树形编码。它还内置可复用的 `Tree` 聚合，用于维护租户级的树形编码结构，自带 `Create`、`Update`、`Delete` 与 `Move` 命令。领域层只需用自己的具体命令和事件继承它，编译器就会自动绑定继承的处理函数；业务专属规则通过覆写校验钩子添加：

<!-- sample: extensions/models/src/test/kotlin/me/ahoo/wow/models/tree/aggregate/Category.kt#tree -->

```kotlin
/**
 * A tenant's category tree: every handler is the library's [Tree]'s, bound with the concrete commands. The verify
 * hooks add a rule of the domain, and one of the tree's codes is declared to the Manifest with its status.
 */
@AggregateRoot(ownership = Ownership.TENANT)
class Category(state: CategoryState) :
    Tree<CategoryState, CreateCategory, UpdateCategory, DeleteCategory, MoveCategory>(state) {
    override fun maxLevel(): Int = MAX_LEVEL

    override suspend fun verifyCreate(command: CreateCategory, scope: DecideScope): Rejection? = reserved(command.name)

    override suspend fun verifyUpdate(command: UpdateCategory, scope: DecideScope): Rejection? = reserved(command.name)

    private fun reserved(name: String): Rejection? =
        if (name.equals(RESERVED_NAME, ignoreCase = true)) {
            Rejection.of(NAME_RESERVED, "The category name [$name] is reserved.")
        } else {
            null
        }

    companion object {
        const val MAX_LEVEL = 3
        const val RESERVED_NAME = "uncategorized"

        @ErrorCode(description = "The category name is reserved.", status = 409)
        const val NAME_RESERVED = "category.name-reserved"

        /** [TreeRejections.PARENT_NOT_FOUND], declared to the Manifest with its status. */
        @ErrorCode(description = "The parent category does not exist.", status = 404)
        const val PARENT_NOT_FOUND = "tree.parent-not-found"
    }
}
```

请为具体的创建命令标注 `@AllowCreate`，因为编译器只检查具体命令类本身。包名沿用 9.x 的 `me.ahoo.wow.models.common` 与 `me.ahoo.wow.models.tree`，从 9.x 迁移时无需修改导入语句。

树节点必须有非空名称：无论宿主是否启用命令校验，创建或更新时名称为空白都会被树聚合以 `tree.name-blank` 拒绝。`Create` 接口本身不在 `name` 上强加 Bean Validation 约束，把入口校验交由业务掌控：如需自定义提示文案，直接在命令的 `name` 属性上标注 `@get:NotBlank(message = …)`；如需使用校验器的默认提示，实现 `NotBlankNameCapable` 即可（9.x 中每个创建命令都强制继承默认约束且无法覆盖）。

`Move` 命令必须按新顺序完整列出同一父节点下的所有子节点（每个仅出现一次），框架会依次赋予排序号 `0, 1, 2…`；否则会以 `tree.invalid-move` 拒绝，避免遗漏的子节点保留旧排序号而打乱预期顺序。发送前请先读取该父节点的全部子节点，再按目标顺序一并提交。
