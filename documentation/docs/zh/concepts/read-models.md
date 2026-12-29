---
title: 读模型
description: 为什么聚合快照就是零代码默认读模型、统一查询引擎如何覆盖快照/事件/数据集三类模型，以及自适应舱壁如何守护写入性能。
---

# 读模型

在传统 CQRS 体系中，哪怕只是做一个普通列表页，开发者也要写投影处理器、建查询表、写 Repository，再把多租户和数据权限过滤逻辑重写一遍。团队大半迭代时间都消耗在搬运聚合状态的样板代码上。

Wow 开箱即省去 80% 的投影开发：**每个聚合的最新状态天然就是可查询的读模型**，与事件历史、跨服务 ClickHouse 数据集共同接入同一套查询引擎——自动注入权限范围、自动脱敏，并由自适应舱壁隔离保护写路径。

## 快照就是默认读模型 {#the-snapshot-is-the-default-read-model}

**快照（Snapshot）** 保存单个聚合最新的已提交状态及系统元数据（版本、租户、所有者、空间、删除标记、访问属性、时间与操作人）。同一份数据同时胜任三项工作：

| 角色 | 带来的价值 |
| --- | --- |
| **加速写入** | 缓存未命中时，内核只需加载最新快照加少量后续日志即可还原状态 |
| **零代码查询** | 查询引擎直接基于 Manifest 中的状态结构支持过滤、排序、分页、计数与聚合 |
| **开箱即用视图** | 视图引擎的列表与统计图表直接基于快照运行，无需额外后端代码 |

内置的 `wow.snapshot` 订阅以版本为守卫写入快照，并在同一批次内合并同一聚合的多次变更——因此快照写压只随活跃聚合数增长，不随总提交次数线性膨胀。

只有在单聚合快照确实无法满足需求时（例如需要实时跨聚合宽表或特殊存储引擎），才编写自定义 `@Projection`。只写不查且状态极大的聚合也可以选择关闭快照。

## 快照是缓存 {#snapshots-are-a-cache}

快照是派生数据，绝非事实来源。快照缺失或过期时，写侧直接跳过它并从日志重放状态。面向读侧，Wow 支持零停机在线重建快照：

- **状态结构或演化逻辑变更**：提高聚合的状态修订号，新版本部署后会在后台自动从日志重建快照，重建期间查询照常服务并返回 `Wow-Freshness: rebuilding`。
- **定向修复**：通过系统命令针对指定聚合 ID 触发快照重建。
- **切换新快照库**：从日志开头填充新存储，填充期间快照查询如实返回 `Wow-Freshness: rebuilding`（见[重建与重放](../operate/replay)）。

