# 数据集、跨服务统一数据权限与数据洞察（Wow Insights）

日期：2026-12-15。基线：`main` `2a4494195a`（`v10.0.0-rc.16`）。状态：已实施（D623；D624 修订时间线：Stage 0–3 全部纳入 `10.0.0`；D626 于 2026-12-16 批准转正，#9641、#9642 摘除实验标记）；Stage 4 属 `10.x` 长期演进，未实施。§6.2 第 3 项的通用多聚合行动作（含目录项的 `actionsPath`、实时状态预览、L0 的行动作 Hook 与 L2 的 `detail: 'auto-state'`）没有宿主提供过，已移出框架的发布包（#9770）；分析目录控制台自己的行动作保留。上位文档：[目标架构](00-architecture.md)、[数据协议](08-data-protocols.md)、[数据权限](2026-11-02-data-permission-design.md)、[决策台账](decisions.md)。

## 1. 起因与范围

Wow 10 原先将数据集查询、聚合表达式、查询 Schema 声明、`wow-clickhouse` 与视图引擎分析接口划为 `@ExperimentalWowApi`（D216、D366 ⑦、D431 ④、D477 ②、D561 ④），以便在 10.0 冻结公开 API（D418：10.0.x 二进制兼容、10.x 源码兼容）后仍保留演化空间。在 `v10.0.0-rc.16` 基线上，团队围绕四个核心场景展开系统设计评审：

1. 分析目录（`platform/analytics/catalog`）如何定义跨聚合、跨上下文数据宽表，并分发给多个业务应用；
2. 视图引擎（`typescript/wow-view-engine`）如何发现这些宽表并用于多聚合数据分析与业务回写，打破只能单聚合根分析的限制；
3. 各聚合根所属的业务服务均定义了各自的数据访问策略（`@Access` / `AccessPolicy` / `ReadAuthorizer`，D390），跨聚合宽表如何实现**单一事实源（SSOT）统一权限治理**；
4. 视图引擎如何灵活、低成本地集成到各类业务应用，并在视图引擎之上确立面向业务租户的数据消费门户层（**`Wow Insights` / 数据洞察**）。

本文同时收口 10.0 GA 前仍存在的 API 定级止血项、安全/正确性必修缺陷（D431 ④「实验性不放宽正确性」）、D493 ⑤ 遗留的数仓隐私默认行为，以及聚合协议、数据集、`wow-clickhouse` 与视图引擎分析接口的毕业硬门槛。按 **D624**，Stage 0 → Stage 1 → Stage 2 → Stage 3 全部纳入 `10.0.0`（GA 之前完成），上述面向使用者的公开表面在通过全部质量门槛后于 `10.0.0` GA 统一摘除 `@ExperimentalWowApi` 转为稳定 Public API（进入 D418 兼容承诺）；`@WowSpi` 表面、不相关的实验性模块及 Stage 4 长期演进项保持原界。

## 2. 现状与五大核心断层

基于 `v10.0.0-rc.16`（`2a4494195a`）的代码与决策台账实证盘点（`rc.16` 已完成 `UnavailableDatasetQueryGateway` 鉴权、`PeerReadRoutes` 404、`descriptor.ts` 对齐、`#7586` 定点分桶、`#9505` X-124 版本探测、`#9495` CH-8 偏移上限、`#9020` ClickHouse 双下划线表名以及 HTTP/TS `AggregationResult`/`DatasetList` 信封化），当前数据集与视图分析链路仍存在五类结构性断层：

| 断层 | 现状与代码位置（`rc.16` 实证） | 影响 |
| --- | --- | --- |
| **1. 宽表分发与多后端断层** | `DatasetPublicationWatcher`（`platform/analytics/catalog/server/.../DatasetPublicationWatcher.kt:66-115`）仅存在于未发布的目录服务端，进程内轮询 `DatasetState` 快照灌入自身 `QueryDatasets`；`DatasetArtifact` 耦合 ClickHouse 物理 `ddl`/`select`/`SourceColumn`；`HostDatasets.provided`（`host/spring-boot/.../HostDatasets.kt:77-83`）硬限单一 `QueryDatasetProvider`；`AggregateProperties.kt:58-88` 与 `SinkAutoConfiguration.kt:132-150` 硬编码 ClickHouse 选项 | 业务应用无法订阅目录发布的宽表，只能手写静态 `META-INF/wow/dataset/*.json`；无法按渠道灰度或共存多个数据集后端 |
| **2. 跨服务权限撕裂与半连接放大** | `QueryDatasetScope.access`（`query/query/.../QueryDataset.kt`）仅支持单个本节点托管聚合；`DatasetBinder`（`platform/analytics/catalog/domain/.../DatasetBinder.kt:332-352`）按 D390 C4 方案 A 一刀切拒绝受治聚合源表；单聚合场景下 `ClickHouseDatasetAccess` 在外层叠加 `IN (SELECT ... FROM <ctx>__<agg>__state FINAL)` 半连接，产生 2.18x–3.69x 延迟放大（原性能 #23，见 D578 删台账前提交 `8389d50190`）；访问遍历重盖章未向 `ClickHouseSink` 推送新属性（同见 `8389d50190`） | 凡启用 `@Access` 的核心业务聚合彻底无法进入分析目录宽表；大租户半连接开销随聚合数线性膨胀；访问遍历重盖章不同步数仓 |
| **3. 视图引擎单聚合残余与高接入成本** | `defineDataset()`（`typescript/wow-view-engine/src/runtime/define/defineDataset.ts:57-131`）未推导 `timeField`、未透传 `group`/顶层 `metrics`、无默认系统视图；`DatasetEntry`（`QueryHandler.kt:90-96`、`wire.ts:509-517`）仅含 5 字段缺 `version`/`actionsPath`，`FieldDescriptor`（`fieldDescriptor.ts:208-257`）缺 `exactNumber`/`group`（`DatasetClient` 虽已借 `DescribedQueryClient` 按 D601/D605 对溢出值保真，但缺乏显式稳定文本契约与 `fromEntry`/`open`）；完整接入需手写 ~800 行胶水，旗舰示例 `examples/eshop/web/src/pages/AdminPage.tsx`（787 行）仍未接入视图引擎 | 宽表在看板、钻取、多聚合行操作上退化为孤立扁平表格；中小业务团队接入与运维门槛过高 |
| **4. 治理控制面与业务消费面混杂** | `platform/analytics/catalog` 是 `(platform)` 租户治理控制面（持有 ClickHouse `CREATE/DROP VIEW` 凭据），却在 `catalog/console` 硬塞业务消费页 `RowsPage`/`BoardsPage`（默认 `wow.console.view-store.enabled: false` 退回浏览器存储，虽新增可选 `:console-relay` 对接 `view-store` `#9528`，但仍寄宿于 `(platform)` 治理台）；`platform/view-store` 属业务租户面（`ViewStoreConfiguration.kt`）却无一等母体应用 | 破坏 `(platform)` 安全信任域边界；`wow-view-engine` 被迫同时背负“嵌入式组件”与“准 BI 门户”双重职责 |
| **5. 残余 API 级别与安全边界硬 Bug** | `JavaRowQueries.aggregate*`（`edge/client/.../JavaQueryApi.kt:163-169`）漏标 `@ExperimentalWowApi`；`CaseFolding`（`CaseFolding.kt:35-36`）仍在 `:query-api` 标实验性、`QueryDatasetLineage.DECLARED`（`QueryDatasetLineage.kt:31-52`）公开可绕过血缘；`DatasetVisibility.DEFAULT`（`DatasetVisibility.kt:40-48`）误杀 `scope.access` 数据集；`GET /wow/dataset`（`QueryHandler.kt:190-208`）绕过 `ReadAuthorizer`；`ScopeQueryPolicy`（`ScopeQueryPolicy.kt:128-132`）误查数据集名；`DatasetQueryModelProfile`（`DatasetQueryModelProfile.kt:29-64`）缺失 `tenant` 游标键；`HttpQueryApi.datasets()`（`HttpQueryApi.kt:152-156`）路径未编码；`ClickHouseTable.supportsFinal`（`ClickHouseTable.kt:175-201`）误拒 `Distributed` 表 | 存在 D418 意外转正风险、跨租户游标漏行风险、权限绕过与集群表误拒风险 |

