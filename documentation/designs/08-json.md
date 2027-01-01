# 08 JSON 与数字

存下的、发出的与答复里的 JSON 怎么写、怎么读，为什么读得这样严（§6），以及对外的命令结果与错误格式（§7）。有哪些结构、怎么演进，见[数据协议](08-data-protocols.md)。每种平台类型写成什么，见文档站的 [JSON 中的值](../docs/zh/reference/json-values.md)。

## 6. JSON

载荷一律是 JSON，MongoDB 上存成等值的 BSON；要换二进制，先量出收益。读写只有一份配置 `WowJson`，内核、后端、节点间的消息与 HTTP 都从它来，另建映射器的要逐个登记理由，守 `ArchitectureTest`。它的模块是固定的，不从类路径上找，也不用宿主的映射器：存下与发出的形状不能随宿主带了什么而变。Wow 自己的线上类型靠其中的 Kotlin 模块读回默认值，不为此写 `@JsonCreator`；`CommandWire` 的主构造函数私有，才写。

- **不认识的属性，看它在哪里。** 事件、状态、消息信封与本上下文存下的定时命令里的，忽略：新旧节点要读得了彼此写的；事件里略过的，会跟着算出的状态写明（[03](03-snapshots.md)）。查询里的拒绝：少看一个条件就会多给数据。命令体里的也拒绝：忽略它，命令就按少了一样的意思提交了。台账的 `wow.ledger.*` 由运行时执行，它的忽略。
- **命令体里不认识的属性是 `null`，看它从哪里来。** 从命令主题与节点间的转发来的，当作没有：那是较新的节点写的，丢了也不少什么；含 `@JsonUnwrapped` 成员、经构造函数读的对象同样按缺失处理。从端口来的，公开端口与别的服务同步调用的内部端口都算，照样拒绝：可能是拼错了名字，本想清空一个值。守 `UnknownNullBodiesTest`。
- **Wow 自己的枚举写成小写短横线**（`catch-up`），读也只认这一种。新的枚举要登记进 `WowEnums`，漏了就照 Jackson 写成常量名。领域的枚举照领域自己的写法，所以不设全局的命名策略。守 `WowJsonTest` `WireSpellingTest`。
- **键与值自己读不回的，构建时拒绝。** 多态子类型的 `@JsonValue` 又答多态值，或可能写出裸 `null` 的，类型 ID 没处放，连路由的应答也拒，声明 schema 不放行；状态、事件、命令与路由请求里映射键的 `@JsonKey` 写出后读不回同一个键的也拒（只写路由应答除外），无法抽样探测的构建告警。守 `JsonValueAndJsonKeyRoundTripRefusalsTest`。
- **嵌套容器里的 `null`，读不回的构建时拒绝。** Kotlin 模块只看构造参数第一层的类型，Jackson 又把这一个答案用到每一层，所以 `List<List<T?>>` 与 `Page<T?>` 写得出、读不回。这是读取方的事，只问 Jackson 建出的反序列化器，不看写法：属性或类自带序列化器的照查。只在读取方确实拒绝时才拒，类体的 `var` 读得回就放行；请求体里没人查的位置写在文档站。守 `NullContentsTest` `RequestNullElementsTest`。
- **过滤器会丢的值，提交前拒绝。** `@JsonInclude(CUSTOM)` 省略的值读回不同，日志就不是当时的决定。构建试不到的值由内核在追加前查，问的是 Jackson 自己，不模仿它的规则：整个值照存的样子写一遍，再关掉所有 `CUSTOM` 标注写一遍，两份文本相同就没有省略；不同就把存的那份读回，等于原值，或等于另一份读回的值，才放行。后一条不能少：时区的区域名、`Any` 里的类本来就读不回，不是过滤器丢的。负标度改成整数后再查一次，存的是改后的值。能证明没有过滤器的类只多查一次表，其余的每次提交多写一遍。重放不查，否则改了过滤器，旧历史就读不了。守 `CustomInclusionsTest` `CustomInclusionLossTest` `CustomInclusionCommitTest` `SameValuesTest`。

### 数字按原样往返，存不准就拒绝

金额差一分也是错，写进日志就改不回来。所以存储与线路上的数字保留每一位，也保留小数位数，`2.50` 不变成 `2.5`：没有类型的小数读成 `BigDecimal`；PostgreSQL 用 `jsonb`，只存不查的列（`headers`、定时规则与命令体）用 `text`；MongoDB 用 `Decimal128`，放不下超过 34 位有效数字的，这次写入就被拒绝。

