---
title: 选择存储
description: 每种存储保存什么：默认用 MongoDB，PostgreSQL 同样可选，Elasticsearch 在类型自己的快照存储旁或作为它做检索，ClickHouse 做分析；以及怎样安排一个聚合类型的数据。
---

# 选择存储

服务把它的日志、快照、定时器、检查点、租约、失败台账和预留保存在存储里。一种类型的一个存储就够了，大多数服务不需要更多。本页说明每种类型用来做什么，怎样在旁边为某个聚合类型加一个检索索引，以及为什么日志从不挪走。

## 角色 {#roles}

| 存储 | 保存 | 用于 |
| --- | --- | --- |
| MongoDB | 全部：日志、快照、定时器、检查点、租约、失败台账和预留；提供快照查询和 `events` 查询 | 默认选择。一个副本集，不够时分片（[MongoDB](./mongodb#recommended-topology)） |
| PostgreSQL | 全部，与 MongoDB 相同 | 你运行的是 PostgreSQL 时，同样可选（[见下文](#when-postgresql)） |
| Elasticsearch | 某个聚合类型的快照，作供查询的副本或它唯一的快照存储，以及通过 Sink 写入的事件 | 检索状态和事件：对标了 `@QueryText` 的字段做全文检索、多维度聚合（[Elasticsearch](./elasticsearch#full-text-search)） |
| ClickHouse | 不是存储：发布流的 Sink，以及数据集的数据仓库 | 跨服务的分析（[ClickHouse](./clickhouse)） |

## 安排聚合类型的数据 {#per-aggregate-type}

1. **默认情况下，聚合类型只写入 MongoDB。** 它的日志和快照都在那里，命令和状态读取读取它们，快照查询和 `events` 查询也在那里运行。
2. **状态需要被检索的类型**，快照仍保存在 MongoDB 上，另在 Elasticsearch 上加一份副本，由它的快照查询读取：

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

   它的快照查询（包括列表）读取 Elasticsearch，后者为这些查询保存一份它的快照副本。它的命令从 MongoDB 加载状态，状态读取（`GET …/state`，包括 `minVersion`）也读取 MongoDB，所以强一致读从不等待 Elasticsearch。提交命令后重新加载这种列表的页面，等待 `queryable`（[Elasticsearch](./elasticsearch#reading-your-own-write)）。

3. **只检索事件历史的类型**，快照留在原处，让它的 `events` 查询指向 Elasticsearch 存储：`query.events.store: search`。宿主会自行启动事件检索 Sink，不需要第二个快照存储。

## 不是双写 {#not-a-dual-write}

Elasticsearch 上的副本不是在命令路径中与聚合自己的快照存储并列写入的。命令提交到日志，每个快照存储由它自己的一个订阅从日志写入：默认快照存储（`wow.snapshot.store`，否则为日志的存储）是 `wow.snapshot`，其余每个是 `wow.snapshot:<store>`，各有自己的检查点。快照存储只保留它收到的最高版本，所以收到重复或迟到提交的存储，最终停在日志所说的位置。Elasticsearch 可能落后于聚合自己的存储，但不会永久偏离它，需要时随时可以从日志重建（[重建与重放](./replay)）。

## Elasticsearch 从不是日志 {#elasticsearch-is-never-the-log}

- **近实时。** 写入在刷新之后才可检索：默认在索引的刷新间隔内（`refresh: none`），设为 `refresh: wait-for` 时在写入返回时。日志的尾读必须立即看到提交。按 ID 读取在写入返回时就看得到，检索要等刷新之后。
- **没有事务。** 文档整体替换，由乐观并发保护；日志需要版本和请求上的唯一键，检索索引不维护这些。
- **映射会增长。** 状态和事件的每个字段都会建立映射，所以映射随模型增长；映射必须改变的索引要重建，而不是迁移。

因此宿主拒绝把 Elasticsearch 存储作为日志存储。它可以作聚合类型自己的快照存储，命令和状态读取按 ID 读它（[Elasticsearch](./elasticsearch#only-snapshot-store)）。这时类型的状态只存一份，放在 MongoDB 日志旁，它的默认等待、列表和宕机都随 Elasticsearch。若要让 Elasticsearch 留在命令的路径之外，就保留数据库的快照存储再加一份副本：它宕机时只是检索变旧。

### 唯一的存储，还是一份副本 {#only-store-or-copy}

需要在 Elasticsearch 上检索状态的类型有两种安排，区别在于 Elasticsearch 的可用性对它的命令意味着什么：

| | Elasticsearch 作类型唯一的快照存储 | 数据库的快照存储，外加 Elasticsearch 上的副本 |
| --- | --- | --- |
| 状态存几份 | 一份，在索引里 | 两份：数据库和索引各一份 |
| 命令从哪里加载 | Elasticsearch（按 ID），以及日志的尾部 | 数据库 |
| 默认等待（`snapshot`）何时结束 | 索引包含该提交时 | 数据库包含该提交时 |
| 命令之后立即读列表 | 设 `refresh: wait-for` 时包含它，此时这个存储上各类型的每条命令都要等刷新；`refresh: none` 时可能读不到 | 调用方等待 `queryable` 且副本设 `refresh: wait-for` 时包含它；其他调用方保持数据库的延迟 |
| Elasticsearch 宕机 | 在命令的路径上：节点未就绪，到达节点的命令照样提交但默认等待超时，状态读取失败 | 在命令的路径之外：检索在恢复前是旧的，命令、等待和状态读取照常 |
| 索引拒绝某个状态 | 聚合被停放：没有更新的快照，它的等待失败 | 只是检索里没有它 |

`refresh: wait-for` 的代价来自它的机制：每次写入索引都要等一次刷新才返回，所以止于它的每个等待都可能晚至多一个刷新间隔结束；写这个索引的订阅每个刷新间隔至多有四个进行中的写入，每个一批。

## 代价 {#costs}

- **更多写入。** 每个快照存储都要为它的类型的每次提交写一次：两个存储，快照写入就是两倍。
- **版本不一致。** 检索可能显示比稍后的状态读取更旧的版本。答案必须是最新的时，读取状态。
- **又一个集群。** Elasticsearch 是在 MongoDB 之外要运行、规划容量、保护和监控的第二个系统。

各存储在基准测试中的数字见[容量规划](./performance)，它们怎样测得见[性能](../guide/performance)。

## 什么时候选 PostgreSQL {#when-postgresql}

PostgreSQL 保存 MongoDB 保存的一切，保证也相同，所以选择取决于你运行的是什么：

- 你的组织运行 PostgreSQL，有它的备份、监控和人员。
- 你希望数据在 SQL 里：表有文档说明，每个聚合类型一张（[PostgreSQL](./postgresql#the-tables)）。
- 状态未被缓存的命令，在快照位于日志所在数据库时，一次往返读出快照和其后的日志；MongoDB 则分开读取。

PostgreSQL 把一个聚合类型的日志放在一个数据库里，分片的 MongoDB 集群则把它分散到各分片（[多个数据库](./postgresql#several-databases)）。它不做文本检索：需要检索的类型加一份 Elasticsearch 副本，如上面的规则 2。为每个节点规划它的连接（[规划连接池](./postgresql#size-the-pools)）。
