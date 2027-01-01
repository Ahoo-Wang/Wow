---
title: Manifest 兼容性规则
description: checkWowManifest 强制执行的增量、破坏性与不可读变更完整目录，涵盖基线工作流、滚动升级规则、数值宽度以及已放弃与已失字段名。
outline: deep
---

# Manifest 兼容性规则

本参考文档是 `checkWowManifest` 与 `updateWowManifestBaseline` 的权威规范。每个服务都将合并后的 Manifest 提交为 `manifest/baseline.json`，在合并前拦截破坏客户端的变更和导致历史不可读的变更。

日常使用指南见[Manifest 与兼容](../guide/manifest)与[演进事件](../guide/event-evolution)。

## 基线元数据与生成器修订号 {#baseline-metadata-and-generator-revisions}

`manifest/baseline.json` 记录两个兼容性头字段（而非服务的次版本或补丁版本号）：

- **`line`**：服务的兼容主版本线（例如 `10`）。
- **`generatorRevision`**：产出该基线的 schema 生成器修订号（当前为 `3`）。

当升级 Wow 提升了 `generatorRevision` 时，`checkWowManifest` 会先报告生成器修订号不匹配，并提示运行 `updateWowManifestBaseline`，避免误报破坏性变更。跨生成器修订号更新基线时，仍会按常规规则对比命名结构（上下文、聚合、命令、事件、修订号、别名、调度、订阅），同时接受 `$defs` 格式演进。修订号为 `1` 或 `2` 的基线还会比较 schema，因此更新到修订号 `3` 时仍会拒绝真正的破坏，并保留基线守护的字段名。

修订号 `3` 只改变 schema 的写法，不改变其含义，因此模型未变时，更新不会出现破坏性或不可读变更：
- 每个类、枚举与多态类型无论被使用几次都只有一个定义；只有一个子类型的类型写成单元素的 `anyOf`，只有一个值的枚举写成单元素的 `enum`。
- 联合类型写明类型标识所在位置（`x-wow-type-id`）；自身属性即类型标识的子类型（`EXISTING_PROPERTY`）把 `const` 写在该属性上，不再放在 `allOf` 部分里。
- 展开成员的属性直接位于持有它的对象中，其 `@JsonAlias` 旧名列在实际写出的属性名之下。

修订号 `2` 新增了 Jackson 读取元数据（`x-wow-json-alias`、`x-wow-given-up`、`x-wow-json-reader`），修订号 `1` 的基线没有这些信息：
- 原有的 `@JsonAlias` 旧名会带一次警告放行；若本次构建是*新加*别名，请改为提升事件 `@Revision`。
- 修订号 1 无法区分 `@JsonAnySetter`（开放读取）与 `@JsonAppend`（仅额外写出）；若本次构建将前者改为后者，请提升事件 `@Revision`。
- 旧基线里以 `type: "string"` 记录的数值、布尔或可空 `@JsonValue` 枚举，会按其序列化常量的 JSON 类型且不施加 `format` 放行比对。

### 报告与基线漂移 {#reports-and-baseline-drift}

- `build/wow/manifest-compatibility.txt` 列出所有变更（含增量变更）。
- `build/wow/manifest-baseline.txt` 记录运行 `updateWowManifestBaseline` 时使用的 `-Pwow.manifest.allowBreaking` 或 `-Pwow.manifest.discardHistory` 放行标志及明细。
- 缺少基线，或当前构建结果与 `baseline.json` 存在任何结构差异（即便是修改了服务的文字描述或调整了条目顺序），`check` 都会在 `Baseline differences` 下失败，直到运行 `updateWowManifestBaseline` 重新记录。
- **框架自身文案豁免**：仅改动 `wow.*` 错误码的 `description`/`retry`/`retryAfter` 或 `wow.*` schema 中的文字（`title`/`description`/`examples`/`$comment`）不会导致 `check` 失败（仅列于报告的 `Framework text` 下）。框架错误码的状态码、增删、顺序及结构关键字（`readOnly`、`writeOnly`、`default`、`deprecated`）仍严格比对。

