---
title: 跨聚合的唯一键
description: 在决策中原子预留唯一键并在变更时释放，无需分布式锁即可保障用户名、邮箱或品牌名在聚合间唯一。
outline: deep
---

# 跨聚合的唯一键

要在多个聚合之间保证邮箱、用户名或品牌名唯一，传统做法往往绕不开分布式锁、额外的去重表，或者容易出现并发竞态的“先查后写”。Wow 在决策函数内直接提供**租户级原子唯一键预留**——预留随聚合事件一同提交，在决策拒绝或失败时自动释放，且存储中只保留 SHA-256 摘要，避免个人数据泄漏到只增不删的事件日志中。

因为每个聚合独立决策，无法直接看到其他聚合是否已经占用了某个值，唯一键预留正好补齐了这一环：同一时刻只允许一个聚合持有该键，竞争的命令会被干脆地拒绝。本页以 eShop 的品牌名称唯一性为例进行说明。

## 预留唯一键 {#reserve-a-key}

`DecideScope.reserve(namespace, key)` 在 `namespace` 中为当前正在决策的聚合预留 `key`；如果已被其他聚合持有，则返回 `false`。品牌在取名时预留其名称：

<!-- sample: examples/eshop/catalog/catalog-domain/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/domain/brand/Brand.kt#take -->

```kotlin
/** Takes [name] for this brand, or rejects the command when another brand holds it. */
private suspend fun take(name: String, scope: DecideScope) {
    if (!scope.reserve(CatalogNames.BRAND_NAMES, CatalogNames.key(name))) {
        reject(Rejections.NAME_TAKEN, "Another brand is named \"${name.trim()}\".")
    }
}
```

- **命名空间（namespace）**：标识该聚合类型内需要保持唯一的业务维度（例如 `brand-name`）。无需额外加上下文或聚合名前缀，因为下述作用域已隐含这些信息。命名空间会与每个预留键一同持久化：在旧命名空间下预留的键对新命名空间不可见，因此应一次性定好并用常量维护。
- **键（key）**：按业务唯一性规则规范化后的值。例如 catalog 会去除首尾空白并转为小写，使 `"Contoso"` 与 `" contoso "` 视为同一名称。空字符串或非法 Unicode 文本（如孤立的代理项）都会被拒绝并导致命令失败。
- **作用域**：默认按聚合类型和租户隔离——不同租户或不同聚合类型可以持有相同的键（例如品牌和分类可以同名）。传入 `ReservationTenancy.SYSTEM`（`reserve(namespace, key, ReservationTenancy.SYSTEM)`）可将该键的唯一范围扩大到该聚合类型的所有租户。
- `reserve` 是一个 `suspend` 函数。

## 预留的生命周期 {#what-happens-to-a-reservation}

1. `reserve` 为当前聚合将该键记录为**待定（pending）**状态：带有独立持有 ID 与过期时间。
2. 决策产生的事件连同预留的键及其持有 ID 一同追加进日志（除非本次决策属于拒绝）。从这一刻起该键即归属该聚合，不受过期影响；内置的 `wow.reservation` 订阅随后读取日志并将预留**确认（confirmed）**。
3. 当确凿未追加事件时（决策拒绝、版本冲突后重新决策，或决策抛出异常），本次尝试会**主动释放预留**；结果未知时则保留持有（因为事件可能已落入日志）。若进程在此之前崩溃，则交由过期机制处理。

