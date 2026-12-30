---
title: PostgreSQL
description: "在 PostgreSQL 上运行服务：DataSource、Wow 创建的表、它需要的服务端设置、故障切换与同步复制、用于追加和查询的连接池、把聚合放在多个数据库上，以及 schema 管理。"
outline: deep
---

# PostgreSQL

在 PostgreSQL 上，**一个数据库即可承载服务的全部状态**——事件日志、快照、定时器、检查点、租约、失败台账与唯一键预留——无需额外协调器或事务外箱表。日志追加以单条自动提交语句完成，并在高并发下按分区自动合并批量写入（GCP C3 独立虚拟机实测单节点达 **50.3k/s**、轮询 3 节点达 **81.1k/s**；见[容量规划](./performance)）。本页说明接入配置、表结构校验、服务端调优、故障切换与连接池容量规划。

## 连接服务 {#connect-a-service}

服务端需要 PostgreSQL 15 或更高版本（Wow 针对 PostgreSQL 15 和 17 测试）：查询侧依赖 SQL/JSON 路径函数（`jsonb_path_query_first`）、带时区的 `date_trunc`、窗口函数以及 `percentile_disc`，启动时会探测一次服务端版本，低于 15 时记录一条告警（不拒绝启动；见[最低支持环境](./upgrades#minimum-supported-environment)）。

把 `wow-postgres` 和 HikariCP 放到类路径上，并设置 `spring.datasource.url` 以及 `spring.datasource.username`、`spring.datasource.password`：宿主用它们建一个带连接池的 `DataSource`，并选择 PostgreSQL。HikariCP 自己的设置放在 `spring.datasource.hikari.*` 下，例如 `maximum-pool-size`。连接池在第一次取连接时才打开。没有设置 URL 时，宿主不连接任何数据库。

自己定义了 `DataSource` Bean 的应用保留它；引入了 Spring Boot JDBC 模块（`spring-boot-starter-jdbc`）的应用，使用 Spring Boot 用同样的属性建的那个。eShop 的服务只在它们的 `postgres` profile 中设置这些属性：

<!-- sample: examples/eshop/ordering/ordering-server/src/main/resources/application.yaml#postgres -->

```yaml
spring:
  config:
    activate:
      on-profile: postgres
  datasource:
    url: jdbc:postgresql://localhost:5432/eshop_ordering
    username: postgres
    password: postgres
```

`wow.backend: postgres` 直接指明后端，而不是交给应用拥有的 Bean 来决定。每个服务有自己的数据库；两个服务从不共用一个。

## 表 {#the-tables}

存储在第一次使用时创建它们的表。表名由上下文和聚合类型推出，所以人或查询服务可以直接读取一个聚合的数据：

| 表 | 保存 |
| --- | --- |
| `wow_log__<context>__<aggregate>` | 一个聚合类型的日志：每条已提交的流一行（或每条请求的作废记录一行，见下文），它的事实放在列里（版本、命令、请求、作用域、因果、操作人，访问属性为 `jsonb`，未盖章时为 `null`），以及它的事件；完整表定义与行格式见[日志的存储格式](../reference/protocols#stored-log-postgresql) |
| `wow_log_partition__<context>` | 上下文日志的每个分区一行计数器 |
| `wow_log_aggregate` | 每个上下文的日志有哪些聚合表 |
| `wow_snapshot__<context>__<aggregate>` | 每个聚合一行：它最新的快照，状态和访问属性为 `jsonb`，直接在原处查询 |
| `wow_snapshot_table` | 每张快照表保存的状态修订号、访问模式、认领纪元与标记计数、是否已追上日志、由谁从日志开头填充它，以及它上一次被填充时的代数 |
| `wow_timer__<context>__<aggregate>` | 一种聚合类型的定时命令，每个定时器一行，位于其属主的分区 |
| `wow_timer_aggregate` | 每个上下文有哪些定时器表；到期读取在一条语句中合并它们 |
| `wow_checkpoint`、`wow_lease`、`wow_lease_member` | 每个订阅进行到哪里（所读主题的每一代分开记），以及哪个节点拥有哪个分区 |
| `wow_database_life` | 一行，给 PostgreSQL 上一次从崩溃恢复以来的这段时间一个名字。这张表是 `UNLOGGED` 的，崩溃会清空它；只有上下文的快照[被覆盖](#covered-snapshots)时才有它 |
| `wow_failure_ledger` | 停放的聚合。`parked` 为 false 的行什么也没停放：只留着操作者跳过的版本，或一次重试还在等的回执 |
| `wow_reservation__<context>__<aggregate>` | 一种类型的聚合预留的唯一键：每个（租户、命名空间、`key_digest`）一行，其中的 `reservation` 是一段 JSON 文本：`conf` 是提交了这个键而持有它的聚合，`holds` 是待定持有它的各次尝试；[键的原文不保存](../guide/unique-keys#what-is-stored-of-a-key) |
| `wow_format` | 每个结构的格式版本 |

日志表的键是位置（`partition`、`sequence`）、版本（`tenant_id`、`aggregate_id`、`version`）和请求（`tenant_id`、`request_id`）：数据库本身就会拒绝同一版本或同一请求的第二次提交。

**检查点与租约。** `wow_checkpoint` 以（`service`、`lease_group`、`incarnation`、`subscription`、`partition`）为检查点的键，`wow_lease` 以（`service`、`lease_group`、`partition`）为租约的键，`wow_lease_member` 以（`service`、`membership`、`node`）为节点记录的键，其 `groups` 是它所服务的租约组的名字。每一项各占一列，只按相等比较。`lease_group` 是组在它所属服务内的名字：上下文的日志为 `<context>`，放着它某个日志组的每个存储里都是如此，它的订阅所读的主题为 `topic:<topic>`，各订阅已经读到该主题的几个分区记在 `topic-partitions:<topic>`（即它在分区 0 上的检查点的 `position`），上下文命令摄入的检查点为 `intake:<context>`（[Kafka](./kafka)），哪个订阅在写该上下文的哪张快照表记在 `snapshot-stores:<context>`（在默认日志存储里；`subscription` 是 `<aggregate>/<store>`，`partition` 为 `0` 表示 `wow.snapshot`、`1` 表示 `wow.snapshot:<store>`，`position` 是计数，奇数表示正在写这张表），节点自己的维护租约所用的名字则在上下文的名字后加 `#<用途>`（`<context>#access-walk/<aggregate>`、`<context>#snapshot-rebuild/<store>/<aggregate>`）。每个日志组的检查点存在它自己的存储里，所以存储的名字不在键里：同一个数据库上的存储改了名，它的日志组仍从原来的位置读下去，只有以存储命名的订阅（例如它的快照订阅 `wow.snapshot:<store>`）在新名字下重新开始。改由哪个日志存储作默认仍不受支持（[多个数据库](#several-databases)）。视图与日志把默认存储以外的日志组显示为 `<context>#<store>`，这个名字从不存储。工具自己的组（`migrate-data` 的）`service` 为 `''`。节点对其服务的成员关系 `membership` 为 `''`。两种比服务更窄的成员关系在原样的 `service` 下有自己的行，各由 `membership` 命名。`<context>#model` 是上下文模型的节点，其 `groups` 是节点所服务的每个模型的 `<aggregate>@<stateRevision>/<accessSchemaHash>`，以及它所写入的每张快照表的 `snapshot:<aggregate>/<store>/<0|1>`。`#listing-keys` 是节点加密停放条目列表游标所用的密钥（[安全](./security#authorize-commands)），其 `node` 为 `<node>/<密钥 id>`，唯一的组就是密钥：节点给出游标时写入，最多每 30 分钟写一次，写入一小时后过期。能读这些行的人就能解开游标，所以不要让无权读停放条目的人读到它们。`membership` 只按相等比较，从不拆开。

**作废记录。** 当一条命令的待定预留过期、键被另一个聚合接手，或服务自己发出的无聚合 ID 创建命令在准入被拒绝时，Wow 会作废该命令的请求：写入一行只占住该请求键的记录，使这个请求仍在途中的追加永远无法提交。作废记录的分区为 `-1`，位置紧接该表上一条作废记录之后，流所具有的每一列都是 `NULL`：作废记录就是这一行本身，所以无论用什么方式复制表中的行，作废记录都会完整带过去。Wow 的尾随读、读取与查询都看不到它，它也永远不会被删除。直接在日志表上写的 SQL 会看到作废记录：用 `version IS NOT NULL` 把它们过滤掉。下面的语句统计它们：

```sql
SELECT count(*) FROM wow_log__<context>__<aggregate> WHERE version IS NULL;
```

**在 `wow_snapshot_table` 的记录之下被删除的快照表**不会被重新建出：第一条错过它的语句或下一次启动会把它记为已删除，此后它不再对外服务，直到提高它的代数（`snapshot.generation`，查询副本用 `query.snapshot.generation`），那会重新建出它，并从日志开头填充它（[在记录之下被删除的快照表](./replay#fill-it-again-raise-its-generation)）。`ddl: none` 下，它不在时查询被拒绝，但不向记录写入任何内容，所以放回去的空表会按原样用来回答：[按这个顺序重新填充](./replay#fill-it-again-under-ddl-none)。

**格式。** 每个结构在创建之前先在 `wow_format` 中声明它的格式版本。以另一个版本记录的结构，或者存在却没有记录的结构，都会被拒绝：一个 Wow 构建从不读写它不认识的布局。某张表所在 schema 的 `wow_format` 被 `search_path` 上更靠前的另一张 `wow_format` 遮蔽时会被拒绝：请把 `currentSchema` 或 `search_path` 指向存放本服务表的 schema（不要删除 `wow_format`）。

## 管理 schema {#manage-the-schema}

`wow.ddl` 决定存储怎样对待它们的表：

| `wow.ddl` | 作用 |
| --- | --- |
| `auto`（默认） | 创建缺失的东西，再像 `validate` 一样检查已有的 |
| `validate` | 什么都不创建；缺少表、表是另一种格式、表缺少 Wow 的 schema 中的某个键或格式内追加的列、缺少索引，或某列、某个 `CHECK` 或某个索引与 Wow 的 schema 不同时拒绝启动，并点名 |
| `none` | 什么都不创建；检查 `wow_format` 记录的格式版本（启动时，以及第一次用到某个类型或从登记表发现它时）、校验每个上下文的分区计数器完整覆盖 `0..partitions-1` 并探测可读日志表中缺失分区或更高分区的遗留条目、检查日志表在本进程第一次追加或作废前的版本键与请求唯一键，以及快照[被覆盖](#covered-snapshots)时的 `wow_database_life` 表 |

数据库账户不能建表的部署，先用一个能建表的账户运行一次，或者自己应用 schema，然后以 `validate` 运行。`wow.stores.<name>.ddl` 为单个存储设置它。

**键会被检查。** 表的唯一键负责拒绝重复写入：日志表的版本键拒绝同一版本的第二次提交，请求键拒绝同一请求的第二次提交。`CREATE TABLE IF NOT EXISTS` 不改动已存在的表，所以在 `auto` 和 `validate` 下，存储检查它用到的每张表在每个键的列上都有唯一索引（名字、列序不限，不带谓词），缺少时拒绝启动，并指出表和键。在 `none` 下，日志表在本进程第一次追加或作废之前，存储按同一规则检查它的版本键 `(tenant_id, aggregate_id, version)` 与请求键 `(tenant_id, request_id)`，缺少时拒绝并指出表和每个缺失的键，且不缓存拒绝结果，补回键后无需重启即可写入；其余每个 PostgreSQL 存储的写入都使用 `ON CONFLICT (<columns>)`，缺少键时 PostgreSQL 自己会以 `42P10` 拒绝。手工应用的 schema 要保留 Wow 语句中的每个 `PRIMARY KEY` 和 `UNIQUE`。其他索引按名字检查：`auto` 创建缺少的，`validate` 拒绝。

**schema 的其余部分也会被检查。** 在 `auto` 和 `validate` 下，存储还会把每张表（包括 `wow_format` 本身）与 Wow 的语句所建的表比较：每一列比较类型、排序规则、`NOT NULL` 和默认值表达式（字面量 `NULL` 默认值等同于无默认值），每个 `CHECK` 比较定义（名字不限），每个索引比较整个定义 `pg_get_indexdef`，包括谓词。有任何不同就拒绝启动，指出表和列或索引、找到的是什么、Wow 的 schema 建的是什么（`wow_log__shop__order.tenant_id is text COLLATE "default" NOT NULL, where Wow's schema makes text COLLATE "C" NOT NULL`）。键按码点比较，所以排序规则不同的键列会让游标分页的顺序和键的比较与 Wow 的读取方式不一致；写入也依赖声明的列默认值，例如失败台账的 `revision` 以及快照登记表的 `removed` 和 `generation`。表中多于 Wow 语句声明的额外列和额外 `CHECK` 约束会放行，以免同一格式内的滚动升级或运维添加的辅助列阻断启动。比较时会在一个随后回滚的事务里，以同名的临时表再执行一遍 Wow 的语句，所以存储的账户需要数据库上的 `TEMPORARY` 权限，PostgreSQL 默认授予每个角色；没有这个权限时启动被拒绝，并指出要授予的权限。它还需要一个可写的会话：在只读会话上（例如备库的），PostgreSQL 会拒绝建临时表，而 Wow 的存储都不在这样的会话上打开。

**什么时候检查这些表。** 存储在 `auto` 或 `validate` 下启动时，会检查本上下文是否存在未记入 `wow_timer_aggregate` 的定时表（存在时拒绝启动并列出每张未登记的表，避免其中的定时器被静默忽略），并像第一次使用那样确认 `wow_timer_aggregate` 为它的上下文列出的每张定时表，以及它的节点所服务的类型中 `wow_log_aggregate` 列出的每张日志表：缺少键、索引或列会拒绝启动，并点名，无论查询引擎是否开启。登记表还没有列出的表，即还没有追加过或还没有安排过定时器的类型的表，在它第一次追加或第一个定时器时确认：在 `auto` 下创建，在 `validate` 下在那时被拒绝。运行中的定时器存储在 `due` 或 `parked` 读取重新加载登记表时，也会保留手里已有的定时表。`wow_format` 在该 schema 中列出的预留表也在启动时检查，已删除的不再理会；存储无法分辨它们属于哪个服务，所以共用一个 schema 的服务会互相检查对方的预留表。

**登记表是数据。** 尾读只在 `wow_log_aggregate` 里找一个上下文的日志表，定时循环只在 `wow_timer_aggregate` 里找它的定时表。无论 `wow.ddl` 取什么值，存储在启动时都会读取登记表，并在发现一张已有的表在那里没有记录时于第一次使用时写入这条记录，所以账户需要这两张表的 `SELECT` 和 `INSERT` 权限。手工应用的 schema（比如只复制了 schema 的数据库副本）有登记表本身，却没有其中的记录。`validate` 与 `none` 写不进记录时拒绝这张表，并说出是哪张登记表：给账户授予那里的 `INSERT` 权限，存储下一次使用时自己写入这条记录。不要手工插入。尾读停在计数器已经越过的序号上（没有一张已登记的表持有这个条目）达 30 秒时发出警告，说出分区与序号；等待满一分钟后，节点的 `subscriptions` 健康检查也会将该订阅报告为 `DEGRADED`，并在 `waiting` 下列出该分区（[健康](./observability#health)）。

**访问遍历与盖章需要 `UPDATE` 权限。** 日志存储在 `wow_log_aggregate` 里认领并推进每个聚合类型的访问遍历，所以节点的账户需要对 `wow_log_aggregate`（或它的 `access_walk` 列）拥有 `UPDATE` 权限。每次为事件流盖章（访问遍历的和订阅 `wow.access` 的）都会更新其类型的日志表（`wow_log__<context>__<aggregate>`），所以账户对日志表（或它们的 `access`、`access_version` 和 `access_as_of_epoch` 列）同样需要 `UPDATE` 权限；而追加本身除了日志表上的 `INSERT` 和 `SELECT` 之外，还需要上下文分区计数器表（`wow_log_partition__<context>`）上的 `SELECT` 和 `UPDATE` 权限。无论 `wow.ddl` 取什么值，节点每次启动时（以待命方式启动也一样）都会通过 `has_column_privilege` 检查 `wow_log_aggregate` 以及它所遍历类型中每张已存在的日志表——什么都不写、不加表锁也不创建表，尚未建出的日志表留给第一次使用时处理。缺少其中任何一项都会拒绝启动，并写明表名、`UPDATE` 权限和本上下文的类型：没有它们，遍历永远无法完成，较早的事件流会保留写入时的访问属性（[重建与重放](./replay#access-attributes)）。工具的日志（例如 `migrate-data` 的）不做这项检查。运行中的节点被收回这项权限时，认领、推进与盖章都会因 `42501` 失败，写明表名、所需权限和类型，节点下次启动时会拒绝启动。

**`validate` 下的最小权限。** 在 `wow.ddl: validate` 下运行事件日志的账户需要：

- schema 上的 `USAGE`、数据库上的 `TEMPORARY`（供 `validate` 建临时表校验 schema），以及 `wow_format` 上的 `SELECT`；
- 两张登记表（`wow_log_aggregate` 和 `wow_timer_aggregate`）上的 `SELECT` 和 `INSERT`，以及 `wow_log_aggregate`（或其 `access_walk` 列）上的 `UPDATE`（供访问遍历）；
- `wow_log_partition__<context>` 上的 `SELECT` 和 `UPDATE`（启动时校验分区计数器完整覆盖 `0..partitions-1` 并探测本上下文日志表中缺失分区或更高分区的遗留条目——当 `0..partitions-1` 计数器齐全时，缺少 `SELECT` 权限的日志表会记录警告并跳过，保留追加时的按类型权限拒绝，而计数器缺失或为空时会拒绝不可读的表并指出需授予 `SELECT`；尾读读取计数器，且每次追加都会递增分区序号计数器）；
- 每张日志表（`wow_log__<context>__<aggregate>`）上的 `INSERT` 和 `SELECT`，以及 `UPDATE`（或列级 `UPDATE (access, access_version, access_as_of_epoch)`）供访问属性盖章。

服务用到的其他存储（`wow_snapshot__…`、`wow_snapshot_table`、`wow_timer__…`、`wow_checkpoint`、`wow_lease`、`wow_lease_member`、`wow_failure_ledger`、`wow_reservation__…`）需要各自表上的 `SELECT`、`INSERT`、`UPDATE` 和 `DELETE` 权限。`wow_database_life` 需要 `SELECT` 和 `INSERT`。

`wow.stores` 中有多个存储时，节点每次启动都会问类型的日志不在其上的每个 PostgreSQL 存储，有没有这个类型的提交（[多个数据库](#several-databases)），只保存快照的存储也会被问到。所以这样的存储在搜索路径上能找到 `wow_log_aggregate` 时（例如与日志同库的快照存储），它的账户需要这张表上的 `SELECT` 权限，以及登记表所列、服务所服务的每个类型的日志表上的 `SELECT` 权限。无论 `wow.ddl` 取什么值，缺少权限时都会拒绝启动，并写明缺的是哪一项。

聚合声明的查询索引（`@QueryIndex`）来自一次 `auto` 下的启动：它用 `CREATE INDEX CONCURRENTLY` 建立每个索引，索引名带着规划定义的指纹：最长 42 个字符的可读前缀（声明的名字完整保留，只有它本身更长时才截断，前面是剩下的位置能容下的表名部分），然后是 `__wq_` 和 16 位十六进制数字。定义改变了就是另一个名字下的另一个索引：它建在被替换的索引旁边，被替换的索引继续服务、原样保留：启动不删除任何索引，因为早先版本的节点可能还在用它。计划名字下的有效索引就是计划的定义，所以建完的索引不会再建一次，哪怕建它的节点在结束前就停了；没建完就中断的索引会被删除并重建。同一张表的索引一次只由一个会话构建，构建持有一把自己的锁，表上的其他步骤都不等待它，所以构建无论多久，都不会拖住其他节点的启动或第一次写入；构建不设锁等待或语句超时，前面的事务持续多久就等多久。构建不在启动路径上：节点立即启动，由节点的一个工作者建出计划缺少的索引；另一个节点或会话正在建的索引还在建时，它带退避地反复询问，直到每个计划的索引都存在，然后结束。在那之前节点没有就绪：它的就绪检查中的 `queryIndexes` 部分为 `DOWN`，指出哪些索引缺失、无效或正在构建，以及构建它的会话和进度；进度读自 `pg_stat_progress_create_index`，而这个视图只向 `pg_read_all_stats` 的成员显示其他角色的会话，所以一个服务的所有节点要用同一个角色运行。存储构建失败时，失败只记一次日志、保留在那条详情里，并稍后再试。新 Pod 要为一张大表建索引的滚动发布会等待它：在索引都存在之前新 Pod 不会就绪，而旧 Pod 继续服务；部署的进度期限或 `helm --wait` 可能在构建结束之前就到期。被取代的索引会一直保留，直到运维删除它（[运维控制台](./ops-console#query-indexes)）。`validate` 检查每个计划的名字下都有有效的索引，所以手工以别的名字建立的索引、或早先定义的索引会被拒绝。后缀 `__wq_` 加 16 位十六进制数字归 Wow 所有：在 Wow 的表上自己建索引时请用别的名字。改变索引规划方式的版本会以新的名字把声明的索引再建一次。

## 服务端设置 {#server-settings}

**TCP keepalive。** 节点不关连接就死掉时，它的连接对应的后端进程仍然开着，其中未结束的事务还持有它的锁。设置服务端的 keepalive，让服务器在一分钟左右察觉并结束它们：

```sql
ALTER SYSTEM SET tcp_keepalives_idle = 30;
ALTER SYSTEM SET tcp_keepalives_interval = 10;
ALTER SYSTEM SET tcp_keepalives_count = 3;
SELECT pg_reload_conf();
```

默认值跟随操作系统，通常要静默两小时才发第一次探测。在客户端侧，只要 URL 以 `jdbc:postgresql:` 开头且调用方未在 URL 或 `spring.datasource.hikari.data-source-properties` 中显式配置 `tcpKeepAlive`，宿主内置的 `DataSource` 会自动将 pgjdbc 的 `tcpKeepAlive` 默认设为 `true`。

**WAL 与检查点。** 事件溯源服务持续追加日志并原地更新快照，会产生稳定的 WAL 写入量。PostgreSQL 默认的 `max_wal_size = 1GB` 与 `checkpoint_timeout = 5min` 在持续高写入下会频繁触发检查点，带来大量整页写（full-page writes）I/O 尖峰与追加 p99 延迟抖动。对于生产写入负载，建议提高 WAL 配额并启用整页写压缩：

```sql
ALTER SYSTEM SET max_wal_size = '8GB';
ALTER SYSTEM SET checkpoint_timeout = '15min';
ALTER SYSTEM SET wal_compression = 'lz4';
SELECT pg_reload_conf();
```

`max_wal_size` 应至少容纳一个完整 `checkpoint_timeout` 窗口内的峰值 WAL（高吞吐服务通常为 8 GB 到 16 GB），配合 `checkpoint_completion_target = 0.9`（PostgreSQL 14 起为默认值）让脏页在整个间隔内平滑刷盘。`wal_compression = lz4` 需要启用了 LZ4 支持的 PostgreSQL 构建（若未编译 LZ4 支持，可改用 `pglz`）。

**Wow 在事务内设置的上限。** 存储开启的每个事务，开头都有一批 `SET LOCAL`，与事务的第一条语句在同一次往返中发送（第一条语句若是批量写入，则先单独发送），由连接的超时（`wow.postgres.operation-timeout`，默认 30 秒）推导，没有单独的配置项：

| 设置 | 取值 | 作用 |
| --- | --- | --- |
| `statement_timeout`、`lock_timeout` | 超时减 1 秒，至少 1 秒：默认 29 秒 | 服务器在客户端放弃之前取消语句（`57014`），连接得以保留 |
| `idle_in_transaction_session_timeout` | 超时的两倍：默认 60 秒 | 服务器结束节点留下未结束的事务，包括崩溃节点的事务 |

查询的事务改为使用自己的预算，并以只读方式开启。`SET LOCAL` 随事务结束，所以应用的连接池上什么也不会留下。

**追加的上限。** `wow.postgres.append-timeout`（默认 5 秒，单个存储的 `append-timeout`（`wow.stores.<name>.append-timeout`）可覆盖）限制一次追加，从调用开始计时：它的语句以及语句等待的锁。等待连接的时间也计入上限，但只有连接池能结束这种等待：`spring.datasource.hikari.connection-timeout`（默认 30 秒）不应超过 `append-timeout`。这个上限低于默认的等待超时，所以数据库停滞时正在追加的命令会在等待结束之前得到回答。追加是一条自动提交的语句，与它在同一条消息中设置仅在其事务内有效的 `statement_timeout` 和 `lock_timeout`（`set_config(…, true)`），取值为上限剩余的时间减 1 秒，按整秒向下取，至少 1 秒，所以它们随语句结束，服务器也不会为它们记录警告。服务器在上限处取消的语句（`57014`、`55P03`）什么也没有提交：命令得到 `wow.storage.unavailable` 的回答，用同一个请求 ID 重发。上限过后才拿到连接的追加不会发送，回答相同。只有服务器不再回应的追加，以及等待 WAL 刷盘或同步备库超过上限的提交（`statement_timeout` 无法结束这种等待），才得到 `wow.command.unknown` 的回答。追加会等待长时间锁的部署（比如迁移期间），在那段时间里调高这个上限，而不是让命令失败。

**建表步骤。** 存储在创建任何东西之前先读系统目录，所以 schema 已是最新时不取表锁。必须执行的语句等锁最多 5 秒，最多尝试 5 次（含第一次），退避从半秒开始；之后启动失败，并指出表和持有锁的会话。同时启动的节点一次只有一个执行同一张表的步骤。

**快照保存与 `fillfactor`。** 一次快照保存会重写其聚合所在的行。只有当没有被索引的列发生变化、且该行所在的页还有空间容纳新版本时，PostgreSQL 才会让这次更新不触及索引（HOT 更新）。

- **在 `state` 字段上声明的索引**（`@QueryIndex`）索引的是 `state`，而每次保存都会改变它，所以该聚合的每次保存都是完整更新，与 `fillfactor` 无关。
- **没有这样的索引时，** 若一张表的状态能在一页中放下好几个，可以让每页为新版本留出空间：

  ```sql
  ALTER TABLE wow_snapshot__<context>__<aggregate> SET (fillfactor = 80);
  ```

  这样每页保留其 8 kB 的五分之一，所以 80 适合大约 1.6 kB 以内的状态。

在 20,000 个约 1.2 kB 的快照上保存 100,000 次的实测：

| `fillfactor` | HOT 保存 | 堆 |
| --- | --- | --- |
| 100（默认） | 75% | 加载时 24 MB，保存后 46 MB |
| 80 | 100% | 加载时大 37%，保存后不变 |

该设置只作用于其后写入的页；`VACUUM FULL` 会在排他锁下重写已有的页。Wow 自己不设置 `fillfactor`。

**访问遍历与 `VACUUM`。** 访问遍历会更新其所盖章的聚合日志表（`wow_log__<context>__<aggregate>`）中的每一行。由于 PostgreSQL 的 MVCC 会为每条被更新的行写出新元组，旧元组在被清理前一直留在堆中，在大日志表上完成一次遍历会留下大量死元组以及表和索引膨胀；autovacuum 最终会回收它们，但在大表上可能明显滞后。遍历完成后建议执行 `VACUUM ANALYZE wow_log__<context>__<aggregate>;`，以及时回收可复用空间并刷新查询规划器统计信息（`VACUUM FULL` 会加排他表锁，仅在维护窗口使用）。

## 故障切换 {#failover}

在单个 PostgreSQL 服务器上，一行只有在它的事务提交之后才可见，日志的追加在 WAL 落盘后提交（`synchronous_commit` 取默认值 `on`）。订阅读取的是已提交的行，所以服务器崩溃不会丢掉任何订阅已据以行动的东西。

切换到备库时，只有同步复制才能保住这一点。PostgreSQL 默认异步复制，被提升的异步备库缺少它尚未收到的提交。旧主库已经确认过这些提交，订阅也可能已经据以行动。Wow 从它的连接上看不到复制配置：这由部署方决定。

**异步故障切换可能留下什么。** 新主库保有数据库一个较早的、一致的时点：它的日志、检查点和计数器停在同一处。订阅对丢失的提交做过的事，留在它去往的地方：

- saga 的派生命令，已在另一个上下文中提交；
- Kafka 上的消息，已被其他上下文读到；
- 投影对另一个系统的写入，例如视图或索引；
- 保存在另一个存储中的快照；
- `wow.cocache.publish` 所列类型的共享缓存中的状态，运行中的节点不会再次检查它。

之后日志会把丢失的位置和版本分给新的提交，所以同一个聚合版本可能在服务之外出现两次，带着不同的事件。

**找出它们。** 数据库里的检查点随日志一起回退，所以看不出缺口。拿日志的头部位置与保存在它之外的东西比较：

- 检查点保存在另一个存储中的订阅，会站在其分区头部位置之后（`GET /wow/ops/subscriptions` 给出每个分区的位置与头部位置，见[运维服务与控制台](./ops-console#without-the-ops-service)）；
- 服务的 Kafka 主题，以及订阅写入的读模型和系统，保有日志已经没有的提交。

**在提升异步备库之前先停止所有节点**，然后从第 3 步（恢复备份之后的那一步）起按[恢复数据库](./backup#restore-a-database)执行，并告知读取该服务事件流的上下文负责人。自动执行提升的故障切换工具必须使用同步备库。

**如果在节点运行期间就提升了异步备库**，运行中的节点可能在内存中保留更高的位置，从而静默越过占用已丢失序号的新提交，甚至在停止时把那个更高的检查点写到新主库上（此后重启会在日志头部低于该检查点时拒绝启动，而一旦日志头部追平它，便会越过这些序号）。请立即停止全部节点，按[恢复数据库](./backup#restore-a-database)第 3 步起执行（若节点已将越过新日志头部的检查点落盘，同时按[当检查点领先于日志时](./backup#when-checkpoints-are-ahead-of-the-log)处理），并重建每一个读模型——包括本数据库内的快照和读模型（[重建与重放](./replay)）。在节点停止之前被 Saga、Reactor 和已发布事件流越过的条目，将保持被越过的状态。

**消除这个缺口。** 让故障切换的目标是同步备库。在主库的 `postgresql.conf` 中：

```ini
synchronous_standby_names = 'ANY 1 (standby_a, standby_b)'
synchronous_commit = on
```

- **`synchronous_standby_names`** 按备库的 `application_name` 列出提交要等待的备库：
  - `FIRST n (…)` 等待列在最前、已连接的 `n` 个；
  - `ANY n (…)` 等待其中任意 `n` 个。

  它只能在配置文件或服务器命令行中设置。
- **`synchronous_commit = on`**（默认值）让提交等到这些备库把它刷到持久存储。`remote_apply` 还要等它们重放完、在备库上对查询可见，延迟更大。
  - `remote_write` 只等数据到达备库的操作系统，这个操作系统崩溃就会丢失。
  - `local` 和 `off` 不等任何备库。
- **对 Wow 的账号生效。** `synchronous_commit` 也可以按角色、数据库或连接设置，那里的值会替换服务器的值，作用于 Wow 的提交。Wow 自己只在[被覆盖的快照](#covered-snapshots)保存上降低它。
  - 在那里设成 `local`，会失去备库的保证。Wow 不拒绝它。
  - 在那里设成 `off`，即使没有故障切换也会丢失已提交的事件：PostgreSQL 在提交写到自己的磁盘之前就作答。在开发环境之外，存放的不只是快照的存储会拒绝它，`migrate-data` 也拒绝。Wow 对每条新连接在第一次写入之前问一次，结束设成 `off` 的连接，并在失败信息中说出是谁设置的：服务器、数据库、角色或连接。在开发环境中，存储只警告一次。
  - `ALTER ROLE` 或 `ALTER DATABASE` 的改动只作用于新连接，所以 Wow 会遇到它。重新加载的配置文件，或共用连接池的其他代码执行的 `SET`，还会作用于已打开的连接，而 Wow 不会再问它们。HikariCP 在 `maxLifetime`（默认 30 分钟）之内替换每条连接（租约存储单独持有的连接除外，它在健康期间一直保持打开）。
  - 只存放快照的存储不会被问。在那里也保持 `on`：崩溃之后，快照可能一直是旧的，直到它的聚合处理下一个命令。
- **尾随读读到什么。** 提交在等待备库期间，PostgreSQL 让它对其他会话不可见，所以尾随读读不到同步备库还没有的东西。等待中的提交只在两种情况下变成仅在主库上可见：它的等待被取消，或主库在等待期间重启。不要取消正在等待复制的后端。
- **提升同步备库。** 用 `ANY` 时，提升进度最靠前的那个。

**它让提交付出什么。** 每次提交至少等待一次到同步备库的往返，用 `remote_apply` 时更久，期间一直持有它的锁。让备库靠近主库。备库缺席多久，提交就等待多久，所以只指定一个备库时，它一停，所有提交都会停住。指定的备库要比提交等待的多一个（两个中的 `ANY 1`，或两个中的 `FIRST 1`）。节点的调用最多等待 `wow.postgres.operation-timeout`，然后失败（[确定连接池的大小](#size-the-pools)）。

**在托管服务上。**

- Amazon RDS 的 Multi-AZ 数据库实例同步复制到它的备用实例；Multi-AZ 数据库集群在至少一个读取实例确认后提交。RDS 的只读副本是异步的。
- Amazon Aurora 把写入实例和副本共享的集群卷同步写到跨可用区的六个存储节点。全球数据库向其他区域的复制是异步的。

切换到异步副本，就是上面说的情况。

## 被覆盖的快照 {#covered-snapshots}

默认情况下，上下文的日志、它的快照订阅的检查点和它的快照在同一个存储上，这时快照保存以 `synchronous_commit = off` 提交：既不等本地落盘，也不等备库。这样丢掉的快照会从日志重新写出，因为没有它，覆盖它的检查点就不会保存。上下文只要有一个类型的日志、快照或查询副本在另一个存储上，它的所有类型就都没有被覆盖的快照：每次快照保存都像其他提交一样等待。

**备库接管时。** 覆盖这些快照的检查点在它们之后提交，并等待备库；WAL 按顺序到达备库，所以有了这个检查点的备库也有这些快照。备库缺少的快照位于它最后一个检查点之后，订阅会从日志重新写出它。

**PostgreSQL 崩溃时。** 它会丢掉 WAL 还没有落盘的快照，这些快照都在最后一个检查点之后。之后启动的节点从那个检查点继续读，重新写出它们。一直在运行的节点也一样，不用重启，也不用新的命令：它的分区上的订阅停下，再从存下的检查点重新开始，日志里有一行 `The store recovered from a crash since partitions […]`。这期间它照常接受命令。和节点重启之后一样，每个订阅会把它存下的检查点之后的条目再处理一遍。快照重新写出之前，快照查询按之前的版本回答。缓存的计数可能落后得更久：在这期间取得的计数会一直用到它的 `wow.query.count-cache.ttl` 到期，默认 30 秒。

**节点怎么看出崩溃。** `wow_database_life` 只有一行。PostgreSQL 每次从崩溃恢复都会清空 `UNLOGGED` 表：服务器或它所在的机器被杀掉之后如此，只有一个后端被杀掉之后也如此，而后者不改变服务器的启动时间。备库上从来没有这一行，所以故障切换之后它也不在了；正常重启会保留它。只有这一行还是分区启动时读到的那一行，节点才保存覆盖快照的检查点。

所以在每一种 `wow.ddl` 下都会检查这张表，包括 `none`。快照被覆盖的节点，在这张表缺失、不是 `UNLOGGED`，或它的账户不能在上面 `SELECT` 和 `INSERT` 时拒绝启动，并写明补救的语句或设置。请让这张表保持 `UNLOGGED`：记日志的表，那一行会活过崩溃，丢掉的快照就没有人发现。

## 确定连接池的大小 {#size-the-pools}

每个节点为它的追加、订阅、定时器和租约持有几个连接，为它的查询持有更多。连接池耗尽时追加就会等待，所以给查询一个单独的连接池：

- 定义第二个 `DataSource` Bean，并把它指定为存储的 `query-data-source`：快照查询和 `events` 查询就从它取连接，绝不会占用追加正在等待的连接。它可以指向只读副本。副本相对主库的滞后没有上限，任何命令等待都覆盖不到它（[写后即可查](../concepts/read-models#reading-your-own-writes)）。它必须看得见存储的表：存储自己的 `DataSource` 看得见、而它看不见的表（另一个数据库、不含这张表的 `currentSchema`、尚未追上的副本），查询会被拒绝，回答 `wow.query.dataset-unavailable`（409），并点名 `query-data-source`。两者都看不见的表是还没有建出，回答为空。
- 没有单独的连接池时，查询与追加共用连接池，节点把查询限制在它的四分之一，至少 2 个。追加变慢或等待连接时降低这个上限，恢复后再提高，最多到连接池的一半（[配置项](../reference/configuration#wow-query-adaptive)）。

在调大单个节点的连接池之前，先按数据库核算总连接数：

```text
nodes * pool + rolling + admin <= max_connections
```

- `nodes * pool` 是服务所有节点的稳态连接占用（`spring.datasource.hikari.maximum-pool-size` 乘以副本数）。HikariCP 默认的 `10` 适合开发与轻量服务；对于高吞吐生产部署，单节点 **`maximum-pool-size: 32`** 是经基准测试验证的推荐起点——既为日志追加留出充足余量，也让 PostgreSQL 按连接池自适应的快照追赶并发（`min(8, max(pool / 4, 2))`）从 2 扩展到上限 8 个并发批次。
- `rolling` 至少预留一个额外节点的连接池（`pool`，或 `maxSurge * pool`），覆盖滚动发布期间以及崩溃节点的后端在 TCP keepalive 回收之前替换节点所需的新连接。
- `admin` 为迁移、监控、备份与运维会话预留连接（通常 10–20 个）。

例如，4 节点服务、单节点 `maximum-pool-size: 32` 且滚动余量为 1 个节点时，至少需要 `4 * 32 + 32 + 20 = 180` 个连接，因此应将 PostgreSQL 的 `max_connections` 设为 `200` 或更高。

存储借出的每个连接以及查询的 schema 读取等待回应最多 `wow.postgres.operation-timeout`（默认 30 秒，单个存储的 `operation-timeout`（`wow.stores.<name>.operation-timeout`）可覆盖），后台快照形态新鲜度检查最多 2 分钟（服务端 `statement_timeout` 为 115 秒），建表类语句最多 5 分钟：在故障切换中或代理之后丢失的回应会让调用以暂时性错误失败并换掉这个连接，而不是一直挂住。查询在查询数据源上（未配置时使用存储自身的数据源）保留各自的超时预算（`statement_timeout`），并在到达预算或调用方取消时中断底层套接字、关闭并替换其连接，同时在后台取消服务端语句，不会因回应丢失而一直等待。连接池的驱动已设了更短的 `socketTimeout` 时保留它。服务器按同一个超时为 Wow 的每个事务设上限（[服务端设置](#server-settings)）。超时为零或负数，或超过约 24.8 天（JDBC 的网络超时是以毫秒计的 `int`），会拒绝启动并指出该键。

## 空闲节点读取什么 {#what-an-idle-node-reads}

即使没有命令发给节点，它也会读取自己的分区，以获取其他节点在那里追加的条目，这些条目不会经由它自己的提交到达它的 tail（本节点自己的提交会立即到达）：

- **每半个 `wow.log.max-poll-interval`**（默认 0.5 秒），每个日志组用一条语句读取节点拥有的所有分区的计数器行（`WHERE partition = ANY(?)`）。计数器超过 tail 的分区会被读取：先读头部，再在 tail 空闲半个该间隔后读取条目。
- **每 10 秒**（若 `max-poll-interval` 更长则按它），用一条语句读取同样的头部：这是兜底，在 PostgreSQL 上它找不到计数器漏掉的东西，因为计数器行随每次追加而变化。
- **每个 `wow.node.sample-interval`**（10 秒），节点的采样器用一条语句读取同样的头部，用于它报告的延迟；它的健康检查只在本次采样未读到该日志（待命节点、未持有分区或读取失败）时，才额外查询分区 0 的头部。

以上是一个节点按日志组的读取：每个节点读取自己拥有的分区，所以服务的读取随节点数增长。使用默认值时，一个节点每秒约两条读取计数器行的语句，每 10 秒另有两条读取批量头部的语句（一次兜底、一次采样器）；三个节点是它的三倍。

所以，其他节点追加的条目会在 tail 停顿后的 `max-poll-interval` 内读到。租约、成员关系和定时器循环按各自的节奏读取，与这些并行。

## 多个数据库 {#several-databases}

各聚合类型把数据放在不同数据库里的服务，命名它的存储实例，并把每个类型放到其中一个上：

```yaml
wow:
  stores:
    orders:
      type: postgres
      data-source: ordersDataSource
    archive:
      type: postgres
      data-source: archiveDataSource
  log:
    store: orders
  snapshot:
    store: orders
  aggregates:
    "[shop.invoice]":
      log:
        store: archive
      snapshot:
        store: archive
```

每个存储运行在它指定的 `DataSource` Bean 上，两个日志存储不能共用一个数据库。`log.store` 指定了另一个存储的聚合类型，把它的日志、它的订阅的检查点、它的失败台账、定时器和预留都放在那里；租约仍留在默认的日志存储上。它的快照不跟着日志走：没有设置它自己的 `snapshot.store` 时，快照仍留在默认的快照存储上。

**一个聚合类型的日志只在一个数据库里。** 日志只能整个放置：Wow 不会把一个类型的分区分散到几个 PostgreSQL 数据库。[一个数据库不够](./performance#scaleout-ceiling)时：

- 把其他聚合类型连同日志和快照放到别的服务器上的数据库里，因为同一台 PostgreSQL 服务器上的数据库共用它的 CPU 和 WAL。这样拆开的上下文不再有[被覆盖的快照](#covered-snapshots)；
- 仍然占满所在服务器的类型，换更快的服务器，或把它的快照移到另一台服务器的存储上（[做法](./replay#a-new-snapshot-store)）；
- 一台服务器承载不了的类型，放到分片的 MongoDB 集群上，它[按分区](./mongodb#sharded-clusters)分散日志。先按你自己的速率测量那个集群：Wow 没有测过任何分片集群，而在同样的存储虚拟机上，一个 MongoDB 的速率约为一个 PostgreSQL 的一半（<!-- perf:gcp-snapshot/sweep.mongo.3.e1-sweep:sustainable.value -->30,773.8/s<!-- /perf --> 对 <!-- perf:gcp-snapshot/sweep.postgres.3.e1-sweep:sustainable.value -->57,856.7/s<!-- /perf -->，[三个节点](./performance#round-robin-yield)）。

**在一个类型第一次提交之前选定它的日志存储。** 有了提交之后再改 `log.store`，无论是类型自己的还是默认的，都不受支持，节点会拒绝启动，以待命方式启动也一样。节点在接受任何命令之前，先问 `wow.stores` 中其他每个保存日志的存储，有没有它所服务的每个类型的提交；拒绝时写明类型、两个存储，以及决定日志位置的配置键。比较的是表而不是名字，所以存储可以改名，也可以改用同一个数据库和 schema 的另一个 `DataSource` bean。这些存储都必须答得上来，所以存储的账户需要[管理 schema](#manage-the-schema)一节所列的权限。

**没有提交的类型仍可以换存储，但要先停下所有节点。** 存储和每个类型的放置[必须在各节点间一致](./configuration#what-must-match-across-nodes)：滚动更新时，旧配置的节点可能把这个类型的第一批提交追加到旧存储，而新配置的节点追加到新存储；直到下一次启动才会发现两边都有提交，并拒绝启动。

**启动时看不到已经移除的存储。** 在同一次改动里从 `wow.stores` 移除的存储不会被问到，Wow 之外的后端的存储也不会；检查先读登记表，所以丢失了 `wow_log_aggregate` 中的行的存储，也不会被认出保存着提交。这时节点读取的是新的空日志，每个已有的聚合都加载为不存在，重发的命令会再执行一次，新的提交会开始第二份历史。所以先停下所有节点，只改 `log.store`，启动一个节点，这次启动成功之后再移除旧存储。

Wow 没有把 10.x 日志搬到另一个存储的工具（[#8673](https://github.com/Ahoo-Wang/Wow/issues/8673) 请求提供），所以已有日志的类型只能换更快或更少共享的服务器，或把快照放到另一台服务器上。用其他办法搬走的日志会把提交留在原处，在那里删除它们，或把旧存储从 `wow.stores` 移除之前，节点一直拒绝启动。

## 备份 {#backups}

日志是唯一的事实：快照、读模型和数仓都从它重建。把日志表与检查点、租约、台账、预留和定时器一起，作为一次一致的数据库备份来备份。
