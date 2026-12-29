---
title: 测试 DSL 参考
description: wow-test、wow-test-query 与 wow-test-spring-boot 的完整 API 参考，涵盖各类 spec 步骤、断言、运行时不变量校验与契约检查工具。
outline: deep
---

# 测试 DSL 参考

本参考文档汇总了 `me.ahoo.wow:wow-test`、`me.ahoo.wow:wow-test-query` 与 `me.ahoo.wow:wow-test-spring-boot` 提供的全部步骤、断言、自动不变量校验与契约检查辅助函数。

场景化示例与最佳实践见[测试领域代码](../guide/testing)与[测试服务](../guide/testing-services)。

## 依赖制品与入口 {#artifacts-and-entry-points}

| 制品 | 入口函数 | 用途 |
| --- | --- | --- |
| `me.ahoo.wow:wow-test` | `aggregateSpec` / `aggregateSpecTests`、`sagaSpec` / `sagaSpecTests`、`projectionSpec` / `projectionSpecTests`、`reactorSpec` / `reactorSpecTests`、`scheduleSpec` / `scheduleSpecTests`、`accessPolicySpec`、`routeCall`、`answeringCommandClient`、过滤条件与 Manifest 辅助函数 | 纯 Kotlin 内存领域测试，直接运行在真实内核与编译器生成的绑定之上 |
| `me.ahoo.wow:wow-test-query` | `memoryQueries`、`givenSnapshots`、`givenDataset`、`dynamicDatasets`、`serviceManifest`、`aggregateOf`、`peerContracts`、`peerContractOf`、`snapshotFieldsOf`、`snapshotFieldOf` | 内存查询引擎（与 PostgreSQL/MongoDB 能力规则对齐）与 Manifest/查询字段契约断言 |
| `me.ahoo.wow:wow-test-spring-boot` | `wowServer<App>`、`wowInMemoryServer<App>`、`@WowTestInMemory`、`wowLocal` / `runWowLocal`、`fakePeer`、`publishStateEvent`、`eventually`、`assertRejected`、`serviceOpenApi`、`serviceOpenApiTree`、`openApiTreeOf` | 进程内 Spring Boot 测试服务器、多服务本地编排、对端桩与免启动 OpenAPI 3.1 文档检查 |

- `Spec` 函数返回 `Unit`（用于 `@Test`）；同名 `*Tests` 函数返回 `Stream<DynamicNode>`（用于 JUnit 5 `@TestFactory`）。
- **生成工厂命名**：`<root>Model(context, services…, configure)` 按服务类型命名参数（带 `@DependencyName("express")` 时追加为 `paymentPolicyExpress`）；`<processor>Handlers(services…)` 按处理器构造函数参数命名。
- **时钟与 ID**：测试时钟默认冻结在 `start`（`2026-01-01T00:00:00Z`），调用 `advanceTime` 后推进；`scope.ids` 依次生成 `id-1`、`id-2` 等顺序 ID。

## `aggregateSpec` / `aggregateSpecTests` {#aggregatespec-aggregatespectests}

默认目标为 `id = "aggregate-1"`、`tenantId = "(0)"`（或取 `caller` 所在租户）。模型声明了 `@Access` 属性时必须传入 `policy = …`（省略会像节点启动一样失败）；测试固定租户聚合时传入 `fixedTenant = …`。

### 编排与执行步骤 {#arrange-and-act-steps}

