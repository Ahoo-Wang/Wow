---
title: 脱敏、可见性与访问属性规则
description: "@Sensitive 脱敏级别、只写属性、封闭对象裁剪、@Access 编译器与 Manifest 校验，以及数据集与 AI 可见性边界的权威规范。"
outline: deep
---

# 脱敏、可见性与访问属性规则

本参考文档定义了 Wow 在快照查询、状态读取、事件查询、发布事件流、数据集、CoCache 以及 AI 工具中执行 `@Sensitive` 脱敏、`writeOnly` 剔除、受 schema 约束的读写裁剪以及 `@Access` 访问属性校验的完整契约。

日常使用指南见[查询快照](../guide/queries)、[归属与访问](../guide/ownership)、[发布与消费事件流](../guide/published-streams)与[发布数据集](../guide/datasets)。

## `@Sensitive` 级别与比较规则 {#sensitive-levels-and-comparison-rules}

`@Sensitive` 标记 Wow 在所有读取与发布流中必须脱敏的字符串字段：

| 级别 | 读取与发布流是否脱敏 | 过滤 / 排序 / 分组 | 获取明文方式 |
| --- | --- | --- | --- |
| `DISPLAY` | 是（保留配置的前后缀） | 默认禁止；开启 `wow.query.sensitivity.display-comparable: true` 后允许过滤与排序 | 必须显式调用 `trusted().revealed()`、`context.queries.revealed()`，或在发布流上声明 `@AggregateRoot(revealsDisplay = true)`（`wow.query.sensitivity.display-shared: false` 时仍强制脱敏） |
| `CONFIDENTIAL` | 是（全保密数组/Map 折叠为 `[]` / `{}`；混合容器保留结构并脱敏保密叶节点） | 永不允许 | 查询与发布流永不提供明文；仅决策函数内存中的状态和订阅收到的 `StateEvent` 持有原值 |

- **未知的未来 10.x 级别**：在其他服务目录行中遇到不认识的敏感级别时，按 `CONFIDENTIAL` 降级保护（默认拒绝）。在节点自身 Manifest 片段（`x-wow-sensitive`）中遇到未知级别会在构建和启动时拒绝；在对端契约或拉取的 Manifest 中遇到时告警放行以兼容更高 10.x 对端，带此类 schema 的定时命令返回 `null`。
- **服务需要读回的机密**：若业务代码需通过查询读回第三方 API 密钥等机密，切勿放在 `@Sensitive(CONFIDENTIAL)` 状态字段中。请在状态里仅保存引用键（实际密钥存放在配置或密钥库），或以密文保存在非 `@Sensitive` 字段中。
- **禁止全模型搜索**：包含不可比较敏感字段或 `writeOnly` 字段的查询模型会拒绝全模型 `search`（`model-search-unsupported`），以防底层全文索引泄露原始值。

### 显式获取 `DISPLAY` 明文 {#revealing-display-values-raw}

- `NodeQueryApi.trusted().revealed()` 与 `context.queries.revealed()`（限定在提交所属租户内）可在快照查询、数据集、历史状态读取和追溯中返回 `DISPLAY` 明文，且跳过自定义 `MaskStrategy`。可与 `unbounded()`、`trusted()` 自由组合。
- `CONFIDENTIAL` 字段、带调用方的 `of(caller)` 查询以及策略/缓存加载器内部的查询永不揭密。切勿将 `revealed()` 的结果直接返回给终端用户。
- **跨服务调用**：`revealed()` 在对端内部端口发送 `Wow-Reveal` 头；若对端关闭了 `wow.query.sensitivity.display-shared`，对端返回 `403` 而非静默脱敏。用户模式调用一律拒绝 `Wow-Reveal`。
- **审计**：每次揭密读取都会将 `revealedFields` 与脱敏字段分开审计（`state.<path>`、`events.body.<path>`，以及定时命令的 `events.body.command.<path>`）。
- **发布流揭密（`@AggregateRoot(revealsDisplay = true)`）**：由聚合归属方在契约中声明（写入 Manifest `published` 字段；日后关闭属破坏性变更；若聚合无 `DISPLAY` 字段或未发布则构建失败）。与按次揭密不同，主题上的所有订阅者（含外部消费者）均会在保留期内收到 `DISPLAY` 明文且无逐次审计；关闭 `wow.query.sensitivity.display-shared` 仍会强制脱敏。

