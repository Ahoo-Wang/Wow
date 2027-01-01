---
title: 重试、幂等与失败处理矩阵
description: 跨层规范：Wow-Request-Id 去重、未知结果结算、内核冲突重试、客户端/Saga/定时器/命令入口重试策略、失败分类与单聚合停放机制。
outline: deep
---

# 重试、幂等与失败处理矩阵

Wow 的前两项核心价值——**写**（同一 `Wow-Request-Id` 至多变更状态一次）与**传**（至少一次有序投递，单聚合停放不拖垮分区）——在每一层都由同一套规则守住。本参考文档汇总全链路的重试、去重与失败分类契约。

日常使用指南见[失败与重试](../guide/failures)、[提供和调用 HTTP API](../guide/http)、[调用其他服务](../guide/calling-services)与[编写 Saga](../guide/sagas)。

## `Wow-Request-Id` 去重与幂等 {#wow-request-id-deduplication-and-idempotency}

每条命令都携带 `Wow-Request-Id`（未提供时默认取 `commandId`）。

- **内核去重**：若同一租户、同一聚合类型已提交过该请求 ID，内核不再重新决策，直接返回已记录的提交结果（`duplicate: true`、原 `version`，不含临时 `putResult`）。
- **按命令类型比对，不比对命令体**：同一命令类型（或已知 `@Alias`）沿用同一请求 ID 重试时，无论请求体是否修改都会返回首次提交结果——修改后的命令必须使用**新的**请求 ID。将同一请求 ID 复用于不同的已知命令类型或同类型的另一聚合会被拒绝（`409 wow.command.request-id-reused`；MongoDB 上唯一性按分区生效）。若已提交的命令（或转换器输入）记录的是当前版本不认识的名字（例如滚动升级跨越 `@Alias` 改名），旧节点无法排除别名关系，会返回 `503 wow.command.unknown`（`retry: same-request`）而非终局拒绝，重试落到新节点后即可得到原提交结果。
- **重复应答的可见性**：仅向在该次提交前有权访问该聚合的调用方（例如所有权转移前的原所有者）返回重复结果。同租户内其他所有者复用该请求 ID 时得到 `404 wow.aggregate.not-found`，不泄露任何聚合或提交信息。若同一租户内连“该请求 ID 是否存在”也不能被推断，请使用 `SecureRandom` 生成请求 ID，而非依赖默认 UUIDv7 / CosId。
- **保留前缀**：调用方传入的请求 ID 不得使用 `wow:` 前缀（由框架保留给 Saga、定时器及派生请求）。
- **重试时的过期校验**：对于携带 `Wow-Request-Id` 的外部请求，准入会在 Bean Validation 拒绝前先查已提交的请求 ID（中继至对端上下文的命令和分片定时作业除外），因此已提交的命令在时间型约束过期后重试仍返回原始重复结果；首次尝试仍在途时，外部重试在 `ACCEPTED` 阶段返回 `400`（客户端按未结算继续保留同一 `Wow-Request-Id` 重试）。对于服务自己发出的命令（Saga、定时器、命令入口及已授权的自身 `context.call`），可定位且未经转换器、非分片作业的校验拒绝会作为拒绝探针送进目标聚合车道，由内核在已进入该车道的在途尝试之后于 `COMMITTED` 阶段证实（无 ID 创建则通过 `voidRequest` 原子作废）。`CommandTransformer` 抛出的 `RejectedException`、未查到既有提交的转换后校验拒绝、分片定时作业拒绝及无法定位目标的拒绝留在 `ACCEPTED`（自身调用按 `wow.command.unknown` 处理）。**边界**：尚未进入该车道的更早尝试（如仍在准入阶段、卡顿旧属主、丢失应答的追加，或多节点 `Routing.LOCAL` 集群）仍可能在之后提交。
- **重试时格式已变**：服务自己发出的命令（Saga、定时器、无调用方的命令入口记录或已授权的自身 `context.call`）若因格式被拒（请求体不可读、ID 超长、租户冲突或命令类型已删），同样送进目标聚合车道在 `COMMITTED` 阶段证实或返回原提交（无法定位聚合、被授权器拒绝、分片定时作业，或配了授权器且命令类型已删时，留在 `ACCEPTED` 或失败为 `wow.command.unknown`，由 Saga 按预算重试后停放而不触发 `@OnRejected`；发送与已提交的命令名不同且任一侧为当前版本未知时亦失败为 `wow.command.unknown`；不覆盖转换器增删或输入类型已删；适用同样的卡顿旧属主、丢应答追加与多节点 `Routing.LOCAL` 边界）。调用方的格式错误请求直接在 `ACCEPTED` 拒绝，不查询。