| 步骤 | 行为 |
| --- | --- |
| `given(vararg events, scope, operator, commitTime = now)` | 将事件作为一次提交写入日志（附带 `scope`、`operator`、`commitTime`）。 |
| `givenState(state, version, scope)` / `givenState(version, scope) { … }` | 直接从指定状态快照起步（须为首步；状态须可 JSON 序列化）。 |
| `givenRecords(vararg records, scope, operator, commitTime)` | 写入原始 `PublishedEvent` 记录（用于测试退役事件与 `@Upgrade` 升级链）。 |
| `expectUpgradesReadPublishedRecords(record)` | 分别在存储原值与脱敏发布值上运行事件升级链，结果不一致则失败。 |
| `givenReservation(namespace, key, owner, tenancy)` | 预先将唯一键（默认 `TENANT`，或 `SYSTEM`）分配给同类型的另一聚合。 |
| `reserve(targets)` | 注册 `ReservedTargets`，使指向保留作用域的命令像在网关准入处一样被拒绝。 |
| `givenCommands(vararg commands, target, headers, operator, caller)` | 执行前置命令；若被拒绝或抛异常则测试失败。 |
| `whenCommand(command, target, requestId, expectedVersion, headers, operator, caller) { … }` | 通过内核执行命令并在断言块中验证结果。强制执行网关的调用方/租户/`crossScope`/长度校验，并拒绝 `headers` 中传入 `app_id`。 |
| `whenConflicted(command, competing = emptyList(), conflicts = 1, …) { … }` | 强制触发 `conflicts` 次追加版本冲突（可选先提交 `competing`），验证 `onAppendFailure` 补偿与新的 `attemptKey()`。 |
| `asCaller(caller) { … }` | 以 `caller` 身份执行块内命令（租户不匹配则失败）。 |
| `advanceTime(duration) { … }` | 推进时钟并触发到期的自定时命令；断言块检验最后一条触发的命令。 |
| `expectNothingDue(within)` | 推进时钟，若有自定时命令到期则失败。 |
| `ref(name)` / `fork(name, from, model) { … }` | 标记检查点；从当前或标记点分叉出独立副本（日志、定时器、预留键、ID 与时钟隔离），可通过 `model` 替换领域服务。 |
| `holds(namespace, key, tenancy)` / `ref` / `now` / `timer(key)` | 查询当前聚合是否持有唯一键、目标 `AggregateRef`、当前测试时间或 `ScheduledTimer` 只读视图。 |

### 聚合断言 {#aggregate-expectations}

| 断言 | 通过条件 |
| --- | --- |
| `expectEvents(vararg events)` / `expectEventTypes(vararg types)` | 按顺序提交了完全一致的事件或事件类（不匹配时按字段路径列出差异）。 |
| `expectEvent<E> { … }` / `expectEventEnvelope<E> { … }` | 提交了单个事件 `E`（envelope 额外提供 `ref`、`version`、`commandId`、`requestId`、`headers`）。 |
| `expectEventCount(n)` / `expectUnchanged()` / `expectVersion(n)` / `expectDeleted()` | 精确事件数量、`Decision.NoOp`、提交后版本号或聚合删除。 |
| `expectRejected(code) { … }` | 以 `code`（本地名或全名）被拒绝；携带事件的拒绝可配合 `expectEvents` 检验（创建命令带事件拒绝会令测试失败）。 |
| `expectError<T> { … }` / `expectNoError()` | 决策函数抛出 `T`，或既未抛异常也未拒绝（`error` 保存抛出的异常）。 |
| `expectCompensated(times = null) { … }` / `expectContended(attempts = null)` | 执行了 `onAppendFailure` 补偿（可指定次数），或版本冲突耗尽内核重试次数。 |
| `expectState { … }` / `expectState(expected)` | 命令后状态满足断言块，或与 `expected` 逐字段相等。 |
| `expectResult(key, value)` / `results` | 提交的命令通过 `putResult` 附加了该键值（未提交任何事件时失败）。 |
| `expectScope(scope)` / `expectAccess(attributes)` | 提交后的作用域或全部 `@Access` 属性映射完全匹配。 |
| `expectScheduled(key, command, rule)` / `expectScheduleCancelled(key)` | 定时了指定命令或取消了指定键的定时。 |
| `fork(name) { … }` / `fork(name, model) { … }` | 基于本次命令的结果继续分叉。 |

