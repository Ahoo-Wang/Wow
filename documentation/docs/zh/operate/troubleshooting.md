---
title: 故障排查
description: 症状、原因和处置；节点无法启动、命令超时或被拒绝、订阅停放聚合或落后、分区没有属主。
outline: deep
---

# 故障排查

每一节从你看到的现象出发，指出常见的原因，并说明该怎么做。节点给出的每个回答都带着一个错误码；全部错误码见[错误码](../reference/error-codes)。

## 节点无法启动 {#a-node-will-not-start}

宿主宁可拒绝启动，也不带着一个会悄悄做错事的设置运行。日志会指出原因：

| 日志说 | 原因 | 处置 |
| --- | --- | --- |
| 没有持久后端 | 没有 `DataSource` 或 `MongoClient` Bean，又不在开发 profile 中 | 设置 `spring.datasource.url`（类路径上要有 HikariCP）或 `spring.mongodb.uri`，给应用提供它的存储 Bean，或者有意设置 `wow.backend: memory` |
| 服务名不是节点能在内部端口上声明的名字 | `wow.service`（没有时为 `spring.application.name`）含有字母、数字、`.`、`_` 和 `-` 之外的字符，不以字母或数字开头，或者超过 253 个字符 | 重命名服务，每个节点以及对端的 `wow.callers` 里都一致 |
| Subscription group … has no checkpoint, while this store holds those of group … under another service's name | 服务曾以另一个名字在这个存储上运行，检查点和停放的聚合都存在那个名字下 | 以旧名字启动：`wow.service`（没有时为 `spring.application.name`）和构建里的 `wow { service }` 都用它；新服务使用自己的存储（[配置服务](./configuration#what-must-match-across-nodes)） |
| 未知的 Wow 配置键 | `wow` 之下拼错的键（无论根或变量怎样书写：`Wow.…`、`wow_…`）、更早版本的键，或不在类路径上的模块的键 | 修正这个键、按消息链接的迁移指南配置页改用现在的键，或加上那个模块（[配置服务](./configuration#keys-are-checked)） |
| 无法读取的 Wow 配置值 | 键接受不了、配置键检查之前也没有任何绑定遇到的值，例如在该写映射或嵌套设置的位置写的单个值，或只有应用的转换器才读得懂的值 | 按说明、按 Spring Boot 的读法写成该键接受的值：应用的转换器到不了 Wow 的设置；说明里指出设置这个值的属性源（[配置服务](./configuration#keys-are-checked)） |
| 被读错的 Wow 配置键 | 给映射添加了 Spring 视为同名的第二项的键或变量（与 `wow.stores.main-store` 并存的 `WOW_STORES_MAINSTORE_TYPE`），或 Kubernetes 为某个 Service 给出、被 Spring 读作键的变量 | 改写成说明里指出的变量或项；若是 Service 的变量，在 pod 上设置 `enableServiceLinks: false` 或给 Service 换个名字（[Kubernetes](./kubernetes#service-links)） |
| 值为空的项之下的 Wow 配置键 | 某个来源把映射的一项写成空值（`basket: {}`，或冒号后什么也没写的 `basket:`），Spring 按默认设置绑定它，不再从任何来源读取它之下的键 | 按说明处理：键能写出这一项的名字时，删除空值；变量写不出这个名字时（`ordering-service`），保留这一项，改为在应用的文件里给它一个自己的键，变量再以旧形式覆盖它（[配置服务](./configuration#keys-are-checked)） |
| `wow` 本身上没有任何东西读取的值 | 任何来源以键的形式给 `wow` 本身写的值（`wow: x`、`-Dwow=x`、`--wow=x`）；Wow 的设置是它之下的键，变量 `WOW` 从不被拒绝 | 删除 `wow` 上的值（[配置服务](./configuration#keys-are-checked)） |
| 值为空的 Wow 配置分组 | 被写成空值的设置分组（冒号后什么也没写的 `wow.cluster:`），没有任何东西读取它，而它可能让所有来源中这个分组的键都不被读取 | 删除这个空值，设置这个分组的键（[配置服务](./configuration#keys-are-checked)） |
| Failed to bind properties under 'wow.…' | 宿主的某个设置接受不了的值，Spring Boot 在绑定宿主的设置时、配置键检查之前就拒绝了它：`wow.peers.ordering.timeout: soon`，或名为 `wow-internal` 的 Service 给出的 `WOW_INTERNAL_PORT=tcp://…` | 写成该属性接受的值；来源是某个 Service 的变量时，在 pod 上设置 `enableServiceLinks: false` 或给 Service 换个名字 |
| 节点不提供的订阅、聚合或上下文 | `wow.subscriptions`、`wow.aggregates` 或 `wow.contexts` 下有一个什么都不匹配的名字 | 修正名字，或删除这一项 |
| 没有命令传输 | 某个 Saga 向另一个上下文发命令，而节点既没有 Kafka 也没有内存主题 | 设置 `wow.kafka.bootstrap-servers`，或在开发中运行，主题保存在它的 JVM 里（`wow.transport`） |
| 缺少主题，或命令主题的分区数不对 | `wow.kafka.ddl: validate`，而运维人员没有按日志的需要创建主题 | 创建主题：命令主题的分区数恰好是 `wow.log.partitions`（[Kafka](./kafka#creating-topics)） |
| 另一种格式的结构 | 一张以本版本 Wow 不读取的格式记录的表 | 用写下它的那个 Wow 版本打开它，或者从空的存储开始；绝不要编辑 `wow_format` |
| The log of `<type>` is on the store …, but the store … holds its commits | 在类型第一次提交之后改了 `wow.log.store` 或类型自己的 `log.store`：节点会读取空日志，并开始第二份历史 | 重新指定保存这些提交的存储（[多个数据库](./postgresql#several-databases)） |
| The store … cannot say whether it holds commits of `<type>` | 节点启动时会问其他每个能保存日志的存储，只保存快照的也会被问到：它的账号读不了日志的登记表，或者它没有应答 | 给账号授予日志写明的权限（[PostgreSQL](./postgresql#manage-the-schema)、[MongoDB](./mongodb#several-databases)）；没有应答时，异常的 cause 说明原因，恢复这个存储后再启动 |
| 契约与其 api 模块的类型版本不一致 | 一个上下文的契约所列的类，类路径上只有一部分：一个版本的契约配上另一个版本的类型，Maven 构建分别解析两者时就可能这样 | 依赖 api 模块的同一个版本，它的 jar 与分类器 `contract` 一起（[构建因契约失败](#a-build-fails-over-contracts)） |
| The Manifest fragments could not be read: fragment … refers to schemas it does not hold | 类路径上节点自己的某个片段指名了它自己的 `$defs` 没有的 schema，即使另一个片段持有它：最常见的是由较早版本的 Wow Gradle 插件补全的片段，它可能缺少订阅按类型接收的对端事件的 schema，或者它所定时的命令的 schema；其次是不由构建写出的片段，手写的，或者构建之后被改过的。构建同样会拒绝这样的片段。对端的契约不受此约束 | 用这个版本的 Wow Gradle 插件（`me.ahoo.wow`）重新构建该模块，它会写出片段所指名的每个 schema；或者给手写的片段补上它指名的 schema（[Manifest](../guide/manifest)） |
| The Manifest fragments could not be read: fragment … is not a Manifest: … is not a schema reference | 节点自己的某个片段没有以 `#/$defs/<key>` 的形式指名状态、命令或事件的 schema（写成了裸名字、另一个文档的指针或者 URL），而构建从不这样写 | 用 Wow Gradle 插件生成这个片段，或者把每个这样的 schema 写成 `#/$defs/<key>`，`<key>` 是它的 schema 在片段 `$defs` 中的键 |
| The Manifest and the aggregate models disagree: … | 节点由各模块片段合并出的 Manifest 对某个聚合的说法与其模块构建的模型不同：归属、id 来源、访问属性或退役的事件，或某个命令、事件的名称、旧名称、创建方式、挂载、内部标记（`@InternalCommand`）或 id 属性（`@AggregateId`），每一行指明聚合以及两边各自的说法。Wow Gradle 插件由同一模块的类生成的片段与这些类一致，所以这份片段不属于这些类：它是手写的、构建之后被改过的，或由这些类的另一次构建生成的，例如过期的输出，或针对它所指名的命令类所在模块的另一个版本构建的领域模块（内部标记取自节点加载的类） | 用模块的类重新生成片段（`generateWowManifestFragment`，对该模块做一次干净构建），或让手写的片段写出类所说的内容（[Manifest 与兼容](../guide/manifest#the-start-holds-the-manifest-to-the-models)） |

## 命令超时 {#commands-time-out}

`wow.wait.timeout`（504）表示等待用完了时间，而不是命令失败：**命令可能已经提交**。problem 会指出到达的最后一个阶段。

- **用同一个请求 ID** 再发一次：确实已经提交的命令会被当作重复请求回答，带着它原来的结果。
- 等待较后的阶段（`HANDLED`、Saga 的那一跳、`SNAPSHOT`）也就是在等待订阅。链上有被停放或落后的订阅时，等待就会超时（[等待结果](../concepts/waits)）。

`wow.command.decide-timeout`（504）是另一种应答：命令的决策运行超过了 `wow.executor.decide-timeout`（2 分钟），或存储停止了它的某条语句，或它发出的查询用完了时间，或它用 `withTimeout` 限定的调用没有按时应答。**什么都没有提交**；节点记一行 WARN，写明命令和原因。找出决策函数在等待的调用；决策本就需要运行更久的聚合类型调高自己的 `wow.aggregates.[<context>.<aggregate>].decide-timeout`（[聚合](../guide/aggregates)）。
- `wow.command.unknown`（503）表示不知道命令是否已提交，或对 `SHARDED` 任务的命令只有部分分区实例接受了它：转发给属主的命令没有及时得到回答、命令主题没有确认它、存储没有给出追加的结果，或者版本较新的节点或服务回答了本节点不认识的状态（这时 problem 的 `detail` 会说明，要做的是完成升级）；用同一个请求 ID 重试是安全的（对 `SHARDED` 任务，problem 还会带上 `taken` 与 `total` 两个计数及未接受实例的原因：拒绝了该命令的实例在原因解决之前仍会给出同样的拒绝）。在访问策略之下移交过聚合的命令，如果移交之前的状态重放不出来（超过 10,000 次提交，或其中有一次读不出来），它的重试每次都这样回答：命令确实已提交，但无法判定能不能告诉这个调用方。节点日志会写明原因。这样的命令从命令主题上再次读到时，会把它的聚合停放在 `wow.commands` 之下，重试该条目只会再次停放：先在事件日志中确认这个请求已提交，再跳过该条目，不会丢掉任何东西。

## 命令被拒绝 {#commands-are-refused}

| 错误码 | 原因 | 处置 |
| --- | --- | --- |
| `wow.command.busy`（429） | 节点或聚合的在途命令太多，或者分区的属主上来自本节点的在途转发太多（`wow.outcome=busy` 的 `wow.command.forward.failures`） | 在 `Retry-After` 之后重试；持续出现就增加节点（[伸缩与容量](./scaling#limits-a-node-enforces)） |
| `wow.aggregate.version-mismatch`（409，带 `If-Match` 时为 412） | 聚合不处于客户端期望的版本 | 重新读取，再决定是否重试 |
| `wow.command.contended`（409） | 并发的写者一再抢先拿到版本 | 用同一个请求 ID 重试 |
| `wow.command.request-id-reused`（409） | 这个请求 ID 已被另一条命令使用：另一种命令类型，或同类型的另一个聚合（MongoDB 上限于同一分区：在另一个分区复用的请求 ID 识别不到，会提交）。`CommandTransformer` 接手的请求，只要命令类型与指明的聚合（或都没有指明）和第一次相同，就不算复用，不论命令体里写了什么、转换器现在把它变成什么：以第一次的提交应答，标记为重复 | 给每条命令自己的请求 ID |
| `wow.command.request-voided`（409） | 请求的键预留在提交前过期，接手这个键的另一个聚合作废了这个请求：这个请求的任何尝试都不会再提交。同一个请求 ID 发给调用方自己选定的两个聚合 ID，也会这样作废自己 | 用新的请求 ID 重新发送命令，每条命令一个 |
| `wow.aggregate.forbidden`（403） | 创建命令指明了属于与调用方不同的所有者或空间的聚合：已存在的聚合，或 ID 是另一个所有者的聚合。对这样的聚合的其他命令得到 `wow.aggregate.not-found`（404），如同它不存在。在访问策略下：调用方能读取这个聚合但不能修改它，或者命令会把聚合创建到、或把它的访问属性改到调用方够不着的地方 | 检查调用方的作用域与命令指明的 ID（[内核检查什么](../guide/ownership#what-the-kernel-checks)），或者策略的 `write` 与调用方的声明（[策略在哪里生效](../guide/ownership#where-a-policy-applies)） |
| `wow.auth.forbidden`（403） | 授权器拒绝调用方执行这条命令 | 检查调用方的角色或策略 |
| `wow.call.command-forbidden`（403） | 某个服务调用了它在 `wow.callers` 下的那一项没有列出的命令 | 在目标服务上为这个服务列出这条命令 |
| `wow.storage.unavailable`（503） | 访问不到某个存储 | 检查数据库；用同一个请求 ID 重试 |
| `wow.node.standby`（503） | 节点正为迁移切换处于待机 | 在切换时激活它（[部署模型](./topology#standby-for-a-migrations-cut-over)） |
| `wow.node.starting`（503） | 节点正在启动：主机先打开它的内部端口，节点在准备好加入集群之前拒绝命令，即启动确定它是否待机、建好存储的模式并准备好主题之前 | 无需处理：调用方会再次发送，Wow 的客户端会发给另一个节点。如果一直如此，说明节点的启动卡住了：查看它的日志 |
| `wow.command.failed`（500，"stored event '…' at revision … could not be read"） | 重建聚合状态时无法解码或升级历史事件（例如字段改名或收窄类型而未添加 `@Upgrade`，或事件类与已存储的历史不再兼容） | 为消息指明的事件修订版本补充 `@Upgrade`（或恢复与历史事件 schema 的兼容），部署后重试命令；该命令未提交任何内容（[事件演进](../guide/event-evolution)） |

## 订阅停放聚合 {#a-subscription-parks-aggregates}

`wow.subscription.parked.aggregates` 大于零，ops 控制台会列出这些聚合。每个条目都带着错误，以及订阅停下时的版本。

- 先修复原因：部署修正后的处理函数，或者让它调用的外部系统恢复。
- 然后重试这些聚合：订阅从每个聚合停下的地方重新读取它的流（[ops 服务与控制台](./ops-console)）。
- Saga 派生的命令被拒绝，只要 Saga 没有对应的 `@OnRejected` 处理函数，或者处理函数不接受这个错误码，无论命令属于哪个上下文，都会把 Saga 的源聚合停放在派生处理函数的订阅下，使重试能够重新派生这条命令。仍然停放在回执订阅 `wow.receipts.<context>` 下的拒绝（补偿命令的拒绝，或派生处理函数已移除、不再接收源聚合、所读来源不能按版本重读的拒绝）会标记为不可恢复，等待运维跳过或新版本处理。Saga 调用的命令被拒绝时，只要 Saga 没有对应的处理函数，无论命令属于哪个上下文，都会停放聚合（[失败与重试](../guide/failures)）。
- 另一个上下文事件的类型化处理函数，会停放它读不了的修订号的记录；原因写明记录的修订号、契约的修订号，以及事件的类能读的最早修订号。更新的修订号，在消费者换上生产者的新契约并重试这个条目后读取。低于类能读范围的较早修订号，在消费者换上其事件类带着从那个修订号起的升级函数的契约并重试后读取；否则跳过这个条目，或者用接收整个事件流的处理函数读取这个事件（[发布与消费事件流](../guide/published-streams#events-the-subscriber-has-no-class-for)）。类上的升级函数抛出异常也会停放这条记录，原因写明类和修订号：在生产者的 api 中修好升级函数，换上它，然后重试。
- 命令接收处 `wow.commands`（只接收台账操作的节点是 `wow.ledger.commands`）停放代理仍在应答、节点却写不了回执的命令。原因写明该回执主题，以及节点的管理端对它的说法：`receipts topic '…' is missing while the broker answers`，那就创建它；或 `does not take writes of this node while the broker answers`，那就授予节点的主体在其上的 `Write` 权限，或等它的分区重新接受写入（没有 leader 或同步副本太少的分区在节点看来是一样的）。然后重试这条命令，或交给它的自动重试。重试会重新处理这条命令。被拒绝的命令会重新决策：在它的后续命令被挡住时的状态上再次被拒绝，并发出回执；除非其间有提交经别的途径到达该聚合，那时它按所见的状态决策，可能提交，而只有记录要求了提交回执时才会发出回执。已提交的命令按重复请求应答，并发出回执。跳过它就丢掉了回执，发送方上下文的 Saga 永远得不到这条命令的消息（[Kafka](./kafka#topics)）。另一个服务转发来的调用方请求，如果本服务的授权器一直对它出错，也会在这里停放（`AuthorizerFailedException`，后面是它的原因）：修好授权器，或让它返回拒绝而不是抛出异常，然后重试这条命令，它会再次被询问（[安全](./security)）。

### 某次提交丢了它预留的键 {#a-commit-lost-its-reserved-key}

一个聚合的某次提交预留了某个[唯一键](../guide/unique-keys)，现在这个键却已不归它，而它从未释放过：内置的 `wow.reservation` 订阅会立刻停放这个聚合，并标记为不可恢复。预留过期不会造成这种情况；`wow_reservation__…` 的某一行被手工改动或删除，则有可能。这个条目的其他键会先处理完。原因写明键的命名空间、这个聚合，以及现在持有这个键的聚合，或者说明没有聚合持有它，但从不写出键：从聚合的状态里读出这个值。重试本身拿不回键。由你决定这个值归哪个聚合：

- **归另一个，或者都不归：** 给停放的聚合发一条命令，让它的决定释放这个键，例如重命名，然后重试这个条目。此后已释放的键不再算丢失。
- **归停放的这个：** 有另一个聚合持有这个键时，先让那个聚合释放它。然后先跳过这个停放的条目，再给停放的聚合发一条重新预留这个键的命令，这样 `wow.reservation` 会把这次新提交确认为 `conf`（如果先预留再跳过，新提交也会一起被跳过，键只能靠它的 hold 护着）。

## 部署之后订阅重新开始了 {#a-subscription-starts-over-after-a-deploy}

发布之后，Saga 或反应器跳过了事件，或者投影从头重建，而节点启动时记录了某个订阅组 `has checkpoints of subscriptions it no longer has`。某个处理器或处理函数改了名，或移到了另一个上下文：它的名字就是它的身份，所以它是一个新订阅，按新订阅的方式开始。用 `@Name` 钉住旧名字再部署一次；订阅就会从旧的检查点继续（[改名与回卷](./ops-console#rename-and-rewind)）。新名字在此期间处理过的内容仍算已处理。

## 订阅对每个聚合都停下了 {#a-subscription-stops-for-every-aggregate}

`wow.subscription.paused.partitions` 大于零：订阅把一次失败判定为每个聚合都依赖的东西（某个存储或下游服务）发生了故障，于是暂停这个分区，直到它恢复。期间不会停放任何东西。从订阅的日志中找出是什么不可用；分区会自行恢复。探测失败而没有失败被分类为系统性的暂停（例如日志说明因 3 个聚合失败而暂停的），在 1 分钟内没有处理成功时结束（`wow.subscription.systemic.max-inferred-pause`）：失败的聚合随后被计入失败并停放，处理函数的缺陷因此会出现在失败台账中。

## 订阅在某个分区停滞 {#a-subscription-is-stalled-in-a-partition}

`wow.subscription.stalled` 大于 0，订阅的健康状态在 `stalled` 下列出该分区：它的某次尝试已运行 `wow.subscription.stalled-after`（1 分钟）及以上。节点记一条 WARN，写明订阅、分区与聚合，恢复时再记一条。分区的检查点在等这次尝试，排在它后面的条目达到 `wow.subscription.max-in-flight` 时分区不再取新条目。它的超时（默认 5 分钟）会结束它，重试用尽后停放它的聚合；每次尝试各自报告，所以两次尝试之间信号会清除。不会结束的尝试（吞掉中断、或没有超时的处理函数）一直停滞：按日志写明的聚合去找它等待的调用。确实需要运行更久的处理函数或任务同时调高它的 stalled-after 与超时（[失败与重试](../guide/failures)）。

## 订阅落后 {#a-subscription-falls-behind}

`wow.subscription.backlog` 持续增长，subscriptions 健康组件处于降级。处理函数比日志增长得慢：缓慢的外部调用、写入一个需要索引的存储，或者下游在施加背压（`wow.subscription.throttled.partitions` 大于零）。先加快处理函数，再增加节点来分散它的分区（[伸缩与容量](./scaling#subscriptions)）。

健康项列在 `failing` 下的分区完全没有在读：原因见订阅的日志，某次读取成功后它自行继续。带 `remedy` 的分区在等你动手，例如比日志的恢复活得更久的状态视图缓存，它的键必须删除（[恢复之后](../guide/extensions/cocache#after-a-restore)）。

健康项列在 `waiting` 下的日志分区已落后于日志头部且无在途条目满一分钟：尾读停在缺失的序号，或未记入 `wow_log_aggregate` 的日志表或集合上。查看节点写明分区与序号的警告（[尾随停在没有块持有的序号上](./mongodb#a-tail-that-waits-at-a-sequence-no-block-holds)、[管理 schema](./postgresql#manage-the-schema)）。

## 分区没有属主 {#a-partition-has-no-owner}

ownership 健康组件为 `DOWN`，或者在某个节点离开期间，某些聚合的命令变慢了。宕掉的节点的租约在 `wow.cluster.lease-ttl`（10 秒）后过期，然后分区会移动。如果没有移动：

- 节点之间访问不到彼此的内部端口：检查网络策略和 `wow.node.address`，即每个节点公布的地址。开发 profile 中的节点绑定并公布 `127.0.0.1`，除非 `wow.internal.host` 指定了别的地址。
- 租约存储不可用：ownership 健康组件的 `leaseStore` 详情会说明这一点，节点在它恢复应答之前暂缓获取（[租约存储失败](#the-lease-store-fails)）。

## 租约存储失败 {#the-lease-store-fails}

租约存储失败期间，节点暂缓它在这个存储上的租约获取（[租约存储失败时](./topology#while-the-lease-store-fails)），并以 `WARN` 记录一次：

```text
node-1 holds back its lease acquisitions in shop-service on its lease store: renewing 21 leases of shop-service/shop for 7s failed. It asks one again within 1s, then one at a time until the store answers.
```

日志写明最先失败的是什么：一次获取、一次续约、一次心跳，或者超过余量仍未续上的租约（如上）。其间租约失效的每个分区都会记录为已停止（"has not renewed the lease of partition … it stops the partition"），节点继续一次请求一个获取。存储应答了这一次获取（探测）后，它以 `INFO` 记录：

```text
node-1 acquires leases in shop-service again: its probe, an acquisition of partition 2 of shop-service/shop, was answered, 117.6s after its lease store first failed (8 failed calls).
```

并在下一次调和中接手缺失的分区。节点没有缺失分区时单次失败的续约或心跳，以同一行结束，写明那次调用（"a heartbeat succeeded"）。这两行之间要查的是存储，而不是 Wow：在 MongoDB 上，带仲裁节点、又失去一个数据节点的副本集无法确认多数派写入（[生产环境中的 MongoDB](./mongodb#in-production)），节点在启动时已对此发出警告（"connects to a replica set with an arbiter"）；在 PostgreSQL 上，查主库或到主库的网络。

## 另一个上下文的主题 {#a-topic-of-another-context}

| 症状 | 原因 | 处置 |
| --- | --- | --- |
| 节点启动后一直未就绪 | 它读取的某个主题仍在加入它的租约组 | 等待；或者设置 `wow.health.topics.required: false` |
| `wow.subscription.offset.gaps` 大于零 | 保留策略删除了某个订阅尚未读取的偏移量 | 提高主题的保留期；决定 `wow.kafka.offset-gap` 怎么设（[Kafka](./kafka#reading-other-contexts-streams)） |
| `wow.subscription.undecodable.messages` 大于零 | 这个版本无法解码的消息 | 升级读取方服务的 api，或者是写入方发送了未知的格式 |
| 某个主题的订阅停住，日志说有一条记录不是 Wow 信封 | 有别的生产者在写这个主题，例如共用 broker 的 9.x | 用 `wow.kafka.topics.prefix` 给服务各自的主题（[Kafka](./kafka#reading-other-contexts-streams)） |

## 构建因契约失败 {#a-build-fails-over-contracts}

服务或领域模块的构建可能因 api 模块的契约而停下（[一份契约](../concepts/contract#contracts-between-services)）：

- **经由两份契约的任务环。** 两个领域模块各自用到对方的生成代码（`<State>View`、`<Context>Contract`），于是各自需要对方的契约，而契约要先编译对方才得到。Gradle 在任何任务运行之前报告它：

  ```text
  Circular dependency between the following tasks:
  :a-api:assembleWowContract
  \--- :a-domain:generateWowContract
       +--- :a-domain:generateWowManifestFragment
       |    +--- :a-domain:compileJava
       |    |    +--- :a-domain:compileKotlin
       |    |    |    +--- :a-domain:kspKotlin
       |    |    |    |    \--- :b-api:wowContractJar
       |    |    |    |         +--- :b-api:assembleWowContract
       |    |    |    |         |    \--- :b-domain:generateWowContract
       |    |    |    |         |         +--- :a-api:wowContractJar
       |    |    |    |         |         |    +--- :a-api:assembleWowContract (*)
  ```

  要在代码里解决：让一方不通过对方的视图读取对方的状态，改用事件或查询。只用另一个上下文的类型（它的命令、事件和值）永远不会成环。
- **"…which no peer contract on the class path lists as an event: it is in `<module>`, whose api module carries no contract listing it."** 这个事件的 api 模块发布时没有带契约：只含类型的发布（`-Pwow.contract.publish=false`，环的第一次发布），或者没有声明 `wowContract` 的 api 模块。改为依赖该模块的完整发布。
- **"Unable to find a variant of '`<group>:<artifactId>:<version>`' with the requested capability: feature 'contract'"，并列出提供 `<group>:<项目名>-contract` 的变体。** 这个 api 模块由 10.0.0-beta.8 的插件以不同于项目名的 artifactId 发布，而那个插件只按项目名提供契约。用之后的插件重新发布这个模块。在此之前，请求它提供的名字：`capabilities { requireCapability("<group>:<项目名>-contract") }`；Maven 构建添加分类器 `contract`，不受此影响。
- **"No Manifest fragment and no model provider: the module declares 0 @BoundedContext that KSP handed the processor…"** 一个含聚合或处理器的领域模块编译时，编译器找不到可用的限界上下文。要么模块确实没有：在模块里声明一个 `@BoundedContext`，或设置 KSP 选项 `wow.context`（`wow { context = "…" }`）。要么模块声明了一个，但 KSP 没有把它交给处理器，因为 KSP 的增量缓存描述的是别的源码，例如源码集的根移动之后（分阶段迁移切回 `src/` 时）：对该模块做一次干净构建，或重新运行它的 KSP 任务（`--rerun`）。若声明了两个或更多 `@BoundedContext`，消息会说明这一点，并要求用 `wow.context` 指定其中一个。
- **"…in a build run with -Pwow.contract.publish=false…"** 这个属性只发布 api 模块的类型，而服务需要它们的契约。去掉这个属性构建服务。
- **"…the contract and the types of its api module are of different versions."** 一个上下文的契约所列的类，类路径上只有一部分。消费方可以持有一个上下文的契约而没有它的任何类，通过 JSON 访问它；但不可以只持有其中一部分类。依赖该模块的同一个版本，它的 jar 与分类器 `contract` 一起。

## 查询被拒绝或很慢 {#queries-are-refused-or-slow}

查询模型在每个节点上只读取一次存储的索引和映射，即它的 schema 第一次编译时，并一直保留到节点重启。所以在部署之外对存储做的改变，例如手工添加或删除文本索引，或者就地修改 Elasticsearch 的映射或 `max_result_window`，要等节点重启后才生效。在那之前，存储已不再支持的搜索会在存储里失败，而这次改变新增的能力仍会被拒绝。

`wow.query.busy`（429）表示达到了存储的查询上限；存储的追加处于压力之下时，这个上限会自适应地降低。`wow.query.timeout`（504）表示查询运行的时间超出了它的预算：收窄它，而不是再运行一次。给查询一个单独的连接池或只读副本（[PostgreSQL](./postgresql#size-the-pools)）。

按版本或时刻读取状态、或读取轨迹时，返回 `wow.query.invalid`（400）且 violation 为 `replay-too-long`，表示要读的状态离得比 `wow.query.state.max-replay`（10,000）允许的提交数更远：较旧的状态要从第一个版本开始重放。改经事件查询读取聚合的事件，它没有这个上限；或者，如果部署需要读到那么早的状态，就调高上限（[读取状态](../guide/reading-state#replaying-is-bounded)）。

状态读取或轨迹返回 `500`，而节点日志里有 `NonContiguousHistoryException`、`The history of … is not contiguous: expected version 2, got 3.`，说明事件日志丢了这个聚合的某个版本，或同一版本有两条。命令和需要该聚合状态的订阅，只要得重放缺失的版本，也同样失败，订阅会把该聚合停放。用不到缺失历史的照常，例如从缺口之后的快照读取或执行命令。事件只会追加，所以要查清是什么删除或还原了事件日志的行，停下所有节点，恢复一份完整的备份（[恢复数据库](./backup#restore-a-database)）；在此之前，不会越过缺口读取。

## CoSec 网关偶尔拒绝有效的令牌 {#a-cosec-gateway-refuses-a-valid-token-now-and-then}

时有时无的 `401`、代码为 `TOKEN_INVALID`，每一百次调用里最多几次，而令牌本身有效：这是令牌签发方的时钟比网关的快。每一次这样的拒绝都恰好落在某一秒结束之前。CoSec 网关拒绝 `iat`（签发时间）在它未来的令牌，没有任何容差，也没有可以设置容差的配置，所以几毫秒的偏差就够了。在一次演练中，签发方与网关的时钟相差约 3 毫秒，有 30 次调用这样被拒绝，每次都在 x.988 到 x.999 秒。在网关接受时钟偏差之前（Ahoo-Wang/CoSec#1666），签发令牌时把时间往前放一点，让 `iat` 比当前早 30 秒，并保持时钟同步。