## 3. 第一性原理与设计原则

1. **单一事实源（SSOT）**：宽表定义与血缘的唯一事实源在 `analytics/catalog`；聚合访问策略（`@Access` + `AccessPolicy` + `ReadAuthorizer`）的唯一事实源永远在拥有该聚合的业务领域服务；视图、偏好与业务词典的唯一事实源在 `view-store`。严禁跨层复制第二份策略或元数据。
2. **两跳边界隔离**：严格区分两套契约——**控制面 → 查询节点**使用存储中立的 `PublishedDatasetDescriptor`（承载物理存储引用与 `accessSources`）；**查询节点/BFF → 浏览器**使用 `DatasetEntry` + `QueryModelDescriptor`（绝不暴露物理表名、ClickHouse DDL 或 `__access_*` 隐藏列）。
3. **三层产品解耦（内核库 / 治理控制面 / 业务消费门户）**：`wow-view-engine` 专注渲染、分析与交互内核；`platform/analytics/catalog` 专注 `(platform)` 域的数据建模、审批与分发；上层消费门户 **`Wow Insights`（数据洞察）** 专注业务租户域的数据发现、探索、团队看板与 L3 零代码嵌入，且**绝不成为 L0–L2 嵌入式集成的前置依赖**。
4. **功能特性与集成体验优先于包体积**（用户拍板，D623）：业务应用选择视图引擎的核心价值是完整、一致的分析交互与零胶水集成体验，不为了追逐极致包体积而对嵌入式组件做阉割式功能裁剪；优化手段以按需子入口、合理代码分割与降低接入门槛为主，不牺牲核心分析与交互能力。
5. **默认拒绝与失败关闭（Fail-Closed）**：遵循 [数据权限](2026-11-02-data-permission-design.md) R2/R4/R7。多聚合宽表中任一受治源策略无法解析即拒（403/503），动态策略仅能收紧不可放宽静态血缘 `CONFIDENTIAL` 下限；授权检查（403）恒先于状态提示（409）。
6. **兼容承诺与正确性底线（D418、D431 ④、D624）**：实验性不放宽正确性与安全门禁；聚合协议与数据集、数仓及视图分析接口在 `10.0.0` GA 前按两轨依次通过全部硬门槛后再摘除 `@ExperimentalWowApi`，确保进入 D418 兼容承诺时表面已彻底定型。

## 4. 支柱一：分析目录宽表定义与多应用分发

### 4.1 宽表定义与分发策略解耦

将 `Dataset` 聚合模型清晰拆分为两层：**数据定义（`DatasetDefinition`，变更触发编译新版本视图 `ds_<ctx>_<name>_<digest>_v<N>`）**与**分发策略（`DatasetDistribution`，变更不触发 DDL 重编译）**。

1. **增强 `DatasetDefinition`**（`platform/analytics/catalog/api/.../DatasetValues.kt`）：
   - **跨聚合/维表 JOIN 基线**：主表 `subject` 决定默认作用域；非 `tenantless` 源强制配对租户键；共享维表须经审批流放行。
   - **集合展开 `unnest`**：支持对源表 JSON 数组路径声明展开别名（如订单 `state.items`），ClickHouse 编译为 `LEFT ARRAY JOIN JSONExtractArrayRaw(...)`，复用 `#7829` 的 `declaredPaths` 与血缘敏感度继承，打通「订单 + 订单项 + 商品维表」三级宽表。
   - **预聚合子源 `rollups`**：支持对 1:N 关联源（如 `order × payment` / `shipment`）先按 `(tenant_id, order_id)` 声明预汇总子查询（`groupBy` + `SUM`/`COUNT`/`MIN`/`MAX`）再 JOIN 主表，消除主表指标扇出翻倍。
   - **语义透传与业务指标**：`DatasetColumn` 显式继承源 Schema 的 `description`、`group`、语义类型（`money(currency)` / `enum` / `temporal` / `duration` / 多聚合 `reference`），不再仅由 ClickHouse 物理类型串反推；新增 **`metrics: List<DatasetMetric>`**（复用 `wow-query-api` 的 `AggregationMetric` 语法子集，声明如 `gmv`/`aov`/`paid_orders` 等统一口径 KPI）。
2. **新增 `DatasetDistribution`**（命令 `ConfigureDatasetDistribution`、`PromoteDatasetChannel`）：
   - **目标选择器 `targets`**（OR 匹配，一表多用）：`apps: Set<String>`（按 `appId`）、`contexts: Set<String>`（按宿主托管上下文）、`tags: Set<String>`（按业务域标签）、`catalogHosted: Boolean`（是否由目录自身托管查询）。
   - **多渠道灰度 `channels: Map<String, Int>`** + `appOverrides: Map<String, Int>`：利用版本化物理视图天然并存的特性实现 `stable`/`canary` 零冲突灰度与秒级回滚。
   - **双消费模式 `servingMode`**：`CATALOG_HOSTED`（无直连数仓网络权限的轻量前端/BFF 走代理查询）与 `APP_EMBEDDED`（业务宿主本地 `QueryDatasets` 直查数仓）。

