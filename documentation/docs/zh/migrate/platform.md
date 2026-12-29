---
title: 平台服务
description: 9.x 的三个配套平台服务（补偿服务、视图存储与数据集注册中心）在 V10 中的演进形态与迁移做法。
outline: deep
---

# 平台服务

9.x 附带三个配套平台服务：补偿服务、视图存储和数据集注册中心。V10 保留了视图存储，用基于各服务失败台账的 ops 服务取代补偿服务，并用分析目录取代数据集注册中心。

| 9.x 服务 | V10 对应形态 | 数据迁移方式 |
| --- | --- | --- |
| 补偿服务 | ops 服务与控制台（汇总各服务失败台账） | 随各服务历史由 `migrate-data` 一并导入 |
| 视图存储 | V10 视图存储 | 事件历史由 `migrate-data` 导入；配置中含有 9.x 关键字的已保存视图会被 V10 视图引擎拒绝，须重新创建 |
| 数据集注册中心 | 分析目录*（孵化中）* | 在 V10 数仓表之上重新定义，不迁移旧定义 |

平台服务也是服务群依赖图中的节点，应与依赖它们的业务服务在同一窗口完成切换（[找出服务群](./cutover#find-the-estate)）。逐项能力对照见[V10 中的 9.x 能力](./capabilities)。

## 补偿服务 → ops 服务 {#compensation-service-→-ops-service}

9.x 将失败的事件处理统一交给外部补偿服务记录、重试和跳过。V10 改由服务自治：处理函数用尽进程内重试后，仅将出错聚合停放在本服务的失败台账中（紧邻检查点），并在更长周期内持续重试，绝不会悄悄跳过事件。ops 服务汇集各服务的失败台账，供运维人员在统一控制台查看、重试或跳过停放条目（[ops 服务与控制台](../operate/ops-console)）。

迁移步骤：

1. **部署 ops 服务**，并将所有 V10 服务接入它。
2. **在 `migrate-data` 配置中传入 9.x 补偿数据库**。迁移每个服务的数据时，工具会将所有未解决执行（`FAILED` 或 `PREPARED`）导入为对应 V10 订阅中的停放聚合，保留失败版本号与重试状态（[迁移数据](./data)）。
3. **随 9.x 应用一起停掉 9.x 补偿服务**：离线路径在 `import` 前停止，在线路径在 `import --final` 前停止。

切换完成后，重试由各 V10 服务自主执行。将原有 9.x 失败告警 Webhook 迁至各服务自身的 Webhook（`wow.ops.webhook.*`），在聚合停放或耗尽重试次数时触发通知（[Webhook](../operate/ops-console#webhooks)）。

## 视图存储 → V10 视图存储 {#view-store-→-v10-view-store}

用于持久化视图引擎视图与仪表盘的视图存储已基于 V10 重写。它本身就是一个标准 Wow 服务，因此可用 `migrate-data` 将 9.x 视图历史导入 V10 日志，且 V10 视图存储可直接读取导入的历史事件：

- **视图 `kind` 自动升级：** 9.x 未在视图上记录 `kind`，而修订号 2 的 `ViewCreated` 和 `ViewSaved` 要求携带该字段。内置 `@Upgrade` 函数会从 9.x 视图配置中提取 `kind`；若某条历史配置缺失 `kind`，读取会报错并点名该视图（详见[演进事件](../guide/event-evolution)）。
- **只读历史受众变更事件：** 9.x 将视图转移给其他受众（所有者转移）的操作保留为只读历史事件 `ViewAudienceChanged`，既有视图仍按原受众与所有者加载，但 V10 命令不再产生该事件。

**配置中含有 9.x 关键字（排序方向、过滤操作符、分组或指标类型、汇总等）的 9.x 已保存视图无法在 V10 视图引擎中打开，必须重新创建。** 修订号 1 事件的升级只补充 `kind`，保留了 9.x 写入的配置关键字（`TERMS`、`COUNT`、`SUM`、`EQ`、`DESC`），而 V10 视图引擎只识别 V10 的小写关键字（`terms`、`count`、`sum`、`eq`、`desc`）并会拒绝 9.x 配置（例如分析视图报 `analysis.group.unsupported` 与 `analysis.metric.type-unknown`，记录视图拒绝排序）。9.x 页面保存在浏览器本地存储（`localStorageSnapshot`）中的视图同样带有这些 9.x 关键字，且没有导入路径。

切换后按以下顺序重建已保存视图：

1. 将 V10 视图引擎及 `@ahoo-wang/wow-view-store` 客户端指向 V10 视图存储的新路由。
2. 通过 `POST /view-store/view/snapshot/query` 列出导入的 9.x 视图，查看每个视图的定义、受众、所有者与原配置（已知 ID 时可用 `GET /view-store/views/{id}` 查看单个视图）：每位用户只列出自己在该应用下的个人视图；列出共享视图需带 `Wow-Scope: owner="(shared)"`；跨所有者只读盘点（每次限一个租户与一个应用）需要 `wow.cosec.tenant-level.roles` 中的角色。
3. 按依赖顺序重新创建视图（新建视图会分配新 ID）：先重建记录视图与分析视图（个人视图由本人重建，共享视图由 `view-store.shared-writer` 持有者重建），再更新或重建仪表盘以引用新 ID，随后更新默认视图与排序偏好，最后删除旧的 9.x 视图。

## 数据集注册中心 → 分析目录 {#dataset-registry-→-analytics-catalog}

9.x 的数据集注册中心负责向分析服务描述数据集；V10 将分析控制面升级为分析目录：

- 自动感知数仓表作为数据源（ClickHouse Sink 维护的表会将其元数据写入 `wow_catalog`）。
- 在数据源之上将数据集定义为宽表，并将每个发布版本生成为 ClickHouse 视图。
- 分析目录节点与开启订阅的服务（依赖 `wow-analytics-catalog-client` 并设 `wow.query.dataset.catalog.enabled: true`）均在 `/wow/dataset/<context>/<name>/query` 下提供查询，行级自动套用调用方作用域，列级自动继承源表字段脱敏规则。

分析目录目前处于孵化阶段：每次发布均提供服务端镜像与服务订阅用的客户端（`wow-analytics-catalog-client`），其余模块暂不发布 Maven 制品（配套的 **Wow Insights** 控制台基于已发布数据集与视图存储提供自助探索与仪表盘，同样以容器镜像发布）。由于 V10 ClickHouse 数仓表结构已不同于 9.x，旧数据集定义不迁移，需要在新数仓表上重新定义。如果不使用分析目录，服务也可在 `META-INF/wow/dataset/` 中直接声明基于自身表的数据集（[ClickHouse](../operate/clickhouse#datasets)）。
