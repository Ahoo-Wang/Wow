---
title: 演进事件
description: 无需重写历史事件日志，安全演进领域模型多年——快速决策表、@Revision + @Upgrade 升级函数、重命名、事件退役与状态修订号。
outline: deep
---

# 演进事件

Wow 从不改写已提交的历史事实，今天写入的事件在聚合的整个生命周期里都必须可读。无需高风险的停机数据迁移，Wow 结合**编译期 Manifest 兼容检查（`checkWowManifest`）**、**原地 `@JsonAlias` / `@JsonIgnoreProperties` 演进**与**纯函数 `@Revision` + `@Upgrade` 升级函数**，让服务在滚动升级中平滑演进。

## 这次变更该怎么做？ {#which-evolution-change-do-i-need}

| 你想做的变更 | 正确做法 | 需要升 `@Revision` 吗？ |
| --- | --- | --- |
| 新增带默认值的可选非敏感字段 | 直接加字段（普通 Jackson 类） | 否 |
| 向发布事件流的聚合事件新增 `@Sensitive` 字段 | 升 `@Revision` + 写 `@Upgrade`，避免滚动升级期间旧节点明文发布 | 是 |
| 重命名字段（类型不变、普通 Jackson 类） | 在新字段加 `@JsonAlias("oldName")`（或升 `@Revision`） | 可选 |
| 不再读取某个废弃字段 | 在类上加 `@JsonIgnoreProperties("oldField")`（或升 `@Revision`） | 可选 |
| 改字段类型、改为必填或改变业务语义 | 升 `@Revision(n)` + 写 `@Upgrade(event = ..., from = n - 1)` | 是 |
| 仅重构 Kotlin 类名、不改线上/存储名 | 类上保留 `@Name("OldName")` | 否 |
| 修改命令或事件的线上/存储名 | 加 `@Alias("OldName")`（事件改名破坏下游消费，需在下一个主版本发布） | 否 |
| 永久退役某类事件 | 版本 N 停止产生；版本 N+1 删除类并加入 `@AggregateRoot(retiredEvents = [...])` | 否 |
| 调整快照状态结构或演化逻辑 | 提升 `@AggregateRoot(stateRevision = n)`（后台从日志自动重建快照） | 仅升状态修订号 |

CI 校验的兼容、破坏与不可读变更完整清单，见[兼容性规则参考](../reference/compatibility-rules)。

## 无需额外处理的变更 {#changes-that-need-nothing}

在普通 Jackson 类上新增带默认值的可选字段无需升级修订号：旧记录会自动按默认值反序列化。

有两种情况例外，必须提升 `@Revision`：
1. **向发布事件流的聚合新增 `@Sensitive` 值：** 滚动升级时旧节点不认识新脱敏标记，会把它原样发布；`checkWowManifest` 会要求升级修订号，使旧节点停止发布而不是泄露明文。
2. **向非普通 Jackson 类新增字段**（含 `@JsonUnwrapped`、`@JsonIncludeProperties`、`@JsonAnySetter`、自定义反序列化器/转换器，或原本带 `@JsonIgnore` / `READ_ONLY` 的属性）。