### `aggregateSpec` 自动校验与边界 {#automatic-invariants-and-boundaries-in-aggregatespec}

- **决策不改状态**：每次命令函数和 `@AfterCommand` 钩子前后比对状态，直接修改状态即失败。
- **确定性重放（禁止读时钟/随机数）**：每次提交后等待 JVM 时钟前进（< 1 ms），从历史/给定状态重算并比对 JSON，不同即失败（捕获毫秒级时钟/随机源；日期级读取配合 detekt 规则拦下）。
- **映射键序（`jsonb` 存储形式）**：事件中的映射按 PostgreSQL `jsonb` 的键序保存（[JSON 中的值](./json-values)），每条命令也基于从 JSON 按该顺序读回的状态决策（`expectState` 检查命令留下的状态，上述重放检查只依据事件）。依赖写入顺序的演化逻辑，以及后续命令修改由更早命令或 `given(...)` 加入的跨成员共享可变对象时，会触发重放失败（在 `givenState` 内构造的共享——重放同样从其 JSON 起步——或在 `given(...)` 历史内已完成的修改不会被检测到）；依赖写入顺序的命令逻辑则会按 `jsonb` 的键序做决定，由针对结果的断言捕获。
- **Manifest Schema 一致性**：类路径含补全后的 Manifest 时，逐次校验提交的状态与事件是否符合 schema，且无 `@Sensitive` 值漏出标记路径。
- **`@WowTestDsl` 接收者作用域**：内层块不能隐式访问外层接收者（请先绑定 `val` 或使用 `this@whenEvent`）。在 `expectEvent<E> { }` 内，事件字段名会遮蔽测试类的同名属性。
- **定时器模拟**：沿用节点默认设置（`wow.timers.max-attempts = 10`、退避、跨上下文目标直接记为 `FIRED`，跳过准入校验器与租户拒绝；同上下文跨聚合定时会按名报错——请用 `expectScheduled` 校验并在目标聚合自己的 spec 中测试）。
- **没有所有者的调用方**：不带调用方发送的命令，或调用方没有所有者的命令，只够得着不记录所有者的聚合，与节点一致。要表示员工，请给出 `Caller.of(..., tenantLevel = true)`。
- **准入与超时边界**：`aggregateSpec` **不运行** Bean Validation（`@Positive`、`@NotBlank`）、`\u0000` 检查、保留 `Wow-*` 头检查、命令 JSON 往返、匿名默认租户或 `wow.executor.decide-timeout`（潜在挂起请加 JUnit `@Timeout`，单元测试约束请搭配 Hibernate Validator + `ParameterMessageInterpolator`，完整准入请在服务测试中用 `wowServer` 验证）。

## `sagaSpec`、`projectionSpec` 与 `reactorSpec` {#sagaspec-projectionspec-and-reactorspec}

向 `sagaSpec`、`projectionSpec` 或 `reactorSpec`（及其 `*Tests` 孪生函数）传入编译器生成的 `<processor>Handlers(services…)`。每个处理器收到的状态与事件均为独立的 JSON 往返副本，映射键按 PostgreSQL `jsonb` 顺序排列（无法序列化或反序列化时立即失败）。

### 处理器步骤 {#processor-steps}

