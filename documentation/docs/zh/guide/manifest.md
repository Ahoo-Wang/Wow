---
title: Manifest 与兼容
description: 服务的 Manifest 如何构建与合并、如何声明自定义序列化器 schema、向对端分发契约，以及用 checkWowManifest 在 CI 中拦截破坏性变更。
outline: deep
---

# Manifest 与兼容

::: tip 为什么 Manifest 是 Wow 的核心杠杆
在传统微服务架构中，REST 控制器、OpenAPI 注解、前端 DTO、Kafka Schema、查询校验和 BI 目录往往各自维护，几个迭代就会发生漂移。在 Wow 中，**Kotlin 领域代码是唯一事实来源**：构建期自动编译出一份 **Manifest**，同时驱动 HTTP 路由、OpenAPI 3.1、TypeScript 客户端、对端契约、查询准入、数据脱敏、等待计划与 CI 兼容性检查——无需手写一份契约文档。
:::

本页介绍 Manifest 的构建流水线、自定义序列化器处理、对端契约分发以及日常 CI 兼容性工作流。架构原理见[一份契约：Manifest](../concepts/contract)；详尽的构建期规范见[Schema 内省与序列化规则](../reference/schema-and-serialization)与[Manifest 兼容性规则](../reference/compatibility-rules)。

## 从片段到服务的 Manifest {#from-fragments-to-the-service-s-manifest}

四个自动步骤将你的领域类转化为经过验证的服务契约：

