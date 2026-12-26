---
title: V10 中的 9.x 能力
description: 逐项对照 Wow 9.x 每项面向用户的能力在 V10 中的去向：保留、替代、放弃，或规划在后续 10.x 版本中提供。
outline: deep
---

# V10 中的 9.x 能力

动工迁移前，先对照本表盘点你的服务用到了哪些 9.x 能力，避免改代码或切换当天才发现方案差异。完整的迁移路线和工具成熟度见[从 9.x 迁移](./)。

每行标注了对应能力在 V10 中的去向：

- **保留**：V10 继续提供，定位一致。
- **替代**：V10 换用更简洁的新机制；`wow-migrate` Skill 会协助改写相关代码。
- **放弃**：V10 有意移除；说明栏给出推荐替代做法。
- **10.x**：暂未进入 10.0，规划在后续 10.x 次版本提供。

## 命令 {#commands}

| 9.x 能力 | V10 去向 | 说明 |
| --- | --- | --- |
| 命令网关：发送、等待、执行 | 保留 | 全面基于协程；结果以命令结果流（Flow）返回。 |
| Reactor 形态的命令网关 | 放弃 | 在协程中调用 `CommandClient`，或用 `.asFlux()`（`kotlinx-coroutines-reactor`）将 `stream` 转成 Flux。处理函数仍可通过 `wow-reactor` 返回 `Mono` 或 `Flux`。 |
| 等待阶段 `SENT`、`PROCESSED`、`SNAPSHOT`、`PROJECTED`、`EVENT_HANDLED`、`SAGA_HANDLED` | 替代 | 精简为三个阶段：`accepted`、`committed` 与 `handled(subscription)`，默认为 `snapshot`，线上均使用小写。见[等待结果](../concepts/waits)。 |
| 等待链尾部请求头（`Command-Wait-Tail-*`） | 替代 | 多跳 `Wow-Wait` 等待计划。 |
| 跨上下文等待 | 保留 | 等待信号直达发起节点。 |
| 用 SSE 流式返回结果 | 保留 | 每到达一跳推送一条事件。 |
| 请求 ID 幂等 | 保留 | 请求 ID 在每个租户与聚合类型下唯一（MongoDB 上为每个分区）；复用于其他已知命令类型或聚合时直接拒绝（滚动升级 `@Alias` 改名期间若任一侧命令名未知且不同，则返回 `503 wow.command.unknown`）。 |
| 布隆过滤器幂等检查 | 替代 | 缓存中的聚合直接从日志保留最近请求；其余请求由存储层回答。 |
| 命令改写器（`CommandBuilderRewriter`） | 替代 | 准入阶段的命令转换器，但不能修改命令身份。如需发命令，像普通 Bean 一样通过构造参数注入 `CommandClient`；如需拒绝命令（如查询不到目标），调用 `reject(code, message)` 并使用所挂载聚合声明的错误码，抛出其他异常一律返回 500（[在转换器中拒绝](../guide/rejections#reject-in-a-transformer)）。 |
| 挂载到其他聚合的命令（`@AggregateRoot(commands)`） | 替代 | 使用 `@MountedCommand`；不指明目标聚合的命令使用 `@Unaddressed`。 |
| 命令校验（Jakarta Bean Validation） | 替代 | 准入阶段统一校验：命令类上的 Jakarta 约束对所有来源（HTTP、进程内、Saga、定时器、其他上下文）生效，不通过时返回 `wow.command.invalid`（400）。依赖聚合状态的业务规则改为拒绝。 |
| `@VoidCommand` | 放弃 | 发送命令并只等待至 `accepted` 即可。 |
| 自定义路由（`@CommandRoute`、`@AggregateRoute`） | 放弃 | 路由完全由 Manifest 派生：`POST /{context}/{aggregate}/{id}/{command}`（创建命令不带 `{id}`）。 |
| 禁用 HTTP 路由的命令（`@CommandRoute(enabled = false)`） | 替代 | 仅限平台内部发送的命令改用 `@InternalCommand`：公开端口不暴露路由，内部端口仍受理对端服务调用（[只在内部受理的命令](../guide/aggregates#keep-a-command-internal)）。原本由手写用户路由转发的命令保持公开走生成路由，原路由逻辑改由转换器或 `Wow-Scope` 承担（[路由、租户与所有权](./source#routes-tenancy-and-ownership)）。 |
| `Command-*` 请求头 | 替代 | 改为 `Wow-Wait`、`Wow-Wait-Timeout`、`Wow-Request-Id`、`If-Match`、`Wow-Scope`、`Wow-Space`。 |
| 请求头别名 | 放弃 | 在 API 网关层改写请求头。 |
| 从请求头复制请求事实 | 保留 | 按配置的请求头白名单提取，外加已认证应用、远程地址与 User-Agent。 |
| 命令操作人 | 保留 | 随每次提交持久化记录。 |
| 全局及按聚合 ID 生成、CosId | 保留 | 决定函数内也可通过 `DecideScope` 直接获取。 |
| `GET /wow/id/global` | 放弃 | 已移除：V10 内部不再使用，也无需向任意已认证调用方开放全局 ID 签发端点。服务内请通过 `DecideScope.ids` 或 `GlobalIdGenerator` 生成。 |
| 命令批处理 | 替代 | 由分区属主自动批量提交。 |
| 额外命令结果（`CommandResultAccessor`） | 替代 | 决定函数通过 `DecideScope` 写入额外结果；不持久化，因此重复请求不会再拿到它们。 |
| 跨聚合唯一键（`PrepareKey`、`@PreparableKey`） | 替代 | 在决定作用域内申请预留键并存放在日志旁；`migrate-data` 会导入 9.x 已确认的键。 |
| 查询 `PrepareKey` 及其值、TTL | 放弃 | 将键保存在聚合状态中按字段查询；需要 TTL 时，通过定时命令在决定函数中释放该键。 |
| 期望版本 | 保留 | 改用 `If-Match`；版本冲突返回 412。 |
| 命令总线：内存、本地优先、Kafka | 替代 | 默认经集群通道分区路由；需要持久摄入时按聚合类型走 Kafka 命令主题。 |
| Redis 命令总线 | 放弃 | — |
| 统一命令端点（`/wow/command/send`） | 替代 | 每条命令独立路由。 |
| 命令过滤器与埋点 | 替代 | 统一观测端口，由 `wow-observability` 模块实现。 |
| 错误码到 HTTP 状态映射 | 保留 | 通过 `@ErrorCode` 声明或按错误码配置。 |
| 领域异常转 `ErrorInfo` | 替代 | 决定函数直接返回带已声明错误码的拒绝。 |
| 其他异常转 `ErrorInfo`（`ErrorInfoConverterFactory`，经 `ServiceLoader`） | 替代 | 按顺序执行的 `ProblemMapper` Bean 将应用自身异常映射为错误码；命令失败仍作为命令结果返回（[HTTP API](../reference/http#mapped-failures)）。 |

## 领域模型 {#domain-model}

| 9.x 能力 | V10 去向 | 说明 |
| --- | --- | --- |
| 核心注解 | 保留 | 仍在同一包下，更精简且重新设计。 |
| 事件修订号与升级器（`EventUpgrader`） | 替代 | `@Revision`、`@Upgrade` 与 `@Alias`。 |
| 丢弃事件（`DroppedEvent`） | 替代 | 在 `@AggregateRoot` 上声明退役事件。 |
| 固定租户（`@StaticTenantId`） | 替代 | 在宿主配置中按聚合类型指定固定租户。 |
| 固定聚合 ID（`@StaticAggregateId`） | 放弃 | — |
| 所有者与空间策略（`@AggregateOwner`、`@Spaced`） | 替代 | 按聚合类型声明归属（`OWNER` 或 `TENANT`）；作用域来自调用方。见[身份、租户与访问](../concepts/identity)。 |
| 命令体中的聚合 ID（`@AggregateId`） | 保留 | 命令体指明聚合时路由不带 `{id}`，Saga 与客户端发送时无需传路径 ID；计算型 ID 由服务端算出。 |
| 命令字段上的租户、所有者与版本（`@TenantId`、`@OwnerId`、`@AggregateVersion`） | 放弃 | 租户与所有者取自调用方，期望版本取自 `If-Match`。 |
| 从状态推导标签（`StateAggregateTagsExtractor`） | 替代 | 访问属性：在状态上标注 `@Access` 的成员（[声明访问属性](../guide/ownership#declare-access-attributes)）。 |
| 打标签（`ApplyResourceTags`） | 替代 | 由聚合自己的领域命令与事件更新 `@Access` 状态字段；数据迁移会将 9.x 标签映射过来（[标签与基于属性的访问](./source#tags-and-attribute-based-access)）。 |
| 生命周期命令：删除、恢复、转移所有者或空间 | 保留 | — |
| `@EntityObject`、`@ValueObject`、`@Order`、`Identifier` | 放弃 | — |
| `@OnError` | 放弃 | 改为从决定函数返回拒绝（需留痕时携带事件）；补偿逻辑移至 Saga 的 `@OnRejected` 处理函数。 |
| Java 编写的领域模型 | 放弃 | 不支持：Wow 10 领域语言为 Kotlin，迁移时需将领域改写为 Kotlin。Kotlin 领域仍可在命令、事件或状态中引用第三方库的 Java 类型。 |
| 注入命令函数的领域服务 | 保留 | 通过生成的模型工厂一次性绑定。 |
| 错误事件（`IgnoreSourcing`） | 替代 | 携带事件的拒绝（`reject(code, message, events)`），每个事件须有演化函数（不改状态可留空）并在 `@OnCommand(produces = […])` 中声明，随拒绝一并提交（[拒绝](../guide/rejections#reject-with-events)）。 |
| 独立状态类的聚合 | 保留 | — |
| `@AfterCommand`、`@Blocking`、`@CreateAggregate`、`@AllowCreate` | 保留 | — |
| 快照系统字段 `eventId`、`snapshotTime`、`eventTime` | 替代 | `firstEventTime`、`lastEventTime`、`operator`、`firstOperator` 等 V10 快照字段。 |

## 事件与存储 {#events-and-storage}

| 9.x 能力 | V10 去向 | 说明 |
| --- | --- | --- |
| MongoDB 事件存储 | 保留 | 与 PostgreSQL 并列为一等日志后端。 |
| Redis 事件与快照存储 | 放弃 | `migrate-data` 仅读取 9.x MongoDB 存储：先在 9.x 中将 Redis 数据迁入 MongoDB。 |
| Elasticsearch 事件存储 | 放弃 | Elasticsearch 只接收快照与事件流的检索副本，绝不承载事件日志。迁移前先将 9.x 数据迁至 MongoDB。 |
| MongoDB 快照存储 | 保留 | 同时支持 PostgreSQL。 |
| Elasticsearch 快照存储 | 保留 | 可作为聚合唯一的快照存储（`snapshot.store`），搭配 MongoDB 或 PostgreSQL 日志（[作聚合唯一的快照存储](../operate/elasticsearch#only-snapshot-store)）。若命令链路不能依赖 Elasticsearch，则把快照留在数据库并在 Elasticsearch 保存查询副本（`query.snapshot.store`），详见[唯一的存储，还是一份副本](../operate/choosing-storage#only-store-or-copy)。 |
| 快照策略（每 n 个版本） | 替代 | 每个版本均写快照，按聚合批量落盘。 |
| 关闭某聚合的快照 | 保留 | V10 新增能力。 |
| 按聚合路由存储（`storage-routing`） | 保留 | 命名存储池，按聚合分别指定日志与快照存储。 |
| 重新生成单个或批量快照 | 保留 | 提供系统命令，且状态修订号提升时自动重建。 |
| 历史状态：按版本、按时间、轨迹 | 保留 | `GET …/state?version=`、`?at=` 与 `…/state/trace`。 |
| 读取单聚合事件流 | 保留 | `events` 查询模型。 |
| 恢复或跳过失败处理 | 替代 | 按聚合停放与失败台账，通过 ops 服务治理。 |
| 按版本区间定向重放；批量重发状态事件 | 10.x | 在此之前可通过重试停放聚合或重建整个订阅处理。 |
| 向单个处理函数重发已存事件（`DomainEventCompensator`）做回填 | 替代 | 用 Saga 的 `@OnSchedule` 作业返回命令并按需运行，读模型则用新投影：Saga 或反应器无论怎样声明 `start`，都会跳过导入的历史。见[处理器](./source#processors)。 |
| 领域事件总线与状态事件总线 | 替代 | 日志即总线；跨上下文通过 Kafka 发布的事件流通信。见[日志就是总线](../concepts/event-log)。 |
| 自动创建集合与索引 | 保留 | 由存储层的 DDL 配置统一管理。 |

## 处理器与订阅 {#processors-and-subscriptions}

| 9.x 能力 | V10 去向 | 说明 |
| --- | --- | --- |
| Saga、投影、事件处理器 | 替代 | `@Saga`、`@Projection` 与 `@Reactor`；每个处理函数默认是独立订阅、各有检查点。V10 不保证两个独立订阅之间的执行顺序（同一聚合亦然），彼此有先后依赖的步骤应合并到同一个处理函数，或由同一 Saga 中共享订阅的处理函数完成（[处理函数之间的顺序](../guide/sagas#order-between-handlers)）。 |
| `@OnStateEvent`、`@OnMessage` | 替代 | 统一为 `@OnEvent`，接收 `StateEvent` 或其中单一事件类型。 |
| 处理其他上下文的事件 | 保留 | 消费对端发布的事件流。 |
| 将对端事件解码为共享类 | 保留 | 在类路径引入对端上下文的 api jar。 |
| `@Retry`：次数、退避、超时 | 替代 | V10 `@Retry`（可按订阅覆写），用尽后进入停放聚合的长周期重试。 |
| 可恢复与不可恢复异常类 | 保留 | 在 `@Retry` 上声明，并支持可插拔失败分类器。 |
| 指定订阅起始位置 | 保留 | V10 新增：可在处理函数上声明或通过配置指定。 |
| 外部调度器周期作业（Simba、`@Scheduled`） | 替代 | Saga 的 `@OnSchedule` cron 作业，无需外部锁。需等待每条命令结果再发下一条的作业留在外部，经 `CommandClient` 调用。见[定时命令](../guide/scheduling)。 |
| 处理器过滤器、拦截器、`@Order` | 放弃 | — |
| 跳过无法解码的 Kafka 消息 | 替代 | V10 停放记录键指向的聚合直至运维跳过；键未指向聚合的记录直接越过。 |
| 在处理函数内读取其他聚合状态或发起查询 | 替代 | 处理器内直接注入类型化查询 API。 |

## 查询 {#queries}

| 9.x 能力 | V10 去向 | 说明 |
| --- | --- | --- |
| 单条、列表、分页、游标、计数与聚合查询 | 保留 | — |
| 过滤表达式、相对时间、元数据过滤、聚合窗口 | 保留 | — |
| `Condition` 协议 | 放弃 | 改用过滤表达式；Skill 会自动改写条件。 |
| Kotlin 查询 DSL 与生成的 `<State>Properties` | 保留 | `sort` 和 `projection` 统一与 `filter` 一样使用 `"state".path { }` 取代 `nested(...)`；`beforeNow`、`afterNow` 接收 `kotlin.time.Duration`。 |
| 在事件或状态中保存 Wow 查询类型（`Condition`、`Sort`、`Projection`） | 放弃 | 内核 JSON 不含查询协议编解码，构建期会直接拒绝持有它们的事件或状态：改存自定义类型并编写升级函数转换 9.x JSON。 |
| 类路径查询 schema 覆盖（`META-INF/wow/query-schema`） | 放弃 | Schema 直接来自状态类；将覆盖项迁为状态字段注解。自定义序列化类型改在 `wow { schemaOverrides }` 中声明线上结构（[由自定义序列化器写出的类型](../guide/manifest#a-type-written-by-a-custom-serializer)）。 |
| 实现或继承查询类型（`IPagedList`） | 放弃 | V10 查询类型均为 final 类，请通过工厂方法或 DSL 构建。 |
| 查询字段注解（`@Sensitive`、`@QueryAlias`、`@QueryReference` 等） | 保留 | `@QueryReference` 成员更名为 `aggregate` 与 `context`（原 `aggregateName`、`contextName`）；`@QueryReference("member")` 写法不变。 |
| 查询与状态读取中的敏感字段脱敏 | 保留 | 9.x 已弃用的 `@Mask`、`@KeepMask` 与自定义 `@Masking` 注解已移除，须逐一替换为 `@Sensitive(SensitivityLevel.DISPLAY, mask = …)` 而不可直接删除，否则字段将明文返回。V10 默认拒绝在 `DISPLAY` 字段上过滤和排序（`wow.query.sensitivity.display-comparable` 默认改为 `false`，9.x 为 `true`）。 |
| ABAC 查询策略、CoSec `abac.` 属性 | 替代 | 改用访问属性与访问策略（[编写访问策略](../guide/ownership#write-an-access-policy)）；配置 `wow.query.abac.*` 会在启动时被拒绝。 |
| 查询策略 SPI 与作用域 | 替代 | 作用域保留。拒绝调用方的逻辑实现为 `ReadAuthorizer` Bean，行级收窄逻辑实现为访问策略；`QueryPolicy` 归属 Wow 自身。 |
| MongoDB 与 Elasticsearch 快照查询 | 保留 | 新增 PostgreSQL 支持。 |
| 事件流查询与跨聚合统计 | 保留 | 快照、事件流与数据集共用同一套查询引擎。 |
| HTTP 查询路由（`snapshot/list` 等） | 替代 | 统一为 `POST /{context}/{aggregate}/{model}/query`，查询种类写在请求体 `kind` 中。 |
| 流式返回列表 | 保留 | 支持断点续读的 SSE 流。 |
| 查询 schema 路由与刷新 | 替代 | 对查询路由发 `GET` 获取模型能力描述符；Schema 来自 Manifest。 |
| 数据集：目录、网关、路由 | 保留 | — |
| 数据集注册中心（`dataset-registry`） | 替代 | 分析目录平台服务。 |
| ClickHouse 数据集后端 | 保留 | — |
| 查询预算、有上限计数、游标 | 保留 | 新增按存储隔离的查询舱壁。 |

## 消息、BI 与外部存储 {#messaging-bi-and-external-stores}

| 9.x 能力 | V10 去向 | 说明 |
| --- | --- | --- |
| Kafka 传输 | 替代 | 承担发布事件流 Sink、消费对端事件流、命令主题与回执主题。 |
| Kafka 主题前缀与主题管理 | 保留 | — |
| 分离的生产者与消费者配置 | 替代 | 合并为单一 `wow.kafka.properties`；双方共用的键取同一配置值。 |
| BI 同步脚本（`/wow/bi/script`） | 替代 | ClickHouse Sink 直接写入数仓并生成展平视图供数据集使用。Sink 只自动建单机表；集群部署请按公布的列手工建表（[在集群上运行](../operate/clickhouse#run-it-on-a-cluster)）。 |
| ClickHouse 命令表（`<ctx>_<agg>_command`） | 放弃 | Sink 写入提交而非命令。每条提交都保留命令 ID、类型和操作人；需要命令历史见[命令不写入](../operate/clickhouse#commands-are-not-written)。 |
| BI 表中状态的嵌套展开 | 替代 | 展平视图只含顶层标量；分析目录数据集按路径读取嵌套字段，并用 `unnests` 展开数组。 |
| 9.x 主题的外部消费者 | 放弃 | 切换窗口内全部改接 V10 发布的事件流，不提供 9.x 格式 Sink。 |
| 9.x 命令主题的外部生产者 | 替代 | V10 只消费 `wow.<context>.commands`，不读 9.x 命令记录。切换时一并改造，优先改调 HTTP 命令路由（[迁移外部命令生产者](./cutover#move-the-external-command-producers)）。 |

## 租户与安全 {#tenancy-and-security}

| 9.x 能力 | V10 去向 | 说明 |
| --- | --- | --- |
| CoSec 集成 | 保留 | — |
| 租户与所有者路由前缀 | 放弃 | 身份由调用方决定；获准跨范围操作的调用方通过 `Wow-Scope` 指定目标作用域。 |
| 将 CoSec 主体传播至消息 | 替代 | 操作人与配置的请求事实自动随 Saga 派生的每条命令传递。 |
| 跨租户上下文 | 保留 | — |

## 契约、OpenAPI 与 HTTP {#contract-openapi-and-http}

| 9.x 能力 | V10 去向 | 说明 |
| --- | --- | --- |
| `wow-metadata.json` 与 `/wow/metadata` | 替代 | Manifest 与 `GET /wow/manifest`。见[一份契约](../concepts/contract)。 |
| JSON Schema 生成 | 替代 | 构建期直接依据 Jackson 对类的视图生成。 |
| 注册自定义 Jackson 模块 | 放弃 | Wow JSON 固定内置模块集，保证线上格式与宿主无关（[JSON 中的值](../reference/json-values)）。自定义值类型请用 `@JsonSerialize` / `@JsonDeserialize`（或 `@JsonValue`）配合 `wow { schemaOverrides }` 声明线上结构（[由自定义序列化器写出的类型](../guide/manifest#a-type-written-by-a-custom-serializer)），或直接建模为普通数据类/record（例如用金额+币种配合 `@QueryMoney` 替代 Joda Money）。 |
| OpenAPI 文档 | 保留 | 从 Manifest 派生，同时提供 Gradle 任务。 |
| springdoc 集成 | 保留 | — |
| 错误体（`ErrorInfo`） | 替代 | 携带错误码的 `application/problem+json`（RFC 9457）。 |

## 可观测性 {#observability}

| 9.x 能力 | V10 去向 | 说明 |
| --- | --- | --- |
| OpenTelemetry 追踪 | 保留 | 全部指标与 Span 均已重命名，见[指标与 Span](./metrics)。 |
| 指标 | 保留 | — |
| 健康指示器 | 保留 | V10 新增 Actuator 就绪（readiness）与存活（liveness）分组。 |

## 测试 {#testing}

| 9.x 能力 | V10 去向 | 说明 |
| --- | --- | --- |
| 聚合测试 | 保留 | V10 测试 DSL（`wow-test`）。 |
| `fork`、`givenState`、按类型 `expectError` | 保留 | — |
| Saga、投影与反应器测试 | 保留 | — |
| Java 测试 API | 放弃 | 统一用 Kotlin 测试 DSL 编写。 |
| `TestValidator` | 放弃 | — |
| TCK 与 Testcontainers 夹具 | 保留 | 按端口拆分为独立 spec，整套存储用 `StoreTck`；总线/分发器 spec 已随总线移除，查询 spec 迁至 `wow-query-tck`，不再包含 Redis 夹具。见[从 9.x 的 TCK 迁来](../contribute/backends#from-9x)。 |
| `wow-mock` | 放弃 | — |

## 平台服务 {#platform-services}

| 9.x 能力 | V10 去向 | 说明 |
| --- | --- | --- |
| 补偿服务 | 替代 | 基于各服务失败台账的 ops 服务与控制台；`migrate-data` 自动导入未解决执行。 |
| 长周期自动重试 | 保留 | — |
| 恢复、跳过、标记可恢复、应用重试规格 | 保留 | 「恢复」在 V10 中更名为 `retry`（重试）。 |
| 修改执行函数；强制准备 | 放弃 | — |
| 企业微信 Webhook | 保留 | 同时提供通用 Webhook。 |
| 通知中的控制台链接与自定义模板 | 放弃 | Webhook 格式固定。可配置 `wow.ops.webhook.format: generic` 指向自有接收服务，再拼装链接或文案。 |
| 控制台展示堆栈信息 | 放弃 | — |
| 控制台每日趋势分析 | 替代 | 控制台按状态绘制停放条目趋势图，不再展示重试成功率与净积压。 |
| 控制台可编辑看板 | 放弃 | — |
| 视图存储 | 保留 | — |
| 数据集注册与分析服务 | 替代 | 分析目录。 |

## 扩展模块 {#extension-modules}

| 9.x 能力 | V10 去向 | 说明 |
| --- | --- | --- |
| `wow-models` | 保留 | 树结构的 `Create` 命令不再继承 `name` 上的 `@NotBlank`：请自行声明约束或实现 `NotBlankNameCapable`；树聚合自身仍会以 `tree.name-blank` 拒绝空白名称。见[扩展](../guide/extensions#models-wow-models)。 |
| `wow-cocache` | 替代 | 每种聚合类型一份共享缓存，由所属上下文写入、消费方通过 `StateViewCache` 读取；消费方自建的索引缓存与关联缓存不再提供。 |
| `wow-apiclient` | 替代 | 类型化命令与查询客户端：本服务上下文走进程内调用，其他上下文走 HTTP。见[上下文之间](../concepts/cross-context#typed-clients)。 |
| CosId | 保留 | 基于 CosId 5 的 `wow-cosid` 用于聚合 ID：号段生成器改用 CosId 5 配置，号段状态通过 CosId 官方迁移工具迁移。 |
| Spring 集成与多套 starter | 替代 | 统一为单一 `wow-spring-boot` 宿主模块，按类路径自动装配后端。 |

## 配置与运维 {#configuration-and-operations}

| 9.x 能力 | V10 去向 | 说明 |
| --- | --- | --- |
| `wow.*` 配置 | 替代 | 全新配置体系；未知的 `wow.*` 键会在启动时直接报错并点名。 |
| 优雅停机 | 保留 | — |
| 缺少持久存储时快速失败 | 保留 | — |
| Maven 构建 | 放弃 | V10 编译期 KSP 绑定要求使用 Gradle。 |
| TypeScript 客户端生成器 | 保留 | 直接读取 Manifest。 |

## TypeScript {#typescript}

| 9.x 能力 | V10 去向 | 说明 |
| --- | --- | --- |
| 命令客户端与 SSE 等待 | 保留 | — |
| 快照、事件、数据集与能力描述客户端 | 保留 | — |
| `Condition` 与本地化操作符 | 放弃 | — |
| 按所有者路径读取状态 | 放弃 | 身份取自调用方。 |
| React 查询 Hooks（`wow-react`） | 保留 | — |
| 视图引擎与视图存储客户端 | 保留 | — |

## 数据迁移 {#data-migration}

| 9.x 数据源 | V10 去向 | 说明 |
| --- | --- | --- |
| MongoDB 事件存储：导入、追尾、比对、快照 | 保留 | 见[迁移数据](./data)。 |
| Redis 事件存储 | 放弃 | 先在 9.x 内迁至 MongoDB。 |
| Elasticsearch 事件存储 | 放弃 | 先在 9.x 内迁至 MongoDB。 |
| `PrepareKey` 键 | 保留 | 导入为已确认的预留键。 |
| 未解决的补偿执行 | 保留 | 导入为失败台账中停放的聚合。 |