## 脱敏边界（不覆盖之处） {#where-masking-stops}

`@Sensitive` 管控读取输出与发布流，**不是**静态存储加密。以下位置仍保存写入时的原始值：

| 位置 | 保存内容 | 隔离边界 |
| --- | --- | --- |
| 事件日志与快照存储 | 原始事件与状态 | 数据库/存储权限 |
| ClickHouse Sink 表 | 原始状态与事件（经查询和数据集返回时脱敏） | 数据库权限 |
| Elasticsearch 事件 Sink 索引 | 原始事件（`events` 查询返回时脱敏） | 索引权限 |
| 自定义 `SinkProvider` 的 Sink | 原始 `StateEventRecord`（含 `@Sensitive` 与 `writeOnly`） | 目标端 ACL（第三方 Sink 需自行脱敏） |
| 命令主题、跨服务调用与定时器存储 | 完整命令体（定时存储剔除 `writeOnly` 值） | 主题 ACL/保留期、内部端口边界、存储权限 |
| `migrate-data compare` 报告 | 9.x 与 V10 存在差异的字段原值 | 报告读取权限 |
| 声明 `"lineage": "none"` 的数据集 | 除数据集自行声明 `sensitive` 外的全部原值 | 作者声明的血缘边界 |
| 节点日志 | 应用异常及其消息；存储、客户端与编解码失败只有原因、类名与堆栈，不含其消息（[失败与重试](../guide/failures)） | 日志访问权限 |
| `10.0.0-beta.16` 之前的失败账本/Webhook/运维事件 | 历史停放原因中可能引用的原始失败消息 | 存储/Webhook/运维服务权限 |

应用代码自行构造的输出——未通过 `call.queries` 读取的 `@ServiceRoute` 返回值、命令 `putResult`、拒绝消息以及 Bean Validation 校验消息（含 `${validatedValue}`）——均按原样返回，不会自动脱敏。

## Schema 遍历、封闭对象裁剪与未知载荷 {#schema-walking-closed-object-trimming-and-unknown-payloads}

### 支持遍历的 Schema 关键字 {#supported-schema-keywords}

脱敏与裁剪仅沿以下 JSON Schema 关键字遍历：`#/$defs/<key>` 形式的 `$ref`、`properties`、`additionalProperties`、`items`、`prefixItems`、`allOf`、`anyOf` 与 `oneOf`。

