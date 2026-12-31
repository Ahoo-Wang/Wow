---
title: 数据目录控制台
description: 部署分析目录的控制台，让数据负责人登录，并用它审查数据源、发布数据集、审批需要审批的变更，以及对数据集的行执行操作。
---

# 数据目录控制台

**分析目录**（控制台界面名为「Wow 数据目录」）将原始 ClickHouse 事件表转化为**受治理、可自助分析的数据集**，同时完整延续领域层的安全边界：

- **自动继承安全血缘：** 发布生成的每个 ClickHouse 数据集视图都会自动继承上游 Wow 数据源的租户、所有者、空间隔离与 `@Sensitive` 脱敏规则；
- **双控治理与审批流：** 对敏感列读取、保护级别下调与跨源关联内置审查和审批机制，未经批准绝不对查询生效；
- **安全的行级领域命令闭环：** 数据负责人可在数据集数据行上直接发起对应聚合的领域命令，由目录以**调用者自身凭证**转发给所属服务并由领域服务亲自鉴权，绝不绕过领域不变量。

> [!NOTE]
> 分析目录目前处于孵化阶段：每次发布均提供服务端容器镜像与 `wow-analytics-catalog-client`，其余模块暂不作为 Maven 制品发布（[平台服务](../migrate/platform#dataset-registry-→-analytics-catalog)）。

## 它们怎样协作 {#how-it-fits-together}

- **单源托管控制台：** 目录服务直接从发行包的 `ui/` 目录托管单页应用，浏览器仅与目录自身的控制面路由（`/analytics-catalog/…`）及数据集查询路由（`/wow/dataset/…`）通信。
- **服务端裁决、控制台映射：** 所有目录变更均作为 Wow 命令由目录服务鉴权并校验。控制台启动时先读取 `/analytics-catalog/settings`，仅启用当前部署允许的操作并说明禁用原因。
- **数据面行读取：** 数据集数据行经由节点标准查询策略返回，自动执行租户、所有者、空间过滤与字段脱敏。读取数据行**不需要**任何目录角色。
- **安全的行级命令转发：** 当数据行中的引用字段携带聚合 ID 时，控制台会展示该聚合的可用命令，目录以**数据负责人自身凭证**将选定命令转发给所属服务（由所属服务鉴权而非目录）：
  - 所属服务的 `@InternalCommand` 既不展示也不转发（公开端口返 `404`，目录返 `wow.command.unhandled`）。
  - 转发依赖基于 Manifest 的对端客户端（`wow.peers.<context>` 设 `contract: manifest` 且 `mode: user`）；未配置该客户端的上下文不提供行级操作。
  - 目录默认按 `wow.peer.mode: service` 经所属服务的**内部端口**拉取 Manifest（通过 `wow.peers.<context>.url` 或 DNS 发现），公开端口保持 `wow.http.manifest.enabled` 关闭；若设为 `wow.peer.mode: user`，所属服务需开启 `wow.http.manifest.enabled: true`。
  - 在 Kubernetes 中，`wow-service` 默认内部 `NetworkPolicy` 放行同命名空间内 Pod；若目录位于其他命名空间，需在各所属服务的 `networkPolicy.internal.from` 中补充目录 Pod（`namespaceSelector` + `podSelector`）。

## 部署 {#deploy-it}

[`deploy/analytics-catalog`](https://github.com/Ahoo-Wang/Wow/tree/main/deploy/analytics-catalog) 提供了与 eShop 对齐的双节点 MongoDB Helm 配置（改用 PostgreSQL 时追加 `values-postgres.yaml`，见 [Kubernetes](./kubernetes)）：

1. **构建镜像：** 依次构建控制台前端、服务端发行包（自动将前端产物打包进 `ui/`）及容器镜像。
2. **准备 MongoDB/PostgreSQL 与 ClickHouse 权限：**
   - 目录不在 ClickHouse 中建表，只需授予其账号在 `wow_datasets` 上的 `CREATE DATABASE`、`CREATE VIEW`、`DROP VIEW`、`SELECT` 权限（发布前会对视图做一次零行查询——已有目录账号在升级前需先补授 `wow_datasets` 的 `SELECT` 权限），以及所读源表的 `SELECT` 权限。
   - **为每个配置库授予 `wow_catalog` 可见权限：** 对 `wow.analytics.catalog.databases` 中的每个数据库（即使该库当前没有 `wow_catalog` 表）均需执行 `GRANT SELECT ON <db>.wow_catalog TO <account>`。目录会区分“无权看见的表”与“不存在的表”：缺少该授权时，该库的同步与写入权限审计会以 `ClickHouseCatalogHiddenException` 拒绝并标记降级（其余配置库照常同步）。对于仅授予 `SELECT` 的 `SQL SECURITY DEFINER` `_state_flat` 视图，若底层 `_state` 无权限，目录默认依赖 Sink 的 DDL 校验（记一次警告）；授予 `GRANT SHOW TABLES ON <db>.<ctx>__<agg>__state TO <account>` 即可在不授予数据读取权的前提下由目录校验底层引擎；集群部署的 `Distributed` `_state` 需同时对 `_state` 与 `_state_local` 授予 `SHOW TABLES`（不授予任何列或行数据权限），以便 `DistributedFinal` 校验本地引擎、`ORDER BY` 与分片键。
   - **守住 `wow_catalog` 信任边界：** 仅将监控库的 `CREATE TABLE`、`ALTER` 权限及 `wow_catalog` 的 `INSERT` 权限授予 `wow.analytics.catalog.trusted-writers` 中的可信 Sink 账号（尽管目录会拒绝 `writer` 不是 `MATERIALIZED currentUser()` 或非 `ReplacingMergeTree` 的 `wow_catalog`，但 `ALTER` 可能把伪造插入后的普通 `writer` 列改为物化列）。
   - **自动授权审计：** 目录在启动时及此后每 5 分钟（即便设置 `wow.analytics.catalog.watch.enabled: false`），只要任一配置库中存在 `wow_catalog` 表，就会审计 ClickHouse 授权并对 `trusted-writers` 之外任何持有该表 `INSERT` 权限的账号（含经角色继承或管理员账号——请通过 `REVOKE INSERT ON <db>.wow_catalog FROM <account>` 收回）打印警告（前缀通配授权单独提示；集群模式下仅审计当前连接的 ClickHouse 节点）。
   - **开启审计可见性：** 为目录账号授予 `GRANT SELECT ON system.grants TO <account>` 与 `GRANT SELECT ON system.role_grants TO <account>`；缺少上述权限时**不会执行任何授权检查**（在发现 `wow_catalog` 后记一次日志）。
   - **允许终止已取消的查询（可选）：** 授予 `GRANT SELECT ON system.processes TO <account>`，并在服务器要求时加授 `GRANT KILL QUERY ON *.* TO <account>`，使被取消的数据集查询由 `KILL QUERY` 停止。缺少授权时，首次 `497`（`ACCESS_DENIED`）只记录一条 `WARN`，之后不再发送 `KILL QUERY`，由 `cancel_http_readonly_queries_on_client_close` 与 `max_execution_time` 兜底（[ClickHouse › 数据集](./clickhouse#datasets)）。
3. **在 CoSec 网关后运行（`cosec` profile）：** 由 CoSec 网关验签并透传 `CoSec-Identity`，目录自身不持密钥。通过网络策略确保**仅网关**可访问目录 HTTP 端口（[保护部署](./security#put-the-gateway-in-front)）。

控制台采用 Hash 路由（`/#/sources`、`/#/datasets`），服务端无需配置 SPA 回退规则。

- **生产内存规格：** `deploy/analytics-catalog/values.yaml` 默认配置为 `requests.memory: 768Mi` / `limits.memory: 1Gi`。在承载 **10 万级及以上事件、数仓数据源或数据集查询/编译负载**的生产集群中，请将 `wow-analytics-catalog-server` 至少提升至 **`limits.memory: 2Gi`**（例如 `requests.memory: 1536Mi`、`limits.memory: 2Gi`），避免目录同步与并发查询时触发 OOM（[Kubernetes › 内存](./kubernetes#memory)）。

## 谁能做什么 {#who-may-do-what}

数据负责人粘贴 CoSec 访问令牌登录控制台（随请求附带 `Authorization: Bearer`）。网关按令牌 `aud`（以及应用路由上的 `cosec-app-id`）校验请求，控制台不发送 CoSec 8 忽略的 `CoSec-App-Id` 头。返回 `401` 时控制台自动退出并提示过期或被拒原因。调用方属于 `(platform)` 租户且无所有者，控制面权限由四个角色划分：

| 角色 | 允许的操作 |
| --- | --- |
| `analytics.catalog.viewer` | 查看数据源与数据集 |
| `analytics.catalog.editor` | 分析师日常工作：起草、修订数据源并审查保护级别；起草、修订、发布、回滚与下线数据集 |
| `analytics.catalog.approver` | 标记数据源已审查；审批保护级别下调；审批数据源供数据集使用；批准或拒绝数据集发布 |
| `analytics.catalog.admin` | 拥有编辑者全部权限，并可将数据源标记为已审查 |

- **仅限平台角色（`(platform)`）：** 四个角色只对 `(platform)` 租户主体生效；其他租户主体即便持有这些角色，所有请求均返 `403 wow.auth.forbidden`（[平台角色](./security#platform-roles)）。
- **控制面读取保护：** 查看数据源、列定义、保护级别与血缘必须持有四角色之一（否则返 `403 wow.auth.forbidden`）；读取数据集**数据行**仍面向已授权的数据面调用方开放，无需目录角色。
- **发布流：** 订阅的服务轮询 `GET /analytics-catalog/publications`，它是目录的一条服务路由，列在 Manifest 与 OpenAPI 文档里。发布带着数据集的存储位置，所以无论 CoSec 是否裁决，都要持有 `(platform)` 中四角色之一（否则返 `403 wow.auth.forbidden`）；订阅方用 `wow.query.dataset.catalog.headers` 附带凭据。由 CoSec 在目录服务内裁决时（`cosec.pipeline.mode: enforce`），订阅方还需要一条允许 `analytics-catalog:publications`（资源 `route/publications`）的 CoSec 策略，开启 `wow.cosec.authorizer.enabled: true` 后 `CoSecServiceRouteAuthorizer` 也按它裁决。在 CoSec 网关之后（`cosec` profile），网关的策略写该路径上的 `http:GET`（[动作名称](./security#action-names)）。
- **职责分离：** `admin` 不能审批保护下调、数据源或数据集发布——特权审批专属 `analytics.catalog.approver`。
- **内部维护命令：** `SyncSource`、`RecompileDataset` 与 `DropDatasetViews` 均为 `@InternalCommand`（[只在内部受理的命令](../guide/aggregates#keep-a-command-internal)），公开端口即便管理员访问也返 `404`。集群中仅持有 `#analytics-catalog-watch` 租约的单节点（`catalogWatch` 健康详情 `watching=true`）负责监听仓库；备节点不监听仓库，重启备节点不会触发任何数据源同步（任何节点启动仍会重编译全部已发布数据集，见[源改变时](../data/datasets#when-a-source-changes)；且 `#analytics-catalog-inserters` 独立持租）。监听节点每 `wow.analytics.catalog.refresh-interval`（30 秒）同步变更表并将已删表标记为缺失；监听节点重启或租约接管时，首次巡检会跳过与库内状态一致的已有来源，随后按每个 `refresh-interval` 5 张表的节奏逐步重评——如需触发全量重评，请重启 `catalogWatch` 显示 `watching=true` 的节点。重编译期间若 ClickHouse 未给出裁决，`RecompileDataset` 会自行调度 5 分钟后重试。
- **CoSec 策略鉴权下（`wow.cosec.authorizer.enabled: true`）：** 所有命令改由 CoSec 策略裁决，但控制台无法预读策略，界面按钮仍按上表角色控制启用状态。请同时授予对应令牌角色以启用按钮（或直接调用 API；策略拒绝返 `wow.auth.forbidden`）。

## 审批 {#approvals}

两项可选审批门禁默认关闭：

| 配置项 | 开启后的效果 |
| --- | --- |
| `wow.analytics.catalog.require-source-approval` | 数据集只能读取经审批者批准的数据源（不仅限于已审查或已采纳） |
| `wow.analytics.catalog.require-publication-approval` | 每次数据集发布都必须经审批者批准后才成为当前版本 |

无论上述开关是否开启，**以下三类高风险变更始终需要审批**：

- **敏感或降级发布：** 将敏感值读入非脱敏列、以跳过访问策略方式关联源（`REFERENCE_ONLY`）或降低保护级别的发布（数据集详情会写明具体原因）。
- **下调 Wow 表保护级别：** 当 `wow_catalog` 行要求比当前更低的保护级别时须审批（收紧保护自动生效）。
- **分析师数据源审查通过：** 声明租户列（或共享维度）并审查所有字符串列保护后，须由审批者（或管理员）标记已审查。

**乐观版本锁防错批：** 每次编辑与审批均携带记录精确版本号（保护下调审批还精确点名待批字段）。若记录并发变动，目录以冲突拒绝并由控制台自动刷新，确保审批者始终基于最新状态决策。处于「待审批」或被拒绝的发布不会影响数据集的当前版本或固定版本；下线数据集会清空待审批的发布请求（下线后仍可重新发起并审批发布）。审批会按通过时刻的来源重新编译所申请的定义与标题并发布——编译结果变动本身不构成拒绝理由；当定义不再可编、视图创建失败或新增了原请求未列明的审批理由时，审批会被拒绝。

## 它读取的设置 {#the-settings-it-reads}

登录生效后，控制台读取一次 `GET /analytics-catalog/settings`：

```json
{
  "connection": "default",
  "requireSourceApproval": false,
  "requirePublicationApproval": false,
  "rolesDecide": true
}
```

- `connection`：数据源 ID 默认仓库连接前缀（`<connection>:<database>:<table>`），来自 `wow.analytics.catalog.connection`。
- `requireSourceApproval` / `requirePublicationApproval`：控制数据源页是否显示「待审批」队列，以及发布弹窗是否提示“每次发布均需审批”。
- `rolesDecide`：`true` 表示由目录角色鉴权，`false` 表示由 CoSec 策略裁决。无论哪种模式，缺少所需角色或记录状态不允许的控件均呈禁用并给出提示。共享视图/仪表盘及修改数据集字段措辞需 `view-store.shared-writer`，写系统视图需 `view-store.system-writer`。

## 使用控制台 {#work-with-the-console}

- **数据源（首页）：** 按「全部」、「待审查」、「待审批」（开启开关时）、「Wow 表」、「分析师的表」、「表已不在」与「按状态统计」筛选仓库表与视图；查看连接/作用域、`wow_catalog` 血缘、待批保护下调（当前 vs. 申请）及被拒目录行；编辑分析师表作用域、聚合引用（`列=上下文.聚合`）与列保护；执行标记已审查、审批供数据集使用与审批降低保护。
- **数据集：** 管理「全部」、「需要修订」（标明旧发布版本是否仍在提供服务）、「待审批」、「已发布」、「草稿」、「已下线」与「按状态统计」。查看当前版本、固定的版本（通道与应用覆盖）以及修订/审批原因；编辑标题与 JSON 定义（精确到行列报错）；浏览已发布版本历史（当前版本排在最前：视图、源、字段与 DDL）；执行发布、批准/拒绝、回滚（切回非当前版本）或下线。
- **数据行：** 以普通数据面读者身份查询任意已发布数据集。引用列自动展示目标聚合的命令表单（服务端计算属性自动隐藏）；超过 `2^53` 的整数 ID 按原始数字文本传递（若行中 ID 已是舍入后的浮点数，则禁用操作并说明原因）。无数据集查询后端的节点（如本地内存模式）会提示暂不提供数据行查询。
- **仪表盘与共享视图：** 并排拼装多数据集视图面板。默认（`wow.console.view-store.enabled: false`）保存在本地浏览器；开启 `wow.console.view-store.enabled: true`（从 `GET /console-config.json` 读取）后，可通过网关路由 `/view-store/**`（可选前缀 `wow.console.view-store.base-path`）或服务端中继（`wow.console.view-store.upstream-url`，超时 `wow.console.view-store.timeout` 默认 15 秒）将视图、偏好与数据集措辞持久化到 `view-store-service`。控制台前方的网关须允许匿名访问 `GET /console-config.json`：除 `404` 外的任何读取失败都会阻止控制台启动。
- **起草：** 按连接/库/表起草分析师数据源，或从 JSON 定义起草新数据集，完成后自动进入详情页继续审查与发布。

所有操作均二次确认、支持单条或批量选中、等待 `Wow-Wait: snapshot` 并展示精确服务错误码（`analytics.catalog.incomplete`、`analytics.catalog.definition-invalid`、`wow.auth.forbidden` 等）。列表每 15 秒及操作后自动刷新。界面内置中英文（自动随浏览器语言切换，亦可在右上角手动选择）。

## 导出与恢复数据集定义 {#export-and-restore-dataset-definitions}

数据源与数据集定义均以标准 `analytics-catalog.source` 与 `analytics-catalog.dataset` 聚合保存。如需通过 REST 备份定义、跨环境迁移或在重建目录后恢复（使用 `(platform)` 令牌：导出需 `analytics.catalog.viewer`，恢复需 `analytics.catalog.editor` / `analytics.catalog.approver`）：

1. **导出分析师数据源与数据集快照：** 调用 `POST /analytics-catalog/source/snapshot/query` 与 `POST /analytics-catalog/dataset/snapshot/query`（记录超过 `1000` 条时改用 `cursor` 分页）。对每个数据集导出 `state.context`、`state.name`、`state.title`、`state.status`、`state.current`、完整的 `state.versions` 列表（未配置任何通道时，所有没有应用覆盖的读者都读取 `state.current`；已配置的通道或应用覆盖读取其在 `state.versions` 中映射的条目，`state.definition` 则是工作草稿）、`state.definition`、`state.problems` 与 `state.distribution`：

```bash
curl -fsS -X POST "$CATALOG_URL/analytics-catalog/source/snapshot/query" \
  -H "Authorization: Bearer $CATALOG_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"kind":"list","filter":{"op":"match-all"},"limit":1000}' \
  > sources-backup.json

curl -fsS -X POST "$CATALOG_URL/analytics-catalog/dataset/snapshot/query" \
  -H "Authorization: Bearer $CATALOG_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"kind":"list","filter":{"op":"match-all"},"limit":1000}' \
  > datasets-backup.json
```

2. **在目标目录中就绪上游数据源：** `CatalogWatcher` 仅自动采纳带可信 `wow_catalog` 行的 Wow Sink 表，**不会**自动重建分析师数据源（对不存在的非 Wow 表，`Source.onSync` 无操作）。等待 Wow 表同步完成后，按以下固定顺序在带 ID 路由（`<id>` 为 `<connection>:<database>:<table>`）上恢复每个导出的分析师数据源：
   - 对新建数据源，先调用 `POST /analytics-catalog/source/<id>/draft-source`（仅登记 `database` 与 `table`），随后**必须**调用 `POST /analytics-catalog/source/<id>/revise-source` 写入导出的 `state.tenantColumn`、`ownerColumn`、`spaceColumn`、`references` 与 `tenantless`（已存在的数据源可直接从 `revise-source` 开始）；跳过 `revise-source` 会导致 `mark-source-reviewed` 以 `analytics.catalog.incomplete` 失败。
   - 调用 `POST /analytics-catalog/source/<id>/review-source-sensitivity` 恢复列敏感度审查。
   - 由 `analytics.catalog.approver` 或 `analytics.catalog.admin` 携带带引号的 `If-Match: "<n>"`（记录最新 `version`）调用 `POST /analytics-catalog/source/<id>/mark-source-reviewed`。
   - 若开启了 `wow.analytics.catalog.require-source-approval`，还需由 `analytics.catalog.approver`（仅限审批者，不含管理员）携带带引号的最新记录版本 `If-Match: "<n>"` 调用 `POST /analytics-catalog/source/<id>/approve-source`。
3. **按状态导入并发布数据集：** `DraftDataset` 必须发往带 ID 的路由 `POST /analytics-catalog/dataset/<context>.<name>/draft-dataset`（若调用不带 `<context>.<name>` 的 `/analytics-catalog/dataset/draft-dataset`，服务端会生成随机 UUID 并被领域拒绝）。按导出时的 `state.status` 分别处理：
   - **`PUBLISHED`：** 收集 `state.distribution.channels` 与 `state.distribution.appOverrides` 引用的所有版本号以及 `state.current`。先发布其他被引用的版本，**最后**发布 `state.current`，这样即使导出的数据集曾回滚，它也会成为目标目录的当前版本。各版本均取自 `state.versions`（首个版本用 `draft-dataset`，后续每个版本用 `revise-dataset` 写入各自导出的定义与标题，再执行 `publish-dataset`），并在每个版本发布时记录旧版本号到新版本号的映射表。若某次发布需要审批，须**先**完成审批，再为下一个版本调用 `revise-dataset`：修订会清除待审批的发布请求。仅在 `state.current` 发布完成（需审批时已获批准）之后，才执行后续步骤：若导出的工作草稿不同于 `state.current` 对应的版本，用 `state.definition` 与 `state.title` 执行一次 `revise-dataset`；再将映射后的版本号写入 `configure-dataset-distribution`。
   - **`DRAFT`：** 仅执行 `draft-dataset`，**不要**发布。
   - **`RETIRED`：** 恢复时跳过（若仅需留档，可只起草不发布）。
   - **`NEEDS_REVISION`：** 先检查 `state.problems` 并修正定义，再决定是否发布。

```bash
# 在带 ID 路由（<context>.<name>）上起草新数据集：
curl -fsS -X POST "$CATALOG_URL/analytics-catalog/dataset/shop.orders/draft-dataset" \
  -H "Authorization: Bearer $CATALOG_TOKEN" \
  -H "Content-Type: application/json" \
  -H "Wow-Wait: snapshot" \
  -d '{"context":"shop","name":"orders","title":"Orders","definition":{...}}'

# 或原地修订已有数据集定义：
curl -fsS -X POST "$CATALOG_URL/analytics-catalog/dataset/shop.orders/revise-dataset" \
  -H "Authorization: Bearer $CATALOG_TOKEN" \
  -H "Content-Type: application/json" \
  -H "Wow-Wait: snapshot" \
  -d '{"title":"Orders","definition":{...}}'

# 编译 ClickHouse 视图并发布下一版本（针对 PUBLISHED 数据集）：
curl -fsS -X POST "$CATALOG_URL/analytics-catalog/dataset/shop.orders/publish-dataset" \
  -H "Authorization: Bearer $CATALOG_TOKEN" \
  -H "Content-Type: application/json" \
  -H "Wow-Wait: snapshot" \
  -d '{}'

# 恢复分发目标、通道与应用覆盖（整对象替换 distribution）：
curl -fsS -X POST "$CATALOG_URL/analytics-catalog/dataset/shop.orders/configure-dataset-distribution" \
  -H "Authorization: Bearer $CATALOG_TOKEN" \
  -H "Content-Type: application/json" \
  -H "Wow-Wait: snapshot" \
  -d '{"distribution":{"targets":{"apps":["retail-web"],"contexts":["shop"],"tags":["retail"],"catalogHosted":true},"channels":{"stable":1},"appOverrides":{}}}'
```

- **审批门禁与 `If-Match`：** 若开启了 `wow.analytics.catalog.require-publication-approval`，或数据集触发了高风险审批规则（[审批](#approvals)），`PublishDataset` 会生成待审批发布请求，需由 `analytics.catalog.approver` 调用 `POST /analytics-catalog/dataset/<context>.<name>/approve-dataset-publication`（请求体 `{}`，并在 `If-Match: "<n>"` 中传入带双引号的**快照记录版本号 `version`**，而非已发布版本号 `state.current`；缺少该头返 `428 analytics.catalog.version-required`，未加引号返 `400`）。
- **分发目标与版本号重映射：** `ConfigureDatasetDistribution` 会整体替换 `distribution` 对象（`targets`、`channels`、`appOverrides`）。只要订阅服务配置了选择器，就必须恢复 `targets`（`apps`、`contexts`、`tags`、`catalogHosted`）——新起草数据集的 `targets` 默认为空，未恢复前会被带选择器的发布流排除。重建目录后发布版本号从 `1` 重新计起，`channels` 与 `appOverrides` 中的导出版本号需映射到目标目录新发布的版本号。

## 本地运行 {#run-it-locally}

不启用 `cosec` profile 而以开发 profile（`dev`）运行时，目录节点接受通过请求头传入的调用者信息（`Wow-User`、`Wow-Tenant`、`Wow-Roles`），可直接在登录页配置并保存在本地浏览器。生产部署会拒绝此类请求头并自动退出控制台。本地构建、联调与端到端测试命令见控制台 [README](https://github.com/Ahoo-Wang/Wow/tree/main/platform/analytics/catalog/console)。
