---
title: 故障排查
description: 症状、原因和处置；节点无法启动、命令超时或被拒绝、订阅停放聚合或落后、分区没有属主。
outline: deep
---

# 故障排查

值班排查请先看下方速查矩阵，30 秒内锁定首查指标、接口与对应手册。Wow 节点返回的每个错误都携带标准错误码，完整列表见[错误码](../reference/error-codes)。

## 值班故障速查矩阵 {#on-call-triage-matrix}

| 现象 / 告警 | 首查指标或接口 | 立即动作与排查手册 |
| --- | --- | --- |
| 节点无法启动或反复重启 | 启动日志中的 `ERROR` 行 | 对照启动强校验报错（配置键、后端、格式、主题、Manifest）→ [节点无法启动](#a-node-will-not-start) |
| 命令返回 `504` / `503`（`wait.timeout`、`decide-timeout`、`unknown`） | HTTP problem 的 `code` 与最后阶段；节点 `WARN` 日志 | `wait.timeout` / `unknown` 请用**同一请求 ID** 安全重试；核查订阅积压与停放 → [命令超时](#commands-time-out) |
| 命令返回 `429` / `409` / `403` / `500` | HTTP problem 的 `code`；`wow.command.forward.failures` | 按错误码对照原因（限流、并发冲突、鉴权、事件不可读）→ [命令被拒绝](#commands-are-refused) |
| `wow.subscription.parked.aggregates > 0` | ops 控制台队列或 `POST /wow/ops/parked/list` | 先修复处理函数或下游故障，再重试停放条目 → [订阅停放聚合](#a-subscription-parks-aggregates) |
| `wow.subscription.paused.partitions > 0` | 订阅日志；`/actuator/health` 订阅详情 | 定位宕机的存储或下游服务，恢复后分区自动续跑 → [订阅对每个聚合都停下了](#a-subscription-stops-for-every-aggregate) |
| `wow.subscription.stalled > 0` | `GET /wow/ops/subscriptions`（`stalled`）；节点 `WARN` 日志 | 按日志中的聚合 ID 追踪卡住的外部调用，检查超时与中断处理 → [订阅在某个分区停滞](#a-subscription-is-stalled-in-a-partition) |
| `wow.subscription.backlog` 持续攀升 | `GET /wow/ops/subscriptions`（`failing`、`throttled`）；`wow.subscription.throttled.partitions` | 检查是否存在 `remedy` 人工项、慢下游或缺失索引，必要时扩容节点 → [订阅落后](#a-subscription-falls-behind) |
| 发布结束后 `wow.snapshot.incomplete > 0`，或 `maintenance` 健康 `DEGRADED` | `/actuator/health/wow`（`maintenance` 的 `fields`）；节点日志 `leaves … snapshots to a node of a newer release` | 核对所列事件字段是否存有值；前滚到会读它们的版本，或用 `@JsonIgnoreProperties` 点名放弃 → [不完整快照导致快照表持续重建](#incomplete-snapshots-keep-a-table-rebuilding) |
| `ownership` 健康 `DOWN` 或分区无属主 | `/actuator/health`（`ownership.leaseStore`）；节点 `WARN` 日志 | 检查节点间内部端口连通性（`wow.node.address`）或租约存储健康 → [分区没有属主](#a-partition-has-no-owner) / [租约存储失败](#the-lease-store-fails) |
| 跨上下文 Kafka 主题断档或解码失败 | `wow.subscription.offset.gaps`；`wow.subscription.undecodable.messages` | 调高保留期、同步对端 API 版本或用前缀隔离主题 → [另一个上下文的主题](#a-topic-of-another-context) |
| 节点运行期间命令主题增加了分区或被删除 | `wow.command.topic.mismatches`；`topics` 健康为 `DEGRADED`，且 `partitions` ≠ `expectedPartitions` | 不要重启节点，否则它们会拒绝启动。先停止发送方，再移动没有节点读取的命令 → [恢复被扩容的命令主题](./kafka#recover-a-grown-command-topic) |
| 查询返回 `429` / `504` / `400` / `500` | HTTP problem 的 `code`；日志中 `NonContiguousHistoryException` | 检查查询隔板/索引/重放上限；遇日志缺口立即停节点并恢复备份 → [查询被拒绝或很慢](#queries-are-refused-or-slow) |
| 快照查询持续返回 `Wow-Freshness: behind` | `wow.subscription.parked.aggregates`、`POST /wow/ops/parked/list`、`wow.subscription.backlog`、`_meta.wow_rewrite` 及 Manifest `state.fingerprint` / `snapshot.stateRevision` | 依次排查停放条目、订阅落后、ES 被拒重写或旧 `schema_fingerprint`（未升 `stateRevision` 或跳过的重写条目）→ [排查持续的 `Wow-Freshness: behind`](./observability#triage-wow-freshness-behind) |
| CoSec 网关偶发 `401 TOKEN_INVALID` | 网关日志与签发方/网关 NTP 时钟偏差 | 签发令牌时将 `iat` 提前 30 秒并校准时钟 → [CoSec 网关偶尔拒绝有效的令牌](#a-cosec-gateway-refuses-a-valid-token-now-and-then) |

## 节点无法启动 {#a-node-will-not-start}

宿主遵循“快速失败”原则，宁可拒绝启动也不带着隐患配置静默运行。请按启动日志定位原因：

| 启动日志提示 | 原因 | 处置方式 |
| --- | --- | --- |
| No durable backend（没有持久后端） | 非开发 profile 下未提供 `DataSource` 或 `MongoClient` Bean | 配置 `spring.datasource.url`（类路径含 HikariCP）或 `spring.mongodb.uri`，提供存储 Bean，或显式设置 `wow.backend: memory` |
| Nothing says who authorizes … of the public port（未说明公开端口由谁授权） | 非开发 profile 下，请求不由 CoSec 决定，且日志点名的某一类未说明：没有该类授权器 Bean，或只有运维命令授权器（`CommandAuthorizer.operational*`） | 注册日志点名的 Bean（端口对所有人开放或由其他网关决定时，用该类型的 `ALLOW_ALL`；只管运维时亦同），或交给 CoSec 决定（[说明由谁授权](./security#say-who-authorizes)） |
| The service has beans of … and no query plane（存在策略/读授权器但未开启查询面） | 关闭了查询面（`wow.query.enabled: false`），但仍注册了 `AccessPolicy` 或除 `ReadAuthorizer.ALLOW_ALL` 以外的 `ReadAuthorizer`——任何模式（含开发 profile 与 CoSec）都会拒绝启动，因为状态/版本/时间/追踪读取不会询问它们 | 开启查询面（`wow.query.enabled: true`），或移除这些 Bean 并在由其他网关决定或开放读取时注册 `ReadAuthorizer.ALLOW_ALL`（[说明由谁授权](./security#say-who-authorizes)） |
| The service's name is no name its nodes can state on the internal port | `wow.service`（或 `spring.application.name`）含非法字符（仅允许字母、数字、`.`、`_`、`-`）、非字母数字开头或超过 253 字符 | 重命名服务，确保所有节点及对端 `wow.callers` 一致 |
| Subscription group … has no checkpoint, while this store holds those of group … under another service's name | 服务曾以另一个名字在这个存储上运行，检查点和停放的聚合都存在那个名字下 | 以旧名字启动：`wow.service`（没有时为 `spring.application.name`）和构建里的 `wow { service }` 都用它；新服务使用自己的存储（[配置服务](./configuration#what-must-match-across-nodes)） |
| Unknown Wow configuration keys | `wow` 下存在拼错键（含任意大小写/环境变量形式 `Wow.…`、`wow_…`）、历史废弃键，或类路径缺少对应模块 | 修正键名、按日志链接迁移新键，或引入缺失模块（[配置服务](./configuration#keys-are-checked)） |
| Wow configuration values that cannot be read | 配置值与目标键类型不匹配（如应在映射/嵌套块位置写了标量，或依赖不作用于 Wow 配置的应用自定义转换器） | 按标准 Spring Boot 格式修正日志所指属性源中的值（[配置服务](./configuration#keys-are-checked)） |
| Wow configuration keys read wrongly | 宽松绑定产生冲突的重复映射项（如 `WOW_STORES_MAINSTORE_TYPE` 与 `wow.stores.main-store` 并存），或 Kubernetes Service 环境变量被误解析为 `wow.*` 键 | 按提示改写变量/配置项；若来自 K8s Service 环境变量，在 Pod 上设置 `enableServiceLinks: false` 或重命名 Service（[Kubernetes](./kubernetes#service-links)） |
| Wow configuration keys under an entry given an empty value | 映射项被置为空值（`basket: {}` 或空 `basket:`），导致 Spring 按默认值绑定并忽略所有来源下的子键 | 删除空值；若环境变量无法表达连字符键名（`ordering-service`），改为在 YAML 中给该项保留一个子键再用环境变量覆盖（[配置服务](./configuration#keys-are-checked)） |
| A value at wow itself, which nothing reads | 某属性源直接给根键 `wow` 赋了值（`wow: x`、`-Dwow=x`、`--wow=x`）；Wow 只读取 `wow.*` 子键（环境变量 `WOW` 不受拦截） | 移除直接赋给 `wow` 的值（[配置服务](./configuration#keys-are-checked)） |
| Wow configuration groups given an empty value | 配置分组为空值（如 `wow.cluster:` 后无子项），可能屏蔽所有来源下该分组的配置 | 删除空分组并填写具体子键（[配置服务](./configuration#keys-are-checked)） |
| Failed to bind properties under 'wow.…' | Spring Boot 在配置键检查前绑定宿主属性失败（如 `wow.peers.ordering.timeout: soon`，或名为 `wow-internal` 的 K8s Service 注入了 `WOW_INTERNAL_PORT=tcp://…`） | 填入合法类型值；若源自 K8s Service 变量，设置 `enableServiceLinks: false` 或重命名 Service |
| A subscription, aggregate or context the node does not serve | `wow.subscriptions`、`wow.aggregates` 或 `wow.contexts` 中声明了本节点不存在的名称 | 修正名称或删除陈旧配置 |
| No command transport | Saga 需要跨上下文发命令，但既未配置 Kafka 也未启用内存主题 | 配置 `wow.kafka.bootstrap-servers`，或在开发 profile 下使用进程内主题（`wow.transport`） |
| A missing topic, or a command topic with the wrong number of partitions | 开启了 `wow.kafka.ddl: validate`，而运维未按日志要求预建主题 | 创建主题，且命令主题分区数必须严格等于 `wow.log.partitions`（[Kafka](./kafka#creating-topics)）。分区更多的主题无法缩减：请[恢复它](./kafka#recover-a-grown-command-topic) |
| A structure of another format | 表/集合的 `wow_format` 版本不被当前 Wow 版本识别 | 改用写入它的 Wow 版本打开，或从空存储启动；严禁手工修改 `wow_format` |
| Node … runs Wow … and does not join the service's live nodes […] | 同一服务中有存活节点运行着另一个主版本或相差超过一个次版本的 Wow | 一次只升级或回退一个次版本，或先停止该服务的全部节点再启动。若点名的节点已被强制终止，等待最多 `wow.cluster.member-ttl`（默认 10 秒）让其成员记录过期后再重新启动（[两个版本并行](./upgrades#two-versions-side-by-side)） |
| The log of `<type>` is on the store …, but the store … holds its commits | 在类型第一次提交之后改了 `wow.log.store` 或类型自己的 `log.store`：节点会读取空日志，并开始第二份历史 | 重新指定保存这些提交的存储（[多个数据库](./postgresql#several-databases)） |
| The store … cannot say whether it holds commits of `<type>` | 节点启动时会问其他每个能保存日志的存储，只保存快照的也会被问到：它的账号读不了日志的登记表，或者它没有应答 | 给账号授予日志写明的权限（[PostgreSQL](./postgresql#manage-the-schema)、[MongoDB](./mongodb#several-databases)）；没有应答时，异常的 cause 说明原因，恢复这个存储后再启动 |
| its log stores record aggregate types its model does not know（WARN；`node.details.unmodelledLogTypes`） | 日志存储的登记表（`wow_log_aggregate`）里列着服务模型没有的聚合名或上下文名：可能是改名没留旧名、有意删掉了聚合，或回滚到了新增聚合之前的版本。节点照常启动 | 若是改了名，用 `@Name` 保留聚合旧名或用 `@BoundedContext(name)` 保留上下文旧名后重新部署；若是有意删除或由较新版本新增，保持现状即可（[Manifest 与兼容](../guide/manifest#the-compatibility-check)） |
| The contract and the types of its api module are of different versions | 类路径上只包含上下文契约所列类的部分版本（API jar 与 `contract` 分类器版本不一致，常见于 Maven） | 将 API jar 与其 `contract` 分类器对齐到同一版本（[构建因契约失败](#a-build-fails-over-contracts)） |
| The Manifest fragments could not be read: fragment … refers to schemas it does not hold | 本节点自有的 Manifest 片段引用了其自身 `$defs` 中缺失的 schema（多见于旧版 Wow Gradle 插件遗漏对端事件或定时命令 schema，或手工编辑片段） | 用当前版 Wow Gradle 插件（`me.ahoo.wow`）重新构建，或为手写片段补全所引用的 schema（[Manifest](../guide/manifest)） |
| The Manifest fragments could not be read: fragment … is not a Manifest: … is not a schema reference | 自有片段中的状态/命令/事件 schema 引用未使用 `#/$defs/<key>` 格式 | 使用 Wow Gradle 插件生成片段，或将引用改写为 `#/$defs/<key>` |
| The Manifest fragments could not be read: fragment … is not a Manifest: The Manifest holds schemas outside Wow's schema dialect: … | 自有片段中的 `$defs` 或内联路由 schema 使用了封闭方言之外的关键字或取值（如 `patternProperties`、`{"not": {}}`、拼错的关键字、未知 `x-wow-*` 或错误值类型） | 仅使用受支持的方言关键字修改 `wow { schemaOverrides }` 声明（或重新生成片段）（[声明 `schemaOverrides`](../reference/schema-and-serialization#declaring-schemaoverrides)） |
| The Manifest and the aggregate models disagree: … | 合并后的 Manifest 与加载的模型不一致（归属、ID 来源、访问属性、退役事件、命令/事件名称、旧名、创建方式、挂载、`@InternalCommand` 或 `@AggregateId`），源于过期构建产物、手改片段或依赖错版 API | 对模块执行干净构建（`generateWowManifestFragment`），或使手写片段与编译类保持一致（[Manifest 与兼容](../guide/manifest#the-start-holds-the-manifest-to-the-models)） |

## 命令超时 {#commands-time-out}

- **`wow.wait.timeout`（504）：** 表示等待超时，**不代表命令失败——命令可能已经提交**。响应体中会标明已到达的最后阶段。
  - **使用完全相同的请求 ID** 安全重试：若已提交，Wow 会按幂等重复请求直接返回原始结果。
  - 等待后续阶段（`HANDLED`、Saga 跳转或 `SNAPSHOT`）依赖订阅执行，请排查链路中是否存在停放或积压的订阅（[等待结果](../concepts/waits)）。
- **`wow.command.decide-timeout`（504）：** 决策函数运行超过 `wow.executor.decide-timeout`（默认 2 分钟）、存储中止了语句、查询超时、`withTimeout` 块超时，或者加载聚合的长历史超过了 `wow.log.read-timeout`，而日志一直在应答。**未提交任何事件。** 查看节点 `WARN` 日志定位阻塞调用；若某聚合决策确需更长耗时，单独调高 `wow.aggregates.[<context>.<aggregate>].decide-timeout`（[聚合](../guide/aggregates)）。若消息中写的是 `wow.log.read-timeout`，请为该聚合类型启用快照，或调高这个超时（它必须小于 `wow.wait.default-timeout`）。
- **`wow.command.unknown`（503）：** 提交结果不确定，或对 `SHARDED` 任务的命令只有部分分区实例接受了它（转发给属主超时、命令主题未确认、存储未返回追加结果、旧节点在滚动升级期间遇到由新版本通过 `@Alias` 改名后提交的重试，或新节点返回了旧节点不认识的状态）。
  - 使用**同一请求 ID** 重试始终安全（对 `SHARDED` 任务，problem 还会带上 `taken` 与 `total` 两个计数及未接受实例的原因：拒绝了该命令的实例在原因解决之前仍会给出同样的拒绝）。
  - *滚动升级 `@Alias` 改名或回滚：* 查看节点 `WARN` 日志确认未知的命令类型名（HTTP problem 的 `detail` 为通用文案）。完成滚动升级后，重试落到新节点即可自动恢复为幂等重复。若**回滚**到了改名之前的版本，集群中不再有节点认识新名称：HTTP 重试会持续返回 `503`，Saga、定时器与命令主题入口会在耗尽重试后停放。对于停放的 **Saga**（或任何滞留后续事件的条目），请升回带有 `@Alias` 认识该名称的版本并**重试**该条目——跳过停放的 Saga 会丢弃该源聚合滞留的后续事件以及处理函数尚未发出的后续命令（[失败与重试](../guide/failures#parked-aggregates)）。仅在不滞留其他事件的单条条目上（例如在事件日志中已确认提交的单条 `wow.commands` 命令或 `wow.timers.sends` 定时槽位），才可在明确该跳过会丢弃对应命令或槽位的前提下执行跳过。
  - *访问策略下移交聚合的边界情况：* 若重试一条在访问策略下移交过聚合的命令时无法重放移交前状态（超过 10,000 次提交或存在不可读事件），节点每次都会返回 `wow.command.unknown`：命令已提交，但无法确认当前调用方是否有权得知结果（见节点日志）。若经命令主题重读，每次重试都会停放在 `wow.commands` 下——请在事件日志中确认该请求已提交，随后跳过该台账条目即可（不会丢数据）。

## 命令被拒绝 {#commands-are-refused}

| 错误码 | 原因 | 处置方式 |
| --- | --- | --- |
| `wow.command.busy`（429） | 节点或聚合在途命令过多，或发往分区属主的转发过载（`wow.command.forward.failures` 且 `wow.outcome=busy`） | 按 `Retry-After` 重试；若持续出现则扩容节点（[伸缩与容量](./scaling#limits-a-node-enforces)） |
| `wow.aggregate.version-mismatch`（409；带 `If-Match` 为 412） | 聚合当前版本与客户端预期不符 | 重新读取最新状态后决定是否重试 |
| `wow.command.contended`（409） | 并发写入反复抢先赢得乐观锁版本 | 用同一请求 ID 重试 |
| `wow.command.request-id-reused`（409） | 请求 ID 已被其他已知命令类型或同类型另一聚合占用（MongoDB 上限于同一分区内：在另一个分区复用的请求 ID 识别不到，会提交；滚动升级期间任一侧命令名未知且不同时，改为返回 `503 wow.command.unknown`）。`CommandTransformer` 接手的请求，只要命令类型与指明的聚合（或都没有指明）和第一次相同，就不算复用，不论命令体里写了什么、转换器现在把它变成什么：以第一次的提交应答，标记为重复 | 为每条命令生成唯一请求 ID |
| `wow.command.request-voided`（409） | 唯一键预留在提交前过期，且另一聚合抢占了该键，导致本次请求永久作废。在 MongoDB 上，同一个请求 ID 发给位于不同日志分区的两个聚合 ID，也会这样作废自己较早的那次尝试 | 使用**新**请求 ID 重新发送命令，每条命令一个 |
| `wow.aggregate.forbidden`（403） | 创建命令指向了其他属主/空间的聚合（其他命令会返回 `404 wow.aggregate.not-found`），或在访问策略下调用方可读但无权修改/创建/变更其访问属性 | 核查调用方作用域与目标 ID（[内核检查什么](../guide/ownership#what-the-kernel-checks)），或核对策略 `write` 规则与声明（[策略在哪里生效](../guide/ownership#where-a-policy-applies)） |
| `wow.auth.forbidden`（403） | 授权器拒绝调用方执行该命令 | 检查调用方角色或授权策略 |
| `wow.call.command-forbidden`（403） | 对端服务调用了未在其 `wow.callers` 中放行的命令 | 在目标服务的 `wow.callers` 中添加该命令 |
| `wow.storage.unavailable`（503） | 底层存储不可达，或日志读取在 `wow.log.read-timeout` 内没有得到任何应答（命令加载状态时日志持续应答但超过该时限，返回的是 `504 wow.command.decide-timeout`） | 排查数据库状态；用同一请求 ID 重试 |
| `wow.node.standby`（503） | 节点处于迁移切换待命状态 | 在切换窗口激活节点（[部署模型](./topology#standby-for-a-migrations-cut-over)） |
| `wow.node.starting`（503） | 节点先打开内部端口，仍在完成启动初始化（待命判定、存储 schema、主题检查） | 无需干预，Wow 客户端会自动切往其他节点；若持续不恢复请查启动日志 |
| `wow.command.failed`（500，`"stored event '…' at revision … could not be read"`） | 状态重放时无法解码或升级历史事件（如未加 `@Upgrade` 就改名或收窄了字段） | 为指定修订号补充 `@Upgrade`（或恢复 schema 兼容），发布后重试；本次命令未提交（[事件演进](../guide/event-evolution)） |
| `wow.aggregate.history-incomplete`（500） | 聚合的事件日志缺失某个版本或同一版本存在多条，而命令重建状态时需要它 | 未提交任何内容；在日志恢复之前不要重试——排查误删或错误恢复来源，停掉所有节点并恢复完整备份（[见下文](#queries-are-refused-or-slow)） |

## 订阅停放聚合 {#a-subscription-parks-aggregates}

当 `wow.subscription.parked.aggregates > 0` 时，ops 控制台会列出受影响的聚合、错误摘要及停放时的精确版本号：

1. **先修复根因：** 发布修复后的处理函数，或恢复故障下游系统。
2. **再重试停放条目：** 订阅会从停放版本重新按序读取该聚合事件流（[ops 服务与控制台](./ops-console)）。

**需要留意的特殊停放场景：**

- **Saga 拒绝：** 派生命令被拒绝且无匹配的 `@OnRejected` 处理器（或未通过 `rejected.accept(...)` 接受该错误码）时，无论本上下文还是跨上下文，源聚合均停放在**派生处理函数的订阅**下，重试可重新派生命令。仍停放在 `wow.receipts.<context>` 下的拒绝（补偿命令拒绝，或派生处理器已移除/不再匹配/源无法按版本重读）会标为 `unrecoverable`，等待运维跳过或发版解决。同步调用的命令被拒绝且无处理器时同样停放聚合（[失败与重试](../guide/failures)）。
- **跨上下文事件修订号：** 类型化处理器遇到无法读取的修订号会停放记录，原因中注明记录修订号、契约修订号与类可读最早修订号。若记录修订号**更新**，升级生产者契约后重试；若记录修订号**更旧**（低于类可读范围），换用事件类带对应 `@Upgrade` 的契约后重试，否则跳过或改用整流 `PublishedEvent` 处理器（[发布与消费事件流](../guide/published-streams#events-the-subscriber-has-no-class-for)）。若类上 `@Upgrade` 抛异常，在生产者 `api` 模块修复并更新依赖后重试。
- **命令入口（`wow.commands` / `wow.ledger.commands`）：** Broker 可达但回执写入失败时停放命令（`receipts topic '…' is missing while the broker answers` → 创建回执主题；`has too few partitions` → 把它的分区加到至少与读取它的上下文的日志一样多；`does not take writes of this node while the broker answers` → 授予 `Write` 权限或恢复分区 Leader/ISR），随后重试或等待自动重试。重试会对被拒命令重新决策并补发回执（若期间有其他提交改了状态，按最新状态决策并可能提交），对已提交命令按重复请求补发回执；选择跳过会永久丢弃回执，导致发送方 Saga 永远收不到结果（[Kafka](./kafka#topics)）。若转发来的调用方请求因本服务授权器抛异常而失败（`AuthorizerFailedException`），同样会停放在此——请修复授权器使其返回拒绝而非抛异常后再重试（[安全](./security)）。
- **无主题的 `accepted` 异步命令（`wow.commands.accepted`）：** 停放那些无 Kafka 命令主题、已以 `accepted`（`202`）应答、但在节点有界重试后仍失败的命令对应的聚合。条目为 `skipOnly`（不保存命令体，也不阻塞后续命令或订阅）：从原因中查看命令类型、命令 ID、请求 ID 与失败码，如仍需要则让发送方重发，再跳过该条目。若 `executor` 健康处于 `DEGRADED` 且 `accepted.waitingForLedger > 0`，说明失败台账存储不可达，恢复后会自动补写缓存条目（若 `accepted.overflow > 0`，请查节点 `ERROR` 日志确认超出上限而丢失的命令，且 `executor` 会保持 `DEGRADED` 直到重启）。必须挺过节点停止或长时间宕机的聚合请走 Kafka 命令主题路由（[Kafka](./kafka#durable-command-intake)）。

### 某次提交丢了它预留的键 {#a-commit-lost-its-reserved-key}

一个聚合的某次提交预留了某个[唯一键](../guide/unique-keys)，现在这个键却已不归它，而它从未释放过：内置的 `wow.reservation` 订阅会立刻停放这个聚合，并标记为不可恢复。预留过期不会造成这种情况；`wow_reservation__…` 的某一行被手工改动或删除，则有可能。这个条目的其他键会先处理完。原因写明键的命名空间、这个聚合，以及现在持有这个键的聚合，或者说明没有聚合持有它，但从不写出键：从聚合的状态里读出这个值。重试本身拿不回键。由你决定这个值归哪个聚合：

- **归另一个，或者都不归：** 给停放的聚合发一条命令，让它的决定释放这个键，例如重命名，然后重试这个条目。此后已释放的键不再算丢失。
- **归停放的这个：** 有另一个聚合持有这个键时，先让那个聚合释放它。然后先跳过这个停放的条目，再给停放的聚合发一条重新预留这个键的命令，这样 `wow.reservation` 会把这次新提交确认为 `conf`（如果先预留再跳过，新提交也会一起被跳过，键只能靠它的 hold 护着）。

## 部署之后订阅重新开始了 {#a-subscription-starts-over-after-a-deploy}

若发布后 Saga/Reactor 跳过事件或投影从头重建，且启动日志提示某订阅组 `has checkpoints of subscriptions it no longer has`，说明处理器或处理函数被重命名或移动了上下文。订阅名称即其身份标识，请在改名后的类或函数上用 `@Name` 钉住原名并重新部署，订阅即可从旧检查点继续（[改名与回卷](./ops-console#rename-and-rewind)）。期间新名称已处理的事件保持已处理状态。

## 订阅对每个聚合都停下了 {#a-subscription-stops-for-every-aggregate}

当 `wow.subscription.paused.partitions > 0` 时，订阅判定发生了全局系统性故障（如存储或下游服务不可用），因此暂停整个分区且不逐个停放聚合。请从订阅日志定位故障依赖并恢复，分区会自动续跑。

若暂停是系统基于连续多聚合失败推断触发（例如日志提示因 3 个聚合连续失败暂停，无明确系统性异常），且 1 分钟内探测始终无成功（`wow.subscription.systemic.max-inferred-pause`），Wow 会自动解除暂停并将失败聚合记入台账停放，避免处理函数自身 Bug 被掩盖。

## 订阅在某个分区停滞 {#a-subscription-is-stalled-in-a-partition}

当 `wow.subscription.stalled > 0` 且健康详情在 `stalled` 中列出某分区时，说明一次处理尝试已耗时达到或超过 `wow.subscription.stalled-after`（默认 1 分钟）。节点会打印一条含订阅、分区与聚合的 `WARN` 日志，恢复时再记一条。

- 分区检查点会等待该次尝试完成；一旦其后排队条目达到 `wow.subscription.max-in-flight`，分区将停止拉取新条目。
- 尝试默认在 5 分钟后超时，重试耗尽后停放该聚合（每次尝试独立上报，间隔期告警自动清除）。
- 若处理函数吞掉中断或缺少超时控制导致无限停滞，请按 `WARN` 日志中的聚合 ID 定位阻塞调用。确需长耗时执行的任务请同步调高 `stalled-after` 与超时时间（[失败与重试](../guide/failures)）。

## 订阅落后 {#a-subscription-falls-behind}

`wow.subscription.backlog` 持续上涨且 `subscriptions` 健康降级，说明消费速度跟不上日志写入速度（外部调用慢、目标存储缺少索引，或下游反压导致 `wow.subscription.throttled.partitions > 0`）。优先优化处理函数性能，再通过增加节点打散分区（[伸缩与容量](./scaling#subscriptions)）。

健康详情列在 `failing` 下的分区完全未在消费：查看订阅日志，读取恢复后会自动续跑。若包含 `remedy` 字段，则需要人工介入（例如日志恢复后清理残留的 Redis 状态视图缓存键，见[恢复之后](../guide/extensions/cocache#after-a-restore)）。

健康项列在 `waiting` 下的日志分区已落后于日志头部且无在途条目满一分钟：尾读停在缺失的序号，或未记入 `wow_log_aggregate` 的日志表或集合上。查看节点写明分区与序号的警告（[尾随停在没有块持有的序号上](./mongodb#a-tail-that-waits-at-a-sequence-no-block-holds)、[管理 schema](./postgresql#manage-the-schema)）。

## 不完整快照导致快照表持续重建 {#incomplete-snapshots-keep-a-table-rebuilding}

节点的类不认识已存事件的某个字段时，会略过它计算状态，并把快照标为不完整。只有认识该字段的节点才会重写它，在此之前快照表一直处于重建中（`Wow-Freshness: rebuilding`）。滚动升级期间，新版本节点会自动完成重写。全量回滚之后，或导入的字段没有任何版本读取时，没有节点能重写，三个信号会一直存在：

- `wow.snapshot.incomplete > 0`：按聚合与存储统计这样的快照。
- `maintenance` 健康在本节点持续将该表留置满 15 分钟仍未收尾后变为 `DEGRADED`，并在 `fields` 中列出不认识的字段，各写作 `<Event>:<class>.<field>`，至多 128 个。超过 15 分钟的滚动升级或金丝雀发布也会让旧节点变为 `DEGRADED`；新版本节点让表收尾后即恢复。
- 节点日志重复打印 `The rebuild of … leaves … snapshots to a node of a newer release`，此后为 `WARN` 级别。日志至多列出 5 个字段，完整列表见 `maintenance` 健康。

事件日志仍保有每个值。先在该类型的已存事件中核对所列的每个字段是否存有非空值，再决定：

- **这些值有用：** 前滚到事件类会读取该字段的版本。它的节点会自动重写快照并让表收尾。
- **不再有版本要读该字段：** 在字段名所示的类上用 `@JsonIgnoreProperties("field")` 点名放弃它，然后重新部署。随后的维护轮次会让表收尾。

`fields: many` 表示不同的字段超过 128 个，通常是某个类把映射的键当作字段来读：请改用 `Map` 属性读取它们。

## 分区没有属主 {#a-partition-has-no-owner}

若 `ownership` 健康为 `DOWN` 或某节点下线后部分聚合命令变慢，请等待 `wow.cluster.lease-ttl`（默认 10 秒）让失联节点租约过期并自动重平衡。若仍未恢复：

- **节点间内部端口不通：** 检查网络策略与各节点公布的 `wow.node.address`（开发 profile 下未设 `wow.internal.host` 时默认绑定并公布 `127.0.0.1`）。
- **租约存储故障：** 查看 `ownership` 健康详情中的 `leaseStore` 字段（[租约存储失败](#the-lease-store-fails)）。

## 租约存储失败 {#the-lease-store-fails}

租约存储异常时，节点会暂缓发起新的租约获取（[租约存储失败时](./topology#while-the-lease-store-fails)），并打印一次 `WARN` 日志：

```text
node-1 holds back its lease acquisitions in shop-service on its lease store: renewing 21 leases of shop-service/shop for 7s failed. It asks one again within 1s, then one at a time until the store answers.
```

日志会点明首发故障类型（获取、续约、心跳或续约超时余量）。期间租约失效的分区会逐一记录停止（`"has not renewed the lease of partition … it stops the partition"`），同时节点以单次探测方式低频重试。存储恢复响应后，节点打印 `INFO` 日志：

```text
node-1 acquires leases in shop-service again: its probe, an acquisition of partition 2 of shop-service/shop, was answered, 117.6s after its lease store first failed (8 failed calls).
```

并在下一次调和时重新接管缺失分区（若期间未丢失分区，恢复日志会写明成功的探测调用，如 `"a heartbeat succeeded"`）。这两条日志之间请直接排查**底层存储**而非 Wow：MongoDB 中含仲裁节点的副本集丢失一个数据节点后将无法确认多数派写入（[生产环境中的 MongoDB](./mongodb#in-production)，节点启动时已告警 `"connects to a replica set with an arbiter"`）；PostgreSQL 请检查主库及网络连通性。

## 另一个上下文的主题 {#a-topic-of-another-context}

| 现象 | 原因 | 处置方式 |
| --- | --- | --- |
| 节点启动后持续未就绪 | 跨上下文主题订阅仍在加入租约组 | 等待加入完成，或设置 `wow.health.topics.required: false` |
| `wow.subscription.offset.gaps > 0` | Broker 保留策略删除了尚未消费的偏移量 | 提高主题保留期，并确定 `wow.kafka.offset-gap` 策略（[Kafka](./kafka#reading-other-contexts-streams)） |
| `wow.subscription.undecodable.messages > 0` | 遇到当前版本无法解码的消息 | 升级消费方对端 API，或排查写入方是否发送了未知格式 |
| 订阅停止并报错记录非 Wow 信封 | 其他生产者（如共用 Broker 的 9.x 服务）写入了同一主题 | 通过 `wow.kafka.topics.prefix` 隔离不同服务的主题（[Kafka](./kafka#reading-other-contexts-streams)） |

## 构建因契约失败 {#a-build-fails-over-contracts}

领域模块与服务构建会在编译期校验跨服务契约完整性（[一份契约](../concepts/contract#contracts-between-services)）：

- **经由两份契约的任务环：** 两个领域模块互相依赖对方生成的视图或契约（`<State>View`、`<Context>Contract`），导致 Gradle 在执行前报循环依赖：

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

  在代码层打破循环：让其中一方改通过事件或查询读取对方数据，而不再依赖其生成的视图（仅依赖对方命令、事件与值类型永远不会成环）。
- **`"…which no peer contract on the class path lists as an event: it is in <module>, whose api module carries no contract listing it."`** 该 API 模块发布时未附带契约（如 `-Pwow.contract.publish=false` 或未声明 `wowContract`）。改为依赖其完整发布版。
- **`"Unable to find a variant of '<group>:<artifactId>:<version>' with the requested capability: feature 'contract'"`**（列出 `<group>:<项目名>-contract`）：该模块由 `10.0.0-beta.8` 插件发布且 `artifactId` 与项目名不同。用新版插件重新发布，或临时声明 `capabilities { requireCapability("<group>:<项目名>-contract") }`（Maven 的 `contract` 分类器不受影响）。
- **`"No Manifest fragment and no model provider: the module declares 0 @BoundedContext that KSP handed the processor…"`** 在模块内声明一个 `@BoundedContext`（或配置 `wow { context = "…" }`）；若移动源码根目录后受 KSP 增量缓存残留影响，执行干净构建或为 KSP 任务加上 `--rerun`（声明多个 `@BoundedContext` 时请配置 `wow.context` 消除歧义）。
- **`"…in a build run with -Pwow.contract.publish=false…"`** 该标志仅发布 API 类型，构建服务时请去掉它。
- **`"…the contract and the types of its api module are of different versions."`** 消费方可以持有契约但不带任何类型（纯 JSON 访问），或持有完整匹配版本，但不能混用半套类型。请统一 API jar 与 `contract` 分类器的版本。

## 查询被拒绝或很慢 {#queries-are-refused-or-slow}

- **部署外的存储改动需重启节点生效：** 每个节点仅在查询 schema 首次编译时读取一次存储索引与映射。手工增删文本索引或就地修改 Elasticsearch 映射 / `max_result_window` 后，需重启节点才会生效。
- **限流与超时：** `wow.query.busy`（429）表示触及存储查询隔板上限（日志追加受压时上限会自动下调）。`wow.query.timeout`（504）表示查询超出时间预算——请收窄查询条件而非盲目重试，并为查询配置独立连接池或只读副本（[PostgreSQL](./postgresql#size-the-pools)）。
- **历史重放上限：** 按版本/时刻读状态或查轨迹返回 `wow.query.invalid`（400，违规项 `replay-too-long`），说明从版本 1 重放所需提交数超过了 `wow.query.state.max-replay`（默认 `10,000`）。改用无此上限的事件查询，或在确有深历史读取需求时调高该阈值（[读取状态](../guide/reading-state#replaying-is-bounded)）。
- **事件历史缺口或重复：** 状态读取、轨迹或命令返回 `500` 与 `wow.aggregate.history-incomplete`（`detail` 写明聚合与版本）且日志出现 `NonContiguousHistoryException`，说明事件日志缺失了某版本或存在重复版本。需要重放该缺口的命令（未提交任何内容，重试同样失败）与订阅会失败并停放（越过缺口的快照读/命令不受影响）。Wow 仅追加事件，请立即排查误删或错误恢复来源，停掉所有节点并恢复完整备份（[恢复数据库](./backup#restore-a-database)）。

## CoSec 网关偶尔拒绝有效的令牌 {#a-cosec-gateway-refuses-a-valid-token-now-and-then}

有效令牌偶发 `401 TOKEN_INVALID`（每百次调用约几次，且集中在整秒边界前如 `x.988–x.999 s`），原因是**令牌签发方时钟比 CoSec 网关略快**。CoSec 严格拒绝 `iat`（签发时间）位于网关未来的令牌且无容差配置，仅 3 毫秒时钟偏差就足以触发拒签。在网关支持时钟偏差容差之前（Ahoo-Wang/CoSec#1666），签发令牌时请将 `iat` 回调 30 秒，并保持各节点 NTP 时钟严格同步。
