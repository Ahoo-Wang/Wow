---
title: 选择存储
description: 每种存储保存什么：默认用 MongoDB，PostgreSQL 同样可选，Elasticsearch 在类型自己的快照存储旁或作为它做检索，ClickHouse 做分析；以及怎样安排一个聚合类型的数据。
---

# 选择存储

在 Wow 中，**一个主数据库即可承载整个服务**——事件日志、快照、定时器、检查点、租约、失败台账和唯一键预留全部落在一套存储里，**无需双写与发件箱（Outbox）**。绝大多数服务仅靠单个 MongoDB 或 PostgreSQL 集群就能上线并扩展。当业务需要全文检索或跨服务分析时，Elasticsearch 与 ClickHouse 会作为日志派生视图平滑接入，不侵入命令写入路径。

## 快速选型树 {#quick-decision-tree}

```mermaid
flowchart LR
    Start["开始：选择主存储"] --> Primary{"团队技术栈与扩展诉求？"}
    Primary -- "默认推荐 / 灵活文档 / 原生水平分片" --> Mongo["MongoDB（一体化主存储）"]
    Primary -- "SQL 优先 / 已有 PostgreSQL 运维体系" --> PG["PostgreSQL（一体化主存储）"]
    Mongo --> AddOns{"是否需要专用读取引擎？"}
    PG --> AddOns
    AddOns -- "否（常规读写、过滤、状态与事件查询）" --> Done["完成：单一主存储即可"]
    AddOns -- "全文检索（@QueryText）或多维聚合" --> ES["+ Elasticsearch（日志派生快照副本或事件 Sink）"]
    AddOns -- "跨服务 BI 与受治理分析数据集" --> CH["+ ClickHouse（日志驱动数仓 Sink）"]
```

| 业务需求 | 推荐组合 | 核心原因 |
| --- | --- | --- |
| 常规服务（默认） | 仅 **MongoDB** | 统一保存日志、快照与运维元数据，兼顾查询能力，数据增长时支持原生水平分片 |
| SQL 优先团队 | 仅 **PostgreSQL** | 与 MongoDB 拥有同等保证；表结构透明可查，快照与日志尾部可单次往返加载 |
| 全文检索或复杂多维聚合 | 主存储 + **Elasticsearch** 副本 | 支撑 `@QueryText` 全文检索与多维聚合，同时让 Elasticsearch 远离命令写入路径 |
| 跨服务分析与 BI 报表 | 主存储 + **ClickHouse** Sink | 将已发布聚合的提交直接从日志同步至数仓，提供租户隔离与脱敏治理的分析数据集 |

## 角色 {#roles}