1. **编译期（KSP）**：Wow 编译器为每个领域模块生成片段 `META-INF/wow/manifest/<context>/<module>.json`（[编译器生成什么](./generated-code#the-manifest-fragment)）。
2. **补全片段（`generateWowManifestFragment`）**：Gradle 插件加载模块编译后的字节码（运行在模块的 `jvmToolchain` 上，不要求 Gradle 自身使用同版本 JDK），通过 Jackson 3 内省所有命令、事件与状态，补全 JSON Schema、Bean Validation 约束（`@Positive`、`@NotBlank`、`@Size`、`@Pattern`、`@Email`）、查询元数据与状态指纹，并**执行往返序列化校验**，确保数据不会在跨节点转发或快照加载时静默丢失。
3. **构建期合并（`mergeWowManifest`）**：将服务运行时类路径上所有领域模块的片段合并为 `build/wow/manifest.json`。
4. **启动期提供**：宿主合并同样片段并追加框架错误码，在 `GET /wow/manifest` 提供服务：
   - **内部端口**始终面向集群内服务开放；
   - **公开端口**仅在显式开启 `wow.http.manifest.enabled: true` 时提供（默认关闭，且强制认证——匿名请求返回 `401`）。

快照查询从补全后的片段读取状态 schema，因此插件补全完成后，状态字段即可立即支持过滤和排序。

**构建期序列化安全网**：若命令、事件或状态在网络传输或快照往返中会丢失数据（例如状态中的 `private var`、`internal` 属性、带 `@JsonIgnore` 的可变字段、事件/状态上的 `WRITE_ONLY` 字段、内部类或私有 `MutableList` `val`），`generateWowManifestFragment` 会在构建期直接报错并指出具体载荷和属性。完整的可空性、必填性与往返探测规则见[Schema 内省与序列化规则](../reference/schema-and-serialization)。

## 启动时 Manifest 须与模型一致 {#the-start-holds-the-manifest-to-the-models}

节点启动时会将组装好的 Manifest 与已编译的聚合模型逐项比对，有任何不一致即拒绝启动（`The Manifest and the aggregate models disagree`），校验项包括：

- 聚合集合、归属方式与 ID 来源（`@AggregateRoot(ownership, idSource)`）；
- `@Access` 访问属性（忽略大小写唯一名、值类型、单/多值）；
- 退役事件（`@AggregateRoot(retiredEvents)`）；
- 命令（名称、别名、创建模式、挂载标记、`@InternalCommand`、`@AggregateId` 存在性与 JSON 名、生命周期命令）；
- 事件（名称、修订号、别名）。

这杜绝了“边缘接口认为聚合是 `TENANT` 归属、而内核按 `OWNER` 检查”之类的越权隐患。由 `generateWowManifestFragment` 从同一批字节码生成的片段必然一致；出现偏差通常意味着产物过期、手改了片段，或领域模块编译所依赖的 API jar 版本不匹配。滚动升级期间，节点只核对自身 jar 中的片段，不比对对端契约。

## 由自定义序列化器写出的类型 {#a-type-written-by-a-custom-serializer}

Gradle 插件通过询问 Jackson 序列化方式来推导 schema。`@JsonValue` 给出标量的类或枚举（`class OrderNo(@get:JsonValue val value: String)`）直接按该标量描述，无需声明。当某个类或属性使用了自定义序列化器（`@JsonSerialize(using = …)`、`converter`、`@JsonRawValue` 或 `Charset`/`Path` 等不透明平台类型），或 `@JsonValue` 给出的不是标量时，插件绝不猜测，而是中止构建并给出需声明的精确键名：

```text
Jackson does not write com.example.ledger.Ledger as an object (a custom serializer or @JsonValue), so its schema cannot be introspected: declare it in wow { schemaOverrides.put("com.example.ledger.Ledger", "<JSON Schema>") } and give it a reader.
```

在领域模块的 `build.gradle.kts` 中声明其线上 JSON Schema，类使用 JVM 二进制名（嵌套类写作 `Outer$Inner`），单个属性写作 `类名#属性名`：

<!-- sample: fragment -->

```kotlin
wow {
    // 自定义序列化器写出的整个类：{"owner": "…", "lines": [12, 30]}
    schemaOverrides.put(
        "com.example.ledger.Ledger",
        """{"type":"object","properties":{"owner":{"type":"string"},"lines":{"type":"array","items":{"type":"integer","format":"int64"}}},"required":["owner","lines"]}""",
    )
    // 使用自定义序列化器的事件
    schemaOverrides.put(
        "com.example.ledger.Posted",
        """{"type":"object","properties":{"amount":{"type":"integer","format":"int64"}},"required":["amount"]}""",
    )
    // 使用 @field:JsonSerialize(using = ToStringSerializer::class) 写为字符串的 Long 属性
    schemaOverrides.put("com.example.ledger.Order#id", """{"type":"string"}""")
}
```

声明后的 schema 会自动成为查询叶节点（`<State>Properties` 到此为止），并驱动快照/事件查询、OpenAPI、生成客户端与兼容性检查。

- **提供匹配的读取器**：对于状态、事件与命令，声明 schema 只说明如何写出，并不保证 Wow 的 JSON 能读回——请为每个声明了 `schemaOverrides` 的自定义序列化类型或无类型标识的接口/抽象类提供对应的反序列化器（`@JsonDeserialize(using = …)` 或 `converter`）。无论是否声明 `schemaOverrides`，构建期都会拒绝没有读取器的值，对声明类型执行样例往返探测（遇到缺少读取器/结构性失败、非合成值编解码失败或丢值/丢成员即拒绝；无法构造可信实例或自定义编解码器拒绝合成探测文本时告警），并探测带自定义读取器的类以拦截被丢弃的成员值。
- **封闭 Schema 方言**：仅使用 Wow 封闭的 JSON Schema 2020-12 方言关键字（用 `{}` 代替 `true`；直接省略属性或列表条目而非写 `false` 或 `{"not": {}}`；封闭元组允许 `items: false`）。方言外的关键字与非法值会在构建和节点启动时被拒绝（见[声明 `schemaOverrides`](../reference/schema-and-serialization#declaring-schemaoverrides)）。
- **标记敏感字段**：若自定义序列化器输出中包含敏感值，必须在声明的 schema 中以 `x-wow-sensitive` 显式标记。
- **属性键写声明它的类**：`类名#属性名` 用的是声明该属性的类，而不是继承它的子类；属性名是声明时的名字，而不是 JSON 名。键若不是该类的属性（拼错、被忽略、继承而来、`@JsonUnwrapped` 或写成 JSON 名），就不作用于任何地方，构建会点名失败，能找到正确的键时一并给出。模块自己声明的其他键若没有作用于任何地方，构建会点名告警：请删除或改正。这类写错的属性键若只来自类路径上的 API jar，构建只告警，并指出是哪个 jar。
- **同步维护**：`checkWowManifest` 校验的是你声明的 schema，而非序列化器的运行时输出——改动两者时务必放在同一次提交中。
- **自动支持的常见类型**：Java/Kotlin 标准日期时间、`kotlin.time.Duration` 与 `java.time.Duration`、`Year`、`YearMonth`、`MonthDay`、`Currency`、`Locale`、`URL`、`ByteArray` 以及 Jackson 3 `ObjectNode`/`ArrayNode`/`JsonNode` 均无需额外声明（见[JSON 值](../reference/json-values)）。
- **状态、事件与命令不得持有的形状**：展开成员（`@JsonUnwrapped`，改为嵌套对象）、开放对象（`@JsonAnyGetter`、`@JsonAnySetter`、`@JsonAppend`，改用 `Map` 属性）、引用包装（`Optional`、`AtomicReference`，改用 `T?`）、`@JsonInclude(CUSTOM)` 过滤器（改为始终写出或使用标准 `@JsonInclude` 模式），以及单遍/非集合可迭代或流类型（原始 `Iterable`、`Sequence`、`Iterator`、`Stream`，改用 `Collection`、`List` 或 `Set`），只有服务路由的载荷可以持有（[规则](../reference/schema-and-serialization#shapes-only-a-service-route-may-hold)）。嵌套的可空容器（`List<List<String?>>`）同样中止构建（[原因](../reference/schema-and-serialization#values-a-filter-or-a-nested-container-loses)）。
- **需调整模型的受限结构**：Jackson 2 `com.fasterxml.jackson.databind.JsonNode`、包装无符号整数（`UInt`/`ULong`/`UShort`/`UByte`）的 Kotlin `value class`、返回非空 `UInt`/`ULong`/`UShort`/`UByte` 或 `kotlin.time.Duration` 的 `@JsonValue` 成员、任何[读不回原值的值类](../reference/schema-and-serialization#a-value-class-that-does-not-read-back)（`value class Box<T>(val value: T)` 的 `Box<Item>`）、属性级 `@JsonTypeInfo` 自递归环、无 `@JsonTypeInfo` 的抽象/接口/密封应用类型、在 `@JsonSubTypes.Type` 中使用 `names`（即使只有一个标识而未写 `name`）、同一类以两个名称列出或两个不同子类型共用同一类型标识的子类型（每个子类型只保留一个各自的 `name`）以及非标量 Map 键会中止构建。完整清单与修复方案见[Schema 内省与序列化规则](../reference/schema-and-serialization#custom-serializers-value-types-and-unsupported-shapes)。

## 对端获得它们所需的部分 {#peers-get-their-part}

需要向你发送命令或消费你发布事件流的对端服务，只需依赖你的 `*-api` 模块：

1. `me.ahoo.wow.api` 插件会从领域片段中提取命令、事件、状态视图与错误码，生成 `META-INF/wow/contract.json` 并作为模块的 `contract` feature 发布。
2. 任何依赖该 `*-api` 模块的 Wow 服务都会自动发现 `contract.json`——命令路由、跨上下文等待计划与发布事件解码全程零配置。
3. 不引入 API jar 的非 JVM 工具或网关，可改为从 `GET /wow/manifest` 读取（见[调用其他服务](./calling-services#call-a-command-by-name)）。

## 兼容性检查 {#the-compatibility-check}

每个服务都将合并后的 Manifest 提交到仓库中，路径为 `manifest/baseline.json`。运行 `./gradlew check` 会执行 `checkWowManifest`，在代码合并前拦截破坏客户端、对端或历史事件日志的变更。在未设置 `CI` 的本地构建中，若缺少 `manifest/baseline.json`，`checkWowManifest` 会先写出该文件但仍判失败（打印完整路径），方便你评审并提交；设为 `wow { autoInitializeBaseline = false }` 可改为直接失败不写文件（`CI` 环境下始终不写文件）。

### 日常 CI 处置：`checkWowManifest` 失败时怎么办 {#day-2-ci-workflow-when-checkwowmanifest-fails}

| 失败类型 | 含义 | 处理步骤 |
| --- | --- | --- |
| **增量（Additive）** | 新增命令、事件、聚合、路由或安全可选字段（如命令上的 `val note: String? = null`、计算 getter、放宽命令约束） | 查看 `build/wow/manifest-compatibility.txt`，运行 `./gradlew updateWowManifestBaseline`，将更新后的 `manifest/baseline.json` 一同提交。 |
| **破坏性（Breaking）** | 移除/改类型字段、收紧命令约束、新增必填字段、命令新增非 `null` 默认值（`Int = 0`）、修改领域命令的首个 `@Alias`、重命名状态/事件字段、修改归属或访问属性 | 优先采用非破坏方案（如命令先加 `Int? = null` 下一版再给默认值，连续重命名命令时将新旧名追加到 `@Alias` 末尾，或并行新增命令/事件）。确需破坏时，升级服务主版本号后运行 `updateWowManifestBaseline`（若经明确批准在同线内放行，可加 `-Pwow.manifest.allowBreaking`）。 |
| **不可读（Unreadable）** | 移除事件未入 `retiredEvents`、降低 `@Revision`、同修订号修改/删改事件字段、将 `List` 改为 `Set` 或改为不兼容的字符串类型（`LocalTime`→`OffsetTime`、`Duration`→`Period`、`URI`→`URL`、`OffsetDateTime`→`LocalDateTime`；`OffsetDateTime`/`ZonedDateTime`→`Instant` 属有意放行）而未升版或未用 `@JsonIgnoreProperties`/`@JsonAlias`、移除或收窄定时命令、定时命令不再读取已存字段却未用 `@JsonIgnoreProperties`/`@JsonAlias`、重命名上下文/聚合 | **升主版本也无法解决**——服务自身日志或定时器将无法加载，或改名后的上下文与聚合会被读作空。请按任务输出提示修复（`@Revision` + `@Upgrade`、`retiredEvents`、`@Alias`、`@Name`，定时命令则另立新命令；详见[兼容性规则](../reference/compatibility-rules)）。仅在确认无历史数据需保留时才传 `-Pwow.manifest.discardHistory`；它从不记录对存储的事件或定时器持有的命令读取什么的改变。 |
| **生成器修订号不匹配** | 升级 Wow 提升了 schema 生成器的 `generatorRevision` | 在改动任何领域模型*之前*，先单独通过 `./gradlew updateWowManifestBaseline` 提交一次仅含升级基线的改动，避免模型差异隐藏在生成器差异中。 |

### 改动领域模型时的核心准则 {#key-rules-to-remember-when-editing-domain-models}

- **滚动升级期间给命令加字段**：始终声明为**可空且默认 `null`**（`val priority: Int? = null`）。带非 `null` 默认值（`val priority: Int = 0`）的字段在滚动期间会被旧节点以 `wow.command.malformed` 拒绝。
- **命令与状态/事件的约束方向相反**：放宽*命令*上的 Bean Validation 约束是增量的（兼容更多客户端输入）；放宽*状态或事件*上的约束反而是破坏性的（下游读取方预期更严格的结构）。
- **重命名**：事件上的 `@Alias` 保证本服务日志可读，状态上的 `@QueryAlias` 在快照重写后维持查询过滤兼容（需同时提升 `@AggregateRoot(stateRevision)`，否则已存快照保留旧名，按新旧字段名查询都会漏掉未重写的快照）——且两者仍会**破坏**发布流与快照的下游消费者。请先让下游升级契约，或用 `@Name("OldName")` 保持线上名称不变。聚合名与上下文名没有别名（它们直接作为日志与快照的存储键），改名会把已有聚合加载为空且加载时不报错；节点启动时会告警点名日志存储里登记过、而服务模型不认识的聚合类型，并在节点健康详情 `unmodelledLogTypes` 中一直列出它们。请用 `@Name` 或 `@BoundedContext(name)` 保持存储名。
- **发布流与升级函数**：发布事件流的聚合应将 `@Upgrade` 写在事件类的伴生对象中（位于 `*-api` 模块），让强类型 JVM 消费者自动升级旧修订号记录（见[随契约流转的升级](./event-evolution#an-upgrade-that-travels)）。
- **定时命令的字段**：定时器一直持有命令体直到触发，读取时既没有修订号也没有 `@Upgrade`，所以它读取什么也是固定的，规则与存储的事件相同，而且一直有效。类不再读取的字段，要么由类点名放弃（`@JsonIgnoreProperties("note")`，字段改为计算属性时加上 `allowGetters = true`），要么由唯一一个同类型的新属性接管（`@JsonAlias("note")`）；其他改变已存名称读法的做法，都需要为新的结构使用一个新命令，没有标志能以别的方式记录它。已离开 `schedules` 的命令同样如此。给本服务 Manifest 当前调度的命令新增字段不归这条拒绝，`updateWowManifestBaseline` 会在报告与控制台打印一条滚动升级提醒且不因增量更新失败，`checkWowManifest` 在更新基线前也会一并打印（[兼容性规则](../reference/compatibility-rules#unreadable-history-lostnames-and-storedcommands)）。
- **状态结构变更与 `stateRevision`**：当开启快照的聚合其状态 JSON 形态指纹（`state.fingerprint`）在 `@AggregateRoot(stateRevision)` 未变时发生变动（含新增默认值为 `null` 的可空字段）、且没有字段级变更已提示重写修订号时，`checkWowManifest` 与 `updateWowManifestBaseline` 会告警提示未重写快照将保持旧形态并导致快照查询报告 `Wow-Freshness: behind`，同时给出下一个 `stateRevision` 而不阻断基线更新。多次状态调整在发布前合升一次 `stateRevision` 即可（[调整状态结构](./event-evolution#change-the-state-s-structure)）。
- **只写机密字段**：`writeOnly` 仅支持在命令上使用（读取全剔除，状态、事件及定时命令均禁止）。详见[脱敏与可见性](../reference/masking-and-visibility#write-only-writeonly-properties)。

完整的兼容性矩阵——包括数值宽度（`Int`/`Long`/`BigDecimal`/无符号）、已放弃字段名（`x-wow-given-up`）、`lostNames`、`storedCommands`、开放/封闭 schema 与框架文案豁免——见[Manifest 兼容性规则](../reference/compatibility-rules)。

## 命名、错误码与 Schema 键 {#names-codes-and-schema-keys}

Manifest 中的标识符直接构成 Kafka 主题（`wow.<context>.<aggregate>.state`）、HTTP 路径与 `Wow-Wait` 跳点，因此遵循严格的 ASCII 语法：

| 条目 | 规则 | 示例 |
| --- | --- | --- |
| 上下文 | 小写短横线（`[a-z][a-z0-9]*(?:-[a-z0-9]+)*`），无 `.` 与 `--` | `eshop-catalog` |
| 聚合 | 字母/数字配单个 `_` 或 `-`；`schedule` 与 `snapshot` 为保留名 | `order-item` |
| 命令 / 事件 | 标识符或 `wow.*` 框架名 | `PlaceOrder`、`wow.lifecycle.DeleteAggregate` |
| 订阅 | `<处理器名>.<方法名或共享订阅名>` | `OrderProcessSaga.onOrderSubmitted` |
| 错误码 | 点分段落，不得以 `wow.` 开头 | `shop.cart.out-of-stock` |

`$defs` 键名与 JVM 包路径解耦（状态为 `<context>.<aggregate>`，命令/事件为 `<context>.<aggregate>.<name>`，共享值类型为 `<context>.<name>`）。同上下文内若两个类简单名冲突，请用 [`@Name`](../reference/annotations#name) 区分。完整语法、`$defs` 键名表、可空 `anyOf` 编码与 `requires` 能力标记见[Schema 内省与序列化规则](../reference/schema-and-serialization#manifest-names-codes-defs-keys-and-requires)。

## 谁读取 Manifest {#what-reads-the-manifest}

| 读取方 | 从 Manifest 自动推导 |
| --- | --- |
| **Wow 宿主** | 公开与内部 HTTP 路由、等待计划、查询准入（归属、索引、脱敏）、内部调用方白名单 |
| **OpenAPI 3.1** | 全部公开路由及其请求/响应 schema（[OpenAPI 与 springdoc](./openapi)） |
| **TypeScript 生成器** | 强类型命令、查询与事件客户端，零手写 DTO |
| **View Engine 与 AI 工具** | 可查字段、能力描述符与默认拒绝的敏感字段守卫 |
| **对端服务** | 跨上下文命令路由、等待校验与强类型 `<State>View` 类 |
| **运维控制台与 `migrate-data`** | 按规范名称识别命令、订阅与聚合类型 |