## 变更分类：增量、破坏性与不可读 {#classification-additive-vs-breaking-vs-unreadable}

| 分类 | 典型场景 | `check` 行为 |
| --- | --- | --- |
| **增量（Additive）** | 新增上下文、聚合、命令、事件或服务路由；新增可选字段（命令上仅限默认值为 `null` 的可空字段）；新增计算属性（`readOnly`）；放宽命令校验约束或拓宽数值范围；收紧状态/事件校验约束；用 `@Alias` 重命名命令（旧 HTTP 路由移除仍属破坏性）；移除 `requires` 标记；将独立 Saga 处理器合并进全新的共享订阅 | 失败，直到运行 `updateWowManifestBaseline` 记录 |
| **破坏性（Breaking）** | 移除上下文、聚合、命令、订阅或定时作业命令；新增必填字段；命令新增带非 `null` 默认值的字段；修改领域命令（含挂载命令）的首个 `@Alias`；移除、改类型或收窄字段；收紧命令校验约束；状态/事件在任意修订号下移除、改类型、拓宽或改为必填字段；放宽状态/事件校验约束；移动或移除命令的 `@AggregateId`（`idProperty`）；重命名状态字段（即使带 `@QueryAlias`）；重命名事件（即使带 `@Alias`）；同修订号下为已发布流的事件新增/修改 `@Sensitive` 或 `writeOnly`；提高已发布事件类可升级的最早修订号；修改聚合归属或移除/重命名/改类型/改单多值的 `@Access` 属性；重命名或互换服务路由路径变量；响应/状态/事件的封闭对象变为开放，或命令/请求/事件/状态的开放对象变为封闭；新增 `requires` 标记；将 Saga 处理器移入*已存在*的共享订阅或移出共享订阅 | 同主版本线内失败；需升级下一主版本（或使用 `-Pwow.manifest.allowBreaking`） |
| **不可读（Unreadable）** | 移除事件却未将其名称列入 `@AggregateRoot(retiredEvents)`；移除 `@Alias` 或取消退役名称；降低事件 `@Revision`；同修订号下事件字段改类型、收窄、改为必填或新增必填字段；同修订号下移除枚举值或变更字符串对应的类型（如 `OffsetDateTime` 改为 `LocalDateTime`，含 Map 键）；同修订号下事件类不再读取已存字段却未用 `@JsonIgnoreProperties` 放弃或 `@JsonAlias` 重命名；同修订号下向非普通 Jackson 类新增事件字段；移除/收窄定时（或曾定时）命令、删除其别名，或它不再读取已存字段却未如此放弃或重命名；按任意类型复用已放弃（`x-wow-given-up`）或 `lostNames` 中的字段名；移除或重命名聚合或上下文 | **任何版本和主版本线均失败**；仅在明确放弃历史数据时用 `-Pwow.manifest.discardHistory` 放行，但改变存储的事件或定时器持有的命令读取什么的除外 |

### 方向反转：命令 vs 状态与事件 {#polarity-reversal-commands-vs-states-and-events}

- **命令与路由输入**由调用方发送：放宽约束或拓宽数值范围仍能接受既有调用方（**增量**）；收紧或收窄会拒绝既有调用方（**破坏性**）。
- **状态、事件与路由响应**由读取方消费（状态读取、状态追溯、快照/事件查询、发布流）：收紧约束为**增量**，放宽约束为**破坏性**。无论事件修订号或状态修订号如何提升，移除、改类型或改为必填都会破坏外部读取方（升级函数只保证服务自身日志可读，不改变外部契约）。
- **忽略的元数据**：`checkWowManifest` 不对比命令的 `mounted`/`transformsTo`、订阅的 `job`/`start`/`retry`/`schedules`，以及错误码的重试建议（`retry`/`retryAfter`）。

### 主版本线与放行标志 {#version-lines-and-override-flags}