- 没取：照 JSON 库的默认读成 `Double`，或用驱动的 `Document.parse`，位数多了悄悄丢；存不准时舍入，事实被改了却没人知道
- 守住：`WowJsonTest` `EventLogSpec` `SnapshotStoreSpec` `MongoLogAppenderTest`
- 来历：D105、D122

### 负标度写成整数，映射不保留键序

PostgreSQL 的 `jsonb` 不留指数，`1E+3` 读回是 `1000`；对象的键也按它自己的顺序给回。缓存的状态若留着原样，重启后同一条命令会做出不同的决定。所以负标度的 `BigDecimal` 写与读都是标度为 0 的整数（`WholeDecimals`），先数位数再展开；事件、状态与进程内构造的命令按 JSON 读回的样子参与决策，不含这种值就不多写一遍 JSON（`NegativeScales`）。查询的操作数不入库，保留指数。映射的键序声明为不保留，测试 DSL 按 `jsonb` 的顺序读回，靠键序的规格会失败；重建只凭事件，不经 JSON，否则差别被盖住。

- 没取：在 `jsonb` 旁再存一列文本，每行多存一份，换来的只是键序
- 守住：`NegativeScaleTest` `QueryBodiesTest` `PostgresJsonbFormTest` `MapOrderSpecTest`
- 来历：#10418

### 读 JSON 从严：会悄悄改值的写法一律拒绝

Jackson 默认把 `1.5` 读成整数 `1`，丢掉 `LocalDate` 后面的时间，把未知时区读成 GMT，谁也不知道。所以换了 JSON 类型的标量、读了会丢东西的写法都拒绝（`StrictReads`）；Wow 写过的都读得回，9.0 以前写成数字与数组的时间也在内。

- 没取：沿用 Jackson 的默认值，出了问题再收紧。发布以后，放宽是加法，收紧是破坏
- 守住：`StrictReadsTest` `:runtime CommandBodiesTest`
- 来历：D442、#6488、#6501

### JSON 在验证过的每个 Jackson 次版本上答案相同，其余的不启动

存下的事件与状态靠 Jackson 读回，次版本之间读法会变。Spring Boot 带来的是一个次版本，接了 springdoc 的 Gradle 应用却会解析到更新的一个，用户未必知道。所以两个都支持，编解码的测试在两边各跑一遍；两边读法不同的，都按更严的那个答。没验证过的次版本，或几个模块不在同一次版本，构建与启动时都拒绝，并说改哪里。

- 没取：只认 Spring Boot 带来的那个，接了 springdoc 就起不来；不检查，可能悄悄读错存下的数据
- 守住：`testOnSpringdocJackson` `checkWowJackson` `:spring-boot JacksonVersionsTest`
- 来历：D463、#6657

### 值类按所持值的声明类型读写，读不回的在构建时拒绝

`@JvmInline value class` 写成它持有的值。Kotlin 模块只看值的运行时类和 JVM 擦除后的类，会丢多态子类型的字段，写进日志就找不回。所以 `ValueClasses` 按声明类型读写，自己就是集合或映射的也写成所持的那个，标量仍归 Kotlin 模块。运行时补不回的（JVM 没留的类型实参，类体属性绕过的读法，无处可放的类型 ID，读不了所写内容的 `@JsonCreator`），由 `UnreadValueClasses` 在生成 Manifest 时拒绝，声明 schema 也不放行。

- 没取：一律拒绝包着多态类型或自己就是集合的值类，合乎惯例的也起不来；只等 Kotlin 模块修，照样丢字段
- 守住：`ValueClassesTest` `ValueClassContainersTest` `ValueClassNestingTest` `UnreadValueClassesTest` `UnreadValueClassShapesTest` `ValueClassCreatorsTest` `ErasedValueClassesTest` `ValueClassReplaySpecTest`
- 来历：#11049

## 7. 命令结果

内核的结局只在进程内用。对外只有一个结构 `CommandResult`，说的是等待链上的一跳；两种客户端也用它。哪种结局对应哪个状态，见[线上协议](../docs/zh/reference/protocols.md)。

### 拒绝与失败答 problem+json，整个结果嵌在 `result` 下

通用的 HTTP 工具认得 RFC 9457；Wow 的客户端从 `result` 读出与成功时相同的结构。拒绝要带给程序看的数据，放在 `extensions`，写成同名的扩展成员，客户端不必去拆 `detail` 里的文字；与 problem 自己的成员重名的不写，并告警一次。

- 没取：把结果的字段摊平在 problem 里，`status` 与 RFC 9457 的整数状态码撞名
- 守住：`ProblemTest` `TypeScriptProblemMembersTest`
- 来历：D60、D101、D211