| 步骤 | 行为 |
| --- | --- |
| `givenAggregate(model, id, vararg history, tenantId, scope)` | 通过模型重放 `history` 准备源聚合（每事件一次提交，时间 `2026-01-01T00:00:00Z`）；另提供 `AggregateRef` 重载。 |
| `fixedTenant(type, tenantId)` | 注册固定租户的目标聚合（也可通过 `sagaSpec(handlers, fixedTenants)` 传入）。 |
| `whenEvent(vararg events, on, by, headers, operator, handler) { … }` | 在 `on` 上提交事件（命令类型取自 `by`）并分发给匹配的处理器（`handler` 可指定单个处理器）。无任何处理器订阅该聚合时测试失败；所有处理器均跳过该事件类型时可用 `expectHandledBy()` 断言。 |
| `whenEvent(stateEvent, handler) { … }` | 分发手工构造的 `stateEvent(ref, state, vararg events, version, …)`（如对端 `<State>View` 或 `publishedEvent(name, body, revision)`）。 |
| `whenCommitsInterleaved(vararg commits) { … }` | 遍历跨聚合独立提交的全部合法投递交错顺序，检验顺序不变量（`expectSameOrderAt`、`expectSameOrderAtEachTarget`、`sequencesAt`）。 |
| `whenRedelivered(on, handler) { … }` | 重新投递最近一次提交，验证幂等性。 |
| `whenDeliveredLate(version, on, handler) { … }` | 在较新提交之后重新投递旧版本提交，验证版本守卫。 |
| `whenRejected(command, code, message, handler) { … }` / `whenCommitted(command, version, aggregateId, duplicate, handler) { … }` | 投递拒绝或成功回执（也可在处理器断言块内嵌套调用；`code` 须来自目标契约或 `FrameworkCodes`；外部回执可用 `rejectedReceipt` / `committedReceipt` 重载构造）。 |
| `answerCalls { … }` | 模拟 `context.call` 应答：`committedResult(cmd)`、`rejectedResult(cmd, code)`、`failedResult(cmd, code)` 或抛出异常。 |
| `givenQueries(queries)` / `givenSnapshots(…)` / `givenDataset(…)` | 提供读侧实现（来自 `wow-test-query` 的 `memoryQueries { snapshot(…); snapshots(…); dataset(…); datasetRows(…); datasetAccess(…); datasetProvisional(…); datasetUnavailable(…) }`；带 `@Access` 的聚合须传入 `access = listOf(policy)`），遵循 PostgreSQL/MongoDB 查询能力限制。 |
| `fork(name) { … }` | 分叉独立测试副本。 |

### 处理器断言 {#processor-expectations}

| 断言 | 通过条件 |
| --- | --- |
| `expectCommands(vararg bodies)` / `expectCommandTypes(vararg types)` | 按顺序派生了完全一致的命令或类型（注意：固定租户路由在运行时派生后生效）。 |
| `expectCommand(body, to)` / `expectCommand<C> { … }` / `expectCommandEnvelope<C> { … }` | 派生了单条命令，匹配命令体/目标或完整信封（`ref`、ID、作用域、头、操作人）。 |
| `expectCommandCount(n)` / `expectNoCommand()` | 精确派生命令条数或未派生命令。 |
| `expectCalls(vararg bodies)` / `expectNoCall()` | 同步 `context.call` 调用列表精确匹配或为空。 |
| `expectScheduled(…)` / `expectScheduleCancelled(…)` / `expectNoSchedule()` | 定时或取消操作精确匹配或为空。 |
| `expectHandledBy(vararg functions)` | 实际调用的处理器名称列表按序匹配。 |
| `expectDeterministic()` | *（仅 Saga）* 使用全新上下文重跑当前步骤，断言派生命令与 ID 完全一致。 |
| `expectError<T> { … }` / `expectNoError()` | 处理器抛出 `T` 或正常完成。 |
| `expectRetried(attempt = 1)` / `expectParked(attempt)` | 运行时在第 `attempt` 次失败/拒绝后判定重试或停放（套用框架规则、`@Retry` 与模块/内置分类器；真实执行 `@Retry(timeout)`；不等待退避，也不运行应用自定义 `FailureClassifier` Bean）。 |

断言块内可直接读取原始集合 `commands`、`calls`、`schedules`、`handled` 与 `error`。

## `scheduleSpec` / `scheduleSpecTests` {#schedulespec-schedulespectests}

基于真实的 `<context>.schedule` 作业聚合测试 `@OnSchedule` Saga 处理器：