- **过期不会盲目释放键。** 过期预留背后的尝试可能已成功提交但尚未完成确认，或追加结果处于未知状态。当其他聚合请求该键时，Wow 会先到日志中核查原尝试的请求：若原请求确实带着该键提交且此后该聚合未释放它，则为其确认预留并拒绝后来者；只有确认未提交、或提交前在决策中[又释放了该键](#release-a-key)的尝试，才会让出该键。
- **安全作废滞留中的在途尝试。** 若前一次尝试超过 30 秒 TTL 仍滞留未完成，接管方会先在日志中作废该尝试的请求，再占用该键。滞留的追加随后撞上作废记录，不会提交任何事件，该命令收到 `wow.command.request-voided`（409）响应。使用同一请求 ID 重试仍会得到相同结果，需要换用新的请求 ID 重新发送（参见[重试与幂等](../reference/retry-and-idempotency)）。当两次尝试的追加会撞上同一个请求键时（`EventLog.sharesRequestKey`），重试不会作废自身早前的尝试：两者至多提交一次，因此共同持有该键，先前尝试崩溃后，重试的创建命令可以立即接管。在 PostgreSQL 上，同一聚合类型、同一租户的任意两个聚合都会撞上；在 MongoDB 上，两者还须位于日志的同一分区，Wow 为同一请求分配的 ID 即是如此。若两者对应不同的请求键（例如在 MongoDB 上，由调用方指定、位于不同分区的两个 ID），则两者都可能提交，后者不能加入：前者预留过期之前，后者得不到该键；过期之后，后者会作废前者并占用该键。因此务必为每条命令分配独立请求 ID。作废记录永不删除，且对 Wow 的读取与查询不可见（[PostgreSQL](../operate/postgresql)、[MongoDB](../operate/mongodb)）。
- **已持有的键始终安全。** 聚合已经持有的键不会因命令重试或重新决策而丢失。如果一次决策再次预留了当前聚合已持有的键且未释放，Wow 会为本次提交再次持有它，防止较早一次重命名的迟到释放误将其清空。这会在提交前产生三次预留存储调用（空闲键仅需一次）并在提交后触发订阅的一次读与一次写，因此只在值确实变化时再调用 `reserve`。
- **不会强行夺回已丢失的键。** 若已提交事件引用的键在存储中已不存在（例如该行被手工修改），内置订阅不会将其夺回（因为其间可能已有人被告知该键空闲），而是停放该聚合，交由运维人员裁定归属（[故障排查](../operate/troubleshooting#a-commit-lost-its-reserved-key)）。

## 释放唯一键 {#release-a-key}

当唯一值变更时，应释放旧键。`DecideScope.release(namespace, key)` 会在事件追加成功后释放当前聚合持有的键：释放与事件一同生效，事件未写入时不会释放。以下重命名操作在同一次决策中预留新键并释放旧键：

<!-- sample: examples/eshop/catalog/catalog-domain/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/domain/brand/Brand.kt#rename -->

```kotlin
suspend fun onCommand(command: RenameBrand, scope: DecideScope): BrandRenamed? {
    if (command.name.trim() == state.name) return null
    take(command.name, scope)
    // A new spelling of the same name keeps its key.
    if (CatalogNames.key(command.name) != CatalogNames.key(state.name)) {
        scope.release(CatalogNames.BRAND_NAMES, CatalogNames.key(state.name))
    }
    return BrandRenamed(command.name.trim())
}
```

新旧键有可能相同——例如上面的例子只是改了同一名称的大小写或空白写法。即使决策函数没有手动对比，框架也不会丢键。当一次决策对同一个键同时调用了预留和释放时：

- 如果聚合在本次决策前已持有该键，无论先调用哪一个，该键都保持持有；
- 如果该键是在本次决策中新预留、随后又释放的，则会直接放弃，如同从未预留。因此，当一次决策需要同时预留多个键却发现最后一个被占用时，可以释放前面已预留的键并继续提交事件。

## 已删除的聚合与它的键 {#a-deleted-aggregate-and-its-keys}

删除聚合默认不会释放任何唯一键，这是刻意设计的。内置的 `DeleteAggregate` 只修改聚合元数据而不触及业务状态，因此通过内置 `RestoreAggregate` 恢复的聚合仍保有原有唯一键，删除期间也不会被其他聚合抢占。

如果你希望聚合在删除期间释放唯一键，请定义专属的删除命令来释放键，并定义专属的恢复命令（标注 `@OnCommand(onDeleted = true)`，以便已删除聚合可以受理）来重新预留：

<!-- sample: test/test-dsl/src/test/kotlin/me/ahoo/wow/test/ReleasedKeyRestoreSpecTest.kt#article -->

```kotlin
@CreateAggregate
data class PublishArticle(@AggregateId val id: String, val slug: String)

data class RemoveArticle(@AggregateId val id: String)

data class RestoreArticle(@AggregateId val id: String)

data class ArticlePublished(val slug: String)

class ArticleState {
    var slug: String = ""
        private set

    fun onSourcing(event: ArticlePublished) {
        slug = event.slug
    }
}

/**
 * Its own delete and restore are its only ones: the built-in `DeleteAggregate` releases no key, and the built-in
 * `RestoreAggregate` passes through no code of the aggregate, so it would bring the article back without its slug.
 */
@AggregateRoot(lifecycle = [TransferOwner::class, TransferSpace::class])
class Article(private val state: ArticleState) {
    suspend fun onCommand(command: PublishArticle, scope: DecideScope): ArticlePublished {
        take(command.slug, scope)
        return ArticlePublished(command.slug)
    }

    /** Deletes the article and gives its slug up, so that another article may take it. */
    @Suppress("UnusedParameter") // The command names its aggregate alone: its type is what the function handles.
    suspend fun onCommand(command: RemoveArticle, scope: DecideScope): AggregateDeleted {
        scope.release(SLUGS, state.slug)
        return AggregateDeleted()
    }

    /** Restores the article with its slug, or rejects the command when another article took it meanwhile. */
    @OnCommand(onDeleted = true)
    @Suppress("UnusedParameter") // The command names its aggregate alone: its type is what the function handles.
    suspend fun onCommand(command: RestoreArticle, scope: DecideScope): AggregateRestored {
        take(state.slug, scope)
        return AggregateRestored()
    }

    private suspend fun take(slug: String, scope: DecideScope) {
        if (!scope.reserve(SLUGS, slug)) {
            scope.reject(SLUG_TAKEN, "Another article's slug is \"$slug\".")
        }
    }

    companion object {
        const val SLUGS = "article-slugs"
        const val SLUG_TAKEN = "slug-taken"
    }
}
```

- **删除**：在提交 `AggregateDeleted` 时同步释放 slug；提交完成后，其他文章即可占用该 slug。
- **恢复**：重新预留 slug。如果 slug 空闲，则连同预留一并提交 `AggregateRestored`；如果已被其他文章占用，`reserve` 返回 `false`，恢复命令被拒绝，原占用者保留该 slug，当前文章保持已删除状态。
- **恢复未删除的文章不会产生变更**：内核会过滤掉未删除聚合上的 `AggregateRestored`，未产生任何事件的决策结果即为未变更（[聚合](./aggregates)）。
- **禁用内置 `RestoreAggregate`**：内置恢复不经过聚合代码，会在未预留 slug 的情况下恢复文章，导致两篇存活文章共用同一个 slug。`@AggregateRoot(lifecycle = [...])` 用于声明允许的内置生命周期命令；这里排除 `RestoreAggregate` 和 `DeleteAggregate`，确保删除与恢复只能通过聚合自定义命令完成。
- **内核会强制守住这一约束**：如果某个聚合仍允许内置 `RestoreAggregate`，却在删除决策中释放了唯一键，该决策会以 `wow.command.undeclared-event` 失败且不提交任何内容（错误信息会提示将该命令从 `@AggregateRoot(lifecycle)` 移除并改用 `@OnCommand(onDeleted = true)` 自定义恢复命令）。在测试删除命令的聚合规格时就能立即发现这一问题。

分别测试 slug 空闲与被占用两种场景：

<!-- sample: test/test-dsl/src/test/kotlin/me/ahoo/wow/test/ReleasedKeyRestoreSpecTest.kt#restore-spec -->

```kotlin
aggregateSpec(model, id = "article-1") {
    givenCommands(PublishArticle("article-1", "hello-wow"))
    whenCommand(RemoveArticle("article-1")) { expectDeleted() }
    holds(Article.SLUGS, "hello-wow").assert().isFalse()
    fork("the slug is free") {
        whenCommand(RestoreArticle("article-1")) { expectEvents(AggregateRestored()) }
        holds(Article.SLUGS, "hello-wow").assert().isTrue()
        // Restoring an article that is not deleted changes nothing.
        whenCommand(RestoreArticle("article-1")) { expectUnchanged() }
    }
    fork("another article took the slug") {
        givenReservation(Article.SLUGS, "hello-wow")
        whenCommand(RestoreArticle("article-1")) { expectRejected(Article.SLUG_TAKEN) }
    }
}
```

## 将唯一键转移给另一个聚合 {#move-a-key-to-another-aggregate}

预留归属于当前决策的聚合，并随该聚合的事件一同提交。`reserve` 与 `release` 仅作用于当前聚合：决策只能释放自身持有的键，也不能直接抢占其他聚合持有的键。**在同一聚合内**变更唯一键只需一次决策（如上面的重命名所示，同时预留新键并释放旧键）。**在聚合之间**转移唯一键时，请按切换期间的业务约束选择方案：

| 业务要求 | 推荐方案 |
| --- | --- |
| 允许并发竞争失败，且允许短暂出现无持有者的窗口期 | [经 Saga 交接](#handover-through-a-saga)：唯一键仍是各聚合自己的预留 |
| 任何时刻都必须有明确持有者，且切换期间不允许其他聚合插队 | [将键建模为独立聚合](#key-held-as-an-aggregate)（槽位模式）：槽位单次提交即完成切换 |

为什么不能在原持有者的决策中直接把预留过户给另一个聚合？因为这样会导致接收方在从未为此提交事件的情况下持有该键——接收方日志中一次迟到重放的释放就可能将其误清，且若接收方不存在、已删除或拒绝接收，该键也无法收回。要保证安全性，接收方必须有自己的提交，这本质上又回到了交接流程并增加了额外的存储原语；而槽位模式在单次提交内就能原子切换持有者。

### 经 Saga 交接 {#handover-through-a-saga}

想要获取该键的聚合先记录请求；Saga 向原持有者发送释放命令，原持有者在决策中调用 `release`；释放提交后，Saga 再向请求方发送认领命令去预留该键。在释放与认领之间，其他聚合可能抢先占用该键，此时认领会被拒绝，Saga 随即撤回请求方的申请。交接会引入额外的命令和事件，切换过程呈最终一致，中间存在短暂的无持有者窗口期。

以下以“每个租户至多一个默认模板”为例，`RequestDefault`、`GiveUpDefault`、`ClaimDefault` 和 `WithdrawDefault` 为示例命令，图中的注解与调用均来自 Wow：

```mermaid
sequenceDiagram
    participant X as 模板 X（请求方）
    participant S as Saga
    participant Y as 模板 Y（当前持有者）
    X->>X: 决策函数：RequestDefault（暂不预留）
    X-->>S: @OnEvent DefaultRequested
    S->>Y: 派生命令 GiveUpDefault
    Y->>Y: 决策函数：scope.release(namespace, key)
    Y-->>S: @OnEvent DefaultGivenUp（提交后键释放）
    S->>X: 派生命令 ClaimDefault
    alt scope.reserve(namespace, key) 返回 true
        X->>X: DefaultClaimed
    else 期间被其他聚合抢占
        X-->>S: @OnRejected（ClaimDefault 被拒）
        S->>X: 派生命令 WithdrawDefault
    end
```

从聚合发出的每条箭头都代表一次独立提交：其事件驱动 Saga，而每条派生命令都会由目标聚合精确决策一次（[编写 Saga](./sagas)）。交接期间，在 Y 提交释放之前键归 Y，随后在 X 提交认领之前无人持有——期间没有默认模板，任何同类型聚合都可能抢先占用，因此认领可能被拒。一旦被拒，Y 已释放该键且键已归属抢占者，Saga 只需撤回 X 的申请，后续若需重新指定默认模板再发新命令即可。如果读方必须看到切换完成，应等待认领提交，而非最初的请求提交。

### 将键建模为独立聚合 {#key-held-as-an-aggregate}

当键一刻也不能悬空时，直接把它建模为独立聚合——即一个**槽位（slot）**，其 ID 就是该键，状态记录当前持有者。更换持有者只需向槽位发送一条命令，单次提交即可原子切换，既没有空窗期，也不会被其他聚合插队。这种模式下无需使用唯一键预留：聚合 ID 在类型和租户内天然唯一，每个键对应唯一一个槽位。并发发来的切换请求会按槽位版本串行化：后一条命令会在前一条提交后的状态上重新决策并覆盖它。

以“每个租户、每种类型至多一个默认模板”为例，槽位 ID 即模板类型（如 `invoice`），租户与模板一致，`ChooseDefaultTemplate` 是唯一用于切换持有者的命令：

<!-- sample: test/test-dsl/src/test/kotlin/me/ahoo/wow/test/DefaultTemplateSlotSpecTest.kt#slot -->

```kotlin
/** Makes [templateId] the default template of its [kind]: the command goes to the slot whose id is the kind. */
@AllowCreate
data class ChooseDefaultTemplate(@AggregateId val kind: String, val templateId: String)

/** [templateId] is the default template of the slot's kind, in place of [previous] (null when there was none). */
data class DefaultTemplateChosen(val templateId: String, val previous: String?)

class DefaultTemplateState {
    /** The default template of the kind: the truth a query reads. */
    var templateId: String? = null
        private set

    fun onSourcing(event: DefaultTemplateChosen) {
        templateId = event.templateId
    }
}

/** One per tenant and kind: its id is the kind, and its tenant the templates'. */
@AggregateRoot(ownership = Ownership.TENANT)
class DefaultTemplate(private val state: DefaultTemplateState) {
    fun onCommand(command: ChooseDefaultTemplate): DefaultTemplateChosen? =
        if (command.templateId == state.templateId) {
            null
        } else {
            DefaultTemplateChosen(command.templateId, previous = state.templateId)
        }
}
```

模板经一个 Saga 跟上槽位：新的默认模板被标记，被它取代的那个被取消标记，各由自己的命令完成。

<!-- sample: test/test-dsl/src/test/kotlin/me/ahoo/wow/test/DefaultTemplateSlotSpecTest.kt#saga -->

```kotlin
/** A command of the template aggregate: whether the template is its kind's default, as its own state shows it. */
data class MarkDefault(val isDefault: Boolean)

/** Lets the new default and the one it replaced follow the slot. */
@Saga
class DefaultTemplateSaga {
    @OnEvent
    fun onDefaultTemplateChosen(
        event: StateTypedEvent<DefaultTemplateState, DefaultTemplateChosen>,
    ): List<CommandRequest<MarkDefault>> {
        val tenantId = event.ref.tenantId
        return listOfNotNull(
            MarkDefault(true).toCommandRequest(to = TEMPLATE.ref(tenantId, event.event.templateId)),
            event.event.previous?.let { MarkDefault(false).toCommandRequest(to = TEMPLATE.ref(tenantId, it)) },
        )
    }

    companion object {
        /**
         * The templates' aggregate type. In a service the api's contract names it for the command's class, and
         * `toCommandRequest(templateId)` is enough.
         */
        val TEMPLATE = AggregateType("docs", "template")
    }
}
```

- **以槽位状态为准。** 查询某类默认模板时应直接以类型为 ID 读取槽位（[读取状态](./reading-state)），不要依赖模板自身稍后才同步更新的标记。要向“默认模板”发命令时，也应先读槽位。
- **槽位不感知模板聚合**（任何聚合都看不到其他聚合）：选择模板前应先确认其存在；若模板已不存在，则由模板自身拒绝 `MarkDefault` 命令来反馈。
- **键即聚合 ID**，因此需遵循[聚合 ID 规则](../reference/http#aggregate-ids)：如果键可能包含 `/`、`;`、`\`，或超过 256 个字符 / UTF-8 编码 512 字节（约 170 个汉字），需先编码或取哈希后再作为 ID。与预留键不同，聚合 ID 会以原文存储和输出到日志中，因此个人数据一律必须先哈希再作为 ID。

槽位和 Saga 的测试方式与普通聚合和 Saga 完全一致（[测试领域代码](./testing)）：

<!-- sample: test/test-dsl/src/test/kotlin/me/ahoo/wow/test/DefaultTemplateSlotSpecTest.kt#slot-spec -->

```kotlin
aggregateSpec(slot, id = "invoice") {
    given(DefaultTemplateChosen("template-1", previous = null))
    whenCommand(ChooseDefaultTemplate("invoice", "template-2")) {
        expectEvents(DefaultTemplateChosen("template-2", previous = "template-1"))
        expectState { templateId.assert().isEqualTo("template-2") }
    }
    // Choosing the default again changes nothing.
    whenCommand(ChooseDefaultTemplate("invoice", "template-2")) { expectUnchanged() }
}
```

<!-- sample: test/test-dsl/src/test/kotlin/me/ahoo/wow/test/DefaultTemplateSlotSpecTest.kt#saga-spec -->

```kotlin
sagaSpec(sagaBindings) {
    givenAggregate(slot, "invoice", DefaultTemplateChosen("template-1", previous = null))
    whenEvent(DefaultTemplateChosen("template-2", previous = "template-1")) {
        expectCommands(
            DefaultTemplateSaga.TEMPLATE.ref(DEFAULT_TENANT, "template-2") to MarkDefault(true),
            DefaultTemplateSaga.TEMPLATE.ref(DEFAULT_TENANT, "template-1") to MarkDefault(false),
        )
    }
}
```

## 跨聚合类型的唯一键 {#a-key-unique-across-aggregate-types}

唯一键预留仅在同一聚合类型内生效。当某个值需要跨聚合类型唯一时（例如用户与组织共用的邮箱地址），请参考[上面的槽位模式](#key-held-as-an-aggregate)，将唯一性本身建模为独立聚合：以该键为 ID 的聚合（或管理这些键的聚合）通过自身命令受理认领请求，并在决策中决定归属。

切勿直接将邮箱等个人数据用作聚合 ID，而应先计算哈希再作为 ID。与[预留键](#what-is-stored-of-a-key)不同，聚合 ID 会以原文写入永不删除的事件日志、快照、URL 以及运行日志。如果使用单个聚合集中持有这些键，同样要注意其事件中记录的键值会永久留在日志中。

## 预留存储位置 {#where-reservations-are-kept}

聚合类型的预留数据与其事件日志保存在一起，位于 `wow.aggregates.[<context>.<aggregate>].log.store` 指定的存储（或默认日志存储）中，每个类型独占一张表或集合：`wow_reservation__<context>__<aggregate>`。因此预留与事件提交具备同等的持久性。该机制取代了 9.x 的 `PrepareKey`，使用 `migrate-data` 时会自动导入 9.x 中已确认的键（[迁移数据](../migrate/data)）。

### 键的存储格式 {#what-is-stored-of-a-key}

唯一键常常是邮箱或用户名，而事件日志永不删除。因此，对于传给 `reserve` 或 `release` 的键，Wow 从不存储原文。事件日志条目与预留表中仅保存其**摘要**：将以下四行 UTF-8 文本用单个换行符连接（末尾不加换行）后计算 SHA-256，输出为 64 位小写十六进制字符串：

```text
<上下文>.<聚合>
<租户，跨租户唯一的键为空>
<命名空间>
<键>
```

摘要在决策提交键值时即完成计算，因此存储、日志行及框架响应中都不会暴露键的原文。至于你自己的事件、拒绝信息或应用日志中是否记录原文，则由你的领域代码决定（[事件中的个人数据](../operate/security#personal-data-in-events)）。

若要排查某个键当前由谁持有，只需按规范化后的键值计算摘要，再到对应表或集合中按 `key_digest` 字段查询（PostgreSQL 与 MongoDB 字段名相同）。例如查询租户 `(0)` 中用户 `alice@example.com` 的摘要：

```bash
printf '%s\n%s\n%s\n%s' 'shop.user' '(0)' 'user.email' 'alice@example.com' | shasum -a 256
```

- **摘要属于假名化而非彻底匿名化。** 虽然无法直接从表中还原原文，但有权限读取存储的人仍可通过猜测值来验证命中。在合规层面它仍属于个人数据，存储保护标准不变。
- **跨维度防关联。** 同一个值在不同租户、命名空间、聚合类型或服务下会产生完全不同的摘要，无法凭摘要跨维度关联同一自然人。
- **不包含密钥盐值。** 如果混入密钥盐值，一旦密钥丢失就会导致所有唯一键失效，且盐值永远无法轮换。

## 测试 {#test-it}

`aggregateSpec` 会基于内存存储运行唯一键预留。测试时可以用 `givenReservation` 预先为其他聚合占用一个键，以验证冲突拒绝行为；用 `holds(namespace, key)` 断言被测聚合是否持有指定键。详见[测试领域代码](./testing)。
