---
title: 编写后端
description: 为 Wow 添加一个存储后端：存储要实现的 SPI 端口、宿主怎样找到它，以及它必须通过的契约测试。
---

# 编写后端

后端是在一种技术上实现 Wow 存储端口的模块。内置的 PostgreSQL 和 MongoDB 后端与其他后端没有区别：它们实现同样的端口，以同样的方式被找到，通过同样的契约测试。这些端口是 `@WowSpi`：次版本可能改变它们，使用它们需要 `@OptIn(WowSpi::class)`（[API 级别](../reference/api-levels)）。

## 端口 {#the-ports}

存储保存节点的持久状态。它的端口在 `:spi` 中：

| 端口 | 保存 | 契约 |
| --- | --- | --- |
| `EventLog` | 上下文的日志：按分区和位置组织的已提交流，按版本和按请求唯一；一次提交预留和释放的键是事实，每次读取流都要返回，保存为日志从不解读的一段文本；每个条目的传输段是不透明的字节，原样保存、原样返回 | `EventLogSpec` |
| `SnapshotStore` | 每个聚合的最新快照 | `SnapshotStoreSpec` |
| `CheckpointStore` | 每个订阅在每个分区上的位置 | `CheckpointStoreSpec` |
| `LeaseStore` | 哪个节点拥有哪个分区 | `LeaseStoreSpec` |
| `FailureLedger` | 停放的聚合，按订阅所属的上下文和订阅名区分 | `FailureLedgerSpec`、`FailureLedgerContextsSpec`、`FailureLedgerParkingSpec` |
| `ReservationStore` | 已预留的唯一键：每个键一段文本，读出来与写进去的完全一样，并且只在它仍是先前读到的那一段时才替换。文本说的是什么由 Wow 自己解读，所以没有哪个存储来判断谁持有键。键以摘要指明：直接传入键的原文会被拒绝 | `ReservationStoreSpec`、`ReservationHoldsSpec` |
| `TimerStore` | 为稍后安排的命令 | `TimerStoreSpec` |

端口的抽象成员是后端必须实现的；带默认实现的成员是可选优化，默认实现本身是正确的，例如 `EventLog.appendAll`、`SnapshotStore.saveAll` 和 `SnapshotStore.loadAll`。每个 `SnapshotStore` 都必须提供原地重建控制面（`SnapshotStore.rebuilds`，一个负责表记录、待重建扫描、过期标记、标签 CAS `rewrite` 与 `retract`——将已标过时行退回低版本并保留过时标记，或传入 `null` 删除——在不隐式创建结构的前提下按主键分页的 `committedAfter`，以及 `newest(type)` 的 `SnapshotRebuildStore`：`newest(type)` 在不隐式创建结构的前提下按 `lastEventTime` 与 `version` 返回最新快照，若读取需全表扫描——如 PostgreSQL 与 MongoDB——则返回 `SnapshotNewest.Unsupported`）。以委托方式包装端口（`SnapshotStore by store`）并改变某个成员的包装类，也要改变对应的批量成员：它没有覆盖的成员会直接交给被委托对象。有两项能力是可选的，并且显式提供。其一，把一个上下文的日志和快照放在同一个数据库、并能在一次往返中同时读出聚合的快照和其后尾部的存储，从 `Store.openSnapshotTails` 返回一个 `SnapshotTailReader`（节点只对日志和自己的快照都在这个存储上的聚合类型使用它）。没有它时，节点分开读取快照和尾部。无论哪种方式，尾部都只是一页：至多 512 个流，按条数限制，绝不按版本范围限制，这样满页就说明后面可能还有，日志丢失的版本也仍会被发现。该快照加尾部读取失败时，节点以同样的方式退回，第一次记日志，每次都计数（`wow.store.fallbacks`）。其二，`EventLog` 也可在自身之外额外实现 `FilteredTailLog`（独立接口，避免 `EventLog by inner` 包装绕过覆写），以支持 `EventLog.tailFiltered` 对未选中聚合仅返回位置推进信号 `TailSignal.Advanced` 而不读取载荷，同时保持序号单调，绝不越过仍可能提交的序号，也不把位置报到最后一条流之后的未用占位（即分区 `head` 之后）；未实现该接口的日志经 `tailFiltered` 自动回退到 `EventLog.tail`，而 `FilteredTailLog.tail` 在运行时失败会按读取失败重试，不会回退，也不计入 `wow.store.fallbacks`。

