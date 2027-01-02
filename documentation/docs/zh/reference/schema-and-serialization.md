---
title: Schema 内省与序列化规则
description: Wow 编译器与 Gradle 插件从 Kotlin/Java 领域模型生成 JSON Schema、校验往返序列化、生成查询字段以及命名 Manifest 定义的完整规则。
outline: deep
---

# Schema 内省与序列化规则

本参考文档汇总了 Wow 编译器（KSP）与 `generateWowManifestFragment` 将 Kotlin/Java 领域模型转换为 JSON Schema、`<State>Properties` 查询常量以及 Manifest `$defs` 条目时的全部构建期契约。

日常工作流见[Manifest 与兼容](../guide/manifest)与[编译器生成什么](../guide/generated-code)；内建标量类型的线上表示见[JSON 值](./json-values)。

## 可空性与必填性 {#nullability-and-requiredness}

`generateWowManifestFragment` 通过 Jackson 3（`WowJson`）检查已编译的字节码，以确保 Manifest 准确描述 Wow 在网络和存储中实际读写的内容。该任务运行在模块的 Java 工具链（`kotlin { jvmToolchain(25) }`）上，而不受 Gradle 自身 JDK 版本限制。

### Bean Validation 约束 {#bean-validation-constraints}

命令、事件、状态及嵌套类型上的 Jakarta Bean Validation 约束会自动映射为 JSON Schema 校验关键字，使客户端在发送请求前即可感知约束：

- `@Positive` → `exclusiveMinimum: 0`
- `@NotBlank` → `minLength: 1`
- `@Size` → 长度或元素个数上下界（`minLength`/`maxLength`、`minItems`/`maxItems`）
- `@Pattern` → `pattern`
- `@Email` → `format: "email"`

### 可空性 {#nullability}

字段是否允许为 `null`，以 Wow 的 JSON 实际反序列化行为为准：

- **Kotlin 属性**：遵循其 Kotlin 可空声明，包括类型参数（例如 `List<Long?>` 的元素可为 `null`）。从 Java 推断出的平台类型（`String!`）视为可空。
- **Java 引用类型**：无论是否标注 Jakarta `@NotNull`、JSpecify `@NonNull` 或 `@NullMarked`，均视为可空。缺失或为 `null` 时 Wow 会读作 `null` 并按 `null` 写回；只有 Jackson 自身的标注（`@JsonSetter(nulls = FAIL)` 或创建器参数上的 `required = true`），或 Bean Validation 实现（针对命令字段/getter 上的 Jakarta `@NotNull`）才会拒绝 `null`。永不为 `null` 的值请声明为不可空 Kotlin 属性。
- **Java 基本类型**：永不为 `null`。
- **Java 列表元素**：由于插件无法读取 Java 类型参数的可空性，元素被描述为不可空（尽管运行时可能包含 `null`）。

### 必填性 {#requiredness}

属性是否必填取决于 Jackson 反序列化该类所使用的创建器（creator）：Kotlin 主构造函数、标注 `@JsonCreator` 的次构造函数或工厂方法、Java record 规范构造函数，或 Java `@JsonCreator`。

- **必填**：缺省该字段会导致反序列化失败的创建器参数，包括无默认值的不可空 Kotlin 参数、Java 基本类型、被 Java 创建器转发给 Kotlin 构造函数的不可空属性，以及标有 `required = true` 的参数。
- **可选引用类型**：Kotlin 创建器接收的引用类型（`Optional<X>`、`AtomicReference<X>`、`OptionalInt` 等 Jackson 引用类型）即便标注了 `required = true` 也非必填——缺失时读为空引用，写出时总写为 `null`。不可空 Kotlin 构造函数参数接收的 Java 引用永不为 `null`。
- **非创建器属性**：仅在 JSON 存在该字段时赋值，因此非必填（包括子类固定传给父类的构造参数，如 `class Sub : Base("x")`）；但类体中的不可空 Kotlin 属性（`var name: String = ""`）除外，因为 Wow 总会写出它；若该属性或其类上的 `@JsonInclude` 会省略某些值（只写属性则看命令体是否省略），它仍非必填。
- 字段或 setter 上的 `required = true` 不生效；Jackson 仅对创建器参数生效。

## 往返序列化校验 {#round-trip-serialization-checks}

### 命令与事件 {#commands-and-events}

命令体在转发、命令主题、对端中继、Saga/定时器派生及调度等每一跳都会重新序列化；事件则直接以 Wow 的 JSON 写入日志。任何“会被类读取、却不会被写出”的值都会在传输或存储中丢失（可空时静默丢失，必填时反序列化失败）。因此 `generateWowManifestFragment` 会拒绝以下结构，并指明载荷、属性与读取位置：

- 没有对应写出属性的构造函数参数；
- 非只写的 Kotlin `private val`；
- 有 setter 但无 getter 的属性，或构造器（builder）中构建结果类没有 getter 的属性；
- 缺少配对 `@JsonAnyGetter` 的 `@JsonAnySetter`（类本身或其嵌套值均检查）；
- 事件或常规命令（聚合命令或上下文作业命令，不含挂载命令、系统命令、状态与服务路由载荷）上条目值类型不是 `JsonNode` 或可空 `Any?`（直接作容器的 `ObjectNode`/`JsonNode` 字段或构造参数放行，因为 Jackson 将每个条目按 `JsonNode` 读取）、键类型不是 `String`/`Any?`，或带有自定义反序列化器、转换器、类型标识或 `@JsonIncludeProperties`/`@JsonIgnoreProperties` 键过滤的 `@JsonAnySetter`（即使声明 `schemaOverrides` 也会拒绝）：因为 Manifest 对开放类只写 `additionalProperties: true`，兼容检查看不到条目类上删字段或改为计算属性、看不到值类型收窄（如 `String` 改为 `Int?`、`JsonNode` 改为 `ObjectNode`、`Any?` 改为 `Any`）或枚举变动，也看不到 `Set`、`Double`、`Date`、`Instant`、`Duration` 或自定义编解码带来的静默丢值。请改为按 `JsonNode` 读取（或仅在每个条目都已是纯 JSON 标量、列表或 Map 时改用 `Any?`——切勿存入领域对象，因为 `Map` 协变会导致内存中对象与重放解码后的 Map 行为分叉；JSON 与 schema 不变，无需新修订号），或改用普通 `Map<String, V>` 属性让兼容检查比对 `V`（JSON 结构改变：事件需升 `@Revision` + `@Upgrade`，定时命令需另立新命令）；
- Wow 无法反序列化的类型（如 Kotlin 函数类型，Jackson 会写出 `{}` 但无法构造）；
- 任意深度的内部类（Kotlin `inner class`、Java 非 `static` 嵌套类）——请改为静态/普通嵌套类。

