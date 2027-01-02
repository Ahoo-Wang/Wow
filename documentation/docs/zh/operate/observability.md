---
title: 健康、指标与追踪
description: 节点在 Actuator 就绪和存活分组中的健康状况、wow-observability 记录的指标和 span，以及应当对什么报警。
outline: deep
---

# 健康、指标与追踪

::: tip 为事件溯源生产环境内置的零胶水可观测性
- **抗存储抖动的存活探针：** `/actuator/health/liveness` 仅在节点真正卡死或遭遇 JVM 致命错误时失败，绝不因数据库抖动而失败，避免短暂存储故障引发全集群重启风暴。
- **跨服务全链路因果追踪：** 引入 `wow-observability` 即可获得 OpenTelemetry span（`admit → execute → decide → append → handle / process`）与低基数 Micrometer 指标，且绝不把敏感业务值泄露到 span 上。
- **直击根因的告警信号：** 重点盯防 `wow.subscription.parked.aggregates`、`paused.partitions`、`stalled` 与 `wow.command.refusals`（见[应当对什么报警](#what-to-alert-on)）。
:::

节点通过 Spring Boot Actuator 的健康分组向平台汇报就绪与存活状态；引入 `wow-observability` 后，还会沿请求、事件日志与 Kafka 消息的追踪上下文自动记录各阶段 span，并输出提交、订阅、定时器与查询指标。本页说明健康探针、追踪指标与生产告警清单。

## 健康 {#health}

类路径上有 Spring Boot Actuator 的健康支持时，宿主会提供节点的健康状况：

| 端点 | 报告 |
| --- | --- |
| `/actuator/health/readiness` | 节点是否应当接收流量：Actuator 自己的就绪状态加上节点的 |
| `/actuator/health/liveness` | 节点是否存活：Actuator 自己的存活状态加上节点的 |
| `/actuator/health/wow` | 节点的每个组件，各为 `UP`、`DEGRADED` 或 `DOWN` |

组件：

| 组件 | 何时 `DOWN`（未就绪） | 何时 `DEGRADED` |
| --- | --- | --- |
| `node` | 节点没有在运行：启动中、排空中或已停止；或者它遇到了[致命错误](#fatal-errors)，此后一直如此。在 `unmodelledLogTypes` 下列出日志存储中登记过、而服务模型不认识的聚合类型，并在 `failedChecks` 下按 `<step>/<target>` 列出未阻断启动但失败的启动检查及其异常类名，均不改变状态 | |
| `stores` | 某个日志，或写入需要的某个存储（存放日志的存储、某个聚合类型自己的快照存储），持续失败了 `wow.health.stores.down-after`（15 秒），期间没有成功过 | 其中某个在 `wow.health.stores.window`（1 分钟）内失败过 |
| `secondaryStores` | 从不：写入路径之外的每个存储实例（额外的快照存储、查询或搜索存储）按与 `stores` 相同的规则变为 `DOWN`，但它的故障只降级它所服务的读取，不影响节点，所以就绪检查不包含它 | 它在 `wow.health.stores.window`（1 分钟）内失败过 |
| `ownership` | 它的租约存储不可用，或者在 `wow.health.ownership.handover-grace`（1 分钟）之后，节点仍没有拥有某个租约组中应得的任何分区 | 它在这么长时间内拥有的分区集合不是它应得的那份，租约存储最近失败过，或者节点已永久退出该组（`steppedOut`：遇到致命错误之后，或者它的租约续约结束之后），转发该组的命令。处于运行中且未退出时，详情在 `missing` 下列出应得份额中尚未拥有的分区（按分区号升序排列） |
| `topics` | 它读取的另一个上下文的某个主题仍在加入中（除非 `wow.health.topics.required: false`） | 在 `wow.health.topics.required: false` 时仍在加入中；或者节点读取的命令主题的分区数不再与日志相同，列出 `context`、`partitions`（0 表示主题不存在）、`expectedPartitions`、`since`，被删除并重建时还带有 `recreated: true`（[恢复被扩容的命令主题](./kafka#recover-a-grown-command-topic)） |
| `subscriptions` | 从不 | 某个订阅落后了 `lag-degraded-at`（10,000）个条目，有 `parked-degraded-at`（100）个停放条目或比上一次采样时多，暂停了某个分区，在某个分区停滞（一次尝试已运行 `wow.subscription.stalled-after`，即 1 分钟，及以上，列在 `stalled` 下，带分区与 `stalledMillis`），在某个日志分区落后于头部且无在途条目达 1 分钟（列在 `waiting` 下，带分区与 `waitingMillis`；MongoDB 见[尾随停在没有块持有的序号上](./mongodb#a-tail-that-waits-at-a-sequence-no-block-holds)，PostgreSQL 见[管理 schema](./postgresql#manage-the-schema)），或者读不到：读取一直失败的分区列在 `failing` 下，带 `failingMillis` 与失败的类名，直到某次读取成功（没有条目可读、只是等待的读取，满 2 分钟算成功），需要你动手时还带 `remedy`；`unread` 表示读不到它的日志或主题的头部，因此落后多少未知（主题只有部分分区读不到时，`unreadPartitions` 只列出这些分区，落后数按其余分区报告），或者数不出它的停放条目，此时不带 `parked` |
| `schedules` | 从不 | 本节点因未声明某个非分片 `@OnSchedule` 任务（`SYSTEM` 或 `TENANT`）而持续重试其触发定时器（以 `<context>.<job>` 列在 `unknownJobs` 下）；待声明该任务的节点接手分区或所有已启用实例被停用后恢复 `UP` |
| `maintenance` | 从不 | 某张快照表一直在重建：它的不完整快照带有本节点的类不认识的事件字段，又没有更新版本的节点来重写，本节点已持续将其留置满 15 分钟仍未收尾。每张表以 `<store>/<context>.<aggregate>` 列出，带 `incomplete`（快照数）、`fields`（各写作 `<Event>:<class>.<field>`，超过 128 个时为 `many`）、`stuckMillis` 与 `waitMillis`；表收尾后恢复 `UP`（[不完整快照导致快照表持续重建](./troubleshooting#incomplete-snapshots-keep-a-table-rebuilding)） |
| `loops` | 从不 | 节点某个后台循环的每一轮都在失败，已持续 `wow.health.stores.down-after`（15 秒），期间没有一轮成功：定时器、订阅检查点保存（`checkpoints`）与停放条目扫描（`parked scan`）、租约与成员关系的维持、快照的维护、刷新与启动审计、访问标记的遍历、失败台账的发布、定时任务的启动、命令主题分区数检查（`partition check of <topic>`：检查失败表示无法从 broker 读取，期间维持该主题上次已知的状态），主题订阅分区刷新（`ownership/<group>/partition refresh of <topic>`：刷新失败表示无法从 broker 读取分区数或 incarnation 变更，期间已持有的分区继续运行），或节点的采样器。存储答得上探针时看不出这一点：它可能只拒绝某种写入，或缺少某张表。每个循环以 `<component>/<name>/<loop>` 列出，例如 `timer/timers/writes of sales`，带 `failingMillis`、`failures` 与 `lastError`（失败的类名），直到某一轮成功、循环停止，或它的分区被交出。有活才去尝试的循环，在最后一次失败之后最多再列 `wow.health.stores.window`（1 分钟）。节点日志说得更多：循环开始失败时一条带调用栈的 WARN，恢复时一条 INFO |
| `sinks` | 从不 | 节点运行 Sink 时出现：某个 Sink 启动准备失败，有表的 `wow_catalog` 行未能写入（列出 Sink、表以及缺少的列或失败的异常类名；没有 `wow_catalog` 的数据库保持 `UP`），或者被更新写入者替换的 `_state_flat` 视图缺少当前版本期望的列（列出视图与缺少的列；不计入就绪检查） |
| `queries` | 从不 | 节点提供存储查询或数据集服务时出现：某个存储最近一次自适应查询上限评估失败（`evaluationFailures` 与 `lastEvaluationFailure`，仅异常类名），或某个 `QueryDatasets` 监听器在提交阶段失败（`datasetCommitFailures` 与 `failedDatasetCommits`，数据集名映射到异常类名）；下一次评估或提交成功后恢复 `UP`。若 `QueryObserver` 抛出异常，详情中还会列出 `observerFailures` 与 `lastObserverFailure`（仅异常类名），不改变状态 |
| `executor` | | 执行器的在途量达到其上限的 `saturation`（90%），或者某个上下文有失败的 `accepted` 命令正在等待写入失败台账（`accepted.waitingForLedger > 0`），或因超出待写上限而丢失（`accepted.overflow > 0`） |
| `wowDatasetCatalog` | 从不让就绪检查失败（首次目录同步未完成前为 `OUT_OF_SERVICE`；首次同步前轮询失败且无 LKG 快照时在与 `wow` 并列的独立组件上为 `DOWN`） | 开启 `wow.query.dataset.catalog.enabled: true` 时作为独立 Actuator 组件与 `wow` 并列暴露（不在 `/actuator/health/wow` 内）：已完成同步或正在以最近一次可用快照（LKG）提供服务期间轮询失败，或目录因快照正在重建或落后而拒绝到期的全量 feed、增量轮询照常进行（两者均为 `degraded=catalog-unreachable`）；最近一次目录 feed 中有发布项没有写明数据集名（`degraded=catalog-feed-incomplete`；在全部发布项都写明之前，每次轮询都是全量）；最近一次 LKG 落盘失败（`degraded=lkg-persist-failed`）；或数据集监听器提交变更失败（`failedCommits`） |
| `queryIndexes` | 宿主在 `ddl: auto` 下管理查询索引时计入就绪检查（`/actuator/health/readiness`）：任一计划查询索引缺失、无效、正在后台构建或构建被拒（[查询索引](./ops-console#query-indexes)） | （统计 `unplanned` 废弃索引数量，不阻塞就绪） |
| `liveness` | 节点卡住超过 `wow.health.liveness.stall-timeout`（3 分钟）：它的调度器没有运转，后端驱动调用的线程什么也不运行，分区的一次协调没有完成任何一步，或者在每个日志都有响应的情况下在途的命令没有完成。正在启动的节点只在它分区的一次调和这么久没有完成任何一步时失败，也就是一次永不返回的调用（失败的存储调用算一步，它让启动失败），详情为 `stalled: reconcile`、`group` 和 `stalledMillis`。或者节点遇到了[致命错误](#fatal-errors)，或者它的某个循环结束了（[见下文](#a-loop-that-ends)）：此后直到进程结束。只有这一项会让存活探针失败 | |

降级的组件不会改变分组的状态：它的作用是让人看到并据此报警（包括 `sinks`，它从不让就绪探针失败）。存活探针从不因存储故障而失败，节点排空期间也不会失败，所以一次故障不会让所有节点同时重启。探针不能等待的东西（日志的头部、订阅的落后量、停放的条目），节点每隔 `wow.node.sample-interval`（10 秒）采样一次，所以探针能立即得到回答。同一次采样同时供健康与 gauge 使用，每个订阅按它的组和名字区分：每个上下文的 `snapshot` 订阅各自独立，有自己的停放计数，最多计到 `wow.node.max-parked`。

响应除了状态之外还显示什么，由 Actuator 自己的设置决定（`management.endpoint.health.show-details`，默认 `never`）。详情包含计数、状态、时间、名称和异常类名，从不包含消息或地址。探针的写法见 [Kubernetes](./kubernetes#probes)。

### 致命错误 {#fatal-errors}

节点自身工作遇到的 JVM 致命错误（`OutOfMemoryError`、`InternalError`、`UnknownError`）不是这项工作的失败：无论它出现在订阅的处理函数、定时器的发送、命令的执行，还是节点的某个循环里（租约的协调与续约、成员资格、某个上下文的追加队列、台账的发布器）。出现之后，JVM 的状态已不可信，因为堆是整个进程共用的，重试也可能再次遇到同样的错误，所以它既不重试，也不停放到失败台账。节点从此是致命的：

- `liveness` 与 `node` 一直为 `DOWN`，直到进程结束，不论节点处于什么状态：进程内没有任何东西能让它们恢复。它们的详情在 `fatal` 下给出第一个致命错误：遇到它的节点部分（`component`：`subscription`、`timer`、`executor`、`ownership`、`membership`、`append-queue`、`ledger`、`node`），它在运行什么（`name`：订阅及其组、上下文、租约组），`partition`，错误的类（`error`），以及距今多久（`fatalMillis`）；`liveness` 另给出遇到了几个（`fatalErrors`）。
- 第一个以 ERROR 记录一次，带调用栈；每一个都计入 `wow.node.fatal.errors`。
- 节点退出所有租约组，如同优雅关闭的第一步：离开成员并交出它的分区，让其他节点从检查点接手（停止的 lane 持有的条目在那里再处理一次，一如既往至少一次）。它的其他 lane 照常处理，直到交接把它们排空。交接本身也需要内存：超过 `wow.cluster.reconcile-timeout`（1 分钟）仍未完成、或者失败的交接，会让节点不再续约任何租约，租约过期后（`wow.cluster.lease-ttl`）由其他节点接手。网关不关闭，仍收到的命令转给分区的新属主。所以即使没有任何东西依据 liveness 行动，工作也会转移；进程结束时，宿主的停止会收尾。

`StackOverflowError` 不是致命错误。它只让出事的那一个线程展开栈，JVM 不受损，而且对同一输入一定会重现：栈溢出的处理函数与抛出 `NotImplementedError` 的一样失败，先重试，再停放。如果它是致命的，一个这样的条目会让接手其分区的每个节点依次退出。

用 `-XX:+ExitOnOutOfMemoryError` 运行 JVM，让进程中任何地方（包括请求中）的 `OutOfMemoryError` 立即结束进程，由编排器重新启动它。chart 的默认 `javaOpts` 与 Wow 构建的镜像都设置了它（[Kubernetes](./kubernetes#memory)）；对没有这样运行的 JVM，节点自身的规则是兜底。

### 结束的循环 {#a-loop-that-ends}

从节点某个循环的一轮中逃出的其他错误，也就是没有哪一轮会捕获的错误，会结束这个循环，且没有东西会重启它。例如针对另一个版本构建的驱动抛出的 `LinkageError`，或者 `AssertionError`。

- liveness 一直为 `DOWN`，直到进程结束，`ended` 指出结束的循环：`component`、`name`、`loop`、错误的类（`error`）以及距今多久（`endedMillis`）。`endedLoops` 统计结束了几个循环。
- 节点不是致命的，仍持有它的分区。编排器会重启它，错误一目了然：构建上的错误在每个节点上都一样，退出会让所有写入同时停止。
- 租约组的续约（`loop: lease renewals`）是例外：无法续约该组任何租约的节点持不住它的分区。它像遇到致命错误后一样退出该组：在 `wow.cluster.reconcile-timeout` 之内交出它的分区，不再获取任何分区，并把这些分区的命令转给其他节点，由它们接手。它的 `ownership` 健康把该组显示为 `DEGRADED`，并带有 `steppedOut`。
- 节点在一个租约存储上的成员关系的两个循环也是例外，该存储上的每个组都共用它们：心跳（`loop: heartbeat`）和成员读取（`loop: read the members`）。没有心跳，其他节点就不再计入这个节点；没有读取，它就不再知道谁在服务一个组，于是它继续续约的那份分区，其他节点既到不了也接不走。节点像上面那样退出它在该存储上服务的每个组。之后它的记录自行过期，它也不再加入那里的任何组。

## 指标与追踪 {#metrics-and-traces}

把 `wow-observability` 放到类路径上。span 通过应用的 `OpenTelemetry` Bean 输出，例如 Spring Boot 带 SDK 及其导出器的那个，否则使用全局的，例如 Java agent 的。指标输出到应用的 Micrometer `MeterRegistry`，例如带 Prometheus 或 OTLP registry 的 Actuator，否则使用 Micrometer 的全局 registry。`wow.observability.enabled: false` 同时关闭两者。

**Span。** 命令和订阅的每个阶段都是一个 span，位于它的请求、日志条目或 Kafka 消息所携带的追踪中：

| 阶段 | Span |
| --- | --- |
| 准入 | `admit <context>.<aggregate>`，一个 internal span，是请求的 server span 的子 Span |
| 执行、决定、追加 | `execute <context>.<aggregate>`、`decide <context>.<aggregate>`、`append <context>.<aggregate>` |
| 订阅处理日志的一个条目 | `handle <subscription>`；订阅的过滤条件跳过的条目没有 |
| 订阅处理主题的一条消息 | `process <topic>`，一个 consumer span |
| 定时器触发 | `fire <command type>` |
| 查询 | `query <context>.<aggregate>`（数据集查询为 `query <context>.<dataset>`） |
| Kafka 发送 | `send <topic>`，每次发送一个 producer span |

span 以属性的形式带着上下文、聚合、租户、命令和订阅（`wow.context`、`wow.aggregate.name`、`wow.tenant.id`、`wow.command.name`、`wow.subscription` 等），所以一条追踪可以跨服务跟随一条命令经过它的 Saga。失败只以它的类名记录在 Span 上；它的消息和堆栈留在节点的日志中（[可观测性](../reference/observability#spans)）。

**指标。** 主要的指标，标签与 Span 的属性同名（`wow.context`、`wow.aggregate.name`、`wow.subscription`……）：

| 指标 | 类型 | 度量 |
| --- | --- | --- |
| `wow.command.duration` | Timer | 一条命令的执行，从接收到得出结果，按结果分 |
| `wow.command.refusals` | Counter | 在内核接收之前就结束的命令：拒绝、繁忙的车道或节点、不可用的存储 |
| `wow.command.rejections` | Counter | 被聚合拒绝的命令（带或不带事件），按拒绝的错误码：是业务结果，不是失败 |
| `wow.command.hook.failures` | Counter | 决定函数注册的 `onAppendFailure` 补偿与 `afterAppend` 动作失败的次数，按种类区分（`compensation`、`after-append`） |
| `wow.command.topic.mismatches` | Counter | 运行中的节点发现命令主题的分区数与日志不同的检查次数，按主题（[Kafka](./kafka#recover-a-grown-command-topic)） |
| `wow.subscription.lag` | Timer | 从一次提交到订阅处理它；订阅的过滤条件跳过的提交（例如不含处理函数所写明事件的提交）没有 |
| `wow.subscription.backlog` | Gauge | 日志或主题的分区中，位于订阅位置之后的条目数；订阅仍在查找起始时刻时大于 0 |
| `wow.subscription.progress` | Gauge | 订阅的位置相对于分区头部的比例，0 到 1：重建的进度；订阅仍在查找起始时刻时为 0 |
| `wow.subscription.parked.aggregates` | Gauge | 订阅停放的聚合数 |
| `wow.subscription.paused.partitions` | Gauge | 订阅因系统性故障暂停的分区数 |
| `wow.subscription.failing.partitions` | Gauge | 本节点上订阅无法读取的分区数，全部正常读取时为 0 |
| `wow.subscription.stalled` | Gauge | 订阅在某个分区最早的一次尝试已运行的秒数，达到它的 stalled-after 及以上时才计 |
| `wow.subscription.throttled.partitions` | Gauge | 订阅因背压限流的分区数 |
| `wow.subscription.undecodable.messages` | Counter | 这个版本无法解码的主题消息 |
| `wow.snapshot.rejections` | Counter | 因无法解码、与日志分叉或超前于日志而被弃用的已存快照数，按上下文、聚合、存储与原因标记 |
| `wow.snapshot.incomplete` | Gauge | 本节点的重建留给更新版本节点的不完整快照数，按上下文、聚合与存储标记；表收尾后移除 |
| `wow.node.step.failures` | Counter | 未阻断启动但失败的启动检查、后台维护或停止步骤数，按步骤与异常类名标记 |
| `wow.reservation.losses` | Counter | 某次提交预留了、现在却已不再持有的唯一键；每个都会让它的聚合停放在 `wow.reservation` 下 |
| `wow.timer.delay` | Timer | 定时器在到期时间之后延迟多久触发 |
| `wow.timer.overdue` | Gauge | 本节点能读到的最早到期定时器已等待发送多少秒（含退避重试中的定时器），读正常且没有逾期的则为 0 |
| `wow.query.duration` | Timer | 快照或事件查询从准入到结束的耗时（数据集查询为 `wow.query.dataset.duration`） |
| `wow.query.limit.current` | Gauge | 存储当前的并发查询上限 |
| `wow.subscription.offset.gaps` | Counter | 另一个上下文主题上的偏移量缺口（[Kafka](./kafka#reading-other-contexts-streams)） |
| `wow.subscription.trimmed.starts` | Counter | 第一次读主题时，从已删除的记录之后开始的分区数，不算偏移量缺口（[Kafka](./kafka#reading-other-contexts-streams)） |

采样型 gauge（停放条目和订阅的位置）与健康来自同一次采样，每隔 `wow.node.sample-interval`（10 秒）一次。

**Collector。** 探针（agent）把数据发往 OpenTelemetry Collector，Collector 在导出之前把收到的数据保存在内存里，而滚动升级是它的高峰：每个新节点的序列与旧节点的序列并存，直到旧的过期，还有每个节点的追踪。在每条 pipeline 的最前面给它加上 `memory_limiter`，让它拒绝超过上限的数据（agent 会重发），而不是被杀掉。按这个高峰确定它的大小。一个 512 MiB、没有 `memory_limiter` 的 Collector，在八个服务（每个服务两个带探针的节点）滚动升级时被 OOM 杀掉，指标以及读取指标的告警丢失了大约 16 分钟。加上下面的处理器、上限 1.5 GiB（请求 512 MiB）之后，同一个 Collector 经受住了同样八个服务的一次滚动升级，峰值 994 MiB，没有拒绝数据，指标也没有中断；也经受住了节点和存储故障、扩缩容、排空和重新安装，峰值约 1 GiB：

```yaml
processors:
  memory_limiter:
    check_interval: 1s
    limit_percentage: 80
    spike_limit_percentage: 20
service:
  pipelines:
    metrics:
      processors: [memory_limiter, batch]
```

**拒绝日志。** 被聚合拒绝的命令，以及被准入拒绝的命令，都以同一种形态记录在 logger `wow.command.rejection` 之下：拒绝是业务结果，记为 INFO；准入拒绝是准入的日常工作，记为 DEBUG。消息只记录命令、聚合标识、错误码与请求 ID，不包含领域拒绝消息原文；字段则是 SLF4J 的 key-value，与 Span 的属性同名：`wow.context`、`wow.aggregate.name`、`wow.command.name`、`error.type`（错误码）、`wow.request.id`，拒绝还带 `wow.with_events`。JSON 编码器（例如 Logback 的或 Elastic Common Schema 的）会把它们写成可检索的字段。调整这个 logger 的级别即可屏蔽拒绝日志，或设为 `DEBUG` 一并查看准入拒绝。

Saga 的 `@OnRejected` 处理函数接受、未派生任何命令的拒绝，会在 Saga 所在服务里再记一次，记在单独的 logger `wow.saga.rejection` 之下，级别为 INFO：`OrderProcessSaga.onReleaseRejected in eshop-ordering accepted the rejection of eshop-inventory.stock.ReleaseReservation <commandId> on <ref>: wow.aggregate.not-found.` 字段为 `wow.subscription`（处理函数）、`wow.context` 与 `wow.aggregate.name`（命令的目标）、`wow.command.name`、`wow.command.id` 和 `error.type`。目标的 `wow.command.rejection` 日志既不写处理函数，对发往另一个上下文的命令，也不在 Saga 所在服务的日志里。调整这个 logger 的级别即可屏蔽被接受的拒绝（[处理拒绝](../guide/sagas#handle-a-rejection)）。

## 应当对什么报警 {#what-to-alert-on}

| 信号 | 含义 | 查看 |
| --- | --- | --- |
| 某个节点的就绪状态持续几分钟为 down | 某个存储不可用，或者某个节点失去了它的分区 | `/actuator/health/wow` |
| `wow.subscription.parked.aggregates` 大于 0 | 有聚合在等待修复和运维人员处理 | [ops 服务与控制台](./ops-console) |
| `wow.subscription.paused.partitions` 长时间大于 0 | 订阅所依赖的存储或服务对它出现系统性故障：不可用、拒绝，或在负载下超时，例如 Sink 的存储跟不上流量。暂停的分区每次只处理一个探测，直到某次处理成功；或者在 1 分钟内没有失败被分类为系统性时，把失败的聚合计入失败并停放（`wow.subscription.systemic.max-inferred-pause`）：存储的超时是可恢复的，只是超时的存储因计数而暂停，过了这 1 分钟就会被停放；处理函数的一次尝试超过 `timeout` 则不会暂停分区：它的聚合按自己的预算被停放。只是变慢、写入仍然成功的存储会触发限流（`wow.subscription.throttled.partitions`），而不是暂停 | 订阅的日志，其中写明暂停的原因；存储的健康状态；对照流量看它的错误和延迟；`wow.subscription.backlog`，看落后了多少 |
| `wow.subscription.failing.partitions` 大于 0 持续 5 分钟 | 订阅无法读取它的部分分区，在那些分区上停滞不前 | `subscriptions` 健康项下的 `failing`（带失败的类名）；日志存储或 broker |
| `wow.subscription.stalled` 大于 0 | 处理函数的一次尝试已运行超过 `wow.subscription.stalled-after`（1 分钟；单个订阅的 `wow.subscriptions.[<context>.<name>].stalled-after`，任务的 `wow.schedules.<job>.stalled-after`）：一次不应答的调用，或确实需要更久的工作。分区的检查点在等它，排在它后面的条目达到 `wow.subscription.max-in-flight` 时分区不再取新条目。它的超时（默认 5 分钟）会结束它，重试用尽后停放它的聚合；吞掉中断的处理函数、或没有超时的处理函数不会结束 | 节点日志：停滞时一条 WARN 写明订阅、分区与聚合，恢复时一条；处理函数的下游；确实需要运行更久的处理函数同时调高超时与 stalled-after |
| `wow.subscription.backlog` 持续增长 | 某个订阅落后了。如果是 Sink，而没有分区暂停、限流或停滞，它可能在等待自己的堆份额腾出空间（[Wow 推导的值](./configuration#what-wow-derives)） | 它的落后量、处理函数的延迟、节点的执行器；如果是 Sink，还有写入目标接收写入的速度，以及堆的大小：堆越大，份额越大 |
| `wow.snapshot.incomplete` 大于 0 的时间超过一次滚动升级 | 回滚或导入之后，已存快照缺少事件字段，而运行中的节点没有一个的类认识它们：快照表一直在重建，它的快照查询答 `Wow-Freshness: rebuilding` | `/actuator/health/wow` 的 `maintenance`，其中列出字段（至多 128 个，超过则为 `many`），以及节点日志，其中至多列出 5 个；[如何处理](./troubleshooting#incomplete-snapshots-keep-a-table-rebuilding) |
| `wow.timer.delay` 持续增长 | 定时器触发得晚了 | 节点的负载、定时器的存储 |
| `wow.timer.overdue` 持续增长 | 到期的定时器没有发出：它们的存储拒绝认领、目标失败或不应答（包括正等待退避重试的定时器），或者到期的速度超过发送的速度。`wow.timer.delay` 只在定时器发出时记录，所以看不出这一点。过了 `wow.timers.expires-after` 的定时器与等待完成停放的定时器（`PARKING`，其命令不会重发，台账写入失败由 `loops` 中的 `parks of <context>` 点名）不计。该指标覆盖节点能读到的定时器（节点重启或分区交接后，退避超过 `wow.timers.lookahead` 的重试会在临近前瞻窗口时进入指标）：若读取一直失败且手头没有已知逾期的定时器，则不输出序列，并由 `loops` 中的 `reads of <context>` 点名；没有负责任何分区定时器的节点也没有这个序列 | `/actuator/health/wow` 的 `loops`，它指出一直失败的是什么；定时器的存储；节点日志 |
| `wow.subscription.offset.gaps` 大于 0 | 某个订阅跳过了数据，或停在已过保留期的数据上 | 主题的保留期 |
| `wow.command.topic.mismatches` 在增加 | 节点运行期间，某个命令主题增加了分区或被删除：发到新增分区的命令没有任何节点读取。读取该主题的每个节点在每次分区刷新（30 秒）时计数一次，直到主题恢复 | 节点的 ERROR 日志，其中写明主题和两个分区数；在任何节点重启之前[恢复该主题](./kafka#recover-a-grown-command-topic)（节点运行期间重建主题会消除分区数不匹配，但节点重启后才会读取新主题） |
| `wow.reservation.losses` 大于 0 | 某次提交预留的唯一键，现在由另一个聚合持有，或者没有人持有；它的聚合停放在 `wow.reservation` 下 | 错误日志，它指明键的命名空间与双方聚合；[如何了结](./troubleshooting#a-commit-lost-its-reserved-key) |
| `wow.command.hook.failures` 大于 0 | 决定函数的 `onAppendFailure` 补偿（`wow.kind=compensation`）或 `afterAppend` 动作（`wow.kind=after-append`）抛出异常；每个动作只尝试一次 | WARN 日志（写明命令 ID、命令类型、聚合与原因）或失败命令的错误日志；对未撤销成功的外部动作做对账或清理 |
| `wow.node.fatal.errors` 大于 0 | 某个节点内存耗尽，或遇到了 JVM 的其他致命错误，已交出它的分区，等待重启 | 它的 ERROR 日志；堆的大小（[Kubernetes](./kubernetes#memory)） |
| `error.type=wow.command.busy` 的 `wow.command.refusals` | 节点在负载下拒绝命令 | 节点数、存储的延迟 |

### 排查持续的 `Wow-Freshness: behind` {#triage-wow-freshness-behind}

当快照查询返回 `Wow-Freshness: behind`（见 [HTTP API](../reference/http#responses)）时，按以下四类原因逐项定位（停放条目与 Elasticsearch 被拒重写优先于 `rebuilding`）：

| 原因 | 确认方式 | 处置方式 |
| --- | --- | --- |
| 存在停放条目 | 检查 `wow.subscription.parked.aggregates > 0`（按 `wow.subscription` 标签区分）或 `POST /wow/ops/parked/list`，覆盖查询快照订阅、回填订阅与 `wow.snapshot.rewrite` / `wow.snapshot.rewrite:<store>`（`/actuator/health/wow` 的 `subscriptions` 仅覆盖运行中的订阅，不包含 `wow.snapshot.rewrite`） | 修复根因后重试停放条目（[ops 服务与控制台](./ops-console)）。在表已封口后重试 `wow.snapshot.rewrite` 中的旧形态快照时，`behind` 会在下一次每小时形态检查（或节点重启）后清除 |
| 订阅落后 | 在持有该分区的节点上通过 `GET /wow/ops/subscriptions` 确认分区的 `position` 仍落后于至少 1 分钟前观测到的 `head`（`wow.subscription.backlog` 增长只是线索而非直接证明）；并用 `/actuator/health/wow`（`ownership`、`subscriptions`）排查无属主、`paused`、`stalled`、`waiting` 或 `failing` 分区 | 恢复分区归属、解除下游故障或停滞、处置 `waiting` 日志尾随（[订阅落后](./troubleshooting#a-subscription-falls-behind)），或扩容处理能力 |
| Elasticsearch 重写跳过了被拒文档 | 节点 `ERROR` 日志记录映射重写跳过了不合映射的文档，且索引映射的 `_meta.wow_rewrite` 仍未清除 | 用符合映射的新值重新写入被拒聚合，然后重启或滚动一个 `ddl: auto` 节点使其重新加载 schema、重跑重写并清除 `_meta.wow_rewrite`——或直接重建索引（[后来映射的字段](./elasticsearch#field-mapped-later)） |
| 已存快照保留旧的 `schema_fingerprint` | 停放条目为 `0`、分区归属与检查点均健康，且 Elasticsearch 映射重写已无错完成（节点日志中没有被拒文档、`_meta.wow_rewrite` 已清除；重写不会更新 `schema_fingerprint`）。先排除近 1 小时内刚完成的 `wow.snapshot.rewrite` 重试或按请求重建（二者在下一次每小时形态检查或节点重启时才清除 `behind`）。否则常见来源有二：近期 `*State` 变更修改了 Manifest 中的 `state.fingerprint` 却未提高 `snapshot.stateRevision`（默认 `1` 时省略），或此前重建时跳过了某条 `wow.snapshot.rewrite` 停放条目留下旧形态快照 | 若未提高 `stateRevision`，请提高 `@AggregateRoot(stateRevision)` 并滚动发布，触发后台重建覆盖所有未重写快照（整表重建封口会立即唤醒形态检查：`rebuilding` → 短暂 `unknown` → `current`；见[调整状态结构](../guide/event-evolution#change-the-state-s-structure)）。若是跳过了重写条目：因重放或存储写入失败停放的，修复缺陷后通过 `POST /<context>/<aggregate>/wow.snapshot.rebuild-snapshot` 按请求重建该聚合（在下一次每小时形态检查或节点重启时清除 `behind`；见[快照：按请求重建部分快照](./replay#snapshots-rebuild-some-on-request)）；若因 `The log holds no stream of it.` 停放，按请求重建会原样保留该快照——请先确认事件日志完整，再提高 `stateRevision` 使重建重新停放该条目并重试以删除该孤立快照（或删除快照表并提高其代数） |