仍持有 `@JsonUnwrapped` 成员、开放对象或 `Optional` 的事件不再能构建（[原因与改写方式](../reference/schema-and-serialization#shapes-only-a-service-route-may-hold)）：请提升它的 `@Revision`，并用 `@Upgrade` 把值移到普通写法所在的位置。

### 放弃或重命名字段 {#a-field-given-up-or-renamed}

直接删除或原地重命名已存储字段会在重放时静默丢数据，`checkWowManifest` 在任何版本都会拒绝。若希望保持在同一修订号，必须显式声明：

- **放弃字段：** 在类上标注 `@JsonIgnoreProperties("note")`（若改为计算属性，加 `allowGetters = true`）。`ignoreUnknown = true` 未点名字段，不能替代。
- **重命名字段（同类型、普通类）：** 在新属性上标注 `@JsonAlias("note")`（若保留旧名的 getter 给内部调用，须标 `@get:JsonIgnore`；但 Java record 与含 `@JsonAnySetter` 的类上被忽略的属性会遮蔽该名称，须直接删去该 getter）。

一旦声明，被放弃的名称不得复用，别名在该修订号内不得撤回或挪动；后续如需再改请升 `@Revision` + `@Upgrade`。完整的 Jackson 扫描、已放弃与已失字段名规则见[Schema 与序列化参考](../reference/schema-and-serialization)和[兼容性规则参考](../reference/compatibility-rules)。

聚合或 Saga 调度的命令同样只有这两种方式，因为定时器存储着它的命令体；但命令没有修订号：声明之后，只要命令还在就一直有效，其他任何改变的出路都是为新的结构使用一个新命令（[Manifest 与兼容](./manifest#the-compatibility-check)）。

事件或命令里有的名称，若 Manifest 说会读取，而 Jackson 或它的某个版本会略过，构建同样会停下（[兼容性规则参考](../reference/compatibility-rules#giving-up-or-renaming-an-event-field-at-the-same-revision)）。

### 旧节点遇到新字段时会发生什么 {#what-an-older-node-does-with-a-new-field}

滚动升级期间，旧节点读到新节点写出的新字段时会忽略它、记录一条 `WARN`，并在写出的快照 `schemaFingerprint` 上打上 ` without <Event>:<class>.<field>` 标记（[快照协议](../reference/protocols#snapshot)）。

- **快照自动自愈：** 新节点会跳过带省略字段标记的旧快照，加载时直接从日志重算，并在后台每 5 秒自动重写过期快照（期间查询返回 `Wow-Freshness: rebuilding`）。
- **已发布流与 ClickHouse：** 旧节点已发布的数据会保留至下次提交；发布后可用下述查询排查 ClickHouse 中受影响的行（如需全量重刷可提升 Sink 代次，见[重建数仓](../operate/clickhouse#rebuild-the-warehouse)）：

```sql
SELECT tenant_id, aggregate_id, version, schema_fingerprint
FROM shop__order__state FINAL
WHERE schema_fingerprint LIKE '% without %'
-- To narrow to one field (still keeping overflowed `without *` rows):
-- AND (
--   has(splitByString(', ', substring(schema_fingerprint, position(schema_fingerprint, ' without ') + 9)),
--       'OrderPlaced:com.shop.OrderPlaced.discount')
--   OR endsWith(schema_fingerprint, ' without *')
-- )
```

若业务不能接受这段短暂的滚动窗口，请提升 `@Revision` 并附带透传 `@Upgrade`，让旧节点直接拒绝新事件直至升级完成（[升级部署](../operate/upgrades#your-code-events)）。

## 提升修订号 {#raise-the-revision}

用 `@Revision(n)` 声明当前修订号（未标注默认为 `1`）。下方 `ViewCreated` 在修订号 `2` 中新增了 `kind`：

<!-- sample: platform/view-store/view-store-api/src/main/kotlin/me/ahoo/wow/viewstore/api/view/ViewEvents.kt#view-created -->

```kotlin
/** Revision 2 records the [kind]; a 9.x record (revision 1) has none, and is read with its config's `kind`. */
@Summary("A view was saved")
@Revision(2)
data class ViewCreated(
    val definitionId: String,
    val title: String,
    val kind: ViewKind,
    val audience: ViewAudience,
    val appId: String,
    val config: Map<String, Any?>,
) {
    companion object {
        /** Reads a 9.x record as revision 2, with its config's `kind` ([withConfigKind]). */
        @Upgrade(event = ViewCreated::class, from = 1)
        @JvmStatic
        fun fromRevision1(node: ObjectNode): ObjectNode = withConfigKind(node)
    }
}
```

::: warning 提升修订号会使事件查询失去正文字段条件
在 `checkWowManifest` 中提升 `@Revision` 仍属于兼容变更（因为这往往是演进已存事实的唯一正确做法）。但事件一旦超过修订号 `1`，它声明的所有事件体字段在[事件查询](./event-queries#one-row-per-commit)中都不再支持过滤、排序、分组和指标计算——同一聚合下声明同名字段的其他事件也同样受影响，因为存储比对的是写入时的原始事件体而非升级后的结果。首次从修订号 `1` 提升时，`checkWowManifest`（以及 `updateWowManifestBaseline`）会发出警告，列出失去事件查询条件的精确字段以及共享这些字段的其他事件。若客户端或已保存视图需要对这些字段做条件查询或统计分析，请改用[投影](./projections)或[数据集](./datasets)。
:::

## 升级旧记录 {#upgrade-the-older-records}

为 `1` 到 `n - 1` 的每个旧修订号提供一个纯函数 `@Upgrade(event = X::class, from = n)`（缺口或重复会在编译期报错）。读取日志加载聚合与分发订阅时，记录会自动逐级升级，业务代码永远只面对最新的 Kotlin 类：

<!-- sample: platform/view-store/view-store-api/src/main/kotlin/me/ahoo/wow/viewstore/api/view/ViewEvents.kt#view-saved -->

```kotlin
/** Revision 2 records the [kind]; a 9.x record (revision 1) has none, and is read with its config's `kind`. */
@Summary("A view's config was overwritten")
@Revision(2)
data class ViewSaved(val kind: ViewKind, val config: Map<String, Any?>) {
    companion object {
        /** Reads a 9.x record as revision 2, with its config's `kind` ([withConfigKind]). */
        @Upgrade(event = ViewSaved::class, from = 1)
        @JvmStatic
        fun fromRevision1(node: ObjectNode): ObjectNode = withConfigKind(node)
    }
}

/**
 * A 9.x record of a view, with the `kind` 9.x did not record: it defined it as the config's own `kind` (its
 * [ViewKind]). A 9.x config without a kind, or with one that is no [ViewKind], fails the read: the view is not guessed
 * into a kind, and the read names the view.
 */
internal fun withConfigKind(node: ObjectNode): ObjectNode {
    val named = node.get("config")?.get("kind")
    val kind = requireNotNull(ViewKind.of(named?.takeIf { it.isString }?.stringValue())) {
        "A 9.x view's config has no kind among ${ViewKind.entries.filter { it != ViewKind.UNKNOWN }.map { it.value }}: " +
            "$named."
    }
    return node.put("kind", kind.value)
}
```

- **纯函数且非挂起：** 接收并返回 Jackson 3 的 `JsonNode` 或 `ObjectNode`（`tools.jackson.databind`），不可执行 I/O 或调用外部服务。
- **放置位置：** 写在事件类的 `companion object` 中（随 `*-api` jar 分发给所有消费方），或写在领域模块内（仅本服务使用）。

### 随事件流转的升级函数 {#an-upgrade-that-travels}

写在 `*-api` 事件类上的升级函数，同样会被消费已发布事件流的其他服务执行（[发布与消费事件流](./published-streams#events-the-subscriber-has-no-class-for)）。由于已发布记录在发出前已经过脱敏：

- **不可依赖 `@Sensitive` 或只写字段：** 在 `aggregateSpec` 中用 `expectUpgradesReadPublishedRecords(record)` 验证“先升级再脱敏”与“先脱敏再升级”结果完全一致。
- **保持公开与稳定：** 若把领域模块已有的升级函数迁到事件类 `companion object`，须先发布新版 `*-api` 再提升下一修订版（[升级服务](../operate/upgrades#move-an-upgrade-to-the-event-s-class)）。

## 重命名命令或事件 {#rename-a-command-or-an-event}

命令与事件默认按简单类名（或 `@Name`）存储与路由。

- **仅重构 Kotlin 类名：** 保留 `@Name("OldName")`，对线上协议和存储零影响。
- **变更线上/存储名称：** 加上 `@Alias("OldName")`（跨聚合迁移写全限定名 `other-ctx.agg.OldName`）以继续读取历史日志。Saga 与自定义路由重试推导派生命令请求 ID 时都会使用命令的**第一个** `@Alias`（无别名时用当前名称）：多次连续重命名时，务必把新的旧名追加在末尾，绝不重排、前置或删除首个别名（更改首个别名会导致 `checkWowManifest` 失败，且 `updateWowManifestBaseline` 记录时会发出警告）。由于事件改名会影响已发布流与事件查询消费方（命令改名会改变 HTTP 路由），`checkWowManifest` 将其视为破坏性变更，需在下一个主版本发布（[兼容性规则参考](../reference/compatibility-rules)）。

## 退役事件 {#retire-an-event}

删除不再使用的事件类及其 `onSourcing` 方法，并将原存储名列入 `@AggregateRoot(retiredEvents = [...])`。重放时内核会跳过已退役事件并保持流版本号连续；订阅同样跳过它们，同时保留其余事件在原提交中的位置以维持派生请求 ID 与 `invocationKey` 稳定。别的上下文的订阅从发布记录的 [`index`](../reference/protocols#state-event) 得到这个位置。

::: warning 务必分两个版本完成退役
先发布版本 **N** 停止*产生*该事件（保留类与演化函数）；待旧节点全部下线后，再在版本 **N+1** 删除类并加入 `retiredEvents`。在同一版本内直接退役会导致滚动升级期间旧节点提交的事件被新节点静默忽略（[升级部署](../operate/upgrades#your-code-events)）。
:::

## 调整状态结构 {#change-the-state-s-structure}

当已保存的快照不再匹配新的状态类或演化逻辑（重命名/改类型、修改推导规则、或新增需要被查询过滤的非空/计算字段）时，提升 `@AggregateRoot(stateRevision = n)`，服务会在后台自动从事件日志重建快照。

新增默认值为 `null` 的可空字段时，未重写快照仍可读作 `null`（缓存未命中时在[重放上限](./reading-state#replaying-is-bounded)内从日志重放），**但快照查询会持续报告 `Wow-Freshness: behind`**（启动时及每小时检查一次），直至所有旧形态快照（带有旧 `schema_fingerprint`，去除 ` without ` 后缀）都被重写——提高 `@AggregateRoot(stateRevision)`（并刷新 Manifest 基线）可提前一次性重建，并在重建封口后立即恢复 `current`；若同一次发布前有多个 PR 调整状态结构，发布前合升一次即可。在 **Elasticsearch** 上，`ddl: auto` 自动触发的映射重写保持 `_source` 不变，不会更新 `schema_fingerprint`，因此即使重写无错完成，未重写的历史快照仍会报告 `behind`（[后来映射的字段](../operate/elasticsearch#field-mapped-later)）。对于非空默认值、计算属性、重命名的状态字段以及从 `null` 收窄的类型，`checkWowManifest`（以及 `updateWowManifestBaseline` 的告警）都会直接提示应提升的 `stateRevision`，避免查询漏掉旧快照；即使不涉及这些情形，只要状态 JSON 形态指纹在 `stateRevision` 未变时发生变动（例如新增可空字段），两者也会发出告警说明 `Wow-Freshness: behind` 影响并给出下一个 `stateRevision`，同时不阻断更新基线。

## 测试 {#test-it}

在 `aggregateSpec` 中使用 `givenRecords(...)` 与 `expectUpgradesReadPublishedRecords(record)`，直接针对历史 JSON 负载验证升级链与退役事件（[测试领域代码](./testing)）。
