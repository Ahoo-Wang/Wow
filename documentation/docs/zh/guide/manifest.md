---
title: Manifest 与兼容
description: 服务的 Manifest 怎样构建和合并、用于什么、对端怎样得到它们那一部分，以及兼容检查怎样防止改变破坏客户端。
outline: deep
---

# Manifest 与兼容

服务的 Manifest 就是一份文档形式的契约：它的上下文、聚合、命令、事件、状态 schema、订阅、发布的事件流和错误码。路由、OpenAPI 文档、生成的客户端、等待计划和查询准入都从它推出。本页跟随它从编译器到服务、到对端、再到兼容检查。它为什么存在，见[一份契约：Manifest](../concepts/contract)。

## 从片段到服务的 Manifest {#from-fragments-to-the-service-s-manifest}

1. **编译器**写出每个领域模块的片段 `META-INF/wow/manifest/<module>.json`（[编译器生成什么](./generated-code#the-manifest-fragment)）。
2. **Gradle 插件**（`generateWowManifestFragment`）用片段中类型的 JSON Schema、查询关键字和状态的指纹补全片段。类型上的 Jakarta Bean Validation 约束成为它的 schema 的校验关键字，客户端在发送之前就能看到：`@Positive` 是值为 0 的 `exclusiveMinimum`，`@NotBlank` 是值为 1 的 `minLength`，`@Size` 是长度或条目数的上下界，`@Pattern` 是 `pattern`，`@Email` 是 `email` 格式。

   字段能否为 null 取决于 Wow 的 JSON 如何读取它。Kotlin 属性取决于它的类型，类型参数也是（`List<Long?>` 的元素可以为 null），平台类型（从 Java 声明推断出的类型，如 `String!`）可以为 null。Java 引用无论带什么标记都可以为 null，Jakarta 的 `@NotNull`、JSpecify 的 `@NonNull` 或 `@NullMarked`，或其他任何标记都一样：请求体省略它或给出 `null` 时，Wow 的 JSON 把它读为 `null`，并照样写回；只有 Jackson 自己的标记（`@JsonSetter(nulls = FAIL)`，以及创建者参数上的 `required = true`）会拒绝它，或者 Bean Validation 实现会拒绝它，且仅当 Jakarta 的 `@NotNull` 标在命令的字段或 getter 上。永不为 null 的值，请写成类型不可空的 Kotlin 属性。Java 基本类型从不为 null。

   属性是否必填，取决于 Jackson 对所描述的类的回答，按 Wow 的 JSON 读取该类所用的创建者来读：Kotlin 类的主构造函数，或它标了 `@JsonCreator` 的次构造函数或工厂；record 的规范构造函数；Java 的 `@JsonCreator`。该创建者接收的属性，在 Wow 的 JSON 拒绝缺少它的请求体时是必填的：类型不可空且没有默认值的 Kotlin 参数、Java 基本类型、Java 创建者转交给 Kotlin 类构造函数的非空属性，或标了 `required = true` 的参数。Kotlin 创建者接收的引用（`Optional<X>`、`AtomicReference<X>`、`OptionalInt`，以及 Jackson 当作引用的任何类型）不是必填的，标没标 `required = true` 都一样：请求体省略它时，Wow 的 JSON 把它读为空引用，尽管写出时总会写它，空引用写为 `null`。Kotlin 类的构造函数接收的 Java 引用，在参数不可空时永不为 null。创建者不接收的属性只在请求体带有它时才被设置，所以不是必填的（超类的构造函数声明、由该类传入的属性也是，如 `class Sub : Base("x")`）；例外是类体中类型不可空的 Kotlin 属性（`var name: String = ""`），Wow 的 JSON 总会写出它。字段或 setter 上的 `required = true` 不起作用：Jackson 只对创建者的参数遵守它。Java 列表的元素被描述为永不为 null，尽管元素可以为 null：插件读不到 Java 类型参数的可空性。

   补全后的片段替换模块资源中编译器写出的那个。这个任务要加载模块编译出的类，所以它运行在模块的 Java 工具链（`kotlin { jvmToolchain(25) }`）上，而不是运行 Gradle 的 JVM 上：Gradle 可以比模块的 JDK 更旧。
3. **在构建时**，`mergeWowManifest` 把服务运行时类路径上的片段合并成 `build/wow/manifest.json`。
4. **在启动时**，宿主合并同样的片段，加上框架的错误码，并在 `GET /wow/manifest` 上提供结果：内部端口把它提供给集群中的服务，公开端口只在 `wow.http.manifest.enabled: true` 时提供（默认关闭，因为 Manifest 列出了服务的每条路由、每个 schema 和每个错误），并与那里的每条路由一样需要认证：没有调用者的请求得到 401。

快照查询从补全后的片段读取状态 schema：只有插件补全之后，状态字段才能被过滤和排序。

补全片段时，插件还要求每个命令类和事件类只读取其写出方写出的内容：类在这里已加载，Jackson 能说明两者。命令体在它经过的每一跳（转发、命令主题、对端转交、saga 或定时器的命令、调度）都从对象重新写出，写出的是其类读取的内容；事件按 Wow 的 JSON 写出的样子存储。类读取而其写出方不写出的值会在那里丢失，可为 null 时不声不响，必填的则无法读取。所以生成 Manifest 会失败，指出载荷、属性和类读取它的位置：没有属性持有的构造函数参数、不是只写的 Kotlin `private val`、没有 getter 的 setter、被构建的类没有 getter 的构建器属性，或者没有 `@JsonAnyGetter` 的 `@JsonAnySetter`，在类本身或它持有的值中都一样。在事件上，只写属性（`@JsonProperty(access = WRITE_ONLY)`）也属此列，因为 Wow 的 JSON 在它写出的一切中都不包含它；在命令上，节点写出的命令体包含它。把值放在写出方写出的属性里，或在命令上用 `@JsonIgnore` 忽略它并由类给出默认值；在事件上，由构造传入或构造后赋值、且 Wow 的 JSON 既不写出也不读取（`@JsonIgnore`、`@JsonIgnoreProperties` 或 `@JvmField @Transient`），或写出却从不读回（`@JsonProperty(access = READ_ONLY)`，标在构造参数上的也算；类自身或持有方的 `@JsonIgnoreProperties(allowGetters = true)` 列出的名字；或没有 `@JsonAnySetter` 相配的 `@JsonAnyGetter` 映射）的成员同样会被拒绝，因为提交节点从决策产出的事件对象演进状态，而每次重放读取的是解码后的事件。构造之后赋值的成员还要通过下文状态的检查，用的是同样的往返检验：事件在发布前设置的 `private var`，Jackson 看不见，写进日志时就没有它的值。让 Wow 的 JSON 写出并读回它，或者从写出的内容推导：计算 getter、`by lazy` 的 `val`，或由类根据构造参数算出的 `val`（重放时会再算一次）。对会被赋值的成员，`@JsonIgnore` 不是出路：它同样让日志里没有这个值。构建分辨不出缓存与这样的值：首次取用时才填入的字段（`private var`、Java 的 transient 字段）同样会被拒绝，请改用 `by lazy`，或在取用处计算。构造器算出的 Java 字段，只要是 `final`、没有上述标注、也没有被持有它的对象的 `@JsonIgnoreProperties` 或 `@JsonIncludeProperties` 排除就放行：构建分辨不出它与构造时给定的字段。Wow 的 JSON 没有读取方的类型的值（例如 Kotlin 函数类型，Jackson 会把它写成 `{}` 且无法构造）与不写出的值一样会被拒绝。内部类（Kotlin 的 `inner class`、Java 中非 `static` 的嵌套类）的值在任何深度也会被拒绝：Jackson 只在它正在读取的外围类实例里构造它，构建不接受这种情况，请改为嵌套类。由自有反序列化器或转换器、或通过委托创建器读取的类整体读取，不会被深入检查。

状态与事件受同一条规则约束。Wow 的 JSON 在状态的快照、节点共享的状态和状态事件携带的状态里写出它，三处都不包含它不按类读取的名字写出的值：只写属性、Kotlin 的 `private val`、`internal` 属性（Kotlin 以改编后的名字写出它，如 `region$module`，读取的却是 `region`）、没有被写出的属性持有的构造参数或 setter、被构建的类没有 getter 的构建器属性，以及没有 `@JsonAnyGetter` 的 `@JsonAnySetter` 读取的条目。无论类给它什么默认值，状态类或它持有的值里只要有这样一个值，生成 Manifest 就会失败，并指出状态、属性和类读取它的位置：从快照加载的状态上，决策函数读到的是默认值，而不是它的事件设置的值，于是同一个命令在重放之后和在快照之后可能做出不同的决定。没有默认值的值会让每个快照都读不回来，或读回 `null`。所以状态不持有只写值：把机密放在 Wow 的 JSON 写出的属性里，由快照保存，并标上 `@Sensitive`（在声明的 schema 中是 `x-wow-sensitive` 及其 `x-wow-mask`），它在任何读取处都会被掩码（[查询](./queries#where-masking-stops)）；或者把它移出状态。Kotlin 以不同于属性名的名字编译的 setter，例如值类改编后的 setter，或 Boolean `isOpen` 的 `setOpen`，自己不读取任何值：Jackson 以属性的名字读写这个值，构建接受它。这样的值改为 Wow 的 JSON 写出的属性之前存下的快照不包含它：在聚合的下一个快照之前，从这种快照加载读到的是该属性的默认值。这个值要紧时，让服务从日志重建该聚合的快照（[按请求重建](../operate/replay#snapshots-rebuild-some-on-request)）。

状态的溯源函数在构造之后能赋值的值，必须是 Wow 的 JSON 既写出又读回的值；否则从快照加载的状态拿到的是类在构造时给它的值，而不是它的事件设置的值，决策函数读到的也是前者。这样的成员指带幕后字段的 Kotlin `var`，或既非 static 也非 final 的 Java 字段。当状态类或其持有的对象里存在 Wow 的 JSON 未既写出又读回的此类成员时，生成 Manifest 会失败：它的字段或某个访问器上的 `@JsonIgnore`（包括注解组合或 mix-in 里的）、它自己的访问标记导致 Jackson 丢掉该属性（getter 上的 `WRITE_ONLY` 与字段上的 `READ_ONLY` 并存）、类的 `@JsonIgnoreProperties` 里列出它的名字、`@JvmField @Transient` 字段、`@JsonIgnoreType` 标注类型的成员、被 `@JsonIncludeProperties` 排除的成员、写出却不读回的成员（带 `@JsonProperty(access = READ_ONLY)` 的 `var`、`@JsonIgnoreProperties(allowGetters = true)` 列出的名字、只有 getter 的 Java transient 字段、没有 `@JsonAnySetter` 相配的 `@JsonAnyGetter` 映射），以及——在构建期能够构造类实例进行快照往返检验时——Jackson 看不见的成员（Kotlin `private var`、Jackson 不采用任何访问器的 Java 字段，或只有 getter 的 `val` 背后的私有 `var`——Wow 的 JSON 不把 getter 当 setter 用，所以 `val items get() = _items` 读回为空）。对于通过 `@JsonInclude`（`NON_NULL`、`NON_ABSENT`、`NON_EMPTY`、`NON_DEFAULT`）在部分取值时省略写出、或通过 `@JsonSetter(nulls = SKIP / AS_EMPTY)` 跳过或替换 `null` 的可变成员，如果快照往返会把可赋的值（如 `null` 或空值）替换为类的构造默认值或空值，生成同样会失败；构造默认值与省略值一致的无害形态（如 `NON_NULL` 搭配 `var banner: String? = null`，或 `NON_EMPTY` 搭配 `var tags: List<String> = emptyList()`）仍正常构建。失败信息会指出状态、成员和原因。让 Wow 的 JSON 写出并读回它（去掉忽略或排除它的标注，或改用带 `private set` 的 `var` 或构造参数），或者从它写出的成员推导：`val`、`by lazy` 的 `val`，或计算 getter。往返检验会在构建中运行领域代码：状态及其持有的值的构造器、`init` 块、属性初始化器、getter 与 setter，使用的是样本值（抽象或 sealed 类型取一个具体子类型的值，Wow 的 JSON 写出的每种标量类型各有样本），所以初始化器读取时钟、注册表或系统属性的状态会在构建期间这样运行。若构建期无法构造类实例执行往返检验（例如某个必需参数的类会校验取值，没有样本能通过），Jackson 看不见的成员仍会被拒绝，前提是 Jackson 为该类生成的任何属性都触及不到它的字段、getter 或 setter，且没有任何东西（不带自身字段的 setter 或构造参数、`@JsonAnySetter`）把它读回，因为无论构建能否检验，它的快照拿到的都是类在构造时给它的值；失败信息会指出成员的类型，并说明构建无法检验它。由同名 getter 写出、又没有任何东西读回的 transient 字段同样会被拒绝。在这种情况下，其他未显式声明忽略、`@JsonIgnoreType`、`@JsonIncludeProperties` 或 `READ_ONLY` 的成员不会被拒绝，以免误伤由构造器、异名 setter、继承访问器对或 `@JsonAnySetter` 回填的成员；构建改为对每个这样的类在日志中给出一条警告，指明该类、无法检验的原因（没有样本值的构造参数，或写出、读回所构造实例时的失败），并说明对它的快照检查只做到了不经往返所能判断的程度。这条警告只在 `generateWowManifestFragment` 实际运行时出现，Gradle 从构建缓存取得其输出时不会出现。

持有可变集合、映射或数组（`MutableSet`、`ArrayList`、`LongArray`）的 `val` 不是被赋值，而是被填充，所以构建会往样本实例的这个集合里加一个元素。如果 Wow 的 JSON 为该实例写出的内容没有任何变化（没有 getter 露出的私有 `val`，或标了 `@JsonIgnore` 的 `val`），从快照加载的状态就会不声不响地拿到空的集合，生成 Manifest 因此失败，并指明它。请把它改成公开的 `val`，或带 `private set` 的 `var`。不会被填充的集合（例如常量）请声明为只读类型（`Set<String>`，数组则改用 `List`）；由状态的其他内容推导出来的集合，或缓存，请用 `by lazy` 的 `val`。由公开 getter 露出内容的集合（`val items: List<Item> get() = lines`）可以构建：它的快照再写出来与原来不同，内核会改为重放聚合的日志。只露出一个数字的 getter（`val open get() = reserved.size - released.size`）保不住集合：两个集合各有一个元素时，JSON 与两个空集合的相同，快照照样加载。构建无法确定的情况也可以构建，尽管快照会丢掉其中的内容：Java 类的 final 字段，放在另一个可变对象里的集合（`AtomicReference`、`by lazy` 的委托、Wow 的 JSON 不写出的对象），类型由 Kotlin 从 Java 推断、因而不知其可变的集合（`Collections.synchronizedSet(…)`），以及构建无法构造实例的类里的集合，或构建既加不进也取不出元素的集合，两者都有警告指明。

## 启动时 Manifest 须与模型一致 {#the-start-holds-the-manifest-to-the-models}

节点把它组装出的 Manifest 与各模块构建的聚合模型逐一比较，有任何不同就不启动，并在同一个失败里列出每一处（`The Manifest and the aggregate models disagree`）：

- 一方有而另一方没有的聚合；
- 聚合的归属和 id 的来源（`@AggregateRoot(ownership, idSource)`）；
- 它的访问属性（`@Access`），逐个比较唯一名称（不区分大小写）、值的类型以及是否持有多个值；
- 它退役的事件（`@AggregateRoot(retiredEvents)`）；
- 它的命令，逐个比较名称与旧名称、如何创建聚合、是否挂载、是否为内部命令（`@InternalCommand`，以类上的标记为准；系统命令不得标为内部）、命令体的聚合 id 属性（`@AggregateId`，同时比较是否存在及其 JSON 属性名），以及它的生命周期命令；
- 它的事件，逐个比较名称、修订号与旧名称，两个方向都比。

各个边缘按 Manifest 所说的提供服务，内核按模型所说的执行：读取一侧按 Manifest 的归属限定属主的读取，并在它的访问属性上编译访问策略，公开端口提供 Manifest 未标为内部的命令；而准入按模型的归属、访问属性和类上的标记约束命令。一份在类写着 `OWNER` 的地方写成 `TENANT` 的 Manifest，会把同一租户下所有属主的聚合答给某个属主，而这些聚合它的命令不能修改。聚合是否保存快照只由 Manifest 决定，状态修订号在运行时只由模型决定，所以这两项不比较。

Wow Gradle 插件由同一模块的类生成的片段与这些类一致。不一致的片段不属于这些类：它是手写的、构建之后被改过的，或由这些类的另一次构建生成的，例如更早一次构建留下的过期输出，或针对它所指名的类所在模块的另一个版本构建的领域模块（命令是否为内部命令以节点加载的类上的标记为准，`@InternalCommand` 直接写出或经类型别名写出都算）：用模块的类重新生成它（`generateWowManifestFragment`），或让手写的片段写出类所说的内容。由这些类本身生成的片段若仍不一致，则是构建的缺陷，请报告。节点在这里只读取它自己的模块的片段，每个都来自其类所在的 jar，所以滚动升级期间并存的两个版本的节点各自与自己的类一致；对端的契约不参与比较。

## 由自定义序列化器写出的类型 {#a-type-written-by-a-custom-serializer}

插件通过询问 Jackson 怎样写出一个类来得知它的 schema。它看不到类自己的序列化器（`@JsonSerialize(using = …)`）或 `@JsonValue` 的内部，所以不去猜：`generateWowManifestFragment` 停下来，要求声明它的结构。对任何种类的类，包括接口、抽象类和枚举，只要 `@JsonSerialize` 给了它自己的序列化器或转换器（注解在它自己或某个超类型上），无论这个序列化器写出什么，构建也会停下来。

值类型也是这样的类：Jackson 把它写成某一个成员的值，即 `@JsonValue` 成员（它自己的、超类的、它实现的接口的 getter，或值类的 `@JsonValue` 函数），否则是 Kotlin 值类的属性，无论这个成员返回什么：字符串或列表，或者另一个类或映射，Jackson 都在该类的位置写出它，而该类自己的属性描述不了它。成员上或子类重写它时的 `@JsonValue(false)` 让该类重新成为 bean。构建在任何遇到值类型本身的地方都会停下，并指明它、它的成员和成员的类型：带 `@JsonValue` 成员的类，无论持有在哪里，属性也包括在内；`@JsonValue` 返回的不是标量的枚举（返回标量的枚举照旧描述）；以及值类作为列表、集合或数组的元素、映射的值、类型参数（`Page<Holder>`）、`Optional` 所指的值，或 any-getter 的值。请声明它的 schema，即成员所写内容的 schema，并标记它持有的每个 `@Sensitive` 值（`x-wow-sensitive`），因为别的东西不会标记它们；或者直接持有成员的类型：对 `value class Holder(val card: Card)` 的 `List<Holder>`，改为持有 `List<Card>`。值类作为属性持有时（可空属性或计算属性也一样），在 JVM 上就是它成员的类型，按该类型如实描述，但有两种形状例外，会让构建停下并指明该属性。一种是 Jackson 按类型不同于其属性的 `@JsonValue` 函数写出的值类。另一种是值为其无上界类型参数的泛型值类（`value class Box<T>(val value: T)`）：JVM 把它持有为 `Object`，构建只能把它描述为任意值，所以在类型参数可能持有应用的对象时（`Box<Card>`、`Box<List<Card>>`）停下，因为该对象可能持有一个任意值之下任何读取都不会脱敏的敏感值。只有平台类或标量（`Box<String>`、`Box<Box<String>>`、`Box<JsonNode>`）或星投影（`Box<*>`）时，它是任意值；有上界的类型参数（`Box<T : Card>`）按其上界持有和描述。请声明该属性的 schema 或该类的 schema（类的 schema 对该属性同样成立），或者直接持有它写出的内容。被展开（`@JsonUnwrapped`）的值类型同样会让构建停下：Jackson 在属性自己的名字下整个写出它。请去掉 `@JsonUnwrapped`，或者展开其成员写出的类。

```text
Jackson does not write com.example.ledger.Ledger as an object (a custom serializer or @JsonValue), so its schema cannot be introspected: declare it in wow { schemaOverrides.put("com.example.ledger.Ledger", "<JSON Schema>") }.
```

在领域模块的 `build.gradle.kts` 中，以 JSON Schema 声明序列化器写出的结构。每个类用它的二进制名指明，所以嵌套类写作 `Outer$Inner`。状态类型和事件的声明方式相同：

<!-- sample: fragment -->

```kotlin
wow {
    // 状态，由 LedgerSerializer 写成 {"owner": "…", "lines": [12, 30]}
    schemaOverrides.put(
        "com.example.ledger.Ledger",
        """{"type":"object","properties":{"owner":{"type":"string"},"lines":{"type":"array","items":{"type":"integer","format":"int64"}}},"required":["owner","lines"]}""",
    )
    // 事件，由 PostedSerializer 写成 {"amount": 250}
    schemaOverrides.put(
        "com.example.ledger.Posted",
        """{"type":"object","properties":{"amount":{"type":"integer","format":"int64"}},"required":["amount"]}""",
    )
}
```

由自己的序列化器写出的属性，也就是属性上带 `using`、`converter`、`contentUsing` 或 `contentConverter` 的 `@JsonSerialize`，或者 `@JsonRawValue`，同样会让构建停下来。最常见的情形是写成字符串的 `Long` id，否则 Manifest 和生成的客户端会把它说成数字：

```text
Jackson writes com.example.ledger.Order#id with a serializer of its own (@JsonSerialize using, converter, contentUsing or contentConverter, or @JsonRawValue), so its schema cannot be introspected: declare it in wow { schemaOverrides.put("com.example.ledger.Order#id", "<JSON Schema>") }.
```

<!-- sample: fragment -->

```kotlin
wow {
    // Order 的 id，由 @field:JsonSerialize(using = ToStringSerializer::class) 写成 "1024"
    schemaOverrides.put("com.example.ledger.Order#id", """{"type":"string"}""")
}
```

属性持有一个平台类，而 Wow 的 JSON 把它写成字符串或数字时，构建同样会停下，除非 Manifest 按写出的样子描述这个类。它描述的是状态、命令和事件常持有的值类：`Year` 为整数，`YearMonth`、`MonthDay`、`ZoneOffset`、`TimeZone`、`Locale`、`Currency` 和 `URL` 为字符串，`ByteArray` 为它的 Base64 文本，`kotlin.time.Duration` 与 `java.time.Duration` 一样为它的 ISO-8601 文本（`PT1H30M`），此外还有日期、时间、时长、数字和 UUID。[JSON 中的值](../reference/json-values)逐一列出它们，以及为它们写出的文本和读取方拒绝什么。`Month` 是枚举，与所有枚举一样按名字写出。Wow 的 JSON 按其所指写出的引用类型（Jackson 视为引用的任何类型），在它唯一的类型参数就是它所指的类型、且该类型本身不是引用时，按它所指的类型描述，并接受 `null`，空引用就写成 `null`：`Optional<X>`、`AtomicReference<X>`、继承 `AtomicReference<T>` 的 `Ref<T>`，在属性、列表或映射的值中都一样。基本类型的 Optional（`OptionalInt`、`OptionalLong`、`OptionalDouble`）按它的数字描述。其他引用都会让构建停下，并指明它和该属性，因为它所指的类型不是它的类型参数所说的：固定或包装了所指类型的类（`class CardRef : AtomicReference<Card>()`、`: AtomicReference<List<T>>`）、带有不是所指类型的自身类型参数的类、引用的引用，以及本身就是引用的类（作为事件或命令）。请把属性声明为 `Optional<X>` 或 `AtomicReference<X>`，或者持有 `X?`；模块为该类或该属性声明的 schema（`wow { schemaOverrides }`）则以声明为准。引用作为映射的键同样会让构建停下（请用它所指的值作键），被展开的引用（`@JsonUnwrapped`）也一样：请持有不可空的 `X` 并展开它，或者把这个值作为一个属性持有。其他这样的类都会被拒绝，无论直接持有，还是放在集合、引用或映射的值中：`Charset`、`Path`、`AtomicLong`，以及包装 `kotlin.time.Duration` 的值类，Kotlin 模块把它写成时长的内部数字。请声明这个属性的 schema，或者把值存为 `String`：

```text
Wow's JSON does not write java.nio.charset.Charset, which com.example.ledger.Ledger#encoding holds, as an object, and it is no scalar Wow describes, so its schema would not be what is written: declare it in wow { schemaOverrides.put("com.example.ledger.Ledger#encoding", "<JSON Schema>") }, or hold it as a String.
```

包装无符号数（`UInt`、`ULong`、`UShort` 或 `UByte`）的值类，无论为它声明了什么 schema，都会让构建停下：作为属性时，无论是否可空、只读还是只写；作为元素、映射的键或值、或类型参数时（包括超类型的类型参数：`List<Count>`、`Page<Count>`、`class Reserve : Paged<Count>`）也一样。Wow 的 JSON 把它写成其有符号的载体（`UInt.MAX_VALUE` 写作 `-1`），其他读取方都会读成这个数，其可空形式也读不回来。请直接持有无符号数本身，Wow 的 JSON 按无符号写出和读取它；或者使用包装 `Long` 或 `String` 的值类。

名字带连字符的 Kotlin 属性（`` val `card-id` ``）会让构建停下，无论状态、事件、命令还是服务路由的响应持有它所在的类（包括展开的成员），除非用 `@get:JsonProperty("card-id")` 按读取该属性的名字为它的 getter 命名。Kotlin 把它的 getter 编译为 `getCard-id`，而 jackson-module-kotlin 按截到第一个连字符为止的名字为 getter 命名，所以 Wow 的 JSON 会写出 `{"card": …}`，这个类却读不回来。请用 `@get:JsonProperty("card-id")` 为 getter 命名，或者给属性起一个不带连字符的名字并加上 `@JsonProperty("card-id")`；`@JvmField` 属性没有 getter，两者都不需要。合约生成的视图会自己为这样的字段的 getter 命名。

Jackson 的树不需要声明。Wow 的 JSON 把它写成它所承载的 JSON，所以 Manifest 把 `tools.jackson.databind` 的 `ObjectNode` 描述为对象（`{"type":"object"}`），把 `ArrayNode` 描述为数组，把其他任何 `JsonNode` 描述为任意值（`{}`），不以类名指明：这就是状态、命令或事件承载无类内容（例如没有 V10 类型的 9.x 结构）的自由形状。为它声明的 schema 优先，与任何类一样。Jackson 2 的树（`com.fasterxml.jackson.databind.JsonNode`）无论是否声明都会被拒绝：Wow 的 JSON 是 Jackson 3 的，它把这种树当作由 getter 组成的 bean 写出（`"nodeType"`、`"object"`……），而不是写出它承载的 JSON，所以请改用 Jackson 3 的树。

展开成员（`@JsonUnwrapped`）按其类型的属性描述，这些属性作为外层对象自己的属性，名字是 Jackson 写出的名字，各自带上该成员的 `prefix` 和 `suffix`。带前缀或后缀、且其类型自己还展开一个成员的展开成员，在状态、事件、命令或服务路由的响应中都会让构建停下，并指明该成员及其类型展开的成员：Jackson 写出内层成员的属性时不带外层的前缀或后缀，读入时却要求带上，所以这样的值无法读回，响应发出时也不是其 schema 描述的样子。服务路由的请求按 schema 给出的名字读入，所以这种形状的请求按读入的样子描述。请只在内层成员上写前缀或后缀，或者把内层的值作为一个属性持有。类型接受 `null` 的展开成员（`Home?`、Java 类的任何成员），在由 Jackson 自己的读取器读回的状态、事件或命令中无论处于哪一层、无论声明了什么 schema，都会让构建停下：它为 `null` 时 Jackson 不写出它的任何名字，读入时又把没有这些名字的对象当作有值，于是要么读不出来，要么读回一个所有属性都是 `null` 的值。请把该成员声明为不可空的类型，或者给持有它的类一个能分辨缺少名字与有值的读取器（`@JsonDeserialize(using = …)`）。构建相信这样的读取器：把该类又交回给 Jackson 读的（`readTreeAsValue`）照样会丢掉 `null`；转换器（converter）不算这样的读取器，因为它运行之前，Jackson 已经读完了它的来源类。去掉 `@JsonUnwrapped`、把这个值作为一个属性持有，会改变它在 JSON 中的位置，已存的内容读回来就是 `null`，且不报错：已存的事件需要新的 `@Revision` 和 `@Upgrade`，状态需要重建快照。计算属性没有谁读回它，可以接受 `null`；Jackson 并不展开的带标注成员（例如映射）也可以。Wow 的 JSON 在一处写出、却在另一处读入的带标注成员，在同样这些载荷中无论声明了什么 schema 都会让构建停下，因为它的值会丢失。这样的成员有：只标注在构造函数参数上的（`@param:JsonUnwrapped`），Jackson 只在读入时采用这个标注，或者在那里写了不同前缀的；标注在不是属性的参数上的，除非另有成员写出它读入的每个名字；其属性指定了序列化器的（Jackson 此时不会展开它），或者反序列化器没有展开形式的；类型从不被 Jackson 展开（文本、数字、列表、映射）、又交给构造函数的；状态或事件中只写的；`Optional`；以及命令中其属性指定了反序列化器或转换器的，因为转发命令的节点会把它写在自己的名字下（请改为在值的类上指定）。如果构造函数得不到这个值、之后才由字段设置，那么只要构建看到这个值能读回来，且该类没有保存由它计算出的内容，构建就会通过。停下时会指明该成员、它写出和读入的位置，以及各种出路。只有服务路由的响应持有这样的类时，构建照常进行，该成员的名字不列入 `required`。状态的展开属性是其契约 `<State>View` 的字段，也是其契约的查询常量，与快照中扁平保存的样子一致。

多态类型，即 Jackson 带着类型标识（`@JsonTypeInfo`，在类型上，或者按 Jackson 的查找方式，在它的任一超类型上）写出的类型，按它写出值时所用的各个类描述，每个类带着 Jackson 写出的类型标识：它的 `@JsonSubTypes` 列出的子类型；或者，对于没有列出子类型的密封类或密封接口（Kotlin 的或 Java 的），它各层的子类，`object` 也在其中，并带着该类型的类型实参（`Result<Money>` 是 `Ok<Money>` 或 `Failed`）。构建无法得知其各个类的类型会让构建停下：带类型标识（自己的或继承的）、却没有列出自己的子类型的开放类、抽象类或接口，Jackson 按每个值自己的类写出它们。只描述基类的 schema 会让脱敏读取丢掉子类型的每个属性，也无法脱敏其中的 `@Sensitive` 属性。有一个既非 final 也非密封的子类的密封类型、类型标识无法由 schema 指明的类型（`use` 不是 `NAME` 或 `CLASS`，或 `include = EXTERNAL_PROPERTY`，无论它是否列出子类型，因为 Jackson 按这个类型标识写出值，而不管其子类型声明了什么标识），以及自己声明类型标识却没有列出子类型、因而只按其声明类型描述的属性，同样会让构建停下。停下时会指明该类型被持有的位置和三种出路：用 `@JsonSubTypes` 列出它的子类型、把它改为密封类或密封接口，或者声明它的 schema。

没有类型标识的类型，更说不清写出的是什么。应用自己的接口、抽象类或密封类型，无论负载在哪里持有它的值（属性，包括可空的和计算的；列表、集合或数组的元素；map 的值；类型参数；引用所指之物；any-getter 的值），写出的都是所持有的值的类，按那个类自己的属性写出：属性比该类型声明的多的类，会在 schema 没有声明的名字下写出它们；值类型则在声明为对象的地方写出其成员的值，于是读取会把它们原样答出。因此除非声明了它的 schema，构建会停下并指明这个类型：声明它（`wow { schemaOverrides }`），即它所持有的每个类的 schema，每个 `@Sensitive` 值都加上标记；给它类型标识以及它持有的那些类，它就按上文描述；或者持有一个具体类。没有类型标识的密封类型也会停下，尽管它的子类是知道的：没有标识说明一个值是其中哪一个。Jackson 被告知了具体类的类型也一样（`@JsonSerialize(as = …)` 或 `@JsonDeserialize(as = …)`），生成器不读这些注解：声明它，或者持有那个类。“应用自己的”不包括生成器已经按写出的样子描述的平台类型（`CharSequence`、`Number`、`Any`、集合、map、引用）、Jackson 的树，以及 Wow 查询协议的类型（`me.ahoo.wow.api.query`），事件或状态不持有它们，命令照旧持有；Jackson 按 `@JsonValue` 成员写出的接口，像值类型一样停下（[见上文](#a-type-written-by-a-custom-serializer)）。作为自身持有的开放类按它自己的属性描述，与以前一样：子类的值也会写出子类添加的部分，读取会略去它们。

```text
Polymorphic types no schema can describe: com.example.ledger.Ledger.payments[] (com.example.ledger.Payment): it declares a type id (@JsonTypeInfo) and lists no subtypes of its own, so Jackson writes the class of each value, which this build cannot know. Declare the classes a value is written as with @JsonSubTypes, make the type a sealed class or interface, or declare its schema in wow { schemaOverrides.put("<the class's binary name>", "<JSON Schema>") }.
```

`@JsonView`、`@JsonFilter`、`@JsonIdentityInfo`、`@JsonIdentityReference`、`@JsonManagedReference` 和 `@JsonBackReference` 会让构建停下，并指明路径：建模这个值时不用它们，或者声明它的 schema。状态、事件或命令的类若读不回自己写出的内容，无论声明了什么 schema 都会让构建停下：由委托创建器读取的对象、写成对象的枚举、没有 `@JsonAnySetter` 的 `@JsonAnyGetter`、没有键反序列化器的 map 键。

`@JsonFormat` 的形状若把值写成与其 schema 描述不同的 JSON 类型（把 `Instant` 或 `Date` 写成数字、把 `BigDecimal` 或 `Long` 写成字符串、把枚举写成序号、把类写成数组），或其模式把值写成与 Wow 的 JSON 不同的文本（把 `LocalDate` 写成 `2026/01/02`、把 `LocalDateTime` 写成 `2026-01-02 03:04:05`），同样会让构建停下，并指明该属性：生成器按值的类描述它，而视图、客户端和查询都读取这份 schema。所依据的格式是 Jackson 实际采用的：属性上的格式覆盖其类上的格式，接口上的也算在内。构建会用这个格式写出该类的一个值并加以比较，所以 Jackson 不对该类采用的形状或模式（`String` 上的布尔形状、`Double` 上的模式）可以通过，写出的文本与 Wow 的 JSON 相同的模式（`OffsetDateTime` 上的 `yyyy-MM-dd'T'HH:mm:ssXXX`）也可以通过。请去掉这个 `@JsonFormat`，或者按写出的样子声明该属性的 schema。

类型标识的每种 include 方式都按 Jackson 写出的样子描述：`PROPERTY` 和 `EXISTING_PROPERTY` 是每个子类型的一个属性，`WRAPPER_OBJECT` 是只有一个属性、以类型标识为名的对象，`WRAPPER_ARRAY` 是由类型标识和值组成的数组（`prefixItems`），其中的 `@Sensitive` 值与其他值一样被脱敏。Wow 按查询路径脱敏敏感值，查询路径用字母或 `_` 开头、后跟字母、数字、`_` 和 `-` 的名字指明属性。所以状态、事件或命令在其他名字下持有 `@Sensitive` 值时，构建会停下，并指明所在的载荷和路径：例如嵌套类的 `WRAPPER_OBJECT` 类型标识，Jackson 写出的名字带 `$`（`Shape$Pin`），或者 `use = CLASS` 的类型标识，带点号，或者由其他字符组成的 `@JsonProperty` 名字。请给属性取这样的名字、给每个子类型取这样的类型标识（`@JsonTypeName`），或者把类型标识写成属性（`include = PROPERTY`）。不含敏感值时，这样的属性不在查询可指明的范围内，按存储的样子返回。

键用二进制名指明一个类；或者指明一个属性：声明 Jackson 写出它所用的访问器的那个类，加上 `#`，再加上这个类声明的属性名，与它的 JSON 名无关。构建停下时会打印出确切的那一行。在这里声明的类或属性也是查询叶子：状态的查询常量止于它（[生成的代码](./generated-code#query-fields)）。所以继承来的属性只由声明它的类指明一次，被某个类覆盖的属性由那个类指明，由接口上带注解的 getter 声明的属性则由实现它的每个类指明。只要键存在，它声明的 schema 就代表整个类，或者代表线上写出的整个属性，包括属性的列表元素和映射的值。生成器给声明的属性加上的，只有它给任何属性都会加上的东西：可以为 null 的属性在类型中加上 `null`，以及它的查询注解的关键字。属性的键优先于它的类型的键；在模块中没有指明任何东西的键会被忽略，所以约定插件可以共用一个 `wow { }` 块。键的序列化器（`keyUsing`）不需要声明：JSON 对象的键都是字符串，schema 不约束它们。只有 Wow 描述的标量、枚举、写成标量的值类型（基于 `String` 的值类、`@JsonValue` 字符串），或者说明了自己如何写成键的类（有 `@JsonKey` 成员，或者其类有键序列化器），map 的键才写成文本；其他任何键，数据类、接口、`Any`、基于类的值类型，Jackson 都按它的 `toString` 写出（`Card(holder=h, number=N-1)`），没有 schema 描述它，也没有掩码到得了它。因此以这样的类作键的 map 会让构建停下，指明属性和键，无论它在属性的容器中有多深，any-getter 的 map 也一样，声明了 schema 也不例外。属性或 any-getter 上的键序列化器（`@JsonSerialize(keyUsing = …)`，标在字段、getter 或构造参数上）是作者对其键如何写出的说明，不会停下。无论由什么写出，敏感值类型的键，或者 `@JsonKey` 成员带 `@Sensitive` 或属于敏感值类型的键，都会被拒绝：键是一个名字，任何掩码都到不了它。

凡是读取 Manifest 的地方，声明的 schema 都代表这个类：
- 快照查询和事件查询可以按它的字段过滤、排序和投影，例如 `state.owner`；
- OpenAPI 和生成的客户端按它描述这个类；
- [兼容检查](#the-compatibility-check)按任何状态或事件 schema 的规则，把它与基线比较。

检查比较的是声明的结构，而不是序列化器写出的内容。两者要靠手工保持一致，没有任何东西拿一个去检查另一个。如果序列化器开始写出另一个字段，而它的声明没有改变，线上的格式就变了，检查却看不到。请在同一次提交中修改两者。

## 对端得到它们那一部分 {#peers-get-their-part}

发送另一个上下文的命令、或读取它发布的事件流的服务，需要那个上下文的命令、事件、状态和错误。插件从对方上下文的片段中挑出它们，即 `META-INF/wow/contract.json`，由它的 api 模块作为特性 `contract` 发布。依赖这个 api 模块的服务在类路径上找到这份契约，用它来指明它发送的命令、检查跨进对方上下文的等待计划，并解码对方发布的事件。不需要任何配置：依赖 api 就够了。

无法引入 api jar 的工具，例如控制台或网关，改为从对端的 `GET /wow/manifest` 读取它的 Manifest（[调用其他服务](./calling-services#call-a-command-by-name)）：以服务身份从内部端口读取，或者从在公开端口提供它的对端（`wow.http.manifest.enabled: true`）的公开端口读取。

## 兼容检查 {#the-compatibility-check}

每个服务把合并后的 Manifest 作为基线 `manifest/baseline.json` 提交。基线记录服务的兼容线（即其版本的主版本号 `"line": 10`）以及生成它的 schema 生成器修订号（`"generatorRevision": 2`），而不是随每次发布变化的服务版本。`checkWowManifest`（`check` 的一部分）先检查生成器修订号：若升级 Wow 改变了 schema 的生成方式，`checkWowManifest` 会直接报告生成器修订号不匹配并指明运行 `updateWowManifestBaseline`，而不是误报一串破坏性变更；`updateWowManifestBaseline` 用新的修订号重新记录基线时，按名称比较（上下文、聚合、事件及其修订号和别名、命令、定时命令、订阅以及 Manifest 的其余部分），不比较旧生成器写出的 `$defs` schema：同一修订号下会拒绝的变更，同样需要相应的标志（审阅 diff 以确认只有生成器带来的变更）。会提高生成器修订号的 Wow 升级应单独记录，先于任何模型改动，以免模型变更藏在生成器带来的 diff 背后。对修订号 1 的基线，schema 也照样比较，因为修订号 2 只多写了 Jackson 怎样读取每个类（见下文）；修订号 1 没有写明的，即属性还能从曾用名读取（`@JsonAlias`），视为本来如此，任务对这样认定的每个存储名称告警一次：如果别名是这次构建新加的，应改为提高事件的修订号。修订号 1 也分不出类是接收任何字段（`@JsonAnySetter`），还是只多写出一些字段（`@JsonAppend`），所以这次构建把前者改成后者时，也要提高事件的修订号：这时没有任何提示。在同一生成器修订号下，`checkWowManifest` 把每次构建合并出的 Manifest 与基线比较，并为每处差异归类：

| 类别 | 例子 | 在 `check` 中 |
| --- | --- | --- |
| 增量的 | 新的命令、事件或聚合；新的可选字段，命令的则要可空且除 `null` 外无默认值；新的计算属性；放宽命令的约束 | 基线记录它之前失败 |
| 破坏性的 | 删除命令、订阅、聚合或上下文；新的必填字段；命令新增的、默认值不是 `null` 的字段；删除字段或改变字段类型；收紧命令的约束，例如提高最小值或新增 `pattern`；删除状态的字段、改变其类型或使其必填；删除事件的字段，无论修订号如何，或在新的修订号下改变其类型或使其必填；命令的聚合 ID 改由命令体的另一个字段给出，或不再由命令体给出（`idProperty`）；已决策命令的首个 `@Alias` 被改动（调序、插到前面、删掉，或加在未改名的命令上）；状态字段改名，无论有没有 `@QueryAlias`；事件改名，无论有没有 `@Alias`；不提高修订号就给发布的事件流中的事件增加 `@Sensitive` 值（[事件演进](./event-evolution#changes-that-need-nothing)）；类型化消费者能读到的发布事件的最早修订号被提高：提高了修订号，而从前一修订号起的 `@Upgrade` 不在事件类上，或在同一修订号下把这样的 `@Upgrade` 从类上拿走（[事件演进](./event-evolution#an-upgrade-that-travels)）；删除或改变作业命令 | 在兼容线内让构建失败，并列出每处改变及其路径 |
| 不可读的 | 删除事件而没有把它的名称列入 `@AggregateRoot(retiredEvents)`；删除事件的 `@Alias`，或某个名称不再停用；降低事件的修订号；在同一修订号下改变事件字段的类型、收窄它、使其必填、新增必填字段、删除枚举值、把 `List` 改为 `Set`（`uniqueItems`），或把字符串读作另一个类（例如 `LocalTime` 改为 `OffsetTime`、`Duration` 改为 `Period`、`URI` 改为 `URL`、`OffsetDateTime` 改为 `LocalDateTime`，即使两者共用同一个 `format`），映射的键也一样（删除枚举常量，或把 `String` 键改为 `Long`）；事件的类在同一修订号下不再读取某个存储的名称，既没有放弃它，也不是整体改名（[演进事件](./event-evolution#a-field-given-up-or-renamed)），以及在同一修订号下给 Jackson 不是照常读取的类新增字段（[演进事件](./event-evolution#what-an-older-node-does-with-a-new-field)）；删除或重命名聚合或上下文 | 在每条兼容线、每个版本上都让构建失败，并列出每处改变、其路径以及让历史保持可读的做法 |

关于约束的这两行说的是命令，它由客户端发送：更紧的约束会拒绝它们以前发送过的值。状态或事件的 schema 是读者读取的：状态由状态读取（`GET …/{id}/state`）的客户端读取，事件由状态追溯（`GET …/{id}/state/trace`，它返回每次提交的事件）和事件查询的客户端读取，这些每个聚合都有；两者还都由快照查询的客户端和发布的事件流的订阅者读取。所以对状态或事件，这两行反过来：在那里收紧约束是增量的，放宽约束是破坏性的；服务自己存储的记录从不按约束检查。删除字段、改变其类型或使其必填，无论修订号如何，都会破坏这些读者：新的修订号和它的 `@Upgrade` 只让服务自己的历史仍可读，而不是读者的；新的状态修订号重建的是存储的快照，而不是状态读取的客户端所依据的类型。要在兼容线内改变一个事件，就在旧事件旁边新增一个事件，待它的读者都迁移之后再停用旧事件；否则就等下一个主版本。在同一修订号下做出、使事件的类不再能读取已存储记录的改变（改变字段类型、收窄它或使其必填、把 `List` 改为 `Set`，或把字符串读作无法完整读取旧文本的类）也不归下一个主版本：它是[不可读的](#the-compatibility-check)，无论版本如何都需要新的修订号。`OffsetDateTime`（或 `ZonedDateTime`）改读为 `Instant` 会保留时刻、丢弃偏移量，是有意放行的。

节点转发、发往命令主题、转交对端或从命令摄入重新路由的命令体，会被决策它的节点再读取一次；该节点拒绝其类缺少的属性，并且在滚动升级期间可能运行上一个版本。所以给命令、或给命令体所达的值类型新增属性，要遵守滚动升级的规则：

- **可空、除 `null` 外无默认值（`val priority: Int? = null`）。** 在两个版本并存期间会被上一版本的节点接受：未设置时它以 `null` 传递，转发和命令主题把它读作不存在。唯一到达不了的地方是上一版本的类带有 `@JsonUnwrapped` 属性且通过构造函数读取的对象：Jackson 在那里连未知的 `null` 也会拒绝（[JSON 值](../reference/json-values)）。因此检查会把在展开成员旁边新增的任何非计算可选属性都报告为破坏性的（等待下一个主版本、在较早版本中去掉 `@JsonUnwrapped`，或者在该类不是通过构造函数读取时用 `-Pwow.manifest.allowBreaking` 记录破坏）。同样地，展开成员的属性在线上就是这个对象自己的属性，因此删除展开成员对命令和路由请求来说与删除这些属性一样是破坏性的。
- **非 `null` 默认值（`val priority: Int = 0`）或必填属性。** 在较新的节点接受了命令且命令持有该值时，会被上一版本的节点拒绝（`wow.command.malformed`，`unknown-property`），直到滚动升级结束；补救办法是上面的可空形式，或者分两个版本：先在一个版本中可空，在下一个版本中再给默认值。检查把这样的属性报告为破坏性的，指出它的路径并给出这一补救办法；给命令新增的必填属性也会提到滚动升级。
- **在命令持有的库中 Java 类型里。** 库的新版本新增的、默认值只是 `null` 的引用，无论带什么标记，都与可空形式一样被接受；由初始化器或创建者的默认值给了值的引用，与 `Int? = 0` 一样会被拒绝；创建者接收且标了 `required = true` 的引用，按必填属性被拒绝。它新增的基本类型则会被拒绝：record 或 `@JsonCreator` 接收它时，它是必填属性；由 setter 接收时，它带有不是 `null` 的默认值，即它的零值。请改用服务自己的 Kotlin 类持有这个值，属性按上面几条的说法新增。

因此在兼容线内，既非必填也非可空的属性不能直接加到命令体上：它以可空、除 `null` 外无默认值的形式新增，并在服务的下一个主版本之前保持可空，需要默认值时由之后的版本给出（`Int? = 0`）。`-Pwow.manifest.allowBreaking` 让更新在任何版本上都能在兼容线内记录破坏，它是唯一的绕行办法。可空但默认值不是 `null` 的属性（`Int? = 0`）同样会被上一版本的节点拒绝，检查却不提它：它的 schema 与 `Int? = null` 的相同，而那正是补救办法本身。事件、状态或路由请求的属性照旧比较。

状态字段改名会破坏它的读者，即使 `@QueryAlias` 保留了旧路径。别名是给查询用的：过滤、排序或投影可以继续写旧路径。存储的快照、快照查询的应答和发布的事件流带的是新名字，所以检查把改名与删除字段同样报告，并写明它改成了哪个字段。

事件改名会破坏它的读者，即使 `@Alias` 保留了旧名字。别名是服务自己的：保存着旧名字的日志仍可读。发布的事件流和事件查询以新名字携带这个事件，按较早契约读取的一方不认识这个名字：订阅者从此收不到这个事件，客户端则以它不认识的名字读到它，连同它的历史。状态追溯也以新名字返回改名之后提交的事件。所以对其事件有读者的聚合，检查把改名报告为破坏性的，而每个聚合都经由状态追溯和事件查询有这样的读者；报告还说明该怎么做：每个消费方先换上新契约（[事件演进](./event-evolution#rename-a-command-or-an-event)）。命令用 `@Alias` 改名会保住它的发送方，因为服务把旧名字读作这条命令；只要第一个别名不变（连续改名时把较新的旧名追加在末尾），这次改名就是增量的。改动第一个别名（调换顺序、插到前面、删掉它，或给未改名的命令新增首个别名）会破坏派生请求 ID 的稳定性，即使记录基线也会告警；在新增领域命令的同时删除一条领域命令，破坏报告会指出候选命令和 `@Alias`。命令的路由随名字变化，检查把每条旧路由报告为删除。

另一个上下文的类型化处理函数读发布流中较早修订号的记录，靠的是事件类自带的 `@Upgrade` 函数：写在它的伴生对象里，随 api 模块一起到达消费方（[事件演进](./event-evolution#an-upgrade-that-travels)）。对类来自依赖（即 api 模块）的每个事件，编译器在模块的片段旁列出它这样能读到的最早修订号，即这些升级函数中止于事件当前修订号的那一段的起点，没有升级函数时就是当前修订号（`META-INF/wow/event-upgrades/<module>.json`）。低于当前修订号时基线记录它（`eventUpgrades`，有条目时才写），对发布事件流的聚合，检查不让它升高。事件类由服务自己编译的（如单模块服务），不受此约束：其他上下文的消费方拿不到它的类。一次发布提高了事件的修订号，而从前一修订号起的 `@Upgrade` 留在领域模块，或在同一修订号下把这样的 `@Upgrade` 从类上拿走，都是破坏性的：换上新 api 的消费方会把它不再能读的那些修订号的已发布记录永久停放。失败信息指明事件、它的类不再能升级的那些修订号，以及应把升级函数写进哪个类的伴生对象。与基线相同的事件通过，无论它的类上有没有升级函数；不发布事件流的聚合的事件也都通过。发布流中事件的修订号提高时，报告写明每种消费方能读到什么：`revision raised from 1 to 2. A typed consumer on the JVM with this api reads its records from revision 1 on. A consumer generated from the Manifest reads revision 2 alone`。由 Manifest 生成的消费方（TypeScript 客户端、生成的 JVM 客户端）在 10.0 不读较早的修订号；检查无从知道一个事件流有没有这样的消费方，所以只写明这一点，不为它拒绝什么。

运行调度作业的上下文有它自己的命令：`wow.schedule.EnableJob`、`RescheduleJob` 和 `DisableJob`。检查像比较聚合的命令一样比较它们：删除或改变是破坏性的，新增是增量的。[服务路由](./service-routes)的路径变量按它在路径中的位置对应。同一位置上的变量改名是破坏性的，因为按名字填路径的客户端（`@ahoo-wang/wow-client` 的 `ServiceRoutes.call`）与 OpenAPI 文档的路径参数都用它的名字；两个变量互换位置同样是破坏性的，因为按位置填路径的客户端会表达另一回事。其他参数都按名字对应。参数的 schema 与路由的请求体一样按输入比较：数字放宽、枚举新增取值仍接受客户端发过的值，是增量的；收窄则是破坏性的。

订阅所引用的命令（`derives`、`calls`，以及 `@OnRejected` 或 `@OnCommitted` 处理函数所接收回执的命令）按线上的名字比较，而不是按类比较。服务的 Manifest 用完整类型名（`eshop-inventory.stock.ReserveStock`）指称每条命令，这个名字由类路径上对端的契约按 Saga 所用的类给出；系统命令则用它的系统名（`wow.lifecycle.TransferOwner`）。对端命令的 schema 留在对端自己的 Manifest 里。所以对端把命令的类移到另一个包，这里没有任何改变；命令在线上改名，则是删除一个（破坏性的）并新增一个。服务自己的命令改名并用 `@Alias` 保留旧名时，它在每个列表里仍是同一条命令。对端的命令以同样方式改名时，它也仍是同一条命令：检查读取合并 Manifest 所用类路径上的对端契约，只为两件事：对端命令保留的别名，以及基线里仍按类列出的命令现在的名字；别的都不比较，因为对端契约自身的改变由它自己的检查来说。这时基线只需记录新名字，`updateWowManifestBaseline` 在兼容线内就能做到。契约不在类路径上的上下文，检查分不清改名与删除：它报告名字被删除，并说明可能的情况。

检查从不比较命令的 `mounted` 与 `transformsTo`，订阅的 `job`、`start`、`retry` 与 `schedules`，以及错误码的重试建议（`retry` 与 `retryAfter`），所以对其中任何一个的改动，既不报告为增量的，也不报告为破坏性的。

计算属性，即背后没有字段的 getter，在 schema 中是 `readOnly`，并且除非其类型可空，都列为必填，因为 Wow 的 JSON 在状态、事件和响应中总会写出它。没有谁把它读回：命令体可以省略它，也可以带一个服务会忽略的值；存储的快照或事件没有它也能读回。节点从对象写出的命令体（[JSON 值](../reference/json-values)列出了这些地方）不写它，所以没有该属性的版本的节点也能读取这个命令体。所以检查不向任何读者要求它，只向服务写出的内容要求：新增计算属性是增量的，无论它在命令上、在命令持有的值类型上，还是在状态上。在它之前写入的快照不含它，所以按它查询会漏掉这些快照，直到它们被重写：聚合的下一次提交、一次不得不重放日志的加载，或重建快照。给状态增加的其他从不为空的字段也是这样，各自的那一行都会写明要让快照重写应写的状态修订号（[事件演进](./event-evolution#change-the-state-s-structure)）。这样的字段由带默认值的构造参数声明时是增量的。类体中的属性（`var urgent: Boolean = false`）和没有默认值的构造参数在 schema 中是必填的，所以它们是新的必填字段，无论状态修订号如何都是破坏性的，那一行也会写明这一点。把计算属性改为必填字段是破坏性的，因为旧的客户端和旧的记录从不需要含有它；删除一个计算属性就是删除字段：把读到的值交回的客户端会被拒绝（`unknown-property`）。

只写属性在 schema 中是 `writeOnly`：客户端发送它，任何读取都不会返回它，任何发布的事件流也不会携带它，无论是否标为 `@Sensitive`，也无论存储的载荷里有什么。schema 标记的是 Wow 的 JSON 从请求体读取、却一点也不写出的属性，以 Jackson 自己对这个类的读取为准：Jackson 采纳的每一处 `@JsonProperty(access = WRITE_ONLY)`（标在字段、getter、setter 或这个类自己的构造参数上，标在属性所覆盖的接口或父类的 getter 上，在打包它的注解里，声明在改名之后），以及 Jackson 读取却没有任何途径写出的属性（被忽略的 getter 旁边带名字的 setter、Kotlin 的 `private val` 构造属性、没有 getter 的 Java setter）。命令的类可以持有这种属性，因为节点写出的命令体携带它；状态或事件的类不可以（见上文），所以它们的 schema 只在声明的 schema（`wow { schemaOverrides }`）把类会写出的属性标为只写时才有 `writeOnly`。

**构建期对只写注解的检查。** 在 Jackson 自己对这个类的描述仍持有标记的地方，Wow 的 JSON 不采纳的只写标记会让构建停下，并指明属性和标记所在的位置，状态、事件、命令以及它们持有的每个类（包括 any-getter 的值）都一样：在 Wow 的 JSON 会写出的属性上，Jackson 为它持有的某个成员是 `WRITE_ONLY`（`READ_WRITE` 或 `READ_ONLY` getter 下的 `WRITE_ONLY` 字段、`READ_WRITE` 或 `READ_ONLY` getter 下的 `WRITE_ONLY` setter、`READ_WRITE` 字段旁的 `WRITE_ONLY` 参数），或者某个父类型自己的描述凭这样的标记把该属性当作只写（父类的构造参数，那个构造函数不是这个类的创建器；或者这个类重新声明的父类字段）。每一次读取都会答出这样的值。如果它是秘密，就在 Jackson 采纳的地方只留一个只写标记，即 getter 或这个类自己的构造参数上，并且属性上没有别的访问标记与之相反；如果不是，就去掉标记。

构建不会用其他方式读取注解：Jackson 在描述这个类之前已经丢掉的标记看不到，这个类照常构建，值被写出且不加标记。例如：声明在改名之前的只写打包注解（Jackson 的收集器用最后声明的 `@JsonProperty` 取代它）；类用自己的 `@JsonProperty`（`READ_WRITE` 或不带访问）覆盖的接口或父类 getter；父类 `READ_WRITE` getter 下、被重新声明的 `WRITE_ONLY` 字段；父类 `READ_WRITE` getter 或字段旁的 `WRITE_ONLY` 构造参数；`READ_ONLY` 创建器参数旁的 `WRITE_ONLY` setter；次构造函数是 `@JsonCreator` 创建器时主构造函数的参数；以及计算属性的 `WRITE_ONLY` setter 或参数。属性的类型是值类（value class）时，这个标记要不带使用点目标写，或者写成 `@field:` 或 `@get:`：Kotlin 会把这样的构造函数编译成两份，并把 `@param:` 标记放在 Jackson 不读取的那一份上，于是值仍会被写出。生成 Manifest 时，若只在那里发现 Jackson 注解，会拒绝并指出类和参数。

**读取时的移除与联合类型。** 节点按名字移除只写属性，无论存储的载荷在哪里持有它：包括声明的 schema 把类会写出的属性标为只写时的值，以及 schema 标记它之前存下的值。属性的 schema 标记了它，或其 `$ref` 所指的 schema、其 `allOf` 的某个成员、其每个分支都标记了它时，该属性是只写的。何处能确定移除它，由一条规则决定：从载荷的根到该属性的路上没有联合类型时才能确定。联合类型是两个及以上非空的分支，例如 sealed 类型的各子类型（无论类型标识怎样写出）；两个及以上位置的元组（其 `prefixItems` 与其后的内容合在一起计：`items`，或在 `items` 为 `true` 或缺省时的任意值）；或按 `type`（对象或数组、对象或字符串）或在没有 `type` 时按其关键字可取多种类别的值。可空引用不是联合类型。

在联合类型之下，存储的值说不出自己是哪个分支，所以没有节点能判断该名字在其中是否只写。状态或事件的 schema 在联合类型之下有只写属性时会被拒绝：构建拒绝它，并指明载荷、路径和名字；每个节点启动时按节点自己对 schema 的读法拒绝它：它编译 fragment 本身就能决定的每个自有状态和事件体的掩码，拒绝该 fragment，并指明 fragment、载荷和位置，无论节点是否提供读取或发布事件流，所以它的任何值都不会被应答。请把只写值放在多态值之外，或把它提升为载荷的属性。状态或事件的类通过 Jackson 留给属性的构造参数、setter 或字段读取 Wow 的 JSON 不写出的值时，会先被构建拒绝（见上文），只写属性也在其中；声明的 schema 仍可以给二者这种形状。

命令的 schema 不会因联合类型被拒绝：一个 sealed 的支付方式里卡片持有只写的 `cvv`，是平常的命令。持有这种命令的定时，在读取、事件查询和传输 Sink 中把它的 `command` 答为 `null`，与节点没有其 schema 的命令一样；节点无法编译其 schema 的任何命令，其定时也一样；定时仍把命令保存在日志中并按时触发，而它持有的只写值只会是 `null`（见下文）。构建的其他拒绝对命令同样适用，每一条都说明要改什么：构建还会拒绝不在任何属性上的只写标记（载荷本身、列表的元素、映射的值、元组的某个位置、各分支并非都标记了它的属性的某一个分支）、位于任何读取都不遍历的键之下或位于查询路径无法命名的名字之下的只写属性，以及持有只写属性的递归类型。只写属性所在的对象若还持有其他名字（带 any-getter 的类），则按名字移除该属性，其他名字保留。节点启动时也会拒绝在状态或事件中仍然带有这种形状的 fragment，定时则把这样的命令答为 `null`。

**查询、访问属性与 ClickHouse。** 只写的名字也不是查询字段：在 `events` 模型中，聚合的任何一个事件标为只写的名字，对它的每个事件都不是字段（[查询](./queries#where-masking-stops)）。它也不是契约生成的状态视图的字段，不是视图所复制的类的字段，也不是契约的查询字段（`STATE__…`）：要求它的视图读不了任何状态（[发布的事件流](./published-streams)）。只写的成员也不是访问属性：访问属性由每一次读取答出，由事件流作为 `access.<name>` 携带，所以编译器拒绝标为只写的成员上的 `@Access`，生成 Manifest 时也按 Jackson 对状态类的读法，拒绝 Wow 的 JSON 读取其值、却不以它的任何一个名字写出的成员上的 `@Access`（[声明访问属性](./ownership#declare-access-attributes)）。ClickHouse Sink 按提交时的样子写入记录，所以 `wow_catalog` 在只写属性的路径上把它标为 `confidential`，与标记定时命令的方式一样：数据集会遮蔽它的扁平列，拒绝非字符串类型的这种列，并且不读取持有它的文档。

**兼容性与定时命令。** 兼容性检查会读取这个标记。在状态或事件的属性上加上它（只有声明的 schema 会这样做，见上文），会破坏它们的读者，因为读者不再得到该属性，就像删除字段一样：为了隐藏而把属性改为只写，会按删除字段记录。在生成器为构造参数写出这个标记之前记录的基线读起来也一样：请重新记录基线。对于发布的事件流中的事件，在修订号不变时加上只写标记或只写属性，不论谁读，也因此是破坏性的：滚动升级期间，旧代码的节点会按新事件持有的样子发布其 schema 声明为可读的属性的值（它没有声明的属性则会略去）。去掉标记，读者重新得到该属性，按增量记录；但对于发布的事件流中的事件，如果修订号不变则是破坏性的：旧代码的节点在发布新事件时会移除该属性。两种情况都请提升事件的 `@Revision`。在两边都只写的属性之下，读者不比较任何内容。

客户端发送的命令请求体不受任何一种改变影响。执行命令需要它的地方，它就随命令传到哪里，节点之间的转发和命令主题（在其保留期内）都在其中（[JSON 值](../reference/json-values)列出了这些地方）。定时不携带它：定时存入事件日志的命令包含命令的类读取的内容，每个值都按 Wow 的 JSON 写出，而 Wow 的 JSON 不写只写值。因此决策函数或处理器定时一条含有非空只写值的命令时会失败，这是误用，错误信息指明命令的类型和该值的路径，否则命令触发时就会缺少这个值。应改为定时一条通过引用指明秘密的命令；如果这个值必须随命令传递，就去掉它的只写标记：它随后会被存储，并在读取处由 `@Sensitive` 脱敏。值为 null 的只写属性按 `null` 存储，命令触发时它是 `null`，而不是该属性的默认值，除非类的 `@JsonInclude` 省略 null。类不以任何属性持有的值，例如没有对应属性的构造函数参数，不在命令的任何一种写出中：类不需要它也能读取命令时，定时省略它；否则定时拒绝该命令。另一个节点发来的、带有这样命令的 `wow.schedule.SetSchedule`，在设置定时时就被其目标拒绝（[定时](./scheduling)）。

节点按 Manifest 读者的读法用 schema 检查存储的载荷：写明类或列出属性、且不允许其他属性的对象 schema 是封闭的，声明不允许任何属性的（`additionalProperties: false`）也是；带 `additionalProperties` 的（映射的）或既没有类也没有属性的（自由对象的）是开放的（[Manifest 格式](../reference/manifest)），载荷之下的每个值都必须是其 schema 允许的 JSON 种类，无论其属性叫什么：名字不是查询路径的属性（`名字`、`a.b`）与其他属性一样被遍历。兼容性检查按同一条规则读取对象 schema 中缺省的 `additionalProperties`：一个不再开放的类（去掉 `@JsonAnyGetter` 或 `@JsonAppend`）会破坏命令、路由请求、事件和状态；一个原本封闭的类变为开放，则会破坏响应、状态和事件的读者。schema 没有描述的内容（封闭对象没有声明的名字，或种类不符的值）会被每次读取略去，节点发布或缓存的每条记录也会略去它（[脱敏止步之处](./queries#where-masking-stops)）。所以 Wow 的 JSON 写法与生成的 schema 不符时，无论值里是什么，它的读者都拿不到它，而不是按存储的样子把它发布出去。构建对它知道的每种这样的形状都会停止，见上文；它不知道的形状会表现为节点的一行 WARN 日志，写明载荷的 schema 和路径。

数值的宽度是其类型的一部分。命令的字段从 `Long` 收窄为 `Int`（`format` 从 `int64` 变为 `int32`，或从 `Double` 变为 `Float`）会拒绝客户端以前发送过的数，是破坏性的；从 `Int` 放宽为 `Long` 是增量的。对状态或事件又反过来：放宽是破坏性的，因为生成为 `Int` 的读者容纳不了 `Long`；而服务自己存储的记录仍须能读回，所以收窄它们同样是破坏性的。

`Double`（没有 `format` 的 `number`）与 `BigDecimal`（`decimal`）互不容纳对方的值：Wow 的 JSON 把 `Double` 或 `Float` 的非数和无穷写成字符串，`BigDecimal` 读不了；`Double` 又会舍入小数的位数。所以两者之间的改变，或从 `Float` 改为 `BigDecimal`，对每一方都是破坏性的；`Long` 或 `BigInteger` 改为 `Double` 同样如此，超过 2^53 就会被舍入。`Short`、`Byte` 和 `Year` 与 `Int` 一样写成 `int32`，能容纳的数却更少：检查按 schema 指明的类（`x-wow-class`）区分它们，所以 `Int` 改为 `Short` 与 `Long` 改为 `Int` 一样是收窄。Kotlin 的无符号数是自成一体的范围，写成能容纳它的最窄的有符号格式，并带上它的类和边界：`UByte` 与 `UShort` 写成 `int32`，`UInt` 写成 `int64`，`ULong` 写成 `bigint`，各自带 `minimum` 0 与它的 `maximum`。所以命令中 `Int` 改为 `UInt` 是破坏性的，此后会拒绝 `-1`；状态或事件中 `UInt` 改为 `Long` 也是破坏性的，因为它的读者容纳不了负数。

Wow 的 JSON 精确读取 `Number`，它是 `decimal`。没有 `format` 的 `integer` 是任意整数，没有 `format` 的 `number` 是 `Double`，所以两者之间的改变对每一方都是破坏性的。同一范围的两种写法，例如带与不带 `format: double` 的 `number`，不算改变。每处改变都写明前后两个范围以及读者失去了什么：`range changed from int64 (a Long) to no format (a Double): a Double rounds a Long past 2^53`。`oneOf` 或 `anyOf` 某个分支内的范围改变则按分支报告，不写范围：旧分支不再被接受，新分支是新增的。手写 schema 的 `oneOf` 只接受恰好匹配一个分支的值，所以新增或放宽的分支若与另一个分支有相同的 JSON 类型（`integer` 也是 `number`），对命令就是破坏性的：客户端以前发送的值现在可能匹配两个分支。带判别字段的 `oneOf` 仍可增长：新分支所必填的判别属性若取一个其他分支都没有的 `const`（或 `enum` 值），就是增量的，因为没有值能同时匹配两个分支。`anyOf` 没有这条规则。

`build/wow/manifest-compatibility.txt` 列出每处改变，包括增量的改变。基线与本次构建记录时会写出的内容不同，即使没有任何改变能解释这一差异（例如措辞改动的描述、调换了位置的条目），`check` 也会失败：失败信息写出记录会改写的 `baseline.json` 路径，采用与改变行相同的写法，并附上原值与新值（过长时截短；两者开头相同部分较长时，从分歧处附近开始显示），如 `contexts[shop].errors[shop.cart.full].description: "…" -> "…"`；最多列出十条，其余写明还有多少条，报告在 `Baseline differences` 下列出全部路径。当所有这些路径都位于框架自身的成员之下（顶层 `wow.*` 错误码的 `errors` 及其顺序，或 `wow.*` 类型（如系统命令）的 `$defs`）时，失败信息会说明很可能是框架随其版本改变了它们：通常是 Wow 的升级，而不是服务的改变（服务对框架类型的 schema 覆盖也会改变这些 `$defs`），由 `updateWowManifestBaseline` 记录。框架自身的文本不在基线必须相等的范围内：`wow.*` 错误码的 description、retry 与 retry-after，以及 `wow.*` schema 中任意位置的文字（`title`、`description`、`examples`、`$comment`）。只改动这些文本措辞的 Wow 升级能通过 `check`，报告在 `Framework text` 下列出这些路径。基线以及由它生成的 TypeScript 客户端会保留旧文本，直到下一次 `updateWowManifestBaseline` 改写。框架错误码的状态、是否存在、框架错误码的顺序，以及这些 schema 的其他所有关键字（包括 `readOnly`、`writeOnly`、`default`、`deprecated`）仍然会比较。没有基线时 `check` 也会失败：在未设置 `CI` 的构建中，`checkWowManifest` 会先写出缺失的文件但仍然失败，并给出它的完整路径，让你评审、提交后再运行一次（设置 `wow { autoInitializeBaseline = false }` 可在不写出文件的情况下直接失败；设置了 `CI` 时同样不写出文件直接失败）。有意的改变之后，`updateWowManifestBaseline` 记录新的基线：把它与改变一起提交，这样评审时就能看到客户端和对端会看到什么。每次失败都会写明这个任务或写出的文件路径。eShop 从基线重新生成它的 TypeScript 客户端，所以客户端与它的服务永远不会在不知不觉中偏离。

破坏性改变需要服务的下一个主版本；或者在旧的命令或事件旁边新增一个，待最后一个客户端迁移之后再让旧的退役。服务的主版本号等于基线的兼容线时，`checkWowManifest` 让破坏失败，`updateWowManifestBaseline` 拒绝记录它。版本的主版本号大于兼容线之后，更新会在同一次改变中记录这次破坏和新的兼容线。一个主版本首个版本的预发布版（例如 `11.0.0-beta.1`）让它的兼容线保持开放：它可以记录破坏，因为这条线上还没有发布过任何东西。其他任何版本，无论正式版还是预发布版，只有带上 `-Pwow.manifest.allowBreaking` 才能在兼容线内记录破坏，更新的报告 `build/wow/manifest-baseline.txt` 会记下这个标志和它放过的改变。

不可读的改变是另一回事：服务自己存储的历史不再能读，而没有哪个版本号能让它重新可读。日志里存有该事件的聚合首次加载就会失败（`UnreadableEventException`），它的命令随之失败，它的订阅会停放；快照只能把它掩盖到下一次重建或重放为止。聚合或上下文的名称没有别名：它就是日志和快照的存储键，所以改了名的聚合或上下文会把每个已有聚合加载为空，且不报任何错。所以 `checkWowManifest` 在每条兼容线上都让不可读的改变失败，后一个主版本及其预发布版也不例外，每处改变都会说明让历史保持可读的做法：停用被删除的事件（`@AggregateRoot(retiredEvents)`），用 `@Alias` 保留曾用名，提高事件的 `@Revision` 并配上 `@Upgrade`，而不是原地改变它的结构，用 `@Name` 保留聚合的名称，用 `@BoundedContext(name)` 保留上下文的名称。事件在一个修订号下读取什么也是固定的，因为 Wow 的 JSON 会略去类中没有的名称，而没有任何提示：类不再读取的字段需要新的修订号，或者由类放弃它、整体改名（[演进事件](./event-evolution#a-field-given-up-or-renamed)），否则没有标志能记录它。状态的任何改变都不属于此类，因为读不出来的快照会从日志重放：它破坏的是读者，见上文。聚合或订阅调度的命令（`schedules`）的命令体也是存储的历史：定时器一直持有它，直到触发（cron 可能是几个月之后），并在读取时既没有修订号也没有 `@Upgrade`。所以删除这样的命令或它的某个曾用名，或者收窄它的命令体（收窄类型、把字段改为必填），都是不可读的改变；从中删除字段则不是。命令离开 `schedules` 后仍是这样的命令体，因为它被调度期间存储的定时器仍会触发：取消调度它的那次记录会在基线中为它写入一项（`storedCommands`，命令体未删除任何字段时为 `{}`），此后只要命令还在，就按被调度的命令判定它：删除它、去掉它的曾用名或收窄它的命令体都会被拒绝，拒绝时称它为曾被调度的命令。为新的 schema 生成器修订号重新记录的基线保留这样的项，仍然拒绝删除它。出路是为新的结构使用一个新命令，并在运维人员确认没有定时器持有旧命令后，带上 `-Pwow.manifest.discardHistory` 删除旧命令。但被删除字段的名字仍被占用：基线保留每次发布从事件（`eventTombstones`，按事件的修订号）和从被调度命令的命令体（`storedCommands`）中删除的每个字段及其最后的 schema，因为删除之前存储的记录和定时器仍持有它的值。后来的发布若以早先的值读不出的结构把同名字段加回来，例如字符串变成对象，就是不可读的改变：换一个新的字段名，或者保留原来的类型。事件的类放弃的名称，在该修订号下则完全不能再用。字段在命令体或事件体中的任何位置都是如此，多态类型（`@JsonTypeInfo`）的子类型中也一样：基线按类型 id（存储的记录所携带的值）而不是按它在各子类型中的位置来命名子类型，所以从字段 `payment` 的子类型 `card` 中删除的字段 `number` 记为 `payment.anyOf[kind="card"].number`，之后新增的子类型不会释放它，另一个子类型中的同名字段则是另一个字段。类型只有一个子类型时（无论是否可空），基线不为它命名子类型：该子类型删除的字段记为 `payment.number`。类型新增子类型后，这个名字只在该子类型中仍被占用，因为之前存储的每个值都携带它的类型 id：新增子类型的那次发布把该字段改记为 `payment.anyOf[kind="card"].number`，除非这个唯一的子类型不要求类型 id，且另一个子类型是该类型的 `defaultImpl`（不带类型 id 的值会被读成它）。一个没有类型 id 的类若在类型 id 的位置以只有一个值的枚举持有某个子类型的类型 id，在它变为多态类型时同样被读作那个子类型。在新增或去掉子类型的那次发布中删除的字段则按类型 id 记录。基线若在类型自身的路径上保留类型 id 的字段、其值为某个子类型的类型 id（较早的 Wow 带着 `-Pwow.manifest.discardHistory` 跨过这样一次新增记录的基线就是如此），也按同样的方式读取：该字段总是按那个子类型的字段读取，类型保留的其他字段则在没有别的子类型是 `defaultImpl` 时同样如此。保留在多态类型自身路径上、没有任何信息说明其值会被读作哪个子类型的其他字段（例如一个没有类型 id 的类在变为多态类型之前删除的字段），在每个子类型中都仍被占用：换一个新的字段名，提高事件的 `@Revision`，或者在确认没有存储的值会持有它之后，从基线中删除它的条目。无法分辨类型 id 的联合不会被深入检查：备选项都不带 `const` 的联合（手写 schema），或者各子类型在类型 id 之外还各自持有一个只有一个值的枚举（schema 同样把它写成 `const`）的联合。多态类型可以新增子类型而不会让存储的历史变得不可读，无论它原来只有一个子类型还是有多个：之前存储的值携带的是类型仍保留的子类型的类型 id。对事件而言，新增子类型在同一兼容线内仍会破坏事件的读者，与新增任何子类型相同，因为读者不认识新的子类型。提高事件的 `@Revision` 并配上 `@Upgrade` 会清除该事件被删除的字段；被调度的命令没有修订号，只要命令还在就一直保留它们，无论是否仍被调度，因为之前存储的定时器仍会触发。当这段历史被放弃时，无论是因为没有任何存储保存它（服务从未部署过，或者它的存储会被丢弃），还是有意为之（连同日志一起删除的聚合），`updateWowManifestBaseline` 带上 `-Pwow.manifest.discardHistory` 就能在任何版本上记录不可读的改变：这个标志是记录者对放弃这段历史的声明，更新会把它记录的每处改变写到构建日志和报告里。读不出来的基线无从比较，所以在它之上重新记录需要同时带上两个标志。两个标志互不替代：`-Pwow.manifest.allowBreaking` 不记录不可读的改变，`-Pwow.manifest.discardHistory` 也不记录兼容线内对客户端的破坏。

## 名称、码与 schema 的键 {#names-codes-and-schema-keys}

Manifest 中的每个名称都遵循同一套语法。编译器要求领域遵守它；每个从 Manifest 生成代码的读者，即契约生成器和 TypeScript 生成器，要求 Manifest 遵守它：违反语法的 Manifest 被拒绝，并指明条目，因为 Wow 编译器从不写出这样的 Manifest。Manifest 的 JSON Schema（`META-INF/wow/manifest.schema.json`）在相同的条目上以 `pattern` 携带同样的语法。它还拒绝 Wow 的读取器对单个条目所拒绝的内容：不是 `Int` 能容纳的整数的数（`1.5`、`1e10`，或收窄会读成 1 的 `4294967297`）、低于 1 的状态修订号或 `retryAfter`、不是必填的路径变量、`retry: none` 旁的 `retryAfter` 或其他 `retry` 旁缺少的 `retryAfter`，以及名为 `owner` 或 `space`（内置访问属性）的访问属性。读取器跨条目拒绝的、或依据自身所知拒绝的，它不表述：同名的两个上下文、一个上下文中同名的两个聚合，以及读取器不认识的 `requires` 标记。写出 Manifest 的工具需要自己检查这些。

| 条目 | 语法 | 示例 |
| --- | --- | --- |
| 上下文的名称 | 一个小写字母，后接小写字母、数字和 `-`，每个 `-` 都夹在两个字母或数字之间：`[a-z][a-z0-9]*(?:-[a-z0-9]+)*`。从不含点，点在类型的名称里分隔上下文与聚合；也不含 `--`，存储名会把它读作连接上下文与聚合的 `__` | `eshop-catalog` |
| 聚合的名称 | 一个字母，后接字母、数字、`_` 和 `-`，`_` 与 `-` 不连续出现两个：`[A-Za-z](?:[_-]?[A-Za-z0-9])*[_-]?`。从不含点，点用来连接名称。同一上下文里，转为小写并把 `-` 读作 `_` 后相同的两个聚合名（`Order-Item` 与 `order_item`）被拒绝：它们会共用存储 | `order-item` |
| 命令或事件的名称 | 一个名称，或一个框架名称：`wow`，后接以点分隔的名称，`wow(?:\.[A-Za-z][A-Za-z0-9_-]*)+` | `PlaceOrder`、`wow.lifecycle.DeleteAggregate` |
| 订阅的名称 | 以点连接的名称：处理器的和处理函数的 | `OrderProcessSaga.onOrderSubmitted` |
| 上下文的错误码 | 以点连接的段，每段是一个字母或数字，后接字母、数字、`_` 和 `-`：`[A-Za-z0-9][A-Za-z0-9_-]*` | `shop.cart.out-of-stock`、`404` |

这些语法只用 ASCII，比标识符更窄：名称也是主题（`wow.<context>.<aggregate>.state`）、URL 路径和 `Wow-Wait` 跳的一段，而它们不接受别的字符。

上下文的名称也由 JVM 的读者（宿主、构建、类路径上的对端契约）按语法把守，不只是生成代码的读者：它为上下文的路由、主题和配置键命名。在一份 Manifest 里，上下文的名称以及上下文内聚合的名称只出现一次：列出两次的 Manifest 会被 JVM 的读者和 TypeScript 生成器拒绝，并指明那个名称，因为两者之一会被当作另一个。

`$defs` 的键说明这个定义是什么，从不说明谁在用它，也从不含 JVM 包名。它只由上下文和类决定：另一个聚合也接收这个类、多一处使用、或另一个模块也描述它，都不会让任何键改名。

| 定义的是 | 键 | 示例 |
| --- | --- | --- |
| 聚合的状态 | `<上下文>.<聚合>` | `shop.cart` |
| 命令（无论是否挂载）或事件 | 一律 `<上下文>.<聚合>.<名称>`：多个聚合接收的类，在每个聚合各有一个定义 | `shop.cart.AddItem` |
| 系统命令 | 它的系统名称 | `wow.lifecycle.TransferOwner` |
| Wow 编程模型（`me.ahoo.wow.api`）的其他类 | `wow.` 加上它在该包之下的路径，在每个上下文中都相同 | `wow.result.CommandResult` |
| 其他任何类：值、枚举、多态类型或子类型、服务路由接收或回答的类 | `<上下文>.<名称>`，名称是类的 `@Name`，否则是外层类的名称后接它的简单名 | `shop.CartItem`、`shop.Payment.Card` |
| 参数化的类 | 类的键，后接括号中各类型参数的键，以逗号连接，可为 null 的参数后接 `?`；Java 或 Kotlin 自己的类作参数时用简单名 | `shop.Page(shop.CartItem?)`、`shop.Box(String)` |

状态、命令或事件的类当作值持有时（例如回答状态的路由），以那个定义的键引用；若它同时是几个聚合的，则以类自己的键引用，并在该键下另有一个定义。为上下文添加路由的服务端模块看不到它的聚合，所以在自己的片段里以类的名称为键；合并时会在声明该上下文的模块中找到那个定义，服务的 Manifest 里只有这一个。

同一上下文的两个类不能有同一个键。构建会停止，并指明这个键和两个类：用 [`@Name`](../reference/annotations#name) 给其中之一另取名称（一个字母，后接字母、数字、`_` 和 `-`），标在这个类或包着它的类上（状态以它的聚合为键，所以要给另一个取名）；两者都不能由你取名时，用你自己的类型代替其中之一。同一上下文的两个模块各描述其中一个类时，服务在合并它们时以同样的方式拒绝。命令或事件上的 `@Name` 也会改变它在线上的名称（[演进事件](./event-evolution)）。只由另一个上下文的命令或事件触及的类不受此限：对端契约为那个命令给出名称后，它的定义在合并之前就离开各个片段。没有唯一名称时它会留下，例如那个上下文的几个聚合都接收的命令。

schema 以 `#/$defs/<key>` 引用一个定义。这些键在每份文档中都相同，公开端口的和 OpenAPI 文档的也不例外：JVM 二进制类名只写在 `x-wow-class` 关键字中，契约和内部端口保留它，公开端口略去它。另有三个关键字也是如此，它们说明 Jackson 怎样读取这个类，供[兼容检查](#the-compatibility-check)使用：`x-wow-given-up` 是 `@JsonIgnoreProperties` 列出的名称；`x-wow-json-alias` 是每个属性还能从哪些名称读取；`x-wow-json-reader` 为 `own` 时，由自己的读取器、转换器或构建器读取这个值，或者持有它的属性用 `@JsonIgnoreProperties` 或 `@JsonIncludeProperties` 点名了字段；为 `partial` 时，这个类列出了要读哪些属性，或者还写出自己不读取的属性（`@JsonAppend`）。

可为 null 的引用写作 `"anyOf": [{"type": "null"}, {"$ref": "#/$defs/<key>"}]`，`null` 选项在前；可为 null 的类型值则在其类型中含有 `null`，例如 `"type": ["string", "null"]`。无论怎样使用，一个类型只有一个定义：没有哪个键指称类型的可为 null 的变体，只在可为 null 处使用的类型也以它自己的键定义，并照此引用。手写的 schema（`schemaOverrides`）可以用 `oneOf` 写可为 null 的引用，或者把引用放在前面：契约生成器和 TypeScript 生成器把每种写法都读作该引用或 `null`。兼容检查把 `anyOf` 写法读作可为 null 的该引用，而把 `oneOf` 按它列出的选项比较。

Manifest 引用的命令，即订阅的 `derives`、`calls`、`rejected`、`committed` 和 `schedules` 以及聚合的 `schedules` 中的命令，在写者能够命名时以它在线上的名字指称：它的类型全名 `<上下文>.<聚合>.<命令>`（`eshop-inventory.stock.ReserveStock`），或系统命令的名字（`wow.lifecycle.TransferOwner`）。否则它是其类的 schema 的引用 `#/$defs/<key>`，文档保留那个 schema，所以没有引用悬空。模块的片段以这种方式引用其模块不决定的命令；上下文的对端契约会通过自身上下文、系统命令以及构建手边可用的对端契约（显式声明的 `wow.contract(...)` 依赖与已发布的外部对端）将可决定的命令引用命名为线上名字，只在多个命令共用那个类或手边没有对端契约决定它（例如互依赖环中的 types-only 依赖）时保留引用及其 schema。服务的 Manifest 通过服务的各个上下文和类路径上的对端契约为每个引用命名；当多个命令共用那个类，或者它们都不决定它时，保留引用。订阅按类型接收的事件（`source.eventSchemas`）在片段和契约中同样是其类的 schema 的引用，在服务的 Manifest 中则成为发布它的上下文和聚合。读者两种写法都读。

## 谁读取 Manifest {#what-reads-the-manifest}

| 读者 | 用于 |
| --- | --- |
| 宿主 | 它的路由、等待计划、查询准入（归属、schema）、内部端口的调用权限 |
| OpenAPI 文档 | 每个路由及其请求和响应的 schema（[OpenAPI 与 springdoc](./openapi)） |
| TypeScript 生成器 | 类型化的命令客户端和查询客户端 |
| 视图引擎 | 视图可以使用的字段和能力 |
| 对端 | 它们与这个上下文之间的契约，经由它的 api 模块的契约 |
| ops 控制台和 migrate-data | 按名字使用命令、订阅和类型 |

改变自身某部分含义的 Manifest 在 `requires` 中列出一个标记：写在 Manifest 上表示整份，写在某个上下文或聚合上只表示那一部分。不理解某个标记的读者无论它写在哪一层都拒绝整份 Manifest，而不是误读它，并说明位置：层级、节点与标记，例如 `The aggregate shop.cart requires x`。JVM 的读者如此（宿主、构建、类路径上对端的契约），`@ahoo-wang/wow-client` 的 `checkManifest`（它的 `fetchManifest` 与生成的客户端的路由部分都经过它）和 TypeScript 生成器也如此。对端的契约与生成的客户端的路由部分保留所保留部分的标记，各自留在原来的层级。兼容检查把任一层级新增的标记（包括新增上下文或聚合上的）判为破坏，因为不认识它的读者都会拒绝整份 Manifest；去掉一个标记是新增性的。标记能写在上下文或聚合上之前的读者会忽略那里的标记。格式 1 目前还没有定义任何标记。