- 服务主版本号与 `baseline.json` 的 `line` 相同时，`checkWowManifest` 拦截破坏性变更，`updateWowManifestBaseline` 拒绝写入。
- 服务主版本号高于 `line`（包括新主版本的首个预发布版，如 `11.0.0-beta.1`）时，`updateWowManifestBaseline` 会记录破坏性变更并推进 `line`。
- `-Pwow.manifest.allowBreaking` 允许在同主版本线内记录破坏性变更，**但绝不放行不可读变更**。
- `-Pwow.manifest.discardHistory` 允许在任意版本记录不可读变更（适用于尚未部署或主动清库场景），**但绝不放行同线破坏性变更**，也不放行对存储的事件在其修订号下、或定时器持有的命令读取什么的改变：这需要放弃、重命名、新修订号或新命令。
- 覆盖已损坏/无法解析的基线文件需同时传入两个标志。

## 命令的滚动升级规则 {#command-rollout-rules}

命令体在节点转发、命令主题、对端中继与接收入口都会重新序列化，滚动升级期间旧版本节点会拒绝其类不认识的非 `null` 属性（`wow.command.malformed`、`unknown-property`）：

- **安全形态（`val priority: Int? = null`）**：可空且默认值为 `null`——未设置时以 `null` 传输，旧节点按缺失处理（**增量**），在 `@JsonUnwrapped` 成员旁同样适用（见[JSON 值](./json-values)）。移除展开成员仍构成破坏性变更。
- **破坏性形态（`val priority: Int = 0` 或必填）**：旧节点在滚动期间会拒绝。请分两版发布：先以可空无默认（`Int? = null`）上线，再在下一版赋予默认值（或留待下一主版本）。注意 `Int? = 0` 的 schema 与 `Int? = null` 相同，检查器无法区分，但旧节点同样会拒绝它。
- **命令中的 Java 库类型**：新增默认 `null` 的引用字段为增量；带初始化默认值或创建器 `required = true` 的引用为破坏性；新增基本类型一律为破坏性（在 record/`@JsonCreator` 中为必填，在 setter 中带非 `null` 默认值 `0`）。请用自建 Kotlin 类包装第三方 Java 类型。

## 事件演进、重命名与随契约流转的升级 {#event-evolution-renames-and-travelling-upgrades}

### 同修订号下放弃或重命名事件字段 {#giving-up-or-renaming-an-event-field-at-the-same-revision}

在相同 `@Revision` 下，Wow 的 JSON 会静默忽略类里不存在的字段，因此直接删除或重命名已存字段属于**不可读**。仅允许通过以下两种显式标注在同修订号下处理（事件本身或其嵌套值类均适用）：

- **放弃字段**：在类上标注 `@JsonIgnoreProperties("note")`（若保留为计算属性，则写 `allowGetters = true`）。`ignoreUnknown = true` 未指名字段，不满足要求。放弃后该字段名在本修订号内不可再复用。（放弃名称只对存储的事件和持有它的定时器有效：若命令共用该值类，调用方继续传该字段仍会以 `unknown-property` 被拒绝。）
- **重命名字段**：在普通 Jackson 类的新属性（类型必须完全一致）上标注 `@JsonAlias("note")`（保留旧名的 getter 供内部调用时须标 `@get:JsonIgnore`，但 Java record 与含 `@JsonAnySetter` 的类上须直接删去）。设定后在本修订号内不可移除、移动、回退或二次重命名。

