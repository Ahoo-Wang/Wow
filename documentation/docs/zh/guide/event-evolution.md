---
title: 演进事件
description: 用修订号和升级函数改变事件，而不改写日志；重命名命令和事件、让事件退役，以及改变状态的结构。
outline: deep
---

# 演进事件

日志从不改写，所以今天写下的事件，在聚合存在的整个期间都会被读取。事件的形状必须改变时，它的类说明它现在是哪个修订号，再由一个小函数在读取时升级每条较旧的记录。本页说明哪些改变什么都不需要、哪些需要新的修订号，以及怎样重命名或退役一个事件。模型见[决定与演化](../concepts/programming-model#events-change-over-time)。

## 什么都不需要的改变 {#changes-that-need-nothing}

增加一个带默认值的可选字段，不需要新的修订号：没有这个字段的旧记录会以默认值读取。只增加读者可以忽略的内容的改变也一样。但给 Jackson 不是照常读取的类新增字段，需要新的修订号（[旧节点怎样对待新字段](#what-an-older-node-does-with-a-new-field)）。

但发布事件流的聚合给事件增加 `@Sensitive` 值是例外：滚动升级期间，旧代码的节点也会发布新节点的事件，并原样发出这个值，因为它的 schema 在那里没有标记任何要脱敏的东西。所以在同一修订号下增加这样的值，`checkWowManifest` 会失败，无论它在哪里：被标记的属性、新增对象里的属性、数组的元素或映射的值、多态类型新增的备选，或事件引用的类型新增了它。应带着升级函数提高事件的修订号：旧节点不发布它不认识的修订号的事件，它会重试并停泊这个聚合，直到新节点接管。若改为把这次破坏性改变记录进基线，就是接受在最后一个旧节点停下之前，旧节点可能原样发布这个值。

其他所有改变（删除、重命名字段或改变字段类型、字段含义的变化、必填字段）都需要新的修订号；删除或重命名字段时，也可以改用一个注解。

### 放弃或改名的字段 {#a-field-given-up-or-renamed}

事件在一个修订号下读取什么，是固定的。Wow 的 JSON 会略去类中没有的名称，所以原地删除或重命名的字段，会在每次从日志重放时丢掉它的值，而没有任何提示。`checkWowManifest` 在每个版本上都拒绝这样的改变，也没有标志能记录它；基线已经列为删除的字段（`eventTombstones`）同样拒绝。在同一修订号下，存储的名称只能以两种方式不再被读取，事件自身和它持有的每个类都一样：

- **放弃**：在原来有这个字段的类上写 `@JsonIgnoreProperties("note")`。字段改为计算属性时，写 `@JsonIgnoreProperties(value = ["note"], allowGetters = true)`；不写 `allowGetters`，这个属性就不再写出。`ignoreUnknown = true` 没有点名任何字段，所以什么也没有放弃。
- **改名**：在唯一一个接管其值的、同类型的新属性上写 `@JsonAlias("note")`，且这个类由 Jackson 照常读取（见下文）。为自己的调用方保留的旧名 getter 要标上 `@get:JsonIgnore`。

写在值类型上，一次就对持有它的每个事件生效；只要事件还在这个修订号，就要一直保留：放弃的名称不能再用，别名既不能去掉也不能移走。其他与别名有关的改变也都拒绝：把别名写在与它并存的、已放弃的或计算得出的名称上，或者重新使用旧名。构建不去推断存储的记录是否仍能读取，所以也会拒绝少数读得出来的改变，例如把改名改回去，或再改一次名。出路总是新的修订号和它的升级函数。

事件里有的名称，Manifest 说会读取，而 Jackson 或它的某个版本会略过，构建会停下：

- 类上或持有它的属性上的 `@JsonIncludeProperties` 没有列出某个旧名：把它也列进去；
- 映射，或带 any-setter（`@JsonAnySetter`）的类，用了这样的列表，于是只收到列表里的名称：去掉列表；
- 记录类（record）的某个旧名同时是它忽略的一个属性，例如标了 `@JsonIgnore` 的 `getNote()`：去掉那个属性。

原来接收任何名称的对象（例如映射）改为只有自己的属性时，需要新的修订号：没有什么能说明它持有过哪些名称。带 any-setter 的类新增计算属性时也一样，除非这个类放弃这个名称：any-setter 不再收到它。自己写的读取器，构建相信它：它是否仍能读取存储的值，由你的测试说明。

放弃名称只对存储的事件有效。命令也持有这个类时，仍然发送这个名称的调用方会被拒绝，与类没有的任何属性一样（`unknown-property`）。

### 旧节点怎样对待新字段 {#what-an-older-node-does-with-a-new-field}

滚动升级期间，接管了聚合的旧节点读新节点的事件时，会略过新字段，按自己的代码计算状态。它写的快照会写明略过了哪个字段（[快照](../reference/protocols#snapshot)），新节点不从这样的快照开始：命令和 `GET .../state` 在新节点上都从日志计算状态。

**已存的快照会自行改正**，不需要新的提交，也不必提高 `stateRevision`。旧节点写下这样的快照时就把它标记为过时，类型自己的存储与查询副本都一样。新节点在接下来的几轮维护（每 5 秒一轮）里从日志重写它；在缓存之外加载了这个聚合时，还会更早地在后台重写。在那之前，这个类型的列表、计数与聚合读到的是旧节点的状态，并带上 `Wow-Rebuilding: true`；在此期间加载了它的 [CoCache](./extensions/cocache) `getAll`，之后最多再提供它十秒。

**不认识该字段的节点把快照留给认识的节点。** 它改正不了这份快照；它的后台重建和加载之后的重写，也都不会拿自己的状态覆盖新节点写下的同一版本。由你在旧节点上请求的重建和访问遍历则会写入，之后新节点再把它改正过来。状态也新增了字段时，它同样不从新节点的那份快照开始：每次未命中缓存的加载都重放日志，全部回滚之后要到聚合下一次提交为止。全部回滚之后，只要还留着旧节点写的、缺少该字段的快照，这个类型就一直回答 `Wow-Rebuilding: true`。旧节点起初隔一分钟、最后每 15 分钟再试一次，直到又有新节点运行，或者某个版本在 `@JsonIgnoreProperties` 里点名放弃这个字段（[放弃或重命名的字段](#a-field-given-up-or-renamed)）。导入的事件带有没有任何类读取的字段时也一样：点名放弃它。

**旧节点发布出去的会留下来**，直到聚合下一次提交；若该聚合此后不再提交，没有任何机制会自行重写它们：因为 Sink 的检查点已经越过那次提交，ClickHouse 当前状态行、状态主题上的记录，以及别的业务服务或应用自己的投影据此产出的结果不会再被写入。要从日志重填 ClickHouse，调高 Sink 的代数（[重建数仓](../operate/clickhouse#rebuild-the-warehouse)）。不能接受这一窗口时，就提高事件的修订号，并写一个原样返回记录的升级函数：旧节点会停在这个事件上，而不会在缺少该字段的情况下计算并发布状态，新节点接管之前，这个聚合在旧节点上的命令会失败。

由于发布的 `schemaFingerprint` 同样带着 ` without ` 后缀（`<fingerprint> without <Event>:<class>.<field>, ...`，超过 128 个时为 ` without *`，见[快照](../reference/protocols#snapshot)），发布完成后在 ClickHouse 当前状态表上跑一条查询就能列出所有带略过字段的行（也包含导入时略过字段的行；状态主题上的 `state.schemaFingerprint` 带着相同的后缀）：

```sql
SELECT tenant_id, aggregate_id, version, schema_fingerprint
FROM shop__order__state FINAL
WHERE schema_fingerprint LIKE '% without %'
-- 按单个字段筛选（同时保留超过 128 个而截断为 `without *` 的行）：
-- AND (
--   has(splitByString(', ', substring(schema_fingerprint, position(schema_fingerprint, ' without ') + 9)),
--       'OrderPlaced:com.shop.OrderPlaced.discount')
--   OR endsWith(schema_fingerprint, ' without *')
-- )
```

节点对它略过的每个字段记一行 `WARN` 日志，写明事件、类和字段。出路有两条：完成升级；或者，当以后的版本都不再读这个字段时，在类上用 `@JsonIgnoreProperties("field")` 点名它。`@JsonIgnoreProperties(ignoreUnknown = true)` 没有点名任何字段，在这里不起作用。

反过来也一样。新版本从事件的类里去掉了一个字段时，它的快照会写明这个字段；仍然读取它的旧节点就从日志计算状态。如果这时日志里已有旧节点不认识的事件，读取就会失败，这个聚合在旧节点上的命令也会失败。所以去掉字段时应提高修订号，或在 `@JsonIgnoreProperties` 里点名它。新的事件类型要先让每个节点能读取，再由节点提交；提高修订号则在能读取的同时就写入 `n + 1`，所以滚动升级结束之前，遇到它的旧节点会让这个聚合的命令失败，它的订阅会停放这个聚合（[升级部署](../operate/upgrades#your-code-events)）。

能说明的只有字段。还有一些值，旧节点会读成别的而没有任何提示，所以依赖它们的改变也要提高修订号：

- 旧的类会读成默认值的新枚举常量或新子类型（`@JsonEnumDefaultValue`、`defaultImpl`）。不过，状态自己持有这个枚举或多态类型时，它的结构随之不同，较新的节点不会接着用旧节点的快照；
- 给 Jackson 不是照常读取的类新增字段：带有 `@JsonUnwrapped` 成员的、列出要读哪些字段的（`@JsonIncludeProperties`）、接收任何字段的（`@JsonAnySetter`），以及由自己的读取器、转换器或构建器读取的，无论写在类上还是写在持有它的属性上；
- 旧的类有同名属性、却不读取它的字段：计算属性，或标了 `@JsonIgnore`、`@JsonProperty(access = READ_ONLY)` 的属性。

在同一修订号下以这两种方式新增的字段，`checkWowManifest` 都会拒绝，只有标了 `@JsonIgnore` 的除外，因为 Manifest 里看不到它。除了上面列出的，它不再追问类是怎样读取的；带 `@JsonAppend` 的类，以及由用 `@JsonIgnoreProperties` 点名了字段的属性持有的类，也算作不是照常读取的，所以也会拒绝一些旧节点其实能发现的字段。

升级函数在较早修订号的记录里留下的字段，例如改名字段的旧名，也不会说明。这些记录已经在日志里，提高事件的修订号没有用：以后的版本要重新读取这样的字段时，[提高状态的修订号](#change-the-state-s-structure)，让快照重新计算。

## 提高修订号 {#raise-the-revision}

事件的类用 `@Revision(n)` 标明它当前的修订号；没有标注的事件是修订号 1。视图存储的 `ViewCreated` 在修订号 2 中增加了视图的 `kind`：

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

## 升级较旧的记录 {#upgrade-the-older-records}

每个较旧的修订号都有一个升级函数，标注 `@Upgrade(event = X::class, from = n)`，把存储的修订号 `n` 的 JSON 变成修订号 `n + 1`。一个现在是修订号 3 的事件，其修订号 1 的记录会先经过从 1 开始的升级，再经过从 2 开始的升级：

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

- 升级函数是顶层函数，或者 `object` 或伴生对象的成员；不能是私有的。
- 它写在事件的类上，即像这里一样写在伴生对象里，或者写在聚合所在模块的任意位置。写在类上，它就在事件的 api 模块里，随事件到达每个依赖该模块的模块，并且必须是公开的。一条链可以从两处取升级函数；一个修订号只有一个升级函数。
- 它接收并返回 Jackson 3 的 `JsonNode` 或 `ObjectNode`（`tools.jackson.databind`）：它处理的是记录，而不是类，因为类已经与记录对不上了。
- 它是纯函数：没有 I/O，没有服务，也不挂起。它可以失败，就像视图的升级函数在读不了某条记录时那样；这时读取失败，并指出是哪条记录。
- 修订号为 `n` 的事件，从修订号 1 到 `n - 1` 每个都恰好需要一个升级函数。缺口或重复会让编译失败。

凡是读取日志的地方都会升级记录：加载聚合时，以及订阅读取它的事件时，所以处理函数看到的永远是当前的类。发布的事件流中每条记录的修订号，是发布它的节点的修订号：滚动升级期间，较早代码的节点发布的是较早的修订号。

### 随类而行的升级函数 {#an-upgrade-that-travels}

写在事件类上的升级函数在事件的 api 模块里，另一个依赖这个模块的服务中的类型化处理函数，靠它读取发布的事件流中较早的修订号（[发布与消费事件流](./published-streams#events-the-subscriber-has-no-class-for)）。在那里它升级的是发布出去的记录，而不是存储的记录，所以另有三条规则：

- **它不读被脱敏的值。** 发布的记录里，`@Sensitive` 值已经是掩码，只写的值已被删去。升级函数不得从它们推导值，也不得在它们缺失时失败：生产者升级存储的记录再脱敏，消费者升级脱敏后的记录，两者必须一致。在生产者的测试中用 `expectUpgradesReadPublishedRecords(record)` 检查：它对一条较早修订号的记录，按事件的 schema 脱敏，以两种次序运行事件的升级函数，结果不同就失败。
- **它是公开的，是 api 的一部分。** 改变它的行为，就改变了消费者换上新 api 之后读取较早记录的方式。
- **它是纯函数**，与所有升级函数一样。抛出异常会让消费者的订阅挂起这个聚合；原因写明事件的类和修订号，不写值。

新标为 `@Sensitive` 的值，在较早修订号的记录中是原样发布的；升级函数不会给它加掩码，因为消费者早已能读到这些记录。

要让已经写在领域模块里的升级函数随类而行，把它移到事件的伴生对象里：两处都写就是同一修订号的两个升级函数，编译出错。在再次提高修订号之前，先带着它发布 api（[升级部署](../operate/upgrades#move-an-upgrade-to-the-event-s-class)）。

对发布事件流的聚合，`checkWowManifest` 在兼容线内不让类型化消费者能读到的、类在 api 模块中的事件的最早修订号升高：提高了修订号而升级函数留在领域模块，或把升级函数从类上拿走，都会失败（[兼容检查](./manifest#the-compatibility-check)）。升级函数全在领域模块的事件维持原样即可通过，它的下一个修订号只要把通往它的那个升级函数写在类上，也能通过。

## 重命名命令或事件 {#rename-a-command-or-an-event}

命令或事件按它的名字存储和路由，名字是类的简单名，除非 `@Name` 指定了别的；它须合乎[每个名字共守的规则](./aggregates)（`[A-Za-z][A-Za-z0-9_-]*`），由编译器把关。用内核 DSL 手写的模型也这样命名；它给出的名字与类的 `@Name` 不一致，或最后一段不合这条规则时，构建模型即失败，所以日志里不会出现 Manifest 没有的名字。要重命名类，又要继续读取以旧名字写下的内容，就用 `@Alias("OldName")` 列出旧名字；挂载命令（`@MountedCommand`）与其他命令一样。不带点的值是同一聚合中的旧名字；带点的值是完整类型名 `context.aggregate.Name`，用于从另一个聚合移过来的类。

别名是服务自己的：它让服务的日志仍可读，服务之外的读者看不到它。改名的命令保住它的发送方：按较早契约发送的一方发出旧名字，服务把它读作这条命令。Saga 计算派生请求 ID 时也使用命令的**第一个** `@Alias`（没有别名时使用当前名）：连续改名时始终把较新的旧名字追加在末尾，不要调整顺序、插到前面或删掉第一个别名，这样重投的提交仍派生相同的请求 ID（第一个别名变化时 `checkWowManifest` 会拒绝，`updateWowManifestBaseline` 记录这项变更时会告警）。命令的路由随新名字变化，所以旧路由的客户端会失效，`checkWowManifest` 把每条旧路由报告为删除。改名的事件会破坏它的读者，无论有没有 `@Alias`。发布的事件流和事件查询以新名字携带这个事件，按较早契约读取的一方不认识这个名字。事件流的订阅者从此收不到这个事件，事件查询的客户端则以它不认识的名字读到它，连同它的历史。所以 `checkWowManifest` 在兼容线内让这次改名失败（[兼容检查](./manifest#the-compatibility-check)）。每个消费方先换上新契约，这次改名随服务的下一个主版本发布。只想重命名类时，用 `@Name("OldName")` 保留事件的名字。

## 让事件退役 {#retire-an-event}

聚合不再有的事件就让它退役：删除它的类和演化函数，并在 `@AggregateRoot(retiredEvents = [...])` 中列出它存储的名字。加载聚合时会跳过它的记录，但这些记录所在的流仍算作版本，订阅越过它们的同时，在本上下文日志里仍按原提交中存下的位置为其余事件计算派生请求 ID 和 `invocationKey`。名字既不是某个事件的、也没有退役的记录，读取时仍会失败。

事件要在最后一次产生它的版本**之后**的发布中退役：先部署一个不再产生该事件但仍保留其类和演化函数的版本，等旧版本的所有节点都停止后，再在后续发布中让它退役。如果在停止产生事件的同一个发布里就让它退役，滚动升级期间会在没有任何失败或日志的情况下丢失该事件：旧节点仍可能提交该事件，而拥有 Sink 分区的新节点会在发布的事件流中略去已退役的事件（按较早契约运行的带类型处理函数永远收不到它），并且新节点加载聚合时也会跳过它，导致新节点上的状态与旧节点的决策不一致。Manifest 兼容检查在构建时无法拦下这种情况，因为 Manifest 不记录哪条命令会产生哪个事件（见[升级部署](../operate/upgrades#your-code-events)）。

## 改变状态的结构 {#change-the-state-s-structure}

快照按状态被序列化时的样子保存它。当存储的快照不再能读成状态，或者不再包含状态现在要推出的东西（某个演化函数的含义变了、字段被重命名或改了类型、历史必须计算出的新字段）时，提高 `@AggregateRoot(stateRevision = n)`。服务随后在后台原地从日志重建存储的快照。

给状态增加一个可选字段，不提高修订号服务也能运行，但存储的快照保持原样，直到它的聚合再次提交，或者有一次加载未命中缓存。这样的加载或历史读取从版本 1 重放日志，可空字段也一样，并让这一份快照在后台重写，下一次就从它开始。状态读取是[有上限的](./reading-state#replaying-is-bounded)，所以历史很长时，第一次读取可能被拒绝：历史很长的类型也要提高修订号。没有人加载的聚合保留它的旧快照。另有存储的查询副本随类型自己的快照一并重写，所以只有副本是旧的，要等下次提交或重建。查询在还没有重写的快照里把这个字段当作 null。对还没有人设置过的可空字段，这是对的；对从不为空的字段（`val urgent: Boolean = false`）和计算属性，这是错的：查询 `urgent = false` 会漏掉快照里没有这个字段的每个聚合。`checkWowManifest` 的报告会指出每个这样的字段，以及能让快照重写的状态修订号；`updateWowManifestBaseline` 记录这项改变时会就它告警。在类体中声明的（`var urgent: Boolean = false`）或由没有默认值的构造参数声明的从不为空的字段不是可选的，而是必填的：报告同样会为它指出修订号，并且无论修订号如何都把这项改变视为[破坏性的](./manifest#the-compatibility-check)。这两个任务都看不出本应有值的可空字段：默认值不是 null 的（`val level: Int? = 0`），或者历史必须计算出的。这样的字段要由你自己提高修订号。

## 对端也看得到 {#peers-see-it-too}

api 模块的事件和聚合的状态是上下文契约的一部分：对端从发布的事件流读取它们。Manifest 的兼容检查把每次构建与提交的基线比较，会让破坏读者的改变失败，例如删除字段或改变字段类型，无论修订号怎么说，直到服务的下一个主版本。让服务自己的日志不可读的改变（删除事件而不停用它、删除别名，或在同一修订号下原地改变结构、丢失字段），它在每个版本上都让构建失败：没有哪个主版本能重新读取那段历史。这项检查见[一份契约](../concepts/contract#compatibility)。

## 测试 {#test-it}

`aggregateSpec` 中的 `givenRecords` 按日志保存的样子提交记录，所以测试可以从较旧修订号的记录加载聚合（经过它的升级函数），或者从退役事件的记录加载聚合，并检查它最终的状态：见[测试领域代码](./testing)。