每次快照、事件与数据集查询应答（含描述符、`304`、SSE 流与 `single` `404`）都会携带 `Wow-Freshness` 响应头（`current`、`rebuilding`、`behind` 或 `unknown`），明确反映超过 1 分钟的滞后、停放条目、旧状态形状快照（启动时及每小时后台巡检，提高状态修订号完成重建后恢复）、重建状态以及副本读取（见[HTTP 参考](../reference/http#responses)）。

## 三个查询模型 {#three-query-models}

同一套查询引擎——复用完全一致的过滤语言、能力描述、权限准入、字段脱敏与超时预算——统一服务三种互补的数据模型：

```mermaid
flowchart TB
    LOG[(事件日志)] --> SNAP[1. 快照模型 snapshot<br/>每个聚合的最新状态]
    LOG --> EV[2. 事件模型 events<br/>每次提交与事件审计轨迹]
    LOG -->|ClickHouse Sink| DS[3. 数据集模型 dataset<br/>跨聚合 / 跨服务受治理宽表]
    SNAP & EV & DS --> QE[统一查询引擎<br/>过滤 DSL · 作用域与访问策略 · 脱敏 · 自适应舱壁]
    QE --> CONSUMERS[HTTP · TypeScript 客户端 · 视图引擎 · AI 工具]
```

| 模型 | 单条记录代表 | 适用场景 |
| --- | --- | --- |
| **`snapshot`** | 单个聚合的最新状态 | 业务列表、条件搜索、分页、计数与实时状态聚合 |
| **`events`** | 单个聚合的一次提交及事件 | 审计日志、操作时间线与按事件维度的分析 |
| **`dataset`** | ClickHouse 受治理宽表中的一行 | 跨聚合、跨服务的经营分析与 BI 看板 |

构建查询前，客户端可先对查询路由发 `GET` 获取**能力描述（Capability Descriptor）**，获知准确字段、类型、支持的操作符与存储限额——前端工作台和 AI 工具因此不会拼出非法查询。此外，客户端还可以直接读取单个聚合的最新状态、任意历史版本或时间点的状态，以及逐次提交的状态变化轨迹。

## 写后即可查 {#reading-your-own-writes}

公开路由上的命令默认等待 `snapshot`（见[等待结果](./waits)），紧随其后的查询立刻可见最新结果——有两个例外：

- **读副本的查询**——在 PostgreSQL 上通过 `query-data-source`（[PostgreSQL](../operate/postgresql#size-the-pools)）或在 MongoDB 上通过读偏好（`query-read-preference`，[MongoDB](../operate/mongodb#queries-and-read-preferences)）：副本可能落后于主库，任何命令等待都覆盖不到它（`queryable` 也不行）。在 PostgreSQL 上，一旦复制中断，滞后没有上限；在 MongoDB 上，所有非 `primary` 的 `query-read-preference` 都会设置 `maxStalenessSeconds: 90`，主节点可见时驱动会跳过估计落后超过 90 秒的从节点。
- **`count` 计数查询**，结果可能来自快照计数缓存（`wow.query.count-cache.enabled`，默认开启）：只要快照订阅的进度未前进，缓存条目就会被复用——对于由其他节点负责的分区，该进度取自每秒保存一次的检查点——因此在等完命令后立即执行 `count`，最多可能滞后 `wow.query.count-cache.ttl`（默认 30 秒），通常在 1 秒以内。分页查询的 `total` 默认随当页数据重新计数（`wow.query.count-cache.paged-totals: false`）。

若查询由 Elasticsearch 或另一存储上的快照副本回答，改等 `queryable`（见[默认等待快照](./waits#the-default-is-the-snapshot)）；在 Elasticsearch 上，要在 `queryable` 或 `snapshot` 返回后立刻对列表或计数可见，还需配置 `refresh: wait-for`，因为默认的 `refresh: none` 会延迟到下一次索引刷新（[Elasticsearch](../operate/elasticsearch#reading-your-own-write)）。

若命令只等到 `committed`（如服务间内部调用），或需要越过副本延迟读取最新状态，单聚合状态读取可传入返回的 `minVersion`：它会读取主库并自动从日志追平落后快照，仍未达到时返回 `409 wow.query.min-version-not-reached`。只有单聚合状态读取能要求最小版本；列表查询和计数查询都不能。

## 谁能看到什么 {#who-sees-what}

读侧与写侧严格遵守同一套身份、作用域与访问策略，在领域模型与 Manifest 中只定义一次（见[身份、租户与访问](./identity)）：

- **租户、所有者与空间**：由查询准入自动注入，调用方无需手写租户条件，也无法越权覆盖。
- **访问策略**：声明了自定义访问策略的聚合，在快照、事件查询与受治理数据集中统一生效。
- **逻辑删除与敏感字段**：已删除聚合默认不出现在状态读取与快照查询中；`@Sensitive` 敏感字段自动脱敏，并拦截不安全的过滤与比较（[脱敏与可见性](../reference/masking-and-visibility)）。

**零信息泄露**：调用方无权查看的记录对其而言“不存在”——按 ID 读取一律返回 `404` 而非 `403`。

## 读不能拖慢写 {#reads-must-not-slow-down-writes}

重型列表与分析查询常与核心写入共享数据库连接池。Wow 在每个存储上内置**自适应查询舱壁（Adaptive Bulkhead）**，自动守护写路径延迟：

- **随写路径健康度动态调限**：默认并发上限由共享连接池推算，并每秒自检一次——一旦日志追加变慢或出现连接等待，查询上限立即减半；写入恢复健康后再平缓回升。
- **吸收短时突发、过载快速拒绝**：超出上限的查询短暂排队（约 200 毫秒），持续过载时直接返回 `429 wow.query.busy` 与 `Retry-After`。
- **可续读流式查询与严格预算**：流式列表在分块间隙释放舱壁名额并携带游标位置，断线可断点续读；超时查询返回 `504 wow.query.timeout`，计数默认有界以避免拖垮数据库。

ClickHouse 数据集则运行在独立的固定并发舱壁（`wow.query.dataset.max-concurrent`，默认 8，同样配备短排队与 `429 wow.query.busy` 快速失败）保护之下，重型看板不会拖慢数仓写入。

## 延伸阅读 {#go-deeper}

- 在 Kotlin 与 HTTP 中查询快照与事件：[查询快照](../guide/queries)、[查询事件流](../guide/event-queries)
- 查阅完整查询语法与操作符：[查询语言](../reference/query-language)
- 了解快照与数据集如何驱动视图与 AI：[从模型到视图、分析与 AI](./views-datasets-ai)