### 4.2 存储中立分发契约与推拉同步机制

1. **存储中立分发 DTO（`PublishedDatasetDescriptor`）**：
   - 剥离 `DatasetArtifact` 中的 ClickHouse `ddl`/`select`/`SourceColumn`，直接承载标准 `QuerySchemaDeclaration`、`scope`、`identity`、`eventTime`、`storage: { backend, table, deduplicate }`、`accessSources`、`metrics` 与 `catalogVersion`/`channel`/`etag`/`status`。
   - 消费端直接反序列化为 `QueryDataset`，消除 `ClickHouseDatasetColumns.kt` 重复的类型解析代码，同时避免全量扫描膨胀的 `DatasetState.versions` 历史。
   - **信任边界**：不引入复杂的非对称签名 `lineageProof`；安全边界由受信任的 `wow.query.dataset.catalog.endpoint` + 内部网络/TLS + `@WowSpi` 受控 `DECLARED` 构造入口 + `accessSources` Fail-Closed 校验共同守住（与 D295、D300 一致）。
2. **推拉结合与高可用韧性**：
   - **增量拉取基线**：目录提供 `GET /analytics-catalog/publications?app=...&contexts=...&tags=...&channel=...&since=...`（带 `ETag`/304 协商）。
   - **亚秒级加速（`Pull-on-Notify`）**：目录发布/回滚/退役/`NEEDS_REVISION` 时通过 SSE 推送极小变更通知 `{name, channel, catalogVersion, status}`，触发宿主立即增量拉取（收敛延迟 `<500ms`）；断连靠 5 分钟全量对账自愈。
   - **宿主通用拉取器与 LKG 缓存**：将 `DatasetPublicationWatcher` 下沉为 `host/spring-boot` 通用订阅组件（`wow.query.dataset.catalog.*`），原子落盘 **Last-Known-Good（LKG）** 快照；冷启动若目录不可达，有 LKG 则带 `degraded=catalog-unreachable` 照常服务查询。支持冲突策略 `wow.query.dataset.precedence = FILE_FIRST | CATALOG_FIRST | REJECT_CONFLICT`；退役时先移除目录绑定、物理视图保留 7 天保护在途游标。
3. **多后端路由解耦**：
   - `QueryDataset.storage` 约定可选保留键 `backend`（缺省时若仅有一个可用 `QueryDatasetProvider` 保持零配置体验）；
   - 解除 `HostDatasets.provided` 的单 Provider 硬限制（改为按 `provider.type` 映射分发）；`AggregateProperties.clickhouse` 与 `SinkAutoConfiguration.aggregateOptions()` 泛化为 `sinks.<type>.*`；`QueryDatasets` 升级为锁外血缘解析、一次性 `resolveLineage`、Prepare-Commit 不可失败提交与 `AutoCloseable` 取消句柄。

## 5. 支柱二：跨聚合服务数据访问策略统一

### 5.1 统一架构：方案 D（分层混合架构）

各聚合所属服务继续作为 `@Access`、`AccessPolicy` 与 `ReadAuthorizer` 的唯一事实源；所有策略求值结果统一汇聚为 `wow-api` 既有的存储中立三值 AST **`AccessPredicate`**（`api/api/.../AccessPredicate.kt`：`Allowed`/`Denied`/`Unknown`/`Comparison`/`Not`/`AllOf`/`AnyOf`），由三层机制协同执行：

| 层级 | 机制 | 覆盖比例 | 运行期特征 |
| --- | --- | --- | --- |
| **Layer 1 快路径（声明式 `AccessRule` IR）** | 在 `AccessPolicyBuilder`（`AccessPolicy.kt`）新增无闭包声明式构造（`callerClaim`、`callerClaims`、`callerHasRole` 等），**同一份源服务 Bean 代码**本地执行的同时导出纯数据 JSON IR，随 Manifest/Sink 写入 `wow_catalog`（带 `policyDigest`） | **90%+ 常规策略**（租户/属主/空间/部门 `IN`/组织树 `startsWith`/共享 `contains`/角色豁免/布尔组合） | **0 RPC**；源服务宕机分析照常运行；任意宽表节点直接基于当前 `Caller` 求值下推 |
| **Layer 2 全兼容兜底（源服务部分求值）** | 对使用任意 Kotlin 闭包或自定义 `ReadAuthorizer` 的源聚合，`wow_catalog` 标为 `policyMode = DELEGATED`；源服务内网端口暴露只读批量求值口 `POST /wow/internal/access/resolve`，返回 `{ aggregate, authorized, denyCode?, predicate: AccessPredicate, policyVersion, ttlSeconds }` | **~10% 复杂动态策略与外部查表逻辑** | 宽表节点并发求值 + 短 TTL 缓存（15–30s，按 `callerDigest × aggregate × op × policyVersion`；支持 `ttlSeconds=0` 禁缓存）；源不可达且缓存失效时 **Fail-Closed 拒绝** |
| **Layer 3 企业级叠加（`@WowSpi DatasetPolicyResolver`）** | `suspend fun resolve(caller: Caller, dataset: QueryDataset, action: ReadAction): DatasetPolicyDecision`，输出 `rowFilter`、`columnActions`（`ALLOW`/`MASK`/`REDACT`/`DENY`）与 `minGroupCount`（k-anonymity） | CoSec 8 后续数据策略 / 企业统一 PDP / 动态按角色列权限 | 与源聚合策略恒取 **`AND`**（只紧不松），且不可将静态血缘 `CONFIDENTIAL` 降级为明文 |

> **关键安全实现约束（`ReadAuthorizer.kt` 核查发现）**：Wow 内网服务模式下的 `vouched` 调用者会剥离 `roles` 与自定义 `attributes`。因此 Layer 2 部分求值请求**严禁使用裸 `vouched` 身份**，必须由查询节点/网关透传经认证的原始 `CoSec-Identity`（或网关签名的完整 `Caller` 令牌），确保源服务完整读取 `caller.roles` 与 `caller.claims(...)`。

### 5.2 四维权限模型与多聚合 JOIN 合成规范

