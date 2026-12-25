---
title: 跨聚合的唯一键
description: 在决定中预留一个值、在它改变时释放，从而让它在聚合之间保持唯一，例如用户名或品牌名。
outline: deep
---

# 跨聚合的唯一键

聚合独自做出决定，所以它看不到另一个聚合是否已经用了某个值。当一个值必须在聚合之间唯一时，例如用户名、邮箱地址或品牌名，就由决定来预留它。一个预留同一时刻只被一个聚合持有，与聚合的事件一起提交；事件没有写入时，或者决定是拒绝时（即使是提交了事件的拒绝），就放弃。本页让 eShop 的品牌名保持唯一。

## 预留一个键 {#reserve-a-key}

`DecideScope.reserve(namespace, key)` 在 `namespace` 中为正在做决定的聚合预留 `key`，另一个聚合持有它时返回 `false`。品牌在取名时预留它的名字：

<!-- sample: examples/eshop/catalog/catalog-domain/src/main/kotlin/me/ahoo/wow/example/eshop/catalog/domain/brand/Brand.kt#take -->

```kotlin
/** Takes [name] for this brand, or rejects the command when another brand holds it. */
private suspend fun take(name: String, scope: DecideScope) {
    if (!scope.reserve(CatalogNames.BRAND_NAMES, CatalogNames.key(name))) {
        reject(Rejections.NAME_TAKEN, "Another brand is named \"${name.trim()}\".")
    }
}
```

- **命名空间**指明在聚合的类型内什么是唯一的：`brand-name`。它前面不需要上下文或聚合的名字，因为下面的范围已经含有它们。它是一个存储下来的名字，与在其中预留的每个键一起保存：在旧名字下预留的键仍以旧名字持有，对新名字下的预留不可见，所以要一次选定，并保存在一个常量中。
- **键**就是这个值，按唯一性的含义规范化：catalog 会去掉名字两端的空白并转成小写，所以 "Contoso" 和 " contoso " 是同一个名字。空的键会被拒绝，不是合法文本的键（代理对只有一半）也是：命令会失败。
- 唯一性的**范围**是聚合的类型和租户：另一个租户可以持有同一个键，另一种类型的聚合也可以，所以品牌和分类可以同名。`reserve(namespace, key, ReservationTenancy.SYSTEM)` 让一个键在该类型的所有租户之间唯一。
- `reserve` 是一个 `suspend` 函数。

## 预留会经历什么 {#what-happens-to-a-reservation}

1. `reserve` 为这个聚合把键记为**待定**：一次持有，有自己的 id 和一个过期时间。
2. 决定的事件追加时，带上它预留的键和这次持有的 id，除非决定是拒绝。从这时起键就归这个聚合，无论什么过期；随后由读取日志的内置订阅 `wow.reservation` **确认**这个预留。
3. 当确定事件没有追加时（决定被拒绝、版本冲突后命令重新决定，或者决定失败），这次尝试**放弃它的预留**。结果未知时它保留预留，因为事件可能已在日志里。进程先崩溃时，就让预留过期。

