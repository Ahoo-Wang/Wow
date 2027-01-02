---
title: MongoDB
description: 在 MongoDB 上运行服务，它需要副本集；推荐的拓扑、故障切换、生产部署与分片集群，Wow 创建的集合、查询的读偏好，以及 schema 管理。
outline: deep
---

# MongoDB

在 MongoDB 上，**一个数据库即可承载服务的全部状态**——事件日志、快照、定时器、检查点、租约、失败台账与预留键——默认启用多数派持久性（`w: majority`、`readConcern: majority`），并可在单副本集到达上限时平滑扩展到分片集群。订阅只消费已多数派提交的日志，因此主备切换绝不会泄露被回滚的事件。本页说明接入配置、副本集与分片拓扑、`mongo:8.0` 内存分配器调优（`GLIBC_TUNABLES=glibc.pthread.rseq=1`）及集合管理。

## 连接服务 {#connect-a-service}

服务端需要 MongoDB 7.0 或更高版本（Wow 针对 MongoDB 7.0 和 8.0 测试）。查询侧的聚合编译器会生成 `$percentile`（7.0 引入）以及 `$top`/`$bottom`、`$setWindowFields` 和 `$dateTrunc`。Wow 启动时会探测一次服务端版本，低于 7.0 时记录一条告警（不拒绝启动），因此在 6.0 或更早版本上，百分位查询仍会被准入并在服务端执行失败（[最低支持环境](./upgrades#minimum-supported-environment)）。

把 `wow-mongo` 放到类路径上，并设置 `spring.mongodb.uri`：宿主用它建一个同步驱动的 `MongoClient`，并选择 MongoDB：

```yaml
spring:
  mongodb:
    uri: mongodb://mongo-1,mongo-2,mongo-3/?replicaSet=rs0
```

引入了 Spring Boot MongoDB 模块（`spring-boot-starter-mongodb`）的应用，改用 Spring Boot 用同样属性建的客户端。需要自己设置的应用定义一个 `MongoClient` Bean，宿主保留它；Wow 的基准测试服务就这样做，用来加上它的驱动命令监听器：

<!-- sample: test/benchmarks/server/src/main/kotlin/me/ahoo/wow/benchmark/transfer/TransferServer.kt#mongo -->

```kotlin
/**
 * The benchmark's V10 server: the account and the transfer saga on MongoDB (the `mongo` profile) or PostgreSQL (the
 * `postgres` profile), its state stream published to Kafka (`application.yaml`). A node of a cluster takes its ports
 * and node id from the command line (test/benchmarks/README.md).
 */
@SpringBootApplication(proxyBeanMethods = false)
class TransferServer

/**
 * The `mongo` profile: the application's `MongoClient` on `spring.mongodb.uri`, which selects the MongoDB backend. A
 * bean of its own, not the one the host makes of the property, because it takes the application's
 * driver [CommandListener]s, which no property can add: none in the server, the round-trip counter in ComponentBench.
 * It is built with the stores' [MongoPoolGauge], as an application's own client is, so the stores bound their queries
 * by its pool and read their write pressure from it. The `postgres` profile needs no bean: the host makes its pool of
 * `spring.datasource.*`.
 */
@Configuration(proxyBeanMethods = false)
@Profile("mongo")
class MongoBackend {
    @Bean(destroyMethod = "close")
    @OptIn(WowSpi::class)
    fun mongoClient(
        environment: Environment,
        listeners: ObjectProvider<CommandListener>,
        gauge: MongoPoolGauge,
    ): MongoClient = MongoClients.create(
        MongoClientSettings.builder()
            .applyConnectionString(ConnectionString(environment.getRequiredProperty("spring.mongodb.uri")))
            .applyToConnectionPoolSettings(gauge::applyTo)
            .apply { listeners.orderedStream().forEach(::addCommandListener) }
            .build(),
    )
}
```

连接字符串要指明副本集，例如 `mongodb://mongo-1,mongo-2,mongo-3/?replicaSet=rs0`。数据写入数据库 `wow.mongo.database`：默认为连接字符串中指明的数据库，没有指明时为 `wow`；给每个服务一个自己的数据库。

## 推荐的拓扑 {#recommended-topology}

MongoDB 是 Wow 服务的默认存储（[选择存储](./choosing-storage)）。这样运行它：

- **三个保存数据的成员组成的副本集**，分布在三个故障域中，不用仲裁节点（[生产部署](#in-production)）。开发以外，单机 `mongod` 上的日志会拒绝启动：日志以多数派写入，而单机服务器无法保证多数派。
- **始终使用写关注 `majority`。** 不论客户端默认的写关注是什么，Wow 都以多数派写入每个集合，日志以及快照、定时器、预留、检查点、租约和台账都一样（[必须使用副本集](#a-replica-set-is-required)）：故障切换不会丢失任何已确认的写入。
- **查询与追加争用时，让查询走从节点**：`wow.mongo.query-read-preference: secondaryPreferred`（[查询与读偏好](#queries-and-read-preferences)）。命令、状态读取以及 Wow 各存储的其他读取（日志、检查点、租约、定时器、预留、台账）总是读取主节点，不论连接串设置的 `readPreference` 是什么。
- **一个副本集承载不了写入或数据时，使用分片集群**：日志按分区分片，快照和预留按租户和哈希键分片，定时器留在一个分片上（[分片集群](#sharded-clusters)）。

## 必须使用副本集 {#a-replica-set-is-required}

- **多数派。** 每次写入都由多数派确认（`w: majority`）：追加如此，快照、定时器、预留、检查点、租约和台账条目也一样，不论客户端默认的写关注是什么。日志的读取（包括订阅的尾随读和 `events` 查询）以及争用快照保存（在决定写入、标记过期或拒绝前）都只读取多数派已提交的内容（`readConcern: majority`）；其他存储以及快照查询（包括 `ddl: none` 下每次查询前的集合删除检查）按客户端的读关注读取，但 `wow.reservation` 在认定某次提交的确认已无事可做之前会按多数派所持有的内容再读一次这个键（`readConcern: linearizable`），而在执行释放时直接做多数派线性化读取，控制记录（`access_walk`，以及重建读取、集合首次使用和索引管理时的快照表记录）也在据其操作前做线性化读取。快照由已提交的条目折叠而来，所以故障转移最多让它显示一个较旧的状态；`events` 查询则永远不会显示一个之后被回滚的提交。所以订阅永远不会对一次之后因故障切换而回滚的提交采取行动。代价是条目到达尾随读之前，大约要多一次复制往返。多数派无法提交的副本集（例如带仲裁节点且有一个成员宕机），会让尾随读停滞，直到能够提交为止。单机服务器没有多数派：开发以外，单机上的日志会拒绝启动，所以即使只有一个节点，也要以单成员副本集运行。
- **追加。** 一次追加就是一次插入，不开事务。节点从分区的计数器一次取一段 256 个序号，依次分给它的追加；唯一键拒绝已被占用的版本或请求。节点取了却没有写入的序号会写上占位，尾随读越过它们，所以分区的序号递增、但有空号。同一分区的追加之间没有争用；负载高时，节点把一个分区的追加按集合合成一次插入。
- **移交。** 分区的尾随读不会越过缺失的序号：可能还有追加落在那里。节点移交分区时，用一个占位封住它那段序号剩下的部分；分区移交期间不持租约执行的命令，只取它写入的那几个序号。这样新属主的尾随读不必等待。节点不经移交就停止（崩溃、租约丢失）时，它那段序号仍是打开的：尾随读在第一个缺失的序号处等 1 秒，再用占位封住这段序号，一个集合接一个集合地封。在封到这段序号可能写入的每个集合之前，没有尾随读会越过这些占位：停止的节点迟到的插入若在此期间落进还没封的集合，这条事件流仍会被读到。崩溃之后，每段打开的序号会有一次这样的停顿；滚动重启不会。有一种打开的序号段从不封口：日志里有某个聚合较晚的版本，却没有它的前一个版本，说明日志在这段序号里丢了一条已提交的记录；尾随读停在那里并报错，不会越过它（[见下文](#a-tail-that-waits-at-a-sequence-no-block-holds)）。

`wow.mongo.append-timeout`（默认 5 秒）限制一次追加的全部往返合计的时长：块的预留、对聚合上一条流的读取、插入、被拒绝之后的查询以及占位。它低于默认的等待超时，所以在故障期间追加的命令会在它的等待结束之前得到回答。存储的其他每次调用——包括查询的 schema 读取——由 `wow.mongo.operation-timeout` 限制（默认 30 秒，单个存储的 `operation-timeout`（`wow.stores.<name>.operation-timeout`）可覆盖），后台快照形态新鲜度检查为 2 分钟（服务端 `maxTime` 为 115 秒），建表类命令（格式记录、索引、分片）为 5 分钟：在故障切换中或代理之后丢失的回应会让调用以暂时性错误失败，而不是一直挂住。查询保留自己的超时预算，并在到达预算或调用方取消时中断底层套接字、关闭并替换其连接，不会因回应丢失而一直等待。

宿主用一个 `MongoPoolGauge` 构建它创建的 `MongoClient`，或 Spring Boot 创建的那个：基于这个客户端的存储，其查询按客户端的连接池限定（取四分之一，驱动默认 100 个连接时为 25，写入允许时最多升到一半），快照订阅落后时的写入同样至多占四分之一（驱动默认连接池时为 16，平时为两个），等待连接的签出计入存储的写入压力。自己构建客户端的应用把 gauge 加到客户端上（在 bean 方法上加 `@OptIn(WowSpi::class)`，调用 `MongoClientSettings.builder().applyToConnectionPoolSettings(gauge::applyTo)`），并把它声明为 bean；有多个时由存储的 `pool-gauge` 指明。没有 gauge 的存储会在启动时说明，它的查询取默认上限 16，它的快照订阅落后时至多用 16 个连接写入。

## 故障切换 {#failover}

主节点让位或失效时，副本集在几秒内选出新的主节点（测试集群上让位约 2 秒；成员不再应答时，最长为 `electionTimeoutMillis`，默认 10 秒）。

故障切换不会丢掉任何 Wow 已据以行动的东西。订阅只读取多数派已提交的内容，而多数派的提交能挺过副本集挺得过的任何故障切换。所以 saga 的派生命令、Kafka 消息、投影的写入或快照，都不会来自新主节点没有的提交。在 PostgreSQL 上，这个保证来自同步复制（[故障切换](./postgresql#failover)）；在这里，由存储本身给出。

故障切换对进行中的追加的影响：

- 已确认提交的追加永远不会丢失：多数派已经有它，新的主节点也有它。Wow 的其他写入也一样：预留、定时器、检查点。
- 确认被故障切换打断的追加，结局未知：它可能已经落地，也可能随旧主节点一起回滚。节点一旦能写，就在它的序号上写占位。占位撞上这条流时，只有多数派读取在那里读到这条流，节点才把这个序号算作已写入：被故障切换回滚的流会让这个序号空着，尾随在宽限之后把它补上。命令以结局未知回答，用同一请求 ID 重试时会找到这条流，或者只提交一次。
- 服务端在写入之前就拒绝的追加，以可重试的 `wow.storage.unavailable` 回答；它什么也没写。
- 驱动在故障切换后会重试一次写入（可重试写，默认开启）；选举那几秒里的大多数追加会等到它并提交。
- 租约和检查点不受影响：持有者在新的主节点上续约，租约有效期内没有别的节点能拿走。

后端的集成测试每晚在三节点副本集上运行：八个写入者追加时让主节点让位，以及把它杀掉再重启，然后把分区的尾随读到底（`test/mongo-cluster/cluster.sh test rs`）。

### 尾随停在没有块持有的序号上 {#a-tail-that-waits-at-a-sequence-no-block-holds}

如果持有该流的日志集合未登记在 `wow_log_aggregate` 中，或者某条日志记录在损坏或不完整的恢复中丢失，就会出现没有未封口块持有的缺失序号。分区的每个尾随都会停在这样的序号之前。没有未封口的块持有它，所以不会再有追加落在那里，而尾随从不越过缺失的序号。节点等待约十秒后告警，之后每分钟告警一次，告警里写明分区和序号：

```text
The tail of partition 3 of shop has waited at sequence 1041, which no open block holds, for 10 graces: …
```

缺失的序号由未封口的块持有时，只要日志表明它在那里丢了一条已提交的记录，尾随也会同样停住。一个版本只会在前一个版本提交之后才提交，所以日志里有聚合较晚的版本、却没有它的前一个版本，就证明丢了记录，不论这个较晚的版本在块之后多远。这时块不会封口。连续第二次查看仍表明丢失时，也就是尾随停下约两秒后，节点记录一条错误，之后约每分钟一次：

```text
The tail of partition 3 of shop waits at sequence 1041: the log of shop has lost a committed entry in the open block 1025..1280 of node node-2 on partition 3: …
```

封口只做到一半、而尾随已经越过的块，在补完封口之前也同样查看一遍。如果它丢了记录，就原样留着，错误写作 `Cannot finish a seal begun: the log of shop has lost a committed entry …`。

等待满一分钟后，只要该分区已有更晚的流提交，节点的 `subscriptions` 健康检查也会将该订阅报告为 `DEGRADED`，并在 `waiting` 下列出该分区（[健康](./observability#health)）。

谁也不要往日志里写占位来越过它：如果那个位置本该有一条流，所有尾随就会永远略过它。关于未封口块的那条错误已经说明原因，就是丢了记录。对于告警，拿数据库里的 `wow_log__<context>__…` 集合与 `wow_log_aggregate` 的文档对照，就知道是下面哪一种：

- **登记表没有列出某个日志集合。** 只要存储的账号对 `wow_log_aggregate` 有 `insert` 权限，节点第一次用到它的聚合类型时（例如该类型的下一条命令）就会把它记下来（[集合](#the-collections)）。尾随随后读到它的记录，继续前进。
- **日志丢了一条记录。** 恢复不完整，或者有人删了它。停下所有节点，恢复一份完整的备份（[恢复数据库](./backup#restore-a-database)）。在此之前，这个分区的尾随一直等着，什么都不略过。

**有一种丢失看不出来。** 如果未封口的块里丢的是聚合的最后一个版本，或它唯一的版本，就没有更晚的版本能表明它丢了。在日志格式 1（`wow_format`）里，这个空洞与节点放弃的写入看起来一样：尾随在 1 秒后封住这个块，越过这条记录，什么也不报告。所以日志没有报错，并不证明恢复是完整的：只恢复完整的备份，也不要手工从日志里删除任何东西。

## 生产部署 {#in-production}

- **三个数据成员，不用仲裁节点。** 多数派写入和读取需要三个成员中的两个在线；仲裁节点参与选举但不存数据，一个数据成员宕机时多数派就无法提交，尾随读停滞。把成员放在三个故障域（可用区或机架）。

  节点在开发模式之外启动时，如果它的客户端连到一个列出仲裁节点的副本集（例如一个主节点、一个从节点和一个仲裁节点），每个存储警告一次：

  ```text
  The client of wow.mongo connects to a replica set with an arbiter (mongo-3:27017): while one of its data-bearing members is down, MongoDB cannot acknowledge a majority write, so the log's appends and the lease writes wait until they time out, the nodes stop their partitions, and the subscriptions' tails stall. Replace the arbiter with a third data-bearing member, or bring a member that goes down back at once.
  ```

  这是警告而不是拒绝：两个数据成员都在线时，这样的副本集可以工作。通过 `mongos` 看不到分片的成员，所以分片集群不会收到警告：请确认没有分片带仲裁节点。
- **延迟。** 每次追加都等多数派确认，即一次复制往返；成员之间的延迟保持在几毫秒内。用于灾备的远端成员设为 `priority: 0`、`votes: 0`，它既不会成为主节点，也不拖慢多数派。
- **磁盘与缓存。** 日志以追加为主；给成员不会因 `fsync` 停顿的本地 SSD，并让 WiredTiger 缓存（默认为内存的一半减 1 GB）装得下快照集合的工作集和日志的近期条目。
- **oplog。** 按从节点可能离开的最长维护时间（几小时到一天）设定大小：落后出 oplog 的从节点需要全量重新同步。
- **每个服务一个数据库。** 它保存该服务的日志和存储；多个服务可以共用一个副本集或集群。

## MongoDB 8.0 的内存分配器 {#mongodb-8-0-s-allocator}

官方 `mongo:8.0` 镜像以 `GLIBC_TUNABLES=glibc.pthread.rseq=0` 启动 `mongod`，好让其 TCMalloc 使用按 CPU 的缓存。在高写入并发下，无论在原生 Linux x86_64 还是在 Apple M5 Max Linux 虚拟机上，原样 `mongo:8.0.38` 镜像（`rseq=0`）都会使 Wow 的写入上限几乎腰斩，而设置 `GLIBC_TUNABLES=glibc.pthread.rseq=1` 可将吞吐恢复至达到或超过 `mongo:7.0.45` 的水平（[#8681](https://github.com/Ahoo-Wang/Wow/issues/8681)）。

**原生 Linux x86_64（GCP C3）：** 测于独立 GCP 虚拟机（`c3-standard-8-lssd`、`Intel(R) Xeon(R) Platinum 8481C`、Linux `7.0.0-1021-gcp`、Wow `fdbd9dd709`、单节点 `mongo:8.0.38`、100,000 预热账户均匀 E1，见 [gcp-snapshot](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-snapshot.md)）：

| 负载 | 原样 `mongo:8.0.38`（`rseq=0`） | 设 `rseq=1` 的 `mongo:8.0.38` | `rseq=0` 的影响 |
| --- | --- | --- | --- |
| E1 闭环峰值 | `9,772.0/s`（128 个客户端） | 均值 `17,973.2/s`（`r1` `18,203.6/s`） | 突发峰值下降 **45.6%** |
| E1 4,096 个客户端 | `6,104.8/s` | `18,203.6/s` | 吞吐暴跌 **2.9 倍** |
| E1 开环 2,500/s | `p50 2.86 ms`，MongoDB CPU `157.1%` | `p50 2.14 ms`，MongoDB CPU `135.9%` | p50 上升 **+33.6%**（`rseq=1` 降 p50 **25%**、降 CPU **13.5%**） |

**早期工作站对比（Apple M5 Max 上的 OrbStack）：** 在 16 CPU Linux 虚拟机上（透明大页 `enabled=madvise`、`defrag=madvise`，`mongod` 的启动警告把 `enabled` 报为 `never`），Wow `d64fb61ad0`，一个节点，E1，100,000 个预热账户均匀键，闭环每级 30 s；原样 `8.0.38` 镜像在 1,024 个及以上客户端时每次提交的 MongoDB CPU 达三到四倍（每 1,000 次提交 `0.65` 核秒，设 `rseq=1` 为 `0.17`，`7.0.45` 为 `0.19`）。每项两轮：

| 版本 | 客户端 | 吞吐（两轮） | p99 ms（两轮） | 每 1,000 次提交的核秒（两轮） |
| --- | --- | --- | --- | --- |
| 7.0.45 | 256 | 16,134.7 / 16,738.8/s | 30.2 / 28.3 | 0.134 / 0.128 |
| 7.0.45 | 1,024 | 26,068.7 / 26,005.8/s | 74.8 / 71.2 | 0.194 / 0.196 |
| 7.0.45 | 4,096 | 27,420.5 / 27,526.6/s | 288.8 / 311.3 | 0.181 / 0.180 |
| 8.0.38 原样 (`rseq=0`) | 256 | 15,131.0 / 14,924.1/s | 32.3 / 31.9 | 0.173 / 0.182 |
| 8.0.38 原样 (`rseq=0`) | 1,024 | 11,367.6 / 11,370.1/s | 307.2 / 342.0 | 0.653 / 0.647 |
| 8.0.38 原样 (`rseq=0`) | 4,096 | 12,680.5 / 12,761.9/s | 610.3 / 630.8 | 0.575 / 0.559 |
| 8.0.38 设 `rseq=1` | 256 | 17,630.3 / 17,649.1/s | 27.9 / 28.2 | 0.118 / 0.129 |
| 8.0.38 设 `rseq=1` | 1,024 | 29,109.7 / 29,359.9/s | 67.6 / 68.6 | 0.174 / 0.172 |
| 8.0.38 设 `rseq=1` | 4,096 | 30,605.2 / 30,202.8/s | 319.5 / 270.3 | 0.165 / 0.169 |

不设该变量时，256 个客户端以上快照订阅的写入也会落后，并从存储重新加载每个条目的快照，使存储的读翻倍（[#8687](https://github.com/Ahoo-Wang/Wow/issues/8687)）。在该虚拟机上，按 MongoDB 要求设置透明大页也不能代替该变量：同样的 A B B A（`d64fb61ad0` 服务端，基准工具 `5617e69f50`，256、1,024 与 4,096 个客户端）无论只设 `enabled=always`，还是设齐启动警告要求的全部三个值（`enabled=always`、`defrag=defer+madvise`、`khugepaged/max_ptes_none=0`），1,024 客户端下原样 `rseq=0` 仍仅为 10,823.0 / 11,709.8/s 与 11,256.0 / 12,830.1/s，对比 `rseq=1` 的 29,406.0 / 29,955.4/s 与 29,906.7 / 30,222.9/s。此前在 4 vCPU GitHub Actions 运行器（[48340244243](https://github.com/Ahoo-Wang/Wow/actions/runs/48340244243)）上两种设置均在约 4,000/s 饱和，远低于分配器瓶颈显现的负载。

做法：

- 读 `mongod` 的启动警告（`db.adminCommand({getLog: "startupWarnings"})`）：在 8.0 上它会列出分配器需要的透明大页文件与取值。
- 以 `GLIBC_TUNABLES=glibc.pthread.rseq=1` 运行 `mongod`：它在原生 Linux x86_64 与 OrbStack 虚拟机上都恢复了上限，部署清单（`deploy/mongodb/statefulset.yaml`）与基准的存储都设了它。MongoDB 对该分配器的建议是按其启动警告设置透明大页；三个值都设好后，原样镜像仍只有该变量下约 0.4 的速率。
- 症状：MongoDB 每次提交的 CPU 随连接数上升，快照集合（`wow_snapshot__…`）上出现约每条命令一次的 `find`，而跟得上的节点几乎不发。

## 空闲节点读取什么 {#what-an-idle-node-reads}

即使没有命令发给节点，它也会读取自己的分区，以获取其他节点在那里追加的条目，这些条目不会经由它自己的提交到达它的 tail（本节点自己的提交会立即到达）：

- **每半个 `wow.log.max-poll-interval`**（默认 0.5 秒），每个日志组对节点拥有的所有分区的计数器执行一次 `find`。如果某个分区的计数器列出了上一次 `find` 时没有的其他节点的块或单序号预留，就读取该分区：先读头部，再在它的 tail 空闲半个该间隔后读取条目。tail 打开后的第一次 `find` 会把 tail 之后有其他节点块的每个分区报告一次。
- **每 10 秒**（若 `max-poll-interval` 更长则按它），先读计数器，再对每个聚合集合以一次有界的 `_id` 索引 `find`（每批至多 64 个分区，不做 `$unionWith` 聚合；仅当尾部 256 序号窗口内没有已提交流时才向下回退）读取这些分区的头部：这是计数器无法反映之处的兜底，即某个节点在分区迁走后继续写入已见过的块。兜底发现落后的 tail 会读取它并记录一条警告。
- **每个 `wow.node.sample-interval`**（10 秒），节点的采样器以同样方式读取头部，用于它报告的延迟；它的健康检查只在本次采样未读到该日志（待命节点、未持有分区或读取失败）时，才额外探测分区 0 的头部。

以上是一个节点按日志组的读取：每个节点读取自己拥有的分区，所以服务的读取随节点数增长。使用默认值时，一个节点每秒约两次计数器 `find`，每 10 秒两次头部扫描（一次兜底、一次采样器）；三个节点是它的三倍。

所以，其他节点通过本节点未见过的块或预留追加的条目，会在 tail 停顿后的 `max-poll-interval` 内读到；追加到已见过的块中的条目，会在兜底的 10 秒内读到。租约、成员关系和定时器循环按各自的节奏读取，与这些并行。

## 分片集群 {#sharded-clusters}

在分片集群上，服务连接 mongos 路由（`mongodb://mongos-1,mongos-2/`），存储在创建大集合时就给它们分片：

| 集合 | 分片键 | 原因 |
| --- | --- | --- |
| `wow_log__<context>__<aggregate>` | `{partition: 1}` | 一个分区的条目是一段连续范围；版本键与请求键都以分区开头，因此仍然唯一，按聚合的读取和尾随都只访问一个分片 |
| `wow_snapshot__<context>__<aggregate>` | `{tenant_id: 1, aggregate_id: "hashed"}` | 快照的 `_id` 就是它的键；新聚合分散到各分片，单条加载只访问一个，单租户批量加载按其键路由到对应分片、跨租户批量加载剪除未涉及的租户，单租户的查询只访问该租户的数据块 |
| `wow_reservation__<context>__<aggregate>` | `{tenant_id: 1, key_digest: "hashed"}` | 键的 `_id` 是 `{t: 租户, n: 命名空间, k: key_digest}`；键分散到各分片，预留、确认或查找一个键只访问一个分片 |
| `wow_claim__<context>__<aggregate>` | `{tenant_id: 1, request_id: "hashed"}` | 认领的 `_id` 是 `{t: 租户, r: 请求 ID}`；认领分散到各分片，一次认领只读写一个分片，由 `_id` 保证每个请求只有一个认领 |

- 新的日志集合在为空时按连续的分区范围切块，每个分片约两块，块数不超过分区数，并把各块轮流分到各分片：两个分片、64 个分区时切成 4 块，每块 16 个分区。新的快照集合从一个数据块开始，由均衡器按数据量分散。
- 定时器集合（`wow_timer__<context>__<aggregate>`）不分片，留在数据库的主分片上。要自行给它分片，使用 `{partition: 1}`，即其唯一键开头的分区。
- 计数器、各注册表、检查点、租约和台账都很小，同样不分片，留在主分片上。
- 连接所用的用户需要分片权限（除服务数据库上的 `readWrite` 之外）：`clusterManager` 角色，或一个自定义角色，授予服务数据库上的 `enableSharding`（授权 `shardCollection`）、`splitChunk` 和 `moveChunk`，`config` 数据库（`config.collections` 和 `config.chunks`）上的 `find`，以及集群资源上的 `listShards`。
- `wow.mongo.sharding: none`（或某个存储的 `sharding: none`）不给集合分片，留给自行分片的运维；`wow.ddl: validate` 和 `none` 也不分片。在 `auto` 和 `validate` 下，若集合上已存在分片键的索引，会将其与 Wow 的定义（键、方向或 `hashed` 以及选项）比对。键和选项都一致就接受，不论叫什么名字，例如 Wow 的 `shard_key` 或 MongoDB 默认的 `tenant_id_1_key_digest_hashed`。名为 `shard_key` 而定义不一致的，或在旁边没有选项一致的索引时键相同而选项不同的，则拒绝。没有该索引的未分片集合放行。
- **分区是迁移的最小单位。** 数据块只能在两个分区之间切分，不能在一个分区内切分，所以分区可能增长到超过块大小，此后均衡器不再移动它。增加分片时，用 `split` 切出分区，再用 `moveChunk`（带 `forceJumbo`）迁移，或打开均衡器的 `attemptToBalanceJumboChunks`。默认 64 个分区时，S 个分片各得约 64 / S 个；热点分区就是热点分片。
- **非瞄准创建 ID、已有历史认领的类型与 `CommandTransformer` 查找会向全部分片广播查询。** 使用 Wow 默认的 UUIDv7 生成器（或任何实现了 `AggregateIdGenerator.nextIn` 的生成器）且该类型从未写入过创建认领时，不指定聚合 ID 的创建命令会先瞄准请求的 4,096 槽位分区，只在该单分片单分区内检查 `(tenant_id, request_id)`，且不写入认领。当该类型使用**瞄不准分区**的生成器（如 `wow-cosid` 或未实现 `nextIn` 的自定义生成器）、已在 `wow_claim__<context>__<aggregate>` 中留下过创建认领（即使后续切回能瞄准的生成器），或 `CommandTransformer` 跨分区按请求 ID 查找时，准入都会跨全部分区查找 `(tenant_id, request_id)`（`findByRequestId`，向持有 `wow_log__<context>__<aggregate>` 的每个分片广播，对各自分区做索引定位），并对走认领路径的创建写入认领（生成器支持 `nextIn` 时，新认领的 ID 仍瞄准请求的分区）。在分片集群的高吞吐单分片创建场景下，请从该类型启用之初就保持使用能瞄准分区的生成器，或在创建命令上显式提供聚合 ID。
- 要让各服务使用各自的分片，在服务启动之前设定每个数据库的主分片（`enableSharding` 带 `primaryShard`）。

后端的集成测试和 TCK 每晚也在两分片、每分片三成员的分片集群上运行（`test/mongo-cluster/cluster.sh test sharded`）。

## 集合 {#the-collections}

存储在第一次使用时创建它们的集合和索引，命名方式与 PostgreSQL 相同：

| 集合 | 保存 |
| --- | --- |
| `wow_log__<context>__<aggregate>` | 一个聚合类型的日志，每条已提交的流一个文档、没有流占用的序号的占位，以及请求的作废记录（见下文）；完整文档与索引格式见[日志的存储格式](../reference/protocols#stored-log-mongodb) |
| `wow_log_partition__<context>` | 上下文日志的每个分区一个计数器文档：已分出的序号，以及尚未封口的段 |
| `wow_log_aggregate` | 每个上下文的日志有哪些聚合集合 |
| `wow_snapshot__<context>__<aggregate>` | 每个聚合一个文档：它最新的快照，`_id` 为 `{t: 租户, a: 聚合 ID}` |
| `wow_snapshot_table` | 每个快照集合保存的状态修订号、访问模式、认领纪元、标记计数、追赶状态、初始填充方式与代数 |
| `wow_timer__<context>__<aggregate>` | 一种聚合类型的定时命令，每个定时器一个文档，位于其属主的分区 |
| `wow_timer_aggregate` | 每个上下文有哪些定时器集合；到期读取在一次聚合中合并它们 |
| `wow_checkpoint`、`wow_lease`、`wow_lease_member` | 每个订阅进行到哪里（所读主题的每一代分开记），以及哪个节点拥有哪个分区 |
| `wow_reservation__<context>__<aggregate>` | 一种类型的聚合预留的唯一键，每个（租户、命名空间、`key_digest`）一个文档，其中的 `reservation` 是一段 JSON 文本：`conf` 是提交了这个键而持有它的聚合，`holds` 是待定持有它的各次尝试；[键的原文不保存](../guide/unique-keys#what-is-stored-of-a-key) |
| `wow_claim__<context>__<aggregate>` | 一种聚合类型中不指定聚合 ID 的创建命令的认领，当该类型的生成器瞄不准分区或该类型已有历史创建认领时写入：每个（租户、请求 ID）一个文档，记着该请求每次尝试都取用的 ID |
| `wow_failure_ledger` | 停放的聚合。`parked` 为 false 的文档什么也没停放：只留着操作者跳过的版本，或一次重试还在等的回执 |
| `wow_format` | 每个结构的格式版本 |

**检查点与租约。** `wow_checkpoint` 以（`service`、`lease_group`、`incarnation`、`subscription`、`partition`）为检查点的键，`wow_lease` 以（`service`、`lease_group`、`partition`）为租约的键，`wow_lease_member` 以（`service`、`membership`、`node`）为节点记录的键，其 `groups` 是它所服务的租约组的名字。每一项各占一个字段，只按相等比较，每个键都是唯一索引：`checkpoint_key`、`lease_key` 与 `member_key`。`lease_group` 是组在它所属服务内的名字：上下文的日志为 `<context>`，放着它某个日志组的每个存储里都是如此，它的订阅所读的主题为 `topic:<topic>`，各订阅已经读到该主题的几个分区记在 `topic-partitions:<topic>`（即它在分区 0 上的检查点的 `position`），上下文命令摄入的检查点为 `intake:<context>`（[Kafka](./kafka)），哪个订阅在写该上下文的哪张快照表记在 `snapshot-stores:<context>`（在默认日志存储里；`subscription` 是 `<aggregate>/<store>`，`partition` 为 `0` 表示 `wow.snapshot`、`1` 表示 `wow.snapshot:<store>`，`position` 是计数，奇数表示正在写这张表），节点自己的维护租约所用的名字则在上下文的名字后加 `#<用途>`（`<context>#access-walk/<aggregate>`、`<context>#snapshot-rebuild/<store>/<aggregate>`）。每个日志组的检查点存在它自己的存储里，所以存储的名字不在键里：同一个数据库上的存储改了名，它的日志组仍从原来的位置读下去，只有以存储命名的订阅（例如它的快照订阅 `wow.snapshot:<store>`）在新名字下重新开始。改由哪个日志存储作默认仍不受支持（[多个数据库](#several-databases)）。视图与日志把默认存储以外的日志组显示为 `<context>#<store>`，这个名字从不存储。工具自己的组（`migrate-data` 的）`service` 为 `''`。节点对其服务的成员关系 `membership` 为 `''`。两种比服务更窄的成员关系在原样的 `service` 下有自己的文档，各由 `membership` 命名。`<context>#model` 是上下文模型的节点，其 `groups` 是节点所服务的每个模型的 `<aggregate>@<stateRevision>/<accessSchemaHash>`，以及它所写入的每张快照表的 `snapshot:<aggregate>/<store>/<0|1>`。`#listing-keys` 是节点加密停放条目列表游标所用的密钥（[安全](./security#authorize-commands)），其 `node` 为 `<node>/<密钥 id>`，唯一的组就是密钥：节点给出游标时写入，最多每 30 分钟写一次，写入一小时后过期。能读这些文档的人就能解开游标，所以不要让无权读停放条目的人读到它们。`membership` 只按相等比较，从不拆开。

**作废记录。** 当一条命令的待定预留过期、键被另一个聚合接手，或服务自己发出的无聚合 ID 创建命令在准入被拒绝时，Wow 会作废该命令的请求：在它要拦住的那个聚合的追加所在的分区写入一个只含请求键（`partition`、`tenant_id`、`request_id`）和 `void: true` 的文档，使这个请求仍在途中的追加永远无法提交。作废记录不占序列，也没有聚合和版本：Wow 的尾随读、读取与查询都看不到它，它也永远不会被删除。直接在日志集合上手写的查询会看到作废记录：用 `{version: {$exists: true}}` 把它们过滤掉。下面的语句统计它们：

```js
db.getCollection("wow_log__<context>__<aggregate>").countDocuments({ void: true })
```

日志集合为访问策略下的 `events` 查询所读的每个访问属性保有一个索引，名为 `access_<name>` 加上每个查询索引名末尾的指纹（见下文）。日志上的所有访问属性——包括内置的 `owner`、`space` 以及用户声明的属性——都通过存储自有字段 `access_key` 中的租户派生键建索引（字符串为租户长度、冒号、租户再接值；整数与布尔在租户长度前分别带 `L` 与 `B` 类型前缀；多值属性存为键数组），并在 `access_key.<name>` 上建立单字段稀疏索引 `access_<name>`。没有值的属性（`null`，或多值属性的空数组 `[]`）不写入 `access_key`，也不会在日志上添加索引项。相等、`$in`、`startsWith` 与成员匹配（`contains` / `containsAny`）只读取该租户的索引项，在 `anyOf` 中也是如此。取反、`isNull` 与 `isEmpty` 不走它自己的访问索引，与 PostgreSQL 相同。读取所有租户的查询（`Wow-Scope: tenant=*`）没有用来限定键的租户，所以它对访问属性的相等、前缀与成员条件会扫描集合。`access_key` 是存储自己的字段：记录和 SPI 都不会读取它。在 `access` 子文档中，空的 `owner` 和 `space` 会被省去；没有值的声明属性仍保留为显式的 `null` 或空数组 `[]`，因为访问策略的 `isNull()` 和 `isEmpty()` 由它作答（[编写访问策略](../guide/ownership#write-an-access-policy)）。在快照集合上，声明属性的索引（`{tenant_id: 1, access.<name>: 1, _id: 1}`）仍为每份未删除快照保留一条索引项（无论是否有值）：估算快照集合上这些索引的大小时按该类型的全部快照计，而日志上的稀疏访问索引按实际有非空值的流计。访问模式未变化时，已完成的访问遍历不会再次运行（也没有 ops 路由可重置它），因此预发布版写入的、缺少 `access_key.<name>` 的日志事件流无法原地重新盖章：从 10.0.0 预发布版升级必须如[升级](./upgrades#from-a-10-0-0-pre-release)所述在空的存储上启动。

声明了访问属性的聚合类型，其快照集合在持有显式 `null` 声明属性的快照文档上还会保存 `access_null`（按名称排序的数组，无显式 `null` 时移除该字段），并维护一个部分多键索引，名为 `access_null_marker` 加指纹（`{tenant_id: 1, access_null: 1, _id: 1}`，部分过滤 `{deleted: false, access_null: {$exists: true}}`）。访问策略对声明属性的 `isNull()` 编译为 `{access_null: "<name>"}`，使计数查询走纯索引覆盖（`COUNT_SCAN`，读取 0 份文档），不受缺失键比例影响。

**创建命令的 ID。** 日志的请求键以分区开头，所以一个请求只在分区内唯一。不指定聚合 ID 的创建命令在准入时取 ID，同一请求的两次尝试（第一次尝试还在决策时发出的重试）可能取到两个分区的 ID，并且都提交。因此这样的创建命令取请求所在分区（经 4,096 槽位哈希）的 ID；请求所在的分区只由聚合类型、租户和请求 ID 决定：该请求的每次尝试都在请求键上相遇，请求只提交一次。准入在分配新 ID 前会先在日志中查找该请求：

- **能瞄准分区的生成器**：Wow 默认的 UUIDv7 生成器（没有 `wow.aggregates.[…].id-generator` 为该类型指定别的生成器，`GlobalIdGenerator` 与 `wowAggregateIdGenerator` 两个 Bean 也都没有被替换），或应用自己实现了 `AggregateIdGenerator.nextIn` 的生成器：在该类型的 `wow_claim__<context>__<aggregate>` 中没有任何历史认领时，准入先瞄准请求的 4,096 槽位分区，只在该单个分区内查找 `(tenant_id, request_id)`（分片集群上只访问单个分片；此前瞄准到该分区的 V10 提交会被直接找到，而 `migrate-data` 导入的 9.x 流位于其原 9.x ID 所在分区），且不写入任何认领。一旦该类型存在过认领，准入会探测到它（`hasCreationClaims`），并在任意生成器下永久保持跨分区查找与认领（新认领的 ID 仍瞄准请求的槽位），使从非瞄准生成器切到 UUIDv7 后仍能继续解析旧提交和未提交认领，代价是保留跨分片查找与每次创建一次认领写入。Wow 的生成器选定 ID 末尾的四个十六进制字符，使 ID 落进该槽位，除 ID 本身外不分配任何对象（仅在 65,536 个候选均未命中的极罕见情况下重抽前缀）；ID 仍是 UUIDv7，74 位随机位中有 58 位随机。
- **瞄不准分区的生成器**（`id-generator` 指定的，例如 CosId 的，或替换后的生成器 Bean 没有实现 `nextIn`）：准入先跨该类型的全部分区查找该请求（分片集群上向所有分片广播，因此也能找到 `migrate-data` 导入的日志：[分片集群](#sharded-clusters)），再在路由命令之前为请求认领 ID。第一次尝试的认领生效，该请求之后的每次尝试都取用这个 ID，于是它们落到同一个聚合上。认领与追加一样，在追加超时内由多数节点确认写入：被故障切换回滚的认领会让重试重新抽取 ID。Wow 不删除任何认领，因为没有什么限制一次尝试能决策多久；每个约 120 字节。PostgreSQL 按表为请求建键，不保存认领。

不指定 ID 的创建命令建出的聚合落在其请求所在的分区，因此它们的分布跟着请求 ID 走。Wow 自己生成的请求 ID 是 UUIDv7，而且分区哈希以 MurmurHash3 的 `fmix64` 为 64 位 FNV-1a 收尾，因此调用方自带的请求 ID 无论差异在哪一位，都会均匀分布到各分区，与聚合 ID 相同。

**在另一个聚合上复用的请求 ID。** 一个请求 ID 已在某个聚合上提交，又随发给同类型另一个聚合的命令发送时，若日志的请求键遇到它，即在第一个聚合所在的分区内，命令得到 `wow.command.request-id-reused`（409）。另一个分区的聚合遇不到它，所以那条命令会提交。重试时 `CommandTransformer` 找到了另一个聚合，或者同一输入的请求只在命令体里写明目标，都不算复用：它会在每个分区里查找，各一次索引定位（默认 64 个分区），并以那次提交应答；只有第一次尝试尚未提交时，发往另一个分区的那次才会也提交（[在转换器中拒绝](../guide/rejections#reject-in-a-transformer)）。PostgreSQL 与内存日志的请求键跨整个类型，无论另一个聚合在哪里，都回答为复用。因此 MongoDB 日志在一个类型内可能存有同一租户的同一请求 ID 两次，把它的行复制到 PostgreSQL 时，会在第二条上因请求键失败。每条命令都应使用自己的请求 ID。

**认领只增不减**：每个为创建认领了 ID 的请求留下一个文档。全部留着：一个也不要删，也不要建会让它们过期的索引。尚未提交的请求只靠认领保持在一个聚合上，而它的某次尝试还可能在多久之后被发送或决策，没有上限：客户端会重试，队列里也可能还存着它的命令。认领没了，之后的尝试就会取用另一个 ID，同一请求可能提交出两个聚合。每个认领保存 `claimed_at`，即该请求第一次认领时节点的时间，是 BSON 日期，之后的尝试不会改它。

`hasCreationClaims` 的阴性结果在节点内缓存 30 秒（阳性结果永久缓存，因为认领永不删除），且处于回退模式的瞄准生成器仍会把新认领的 ID 瞄准到请求所在分区，使对认领存在性暂时意见不一致的节点对新请求仍在同一分区的 `request_key` 相遇。从 10.0.0-beta.12 或更早版本滚动升级时，或在尚无认领的类型上滚动混跑瞄准与非瞄准生成器期间，落到非瞄准节点和仍持阴性缓存节点的同一请求两次尝试仍可能落入不同分区，直到阴性缓存过期（至多 30 秒）且所有节点运行同一生成器。停机切换场景下，从非瞄准生成器切到瞄准生成器后，新节点首次使用即探测到历史认领，继续解析旧提交与待定认领而不产生重复聚合。

新聚合类型的集合在日志第一次用到它时创建；不需要重启。小数以 `Decimal128` 精确存储；载荷中有 MongoDB 无法精确存储的数字时，追加会被拒绝。

**一个上下文中聚合类型过多时的开销。** 尾读的窗口与分区前沿（frontier）的读取各自先对分区计数器执行一次 `find`，再依次对上下文中每个聚合日志集合执行一次有界、带 `_id` 索引提示且定向到分片的 `find`（不再使用 `$unionWith` 聚合；`head` 与 `heads` 同样使用有界 `_id` 索引 `find`）。每个分区的尾读以保守的 16 条文档游标 `batchSize` 冷启动（300 KiB 事件流首批网络传输约 4.8 MiB），在稳定小事件流上逐步提升回完整的 500 序号窗口（已预热分区突遇大事件时，单批仍受 MongoDB 16 MiB 单次响应上限约束并立即截断），并在多集合读取与单次按 `_id` 有序的 `mongos` 封口确认期间按分区执行 4 MiB UTF-8 单窗口字节预算（从窗口高序号端裁剪、立即关闭游标、按观测平均文档大小调整序号窗口并按衰减最大文档大小调整游标 `batchSize`，在空闲或纯占位读取时仅放宽序号窗口回 500 而保留小游标 `batchSize`），同时在单条事件流文档估算 UTF-8 大小超过 256 KiB 时按集合限频告警（每集合至多每分钟一次，不记录任何业务值）。窗口之外的查看对各集合执行带 `_id` 索引提示的 `limit(1)` `find`，并在首次命中时停止。一个上下文包含数百个聚合类型时，每次尾读与前沿读取仍需为每个聚合类型付出至多一次往返开销（[#6763](https://github.com/Ahoo-Wang/Wow/issues/6763)）。

快照集合的属主索引 `owner_ix` 也是存储给这个集合的标记：存储在 `wow_snapshot_table` 记录这张表之前，与集合一起建出它，所以一个已记录的集合若没有它，就是被移除了，不论删掉的是整个集合还是只有这个索引。每一轮维护都会查找它，每个快照集合一次；一旦发现缺失，就记为已移除，文档保留但不再提供服务，直到提高它的代数：那会重新建出集合的索引，并从日志填充它（[在记录之下被删除的快照表](./replay#fill-it-again-raise-its-generation)）。不要手动删除 `owner_ix`。`ddl: none` 下没有维护轮次查找它，而是每个快照查询自己查找；已记录的集合缺少它时，查询被拒绝，所以要像 `auto` 那样与集合一起建出 `owner_ix`，被移除的集合则[按这个顺序重新填充](./replay#fill-it-again-under-ddl-none)。

与 PostgreSQL 一样，`wow.ddl` 决定存储是创建它们的集合和索引（`auto`，默认）、只检查它们（`validate`），还是两者都不做（`none`）（[PostgreSQL](./postgresql#manage-the-schema)）。无论哪一种，`wow_format` 记录的格式不是本版本所读的集合都会被拒绝。

与 PostgreSQL 一样，查询索引来自一次 `auto` 下的启动：聚合声明的查询索引（`@QueryIndex`）、快照集合的 `access_null_marker`，以及日志集合的访问索引。每个索引按它的定义命名：声明的名字截到 42 个字符，然后是 `__wq_` 和 16 位十六进制数字，即声明的名字、集合、键以及部分过滤或稀疏性的指纹。定义改变了就是另一个名字下的另一个索引：它建在被替换的索引旁边，被替换的索引继续服务、原样保留。MongoDB 一种定义只保留一个索引，所以以另一个名字存在、与计划完全相同的索引（比如早先版本以声明的名字建的索引）不论叫什么名字，都是计划的索引：不会再建一次，也不会被删除，启动的报告以它现有的名字指出它。只改声明的名字而定义不变，什么都不会改变。MongoDB 视为同一个、但带有别的选项的索引（隐藏、过期时间、存储引擎的选项）会让构建被拒绝，并指出它：在 `auto` 下，节点保持未就绪，拒绝的原因写在就绪检查的详情里，构建会一直重试，直到这个索引被删除或改成与计划完全相同；在 `validate` 下，启动被拒绝。与 PostgreSQL 一样，构建不在启动路径上，被取代的索引会一直保留，直到运维删除它（[运维控制台](./ops-console#query-indexes)）。一个集合一次只建一个查询索引。构建开始时要拿集合的排他锁，这期间到来的写入排在它后面；如果一个打开的事务占着这个集合，构建会一直等到事务结束。Wow 不在日志或快照集合上开多文档事务（只在订阅首次开始分区时对 `wow_checkpoint` 开事务）：占着建查询索引集合的事务是运维自己的。在副本集上，等这把锁超过一秒的构建会被结束（它什么都还没做），节点的工作者稍后再问：每一次尝试拖住集合写入的时间最多就是这一秒。如果恰在结束它时锁被授予，刚开始的构建会被中止，下一次尝试再建。已经开始的构建不会被结束：它的提交等待事务，但不拖住写入。一个节点的构建遇到另一个节点对同一索引的构建时，把它回答为正在构建，而不是等它。删除在所有拓扑上同样最多等这把锁一秒，超过就放弃，稍后再问。MongoDB 不保留没建完就中断的索引：一个索引要么存在，要么正在建，要么缺失。启动从带 `includeIndexBuildInfo` 的 `listIndexes` 读出正在进行的构建，并用 `killOp` 结束自己那个还在等锁的构建，`readWrite` 就允许这样做。构建的进度来自 `$currentOp`，而服务器的构建只对能看到所有用户操作的用户显示（`inprog`，由 `clusterMonitor` 授予）；没有这项授权时，构建的回答里没有进度。在分片集群上构建不会被结束：经由 mongos，`$currentOp` 只向在集群上被授予 `inprog` 和 `killop` 的用户显示分片上的操作，`killOp` 也只允许这样的用户结束它们，而节点的用户不要求这些授权。所以在那里，遇到运维在某个分片上占着这个集合的事务的构建会等待，写到那个分片的写入排在它后面，直到事务结束：最多是事务的寿命 `transactionLifetimeLimitSeconds`（默认 60 秒）。读取从不被拖住。在那里遇到另一个节点对同一索引的构建时，也会等它。在那里索引是被断言的，从不依据 mongos 给出的列表推断，因为那只是一个分片的列表：每次 `auto` 下的启动都把每个计划的索引发给每个分片，已有它的分片立即回答，缺它的分片会建出它，不论它为什么缺。`validate` 下的启动和检查读的是那一个分片的列表，所以在那个分片上有、在另一个分片上没有的索引会被读成存在；Wow 只在 `auto` 下留下这样的缺口，而下一次 `auto` 下的启动会补上它。经由 mongos 的进度只对被授予 `inprog` 的用户显示；没有这项授权时，构建的回答里只有它的阶段。`owner_ix` 和 `space_ix` 属于快照存储自己：它与集合一起建出它们，并在 `validate` 下检查它们。

**在 `auto` 和 `validate` 下，启动时检查登记表列出的集合。** 存储启动时，会检查本上下文是否存在未记入 `wow_timer_aggregate` 的定时器集合（通过库级 `listCollections` 查询，内置的 `read` 和 `readWrite` 角色均已包含该权限；存在时拒绝启动并列出每个未登记的集合，避免其中的定时器被静默忽略），并像第一次使用那样确认 `wow_timer_aggregate` 为它的上下文列出的每个定时器集合，以及它的节点所服务的类型中 `wow_log_aggregate` 列出的每个日志集合：以 Wow 的名字命名、定义却不同的索引（例如手工重建、没有 `unique` 的 `version_key` 或 `timer_key`）会拒绝启动，并写明不同之处，无论查询引擎是否开启。登记表还没有列出的集合，即还没有追加过或还没有安排过定时器的类型的集合，在它第一次追加或第一个定时器时确认：在 `auto` 下创建，在 `validate` 下在那时被拒绝。运行中的定时器存储在 `due` 或 `parked` 读取重新加载登记表时，也会保留手里已有的定时器集合。

**在 `none` 下，别的版本记录的格式仍会被拒绝。** 存储在启动时，或第一次用到某个类型时（包括它从 `wow_log_aggregate` 或 `wow_timer_aggregate` 发现的类型），读取 `wow_format` 为集合记录的版本。记录为其他格式的集合会被拒绝，并写明它：这个类型的命令失败，涵盖这个类型的分区尾随读和到期读取也失败，而不是去读它不认识的布局。已记录的格式在一个进程里只读一次。某个类型还不存在的集合，每次使用都会再查一次，所以更新的版本在节点运行期间建出的集合同样会被拒绝。存在却没有记录的集合是别人建的，按原样使用；为了把它与不存在的集合区分开，存储按名字列出这个集合（`listCollections`，内置的 `read` 和 `readWrite` 角色都包含它）。

**已有记录的分区，计数器绝不从头再来。** 在任何 `ddl` 下，日志存储启动时发现某个分区在 `wow_log_partition__<context>` 里没有文档，就以序号 0 写入它，但前提是本上下文的日志集合里都没有这个分区的记录。如果已有日志缺少 `wow_log_aggregate` 中本上下文的分区数记录，启动时还会查找大于等于当前配置分区数、且缺少计数器的分区里是否仍有遗留记录，防止以更少分区启动时写下更小的分区数并孤立高分区的记录。这些集合按名字从数据库里查出，不论 `wow_log_aggregate` 是否列出：不完整的恢复可能把登记表的文档和计数器一起丢了。登记表列为别的上下文的集合不算在内。查到记录就拒绝启动，并写明集合和序号，因为接下来的追加会拿到已经分出去过的序号，或孤立高分区的记录：停止所有节点，恢复一份完整的备份（[恢复数据库](./backup#restore-a-database)）。这次查找需要数据库上的 `listCollections` 权限和这些集合上的 `find` 权限，内置的 `read` 和 `readWrite` 角色都包含它们；缺少任何一项的账号会被拒绝，并写明所需权限。计数器与 `wow_log_aggregate` 中的分区数记录都齐全的启动不做这次查找。

**在 `none` 下，缺少的键仍会让第一次写入失败。** 存储什么都不创建，启动时和读取时也都不查找集合或索引（快照查询查找 `owner_ix`，以及缺少分区计数器或分区数记录时启动查找日志集合除外），但缺失的结构会在第一次写入时失败，就像 PostgreSQL 上缺失的表一样。MongoDB 会在第一次插入时创建不存在的集合，而且只带 `_id` 索引，于是这次写入不再有任何一个拒绝重复写入的唯一键可依靠：日志的 `version_key` 和 `request_key`、定时器的 `timer_key`、租约的 `lease_key` 和成员的 `member_key`、检查点的 `checkpoint_key`，以及失败台账的 `ledger_key`。所以在一个进程里第一次可能向这样的集合插入的写入之前（追加、放入定时器、获取租约、心跳、保存检查点、停放），存储列出这个集合的索引一次，并拒绝这次写入：集合不存在的，写明集合；同名索引缺失、或不是 `auto` 所建的那个（键及其顺序、`unique`、`sparse`、部分过滤条件、没有排序规则）、或用另一个名字持有这个键的，写明这个键，因为存储按名字识别键。被拒绝的写入不会在登记表里留下记录，之后的写入也不再发送这条命令。节点启动（固定租户启动检查除外，它会对已登记的固定租户类型日志集合提示使用 `request_key`）、日志的读取，以及定时器的查找、取消和结算都不查找键：从未写过的类型不需要定时器集合。所以在 `none` 下，在知道某个类型的节点启动之前，这个类型的日志集合就要带着它的键存在。节点启动时会登记每个类型的集合，而一段序号会写明每个已登记的集合，所以缺失的集合不只会拒绝它那个类型的第一次追加：封存分区里打开的那段序号（在某个节点不经移交就停止之后）要写入这段序号写明的每个集合，于是改为等待，并以错误日志写明这个集合，这个分区的所有尾随读也随之等待，直到这个集合带着它的键存在。一段序号的关闭，即盖住它的节点从未发出的那些序号的占位文档，写入这段序号当初为之预留的集合，那个节点的追加已经先检查过它，所以关闭不会创建任何集合。拒绝不会被记住：键建好之后，下一次写入就继续，无需重启。存储的其他索引（定时器的到期索引和停放索引、台账的到期索引和租户索引、快照和查询的索引）不在写入的检查之列。按拒绝信息里写的建出每个键：在这样的数据库上用 `ddl: auto` 启动会拒绝它的结构，因为 `none` 写下它们时没有格式记录。列出索引在存储的操作超时之内进行，租约调用的则在它的 TTL 剩下的时间之内；存储的账号需要对这些集合有 `listIndexes` 权限（内置的 `read` 和 `readWrite` 角色都包含它），没有它的账号会在那次写入时被拒绝，并写明所需权限。在分片集群上由 mongos 回答；MongoDB 本身拒绝不以集合分片键开头的唯一索引，所以分片键不是某个键的前缀的集合无法持有那个键，会被拒绝。

**不要在节点运行期间删除在线集合。** 在任何 `wow.ddl`（`auto`、`validate` 或 `none`）下，都不支持在节点运行期间对任何 Wow 集合执行 `drop()`。每个存储在进程生命周期内只确保或检查一次集合、唯一键与分片配置（`auto` 和 `validate` 在启动或首次使用时，`none` 在首次写入前），并记住这次检查。在事件日志（`wow_log__<context>__<aggregate>`：`version_key`、`request_key`）上，追加操作不携带索引提示（[#8171](https://github.com/Ahoo-Wang/Wow/issues/8171)）：一旦在运行中的节点下删掉了日志集合，MongoDB 会在下一次插入时隐式重建该集合，而且只带默认的 `_id` 索引，不再带有这些唯一键；随后的追加会在没有唯一键保护的情况下继续进行（与 PostgreSQL 不同，PostgreSQL 上被删掉的表会让写入直接失败），同一版本的并发写入或重试请求都可能提交。相对地，使用条件 upsert 的存储——检查点（`wow_checkpoint`：`checkpoint_key`）、定时器（`wow_timer__<context>__<aggregate>`：`timer_key`）、租约与租约成员（`wow_lease`：`lease_key`；`wow_lease_member`：`member_key`）以及失败台账（`wow_failure_ledger`：`ledger_key`）——每次可能触发插入的写入都会显式指定对应唯一键的索引提示：如果在节点运行期间删除这类集合或移除其唯一键，MongoDB 会立即拒绝该次写入，而不会隐式重建无索引集合或插入重复文档；存储会记录写明缺失键的错误日志，并在下一次写入时在所有 `wow.ddl` 下重新检查该集合（`auto` 会重建其索引，但原有数据与分片配置仍已丢失；`validate` 和 `none` 会持续拒绝写入，直到这些键重新存在）。在节点运行期间删除快照（`wow_snapshot__<context>__<aggregate>`）、预留（`wow_reservation__<context>__<aggregate>`）或创建认领（`wow_claim__<context>__<aggregate>`）集合同样不安全：虽然 `_id` 仍保持唯一，但隐式重建出的集合会丢失分片配置和存储管理的索引（快照的 `owner_ix`、`space_ix` 及查询索引，会导致 `auto`/`validate` 下的快照维护将其标为已移除，在 `none` 下则使这个类型的每个查询在缺少 `owner_ix` 期间都被拒绝），并抹掉进行中的预留或待定创建认领。删除或重建任何集合前，必须先停止所有使用该数据库的节点；在 `validate` 或 `none` 下，重启节点前要先重建被删集合及其全部必需的唯一键、索引和分片配置（`auto` 会在节点启动或首次使用时自动重建）。如果不慎在节点运行期间删除了集合，请立即停止所有节点，恢复一份完整的备份（[恢复数据库](./backup#restore-a-database)），只删了快照集合的则提高它的代数、从日志重建（`none` 下[按这个顺序](./replay#fill-it-again-under-ddl-none)），在 `validate` 或 `none` 下补齐缺失的唯一键、索引和分片配置，再重启所有节点，让各进程重新校验或重建唯一键与分片配置。

登记表 `wow_log_aggregate` 和 `wow_timer_aggregate` 是数据，不是 schema。在任何 `ddl` 下，存储第一次用到某个日志集合或定时器集合时，都把它记入登记表：尾随、`head` 和到期读取只读登记表列出的集合。日志存储在日志第一次启动时还把分区数记进 `wow_log_aggregate`。每条记录都先读，缺失时才写，所以存储的账号需要对登记表有 `find` 权限，要写入缺失的记录还需要 `insert` 权限：在 `validate` 和 `none` 下也一样，用于还没有记录的集合。已经记下的（由 `ddl: auto` 或另一个节点写入）只被读取。写不进缺失记录的存储会拒绝这次使用，并写明是哪张登记表：给它的账号授予那里的 `insert` 权限，存储下一次使用时自己写入这条记录。不要手工插入。日志存储在 `wow_log_aggregate` 里每个聚合类型的记录上认领并推进它的访问遍历，所以节点的账号对它还需要 `update` 权限。每次为事件流盖章（访问遍历的和订阅 `wow.access` 的）都会更新其类型的日志集合（`wow_log__<context>__<aggregate>`），所以账号对日志集合也需要 `update` 权限，而仅追加只需要 `insert` 和 `find`。启动时不检查 `insert`。账号不能插入的日志集合会拒绝其类型的追加，每条这样的命令都答为结果未知，而不是失败：驱动会重试失败的插入，只报告最后一次尝试的拒绝，而它可能掩盖了更早一次已经生效的尝试，所以不做补偿。节点读取该事件流的版本，那里没有内容，于是命令的答复是 `UNKNOWN`（用同一个请求 ID 重试是安全的），比失败的命令多一次 majority 读取；它预留的键在预留 TTL（默认 30 秒）后过期，与没有已追加条目携带的预留一样。节点每个集合每分钟至多告警一次，写明集合和错误码 13，据此可以把缺少权限与故障切换区分开。授予该权限之后，下一次追加即可提交。被拒的追加把所占序号的占位文档留给尾随，尾随把它写进本上下文的另一个日志集合（尾随同样读取它），所以分区的尾随继续读下去：只在不会再有事件流落下的地方这样做，即此后已过了追加的超时，且该集合在这个序号上没有文档。块的收尾（其序号从未分配出去）也一样。只有追加所在节点自己的尾随会这样移动占位文档：另一个节点的尾随在该序号处等待时，会在宽限期过后封存追加节点的块，这一步先到，而封存会如下文所述等待，所以多个节点尾随同一分区时，该分区的尾随要等到授予该权限才会继续。封存写着它的未封口的块时，必须写到块所列的每个集合，所以封存会等待，分区的每个尾随也随之等待，直到授予该权限。每次拒绝都记一条告警，写明集合和所需权限，每个集合的每种拒绝每分钟至多一次。节点每次启动时（以待命方式启动也一样）都会检查这两项：先对 `wow_log_aggregate`，再对它遍历的每个类型的日志集合，各做一次不匹配任何文档的更新，什么都不写，也不创建集合，所以还没有追加过的类型也会被检查。缺少其中任何一项就拒绝启动，并写明集合、所需权限和本上下文的类型。没有它们，遍历永远无法完成，较早的事件流会保留原有的访问属性（[重建与重放](./replay#access-attributes)）。工具的日志（例如 `migrate-data` 的）不做这项检查。运行中的节点被收回这项权限时，它要做的遍历就停下：每一轮都记一条错误日志，写明登记表、所需权限和类型，该类型的 `wow.access.walk.pending` 一直为 1，节点下次启动时会拒绝启动。没有记录的集合（恢复数据库时没有带上登记表的文档，或手工建的集合），由第一个用到它的聚合类型的节点补记。在此之前，尾随遇到写着它的未封口的块时，停在那里而不封存这个块，并告警，写明这个集合。

失败台账按它的键索引读取到期条目，不再创建分区与下次尝试时间上的索引。

## 查询与读偏好 {#queries-and-read-preferences}

快照查询和 `events` 查询默认读取主节点，与追加在一起。在大集合上的自由过滤可能会扫描；用读偏好把这类查询发到从节点：

| 键 | 适用于 |
| --- | --- |
| `wow.mongo.query-read-preference` | MongoDB 存储的每个快照查询和 `events` 查询，例如 `secondaryPreferred` |
| `wow.stores.<name>.query-read-preference` | 一个存储的快照查询和 `events` 查询 |

所有非 `primary` 的 `query-read-preference`（`primaryPreferred`、`secondary`、`secondaryPreferred`、`nearest`）都会设置 `maxStalenessSeconds: 90`（MongoDB 服务端选择允许的最小值，要求客户端的 `heartbeatFrequencyMS` 不超过 80 秒，默认 10 秒）。主节点可见时，驱动会跳过估计落后主节点超过 90 秒的从节点（`secondaryPreferred` 和 `nearest` 会回退到其他符合条件的成员或主节点；`secondary` 在没有 90 秒以内的从节点时会直接失败；`primaryPreferred` 在主节点可见时本来就读主节点，只有在联系不到主节点时才在可见从节点之间按最新者比较）。在这 90 秒之内（或驱动联系不到主节点时），从节点仍可能落后；必须看到某次写入的单聚合读取，要改为指定它的版本（`minVersion`，[配置项](../reference/configuration#wow-query)）。

## 多个数据库 {#several-databases}

与 PostgreSQL 一样，命名的存储实例把各聚合类型放到不同的数据库或集群上：`wow.stores.<name>.type: mongo`，并指定每个实例使用的 `client` Bean 和 `database`（[PostgreSQL](./postgresql#several-databases)）。两个日志存储不能共用一个数据库。[在一个类型第一次提交之前选定它的日志存储](./postgresql#several-databases)：另一个存储里还有这个类型的提交时，节点拒绝启动。为此它会问这个类型的日志不在其上的每个 MongoDB 存储，只保存快照的存储也会被问到，所以这些存储的账号都需要以下权限，内置的 `read` 和 `readWrite` 角色均已包含：

- 对 `wow_log_aggregate` 的 `find`，无论数据库里有没有这个集合：MongoDB 先检查权限；
- 登记表列出服务所服务的类型时，对该类型的日志集合（`wow_log__<context>__<aggregate>`）的 `find`，以及对数据库的 `listCollections`，用来读取集合的 UUID。

无论 `wow.ddl` 取什么值，缺少其中任何一项的账号都会让节点拒绝启动，并写明缺的权限。丢失了 `wow_log_aggregate` 中的记录的存储，不会被认出保存着提交。

## 备份 {#backups}

日志是唯一的事实；快照、读模型和数仓都从它重建。把日志集合与创建认领、检查点、租约、台账、预留和定时器一起，作为数据库的一次一致备份来备份。