1. **操作级差分（5 类正交边界）**：
   - `DESCRIBE`：`GET /wow/dataset` 补齐 `ReadAuthorizer(QueryType.DESCRIBE)`（`UnavailableDatasetQueryGateway` 已在 `rc.16` 补齐），再过修复后的 `DatasetVisibility`（当 `access` 接管数据集时不再要求冗余 `scope.owner`/`scope.space` 列）；
   - `AGGREGATION` / `COUNT`：支持附加最小分组桶阈值 `minGroupCount`（k-anonymity，编译为 SQL `HAVING count() >= k` / 残余算子）；
   - 明细下钻（`SINGLE`/`LIST`/`PAGED`/`CURSOR`）：独立于汇总授权，支持「可看看板汇总、不可下钻/导出明细」；
   - 列级动态控制与受控揭示：由 `ColumnAction` 取代粗粒度全局开关；当列可见性随角色变化时，`QueryModelDescriptor.version`（ETag）必须混入调用方的列策略指纹，防止 HTTP 缓存跨角色串权；
   - 回写行操作（`ROW_ACTION`）：宽表仅透传 `AggregateRef` 与动作发现，命令执行必须经 `CommandClient.of(caller)` 直达目标服务 `CommandAuthorizer` + `AccessPolicy.write` 实时裁决。
2. **多聚合 JOIN 合成语义（基于 `join_use_nulls = 1` 区分「无关联行」与「存在但无权」）**：
   - **`INNER JOIN`（`A INNER JOIN B`）**：固定 `Policy(A) AND Policy(B)`（经审批的 `REFERENCE_ONLY` 共享维表除外）；任一源 `ReadAuthorizer` 拒绝则整查 403。
   - **`LEFT JOIN`（`A LEFT JOIN B`，在 `DatasetDefinition.joins` 显式声明 `JoinAccessMode`）**：
     1. **`MASK_COLUMNS`（BI 宽表 `LEFT JOIN` 维表默认模式）**：外层 `WHERE` 仅保留 `Policy(A)`，保证主表 GMV/订单数等核心指标不因右表受限而失真；所有源自 `B` 的列及血缘依赖 `B` 的计算列（`DatasetField.inputs`）统一包裹 `if(__access_b__raw IS NOT NULL AND <pred_B>, expr, NULL)`；当查询在 `WHERE`/`GROUP BY`/聚合指标引用 `B` 列时叠加同等谓词（无权行在过滤与分桶时均视作 `NULL`，阻断 `WHERE b.vip_level='S'` 探测）；右表 `ReadAuthorizer` 拒绝等价于 `pred_B = Denied` 触发右表列置空。*边界声明：`MASK_COLUMNS` 隐藏右表字段值；若右表记录的“存在性本身”涉密，须显式选用 `RESTRICT`。*
     2. **`RESTRICT`**：`allowUnmatched = true`（默认）编译为 `Policy(A) AND (__access_b__raw IS NULL OR Policy(B))`，保留无关联主行、剔除有右表但无权行；`allowUnmatched = false` 编译为 `Policy(A) AND Policy(B)`；源 `ReadAuthorizer` 拒绝则整查 403。
     3. **`REFERENCE_ONLY`**：须经目录审批流记录依据并硬锁仅投影非敏感列，豁免行级策略。
3. **数值敏感与条件计数防侧信道**：
   - 利用开放密封接口 `QueryMask`（`query/query/.../MaskRule.kt`）新增 **`QueryMask.REDACT`**（响应置 `null` 或裁切键），放宽 `QuerySchemaMerger` 允许 `INTEGER`/`DECIMAL`/`Temporal` 标量声明 `CONFIDENTIAL + REDACT`，零改动 `MaskRule` 结构即纳入 `PROTECTED_AGGREGATION` 与 `PROTECTED_COMPARISON`；
   - 在 `QuerySensitivityPolicy` 新增 **`displayAggregationFilterable: Boolean = false`**，阻断 `DISPLAY` 字段在聚合 `filter` 与 `Count(filter)` 中的二分/分桶还原侧信道，同时保持普通列表/分页的 9.x `displayComparable = true` 兼容语义。

### 5.3 ClickHouse 性能（消除 3.7x 半连接）与 R7 即时撤销闭环

1. **宽表逻辑 `VIEW` 内联隐藏访问列（核心性能破局）**：
   - `ClickHouseSinkSchema`（`#9020` 采用双下划线表名 `<ctx>__<agg>__state`、`__state_flat`、`__state_events`）已在 `__state` 表将 `access` 原文与类型化 `access_<attr>` 存为 `MATERIALIZED` 列（D412，`ComputedColumns.kt`），且 `DatasetCompiler` 编译宽表逻辑 `VIEW` 时本就从 `<ctx>__<agg>__state FINAL` 读取。
   - 改造方案：`wow_catalog`（`ClickHouseCatalog.kt`）增补 `access_attributes` 元信息；`DatasetCompiler` 对每个受治源表（别名 `a`）在视图 `SELECT` 中自动内联隐藏列 `a.access_<attr> AS __access_<a>_<attr>` 与 `a.access AS __access_<a>__raw`（**绝不写入 `PublishedDatasetDescriptor.schema.fields`**，调用方不可投影或探测），同时在 `PublishedDatasetDescriptor.accessSources` 透传源归属、JOIN 模式与隐藏列前缀；
   - 查询编译时直接下推为当前视图上的普通列条件（如 `WHERE __access_o_department = {p0:String}`）。ClickHouse 25.3 自动将过滤**下推至 JOIN 之前的 `__state FINAL` 子查询**——彻底消灭二次 `__state FINAL` 扫描与大集合哈希半连接，多聚合宽表查询开销由 2.18x–3.69x 回归 **~1.05x**，且天然保持 R7 即时生效。单聚合 `<ctx>__<agg>__state_flat` 文件数据集复用同一机制。
2. **历史事件表 / 未来物理物化宽表**：由 Sink 额外维护极窄表 `<ctx>__<agg>__access`（仅存 `(tenant_id, aggregate_id, access_seq, access, access_*)`，IO 为原 `__state` 的 5%–10%）承接 R7 关联查询。
3. **补齐 Access Walk 同步缺口（原路线图候选，见提交 `8389d50190` 与对应 GitHub issue）**：访问遍历向 `ClickHouseSink` 推送重盖章记录，由 `ClickHouseSink` 接收并追加带单调 `access_seq` 的新行，确保 `accessRevision` 遍历重盖章实时同步至数仓 `__state`/`__access`。

## 6. 支柱三：数据洞察（Wow Insights）与视图引擎全功能低成本集成

### 6.1 三层产品版图与 `Wow Insights` 定位

正式确立在视图引擎之上建立面向业务租户的数据消费门户层，定名为 **`Wow Insights`（中文「数据洞察」）**（备选语义别名「数据门户 / Data Portal」），与 `Analytics Catalog` 形成「**Catalog（生产治理）→ Insights（消费洞察）**」双子星产品线：