| 存储 | 承载的数据 | 适用场景 |
| --- | --- | --- |
| MongoDB | 全部数据：日志、快照、定时器、检查点、租约、失败台账与预留；提供快照查询与 `events` 查询 | 默认推荐。生产部署副本集，单副本集不足时启用分片（[MongoDB](./mongodb#recommended-topology)） |
| PostgreSQL | 与 MongoDB 完全相同，提供同等保证 | 团队已有 PostgreSQL 运维体系时的同等首选（[什么时候选 PostgreSQL](#when-postgresql)） |
| Elasticsearch | 某个聚合类型的快照（作为查询副本，或作为唯一快照存储），以及通过 Sink 写入的事件 | 检索状态与事件：对标注 `@QueryText` 的字段做全文检索及多维聚合（[Elasticsearch](./elasticsearch#full-text-search)） |
| ClickHouse | 非运维主存储：把已发布聚合的提交直接从日志写入数仓的 Sink，支撑分析数据集 | 跨服务分析与 BI（[ClickHouse](./clickhouse)） |

## 安排聚合类型的数据 {#per-aggregate-type}

1. **默认方案：只用单一主存储。** 默认情况下，聚合类型只写入 MongoDB（或 PostgreSQL）。日志与快照都在同一数据库中，命令执行、强一致状态读取、快照查询与 `events` 查询全部在此完成。
2. **状态需要检索：主库快照 + Elasticsearch 查询副本。** 当聚合状态需要全文检索时，主快照留在 MongoDB（或 PostgreSQL），另在 Elasticsearch 中维护一份供快照查询读取的派生副本：

   <!-- sample: fragment -->

   ```yaml
   wow:
     stores:
       main: { type: mongo }
       search: { type: elasticsearch }
     log:
       store: main
     aggregates:
       "[shop.product]":
         query:
           snapshot:
             store: search
   ```

   快照查询（含列表查询）读取 Elasticsearch 副本；命令加载与强一致状态读取（`GET …/state`，含 `minVersion`）仍直连 MongoDB，因此强一致读从不受 Elasticsearch 影响。提交命令后立即刷新检索列表的页面，只需等待 `queryable` 阶段即可（[Elasticsearch](./elasticsearch#reading-your-own-write)）。

3. **仅检索事件历史。** 若只需检索某个聚合类型的事件历史，快照保持原样，仅将 `events` 查询指向 Elasticsearch：`query.events.store: search`。宿主会自动启动事件检索 Sink，无需额外配置第二个快照存储。

## 不是双写 {#not-a-dual-write}

Elasticsearch 上的快照副本**并非**在命令路径中与主快照存储并列双写：

- 命令**只提交到事件日志**。
- 每个快照存储都由独立的日志订阅异步驱动写入：默认快照存储（`wow.snapshot.store`，未设时回退到日志存储）对应 `wow.snapshot`，其余每个存储对应 `wow.snapshot:<store>`，各自维护独立检查点。
- 快照存储只保留收到的最高版本号，重复或乱序到达的提交最终都会收敛到日志记录的最新状态。
- Elasticsearch 可能短暂落后于主快照存储，但绝不会永久分叉，需要时随时可从日志完整重建（[重建与重放](./replay)）。

## Elasticsearch 从不是日志 {#elasticsearch-is-never-the-log}

出于三项底层约束，宿主会拒绝把 Elasticsearch 用作事件日志存储：

- **近实时可见性。** 写入在索引刷新（refresh）后才可被检索：默认在刷新间隔内可见（`refresh: none`），设为 `refresh: wait-for` 时在写入返回时可见。而日志尾读必须立即可见新提交——按 ID 读取在写入返回时可见，检索则必须等待刷新。
- **不支持多键事务约束。** 文档按乐观并发整体替换；事件日志必须在聚合版本号和请求 ID 上维护唯一键约束，而检索引擎不提供此类保证。
- **映射持续膨胀。** 状态与事件的每个字段都会写入映射；当字段映射需要变更时，索引必须重建而非原地迁移。

不过，Elasticsearch **可以**在 MongoDB 或 PostgreSQL 日志之外充当某个聚合类型的**唯一**快照存储，命令和状态读取按 ID 读它（[Elasticsearch](./elasticsearch#only-snapshot-store)）。此时状态只存一份，但该类型的默认等待、列表查询及可用性将直接绑定 Elasticsearch。若希望 Elasticsearch 抖动或宕机完全不影响命令写入，请保留数据库快照存储并外加 Elasticsearch 副本。

### 唯一的存储，还是一份副本 {#only-store-or-copy}

在 Elasticsearch 上检索状态时有两种部署方式，核心差异在于 Elasticsearch 不可用时是否波及命令路径：

| 维度 | Elasticsearch 作为唯一快照存储 | 数据库快照存储 + Elasticsearch 副本 |
| --- | --- | --- |
| 状态存储份数 | 一份（仅在索引中） | 两份（数据库与索引各存一份） |
| 命令状态加载来源 | Elasticsearch（按 ID）+ 日志尾部 | 数据库 |
| 默认等待（`snapshot`）完成时机 | 索引写入该提交后 | 数据库写入该提交后 |
| 命令后立即读列表 | 设 `refresh: wait-for` 可立即读到，但该存储上所有命令都承担刷新延迟；`refresh: none` 可能读不到 | 调用方等待 `queryable` 且副本设 `refresh: wait-for` 时可立即读到；其余调用方保持数据库低延迟 |
| Elasticsearch 宕机影响 | **在命令路径上：** 节点变为未就绪，命令仍提交日志但默认等待超时，状态读取失败 | **在命令路径外：** 检索数据暂时陈旧，命令、默认等待与状态读取不受影响 |
| 索引拒绝某个状态文档 | 聚合被停放：不再产出新快照，相关等待失败 | 仅检索结果中缺失该聚合 |

`refresh: wait-for` 的开销源于其机制本身：每次写入索引必须等到刷新完成才返回，因此止于该存储的等待最多会增加一个刷新间隔的延迟。写入索引的订阅在每个刷新间隔内最多并发 4 个在途批次写入。

## 代价 {#costs}

引入第二个存储会带来实实在在的运维成本：

- **写入翻倍。** 每个快照存储都会为所辖聚合类型的每次提交执行写入：两个存储意味着双倍快照写入量。
- **短暂版本差。** 检索结果可能落后于随后发起的强一致状态读取。对实时性要求严格时，请直接读取聚合状态。
- **多一套集群要运维。** Elasticsearch 是在主数据库之外需要独立规划容量、安全加固、监控告警与升级的分布式系统。

各存储在基准测试中的具体表现见[容量规划](./performance)，测试方法见[性能](../guide/performance)。

## 什么时候选 PostgreSQL {#when-postgresql}

PostgreSQL 承载的数据与保证和 MongoDB 完全一致，选型主要取决于团队运维习惯：

- **已有成熟体系。** 组织本身已围绕 PostgreSQL 建好了备份、监控、告警与 DBA 流程。
- **偏好 SQL 可观测性。** 表结构清晰且有完整文档，每个聚合类型对应一张表（[PostgreSQL](./postgresql#the-tables)）。
- **缓存未命中时单次往返加载。** 当快照与日志位于同一 PostgreSQL 数据库时，未命中缓存的命令一次往返即可同时取回快照和后续日志尾部；MongoDB 则分两次读取。

同时需留意两点差异：PostgreSQL 将单个聚合类型的日志存放在单个数据库中，不像分片 MongoDB 那样自动跨分片打散（[多个数据库](./postgresql#several-databases)）；且 PostgreSQL 不负责全文检索，有检索需求时可按上文规则 2 加配 Elasticsearch 副本。部署时请为每个服务节点合理规划连接池（[规划连接池](./postgresql#size-the-pools)）。