| 步骤 / 属性 | 行为 |
| --- | --- |
| `enable(job, tenantId, rule, partition)` / `reschedule(…)` / `disable(…)` | 发送 `EnableJob` / `RescheduleJob` / `DisableJob`（`SHARDED` 作业默认作用于全部分区，传入 `partition` 则针对单分区）。 |
| `advanceTime(duration) { … }` | 推进时钟并触发到期槽位（除非 `CATCH_UP`，否则合并跳过槽位），用 Saga 断言块检验全部派生命令（带断言块时若无槽位到期则失败）。 |
| `whenTick(tick) { … }` | 绕过作业聚合直接投递自定义 `ScheduleTick`（透传 `origin` 与 `aggregateIds`，但不执行 `run-job` 的命令过滤；如需验证 `aggregateIdsHandled()` 过滤行为请通过 `POST /wow/ops/schedules/run-job` 测试）。 |
| `ticks` / `now` / `instanceOf(job, tenantId, partition)` | 检查已投递的 tick、测试时钟与作业实例状态。 |
| `answerCalls { … }` / `givenQueries(queries)` | 与 `sagaSpec` 相同。 |

## `routeCall` 与 `accessPolicySpec` {#routecall-and-accesspolicyspec}

- **`routeCall(caller, target, reserved, queries, commands, requestId, platformRoles)`**：直接调用 `@ServiceRoute` 处理函数。默认匿名调用方与 `requestId = "request-1"`，按节点顺序执行前置守卫（保留主体/平台角色 → `403`、非法 `target` → `403`、非法 `requestId` → `400`；不模拟授权器、内容协商或 HTTP 头）。配合 `answeringCommandClient { call -> call.committed(…) / call.rejected(…) / call.failed(…) }`（调用记录在 `calls`）与 `memoryQueries { … }` 使用。
- **`accessPolicySpec(model, policy)`**：按内核与查询引擎完全一致的逻辑检验 `AccessPolicy<S>`。使用 `given(…)` 或 `givenState(state, scope)` 准备聚合，再用 `whenCaller(subject, claims, roles)`（或 `whenCaller(Caller.ofService(…))`）配合 `expectRead()`、`expectNoRead()`、`expectWrite()`、`expectNoWrite()` 断言。引用未声明属性或在 `TENANT` 聚合上引用 `OWNER` 时失败。

## 契约与 Manifest 检查辅助函数 {#contract-and-manifest-inspection-helpers}

优先使用这些公开测试工具，无需 `@OptIn(InternalWowApi::class)`：

| 模块 | 辅助函数 | 检查对象 |
| --- | --- | --- |
| `wow-test` | `queryIndexesOf`、`queryIndexKeysOf`、`expectQueryIndexKeys`、`stateSchemaOf`、`statePropertiesOf`、`expectFilter`、`findFilter`、`findFilters`、`flatten` | 类路径上补全后的 Manifest 片段与 `FilterExpression` 条件树 |
| `wow-test-query` | `serviceManifest`、`aggregateOf`、`stateSchemaOf`、`statePropertiesOf`、`peerContracts`、`peerContractOf`、`snapshotFieldsOf`、`snapshotFieldOf` | 合并后的服务 Manifest、对端契约以及编译后的快照查询字段描述符（`@QueryTemporal`、标题、敏感度） |
| `wow-test-spring-boot` | `wowServer<App>`、`wowInMemoryServer<App>`、`@WowTestInMemory`、`wowLocal` / `runWowLocal`、`fakePeer`（`PeerAnswer`）、`publishStateEvent`、`eventually`、`assertRejected`、`serviceOpenApi`、`serviceOpenApiTree`、`openApiTreeOf` | 进程内 Spring Boot 测试服务器（`WowServer` HTTP/命令/查询客户端）、对端桩、内存主题注入以及免启动 OpenAPI 3.1 文档渲染 |
