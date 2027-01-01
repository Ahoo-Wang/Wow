---
title: JSON 中的值
description: Wow 的 JSON 如何写出状态、命令和事件所持有的每个平台值类，Manifest 的 schema 给它的类型和格式，以及它另外读取什么、拒绝什么。
---

# JSON 中的值

Wow 的 JSON（`WowJson`）写出并读取服务的状态、命令和事件：在事件存储中、在快照中、在 Kafka 上和经由 HTTP。本页列出它写成标量的每个平台值类，以及 Manifest 的 schema 为这个类给出的 JSON 类型和格式，和 Wow 的 JSON 为它写出的文本。

- 这些类是 JVM 的类：Kotlin 的 `Int` 是 `int`，可空或作为类型实参时是 `Integer`；`ByteArray` 是 `byte[]`。一行只匹配它的类本身，不匹配子类。
- JavaScript 的 `number` 只能精确持有至多 2^53 − 1（`9007199254740991`）的整数：TypeScript 客户端在 Manifest 的 schema 所及之处，把 `long`、`BigInteger`、`BigDecimal`、`UInt`、`ULong` 和 `Number` 读作它的精确文本，在生成的类型中是 `string`（[精确数字](../typescript/generate#exact-numbers)）。schema 不及命令结果的 `results`，也不及拒绝给出的 `extensions` 与定时的规则和命令：其中的数字在 `number` 装不下时读作其数字文本（`string`），否则是 `number`。聚合查询中计算得出的指标值（平均值、百分位数、表达式上的指标）读作 `number`，装不下时被取整；以精确读取的字段分组的 `terms` 键，以及对这类字段取 `any`、`first` 或 `last` 的指标值，按文本读取。标记为精确的字段，其行中的值是文本，而它的 `min`、`max` 或 `sum` 在 `number` 装得下时是 `number`，装不下时为其数字文本：超出 ±(2^53 − 1) 的整数，或 double 装不下的小数。数据集整数或小数字段的 `min`、`max` 或 `sum` 读法相同。`double` 或 `float` 在生成的类型中是 `number`，它的非数与无穷以下表所列的字符串到达，尽管类型写着 `number`。
- 枚举按名字写出，与其 schema 的 `enum` 列出的一样：`Month` 写作 `"JANUARY"`。读取时只按名字：数字，或不是其名字的数字文本，会被拒绝（`wrong-kind`、`not-in-enumeration`），而 Jackson 会把它读作该序号的常量。不指向任何常量的文本是未知值：只有在应用开启 Jackson 的 `READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE` 或 `READ_UNKNOWN_ENUM_VALUES_AS_NULL` 时，才读作默认常量或 null。`Month` 也读取从 1 开始的序号，写成数字的枚举（`@JsonFormat(shape = NUMBER)`）读取其数字，不读取数字的文本。
- 同一输入在 Wow 支持的每个 Jackson 次版本上只有一个结果。两个次版本对同一输入读法不同时，Wow 在所有次版本上都按更严格的那个回答：只有一个子标签的 `Locale` 按 BCP 47 标签读取，与 Jackson 3.2 一样；给 `Locale` 的数字或布尔值会被拒绝。
- HTTP 请求体（命令、查询或服务路由）还受 Jackson 默认的 `StreamReadConstraints` 约束：单个数字字面量至多 1,000 位，JSON 嵌套深度至多 500 层，属性名至多 50,000 个字符。超过任一上限都会返回 `400` 及对应路由的 malformed 错误码：`wow.command.malformed`、`wow.query.malformed` 或 `wow.route.malformed`；只有查询的拒绝会带违规码 `invalid-json`（[HTTP API](./http#server-refusals)）。在命令或服务路由的请求体中，小数的指数按它代表的位数计：`1e1000` 与写出它的 1,001 位数字一样被拒绝。查询的操作数保留它的指数，指数代表的位数不计入这里，而由它的字段限制（[查询语言](./query-language)）。
- 请求体（命令的、查询的或服务路由的）在同一对象中多次给出同一属性时会被拒绝（`duplicate-property`），而 JSON 读取方通常保留最后一个。给出其类型没有的属性时也会被拒绝（`unknown-property`），类只为存储的事件或持有它的定时器放弃的名称也算（写了 `@JsonIgnoreProperties("note")` 而没有属性 `note`）；Wow 写出的计算属性（只有 getter）是已知属性，读取时不写入任何值。运维路由（`/wow/ops/…`）的请求体出现这两种情况也会被拒绝，它不接收的成员用同一个代码。事件、快照和集群消息忽略未知属性，因此较旧或较新的写入方的消息都能读取；命令的请求体不属于消息而属于领域，命令从外部到达其上下文时，无论从哪里到达都按请求的规则读取：命令主题和节点之间的转发也一样。只有在这两处，命令没有的属性若值为 `null`，视为不存在，在任何层级都如此（包括类带有 `@JsonUnwrapped` 属性、并通过构造函数读取的对象中）。从这样读取的版本起，节点能读取下一个版本的节点写出的、无人设置新属性的命令体。端口仍会拒绝它，因为在那里它可能是拼错的、用来清空某个值的属性。定时器发给自己上下文的命令是该上下文存储的数据，像读取它的事件一样读取。
- 请求体中，以下位置的 `null` 元素或值不会被拒绝：可空的内层集合或映射（`List<List<T>?>`）、包着集合或映射的 `Optional`、包装集合或映射的值类、集合或映射的子类、类体中的集合或映射 `var`、无上界类型参数的属性（`<T>`，不含 `<T : Any>`），以及 `@JsonAnySetter` 的条目。这些请自行检查。
- 节点从对象写出的命令体（转发、命令主题、saga 发往另一个上下文的命令、Kotlin 客户端）包含其类读取的内容：只写属性也写出，`null` 写作 `null`，默认值写作它的值，计算属性不写，计算出的 `@AggregateId` 也不写，由命令的 ref 携带。读取方读取的类型 ID、标识和合并读取的 getter 同样写出；由构建器、自有反序列化器或委托创建器读取的类，写出方看不到它读取什么，于是整体写出。持有方把值的类型 ID 声明为该值已有属性的（持有方属性上的 `@JsonTypeInfo(include = EXISTING_PROPERTY)`），值连同其只读属性一起整体写出，因为写出方无法判断哪一个是类型 ID：只在这一种形态下，计算属性或只读属性会随命令传递，其类缺少该属性的上一版本的节点会拒绝它。类声明省略的值（`@JsonInclude`）不写；`@JsonAnyGetter` 的条目按它给出的写出，除非有 `@JsonAnySetter` 读取它们，否则节点会拒绝。其类读取、却不保存在这种写出所含属性中的值（没有属性持有的构造函数参数、不是只写的 Kotlin `private val`、只有 setter 的 Java 属性）会在每一跳丢失，所以生成 Manifest 会拒绝这样的类（[Manifest](../guide/manifest#from-fragments-to-the-service-s-manifest)）。其类忽略的属性不会随命令传递：在代码中设置的值留在构建命令的节点上。定时存储的命令同样包含其类读取的内容，但每个值都按 Wow 的 JSON 写出：不含计算属性，除 `null` 外不含只写值，值为 `null` 的只写值触发时仍是 `null`，除非类的 `@JsonInclude` 省略 null。因此定时会拒绝含有非空只写值的命令，因为存储的命令会丢失它；也会拒绝含有两种写出无法对应的值的命令，以数组写出且带计算元素的类即在其中。
- 所以给命令、或给命令体所达的值类型新增的属性，除非可空，都要等滚动升级结束。以可空、除 `null` 外无默认值的形式新增的属性，在两个版本并存期间会被上一版本的节点接受：未设置时它以 `null` 传递，转发和命令主题把它读作不存在。以不是 `null` 的默认值新增的属性，或新增的必填属性，在较新的节点接受了命令且命令持有该值时，会被上一版本的节点拒绝，直到滚动升级结束；补救办法是第一种形式，或者分两个版本。Manifest 的兼容检查会报告第二种形式（[Manifest](../guide/manifest#the-compatibility-check)）。
- 映射的键序不保留。PostgreSQL 的 `jsonb` 按自己的顺序给回对象的键：短的在前，等长的按 UTF-8 字节比较；MongoDB 以及节点缓存中的状态则保持映射填入时的顺序。演化函数或命令函数若依赖这个顺序（例如取映射的第一个键），重启之后就会做出不同的决定：应按键取值、对键排序，或用列表保存顺序。测试 DSL 按 `jsonb` 的顺序读回事件和状态，因此依赖写入顺序的规格会失败（[测试](../guide/testing#expect)）。
- 负标度的 `BigDecimal`（1 × 10³，Java 打印为 `1E+3`）按它所是的整数写出和读取，即标度为 0 的 `1000`，因为 PostgreSQL 的 `jsonb` 不保留指数，而 `equals` 区分这两种标度。内核从这个值继续：无论状态来自缓存、重放还是快照，决策看到的都是同一个标度；命令来自请求，还是由进程内的客户端、Saga 或测试构造，也一样。进程内构造的命令，如果它的 JSON 带不全它持有的值或读回为其他类型（例如它的类忽略的值），就按构造时的样子决策。其他标度原样保留，`2.50` 仍是 `2.50`。指数代表的位数超出存储容纳的范围时会被拒绝，绝不展开：事件中超过 131,072 位（命令因此失败），MongoDB 上超过 34 位，命令或服务路由的请求体中超过 1,000 位。`JsonNode` 中的数字，以及自定义序列化器写出的数字，在 Wow 写出和读取的 JSON 中保持原来的形式，在 MongoDB 和 Kafka 上也是如此。PostgreSQL 上则不然：`jsonb` 会展开任何数字的指数，所以带 `1E+3` 的 `JsonNode` 从日志或快照读回时是 `1000`，值相等，形式不同。
- `Double` 或 `Float` 的 `-0.0` 从事件日志和快照读回时是 `0.0`：PostgreSQL 的 `jsonb` 和经由 `BigDecimal` 存储的 MongoDB `Decimal128` 都不保留零的符号。数据类的 `equals` 区分两者，因此决策需要零的符号时应另行保存，否则按值比较。
- 属性若持有另一个写成标量的平台类（`Charset`、`Path`、`AtomicLong`），构建会停下，除非声明了它的 schema（[Manifest](../guide/manifest#a-type-written-by-a-custom-serializer)）。
- 声明为 `Any`（Java 的 `Object`）的成员按运行时的值写出普通 JSON、不带类型 ID，从事件日志或快照读回时只能是 `Map`、`List`、`String`、`Number` 或 `Boolean`，绝不会还原为原来的类——强制转型它的代码在提交的节点上能运行，重启或重放后就会失败。声明为不带类型 ID（`@JsonTypeInfo`）的接口或抽象类的成员同样按运行时类写出不带类型 ID 的 JSON，读回时会因无法构造具体类而失败。应改用具体的声明类型，或带类型 ID（`@JsonTypeInfo`）的 `sealed` 类型。
- 有一个测试让每一行与代码一致：它的类、JSON 类型和格式与 Manifest 的描述一致，它列出的每个值与 Wow 的 JSON 写出的一致。

写出的形式是 Wow 承诺的，也是不是 Wow 的客户端应当写出的。最后一列说明 Wow 的 JSON 另外读取什么、拒绝什么，并由测试逐一保证：

- JSON 种类与其类不同的值会被拒绝；`java.time` 值、`URL`、`Currency` 或 `Character` 的空字符串也会被拒绝（Jackson 会把它读作 `null`）。命令体中含有这样的值时，命令以 `wow.command.malformed` 被拒绝，并带一条违规：属性在命令体中的路径（`items[0].quantity`，类型没有声明的名称写作 `{key}`：`tags.{key}`）和它的代码 `wrong-kind`、`out-of-range`、`invalid-format` 或 `not-in-enumeration`，消息写明期望的和给出的种类。
- Wow 1.x 到 6.x 运行在 Jackson 2 上，它把日期、时间和时长写成数字和数组。这些形式都按各自所在行的说明读取，因此从这些版本延续下来的存储可以读取；这些类的其他数字或数组会被拒绝。
- `kotlin.time.Duration` 拒绝数字：它是 ISO-8601 文本。
- `Month` 读取它的名字或从 1 开始的序号，拒绝 `0`。

| 类 | JSON | 写出 | 另外读取的，以及拒绝的 |
| --- | --- | --- | --- |
| `boolean`、`Boolean` | `boolean` | `true`、`false` | 拒绝数字 `1`、字符串 `"true"`，对 `boolean` 还拒绝 `null`。 |
| `int`、`Integer` | `integer`、`int32` | `1`、`2147483647`、`-2147483648` | 拒绝浮点数 `1.5`、`1e2` 或 `1.0`，字符串 `"7"`，以及超出范围的数 `2147483648`。 |
| `short`、`Short` | `integer`、`int32` | `1`、`-32768`、`32767` | 拒绝浮点数或字符串（与 `int` 相同），以及超出范围的数 `40000`。 |
| `byte`、`Byte` | `integer`、`int32` | `1`、`-128`、`127` | 拒绝超出范围的数 `200` 或 `-129`：单凭 Jackson 会把 200 回绕为 -56。 |
| `Year` | `integer`、`int32` | `2026`、`0`、`-1`、`12026` | 拒绝字符串 `"2026"`，以及超出 `int` 的数 `3000000000`。 |
| `long`、`Long` | `integer`、`int64` | `1`、`9223372036854775807` | 拒绝浮点数或字符串（与 `int` 相同），以及超出范围的数 `9223372036854775808`。 |
| `BigInteger` | `integer`、`bigint` | `123456789012345678901234567890`，任意长度（HTTP 请求体中至多 1,000 位） | 拒绝浮点数 `1.5` 或 `1e3`，以及字符串 `"12"`。经由 HTTP 时，Jackson 的 `StreamReadConstraints` 将数字字面量限制在 1,000 位以内（超出返回 400）。 |
| `UByte` | `integer`、`int32` | `255` | 拒绝浮点数或字符串（与 `int` 相同），以及负数 `-1` 和超出其范围的数 `256`，并指出其范围。 |
| `UShort` | `integer`、`int32` | `65535` | 拒绝浮点数或字符串（与 `int` 相同），以及超出其范围的数 `65536`，并指出其范围。 |
| `UInt` | `integer`、`int64` | `4294967295` | 拒绝浮点数 `1.5` 或字符串 `"7"`（与 `int` 相同），以及负数 `-1` 和超出其范围的数 `4294967296`，并指出其范围。 |
| `ULong` | `integer`、`bigint` | `18446744073709551615` | 拒绝浮点数或字符串（与 `int` 相同），以及负数 `-1` 和超出其范围的数 `18446744073709551616`，并指出其范围。 |
| `float`、`Float` | `number`、`float` | `1.5`、`0.1`、`3.4028235E38`、`-0.0`；非数和无穷写作字符串，`"NaN"`、`"Infinity"`、`"-Infinity"` | 读取这三个字符串 `"NaN"`、`"Infinity"` 和 `"-Infinity"`，以及超出范围的数，`1e39` 读作 `"Infinity"`，按 IEEE 754 的舍入。拒绝其他字符串 `"1.5"`。 |
| `double`、`Double` | `number` | `0.1`、`1.0`、`1.0E300`、`-0.0`；非数和无穷写作字符串，`"NaN"`、`"Infinity"`、`"-Infinity"` | 读取这三个字符串 `"NaN"`、`"Infinity"` 和 `"-Infinity"`，以及超出范围的数，`1e400` 读作 `"Infinity"`，按 IEEE 754 的舍入。拒绝其他字符串 `"1.5"`。 |
| `BigDecimal` | `number`、`decimal` | 它的数字与标度，保留末尾的零，`2.50`、`0.000001`；负标度的值写成它所是的整数，`1000`；很小的值写成指数形式，`1E-7` | 读取指数时按它代表的整数，`1e3` 读作 `1000`。拒绝字符串 `"2.50"`。经由 HTTP 时，Jackson 的 `StreamReadConstraints` 将数字限制在 1,000 位以内（超出返回 400），在命令或服务路由的请求体中，指数代表的位数也计入；查询的操作数保留它的指数。 |
| `Number` | `number`、`decimal` | `9007199254740993`、`1.5`；它持有的 double 的非数和无穷写作字符串，`"NaN"` | 读取任意数字并保持精确，整数读作能持有它的最窄的 `Integer`、`Long` 或 `BigInteger`（如 `7` 是 `Integer`），小数读作 `BigDecimal`：如 `12345678901234567890123`、`1.5`。读取小数点后不剩数字的指数形式时，按它代表的整数，`1e3` 读作 `1000`，`1.5e1` 读作 `15`。拒绝字符串 `"1.5"`，因而也拒绝它为 double 写出的 `"NaN"`，它的 schema 同样不容纳这个值。 |
| `Instant` | `string`、`date-time` | UTC，`"2026-01-02T03:04:05Z"`；小数部分按需写到纳秒，`"2026-01-02T03:04:05.123456789Z"`；9999 之后的年份带符号，`"+12026-01-01T00:00:00Z"`，1 之前的，`"-0001-01-01T00:00:00Z"` | 读取偏移，`"2026-01-02T03:04:05+08:00"` 读作 `"2026-01-01T19:04:05Z"`，也读取小写，`"2026-01-02t03:04:05z"` 读作 `"2026-01-02T03:04:05Z"`。读取纪元秒的小数，`1767323045.123456789` 读作 `"2026-01-02T03:04:05.123456789Z"`，即 Wow 1.x 到 6.x 写出的形式；也读取整数，`1767323045` 读作 `"2026-01-02T03:04:05Z"`，这些版本在默认配置下都不曾写出它。拒绝数组 `[2026,1,2]`、没有偏移的时间 `"2026-01-02T03:04:05"` 和只有日期的文本 `"2026-01-02"`。 |
| `OffsetDateTime` | `string`、`date-time` | 保留偏移，`"2026-01-02T03:04:05+08:00"` | 读取时保留写入时的偏移，`"2026-01-02T03:04:05+08:00"` 读作 `"2026-01-02T03:04:05+08:00"`。读取纪元秒的小数，`1767294245.5` 读作 `"2026-01-01T19:04:05.5Z"`，即 Wow 1.x 到 6.x 写出的形式：这样存储的值不带偏移，读作 UTC。拒绝数组 `[2026]` 和没有偏移的时间 `"2026-01-02T03:04:05"`。 |
| `ZonedDateTime` | `string`、`date-time` | 写出偏移，不写时区：Asia/Shanghai 2026 年 1 月 2 日 03:04:05 写作 `"2026-01-02T03:04:05+08:00"` | 读取时保留它的偏移，为固定偏移，因为不写出地区：`"2026-01-02T03:04:05+08:00[Asia/Shanghai]"` 读作 `"2026-01-02T03:04:05+08:00"`。读取纪元秒的小数，`1767294245.000000000` 读作 `"2026-01-01T19:04:05Z"`，即 Wow 1.x 到 6.x 写出的形式：这样存储的值不带偏移或时区，读作 UTC。拒绝数组 `[2026]`。 |
| `Date` | `string`、`date-time` | UTC，总是写出毫秒，`"2026-01-02T03:04:05.123Z"` | 读取偏移，`"2026-01-02T03:04:05.123+08:00"` 读作 `"2026-01-01T19:04:05.123Z"`，以及纪元毫秒，`1767323045123` 读作 `"2026-01-02T03:04:05.123Z"`，即 Wow 1.x 到 6.x 写出的形式。拒绝只有日期的文本 `"2026-01-02"`、毫秒的小数 `1767323045.5`、数组 `[1]` 和其他文本 `"yesterday"`。 |
| `Calendar` | `string`、`date-time` | 与 Date 相同，为 UTC：不写出它的时区，`"2026-01-02T03:04:05.123Z"` | 读取纪元毫秒，`1767323045123` 读作 `"2026-01-02T03:04:05.123Z"`，即 Wow 1.x 到 6.x 写出的形式，为 UTC，与 `Date` 相同。拒绝只有日期的文本 `"2026-01-02"` 和毫秒的小数 `1767323045.5`。 |
| `LocalDate` | `string`、`date` | `"2026-01-02"`；9999 之后的年份带符号，`"+12026-01-01"`；负年份，`"-0001-01-01"` | 读取 `[2026,1,2]`，读作 `"2026-01-02"`，即 Wow 1.x 到 6.x 写出的形式。拒绝日期时间 `"2026-01-02T03:04:05"`、数字 `20455`、空字符串 `""`、不带符号的 9999 之后的年份 `"12026-01-01"`、`"2026-1-2"` 和不存在的日期 `"2026-02-30"`。 |
| `LocalTime` | `string`、`time` | 总是写出秒，`"03:04:05"`、`"03:04:00"`；小数部分按需，`"03:04:05.12"` | 读取 `[3,4,5,123000000]`，读作 `"03:04:05.123"`，即 Wow 1.x 到 6.x 写出的形式。拒绝数字 `3600`、`"3:04"` 和偏移 `"03:04:05+08:00"`。 |
| `OffsetTime` | `string`、`time` | `"03:04:05+08:00"`；秒为零时省略，`"03:04Z"` | 读取 `[3,4,5,"+08:00"]`，读作 `"03:04:05+08:00"`，即 Wow 1.x 到 6.x 写出的形式。拒绝数字 `3600` 和没有偏移的时间 `"03:04:05"`。 |
| `Duration` | `string`、`duration` | ISO-8601，`"PT1H30M"`、`"PT0S"`；天写作小时，`"PT48H"`；负值，`"PT-1.5S"`；精确到纳秒，`"PT0.000000001S"` | 读取天，`"P1D"` 读作 `"PT24H"`，小写，`"pt1h"` 读作 `"PT1H"`，以及秒的小数，`5400.000000000` 读作 `"PT1H30M"`，即 Wow 1.x 到 6.x 写出的形式，或整数秒，`5400` 读作 `"PT1H30M"`。拒绝数组 `[1]`、月和年 `"P1M"` 以及任何其他文本 `"90m"`。 |
| `Period` | `string`、`duration` | ISO-8601，`"P1Y2M3D"`、`"P0D"`；周写作天，`"P14D"`；负值，`"P-1M"` | 读取周，`"P2W"` 读作 `"P14D"`。拒绝时间部分 `"PT1H"`、数字 `1` 和数组 `[1]`。 |
| `kotlin.time.Duration` | `string`、`duration` | 与 Duration 相同，`"PT1H30M"`；负值，`"PT-1H-30M"`；无穷大，`"PT2562047788015215H30M7S"` | 读取天，`"P1D"` 读作 `"PT24H"`，以及无穷时长的文本或更长的文本，`"PT9999999999999999H"` 读作 `"PT2562047788015215H30M7S"`。拒绝 Kotlin 自己的形式 `"1h 30m"`、月 `"P1M"` 和数字 `5`。 |
| `UUID` | `string`、`uuid` | 小写，36 个字符，`"00000000-0000-0001-0000-000000000002"` | 读取大写，`"00000000-0000-0001-0000-00000000000A"` 读作 `"00000000-0000-0001-0000-00000000000a"`。拒绝任何其他形式 `"x"`。 |
| `URI` | `string`、`uri` | 原样，已编码，`"https://example.com/a%20b"`、`"urn:isbn:123"`、`"/relative"` | 读取空 URI `""`。拒绝非法字符 `"a b"`。 |
| `URL` | `string`、`uri` | `"https://example.com/a"` | 拒绝空字符串 `""`（单凭 Jackson 会把它读作 null）和没有协议的文本 `"example.com"`。 |
| `byte[]` | `string`、`byte` | 带填充的 Base64，`"AQID"`、`"//79/A=="`；空数组，`""` | 拒绝数字数组 `[1,2,3]`、缺少填充 `"AQI"` 和 URL 安全字母表 `"_-8="`。 |
| `String` | `string` | 原样，按 JSON 的方式转义，`"\u0000"` | 拒绝数字 `1`、布尔值 `true` 和对象 `{}`。 |
| `char`、`Character` | `string` | 一个字符，`"c"` | 拒绝数字 `65`、空字符串 `""` 和多于一个字符 `"ab"`。 |
| `LocalDateTime` | `string` | 总是写出秒，`"2026-01-02T03:04:05"`；9999 之后的年份带符号，`"+12026-01-01T00:00:00"` | 读取 `[2026,1,2,3,4,5,123000000]`，读作 `"2026-01-02T03:04:05.123"`，即 Wow 1.x 到 6.x 写出的形式。拒绝末尾的 `Z` `"2026-01-02T03:04:05Z"`、偏移 `"2026-01-02T03:04:05+08:00"`、数字 `1767323045` 和用空格代替 `T` 的 `"2026-01-02 03:04:05"`。 |
| `YearMonth` | `string` | `"2026-01"`、`"0005-01"`；9999 之后的年份不带符号，`"12026-01"`；负年份，`"-0001-01"` | 读取位数较少的年份，`"5-01"` 读作 `"0005-01"`，以及 `[2026,1]`，读作 `"2026-01"`，即 Wow 1.x 到 6.x 写出的形式。拒绝数字 `202601`、加号 `"+12026-01"`、`"2026-1"` 和 13 月 `"2026-13"`。 |
| `MonthDay` | `string` | `"--01-02"`、`"--02-29"` | 拒绝数组 `[1,2]`（没有版本写出过它）、`"01-02"` 和不存在的日期 `"--02-30"`。 |
| `ZoneId` | `string` | `"Asia/Shanghai"`、`"UTC"`、`"Z"`、`"GMT+08:00"` | 读取偏移 `"+08:00"`。拒绝未知地区 `"Nowhere/City"` 和大小写不同的地区 `"asia/shanghai"`。 |
| `ZoneOffset` | `string` | `"+08:00"`、`"+05:30"`、`"-18:00"`；零写作 `"Z"`；秒按需，`"+01:02:03"` | 读取 `"+8"`，读作 `"+08:00"`，以及 `"+00:00"`，读作 `"Z"`。拒绝超出 ±18:00 的偏移 `"+18:30"` 和地区 `"UTC"`。 |
| `TimeZone` | `string` | 它的 ID，`"UTC"`、`"Asia/Shanghai"`、`"GMT+08:00"` | 读取偏移，`"+08:00"` 读作 `"GMT+08:00"`，以及 Java 认识的短 ID `"PST"`。拒绝未知 ID `"Nowhere/City"` 和数字 `1`。 |
| `Locale` | `string` | BCP 47 标签，`"zh-CN"`、`"zh-Hans-CN"`、`"en-US-POSIX"`；根语言环境写作 `""` | 读取 Java 的形式（Wow 9.x 写出的形式），`"zh_CN"` 读作 `"zh-CN"`，`"en_US"` 读作 `"en-US"`；只有一个子标签的文本按 BCP 47 标签读取，`"en"`，`"und"` 读作 `""`，即根语言环境。读取 9.x 带文字（script）或扩展的语言环境形式，读作写出它的那个语言环境：`"zh_CN_#Hans"` 读作 `"zh-Hans-CN"`，`"az__#Cyrl"` 读作 `"az-Cyrl"`，`"zh_TW_#Hant_x-java"` 读作 `"zh-Hant-TW-x-java"`，`"ja_JP_JP_#u-ca-japanese"` 读作 `"ja-JP-u-ca-japanese-x-lvariant-JP"`。拒绝没有任何语言环境会写出的这种形式的文本，`"zh_CN_#Hanss"`。拒绝只有一个子标签而不是标签的文本，`"not a tag!"`，以及数字 `1` 和布尔值 `true`。 |
| `Currency` | `string` | ISO 4217 代码，`"CNY"` | 拒绝空字符串 `""`（单凭 Jackson 会把它读作 null）、未知代码 `"XYZ"` 和小写代码 `"cny"`。 |

## Kotlin 值类 {#kotlin-value-classes}

你自己的 `@JvmInline value class` 按它所持有的值写出和读取，无论它在哪里：属性、列表的元素、映射的值、类型实参，或在另一个值类之中。写出时依据的是那个值声明的类型，所以多态的值保留它的类型 ID 和子类型的每个字段，容器保留其内容的类型：

```kotlin
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
sealed interface Payment

@JsonTypeName("card")
data class Card(val number: String) : Payment

data class Line(val sku: String, val quantity: Int)

@JvmInline
value class Tender(val payment: Payment)

@JvmInline
value class Lines(val all: List<Line>)
```

`Tender(Card("4111"))` 写作 `{"type":"card","number":"4111"}`，`Lines(listOf(Line("apple", 2)))` 写作 `[{"sku":"apple","quantity":2}]`。

- 值类本身是某个多态类型的子类型时，以它自己的类型 ID 写出，与它所持有的值的属性并列，所以那个值从不为 `null`。
- 值类本身就是集合或映射时（`value class Lines(val all: List<Line>) : List<Line> by all`），按它所持有的那一个写出，并读回为它自己。它所包含的与它所持有的不同时，例如自己写了 `iterator()`，写出时就被拒绝。
- 值类对自己的 JSON 的说明照常有效：`@JsonValue` 函数和它的 `@JsonCreator`，`@JsonSerialize` 和它的 `@JsonDeserialize`。
- `@JsonCreator` 得到的就是写出的内容：`@JsonValue` 函数给出的值，没有这个函数时则是值类所持有的值。没有这个函数时，请让它接收能读取每一个这种值的类型：对于 `Long`，不能是 `String`，也不能是范围更小的 `Int`。只标记一个，只有一个参数，并且除了值类自己的类型参数，不要给它别的类型参数。
- `@JsonValue` 函数给出的值只按它的类写出。它给出的 `Payment` 保留类型 ID，`Payment` 的数组也一样；它给出的 `List<Payment>`、`Map` 或 `Optional` 写出时会缺少类型 ID，所以被拒绝。请给出一个以该列表为属性的类。
- 值类的 `init` 块所要求的，对读到的值同样要求，不满足的 JSON 读不进来。
- 直接由另一个值类持有的值类（`value class Desk(val dept: Dept)`），按它所持有的值写出和读取：JVM 只持有那个值，所以它自己的 `init`、`@JsonValue`、`@JsonCreator`、`@JsonSerialize` 和 `@JsonDeserialize` 都不会被用到。请把它们放在外层的值类上。只有内层的值类被装箱时才会用到它们：它声明为可空，且包装基本类型或本身可以为 `null` 的值（`value class Count(val value: Int)` 的 `Count?`），或者它是类型参数的值。
- 类体中的属性（`var dept: Dept`）由它的 setter 或字段读取，在 JVM 上它们的类型就是值类所持有的值，被装箱的除外。它的 `init` 不会运行，所以不满足 `init` 的 JSON 也读得进来。`@JsonValue` 函数写出的内容不会照样读回，`@JsonCreator` 和 `@JsonDeserialize` 从不会被用到：构建拒绝在这里使用带有其中任何一个的值类，但主构造函数上的 `@JsonCreator` 除外，它没有增加任何东西。次构造函数上的 `@JsonCreator` 接收的类型与值类所持有的不同，在这里同样被拒绝。请由构造函数接收该属性，在那里它们全都有效；或者直接持有被包装的类型。
- 值读不回来的形状会让构建停下（见[Schema 内省与序列化规则](./schema-and-serialization#a-value-class-that-does-not-read-back)）。

### 值类中的 null {#a-null-within-a-value-class}

JSON 只有一个 `null`，外面没有任何东西指明值类。所以值类所持有的值本身可以为 `null` 或为空时，它与持有它的位置分不开。下列形状可以构建，但所列的值不受支持。其中有 `value class Perhaps(val payment: Payment?)` 和 `value class Box<T>(val value: T)`。

读回为另一个值：

- `Perhaps(null)` 作为可空属性 `Perhaps?` 的值：读回为 `null`。`Box<String?>?` 的 `Box(null)` 也一样。
- `Optional.of(Perhaps(null))`：读回为空的 `Optional`。
- `value class Outer(val inner: Perhaps?)` 的 `Outer(Perhaps(null))`：读回为 `Outer(null)`。

写得出，读取时被拒绝，持有它的事件或快照从此读不了：

- `value class Outer(val inner: Perhaps)` 的 `Outer(Perhaps(null))`。
- `List<Perhaps>` 的元素 `Perhaps(null)`。
- `Box<String?>` 的 `Box(null)`。
- `value class Maybe(val payment: Optional<Payment>)` 的 `Maybe(Optional.empty())`。

请让值类持有不为 `null` 的值，并把属性声明为可空：`Tender?` 分得清有付款和没有付款。不可空的 `Perhaps` 作为属性持有时，保留它的 `null`。

作为多态类型子类型的值类要求更严，因为它的类型 ID 在 `null` 旁边无处可放。它持有的值可以为 `null`（`value class Ok(val item: Item?) : Outcome`）、是 `Optional`，或者是这样的值类时，构建会拒绝它。只有类型实参说明这一点时，例如 `Outcome<Item?>` 的 `Ok(null)`，写出时被拒绝。
