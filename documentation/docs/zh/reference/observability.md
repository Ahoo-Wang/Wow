---
title: 指标、Span 与健康
description: Wow 节点记录的每个指标及其类型和标签，每个 Span 及其属性，以及节点健康状态的各个组件。
---

# 指标、Span 与健康

Wow 节点向监控报告的每个名字。类路径上有 `wow-observability` 时，指标进入应用的 Micrometer 注册表，Span 进入它的 `OpenTelemetry`；健康状态通过 Spring Boot Actuator 报告。[健康、指标与追踪](../operate/observability)说明怎样接入它们，以及对什么设置告警。一个测试让本页的每个名字与报告它的代码保持一致。9.x 的名字与这些名字的对照见[指标与 Span](../migrate/metrics)。

## 指标 {#metrics}

标签写作 `name=value`；没有写值的标签，取其名字所说明的值。每个指标恰好带它那一行列出的标签；取值由框架命名的标签会列出全部取值，均为小写。标签与 Span 的属性同名（`wow.*`，有语义约定时用约定的名字：`error.type`、`messaging.destination.name`），取值有界：指标从不带聚合 ID、请求 ID 这类标识。分区标签 `wow.partition` 只出现在订阅位置的三个 Gauge 上。组按它的各部分命名，与存储保存它们的方式一样：`wow.group` 是它在服务内的名字（上下文的日志为 `<context>`，另一个上下文的主题为 `topic:<topic>`，上下文的命令摄入为 `intake:<context>`；服务就是资源的 `service.name`）；订阅的指标带 `wow.incarnation`，即它的组所读主题的 id，不读任何主题的组（如日志的组）为空。

### 命令 {#commands}