- 落在 Wow 封闭 Schema 方言之外的关键字（`patternProperties`、`if`/`then`、`contentSchema`、`$dynamicRef`、`$recursiveRef`、非 `#/$defs/` 的 `$ref`、非数组 `allOf` 或自定义关键字）会在所有构建入口（声明的 `schemaOverrides`、补全片段、构建合并）及节点启动时对全部载荷（含定时命令）直接拒绝（见[声明 `schemaOverrides`](./schema-and-serialization#declaring-schemaoverrides)）。任何位于方言内但脱敏不遍历位置（如 `propertyNames`，或被 `type` 排除的 `properties`/`items`）下的 `@Sensitive` 字段，在构建期与节点启动期均会被拒绝（状态与事件），非启动加载的 Manifest 会在读取时返回 `500 wow.query.failed`，定时命令则返回 `null`。
- 无 `type` 的 schema 按其关键字隐含的全部类型对待；无结构关键字（或仅有 `x-wow-class`，如 `Any` / `JsonNode`）的 schema 接受任意 JSON 值。

### 封闭对象与类型不匹配裁剪 {#closed-object-and-mismatched-kind-trimming}

读取（状态读取、快照查询、事件查询、追溯）、发布流与 CoCache 视图**仅输出**节点自身 schema 所描述的内容：

- **未声明属性**：在封闭对象（带 `x-wow-class` 或 `properties` 且无 `additionalProperties`，或 `additionalProperties: false`）中会被剔除。Map 条目和自由对象（`{"type":"object"}`）保留键并按值 schema 校验。
- **JSON 类型不匹配**（如 schema 期望对象而实际为字符串）：对象/Map 属性被剔除，数组元素替换为 `null`（保持长度与下标），载荷根部返回 `null`。`number` 允许非有限浮点字符串（`"NaN"`、`"Infinity"`、`"-Infinity"`）；`null` 在各处均放行。若不匹配位置或其下方存在脱敏规则或含 `writeOnly` 的非空容器，读取直接失败（`wow.query.failed`）。
- **日志**：每个 schema/路径丢弃不匹配类型时打印一次 `WARN`；发布流或缓存丢弃未声明字段时同样打印一次 `WARN`（滚动升级期间读取端丢弃未声明字段不刷屏）。
- **未知事件与定时命令**：节点 Manifest 不认识的事件、修订号高于本节点的事件（滚动升级期间），或缺少 schema 的定时命令（含 `wow.schedule.SetSchedule`、`wow.lifecycle.*`），在事件查询中其 `body` 或 `command` 返回 `null`。状态追溯会拒绝不可读提交；发布流 Sink 会重试并停放聚合。
- **滚动升级提示**：封闭对象裁剪仅在旧节点 schema 未声明该字段时生效。为*已有*字段新增 `@Sensitive` 属于破坏性变更，因为旧节点在升级完毕前仍会明文返回并发布该字段。

## 只写属性（`writeOnly`） {#write-only-writeonly-properties}

`writeOnly` 属性仅用于输入（命令），任何读取和发布流均不输出。

- **仅允许用于命令**：状态与事件类本身禁止声明只写属性（见[Schema 与序列化规则](./schema-and-serialization)）；状态/事件仅能通过 `schemaOverrides` 标注 `writeOnly`。
- **构建期注解校验**：若 Jackson 在可写属性上保留了冲突的 `WRITE_ONLY` 标记（如 `READ_WRITE`/`READ_ONLY` getter 下的 `WRITE_ONLY` 字段或 setter、`READ_WRITE` 字段旁的 `WRITE_ONLY` 构造参数，或超类 `WRITE_ONLY` 参数/重声明字段），生成 Manifest 将直接失败。Jackson 内省前已丢弃的标记（如被后声明 `@JsonProperty` 覆盖的组合注解、子类重写 getter 去掉了标记、存在次 `@JsonCreator` 时的主构造参数）不会被看到。在类型为 Kotlin `value class` 的属性上，切勿仅标 `@param:`（Kotlin 会编译两份构造函数，Jackson 不读取 `@param:` 副本）——构建会直接拒绝此类仅标 `@param:` 的 Jackson 注解。
- **读取剔除与联合类型规则**：仅当属性上方不存在**联合类型**（≥ 2 个非 null 分支：sealed 子类、多元组、多类型 schema）时，节点才按名剔除 `writeOnly`。位于联合类型下方、非属性位置（载荷根、列表元素、Map 值、元组元素、部分分支）、不可遍历键下方或递归类型内的 `writeOnly` 在状态与事件上于构建期和启动期均被拒绝。命令允许联合类型下含 `writeOnly`（如多态支付方式中的 `cvv`），但调度此类命令或无法编译 schema 的命令时，读取、事件查询与传输 Sink 中该定时命令的 `command` 返回 `null`。
- **查询、视图与 ClickHouse**：`writeOnly` 属性永不成为查询字段（在 `events` 模型中，只要任一事件将某字段标为 `writeOnly`，该聚合全部事件均不可查询该字段），不出现在 `<State>View` 与 `<Context>Contract` 中，并在 ClickHouse `wow_catalog` 中标为 `confidential`（扁平列脱敏；非字符串扁平列与含它的文档列被拒绝）。
- **定时命令**：调度携带非 `null` `writeOnly` 值的命令会立即失败（决策误用或 `SetSchedule` 返回 `wow.command.invalid`），因为定时存储会省略 `writeOnly` 值。请改传引用键，或去掉 `writeOnly` 改用 `@Sensitive`。

## 递归类型、`@JsonAnyGetter`、敏感值类型与注解继承 {#recursive-types-jsonanygetter-sensitive-value-types-and-inheritance}

- **递归类型**：禁止包含任何 `@Sensitive` 字段（无有限路径可沿循环脱敏）——请将树拍平为按 ID 关联的列表/Map，或将敏感值移出递归结构。
- **`@JsonAnyGetter` 映射**：禁止包含 `@Sensitive` 值（含 `writeOnly`）、引用类型（`Optional`/`AtomicReference`）、未声明 schema 的值类型/自定义序列化器、无 `@JsonTypeInfo` 的抽象/接口/密封值，以及靠 `toString()` 序列化的键。
- **敏感值类型**：写为单个字符串的 Kotlin `value class` 或 `@JsonValue` 类，可在类上（或元注解上）或底层属性/`@JsonValue` 成员上标注 `@Sensitive`，自动传播至所有属性、集合、Map 值、引用与泛型实参（`Page<PhoneNumber>`）。构建拒绝：非字符串敏感值类型（`@Sensitive value class Pin(val value: Int)`）、`List<Map<String, Sensitive>>`、同一路径脱敏规则冲突的 sealed 子类、敏感 Map 键（`Map<PhoneNumber, Long>`）、类与成员声明冲突、非序列化成员上的 `@Sensitive`，以及携带敏感或应用对象的无上界泛型值类（`Wrapper<PhoneNumber>`、`Wrapper<Card>`）。
- **注解继承**：属性沿任意层级自动继承所重写接口 getter 与父类属性上的 `@Sensitive` 及所有 `@Query*` 注解。`@Sensitive` 只能保留或收紧（`CONFIDENTIAL` 降为 `DISPLAY` 构建失败）；其余 `@Query*` 注解仅在多父类型声明冲突且子类未显式覆盖时构建失败。

## `@Access` 访问属性校验规则 {#access-attribute-validation-rules}

访问属性（`@Access`）在每次提交时写入事件流、快照与发布记录的 `access.<name>`，且始终可见并可比较：

- **允许的成员**：非私有、非扩展、纯粹（非 `suspend`、非 `@Blocking`）的状态属性（存储或计算属性）或无参方法，含继承成员。
- **允许的类型**：`String`、`Int`、`Long`、`Boolean`、枚举（取 JSON 名）或包装上述类型的 `value class`——单值可空，多值使用不可空 `List`/`Set`/`Collection` 且元素不可空。禁止小数、Map、数组与嵌套集合。每个字符串值（含 `owner`、`space`、枚举名与集合元素）上限为 **2,048 UTF-8 字节**（超限在追加前拒绝提交）。
- **命名**：取 `@Access("name")` 或成员名；小驼峰（`[a-z][A-Za-z0-9]*`），最长 40 字符，聚合内忽略大小写唯一，禁止使用保留名 `owner` 与 `space`。
- **严禁敏感值**：编译器拒绝在 `@Sensitive` 成员、重写 `@Sensitive` 的成员、与 `@Sensitive` 字段关联的 getter 或敏感值类型成员上标注 `@Access`。
- **严禁只写值**：由两道关卡共同把关：
  1. **编译器（KSP）**：拒绝带 `@JsonProperty(access = WRITE_ONLY)` 的 `@Access` 成员（直接、组合注解、继承或关联字段，含值类/合成方法）。
  2. **Gradle（`generateWowManifestFragment`）**：拒绝 Jackson 不按其名字同时读写的 `@Access` 成员（如被忽略的 getter 配命名 setter、`@JsonCreator` `WRITE_ONLY` 参数、`@JsonIgnoreProperties(allowSetters = true)`，或仅通过 `@JsonAnyGetter` 写出的名字）。非只写的 `@JsonIgnore` 成员或非属性方法（`fun orgPath()`）允许通过。
- **派生属性**：两道关卡都无法静态追踪方法内部是否复制了敏感或只写字段——请仅从非敏感、可读状态字段派生 `@Access`。

## 数据集与 AI 工具可见性对齐 {#dataset-and-ai-tool-visibility-alignment}

- **数据集（`lineage`）**：默认（`"lineage": "source"`）下，ClickHouse Sink 表通过 `wow_catalog` 自动继承服务 Manifest 中的 `@Sensitive` 与 `writeOnly` 保护。数据集仅可收紧脱敏（放宽会导致节点启动失败）。`identity` 与 `eventTime` 列严禁敏感；包含受保护字段的文档列（`state`、`state_numbers`、`events`、`body`——注意 `_events`/`_state_events` 始终包含定时命令）被拒绝。非 Sink 表需声明 `"lineage": "none"`（在含受保护列的 Sink 表上声明 `none` 将导致启动失败）。基于带 `AccessPolicy` 聚合表的数据集必须将 `scope.access` 绑定到该聚合的 `aggregate_id`。
- **AI 工具（`@ahoo-wang/wow-ai-tools`）**：读取同一份 Manifest 敏感元数据（`isWithheldField`），确保受保护与脱敏字段在 REST、TypeScript 客户端、View Engine、数据集与 AI 智能体中完全一致。