| 层级 | 定位与信任域 | 核心职责 | 与 L0–L3 集成关系 |
| --- | --- | --- | --- |
| **底层能力库** | `wow-view-engine` + `wow-client` + `wow-react`（npm 库） | 查询 SDK、图表与表格渲染、分析探索、看板运行时、实体绑定 | 直接支撑 **L0 / L1 / L2** 零门户嵌入式集成 |
| **数据生产治理面** | `platform/analytics/catalog`（`(platform)` 域） | 源表发现、敏感审批、宽表建模/编译、渠道分发；控制台收敛为治理与轻量样本预览 | 生产宽表并按 `DatasetDistribution` 分发给业务应用与 `Wow Insights` |
| **上层数据消费门户** | `platform/analytics/insights`（**业务租户域**） | 四大一级栏位：**数据广场**（按域/标签自助选宽表）· **分析探索** · **看板空间**（直连 `view-store` + 租户词典）· **嵌入中心** | **天然作为 L3 `<wow-view>` 零代码嵌入的托管母体与联邦 BFF 宿主**；同时反向为 L1/L2 提供团队共享视图 |

**三条架构红线**：① **零独立领域数据库**（薄 SPA + 联邦 BFF/网关路由，组合复用宽表查询、`platform/view-store` 与行动作中继；小规模可同网关静态托管）；② **绝非 L0–L2 前置依赖**（业务应用可完全不部署它而直接嵌入宽表分析）；③ **绝不造第二套元数据与权限**。

### 6.2 统一边协议契约（7 项跨层接缝已全部对齐）

1. **目录发现：`GET /wow/dataset?tag=<tag>`**（`ETag` / `If-None-Match` 304，`Cache-Control: private, no-cache`，返回 `DatasetList` `{"datasets": [...]}`）：
   - `DatasetEntry` 在既有 `{ name, context, dataset, title, path }` 基础上增补可选 **`description`**、**`version`**（等同描述符 ETag，供 `DatasetResources` O(1) 跳过重复 `describe`）、**`tags`**、**`actionsPath`**（缺省时客户端零 404 盲探）；确立 `path` 与 `actionsPath` 为权威路由（兼容联邦 BFF 重写）。
2. **能力描述符增量：`GET {entry.path}`**（`ETag`/304，兼容 `rc.16` 既有 `QueryModelDescriptor`）：
   - **顶层增量**：**`metrics?: SemanticMetricDescriptor[]`**（置于顶层而非 `analysis.metrics`，避免与 `AggregationMetricType[]` 冲突，承载业务预置 KPI）；**`access?: { scoped, maskedColumns?, joinMasks? }`**（供前端 `StatusStrip` 温和告知数据范围与列脱敏状态）。
   - **`FieldDescriptor` 增量**：**`exactNumber?: boolean`**（在 `DescribedQueryClient` 既有溢出保真 D601/D605 之上，提供稳定的精确数值文本契约，配合 `DatasetClient.fromEntry`/`open` 与 `QueryModelClient.withDescriptor`）；**`group?: string`**（供大宽表自动生成 `fieldGroups`）；**`semantic.tenantField?: string`**（支撑跨租户 `AggregateRef`）；**`sensitivity: { level, comparable, aggregatable?, mask? }`**（与现有 `fieldDescriptor.ts` 增量兼容）。
3. **通用多聚合行动作协议（下沉至 `edge/http` 可选能力，服务目录与本地宽表）**：
   - 发现：`GET {entry.actionsPath}`（`ETag`/304）返回 `ReferenceActions`，字段项包含 `{ field, label?, context, aggregate, tenantField?, statePreview?: boolean, commands }`（下沉并复用目录侧已有 `CommandInput.format` `#8974`/`#9410` 保真精确数值）；
   - 执行：`POST {entry.actionsPath}/{field}/{command}`，将 `{ target: { id, tenantId? }, body }` 放入请求体（规避路径编码并携带完整 `AggregateRef`），透传 `Wow-Request-Id`/`Wow-Wait`/`If-Match`，拒绝 `@InternalCommand`，原样透传拥有方 `CommandResult` 与 `Problem`；
   - 实时状态预览：采用**相对约定子路径** **`GET {entry.actionsPath}/{field}/state?id={id}&tenantId={tenantId?}`**（仅 `statePreview: true` 时启用，**废除绝对 `statePath` 字符串**，联邦 BFF 零响应体改写即可透传、彻底避免 404）。
4. **视图存储权限探测：`GET /view-store/capabilities`**：
   - 1:1 映射 `ViewStore.ts` 中的 `ViewPermissions`（返回 `{ available, audiences: { personal, shared, system }, changeAudience, preferences, datasetWording, limits }`），彻底取代客户端按角色名猜权限（相比 `rc.16` `createRoleViewPermissions` `#9494` 更权威）；`404`/`501` 自动降级本地存储。

### 6.3 打破单聚合分析限制与全功能低成本集成（L0 → L3）

**设计指导原则（D623）**：**功能特性与集成体验优先于包体积**。嵌入式组件保留完整的分析、筛选、图表、排序、导出、详情与实体联动能力，不做牺牲功能的激进裁剪；通过按需子入口（`./ui/embed`、`./ui/workbench`、`./ui/dashboard`）、ECharts 按家族异步加载与一站式引导工厂降低接入代码量与运维复杂度。

| 层级 | 适用场景 | 入口与接入形态 | 后端条件 | 典型代码量 |
| --- | --- | --- | --- | --- |
| **L0 极简无头** | 自有图表/表格、C 端页面 | `@ahoo-wang/wow-client`（`DatasetClient.fromEntry`/`open`、`QueryModelClient.withDescriptor`、`DatasetActionsClient`）+ `@ahoo-wang/wow-react`（新增 `useDatasets`、`useQueryDescriptor`、`useDatasetActions`） | 任意查询接口 / BFF | ~12 行 |
| **L1 全功能轻量嵌入** | 业务管理页/详情页直接嵌入宽表分析图或明细表（如 `eshop` 销售分析 Tab） | `@ahoo-wang/wow-view-engine/ui/embed`：无状态直连组件 `<QuickAnalysis />` / `<QuickTable />`（零 `ViewStore`、零 `instanceId`，内置 `ephemeralViewStore()` 与 `fetcher` 级目录缓存兼容联邦 BFF）；完整保留互动、表图切换、导出、详情、自动精度与默认视图合成 | **零 `view-store`**，仅需查询接口 | **5–15 行** |
| **L2 一站式应用工作台** | 完整后台运营台、多聚合宽表探索与看板编排 | `createWowViewApp()` + `bindEntity('ctx.agg', { route, detail: 'auto-state', actions, renderChip })` + `ViewHost`（新增 `app`、`tokenSource="auto"`、`height="fill"\|"auto"`、**`rolePreset="viewer"\|"analyst"\|"admin"`** 避开既有主题 `preset`、`entities`、`cellRenderers`） | 单入口联邦 BFF + 可选 `view-store` | **<40 行**（取代 ~880 行胶水） |
| **L3 跨栈零代码嵌入** | Vue 3 / Angular / React 18 / 低代码门户 / 纯 HTML | `@ahoo-wang/wow-view-embed`（`<wow-view>` Custom Element + Signed Iframe `postMessage` v1 协议；`token` 强制 **JS property-only setter** 不落 DOM/URL，校验 `event.origin` + `channelId`，支持 `wow:entity:open` 回跳宿主路由与无感续签） | `Wow Insights` 托管母体 + 短期 Embed Token | **3 行** |