事件或命令（无论是否定时）里 Manifest 说会读取的名称，若 Jackson 或它的某个版本会略过或重放时覆写（如 `@JsonIncludeProperties` 漏列旧名或 `@JsonUnwrapped` 成员的名称、在 Map 属性/类或 `@JsonAnySetter` 类上使用 `@JsonIncludeProperties`、record 上 `@JsonIgnore` getter 遮蔽旧名、`@JsonAnySetter` 旁未列入 `@JsonIgnoreProperties` 的被忽略属性，或类自己写出却不读的旧名），构建将直接报错。将 Map/开放对象改为封闭类，或将 `@JsonAnySetter` 属性改为未放弃的计算属性，必须提升 `@Revision`。构建同时拒绝事件或常规命令上以 `JsonNode` / `Any?` 之外的类型（`additionalProperties: true` 无法描述）读取条目的 `@JsonAnySetter`（见[Schema 与序列化](./schema-and-serialization#commands-and-events)）。

### 滚动升级期间新增事件字段 {#adding-fields-during-rolling-upgrades}

滚动升级时，旧节点读取新节点写入的事件会忽略新字段，并在写入快照的 `schemaFingerprint` 中追加 ` without <Event>:<class>.<field>`（超过 128 个记为 ` without *`，见[线上协议](./protocols#snapshot)）。新节点会忽略此类快照并在后台重写（重写完成前查询返回 `Wow-Freshness: rebuilding`）。对于非普通 Jackson 读取器，旧节点无法察觉被静默改写的字段，因此在同修订号下向以下类型新增字段属于**不可读**：

- 含 `@JsonUnwrapped`、`@JsonIncludeProperties`、`@JsonAnySetter`、`@JsonAppend` 或属性级 `@JsonIgnoreProperties` 的类；
- 使用自定义反序列化器、转换器或构建器的类；
- 旧类已存在同名计算属性、`@JsonIgnore` 或 `READ_ONLY` 属性。

新增会被旧节点归并为默认值的枚举常量（`@JsonEnumDefaultValue`）或子类型（`defaultImpl`）时，同样应提升 `@Revision`。

### 重命名命令、事件与状态字段 {#renaming-commands-events-and-state-fields}

- **重命名状态字段**：即使保留 `@QueryAlias` 也属**破坏性**（别名会把查询入参映射为规范路径，需提升 `@AggregateRoot(stateRevision)`，否则已存快照保留旧名，按新旧字段名查询都会漏掉它们；快照与发布流输出已变为新名）。
- **重命名事件**：即使保留 `@Alias` 也属**破坏性**（`@Alias` 仅保证本服务日志可读，发布流、事件查询与状态追溯均输出新名）。请先让下游升级契约，再在下一主版本更名——或仅改类名并用 `@Name("OldName")` 保持线上名称不变。
- **重命名命令**：保留 `@Alias` 可维持线上命令名兼容（**增量**），但旧 HTTP 路由消失仍会报告为**破坏性**。

### 发布流上随 API 流转的升级函数 {#travelling-upgrades-on-published-streams}

对于发布事件流的聚合，编译器会生成 `META-INF/wow/event-upgrades/<context>/<module>.json`，记录事件类伴生对象（位于 `*-api` 模块）中 `@Upgrade` 链所能覆盖的最早修订号，并记录在 `baseline.json` 的 `eventUpgrades` 字段中：

- 提高该最早修订号（例如提升 `@Revision` 却将 `@Upgrade` 留在领域模块，或从事件类移除已有 `@Upgrade`）属于**破坏性**，因为采用新 API 的强类型 JVM 消费者会永久停放旧修订号记录。
- 提升已发布流事件的 `@Revision` 时，检查器会提示基于 Manifest 生成的消费者（TypeScript 或生成的 JVM 客户端）在 10.0 中仅读取最新修订号。
- 在同修订号下为已发布流的事件新增 `@Sensitive` / `writeOnly`（或移除 `writeOnly`）属于**破坏性**，因为滚动升级中的旧节点会明文发布或误删字段——请提升 `@Revision` 并附带 `@Upgrade`。

## 计算属性、只写字段与开放 Schema {#computed-properties-write-only-fields-and-open-schemas}

- **计算属性（`readOnly`）**：Wow 总会写出、输入时忽略。在命令、值类型或状态上新增计算属性属于**增量**（旧快照不含该字段，需等重写——`checkWowManifest` 会提示应提升的 `stateRevision`）。将计算属性改为必填字段或删除属于**破坏性**。
- **不可空状态字段**：状态新增带默认值的不可空构造参数属于**增量**（请提升 `stateRevision` 让旧快照重写以供查询）；类体 `var` 或无默认值的构造参数在 schema 中为必填，无论是否提升 `stateRevision` 均属**破坏性**。
- **未升 `stateRevision` 时的状态指纹（`state.fingerprint`）变动**：不属于线上契约，也不会被拒绝；但在两侧均启用快照、`stateRevision` 未变、`state.fingerprint` 发生变动（如新增默认值为 `null` 的可空字段、枚举新增常量或重命名自定义序列化类型）且无字段级变更已点名重写修订号时，`checkWowManifest` 会在 `snapshot.stateRevision` 记一条**增量**提示，且 `checkWowManifest` 与 `updateWowManifestBaseline` 均会告警提示未重写快照将保持旧形态并报告 `Wow-Freshness: behind`，同时给出 `@AggregateRoot(stateRevision = n + 1)`。若同一发布包含多个 PR，发布前合升一次即可。
- **只写属性（`writeOnly`）**：通过 `schemaOverrides` 给状态/事件加 `writeOnly` 属于**破坏性**（等同移除字段）；移除 `writeOnly` 属于**增量**（已发布事件在同修订号下除外，属破坏性）。两侧均为 `writeOnly` 的属性内部不作比对。
- **开放 vs 封闭对象 Schema（`additionalProperties`）**：列出类名或属性且未允许 `additionalProperties` 的对象为封闭，Map 和自由对象（`{"type":"object"}`）为开放。开放类（`@JsonAnyGetter`、`@JsonAppend`）改为封闭会破坏命令、路由请求、事件与状态；封闭类改为开放会破坏响应、状态与事件的读取方。状态、事件与命令只有在声明了 schema 时才能是开放类（[只有服务路由可以持有的形状](./schema-and-serialization#shapes-only-a-service-route-may-hold)）；把条目移入 `Map` 属性，或把展开成员改为嵌套对象，都是字段变更，并按字段变更比对。

## 数值宽度、范围与联合类型 {#numeric-widths-ranges-and-unions}

数值宽度与表示法属于类型契约的一部分：

- **命令**：收窄（`Long` → `Int`、`Double` → `Float`、`Int` → `Short`、`Int` → `UInt`）为**破坏性**；拓宽（`Int` → `Long`）为**增量**。
- **状态与事件**：拓宽与收窄均为**破坏性**（生成客户端装不下更宽的范围，已存记录容不下更窄的范围）。
- **不兼容数值族（双向破坏）**：`Double`/`Float` ↔ `BigDecimal`（非有限数字符串 vs 精确小数）、`Long`/`BigInteger` → `Double`（超过 2⁵³ 丢失精度）、无 `format` 的 `integer` ↔ `number`。
- **窄整数与无符号整数**：`Short`/`Byte`/`Year` 以 `int32` 加 `x-wow-class` 区分；Kotlin 无符号类型以最小有符号格式加范围边界表示（`UByte`/`UShort` 为 `int32`、`UInt` 为 `int64`、`ULong` 为 `bigint`，`minimum: 0`）。`Int` → `UInt` 破坏命令（拒绝 `-1`）；`UInt` → `Long` 破坏状态/事件。`Number` 为 `decimal`；`number` 是否带 `format: double` 视为一致。旧基线里以 `type: "string"` 记录的数值、布尔或可空 `@JsonValue` 枚举，会按其序列化常量的 JSON 类型且不施加 `format` 比对。
- **`oneOf` 与 `anyOf`**：在 `oneOf` 中新增或拓宽与其他分支 JSON 类型重叠的分支会破坏命令（输入可能同时命中两个分支）；为带判别字段的 `oneOf` 新增拥有互斥 `const`/`enum` 判别值的分支属于**增量**。`anyOf` 无此限制。

## 定时作业、服务路由与订阅命令引用 {#jobs-service-routes-and-subscription-command-references}

- **命令路由与定时作业**：`wow.schedule.EnableJob`、`RescheduleJob`、`DisableJob` 按聚合命令规则比对。聚合与定时作业命令路由只允许不带路径变量或仅带 `{id}`，合并 Manifest 会拒绝其他路径变量或模式段。
- **服务路由**：路径变量可使用任意合法参数名并按位置匹配（改名或交换位置为**破坏性**）；查询/头参数按名称匹配。参数与请求体遵循输入方向规则。
- **订阅命令列表（`derives`、`calls`、回执）**：按线上命令全名（`<context>.<aggregate>.<Command>` 或 `wow.*`）比对，与 JVM 包名/类名无关。对端命令带 `@Alias` 更名时，检查器通过类路径上的对端契约自动识别，只需更新基线即可。

## 不可读历史、`lostNames` 与 `storedCommands` {#unreadable-history-lostnames-and-storedcommands}

不可读变更会导致已存事件日志或定时器无法加载，任何主版本升级都无法自动恢复：

- **聚合名与上下文名**：无别名机制（直接作为存储键），移除或改名属于**不可读**（请用 `@Name` / `@BoundedContext(name)` 保持存储名）。运行时改名后的聚合会加载为空且不报错，但节点启动时会告警点名日志存储里登记过、而服务模型不认识的聚合类型，并持续列在节点健康详情 `unmodelledLogTypes` 中。
- **定时命令（`storedCommands`）**：定时器存储的命令体无修订号、无 `@Upgrade`，因此移除定时命令、删除其 `@Alias` 或收窄命令体属于**不可读**。它读取什么也是固定的，规则与存储的事件相同，而且一直有效：类不再读取的字段，要么由类点名放弃（`@JsonIgnoreProperties("note")`，字段改为计算属性时加上 `allowGetters = true`），要么由唯一一个同类型的新属性接管（`@JsonAlias("note")`）；其他改变已存名称读法的做法，都需要为新的结构使用一个新命令，没有标志能以别的方式记录它。给本服务 Manifest 当前调度的命令新增字段不归这条拒绝，构建会在报告与控制台打印一条滚动升级提醒（请等滚动完成后再以新值预约）。即使命令不再出现在 `schedules` 中，`baseline.json` 仍会在 `storedCommands` 中为它保留一条空条目（`{}`）以保护尚未触发的历史定时器，并且只要命令还在，就把它当作曾被调度的命令按以上全部规则判定；出路是为新的结构使用一个新命令，并在确认没有定时器持有旧命令后，带上 `-Pwow.manifest.discardHistory` 删除旧命令。
- **已放弃字段名（`x-wow-given-up`）与 `lostNames`**：事件或定时命令类通过 `@JsonIgnoreProperties` 点名放弃的字段，会随 Manifest 写在 `$defs` 的 `x-wow-given-up` 中并保留在 `baseline.json` 里。类放弃的名称完全不能再用，按原来的类型也不行：事件是在该修订号下（提升 `@Revision` 并编写 `@Upgrade` 后清空），定时命令是只要命令还在。类无法点名的三类已失名称改记在 `baseline.json` 的 `lostNames` 中：已删除的计算属性（`readOnly`）、多态类型降为普通类后丢失的类型标识、整支移除的子类型字段；未升事件修订号或另立新命令前，这些名称同样不得复用（即使按原类型）。与 `x-wow-given-up` 一样，`lostNames` 按 JVM 类记录，因此共用该类的每个事件或定时命令共享该守卫，直至各自提升 `@Revision`。
- **多态类型与旧基线迁移**：整支移除的 `@JsonTypeInfo` 子类型字段按基类（属性级 `@JsonSubTypes` 联合则按 `<最近外层类名>#<路径>`，如 `shop.ItemAdded#payment`）与类型标识记在 `lostNames.subtypes` 下（联合收缩为单个仍带类型标识的子类型时同样保留），新增或改动兄弟子类型不会与之冲突，而该子类型恢复后不得再复用这些名称。多态类型降为普通类时，其子类型字段与类型标识会延续到该普通类；普通类扩展为多态时，其 `lostNames` 及同时移除的已存字段名跟随匹配的子类型（无匹配时覆盖全部子类型）。未匹配到任何有效目标的 `lostNames` 条目会被拒绝而非静默丢弃。为多态类型新增子类型对日志可读，但对同主版本线的事件读取方仍属**破坏性**。仍含旧式 `eventTombstones` 或 `storedCommands` 字段结构（`fields` / `$defs`）的基线会被 `checkWowManifest` 与 `updateWowManifestBaseline` 拒绝，并列出全部记录过的字段及分步迁移说明。