**事件专属规则**：
- 事件禁止使用只写属性（`@JsonProperty(access = WRITE_ONLY)`）；命令允许使用，因为节点重写的命令体会保留只写属性。
- 提交节点直接用内存中的事件对象演进状态，而后续重放则读取反序列化后的 JSON。因此事件同时禁止任何经构造传入或构造后赋值、但既不写出也不读回（`@JsonIgnore`、`@JsonIgnoreProperties`、`@JvmField @Transient`）或只写不读（`@JsonProperty(access = READ_ONLY)` 含构造参数、`@JsonIgnoreProperties(allowGetters = true)`、无 `@JsonAnySetter` 的 `@JsonAnyGetter`）的成员，也禁止首次访问时才赋值的缓存字段（`private var`、Java `transient`）。请改用计算属性、`by lazy` 或基于构造参数计算的 `val`。Java 构造函数计算的 `final` 字段（无排除注解时）允许通过。
- 使用自定义反序列化器或转换器的类在状态与事件上会通过真实 JSON 往返探测所携带成员是否丢失（无法构造可信样本时告警）；委托创建器（delegating creator）整体放行，且 `@JsonAnySetter` 值类型校验仍会跟进反序列化转换器与委托创建器。值类或 `@JsonValue` 类写出的内容在其类按该值读回时按直接持有同等检查（除非由自定义反序列化器或转换器读取）；由 `@JsonAnySetter` 按该类型读回的 `@JsonAnyGetter` 条目亦然。

### 状态与快照往返探测 {#states-and-snapshot-round-trip-probing}

状态会被序列化至快照、集群共享状态与发布的状态事件。生成 Manifest 时会拒绝任何在快照往返中丢失数据的状态（或嵌套值）：