每个端口都建立在 [`Store`](https://github.com/Ahoo-Wang/Wow/blob/main/core/spi/src/main/kotlin/me/ahoo/wow/spi/store/Store.kt) 的四条规则上；不是 `durable` 的存储（内存中的）不受其约束：

1. 调用返回时，写入已经持久。
2. 读取能看到在它之前已返回的每次写入。
3. 一个存储的各个端口是同一个数据库，只有一个恢复点。
4. 抛出异常的写入可能已经写成。

前两条在 Wow 自己的后端中各有一个例外，写在 `Store` 的注释里。

存储可以保存日志、快照或两者：Elasticsearch 存储保存快照，从不保存日志。在存储之外，`Sink` 把提交复制到别处（`SinkSpec`），主题传输在上下文之间传递发布的事件流和命令（`TopicTransportSpec`），查询后端提供某个模型的查询（`:query-tck` 中的 `QueryBackendSpec`、`EventQueryBackendSpec` 和 `DatasetQueryBackendSpec`）。

## 提供者 {#the-provider}

后端向宿主提供一个 `StoreProvider`：配置所指明的 `type`（`wow.stores.<name>.type`）、它需要应用提供什么、它是否仅凭应用的资源就可用（`wow.backend: auto` 据此选择），以及 `open`，它为一个配置的实例返回一个 `Store`。`open` 不触碰数据库中的任何东西：存储在每个端口首次使用时才打开它，每个上下文一个日志。每个 `open*` 都返回端口及创建其 schema 的动作，`Opened.of(port, port::createSchema)`（没有 schema 的端口用 `Opened.of(port)`），节点启动时创建这些 schema，每个只创建一次，所以由 `wow.ddl` 决定它们是被创建、被校验还是保持不动。`Ddl.creates` 说明该模式是否创建缺失的结构，`Ddl.checks` 说明它是否检查已有的结构、缺了就拒绝继续；在 `none` 下两者都是 `false`，而以另一种格式记录的结构照样被拒绝。`EnsuredOnce` 让每个结构在首次使用时只确认一次，无论同时有多少调用。

节点为健康检查探测它放置的每个存储（`Store.probe`：一个池化连接的有效性、一次 `ping`、一次集群信息查询）：存放日志或某个类型自己快照的存储决定节点是否就绪，其他存储只显示状态。宿主打开的每个存储，无论为何而打开，都由宿主按打开的逆序关闭一次（`Store.closeStore`）：宿主停止时，在节点与查询都不再读它之后；以及该存储打开之后宿主启动失败时。宿主交给存储的资源由它们的所有者关闭，而不是存储，并且在存储之后关闭：宿主把关闭存储的 bean 声明为依赖它交给存储的每个资源 bean（`DataSource`、`MongoClient`），因此无论 Spring 先创建哪一个，都会先销毁该 bean。下一层的规则相同：持有自身资源的端口（例如它一直占用的连接）实现 `AutoCloseable`，存储在 `closeStore` 之前按打开的逆序把它打开的每个这样的端口关闭一次；已关闭的存储不再打开端口。

存储在端口之外提供的东西以 facet 的形式给出（`Store.facet`）：后端提供快照或 `events` 查询时，给出它的查询侧 `StoreQueries`（`:query`）；连接池能说出它的连接数时，给出它的连接池 `StorePool`。节点按连接池限定存储的查询并发（与追加共用的池取四分之一，查询独占的池全部可用），并从中读取存储的写入压力。facet 是一种能力，绝不是绕过端口的途径。

每个查询侧都通过同一种形状 `QueryBindings`（`:query`）给出它的 binding，即查询后端及其存储的事实：`binding(key)` 的 key 可以是聚合类型（快照或事件）或数据集，不服务的 key 返回 null。`CachedQueryBindings` 为每个 key 只创建一次 binding，数据集重新声明时再创建，`forget(key)` 时丢弃。

binding 的存储事实来自它的 `QueryStorageAdapter`。对模型 `LogicalQuerySchema` 中存储能服务的每条路径，适配器报告其原生结构能执行的能力以及每种能力存放在哪里（`QueryValueBindings`），再加上存储在整个模型层面的 `StorageSupport`；`QueryValueSchema.storageFamilies(capability)` 说明一个值要具备某种能力需要哪些存储族。它不报告任何无法正确执行的东西：漏报的能力会在准入时被拒绝。`test/spi-consumer` 中的第三方存储只用公开的词汇报告它的事实：

<!-- sample: test/spi-consumer/src/main/kotlin/me/ahoo/wow/consumer/AcmeQueries.kt#facts -->

```kotlin
override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts = QueryStorageFacts.build {
    logicalSchema.values.filterKeys { it.segments.isNotEmpty() }.forEach { (path, value) ->
        val stored = QueryFieldBindingTemplate.of(path, storageTypes = null)
        binding(path, QueryValueBindings.of(capabilitiesOf(value).associateWith { stored }, path, path))
    }
    storage(
        StorageSupport.of(
            aggregation = AggregationSupport.of(
                having = SupportMode.RESIDUAL,
                topN = SupportMode.RESIDUAL,
                denseFill = SupportMode.RESIDUAL,
            ),
            omitsComputedOverflow = true,
        ),
    )
}
```

`StorageSupport.of` 声明存储的每一项能力，除数据集的访问限制外默认都是原生的：分页与聚合（`PagingSupport.of`、`AggregationSupport.of`）、按两个相互独立的数组排序（`parallelArraySort`）、存在性操作符如何看待存储的 `null` 和空数组（`absentValues`）、数组的精确相等（`arrayEquality`）、绑定到聚合的数据集的访问限制（`datasetAccess`，存储声明为 `NATIVE` 之前都是 `NONE`）、按内联访问列读取数据集受控来源的限制（`datasetSources`，不声明时与 `datasetAccess` 相同：只读聚合访问记录的存储应声明为 `NONE`），以及按可能含 `null` 元素的数组排序（`nullElementSort`：不索引 `null` 元素的存储声明为 `NONE`，准入会拒绝这样的排序，而不是让它按别的顺序排）。Wow 自己的后端也用它声明。

聚合的 `x-wow-index` 索引以 `QueryIndexPlan` 的形式交给快照查询：核心按模型的 schema 对声明统一规划一次，拒绝模型不认识的键、以及存储既不能匹配、也不能范围查询或排序的键，并给出每个键的物理字段、存储类型和基数。支持索引管理的存储通过 `StoreQueryBindings.indexes` 暴露其能力（`StoreQueryIndexes`，不支持时为 `null`），在此之上再施加自己的规则，比如 PostgreSQL 要求单值键、MongoDB 只允许一个多值键，并为索引遵守同一份契约，由查询 TCK 的 `QueryIndexManagementSpec` 检查：每个计划的索引都有一个受管的名字（`QueryIndexNames.managed`：完整保留声明名的可读前缀，然后是 `__wq_` 和其定义的指纹），所以定义改变了就是另一个索引，建在被替换的索引旁边；在像 MongoDB 这样一种定义只保留一个索引的存储里，与计划完全相同的索引不论叫什么名字，都是计划的索引；`manage` 建立缺失或无效的索引，不重建有效的，也不重建另一个会话正在建的（那个索引它回答为 `building`，附上是谁在建、建到哪一步，而不是等待它），并且不删除任何索引；`inspect` 回答现状而不做任何改动：哪些是 `missing`、`invalid` 或 `building`，以及计划不再提到的受管索引（`unplanned`）；`dropUnplanned` 在计划全部有效后删除它们。存储只回答关于自己索引的事实；做什么由 `ddl` 决定：

<!-- sample: test/spi-consumer/src/main/kotlin/me/ahoo/wow/consumer/AcmeQueries.kt#indexes -->

```kotlin
override fun snapshots(options: StoreQueryOptions): StoreQueryBindings = object : StoreQueryBindings {
    override fun binding(key: AggregateType): QueryBackendBinding<QueryBackend> =
        QueryBackendBinding.of(storage.binding(key).backend, AcmeStorageAdapter)

    override val indexes: StoreQueryIndexes = AcmeIndexes(options.indexDdl)
}

private inner class AcmeIndexes(private val ddl: Ddl) : StoreQueryIndexes {
    override fun prepare(type: AggregateType) = Unit

    override fun manage(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport {
        // Builds what the plan names and the store lacks, at once, under `auto`; drops nothing.
        if (!ddl.creates) return inspect(type, plan)
        val planned = namesOf(plan)
        val missing = planned - held[type].orEmpty()
        held.merge(type, planned) { current, _ -> current + planned }
        return report(type, planned, missing.toList(), missing.toList())
    }

    override fun inspect(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport {
        if (!ddl.checks) return QueryIndexReport.NONE
        val planned = namesOf(plan)
        return report(type, planned, emptyList(), (planned - held[type].orEmpty()).toList())
    }

    override fun dropUnplanned(type: AggregateType, plan: QueryIndexPlan): List<String> {
        // Nothing goes while a planned index is not there: a replacement first, then what it replaces.
        if (!ddl.creates) return emptyList()
        val found = inspect(type, plan)
        if (found.missing.isNotEmpty()) return emptyList()
        held.computeIfPresent(type) { _, current -> current - found.unplanned.toSet() }
        return found.unplanned
    }

    /** What Acme holds against [planned]: Acme builds an index at once, so none is invalid or building. */
    private fun report(type: AggregateType, planned: Set<String>, created: List<String>, missing: List<String>) =
        QueryIndexReport(
            created = created,
            missing = missing,
            invalid = emptyList(),
            building = emptyList(),
            unplanned = (held[type].orEmpty() - planned).filter(QueryIndexNames::isManaged),
        )

    /** Each planned index's managed name: its fingerprint is of its keys, Acme's whole definition of an index. */
    private fun namesOf(plan: QueryIndexPlan): Set<String> = plan.indexes.mapTo(LinkedHashSet()) { index ->
        // Acme's rule on top of the plan's: an index keys one value per record.
        index.keys.forEach { key ->
            require(key.cardinality == QueryCardinality.SINGLE) {
                "Index [${index.name}] has the key [${key.field}], which holds many values."
            }
        }
        QueryIndexNames.managed("", index.name, index.keys.joinToString { it.field.path }, index.name)
    }
}
```

提供者声明它的存储读取的每个选项（`StoreProvider.options`，每个都是用 `ProviderOption.string`、`duration`、`int`、`boolean`、`enumeration` 或 `map` 构建的 `ProviderOption`），并通过它读取（`StoreConfig.settings.option(option)`，每个提供者的配置都持有的 `ProviderSettings`），因此宿主只绑定和检查这些选项。`enumeration` 取一个枚举的常量，写作小写短横线形式（`wait-for`），配置元数据把它们作为提示提供。存储自己的设置与宿主的设置并列（`wow.stores.<name>.<key>`），所以任何选项都不能命名为 `type`、`ddl` 或 `query`：声明了这些选项的提供者在注册时即失败。声明了默认值的选项（`ProviderOption.Defaulted`）读出的值总是存在；没有默认值的选项可能缺失，因此读出的是可空值。类型范围的选项在 `wow.<type>.<key>` 下为该类型的每个存储设置，每个存储可在 `wow.stores.<name>.<key>` 下覆盖它；标记为 `perInstance()`（`ProviderOption.Scope.INSTANCE`）的选项（比如资源 bean 的名字）只能在单个存储上设置，不能在 `wow.<type>` 下设置。提供者未声明的存储设置会使启动失败，并列出已声明的选项；`wow.<type>.*` 下的未知键也一样：宿主在启动时从提供者那里得知声明的键。`StoreTck` 检查存储不会读取提供者未声明的选项。Wow 自己的后端在宿主的配置元数据中列出它们的键；第三方可以自带 `META-INF/spring-configuration-metadata.json`，让 IDE 能补全这些键。

宿主通过 Java 的 `ServiceLoader` 从模块的 `META-INF/services/me.ahoo.wow.spi.store.StoreProvider` 中找到提供者，也会在应用的 bean 中寻找；bean 会取代类路径上同一类型的提供者。提供者是无状态的：每个存储实例都得到自己的 `Store`，基于它的配置所找到的资源，即一个 `DataSource` 或某个驱动的客户端。

## 传输与 Sink 的提供者 {#transport-and-sink-providers}

主题传输和 Sink 的发现方式与存储相同。`TransportProvider`（`:spi`，`me.ahoo.wow.spi.transport`）打开承载发布事件流、发往其他上下文的命令及其回执的消息代理：它的 `open` 返回一个 `TopicTransport`，即节点使用的 `TopicProducer`、`PartitionedSource` 和 `TopicAdmin`，并且可以在节点就绪后对节点拥有的主题（命令、回执和已发布状态主题）给出警告。`TopicProducer.send` 把每条消息恰好写到它指明的分区（`TopicMessage.partition`，由 Wow 按日志算出），从不写到消息代理客户端按键选出的分区；主题没有该分区时，以 `TransportUnavailableException` 失败，什么都不写。`PartitionedSource.read(topic, partition, from: ReadPosition, until: Long? = null)` 产出 `SourceSignal`（`SourceMessage`、`AdvancedTo`、`SourceGap`），在无法保持连续性时以 `SourceGapException`（`OffsetGapException`、`TruncatedPartitionException`、`RecreatedTopicException`）结束读取（`OffsetGapPolicy` 仅决定 `ReadPosition.Resume` 的保留期缺口）。`SinkProvider`（`me.ahoo.wow.spi.sink`）打开一个目的地的 Sink：`open` 返回一个 `StreamSinks`，每个发布的事件流一个 `Sink`，其订阅命名为 `<processor>.<aggregate>`。`SinkProvider` 打开的每个 `Sink` 收到的都是提交时的原始 `StateEventRecord`（`@Sensitive` 和只写值均未脱敏），因为 Sink 按属主自己的存储对待（与节点用于发布事件流的传输 Sink 不同）；写入外部目的地的第三方 `Sink` 若不自行遮蔽或剔除，就会发布原始值（[脱敏止步之处](../guide/queries#where-masking-stops)）。宿主通过 `ServiceLoader` 从 `META-INF/services/me.ahoo.wow.spi.transport.TransportProvider` 和 `META-INF/services/me.ahoo.wow.spi.sink.SinkProvider` 中找到它们，也会在应用的 bean 中寻找；宿主自己不构建任何消息代理或数据仓库专有的东西。Wow 的 Kafka 传输（`kafka`）和 ClickHouse Sink（`clickhouse`）与其他提供者没有区别。

类型为 `<type>` 的提供者声明它读取的选项（`options`，与存储提供者相同），宿主把 `wow.<type>` 下它声明的键以相对于该前缀的选项交给它（`bootstrap-servers`、`properties.linger.ms`）；没有任何提供者声明的键会使启动失败。由它的 `available` 说明这些键是否配置了它。主题传输只声明自己的选项：每个主题传输都有的设置（`TopicTransportOptions`：`topics.prefix`、`command-intake.enabled`、`ddl`、`topics.partition-refresh-interval`）会与之合并。一个节点最多运行一个传输，并运行所有已配置的 Sink。提供者以 `IllegalArgumentException` 拒绝的设置会使启动失败，并指出对应的键。`TopicTransportSpec` 和 `SinkSpec` 检查提供者只读取它声明的选项。

节点发现（`PeerDiscovery`，`me.ahoo.wow.spi.peer`）用于找到对端服务各节点的内部端口，它在 `wow.peer.<type>` 下遵循同样的规则：只能读已声明的选项，并通过配置读取（`PeerDiscoveryConfig.settings.option(option)`）。Wow 的 `dns` 发现声明了 `name-template`、`namespace` 与映射 `namespaces`。

## 契约测试 {#the-contract-tests}

后端的正确性由契约决定，而不是由它自己的测试决定。TCK 为每个端口提供至少一个抽象 spec，后端针对一个全新的空存储运行它所实现端口的 spec 来证明自己。Wow 自己的后端合并前必须通过这些 spec，仓库之外的后端也以同样的 spec 衡量。

### 为你的后端运行 TCK {#run-the-tck}

1. **把 TCK 加入测试依赖。** 三个制品都已发布，版本由 BOM 管理：`wow-tck` 包含存储、Sink 和传输的 spec，不需要 Docker；`wow-query-tck` 包含查询后端的 spec；`wow-tck-containers` 以固定的镜像版本启动共享的容器，供测试需要其中某个容器的后端使用。

   <!-- sample: fragment -->

   ```kotlin
   dependencies {
       testImplementation(platform("me.ahoo.wow:wow-bom:<version>"))
       testImplementation("me.ahoo.wow:wow-tck")
       testImplementation("me.ahoo.wow:wow-query-tck") // when it serves queries
       testImplementation("me.ahoo.wow:wow-tck-containers") // when it runs on one of Wow's containers
       testRuntimeOnly("org.junit.platform:junit-platform-launcher")
   }

   tasks.test {
       useJUnitPlatform()
   }
   ```

   这些测试套件带来的是 JUnit 的 API，不是它的引擎：构建要像上面那样在 JUnit Platform 上运行这些 spec，用 `./gradlew test`（或放置它们的那个源码集）运行。

2. **通过 `StoreTck` 运行整个存储。** 给它一个存储的配置，测试工具会通过你的 `StoreProvider` 打开它（按类型经 `ServiceLoader` 找到，和宿主的做法一样），并对存储打开的每个端口运行对应的 spec：存储保存日志时运行 `EventLogSpec`，保存快照时运行 `SnapshotStoreSpec`，只要保存日志就运行控制面（定时器、检查点、租约、失败台账、预留）。不保存日志的存储必须以一个点出它名字的 `UnsupportedOperationException` 拒绝日志和控制面，测试工具会检查这一点。提供者忘记打开或打开错的端口会在这里失败，而以后端自己的类来喂的单端口 spec 看不到这种错误。对 `durable` 的存储，测试工具还检查单个实例显示不出来的东西：每个端口写下的内容，在第一个存储仍然打开时由第二个存储读回，在两者都关闭之后再由第三个存储读回；以更新的格式记录的结构，在每种 `ddl` 下都会被拒绝并点出它的名字，或在启动时，或在每次使用它时。测试工具通过存储读取时间（`StoreConfig.clock`），所以要把 `config.clock` 传给每个读取当前时间的端口。报告以后端的类和端口命名，例如 `PostgresStoreTck > EventLog > ...`。

   <!-- sample: fragment -->

   ```kotlin
   class PostgresStoreTck : StoreTck() {
       override fun config(): StoreConfig = StoreConfig.of(
           name = "tck",
           type = PostgresStoreProvider.TYPE,
           resources = StoreResources.of(mapOf("dataSource" to PostgresFixture.dataSource)),
       )

       /** It serves queries and says its pool. */
       override val facets: List<Class<*>> = listOf(StoreQueries::class.java, StorePool::class.java)

       /** PostgreSQL's jsonb refuses a NUL character. */
       override fun refused(stream: EventStreamRecord): EventStreamRecord =
           stream.withEvents(listOf(EventRecord.of("x.aggregate.Named", 1, """{"name":"a\u0000b"}""")))

       /** The table's record in `wow_format`; a partition's head and frontier read no log table. */
       override fun laterFormat(port: StorePort, type: AggregateType): LaterFormat {
           val table = tableOf(port, type)
           PostgresFixture.bumpFormat(table)
           return LaterFormat.of(table, positionsApart = port == StorePort.LOG) {
               PostgresFixture.bumpFormat(table, by = -1)
           }
       }
   }
   ```

   `facets` 列出存储必须提供的可选 facet（`Store.facet`）：后端提供查询时是它的查询侧 `StoreQueries`，连接池报告其连接时是它的 `StorePool`；测试工具断言每一项都存在，而不是跳过。类路径上没有登记的提供者，覆盖 `provider(type)`；请求键窄于聚合类型的日志，把 `requestKeySpansType` 覆盖为 `false`。`refused(stream)` 就是日志 spec 的那个钩子。`laterFormat(port, type)` 把存放该类型在该端口的数据的结构记录为更新的格式，就像更新的版本留下的那样，并回答它的名字和怎样改回来；不记录格式的存储回答 `null`。

   最小的完整例子是 Wow 仓库里的 `test/spi-consumer`：一个像 Wow 之外的后端那样写的存储，主代码只依赖 `:spi` 与 `:query`，不选择加入任何 API，它的提供者登记在 `META-INF/services/me.ahoo.wow.spi.store.StoreProvider` 中。它只保存快照（`holdsLogs = false`），所以整个存储测试就是一个配置、一个 facet 和两个它无可回答的钩子，测试工具按设计跳过日志的 spec：

   <!-- sample: fragment -->

   ```kotlin
   class AcmeSnapshotsStoreTck : StoreTck() {
       override fun config(): StoreConfig = StoreConfig.of(name = "tck", type = AcmeSnapshotsProvider.TYPE)

       override val facets: List<Class<*>> = listOf(StoreQueries::class.java)

       /** It holds no log, so no stream to refuse. */
       override fun refused(stream: EventStreamRecord): EventStreamRecord? = null

       /** It keeps its snapshots in the instance, so it records no format. */
       override fun laterFormat(port: StorePort, type: AggregateType): LaterFormat? = null
   }
   ```

3. **继承各端口的 spec。** 每个 spec 都是一个抽象的 JUnit 5 类：实现它的抽象成员，把一个全新的存储交给 spec，别的什么都不用做。它的测试是 final 的，所以后端不能修改或关闭其中某个测试。spec 与端口一样是 `@WowSpi`：次版本可能给某个 spec 加一个钩子。端口是 `@WowSpi`，编译器会对这种选择加入给出警告，所以测试类用 `@OptIn(WowSpi::class)`（或由测试源码集）选择加入，让构建没有警告。PostgreSQL 日志的测试就是一个日志所需的全部。`EventLogSpec` 中凡是可能跳过用例的钩子都是抽象的，所以后端要逐一回答，没有时回答 `null` 或 `false`，被跳过的用例会在原因里点出这个钩子：同一上下文的第二次 `createLog` 是否像另一个节点那样打开同一个存储（`false` 时跳过需要两个节点的用例，把写入者分到各节点的用例只用一个节点运行）、另一个节点的日志，它的写入会调用一个钩子并在那里被卡住（`holdingLog`，用于一个写入者在途被卡住、其他写入者照常提交的用例）、它拒绝的流、它无法写入的类型、写入后读取失败一次的日志、下一次写入落地却丢了答复的日志（`losingAnswer`，丢掉答复时调用交给它的 `lost`）、下一次写入进行到一半就断开连接的日志（`disconnectingWrite`，切断连接时调用交给它的 `disconnected`）、绕过日志从存储中删掉一条已提交的记录（`removeEntry`，套件无法直接删除的存储回答 `false`）、一个请求 ID 是在整个聚合类型里还是只在其中一个分区里找得到，以及读取它尾部时所用的快照存储。一次往返读取快照和尾部的方式仍是可选的，两个等待时长也是：`tailTimeout` 是用例等待尾随读给出已追加内容的时长（30 秒），`holeStallWait` 是缺失记录的用例观察尾随读停在空洞前的时长（4 秒）。尾随读处理缺失序号更慢的后端，要把 `holeStallWait` 调到比那更长，否则用例会在尾随读来得及越过这条记录之前就结束：

   <!-- sample: fragment -->

   ```kotlin
   class PostgresEventLogTest : EventLogSpec() {
       override fun createLog(context: String, partitions: Int): EventLog = PostgresFixture.log(partitions, context)

       override val opensOneStorePerContext: Boolean = true

       /** The request key is `(tenant_id, request_id)` of each type table, across its partitions. */
       override val requestKeySpansType: Boolean = true

       /** Another node's log, its append statements held before they run: PostgreSQL takes the sequence in them. */
       override fun holdingLog(context: String, partitions: Int, hold: () -> Unit): EventLog =
           PostgresEventLog(holdingWrites(PostgresFixture.dataSource, hold), context, partitions)
               .also { it.createSchema() }

       /** Its refusal of a type is held by its own suites. */
       override fun unwritableType(context: String, partitions: Int, unwritable: AggregateType): EventLog? = null

       // failingReadAfterWrite: a connection proxy that fails the first query after a group's statement, once.

       /** Another node's log, whose first insert commits and then fails as a cut connection does. */
       override fun losingAnswer(context: String, partitions: Int, lost: () -> Unit): EventLog =
           PostgresEventLog(losingFirstAnswer(PostgresFixture.dataSource, lost), context, partitions)
               .also { it.createSchema() }

       /** Another node's log, whose connection is cut while its first insert runs. */
       override fun disconnectingWrite(context: String, partitions: Int, disconnected: () -> Unit): EventLog =
           PostgresEventLog(disconnectingFirstWrite(PostgresFixture.dataSource, disconnected), context, partitions)
               .also { it.createSchema() }

       /** Deletes the entry's row, as an incomplete restore would have left it out. */
       override suspend fun removeEntry(log: EventLog, entry: LogEntry): Boolean =
           deletePostgresEntry(PostgresFixture.dataSource, entry)

       override fun createSnapshots(context: String): SnapshotStore =
           PostgresSnapshotStore(PostgresFixture.dataSource, context)

       override fun snapshotTailsOf(log: EventLog, snapshots: SnapshotStore): SnapshotTailReader =
           (log as PostgresEventLog).snapshotTailsWith(snapshots as PostgresSnapshotStore)

       /** A `\u0000` in a payload string: PostgreSQL's `jsonb` does not take it. */
       override fun refused(stream: EventStreamRecord): EventStreamRecord =
           stream.withEvents(listOf(EventRecord.of("x.aggregate.Named", 1, """{"name":"a\u0000b"}""")))
   }
   ```

4. **让每个测试有自己的存储空间，或者把它们隔开。** 日志和快照的 spec 给每个测试一个自己的上下文，所以每个上下文保留一张表或一个集合的后端会把它们隔离开；检查点的 spec 每个测试用一个自己的组。定时器的 spec 在一个测试中多次调用 `createStore()`，并期望每次调用都给出同一份存储空间上的存储：返回同一个存储，或者每次在同一个数据库上返回一个。

5. **在 CI 中运行它们。** Wow 的后端在 `integrationTest` 源集中针对 `WowContainers` 运行这些 spec（`postgres`、`mongo`、`kafka`、`clickHouse`、`elasticsearch`，各启动一次并共享；`newPostgres()` 等函数给出一个未启动的容器）。使用自己容器的后端以同样的方式运行。

| Spec | 制品 | 需实现 | 可选 |
| --- | --- | --- | --- |
| `StoreTck` | `wow-tck` | `config()`：后端类型的一个存储；`refused(stream)` 与 `laterFormat(port, type)`：后端没有时回答 `null` | `provider(type)`、`facets`、`requestKeySpansType` |
| `EventLogSpec` | `wow-tck` | `createLog(context, partitions)`、`opensOneStorePerContext`、`holdingLog(context, partitions, hold)`、`refused(stream)`、`unwritableType(context, partitions, unwritable)`、`failingReadAfterWrite(context, partitions)`、`losingAnswer(context, partitions, lost)`、`disconnectingWrite(context, partitions, disconnected)`、`removeEntry(log, entry)`、`requestKeySpansType`、`createSnapshots(context)`：后端没有时回答 `null` 或 `false` | `snapshotTailsOf(log, snapshots)`、`tailTimeout`、`holeStallWait` |
| `SnapshotStoreSpec` | `wow-tck` | `createStore(context)` | `removeTable(aggregate)`、`createGatedStore(context, beforeRecordWrite)`、`refusedTypeStore(context, made)`、`writeRecordField(aggregate, field, value)` 与 `recordField(aggregate, field)` |
| `CheckpointStoreSpec` | `wow-tck` | `createStore()` | |
| `LeaseStoreSpec` | `wow-tck` | `createStore(clock)`：spec 会拨动时钟 | |
| `FailureLedgerSpec` | `wow-tck` | `createLedger()` | `losingAnswer(lost)` |
| `FailureLedgerContextsSpec` | `wow-tck` | `createLedger()` | |
| `FailureLedgerParkingSpec` | `wow-tck` | `createLedger()` | |
| `ReservationStoreSpec` | `wow-tck` | `createStore()` | `losingAnswer(lost)` |
| `ReservationHoldsSpec` | `wow-tck` | `createStore()`、`createLog(context, partitions)` | |
| `TimerStoreSpec` | `wow-tck` | `createStore()` | `context`、`logPartitions`、`losingAnswer(lost)` |
| `SinkSpec` | `wow-tck` | `createSink()`、`written(ref)`：目标处保存的版本 | `aggregateType`、`record(ref, version)`、`visibleWithin`、`provided()` |
| `TopicTransportSpec` | `wow-tck` | `producer`、`source`、`newTopic(partitions)` | `readTimeout`、`provided()` |
| `QueryBackendSpec` | `wow-query-tck` | `store(snapshots)`、`binding(type)` | `semanticDivergences`、`matrixColumn` |
| `EventQueryBackendSpec` | `wow-query-tck` | `store(streams)`、`binding(type)` | |
| `DatasetQueryBackendSpec` | `wow-query-tck` | `createDatasetBindings()`、`createTable(table)` | `semanticDivergences`、`matrixColumn`、`storesInfiniteTimes`、`storesNonFiniteDecimals` |
| `AccessFilterSpec` | `wow-query-tck` | `store(type, records)`、`binding(type)` | `keepsUnstamped` |
| `DatasetAccessSpec` | `wow-query-tck` | `createDatasetBindings()`、`createTable(table)`、`storeAccess(…)` | |
| `DatasetAccessSourcesSpec` | `wow-query-tck` | `createDatasetBindings()`、`createTable(table)` | |
| `QueryIndexManagementSpec` | `wow-query-tck` | `queries(ddl)`、`holdBuild()`、`holdWrites()`、`interrupt(name)`、`operatorIndex()`、`indexNames()`、`identity(name)` | `sameSpecification(name)`、`heldWritesBound` |
| `RemovedSnapshotTableSpec` | `wow-query-tck` | `open(ddl)`、`openUnused()`、`structures(unused)`、`recordLater(unused)`、`remove(type)`、`record(type)`：表的记录，按其存储的样子 | `refusing` |

三个查询 spec 的最后是后端矩阵的各行：每行是一个每个后端都应同样回答的查询。每个单元格给出该行期望的回答：对每个后端都相同，或者在回答取决于存储所说的事实时，从后端自己的 binding 或 `semanticDivergences` 读出（例如字段的 `SORT` binding 说 `indexed == false` 时，没有索引领头的排序会被拒绝；不能规划 OR 之下的搜索的存储声明 `SnapshotMatrixCases.SEARCH_UNDER_OR_REFUSED`）。`matrixColumn` 仅在 `QueryBackendSpec` 与 `DatasetQueryBackendSpec` 中标识 Wow 自己的后端，用于对照仓库内查询语言参考表的舍入声明；你的后端保持默认的类名即可，参考表校验会跳过，而矩阵的每一行仍会运行并必须通过。

为后端提供的每种存储类型运行 `StoreTck`，再用单端口的 spec 覆盖只有它们能到达的部分：后端自己的钩子。其余的 spec，运行后端所实现端口的，而不是全部。在 Wow 自己的后端中，内存后端运行 `StoreTck`、七个存储 spec（连同 `FailureLedgerContextsSpec`、`FailureLedgerParkingSpec` 和 `ReservationHoldsSpec`）、`TopicTransportSpec` 和五个查询 spec；PostgreSQL 和 MongoDB 运行 `StoreTck`、七个存储 spec（连同 `FailureLedgerContextsSpec`、`FailureLedgerParkingSpec` 和 `ReservationHoldsSpec`）、`QueryBackendSpec`、`EventQueryBackendSpec`、`AccessFilterSpec`、`SnapshotQueryIndexManagementSpec`、`EventQueryIndexManagementSpec` 和 `RemovedSnapshotTableSpec`（PostgreSQL 还运行 `DatasetQueryBackendSpec`）；Elasticsearch 运行 `StoreTck`、`SnapshotStoreSpec`、`SinkSpec`、两个查询 spec、`AccessFilterSpec` 和 `RemovedSnapshotTableSpec`；Kafka 运行 `TopicTransportSpec`；ClickHouse 运行 `SinkSpec`、`DatasetQueryBackendSpec`、`DatasetAccessSpec` 和 `DatasetAccessSourcesSpec`。

### 能力与跳过的测试 {#capabilities}

后端在端口本身上声明它能做什么，spec 通过一个说明原因的 JUnit 假设，跳过它不能做的那些测试：

- **存储保存什么。** `Store.holdsLogs` 与 `Store.holdsSnapshots` 默认都为 `true`，说明它打开哪些端口。对不保存日志的存储，`StoreTck` 跳过日志的 spec 和控制面（`Skipped: the <type> store holds no log, so no control plane either.`），对不保存快照的存储跳过快照的 spec，并改为检查这样的存储会拒绝它不保存的东西。测试列出的 `facets` 是断言，从不跳过。一个类型在第一次提交之后改了日志存储（`placeOf`），或固定的租户藏住了它在其他租户的提交（`outside`），节点会拒绝启动；日志里登记了而服务模型不认识的类型（`types`），节点也会在启动时点名报出。它们靠的都是通过 facet `HeldLogs` 去问存储，`outside` 与 `types` 的回答由 `StoreTck` 检查；在 10.0 中它是 `@InternalWowApi`，是 Wow 自己的存储（内存、MongoDB 和 PostgreSQL 的）的能力，所以 Wow 之外编写的存储不会被问到。
- **存储的可选能力。** 快照尾读的测试用日志的尾部读取 `createSnapshots` 返回的快照：在 `EventLogSpec` 里经由 `snapshotTailsOf`，在 `StoreTck` 下经由存储的 `openSnapshotTails`，即节点使用的一次往返读取；两者都没有时，spec 像节点那时一样分开读取快照和尾部，`createSnapshots` 回答 `null` 时则跳过这些测试。`EventLog.appendsAcrossPartitions` 让跨分区的单次 `appendAll` 测试运行。暴露非空 `EventLog.accessWalks`（`AccessWalks`，继承 `AccessStamps` 并经 `ClaimedLog` 传递认领后读取）的日志运行盖章、分页取聚合与认领遍历的测试。在 10.0 中 `EventLog.accessWalks`、`AccessWalks` 与 `AccessStamps` 都是 `@InternalWowApi`，是 Wow 自己的日志的能力（内存日志、MongoDB 与 PostgreSQL 的日志；Elasticsearch 的事件 Sink 也实现 `AccessStamps`），这些用例为 Wow 的后端运行：在 Wow 之外独立编写的日志将 `accessWalks` 保持默认的 `null`，而通过 Kotlin 委托（`EventLog by inner`）包装 Wow 日志的包装类会转发 `inner.accessWalks`（因此凡是变换或拦截 `read`、`positionOf` 的外部包装类必须显式实现 `EventLog`，不能用 `by` 委托）。事件查询按这些属性判定，所以当某个类型的事件模型由无法让它们保持最新的存储提供时，节点拒绝启动，并点名类型、存储和所缺的能力：由该类型的日志提供时，日志须提供非空 `accessWalks`；由另一个存储提供时（某个 Sink 写入的事件索引），Sink 须是 `AccessStamps`，日志须提供非空 `accessWalks`，因为遍历要逐页读日志。声明了访问属性（`@Access`）的类型，无论事件模型由谁提供，日志都须提供非空 `accessWalks`：否则提高 `accessRevision` 或后来新增属性时，此前写入的流会原样留下，所以节点拒绝启动，并点名类型与存储。只有既未声明访问属性、事件模型也不由这类存储提供的类型，才能在别的日志上启动，其历史上的属主与空间也就不再保持最新：没有东西读它们。`SnapshotStore.rebuilds`（`SnapshotRebuildStore`）为每个快照存储运行重建与续期测试。`SnapshotStoreSpec` 的 `removeTable` 像运维那样在记录之下删掉一张表的结构，让已删除表的测试运行；`createGatedStore` 给出一个存储，它对表记录的每次写入都先调用一个钩子，在驱动层卡住（命令监听器、传输层、连接代理），让在那里卡住两个节点交错的测试运行；`writeRecordField` 像之后的版本那样往表记录里写一个字段，`recordField` 把它读回来，让“记录的每次写入都保留它”的测试运行。
- **提供者。** `SinkSpec` 和 `TopicTransportSpec` 里的 `provided()` 通过提供者、按它声明的选项打开 Sink 或传输，并运行「提供者只读取这些选项」的测试；没有它时跳过这个测试（`No provider opens this sink.`）。
- **存储拒绝什么。** `refused` 返回一个后端的存储无法保存的流，比如 PostgreSQL `jsonb` 字符串中的 NUL，spec 期望它的追加被拒绝（`AppendOutcome.Rejected`），原因是 `StorageRefusedException`，而不是驱动自己的异常，并且在 `appendAll` 中只有它单独失败；没有它时，spec 跳过这个测试。
- **存储无法接收的类型。** 当存储以现有状态无法接收某个聚合类型（在不建表的模式下其表或集合缺失、缺少授权、键或格式不符），且在流的任何部分写入之前就已知道时，该类型的每个流都回答为 `AppendOutcome.Unwritable`，携带这个拒绝，`append` 与 `appendAll` 都是如此，后者继续处理其他类型。无论存储是在确认该类型时发现，还是在写入时才发现（比如 PostgreSQL 因缺少权限拒绝该语句），都是如此。可能掩盖了一次已落地写入的拒绝（比如重试后的 MongoDB 插入得到 `Unauthorized`）仍是 `AppendOutcome.Unknown`。SPI 默认的 `appendAll` 也守住这一点，所以由 `append` 回答它的后端不必重写 `appendAll`：重写只为省往返。
- **抛出异常说明不了什么。** 抛出异常的 `append` 或 `appendAll` 可能已经写成：内核把它读作 `AppendOutcome.Unknown`，去看这个流本该占的版本，那里仍然空着时回答 `wow.command.unknown`，并保留命令预留的唯一键。所以日志把它知道的作为值回答：什么都没有发出时，回答携带该失败的 `AppendOutcome.Unwritable`，访问不到的存储携带 `StorageUnavailableException`，调用方看到的是 `wow.storage.unavailable`。只有另一个上下文的流和断开的版本链，即调用方自己的错误，才以 `IllegalArgumentException` 抛出。`losingAnswer` 给 spec 一个写入落地而答复丢失的日志：这个流必须留在日志里，而调用要么抛出异常，要么回答 `Committed` 或 `Unknown`。在丢掉答复的地方调用 `lost`：从不调用它的日志不能通过这个测试。没有这个钩子时，spec 跳过这个测试。
- **查询后端的存储。** 绑定的存储事实（`StorageSupport`）说明存储对哪些特性是原生支持、部分支持还是不支持，声明为 `NONE` 的特性，spec 会跳过它的测试，并说明是哪个事实、取什么值：`Skipped: the storage declares storage.paging.keyset = NONE (keyset pages).` spec 读取的事实有 keyset 分页、无界流、`having`、展开元素后在记录根上的分组，以及去重计数。
- **查询后端的字段。** 字段的绑定说明存储能对它做什么（`QueryCapability`），字段没有绑定某项能力时，spec 跳过这项能力的测试：`Skipped: the storage binds no AGGREGATE_TEMPORAL to state.createdAt (…)`。对排序或 `terms` 分组，spec 不跳过：它期望准入以 `unsupported-capability` 拒绝查询，这正是调用方会得到的回答。
- **已知差异。** 与过滤语义或日期分桶规则之间的差异按用例 ID 列在 `semanticDivergences` 中。该用例照样运行：仍有差异时，它以 `Known divergence from the canonical semantics: <id>.`（或 `the bucket rule`）报告为跳过，而不是隐藏起来；一旦符合标准，它就以 `[<id>] is declared as a divergence, but it meets the standard: remove it from the list.` 失败，所以任何列表都不会留着过时的条目。有一个 ID 说明后端如何计算普通字段的聚合：`decimal.plain-aggregate`：列出它的后端按双精度计算，并按双精度的答案校验；没有列出的，按十进制数的答案校验。计算值没有 ID：它在每个后端上都是双精度。查询语言参考写明了哪个后端列出了它（[检索与表达式](../reference/query-language#search-and-expressions)），并有测试让该页与这些列表保持一致。

### 从 9.x 的 TCK 迁来 {#from-9x}

9.x 有消息总线和分发器，以及它们自己的 spec。V10 没有总线：订阅读取日志，上下文之间的流量经过主题传输和 Sink。从 9.x 移植的后端改为运行这些 spec：

| 9.x spec | V10 |
| --- | --- |
| `MessageBusSpec`、`CommandBusSpec` | `TopicTransportSpec`，用于上下文之间的传输。服务内部的命令经过集群通道，它不是端口，没有 spec |
| `DomainEventBusSpec`、`StateEventBusSpec` | 已去掉：订阅读取日志，由 `EventLogSpec` 和 `CheckpointStoreSpec` 覆盖；上下文之间由 `SinkSpec` 和 `TopicTransportSpec` 覆盖 |
| `CommandGatewaySpec`、`CommandDispatcherSpec`、`ProjectionDispatcherSpec` | 已去掉：网关和分发器在运行时内部，不是端口；它们用到的存储由上面的 spec 覆盖 |
| `EventStoreSpec` | `EventLogSpec` |
| `SnapshotStoreSpec` | `SnapshotStoreSpec`（`createStore(context)`） |
| `PrepareKeySpec` | `ReservationStoreSpec` |
| `SnapshotQueryBackendSpec`、`EventStreamQueryBackendSpec`、`DatasetQueryBackendSpec` | `QueryBackendSpec`、`EventQueryBackendSpec`、`DatasetQueryBackendSpec` |
| `StateAggregateRepositorySpec`、`StateAggregateFactorySpec`、`SnapshotStrategySpec`、`DomainEventStreamSpec` | 已去掉：内核内部实现，不是端口 |
| Testcontainers 夹具 | `wow-tck-containers`（`WowContainers`），不含 Redis |

`CheckpointStoreSpec`、`LeaseStoreSpec`、`FailureLedgerSpec`、`TimerStoreSpec`、`SinkSpec` 和 `StoreTck` 是 V10 新增的：9.x 的后端没有实现这些端口中的任何一个。9.x 的辅助代码中，过滤语义的用例移到了 `wow-query-tck`；模拟聚合、线上样例和空操作的查询后端随 9.x 代码一起去掉了。

## 规则 {#the-rules}

- 后端依赖 `:spi`，提供查询时还依赖 `:query`；它从不依赖另一个后端或运行时。`:architecture` 保证这一点，新模块要加入 `ALLOWED_PROJECT_DEPENDENCIES`。
- 它记录自己创建的每个结构的格式，并拒绝另一种格式的结构，所以节点永远不会写入它不理解的布局。后来才读到的结构，比如另一个节点登记的类型的表，在每种 `ddl` 下都在第一次读取之前检查。它通过 `Ddl.creates` 与 `Ddl.checks` 决定一个 `ddl` 模式做什么，所以每种模式在每个存储里含义相同；`:architecture` 保证它的代码不在别处提到某个模式。
- 它是一个已发布的模块：它保留 ABI 转储、一个链接到站点的 README，并在“运维”下为它的运维人员提供一个页面。
- 它用 SPI 的类型化异常报告失败，由运行时自己分类；后端不为自己存储的失败注册分类器。（PostgreSQL 的 `JdbcFailureClassifier` 只分类应用自己的处理器遇到的原始 JDBC 连接失败。）无法访问的存储或 broker 是 `StorageUnavailableException` 或 `TransportUnavailableException`，属于系统性失败：订阅暂停并重试，不停放任何东西。它永久拒绝的值是 `StorageRefusedException` 或 `TransportRefusedException`，聚合立即停放。它在调用方的超时处停止的语句是 `StorageTimeoutException`，查询核心将其回答为 `wow.query.timeout`。其他失败保持驱动自己的异常。

PostgreSQL 后端 `backends/postgres` 是可以对照其测试阅读的参照。