预留过期本身不会让键空出来。它背后的尝试可能已经提交、只是还没有确认，或者它的追加得到的是「未知」。所以另一个聚合请求这个键时，先在日志里查这次尝试的请求：它带着这个键提交了，它的聚合此后也没有释放过，键就为它确认，请求者被拒绝；只有没有提交的尝试，或者决定里[又释放了它](#release-a-key)、提交时不带这个键的尝试，才放开这个键。

预留被接手时，这次尝试的追加可能仍在途中：尝试在预留 30 秒的存活时间过后仍然活着，追加卡住了。所以另一个聚合拿走键之前，会先在日志里作废这次尝试的请求。卡住的追加随后撞上作废记录，什么都不提交，它的命令得到 `wow.command.request-voided`（409）。用同一个请求 ID 重试得到同样的回答：要用新的请求 ID 重新发送命令。如果两次的聚合 ID 都由 Wow 选定，重试就不会被它自己先前的尝试作废：先前的尝试崩溃后，重试的创建命令可以从它那里接手这个键，因为无论各次尝试拿到的 ID 是什么，一个请求只提交一次。如果 ID 由调用方选定，同一个请求 ID 发给其中两个，就算作两个请求：第一个的预留过期后，第二个会作废它，自己也可能得到 `wow.command.request-voided`。所以给每条命令各自的请求 ID。作废记录永不删除，Wow 的读取与查询都看不到它（[PostgreSQL](../operate/postgresql)、[MongoDB](../operate/mongodb)）。

聚合已经持有的键，无论某次尝试做了什么都保持持有，所以重新决定一条命令永远不会丢掉它。预留聚合已经持有的键、随后又没有释放它的决定，会为它自己的提交再持有一次这个键，这样较早一次重命名迟到的释放永远不会释放它。这在提交之前要调用预留存储三次，而空闲的键只要一次；提交之后，订阅还要读写各一次。所以每次更新都预留的领域会在每条命令上付出这些调用。在值改变时才预留键。

提交发现自己的键不在了（例如它的那一行被手工改过），不会把键拿回来：在这期间，可能已经有人得知这个键是空闲的。内置订阅会改为停放这个聚合，由操作员决定这个值归哪个聚合（[故障排查](../operate/troubleshooting#a-commit-lost-its-reserved-key)）。

## 释放一个键 {#release-a-key}

值改变时释放它旧的键。`DecideScope.release(namespace, key)` 在事件追加之后释放聚合持有的一个键：释放与事件一起提交，事件没有追加时什么都不释放。重命名在同一次决定中预留新键、释放旧键：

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

新旧两个键可能是同一个：这里就是同一个名称换了写法。品牌比较了它们，但不作比较的决定也不会丢键。一次决定对同一个键既预留又释放时：

- 聚合在决定之前就持有的键保持持有，不论先调用哪一个；
- 这次决定自己先预留、随后又释放的键会让出，就像从未预留过。所以一次要拿几个键的决定，发现最后一个已被占用时，可以释放其余的，仍然提交一个事件。

## 已删除的聚合与它的键 {#a-deleted-aggregate-and-its-keys}

删除聚合不会释放它的任何键，这是有意的。内置的 `DeleteAggregate` 只改变聚合的元数据，不改变别的，所以由内置的 `RestoreAggregate` 恢复的聚合仍持有它的键，在它被删除期间也没有别的聚合拿走它们。

如果聚合被删除期间它的键应当空出来，就在它自己的删除命令里让出这个键，在它自己的恢复命令里把键拿回来。恢复命令声明为 `@OnCommand(onDeleted = true)`，这样已删除的聚合也会受理它：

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

- **删除**随它的 `AggregateDeleted` 一同提交时释放 slug，删除提交之后，别的文章就可以拿走这个 slug。
- **恢复**再次预留 slug。slug 空闲时，它连同预留一起提交 `AggregateRestored`。如果期间别的文章拿走了 slug，`reserve` 返回 false，恢复被拒绝：那篇文章保留 slug，这一篇仍是已删除的。
- **恢复一篇没有被删除的文章**不改变任何东西：内核会去掉没有被删除的聚合上的 `AggregateRestored`，没有留下任何事件的决策就是未改变（[聚合](./aggregates)）。
- **不要内置的 `RestoreAggregate`。**内置的恢复不经过聚合的任何代码，它会在不预留 slug 的情况下把文章恢复回来，而 slug 此时可能被别的文章持有，于是两篇存活的文章会显示同一个 slug。`@AggregateRoot(lifecycle = [...])` 列出聚合受理的内置生命周期命令；这篇文章既不列 `RestoreAggregate` 也不列 `DeleteAggregate`，所以删除和恢复它的只有它自己的命令。
- **内核会坚持这一点。**一个仍受理内置 `RestoreAggregate` 的聚合，若它的某个决定删除了它并释放了一个键，该决定以 `wow.command.undeclared-event` 失败，什么都不提交："docs.article handles the built-in RestoreAggregate, which restores it without running its code, so its decision of RemoveArticle may not produce AggregateDeleted while it releases keys of article-slugs: restored, the aggregate would not hold them. Leave RestoreAggregate out of @AggregateRoot(lifecycle) and restore it by a command of its own, @OnCommand(onDeleted = true), that reserves them again; it committed nothing." 聚合自己对其删除命令的规格测试就会发现它。

规格：slug 空闲时与 slug 被拿走时：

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

## 把键移给另一个聚合 {#move-a-key-to-another-aggregate}

预留属于正在决策的聚合，并随这个聚合的事件一起提交。`reserve` 和 `release` 只为正在决策的聚合起作用：一次决策只释放它的聚合持有的键，也没有任何决策能接管另一个聚合持有的键。**在一个聚合内**，改键是一次决策：预留新键并释放旧键，如上面的改名所做。**在聚合之间**，按持有者更换期间可以发生什么来选做法：

| 这次更换必须做到 | 做法 |
| --- | --- |
| 可以输给并发的请求，并且有一段时间没有聚合持有这个键 | [经 Saga 交接](#handover-through-a-saga)：键仍是各聚合自己的预留 |
| 任何时刻都有持有者，中间没有别的聚合能拿走它 | [把键建成一个独立的聚合](#key-held-as-an-aggregate)，即槽位：槽位的一次提交就换掉持有者 |

为什么持有者不能在自己的决策里把预留交给另一个聚合：那样键就由一个从未为它提交过的聚合持有，接收方日志里一次迟到重放的释放就可能放掉它，而不存在、已删除或拒绝接收的接收方永远交不回它。要让这件事成立，还需要接收方自己的一次提交，那又回到了交接，只是多了一个新的存储操作；而槽位已经能在一次提交里换掉持有者。

### 经 Saga 交接 {#handover-through-a-saga}

想要这个键的聚合记下它的请求；Saga 让持有者交出键，即发一条持有者的命令，它的决策释放这个键；这条命令提交之后，再发一条请求方的命令去预留它。在释放与认领之间，别的聚合可能拿走这个键，所以认领可能被拒绝，Saga 随后撤回请求方的请求。交接要多出自己的命令和事件，切换是最终一致的：有一段时间没有任何聚合持有这个键。

`RequestDefault`、`GiveUpDefault`、`ClaimDefault` 和 `WithdrawDefault` 是这个例子（「每个租户至多一个默认模板」）自己的命令；图里的注解和调用是 Wow 的：

```mermaid
sequenceDiagram
    participant X as Template X (wants the key)
    participant S as Saga
    participant Y as Template Y (holds the key)
    X->>X: decide function: RequestDefault, no reserve yet
    X-->>S: @OnEvent DefaultRequested
    S->>Y: derived command GiveUpDefault
    Y->>Y: decide function: scope.release(namespace, key)
    Y-->>S: @OnEvent DefaultGivenUp (the key is free once it commits)
    S->>X: derived command ClaimDefault
    alt scope.reserve(namespace, key) is true
        X->>X: DefaultClaimed
    else another aggregate took the key meanwhile
        X-->>S: @OnRejected of ClaimDefault
        S->>X: derived command WithdrawDefault
    end
```

从聚合出发的每条箭头都是一次提交：它的事件是 Saga 的输入，派生出的命令由它自己的目标决定，且只决定一次（[编写 Saga](./sagas)）。交接进行时，键在 Y 的释放提交之前由 Y 持有，之后在 X 的认领提交之前没有人持有：这段时间里没有默认模板，同类型的任何别的聚合都可能拿走这个键，认领因此可能被拒绝。被拒绝时 Y 已经交出了键，键属于拿走它的聚合：Saga 撤回 X 的请求，选新的默认模板留给一条新的命令。必须看到切换完成的读取方，要等认领的提交，而不是第一条命令的提交。

### 把键建成一个独立的聚合 {#key-held-as-an-aggregate}

当键一刻也不能空出时，把它建成一个聚合：一个**槽位**，id 就是键，状态写明持有者。这样更换持有者就是槽位的一条命令，按它的状态决策、只提交一次，所以没有哪一刻没有持有者，中间也没有别的聚合能拿走这个键。这里不涉及预留：聚合的 id 在它的类型和租户内唯一，所以每个键只有一个槽位。同时发来的两次选择按槽位的版本排序：后一次在前一次设定的持有者上重新决策，并取代它。

对于「每个租户、每种类型至多一个默认模板」，槽位的 id 是模板的类型（`invoice`），租户是模板所在的租户，`ChooseDefaultTemplate` 是唯一更换持有者的命令：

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

- **真相是槽位的状态。** 查询某种类型的默认模板时读槽位，以类型为它的 id（[读取状态](./reading-state)），而不是读模板上的标记，它们会稍晚才跟上。要发给「默认模板」的命令，先读槽位。
- **槽位看不到模板**，任何聚合都看不到别的聚合：选择一个模板之前先确认它存在，模板不在了时，由它自己对 `MarkDefault` 的拒绝来说明。
- **键是聚合 id**，所以要遵守[聚合 ID 的规则](../reference/http#aggregate-ids)：可能含 `/`、`;` 或 `\`，或超过 256 个字符、UTF-8 编码后超过 512 字节（170 个汉字）的键，要编码或取哈希后再作为 id。与预留键不同，id 按原文保存、按原文写进日志行，所以个人数据一律取哈希后再作为 id。

两者都像任何聚合和 Saga 一样测试（[测试领域代码](./testing)）：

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

## 跨聚合类型唯一的键 {#a-key-unique-across-aggregate-types}

一个键只在同一类型的聚合之间唯一。当一个值必须跨类型唯一时，例如用户和组织共用的电子邮件地址，就把这种唯一性建模为一个独立的聚合，如[上面的槽位](#key-held-as-an-aggregate)：以键为 id 的聚合（或持有这些键的聚合）由其他聚合通过它的命令来认领，由它自己的决策说明每个键归谁。

不要直接用个人数据（例如这个电子邮件地址）作 id：先取哈希，用哈希作 id。与[预留键](#what-is-stored-of-a-key)不同，聚合 id 会按原文写进日志的每个条目（日志永不删除），以及快照、URL 和日志行。由一个聚合持有这些键时也一样：它的事件写下的键会一直留在日志里。

## 预留保存在哪里 {#where-reservations-are-kept}

一个聚合类型的预留与它的日志保存在一起，位于 `wow.aggregates.[<context>.<aggregate>].log.store` 指定的存储（或默认的日志存储）中，每个类型有自己的表或集合：`wow_reservation__<context>__<aggregate>`。因此预留与它所属的提交一样持久。它们取代了 9.x 的 `PrepareKey`；migrate-data 会导入 9.x 已确认的键（[迁移数据](../migrate/data)）。

### 键保存成什么 {#what-is-stored-of-a-key}

键常常是邮箱地址或用户名，而日志永不删除。所以凡是 `reserve` 或 `release` 给出的键，Wow 都不保存它的原文。日志的条目与预留里都只有它的**摘要**：下面这段 UTF-8 文本的 SHA-256，写成 64 位小写十六进制

```text
<上下文>.<聚合>
<租户，跨租户唯一的键为空>
<命名空间>
<键>
```

四行之间各一个换行，末尾没有。摘要在决定给出键的地方就算好，所以存储、日志行和框架的回答里都看不出键的原文。你自己的事件、拒绝和日志怎样提到它，由你决定（[事件中的个人数据](../operate/security#personal-data-in-events)）。

要查谁持有某个键，先算出它的摘要，再到该类型的表或集合里查，两种数据库里都叫 `key_digest`。以决定给出的键为准，即规范化之后的键。例如租户 `(0)` 中的用户 `alice@example.com`：

```bash
printf '%s\n%s\n%s\n%s' 'shop.user' '(0)' 'user.email' 'alice@example.com' | shasum -a 256
```

- **摘要是假名化，不是匿名化。** 没有人能再从表里读出键，但能读到存储的人猜一个值，就能验证它对不对。在法律上它仍是个人数据：存储要像以前一样保护。
- **同一个值的摘要各不相同**：不同的租户、命名空间、聚合类型或服务里，摘要都不同，所以不能凭摘要把一个人的键跨这些范围对应起来。
- **其中没有秘密。** 加一个秘密的盐，一旦丢失，所有键的唯一性就都丢了，而且它永远不能更换。

## 测试 {#test-it}

`aggregateSpec` 对着一个内存存储运行预留。`givenReservation` 先为另一个聚合预留一个键，这样测试可以检查键被占用时命令会被拒绝；`holds(namespace, key)` 说明被测的聚合是否持有某个键：见[测试领域代码](./testing)。