## 未知结果与重试结算规则 {#unknown-outcomes-and-retry-settlement}

当应答丢失或结果不确定时，**务必沿用同一个 `Wow-Request-Id` 重试**。

### 错误 `retry` 建议 {#error-retry-advice}

| `retry` 字段 | 典型错误码 | 调用方做法 |
| --- | --- | --- |
| `same-request` | `504 wow.wait.timeout`、`503 wow.command.unknown`、`503 wow.storage.unavailable`、`503 wow.node.closing`、`429 wow.command.busy`、`409 wow.command.contended` | 使用**同一个** `Wow-Request-Id` 重试（若有 `Retry-After` 则按其等待）。 |
| `new-request` | `409 wow.command.request-voided`、`wow.peer.unavailable`（无在途未知尝试时）、`wow.request.rate-limited` | 本次尝试未提交任何内容；**仅当**此前没有同一命令的未知尝试时，才可换新请求 ID 重发。 |
| `none` | 领域拒绝（`422`/`409`）、`400 wow.command.invalid`、`403`、`404`、`500 wow.command.failed`、`wow.subscription.parked` | 不要原样重试。**务必先看 `result`**，切勿直接假定命令未提交（见下文）。 |

### 何时可判定先前未知尝试的最终结局 {#when-an-answer-settles-an-earlier-unknown-attempt}

遭遇结果未知（无 Wow Problem 体的网关 5xx、不带 `retry` 的 CoSec 5xx/429、`504 wow.wait.timeout`、`503 wow.command.unknown`，或未收到 `end` 事件即断开的 SSE 流）后发起重试时：

1. **仍属未知（继续保留同一个 `Wow-Request-Id`）**：
   - 任何准入阶段拒绝（`result.hop.stage == ACCEPTED`，包括准入时的 `wow.command.invalid` 或 `403`），或不含 `result` 的错误（`401`、解析失败、网关 4xx/5xx、`wow.peer.unavailable`、`wow.request.rate-limited`）。
   - 任何返回 `same-request` 的响应（`429`、`503`、`504`）。
   - 来自更新版本服务的未知 `wow.*` 错误码、未知状态/阶段，或无法读取/更新格式的 JSON 对象 `result`（使 `mayHaveCommitted` 为 `true` 且不结算先前尝试，除非 `409 wow.command.request-voided` 单独结案；`null`、标量或数组形式的 `result` 视作缺失）。
   - 受访问策略保护下因调用方声明变化而返回的 `wow.aggregate.not-found`。
2. **已提交或仍在下游排队（严禁换新 ID 重发）**：
   - `result.hop.stage == HANDLED`，或 `result.commandId != result.correlationId`（失败发生在下游处理器或 Saga 派生命令，根命令已提交）。
   - `wow.subscription.parked`（在 `HANDLED` 表示根命令已提交；在 `COMMITTED` 表示命令排在更早停放命令之后，解除后仍会执行）。
3. **确凿未提交（可修正后换新请求 ID 发送）**：
   - `result.hop.stage == COMMITTED` 且 `commandId == correlationId`、`retry != same-request` 且错误码不是 `wow.subscription.parked`；或
   - `409 wow.command.request-voided`（该尝试已在日志中明确作废）。

TypeScript 客户端（`@ahoo-wang/wow-client`）中的 `mayHaveCommitted(error)` 与 `settlesCommand(error)` 完整实现了上述状态机；Kotlin `CommandClient.stream` 在遇到非结算型重试拒绝时会直接抛出前一次未知尝试的错误。

## 内核写路径重试与补偿 {#kernel-write-path-retries-and-compensations}

在向调用方返回之前，内核会自动处理以下写路径瞬时异常：