| 指标 | 类型 | 标签 | 度量 |
| --- | --- | --- | --- |
| `wow.command.duration` | Timer | `wow.context`, `wow.aggregate.name`, `wow.outcome` | 命令的执行，从接手它到得出结果：`committed`、`rejected`、`duplicate`（此前已提交）、`unchanged`、`contended`、`unknown`、`ok`（未指明结果）、`error`、`cancelled` |
| `wow.command.refusals` | Counter | `wow.context`, `wow.aggregate.name`, `error.type` | 在内核接手之前就结束的命令，按 problem 错误码 |
| `wow.command.rejections` | Counter | `wow.context`, `wow.aggregate.name`, `error.type` | 被聚合的决策拒绝的命令（带或不带事件），按拒绝的错误码 |
| `wow.command.hook.failures` | Counter | `wow.context`, `wow.aggregate.name`, `wow.kind` | 决定函数注册的 `onAppendFailure` 补偿（`wow.kind=compensation`）与 `afterAppend` 动作（`wow.kind=after-append`）的失败次数；每个动作只尝试一次，每次失败都在此计数，非致命失败要么附加到它撤销的异常上，要么记录包含命令 ID、命令类型、聚合与原因的日志（框架自身的预留键钩子不计入） |
| `wow.command.forward.failures` | Counter | `wow.context`, `wow.outcome` | 转发给分区所有者却没有得到结论的命令：`local`（在本地运行，从未到达所有者）、`busy`（所有者在途的转发已达上限；以繁忙拒绝，在哪里都不执行，所以也计入 `wow.command.refusals`）、`unknown`（可能已到达） |
| `wow.command.route.lookups` | Counter | `wow.context`, `wow.outcome` | 路由中没有所有者的命令，按重新读取一次租约组路由的结果：`owner`（片刻前取得分区的所有者；命令发给它）、`none`（还没有所有者；在本地不持租约运行）、`failed`（读取失败或超时，或之前有一次失败且路由此后尚未重新读取成功；在本地不持租约运行）。无论结果如何，读取结束时等待已经超时的命令改为被撤回，以等待超时作答，没有执行 |
| `wow.command.route.reads` | Counter | `wow.context` | 为这类命令读取租约组路由的次数：同一时刻最多一次、每 100 毫秒最多一次，每次限时 200 毫秒 |
| `wow.command.topic.mismatches` | Counter | `messaging.destination.name` | 运行中的节点发现命令主题的分区数与所属上下文的日志不同的检查次数：在主题恢复之前，每次分区刷新计一次 |
| `wow.wait.timeouts` | Counter | `wow.context`, `wow.aggregate.name`, `wow.stage` | 超时的等待，按它到达的最后阶段：`accepted`、`committed`、`handled`、`unknown` |
| `wow.wait.signal.drops` | Counter | `wow.reason` | 发往其他节点、未发送就被丢弃的等待信号：`queue-full`、`closed`、`expired`、`refused`、`failed` |
| `wow.executor.in_flight` | Gauge | `wow.context` | 上下文执行器中在途的命令 |
| `wow.executor.lanes` | Gauge | `wow.context` | 在执行器中有命令的聚合 |
| `wow.log.append_queue.depth` | Gauge | `wow.context` | 在日志追加队列中等待的提交 |
| `wow.log.tail.reads` | Counter | `wow.context`, `wow.reason` | 因为内存无法接续而读取存储的 tail：`start`、`gap`、`overflow`、`idle`（节点的探测点名了该分区：出现了它未见过的其他节点的块或预留）、`scheduled`（节点取得分区后约 2 秒内每秒探测一次，读取其他节点在路由指向它之前在该分区的提交），以及 `backstop`（每 10 秒一次的精确头部读取发现某个 tail 落后，而探测没有点名该分区；该 tail 读到条目时记录一条警告） |
| `wow.state_cache.lookups` | Counter | `wow.context`, `wow.outcome` | 状态缓存的查找：`hit`、`miss`（一次快照读取和一次 tail 读取） |
| `wow.state_cache.evictions` | Counter | `wow.context` | 从状态缓存逐出的状态 |
| `wow.state_cache.invalidations` | Counter | `wow.context` | 因落后于日志而从状态缓存丢弃的状态：分区属主读到了该聚合更新的流，是另一个节点在不持该分区租约时提交的 |
| `wow.shared_state.rebuilds` | Counter | `wow.context`, `wow.aggregate.name`, `wow.kind`, `wow.outcome` | 订阅从快照与日志重建共享状态的次数（上下文的视图已不再持有它）：重放超过日志的一页（512 个流）、经过重放闸门（日志存储的查询上限）时为 `gated`，否则为 `ungated`；`ran` 表示已运行，`refused` 表示被闸门拒绝，订阅按背压重试 |
| `wow.shared_state.rebuild.wait` | Timer | `wow.context`, `wow.aggregate.name`, `wow.outcome` | `gated` 的重建等待重放闸门许可的时长，按之后是 `ran` 还是 `refused` 区分 |
| `wow.store.fallbacks` | Counter | `wow.context`, `wow.capability`, `wow.reason` | 存储放弃某项可选能力、改用所有存储都支持的方式完成工作的次数。`wow.capability`：`snapshot-tail-read`（存储在一次往返中读出快照及其后的日志尾部）、`snapshot-load`（快照存储加载快照，此时改为从日志重放状态）。`wow.reason`：`failed`（该能力失败；第一次失败记为 warning 日志）、`unsupported`（存储没有这项能力）、`timed-out`（快照加载或一次往返的读取在 `wow.snapshot.load-timeout` 内没有应答而被放弃：存储宕机，或者在存储仍有应答时持续出现，说明这个超时对它的负载太紧）、`skipped`（没有发出的快照加载：这个存储连续三次加载失败或超时，或者它的健康探测失败，于是立即重放状态，直到某次加载或探测再次应答） |
| `wow.snapshot.load.duration` | Timer | `wow.context`, `wow.aggregate.name`, `wow.outcome` | 缓存未命中时快照加载的耗时，按 `wow.outcome` 区分：`hit`、`discarded`（有快照，但本节点不从它开始：状态修订号或模式不同，或带着本节点不接受的 `without …` 标记，如缺少本节点会读的事件字段；重放了日志）、`miss`、`timed-out`（达到 `wow.snapshot.load-timeout`）、`skipped`（被存储故障闸门跳过）或 `failed` |
| `wow.snapshot.rejections` | Counter | `wow.context`, `wow.aggregate.name`, `wow.store`, `wow.reason` | 与聚合的日志对不上、因而节点不从它开始的快照，按原因区分：`undecodable`（内容无法解码）、`diverged`（到快照版本为止的日志历史，不是生成它时的那一段）、`ahead`（快照的版本超过了日志的最后一个版本）。快照存储与日志恢复到不同的时间点，就会留下这样的快照 |
| `wow.snapshot.incomplete` | Gauge | `wow.context`, `wow.aggregate.name`, `wow.store` | 本节点的重建最近一次尝试时，留给更新版本节点的不完整快照数：它们的事件带有本节点的类不认识的字段。尝试过同一张表的每个节点都会报告，所以取最大值，不要求和。表收尾后移除。字段不作标签：`maintenance` 健康至多列出 128 个（超过则为 `many`），节点日志至多 5 个。见[不完整快照导致快照表持续重建](../operate/troubleshooting#incomplete-snapshots-keep-a-table-rebuilding) |
| `wow.cluster.fence.notices` | Counter | `wow.group`, `wow.kind` | 本节点隔离的租约组（`wow.kind=fenced`）：它的调和在集群的调和超时内没有完成任何一步，于是退出成员表并放弃租约；以及恢复的租约组（`wow.kind=recovered`）。隔离会先在这里出现，然后存活检查才会重启节点：为它设置告警。见[部署模型](../operate/topology#a-node-stuck-in-its-reconcile) |
| `wow.peer.bypass.notices` | Counter | `wow.context`, `wow.kind` | 本节点的客户端绕开的对端节点（`wow.kind=bypassed`）：上下文的某个节点收下请求却没在请求的时限内答复，之后的请求改发给它的其他节点。以及它们的回归，按原因区分：答复了一个请求（`wow.kind=answered`）、对端名单重新读取后仍列着它（`wow.kind=relisted`）或不再列着它（`wow.kind=unlisted`）、名单的保留时长已过（`wow.kind=lapsed`）。长时间只被绕开不见回归，说明一个无声消失的节点仍在名单上。见[不再答复的对端节点](../operate/kubernetes#a-peer-node-that-stops-answering) |
| `wow.reservation.losses` | Counter | `wow.context` | 某次提交预留了、到内置的预留订阅来确认时却已不再持有的唯一键；每个都会停放它的聚合 |
| `wow.node.fatal.errors` | Counter | `wow.kind`, `error.type` | 节点自身工作遇到的 JVM 致命错误（`OutOfMemoryError`、`InternalError`），按遇到它的节点部分：`subscription`、`timer`、`executor`、`ownership`、`membership`、`append-queue`、`ledger`、`node`；以及错误的类。第一个使节点致命：其 liveness 与 readiness 一直为 down，直到进程结束（[致命错误](../operate/observability#fatal-errors)） |
| `wow.node.step.failures` | Counter | `wow.step`, `error.type` | 节点自身工作中失败、但节点没有因此停下的步骤，按步骤与异常类区分；每次失败涉及什么，见节点日志。启动时只报告、不拒绝启动的检查，`node` 健康组件也把它们保留在 `failedChecks` 下：`server-version`、`log-catalog`、`topic-durability`、`ledger-topic`、`fixed-tenants`、`unmodelled-log-types`。后台工作与停止过程的步骤：`partition-step`、`partition-halt`、`node-stop`、`shard-spread`、`tail-seal`、`lease-cleanup`、`peer-discovery`、`peer-manifest` |

### 订阅 {#subscriptions}

| 指标 | 类型 | 标签 | 度量 |
| --- | --- | --- | --- |
| `wow.subscription.lag` | Timer | `wow.group`, `wow.incarnation`, `wow.subscription` | 从提交到订阅处理它 |
| `wow.subscription.position` | Gauge | `wow.group`, `wow.incarnation`, `wow.subscription`, `wow.partition` | 订阅在其日志或主题中已处理到的位置 |
| `wow.subscription.backlog` | Gauge | `wow.group`, `wow.incarnation`, `wow.subscription`, `wow.partition` | 分区中该位置之后的条目。Sink 的积压持续增长，而没有分区暂停、限流或停滞时，它可能在等待自己的堆份额腾出空间；加大堆，份额随之变大（[Wow 推导的值](../operate/configuration#what-wow-derives)） |
| `wow.subscription.progress` | Gauge | `wow.group`, `wow.incarnation`, `wow.subscription`, `wow.partition` | 该位置与分区头部的比值，0 到 1：重建的进度 |
| `wow.subscription.stalled` | Gauge | `wow.group`, `wow.incarnation`, `wow.subscription`, `wow.partition` | 订阅在该分区中最早的一次尝试已运行的秒数，达到它的 stalled-after（[默认 1 分钟](./configuration#wow-subscription)）及以上时才计，否则为 0（命令接入与其他上下文主题的订阅只在停滞时才有）：分区的检查点在等它 |
| `wow.subscription.parked.aggregates` | Gauge | `wow.group`, `wow.incarnation`, `wow.subscription` | 订阅当前停放的聚合，最多计到 `wow.node.max-parked`（10,000） |
| `wow.subscription.parked.notices` | Counter | `wow.group`, `wow.incarnation`, `wow.subscription`, `wow.kind` | 被停放的条目（`wow.kind=parked`），以及自动重试已用尽的条目（`wow.kind=exhausted`） |
| `wow.subscription.paused.partitions` | Gauge | `wow.group`, `wow.incarnation`, `wow.subscription` | 该节点上订阅因系统性失败暂停的分区数，全部运行时为 0 |
| `wow.subscription.paused.notices` | Counter | `wow.group`, `wow.incarnation`, `wow.subscription`, `wow.kind` | 暂停（`wow.kind=paused`）和恢复（`wow.kind=resumed`） |
| `wow.subscription.failing.partitions` | Gauge | `wow.group`, `wow.incarnation`, `wow.subscription` | 该节点上订阅无法读取的分区数，全部正常读取时为 0（包含因崩溃生命被拒而正在重启的分区） |
| `wow.subscription.throttled.partitions` | Gauge | `wow.group`, `wow.incarnation`, `wow.subscription` | 该节点上订阅实时处理因背压被限速的分区数，实时处理全速运行时为 0（停放重试单独限速并记日志） |
| `wow.subscription.throttled.notices` | Counter | `wow.group`, `wow.incarnation`, `wow.subscription`, `wow.kind` | 实时处理限速（`wow.kind=throttled`）和恢复全速（`wow.kind=unthrottled`） |
| `wow.subscription.backpressure.refusals` | Counter | `wow.group`, `wow.incarnation`, `wow.subscription`, `error.type` | 因背压被拒绝的处理尝试，按 problem 错误码 |
| `wow.subscription.undecodable.messages` | Counter | `messaging.destination.name`, `wow.outcome` | 某个 topic 中当前版本无法解码的消息，被停放（`wow.outcome=parked`）或跳过（`wow.outcome=skipped`） |
| `wow.timer.delay` | Timer | `wow.context` | 定时器在到期时间之后多晚触发 |
| `wow.timer.overdue` | Gauge | `wow.context` | 该节点能读到的最早到期定时器已等待发送多少秒（含退避重试中的定时器），读正常且没有逾期的则为 0；节点没有负责任何分区的定时器，或读取失败且无已知逾期定时器时没有这个序列（读取失败由 `loops` 的 `reads of <context>` 报出） |
| `wow.subscription.offset.gaps` | Counter | `messaging.destination.name` | 读取 topic 时要从分区已不再保留的 offset 开始的次数：消息因保留期而丢失 |
| `wow.subscription.trimmed.starts` | Counter | `messaging.destination.name` | 第一次从头或从某个时刻读 topic 时，最初的记录已被删除、因而从最早保留的一条读起的分区数：不是偏移量缺口，但被删除的内容（例如命令）不会再被处理 |

### 访问属性 {#access-attributes}

| 指标 | 类型 | 标签 | 度量 |
| --- | --- | --- | --- |
| `wow.access.stamped` | Counter | `wow.context`, `wow.aggregate.name`, `wow.reason` | 盖上聚合当前访问属性的流：`change`（一次提交改变了它们，它之前的流随之盖章）、`walk`（该类型的访问遍历）、`catch-up`（`wow.access` 在遍历的日志头之后读到不带它们的流，或者重试处理完了 `wow.access` 或会盖章的 Sink 停放时扣住的流） |
| `wow.access.stamp.duration` | Timer | `wow.context`, `wow.aggregate.name`, `wow.reason` | 为一个聚合的历史盖章所用的时间：`change`、`walk`、`catch-up` |
| `wow.access.walked` | Counter | `wow.context`, `wow.aggregate.name` | 该类型的访问遍历在本节点盖过章的聚合 |
| `wow.maintenance.skipped` | Counter | `wow.context`, `wow.aggregate.name`, `wow.kind` | 类型历史上的后台工作读不了、为运维停放的聚合，每次停放计一次，按工作区分：`access-walk` 或 `snapshot-rewrite`（[重建与重放](../operate/replay#access-attributes)）。重试或跳过不会让它减少；仍在停放的由停放计量计数 |
| `wow.access.walk.pending` | Gauge | `wow.context`, `wow.aggregate.name` | 按日志的记录，该类型按本节点访问模式的访问遍历完成之前为 1，之后为 0；日志记录的是另一模式的遍历时（只要该模式还有节点在，日志就保留它）也为 1：在此之前，遍历尚未到达的流保留盖章时的属性（如果有）：访问策略下的事件查询不包含没有属性的流，读此后声明的属性的规则对其余的流一个也不授予 |
| `wow.access.walk.walked` | Gauge | `wow.context`, `wow.aggregate.name` | 按日志的记录，该类型按本节点访问模式的访问遍历已盖过章的聚合数，日志记录的是另一模式的遍历时为 0：同一模式的每个节点报的值相同，重启也不丢 |

### 查询 {#queries}

| 指标 | 类型 | 标签 | 度量 |
| --- | --- | --- | --- |
| `wow.query.duration` | Timer | `wow.context`, `wow.aggregate.name`, `wow.query.type`, `wow.outcome` | 对聚合类型的快照或事件的一次查询，从准入到结束。`wow.query.type`：`single`、`list`、`paged`、`cursor`、`count`、`aggregation`、`state`、`trace`。`wow.outcome`：`ok`、`cached`（计数或总数来自缓存）、`error`、`cancelled` |
| `wow.query.dataset.duration` | Timer | `wow.context`, `wow.dataset`, `wow.query.type`, `wow.outcome` | 对数据集的一次查询，从准入到结束；类型与结果同 `wow.query.duration`：`single`、`list`、`paged`、`cursor`、`count`、`aggregation`、`state`、`trace`；`ok`、`cached`、`error`、`cancelled` |
| `wow.query.limit.current` | Gauge | `wow.store` | 存储当前的并发查询上限 |
| `wow.query.pressure` | Gauge | `wow.store` | 自适应上限处于压力之下期间为 1 |
| `wow.query.limit.decreases` | Counter | `wow.store` | 自适应上限下调的次数 |
| `wow.query.limit.evaluation_failures` | Counter | `wow.store` | 自适应上限的周期评估失败的次数：在下一次评估成功之前，上限保持不变，`queries` 健康组件为 `DEGRADED` |
| `wow.query.dataset.commit_failures` | Counter | | 监听器（例如数据集网关）提交数据集变更（运行时加入、替换或移除）失败的次数：在该数据集之后的变更提交成功之前，查询的健康组件为降级状态并列出该数据集 |

节点的 Gauge，即执行器、追加队列和订阅的 Gauge，每隔 `wow.node.sample-interval`（10 s）采样一次；对象已不存在的 Gauge，例如已经移到另一个节点的订阅，会被移除。某次采样读不到的 Gauge，即失败台账的计数或日志的头部读取失败或超过读取超时，会保持上一次的值，直到之后的采样重新读到；读取开始失败时节点记录一条警告，恢复读取时再记录一行。查询上限的 Gauge，`wow.query.limit.current` 和 `wow.query.pressure`，是实时读取的。

### 分析目录服务器 {#analytics-catalog-server}

分析目录服务器在提供数据集时报告它自己的三个 Gauge（前两个单位为秒）。

| 指标 | 类型 | 标签 | 度量 |
| --- | --- | --- | --- |
| `wow.analytics.catalog.datasets.sync.age` | Gauge | | 距节点上次读取数据集发布的时间；首次读取之前为 NaN |
| `wow.analytics.catalog.datasets.publication.lag` | Gauge | | 节点应用的最新一次发布从发布到提供所用的时间 |
| `wow.analytics.catalog.datasets.refused` | Gauge | | 节点拒绝提供服务的已发布数据集数量 |

启用仓库监听（`wow.analytics.catalog.watch.enabled`）时，它的 `catalogWatch` 健康组件报告 `watching`（持有 `#analytics-catalog-watch` 租约的节点为 `true`，巡检成功后附带 `lastSuccess`；备节点在待命期间为 `false` 且不带 `lastSuccess`；在首次巡检完成前或租约存储不可读期间，所有节点均报告 `watching=true`，后者同时以 `DEGRADED` 将全部配置库列入 `failingDatabases`），并在任意数据库或表同步失败、无法读取 ClickHouse 插入权限、配置库的 `wow_catalog` 无权可见（`hiddenCatalogDatabases`）或存在性探测失败（`failingCatalogDatabases`），或存在不受信任的账号可向 `wow_catalog` 插入时报告 `DEGRADED`（从不 `DOWN`），其余情况报告 `UP`。ClickHouse 插入权限审计监视器（`CatalogInserterWatcher`）独立于 `watch.enabled`，仅在持有 `#analytics-catalog-inserters` 租约的单节点上运行；只要设置了 `wow.clickhouse.endpoint`，就有它的 `catalogInserters` 健康组件：无法读取插入权限（`grantsReadable`、`grantsError`）、存在不受信任的账号可向 `wow_catalog` 插入（`untrustedInserterDatabases`），或配置库的 `wow_catalog` 无权可见或存在性探测失败（`hiddenCatalogDatabases`、`failingCatalogDatabases`）时报告 `DEGRADED`（从不 `DOWN`），其余情况报告 `UP`。提供数据集时，若有监听器未能跟上某个数据集最近一次变更，`datasetPublications` 健康组件同样报告 `DEGRADED`：`failedCommits` 列出这些数据集及失败的异常类名，`commitFailures` 是失败的次数。

## Span {#spans}

tracer 名为 `me.ahoo.wow`，版本为 Wow 的版本。从到达的东西开始的阶段，即请求的 trace 或消息的传播字段，是它们所指明的 Span 的子 Span；其他阶段是当前 Span 的子 Span。准入的父 Span 是当前 Span（若有），即请求的 server span。每个 Span 都以它的 `wow.outcome` 结束。失败只以它的完整类名记录在 Span 上，作为 `error.type` 和 Span 的状态描述：从不记录它的消息或堆栈，也没有异常事件，因为消息可能带有失败所涉及的值，而 Span 会离开节点去往追踪后端。消息和堆栈留在记录这次失败的地方，即节点的日志中。失败所答复的调用方收到的是问题（problem）：它的代码、详情和违规项，从不带堆栈。订阅由它的组和名字共同确定，即 `wow.group` 与 `wow.subscription`：每个上下文都有自己的 `wow.snapshot`。主题给出它的 id 时，`process <topic>` Span 带 `wow.incarnation`。

| Span | 类型 | 属性 |
| --- | --- | --- |
| `admit <context>.<aggregate>` | INTERNAL | `wow.context`, `wow.aggregate.name`, `wow.command.name` |
| `execute <context>.<aggregate>` | INTERNAL | `wow.context`, `wow.aggregate.name`, `wow.aggregate.id`, `wow.tenant.id`, `wow.command.name`, `wow.command.id`, `wow.request.id` |
| `decide <context>.<aggregate>` | INTERNAL | `wow.context`, `wow.aggregate.name`, `wow.aggregate.id`, `wow.tenant.id` |
| `append <context>.<aggregate>` | INTERNAL | `wow.context`, `wow.aggregate.name`, `wow.aggregate.id`, `wow.aggregate.version` |
| `handle <subscription>` | INTERNAL | `wow.group`, `wow.subscription`, `wow.context`, `wow.aggregate.id`, `wow.aggregate.version` |
| `process <topic>` | CONSUMER | `wow.group`, `wow.incarnation`, `wow.subscription`, `wow.context`, `wow.aggregate.id`, `wow.aggregate.version`, `messaging.system`, `messaging.destination.name`, `messaging.operation.name`, `messaging.operation.type` |
| `send <topic>` | PRODUCER | `messaging.system`, `messaging.destination.name`, `messaging.operation.name`, `messaging.operation.type`, `messaging.batch.message_count` |
| `fire <command type>` | INTERNAL | `wow.context`, `wow.timer.id`, `wow.aggregate.id` |
| `query <context>.<aggregate>` | INTERNAL | `wow.context`, `wow.aggregate.name`（数据集查询为 `wow.dataset`）, `wow.query.type` |

`wow.command.name` 是命令的全名 `<context>.<aggregate>.<Name>`，在准入 Span 和执行 Span 上都有，所以用一个值就能找到两者。

订阅的 `handle` 或 `process` Span 每个条目一个，结束时的 `wow.outcome` 为：处理了条目时是 `ok`，处理失败时是 `error`（重试是同一 Span 里它自己的一次尝试；重试用尽后聚合被停放），其间订阅停止时是 `cancelled`，订阅略过条目而没有处理它时是 `skipped`：它的聚合被停放了，或者主题再次投递了一个已处理条目的副本。在通道取到它之前就被略过的条目（条目到达时聚合已被停放、订阅不接收的聚合类型）没有 Span。

## 健康 {#health}

类路径上有 Actuator 的健康支持时，宿主贡献三个健康指示器：`wow`，即节点的各组件；`wowReadiness`；以及 `wowLiveness`。除非应用自己设置了探针分组，宿主会把后两者加入 Actuator 的探针分组：

| 端点 | 报告 |
| --- | --- |
| `/actuator/health/readiness` | `readinessState` 和 `wowReadiness` |
| `/actuator/health/liveness` | `livenessState` 和 `wowLiveness` |
| `/actuator/health/wow` | 每个组件，各为 `UP`、`DEGRADED` 或 `DOWN` |

| 组件 | 设置 |
| --- | --- |
| `node` | 在 `unmodelledLogTypes` 下列出日志存储中登记过、而服务模型不认识的聚合类型，在 `failedChecks` 下列出启动时失败、但没有拒绝启动的检查（`<step>/<target>` 对应异常类名，从不带异常消息），两者都不改变状态 |
| `stores` | `wow.health.stores.*`：`down-after`、`window` |
| `secondaryStores` | `wow.health.stores.*`：`down-after`、`window`（不计入就绪） |
| `ownership` | `wow.health.ownership.*`：`handover-grace` |
| `topics` | `wow.health.topics.*`：`required`；命令主题的分区数与日志不同时为 `DEGRADED`（从不 `DOWN`），并带 `partitions`、`expectedPartitions` 和 `since` |
| `subscriptions` | `wow.health.subscriptions.*`：`lag-degraded-at`、`parked-degraded-at`；停滞的分区：订阅的 stalled-after（[配置](./configuration#wow-subscription)）；`catchUpWaitingPartitions`（有分区等待时才出现在组件与各订阅上）：正在排队等待追赶的分区数（订阅的 `max-catch-ups`），仅排队不会降级 |
| `schedules` | 本节点持续重试未声明的 `SYSTEM` 或 `TENANT` 任务触发时为 `DEGRADED`（从不 `DOWN`，不计入就绪；`unknownJobs` 列 `<context>.<job>`） |
| `maintenance` | 某张快照表的不完整快照只有更新版本的节点才能重写，本节点已持续将其留置满 15 分钟时为 `DEGRADED`（从不 `DOWN`，不计入就绪；`<store>/<context>.<aggregate>` 带 `store`、`type`、`incomplete`、`fields`、`stuckMillis`、`waitMillis`） |
| `loops` | `wow.health.stores.*`：`down-after`、`window`；某个后台循环的每一轮都在失败时为 `DEGRADED`（从不 `DOWN`，不计入就绪；`<component>/<name>/<loop>` 带 `failingMillis`、`failures`、`lastError`） |
| `sinks` | 节点运行 Sink 时出现；某个 Sink 未准备完成、有表的 `wow_catalog` 行未能写入，或被更新写入者替换的 `_state_flat` 视图缺少当前版本期望的列（不计入就绪检查）时为 `DEGRADED`（从不 `DOWN`） |
| `executor` | `wow.health.executor.*`：`saturation` |
| `liveness` | `wow.health.liveness.*`：`stall-timeout` |
| `queries` | 每个存储的查询上限及其压力；自适应上限最近一次评估失败（`lastEvaluationFailure`，次数见 `evaluationFailures`），或有监听器未能跟上某个数据集最近一次变更（`failedDatasetCommits` 按数据集列出，次数见 `datasetCommitFailures`）时为 `DEGRADED`（从不 `DOWN`，不计入就绪），均只给出失败的异常类名。`QueryObserver` 抛出异常时，详情还列出 `observerFailures` 与 `lastObserverFailure`（仅异常类名），不改变状态 |
| `queryIndexes` | 宿主以 `auto` 管理查询索引时计入 `wowReadiness`（`/actuator/health/readiness`，[配置](./configuration#wow-query)）；任一计划内的查询索引缺失、无效、仍在后台构建或被拒绝期间为 `DOWN`，并统计 `unplanned` 索引而不阻塞就绪 |
| `wowDatasetCatalog` | 启用 `wow-analytics-catalog-client` 时作为独立 Actuator 组件与 `wow` 并列暴露（不在 `/actuator/health/wow` 内，[配置](./module-configuration#wow-query-dataset-catalog)）；首次同步前为 `OUT_OF_SERVICE`，已同步或提供上次已知良好快照期间轮询失败为 `DEGRADED`，首次同步前无可用快照且轮询失败为 `DOWN`（不计入就绪检查） |

`DEGRADED` 从不改变分组的状态。[健康](../operate/observability#health)说明每个组件何时为 down 或 degraded，以及哪些会让就绪或存活检查失败。处于待机的节点把它的租约分组和 topic 报告为 `standby`，而不是 down。