### 6.4 关键机制与四档 `ViewStore` 降级

- **`defineDataset()` 一等公民化**：自动推导 `timeField`（`role='event-time'` → `temporal-*`）接入看板全局时间筛选器；无损透传 `REFERENCE`/`MONEY`/`DECIMAL`/`DURATION` 与 `group`（自动折叠大宽表）；消费顶层 `descriptor.metrics` 呈现推荐业务指标；无已存视图时确定性自动合成「趋势概览 + 明细」默认系统视图。
- **实体级联动（`bindEntity`）**：按 `context.aggregate` 一次声明，在所有引用该聚合的宽表与看板中全局生效——`dashboard/wiring.ts` 优先按同一 `ReferenceSemantic` 跨宽表/单聚合自动连线；`analysis/drill.ts` 支持按分组实体跨宽表钻取；行菜单内置 `datasetReferenceActions()` 按目标聚合分组并与业务强类型 `CommandClient` 覆写无缝合并。
- **边界 UI 态规范**：`403` 展示中性锁图标（无红框、无重试）；`409`（`DATASET_UNAVAILABLE`/冷启动 `provisional`）允许重试；`200` 含 `descriptor.access` 裁剪时 `StatusStrip(tone="info")` 温和告知；SSE 推送宽表新版本时在条尾提示点击刷新，不打断编辑。
- **单入口联邦 BFF（多服务场景）**：内网 `PeerReadRoutes` 补齐 `GET /wow/dataset`，JVM `WowClient` 补 `DatasetDirectory`（`list`/`describe`）与显式数据集路由；~45 行 WebFlux BFF 以 `mode: user` 并发聚合多上游目录（本地受治服务优先首胜去重），将 `path`/`actionsPath` 重写为 `/api/datasets/{upstream}/wow/dataset/...` 透明代理，单上游故障优雅降级，浏览器永远只配 1 个同源 `Fetcher`。
- **四档 `ViewStore` 持久化降级**：Tier 0 `ephemeralViewStore()` → Tier 1 `localViewStore(ns, { portable: true })`（内置 JSON 导出/导入分享）→ Tier 2 可选嵌入式 `wow-view-store-starter`（同进程复用业务 DB 与鉴权，按 `@ExperimentalWowApi` 评估发布）→ Tier 3 独立 `platform/view-store`（配 `GET /view-store/capabilities`；亦可经 `:console-relay` 复用）。

### 6.5 面向最终用户的 Storybook 场景验收基线

视图引擎与 `Wow Insights` 的交付验收以 **Storybook 真实终端零售业务场景**为准绳，界面文案与交互旅程彻底消除开发术语（不向终端用户暴露 `Manifest`、`AST`、`ClickHouse`、`ETag`、`AggregateRef` 等内部概念），覆盖以下 6 个必验场景：

| # | 验收场景（面向零售运营 / 分析师 / 客服） | 验收要点 |
| --- | --- | --- |
| **1** | **数据广场（发现与挑选宽表）** | 按业务主题与标签浏览可用宽表（如「订单经营全景」「退货归因宽表」「客户复购分析」），支持关键词搜索、查看指标口径与更新状态、收藏常用宽表并一键进入探索 |
| **2** | **跨表探索与行级业务操作** | 在「订单经营全景」按商品类目与渠道查看成交额与客单价，点击异常类目下钻明细行；点击订单/商品/客户芯片弹出右侧实时状态抽屉；行操作菜单按实体自然分组执行「发货」「取消订单」「标记客户」等业务动作 |
| **3** | **月度销售复盘联动看板** | 同屏编排「月度销售趋势」「类目成交占比」「区域业绩排名」「退单明细」等多宽表面板；切换全局月份或点击任一大区/客户，跨宽表面板基于共享实体自动联动筛选 |
| **4** | **权限与数据更新边界态** | 完整演练五类真实边界：按组织/大区裁剪时的顶部温和范围说明、敏感字段脱敏及不可聚合原因提示、无权查看（403）的中性锁定态、宽表同步或维护中（409）的可重试态、以及新版本宽表发布后的非侵入式顶部刷新提示条 |
| **5** | **客户详情页嵌入式宽表视图** | 在业务系统的客户详情页直接嵌入该客户的消费趋势图与近期订单宽表明细（自动锁定当前客户范围，零跳转即可切换图表/表格、排序与导出） |
| **6** | **商品详情页嵌入式宽表视图** | 在业务系统的商品详情页直接嵌入该商品的销量走势、退货原因分布与关联订单明细（保留完整分析交互，支持点击订单号直接跳回订单详情页） |

## 7. 支柱四：API 定级止血、安全修复与分轨毕业标准

### 7.1 10.0 GA 前必修与加固项（决策 G1、G2 与 D431 ④）

1. **数仓隐私默认对齐（G1，了结 D493 ⑤）**：ClickHouse Sink 默认剥离 `remote_ip` 与 `user_agent`（与 Kafka 状态主题对齐），新增 `wow.clickhouse.sink.include-client-facts: false` 供审计场景显式开启（`ClickHouseRows.kt:137-141` 过滤，不改表格式 1），规避不可单行擦除的个人数据合规风险。
2. **API 级别定级止血（G2，防 D418 意外转正）**：
   - `JavaRowQueries.aggregate` / `aggregateAsync`（`edge/client/.../JavaQueryApi.kt:163-169`）补标 `@ExperimentalWowApi` 并更新 ABI 与 `api-levels.md`（PR #9534：在 GA 前各 rc 构建中与 `RowQueries.aggregate` 保持一致，待 §7.2 轨道一毕业 PR 于 `10.0.0` GA 前一并摘除，见 D624）；
   - `FrameworkCodes` 4 个数据集/聚合错误码（`api/api/.../FrameworkCodes.kt:94-100`）保持 Public，补 KDoc 说明当前由实验性特性抛出；
   - `CaseFolding`（`api/query-api/.../CaseFolding.kt:35-36`）保留在 `:query-api` 但改标 `@WowSpi`（避免迫使 `analytics-catalog-domain` 引入 `:query` 重依赖，效仿 `wow-api` `LedgerRequest` 先例）；
   - `QueryDatasetLineage.DECLARED`（`query/query/.../QueryDatasetLineage.kt:31-52`）收紧为 `@WowSpi` 受控入口（全仓仅 `DatasetPublicationWatcher` 1 处生产调用）；
   - `DatasetName`（`api/api/.../DatasetName.kt:24-28`）复用 `api/api/.../NameRules.kt` 补齐路径字符校验。