- **版本冲突**：乐观追加冲突时，内核先按后进先出顺序无超时等待执行所有 `onAppendFailure` 补偿（单个补偿失败会记录日志并计入 `wow.command.hook.failures`，不阻断其余补偿），再加载最新状态重新决策——最多 **3 次尝试**（固定），耗尽后返回 `409 wow.command.contended`（`Retry-After: 1`）。
- **缓存过期**：在缓存状态上被拒绝或返回 `Decision.NoOp` 的命令会回查日志；若日志已有更新事件，内核先执行补偿再基于新状态重决，且不消耗冲突重试次数。
- **追加应答丢失与转发超时**：追加结果不确定时，内核先回读目标版本号（判定成功、重复或冲突），仍无法判定时才返回 `503 wow.command.unknown`（`Retry-After: 1`）。转发至分区属主节点后无应答时绝不在本机重复执行（仅确认未送达属主时才本机执行）：`wow.cluster.forward-timeout` 未设置（默认）时，有等待的命令在自身等待到期时返回 `504 wow.wait.timeout`，无等待的命令在 `wow.wait.default-timeout + 2 s` 后结案为 `wow.command.unknown` 交由来源方重试；显式设置了 `wow.cluster.forward-timeout` 且其加 2 秒先于调用方等待到期时，调用方收到 `503 wow.command.unknown`。
- **决策超时**：涉及 I/O 的决策函数（`suspend`、`@Blocking`、Reactor）连同其 `@AfterCommand` 钩子共用 `wow.executor.decide-timeout`（默认 2 分钟，可按聚合覆盖；`0` 表示不限时）。超时会中断 `@Blocking` 虚拟线程并返回 `504 wow.command.decide-timeout`（不提交任何事件）。注意：中断 `@Blocking` 线程会关闭正在使用的 `FileChannel`（如 H2 等嵌入式文件库）并断开在途 JDBC 套接字。无 I/O 的纯同步决策函数不受此限时约束。

### 决策函数与服务路由中的派生请求 ID {#derived-request-ids-in-decide-functions-and-service-routes}

- **不撤销的调用（Standing calls）**：在决策函数或 `@ServiceRoute` 中调用 Wow 客户端时，框架会根据外层命令/路由上下文与调用序号自动派生确定性请求 ID。决策函数在冲突重试时若同一槽位改变了目标、命令类型或请求体，命令直接失败（`wow.command.failed`）。对同一聚合发出多次调用时应顺序执行（勿并发）或显式指定 `CommandRequest.requestId`。在独立协程作用域/线程发起的调用，或用户模式跨服务调用（公开端口禁止 `wow:` 前缀）不会自动继承派生 ID——请显式传入业务 ID 或使用服务模式。
- **可撤销的调用（配合 `onAppendFailure`）**：务必使用 `scope.attemptKey()`（每次尝试唯一），防止补偿后重试命已被撤销调用的缓存应答。

## 按命令来源划分的重试矩阵 {#retry-matrix-by-command-source}