- **只读/不写出成员**：只写属性、Kotlin `private val` 或 `internal` 属性（`internal` 编译后名称会被改编为 `region$module`，与读取名 `region` 不符）、无写出属性的构造参数/setter、无 getter 的 builder 属性、缺少 `@JsonAnyGetter` 的 `@JsonAnySetter`。机密字段请保留为正常写出属性并标注 `@Sensitive`，而非 `WRITE_ONLY`（见[脱敏与可见性](./masking-and-visibility)）。Kotlin 编译器重命名的 setter（值类改编 setter 或 `Boolean isOpen` 的 `setOpen`）会被正常接受。若将原本未写出的字段改为写出，旧快照中不会包含该字段，需按需[重建快照](../operate/replay#snapshots-rebuild-some-on-request)。
- **无法往返的可变成员**：状态（或其嵌套对象）中任何带幕后字段的 Kotlin `var` 或非 `static`/非 `final` Java 字段，只要不能被 Wow 的 JSON 同时写出并读回即被拒绝——包括 `@JsonIgnore`（含组合注解与 mix-in）、冲突访问标记（getter `WRITE_ONLY` 配字段 `READ_ONLY`）、`@JsonIgnoreProperties`、`@JvmField @Transient`、`@JsonIgnoreType`、`@JsonIncludeProperties`、`READ_ONLY` `var`、`@JsonIgnoreProperties(allowGetters = true)`、只有 getter 的 Java `transient`、无 `@JsonAnySetter` 的 `@JsonAnyGetter`，以及 Jackson 不可见的成员（`private var` 或仅有 getter 的 `val items get() = _items` 背后的私有变量）。
- **有损 `@JsonInclude` / `@JsonSetter`**：当可变成员因 `@JsonInclude`（`NON_NULL`/`NON_ABSENT`/`NON_EMPTY`/`NON_DEFAULT`）省略写出，或因 `@JsonSetter(nulls = SKIP / AS_EMPTY)` 跳过/替换 `null`，导致往返后值被替换为不同的构造默认值时构建失败。默认值与省略值一致的无害组合（如 `var banner: String? = null` 配 `NON_NULL`，或 `var tags: List<String> = emptyList()` 配 `NON_EMPTY`）可正常通过。
- **样本实例探测**：构建期会用样本值构造状态及其嵌套对象执行真实往返（会运行构造函数、`init` 块、属性初始化器与访问器——请勿在初始化器中读取时钟、注册表或系统属性）。若因构造函数校验严格而无法构造样本实例，Jackson 完全不可见且无访问器/创建器/`@JsonAnySetter` 触及的成员及只写不读的 `transient` 字段仍会被拒绝；其余无法探测的成员会按类输出一条构建警告（仅在任务实际执行时打印，命中 Gradle 缓存时不打印）。
- **`val` 中的可变集合**：对于持有 `MutableSet`、`ArrayList`、`LongArray` 等可变容器的 `val`，构建会向样本集合插入元素，若序列化 JSON 无变化（例如私有或 `@JsonIgnore` 的 `val`）则构建失败。请改为公开 `val` 或 `var`（配 `private set`）；常量使用只读接口（`Set<String>`、`List`），派生缓存使用 `by lazy`。通过公开 getter 暴露底层集合（`val items: List<Item> get() = lines`）虽能通过构建，但快照加载不匹配时会回退为日志重放；仅暴露计数（`val open get() = reserved.size - released.size`）则无法防止快照静默丢失数据。无法确切探测的情形（Java `final` 字段、`AtomicReference`/`by lazy`/未写出对象内的集合、Java 推断类型如 `Collections.synchronizedSet(…)`、无法构造的类）会输出警告。

### 过滤器与嵌套容器会丢失的值 {#values-a-filter-or-a-nested-container-loses}

- **`@JsonInclude(CUSTOM)` 过滤器**（`valueFilter`、`contentFilter`）：状态、事件和命令上在构建期一律拒绝（`schemaOverrides` 不放行，仅服务路由载荷不受限）。请移除 `@JsonInclude(CUSTOM)`，改为始终写出或使用标准 `@JsonInclude` 模式（`NON_NULL`、`NON_EMPTY`、`NON_DEFAULT`）。
- **运行时快速失败守卫**：`StateJson`、`CommandBodyJson` 与内核事件/定时命令映射器在构建期之外遇到携带 `@JsonInclude(CUSTOM)` 或单遍可迭代/流的类型写出时立即快速失败，不构造也不调用过滤器、不消耗单遍迭代器。已存储的历史照常读取（旧快照无法校验时回退日志重放），仅写出被拒类型时失败。
- **嵌套的可空容器**：构造函数参数的容器里还有内容可空的容器（`List<List<String?>>`、`Map<String, List<Int?>>`），或给泛型容器传入可空实参（`class Page<T>(val items: List<T>)` 的 `Page<String?>`），在状态、事件、命令与路由请求中都会中止构建：第一层不接受 `null` 时，Jackson 在每一层都拒绝 `null`，这样的值写得出、却再也读不回。请让内层类型不可空，或用单独的类持有内层容器（`List<Row>`，其中 `Row(val cells: List<String?>)`）。`List<String?>`、类体中的 `var`，以及带有自己反序列化器的属性能读回其中的 `null`，可以构建。`schemaOverrides` 一律不放行。

## 自定义序列化器、值类型与受限结构 {#custom-serializers-value-types-and-unsupported-shapes}

### 只有服务路由可以持有的形状 {#shapes-only-a-service-route-may-hold}

状态、事件或命令在任意深度持有下列形状时，构建中止。每种都有普通的等价写法：

| 形状 | 改写为 |
| --- | --- |
| 展开成员：`@JsonUnwrapped` | 嵌套对象，或把它的字段写进持有它的类 |
| 开放对象：`@JsonAnyGetter`、`@JsonAnySetter`、`@JsonAppend` | `Map` 属性 |
| 引用包装：`Optional`、`OptionalInt`、`OptionalLong`、`OptionalDouble`、`AtomicReference` 及其子类 | 可空值 `T?` |
| 自定义包含过滤器：`@JsonInclude(CUSTOM)`（`valueFilter` 或 `contentFilter`） | 始终写出，或改用标准 `@JsonInclude` 模式（`NON_NULL`、`NON_EMPTY`、`NON_DEFAULT`） |
| 单遍/非集合可迭代或流类型：原始 `Iterable`、`Sequence`、`Iterator`、`Stream`（`BaseStream`） | 标准 `Collection`、`List` 或 `Set` |

- 服务路由自己的请求与响应可以持有它们。
- 为持有该形状的类或属性声明 schema 即可放行，`@JsonInclude(CUSTOM)` 除外（运行时序列化一律拒绝）。展开成员是其宿主的形状：为该成员或它的类声明 schema 不起作用。
- 普通写法会改变值在 JSON 中的位置：已存储的事件需要新的 `@Revision` 和 `@Upgrade`，状态需要提升 `stateRevision`。
- 本页关于 any-setter、引用类型与展开成员的规则，适用于路由载荷以及如此放行的类。

### 自定义序列化器与 `@JsonValue` {#custom-serializers-and-jsonvalue}

插件不会猜测自定义序列化器的输出结构。遇到以下情况时 `generateWowManifestFragment` 会中止并要求在 `wow { schemaOverrides }` 中显式声明：

- 任意类、接口、抽象类或枚举上（自身或超类型）标注了 `@JsonSerialize(using = …)` 或 `converter`；
- 属性上标注了 `@JsonSerialize(using / converter / contentUsing / contentConverter)` 或 `@JsonRawValue`（典型场景：用 `ToStringSerializer` 将 `Long` 序列化为字符串）；
- 不以构建能识别的标量写出的**值类型**：`@JsonValue` 成员（自身、父类、接口 getter 或值类函数）返回非标量的类或枚举、带有这种成员的抽象类（无论返回什么），或没有这种成员、却出现在集合/数组元素、Map 值、类型参数（`Page<Holder>`）、`Optional` 或 any-getter 值中的 Kotlin `value class`。本身就是集合的值类（`value class Lines(val all: List<Line>) : List<Line> by all`）在这些位置按它所持有的列表描述。

仅有 `@JsonValue` 并不会中止构建。成员返回 [JSON 值](./json-values)所列标量的具体类按该标量描述（`class OrderNo(@get:JsonValue val value: String)` 即 `string`），枚举按其成员给出的各个值描述，`@JsonValue(false)` 可恢复为普通 bean。为这种类声明的 schema 仍然优先。

直接作为属性持有的 Kotlin `value class`（可空或计算属性皆然）默认按其成员类型描述，有 `@JsonValue` 函数时按该函数给出的标量描述，但以下两种形态会被拒绝：
1. `@JsonValue` 函数给出的类型与属性成员类型不同、又不是标量的值类；
2. 持有无上界类型参数的泛型值类（`value class Box<T>(val value: T)`），且类型实参可能包含应用对象（`Box<Card>`、`Box<List<Card>>`），因为敏感字段可能隐藏在任意值之下。JSON 自己分得清的标量（`Box<String>`）与星投影（`Box<*>`）描述为任意值；有上界参数（`Box<T : Card>`）按上界描述。

声明的 schema 只能说明写出的内容，即计算属性的值：读不回原值的值类，无论声明了什么都会被拒绝（[见下文](#a-value-class-that-does-not-read-back)）。

标注 `@JsonUnwrapped` 的值类型同样会被拒绝——请移除 `@JsonUnwrapped` 或直接展开其底层类。

### 声明 `schemaOverrides` {#declaring-schemaoverrides}

键名使用 JVM 二进制类名（嵌套类写作 `Outer$Inner`），或使用 `<二进制类名>#<属性名>` 指定单个属性（以声明 Jackson 所用访问器的类为准，属性名取声明名而非 JSON 重命名后的名字）：

<!-- sample: fragment -->

```kotlin
wow {
    // 带自定义序列化器的整个类型
    schemaOverrides.put(
        "com.example.ledger.Ledger",
        """{"type":"object","properties":{"owner":{"type":"string"},"lines":{"type":"array","items":{"type":"integer","format":"int64"}}},"required":["owner","lines"]}""",
    )
    // 带自定义序列化器的单个属性（例如 Long 使用 ToStringSerializer 写为字符串）
    schemaOverrides.put("com.example.ledger.Order#id", """{"type":"string"}""")
}
```

- 属性级声明优先于类型级声明。模块自己声明的 `<类>#<属性>` 键若该类在类路径上却未声明该属性（拼错、被忽略、继承自父类、`@JsonUnwrapped` 或写成了 JSON 名称），构建会点名失败并在存在正确键时一并给出；模块自己声明的其他未作用于任何地方的键会点名告警。共享的覆盖声明请打包在 API 模块（`me.ahoo.wow.api`，`META-INF/wow/schema-overrides.json`）中，而非公共 convention 插件：API jar 中未用到的有效键保持静默，而 API jar 中无效的 `<类>#<属性>` 键会点名对应 jar 告警。
- 声明后的类型或属性自动成为查询叶节点（`<State>Properties` 到此为止）。
- 对于属性级声明，生成器仍会自动补充可空性（`null`）与查询注解关键字。
- 声明的 schema 同时服务于快照/事件查询、OpenAPI、客户端生成与兼容检查，**必须用 `x-wow-sensitive` 标明其中每个敏感字段**。构建期无法校验序列化器运行时输出是否与声明一致，请务必在同一次提交中同步修改。
- **状态、事件与命令须配读取器**：声明的 schema 只说明如何写出，不说明 Wow 的 JSON 如何读回。在状态、事件和命令中，没有读取器（`AbstractDeserializer` 或无法实例化的容器）的值无论是否声明 `schemaOverrides` 一律被拒绝；每个声明类型或可读属性都会以样例实例执行写出并读回的往返探测（缺少读取器/结构性失败、非合成值编解码失败或丢值/丢成员即拒绝，无法构造可信实例或自定义编解码器拒绝合成探测文本时告警），服务路由载荷仍保留该豁免。带自定义读取器（`@JsonDeserialize(using = …)` 或 `converter`）的类在状态和事件中同样会被探测，丢弃成员值时拒绝（无法构造实例或成员不同样本时告警）。
- **封闭 Schema 方言**：声明的 schema、补全片段、构建合并与节点启动仅接受 Wow 封闭的 JSON Schema 2020-12 方言（匹配 `#/$defs/...` 的 `$ref`、`type`、`enum`、`const`、`properties`、取 schema 对象或 `false` 的 `items`、取 schema 对象或布尔值的 `additionalProperties`、`propertyNames`、`prefixItems`、`allOf`、`anyOf`、`oneOf`、`required`、`$comment`、`title`、`description`、`default`、`examples`、`deprecated`、`readOnly`、`writeOnly`、`minLength`/`maxLength`/`minItems`/`maxItems`/`minProperties`/`maxProperties`、`minimum`/`maximum`/`exclusiveMinimum`/`exclusiveMaximum`、`pattern`、`multipleOf`、`format`、`uniqueItems` 以及 Wow 的 `x-wow-*` 关键字）。任何方言之外的普通关键字（如 `not`、`patternProperties`、`if`/`then`、`contentSchema`、`$defs` 或拼错的键）与非法值（如 `"type": "text"`，或在 `properties`/`allOf`/`anyOf`/`oneOf`/`prefixItems` 中写布尔 schema）都会在四处统一拒绝：用 `{}` 代替 `true`，直接省略该属性或条目而不是写 `false` 或 `{"not": {}}`。对端契约与拉取的 Manifest 遇到未知 `x-wow-*` 关键字以及已知 `x-wow-*` 中的新枚举值、新成员或新变体会告警放行以兼容后续 10.x 次版本，但同样拒绝未知普通关键字与错误原始类型。
- **手写的 `allOf` 与 `const` 仍可使用**：生成器自己不写 `allOf`，`const` 也只用于类型标识；但声明的 schema 可以在方言接受 schema 的任何位置使用两者：`allOf` 表示值同时满足其各部分，`const` 表示任意固定值（`{"allOf":[{"type":"string"},{"const":"FIXED"}]}`）。Manifest 保留其含义；各部分互不冲突的 `allOf` 会写成含义相同的单个 schema。

### 平台类型、引用类型、JSON 树与无符号值类 {#platform-types-references-trees-and-unsigned-value-classes}

- **自动描述的常用标量**：`Year`（整数）、`YearMonth`、`MonthDay`、`ZoneOffset`、`TimeZone`、`Locale`、`Currency`、`URL`（字符串）、`ByteArray`（Base64）、`kotlin.time.Duration` 与 `java.time.Duration`（ISO-8601）、标准日期/时间/数值/UUID 以及 `Month`（枚举）。完整列表见[JSON 值](./json-values)。
- **其他非对象平台类型**（`Charset`、`Path`、`AtomicLong`、包装 `kotlin.time.Duration` 的值类）会中止构建——请声明 `schemaOverrides` 或改用 `String`。
- **引用类型**：在服务路由载荷中（[其他位置拒绝](#shapes-only-a-service-route-may-hold)），`Optional<X>`、`AtomicReference<X>`、`Ref<T> : AtomicReference<T>` 及基本类型可选值（`OptionalInt`/`OptionalLong`/`OptionalDouble`）按其引用目标（可空）描述。固定/包装目标的引用子类（`class CardRef : AtomicReference<Card>()`）、含非目标类型参数的引用、嵌套引用、自身即引用的载荷、作为 Map 键的引用及 `@JsonUnwrapped` 引用均会被拒绝。
- **Jackson 树**：Jackson 3 `tools.jackson.databind` 的 `ObjectNode`（`{"type":"object"}`）、`ArrayNode` 与 `JsonNode`（`{}`）无需声明。Jackson 2 `com.fasterxml.jackson.databind.JsonNode` 一律拒绝（即使声明了 `schemaOverrides`），因为 Jackson 3 会按其 getter 把它写成普通 bean。
- **无符号数值的值类与原始 `@JsonValue` 成员**：包装 `UInt`、`ULong`、`UShort`、`UByte` 的 Kotlin `value class`（可空形式同样无法往返），以及返回非空 `UInt`、`ULong`、`UShort`、`UByte` 或 `kotlin.time.Duration`——或其值类包装（无论是否可空）——的 `@JsonValue` 成员**一律拒绝**（即使声明了 `schemaOverrides`），因为 Jackson 会写出它们的 JVM 底层原始值（`UInt.MAX_VALUE` 写成 `-1`，`Duration` 写成 Kotlin 内部 `Long`），Wow 的 JSON 按这些类型读回时会拒绝。请直接使用无符号/时长类型、将 `@JsonValue` 返回类型声明为这五种类型自身的可空形式（`UInt?`、`ULong?`、`UShort?`、`UByte?` 或 `kotlin.time.Duration?`，Kotlin 会装箱并正确写出，不包括它们的值类包装），或改用包装 `Long`/`String`。
- **含连字符的 Kotlin 属性名**（`` val `card-id` ``）：在状态、事件、命令及服务路由响应中，除非标注 `@get:JsonProperty("card-id")`（或改用无连字符属性名配 `@JsonProperty("card-id")`，或 `@JvmField`），否则构建失败——`jackson-module-kotlin` 会在第一个 `-` 处截断 getter 名称。
- **带模块名改编的 `internal` 属性**：当载荷或其嵌套/包装对象上的 Kotlin `internal` 属性（以及服务路由载荷上未被状态/事件/命令的「只读/不写出成员」规则拒绝的纯 setter `internal set`）被 Jackson 按 `$<module>` 改编后的 JVM 访问器名（例如 `limit$my_module`）写出或读回时，`generateWowManifestFragment` 会输出一条构建警告，指出该属性、改编后的线上名称与修改方式（改为公开/`private set`、用 `@get:JsonProperty` / `@set:JsonProperty` 绑定稳定名称，或在非持久化状态 `var` 场景下用 `@get:JsonIgnore` / `@set:JsonIgnore` 忽略访问器）。作者主动写出的 `$` 名称（如名称中含 `$` 的公开属性、显式 `@get:JsonProperty("Shape$Pin")`、`@get:JvmName("getShape$Pin")` 或 `WRAPPER_OBJECT` 类型标识）以及 `@JsonUnwrapped` 宿主属性不会触发警告。

### 读不回原值的值类 {#a-value-class-that-does-not-read-back}

Wow 的 JSON 按 Kotlin 值类所持有的值写出和读取它，多态的值带着它的类型 ID 和全部字段（见[JSON 值](./json-values#kotlin-value-classes)）。下列形状中，运行时没有任何东西说明那个值的类型，或者它的类型 ID 无处可放，于是它会读回成另一个值，或者根本读不回来。只要状态、事件、命令、服务路由的请求或响应能到达这样的值类，`generateWowManifestFragment` 就拒绝它。`schemaOverrides` 也不能放行：schema 说明写出的内容，改变不了读取的内容。

**JVM 不保留的类型实参：**

- **作为属性持有的泛型值类**：`value class Box<T>(val value: T)` 的属性在 JVM 上是 `Object`，所以 `Box<Item>` 读回为映射，`Box<Long>` 读回为 `Int`，`Box<UUID>` 读回为 `String`。构造函数接收的 `Values<Item>`（`value class Values<T>(val values: List<T>)`）读回为映射的列表。
  - _可以构建_：JSON 自己分得清的实参（`String`、`Int`、`Boolean`、`Any`、`*`，以及由它们组成的 `List` 和以 `String` 为键的 `Map`）；实参就是类型参数的上界，或是由类型 ID 指明的上界的子类型（`value class Bounded<T : Payment>(val value: T)` 的 `Bounded<Card>`）；作为列表元素、映射的值或 `Optional` 的值持有的值类，它保留自己的实参（`List<Box<Long>>`）；以及类体中的属性持有的、包装容器的值类（`var lines: Values<Line>`），除非它的实参带类型 ID。
- **实参带类型 ID、或持有带类型 ID 的值的计算属性**：`val tender: Box<Payment> get() = …` 写出时会缺少类型 ID。
- **逐层增长的类型实参**：`value class Nest<T>(val all: List<Nest<List<T>>>)` 会让 Jackson 不断构建更深的类型，其他类也一样。实参保持不变的可以构建（`value class Tree<T>(val children: List<Tree<T>>)`）。

**无处可放的类型 ID：**

- **自身带类型 ID 的值类**：自己声明了 `@JsonTypeInfo` 的值类；直接声明为某个子类型值类的属性，它应当声明为那个多态类型；以及作为多态类型的子类型，并且
  - 持有标量、自带类型 ID 的值，或可能写作 `null` 的值（`Item?`、`Optional`，或包装它们的值类）；
  - 类型 ID 由自己的属性说明（`DEDUCTION`、`EXISTING_PROPERTY`）；
  - 按 `@JsonValue` 函数写出，函数是它自己的，或属于作为类型实参由它持有的值类。

  由属性自己给出类型 ID 时（属性上的 `@JsonTypeInfo`），作为该属性声明类型的子类型的值类受同样的约束。持有 `Optional` 的值类在那里由 Wow 读取时也被拒绝，无论是列表的元素，还是构造函数接收的 `Maybe`（`value class Maybe(val payment: Optional<Payment>)`）：空的 `Optional` 写成 `null`，而持有 `Optional` 的值类不能从 `null` 读出。
- **带类型 ID 的类由 `@JsonValue` 成员给出的值类**：该类按这个值写出，只带它自己的类型 ID。`Res` 和 `Settled` 声明了类型 ID 时，`data class Done<T>(@get:JsonValue val value: T) : Res<T>` 和 `data class Paid(@get:JsonValue val tender: Tender) : Settled` 就是这样的类。下列值类被拒绝：
  - 自己是子类型，或持有自带类型 ID 的值（`Paid`、`Res<Tender>`）；
  - 可能写作 `null`，外面包着的 `Optional` 为空也算（`Res<Optional<Lines>>`）；
  - 作为类型实参，持有 `String`、`Int`、`Double`、`Boolean`，或它们的超类型，例如 `Any`、`Number`、`CharSequence`（`Res<Box<Number>>`），Jackson 写出它们时不带这个类型 ID；或者带有 `@JsonValue` 函数。值类自己声明的 `Number` 或 `CharSequence`（`value class Amount(val number: Number)` 的 `Res<Amount>`）写出时带着它，可以构建。

  其余的可以构建（`Res<Lines>`）。成员给出的值会穿过 `Optional`、另一个值类和另一个带 `@JsonValue` 成员的类，一直查到真正写出的值；作为子类型的值类所持有的值也一样。请给出一个以该值类为属性的类。
- **漏掉类型 ID 的 `@JsonValue` 函数**：Jackson 只按函数给出的值的类写出它，所以给出多态类型的列表、映射、`Optional` 或其他泛型类的函数（`fun json(): List<Payment>`）被拒绝。给出该类型本身、它的数组，或以该列表为属性的类时，可以构建。带有任何 `@JsonValue` 函数的值类作为属性持有、而它所持有的值自带类型 ID 时（`value class Tender(val payment: Payment)`），也被拒绝，因为它在写出时就会失败。

**不按所持有的值写出的集合或映射**：值类本身就是集合或映射时，Jackson 把它写成它所包含的内容。它持有同类的集合或映射、且从不为 `null` 时可以构建，委托给所持有的值的写法就是这样。它持有别的东西（`value class Words(val text: String) : Collection<String>`），或者带有 `@JsonValue` 函数时被拒绝，因为那个函数不会被用到。

**写出与读取形式不同**，在 Wow 会读取的负载中（响应以外的全部）被拒绝：

- **带 `@JsonValue` 函数、却没有 `@JsonCreator` 或 `@JsonDeserialize`**：按函数的结果写出，却按值类所持有的值读取。
- **读不了所写内容的 `@JsonCreator`**：有两个；接收的不是一个值，或接收它自己的类型参数（`<U> of(values: List<U>)`）；以及没有 `@JsonValue` 函数时，读不了值类所持有的每一个值（以 `String` 或 `Int` 接收 `Long`）。
- **带 `@JsonValue` 成员的类，其 `@JsonCreator(mode = DELEGATING)` 接收值类**（`constructor(@get:JsonValue val lines: Lines)`）：JVM 让它接收值类所持有的值，Jackson 却把值类交给它，调用因此失败。请改由工厂函数接收值类所持有的值，即 `List<Line>`。包装 `String`、`Int` 或 `Long` 的值类可以构建，类型参数也可以（`Done<Lines>`）。参数带默认值（`val lines: Lines = Lines(emptyList())`），或者标注在主构造函数之外的构造函数上时，接收任何值类的 `@JsonCreator` 都被拒绝，Kotlin 自己的值类（例如 `Duration`）也不例外，除非另有一个工厂函数带有该标注：Kotlin 把构造函数的标注放在了 Jackson 不查看的地方。
- **放在值旁边的类型 ID**（构造函数接收的属性上的 `EXTERNAL_PROPERTY`）：读取该值类的一切都得不到它，你自己写在值类或属性上的 `@JsonDeserialize` 也不例外；命令和请求的消息体不接受未知属性，所以读不进来。
- **类体中的属性**（`var dept: Dept`），其值类带有 `@JsonValue` 函数、`@JsonCreator` 或 `@JsonDeserialize`：setter 或字段按它所持有的值读取它，这些都不会被用到。请由构造函数接收该属性。主构造函数上的 `@JsonCreator` 在那里可以构建，因为它读取的就是值类所持有的值。

请直接持有被包装的类型，或者使用指明了类型的值类：用 `value class Boxed(val value: Item)`，而不是 `Box<Item>`。值类上你自己的 `@JsonSerialize` 和 `@JsonDeserialize` 代替 Wow 的读写，照常有效，旁边有 `EXTERNAL_PROPERTY` 时除外。直接由另一个值类持有的值类，按它所持有的值看待，因为在那里它对自己的 JSON 的说明都不会被用到。

```text
Value classes that Wow's JSON writes and does not read back as the same value, or writes without the type id of what they hold: com.example.ledger.Ledger#line, a com.example.ledger.Box<com.example.ledger.Line>, of whose com.example.ledger.Line in com.example.ledger.Box the JVM keeps a java.lang.Object. Hold the wrapped type itself instead of the value class, or a value class that names the type (value class Boxed(val value: Item), not Box<Item>); no schema override lets it through.
```

有些值类可以构建，却仍会丢失它持有的 `null` 或空 `Optional`，因为 JSON 只有一个 `null`。这些值不受支持，构建也看不出来：[JSON 值](./json-values#a-null-within-a-value-class)逐一列出它们，以及应当怎样持有。

### `@JsonUnwrapped` 规则 {#jsonunwrapped-rules}

状态、事件和命令不得持有展开成员（[见上文](#shapes-only-a-service-route-may-hold)），除非为持有它的类声明了 schema。允许出现之处，其属性会连同 `prefix`/`suffix` 直接展平进外层对象的 `properties`（不再套 `allOf`）：

- **线上属性名冲突**：展开成员写出的线上属性名若与外层对象或其他展开成员已声明的属性名重名，则构建失败——请重命名其中之一或添加 `prefix`/`suffix`。
- **展开类的声明 schema**：为展开成员的类声明的 `schemaOverrides` 必须是扁平对象 schema：直接写出 `properties` 与 `required`，或经由指向某个类的 `$ref`、由此类 schema 组成的 `allOf` 写出，它们都会并入外层对象。若使用 `anyOf` 或 `oneOf`，或所引用的不是构建中的类、或引用了自身，则构建失败，并指明该成员与声明。
- **嵌套前缀/后缀**：带 `prefix`/`suffix` 的展开成员若其类型内部又展开了成员，则构建失败（服务路由请求除外），因为 Jackson 写出内层属性时不带外层前后缀、读取时却要求携带。
- **可空展开成员**（`Home?`、任意 Java 成员，或类型参数 `T` 由 Kotlin 子类/持有者传入可空实参（`Base<Home?>`）或由 Java 子类传入任意类型实参（`class Sub extends Base<Home>`，Kotlin 视为平台类型，一律按可空处理））：在由 Jackson 默认反序列化器读取的状态、事件和命令中一律拒绝（即使声明 `schemaOverrides`），因为 `null` 写出时无任何键，读回时无法区分缺失与空对象。请改为不可空、提供自定义 `@JsonDeserialize(using = …)`（不得仅委托 `readTreeAsValue`，也不能是转换器），或改为普通嵌套属性（已存数据需升级事件 `@Revision` + `@Upgrade` 或状态修订号）。计算属性及 Jackson 不展开的类型（如 Map）可为空。
- **读写不对称的展开成员**：在状态、事件和命令中一律拒绝（仅标 `@param:JsonUnwrapped`、参数前后缀不一致、无支持属性的构造参数、属性级序列化器或非展开反序列化器、构造参数上展开标量/集合/Map、状态/事件中只写展开、`Optional`，以及命令中属性级反序列化器/转换器）。
- 状态的展开属性会展平为 `<State>View` 的直接字段和 `<Context>Contract` 的查询常量。

### 多态、抽象类型与受限 Jackson 特性 {#polymorphism-abstract-types-and-jackson-features}

- **多态类型（`@JsonTypeInfo`）**：按 `@JsonSubTypes` 或 Kotlin/Java `sealed` 类/接口的全部子类（保留类型实参）描述。以下情况会中止构建：带 `@JsonTypeInfo` 却未列子类型的开放/抽象类或接口；含非 `final`/非 `sealed` 子类的 `sealed` 类型；`use` 不是 `NAME` 或 `CLASS`；`include = EXTERNAL_PROPERTY`；或属性单独声明 `@JsonTypeInfo` 却未列子类型。若 Wow 的 JSON 以多个类型标识读取同一子类型（`@JsonSubTypes.Type(names = …)`、同一类以两个名称列出，或 Jackson 同时读取两者时的 `@JsonSubTypes` `name` 与 `@JsonTypeName` 冲突，如 Kotlin 密封类型），或其写出的类型标识与 schema 描述不一致，同样中止构建——请在 `@JsonSubTypes.Type` 中只给一个 `name`（或在类上使用 `@JsonTypeName`），存储的事件或状态中的历史类型标识改用 `@Revision` + `@Upgrade`（或状态修订号）处理，而非 `names`。在状态、事件或命令中，两个不同子类型共用同一 `NAME` 或 `SIMPLE_NAME` 类型标识（或叶子类型与中间密封类型共用同一类型标识）时，即便声明 `schemaOverrides` 也会被拒绝（除非由外层自定义反序列化器、重写了 `deserializeWithType` 的反序列化器，或子类型继承的基类自定义反序列化器读取），因为 Jackson 读取时一个类型标识只能映射到一个类——请为每个子类型指定各自的名称。多态子类型的 `@JsonValue` 成员若返回另一个多态类型（类型标识冲突），或返回可空类型、引用类型（`Optional`、`AtomicReference`）或写出 `null` 的枚举（写出不带类型标识的裸 `null`），则在所有载荷（含服务路由响应）中一律拒绝，即使声明了 `schemaOverrides` 也不放行——请将该值包装为子类型上的具名属性，或让 `@JsonValue` 的返回类型既非可空也非多态。
- **类型标识风格与联合规范写法**：每个多态联合一律写作 `$ref` 组成的 `anyOf`（即便只有 1 个子类型），并携带 `x-wow-type-id`（`{"property": "<属性名>"}` 或 `{"wrapper": "object"|"array"}`，若 `defaultImpl` 属于子类型则附带 `"default"`）。`PROPERTY`/`EXISTING_PROPERTY` 将区分字段 `const` 直接合并到子类型的 `$defs` 对象定义中（不套 `allOf`）；`WRAPPER_OBJECT` 写作单键对象；`WRAPPER_ARRAY` 写作 `prefixItems` 元组。唯一原地写出的分支，是把自己也列入 `@JsonSubTypes` 的开放类自身的对象：该类的键已是联合的名字，因此它自身的对象直接写在 `anyOf` 中。属性级 `@JsonTypeInfo` 若与类自身的类型标识一致（或对没有类型标识的类使用 `Id.NONE`），则与普通属性一样引用该类的定义；若写出另一种类型标识，或在类有类型标识时将其关闭，则对象原地写出。类若仅通过这类原地位置引用自身，则构建失败——请将 `@JsonTypeInfo` 移至类上或用普通类型属性打破环。若载荷在不符合查询路径语法的键名下持有 `@Sensitive`（例如嵌套类 `WRAPPER_OBJECT` 含 `$`、`use = CLASS` 含 `.` 或特殊字符 `@JsonProperty`），构建会中止——请改用 `@JsonTypeName` 或 `include = PROPERTY`。
- **无类型标识的抽象/接口/密封应用类型**：应用自身的接口、抽象类或无 `@JsonTypeInfo` 的 `sealed` 类型（以及 `@JsonSerialize(as = …)` / `@JsonDeserialize(as = …)`）会中止构建，除非提供 `schemaOverrides` 并配备读取器、补充类型标识与子类型，或改用具体类。平台类型（`CharSequence`、`Number`、`Any`、集合、Map、引用）、Jackson 树及命令中的 `me.ahoo.wow.api.query` 除外；开放具体类按自身属性描述。
- **禁止的 Jackson 注解**：`@JsonView`、`@JsonFilter`、`@JsonIdentityInfo`、`@JsonIdentityReference`、`@JsonManagedReference`、`@JsonBackReference` 会中止构建（请调整模型或声明 `schemaOverrides`）。无法往返的类（对象上的委托创建器、写为对象的枚举、无 `@JsonAnySetter` 的 `@JsonAnyGetter`、无键反序列化器的 Map 键，或写出 JSON 对象（bean 或 Map）但创建器无法读回对象的 `@JsonValue` 类）即便声明 `schemaOverrides` 也会被拒绝，无论是直接持有、在值类中、按该值读回的 `@JsonValue` 之后，还是按该类型读回的 `@JsonAnyGetter` 条目。
- **`@JsonFormat`**：当 `shape` 改变 JSON 类型（如 `Instant` 写为数字、`BigDecimal`/`Long` 写为字符串、枚举写为序号、对象写为数组）或 `pattern` 改变默认字符串格式时构建中止——请移除 `@JsonFormat` 或声明 `schemaOverrides`。
- **Map 键**：仅允许 Wow 标量、枚举、标量值类型、带 `@JsonKey` 的类，或标有 `@JsonSerialize(keyUsing = …)` 的属性。其他键类型（数据类、接口、`Any`、包装类的对象值类）会以 `toString()` 写出，即便声明 `schemaOverrides` 也会被拒绝。在状态、事件、命令与路由请求中，带 `@JsonKey` 的 Map 键类仅在其键读取器（`@JsonDeserialize(keyUsing = …)`、单 `String` 参数 `@JsonCreator`、`valueOf`/`fromString` 或隐式单 `String` 构造函数）能将 `@JsonKey` 写出的线上文本无损往返读回时才放行（只写的路由响应豁免）；存在公开构造函数时请在构造函数中做规范化或校验，否则请将构造函数设为私有并放在执行规范化的 `@JsonCreator` 工厂后面。若某个 `@JsonKey` 键类型无法抽样探测，或显式键读取器拒绝了所有合成探测文本，构建会发出告警。敏感值类型或 `@Sensitive` 的 `@JsonKey` 成员严禁作 Map 键。

## Swagger `@Schema` 文档回退规则 {#swagger-schema-fallback-for-field-documentation}

当类或属性未标注 `@Summary` 或 `@Description` 时，Wow 会自动回退读取 `io.swagger.v3.oas.annotations.media.Schema`：

- `@Schema(title = …)` 作为摘要（优先级低于 `@Summary`）。
- `@Schema(description = …)` 作为描述（优先级低于 `@Description`，高于 KDoc）。
- 空白字符串视为未提供；未引入 Swagger 依赖时无任何影响。
- **其余 `@Schema` 属性一律忽略**：`name`、`hidden`、`requiredMode`、`nullable`、`type`、`format`、数值边界、`defaultValue`、示例与 `deprecated` 均不改变 schema；其他 Swagger 注解也不读取。
- **识别的目标位置**：`@get:Schema`、`@field:Schema`、Kotlin 构造参数或类体属性上的裸 `@Schema`、计算属性及继承的接口/父类属性上的 `@get:Schema`（不识别 `@set:` 与 `@setparam:`），以及 Java 字段、getter 与 record 组件。

## 查询字段（`<State>Properties`）生成与 `queryLeaves` {#query-field-stateproperties-generation-and-queryleaves}

当领域模块类路径包含 `wow-query-api` 时，KSP 会在字节码生成之前产出 `<State>Properties` 常量。遍历只深入 KSP 能确认 Jackson 会按普通 bean 写出的类型，其余位置止步于属性本身（仍保留属性自身常量，查询也可继续使用字符串路径 `"state.…"`）：

- **普通 bean**：非枚举/对象/抽象/密封/值类、非密封接口、非列出 ≥ 2 个 `@JsonSubTypes` 的应用类或接口；超类型不含集合、Map、`CharSequence`、数值、日期或 `JsonNode`；且不含 `@JsonValue`、`@JsonFormat`、`@JsonSerialize` 或包裹式类型标识。
- **集合**：List、Set、`SortedSet`、`Deque`、数组及 `Iterable` 会为 `elementMatch { }` 生成元素字段。类的 `Sequence` 是**编译错误**（Jackson 反序列化其元素为 Map，请改用 `List` 或 `Set`）。
- **不生成常量的形态**：`@JsonUnwrapped` 及其内部字段、带 ≥ 2 个 `@JsonSubTypes` 的状态类、KSP 无法确定 JSON 名称的属性（`@get:JvmName`、`@get:JvmSynthetic`、`@get:java.beans.Transient`、setter 重命名、歧义构造参数注解）、`WRITE_ONLY` 属性、`@JsonIgnoreType` 属性及 `@Transient` / Java `transient` 字段。
- **自定义查询叶节点**：若某类型由模块序列化器按标量/不透明结构写出，请在构建脚本中声明 `wow { queryLeaves.add("com.example.Audience") }` 或 `"com.example.Order#extra"`（Kotlin/Groovy 字符串中嵌套类的 `$` 需转义为 `\$`）。所有 `schemaOverrides` 键自动成为查询叶节点。
- **Schema 交叉校验**：`generateWowManifestFragment` 会核对每个生成的常量是否真实存在于编译后的状态 schema 中，不匹配则构建失败。使用 `@JsonAnyGetter` 时请直接标在属性 getter（`@get:JsonAnyGetter`）或非属性方法上，以确保 KSP 与 Jackson 视图一致。

## Manifest 命名、错误码、`$defs` 键与 `requires` {#manifest-names-codes-defs-keys-and-requires}

### 标识符语法 {#identifier-grammars}

因为这些名称直接构成 Kafka 主题、URL 路径和 `Wow-Wait` 跳点，编译器与所有 Manifest 读取器（`META-INF/wow/manifest.schema.json`、契约生成器、TypeScript 生成器）统一强制执行以下 ASCII 语法：

| 条目 | 语法 | 示例 |
| --- | --- | --- |
| 上下文名 | `[a-z][a-z0-9]*(?:-[a-z0-9]+)*`（不含 `.` 和 `--`；Manifest 内唯一） | `eshop-catalog` |
| 聚合名 | `[A-Za-z](?:[_-]?[A-Za-z0-9])*[_-]?`（不含 `.` 和连续 `_`/`-`；转小写并将 `-` 折为 `_` 后在上下文内唯一；`schedule` 与 `snapshot` 保留） | `order-item` |
| 命令或事件名 | `[A-Za-z][A-Za-z0-9_-]*` 或 `wow(?:\.[A-Za-z][A-Za-z0-9_-]*)+` | `PlaceOrder`、`wow.lifecycle.DeleteAggregate` |
| 订阅名 | `<处理器名>.<方法名或共享订阅名>` | `OrderProcessSaga.onOrderSubmitted` |
| 错误码 | 点分段落 `[A-Za-z0-9][A-Za-z0-9_-]*`（不得以 `wow.` 开头） | `shop.cart.out-of-stock`、`404` |

`manifest.schema.json` 同时拒绝非 32 位整数、小于 1 的 `stateRevision`/`retryAfter`、非必填路径变量、与 `retry` 矛盾的 `retryAfter`、名为 `owner` 或 `space` 的自定义访问属性，以及 `$defs` 或服务路由内联 schema 中落在 Wow 封闭方言之外的关键字与取值（为向前兼容接受未知 `x-wow-*` 关键字及任意字符串 `format`）。

### `$defs` Schema 键 {#defs-schema-keys}

`$defs` 键名不依赖 JVM 包名或引用位置：

| 定义对象 | 键名规则 | 示例 |
| --- | --- | --- |
| 聚合状态 | `<context>.<aggregate>` | `shop.cart` |
| 命令（含挂载命令）或事件 | `<context>.<aggregate>.<name>` | `shop.cart.AddItem` |
| 系统命令 | 系统命令全名 | `wow.lifecycle.TransferOwner` |
| `me.ahoo.wow.api` 模型类型 | `wow.<子路径>` | `wow.result.CommandResult` |
| 值对象、枚举、多态类型/子类型、路由载荷 | `<context>.<name>`（优先 `@Name`，否则外围类名 + 简单类名） | `shop.CartItem`、`shop.Payment.Card` |
| 泛型参数化类型 | `<键>(<实参1>,<实参2>?)`（平台类型用简单类名） | `shop.Page(shop.CartItem?)`、`shop.Box(String)` |

- 所有非标量类型（类、枚举、多态联合与子类型、泛型参数化实例及类级 `schemaOverrides`）无论被引用一次还是多次，均在 `$defs` 中拥有唯一规范定义并通过 `$ref` 引用；平台标量、`Any`、`CharSequence`、Jackson 树、集合与 Map 保持内联。每个类对象一律写出 `"properties"`（空类为 `{}`），`const` 专用于多态类型标识（单值枚举与 `@AssertTrue`/`@AssertFalse` 使用 `enum`）。
- 同上下文内两个类碰撞同一键名会中止构建（用 `@Name` 改名或用自有类型包装）。
- JVM 二进制类名仅保留在 `x-wow-class` 中（内部端口与契约保留，公开端口剔除），兼容检查所需的 Jackson 读取元数据关键字同样如此：`x-wow-given-up`（`@JsonIgnoreProperties`）、`x-wow-json-alias`（`@JsonAlias`）与 `x-wow-json-reader`（`own` / `partial` / `unwrapped`）。
- 可空引用写为 `"anyOf": [{"type": "null"}, {"$ref": "#/$defs/<key>"}]`（可空标量写为 `"type": ["string", "null"]`）。手写 `schemaOverrides` 也可使用 `oneOf` 或调换顺序。
- 订阅引用的命令（`derives`、`calls`、`rejected`、`committed`、`schedules`）在类路径可解析时写作线上全名（`<context>.<aggregate>.<Command>` 或 `wow.*`），否则保留 `#/$defs/<key>`（`source.eventSchemas` 同理）。

### `requires` 能力标记 {#requires-feature-markers}

当 Manifest（或其中某个上下文/聚合）语义发生变化时，可通过 `requires` 声明能力标记。所有合规读取器（JVM 宿主/构建/对端契约、`@ahoo-wang/wow-client` 的 `checkManifest`/`fetchManifest` 以及 `wow-generator`）遇到不认识的标记都会拒绝整份 Manifest，并指出层级、节点与标记名。在任意层级新增标记属于**破坏性变更**，移除标记属于**增量变更**。格式 1 尚未定义任何标记。