3. **5 项仍存的数据面安全与正确性硬 Bug（D431 ④，`rc.16` 核实清单）**：
   - `DatasetVisibility.DEFAULT`（`DatasetVisibility.kt:40-48`）感知 `scope.access`，不再误杀无 `owner`/`space` 列的受治数据集；
   - `GET /wow/dataset`（`QueryHandler.kt:190-208`）增加 `ReadAuthorizer(QueryType.DESCRIBE)` 过滤；
   - `ScopeQueryPolicy`（`ScopeQueryPolicy.kt:128-132`）对无策略绑定数据集按 `bound` 聚合查 `Ownership`（避免 `TENANT` 退化为 `OWNER`）；
   - `DatasetQueryModelProfile`（`DatasetQueryModelProfile.kt:29-64`）覆写 `cursorUniqueKey = listOfNotNull(dataset.scope.tenant, dataset.identity)`（修复跨租户游标漏行）；
   - `HttpQueryApi.datasets()`（`HttpQueryApi.kt:152-156`）补齐 `HttpTransport.encode` 路径段编码。
4. **启动期与 ClickHouse 运维加固**：
   - `QueryEngine.requireModels()`（`QueryEngine.kt:161-173`）纳入无 I/O 数据集声明预检 + `ClickHouseQuerySchemaAdapter`（`ClickHouseQuerySchemaAdapter.kt:55-67`）对已知 Sink 表冷启动返回 `provisional(true)`；
   - `ClickHouseTable.supportsFinal`（`ClickHouseTable.kt:175-201`）同查 `engine_full` 在确定性分片键约束下放行 `Distributed` 表；
   - 消除 `HostDatasets.load()`（`HostDatasets.kt:46-50`）启动期二次文件解析，并补充 Spring Boot 条件化共享 `ClickHouse Client` 自动装配。

### 7.2 10.0.0 GA 前分轨毕业标准（决策 G5、D624）

按 **D624**，以下两条轨道的全部质量门槛均作为 `10.0.0` GA 前的必过退出条件（不再延后至 10.1/10.2+），成熟一轨摘除一轨的 `@ExperimentalWowApi`，在 `10.0.0` GA 时整体转为稳定 Public API（适用 D418）：

1. **轨道一：通用聚合查询协议（Stage 2，`10.0.0` GA 前率先毕业）**：
   - 完成最后一次实验期 DSL 精修（`FilterDsl.expression` 共享表达式作用域、`AggregationQueryDsl` 全指标补 `QueryField<*>` 重载、`HavingDsl` 在已有 `BigDecimal` `#9130` 基础上补 `Int`/`Long` 或 `Number` 便捷重载、统一 `DerivedExpressionDsl.running` 与顶层 `aggregationQuery {}`、补 Java Builder 并修正 `Terms.of` 参数顺序、复核 `ComparisonOperator`/`AggregationMetric.Edge` 封闭承诺）；
   - 落地 `QueryMask.REDACT` 与 `displayAggregationFilterable = false`；
   - HTTP 与 TS 侧沿用 `rc.16` 已稳定的 `AggregationResult` 信封 `{"rows": [...]}`，Kotlin `RowQueries.aggregate` 维持解包返回 `Flow<G>`，在轨道一毕业 PR 中一并移除 `wow-query-api` 聚合/表达式/DSL/12 个 `QueryErrorCodes`、`RowQueries.aggregate`、`JavaRowQueries.aggregate*`（含 Stage 0 PR #9534 补标项）与 TS `dsl/aggregation` 的实验性标记。
2. **轨道二：数据集模型、查询 Schema 声明、`wow-clickhouse` 与视图引擎分析接口（Stage 3，`10.0.0` GA 前过全部硬门槛后毕业；原 X-124 已随 `#9505` 落地）**：
   - **门槛 1（API 与测试闭环）**：`QueryModels.datasets` 升级返回 `DatasetQueries<R> : RowQueries<R>`、内部统一迁移至 `DatasetName`、收窄并对齐数据集扁平 Schema 子集（DSL 补 `decimal`/`money`/`duration`，JSON 补 `title`/`aliases`/`deprecated`/`indexes`）；`:test-query` `MemoryQueries` 暴露 Dataset 测试能力；补齐 `DatasetQueryBackendSpec` TCK（`BOOLEAN`/`FLOAT`、`PERCENTILE`/`STDDEV`/`VARIANCE`/`DatePart`、脱敏/只写/血缘、超时取消、`metadataTtl` 变更）。
   - **门槛 2（第二个真实后端验证中立性）**：落地只读 `PostgresDatasetProvider` 并通过 `DatasetQueryBackendSpec`，证明多后端路由与 TCK 不向 ClickHouse 泄漏。
   - **门槛 3（权限闭环、消费门户与逐面稳定审计）**：完成方案 D 全部 Layer 1–3 与访问遍历向 `ClickHouseSink` 推送重盖章同步，交付 `Wow Insights` 与全部 6 个零售 Storybook 验收场景，并参照 D492 ④ 完成 `wow-clickhouse`、数据集与视图引擎分析公开面的逐面稳定 API 审计。
3. **毕业范围之外保持不变的边界（D624）**：
   - 所有 SPI 表面（`@WowSpi`：`CaseFolding`、`QueryDatasetLineage.DECLARED`、`DatasetPolicyResolver`、`QueryDatasetProvider` 等）保持 `@WowSpi`；
   - 与数据集/聚合无关的实验性表面（HTTP 运维路由与 webhook、Spring Cloud 节点发现、`wow-cosec`）保持原状；
   - Stage 4 长期演进项（L3 `@ahoo-wang/wow-view-embed`、极窄 `__access` 表、ClickHouse 集群 DDL M-4、`events` 后端 D242、可选 `wow-view-store-starter`、Trino / OpenLineage / BI SQL）保持在 `10.x`（除非另行提拔）。

## 8. 考虑过但不采用的方案