| 命令来源 | 重试执行方 | 机制与上限 |
| --- | --- | --- |
| **HTTP 调用方** | 调用方（无命令主题且仅等待 `accepted` 时为节点） | 调用方等待超过 `accepted` 时，服务端永不代重试 HTTP 请求——遇到 `409 wow.command.contended`、`429`、`503`、`504` 及非 Wow 网关 5xx 时用同一个 `Wow-Request-Id` 重试。无 Kafka 命令主题且在 `accepted` 已答复 `202` 时，运行中的节点会在最多 60 s 内用同一个请求 ID 重试非不可恢复的失败（绝不重试拒绝；200 ms → 5 s 抖动退避，最多 1,024 个并发，退避期间不占用 lane），并把仍未恢复的以 `skipOnly` 停放在 `wow.commands.accepted` 下。 |
| **Kotlin `CommandClient` / `WowClient`** | 客户端 | 自动重试 `409 wow.command.contended`、`429` 与 `503`（`504 wow.wait.timeout`、`504 wow.command.decide-timeout` 与非 Wow 5xx 交由调用方决定）：**5 次尝试**，200 ms 起翻倍，遵循 ≤ 5 s 的 `Retry-After`（`wow.peer.retry.*`）。连接失败或节点处于关闭/启动/待命状态时自动切换其他对端节点且不消耗重试次数。 |
| **Saga 派生命令** | 订阅 | 请求 ID 由 `(subscription, source ref@version, eventIndex, target, commandType, businessKey)` 确定性算出。已证实拒绝（`COMMITTED`/`HANDLED` 或 `wow.command.request-voided`）路由至 `@OnRejected`（未处理则停放源聚合）；未证实的准入拒绝（`ACCEPTED`）按 `wow.command.unknown` 消耗处理器 `@Retry` 预算后停放。目标持有的这个请求来自另一次来源提交时即为冲突：该 Saga 的其他命令及其回执先结算，随后源聚合在第一次尝试就停放（[恢复之后](../operate/backup#when-a-timers-command-parks-after-a-restore)）。目标繁忙触发背压。 |
| **定时命令** | 定时器循环 | 请求 ID 为 `wow:` 加一个 UUID，同一次到期的每次发送都相同。目标持有的这个请求来自另一次设定提交时即为冲突，第一次尝试就停放（[定时命令如何投递](../guide/scheduling#how-a-scheduled-command-is-delivered)）。已证实拒绝即结案（不重试、不触发 `@OnRejected`）。未证实准入拒绝与技术失败（及旧节点读不懂的 cron 规则）从 1 s 翻倍至 5 min 重试 **10 次**（`wow.timers.max-attempts`），耗尽后停放在 `wow.timers.sends`。目标繁忙每 1 s 重试一次，最多连续 20 次不消耗尝试次数。 |
| **Kafka 命令入口** | 订阅 | 重复命令返回原提交；已证实拒绝返回回执（不重试、不停放）；Saga 或定时器发来的命令，若目标持有的同一请求来自另一次来源提交，则立即停放，不发回执；带 `replyTo` 的未证实拒绝与技术失败消耗订阅重试预算后将该目标聚合停放在对应 offset，阻塞该聚合后续命令；目标繁忙触发背压。 |

## Saga 确定性请求 ID 规则 {#deterministic-saga-request-ids}

Saga 派生的每条命令在重试或重放时必须生成完全一致的请求 ID：

- 单个处理器向同一目标发送**一条**同类型命令时无需额外键（按事件触发的 `@OnEvent` 处理器会自动纳入 `eventIndex`）。
- 一次调用中向同一目标发送**多条**同类型命令时，必须为每条命令指定业务 `requestId`（`toCommandRequest(id) { requestId(key) }`），否则立即按不可恢复失败停放。
- 严禁使用 `context.ids.next()` 生成派生、定时、取消或同步调用命令的**目标聚合 ID**（重投时会指向新聚合，框架立即按不可恢复失败停放）。请改用源聚合 ID、事件业务键、`context.ids.deterministic(type, key, …)`（`Ids.deterministic(...)`），或在创建命令中省略 ID 并通过 `@OnCommitted` 延续后续步骤。

## 订阅失败分类、退避与单聚合停放 {#subscription-failure-classification-backoff-and-parking}

### 处理器重试预算（`@Retry` / `wow.subscription.retry.*`） {#handler-retry-budget-retry-wow-subscription-retry}

默认值：`maxAttempts = 5`、`initialBackoff = 100ms`、`multiplier = 2`、`maxBackoff = 5s`、`timeout = 5m`（`0` 为不限时；实际取消窗口为 `timeout + max(100ms, 10%)`）、`max-in-place-duration = 5m`（`0` 为不限时；宿主配置键为 `wow.subscription.retry.max-in-place-duration`、`wow.subscriptions.[<context>.<name>].retry.max-in-place-duration` 与 `wow.schedules.<job>.retry.max-in-place-duration`）。

- **原地重试总时长预算**：单条记录自身失败的尝试耗时（含非节拍且已完成条数为 0 的失败共享批次运行）、重试与背压退避（含 `Retry-After`），以及在其他聚合不断恢复分区时该条目的系统性尝试与封顶停顿份额，均计入 `max-in-place-duration`；没有任何聚合成功的真正公共故障、探活或背压限速的等待绝不计入。已开始的尝试始终会跑完；耗尽或下一次退避将触及上限时立即停放该聚合。
- **卡滞检测**：单次尝试超过 `wow.subscription.stalled-after`（默认 1 分钟，可按订阅或作业覆盖）会将分区标记为卡滞并使节点健康度降级。
- **超时须高于底层传输时限**：Kafka 发送最长可等约 3 分钟（`delivery.timeout.ms`/`max.block.ms`），存储调用约 30 秒，对端调用约 35 秒。若处理器 `timeout` 低于此值，会把基础设施故障误判为单聚合超时停放，而非系统性暂停。
- **结构化并发**：在 `coroutineScope { }` 内并发并等待完成；脱离处理器作用域启动的后台协程会丢失拒绝回执或定时调度。捕获超时取消并正常返回的处理器仍计为超时并重试。
- **虚拟线程中断（`@Blocking`）**：超时和节点停机会中断虚拟线程（中止阻塞套接字/JDBC 并关闭 `FileChannel`）。不响应中断的监视器锁（`synchronized`、`Lock.lock`）会一直阻塞该聚合直到返回。

### 失败分类与判定优先级 {#failure-classes-and-classification-precedence}

| 类别 | 含义 | 运行时行为 |
| --- | --- | --- |
| **不可恢复（Unrecoverable）** | 代码缺陷、API 误用、存储/代理永久拒收、`@Retry(unrecoverable = …)`、`UnrecoverableHandlingException` | 立即停放该聚合，跳过自动长周期重试（仅运维手动重试或跳过）。 |
| **可恢复（Recoverable）** | 一般异常、处理器超时、版本空洞、无法解码记录的默认类别 | 在 `@Retry` 预算内重试，耗尽后停放该聚合。 |
| **系统性（Systemic）** | 下游/存储/代理宕机、代理认证失败、`@Retry(systemic = …)`，或 10 秒内 3 个不同聚合连续失败且中间无成功（`wow.subscription.systemic.*`） | 暂停整个分区，以 1 s → 30 s 退避单次探活且在没有任何聚合成功的真正公共故障期间不消耗聚合预算，直到成功或无显式系统性失败超过 `wow.subscription.systemic.max-inferred-pause`（1 分钟）；若其他聚合不断恢复分区而该条目持续报系统性失败，其自身尝试与封顶停顿份额达到 `max-in-place-duration` 后停放。 |
| **背压（Backpressure）** | `wow.command.busy`、查询舱壁满、等待超时、带 `Retry-After` 的 HTTP 429 | 以 100 ms → 10 s 抖动重试（不少于 `Retry-After`）且不消耗处理器预算；每次拒绝将实时处理或停放重试各自的并发减半、成功则回升；单条记录连续拒绝 20 次（`wow.subscription.backpressure.max-attempts`）或累计耗时/退避达到 `max-in-place-duration` 后停放。 |

**分类判定顺序**：
1. 框架自身失败（误用/未声明 `@Sends` → 不可恢复；执行器繁忙 → 背压；处理器超时、版本空洞、不可解码记录、对端事件修订不匹配、命令入口决策超时 → 可恢复且不暂停分区）。
2. 处理器 `@Retry(recoverable, unrecoverable, systemic)`（类层次最具体者胜出；平局按 `recoverable` > `systemic`）。
3. 应用自定义 `FailureClassifier` Bean → 模块分类器（Postgres、客户端等）→ 内置 SPI 规则（逐层遍历 cause）。分类器自身抛异常会被跳过并限频打印 WARN（仅非 `StackOverflowError` 的 `VirtualMachineError` 向上传播）。
4. 未命中者默认归为**可恢复**。

注意：处理器超时绝不计入推断型系统性暂停；卡死的聚合若占用了暂停分区的探活槽位，每次超时会消耗一次尝试直至停放。请为下游客户端设置短于处理器 `timeout` 的超时，并将该超时异常归入 `systemic`，以便下游挂起时干净地暂停分区。

### 停放聚合、长周期重试与版本空洞 {#parked-aggregates-long-horizon-retries-and-version-gaps}

- **自动长周期重试（`wow.subscription.parked.*`）**：`max-retries = 10`、`initial-backoff = 3m`（每次翻倍，总计约 2 天）、`claim-ttl = 2m`。每次重试重新享有完整处理器预算。不可恢复条目、停放定时器（`wow.timers.sends`）、访问属性回刷（`wow.access.walk`）、快照重写（默认存储为 `wow.snapshot.rewrite`，非默认快照存储为 `wow.snapshot.rewrite:<store>`）与无主题 `accepted` 失败命令（`wow.commands.accepted`，`skipOnly`）不自动重试。
- **有界流式重试**：日志每页最多流式读取 512 条，状态主题最多缓冲 512 个乱序版本，命令/回执主题按单批 poll 处理，受 `wow.subscription.max-in-flight` 限制。重试会等待该订阅先处理完该聚合更早的提交。
- **多节点拒绝回执**：跨上下文拒绝回执在源聚合已停放时到达，会生成新的 `parkingId` 并刷新停放时间戳（处于被拒版本时同步刷新原因），使基于旧停放的跳过请求失效。同一节点在 4,096 条内存窗口内忽略重复回执。
- **状态主题版本空洞**：订阅在每个分区内记忆最近 4,096 个聚合的最后版本。发现跳号时立即停放（`VersionGapException`、`wow.subscription.version-gap`）：自动重试最多缓冲 512 个后续版本等待迟到记录补齐；运维手动重试表示接受空洞并从下一存在版本继续；跳过则丢弃所有积压提交。
- **不含敏感信息的停放原因（`FailureDescriber`）**：停放原因仅记录 `<异常类名>: <结构化描述>`（最多 3 层 cause），**从不**直接记录原始异常消息（面向调用方的 `WowProblemException` 与领域拒绝除外）。请使用语义明确的自定义异常类，或注册返回结构化 `FailureDescription` 的 `FailureDescriber` Bean；完整消息与堆栈保留在节点日志中。