| 备选方案 | 不采用的原因 |
| --- | --- |
| **仅由拥有方服务托管受治数据集**（原 `8389d50190` 路线图单方案） | 只能解决单服务内宽表，无法支撑跨服务多聚合 JOIN（如 `order × customer × product`）；在方案 D 下已被 IR 快路径 + 部分求值完整超集覆盖 |
| **纯声明式策略 IR（禁止复杂闭包）** | 破坏 D390 已有的类型安全 Kotlin 闭包与自定义 `ReadAuthorizer` 表达力，无法兼容动态查表类复杂策略 |
| **Sink/物化表预计算静态授权标签** | 直接违背 [数据权限](2026-11-02-data-permission-design.md) R7（权限撤销必须对历史即时生效），实质退回被 D390 废弃的旧 ABAC 静态快照模型 |
| **在 `PublishedDatasetDescriptor` 引入非对称签名 `lineageProof`** | 过度工程化；内部受信任目录地址 + TLS + `@WowSpi` 受控入口 + `accessSources` Fail-Closed 校验已构成完整信任边界 |
| **将 Kotlin `RowQueries.aggregate` 返回值改为信封对象（`AggregationResult<G>`）** | HTTP 与 TS 侧已在 `rc.16` 稳定采用 `{"rows": [...]}` 信封，而 Kotlin 侧维持解包 `Flow<G>` 可保持流式消费简洁；静态近似度已有 `QueryModelDescriptor.analysis.approximate`，超限已有确定拒绝码，未来分组翻页可增量新增 `aggregateCursor(...)` |
| **`wow-generator --datasets` 静态生成数据集客户端** | 打破 D75（数据集是运行时目录对象、不进编译期 Manifest），且无法覆盖目录动态发布的新宽表；在 `DescribedQueryClient`（D601/D605）之上补齐 `FieldDescriptor.exactNumber` + `DatasetClient.open()` 即可在运行时提供稳定零配置体验 |
| **为压低包体积激进阉割 L1 视图引擎功能** | 违背用户确立的「功能特性与集成体验优先于包体积」原则（D623）；牺牲互动、图表、导出或详情会让业务方被迫退回手写页面 |
| **将 `analytics/catalog` 与 `Wow Insights` 合并为单控制台双视角** | 违背 `(platform)` 控制面（持 ClickHouse DDL 凭据）与业务租户数据面的安全隔离边界，且使多租户 `view-store` 长期寄宿于平台治理台 |
| **将上层消费门户命名为英文 `Data Mart` / `Data Hub` / `Studio`** | `Data Mart` 在数仓领域强绑定物理主题库（易与 ClickHouse/`catalog` 混淆）；`Data Hub` 撞车 LinkedIn DataHub；`Studio`/`Workbench` 与建模控制面及既有组件重名；定名 `Wow Insights`（内部用「数据广场」承接集市心智）最清晰 |
| **现在抽象 `DatasetCompiler` 多方言 SQL SPI** | 遵守 D241 ⑤；在尚无第二真实数仓前过早抽象必然固化 ClickHouse 语义，仅收口共享 `ClickHouseDatasetColumns` 即可 |

## 9. 分阶段实施路径（D623、D624）

| 阶段 | 时间点 | 核心交付 |
| --- | --- | --- |
| **Stage 0** | `10.0.0` GA 前（首轮止血） | G2 全部 API 级别修复 + `DatasetName` 复用 `NameRules`（PR #9534）；5 项仍存的安全/正确性硬 Bug 修复；G1 ClickHouse Sink 默认剥离 `remote_ip`/`user_agent`（PR #9535） |
| **Stage 1** | `10.0.0` GA 前（加固） | `QueryEngine.requireModels()` 数据集无 I/O 预检 + ClickHouse 已知 Sink 表冷启动 `provisional(true)`；`Distributed` 表确定性分片键 `FINAL` 放行；消除 `HostDatasets.load` 二次解析与补充共享 `ClickHouse Client` 自动装配；补齐数据集安全走查测试矩阵与 2 GiB 限速 Sink 内存实测 |
| **Stage 2** | `10.0.0` GA 前（轨道一毕业，D624） | **聚合协议率先毕业**（DSL 精修 + Java Builder + `QueryMask.REDACT` + `displayAggregationFilterable=false`，并摘除 `RowQueries.aggregate`/`JavaRowQueries.aggregate*` 等 `@ExperimentalWowApi`）；**宽表分发 MVP**（`DatasetDistribution` + `PublishedDatasetDescriptor` + 增量 HTTP Feed + 宿主拉取器与 LKG 缓存）；**统一权限 MVP**（方案 D Layer 1 `AccessRule` IR + 视图内联 `__access_*` 隐藏列消灭 3.7x 半连接 + `JoinAccessMode`）；**发现与视图引擎 P0**（`DatasetEntry` 增量、`FieldDescriptor.exactNumber`/`group`、顶层 `metrics`、`DatasetClient.fromEntry`/`open`、`wow-react` Hooks、`defineDataset` 补全、`bindEntity`、`datasetReferenceActions`、`localViewStore`/`ephemeralViewStore`、全功能 `<QuickAnalysis>`/`<QuickTable>`，并交付 **Storybook 场景 1/4/5/6** 终端验收基线） |
| **Stage 3** | `10.0.0` GA 前（轨道二毕业，D624） | **统一权限全覆盖**（Layer 2 `POST /wow/internal/access/resolve` 部分求值透传完整 `CoSec-Identity` + Layer 3 `@WowSpi DatasetPolicyResolver` + 访问遍历向 `ClickHouseSink` 推送重盖章记录补齐 R7 闭环）；**宽表进阶与数据集/`wow-clickhouse`/视图分析毕业**（`unnest`/`rollups`/`metrics`/SSE `Pull-on-Notify`、`storage.backend` 多 Provider、通用行动作 `statePreview`、`DatasetQueries<R>`、`DatasetDirectory`、`MemoryQueries` + 完整 TCK + 只读 `PostgresDatasetProvider` + 逐面稳定审计，于 `10.0.0` GA 摘除 `@ExperimentalWowApi`）；**`Wow Insights` 与 L2 普及**（`createWowViewApp`、`rolePreset`、`tokenSource="auto"`、跨实体看板连线与钻取、`GET /view-store/capabilities`、`platform/analytics/insights` 独立消费门户、`examples/eshop/web` 示范接入，并补齐 **Storybook 全部 6 个零售场景** 终端验收基线） |
| **Stage 4** | `10.x` 长期演进（除非另行提拔） | L3 `@ahoo-wang/wow-view-embed`（Signed Iframe + `postMessage` v1 托管于 `Wow Insights` 嵌入中心）；极窄 `<ctx>__<agg>__access` 表支持物化宽表/历史事件表；ClickHouse 集群 DDL（M-4）与 `events` 后端（D242）；评估发布 `@ExperimentalWowApi` `wow-view-store-starter`（G6）；Trino 联邦引擎、OpenLineage 与 BI 只读 SQL 入口 |
